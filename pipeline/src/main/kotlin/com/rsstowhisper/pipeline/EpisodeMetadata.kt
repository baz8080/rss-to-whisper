package com.rsstowhisper.pipeline

import com.rometools.modules.itunes.EntryInformation
import com.rometools.modules.itunes.FeedInformation
import com.rometools.modules.itunes.ITunes
import com.rometools.rome.feed.synd.SyndEntry
import com.rometools.rome.feed.synd.SyndFeed
import com.rsstowhisper.audio.hasUsableTimes
import com.rsstowhisper.audio.readId3ChaptersOrNull
import com.rsstowhisper.audio.toSecondsMap
import com.rsstowhisper.escapeFilename
import com.rsstowhisper.feed.libsynAdMarkers
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.AUDIO_FILENAME
import com.rsstowhisper.timeToSeconds
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date

/** What an episode's transcript.json says about it, and the names its directory and audio take, from its feed entry. */
internal object EpisodeMetadata {
    private val logger = LoggerFactory.getLogger(EpisodeMetadata::class.java)
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd")

    private val AUDIO_MP3_TYPES = setOf("audio/mpeg", "audio/mp3")

    private fun formatDate(date: Date): String =
        date
            .toInstant()
            .atZone(ZoneOffset.UTC)
            .toLocalDate()
            .format(dateFormat)

    fun md5Hash8(value: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(value.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(8)
    }

    fun episodeId(entry: SyndEntry): String = md5Hash8(entry.uri!!)

    fun episodeStablePrefix(entry: SyndEntry): String {
        val date = if (entry.publishedDate != null) formatDate(entry.publishedDate) else "unknown-date"
        return "$date-${episodeId(entry)}"
    }

    /**
     * A directory name with no `-<hex8>-` component cannot be resolved back
     * to its audio: 97 episodes once stored one, and the keys pointed at
     * nothing until a repair pass derived them from disk. Nothing about the
     * construction below can produce that today, which is exactly why it is
     * worth asserting -- a silent recurrence costs a re-ingest to find.
     */
    fun getEpisodeDirName(entry: SyndEntry): String {
        // A title with no ASCII letters slugs to nothing and would lose the prefix's separator.
        val title = entry.title?.takeIf { escapeFilename(it).isNotEmpty() } ?: "unknown"
        val name = "${episodeStablePrefix(entry)}-$title"
        require(EpisodeDirName.matches(escapeFilename(name))) {
            "Episode directory name is missing its date-id prefix: $name"
        }
        return name
    }

    fun findExistingEpisodeDir(
        podPath: Path,
        stablePrefix: String,
    ): Path? =
        podPath
            .toFile()
            .listFiles()
            ?.firstOrNull { it.isDirectory && it.name.startsWith("$stablePrefix-") }
            ?.toPath()

    fun getMp3Info(
        entry: SyndEntry,
        episodePath: Path,
    ): Mp3Info? {
        val source = findAudioSource(entry) ?: return null
        val filePath = episodePath.resolve(AUDIO_FILENAME)

        return Mp3Info(
            url = source.url,
            filePath = filePath,
            length = source.length,
        )
    }

    fun buildEpisodeDict(
        feed: SyndFeed,
        entry: SyndEntry,
        transcript: String,
        collections: List<String>? = null,
        quality: QualityReport? = null,
        audioPath: Path? = null,
    ): Map<String, Any?>? {
        if (transcript.isEmpty()) return null

        val guid = entry.uri?.takeIf { it.isNotBlank() }
        if (guid == null) {
            logger.error("Skipping episode because it has no GUID")
            return null
        }

        val audioLink = findAudioLink(entry)
        if (audioLink == null) {
            logger.error("Skipping episode because it has no MP3")
            return null
        }

        return try {
            podcastFields(feed, collections) + entryFields(feed, entry, audioLink, transcript, quality, audioPath)
        } catch (error: Exception) {
            logger.error("Error getting podcast metadata", error)
            null
        }
    }

    private fun entryFields(
        feed: SyndFeed,
        entry: SyndEntry,
        audioLink: String,
        transcript: String,
        quality: QualityReport?,
        audioPath: Path?,
    ): Map<String, Any?> {
        val entryItunes = entry.getModule(ITunes.URI) as? EntryInformation

        return mapOf<String, Any?>(
            "_id" to episodeId(entry),
            "episode_title" to entry.title,
            "all_tags" to collectTags(feed, entry, entryItunes),
            "episode_published_on" to entry.publishedDate?.let { formatDate(it) },
            "episode_audio_link" to audioLink,
            "episode_web_link" to entry.link,
            "episode_image" to getEpisodeImage(entry, entryItunes),
            "episode_summary" to (entry.description?.value ?: entryItunes?.summary),
            "episode_subtitle" to entryItunes?.subtitle,
            "episode_authors" to
                entry.authors?.map {
                    it?.name
                },
            "episode_number" to entryItunes?.episode,
            "episode_season" to entryItunes?.season,
            "episode_type" to entryItunes?.episodeType,
            "episode_duration" to parseDuration(entryItunes),
            "episode_transcript" to transcript,
            "episode_chapters" to chapterMaps(audioPath),
            "episode_ad_markers" to adMarkerMaps(entry),
            "episode_quality" to quality?.toMap(),
        )
    }

    /** Null, not empty, when the audio could not be read: an empty list claims it carries none. */
    private fun chapterMaps(audioPath: Path?): List<Map<String, Any?>>? =
        audioPath
            ?.let(::readId3ChaptersOrNull)
            ?.filter { it.hasUsableTimes() }
            ?.map { it.toSecondsMap() }

    /**
     * Only the feed carries these, so only a live entry can supply them. `timestamp_publisher_s`
     * names its clock: it is the feed master's, not the downloaded file's.
     */
    private fun adMarkerMaps(entry: SyndEntry): List<Map<String, Any?>> =
        libsynAdMarkers(entry).map {
            mapOf(
                "type" to it.type,
                "count" to it.count,
                "timestamp_publisher_s" to it.timestampSeconds,
            )
        }

    /** The eight fields that are the same for every episode of one feed. */
    internal fun podcastFields(
        feed: SyndFeed,
        collections: List<String>?,
    ): Map<String, Any?> {
        val feedItunes = feed.getModule(ITunes.URI) as? FeedInformation
        return mapOf(
            "podcast_collections" to (collections ?: emptyList<String>()),
            "podcast_title" to feed.title,
            "podcast_link" to feed.link,
            "podcast_language" to feed.language,
            "podcast_copyright" to feed.copyright,
            "podcast_author" to (feed.author ?: feedItunes?.author),
            "podcast_image" to (feed.image?.url ?: feedItunes?.imageUri),
            "podcast_type" to feedItunes?.type,
        )
    }

    /**
     * The same shape as [buildEpisodeDict], for an episode whose feed entry is gone.
     *
     * The directory name carries the date, the id and a lossy title; the feed still
     * supplies everything about the podcast, and the audio file its own chapters.
     * Nothing else is recoverable, and every unrecoverable field is explicitly null --
     * an empty string would reach the web module's `!= null` guards and render a dead
     * link, and an empty list would claim the feed said there were no ad breaks.
     */
    internal fun buildRecoveredEpisodeDict(
        feed: SyndFeed,
        parsed: EpisodeDirName,
        transcript: String,
        durationSeconds: Int?,
        collections: List<String>? = null,
        quality: QualityReport? = null,
        audioPath: Path? = null,
    ): Map<String, Any?>? {
        if (transcript.isEmpty()) return null

        return try {
            podcastFields(feed, collections) +
                mapOf(
                    "_id" to parsed.episodeId,
                    "episode_title" to parsed.title,
                    "all_tags" to normaliseTags(feed.categories.orEmpty().map { it.name }),
                    "episode_published_on" to parsed.publishedOn,
                    "episode_audio_link" to null,
                    "episode_web_link" to null,
                    "episode_image" to null,
                    "episode_summary" to null,
                    "episode_subtitle" to null,
                    "episode_authors" to null,
                    "episode_number" to null,
                    "episode_season" to null,
                    "episode_type" to null,
                    "episode_duration" to durationSeconds,
                    "episode_transcript" to transcript,
                    "episode_chapters" to chapterMaps(audioPath),
                    "episode_ad_markers" to null,
                    "episode_metadata_recovered" to true,
                    "episode_quality" to quality?.toMap(),
                )
        } catch (error: Exception) {
            logger.error("Error recovering metadata for ${parsed.dirName}", error)
            null
        }
    }

    private data class AudioSource(
        val url: String,
        val length: Long,
    )

    // Single source of truth for locating an episode's audio, in strict
    // preference order: mp3 enclosure, then mp3-typed link, then a link that
    // declares itself an enclosure without saying what it is. Keeping one
    // predicate means findAudioLink and getMp3Info can never disagree about
    // whether an episode has audio.
    //
    // The last fallback is deliberately limited to *untyped* links. A link
    // that says rel="enclosure" type="video/mp4" is telling us it is not
    // audio; downloading it as audio.mp3 would leave a file whisper cannot
    // decode on disk, and since the file's presence is what marks a download
    // as done, every later run would re-upload and re-transcribe it forever.
    private fun findAudioSource(entry: SyndEntry): AudioSource? {
        entry.enclosures
            .firstOrNull { it.type in AUDIO_MP3_TYPES }
            ?.let { return AudioSource(it.url, it.length) }

        val links = entry.links.orEmpty()
        val link =
            links.firstOrNull { it.type in AUDIO_MP3_TYPES }
                ?: links.firstOrNull { it.rel == "enclosure" && it.type.isNullOrBlank() }

        return link?.let { AudioSource(it.href, it.length) }
    }

    internal fun findAudioLink(entry: SyndEntry): String? = findAudioSource(entry)?.url

    private fun collectTags(
        feed: SyndFeed,
        entry: SyndEntry,
        entryItunes: EntryInformation?,
    ): List<String> {
        val tags = mutableListOf<String>()
        feed.categories?.forEach { tags.add(it.name) }
        entryItunes?.keywords?.forEach { tags.add(it) }
        entry.categories?.forEach { tags.add(it.name) }
        return normaliseTags(tags)
    }

    private fun normaliseTags(raw: List<String>): List<String> = raw.map { it.trim().lowercase() }.distinct().filter { it.length > 2 }

    private fun getEpisodeImage(
        entry: SyndEntry,
        entryItunes: EntryInformation?,
    ): String? =
        entryItunes?.imageUri
            ?: entry.foreignMarkup?.find { it.name == "image" }?.getAttributeValue("href")

    internal fun parseDuration(entryItunes: EntryInformation?): Int? =
        entryItunes?.duration?.let { duration ->
            val millis = duration.milliseconds
            if (millis > 0) {
                (millis / 1000).toInt()
            } else {
                val durationText = duration.toString()
                if (":" in durationText) timeToSeconds(durationText) else null
            }
        }
}

data class Mp3Info(
    val url: String,
    val filePath: Path,
    val length: Long,
)
