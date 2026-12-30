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
    private val theme = Random(1).let { generator -> IntArray(240) { generator.nextInt() } }

    /** Six episodes that each play [theme], fingerprinted without fpcalc. */
    private fun survey(
        tempDir: Path,
        words: (Path) -> List<Word>,
    ): Pair<RecurringAudioSurvey, List<RecurringAudioSurvey.Episode>> {
        val episodes =
            (0 until 6).map { number ->
                val dataDir = tempDir.resolve("ep$number")
                RecurringAudioSurvey.Episode("ep$number", dataDir, dataDir.resolve("audio.mp3"))
            }
        val fingerprinter =
            object : Fingerprinter("no-fpcalc") {
                override fun fingerprint(audioPath: Path): Fingerprint {
                    val number = episodes.indexOfFirst { it.audio == audioPath }
                    val generator = Random(60 + number)
                    val values = IntArray(2400) { generator.nextInt() }
                    theme.copyInto(values, 100 + 37 * number)
                    return Fingerprint(values)
                }
            }
        return RecurringAudioSurvey(fingerprinter, threads = 1, words = words) to episodes
    }

    @Test
    fun `an episode whose words cannot be read is named in a warning`(
        @TempDir tempDir: Path,
    ) {
        val (survey, episodes) =
            survey(tempDir) { dataDir -> if (dataDir.endsWith("ep2")) throw IOException("Not in GZIP format") else emptyList() }

        val messages = logged { assertTrue(survey.write(episodes, tempDir.resolve("out"))) }

        assertEquals(
            listOf("Could not read the words of ep2 (Not in GZIP format); its sounds are listed with nothing said"),
            messages.filter { "words" in it },
        )
        assertTrue(Files.readString(tempDir.resolve("out/candidates.tsv")).lines().size > 1)
    }

    @Test
    fun `an episode with no words file is not warned about`(
        @TempDir tempDir: Path,
    ) {
        val (survey, episodes) = survey(tempDir) { dataDir -> throw NoSuchFileException("$dataDir/words.jsonl.gz") }

        val messages = logged { assertTrue(survey.write(episodes, tempDir.resolve("out"))) }

        assertEquals(emptyList(), messages.filter { "words" in it })
    }
}
