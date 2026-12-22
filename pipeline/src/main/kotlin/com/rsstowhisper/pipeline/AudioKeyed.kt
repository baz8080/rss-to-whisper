package com.rsstowhisper.pipeline

/** What the files diarization writes beside the pair share: a key of the audio and models. */
internal object AudioKeyed {
    /**
     * Whether [stored] is for the audio with [audioSha256]. Without a hash, as for a transcript from before decodes
     * recorded one, a file for audio of [audioBytes] is taken.
     */
    fun sameAudio(
        stored: Map<*, *>,
        audioSha256: String?,
        audioBytes: Long?,
    ): Boolean =
        if (audioSha256 != null) {
            stored["audio_sha256"] == audioSha256
        } else {
            audioBytes != null && (stored["audio_bytes"] as? Number)?.toLong() == audioBytes
        }

    fun current(
        stored: Map<*, *>,
        audioSha256: String,
        audioBytes: Long,
        models: Map<String, Any>,
    ): Boolean =
        stored["audio_sha256"] == audioSha256 &&
            (stored["audio_bytes"] as? Number)?.toLong() == audioBytes &&
            models.all { (key, value) -> stored[key]?.toString() == value.toString() }
}
