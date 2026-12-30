package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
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

    /** Surveys six episodes that share a theme, each starting it 37 values later than the one before. */
    private fun surveySixEpisodes(
        tempDir: Path,
        words: (Path) -> List<Word>,
    ): Path {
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
        assertTrue(RecurringAudioSurvey(fingerprinter, threads = 1, words = words).write(episodes, out))
        return out
    }

    /** The warnings about unreadable words from that survey. */
    private fun wordWarnings(
        tempDir: Path,
        words: (Path) -> List<Word>,
    ): List<String> {
        var out: Path? = null
        val messages = logged { out = surveySixEpisodes(tempDir, words) }

        assertTrue(
            Files.readAllLines(out!!.resolve("candidates.tsv")).size > 1,
            "the survey found no recurring sound, so it never tried to read any words",
        )
        return messages.filter { "Could not read the words" in it }
    }

    @Test
    fun `the list gives each sound a line under the column names, with what the transcript says there`(
        @TempDir tempDir: Path,
    ) {
        val out =
            surveySixEpisodes(tempDir) { dataDir ->
                val themeStart =
                    (
                        100 + 37 *
                            dataDir.fileName
                                .toString()
                                .removePrefix("ep")
                                .toInt()
                    ) * Fingerprinter.HOP
                when (dataDir.fileName.toString()) {
                    "ep3" -> listOf(Word(" Hello there.", themeStart + 1, themeStart + 2, 0.9, 0))
                    "ep4" -> emptyList()
                    else ->
                        listOf(
                            Word(" Before.", themeStart - 2, themeStart - 1, 0.9, 0),
                            Word(" Welcome\tback", themeStart + 1, themeStart + 2, 0.9, 1),
                            Word(" again!", themeStart + 2, themeStart + 3, 0.9, 1),
                        )
                }
            }

        assertEquals(
            listOf(
                "candidate\tepisodes\tshare\tmedian_start_s\tmedian_from_end_s\tduration_s\tmean_ber\ttranscript_says\t" +
                    "no_words\tdistinct_texts\tsource_episode\tsource_from\tsource_to\texamples",
                "1\t6\t1.00\t27.12\t245.14\t29.46\t0.00\tWelcome back again!\t1\t2\tep1\t18.09\t47.43\tep0@13.38 ep2@22.54 ep4@31.70",
            ),
            Files.readAllLines(out.resolve("candidates.tsv")),
        )
        val occurrences = ObjectMapper().readTree(out.resolve("candidates.json").toFile()).path("candidates")[0].path("occurrences")
        assertEquals(
            listOf("Welcome\tback again!", "Welcome\tback again!", "Welcome\tback again!", "Hello there.", "", "Welcome\tback again!"),
            occurrences.map { it.path("said").asText() },
        )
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
