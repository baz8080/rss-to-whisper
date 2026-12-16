package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.external.Word
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TranscriptDefectsTest {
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
    fun `a run of identical cues is a defect`() {
        assertEquals(setOf(2, 3, 4, 5), TranscriptDefects.defectCues(looping()))
    }

    /** Measured: 99pi 2023-03-29 The Panopticon Effect, 36:51.5. */
    @Test
    fun `a stock sign-off held as long as a leak is a defect, and a spoken one is not`() {
        val cues =
            listOf(
                Cue(2181.54, 2186.66, " Every past episode of 99pi at 99pi.org."),
                Cue(2211.48, 2241.46, " See you next time."),
                Cue(2241.5, 2243.0, " See you next time."),
            )

        assertEquals(setOf(1), TranscriptDefects.defectCues(cues))
        assertEquals(1, TranscriptDefects.defectsByKind(cues).getValue("stock").size)
    }

    /** Measured: Blindboy 2018-04-24 Marble Charles, 1:20:50. */
    @Test
    fun `the credit whisper also writes as Transcribed by ESO is stock`() {
        val cues = listOf(Cue(4806.9, 4808.4, " I want to see a crayfish."), Cue(4850.6, 4866.6, " Transcribed by ESO. Translated by"))

        assertEquals(setOf(1), TranscriptDefects.defectCues(cues))
    }

    /** Measured: Blindboy Soda Jerk, 2740–2752 s. */
    @Test
    fun `a few cues repeated in turn are a loop`() {
        val lap = listOf(" We're going to talk about", " the", " whiskey", " sour.")
        val cues =
            listOf(Cue(0.0, 3.0, " So that is where the story begins.")) +
                (0 until 16).map { Cue(3.0 + it * 0.2, 3.2 + it * 0.2, lap[it % 4]) } +
                listOf(Cue(6.5, 9.0, " And then we found something odd."))

        assertEquals((1..16).toSet(), TranscriptDefects.defectCues(cues))
    }

    @Test
    fun `two speakers trading short lines are not a loop`() {
        val cues =
            listOf(Cue(0.0, 3.0, " So that is where the story begins.")) +
                (0 until 8).map {
                    Cue(3.0 + it, 4.0 + it, if (it % 2 == 0) " Yeah." else " No.")
                }

        assertEquals(emptySet<Int>(), TranscriptDefects.defectCues(cues))
    }

    /** Measured: Planetary Radio 2019-10-11, 294.0 s. */
    @Test
    fun `a phrase repeated inside one cue faster than anyone speaks is a loop`() {
        val cues =
            listOf(
                Cue(290.1, 294.0, " staffer or a member of Congress, you're visited by a paid-for"),
                Cue(294.0, 294.9, " woman. You're visited by a paid-for woman. You're visited by a paid-for woman. You're visited by a"),
                Cue(294.9, 300.2, " lobbyist. I'm not a lobbyist."),
            )

        assertEquals(setOf(1), TranscriptDefects.defectCues(cues))
    }

    /** Measured: Citation Needed 2020-06-03, 266.2 s. */
    @Test
    fun `a fast laugh is not a looped phrase`() {
        val cues = listOf(Cue(266.2, 269.1, " Ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha ha"))

        assertEquals(emptySet<Int>(), TranscriptDefects.defectCues(cues))
    }

    @Test
    fun `a phrase repeated at a speaking pace is speech`() {
        val cues = listOf(Cue(1214.7, 1221.0, " He got picked up, taken in a boat, back and forth, back and forth, back and forth, and"))

        assertEquals(emptySet<Int>(), TranscriptDefects.defectCues(cues))
    }

    @Test
    fun `list-defects keeps an episode it cannot read out of its list, and says so in its result`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, looping())
        Files.writeString(dir.resolve("transcript.json"), "{ not json")
        val (pipeline, _, _) = buildPipeline(tempDir, listOf(podcast), feed = null)
        val out = StringBuilder()

        assertFalse(pipeline.listDefects(out))
        assertEquals("", out.toString())
    }

    @Test
    fun `list-defects names each episode with a defect, with its kinds`(
        @TempDir tempDir: Path,
    ) {
        val dir = episode(tempDir, looping())
        val (pipeline, txSvc, _) = buildPipeline(tempDir, listOf(podcast), feed = null)
        val out = StringBuilder()

        assertTrue(pipeline.listDefects(out))

        assertEquals("Show/${dir.fileName}\tdefects=4\tloop=4\tstretch=0\techo=0\tcopy=0\tleak=0\tstock=0\n", out.toString())
        assertEquals(0, txSvc.calls.size)
    }

    @Test
    fun `a long cue that is only a sentence of the prompt is a defect`() {
        val prompt = TranscriptDefects.Prompt("Hello, and welcome back. Let's get started.")
        // The second is someone actually saying it: short, and not beside a leak.
        val cues =
            listOf(Cue(0.0, 30.0, " Let's get started."), Cue(30.0, 33.0, " Welcome, everyone."), Cue(33.0, 35.0, " Let's get started."))

        assertEquals(setOf(0), TranscriptDefects.defectCues(cues, prompt))
    }

    @Test
    fun `a short copy of a prompt sentence beside a leak is part of it`() {
        val prompt = TranscriptDefects.Prompt("Let's get started.")
        val cues =
            listOf(
                Cue(0.0, 30.0, " Let's get started."),
                Cue(30.0, 60.0, " Let's get started."),
                Cue(60.0, 60.0, " Let's get started."),
                Cue(60.0, 69.0, " I'm the publisher of Universe Today."),
            )

        assertEquals(setOf(0, 1, 2), TranscriptDefects.defectCues(cues, prompt))
    }

    /** Barry's Physics Frontiers window: two sentences alternating, every copy clamped onto one timestamp. */
    @Test
    fun `an alternating loop stacked on one timestamp is a defect`() {
        val firstSentence = " So he wrote something like, we now live in a marvelous age where we discover fundamental law."
        val secondSentence = " to be done, or theory would be so complicated, would become so complicated."
        val cues =
            listOf(Cue(930.0, 942.0, " law, but there may be a time when this is no longer possible.")) +
                listOf(firstSentence, secondSentence, firstSentence, secondSentence, firstSentence).map { Cue(942.6, 942.6, it) } +
                listOf(Cue(943.9, 947.0, " no longer can do the calculations. And now 50 or more years after"))

        val defects = TranscriptDefects.defectCues(cues)

        assertEquals(setOf(1, 2, 3, 4, 5), defects)
    }

    @Test
    fun `ordinary speech is neither too fast nor an echo`() {
        val cues =
            listOf(
                Cue(0.0, 3.0, " So that is where the story begins, and it gets stranger."),
                Cue(3.0, 4.0, " Yeah."),
                Cue(4.0, 7.0, " We looked at the data again, carefully, and found it."),
            )

        assertEquals(emptySet(), TranscriptDefects.defectCues(cues))
    }

    /** Barry's Mindscape window: the anchor kept was the loop's first lap, so its hallucination survived the repair. */
    @Test
    fun `a cue holding a loop's sentence beside the loop is part of it`() {
        val lap = " So it's a system where it's often referred to as a neural network."
        val cues =
            listOf(
                Cue(432.94, 441.74, " in terms of a set of programmatic rules, but instead it's a system where it's often"),
                Cue(441.74, 442.10, " referred to as a neural network.$lap"),
            ) + (0 until 5).map { Cue(442.10, 442.10 + it * 6, lap) }

        assertEquals(setOf(1, 2, 3, 4, 5, 6), TranscriptDefects.defectCues(cues))
    }

    /** Barry's We Have Ways intro: the show's own Patreon read, written again over the music that follows it. */
    @Test
    fun `a long cue copying the read before it is a defect`() {
        val cues =
            listOf(
                Cue(
                    0.0,
                    13.03,
                    " Thank you for listening to We Have Ways of Making You Talk. Sign up to our Patreon to receive bonus content,",
                ),
                Cue(13.03, 19.62, " plus early access to all live show tickets. That's patreon.com slash wehaveways."),
                Cue(
                    30.0,
                    59.98,
                    " Thank you for listening to We Have Ways of Making You Talk. Sign up to our Patreon to receive bonus content,",
                ),
                Cue(91.0, 99.2, " On December 17th 1944, my dad, George Melan, and his twin Joseph were serving in the heavy"),
            )

        assertEquals(listOf(2), TranscriptDefects.longCopies(cues))
    }

    @Test
    fun `a prompt sentence voiced without its punctuation, or only in part, is a leak`() {
        val prompt =
            TranscriptDefects.Prompt(
                "Hello, and welcome back to the show. Today we're going to talk about a few different things. Let's get started.",
            )
        val cues =
            listOf(
                Cue(0.0, 30.0, " Let's get started"),
                Cue(30.0, 60.0, " and we're going to talk about a few different things"),
                Cue(60.0, 75.0, " Astronomy Cast, episode 732."),
            )

        assertEquals(setOf(0, 1), TranscriptDefects.defectCues(cues, prompt))
    }

    @Test
    fun `a crammed cue and a prompt sentence with a word of whisper's own beside a leak are part of it`() {
        val prompt = TranscriptDefects.Prompt("Hello, and welcome back to the show. Let's get started.")
        val cues =
            listOf(
                Cue(678.72, 682.86, " It has properties, and we've only just recently discovered that it's a thing."),
                Cue(682.96, 683.06, " And because of that, we're going to talk a little bit more about it."),
                Cue(683.06, 683.06, " So let's get started."),
                Cue(683.08, 713.06, " So let's get started."),
                Cue(743.04, 748.28, " So that space itself is an emergent phenomenon."),
            )

        assertEquals(setOf(1, 2, 3), TranscriptDefects.defectCues(cues, prompt))
    }
}
