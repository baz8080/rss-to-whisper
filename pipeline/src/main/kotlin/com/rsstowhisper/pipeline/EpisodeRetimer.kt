package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.SpeechDetector
import com.rsstowhisper.external.Transcriber
import com.rsstowhisper.external.WhisperRun
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.TRANSCRIPT_FILENAME
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

internal class EpisodeRetimer(
    private val config: AppConfig,
    private val paths: EpisodePaths,
    private val transcriber: Transcriber,
    private val speechDetector: SpeechDetector?,
    private val diarization: SpeakerDiarization,
    private val artifacts: TranscriptArtifactWriter,
    private val jsonMapper: ObjectMapper,
) {
    /** Moves the words and cues whisper timed before their speech to where VAD hears it start, with no decode. */
    fun retimeEpisode(episodeDirPath: Path): Boolean {
        val label = episodeDirPath.parent.fileName.toString() + "/" + episodeDirPath.fileName
        val audioPath = paths.audioFileFor(episodeDirPath)
        if (!Files.exists(audioPath) || Files.size(audioPath) == 0L) {
            logger.error("Cannot retime $label: it has no audio")
            return false
        }
        if (!pairCanBeRetimed(episodeDirPath, label)) return false

        @Suppress("UNCHECKED_CAST")
        val existing =
            jsonMapper.readValue(
                Files.readString(episodeDirPath.resolve(TRANSCRIPT_FILENAME)),
                Map::class.java,
            ) as Map<String, Any?>
        val cues = cuesOf(existing, label) ?: return false

        val podcast = paths.podcastFor(episodeDirPath)
        val retimed = retimedAgainstSpeech(episodeDirPath, audioPath, label, existing, cues, podcast) ?: return false

        val written = retimed.transcription.copy(run = retimeRun(existing, audioPath, podcast, retimed))
        val updated = existing.toMutableMap()
        updated["episode_transcript"] = written.vtt
        updated["episode_quality"] = TranscriptQuality.score(written).toMap()
        val replacing = TranscriptPair.runIdOf(existing)
        if (!artifacts.writeTranscriptArtifacts(episodeDirPath, label, written, updated, replace = true, replacing)) return false
        logger.info("Retimed $label: ${retimed.words} held words and ${retimed.cues} early cues retimed")
        return true
    }

    private fun retimedAgainstSpeech(
        episodeDirPath: Path,
        audioPath: Path,
        label: String,
        existing: Map<String, Any?>,
        cues: List<Cue>,
        podcast: PodcastConfig,
    ): Retiming.Retimed? {
        val prompt = TranscriptDefects.Prompt(podcast.initialPrompt ?: config.defaultPrompt)
        val wordsPath = episodeDirPath.resolve(WhisperTranscription.WORDS_FILENAME)
        if (!Files.exists(wordsPath)) {
            logger.warn("Cannot retime $label: its decode has no word timings to move; re-transcribe it instead")
            return null
        }
        val base = WhisperTranscription.of(cues, TranscriptPair.readWords(wordsPath))
        val voices = diarization.speakersFor(episodeDirPath, existing)?.let { TranscriptDefects.Voices(it, base.words) }
        val defects = TranscriptDefects.defectCues(cues, prompt, voices)
        val detector = speechDetector
        if (detector == null) {
            logger.warn("Cannot retime $label: it needs vad_binary and vad_model")
            return null
        }
        val speech = detector.speech(audioPath)
        if (!SpeechChunks.plausible(base, defects, speech)) {
            logger.warn("VAD hears no speech under most of $label's cues; not retiming it")
            return null
        }

        val filler = cues.indices.filter { TranscriptDefects.filler(cues[it], prompt) }
        val retimed = Retiming.retime(base, speech, defects + filler)
        if (retimed.words + retimed.cues == 0) {
            logger.info("$label has no early cues to retime")
            return null
        }
        return retimed
    }

    private fun pairCanBeRetimed(
        episodeDirPath: Path,
        label: String,
    ): Boolean {
        when (val verdict = TranscriptPair.check(episodeDirPath)) {
            TranscriptPair.Consistent -> return true
            TranscriptPair.Unpaired -> logger.warn("Cannot retime $label: it has no word timings to move; re-transcribe it instead")
            is TranscriptPair.Diverged -> logger.warn("Cannot retime $label: ${verdict.reason}; re-transcribe it instead")
            is TranscriptPair.Unreadable -> logger.warn("Cannot retime $label: ${verdict.reason}")
        }
        return false
    }

    private fun cuesOf(
        existing: Map<String, Any?>,
        label: String,
    ): List<Cue>? {
        val parsedCues = TranscriptPair.parseCues(existing["episode_transcript"]?.toString().orEmpty())
        if (parsedCues.any { it.start == null || it.end == null }) {
            logger.warn("Cannot retime $label: a cue timestamp does not parse; re-transcribe it instead")
            return null
        }
        return parsedCues.map { Cue(it.start!!, it.end!!, it.text.trimEnd('\n')) }
    }

    private fun retimeRun(
        existing: Map<String, Any?>,
        audioPath: Path,
        podcast: PodcastConfig,
        retimed: Retiming.Retimed,
    ): WhisperRun {
        val language = podcast.language ?: config.language
        val base = existing[WhisperRun.FIELD] as? Map<*, *>
        val audio = AudioIdentity(audioSha256(base, audioPath), Files.size(audioPath))
        // Nothing is decoded, so the server and model are those of the decode whose words moved.
        return WhisperRun(
            runId = WhisperRun.newId(),
            decodedAt = WhisperRun.now(),
            serverUrl = if (base != null) base["server_url"]?.toString().orEmpty() else config.whisperServerUrl,
            model = if (base != null) base["model"] as? String else config.whisperModel,
            request = requestOf(existing) ?: transcriber.requestFields(language, podcast.initialPrompt),
            audioSha256 = audio.sha256,
            audioBytes = audio.bytes,
            pipelineVersion = WhisperRun.pipelineVersion,
            words = retimed.transcription.words.size,
            base = base,
            repairs =
                listOf(
                    mapOf(
                        "kind" to "retime",
                        "words_moved" to retimed.words,
                        "cues_moved" to retimed.cues,
                        "seconds_moved" to Math.round(retimed.seconds * 10) / 10.0,
                    ),
                ),
        )
    }

    private fun requestOf(transcript: Map<String, Any?>): Map<String, String>? =
        ((transcript[WhisperRun.FIELD] as? Map<*, *>)?.get("request") as? Map<*, *>)?.entries?.associate { (k, v) -> "$k" to "$v" }

    companion object {
        private val logger = LoggerFactory.getLogger(EpisodeRetimer::class.java)
    }
}
