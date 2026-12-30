package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.SpeechDetector
import com.rsstowhisper.external.TimeWindow
import com.rsstowhisper.external.WhisperRun
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.external.Word
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EpisodeRetimerTest {
    private val mapper = ObjectMapper()
    private val podcast = PodcastConfig(name = "Show", url = "https://feed")

    /** One word per whitespace token, spread across its cue. */
    private fun transcription(cues: List<Cue>): WhisperTranscription {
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

    private val loopText = " Welcome to the show, with your host."

    /** Two good cues, a four-cue loop, and three good cues after it. */
    private fun looping(): List<Cue> =
        listOf(
            Cue(0.0, 3.0, " So that is where the story begins."),
            Cue(3.0, 6.0, " We looked at the data again, carefully."),
        ) + (0 until 4).map { Cue(6.0 + it * 3, 9.0 + it * 3, loopText) } +
            listOf(
                Cue(18.0, 21.0, " And then we found something odd."),
                Cue(21.0, 24.0, " Nobody expected that part at all."),
                Cue(24.0, 27.0, " It changed everything for us."),
            )

    private fun episode(
        dataDir: Path,
        cues: List<Cue>,
    ): Path {
        val dir = dataDir.resolve("Show").resolve("2024-01-02-abcd1234-hello")
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("audio.mp3"), "fake-mp3-bytes")
        val base = transcription(cues)
        Files.writeString(
            dir.resolve("transcript.json"),
            mapper.writeValueAsString(mapOf("episode_transcript" to base.vtt, "_id" to "abcd1234")),
        )
        base.writeWords(dir.resolve(WhisperTranscription.WORDS_FILENAME))
        return dir
    }

    @Test
    fun `a pair from two decodes is not retimed`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, looping())
        Files.writeString(
            dir.resolve("transcript.json"),
            mapper.writeValueAsString(mapOf("episode_transcript" to transcription(looping().drop(1)).vtt)),
        )
        val before = Files.readString(dir.resolve("transcript.json"))
        val (pipeline, _, _) =
            buildPipeline(tempDir, listOf(podcast), feed = null, speechDetector = FakeSpeechDetector(listOf(TimeWindow(0.0, 27.0))))

        val log =
            logged { pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime())) }

        assertTrue(log.any { "Cannot retime" in it })
        assertEquals(before, Files.readString(dir.resolve("transcript.json")))
    }

    /** Measured: Citation Needed 2019-07-17, 12:59: " However" held 5 s before it is said. */
    @Test
    fun `retiming writes the pair with the words moved, whisper's filler left, and a record of them, without the whisper server`(
        @TempDir tempDir: Path,
    ) {
        val dir =
            episode(
                tempDir,
                listOf(
                    Cue(0.0, 3.0, " So that is where the story begins."),
                    Cue(3.0, 12.0, " However, college did teach."),
                    Cue(12.0, 40.0, " Thanks for watching."),
                ),
            )
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(podcast),
                feed = null,
                speechDetector = FakeSpeechDetector(listOf(TimeWindow(0.0, 2.9), TimeWindow(5.1, 12.0), TimeWindow(35.0, 40.0))),
            )

        pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime()))

        val json = mapper.readTree(Files.readString(dir.resolve("transcript.json")))
        assertTrue("00:00:04.800 --> 00:00:12.000\n However, college did teach." in json.path("episode_transcript").asText())
        assertTrue("00:00:12.000 --> 00:00:40.000\n Thanks for watching." in json.path("episode_transcript").asText())
        assertEquals(
            "retime",
            json
                .path("whisper_run")
                .path("repairs")[0]
                .path("kind")
                .asText(),
        )
        assertEquals(0, txSvc.calls.size)
        assertEquals(0, txSvc.pings)
        assertEquals(TranscriptPair.Consistent, TranscriptPair.check(dir))
    }

    @Test
    fun `a VAD that cannot run stops the batch before any target is decoded or marked`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, looping())
        val (pipeline, txSvc, _) =
            buildPipeline(tempDir, listOf(podcast), feed = null, speechDetector = FakeSpeechDetector(emptyList(), fails = true))

        val ok = pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime()))

        assertFalse(ok)
        assertEquals(0, txSvc.calls.size)
        assertFalse(Files.exists(dir.resolve(PodcastPipeline.RETRANSCRIBE_ATTEMPTED_FILENAME)))
    }

    @Test
    fun `retiming without VAD configured fails the run before any target is marked`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, looping())
        val (pipeline, _, _) = buildPipeline(tempDir, listOf(podcast), feed = null)

        assertFalse(pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime())))
        assertFalse(Files.exists(dir.resolve(PodcastPipeline.RETRANSCRIBE_ATTEMPTED_FILENAME)))
    }

    @Test
    fun `a VAD that hears nothing under a transcript's speech is not trusted`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, looping())
        val before = Files.readString(dir.resolve("transcript.json"))
        val (pipeline, _, _) = buildPipeline(tempDir, listOf(podcast), feed = null, speechDetector = FakeSpeechDetector(emptyList()))

        val log =
            logged { pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime())) }

        assertTrue(log.any { "not retiming it" in it })
        assertEquals(before, Files.readString(dir.resolve("transcript.json")))
    }

    @Test
    fun `a pair whose decode has no word timings is refused before anything is read`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, looping())
        Files.delete(dir.resolve(WhisperTranscription.WORDS_FILENAME))
        Files.writeString(
            dir.resolve("transcript.json"),
            mapper.writeValueAsString(
                mapOf("episode_transcript" to transcription(looping()).vtt, "whisper_run" to mapOf("run_id" to "r1", "words" to 0)),
            ),
        )
        val (pipeline, txSvc, _) =
            buildPipeline(tempDir, listOf(podcast), feed = null, speechDetector = FakeSpeechDetector(listOf(TimeWindow(0.0, 27.0))))

        val log =
            logged { pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime())) }

        assertEquals(0, txSvc.calls.size)
        assertTrue(log.any { "no word timings to move" in it })
    }

    @Test
    fun `a retimed pair keeps the server and model of the decode whose words it moved`(
        @TempDir tempDir: Path,
    ) {
        val cues = listOf(Cue(0.0, 3.0, " So that is where the story begins."), Cue(3.0, 12.0, " However, college did teach."))
        val dir = episode(tempDir, cues)
        val audio = dir.resolve("audio.mp3")
        val earlier =
            WhisperRun(
                runId = "earlier-run",
                decodedAt = "2024-01-02T00:00:00Z",
                serverUrl = "http://old-server:8080",
                model = "ggml-large-v2",
                request = emptyMap(),
                audioSha256 = WhisperRun.sha256(audio),
                audioBytes = Files.size(audio),
                pipelineVersion = null,
                words = transcription(cues).words.size,
            )
        val decoded = transcription(cues).copy(run = earlier)
        Files.writeString(
            dir.resolve("transcript.json"),
            mapper.writeValueAsString(mapOf("episode_transcript" to decoded.vtt, "_id" to "abcd1234", WhisperRun.FIELD to earlier.toMap())),
        )
        decoded.writeWords(dir.resolve(WhisperTranscription.WORDS_FILENAME))
        val (pipeline, _, _) =
            buildPipeline(
                tempDir,
                listOf(podcast),
                feed = null,
                speechDetector = FakeSpeechDetector(listOf(TimeWindow(0.0, 2.9), TimeWindow(5.1, 12.0))),
            )

        assertTrue(pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime())))

        val run = mapper.readTree(Files.readString(dir.resolve("transcript.json"))).path(WhisperRun.FIELD)
        assertEquals("retime", run.path("repairs")[0].path("kind").asText())
        assertEquals("http://old-server:8080", run.path("server_url").asText())
        assertEquals("ggml-large-v2", run.path("model").asText())
    }

    @Test
    fun `retiming a show pods_yaml no longer lists does not claim to re-transcribe it`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, listOf(Cue(0.0, 3.0, " So that is where the story begins.")))
        val (pipeline, _, _) =
            buildPipeline(tempDir, emptyList(), feed = null, speechDetector = FakeSpeechDetector(listOf(TimeWindow(0.0, 3.0))))

        val messages =
            logged { pipeline.retranscribe(RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime())) }

        assertTrue(
            messages.any { "No podcast in pods.yaml matches Show; using the default language and prompt" in it },
            "logged: $messages",
        )
        assertTrue(messages.none { "re-transcribing it" in it })
    }

    private fun retime(dir: Path) = RetranscribeRequest(paths = listOf("Show/${dir.fileName}"), mode = RetranscribeMode.Retime())

    @Test
    fun `a retime logs that it is retiming, not re-transcribing`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, listOf(Cue(0.0, 3.0, " So that is where the story begins.")))
        val (pipeline, _, _) =
            buildPipeline(tempDir, listOf(podcast), feed = null, speechDetector = FakeSpeechDetector(listOf(TimeWindow(0.0, 3.0))))

        val messages = logged { pipeline.retranscribe(retime(dir)) }

        assertTrue("Retiming 1 episodes" in messages, "logged: $messages")
        assertTrue("Retimed 0 of 1 episodes" in messages, "logged: $messages")
        assertTrue(messages.none { "transcrib" in it }, "logged: $messages")
    }

    @Test
    fun `a dry run of a retime says it would retime`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, listOf(Cue(0.0, 3.0, " So that is where the story begins.")))
        val (pipeline, _, _) =
            buildPipeline(tempDir, listOf(podcast), feed = null, dryRun = true, speechDetector = FakeSpeechDetector(emptyList()))

        val messages = logged { pipeline.retranscribe(retime(dir)) }

        assertTrue("Would retime Show/${dir.fileName}" in messages, "logged: $messages")
        assertTrue("Dry run: would retime 1 episodes" in messages, "logged: $messages")
    }

    @Test
    fun `an unexpected failure in a retime is logged as a retime`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, listOf(Cue(0.0, 3.0, " So that is where the story begins.")))
        val crashingDetector =
            object : SpeechDetector("whisper-vad-speech-segments", "silero.bin") {
                override fun speech(audioPath: Path): List<TimeWindow> = throw IllegalStateException("made to fail")
            }
        val (pipeline, _, _) = buildPipeline(tempDir, listOf(podcast), feed = null, speechDetector = crashingDetector)

        val messages = logged { pipeline.retranscribe(retime(dir)) }

        assertTrue("Could not retime Show/${dir.fileName}" in messages, "logged: $messages")
    }
}
