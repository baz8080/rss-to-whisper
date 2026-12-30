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
    private val words: (Path) -> List<Word>,
) {
    class Episode(
        val name: String,
        val dataDir: Path,
        val audio: Path,
    )

    /** An episode whose audio was fingerprinted, and how long that audio is. */
    private class Heard(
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
        val said: List<String>,
    )

    fun write(
        episodes: List<Episode>,
        out: Path,
    ): Boolean {
        val fingerprints = fingerprintAll(episodes)
        val failed = fingerprints.count { it.isFailure }
        fingerprints.mapNotNull { it.exceptionOrNull() }.forEach { logger.warn(it.message) }
        val heard =
            episodes.zip(fingerprints).mapNotNull { (episode, fingerprint) -> fingerprint.getOrNull()?.let { Heard(episode, it.values) } }
        logger.info("Fingerprinted ${heard.size} of ${episodes.size} episodes; comparing them")
        val clusters =
            RecurringAudio
                .discover(heard.map { it.episode.name to it.fingerprint })
                .filter { it.episodes >= maxOf(MIN_EPISODES, (MIN_SHARE * heard.size).toInt()) }
        val byName = heard.associateBy { it.episode.name }
        Files.createDirectories(out)
        val candidates = candidates(clusters, byName)
        val tsv = StringBuilder(TSV_HEADER).append('\n')
        candidates.forEach { tsv.append(tsvRow(it, byName, heard.size)).append('\n') }
        writeWhole(out.resolve("candidates.tsv"), tsv.toString())
        writeWhole(
            out.resolve("candidates.json"),
            ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(
                mapOf("hop" to HOP, "episodes" to heard.size, "candidates" to candidates.map { jsonRow(it) }),
            ),
        )
        logger.info("${clusters.size} recurring sounds in ${heard.size} episodes; written to $out")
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

    private fun candidates(
        clusters: List<RecurringAudio.Cluster>,
        byName: Map<String, Heard>,
    ): List<Candidate> {
        val spoken = HashMap<String, List<Word>>()

        fun said(occurrence: RecurringAudio.Occurrence): String {
            val episodeWords = spoken.getOrPut(occurrence.episode) { wordsOrEmpty(byName.getValue(occurrence.episode).episode) }
            val span = occurrence.window
            return episodeWords.filter { it.start >= span.start && it.start < span.end }.joinToString("") { it.text }.trim()
        }
        return clusters.mapIndexed { index, cluster -> Candidate(index + 1, cluster, cluster.occurrences.map(::said)) }
    }

    private fun wordsOrEmpty(episode: Episode): List<Word> =
        try {
            words(episode.dataDir)
        } catch (_: NoSuchFileException) {
            // An episode decoded without word times has no words file.
            emptyList()
        } catch (error: IOException) {
            logger.warn("Could not read the words of ${episode.name} (${error.message}); its sounds are listed without their words")
            emptyList()
        }

    private fun tsvRow(
        candidate: Candidate,
        byName: Map<String, Heard>,
        heardCount: Int,
    ): String {
        val cluster = candidate.cluster
        val texts = candidate.said.map(::normalised)
        val common =
            texts
                .filter { it.isNotEmpty() }
                .groupingBy { it }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key
                .orEmpty()
        val commonSaid = candidate.said.firstOrNull { normalised(it) == common }.orEmpty()
        val representative = cluster.representative.window
        val starts = cluster.occurrences.map { it.window.start }
        val fromEnd = cluster.occurrences.map { byName.getValue(it.episode).seconds - it.window.end }
        val lengths = cluster.occurrences.map { it.window.end - it.window.start }
        val examples =
            cluster.occurrences.distinctBy { it.episode }.let { all ->
                all.filterIndexed { i, _ -> i % maxOf(1, all.size / 3) == 0 }.take(3)
            }
        return listOf(
            candidate.id,
            cluster.episodes,
            fmt(cluster.episodes.toDouble() / heardCount),
            fmt(median(starts)),
            fmt(median(fromEnd)),
            fmt(median(lengths)),
            fmt(cluster.ber),
            commonSaid.take(TEXT_COLUMN).replace('\t', ' '),
            texts.count { it.isEmpty() },
            texts.filter { it.isNotEmpty() }.distinct().size,
            cluster.representative.episode,
            fmt(representative.start),
            fmt(representative.end),
            examples.joinToString(" ") { "${it.episode}@${fmt(it.window.start)}" },
        ).joinToString("\t")
    }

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
                cluster.occurrences.zip(candidate.said).map { (occurrence, text) ->
                    mapOf(
                        "episode" to occurrence.episode,
                        "from" to occurrence.window.start,
                        "to" to occurrence.window.end,
                        "said" to text,
                    )
                },
        )
    }

    private fun normalised(text: String) =
        text
            .lowercase()
            .filter { it.isLetter() || it == ' ' }
            .trim()
            .replace(Regex(" +"), " ")

    private fun median(values: List<Double>) = values.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }

    private fun fmt(value: Double) = String.format(Locale.ROOT, "%.2f", value)

    companion object {
        private val logger = LoggerFactory.getLogger(RecurringAudioSurvey::class.java)
        private const val MIN_EPISODES = 3
        private const val MIN_SHARE = 0.05
        private const val TEXT_COLUMN = 120
        private const val TSV_HEADER =
            "candidate\tepisodes\tshare\tmedian_start_s\tmedian_from_end_s\tduration_s\tmean_ber\t" +
                "transcript_says\tno_words\tdistinct_texts\tsource_episode\tsource_from\tsource_to\texamples"
    }
}
