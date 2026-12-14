package com.rsstowhisper.pipeline

import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.Fingerprint
import com.rsstowhisper.external.Fingerprinter
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecurringAudioCommandsTest {
    private val episodeName = "2024-01-02-abcd1234-hello"

    /** One fingerprinted episode, its values served from the cache so no fpcalc runs. */
    private fun pipeline(tempDir: Path): PodcastPipeline {
        val dataDir = tempDir.resolve("data")
        val audio = Files.createDirectories(dataDir.resolve("Show").resolve(episodeName)).resolve("audio.mp3")
        Files.write(audio, FAKE_MP3_BYTES)
        Files.writeString(audio.resolveSibling("transcript.json"), "{}")
        val cache = Files.createDirectories(tempDir.resolve("fingerprints"))
        val random = Random(7)
        val values = IntArray(3000) { random.nextInt() }
        Files.write(cache.resolve("Show__$episodeName.fp"), Fingerprinter.cacheBytes(Fingerprint(values), Files.size(audio)))
        val config =
            AppConfig(
                dataDirectory = dataDir.toString(),
                whisperServerUrl = FAKE_SERVER_URL,
                fingerprintBinary = tempDir.resolve("no-such-fpcalc").toString(),
                fingerprintCache = cache.toString(),
                recurringAudio = tempDir.resolve("recurring").toString(),
                podcasts = listOf(PodcastConfig(name = "Show", url = "https://feed")),
            )
        return PodcastPipeline(
            config = config,
            feedService = FakeFeedService(emptyMap()),
            transcriber = FakeTranscriber(FAKE_SERVER_URL, listOf(MINIMAL_VTT)),
        )
    }

    private val window = RecurringAudio.window(800, 1040)

    private fun labels(
        tempDir: Path,
        vararg rows: String,
    ): Path {
        val file = tempDir.resolve("labels.tsv")
        Files.writeString(file, "show\tlabel\tcandidate\tsource_episode\tsource_from\tsource_to\n" + rows.joinToString("") { "$it\n" })
        return file
    }

    private fun row(
        show: String = "Show",
        episode: String = episodeName,
    ) = "$show\tI\t1\t$episode\t${window.start}\t${window.end}"

    @Test
    fun `a label that types the show in another case still finds its audio`(
        @TempDir tempDir: Path,
    ) {
        val pipeline = pipeline(tempDir)

        assertTrue(pipeline.addRecurringAudio(labels(tempDir, row(show = "show"))))

        assertEquals(1, RecurringReferences.load(tempDir.resolve("recurring")).size)
    }

    @Test
    fun `a candidate labelled twice is refused the second time, even when the first could not be added`(
        @TempDir tempDir: Path,
    ) {
        val pipeline = pipeline(tempDir)

        val errors = loggedAtError { assertFalse(pipeline.addRecurringAudio(labels(tempDir, row(episode = "missing"), row()))) }

        assertTrue(errors.any { "labelled twice" in it }, "logged: $errors")
        assertEquals(0, RecurringReferences.load(tempDir.resolve("recurring")).size)
    }

    @Test
    fun `a show whose every row failed is not rewritten or reported as added`(
        @TempDir tempDir: Path,
    ) {
        val pipeline = pipeline(tempDir)

        val messages = logged { assertFalse(pipeline.addRecurringAudio(labels(tempDir, row(episode = "missing")))) }

        assertTrue(messages.none { "references added" in it }, "logged: $messages")
        assertFalse(Files.exists(tempDir.resolve("recurring")))
    }

    @Test
    fun `a show folder that cannot be listed fails the survey instead of crashing it`(
        @TempDir tempDir: Path,
    ) {
        val pipeline = pipeline(tempDir)
        val show = tempDir.resolve("data").resolve("Show")
        Files.setPosixFilePermissions(show, emptySet())
        try {
            assumeFalse(Files.isReadable(show), "root reads the folder anyway")

            val errors = loggedAtError { assertFalse(pipeline.findRecurringAudio("Show", tempDir.resolve("out"))) }

            assertTrue(errors.any { "Cannot list $show" in it }, "logged: $errors")
        } finally {
            Files.setPosixFilePermissions(show, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }
}
