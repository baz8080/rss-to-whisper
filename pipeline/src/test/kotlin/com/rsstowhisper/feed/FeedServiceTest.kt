package com.rsstowhisper.feed

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val MINIMAL_RSS =
    """
    <?xml version="1.0" encoding="UTF-8"?>
    <rss version="2.0">
      <channel>
        <title>Test Feed</title>
        <link>https://example.com</link>
        <description>A test feed</description>
        <item><title>Episode One</title><link>https://example.com/ep1</link></item>
      </channel>
    </rss>
    """.trimIndent()

class FeedServiceTest {
    private fun clientReturning(
        body: String = "",
        responseCode: Int = 200,
        captureHeaders: MutableList<String?>? = null,
        captureCallTimeouts: MutableList<Duration>? = null,
        responseBody: () -> ResponseBody = { body.toResponseBody() },
    ): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                captureHeaders?.add(chain.request().header("User-Agent"))
                captureCallTimeouts?.add(Duration.ofNanos(chain.call().timeout().timeoutNanos()))
                Response
                    .Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(responseCode)
                    .message(if (responseCode == 200) "OK" else "Error")
                    .body(responseBody())
                    .build()
            }.build()

    /** Sends [sent], then drops the connection. */
    private fun bodyCutOffAfter(sent: String): ResponseBody =
        object : ResponseBody() {
            override fun contentType() = null

            override fun contentLength() = -1L

            override fun source(): BufferedSource =
                object : ForwardingSource(Buffer().writeUtf8(sent)) {
                    override fun read(
                        sink: Buffer,
                        byteCount: Long,
                    ): Long {
                        val count = super.read(sink, byteCount)
                        if (count == -1L) throw IOException("connection reset")
                        return count
                    }
                }.buffer()
        }

    private fun clientThrowing(exception: IOException): OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { throw exception }
            .build()

    private fun serviceWith(client: OkHttpClient): FeedService = FeedService(client, pause = {})

    @Test
    fun `default client times out a stalled connection`() {
        val client = feedHttpClient()
        assertEquals(30_000, client.connectTimeoutMillis)
        assertEquals(300_000, client.readTimeoutMillis)
        assertEquals(30_000, client.writeTimeoutMillis)
    }

    // --- fetchFeed ---

    @Test
    fun `fetchFeed sends user-agent header`() {
        val headers = mutableListOf<String?>()
        serviceWith(clientReturning(MINIMAL_RSS, captureHeaders = headers))
            .fetchFeed("https://example.com/feed.rss")

        val userAgent = headers.single()
        assertNotNull(userAgent)
        assertTrue(userAgent.startsWith("rss-to-whisper/"))
        assertTrue(userAgent.contains("github.com/baz8080/rss_to_whisper"))
    }

    @Test
    fun `fetchFeed parses valid RSS and returns feed`() {
        val feed = serviceWith(clientReturning(MINIMAL_RSS)).fetchFeed("https://example.com/feed.rss")

        assertNotNull(feed)
        assertEquals("Test Feed", feed.title)
        assertEquals(1, feed.entries.size)
        assertEquals("Episode One", feed.entries[0].title)
    }

    @Test
    fun `fetchFeed returns null on non-200 response`() {
        val feed = serviceWith(clientReturning(responseCode = 404)).fetchFeed("https://example.com/feed.rss")
        assertNull(feed)
    }

    @Test
    fun `a feed is given a minute in all and a download no limit`(
        @TempDir tmp: Path,
    ) {
        val callTimeouts = mutableListOf<Duration>()
        val service = serviceWith(clientReturning(MINIMAL_RSS, captureCallTimeouts = callTimeouts))

        service.fetchFeed("https://example.com/feed.rss")
        service.downloadAudio("https://example.com/ep.mp3", tmp.resolve("episode.mp3"))

        assertEquals(listOf(Duration.ofMinutes(1), Duration.ZERO), callTimeouts)
    }

    @Test
    fun `fetchFeed returns null on network exception`() {
        val feed =
            serviceWith(clientThrowing(IOException("connection refused")))
                .fetchFeed("https://example.com/feed.rss")
        assertNull(feed)
    }

    // --- downloadAudio ---

    @Test
    fun `downloadAudio sends user-agent header`() {
        val headers = mutableListOf<String?>()
        serviceWith(clientReturning(captureHeaders = headers, responseCode = 404))
            .downloadAudio("https://example.com/episode.mp3", Path.of("episode.mp3"))

        val userAgent = headers.single()
        assertNotNull(userAgent)
        assertTrue(userAgent.startsWith("rss-to-whisper/"))
        assertTrue(userAgent.contains("github.com/baz8080/rss_to_whisper"))
    }

    @Test
    fun `downloadAudio writes body to target path and returns true`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        val ok = serviceWith(clientReturning(body = "audio-bytes")).downloadAudio("https://example.com/ep.mp3", target)

        assertTrue(ok)
        assertTrue(Files.exists(target))
        assertEquals("audio-bytes", Files.readString(target))
        assertTrue(Files.notExists(tmp.resolve("episode.mp3.part")))
    }

    /** The pipeline stopped creating episode directories when the download moved to a prefetch thread. */
    @Test
    fun `downloadAudio creates a missing parent directory`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("Show/2026-09-08-abcd1234-Ep/episode.mp3")
        val ok = serviceWith(clientReturning(body = "audio-bytes")).downloadAudio("https://example.com/ep.mp3", target)

        assertTrue(ok)
        assertEquals("audio-bytes", Files.readString(target))
    }

    @Test
    fun `downloadAudio returns true without a request when file already present`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        Files.writeString(target, "existing")

        assertTrue(serviceWith(clientReturning(responseCode = 500)).downloadAudio("https://example.com/ep.mp3", target))
    }

    @Test
    fun `downloadAudio returns false on non-200 response`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        val ok = serviceWith(clientReturning(responseCode = 503)).downloadAudio("https://example.com/ep.mp3", target)
        assertEquals(false, ok)
    }

    @Test
    fun `downloadAudio returns false on network exception`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        val ok =
            serviceWith(clientThrowing(IOException("connection reset")))
                .downloadAudio("https://example.com/ep.mp3", target)
        assertEquals(false, ok)
    }

    /**
     * The audio file is kept permanently now, so the existence check in
     * downloadAudio doubles as a completeness check. A failed download must
     * leave nothing behind at either name, or the episode is poisoned forever.
     */
    @Test
    fun `downloadAudio leaves no partial file behind when the stream fails`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        val partial = tmp.resolve("episode.mp3.part")
        val partialSizesBetweenTries = mutableListOf<Long>()
        val client = clientReturning(responseBody = { bodyCutOffAfter("half") })

        val downloaded =
            FeedService(client, pause = { partialSizesBetweenTries += Files.size(partial) })
                .downloadAudio("https://example.com/ep.mp3", target)

        assertFalse(downloaded)
        assertEquals(listOf(4L, 4L), partialSizesBetweenTries)
        assertTrue(Files.notExists(target))
        assertTrue(Files.notExists(partial))
    }

    @Test
    fun `downloadAudio skips request when file already exists`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        Files.writeString(target, "existing")

        var requestCount = 0
        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    requestCount++
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("".toResponseBody())
                        .build()
                }.build()

        FeedService(client).downloadAudio("https://example.com/ep.mp3", target)

        assertEquals(0, requestCount)
        assertEquals("existing", Files.readString(target))
    }

    @Test
    fun `downloadAudio does not create file on non-200 response`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        serviceWith(clientReturning(responseCode = 503)).downloadAudio("https://example.com/ep.mp3", target)

        assertTrue(Files.notExists(target))
    }

    @Test
    fun `downloadAudio does not throw on network exception`(
        @TempDir tmp: Path,
    ) {
        val target = tmp.resolve("episode.mp3")
        serviceWith(clientThrowing(IOException("timeout")))
            .downloadAudio("https://example.com/ep.mp3", target)

        assertTrue(Files.notExists(target))
    }
}
