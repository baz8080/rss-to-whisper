package com.rsstowhisper

import com.rsstowhisper.external.Transcriber
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppConfigTest {
    @Test
    fun `loadDotEnv parses key=value pairs`() {
        val result =
            AppConfig.loadDotEnv(
                """
                FOO=bar
                BAZ=qux
                """.trimIndent(),
            )
        assertEquals(mapOf("FOO" to "bar", "BAZ" to "qux"), result)
    }

    @Test
    fun `loadDotEnv ignores blank lines and comments`() {
        val result =
            AppConfig.loadDotEnv(
                """
                # a comment
                FOO=bar

                # another comment
                BAZ=qux
                """.trimIndent(),
            )
        assertEquals(mapOf("FOO" to "bar", "BAZ" to "qux"), result)
    }

    @Test
    fun `loadDotEnv handles empty input`() {
        assertEquals(emptyMap(), AppConfig.loadDotEnv(""))
    }

    @Test
    fun `load overrides dataDirectory and whisperServerUrl from env`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("data_directory: from-yaml\nwhisper_server_url: from-yaml\nverbose: false\n")

        val config =
            AppConfig.load(
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/env/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://env-whisper",
                ),
            )

        assertEquals("/env/data", config.dataDirectory)
        assertEquals("http://env-whisper", config.whisperServerUrl)
    }

    @Test
    fun `audio goes to the data directory unless PIPELINE_AUDIO_DIRECTORY is set`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("podcasts: []\n")
        val env =
            mapOf(
                "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                "PIPELINE_DATA_DIRECTORY" to "/env/data",
                "PIPELINE_WHISPER_SERVER_URL" to "http://env-whisper",
            )

        assertEquals("/env/data", AppConfig.load(env).audioRoot)
        assertEquals("/env/data", AppConfig.load(env + ("PIPELINE_AUDIO_DIRECTORY" to "")).audioRoot)
        assertEquals("/env/audio", AppConfig.load(env + ("PIPELINE_AUDIO_DIRECTORY" to "/env/audio")).audioRoot)
        assertEquals(
            "/args/audio",
            AppConfig.load(ConfigOverrides(audioDirectory = "/args/audio"), env + ("PIPELINE_AUDIO_DIRECTORY" to "/env/audio")).audioRoot,
        )
    }

    /**
     * The shipped example is what people copy, so it has to parse against the
     * real schema -- a key that silently doesn't bind is invisible until someone
     * wonders why their setting does nothing.
     */
    @Test
    fun `load parses the shipped pods yaml example`() {
        val example =
            listOf(File("../pods.yaml.example"), File("pods.yaml.example"))
                .firstOrNull { it.exists() }
                ?: error("pods.yaml.example not found relative to the test working directory")

        val config =
            AppConfig.load(
                mapOf(
                    "PIPELINE_CONFIG_PATH" to example.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                ),
            )

        assertEquals(20, config.skipAfterConsecutive)
        assertEquals(150, config.minEpisodeDurationSeconds)
        assertTrue(config.recoverOrphans)
        assertEquals(0, config.orphanRecoveryLimit)
        assertEquals(AppConfig.DEFAULT_EXCLUDE_TITLE_KEYWORDS, config.excludeTitleKeywords)
        assertEquals("en", config.language)
        assertEquals(3, config.podcasts.size)
        assertEquals("Ask a Spaceman", config.podcasts[0].name)
        assertEquals(listOf("science", "space", "astrophysics"), config.podcasts[0].collections)
        assertEquals(null, config.podcasts[0].minEpisodeDurationSeconds)
        assertEquals(0, config.podcasts[1].minEpisodeDurationSeconds)
        // Null is what makes the podcast inherit the top-level language.
        assertEquals(null, config.podcasts[0].language)
        assertEquals("fr", config.podcasts[2].language)
    }

    @Test
    fun `load sets verbose from env`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("verbose: false\n")

        val config =
            AppConfig.load(
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                    "PIPELINE_VERBOSE" to "true",
                ),
            )

        assertEquals(true, config.verbose)
    }

    @Test
    fun `load defaults verbose to false when absent`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("podcasts: []\n")

        val config =
            AppConfig.load(
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                ),
            )

        assertEquals(false, config.verbose)
    }

    @Test
    fun `load keeps yaml verbose when env var is absent`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("verbose: true\n")

        val config =
            AppConfig.load(
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                ),
            )

        assertEquals(true, config.verbose)
    }

    @Test
    fun `load lets env verbose override yaml verbose`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("verbose: true\n")

        val config =
            AppConfig.load(
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                    "PIPELINE_VERBOSE" to "false",
                ),
            )

        assertEquals(false, config.verbose)
    }

    @Test
    fun `load keeps yaml verbose when env var is blank`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("verbose: true\n")

        val config =
            AppConfig.load(
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                    "PIPELINE_VERBOSE" to "",
                ),
            )

        assertEquals(true, config.verbose)
    }

    @Test
    fun `load lets args override env for every value`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("verbose: false\n")
        val argsYaml = tmp.resolve("args.yaml").toFile()
        argsYaml.writeText("verbose: false\nskip_after_consecutive: 7\n")

        val config =
            AppConfig.load(
                ConfigOverrides(
                    configPath = argsYaml.absolutePath,
                    dataDirectory = "/args/data",
                    whisperServerUrl = "http://args-whisper",
                    verbose = true,
                ),
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/env/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://env-whisper",
                    "PIPELINE_VERBOSE" to "false",
                ),
            )

        assertEquals(7, config.skipAfterConsecutive)
        assertEquals("/args/data", config.dataDirectory)
        assertEquals("http://args-whisper", config.whisperServerUrl)
        assertEquals(true, config.verbose)
    }

    @Test
    fun `load works from args alone with no env at all`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("podcasts: []\n")

        val config =
            AppConfig.load(
                ConfigOverrides(
                    configPath = yaml.absolutePath,
                    dataDirectory = "/args/data",
                    whisperServerUrl = "http://args-whisper",
                ),
                emptyMap(),
            )

        assertEquals("/args/data", config.dataDirectory)
        assertEquals("http://args-whisper", config.whisperServerUrl)
        assertEquals(false, config.verbose)
    }

    @Test
    fun `load lets --no-verbose override a true env var`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("verbose: true\n")

        val config =
            AppConfig.load(
                ConfigOverrides(verbose = false),
                mapOf(
                    "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                    "PIPELINE_DATA_DIRECTORY" to "/data",
                    "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                    "PIPELINE_VERBOSE" to "true",
                ),
            )

        assertEquals(false, config.verbose)
    }

    @Test
    fun `load errors when PIPELINE_CONFIG_PATH is missing`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                AppConfig.load(
                    mapOf(
                        "PIPELINE_DATA_DIRECTORY" to "/data",
                        "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                    ),
                )
            }
        assertEquals("PIPELINE_CONFIG_PATH must be set in .env, or passed as --config", failure.message)
    }

    @Test
    fun `load errors when PIPELINE_DATA_DIRECTORY is missing`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("podcasts: []\n")

        val failure =
            assertFailsWith<IllegalStateException> {
                AppConfig.load(
                    mapOf(
                        "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                        "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
                    ),
                )
            }
        assertEquals("PIPELINE_DATA_DIRECTORY must be set in .env, or passed as --data-dir", failure.message)
    }

    @Test
    fun `load errors when PIPELINE_WHISPER_SERVER_URL is missing`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("podcasts: []\n")

        val failure =
            assertFailsWith<IllegalStateException> {
                AppConfig.load(
                    mapOf(
                        "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                        "PIPELINE_DATA_DIRECTORY" to "/data",
                    ),
                )
            }
        assertEquals("PIPELINE_WHISPER_SERVER_URL must be set in .env, or passed as --whisper-url", failure.message)
    }

    @Test
    fun `orphan recovery is on unless pods yaml or a flag turns it off`(
        @TempDir tempDir: Path,
    ) {
        val yaml = tempDir.resolve("pods.yaml").toFile()
        yaml.writeText("recover_orphans: false\norphan_recovery_limit: 25\n")
        val env =
            mapOf(
                "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                "PIPELINE_DATA_DIRECTORY" to "/data",
                "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
            )

        assertFalse(AppConfig.load(env).recoverOrphans)
        assertEquals(25, AppConfig.load(env).orphanRecoveryLimit)

        // The flag wins over pods.yaml, same as every other setting.
        val overridden = AppConfig.load(ConfigOverrides(recoverOrphans = true, orphanRecoveryLimit = 5), env)
        assertTrue(overridden.recoverOrphans)
        assertEquals(5, overridden.orphanRecoveryLimit)
    }

    private fun configWith(
        tmp: Path,
        body: String,
    ): AppConfig {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText(body)
        return AppConfig.load(
            mapOf(
                "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                "PIPELINE_DATA_DIRECTORY" to "/data",
                "PIPELINE_WHISPER_SERVER_URL" to "http://whisper",
            ),
        )
    }

    @Test
    fun `a podcast can supply its own initial prompt`(
        @TempDir tmp: Path,
    ) {
        val config =
            configWith(
                tmp,
                """
                language: en
                podcasts:
                - name: Une Emission
                  url: https://example.com/fr.rss
                  language: fr
                  initial_prompt: Bonjour, et bienvenue dans cette emission.
                """.trimIndent(),
            )

        assertEquals("Bonjour, et bienvenue dans cette emission.", config.podcasts.single().initialPrompt)
    }

    @Test
    fun `the default prompt is the English one, bound to English`(
        @TempDir tmp: Path,
    ) {
        val config = configWith(tmp, "language: en" + System.lineSeparator())

        assertNull(config.initialPrompt)
        assertEquals(Transcriber.DEFAULT_INITIAL_PROMPT, config.defaultPrompt)
        assertEquals("en", config.defaultPromptLanguage)
    }

    /**
     * The built-in prompt is English prose. Binding it to a non-English
     * top-level language would send English text into that decode, which is the
     * contamination the prompt-matching rule exists to prevent.
     */
    @Test
    fun `a non-English top-level language does not adopt the built-in English prompt`(
        @TempDir tmp: Path,
    ) {
        val config = configWith(tmp, "language: fr" + System.lineSeparator())

        assertEquals("en", config.defaultPromptLanguage)
    }

    @Test
    fun `a top-level prompt that was set belongs to the top-level language`(
        @TempDir tmp: Path,
    ) {
        val config =
            configWith(
                tmp,
                "language: fr" + System.lineSeparator() + "initial_prompt: Bonjour, et bienvenue.",
            )

        assertEquals("Bonjour, et bienvenue.", config.defaultPrompt)
        assertEquals("fr", config.defaultPromptLanguage)
    }

    /** Nothing was set, so there is no prompt to complain about. */
    @Test
    fun `auto with no prompt of its own loads`(
        @TempDir tmp: Path,
    ) {
        val config = configWith(tmp, "language: auto" + System.lineSeparator())

        assertEquals("auto", config.language)
        assertNull(config.initialPrompt)
    }

    @Test
    fun `a prompt against auto is refused rather than silently dropped`(
        @TempDir tmp: Path,
    ) {
        val failure =
            assertFailsWith<IllegalStateException> {
                configWith(tmp, "language: auto" + System.lineSeparator() + "initial_prompt: Hello there.")
            }
        assertTrue(failure.message!!.contains("auto"), failure.message!!)
    }

    @Test
    fun `a podcast prompt with no language of its own is refused`(
        @TempDir tmp: Path,
    ) {
        val failure =
            assertFailsWith<IllegalStateException> {
                configWith(
                    tmp,
                    """
                    podcasts:
                    - name: Une Emission
                      url: https://example.com/fr.rss
                      initial_prompt: Bonjour.
                    """.trimIndent(),
                )
            }
        assertTrue(failure.message!!.contains("Une Emission"), failure.message!!)
    }

    @Test
    fun `a podcast prompt against auto is refused`(
        @TempDir tmp: Path,
    ) {
        val failure =
            assertFailsWith<IllegalStateException> {
                configWith(
                    tmp,
                    """
                    podcasts:
                    - name: Mixed Show
                      url: https://example.com/x.rss
                      language: auto
                      initial_prompt: Bonjour.
                    """.trimIndent(),
                )
            }
        assertTrue(failure.message!!.contains("Mixed Show"), failure.message!!)
    }

    @Test
    fun `every code whisper recognises is accepted`(
        @TempDir tmp: Path,
    ) {
        for (code in listOf("en", "fr", "de", "yue", "haw", "auto", "EN", "Auto")) {
            assertEquals(code, configWith(tmp, "language: $code").language, "rejected $code")
        }
    }

    /**
     * whisper answers -1 for an unmatched code and its caller adds that to the
     * language token's base index, so the decode runs in the wrong language and
     * nothing says so. The quality gate cannot catch it: a wrong-language decode
     * can be fluent, punctuated and loop-free.
     */
    @Test
    fun `a code whisper does not recognise is refused at load`(
        @TempDir tmp: Path,
    ) {
        for (bad in listOf("en-US", "pt-BR", "eng", "deu", "eb", "fr ")) {
            val failure =
                assertFailsWith<IllegalStateException>("accepted $bad") {
                    configWith(tmp, "language: \"$bad\"")
                }
            assertTrue(failure.message!!.contains(bad), failure.message!!)
        }
    }

    /**
     * whisper does accept a full name -- whisper_lang_id falls back to matching
     * g_lang's values -- so this one decodes correctly and is refused anyway:
     * the initial prompt is matched on the code, so a name would silently drop
     * the lever that fixes unpunctuated decodes.
     */
    @Test
    fun `a language name is refused even though whisper would accept it`(
        @TempDir tmp: Path,
    ) {
        val failure = assertFailsWith<IllegalStateException> { configWith(tmp, "language: english") }
        assertTrue(failure.message!!.contains("english"), failure.message!!)
    }

    @Test
    fun `a podcast name with no ASCII letters is refused at load`(
        @TempDir tmp: Path,
    ) {
        val failure =
            assertFailsWith<IllegalStateException> {
                configWith(tmp, "podcasts:\n- name: \"\u65e5\u672c\u306e\u8a71\"\n  url: https://example.com/a.rss")
            }
        assertTrue(failure.message!!.contains("ASCII"), failure.message!!)
    }

    @Test
    fun `two podcasts whose names slug alike are refused at load`(
        @TempDir tmp: Path,
    ) {
        val failure =
            assertFailsWith<IllegalStateException> {
                configWith(
                    tmp,
                    "podcasts:\n- name: Caf\u00e9 Talk\n  url: https://a\n- name: cafe talk\n  url: https://b",
                )
            }
        assertTrue(failure.message!!.contains("would share"), failure.message!!)
    }

    @Test
    fun `a podcast's own language is validated too`(
        @TempDir tmp: Path,
    ) {
        val failure =
            assertFailsWith<IllegalStateException> {
                configWith(
                    tmp,
                    """
                    podcasts:
                    - name: Une Emission
                      url: https://example.com/fr.rss
                      language: francais
                    """.trimIndent(),
                )
            }
        assertTrue(failure.message!!.contains("Une Emission"), failure.message!!)
    }

    @Test
    fun `a partial diarize config is refused, and a whole or absent one is not`() {
        val whole = AppConfig(diarizePython = "python3", diarizeSegmentationModel = "seg/model.onnx", diarizeEmbeddingModel = "emb/a.onnx")

        whole.validate()
        AppConfig().validate()
        for (
        partial in
        listOf(
            whole.copy(diarizePython = null),
            whole.copy(diarizeSegmentationModel = null),
            whole.copy(diarizeEmbeddingModel = null),
            AppConfig(diarizePython = "python3"),
        )
        ) {
            val error = assertFailsWith<IllegalArgumentException> { partial.validate() }
            assertTrue("set together or not at all" in error.message.orEmpty())
        }
    }

    @Test
    fun `diarize_threads must be at least one`() {
        AppConfig(diarizeThreads = 2).validate()
        val error = assertFailsWith<IllegalArgumentException> { AppConfig(diarizeThreads = 0).validate() }
        assertTrue("diarize_threads" in error.message.orEmpty())
    }

    @Test
    fun `recurring_audio needs fingerprint_binary`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("recurring_audio: /refs\n")
        val env =
            mapOf(
                "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                "PIPELINE_DATA_DIRECTORY" to "/data",
                "PIPELINE_WHISPER_SERVER_URL" to "http://w",
            )
        assertFailsWith<IllegalArgumentException> { AppConfig.load(env) }
        yaml.writeText("recurring_audio: /refs\nfingerprint_binary: /bin/fpcalc\n")
        assertEquals("/refs", AppConfig.load(env).recurringAudio)
    }

    @Test
    fun `voices is read from pods_yaml`(
        @TempDir tmp: Path,
    ) {
        val yaml = tmp.resolve("pods.yaml").toFile()
        yaml.writeText("voices: /voices\n")
        val env =
            mapOf(
                "PIPELINE_CONFIG_PATH" to yaml.absolutePath,
                "PIPELINE_DATA_DIRECTORY" to "/data",
                "PIPELINE_WHISPER_SERVER_URL" to "http://w",
            )
        assertEquals("/voices", AppConfig.load(env).voices)
    }
}
