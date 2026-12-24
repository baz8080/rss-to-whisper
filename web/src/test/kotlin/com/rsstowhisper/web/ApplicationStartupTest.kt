package com.rsstowhisper.web

import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The only test that starts the container, and so the only one that resolves config properties. */
@QuarkusTest
class ApplicationStartupTest {
    @Inject
    lateinit var resource: SearchResource

    @Test
    fun `the application starts with a data URL resolved`() {
        assertFalse(resource.dataUrl.isBlank())
    }

    @Test
    fun `the audio URL falls back to the data URL`() {
        assertEquals(resource.dataUrl, resource.audioUrl)
    }
}
