package com.rsstowhisper.web.models

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

private val mapper = ObjectMapper()

/** The pipeline's prefix for a voice matched in every show, an ad read rather than a person in the episode. */
private const val AD_PREFIX = "ad:"

class SpeakerTurn(
    val startMillis: Long,
    val endMillis: Long,
    val speaker: Int,
)

/** An episode's diarized turns and the names index.py found for its speakers, by speaker number. */
class SpeakerTurns(
    val names: Map<Int, String>,
    val turns: List<SpeakerTurn>,
) {
    /** The voice that talks longest in the span; null where none does, or two talk equally long. */
    fun voiceOf(
        startMillis: Long,
        endMillis: Long,
    ): Int? {
        val talk = HashMap<Int, Long>()
        for (turn in turns) {
            val overlap = minOf(endMillis, turn.endMillis) - maxOf(startMillis, turn.startMillis)
            if (overlap > 0) talk.merge(turn.speaker, overlap, Long::plus)
        }
        val longest = talk.values.maxOrNull() ?: return null
        return talk.filterValues { it == longest }.keys.singleOrNull()
    }

    fun labelOf(speaker: Int): String {
        val name = names[speaker] ?: return "Speaker ${speaker + 1}"
        return if (name.startsWith(AD_PREFIX)) "Ad: ${name.removePrefix(AD_PREFIX).trim()}" else name
    }

    companion object {
        /** Null for a missing or malformed column, so the page shows the transcript without speakers. */
        fun parse(json: String?): SpeakerTurns? {
            if (json.isNullOrBlank()) return null
            val root = runCatching { mapper.readTree(json) }.getOrNull() ?: return null
            val names =
                root
                    .path("names")
                    .properties()
                    .asSequence()
                    .mapNotNull { (speaker, name) ->
                        val number = speaker.toIntOrNull() ?: return@mapNotNull null
                        if (name.isString) number to name.asString() else null
                    }.toMap()
            val turns = root.path("turns").mapNotNull(::turnOf)
            return SpeakerTurns(names, turns)
        }

        private fun turnOf(node: JsonNode): SpeakerTurn? {
            if (!node.isArray || node.size() != 3 || !node[0].isNumber || !node[1].isNumber || !node[2].isInt) return null
            return SpeakerTurn((node[0].asDouble() * 1000).toLong(), (node[1].asDouble() * 1000).toLong(), node[2].asInt())
        }
    }
}

/** The episode's speaker names as index.py stores them, a JSON list; empty for a missing or malformed column. */
fun parseSpeakers(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    val root = runCatching { mapper.readTree(json) }.getOrNull() ?: return emptyList()
    return root.filter { it.isString }.map { it.asString() }
}

/**
 * Each line labelled with its speaker where that changes. A line no voice holds, such as music, keeps the voice
 * before it, so a pause does not repeat the label.
 */
fun labelSpeakers(
    lines: List<TranscriptLine>,
    speakerTurns: SpeakerTurns?,
): List<TranscriptLine> {
    if (speakerTurns == null || speakerTurns.turns.isEmpty()) return lines
    var previous: Int? = null
    return lines.mapIndexed { index, line ->
        val end = line.endMillis ?: lines.getOrNull(index + 1)?.millis ?: line.millis
        val voice = speakerTurns.voiceOf(line.millis, end)
        if (voice == null || voice == previous) {
            line
        } else {
            previous = voice
            line.copy(speaker = speakerTurns.labelOf(voice))
        }
    }
}
