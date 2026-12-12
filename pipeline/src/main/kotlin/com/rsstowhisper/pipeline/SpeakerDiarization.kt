package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.EpisodeNotDiarized
import com.rsstowhisper.external.Mp3Frames
import com.rsstowhisper.external.SpeakerDiarizer
import com.rsstowhisper.external.SpeakerDiarizerFailed
import com.rsstowhisper.external.WhisperRun
import com.rsstowhisper.external.WhisperTranscription
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class SpeakerDiarization(
    private val config: AppConfig,
    private val diarizer: SpeakerDiarizer?,
    private val paths: EpisodePaths,
    private val report: RunReport,
    private val jsonMapper: ObjectMapper,
) {
    /** Diarizes each saved decode on its own thread, so whisper never waits on it; null when the run doesn't diarize. */
    private var diarizeQueue: ExecutorService? = null
    private val diarizesQueued = AtomicInteger()

    // The diarize thread's own: null until its first episode checks the tool, false once the tool stops working.
    private var diarizerUsable: Boolean? = null
    private val decodesUndiarized = UndiarizedStreak()

    /** Readies a feed run: the tool is checked afresh, the voices read afresh, and the queue opened if the run diarizes. */
    fun startRun() {
        diarizerUsable = null
        voicesLoaded = false
        decodesUndiarized.reset()
        if (diarizer != null && !config.dryRun) {
            diarizeQueue = Executors.newSingleThreadExecutor { Thread(it, "diarize").apply { isDaemon = true } }
        }
    }

    fun forgetVoices() {
        voicesLoaded = false
    }

    /** A decode is already saved, so nothing here fails the episode or the run. */
    fun diarizeDecoded(
        podcast: PodcastConfig,
        episodeDirPath: Path,
    ) {
        val queue = diarizeQueue ?: return
        val counts = report.forPodcast(podcast.name)
        diarizesQueued.incrementAndGet()
        queue.execute {
            try {
                diarizeInBackground(counts, episodeDirPath)
            } finally {
                diarizesQueued.decrementAndGet()
            }
        }
    }

    private fun diarizeInBackground(
        counts: RunReport.Counts,
        episodeDirPath: Path,
    ) {
        if (diarizerUsable == null) {
            diarizerUsable =
                try {
                    requireNotNull(diarizer).check()
                    true
                } catch (e: SpeakerDiarizerFailed) {
                    logger.warn("${e.message}. This run will not diarize; --diarize can add the turns later")
                    false
                }
        }
        if (diarizerUsable != true) return
        try {
            // The decode's own duration is where its speech ends, which can be far short of the file sherpa-onnx reads.
            val seconds = Mp3Frames.of(paths.audioFileFor(episodeDirPath))?.duration?.toInt()
            if (diarizeEpisode(episodeDirPath, diarizeTimeoutSeconds(seconds)) == Diarized.TURNS) counts.diarized++
            decodesUndiarized.reset()
        } catch (e: SpeakerDiarizerFailed) {
            logger.warn("${e.message}. The rest of this run will not diarize")
            diarizerUsable = false
        } catch (e: Exception) {
            logger.warn("Could not diarize ${episodeDirPath.parent.fileName}/${episodeDirPath.fileName}: ${e.message}")
            decodesUndiarized.failed()?.let {
                logger.warn(
                    "$MAX_UNDIARIZED_IN_A_ROW episodes in a row could not be diarized, and ${it.message}. The rest of this run will not",
                )
                diarizerUsable = false
            }
        }
    }

    /** The report counts what was diarized, so it waits for the turns still queued. */
    fun finishDiarizing() {
        val queue = diarizeQueue ?: return
        diarizeQueue = null
        queue.shutdown()
        diarizesQueued.get().takeIf { it > 0 }?.let { logger.info("Waiting for $it episodes to finish diarizing") }
        queue.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS)
    }

    /** Bad or long files bunch up by show; only a failed check after a run of them says the tool itself broke. */
    inner class UndiarizedStreak {
        private var count = 0

        fun reset() {
            count = 0
        }

        /** The check's failure once [MAX_UNDIARIZED_IN_A_ROW] episodes in a row could not be diarized; null to carry on. */
        fun failed(): SpeakerDiarizerFailed? {
            if (++count < MAX_UNDIARIZED_IN_A_ROW) return null
            count = 0
            return try {
                requireNotNull(diarizer).check()
                null
            } catch (e: SpeakerDiarizerFailed) {
                e
            }
        }
    }

    /**
     * Writes the episode's speaker turns and voice prints, unless it has them for this audio and these models already,
     * then names its speakers if there are named voices. Turns already current only have their prints made.
     */
    enum class Diarized { ALREADY, PRINTS, TURNS }

    fun diarizeEpisode(
        episodeDirPath: Path,
        timeoutSeconds: Long? = null,
    ): Diarized {
        val label = episodeDirPath.parent.fileName.toString() + "/" + episodeDirPath.fileName
        val audioPath = paths.audioFileFor(episodeDirPath)
        if (!Files.exists(audioPath) || Files.size(audioPath) == 0L) throw EpisodeNotDiarized("it has no audio")
        val sha256 = audioSha256(recordedRun(episodeDirPath), audioPath)
        val bytes = Files.size(audioPath)
        val diarizer = requireNotNull(diarizer)
        val timeout = timeoutSeconds ?: diarizer.timeoutSeconds
        val started = System.nanoTime()
        val turnsCurrent = SpeakerTurns.current(episodeDirPath, sha256, bytes, diarizer.models)
        val wrote =
            when {
                turnsCurrent && VoicePrints.current(episodeDirPath, sha256, bytes, diarizer.models) -> {
                    logger.info("$label already has speaker turns for its audio")
                    Diarized.ALREADY
                }
                turnsCurrent -> {
                    val turns = requireNotNull(SpeakerTurns.read(episodeDirPath, sha256)).turns
                    VoicePrints.write(episodeDirPath, sha256, bytes, diarizer.models, diarizer.voices(audioPath, turns, timeout))
                    logger.info("Made voice prints for $label's turns: ${(System.nanoTime() - started) / 1_000_000_000} s")
                    Diarized.PRINTS
                }
                else -> {
                    val diarization = diarizer.diarize(audioPath, timeout)
                    SpeakerTurns.write(episodeDirPath, sha256, bytes, diarizer.models, diarization.turns)
                    VoicePrints.write(episodeDirPath, sha256, bytes, diarizer.models, diarization.voices)
                    logger.info(
                        "Diarized $label: ${diarization.turns.size} turns, ${diarization.voices.size} voices, " +
                            "${(System.nanoTime() - started) / 1_000_000_000} s",
                    )
                    Diarized.TURNS
                }
            }
        if (config.voices != null) {
            // The turns are written either way: a voices folder that cannot be read is no reason to diarize again.
            try {
                nameEpisode(episodeDirPath, sha256)
            } catch (e: Exception) {
                logger.warn("Could not name the speakers of $label: ${e.message}")
            }
        }
        return wrote
    }

    // Loaded once a run, so every episode named in it is matched against the same voices; each run reads them afresh.
    private var loadedVoices: SpeakerVoices? = null

    private var voicesLoaded = false

    /** Why the voices folder could not be read this run; null when it was, or there is none. */
    var voicesProblem: String? = null
        private set

    /** Null when there is no voices folder, or it cannot be read: no episode is named, rather than each named as nobody. */
    val speakerVoices: SpeakerVoices?
        get() {
            if (!voicesLoaded) {
                voicesLoaded = true
                voicesProblem = null
                loadedVoices =
                    try {
                        config.voices?.let { SpeakerVoices.load(Path.of(it)) }
                    } catch (e: Exception) {
                        voicesProblem = e.message ?: e.toString()
                        logger.warn("Cannot read the voices folder ${config.voices}: $voicesProblem. No speakers are named this run")
                        null
                    }
            }
            return loadedVoices
        }

    /**
     * Writes who each of the episode's speakers is, from its voice prints and the named voices, unless that is current.
     * [audioSha256] is the audio's when known; without it the prints are taken for audio of the mp3's size, so naming
     * a whole corpus never reads its transcripts.
     */
    fun nameEpisode(
        episodeDirPath: Path,
        audioSha256: String? = null,
    ): Boolean {
        val label = episodeDirPath.parent.fileName.toString() + "/" + episodeDirPath.fileName
        val voices = speakerVoices ?: return false
        val audio = paths.audioFileFor(episodeDirPath)
        // With no mp3 to check against (the audio share not mounted), the prints are taken as they are.
        val prints =
            when {
                audioSha256 != null -> VoicePrints.read(episodeDirPath, audioSha256)
                Files.exists(audio) -> VoicePrints.read(episodeDirPath, null, Files.size(audio))
                else -> VoicePrints.read(episodeDirPath, null, null, anyAudio = true)
            } ?: throw EpisodeNotDiarized("it has no voice prints for its audio")
        if (SpeakerNames.current(episodeDirPath, prints.audioSha256, prints.fileSha256, voices.sha256)) return false
        val names = SpeakerNames.match(prints.voices, voices.candidates(episodeDirPath.parent.fileName.toString()))
        SpeakerNames.write(episodeDirPath, prints.audioSha256, prints.fileSha256, voices.sha256, names)
        logger.info(
            "Named $label: ${names.size} of ${prints.voices.size} voices (${names.values.map { it.name }.toSet().sorted().joinToString(
                ", ",
            )})",
        )
        return true
    }

    fun recordedRun(episodeDirPath: Path): Map<*, *>? {
        val jsonPath = episodeDirPath.resolve(PodcastPipeline.TRANSCRIPT_FILENAME)
        if (!Files.exists(jsonPath)) return null
        return jsonMapper.readValue(Files.readString(jsonPath), Map::class.java)[WhisperRun.FIELD] as? Map<*, *>
    }

    /** The turns for the audio the pair was decoded from, if the episode has them. */
    fun speakersFor(
        episodeDirPath: Path,
        transcript: Map<String, Any?>,
    ): SpeakerTurns? {
        if (!Files.exists(episodeDirPath.resolve(SpeakerTurns.FILENAME))) return null
        val sha256 = (transcript[WhisperRun.FIELD] as? Map<*, *>)?.get("audio_sha256") as? String
        val bytes = if (sha256 == null) paths.audioFileFor(episodeDirPath).takeIf { Files.exists(it) }?.let { Files.size(it) } else null
        return SpeakerTurns.read(episodeDirPath, sha256, bytes)
    }

    /** With the pair's words, or none for a transcript without them or with unreadable ones: then no repeat counts as traded. */
    fun voicesFor(
        episodeDirPath: Path,
        speakers: SpeakerTurns,
    ): WindowRepair.Voices {
        val wordsPath = episodeDirPath.resolve(WhisperTranscription.WORDS_FILENAME)
        val words =
            try {
                if (Files.exists(wordsPath)) TranscriptPair.readWords(wordsPath) else emptyList()
            } catch (e: Exception) {
                val label = "${episodeDirPath.parent.fileName}/${episodeDirPath.fileName}"
                logger.warn("Cannot read the words of $label (${e.message}); judging it without its turns")
                emptyList()
            }
        return WindowRepair.Voices(speakers, words)
    }

    companion object {
        const val MAX_UNDIARIZED_IN_A_ROW = 3

        /** Several times the ~2 min per hour of audio measured at 4 threads, so only a stuck file runs out; 3 h when not an mp3 we can read. */
        internal fun diarizeTimeoutSeconds(durationSeconds: Int?): Long = 10 * 60L + (durationSeconds ?: (3 * 3600)) / 4

        private val logger = LoggerFactory.getLogger(SpeakerDiarization::class.java)
    }
}
