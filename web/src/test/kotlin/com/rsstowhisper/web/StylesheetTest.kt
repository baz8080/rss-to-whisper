package com.rsstowhisper.web

import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Holds the page's colours to WCAG AA. Pico comes from a CDN, so the colours used from it are copied here. */
class StylesheetTest {
    private val css = resource("/META-INF/resources/styles.css")

    private val picoLight =
        mapOf(
            "--pico-background-color" to "#ffffff",
            "--pico-card-background-color" to "#ffffff",
            "--pico-color" to "#373c44",
            "--pico-muted-color" to "#646b79",
            "--pico-primary" to "#0172ad",
            "--pico-primary-background" to "#0172ad",
            "--pico-primary-hover-background" to "#02659a",
            "--pico-primary-inverse" to "#ffffff",
            "--pico-mark-background-color" to "#fce6bf",
            "--pico-mark-color" to "#0f1114",
        )

    private val picoDark =
        mapOf(
            "--pico-background-color" to "#13171f",
            "--pico-card-background-color" to "#181c25",
            "--pico-color" to "#c2c7d0",
            "--pico-muted-color" to "#7b8495",
            "--pico-primary" to "#01aaff",
            "--pico-primary-background" to "#0172ad",
            "--pico-primary-hover-background" to "#017fc0",
            "--pico-primary-inverse" to "#ffffff",
            "--pico-mark-background-color" to "#014063",
            "--pico-mark-color" to "#ffffff",
        )

    private val lineBackgrounds =
        listOf(
            "--app-surface",
            "--app-line-hover-background",
            "--app-line-active-background",
            "--app-line-match-background",
            "--app-line-current-match-background",
        )

    private val textPairs =
        lineBackgrounds.flatMap { listOf("--pico-color" to it, "--pico-primary" to it) } +
            listOf(
                "--pico-muted-color" to "--app-surface",
                "--pico-color" to "--app-snippet-background",
                "--app-mark-color" to "--app-mark-background",
                "--app-low-confidence-color" to "--app-surface",
                "--app-low-confidence-color" to "--app-line-hover-background",
                "--app-low-confidence-color" to "--app-line-active-background",
                "--app-pill-color" to "--app-pill-background",
                "--app-pill-hover-color" to "--app-pill-hover-background",
                "--app-pill-active-color" to "--app-pill-active-background",
                "--app-pill-active-hover-color" to "--app-pill-active-hover-background",
                "--pico-primary-inverse" to "--pico-primary-background",
                "--pico-primary-inverse" to "--pico-primary-hover-background",
            )

    @Test
    fun `text passes AA contrast in the light palette`() {
        assertEquals(emptyList(), failures(picoLight + variables(":root {")))
    }

    @Test
    fun `text passes AA contrast in the dark palette`() {
        val light = variables(":root {")
        assertEquals(emptyList(), failures(picoDark + light + variables(":root:not([data-theme]) {")))
    }

    @Test
    fun `both dark palettes are the same`() {
        assertEquals(variables(":root:not([data-theme]) {"), variables("[data-theme=\"dark\"] {"))
    }

    @Test
    fun `every page says what language it is in`() {
        for (page in listOf("search", "episode", "podcasts")) {
            assertContains(resource("/templates/$page.html"), "<html lang=\"en\"", message = page)
        }
    }

    private fun failures(palette: Map<String, String>): List<String> =
        textPairs.mapNotNull { (text, background) ->
            val ratio = contrast(luminance(colour(text, palette)), luminance(colour(background, palette)))
            if (ratio < AA_TEXT) "$text on $background is %.2f".format(ratio) else null
        }

    private fun variables(selector: String): Map<String, String> {
        val block = css.substringAfter("\n$selector", css.substringAfter(selector)).substringBefore("}")
        return Regex("(--[a-z-]+):\\s*([^;]+);").findAll(block).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun colour(
        name: String,
        palette: Map<String, String>,
    ): String {
        val value = palette.getValue(name)
        val reference = Regex("var\\((--[a-z-]+),.*").matchEntire(value) ?: return value
        return colour(reference.groupValues[1], palette)
    }

    private fun luminance(hex: String): Double {
        val digits = hex.removePrefix("#").let { if (it.length == 3) it.map { digit -> "$digit$digit" }.joinToString("") else it }
        val (red, green, blue) =
            digits.chunked(2).map { channel ->
                val level = channel.toInt(16) / 255.0
                if (level <= 0.04045) level / 12.92 else ((level + 0.055) / 1.055).pow(2.4)
            }
        return 0.2126 * red + 0.7152 * green + 0.0722 * blue
    }

    private fun contrast(
        one: Double,
        other: Double,
    ): Double = (maxOf(one, other) + 0.05) / (minOf(one, other) + 0.05)

    private fun resource(path: String): String = checkNotNull(javaClass.getResource(path)) { path }.readText()

    private companion object {
        const val AA_TEXT = 4.5
    }
}
