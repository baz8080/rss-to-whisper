package com.rsstowhisper.pipeline

import com.rometools.modules.itunes.EntryInformation
import com.rometools.modules.itunes.ITunes
import com.rometools.rome.feed.synd.SyndEntry
import com.rometools.rome.feed.synd.SyndFeed
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.createPath
import com.rsstowhisper.escapeFilename
import com.rsstowhisper.external.WordTimesMisplaced
import com.rsstowhisper.feed.FeedService
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.TRANSCRIPT_FILENAME
import com.rsstowhisper.resolvePath
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

internal class FeedProcessor(
    private val config: AppConfig,
    private val feedService: FeedService,
    private val paths: EpisodePaths,
    private val decoder: EpisodeDecoder,
    private val artifacts: TranscriptArtifactWriter,
    private val diarization: SpeakerDiarization,
    private val orphans: OrphanRecovery,
    private val report: RunReport,
    private val diarizes: Boolean,
) {
    var wouldTranscribe = 0
        private set

    private var feedsRead = 0
    private var feedsFailed = 0

    // Anchored on word boundaries so "repeat" does not also swallow "repeating".
    private val excludeKeywordRegex: Regex? =
        config.excludeTitleKeywords
            .filter { it.isNotBlank() }
            .takeIf { it.isNotEmpty() }
            ?.joinToString("|") { """\b${Regex.escape(it.trim())}\b""" }
            ?.toRegex(RegexOption.IGNORE_CASE)

    fun startRun() {
        wouldTranscribe = 0
        feedsRead = 0
        feedsFailed = 0
    }

    /** False when no feed could be read. One feed down among several is in the log and the run report instead. */
    fun fetchingWorked(): Boolean {
        if (feedsFailed == 0 || feedsRead > 0) return true
        logger.error("None of the $feedsFailed feeds could be read")
        return false
    }

    fun processPodcast(
        podcast: PodcastConfig,
        dataDir: String,
    ) {
        logger.info("Processing ${podcast.name}")
        val feed = feedService.fetchFeed(podcast.url)

        if (feed == null) {
            logger.error("Could not fetch feed for ${podcast.name}")
            feedsFailed++
            report.forPodcast(podcast.name).feedFailed = true
            return
        }
        feedsRead++

        logger.debug("Downloaded ${podcast.url}")

        val podPath =
            if (config.dryRun) resolvePath(Path.of(dataDir), podcast.name) else createPath(Path.of(dataDir), podcast.name)
        val minDuration = podcast.minEpisodeDurationSeconds ?: config.minEpisodeDurationSeconds
        val prefixes = feedPrefixes(feed, podcast, minDuration)
        val examined = mutableSetOf<String>()

        // Decide first, then do: the doing pass needs the next item known before the
        // current one is decoded, so it can download it in the meantime.
        val plan = plan(feed, podcast, podPath, minDuration, examined)

        if (config.dryRun) {
            listDryRun(podcast, plan.pending)
        } else {
            transcribeAll(feed, podcast, plan.pending)
        }

        try {
            orphans.scanForOrphans(feed, podcast, podPath, prefixes, examined, plan.brokeEarly)
        } catch (error: Exception) {
            if (error is WordTimesMisplaced) throw error
            logger.error("Orphan recovery failed for ${podcast.name}", error)
        }
    }

    /** A feed entry that passed every filter and has no transcript yet. */
    private class PendingEpisode(
        val entry: SyndEntry,
        val episodeDirPath: Path,
        val mp3Info: Mp3Info,
    )

    private class Plan {
        val pending = mutableListOf<PendingEpisode>()
        var brokeEarly = false
    }

    private fun plan(
        feed: SyndFeed,
        podcast: PodcastConfig,
        podPath: Path,
        minDuration: Int,
        examined: MutableSet<String>,
    ): Plan {
        val plan = Plan()
        var consecutiveTranscribed = 0
        for (entry in feed.entries) {
            try {
                val skip = skipReason(entry, podcast, minDuration)
                if (skip != null) {
                    logSkip(skip, entry, minDuration)
                    report.countSkip(podcast.name, skip)
                    continue
                }

                val stablePrefix = EpisodeMetadata.episodeStablePrefix(entry)
                logger.debug("Processing $stablePrefix")
                // A feed that publishes one guid twice would otherwise get a directory and a decode per copy.
                if (!examined.add(stablePrefix)) {
                    logger.debug("Skipping ${entry.title}: the feed already listed this episode")
                    continue
                }

                val existingDir = existingEpisodeDir(podPath, stablePrefix)
                if (existingDir != null && Files.exists(existingDir.resolve(TRANSCRIPT_FILENAME))) {
                    consecutiveTranscribed++
                    if (consecutiveTranscribed >= config.skipAfterConsecutive) {
                        logger.debug(
                            "Found $consecutiveTranscribed consecutive transcribed episodes. Skipping to next podcast.",
                        )
                        plan.brokeEarly = true
                        break
                    }
                    continue
                }
                consecutiveTranscribed = 0

                // Not created yet: a run killed mid-way should leave one empty directory, not a feed's worth.
                val episodeDirPath = existingDir ?: podPath.resolve(escapeFilename(EpisodeMetadata.getEpisodeDirName(entry)))
                val mp3Info = EpisodeMetadata.getMp3Info(entry, paths.audioDirFor(episodeDirPath))
                if (mp3Info == null) {
                    logger.warn("${entry.title} has no mp3 link. Skipping")
                    report.forPodcast(podcast.name).failed++
                    continue
                }
                plan.pending += PendingEpisode(entry, episodeDirPath, mp3Info)
            } catch (error: Exception) {
                logger.error("Couldn't process episode entry: ${entry.title}", error)
                report.forPodcast(podcast.name).failed++
            }
        }
        return plan
    }

    private fun existingEpisodeDir(
        podPath: Path,
        stablePrefix: String,
    ): Path? =
        EpisodeMetadata.findExistingEpisodeDir(podPath, stablePrefix)
            ?: paths
                .audioDirFor(podPath)
                .takeIf { paths.separateAudio }
                ?.let { EpisodeMetadata.findExistingEpisodeDir(it, stablePrefix) }
                ?.let { podPath.resolve(it.fileName) }

    private fun listDryRun(
        podcast: PodcastConfig,
        pending: List<PendingEpisode>,
    ) {
        pending.forEach {
            logger.info("Would transcribe ${podcast.name}/${it.episodeDirPath.fileName}")
            if (diarizes) logger.info("Would diarize ${podcast.name}/${it.episodeDirPath.fileName}")
        }
        logger.info("${podcast.name}: would transcribe ${pending.size} episodes")
        wouldTranscribe += pending.size
    }

    /**
     * Downloads one episode ahead so the GPU does not idle between downloads. Only one
     * ahead, so a failed run leaves at most one extra audio file on disk.
     */
    private fun transcribeAll(
        feed: SyndFeed,
        podcast: PodcastConfig,
        pending: List<PendingEpisode>,
    ) {
        val prefetcher = Executors.newSingleThreadExecutor { Thread(it, "prefetch").apply { isDaemon = true } }
        var next: Future<Boolean>? = null
        val counts = report.forPodcast(podcast.name)

        try {
            for ((index, episode) in pending.withIndex()) {
                val current = next ?: submitDownload(prefetcher, episode)
                // Queued behind the current download on the single thread, so it runs during the decode.
                next = pending.getOrNull(index + 1)?.let { submitDownload(prefetcher, it) }
                transcribeDownloaded(feed, podcast, episode, current, counts)
            }
        } finally {
            prefetcher.shutdownNow()
        }
    }

    private fun transcribeDownloaded(
        feed: SyndFeed,
        podcast: PodcastConfig,
        episode: PendingEpisode,
        download: Future<Boolean>,
        counts: RunReport.Counts,
    ) {
        val entry = episode.entry
        try {
            if (!download.get()) {
                logger.warn("Could not download audio for ${entry.title}. Skipping")
                counts.failed++
                return
            }
            if (Files.exists(episode.episodeDirPath.resolve(TRANSCRIPT_FILENAME))) {
                logger.debug("${entry.title} was transcribed while this run was busy; skipping")
                return
            }
            val scored =
                decoder.transcribeEpisode(
                    episode.mp3Info.filePath,
                    episode.episodeDirPath,
                    podcast,
                    entry.title ?: episode.episodeDirPath.fileName.toString(),
                )
            when (writeEpisodeJson(feed, entry, episode.mp3Info, episode.episodeDirPath, podcast.collections, scored)) {
                Written.WRITTEN -> {
                    counts.transcribed++
                    paths.dropLegacyFiles(episode.episodeDirPath)
                    diarization.diarizeDecoded(podcast, episode.episodeDirPath)
                }
                Written.BY_ANOTHER_RUN -> logger.debug("${entry.title} was transcribed by another run while this one decoded it")
                Written.NOT_WRITTEN -> counts.failed++
            }
        } catch (error: Exception) {
            // An Error on the prefetch thread arrives wrapped, and must still end the run.
            val cause = (error as? ExecutionException)?.cause ?: error
            if (cause is Error) throw cause
            if (cause is WordTimesMisplaced) {
                counts.failed++
                throw cause
            }
            logger.error("Couldn't process episode entry: ${entry.title}", cause)
            counts.failed++
        }
    }

    private fun submitDownload(
        prefetcher: ExecutorService,
        episode: PendingEpisode,
    ): Future<Boolean> = prefetcher.submit(Callable { feedService.downloadAudio(episode.mp3Info.url, episode.mp3Info.filePath) })

    /** The first filter an entry trips, in the order the pipeline has always applied them. */
    private fun skipReason(
        entry: SyndEntry,
        podcast: PodcastConfig,
        minDuration: Int,
    ): SkipReason? {
        val title = entry.title ?: return SkipReason.NO_TITLE

        if (podcast.excludes.any { exclude -> exclude.lowercase() in title.lowercase() }) {
            return SkipReason.PODCAST_EXCLUDE
        }
        if (excludeKeywordRegex?.containsMatchIn(title) == true) return SkipReason.GLOBAL_KEYWORD

        // A feed that omits itunes:duration must not be filtered out on a guess.
        val duration = EpisodeMetadata.parseDuration(entry.getModule(ITunes.URI) as? EntryInformation)
        if (duration != null && duration < minDuration) return SkipReason.TOO_SHORT

        if (entry.uri.isNullOrBlank()) return SkipReason.NO_GUID
        if (EpisodeMetadata.findAudioLink(entry) == null) return SkipReason.NO_AUDIO
        return null
    }

    private fun logSkip(
        reason: SkipReason,
        entry: SyndEntry,
        minDuration: Int,
    ) {
        val title = entry.title
        when (reason) {
            SkipReason.NO_TITLE -> Unit
            SkipReason.PODCAST_EXCLUDE -> logger.debug("Skipping podcast entry because of excludes match")
            SkipReason.GLOBAL_KEYWORD -> logger.debug("Skipping $title because of a global keyword match")
            SkipReason.TOO_SHORT -> {
                val duration = EpisodeMetadata.parseDuration(entry.getModule(ITunes.URI) as? EntryInformation)
                logger.debug("Skipping $title because it is ${duration}s, under the ${minDuration}s minimum")
            }
            SkipReason.NO_GUID -> logger.warn("$title has no GUID. Skipping")
            SkipReason.NO_AUDIO -> logger.warn("$title has no mp3 link. Skipping")
        }
    }

    /** Everything the orphan scan needs to know about a feed, derived without touching the disk. */
    private fun feedPrefixes(
        feed: SyndFeed,
        podcast: PodcastConfig,
        minDuration: Int,
    ): FeedPrefixes {
        val all = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        val eligible = mutableSetOf<String>()

        for (entry in feed.entries) {
            if (entry.uri.isNullOrBlank()) continue
            val prefix = EpisodeMetadata.episodeStablePrefix(entry)
            all += prefix
            ids += EpisodeMetadata.episodeId(entry)
            val evaluated =
                try {
                    skipReason(entry, podcast, minDuration)
                } catch (error: Exception) {
                    logger.debug("Could not evaluate ${entry.title} for eligibility", error)
                    SkipReason.NO_AUDIO
                }
            if (evaluated == null) eligible += prefix
        }
        return FeedPrefixes(all, ids, eligible)
    }

    private fun writeEpisodeJson(
        feed: SyndFeed,
        entry: SyndEntry,
        mp3Info: Mp3Info,
        episodeDirPath: Path,
        collections: List<String>,
        scored: ScoredTranscription,
    ): Written {
        val transcription = scored.transcription
        if (Files.exists(episodeDirPath.resolve(TRANSCRIPT_FILENAME))) return Written.BY_ANOTHER_RUN
        if (transcription.isEmpty) {
            logger.warn("Transcription for ${entry.title} came back empty; not writing transcript.json")
            return Written.NOT_WRITTEN
        }

        val episodeDict =
            EpisodeMetadata.buildEpisodeDict(
                feed,
                entry,
                transcription.vtt,
                collections,
                scored.quality,
                mp3Info.filePath,
            ) ?: return Written.NOT_WRITTEN

        val title = entry.title ?: episodeDirPath.fileName.toString()
        if (Files.exists(episodeDirPath.resolve(TRANSCRIPT_FILENAME))) return Written.BY_ANOTHER_RUN
        return if (artifacts.writeTranscriptArtifacts(
                episodeDirPath,
                title,
                transcription,
                episodeDict,
            )
        ) {
            Written.WRITTEN
        } else {
            Written.NOT_WRITTEN
        }
    }

    private enum class Written { WRITTEN, BY_ANOTHER_RUN, NOT_WRITTEN }

    companion object {
        private val logger = LoggerFactory.getLogger(FeedProcessor::class.java)
    }
}

internal enum class SkipReason { NO_TITLE, PODCAST_EXCLUDE, GLOBAL_KEYWORD, TOO_SHORT, NO_GUID, NO_AUDIO }

/**
 * Feed membership, by slug prefix and by id. Derived without touching the disk, so the
 * orphan scan can classify most directories from their names alone.
 */
internal data class FeedPrefixes(
    /** Every entry with a GUID, filtered-out ones included -- an excluded episode is still live. */
    val all: Set<String>,
    /** Ids without their dates, so a re-dated episode is not mistaken for an orphan. */
    val ids: Set<String>,
    val eligible: Set<String>,
)
