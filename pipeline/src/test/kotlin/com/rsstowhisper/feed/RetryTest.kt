package com.rsstowhisper.feed

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RetryTest {
    private val pauses = mutableListOf<Duration>()
    private var requests = 0
    private val now = Instant.parse("2026-12-22T13:00:00Z")

    private class Answer(
        val code: Int,
        val retryAfter: String? = null,
        val body: String = "",
    )

    /** Answers each request with the next of [answers], and repeats the last. */
    private fun serviceAnswering(vararg answers: Answer): FeedService {
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val answer = answers[minOf(requests++, answers.lastIndex)]
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(answer.code)
                        .message("")
                        .apply { answer.retryAfter?.let { header("Retry-After", it) } }
                        .body(answer.body.toResponseBody())
                        .build()
                }.build()
        return FeedService(client, pause = { pauses += it }, now = { now })
    }

    @Test
    fun `a download that fails twice with a 503 succeeds on the third try`(
        @TempDir tempDir: Path,
    ) {
        val target = tempDir.resolve("audio.mp3")
        val service = serviceAnswering(Answer(503), Answer(503), Answer(200, body = "audio-bytes"))

        assertTrue(service.downloadAudio("https://example.com/ep.mp3", target))

        assertEquals("audio-bytes", Files.readString(target))
        assertEquals(listOf(Duration.ofSeconds(2), Duration.ofSeconds(8)), pauses)
    }

    @Test
    fun `a feed that keeps failing is given up after three tries`() {
        assertNull(serviceAnswering(Answer(500)).fetchFeed("https://example.com/feed"))
        assertEquals(3, requests)
    }

    @Test
    fun `a 404 is not tried again`() {
        assertNull(serviceAnswering(Answer(404)).fetchFeed("https://example.com/feed"))
        assertEquals(1, requests)
    }

    @Test
    fun `a 429 waits as long as the server asks`(
        @TempDir tempDir: Path,
    ) {
        val service = serviceAnswering(Answer(429, retryAfter = "30"), Answer(200))

        assertTrue(service.downloadAudio("https://example.com/ep.mp3", tempDir.resolve("audio.mp3")))

        assertEquals(listOf(Duration.ofSeconds(30)), pauses)
    }

    @Test
    fun `a retry after a 429 waits until the time it names`(
        @TempDir tempDir: Path,
    ) {
        val inThirtySeconds = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(30).atOffset(ZoneOffset.UTC))
        val service = serviceAnswering(Answer(429, retryAfter = inThirtySeconds), Answer(200))

        assertTrue(service.downloadAudio("https://example.com/ep.mp3", tempDir.resolve("audio.mp3")))

        assertEquals(listOf(Duration.ofSeconds(30)), pauses)
    }

    @Test
    fun `a server that asks for no wait is still retried only after our first delay`(
        @TempDir tempDir: Path,
    ) {
        val service = serviceAnswering(Answer(503, retryAfter = "0"), Answer(200))

        assertTrue(service.downloadAudio("https://example.com/ep.mp3", tempDir.resolve("audio.mp3")))

        assertEquals(listOf(Duration.ofSeconds(2)), pauses)
    }

    @Test
    fun `a server that asks for an hour is left for the next run`(
        @TempDir tempDir: Path,
    ) {
        val service = serviceAnswering(Answer(429, retryAfter = "3600"))

        assertFalse(service.downloadAudio("https://example.com/ep.mp3", tempDir.resolve("audio.mp3")))

        assertEquals(1, requests)
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun `a file that cannot be written is not downloaded again`(
        @TempDir tempDir: Path,
    ) {
        Files.createDirectories(tempDir.resolve("audio.mp3.part/in-the-way"))

        assertFalse(serviceAnswering(Answer(200)).downloadAudio("https://example.com/ep.mp3", tempDir.resolve("audio.mp3")))

        assertEquals(1, requests)
    }

    @Test
    fun `a dropped connection is tried again`() {
        var attempts = 0
        val answer =
            Retry { pauses += it }.run("feed") {
                attempts++
                if (attempts == 1) throw IOException("connection reset")
                "feed"
            }

        assertEquals("feed", answer)
        assertEquals(2, attempts)
    }

    @Test
    fun `Retry-After is read as seconds or as a date`() {
        assertEquals(Duration.ofSeconds(5), Retry.parseRetryAfter("5", now))
        assertEquals(Duration.ofMinutes(1), Retry.parseRetryAfter("Tue, 22 Dec 2026 13:01:00 GMT", now))
        assertNull(Retry.parseRetryAfter("soon", now))
        assertNull(Retry.parseRetryAfter(null, now))
    }
}
