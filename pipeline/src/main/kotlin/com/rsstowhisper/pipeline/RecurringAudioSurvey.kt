package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.rsstowhisper.external.Fingerprint
import com.rsstowhisper.external.Fingerprinter
import com.rsstowhisper.external.Fingerprinter.Companion.HOP
import com.rsstowhisper.external.Word
import com.rsstowhisper.writeWhole
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** Writes a folder listing one show's recurring sounds, to listen to and name. */
internal class RecurringAudioSurvey(
    private val fingerprinter: Fingerprinter,
    private val threads: Int,
    private val readWords: (Path) -> List<Word>,
) {
    class Episode(
        val name: String,
        val dataDir: Path,
        val audio: Path,
    )

    /** An episode whose audio was fingerprinted, and how long that audio is. */
    private class FingerprintedEpisode(
        val episode: Episode,
        val fingerprint: IntArray,
    ) {
        // fpcalc's DURATION is a bit-rate estimate, far out for some VBR files; the values cover what it decoded.
        val seconds = fingerprint.size * HOP
    }

    private class Candidate(
        val id: Int,
        val cluster: RecurringAudio.Cluster,
        /** What the transcript says at each of the cluster's occurrences, in order. */
        val transcriptTexts: List<String>,
    )

    /** True when every episode was fingerprinted. The folder is written even when some were not. */
    fun write(
        episodes: List<Episode>,
        outputDir: Path,
    ): Boolean {
        val results = fingerprintAll(episodes)
        val failed = results.count { it.isFailure }
        results.mapNotNull { it.exceptionOrNull() }.forEach { logger.warn(it.message) }
        val fingerprinted =
            episodes.zip(results).mapNotNull { (episode, fingerprint) ->
                fingerprint.getOrNull()?.let { FingerprintedEpisode(episode, it.values) }
            }
        logger.info("Fingerprinted ${fingerprinted.size} of ${episodes.size} episodes; comparing them")
        val clusters =
            RecurringAudio
                .discover(fingerprinted.map { it.episode.name to it.fingerprint })
                .filter { it.episodes >= maxOf(MIN_EPISODES, (MIN_SHARE * fingerprinted.size).toInt()) }
        val fingerprintedByName = fingerprinted.associateBy { it.episode.name }
        Files.createDirectories(outputDir)
        val candidates = candidatesWithTexts(clusters, fingerprintedByName)
        val tsv = StringBuilder(TSV_COLUMNS.joinToString("\t") { it.name }).append('\n')
        candidates.forEach { candidate ->
            val row = TsvRow(candidate, fingerprintedByName, fingerprinted.size)
            tsv.append(TSV_COLUMNS.joinToString("\t") { it.value(row).toString() }).append('\n')
        }
        writeWhole(outputDir.resolve("candidates.tsv"), tsv.toString())
        writeWhole(
            outputDir.resolve("candidates.json"),
            ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(
                mapOf("hop" to HOP, "episodes" to fingerprinted.size, "candidates" to candidates.map { jsonRow(it) }),
            ),
        )
        logger.info("${clusters.size} recurring sounds in ${fingerprinted.size} episodes; written to $outputDir")
        return failed == 0
    }

    private fun fingerprintAll(episodes: List<Episode>): List<Result<Fingerprint>> {
        val pool = Executors.newFixedThreadPool(threads)
        return try {
            episodes
                .map { episode -> pool.submit(Callable { runCatching { fingerprinter.fingerprint(episode.audio) } }) }
                .map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun candidatesWithTexts(
        clusters: List<RecurringAudio.Cluster>,
        fingerprintedByName: Map<String, FingerprintedEpisode>,
    ): List<Candidate> {
        val wordsByEpisode = HashMap<String, List<Word>>()

        fun textDuring(occurrence: RecurringAudio.Occurrence): String {
            val episodeWords =
                wordsByEpisode.getOrPut(occurrence.episode) { wordsOrEmpty(fingerprintedByName.getValue(occurrence.episode).episode) }
            val span = occurrence.window
            return episodeWords.filter { it.start >= span.start && it.start < span.end }.joinToString("") { it.text }.trim()
        }
        return clusters.mapIndexed { index, cluster -> Candidate(index + 1, cluster, cluster.occurrences.map(::textDuring)) }
    }

    private fun wordsOrEmpty(episode: Episode): List<Word> =
        try {
            readWords(episode.dataDir)
        } catch (_: NoSuchFileException) {
            // An episode decoded without word times has no words file.
            emptyList()
        } catch (error: IOException) {
            logger.warn("Could not read the words of ${episode.name} (${error.message}); its sounds are listed without their words")
            emptyList()
        }

    /** What one line of candidates.tsv is built from. */
    private class TsvRow(
        val candidate: Candidate,
        fingerprintedByName: Map<String, FingerprintedEpisode>,
        val fingerprintedCount: Int,
    ) {
        val cluster = candidate.cluster
        val normalisedTexts = candidate.transcriptTexts.map(::normalised)
        val spokenTexts = normalisedTexts.filter { it.isNotEmpty() }
        val secondsFromEnd = cluster.occurrences.map { fingerprintedByName.getValue(it.episode).seconds - it.window.end }

        /** The text most occurrences share when case and punctuation are ignored, written as the transcript has it. */
        fun commonText(): String {
            val commonest =
                spokenTexts
                    .groupingBy { it }
                    .eachCount()
                    .maxByOrNull { it.value }
                    ?.key
                    .orEmpty()
            return candidate.transcriptTexts.firstOrNull { normalised(it) == commonest }.orEmpty()
        }

        /** Three occurrences spread across the episodes, to listen to. */
        fun examples(): List<RecurringAudio.Occurrence> {
            val onePerEpisode = cluster.occurrences.distinctBy { it.episode }
            return onePerEpisode.filterIndexed { i, _ -> i % maxOf(1, onePerEpisode.size / 3) == 0 }.take(3)
        }
    }

    private class TsvColumn(
        val name: String,
        val value: (TsvRow) -> Any,
    )

    private fun jsonRow(candidate: Candidate): Map<String, Any?> {
        val cluster = candidate.cluster
        val representative = cluster.representative
        return mapOf(
            "candidate" to candidate.id,
            "episodes" to cluster.episodes,
            "ber" to cluster.ber,
            "representative" to
                mapOf("episode" to representative.episode, "from" to representative.window.start, "to" to representative.window.end),
            "occurrences" to
                cluster.occurrences.zip(candidate.transcriptTexts).map { (occurrence, text) ->
                    mapOf(
                        "episode" to occurrence.episode,
                        "from" to occurrence.window.start,
                        "to" to occurrence.window.end,
                        "said" to text,
                    )
                },
        )
    }

    companion object {
        private val logger = LoggerFactory.getLogger(RecurringAudioSurvey::class.java)
        private const val MIN_EPISODES = 3
        private const val MIN_SHARE = 0.05
        private const val MAX_TEXT_LENGTH = 120

        private fun normalised(text: String) =
            text
                .lowercase()
                .filter { it.isLetter() || it == ' ' }
                .trim()
                .replace(Regex(" +"), " ")

        private fun median(values: List<Double>) = values.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }

        private fun twoDecimals(value: Double) = String.format(Locale.ROOT, "%.2f", value)

        private val TSV_COLUMNS =
            listOf(
                TsvColumn("candidate") { it.candidate.id },
                TsvColumn("episodes") { it.cluster.episodes },
                TsvColumn("share") { twoDecimals(it.cluster.episodes.toDouble() / it.fingerprintedCount) },
                TsvColumn("median_start_s") { row -> twoDecimals(median(row.cluster.occurrences.map { it.window.start })) },
                TsvColumn("median_from_end_s") { twoDecimals(median(it.secondsFromEnd)) },
                TsvColumn("duration_s") { row -> twoDecimals(median(row.cluster.occurrences.map { it.window.end - it.window.start })) },
                TsvColumn("mean_ber") { twoDecimals(it.cluster.ber) },
                TsvColumn("transcript_says") { it.commonText().take(MAX_TEXT_LENGTH).replace('\t', ' ') },
                TsvColumn("no_words") { row -> row.normalisedTexts.count { it.isEmpty() } },
                TsvColumn("distinct_texts") { it.spokenTexts.distinct().size },
                TsvColumn("source_episode") { it.cluster.representative.episode },
                TsvColumn("source_from") { twoDecimals(it.cluster.representative.window.start) },
                TsvColumn("source_to") { twoDecimals(it.cluster.representative.window.end) },
                TsvColumn("examples") { row -> row.examples().joinToString(" ") { "${it.episode}@${twoDecimals(it.window.start)}" } },
            )
    }
}
