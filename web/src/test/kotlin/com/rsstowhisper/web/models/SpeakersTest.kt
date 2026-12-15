package com.rsstowhisper.web.models

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpeakersTest {
    private val speakerTurns =
        SpeakerTurns.parse(
            """{"names":{"0":"Host Name","2":"ad:Mattress Co"},"turns":[[0.0,4.0,0],[4.0,6.0,1],[8.0,10.0,2]]}""",
        )!!

    private fun line(
        startSeconds: Int,
        endSeconds: Int?,
    ) = TranscriptLine(startSeconds * 1_000L, "text", endMillis = endSeconds?.let { it * 1_000L })

    @Test
    fun `parses names and turns in milliseconds`() {
        assertEquals(mapOf(0 to "Host Name", 2 to "ad:Mattress Co"), speakerTurns.names)
        assertEquals(listOf(0, 1, 2), speakerTurns.turns.map { it.speaker })
        assertEquals(4_000L, speakerTurns.turns[0].endMillis)
    }

    @Test
    fun `malformed json has no turns`() {
        assertNull(SpeakerTurns.parse("{not json"))
        assertNull(SpeakerTurns.parse(null))
    }

    @Test
    fun `malformed turns are dropped`() {
        val parsed = SpeakerTurns.parse("""{"names":{},"turns":[[0.0,1.0,0],[1.0,"x",1],[2.0,3.0]]}""")!!
        assertEquals(1, parsed.turns.size)
    }

    @Test
    fun `the voice is the one that talks longest in the span`() {
        assertEquals(0, speakerTurns.voiceOf(3_000L, 4_500L))
        assertEquals(1, speakerTurns.voiceOf(3_500L, 5_000L))
        assertNull(speakerTurns.voiceOf(6_000L, 8_000L))
    }

    @Test
    fun `labels name the speaker, mark ad reads, and number the unnamed from one`() {
        assertEquals("Host Name", speakerTurns.labelOf(0))
        assertEquals("Speaker 2", speakerTurns.labelOf(1))
        assertEquals("Ad: Mattress Co", speakerTurns.labelOf(2))
    }

    @Test
    fun `a label appears only where the voice changes, and a silent line keeps the voice before it`() {
        val lines = listOf(line(0, 2), line(2, 4), line(4, 6), line(6, 8), line(8, 10), line(10, 12))
        val labelled = labelSpeakers(lines, speakerTurns)
        assertEquals(listOf("Host Name", null, "Speaker 2", null, "Ad: Mattress Co", null), labelled.map { it.speaker })
    }

    @Test
    fun `a line without an end time runs to the next line`() {
        val labelled = labelSpeakers(listOf(line(0, null), line(4, null), line(6, null)), speakerTurns)
        assertEquals(listOf("Host Name", "Speaker 2", null), labelled.map { it.speaker })
    }

    @Test
    fun `without turns the lines are unchanged`() {
        val lines = listOf(line(0, 2))
        assertSame(lines, labelSpeakers(lines, null))
    }

    @Test
    fun `speakers parse from a json list and ignore anything else`() {
        assertEquals(listOf("A", "B"), parseSpeakers("""["A","B",3]"""))
        assertTrue(parseSpeakers("nope").isEmpty())
        assertTrue(parseSpeakers(null).isEmpty())
    }
}
