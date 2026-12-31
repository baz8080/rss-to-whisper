package com.rsstowhisper.pipeline

import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.Mp3Clip
import com.rsstowhisper.external.Mp3Frames
import com.rsstowhisper.external.SpeechDetector
import com.rsstowhisper.external.SpeechDetectorFailed
import com.rsstowhisper.external.TimeWindow
import com.rsstowhisper.external.Transcriber
import com.rsstowhisper.external.TranscriberUnavailable
import com.rsstowhisper.external.WhisperRun
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.external.WordTimesMisplaced
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

internal class EpisodeDecoder(
    private val config: AppConfig,
    private val transcriber: Transcriber,
    private val speechDetector: SpeechDetector?,
) {
    /** What the run's exit code is made of. See [decodingWorked]. */
    private var decodesAttempted = 0
    private var decodesSucceeded = 0
    private var decodesUnreachable = 0

    fun resetDecodeTally() {
        decodesAttempted = 0
        decodesSucceeded = 0
        decodesUnreachable = 0
    }

    /** The server doesn't report its model, so a transcript made without a name here can't be told apart later. */
    fun warnIfModelUnnamed() {
        if (config.dryRun || !config.whisperModel.isNullOrBlank()) return
        logger.warn("No whisper model is named, so this run's transcripts won't say which one made them. Set PIPELINE_WHISPER_MODEL")
    }

    /**
     * Whether the run did its job, which is what the exit code reports.
     *
     * Two ways it did not: whisper went away mid-run, or it answered every
     * request and decoded none of them -- a build that 500s everything passes
     * the preflight and fails each episode on its own apparent merits.
     */
    fun decodingWorked(): Boolean {
        if (decodesUnreachable > 0) {
            logger.error(
                "$decodesUnreachable episodes got no transcript from the whisper server " +
                    "at ${config.whisperServerUrl}",
            )
            return false
        }
        if (decodesAttempted > 0 && decodesSucceeded == 0) {
            logger.error("None of the $decodesAttempted requests to whisper produced a transcript")
            return false
        }
        return true
    }

    /**
     * The single place a decode happens, so both the feed path and the recovery
     * path get the same scoring and the same retry.
     *
     * Whisper is not deterministic, and the README's external repair passes
     * cleared most loops on their first re-decode (57 of 57 repetition cases,
     * most on the first attempt), so one retry is worth the doubled decode time
     * for the 1-5% of episodes that trip a flag.
     */
    fun transcribeEpisode(
        audioPath: Path,
        episodePath: Path,
        podcast: PodcastConfig,
        label: String,
    ): ScoredTranscription {
        val audio = AudioIdentity(WhisperRun.sha256(audioPath), Files.size(audioPath))
        // A chunk with a defect is decoded again on its own, so the whole episode never is.
        chunkPlan(audioPath, podcast, label)?.let { plan ->
            return warnIfFlagged(decodeAndScore(audioPath, episodePath, podcast, audio, conditioned = false, plan), label)
        }
        val first = decodeAndScore(audioPath, episodePath, podcast, audio, conditioned = !config.decodeWithoutHistory)
        if (!first.quality.isFlagged || !config.qualityRetry) return warnIfFlagged(first, label)

        logger.info("$label scored ${first.quality.flags}; decoding it once more")
        val second =
            try {
                decodeAndScore(audioPath, episodePath, podcast, audio, conditioned = true)
            } catch (error: Exception) {
                // A server that misplaces word times will do it to every decode, so it ends the run.
                if (error is WordTimesMisplaced) throw error
                // The first decode is still a usable transcript; a failed retry
                // must not cost the episode entirely, nor fail the run.
                if (error is TranscriberUnavailable) decodesUnreachable--
                logger.warn("Retry of $label failed; keeping the first decode", error)
                return warnIfFlagged(first, label)
            }

        val best = if (second.quality.isBetterThan(first.quality)) second else first
        return warnIfFlagged(best, label)
    }

    /** WARN so it reaches the error log and the run's warning tally rather than only scrollback. */
    private fun warnIfFlagged(
        scored: ScoredTranscription,
        label: String,
    ): ScoredTranscription {
        if (scored.quality.isFlagged) {
            logger.warn("$label is still flagged after scoring: ${scored.quality.flags.joinToString(", ")}")
        }
        return scored
    }

    private class ChunkPlan(
        val speech: List<TimeWindow>,
        val frames: Mp3Frames,
    )

    /** What a decode in chunks needs; null decodes the episode whole. */
    private fun chunkPlan(
        audioPath: Path,
        podcast: PodcastConfig,
        label: String,
    ): ChunkPlan? {
        val detector = speechDetector?.takeIf { config.chunkedDecode } ?: return null
        // Each chunk would detect its language alone, and a few seconds of speech can be taken for another.
        if ((podcast.language ?: config.language).lowercase() == Transcriber.AUTO_LANGUAGE) return null
        val frames = Mp3Frames.of(audioPath)
        if (frames == null) {
            logger.warn("$label cannot be cut into mp3 clips; decoding it whole")
            return null
        }
        val speech =
            try {
                detector.speech(audioPath)
            } catch (error: SpeechDetectorFailed) {
                logger.warn("VAD failed on $label (${error.message}); decoding it whole")
                return null
            }
        // Far less speech than any podcast has is VAD failing quietly, and a chunked decode would hear only that.
        if (speech.sumOf { it.end - it.start } < MIN_SPEECH_SHARE * frames.duration) {
            logger.warn("VAD hears almost no speech in $label; decoding it whole")
            return null
        }
        return ChunkPlan(speech, frames)
    }

    private fun decodeAndScore(
        audioPath: Path,
        episodePath: Path,
        podcast: PodcastConfig,
        audio: AudioIdentity,
        conditioned: Boolean,
        /** Decode in chunks rather than whole. */
        plan: ChunkPlan? = null,
    ): ScoredTranscription {
        logger.debug("Starting transcription in {}", episodePath)
        val startTime = System.currentTimeMillis()
        val language = podcast.language ?: config.language
        val decodedAt = WhisperRun.now()

        val (parsed, chunking) = plan?.let { decodeChunked(audioPath, podcast, it) } ?: (decode(audioPath, podcast, conditioned) to null)

        val elapsedMinutes = (System.currentTimeMillis() - startTime) / 60000.0
        val chunks = chunking?.let { ": ${it["chunks"]} chunks, ${(it["retried"] as List<*>).size} decoded again" } ?: ""
        logger.debug("Transcribed in ${"%.1f".format(Locale.ROOT, elapsedMinutes)} minutes$chunks")

        val run =
            WhisperRun(
                runId = WhisperRun.newId(),
                decodedAt = decodedAt,
                serverUrl = config.whisperServerUrl,
                model = config.whisperModel,
                request = transcriber.requestFields(language, podcast.initialPrompt, conditioned),
                audioSha256 = audio.sha256,
                audioBytes = audio.bytes,
                pipelineVersion = WhisperRun.pipelineVersion,
                words = parsed.words.size,
                chunking = chunking,
            )
        val transcription = parsed.copy(run = run)
        return ScoredTranscription(transcription, TranscriptQuality.score(transcription))
    }

    /**
     * VAD's speech in chunks of one window each, decoded alone and unprompted: no text carried over to loop on, no window
     * skipped for silence. A chunk with a defect, or without punctuation, is decoded again with the other settings.
     */
    private fun decodeChunked(
        audioPath: Path,
        podcast: PodcastConfig,
        plan: ChunkPlan,
    ): Pair<WhisperTranscription, Map<String, Any?>> {
        val speech = plan.speech
        val prompt = TranscriptDefects.Prompt(podcast.initialPrompt ?: config.defaultPrompt)
        val chunks = SpeechChunks.chunks(speech, 0.0, plan.frames.duration)
        val attempts = if (config.qualityRetry) CHUNK_ATTEMPTS else CHUNK_ATTEMPTS.take(1)
        val pieces = mutableListOf<Pair<SpeechChunks.Chunk, WhisperTranscription>>()
        val retried = mutableListOf<Map<String, Any?>>()
        // Every decode as whisper returned it: stitching re-times a trimmed cue to its words, hiding where they were.
        val returned = mutableListOf<WhisperTranscription>()
        for (chunk in chunks) {
            val (kept, tried) = bestAttempt(audioPath, podcast, plan, chunk, attempts, prompt, returned)
            if (tried > 1) retried += retriedChunk(chunk, kept, tried)
            pieces += kept.pieces
        }
        // A few cues are too few to judge where words sit; all of the episode's decodes are judged together.
        misplaced(SpeechChunks.joined(returned))?.let {
            decodesUnreachable++
            throw it
        }
        val stitched = SpeechChunks.stitched(pieces.map { it.first }, pieces.map { it.second })
        return SpeechChunks.dropNonSpeech(stitched, speech) to mapOf("chunks" to chunks.size, "retried" to retried)
    }

    private fun bestAttempt(
        audioPath: Path,
        podcast: PodcastConfig,
        plan: ChunkPlan,
        chunk: SpeechChunks.Chunk,
        attempts: List<Pair<Boolean, Map<String, String>>>,
        prompt: TranscriptDefects.Prompt,
        returned: MutableList<WhisperTranscription>,
    ): Pair<ChunkAttempt, Int> {
        val (speech, frames) = plan.speech to plan.frames
        val clip = frames.clip(chunk.window)
        var best: ChunkAttempt? = null
        var tried = 0
        for ((conditioned, extraFields) in attempts) {
            val decoded = decodeChunk(audioPath, podcast, conditioned, extraFields, chunk, clip, frames, speech)
            returned += decoded.map { it.second }
            tried++
            val joined = SpeechChunks.stitched(decoded.map { it.first }, decoded.map { it.second })
            val tries =
                ChunkAttempt(
                    decoded,
                    conditioned,
                    extraFields,
                    TranscriptDefects.defectCues(joined.cues, prompt).size,
                    SpeechChunks.unpunctuated(joined),
                    SpeechChunks.uncovered(joined.words, speech, chunk.window.start, chunk.window.end, SCORE_COVER_SECONDS),
                )
            if (best == null || tries.beats(best)) best = tries
            if (best.defects == 0 && !best.unpunctuated) break
        }
        return best!! to tried
    }

    private fun retriedChunk(
        chunk: SpeechChunks.Chunk,
        kept: ChunkAttempt,
        tried: Int,
    ): Map<String, Any?> {
        logger.debug(
            "Chunk {}-{} s decoded {} times; kept {} {}",
            chunk.window.start,
            chunk.window.end,
            tried,
            kept.conditioned,
            kept.extraFields,
        )
        val (start, end) = chunk.window
        return mapOf(
            "start" to start,
            "end" to end,
            "attempts" to tried,
            "conditioned" to kept.conditioned,
            "retry" to kept.extraFields.takeIf { it.isNotEmpty() },
            "defects" to kept.defects,
            "unpunctuated" to kept.unpunctuated,
        )
    }

    /** One request to whisper, counted for the exit code, and refused if its word times are unusable. */
    private fun decode(
        audioPath: Path,
        podcast: PodcastConfig,
        conditioned: Boolean,
        window: TimeWindow? = null,
        extraFields: Map<String, String> = emptyMap(),
        clip: Mp3Clip? = null,
        checkPlacement: Boolean = true,
    ): WhisperTranscription {
        decodesAttempted++
        val json =
            try {
                transcriber.transcribe(
                    audioPath,
                    podcast.language ?: config.language,
                    podcast.initialPrompt,
                    conditioned,
                    window,
                    extraFields,
                    clip,
                )
            } catch (error: TranscriberUnavailable) {
                decodesUnreachable++
                throw error
            }
        val parsed = WhisperTranscription.parse(json).let { if (clip != null) it.shifted(clip.start) else it }
        decodesSucceeded++
        if (checkPlacement) {
            misplaced(parsed)?.let {
                decodesSucceeded--
                decodesUnreachable++
                throw it
            }
        }
        return parsed
    }

    private fun misplaced(decoded: WhisperTranscription): WordTimesMisplaced? {
        val share = decoded.misplacedWordShare
        if (share <= WhisperTranscription.MAX_MISPLACED_WORD_SHARE) return null
        return WordTimesMisplaced(
            "${"%.0f".format(Locale.ROOT, share * 100)}% of cues from ${config.whisperServerUrl} have their words " +
                "outside the cue's time, the signature of a server applying VAD whatever the request says. " +
                "Restart it without --vad",
        )
    }

    /**
     * One chunk, decoded again from where it stopped while VAD still hears speech after: whisper skips the rest of a
     * window it takes for silence inside a clip too. The pieces meet at the resumption, with no overlap to stitch.
     */
    private fun decodeChunk(
        audioPath: Path,
        podcast: PodcastConfig,
        conditioned: Boolean,
        extraFields: Map<String, String>,
        chunk: SpeechChunks.Chunk,
        clip: Mp3Clip?,
        frames: Mp3Frames,
        speech: List<TimeWindow>,
    ): List<Pair<SpeechChunks.Chunk, WhisperTranscription>> {
        val pieces = mutableListOf<Pair<SpeechChunks.Chunk, WhisperTranscription>>()
        var window = chunk.window
        var sent = clip
        for (resumed in 0..MAX_CHUNK_RESUMES) {
            val decoded = decode(audioPath, podcast, conditioned, window, extraFields, sent, checkPlacement = false)
            val tail = SpeechChunks.unheardTail(decoded, speech, window).takeIf { resumed < MAX_CHUNK_RESUMES }
            if (tail == null) {
                pieces += chunk.copy(window = window) to decoded
                break
            }
            logger.debug("Chunk {}-{} s stopped short; decoding again from {} s", window.start, window.end, tail.start)
            val stopped = SpeechChunks.lastSpokenEnd(decoded) ?: tail.start
            val kept = chunk.keep?.takeIf { resumed == 0 }?.let { TimeWindow(it.start, Double.MAX_VALUE) }
            pieces += SpeechChunks.Chunk(TimeWindow(window.start, stopped), cutInSpeech = true, keep = kept) to decoded
            window = tail
            sent = if (clip != null) frames.clip(tail) else null
        }
        return pieces
    }

    private class ChunkAttempt(
        val pieces: List<Pair<SpeechChunks.Chunk, WhisperTranscription>>,
        val conditioned: Boolean,
        val extraFields: Map<String, String>,
        val defects: Int,
        val unpunctuated: Boolean,
        val uncovered: Double,
    ) {
        /** Fewer defects first; then a punctuated attempt nearly as full beats one without marks. */
        fun beats(other: ChunkAttempt): Boolean =
            when {
                defects != other.defects -> defects < other.defects
                other.unpunctuated && !unpunctuated -> uncovered <= other.uncovered + PUNCTUATION_SLACK_SECONDS
                !other.unpunctuated && unpunctuated -> uncovered < other.uncovered - PUNCTUATION_SLACK_SECONDS
                else -> uncovered < other.uncovered
            }
    }

    companion object {
        private const val MAX_CHUNK_RESUMES = 2

        /** Tighter than a cue's check: a sentence whisper stretched over speech it skipped, a word a second, covers little of it. */
        private const val SCORE_COVER_SECONDS = 0.3

        /** Unprompted first, as each chunk is decoded alone; then prompted, warmer, and with a wider beam. */
        private val CHUNK_ATTEMPTS =
            listOf(false to emptyMap(), true to emptyMap(), false to Transcriber.RETRY_WARMER, false to Transcriber.RETRY_WIDER_BEAM)

        private const val MIN_SPEECH_SHARE = 0.2

        private const val PUNCTUATION_SLACK_SECONDS = 1.0

        private val logger = LoggerFactory.getLogger(EpisodeDecoder::class.java)
    }
}

internal class AudioIdentity(
    val sha256: String,
    val bytes: Long,
)

/** The decode's record of the audio when its size still matches, so a network volume is not read twice over. */
internal fun audioSha256(
    run: Map<*, *>?,
    audioPath: Path,
): String {
    val recorded = run?.get("audio_sha256") as? String
    val bytes = (run?.get("audio_bytes") as? Number)?.toLong()
    return if (recorded != null && bytes == Files.size(audioPath)) recorded else WhisperRun.sha256(audioPath)
}
