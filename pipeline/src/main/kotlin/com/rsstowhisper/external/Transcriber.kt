package com.rsstowhisper.external

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Nothing was decoded at all: the server could not be reached, or would not answer. */
open class TranscriberUnavailable(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

data class TimeWindow(
    val start: Double,
    val end: Double,
) {
    val offsetMillis: Long get() = Math.round(start * 1000)
    val durationMillis: Long get() = Math.round((end - start) * 1000)
}

/** The server answered with word times no transcript can use, and will for every decode until it is restarted. */
class WordTimesMisplaced(
    message: String,
) : TranscriberUnavailable(message)

open class Transcriber(
    private val serverUrl: String,
    private val httpClient: OkHttpClient =
        OkHttpClient
            .Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.MINUTES)
            .writeTimeout(30, TimeUnit.MINUTES)
            .build(),
    /**
     * Maximum segment length in characters. Without this, whisper.cpp will
     * happily emit a single segment spanning an entire episode -- 139 episodes
     * in the corpus are one cue covering the whole show, the worst over 7,200
     * seconds. A cue that long cannot carry a usable timestamp.
     *
     * ~200 characters is roughly 30-40 words, about 12 seconds of speech, so
     * it only bites on the runaway cases.
     */
    private val maxLen: Int = DEFAULT_MAX_LEN,
    /**
     * Whisper's `initial_prompt`, carried into every decode window.
     *
     * Whisper intermittently drops into a mode where it emits no punctuation
     * and no capitals for an entire episode. That is not cosmetic: it segments
     * on sentence structure, so with no full stops the cue boundaries stop
     * tracking speech and every timestamp derived from them is unreliable. It
     * hit 654 episodes, and 13 survived every attempt to re-decode them.
     *
     * An initial prompt fixed **all 13**. Measured on the same set:
     *
     *   initial_prompt      13/13
     *   whisper large-v3    10/13
     *   best VAD parameter   9/13
     *   Silero VAD v6.2.0    6/13
     *   another threshold    0/13
     *
     * It works because this is a DECODER mode, not a segmentation problem --
     * every VAD setting only changes what audio reaches the decoder, while a
     * prompt conditions the decoder itself, and punctuation is a style.
     *
     * Deliberately generic prose. An initial prompt biases VOCABULARY as well
     * as style, so anything domain-specific would contaminate transcripts.
     * Verified on a repaired episode: zero occurrences of any prompt fragment,
     * word count within 5% of the original.
     */
    private val initialPrompt: String = DEFAULT_INITIAL_PROMPT,
    /**
     * The language [initialPrompt] is written in.
     *
     * A prompt is not language-neutral, so it only rides with a decode in its
     * own language -- see the guard in [transcribe]. Supplying a prompt in
     * another language means setting this to match it.
     */
    private val promptLanguage: String = DEFAULT_LANGUAGE,
    /**
     * Beam width. whisper.cpp runs
     * `strategy = beam_size > 1 ? BEAM_SEARCH : GREEDY`, and the server
     * defaults to greedy while whisper-cli defaults to 5 -- so adopting the
     * server silently put this pipeline on greedy decoding.
     *
     * Greedy's characteristic failure here is repetition: it locks onto a
     * phrase and emits it for minutes. Measured across the first eleven
     * regenerated shows it hits 0.7%-5.0% of episodes per show, and the repair
     * pass that cleans them up runs beam. That pass has now fixed **57 of 57**
     * such episodes, most on its first attempt.
     *
     * A paired trial on one show -- same audio, same model, same fields, only
     * this value moved -- found beam equal or better on healthy material:
     *
     *   median punctuation/word   0.1546 -> 0.1611
     *   sub-threshold loops       5 of 5 cleared
     *   a shredded episode        0.74 s/cue -> 2.42, punctuation 0.109 -> 0.208
     *   clamped / unpunctuated    0 either way
     *
     * The costs are real but small: roughly 30% more decode time, and about
     * 12% fewer cues. Coarser cues used to matter because the cue was the
     * floor on how precisely a span boundary could be placed; with per-word
     * times in `words.jsonl.gz` it no longer is.
     *
     * Set to 1 for greedy.
     */
    private val beamSize: Int = DEFAULT_BEAM_SIZE,
) {
    private val logger = LoggerFactory.getLogger(Transcriber::class.java)

    /**
     * The whisper.cpp server decodes the upload with miniaudio, which detects the
     * format from the content and resamples to 16 kHz mono itself, so the mp3 can
     * go straight up without a local ffmpeg pass.
     */
    open fun transcribe(
        audioPath: Path,
        language: String = DEFAULT_LANGUAGE,
        /** Overrides [initialPrompt]; written in [language] by construction, so it is not matched. */
        prompt: String? = null,
        conditioned: Boolean = true,
        window: TimeWindow? = null,
        retry: Map<String, String> = emptyMap(),
        /** Sent in place of the file, and [window] with it: whisper then returns times from the clip's start. */
        clip: Mp3Clip? = null,
    ): String {
        val fields = requestFields(language, prompt, conditioned, window.takeIf { clip == null }, retry)
        val response = send(inferenceRequest(audioPath, clip, fields))
        return response.use { transcriptOf(it) }
    }

    private fun inferenceRequest(
        audioPath: Path,
        clip: Mp3Clip?,
        fields: Map<String, String>,
    ): Request {
        val audio =
            clip?.bytes?.toRequestBody("audio/mpeg".toMediaType())
                ?: audioPath.toFile().asRequestBody("audio/mpeg".toMediaType())
        val bodyBuilder =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", audioPath.fileName.toString(), audio)
        fields.forEach { (name, value) -> bodyBuilder.addFormDataPart(name, value) }

        return Request
            .Builder()
            .url("$serverUrl/inference")
            .post(bodyBuilder.build())
            .build()
    }

    private fun send(request: Request): Response =
        try {
            httpClient.newCall(request).execute()
        } catch (error: IOException) {
            // Names the cause rather than asserting the server is down: a read
            // timeout and a local mp3 that will not open arrive the same way.
            throw TranscriberUnavailable(
                "Request to the whisper server at $serverUrl failed (${error.javaClass.simpleName}: ${error.message})",
                error,
            )
        }

    private fun transcriptOf(response: Response): String {
        val body =
            try {
                response.body?.string()
            } catch (error: IOException) {
                throw TranscriberUnavailable("The whisper server at $serverUrl stopped mid-response", error)
            }
        if (!response.isSuccessful) {
            val detail = "Whisper server returned ${response.code}: $body"
            // A status the server chose is about this request, not about the server.
            throw if (response.code in UPSTREAM_GONE_CODES) TranscriberUnavailable(detail) else RuntimeException(detail)
        }
        // A decode with no speech still returns a segment list; nothing at all is a broken server.
        return body?.takeIf { text -> text.isNotBlank() }
            ?: throw TranscriberUnavailable("Whisper server returned an empty body")
    }

    /** Every form field [transcribe] sends besides the audio, in order. Recorded with each decode. */
    open fun requestFields(
        language: String = DEFAULT_LANGUAGE,
        prompt: String? = null,
        /**
         * False decodes each window with no text before it. whisper.cpp then skips
         * the initial prompt too (n_max_text_ctx gates both), so none is sent.
         */
        conditioned: Boolean = true,
        /** Decode only this stretch of the file; whisper returns times from the file's start. */
        window: TimeWindow? = null,
        /** Fields on top of the usual ones, for a retry: since v1.9.4 the server answers a repeated request identically. */
        retry: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        // whisper.cpp looks the code up in a map keyed by lower case and never
        // checks the result: an unmatched one returns -1, which its caller adds
        // to the language token's base index, so "EN" selects the wrong token
        // rather than failing. Only a hand-edited pods.yaml can produce one.
        val code = language.lowercase()

        val fields = decodeFields(code)
        fields += retry
        if (window != null) {
            fields["offset_t"] = window.offsetMillis.toString()
            fields["duration"] = window.durationMillis.toString()
        }
        if (!conditioned) {
            fields["max_context"] = "0"
            return fields
        }

        val effectivePrompt = promptFor(code, prompt)
        if (effectivePrompt.isNotBlank()) {
            fields["prompt"] = effectivePrompt
            // Without this the prompt conditions only the FIRST window, so an
            // episode that degrades part-way through still degrades -- which is
            // exactly what a whole-episode failure looks like. 13/13 fixed with
            // it, 12/13 without.
            fields["carry_initial_prompt"] = "true"
        } else if (initialPrompt.isNotBlank() || prompt != null) {
            logger.debug("Decoding as {}; no prompt is being sent", code)
        }
        return fields
    }

    /** The fields every decode sends, whatever its prompt or window. */
    private fun decodeFields(code: String): LinkedHashMap<String, String> {
        val fields = linkedMapOf("language" to code)
        // verbose_json rather than vtt: per-word start/end are gated on
        // token_timestamps, which is already on below, so the decode
        // ALREADY computes these times and VTT discards them. A cue is
        // the finest a span boundary can be placed, and 13.4% of the
        // labelled advertisement airtime downstream currently sits in a
        // cue too long to resolve. Word times take that to ~0.2s.
        fields["response_format"] = "verbose_json"
        // Explicit, and off. server.cpp:833 overrides only the fields a
        // request actually sends, so omitting this silently inherits
        // whatever the server was launched with -- which is how the
        // corpus ended up with no record of its own VAD state.
        //
        // It has to be off: with VAD on, token timestamps stay in
        // VAD-compressed time while segment timestamps are remapped to
        // real time. Measured on one episode, the two drift apart from
        // -1.79s at the start to -6.51s by the end, the gap being the
        // silence VAD removed. Every word time would be early by a
        // growing, episode-dependent, invisible amount.
        fields["vad"] = "false"
        // whisper.cpp only applies max_len when token_timestamps is on:
        // the wrap call is nested inside `if (params.token_timestamps)`
        // in whisper_full. Sending max_len alone is silently ignored.
        fields["token_timestamps"] = "true"
        fields["max_len"] = maxLen.toString()
        // Cut on word boundaries rather than mid-token.
        fields["split_on_word"] = "true"
        fields["beam_size"] = beamSize.toString()
        return fields
    }

    private fun promptFor(
        code: String,
        prompt: String?,
    ): String =
        // The prompt rides only with the language it is written in. It biases
        // VOCABULARY as well as style (see [initialPrompt]), so conditioning a
        // French decode on English prose is exactly the contamination that
        // comment exists to avoid -- and it would be carried into every window.
        // For "auto" it is worse than useless: an English prompt skews whisper's
        // own language detection toward English before it decodes anything, so
        // the detection the setting exists to enable is what it would break.
        // Never under "auto", whatever the caller passed: an initial prompt skews
        // whisper's own language detection before it decodes anything.
        when {
            code == AUTO_LANGUAGE -> ""
            prompt != null -> prompt
            code == promptLanguage.lowercase() -> initialPrompt
            else -> ""
        }

    /** Whether anything is listening, asked once before a run commits to it. Any answer counts. */
    open fun ping(): Boolean {
        val request =
            try {
                Request
                    .Builder()
                    .url(serverUrl)
                    .get()
                    .build()
            } catch (error: IllegalArgumentException) {
                logger.error("Not a usable whisper server URL: {} ({})", serverUrl, error.message)
                return false
            }
        // The shared client's timeouts are sized for a decode, not for a preflight.
        val client =
            httpClient
                .newBuilder()
                .callTimeout(PING_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(PING_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()
        return try {
            client.newCall(request).execute().use { it.code !in UPSTREAM_GONE_CODES }
        } catch (error: IOException) {
            logger.debug("Whisper server at {} did not answer: {}", serverUrl, error.message)
            false
        }
    }

    companion object {
        const val DEFAULT_MAX_LEN = 200

        private const val PING_TIMEOUT_SECONDS = 15L

        /** The decoder is not there, as against it disliking one request. */
        private val UPSTREAM_GONE_CODES = setOf(502, 503, 504)

        /**
         * Whisper takes an ISO 639-1 code, or "auto" to detect from the audio.
         * Every feed in the corpus is English, so that stays the default and a
         * podcast opts out of it rather than into it.
         */
        const val DEFAULT_LANGUAGE = "en"

        /** Whisper detects the language from the audio. Never takes a prompt. */
        const val AUTO_LANGUAGE = "auto"

        /**
         * whisper.cpp's `g_lang` codes, hardcoded because the alternatives are
         * worse: a shape check would reject `haw` and `yue`, which are three
         * letters, and asking the server would put a network call in config
         * loading.
         *
         * It tracks a version rather than being fixed -- `yue` was added at one
         * point -- so a language a newer whisper gained has to be added here
         * before it can be used. Whisper's full names (`english`) are
         * deliberately absent: it accepts them, but the initial prompt is
         * matched on the code, so a name would silently drop the prompt.
         */
        val SUPPORTED_LANGUAGES: Set<String> =
            setOf(
                "af",
                "am",
                "ar",
                "as",
                "az",
                "ba",
                "be",
                "bg",
                "bn",
                "bo",
                "br",
                "bs",
                "ca",
                "cs",
                "cy",
                "da",
                "de",
                "el",
                "en",
                "es",
                "et",
                "eu",
                "fa",
                "fi",
                "fo",
                "fr",
                "gl",
                "gu",
                "ha",
                "haw",
                "he",
                "hi",
                "hr",
                "ht",
                "hu",
                "hy",
                "id",
                "is",
                "it",
                "ja",
                "jw",
                "ka",
                "kk",
                "km",
                "kn",
                "ko",
                "la",
                "lb",
                "ln",
                "lo",
                "lt",
                "lv",
                "mg",
                "mi",
                "mk",
                "ml",
                "mn",
                "mr",
                "ms",
                "mt",
                "my",
                "ne",
                "nl",
                "nn",
                "no",
                "oc",
                "pa",
                "pl",
                "ps",
                "pt",
                "ro",
                "ru",
                "sa",
                "sd",
                "si",
                "sk",
                "sl",
                "sn",
                "so",
                "sq",
                "sr",
                "su",
                "sv",
                "sw",
                "ta",
                "te",
                "tg",
                "th",
                "tk",
                "tl",
                "tr",
                "tt",
                "uk",
                "ur",
                "uz",
                "vi",
                "yi",
                "yo",
                "yue",
                "zh",
            )

        /** See [beamSize]. 1 is greedy, which is what the server defaults to. */
        const val DEFAULT_BEAM_SIZE = 5

        val RETRY_WARMER = mapOf("temperature" to "0.2")
        val RETRY_WIDER_BEAM = mapOf("beam_size" to "8")

        /** See [initialPrompt]. Ordinary punctuated prose, nothing domain-specific. */
        const val DEFAULT_INITIAL_PROMPT =
            "Hello, and welcome back to the show. Today we're going to talk about " +
                "a few different things, and I think you'll enjoy it. Let's get started."
    }
}
