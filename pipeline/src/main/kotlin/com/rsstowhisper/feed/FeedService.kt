package com.rsstowhisper.feed

import com.rometools.rome.feed.synd.SyndFeed
import com.rometools.rome.io.SyndFeedInput
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.slf4j.LoggerFactory
import org.xml.sax.InputSource
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

private const val APP_VERSION = "2.0.0"
private val FEED_TIMEOUT: Duration = Duration.ofMinutes(1)

/** No call timeout: an episode download can run for minutes, so only a stalled connection is cut off. */
internal fun feedHttpClient(): OkHttpClient =
    OkHttpClient
        .Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

open class FeedService(
    private val httpClient: OkHttpClient = feedHttpClient(),
    pause: (Duration) -> Unit = { Thread.sleep(it) },
    private val now: () -> Instant = Instant::now,
) {
    private val logger = LoggerFactory.getLogger(FeedService::class.java)
    private val userAgent = "rss-to-whisper/$APP_VERSION https://github.com/baz8080/rss_to_whisper"

    // A feed is small, so it gets the whole-call limit that a download can't have.
    private val timeLimitedClient = httpClient.newBuilder().callTimeout(FEED_TIMEOUT).build()

    private val retry = Retry(pause)

    open fun fetchFeed(url: String): SyndFeed? =
        try {
            val request =
                Request
                    .Builder()
                    .url(url)
                    .addHeader("User-Agent", userAgent)
                    .build()
            val body = retry.run(url) { timeLimitedClient.newCall(request).execute().use { bodyOrThrow(it).string() } }
            SyndFeedInput().build(InputSource(StringReader(body)))
        } catch (error: Exception) {
            logger.error("Failed to get feed: $url", error)
            null
        }

    /** Downloads [url] to [targetPath]. Returns true when the file is present on disk. */
    open fun downloadAudio(
        url: String,
        targetPath: Path,
    ): Boolean {
        if (Files.exists(targetPath)) {
            logger.debug("Audio is already downloaded")
            return true
        }

        logger.debug("Downloading audio")
        val request =
            Request
                .Builder()
                .url(url)
                .addHeader("User-Agent", userAgent)
                .build()

        // The audio file is kept permanently, so a partial download must never
        // occupy the real name -- the existence check above would then treat a
        // truncated file as complete forever. Stage to a sibling and move only
        // once the stream has drained.
        val partialPath = targetPath.resolveSibling("${targetPath.fileName}.part")

        try {
            targetPath.parent?.let { Files.createDirectories(it) }
            retry.run(url) {
                httpClient.newCall(request).execute().use { response ->
                    val body = bodyOrThrow(response)
                    logger.debug("Writing... {}", targetPath)
                    body.byteStream().use { save(it, partialPath) }
                }
            }

            Files.move(partialPath, targetPath, StandardCopyOption.ATOMIC_MOVE)
            return true
        } catch (error: Exception) {
            logger.error("Failed to download $url", error)
            return false
        } finally {
            runCatching { Files.deleteIfExists(partialPath) }
        }
    }

    /** Has its own copy loop to tell a failed read from a failed write. Only a failed read is worth downloading again. */
    private fun save(
        input: InputStream,
        path: Path,
    ) {
        rethrowingAsDiskException { Files.newOutputStream(path) }.use { output ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var count = input.read(buffer)
            while (count >= 0) {
                rethrowingAsDiskException { output.write(buffer, 0, count) }
                count = input.read(buffer)
            }
        }
    }

    private inline fun <T> rethrowingAsDiskException(write: () -> T): T =
        try {
            write()
        } catch (error: IOException) {
            throw DiskException(error)
        }

    private fun bodyOrThrow(response: Response): ResponseBody {
        if (!response.isSuccessful) {
            throw HttpStatusException(response.code, Retry.parseRetryAfter(response.header("Retry-After"), now()))
        }
        return response.body
    }
}
