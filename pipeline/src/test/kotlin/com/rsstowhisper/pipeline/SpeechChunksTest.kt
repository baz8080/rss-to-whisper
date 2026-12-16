package com.rsstowhisper.pipeline

import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.SpeechDetector
import com.rsstowhisper.external.SpeechDetectorFailed
import com.rsstowhisper.external.TimeWindow
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.external.Word
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpeechChunksTest {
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

    /** Measured: Life Scientific 2013-10-01, 28:35: a clip decoded to 2.7 s of its 16.8, the promo after a pause skipped. */
    @Test
    fun `a chunk decode that stops with speech still heard after it is picked up from there`() {
        val decode = transcription(listOf(Cue(1714.6, 1717.3, " And that's where we'll leave it.")))
        val speech = listOf(TimeWindow(1711.6, 1717.7), TimeWindow(1719.2, 1731.4))

        assertEquals(TimeWindow(1719.0, 1731.6), SpeechChunks.unheardTail(decode, speech, TimeWindow(1714.8, 1731.6)))
        assertNull(SpeechChunks.unheardTail(decode, listOf(TimeWindow(1711.6, 1717.7)), TimeWindow(1714.8, 1731.6)))
    }

    @Test
    fun `a chunk decode with no words is not sent again from the same place`() {
        assertNull(SpeechChunks.unheardTail(transcription(emptyList()), listOf(TimeWindow(10.0, 30.0)), TimeWindow(9.8, 30.2)))
    }

    /** Measured: Behind the Bastards 2021-04-08, 1:51.8: "'m Jake Brennan", its "I" timed before where the chunk was picked up. */
    @Test
    fun `a chunk picked up again keeps its words from where the first decode stopped`() {
        val chunks =
            listOf(
                SpeechChunks.Chunk(TimeWindow(102.4, 108.98), cutInSpeech = true),
                SpeechChunks.Chunk(TimeWindow(111.64, 126.92)),
            )
        val first = transcription(listOf(Cue(102.4, 108.98, " or wherever you get your podcasts.")))
        val second = transcription(listOf(Cue(111.5, 114.0, " I'm Jake Brennan, and on the Disgraceland podcast")))

        val text = SpeechChunks.stitched(chunks, listOf(first, second)).cues.joinToString("") { it.text }

        assertTrue(" I'm Jake Brennan" in text)
    }

    /** Measured: Behind the Bastards 2019-09-24, 59:56: a clip ending 0.1 s into "as" wrote "at". */
    @Test
    fun `a gap's last clip hears past its end, and words are kept to within a word's timing of either edge`() {
        val chunks = SpeechChunks.chunks(listOf(TimeWindow(3573.1, 3596.22), TimeWindow(3596.42, 3599.74)), 3573.12, 3596.52)
        val decode =
            transcription(
                listOf(
                    Cue(3572.95, 3573.1, " presidential"),
                    Cue(3591.3, 3596.0, " imagine you're in the biggest band"),
                    Cue(3596.9, 3597.3, " Dave"),
                ),
            )

        val text = SpeechChunks.stitched(chunks, listOf(decode)).cues.joinToString("") { it.text }

        assertEquals(3573.12, chunks.first().window.start)
        assertTrue(chunks.last().window.end > 3596.9)
        assertEquals(" presidential imagine you're in the biggest band", text)
    }

    /** Measured: Astronomy Cast 704, 2:59.9: the later clip timed "And I'd love to" 1.1 s early; both clips heard it. */
    @Test
    fun `chunks whose clocks disagree across an overlap are cut on the words both heard in turn`() {
        val chunks =
            listOf(SpeechChunks.Chunk(TimeWindow(152.67, 180.87), cutInSpeech = true), SpeechChunks.Chunk(TimeWindow(178.87, 183.54)))

        fun decode(
            text: String,
            vararg starts: Double,
        ): WhisperTranscription {
            val tokens = text.split(" ").drop(1).map { " $it" }
            val words = tokens.mapIndexed { i, t -> Word(t, starts[i], starts.getOrElse(i + 1) { starts[i] + 0.5 }, 0.9, 0) }
            return WhisperTranscription.of(listOf(Cue(starts.first(), words.last().end, text)), words)
        }
        val first = decode(" Women in Podcasting, and I'd love to", 178.12, 178.58, 178.76, 179.86, 180.13, 180.4, 180.89)
        val second = decode(" And I'd love to take home two trophies.", 178.73, 179.14, 179.35, 179.82, 179.98, 180.55, 180.88, 181.24)

        val stitched = SpeechChunks.stitched(chunks, listOf(first, second))

        assertEquals(" Women in Podcasting, And I'd love to take home two trophies.", stitched.cues.joinToString("") { it.text })
        assertEquals(stitched.words.map { it.start }.sorted(), stitched.words.map { it.start })
    }

    @Test
    fun `the same word begun either side of a seam within half a second is written once`() {
        val chunks = listOf(SpeechChunks.Chunk(TimeWindow(0.0, 10.0), cutInSpeech = true), SpeechChunks.Chunk(TimeWindow(9.6, 20.0)))
        val first = transcription(listOf(Cue(7.0, 9.9, " the price you thought skyrockets. With")))
        val second = transcription(listOf(Cue(9.7, 12.0, " With Mint Mobile you never worry")))

        val text = SpeechChunks.stitched(chunks, listOf(first, second)).cues.joinToString("") { it.text }

        assertEquals(1, Regex("With").findAll(text).count())
    }

    @Test
    fun `speech is cut at a pause into chunks that fit one of whisper's windows, overlapping where it has none`() {
        val chunks = SpeechChunks.chunks(listOf(TimeWindow(8.0, 20.0), TimeWindow(21.0, 30.0), TimeWindow(31.0, 70.0)), 6.0, 80.0)

        assertEquals(
            listOf(TimeWindow(7.8, 30.2) to false, TimeWindow(30.8, 59.0) to true, TimeWindow(57.0, 80.5) to false),
            chunks.map { TimeWindow(Math.round(it.window.start * 10) / 10.0, Math.round(it.window.end * 10) / 10.0) to it.cutInSpeech },
        )
    }

    @Test
    fun `a chunk ends at the widest pause that leaves it long enough, not the last one that fits`() {
        val speech =
            listOf(TimeWindow(0.0, 5.0), TimeWindow(5.3, 12.0), TimeWindow(14.0, 20.0), TimeWindow(20.2, 27.0), TimeWindow(27.5, 33.0))

        assertEquals(listOf(12.2, 33.5), SpeechChunks.chunks(speech, 0.0, 33.0).map { Math.round(it.window.end * 10) / 10.0 })
    }

    /** Measured: Behind the Bastards 2023-05-11, 1:43:51: a 0.4 s chunk came back with 6 s of the next one's speech. */
    @Test
    fun `words a chunk's decode starts past its end are dropped, and a cue cut short keeps the rest`() {
        val decode =
            transcription(
                listOf(
                    Cue(10.0, 12.0, " or wherever you get podcasts."),
                    Cue(12.0, 16.0, " what's up fam i'm sports journalist"),
                ),
            )

        val kept = SpeechChunks.within(decode, 10.0, 13.0)

        assertEquals(listOf(" or wherever you get podcasts.", " what's up"), kept.cues.map { it.text })
        assertEquals(setOf(0, 1), kept.words.map { it.segment }.toSet())
    }

    @Test
    fun `two chunks cut inside speech are stitched at a word both heard, which is written once`() {
        val chunks =
            listOf(
                SpeechChunks.Chunk(TimeWindow(0.0, 28.0), cutInSpeech = true),
                SpeechChunks.Chunk(TimeWindow(26.0, 40.0)),
            )
        val first = transcription(listOf(Cue(20.0, 28.0, " and so we went down to the harbour")))
        val second = transcription(listOf(Cue(26.0, 34.0, " to the harbour where the boats were kept")))

        val text = SpeechChunks.stitched(chunks, listOf(first, second)).cues.joinToString("") { it.text }

        assertEquals(1, Regex("harbour").findAll(text).count())
        assertTrue(text.startsWith(" and so we went down"))
        assertTrue(text.endsWith("where the boats were kept"))
    }

    /** Measured: 99% Invisible 2020-12-22, 39:17.9: "You can find us" timed over 6.5 s of silence, said from 2364.6. */
    @Test
    fun `a cue opening where the one before ended is fitted from its first word`() {
        val words =
            listOf(
                " You" to 2359.18,
                " can" to 2360.8,
                " find" to 2363.4,
                " us" to 2364.1,
                " and" to 2365.22,
                " join" to 2365.3,
                " discussions" to 2365.4,
            ).mapIndexed {
                i,
                (w, t),
                ->
                Word(w, t, if (i < 6) listOf(2360.8, 2363.4, 2364.1, 2365.22, 2365.3, 2365.4)[i] else 2365.77, 0.9, 0)
            }
        val decode = WhisperTranscription.of(listOf(Cue(2357.85, 2365.77, words.joinToString("") { it.text })), words)
        val speech = listOf(TimeWindow(2347.52, 2358.14), TimeWindow(2364.61, 2378.69))

        val fitted = SpeechChunks.dropNonSpeech(decode, speech)

        assertEquals(2364.61, fitted.cues.single().start, 0.01)
        assertTrue(fitted.words.all { it.start >= 2364.6 })
    }

    @Test
    fun `cues over non-speech are dropped, and a run of music markers becomes one`() {
        val decode =
            WhisperTranscription.of(
                listOf(Cue(6.0, 9.0, " Thank you."), Cue(9.0, 12.0, " ♪"), Cue(12.0, 15.0, " ♪"), Cue(15.0, 18.0, " Real words here.")),
                listOf(Word(" Thank", 6.0, 7.0, 0.9, 0), Word(" you.", 7.0, 8.0, 0.9, 0), Word(" Real", 15.0, 16.0, 0.9, 3)),
            )

        val kept = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(15.2, 18.0)))

        assertEquals(listOf(" ♪", " Real words here."), kept.cues.map { it.text })
        assertEquals(Cue(9.0, 15.0, " ♪"), kept.cues.first())
        assertEquals(listOf(1), kept.words.map { it.segment })
    }

    @Test
    fun `the VAD tool's centiseconds are read as seconds`() {
        val output =
            "Detected 2 speech segments:\n" +
                "Speech segment 0: start = 58.00, end = 291.00\n" +
                "Speech segment 1: start = 531888.00, end = 532032.00\n"

        val spans = SpeechDetector.parse(output)

        assertEquals(listOf(TimeWindow(0.58, 2.91), TimeWindow(5318.88, 5320.32)), spans)
    }

    /** Measured: a cue whose speech starts at 49.4 s had its first word at 29.8 s, smeared across an intro. */
    @Test
    fun `words smeared across music before the speech are moved onto it`() {
        val decode =
            WhisperTranscription.of(
                listOf(Cue(29.7, 55.4, " astronomy cast episode seven")),
                listOf(
                    Word(" astronomy", 29.8, 34.0, 0.9, 0),
                    Word(" cast", 34.1, 36.0, 0.9, 0),
                    Word(" episode", 36.1, 39.0, 0.9, 0),
                    Word(" seven", 54.0, 55.4, 0.9, 0),
                ),
            )

        val fitted = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(49.4, 55.4)))

        assertEquals(49.4, fitted.cues.single().start, 0.01)
        assertEquals(49.4, fitted.words.first().start, 0.01)
        assertTrue(fitted.words.zipWithNext().all { (a, b) -> a.start <= b.start })
        assertEquals(55.4, fitted.words.last().end, 0.01)
    }

    /** Measured: a line invented over an instrumental intro, squeezed onto the song, crammed its first real line into 0.3 s. */
    @Test
    fun `words smeared over music ahead of words already on the speech are dropped, not crammed onto it`() {
        val invented = listOf(" Gather", " around", " now", " you're", " in", " for", " a", " story")
        val sung = listOf(" Old", " tales", " of", " lore", " all", " in", " search", " of", " a", " glory")
        val words =
            invented.mapIndexed { i, t -> Word(t, 0.1 + i * 1.3, 1.3 + i * 1.3, 0.9, 0) } +
                sung.mapIndexed { i, t -> Word(t, 12.0 + i * 0.3, 12.3 + i * 0.3, 0.9, 0) }
        val decode =
            WhisperTranscription.of(
                listOf(Cue(0.1, 16.2, (invented + sung).joinToString(""))),
                words.dropLast(1) + words.last().copy(end = 16.2),
            )

        val fitted = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(13.19, 13.76), TimeWindow(14.2, 15.0)))

        assertEquals(sung.joinToString(""), fitted.cues.single().text)
        assertEquals(13.19, fitted.cues.single().start, 0.01)
        assertTrue(fitted.words.zipWithNext().all { (a, b) -> b.start - a.start >= 0.05 })
    }

    /** Measured: "It's the size of a squash court." spread 27.55–35.62 s across VAD's silence at 30.08–33.95 s; heard from 34 s. */
    @Test
    fun `words smeared across a silence inside a cue are moved onto the speech after it`() {
        val times = listOf(27.55, 28.69, 29.67, 30.98, 31.64, 31.97, 34.05)
        val tokens = listOf(" It's", " the", " size", " of", " a", " squash", " court.")
        val words = tokens.mapIndexed { i, t -> Word(t, times[i], if (i + 1 < times.size) times[i + 1] else 35.62, 0.9, 0) }
        val decode = WhisperTranscription.of(listOf(Cue(27.38, 35.62, tokens.joinToString(""))), words)

        val fitted = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(26.08, 30.08), TimeWindow(33.95, 51.1)))

        assertEquals(33.95, fitted.cues.single().start, 0.01)
        assertTrue(fitted.words.all { it.start >= 33.95 - 0.01 })
    }

    @Test
    fun `words at a speaking pace before a silence in the cue stay on their speech`() {
        val ahead = (0 until 8).map { Word(" word", 10.0 + it / 3.0, 10.3 + it / 3.0, 0.9, 0) }
        val words =
            ahead + listOf(Word(" and", 14.5, 15.0, 0.9, 0), Word(" um", 15.5, 16.0, 0.9, 0)) +
                (0 until 6).map { Word(" more", 17.0 + it * 0.5, 17.4 + it * 0.5, 0.9, 0) }
        val decode = WhisperTranscription.of(listOf(Cue(10.0, 20.0, words.joinToString("") { it.text })), words)

        val fitted = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(9.5, 14.0), TimeWindow(17.0, 21.0)))

        assertEquals(10.0, fitted.words.first().start, 0.01)
    }

    /** Measured: "Okay, so you're a baseball coach" smeared over the theme, then the sentence on the speech from 110.7 s. */
    @Test
    fun `words smeared ahead of the speech go into the room before the words already on it`() {
        val ahead =
            listOf(" Okay," to 92.7, " so" to 96.0, " you're" to 97.8, " a" to 100.9, " baseball" to 101.5, " coach" to 106.4, "," to 109.4)
        val on = listOf(" and", " you've", " just", " got", " a", " new", " player", " on", " your", " team")
        val words =
            ahead.mapIndexed { i, (t, s) -> Word(t, s, if (i + 1 < ahead.size) ahead[i + 1].second else 109.6, 0.9, 0) } +
                on.mapIndexed { i, t -> Word(t, 110.7 + i * 0.25, 110.95 + i * 0.25, 0.9, 0) }
        val decode = WhisperTranscription.of(listOf(Cue(92.38, 113.62, words.joinToString("") { it.text })), words)

        val fitted = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(108.7, 115.3)))

        assertEquals(words.joinToString("") { it.text }, fitted.cues.single().text)
        assertEquals(108.7, fitted.words.first().start, 0.01)
        assertEquals(110.7, fitted.words.first { it.text == " and" }.start, 0.01)
    }

    @Test
    fun `a cue too short to hold half a second of speech is kept when it lies in speech`() {
        val decode =
            WhisperTranscription.of(
                listOf(Cue(6.0, 6.0, " AI might be"), Cue(6.0, 11.0, " the most important new technology.")),
                listOf(Word(" AI", 6.0, 6.0, 0.9, 0), Word(" the", 6.0, 7.0, 0.9, 1)),
            )

        val kept = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(3.0, 12.0)))

        assertEquals(listOf(" AI might be", " the most important new technology."), kept.cues.map { it.text })
        assertEquals(listOf(0, 1), kept.words.map { it.segment })
    }

    @Test
    fun `VAD output whose count disagrees with its segments is refused`() {
        assertFailsWith<SpeechDetectorFailed> { SpeechDetector.parse("") }
        assertFailsWith<SpeechDetectorFailed> {
            SpeechDetector.parse("Detected 2 speech segments:\nSpeech segment 0: start = 100.00, end = 200.00\n")
        }
    }

    @Test
    fun `VAD is cached with its audio's size, read back instead of run, and heard again if the audio or cache changed`(
        @TempDir tempDir: Path,
    ) {
        val audio = tempDir.resolve("Show").resolve("2024-01-02-abcd1234-hello").resolve("audio.mp3")
        Files.createDirectories(audio.parent)
        Files.writeString(audio, "fake-mp3-bytes")
        val runs = tempDir.resolve("runs")
        val vad = tempDir.resolve("vad.sh")
        Files.writeString(
            vad,
            "#!/bin/sh\necho x >> $runs\necho 'Detected 2 speech segments.'\n" +
                "echo 'Speech segment 0: start = 50.00, end = 325.00'\necho 'Speech segment 1: start = 400.00, end = 900.00'\n",
        )
        vad.toFile().setExecutable(true)
        val cache = tempDir.resolve("cache")
        val cached = cache.resolve("Show__2024-01-02-abcd1234-hello.json")
        val detector = SpeechDetector(vad.toString(), "model.bin", cache)
        val heard = listOf(TimeWindow(0.5, 3.25), TimeWindow(4.0, 9.0))

        assertEquals(heard, detector.speech(audio))
        assertEquals(heard, detector.speech(audio))
        assertEquals(1, Files.readAllLines(runs).size)
        Files.writeString(cached, "{\"audio_bytes\": 14, \"spans\": [[0.5, 3.25], [4.0")
        assertEquals(heard, detector.speech(audio))
        Files.writeString(audio, "fake-mp3-bytes, longer now")
        assertEquals(heard, detector.speech(audio))
        Files.writeString(cached, "[[1.0, 2.0], [3.0]")
        assertEquals(heard, detector.speech(audio))
        assertEquals(4, Files.readAllLines(runs).size)
        // A bare list, as the first caches were written, carries no size and is taken as it is.
        Files.writeString(cached, "[[1.0, 2.0]]")
        assertEquals(listOf(TimeWindow(1.0, 2.0)), detector.speech(audio))
        val long = (0 until 4000).joinToString(", ", "[", "]") { "[${it * 2.5}, ${it * 2.5 + 1.25}]" }
        assertEquals(4000, SpeechDetector.readCache(long, 0)?.size)
    }

    @Test
    fun `a lone short sound before the speech is not where smeared words are moved to`() {
        val decode =
            WhisperTranscription.of(
                listOf(Cue(23.0, 39.35, " I got stung.")),
                listOf(Word(" I", 23.0, 24.0, 0.9, 0), Word(" got", 24.0, 25.0, 0.9, 0), Word(" stung.", 25.0, 26.0, 0.9, 0)),
            )

        val fitted = SpeechChunks.dropNonSpeech(decode, listOf(TimeWindow(27.55, 28.38), TimeWindow(38.82, 43.81)))

        assertEquals(38.82, fitted.words.first().start, 0.01)
        assertEquals(38.82, fitted.cues.single().start, 0.01)
    }
}
