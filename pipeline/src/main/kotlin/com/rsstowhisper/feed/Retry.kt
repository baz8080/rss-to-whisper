package com.rsstowhisper.feed

import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

internal class HttpStatusException(
    val code: Int,
    val retryAfter: Duration? = null,
) : IOException("HTTP $code")

/** The file could not be written. Downloading it again would not help. */
internal class DiskException(
    cause: IOException,
) : IOException(cause.message, cause)

/** Tries a request again when the failure may pass: a network error, a 5xx or a 429. */
internal class Retry(
    private val pause: (Duration) -> Unit = { Thread.sleep(it) },
) {
    fun <T> run(
        label: String,
        attempt: () -> T,
    ): T {
        for (delay in DELAYS) {
            try {
                return attempt()
            } catch (error: IOException) {
                val wait = waitAfter(error, delay) ?: throw error
                logger.warn("$label failed (${error.message}); trying again in ${wait.toSeconds()} s")
                pause(wait)
            }
        }
        return attempt()
    }

    /** Null when trying again would not help, or the server asks for a longer wait than a run should sit through. */
    private fun waitAfter(
        error: IOException,
        delay: Duration,
    ): Duration? {
        if (error is DiskException) return null
        if (error !is HttpStatusException) return delay
        if (error.code != TOO_MANY_REQUESTS && error.code < SERVER_ERROR) return null
        return maxOf(error.retryAfter ?: delay, delay).takeIf { it <= LONGEST_WAIT }
    }

    companion object {
        private val DELAYS = listOf(Duration.ofSeconds(2), Duration.ofSeconds(8))
        private val LONGEST_WAIT = Duration.ofMinutes(2)
        private const val TOO_MANY_REQUESTS = 429
        private const val SERVER_ERROR = 500

        private val logger = LoggerFactory.getLogger(Retry::class.java)

        /** A `Retry-After` header is a number of seconds or an HTTP date. */
        fun retryAfter(
            header: String?,
            now: Instant,
        ): Duration? {
            val value = header?.trim() ?: return null
            value.toLongOrNull()?.let { return Duration.ofSeconds(it) }
            return try {
                Duration.between(now, Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(value)))
            } catch (_: DateTimeParseException) {
                // An unreadable header is no header: the usual delay applies.
                null
            }
        }
    }
}
