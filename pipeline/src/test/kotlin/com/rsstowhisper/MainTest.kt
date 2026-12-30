package com.rsstowhisper

import com.rsstowhisper.pipeline.RetranscribeMode
import com.rsstowhisper.pipeline.RetranscribeRequest
import kotlin.test.Test
import kotlin.test.assertEquals

class MainTest {
    private val targets = Targets(paths = listOf("Show/episode"), flagged = true, limit = 5)
    private val listed = Listed(paths = listOf("Show/listed"), ids = listOf("abcd1234"))
    private val base =
        RetranscribeRequest(paths = listOf("Show/episode", "Show/listed"), ids = listOf("abcd1234"), flagged = true, limit = 5)

    @Test
    fun `a re-transcription request adds the listed targets to the named ones`() {
        assertEquals(base.copy(force = true), retranscribeRequest(TargetedCommand.Retranscribe(targets, force = true), listed))
    }

    @Test
    fun `each targeted command asks for its own mode`() {
        assertEquals(
            base.copy(mode = RetranscribeMode.Retime(diarizeFirst = true)),
            retranscribeRequest(TargetedCommand.Retime(targets, diarize = true), listed),
        )
        assertEquals(base.copy(mode = RetranscribeMode.Diarize), retranscribeRequest(TargetedCommand.Diarize(targets), listed))
        assertEquals(base.copy(mode = RetranscribeMode.NameSpeakers), retranscribeRequest(TargetedCommand.NameSpeakers(targets), listed))
    }
}
