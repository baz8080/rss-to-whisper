package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.escapeFilename
import com.rsstowhisper.external.SpeakerDiarizer
import com.rsstowhisper.external.SpeechDetector
import com.rsstowhisper.external.Transcriber
import com.rsstowhisper.external.WordTimesMisplaced
import com.rsstowhisper.feed.FeedService
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class PodcastPipeline(
    private val config: AppConfig,
    httpClient: OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build(),
    private val feedService: FeedService = FeedService(httpClient),
    private val transcriber: Transcriber =
        Transcriber(
            config.whisperServerUrl,
            initialPrompt = config.defaultPrompt,
            promptLanguage = config.defaultPromptLanguage,
        ),
    private val speechDetector: SpeechDetector? =
        config.vadBinary?.let { binary -> config.vadModel?.let { SpeechDetector(binary, it, config.vadCache?.let { c -> Path.of(c) }) } },
    private val diarizer: SpeakerDiarizer? =
        config.diarizePython?.let { python ->
            SpeakerDiarizer(
                python,
                config.diarizeSegmentationModel.orEmpty(),
                config.diarizeEmbeddingModel.orEmpty(),
                config.diarizeThreads,
            )
        },
) {
    internal val report = RunReport()

    private val jsonMapper =
        ObjectMapper().apply {
            enable(SerializationFeature.INDENT_OUTPUT)
            configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
        }

    private val paths = EpisodePaths(config)
    private val artifacts = TranscriptArtifactWriter(jsonMapper)
    private val decoder = EpisodeDecoder(config, transcriber, speechDetector)
    private val diarization = SpeakerDiarization(config, diarizer, paths, report, jsonMapper)
    private val orphans = OrphanRecovery(config, paths, decoder, artifacts, diarization, report, diarizer != null)
    private val retimer = EpisodeRetimer(config, paths, transcriber, speechDetector, diarization, artifacts, jsonMapper)
    private val retranscriber =
        Retranscriber(config, paths, transcriber, speechDetector, diarizer, decoder, diarization, retimer, artifacts, jsonMapper)
    private val archive = ArchiveCommands(config, paths, diarization, jsonMapper)
    private val feeds = FeedProcessor(config, feedService, paths, decoder, artifacts, diarization, orphans, report, diarizer != null)

    /** False when the run never started, so a supervisor sees a failed launch rather than a quiet no-op. */
    fun run(): Boolean {
        val dataDir = config.dataDirectory
        orphans.startRun()
        feeds.startRun()
        report.start()
        decoder.resetDecodeTally()

        if (!Files.isWritable(Path.of(dataDir))) {
            logger.error("The data_dir is missing, or not writable. Cannot continue")
            return false
        }
        if (!Files.isWritable(paths.audioRoot)) {
            logger.error("The audio directory ${paths.audioRoot} is missing, or not writable. Cannot continue")
            return false
        }

        // A dry run never decodes, so it must not refuse to run when whisper is off.
        if (!config.dryRun && !transcriber.ping()) {
            logger.error("No answer from the whisper server at ${config.whisperServerUrl}. Cannot continue")
            return false
        }
        diarization.startRun()

        var stopped = false
        try {
            for (podcast in config.podcasts) {
                feeds.processPodcast(podcast, dataDir)
            }
        } catch (e: WordTimesMisplaced) {
            logger.error("Stopping: ${e.message}")
            stopped = true
        } finally {
            diarization.finishDiarizing()
            // A dry run does no work, so a report of it would be a record of
            // none -- and latest-run.json would lose the last real run.
            if (!config.dryRun) report.write(dataDir)
        }
        if (config.dryRun) {
            logger.info("Dry run: would transcribe ${feeds.wouldTranscribe} and recover ${orphans.wouldRecover} episodes")
            return true
        }
        return decoder.decodingWorked() && !stopped
    }

    /**
     * Decodes episodes that already have a transcript, and replaces it.
     *
     * No feed is fetched. Every target is already on disk, and one that aged
     * out of its feed has nothing left to fetch.
     */
    fun retranscribe(request: RetranscribeRequest): Boolean = retranscriber.retranscribe(request)

    /**
     * Lists every episode under the data directory whose `transcript.json` and
     * `words.jsonl.gz` are not from one decode, one `<podcast>/<episode>\t<reason>`
     * line each to [output] (stdout by default), which `retranscribe --list` reads back. False if any.
     */
    fun verifyPairs(output: Appendable = System.out): Boolean = archive.verifyPairs(output)

    /**
     * Every episode with a defect: one <podcast>/<episode> per line, then its defect cues, the windows around them and
     * each kind, so the output works as a `retranscribe --list`. Reads only.
     */
    fun listDefects(output: Appendable = System.out): Boolean = archive.listDefects(output)

    /** The sounds heard in several of a podcast's episodes, as candidates for Barry to name. Reads only. */
    fun findRecurringAudio(
        podcastName: String,
        outputDir: Path,
    ): Boolean = archive.findRecurringAudio(podcastName, outputDir)

    /** Stores each labelled speaker's print under its name in the voices folder, from the episode's voice-prints.json. */
    fun addVoices(labels: Path): Boolean = archive.addVoices(labels)

    /** Stores each labelled sound in [labels] in its show's recurring_audio file; a row already stored is skipped. */
    fun addRecurringAudio(labels: Path): Boolean = archive.addRecurringAudio(labels)

    companion object {
        internal const val TRANSCRIPT_FILENAME = "transcript.json"

        internal const val AUDIO_FILENAME = "audio.mp3"

        /** Deliberately extension-less: nothing walking the tree for transcripts will pick it up. */
        internal const val RECOVERY_FAILED_FILENAME = "recovery-failed"

        /** When `retranscribe --flagged` last decoded this episode, whatever came of it. */
        internal const val RETRANSCRIBE_ATTEMPTED_FILENAME = "retranscribe-attempted"

        private val logger = LoggerFactory.getLogger(PodcastPipeline::class.java)

        /** The pods.yaml entry whose slugged name is this directory's, accents and case aside. */
        internal fun podcastForDir(
            podcasts: List<PodcastConfig>,
            podcastDir: String,
        ): PodcastConfig? = podcasts.firstOrNull { escapeFilename(it.name).equals(escapeFilename(podcastDir), ignoreCase = true) }
    }
}
