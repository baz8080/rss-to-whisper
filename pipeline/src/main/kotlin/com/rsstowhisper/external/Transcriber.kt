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
    /** The longest cue, in characters. Without one, whisper.cpp can return a whole episode as a single cue. */
    private val maxLen: Int = DEFAULT_MAX_LEN,
    /**
     * Whisper's `initial_prompt`. It stops whisper dropping punctuation for a whole episode. Keep it generic:
     * it biases vocabulary as well as style. The README has the measurements.
     */
    private val initialPrompt: String = DEFAULT_INITIAL_PROMPT,
    /** The language [initialPrompt] is written in. The prompt goes only with a decode in that language. */
    private val promptLanguage: String = DEFAULT_LANGUAGE,
    /**
     * Beam width. 1 is greedy, the server's default, and can repeat one phrase for minutes.
     * The README has the trial behind the default.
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
        extraFields: Map<String, String> = emptyMap(),
        /** Sent in place of the file, and [window] with it: whisper then returns times from the clip's start. */
        clip: Mp3Clip? = null,
    ): String {
        val fields = requestFields(language, prompt, conditioned, window.takeIf { clip == null }, extraFields)
        val response = send(inferenceRequest(audioPath, clip, fields))
        return response.use { bodyTextOrThrow(it) }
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

    private fun bodyTextOrThrow(response: Response): String {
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
        extraFields: Map<String, String> = emptyMap(),
    ): Map<String, String> {
        // whisper.cpp looks the code up in a map keyed by lower case and never
        // checks the result: an unmatched one returns -1, which its caller adds
        // to the language token's base index, so "EN" selects the wrong token
        // rather than failing. Only a hand-edited pods.yaml can produce one.
        val languageCode = language.lowercase()

        val fields = fieldsInEveryRequest(languageCode)
        fields += extraFields
        if (window != null) {
            fields["offset_t"] = window.offsetMillis.toString()
            fields["duration"] = window.durationMillis.toString()
        }
        if (!conditioned) {
            fields["max_context"] = "0"
            return fields
        }

        val effectivePrompt = promptFor(languageCode, prompt)
        if (effectivePrompt.isNotBlank()) {
            fields["prompt"] = effectivePrompt
            // Without this the prompt conditions only the first window: 13 of 13 episodes fixed with it, 12 without.
            fields["carry_initial_prompt"] = "true"
        } else if (initialPrompt.isNotBlank() || prompt != null) {
            logger.debug("Decoding as {}; no prompt is being sent", languageCode)
        }
        return fields
    }

    /** The README gives the reason for each field. */
    private fun fieldsInEveryRequest(languageCode: String): LinkedHashMap<String, String> {
        val fields = linkedMapOf("language" to languageCode)
        // Word times come only with verbose_json. The VTT is rendered from it.
        fields["response_format"] = "verbose_json"
        // Sent although it is off: a field left out takes whatever the server was started with.
        // With VAD on, word times are early by the length of the silence it removed.
        fields["vad"] = "false"
        // whisper.cpp ignores max_len unless token_timestamps is on.
        fields["token_timestamps"] = "true"
        fields["max_len"] = maxLen.toString()
        fields["split_on_word"] = "true"
        fields["beam_size"] = beamSize.toString()
        return fields
    }

    private fun promptFor(
        languageCode: String,
        prompt: String?,
    ): String =
        // A prompt biases vocabulary, so it goes only with its own language. Under "auto" it would also
        // skew whisper's language detection, so none is sent, whatever the caller passed.
        when {
            languageCode == AUTO_LANGUAGE -> ""
            prompt != null -> prompt
            languageCode == promptLanguage.lowercase() -> initialPrompt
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
