package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.AppConfig
import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.EpisodeNotDiarized
import com.rsstowhisper.external.SpeakerDiarizer
import com.rsstowhisper.external.SpeakerDiarizerFailed
import com.rsstowhisper.external.SpeechDetector
import com.rsstowhisper.external.SpeechDetectorFailed
import com.rsstowhisper.external.Transcriber
import com.rsstowhisper.external.TranscriberUnavailable
import com.rsstowhisper.external.WhisperRun
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.external.WordTimesMisplaced
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.RETRANSCRIBE_ATTEMPTED_FILENAME
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.TRANSCRIPT_FILENAME
import com.rsstowhisper.pipeline.SpeakerDiarization.Companion.MAX_UNDIARIZED_IN_A_ROW
import com.rsstowhisper.pipeline.SpeakerDiarization.Diarized
import com.rsstowhisper.writeWhole
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.format.DateTimeFormatter

/** Re-decodes, retimes, diarizes or names episodes that already have a transcript. */
internal class Retranscriber(
    private val config: AppConfig,
    private val paths: EpisodePaths,
    private val transcriber: Transcriber,
    private val speechDetector: SpeechDetector?,
    private val diarizer: SpeakerDiarizer?,
    private val decoder: EpisodeDecoder,
    private val diarization: SpeakerDiarization,
    private val retimer: EpisodeRetimer,
    private val artifacts: TranscriptArtifactWriter,
    private val jsonMapper: ObjectMapper,
) {
    fun retranscribe(request: RetranscribeRequest): Boolean {
        val dataDir = Path.of(config.dataDirectory)
        decoder.resetDecodeTally()
        diarization.forgetVoices()
        if (!Files.isWritable(dataDir)) {
            logger.error("The data_dir is missing, or not writable. Cannot continue")
            return false
        }
        if (!canServe(request)) return false

        val targets = RetranscribeTargets.find(dataDir, request)
        if (targets.isEmpty()) {
            logger.error("No episodes matched")
            return false
        }

        if (config.dryRun) {
            listDryRun(request, targets)
            return true
        }
        if (request.diarize && !diarizerWorks()) return false

        logger.info(
            when {
                request.retime -> "Retiming ${targets.size} episodes"
                request.diarize -> "Diarizing ${targets.size} episodes"
                request.nameSpeakers -> "Naming the speakers of ${targets.size} episodes"
                else -> "Re-transcribing ${targets.size} episodes"
            },
        )
        val tally = Tally()
        val stopped = retranscribeAll(targets, request, tally)
        val decoded = !request.diarize && !request.nameSpeakers || request.retime
        logTally(request, decoded, targets.size, tally)
        // Diarizing and naming alone write nothing into a pair.
        val paired = !decoded || verifyBatch(targets)
        return decoder.decodingWorked() && paired && !stopped
    }

    private fun listDryRun(
        request: RetranscribeRequest,
        targets: List<Path>,
    ) {
        val verb = verbFor(request)
        targets.forEach { logger.info("Would $verb ${it.parent.fileName}/${it.fileName}") }
        logger.info("Dry run: would $verb ${targets.size} episodes")
    }

    private fun verbFor(request: RetranscribeRequest) =
        when {
            request.retime -> "retime"
            request.diarize -> "diarize"
            request.nameSpeakers -> "name the speakers of"
            else -> "re-transcribe"
        }

    private fun diarizerWorks(): Boolean {
        try {
            requireNotNull(diarizer).check()
        } catch (error: SpeakerDiarizerFailed) {
            logger.error("${error.message}. Fix diarize_python and the diarize models. Cannot continue")
            return false
        }
        return true
    }

    /** False, having said why, when the request needs a tool or folder this config lacks. */
    private fun canServe(request: RetranscribeRequest): Boolean {
        if (request.diarize && diarizer == null) {
            logger.error("Diarizing needs diarize_python, diarize_segmentation_model and diarize_embedding_model in pods.yaml")
            return false
        }
        if (request.retime && speechDetector == null) {
            logger.error("Retiming needs vad_binary and vad_model in pods.yaml")
            return false
        }
        if (request.nameSpeakers && config.voices == null) {
            logger.error("Naming speakers needs voices in pods.yaml")
            return false
        }
        if ((request.diarize || request.nameSpeakers) && config.voices != null) {
            val voices = diarization.speakerVoices
            when {
                voices != null -> logger.info("${voices.all.size} named voices in ${config.voices}")
                request.nameSpeakers && diarization.voicesProblem != null -> return false
                request.nameSpeakers -> {
                    logger.error("The voices folder ${config.voices} does not exist; add-voices makes it")
                    return false
                }
                diarization.voicesProblem == null -> logger.info("No voices folder at ${config.voices} yet, so no speakers are named")
            }
        }
        val decodes = !request.retime && !request.diarize && !request.nameSpeakers
        if (!config.dryRun && decodes && !transcriber.ping()) {
            logger.error("No answer from the whisper server at ${config.whisperServerUrl}. Cannot continue")
            return false
        }
        if (decodes) decoder.warnIfModelUnnamed()
        return true
    }

    private class Tally {
        var done = 0
        var diarized = 0
        var printed = 0
        var named = 0
    }

    private enum class Next { GO_ON, STOP }

    /** True when the batch stopped before its last target. */
    private fun retranscribeAll(
        targets: List<Path>,
        request: RetranscribeRequest,
        tally: Tally,
    ): Boolean {
        val undiarized = diarization.UndiarizedStreak()
        for (target in targets) {
            if (request.diarize) {
                if (diarizeTarget(target, undiarized, tally) == Next.STOP) return true
                if (!request.retime) continue
            }
            if (request.nameSpeakers) {
                nameTarget(target, tally)
                if (!request.retime) continue
            }
            if (decodeTarget(target, request, tally) == Next.STOP) return true
        }
        return false
    }

    private fun diarizeTarget(
        target: Path,
        undiarized: SpeakerDiarization.UndiarizedStreak,
        tally: Tally,
    ): Next {
        try {
            when (diarization.diarizeEpisode(target)) {
                Diarized.TURNS -> tally.diarized++
                Diarized.PRINTS -> tally.printed++
                Diarized.ALREADY -> {}
            }
            undiarized.reset()
        } catch (error: SpeakerDiarizerFailed) {
            logger.error("Stopping: ${error.message}. Fix diarize_python and the diarize models")
            return Next.STOP
        } catch (error: EpisodeNotDiarized) {
            logger.error("Could not diarize ${labelOf(target)}: ${error.message}")
            val broken = undiarized.failed()
            if (broken != null) {
                logger.error("Stopping: $MAX_UNDIARIZED_IN_A_ROW episodes in a row could not be diarized, and ${broken.message}")
                return Next.STOP
            }
        } catch (error: Exception) {
            logger.error("Could not diarize ${labelOf(target)}", error)
        }
        return Next.GO_ON
    }

    private fun nameTarget(
        target: Path,
        tally: Tally,
    ) {
        try {
            if (diarization.nameEpisode(target)) tally.named++
        } catch (error: EpisodeNotDiarized) {
            logger.warn("Could not name the speakers of ${labelOf(target)}: ${error.message}")
        } catch (error: Exception) {
            logger.error("Could not name the speakers of ${labelOf(target)}", error)
        }
    }

    private fun decodeTarget(
        target: Path,
        request: RetranscribeRequest,
        tally: Tally,
    ): Next {
        val attempted =
            try {
                val written =
                    if (request.retime) {
                        retimer.retimeEpisode(target)
                    } else {
                        retranscribeEpisode(target, request.force)
                    }
                if (written) tally.done++
                true
            } catch (error: WordTimesMisplaced) {
                logger.error("Stopping: ${error.message}")
                return Next.STOP
            } catch (error: SpeechDetectorFailed) {
                logger.error("Stopping: ${error.message}. Fix vad_binary/vad_model")
                return Next.STOP
            } catch (error: TranscriberUnavailable) {
                // Nothing was decoded, so nothing was learned about this
                // episode. Rotating it to the back would mean a server that
                // died on the third target sent the rest of the window away
                // unexamined, for as many runs as it takes to come round.
                logger.error("Could not re-transcribe ${labelOf(target)}: ${error.message}")
                false
            } catch (error: Exception) {
                logger.error("Could not ${verbFor(request)} ${labelOf(target)}", error)
                true
            }
        if (attempted) markRetranscribeAttempted(target)
        return Next.GO_ON
    }

    private fun labelOf(target: Path) = "${target.parent.fileName}/${target.fileName}"

    private fun logTally(
        request: RetranscribeRequest,
        decoded: Boolean,
        targets: Int,
        tally: Tally,
    ) {
        if (request.diarize) {
            val prints = if (tally.printed > 0) "; made voice prints for ${tally.printed} more" else ""
            logger.info("Diarized ${tally.diarized} of $targets episodes$prints")
        }
        if (request.nameSpeakers && !request.diarize) logger.info("Named the speakers of ${tally.named} of $targets episodes")
        val rewritten = if (request.retime) "Retimed" else "Re-transcribed"
        if (decoded) logger.info("$rewritten ${tally.done} of $targets episodes")
    }

    /** Every target, written or not: one this run declined to replace can still be a broken pair. */
    private fun verifyBatch(targets: List<Path>): Boolean {
        val offenders =
            targets.filter { Files.exists(it.resolve(TRANSCRIPT_FILENAME)) }.mapNotNull { target ->
                when (val verdict = TranscriptPair.check(target)) {
                    is TranscriptPair.Diverged -> verdict.reason
                    is TranscriptPair.Unreadable -> "could not be checked: ${verdict.reason}"
                    else -> null
                }?.let { "${labelOf(target)}: $it" }
            }
        if (offenders.isEmpty()) {
            logger.info("All ${targets.size} episodes have a transcript.json and words.jsonl.gz from one decode")
            return true
        }
        logger.error(
            "${offenders.size} of ${targets.size} episodes still have a transcript.json and words.jsonl.gz " +
                "from different decodes:\n  ${offenders.joinToString("\n  ")}",
        )
        return false
    }

    /**
     * Recorded for every attempt, not every success: the episodes that starve
     * the selection are exactly the ones `retranscribeEpisode` keeps refusing.
     */
    private fun markRetranscribeAttempted(episodeDirPath: Path) {
        try {
            writeWhole(
                episodeDirPath.resolve(RETRANSCRIBE_ATTEMPTED_FILENAME),
                DateTimeFormatter.ISO_INSTANT.format(Instant.now()),
            )
        } catch (error: Exception) {
            logger.warn("Could not record the re-transcription attempt for ${episodeDirPath.fileName}", error)
        }
    }

    private fun retranscribeEpisode(
        episodeDirPath: Path,
        force: Boolean = false,
    ): Boolean {
        val label = labelOf(episodeDirPath)
        val audioPath = paths.audioFileFor(episodeDirPath)
        if (!Files.exists(audioPath) || Files.size(audioPath) == 0L) {
            logger.error("Cannot re-transcribe $label: it has no audio")
            return false
        }
        val existing = existingTranscript(episodeDirPath, label) ?: return false

        val previous = QualityReport.fromMap(existing["episode_quality"] as? Map<*, *>)?.let { measureStretchCopies(it, existing) }
        if (!force && vadConfirmedSilent(existing)) {
            logger.info("$label was emptied by a repair VAD confirmed was over silence; keeping it")
            return false
        }
        // Read before the decode, not after: a pair that cannot be read now is left for a run that can.
        val verdict = TranscriptPair.check(episodeDirPath)
        if (verdict is TranscriptPair.Unreadable) {
            logger.warn("Cannot re-transcribe $label: ${verdict.reason}")
            return false
        }

        val scored = decoder.transcribeEpisode(audioPath, episodeDirPath, paths.podcastFor(episodeDirPath), label)
        if (scored.transcription.isEmpty) {
            logger.warn("Re-transcription of $label found no speech; keeping the existing transcript")
            return false
        }
        if (!replaces(episodeDirPath, label, previous, scored, verdict, force)) return false

        // Every other field was derived from a feed entry that may no longer
        // exist, so the existing values are the best there are. The duration is
        // the exception, and only for a recovered episode: that number came
        // from the previous decode, so this decode supersedes it -- but only if
        // it produced one, since null drops the episode out of the web module's
        // duration filters.
        val updated = existing.toMutableMap()
        updated["episode_transcript"] = scored.transcription.vtt
        updated["episode_quality"] = scored.quality.toMap()
        if (existing["episode_metadata_recovered"] == true) {
            scored.transcription.durationSeconds?.let { updated["episode_duration"] = it }
        }

        val replacing = TranscriptPair.runIdOf(existing)
        if (!artifacts.writeTranscriptArtifacts(episodeDirPath, label, scored.transcription, updated, replace = true, replacing)) {
            return false
        }
        paths.dropLegacyFiles(episodeDirPath)
        logger.info("Re-transcribed $label")
        return true
    }

    private fun existingTranscript(
        episodeDirPath: Path,
        label: String,
    ): Map<String, Any?>? {
        val jsonPath = episodeDirPath.resolve(TRANSCRIPT_FILENAME)
        if (!Files.exists(jsonPath)) {
            // Nothing to preserve, and the feed path is what should pick it
            // up -- redoing it here would write a transcript with no metadata.
            logger.error("Cannot re-transcribe $label: it has no transcript.json")
            return null
        }
        @Suppress("UNCHECKED_CAST")
        return jsonMapper.readValue(Files.readString(jsonPath), Map::class.java) as Map<String, Any?>
    }

    /** Whether the new decode may overwrite what is on disk; false, having said why, when not. */
    private fun replaces(
        episodeDirPath: Path,
        label: String,
        previous: QualityReport?,
        scored: ScoredTranscription,
        verdict: TranscriptPair.Verdict,
        force: Boolean,
    ): Boolean {
        // The comparison reaches word times only once flags and punctuation are
        // level, so a decode that came back with none can still win outright on
        // a flag the other tripped -- overwriting a transcript flagged for low
        // confidence and taking its sidecar down too. The server was asked for
        // token_timestamps, so this is a server that ignored it.
        //
        // The stored score decides this, not the sidecar file: writing the
        // sidecar is allowed to fail, which leaves an episode whose decode had
        // word times and whose flags say so, with no file to find them in.
        val hadWordTimes =
            previous?.meanWordProbability != null ||
                Files.exists(episodeDirPath.resolve(WhisperTranscription.WORDS_FILENAME))
        if (scored.transcription.words.isEmpty() && hadWordTimes) {
            logger.warn(
                "Re-transcription of $label came back with no word timestamps and would drop the ones it has; " +
                    "keeping the existing transcript. Is token_timestamps still set on the server?",
            )
            return false
        }

        // Outside the force branch: a decode with no words is not a worse redo,
        // it is no redo at all, and transcription.isEmpty does not catch it --
        // segments carrying timestamps and no text render a non-blank VTT.
        if (previous != null && previous.hasSpeech && !scored.quality.hasSpeech) {
            logger.warn("Re-transcription of $label found no speech; keeping the existing transcript")
            return false
        }

        // Whisper is not deterministic, so a re-decode can come back worse than
        // the transcript it would overwrite, and this write is the only copy of
        // it. Judged the way transcribeEpisode judges its retry, so redoing an
        // episode can improve it or leave it alone, never cost it a decode.
        // A pair from two decodes is not kept on its score: neither half of it is usable.
        val diverged = verdict as? TranscriptPair.Diverged
        if (diverged != null) {
            logger.info("$label is being replaced whatever it scores: ${diverged.reason}")
        } else if (previous != null && previous.isBetterThan(scored.quality)) {
            val outcome = if (force) "keeping it anyway, as asked" else "keeping the existing transcript"
            logger.warn(
                "Re-transcription of $label scored worse than what is on disk " +
                    "(${scored.quality.summary} against ${previous.summary}); $outcome",
            )
            if (!force) return false
        }
        return true
    }

    /** Emptied by a repair whose VAD heard nothing there: whisper would only invent something again. */
    private fun vadConfirmedSilent(transcript: Map<String, Any?>): Boolean {
        val run = transcript[WhisperRun.FIELD] as? Map<*, *> ?: return false
        val checked = (run["repairs"] as? List<*>).orEmpty().any { (it as? Map<*, *>)?.get("speech_checked") == true }
        return checked &&
            (run["words"] as? Number)?.toInt() == 0 &&
            TranscriptPair.cueTexts(transcript["episode_transcript"]?.toString().orEmpty()).all { it.isBlank() }
    }

    /** A score stored before stretch-copies were counted, counted from its own transcript so the comparison sees them. */
    private fun measureStretchCopies(
        report: QualityReport,
        transcript: Map<String, Any?>,
    ): QualityReport {
        if (report.stretchCopies != null) return report
        val parsed = TranscriptPair.parseCues(transcript["episode_transcript"]?.toString().orEmpty())
        if (parsed.any { it.start == null || it.end == null }) return report
        val copies = TranscriptQuality.stretchCopyCues(parsed.map { Cue(it.start!!, it.end!!, it.text.trimEnd('\n')) }).size
        val flags = if (copies > 0) (report.flags + TranscriptQuality.FLAG_STRETCH_COPY).distinct() else report.flags
        return report.copy(stretchCopies = copies, flags = flags)
    }

    companion object {
        private val logger = LoggerFactory.getLogger(Retranscriber::class.java)
    }
}
