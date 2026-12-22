package com.rsstowhisper.web

import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Holds the page's colours, ours and Pico's, to WCAG AA. */
class StylesheetTest {
    private val css = resource("/META-INF/resources/styles.css")
    private val pico = resource("/META-INF/resources/pico.classless.min.css")

    private val light = variables(pico, "[data-theme=light]{") + variables(css, ":root {")
    private val systemDark = variables(css, ":root:not([data-theme]) {")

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
        assertEquals(emptyList(), failures(light))
    }

    @Test
    fun `text passes AA contrast in the dark palette`() {
        assertEquals(emptyList(), failures(light + variables(pico, "[data-theme=dark]{") + systemDark))
    }

    @Test
    fun `both dark palettes are the same`() {
        assertEquals(systemDark, variables(css, "[data-theme=\"dark\"] {"))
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

    private fun variables(
        stylesheet: String,
        selector: String,
    ): Map<String, String> {
        val block = stylesheet.substringAfter(selector, missingDelimiterValue = "").substringBefore("}")
        return Regex("(--[a-z-]+):\\s*([^;]+)").findAll(block).associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun colour(
        name: String,
        palette: Map<String, String>,
    ): String {
        val value = palette.getValue(name)
        val reference = Regex("var\\((--[a-z-]+).*").matchEntire(value) ?: return value
        return colour(reference.groupValues[1], palette)
    }

    private fun luminance(colour: String): Double {
        val (red, green, blue) =
            channels(colour).map { channel ->
                val level = channel / 255
                if (level <= 0.04045) level / 12.92 else ((level + 0.055) / 1.055).pow(2.4)
            }
        return 0.2126 * red + 0.7152 * green + 0.0722 * blue
    }

    /** Reads `#fff`, `#0172ad` and `rgb(19, 22.5, 30.5)`, the forms the two stylesheets use. */
    private fun channels(colour: String): List<Double> {
        if (colour.startsWith("rgb(")) {
            return colour.removeSurrounding("rgb(", ")").split(",").map { it.trim().toDouble() }
        }
        val digits = colour.removePrefix("#")
        val pairs = if (digits.length == 3) digits.map { "$it$it" } else digits.chunked(2)
        return pairs.map { it.toInt(16).toDouble() }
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
