package com.rsstowhisper.external

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * One word, with the times whisper.cpp already computed for it.
 *
 * @param segment index of the cue this word came from, so the sidecar can be
 *   joined back to the WebVTT without re-aligning the two.
 * @param probability the decoder's own confidence. A run of low values is a
 *   far better hallucination signal than anything derivable from the text.
 */
data class Word(
    val text: String,
    val start: Double,
    val end: Double,
    val probability: Double,
    val segment: Int,
)

/**
 * One cue, as the segment it was rendered from rather than as re-parsed VTT.
 *
 * Kept so anything scoring a transcript works from the numbers the decode
 * produced. Re-parsing the rendered VTT would round every time to a
 * millisecond and re-derive boundaries this already knows.
 */
data class Cue(
    val start: Double,
    val end: Double,
    val text: String,
)

/**
 * A parsed `verbose_json` response.
 *
 * The server can return WebVTT directly, and did until now. It is derived here
 * instead because the two artifacts must describe the same decode: whisper is
 * not deterministic across runs, so asking for both formats would mean two
 * decodes whose cues and words could disagree in ways nothing downstream could
 * detect. One request, one parse, two files written from it.
 */
data class WhisperTranscription(
    val vtt: String,
    val words: List<Word>,
    val lastCueEnd: Double? = null,
    val cues: List<Cue> = emptyList(),
    /** Stamped on every word line and into transcript.json by the one writer of the pair. */
    val run: WhisperRun? = null,
) {
    val isEmpty: Boolean get() = vtt.isBlank() || vtt.trim() == VTT_HEADER

    /**
     * Where the decoded speech ends, in whole seconds. Not the file's duration --
     * it undershoots trailing silence -- but the feed carries no duration for an
     * episode that has aged out of it, and null drops the episode out of the web
     * module's duration filters entirely.
     */
    val durationSeconds: Int?
        get() =
            listOfNotNull(words.lastOrNull()?.end, lastCueEnd)
                .filter { it.isFinite() && it > 0 }
                .maxOrNull()
                ?.toInt()

    /**
     * Share of cues whose words fall outside the cue's own time range. A server
     * applying VAD leaves the words in VAD-compressed time while the cues are
     * remapped to real time, so nearly every cue misses; no pair in the corpus
     * decoded without VAD misses on any.
     */
    val misplacedWordShare: Double
        get() {
            val bySegment = words.groupBy { it.segment }
            var checked = 0
            var misplaced = 0
            for ((segment, segmentWords) in bySegment) {
                val cue = cues.getOrNull(segment) ?: continue
                checked++
                if (!wordsFitCue(cue.start, cue.end, segmentWords.first().start, segmentWords.last().end)) misplaced++
            }
            return if (checked == 0) 0.0 else misplaced.toDouble() / checked
        }

    /** The same decode [seconds] later: a clip's times count from the clip's start. */
    fun shifted(seconds: Double): WhisperTranscription =
        of(
            cues.map { it.copy(start = it.start + seconds, end = it.end + seconds) },
            words.map { it.copy(start = it.start + seconds, end = it.end + seconds) },
            run,
        )

    /** Newline-delimited JSON, gzipped. ~274 KB per episode before compression. */
    fun writeWords(path: Path) {
        val mapper = ObjectMapper()
        Files.newOutputStream(path).use { raw ->
            GZIPOutputStream(raw).use { gz ->
                BufferedWriter(OutputStreamWriter(gz, StandardCharsets.UTF_8)).use { out ->
                    words.forEach { word ->
                        val node = mapper.createObjectNode()
                        node.put("w", word.text)
                        node.put("s", word.start)
                        node.put("e", word.end)
                        node.put("p", word.probability)
                        node.put("seg", word.segment)
                        // Per line rather than a header row: every existing reader treats each line as a word.
                        run?.let { node.put(WhisperRun.WORD_FIELD, it.runId) }
                        out.write(mapper.writeValueAsString(node))
                        out.newLine()
                    }
                }
            }
        }
    }

    companion object {
        const val VTT_HEADER = "WEBVTT"
        const val WORDS_FILENAME = "words.jsonl.gz"

        /** Above this share of misplaced cues the word times are not in the cues' clock. */
        const val MAX_MISPLACED_WORD_SHARE = 0.01

        private const val WORD_TIME_SLACK_SECONDS = 1.0

        fun wordsFitCue(
            cueStart: Double,
            cueEnd: Double,
            firstWordStart: Double,
            lastWordEnd: Double,
        ): Boolean =
            firstWordStart >= cueStart - WORD_TIME_SLACK_SECONDS &&
                firstWordStart <= cueEnd + WORD_TIME_SLACK_SECONDS &&
                lastWordEnd <= cueEnd + WORD_TIME_SLACK_SECONDS

        private val mapper = ObjectMapper()

        fun parse(json: String): WhisperTranscription {
            val root = mapper.readTree(json)
            val segments = root.path("segments")
            if (!segments.isArray) return WhisperTranscription("$VTT_HEADER\n\n", emptyList())

            val words = mutableListOf<Word>()
            val cues = mutableListOf<Cue>()
            segments.forEachIndexed { index, segment ->
                cues += Cue(segment.path("start").asDouble(), segment.path("end").asDouble(), segment.path("text").asText())
                segment.path("words").forEach { word ->
                    words += word.toWord(index) ?: return@forEach
                }
            }
            return of(cues, words)
        }

        /** The VTT rendered from [cues]; every word's segment is an index into them. */
        fun of(
            cues: List<Cue>,
            words: List<Word>,
            run: WhisperRun? = null,
        ): WhisperTranscription {
            val vtt = StringBuilder(VTT_HEADER).append("\n\n")
            for (cue in cues) {
                vtt
                    .append(timestamp(cue.start))
                    .append(" --> ")
                    .append(timestamp(cue.end))
                    .append('\n')
                vtt.append(cue.text).append("\n\n")
            }
            return WhisperTranscription(vtt.toString(), words, cues.lastOrNull()?.end, cues, run)
        }

        /**
         * Absent when the server was asked for timestamps it did not produce.
         * Dropping the word is right: a word with no time cannot place a
         * boundary, and a zero would place one at the start of the episode.
         *
         * Some words arrive with `end` before `start`. It comes from
         * `whisper_exp_compute_token_level_timestamps` in whisper.cpp, whose
         * monotonicity fix-up is guarded on `j > 0` and so never repairs a
         * segment's first token, and runs per segment and so cannot order
         * across a segment boundary. Over a 17,553-episode corpus it hit 2.1%
         * of episodes, and within an affected one about 4.8% of its words;
         * 54% of the inversions sit on the first token of their segment.
         *
         * `end` is the half that moves, which is what whisper.cpp does to the
         * tokens it does repair (`t1 = max(t0, t1)`). Lowering `start` instead
         * would drag the word backwards past whatever precedes it, and a word
         * whose `end` is the bogus half -- 0.0 against a real `start` -- would
         * land at the beginning of the episode, the outcome the missing-time
         * guard above exists to avoid.
         *
         * Clamp, not drop: an inverted word still marks a real position in the
         * stream, and dropping it would shift every index built on the
         * sidecar. Doing it here rather than leaving it to readers keeps the
         * file correct on disk, so no consumer has to rediscover the defect.
         */
        private fun JsonNode.toWord(segment: Int): Word? {
            if (!has("start") || !has("end")) return null
            val start = path("start").asDouble()
            val end = path("end").asDouble()
            return Word(
                text = path("word").asText(),
                start = start,
                end = maxOf(start, end),
                probability = path("probability").asDouble(),
                segment = segment,
            )
        }

        /**
         * `HH:MM:SS.mmm`, the WebVTT the server itself emits.
         *
         * Locale.ROOT because `%d` renders in the default locale's digits, and
         * this goes into transcript.json for the web module to parse back: on
         * an ar-SA or fa-IR host the whole corpus would be written in digits
         * nothing downstream can read.
         */
        internal fun timestamp(seconds: Double): String {
            val safe = if (seconds.isFinite() && seconds > 0) seconds else 0.0
            val millisTotal = Math.round(safe * 1000.0)
            val hours = millisTotal / 3_600_000
            val minutes = millisTotal % 3_600_000 / 60_000
            val secs = millisTotal % 60_000 / 1000
            val millis = millisTotal % 1000
            return "%02d:%02d:%02d.%03d".format(Locale.ROOT, hours, minutes, secs, millis)
        }
    }
}
