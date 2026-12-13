package com.rsstowhisper.pipeline

import com.rometools.rome.feed.synd.SyndFeed
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.WordTimesMisplaced
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.AUDIO_FILENAME
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.RECOVERY_FAILED_FILENAME
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.TRANSCRIPT_FILENAME
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant

/** Episodes on disk that aged out of their feed before they were transcribed. */
internal class OrphanRecovery(
    private val config: AppConfig,
    private val paths: EpisodePaths,
    private val decoder: EpisodeDecoder,
    private val pairWriter: PairWriter,
    private val diarization: SpeakerDiarization,
    private val report: RunReport,
    private val diarizes: Boolean,
) {
    /** Spent across the whole run, not per podcast, so one show cannot use up the budget. */
    private var orphansRecovered = 0
    var wouldRecover = 0
        private set

    fun startRun() {
        orphansRecovered = 0
        wouldRecover = 0
    }

    /**
     * Transcribe episodes that were downloaded but never processed because their feed
     * entry aged out.
     *
     * Only directories whose slug prefix is absent from the feed are opened. Reading all
     * 17,500 of them costs minutes on a network volume; the ~650 that are absent cost
     * seconds, and everything else is classified from names the podcast directory listing
     * already returned.
     */
    fun scanForOrphans(
        feed: SyndFeed,
        podcast: PodcastConfig,
        podPath: Path,
        prefixes: FeedPrefixes,
        examined: Set<String>,
        brokeEarly: Boolean,
    ) {
        // A feed that parses but carries nothing would make every directory look orphaned.
        if (prefixes.all.isEmpty()) {
            logger.warn("${podcast.name}: feed returned no usable entries; skipping orphan recovery")
            return
        }

        val onDisk = listOnDisk(podcast, podPath) ?: return

        val byPrefix = onDisk.associateBy { it.stablePrefix }
        reportMissingFromDisk(podcast, prefixes, examined, byPrefix.keys)
        if (brokeEarly) reportShadowedByThreshold(podcast, podPath, prefixes, examined, byPrefix)

        val candidates = orphanCandidates(podcast, onDisk, prefixes)
        if (candidates.isEmpty()) return
        if (!config.recoverOrphans) {
            logger.info("${podcast.name}: ${candidates.size} directories are absent from the feed; recovery is off")
            return
        }

        recoverAll(feed, podcast, podPath, candidates)
    }

    /** The podcast's episode directories in both trees; null when there are none, or they cannot be listed. */
    private fun listOnDisk(
        podcast: PodcastConfig,
        podPath: Path,
    ): List<EpisodeDirName>? {
        // A dry run does not create it, and a podcast with no directory has nothing
        // orphaned -- listing it would only raise an error about its own absence.
        val podDirs = paths.episodeDirsFor(podPath).filter { Files.isDirectory(it) }
        if (podDirs.isEmpty()) return null

        return try {
            podDirs.flatMap { dir ->
                Files.newDirectoryStream(dir).use { stream ->
                    stream.mapNotNull { EpisodeDirName.parse(it.fileName.toString()) }
                }
            }.distinctBy { it.dirName }
        } catch (e: Exception) {
            logger.error("${podcast.name}: could not list $podPath", e)
            null
        }
    }

    private fun orphanCandidates(
        podcast: PodcastConfig,
        onDisk: List<EpisodeDirName>,
        prefixes: FeedPrefixes,
    ): List<EpisodeDirName> {
        val candidates = mutableListOf<EpisodeDirName>()
        for (parsed in onDisk) {
            if (parsed.stablePrefix in prefixes.all) continue
            if (parsed.episodeId in prefixes.ids) {
                logger.error(
                    "${podcast.name}: ${parsed.dirName} holds an episode the feed now publishes under a " +
                        "different date. Leaving it alone; the feed entry owns it now.",
                )
                continue
            }
            candidates += parsed
        }
        return candidates
    }

    private fun recoverAll(
        feed: SyndFeed,
        podcast: PodcastConfig,
        podPath: Path,
        candidates: List<EpisodeDirName>,
    ) {
        var recovered = 0
        var withoutAudio = 0
        var alreadyDone = 0
        var seen = 0

        // Newest first: the directory name leads with the publication date.
        val ordered = candidates.sortedByDescending { it.dirName }
        for (parsed in ordered) {
            // Tested before the readdir. Opening the rest of the backlog just to count it
            // costs seconds of network I/O per podcast, and the count is arithmetic.
            if (budgetSpent()) break
            seen++

            val episodeDirPath = podPath.resolve(parsed.dirName)
            val contents = contentsOf(episodeDirPath, parsed) ?: continue

            when {
                TRANSCRIPT_FILENAME in contents -> alreadyDone++
                RECOVERY_FAILED_FILENAME in contents -> {
                    alreadyDone++
                    logger.debug("Skipping ${parsed.dirName}: a previous recovery gave up on it")
                }
                AUDIO_FILENAME !in contents -> {
                    withoutAudio++
                    logger.debug("Cannot recover ${parsed.dirName}: no audio, and it is no longer in the feed")
                }
                !Files.exists(paths.audioFileFor(episodeDirPath)) -> {
                    withoutAudio++
                    logger.warn(
                        "Cannot recover ${parsed.dirName}: its $AUDIO_FILENAME is in the data directory, not under ${paths.audioRoot}",
                    )
                }
                else -> {
                    if (recovered == 0) {
                        val what = if (config.dryRun) "listing" else "recovering"
                        logger.info("${podcast.name}: $what episodes that are no longer in the feed")
                    }
                    if (recoverCounted(feed, podcast, episodeDirPath, parsed)) recovered++
                }
            }
        }

        logRecovery(podcast, candidates.size, ordered.size - seen, recovered, alreadyDone, withoutAudio)
    }

    private fun contentsOf(
        episodeDirPath: Path,
        parsed: EpisodeDirName,
    ): Set<String>? =
        try {
            paths.episodeDirsFor(episodeDirPath).flatMapTo(HashSet()) { dir ->
                try {
                    Files.newDirectoryStream(dir).use { s -> s.map { it.fileName.toString() } }
                } catch (_: NoSuchFileException) {
                    // Audio downloaded but never transcribed has no data-side directory.
                    emptyList()
                }
            }
        } catch (e: Exception) {
            logger.debug("Skipping ${parsed.dirName}: could not read it (${e.message})")
            null
        }

    private fun recoverCounted(
        feed: SyndFeed,
        podcast: PodcastConfig,
        episodeDirPath: Path,
        parsed: EpisodeDirName,
    ): Boolean =
        try {
            val done =
                if (config.dryRun) {
                    reportWouldRecover(podcast, episodeDirPath, parsed)
                } else {
                    recoverEpisode(feed, podcast, episodeDirPath, parsed)
                }
            if (done) {
                orphansRecovered++
                report.forPodcast(podcast.name).recovered++
            } else {
                report.forPodcast(podcast.name).failed++
            }
            done
        } catch (e: Exception) {
            if (e is WordTimesMisplaced) throw e
            logger.error("Couldn't recover ${parsed.dirName}", e)
            report.forPodcast(podcast.name).failed++
            false
        }

    private fun logRecovery(
        podcast: PodcastConfig,
        candidates: Int,
        pending: Int,
        recovered: Int,
        alreadyDone: Int,
        withoutAudio: Int,
    ) {
        if (withoutAudio > 0) {
            logger.warn("${podcast.name}: $withoutAudio directories have neither audio nor a transcript")
        }
        if (pending > 0) {
            logger.info("${podcast.name}: $pending left for a later run; the orphan recovery limit was reached")
        }
        logger.info(
            "${podcast.name}: $candidates directories absent from the feed " +
                "($recovered ${if (config.dryRun) "to recover" else "recovered"}, $alreadyDone already settled, " +
                "$withoutAudio without audio, $pending not examined)",
        )
    }

    private fun budgetSpent(): Boolean = config.orphanRecoveryLimit > 0 && orphansRecovered >= config.orphanRecoveryLimit

    /** An eligible entry with no directory at all, in the tail the skip threshold never reached. */
    private fun reportMissingFromDisk(
        podcast: PodcastConfig,
        prefixes: FeedPrefixes,
        examined: Set<String>,
        diskPrefixes: Set<String>,
    ) {
        val missing = prefixes.eligible - examined - diskPrefixes
        if (missing.isEmpty()) return
        logger.error(
            "${podcast.name}: ${missing.size} eligible feed entries have no directory and were never " +
                "reached, e.g. ${missing.sorted().take(5)}. Either the feed was rewritten or " +
                "skip_after_consecutive is hiding real work.",
        )
    }

    /**
     * Episodes still in the feed, still untranscribed, that the skip threshold walked past.
     * Not recovered -- the feed entry has the full metadata, so a run that reaches them
     * does a better job than recovery could.
     */
    private fun reportShadowedByThreshold(
        podcast: PodcastConfig,
        podPath: Path,
        prefixes: FeedPrefixes,
        examined: Set<String>,
        byPrefix: Map<String, EpisodeDirName>,
    ) {
        // Resolved through the listing the scan already has. findExistingEpisodeDir would
        // re-list the whole podcast directory for every prefix.
        val unprocessed =
            (prefixes.eligible - examined).filter { prefix ->
                val dirName = byPrefix[prefix]?.dirName ?: return@filter false
                !Files.exists(podPath.resolve(dirName).resolve(TRANSCRIPT_FILENAME))
            }
        if (unprocessed.isEmpty()) return
        logger.error(
            "${podcast.name}: ${unprocessed.size} episodes are in the feed and untranscribed but the skip " +
                "threshold stopped before them, e.g. ${unprocessed.sorted().take(5)}. " +
                "Raise skip_after_consecutive to reach them.",
        )
    }

    private fun reportWouldRecover(
        podcast: PodcastConfig,
        episodeDirPath: Path,
        parsed: EpisodeDirName,
    ): Boolean {
        if (!hasUsableAudio(episodeDirPath, parsed)) return false
        logger.info("Would recover ${podcast.name}/${parsed.dirName}")
        if (diarizes) logger.info("Would diarize ${podcast.name}/${parsed.dirName}")
        wouldRecover++
        return true
    }

    /** A zero-byte mp3 is a download that died. Recovery refuses it, so a dry run must not offer it. */
    private fun hasUsableAudio(
        episodeDirPath: Path,
        parsed: EpisodeDirName,
    ): Boolean {
        if (Files.size(paths.audioFileFor(episodeDirPath)) == 0L) {
            if (config.dryRun) {
                logger.warn("Cannot recover ${parsed.dirName}: its audio file is empty")
            } else {
                markRecoveryFailed(episodeDirPath, "its audio file is empty")
                logger.warn("Cannot recover ${parsed.dirName}: its audio file is empty; it will not be retried")
            }
            return false
        }
        return true
    }

    private fun recoverEpisode(
        feed: SyndFeed,
        podcast: PodcastConfig,
        episodeDirPath: Path,
        parsed: EpisodeDirName,
    ): Boolean {
        val audioPath = paths.audioFileFor(episodeDirPath)
        if (!hasUsableAudio(episodeDirPath, parsed)) return false

        logger.info("Recovering ${parsed.dirName}")
        val scored =
            try {
                decoder.transcribeEpisode(audioPath, episodeDirPath, podcast, parsed.dirName)
            } catch (e: Exception) {
                if (e is WordTimesMisplaced) throw e
                // No marker: a server that is down now may transcribe this fine tomorrow.
                logger.error("Could not transcribe ${parsed.dirName}", e)
                return false
            }
        val transcription = scored.transcription

        if (transcription.isEmpty) {
            markRecoveryFailed(episodeDirPath, "whisper returned no speech")
            logger.warn("Recovery of ${parsed.dirName} found no speech; it will not be retried")
            return false
        }

        val episodeDict =
            EpisodeMetadata.buildRecoveredEpisodeDict(
                feed = feed,
                parsed = parsed,
                transcript = transcription.vtt,
                durationSeconds = transcription.durationSeconds,
                collections = podcast.collections,
                quality = scored.quality,
                audioPath = audioPath,
            )
        if (episodeDict == null) {
            markRecoveryFailed(episodeDirPath, "its metadata could not be recovered")
            return false
        }

        // Counting an orphan recovered when nothing was written both misreports
        // the run and spends a slot of orphan_recovery_limit on it.
        if (!pairWriter.writeTranscriptArtifacts(episodeDirPath, parsed.title ?: parsed.dirName, transcription, episodeDict)) {
            // Another run's transcript settles it already; anything else would be decoded again on every run.
            if (!Files.exists(
                    episodeDirPath.resolve(TRANSCRIPT_FILENAME),
                )
            ) {
                markRecoveryFailed(episodeDirPath, "its transcript could not be written")
            }
            return false
        }
        paths.dropLegacyFiles(episodeDirPath)
        diarization.diarizeDecoded(podcast, episodeDirPath)
        return true
    }

    /**
     * An orphan that fails for a reason a retry will not fix would otherwise be re-uploaded to
     * whisper on every run forever -- it has no feed entry left whose download could fail and stop it.
     */
    private fun markRecoveryFailed(
        episodeDirPath: Path,
        reason: String,
    ) {
        try {
            Files.createDirectories(episodeDirPath)
            Files.writeString(
                episodeDirPath.resolve(RECOVERY_FAILED_FILENAME),
                "${Instant.now()} $reason\n",
            )
        } catch (e: Exception) {
            logger.error("Could not write the recovery marker in $episodeDirPath", e)
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(OrphanRecovery::class.java)
    }
}
