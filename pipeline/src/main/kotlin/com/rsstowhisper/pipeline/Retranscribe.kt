package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.name

/** What a request does to each of its targets, with the words the log uses for it. */
sealed class RetranscribeMode(
    val verb: String,
    val verbInProgress: String,
    val verbDone: String,
) {
    data object Retranscribe : RetranscribeMode("re-transcribe", "Re-transcribing", "Re-transcribed")

    /**
     * Moves words and cues that whisper timed before their speech to where VAD hears it. [diarizeFirst] writes each
     * target's speaker turns first, so the retime can tell a line traded between voices from a loop.
     */
    data class Retime(
        val diarizeFirst: Boolean = false,
    ) : RetranscribeMode("retime", "Retiming", "Retimed")

    data object Diarize : RetranscribeMode("diarize", "Diarizing", "Diarized")

    /** Matches each target's voice prints to the named voices, and writes who its speakers are. */
    data object NameSpeakers : RetranscribeMode("name the speakers of", "Naming the speakers of", "Named the speakers of")

    val diarizes: Boolean get() = this == Diarize || (this is Retime && diarizeFirst)

    /** Diarizing and naming alone write nothing into a transcript.json and words.jsonl.gz pair. */
    val writesPair: Boolean get() = this == Retranscribe || this is Retime
}

/**
 * Which episodes a run works on, and what it does to each.
 *
 * Any non-empty selection puts the run in re-transcription mode, where no feed
 * is fetched at all: the targets are already on disk and the feed has nothing
 * left to say about them.
 */
data class RetranscribeRequest(
    /** `<podcast dir>/<episode dir>`, relative to the data directory. */
    val paths: List<String> = emptyList(),
    /** The `<hex8>` in an episode directory name, which is also its `_id`. */
    val ids: List<String> = emptyList(),
    /** Every episode whose recorded `episode_quality.flags` is non-empty. */
    val flagged: Boolean = false,
    /** Caps the flagged scan, which can select hundreds on a first run. 0 means no limit. */
    val limit: Int = 0,
    /**
     * Keep the new decode whatever it scores. Only meaningful for explicitly
     * named targets: naming an episode is a statement of intent the score
     * cannot see, and the reason for redoing it -- a language fix, a corrected
     * prompt, a model change -- is invisible to a flag count.
     */
    val force: Boolean = false,
    val mode: RetranscribeMode = RetranscribeMode.Retranscribe,
) {
    val isRequested: Boolean get() = paths.isNotEmpty() || ids.isNotEmpty() || flagged

    companion object {
        private val ID = Regex("[0-9a-fA-F]{8}")

        /**
         * One target per line, as `<podcast dir>/<episode dir>` or a bare id.
         * Blank lines and `#` comments are skipped, and anything after a tab
         * is ignored, so the output of `verify` and `list-defects` can be fed straight back in.
         */
        fun parseList(lines: List<String>): Pair<List<String>, List<String>> =
            splitTargets(
                lines
                    .map { it.substringBefore('\t').trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") },
            )

        /** The `<podcast dir>/<episode dir>` paths among [targets], then the ids. */
        fun splitTargets(targets: List<String>): Pair<List<String>, List<String>> {
            val (ids, paths) = targets.partition { isId(it) }
            return paths to ids
        }

        fun isId(target: String): Boolean = ID.matches(target)
    }
}

/**
 * Finds the episode directories a [RetranscribeRequest] names.
 *
 * Separate from the decoding so the selection -- the part with the directory
 * walking and the edge cases -- can be tested without a whisper server.
 */
internal object RetranscribeTargets {
    private val logger = LoggerFactory.getLogger(RetranscribeTargets::class.java)
    private val mapper = ObjectMapper()

    fun find(
        dataDir: Path,
        request: RetranscribeRequest,
    ): List<Path> {
        // Ordered and de-duplicated: naming an episode by both path and id
        // should decode it once, not twice.
        val targets = LinkedHashSet<Path>()

        for (relative in request.paths) {
            val path = dataDir.resolve(relative)
            if (!Files.isDirectory(path)) {
                logger.error("No episode directory at $relative")
                continue
            }
            targets.add(path)
        }

        if (request.ids.isNotEmpty()) targets.addAll(findByIds(dataDir, request.ids))
        if (request.flagged) targets.addAll(findFlagged(dataDir, request.limit))

        return targets.toList()
    }

    private fun findByIds(
        dataDir: Path,
        ids: List<String>,
    ): List<Path> {
        val wanted = ids.map { it.lowercase() }.toSet()
        val found = mutableMapOf<String, Path>()

        for (episodeDir in episodeDirs(dataDir)) {
            val id = EpisodeDirName.parse(episodeDir.name)?.episodeId ?: continue
            if (id !in wanted) continue
            // The id is part of a path, not a unique key: the same guid can
            // appear under two podcasts. Redo every copy rather than guessing.
            found.putIfAbsent("$id:${episodeDir.parent.name}", episodeDir)
        }

        val missing = wanted - found.values.mapNotNull { EpisodeDirName.parse(it.name)?.episodeId }.toSet()
        missing.forEach { logger.error("No episode directory found for id $it") }
        return found.values.toList()
    }

    /**
     * Reads every `transcript.json` under the data directory. Slow on a network
     * volume, which is why it is opt-in and why `--limit` exists.
     *
     * Least-recently-attempted first, so the limit is a rolling window rather
     * than a fixed prefix. An episode whose flags cannot clear -- bad audio, a
     * music-heavy show -- would otherwise sit at the front of the sorted list
     * forever and starve everything behind it.
     */
    private fun findFlagged(
        dataDir: Path,
        limit: Int,
    ): List<Path> {
        val flagged = mutableListOf<Path>()

        for (episodeDir in episodeDirs(dataDir)) {
            val transcript = episodeDir.resolve(PodcastPipeline.TRANSCRIPT_FILENAME)
            if (!Files.exists(transcript)) continue
            val flags =
                try {
                    mapper
                        .readTree(Files.readString(transcript))
                        .path("episode_quality")
                        .path("flags")
                } catch (error: Exception) {
                    logger.warn("Could not read ${episodeDir.name} while scanning for flagged episodes", error)
                    continue
                }
            // Absent for anything transcribed before the quality gate existed;
            // unscored is not the same as flagged, so it is left alone.
            if (flags.isArray && !flags.isEmpty) flagged.add(episodeDir)
        }

        // Never attempted sorts first; the name breaks ties so a run with the
        // same corpus picks the same episodes, which shuffling would not.
        //
        // Read once each, not inside the comparator: that is one open per
        // episode rather than one per comparison, on a scan already slow enough
        // to need a limit -- and a key that cannot change underneath the sort
        // while another instance is writing markers to the same directory.
        val ordered =
            flagged
                .map { it to lastAttempted(it) }
                .sortedWith(
                    compareBy<Pair<Path, Instant?>, Instant?>(nullsFirst()) { it.second }
                        .thenBy { it.first.name },
                ).map { it.first }

        logger.info("Found ${ordered.size} flagged episodes")
        return if (limit > 0) ordered.take(limit) else ordered
    }

    private fun lastAttempted(episodeDir: Path): Instant? {
        val marker = episodeDir.resolve(PodcastPipeline.RETRANSCRIBE_ATTEMPTED_FILENAME)
        return try {
            Instant.parse(Files.readString(marker).trim())
        } catch (error: Exception) {
            // Absent is the common case. Unreadable or malformed is treated the
            // same way: never attempted, so it goes to the front rather than
            // being skipped for a marker nobody can read.
            null
        }
    }

    /** Every `<data dir>/<podcast>/<episode>` directory, in a stable order. [strict] throws on a directory it cannot list. */
    internal fun episodeDirs(
        dataDir: Path,
        strict: Boolean = false,
    ): List<Path> =
        listDirectories(dataDir, strict)
            // logs/ sits beside the podcast directories and holds no episodes.
            .filter { it.name != "logs" }
            .flatMap { listDirectories(it, strict) }

    private fun listDirectories(
        path: Path,
        strict: Boolean,
    ): List<Path> =
        try {
            Files.list(path).use { stream ->
                stream.filter { Files.isDirectory(it) }.toList().sortedBy { it.name }
            }
        } catch (error: Exception) {
            if (strict) throw error
            logger.error("Could not list $path", error)
            emptyList()
        }
}
