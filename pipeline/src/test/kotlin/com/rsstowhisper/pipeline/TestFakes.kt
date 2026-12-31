package com.rsstowhisper.pipeline

import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.rometools.modules.itunes.EntryInformationImpl
import com.rometools.modules.itunes.types.Duration
import com.rometools.rome.feed.module.Module
import com.rometools.rome.feed.synd.SyndEnclosureImpl
import com.rometools.rome.feed.synd.SyndEntryImpl
import com.rometools.rome.feed.synd.SyndFeed
import com.rometools.rome.feed.synd.SyndFeedImpl
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.Diarization
import com.rsstowhisper.external.EpisodeNotDiarized
import com.rsstowhisper.external.Mp3Clip
import com.rsstowhisper.external.SpeakerDiarizer
import com.rsstowhisper.external.SpeakerDiarizerFailed
import com.rsstowhisper.external.SpeakerTurn
import com.rsstowhisper.external.SpeechDetector
import com.rsstowhisper.external.SpeechDetectorFailed
import com.rsstowhisper.external.TimeWindow
import com.rsstowhisper.external.Transcriber
import com.rsstowhisper.external.Voice
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.external.Word
import com.rsstowhisper.feed.FeedService
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Date

internal const val FAKE_SERVER_URL = "http://localhost:9000"

// The transcriber now returns verbose_json and the pipeline renders the WebVTT
// from it, so a stub has to speak the same language the server does.
internal fun whisperJson(vararg cues: Triple<Double, Double, String>): String =
    cues.joinToString(",", prefix = """{"task":"transcribe","segments":[""", postfix = "]}") { (start, end, text) ->
        """{"id":0,"start":$start,"end":$end,"text":" $text",""" +
            """"words":[{"word":" $text","start":$start,"end":$end,"probability":0.9}]}"""
    }

internal val MINIMAL_VTT = whisperJson(Triple(0.0, 1.0, "Hello world."))

/** A transcription of [cues] with made-up word times: each cue's words are spread evenly over it. */
internal fun transcription(cues: List<Cue>): WhisperTranscription {
    val words =
        cues.flatMapIndexed { index, cue ->
            val tokens =
                cue.text
                    .trim()
                    .split(" ")
                    .filter { it.isNotEmpty() }
            val step = (cue.end - cue.start) / tokens.size.coerceAtLeast(1)
            tokens.mapIndexed { i, token -> Word(" $token", cue.start + i * step, cue.start + (i + 1) * step, 0.9, index) }
        }
    return WhisperTranscription.of(cues, words)
}

/** A response for an OkHttp interceptor to return, so that a test needs no server. */
internal fun fakeResponse(
    request: Request,
    code: Int = 200,
    body: ResponseBody = "".toResponseBody(),
    retryAfter: String? = null,
): Response =
    Response
        .Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(if (code == 200) "OK" else "Error")
        .apply { retryAfter?.let { header("Retry-After", it) } }
        .body(body)
        .build()

/**
 * Every message logged while [block] runs. Some outcomes are only visible in
 * the log -- an episode the run counted as done is one of them.
 */
internal fun logged(block: () -> Unit): List<String> {
    val root =
        (LoggerFactory.getILoggerFactory() as LoggerContext)
            .getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val messages = Collections.synchronizedList(mutableListOf<String>())
    val appender =
        object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                messages.add(event.formattedMessage)
            }
        }
    appender.start()
    root.addAppender(appender)
    try {
        block()
    } finally {
        root.detachAppender(appender)
        appender.stop()
    }
    return messages.toList()
}

/** Only the ERROR-level messages, which are what the run tally and pipeline-errors.log count. */
internal fun loggedAtError(block: () -> Unit): List<String> {
    val root =
        (LoggerFactory.getILoggerFactory() as LoggerContext)
            .getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val messages = Collections.synchronizedList(mutableListOf<String>())
    val appender =
        object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                if (event.level == ch.qos.logback.classic.Level.ERROR) messages.add(event.formattedMessage)
            }
        }
    appender.start()
    root.addAppender(appender)
    try {
        block()
    } finally {
        root.detachAppender(appender)
        appender.stop()
    }
    return messages.toList()
}

/** Segments with no per-word times, which is what a server decoding without token_timestamps returns. */
internal val WORDLESS_JSON =
    """{"task":"transcribe","segments":[""" +
        """{"id":0,"start":0.0,"end":3.0,"text":" A line, with no word times.","words":[]}""" +
        "]}"

/** Named per process, as the pipeline names it; a test blocks a write by occupying it. */
internal fun stagedWordsName(): String = "words.jsonl.gz.${ProcessHandle.current().pid()}.new"

internal val FAKE_MP3_BYTES = "fake-mp3-bytes".toByteArray()

internal open class FakeFeedService(
    private val feeds: Map<String, SyndFeed?>,
    private val downloadFails: (String) -> Boolean = { false },
    /** What the download leaves on disk, for a test that needs the audio's own ID3 tag. */
    private val audioBytes: ByteArray = FAKE_MP3_BYTES,
) : FeedService() {
    val requestedUrls = mutableListOf<String>()

    // Written from the prefetch thread while a test's transcribe hook reads it.
    val downloads: MutableList<Pair<String, Path>> = Collections.synchronizedList(mutableListOf())

    override fun fetchFeed(url: String): SyndFeed? {
        requestedUrls.add(url)
        return feeds[url]
    }

    override fun downloadAudio(
        url: String,
        targetPath: Path,
    ): Boolean {
        // Mirrors the real skip-if-present contract, so tests can assert on it.
        if (Files.exists(targetPath)) return true
        // Created before the failure check, as the real service does, so a failed download still leaves the directory.
        Files.createDirectories(targetPath.parent)
        if (downloadFails(url)) return false
        downloads.add(url to targetPath)
        Files.write(targetPath, audioBytes)
        return true
    }
}

internal class FakeTranscriber(
    serverUrl: String,
    /**
     * Consumed in order, so a test can make the first decode of an episode
     * differ from its retry. The last entry repeats once the list runs out,
     * which is what a single-element list means.
     */
    private val vtts: List<String>,
    private val failWith: (() -> Nothing)? = null,
    /** Runs mid-transcription, so a test can simulate another instance finishing first. */
    private val onCall: ((Path) -> Unit)? = null,
    /** The preflight answer. False is a server that is not there at all. */
    private val pingSucceeds: Boolean = true,
) : Transcriber(serverUrl) {
    val calls = mutableListOf<Path>()

    /** What each call asked whisper to decode as, in call order. */
    val languages = mutableListOf<String>()

    /** The per-podcast prompt each call carried, null where the default applies. */
    val prompts = mutableListOf<String?>()

    /** Whether each call conditioned on earlier text, in call order. */
    val conditioned = mutableListOf<Boolean>()

    /** The stretch of audio each call asked for, null for the whole file. */
    val windows = mutableListOf<TimeWindow?>()

    /** What each call asked for on top of the usual request: empty unless a repair's retry. */
    val retries = mutableListOf<Map<String, String>>()

    var pings = 0
        private set

    override fun transcribe(
        audioPath: Path,
        language: String,
        prompt: String?,
        conditioned: Boolean,
        window: TimeWindow?,
        extraFields: Map<String, String>,
        clip: Mp3Clip?,
    ): String {
        val response = vtts[minOf(calls.size, vtts.size - 1)]
        calls.add(audioPath)
        languages.add(language)
        prompts.add(prompt)
        this.conditioned.add(conditioned)
        windows.add(window)
        retries.add(extraFields)
        onCall?.invoke(audioPath)
        failWith?.invoke()
        return response
    }

    override fun ping(): Boolean {
        pings++
        return pingSucceeds
    }
}

/** Hears speech in [spans] in every file, or fails the way a missing binary does. */
internal class FakeSpeechDetector(
    private val spans: List<TimeWindow>,
    private val fails: Boolean = false,
) : SpeechDetector("whisper-vad-speech-segments", "silero.bin") {
    var calls = 0
        private set

    override fun speech(audioPath: Path): List<TimeWindow> {
        calls++
        if (fails) throw SpeechDetectorFailed("Cannot run whisper-vad-speech-segments: No such file or directory")
        return spans
    }
}

/** Hears [turns] in every file, or fails the way a missing Python does. */
internal class FakeSpeakerDiarizer(
    private val turns: List<SpeakerTurn> = emptyList(),
    private val fails: Boolean = false,
    private val modelLabel: String = "fake",
    /** Episode directory names whose audio cannot be diarized. */
    private val badFiles: Set<String> = emptySet(),
    /** The check fails once this many files have been tried: the tool breaking mid-run. */
    private val breaksAfter: Int = Int.MAX_VALUE,
    private val onTurns: ((Path) -> Unit)? = null,
) : SpeakerDiarizer("python3", "seg/model.onnx", "emb/$modelLabel.onnx") {
    var calls = 0
        private set
    var checks = 0
        private set
    val timeouts = mutableListOf<Long>()

    override val models: Map<String, Any> get() = mapOf("segmentation" to "seg/model.onnx", "embedding" to "emb/$modelLabel.onnx")

    override fun check() {
        checks++
        if (fails || calls >= breaksAfter) throw SpeakerDiarizerFailed("Cannot run python3: No such file or directory")
    }

    var voiceCalls = 0
        private set

    override fun diarize(
        audioPath: Path,
        timeoutSeconds: Long,
    ): Diarization {
        calls++
        timeouts += timeoutSeconds
        onTurns?.invoke(audioPath)
        if (audioPath.parent.fileName.toString() in badFiles) throw EpisodeNotDiarized("ffmpeg could not decode $audioPath")
        return Diarization(turns, voicesOf(turns))
    }

    override fun voices(
        audioPath: Path,
        turns: List<SpeakerTurn>,
        timeoutSeconds: Long,
    ): Map<Int, Voice> {
        voiceCalls++
        if (audioPath.parent.fileName.toString() in badFiles) throw EpisodeNotDiarized("ffmpeg could not decode $audioPath")
        return voicesOf(turns)
    }

    companion object {
        /** Speaker n's print points along axis n, so two speakers are unalike and one is like itself in any episode. */
        fun printOf(speaker: Int): FloatArray = FloatArray(8).also { it[speaker % 8] = 1f }

        fun voicesOf(turns: List<SpeakerTurn>): Map<Int, Voice> =
            turns.groupBy { it.speaker }.mapValues { (speaker, theirs) -> Voice(theirs.sumOf { it.end - it.start }, printOf(speaker)) }
    }
}

internal fun makeEntry(
    title: String?,
    audioUrl: String? = "https://cdn/ep.mp3",
    publishedDate: Date? = Date(1_700_000_000_000L),
    guid: String? = "https://example.com/guid/$title",
    durationSeconds: Int? = null,
): SyndEntryImpl =
    SyndEntryImpl().apply {
        this.title = title
        if (durationSeconds != null) {
            modules =
                mutableListOf<Module>(
                    EntryInformationImpl().apply {
                        duration = Duration(durationSeconds * 1000L)
                    },
                )
        }
        this.link = "https://example.com/ep"
        this.publishedDate = publishedDate
        this.uri = guid
        this.enclosures =
            if (audioUrl != null) {
                listOf(
                    SyndEnclosureImpl().apply {
                        url = audioUrl
                        type = "audio/mpeg"
                        length = 1L
                    },
                )
            } else {
                emptyList()
            }
    }

internal fun makeFeed(vararg entries: SyndEntryImpl): SyndFeed =
    SyndFeedImpl().apply {
        this.feedType = "rss_2.0"
        this.title = "Test Podcast"
        this.link = "https://example.com"
        this.entries = entries.toMutableList()
    }

internal fun buildPipeline(
    dataDir: Path,
    podcasts: List<PodcastConfig>,
    feed: SyndFeed?,
    vtt: String = MINIMAL_VTT,
    /** Overrides [vtt] when a test needs successive decodes to differ. */
    vtts: List<String>? = null,
    feedUrl: String = "https://feed",
    skipAfterConsecutive: Int = 20,
    minEpisodeDurationSeconds: Int = 150,
    recoverOrphans: Boolean = true,
    orphanRecoveryLimit: Int = 0,
    language: String = Transcriber.DEFAULT_LANGUAGE,
    qualityRetry: Boolean = true,
    decodeWithoutHistory: Boolean = false,
    dryRun: Boolean = false,
    transcriberFails: (() -> Nothing)? = null,
    onTranscribe: ((Path) -> Unit)? = null,
    transcriberAnswersPing: Boolean = true,
    audioBytes: ByteArray = FAKE_MP3_BYTES,
    /** Supply one when the test needs a reference to it before the pipeline exists. */
    feedService: FakeFeedService? = null,
    audioDir: Path? = null,
    speechDetector: SpeechDetector? = null,
    diarizer: SpeakerDiarizer? = null,
    chunkedDecode: Boolean = true,
    voices: Path? = null,
    whisperModel: String? = null,
): Triple<PodcastPipeline, FakeTranscriber, FakeFeedService> {
    val config =
        AppConfig(
            dataDirectory = dataDir.toAbsolutePath().toString(),
            audioDirectory = audioDir?.toAbsolutePath()?.toString() ?: "",
            whisperServerUrl = FAKE_SERVER_URL,
            whisperModel = whisperModel,
            skipAfterConsecutive = skipAfterConsecutive,
            minEpisodeDurationSeconds = minEpisodeDurationSeconds,
            recoverOrphans = recoverOrphans,
            orphanRecoveryLimit = orphanRecoveryLimit,
            language = language,
            qualityRetry = qualityRetry,
            decodeWithoutHistory = decodeWithoutHistory,
            chunkedDecode = chunkedDecode,
            dryRun = dryRun,
            voices = voices?.toAbsolutePath()?.toString(),
            podcasts = podcasts,
        )
    val fakeFeeds = feedService ?: FakeFeedService(mapOf(feedUrl to feed), audioBytes = audioBytes)
    val fakeTranscriber =
        FakeTranscriber(
            FAKE_SERVER_URL,
            vtts ?: listOf(vtt),
            transcriberFails,
            onTranscribe,
            transcriberAnswersPing,
        )
    val pipeline =
        PodcastPipeline(
            config = config,
            feedService = fakeFeeds,
            transcriber = fakeTranscriber,
            speechDetector = speechDetector,
            diarizer = diarizer,
        )
    return Triple(pipeline, fakeTranscriber, fakeFeeds)
}
