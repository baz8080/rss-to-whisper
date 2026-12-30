package com.rsstowhisper.pipeline

import com.rsstowhisper.external.Fingerprint
import com.rsstowhisper.external.Fingerprinter
import com.rsstowhisper.external.Word
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RecurringAudioSurveyTest {
    private fun random(
        size: Int,
        seed: Int,
    ): IntArray {
        val generator = Random(seed)
        return IntArray(size) { generator.nextInt() }
    }

    /** The warnings about unreadable words from a survey of six episodes that share a theme. */
    private fun wordWarnings(
        tempDir: Path,
        words: (Path) -> List<Word>,
    ): List<String> {
        val theme = random(240, seed = 1)
        val episodes =
            (0 until 6).map { number ->
                val dataDir = tempDir.resolve("ep$number")
                RecurringAudioSurvey.Episode("ep$number", dataDir, dataDir.resolve("audio.mp3"))
            }
        val fingerprinter =
            object : Fingerprinter("no-fpcalc") {
                override fun fingerprint(audioPath: Path): Fingerprint {
                    val number = episodes.indexOfFirst { it.audio == audioPath }
                    val values = random(2400, seed = 60 + number)
                    theme.copyInto(values, 100 + 37 * number)
                    return Fingerprint(values)
                }
            }
        val out = tempDir.resolve("out")

        val messages = logged { assertTrue(RecurringAudioSurvey(fingerprinter, threads = 1, words = words).write(episodes, out)) }

        assertTrue(
            Files.readAllLines(out.resolve("candidates.tsv")).size > 1,
            "the survey found no recurring sound, so it never tried to read any words",
        )
        return messages.filter { "Could not read the words" in it }
    }

    @Test
    fun `an episode whose words cannot be read is named in a warning`(
        @TempDir tempDir: Path,
    ) {
        val warnings =
            wordWarnings(tempDir) { dataDir -> if (dataDir.endsWith("ep2")) throw IOException("Not in GZIP format") else emptyList() }

        assertEquals(listOf("Could not read the words of ep2 (Not in GZIP format); its sounds are listed without their words"), warnings)
    }

    @Test
    fun `an episode with no words file is not warned about`(
        @TempDir tempDir: Path,
    ) {
        val warnings = wordWarnings(tempDir) { dataDir -> throw NoSuchFileException("$dataDir/words.jsonl.gz") }

        assertEquals(emptyList(), warnings)
    }
}
