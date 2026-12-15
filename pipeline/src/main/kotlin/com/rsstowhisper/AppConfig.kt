package com.rsstowhisper

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.fasterxml.jackson.module.kotlin.readValue
import com.rsstowhisper.external.Transcriber
import java.io.File

@JsonIgnoreProperties(ignoreUnknown = true)
data class AppConfig(
    val verbose: Boolean = false,
    val dataDirectory: String = "",
    /** Where the mp3s go, under the same `<podcast>/<episode>` layout. Blank means [dataDirectory]. */
    val audioDirectory: String = "",
    val whisperServerUrl: String = "",
    /** A label recorded with each decode; the server does not report which model it loaded. */
    val whisperModel: String? = null,
    val skipAfterConsecutive: Int = 20,
    val excludeTitleKeywords: List<String> = DEFAULT_EXCLUDE_TITLE_KEYWORDS,
    val minEpisodeDurationSeconds: Int = 150,
    val recoverOrphans: Boolean = true,
    /** 0 means no limit. Counted across the whole run, not per podcast. */
    val orphanRecoveryLimit: Int = 0,
    /** Fallback for podcasts that do not set their own. See [PodcastConfig.language]. */
    val language: String = Transcriber.DEFAULT_LANGUAGE,
    /**
     * Written in [language]. Null is not "the English default in this language":
     * it means nothing was set, so the built-in English prompt applies and stays
     * bound to English.
     */
    val initialPrompt: String? = null,
    val qualityRetry: Boolean = true,
    /**
     * Decode first with no earlier text in context, which stops the loops and
     * stretch-copies conditioning feeds. It drops the initial prompt too, so a
     * flagged result is retried with it.
     */
    val decodeWithoutHistory: Boolean = false,
    /** whisper.cpp's `whisper-vad-speech-segments` and a Silero model, so window repair can tell silence from speech. */
    val vadBinary: String? = null,
    val vadModel: String? = null,
    /** A folder of what VAD heard in each episode, read before running it and written after: `<podcast>__<episode>.json`. */
    val vadCache: String? = null,
    /** A Python with sherpa-onnx, and its two models: speaker turns from the bundled `diarize.py`, for the diarize command and new decodes. */
    val diarizePython: String? = null,
    val diarizeSegmentationModel: String? = null,
    val diarizeEmbeddingModel: String? = null,
    /** CPU threads for each diarization; several runners at fewer threads each get through more episodes. */
    val diarizeThreads: Int = 4,
    /** With VAD, decode each episode as its speech cut into chunks of one window each, rather than whole. */
    val chunkedDecode: Boolean = true,
    /** Chromaprint's `fpcalc`, to find the sounds a show plays in episode after episode. */
    val fingerprintBinary: String? = null,
    /** A folder of each episode's fingerprint, read before running fpcalc and written after: `<podcast>__<episode>.fp`. */
    val fingerprintCache: String? = null,
    /** A folder of the recurring sounds Barry named, one `<show directory>.json` per show. */
    val recurringAudio: String? = null,
    /** A folder of the voices Barry named, one `<show directory>.json` per show; each diarized speaker is matched against them. */
    val voices: String? = null,
    /** Set by --dry-run only; pods.yaml cannot turn this on. */
    val dryRun: Boolean = false,
    /** POSTed the run's summary line as text/plain when set. See [Notifier]. */
    val notifyUrl: String? = null,
    val podcasts: List<PodcastConfig> = emptyList(),
) {
    /**
     * A prompt biases vocabulary as well as style, so one sent against the wrong
     * language contaminates the transcript -- and under "auto" it skews whisper's
     * own detection before it decodes anything. Silently dropping it would leave
     * a feed thinking it has the punctuation lever when it does not.
     */
    internal fun validate() {
        require((vadBinary == null) == (vadModel == null)) { "vad_binary and vad_model are set together or not at all" }
        require(listOf(diarizePython, diarizeSegmentationModel, diarizeEmbeddingModel).map { it == null }.toSet().size == 1) {
            "diarize_python, diarize_segmentation_model and diarize_embedding_model are set together or not at all"
        }
        require(diarizeThreads >= 1) { "diarize_threads must be at least 1" }
        require(recurringAudio == null || fingerprintBinary != null) { "recurring_audio needs fingerprint_binary to find its sounds" }
        checkShowDirectories()
        checkLanguage(language, "The top-level language")
        for (podcast in podcasts) {
            podcast.language?.let { checkLanguage(it, "${podcast.name}'s language") }
        }
        if (!initialPrompt.isNullOrBlank() && language.lowercase() == Transcriber.AUTO_LANGUAGE) {
            error("initial_prompt is set but language is \"auto\", so there is no language it is written in")
        }
        for (podcast in podcasts) {
            val prompt = podcast.initialPrompt ?: continue
            if (prompt.isBlank()) continue
            val podcastLanguage =
                podcast.language
                    ?: error("${podcast.name} sets initial_prompt but no language, so there is no language it is written in")
            if (podcastLanguage.lowercase() == Transcriber.AUTO_LANGUAGE) {
                error("${podcast.name} sets initial_prompt but its language is \"auto\", which never takes a prompt")
            }
        }
    }

    /** A show's directory is its slugged name, so the slug must exist and be its own. */
    private fun checkShowDirectories() {
        val seen = mutableMapOf<String, String>()
        for (podcast in podcasts) {
            val dir = escapeFilename(podcast.name).lowercase()
            if (dir.isEmpty()) {
                error("${podcast.name} has no ASCII letters or digits to name its directory; rename it in pods.yaml")
            }
            seen.put(dir, podcast.name)?.let {
                error("${podcast.name} and $it would share the directory ${escapeFilename(podcast.name)}")
            }
        }
    }

    /**
     * whisper.cpp looks the code up in a map and its caller never checks the
     * result: an unmatched one returns -1, which is added to the language
     * token's base index, so the decode proceeds with the wrong token and
     * nothing reports it. The quality gate cannot catch it either -- a
     * wrong-language decode can be fluent, punctuated and loop-free.
     */
    private fun checkLanguage(
        value: String,
        what: String,
    ) {
        val code = value.lowercase()
        if (code == Transcriber.AUTO_LANGUAGE || code in Transcriber.SUPPORTED_LANGUAGES) return
        error(
            "$what is \"$value\". Use an ISO 639-1 code (\"en\", \"fr\", \"de\") or \"auto\". A region " +
                "tag like \"en-US\" or a 639-2 code like \"eng\" would decode in the wrong language; a " +
                "name like \"english\" decodes correctly but is refused, since the initial prompt is " +
                "matched on the code.",
        )
    }

    internal val audioRoot: String
        get() = audioDirectory.ifBlank { dataDirectory }

    /** The prompt sent when no podcast overrides it. */
    internal val defaultPrompt: String
        get() = initialPrompt ?: Transcriber.DEFAULT_INITIAL_PROMPT

    /**
     * The language [defaultPrompt] is written in.
     *
     * Only a prompt that was actually set belongs to [language]. The built-in
     * one is English prose, so pairing it with a non-English `language` would
     * send English text into a French decode -- the contamination the
     * prompt-matching rule exists to prevent.
     */
    internal val defaultPromptLanguage: String
        get() = if (initialPrompt != null) language else Transcriber.DEFAULT_LANGUAGE

    companion object {
        // Whole-word matches only: a substring match on "repeat" also swallows
        // "Repeating FRB Mystery", and "archives" swallows "Inside the Archives".
        val DEFAULT_EXCLUDE_TITLE_KEYWORDS =
            listOf(
                "trailer",
                "introducing",
                "encore",
                "classic episode",
                "rewind",
                "re-release",
                "re-run",
                "rerun",
                "rebroadcast",
                "best of",
                "repeat",
                "replay",
                "from the archives",
            )

        private val mapper =
            ObjectMapper(YAMLFactory())
                .registerModule(KotlinModule.Builder().build())
                .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)

        internal fun load(overrides: ConfigOverrides): AppConfig = load(overrides, loadDotEnv())

        internal fun load(env: Map<String, String>): AppConfig = load(ConfigOverrides(), env)

        internal fun load(
            overrides: ConfigOverrides,
            env: Map<String, String>,
        ): AppConfig {
            val configPath =
                overrides.configPath
                    ?: env["PIPELINE_CONFIG_PATH"]
                    ?: error("PIPELINE_CONFIG_PATH must be set in .env, or passed as --config")
            val dataDirectory =
                overrides.dataDirectory
                    ?: env["PIPELINE_DATA_DIRECTORY"]
                    ?: error("PIPELINE_DATA_DIRECTORY must be set in .env, or passed as --data-dir")
            val audioDirectory =
                overrides.audioDirectory
                    ?: env["PIPELINE_AUDIO_DIRECTORY"]?.takeIf { it.isNotBlank() }
                    ?: dataDirectory
            val whisperServerUrl =
                overrides.whisperServerUrl
                    ?: env["PIPELINE_WHISPER_SERVER_URL"]
                    ?: error("PIPELINE_WHISPER_SERVER_URL must be set in .env, or passed as --whisper-url")
            // Blank means "not set" -- an empty PIPELINE_VERBOSE= line must fall
            // through to pods.yaml rather than forcing it off via toBoolean().
            val envVerbose = env["PIPELINE_VERBOSE"]?.takeIf { it.isNotBlank() }?.toBoolean()

            val raw: AppConfig = mapper.readValue(File(configPath))
            raw.validate()
            return raw.copy(
                dataDirectory = dataDirectory,
                audioDirectory = audioDirectory,
                whisperServerUrl = whisperServerUrl,
                whisperModel =
                    overrides.whisperModel
                        ?: env["PIPELINE_WHISPER_MODEL"]?.takeIf { it.isNotBlank() }
                        ?: raw.whisperModel,
                verbose = overrides.verbose ?: envVerbose ?: raw.verbose,
                recoverOrphans = overrides.recoverOrphans ?: raw.recoverOrphans,
                orphanRecoveryLimit = overrides.orphanRecoveryLimit ?: raw.orphanRecoveryLimit,
                qualityRetry = overrides.qualityRetry ?: raw.qualityRetry,
                dryRun = overrides.dryRun,
            )
        }

        internal fun loadDotEnv(): Map<String, String> {
            // Support running from the repo root or from inside pipeline/ (e.g. installDist).
            val file =
                sequenceOf(File("pipeline/.env"), File(".env"))
                    .firstOrNull { it.exists() }
                    ?: return emptyMap()
            return loadDotEnv(file.readText())
        }

        internal fun loadDotEnv(content: String): Map<String, String> =
            content
                .lines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .mapNotNull { line ->
                    val equalsAt = line.indexOf('=')
                    if (equalsAt < 0) null else line.substring(0, equalsAt).trim() to line.substring(equalsAt + 1).trim()
                }.toMap()
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class PodcastConfig(
    val name: String,
    val url: String,
    val collections: List<String> = emptyList(),
    val excludes: List<String> = emptyList(),
    val minEpisodeDurationSeconds: Int? = null,
    /**
     * ISO 639-1 code for this feed, or "auto" to let whisper detect it.
     * Null falls back to the top-level `language` in pods.yaml.
     */
    val language: String? = null,
    /**
     * Written in this podcast's [language], which it must therefore set.
     * Keep it generic: a prompt biases vocabulary as well as style.
     */
    val initialPrompt: String? = null,
)
