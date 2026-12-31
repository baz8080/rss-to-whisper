package com.rsstowhisper.pipeline

import com.rsstowhisper.PodcastConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WhisperModelWarningTest {
    private val podcasts = listOf(PodcastConfig(name = "Show", url = "https://feed"))

    private fun entries(count: Int) = makeFeed(*(1..count).map { makeEntry("Episode $it") }.toTypedArray())

    private fun modelWarnings(block: () -> Unit) = logged(block).filter { MODEL_WARNING in it }

    private fun episodePaths(dataDir: Path) =
        Files.list(dataDir.resolve("Show")).use { episodes -> episodes.map { it.toString() }.toList() }

    @Test
    fun `a run with no whisper model named warns once`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) = buildPipeline(tempDir, podcasts, entries(3))

        val warnings = modelWarnings { assertTrue(pipeline.run()) }

        assertEquals(3, txSvc.calls.size)
        assertEquals(1, warnings.size, "logged: $warnings")
    }

    @Test
    fun `a blank whisper model counts as not named`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, _, _) = buildPipeline(tempDir, podcasts, entries(1), whisperModel = " ")

        assertEquals(1, modelWarnings { pipeline.run() }.size)
    }

    @Test
    fun `a run that names its whisper model does not warn`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, _, _) = buildPipeline(tempDir, podcasts, entries(1), whisperModel = "ggml-large-v3")

        assertEquals(emptyList(), modelWarnings { pipeline.run() })
    }

    @Test
    fun `a dry run does not warn about the whisper model`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, _, _) = buildPipeline(tempDir, podcasts, entries(1), dryRun = true)

        assertEquals(emptyList(), modelWarnings { pipeline.run() })
    }

    @Test
    fun `retranscribing with no whisper model named warns once`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, _, _) = buildPipeline(tempDir, podcasts, entries(2))
        pipeline.run()
        val episodes = episodePaths(tempDir)

        val warnings = modelWarnings { pipeline.retranscribe(RetranscribeRequest(paths = episodes)) }

        assertEquals(2, episodes.size)
        assertEquals(1, warnings.size, "logged: $warnings")
    }

    @Test
    fun `naming speakers does not warn about the whisper model`(
        @TempDir tempDir: Path,
    ) {
        val data = Files.createDirectories(tempDir.resolve("data"))
        val voices = Files.createDirectories(tempDir.resolve("voices"))
        val (pipeline, _, _) = buildPipeline(data, podcasts, entries(1), voices = voices)
        pipeline.run()

        val messages =
            logged { pipeline.retranscribe(RetranscribeRequest(paths = episodePaths(data), mode = RetranscribeMode.NameSpeakers)) }

        assertTrue(messages.any { "Naming the speakers of 1 episodes" in it }, "logged: $messages")
        assertFalse(messages.any { MODEL_WARNING in it }, "logged: $messages")
    }

    private companion object {
        const val MODEL_WARNING = "No whisper model is named"
    }
}
