package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.external.Voice
import com.rsstowhisper.writeWhole
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** The named voice a speaker matched, and how closely. */
internal class SpeakerName(
    val name: String,
    val similarity: Double,
)

/**
 * Who each diarized speaker is, stored beside the turns in [FILENAME]: its nearest named voice, where that is at least
 * [CUT] alike, or [AD_ELSEWHERE_CUT] for an ad labelled in another show. Keyed on the audio, the prints, the named
 * voices and both cuts, so a change to any of them makes it stale.
 */
internal object SpeakerNames {
    const val FILENAME = "speaker-names.json"

    /** The lowest cosine similarity that counts as a match. In blind checks by ear, none above it named the wrong person. */
    const val CUT = 0.65

    /**
     * For an ad voice in a show other than its label's. Ads are tried in every show, so they meet far more strangers:
     * on the corpus every wrong cross-show ad match scored 0.773 or less, and real ad reads have a median of 0.973.
     */
    const val AD_ELSEWHERE_CUT = 0.80

    private val mapper = ObjectMapper()

    fun match(
        voices: Map<Int, Voice>,
        candidates: List<NamedVoice>,
        show: String,
    ): Map<Int, SpeakerName> =
        voices
            .mapNotNull { (speaker, voice) ->
                candidates
                    .map { it to cosine(voice.print, it.voice.print) }
                    .maxByOrNull { it.second }
                    ?.takeIf { (candidate, similarity) -> similarity >= cutFor(candidate, show) }
                    ?.let { (candidate, similarity) -> speaker to SpeakerName(candidate.name, similarity) }
            }.toMap()

    private fun cutFor(
        candidate: NamedVoice,
        show: String,
    ): Double = if (candidate.isAd && candidate.show != show) AD_ELSEWHERE_CUT else CUT

    /** Both prints are unit length, so this is their dot product. */
    private fun cosine(
        print: FloatArray,
        other: FloatArray,
    ): Double {
        if (print.size != other.size) return 0.0
        var dot = 0.0
        for (i in print.indices) dot += print[i] * other[i]
        return dot
    }

    fun current(
        episodeDir: Path,
        audioSha256: String,
        printsSha256: String,
        voicesSha256: String,
    ): Boolean {
        val file = episodeDir.resolve(FILENAME)
        if (!Files.exists(file)) return false
        val stored =
            try {
                mapper.readValue(Files.readString(file), Map::class.java)
            } catch (error: IOException) {
                return false
            }
        return stored["audio_sha256"] == audioSha256 &&
            stored["prints_sha256"] == printsSha256 &&
            stored["voices_sha256"] == voicesSha256 &&
            stored["names"] is Map<*, *> &&
            stored["cut"] == CUT &&
            stored["ad_elsewhere_cut"] == AD_ELSEWHERE_CUT
    }

    fun write(
        episodeDir: Path,
        audioSha256: String,
        printsSha256: String,
        voicesSha256: String,
        names: Map<Int, SpeakerName>,
    ) {
        val record =
            mapOf(
                "audio_sha256" to audioSha256,
                "prints_sha256" to printsSha256,
                "voices_sha256" to voicesSha256,
                "cut" to CUT,
                "ad_elsewhere_cut" to AD_ELSEWHERE_CUT,
                "names" to
                    names
                        .toSortedMap()
                        .mapKeys { it.key.toString() }
                        .mapValues { (_, n) -> mapOf("name" to n.name, "similarity" to Math.round(n.similarity * 1000) / 1000.0) },
            )
        writeWhole(episodeDir.resolve(FILENAME), mapper.writeValueAsString(record))
    }
}
