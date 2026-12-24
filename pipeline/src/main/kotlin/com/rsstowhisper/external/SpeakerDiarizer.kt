package com.rsstowhisper.external

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.IOException
import java.lang.ProcessBuilder.Redirect
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** The diarization step cannot run at all, and will fail every file until it is fixed. */
class SpeakerDiarizerFailed(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** One file could not be diarized: an mp3 ffmpeg cannot decode, or one that takes too long. */
class EpisodeNotDiarized(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

data class SpeakerTurn(
    val start: Double,
    val end: Double,
    val speaker: Int,
)

/** A speaker's voice print: the unit-length mean of its turns' embeddings, weighted by how long each is. */
class Voice(
    val seconds: Double,
    val print: FloatArray,
)

class Diarization(
    val turns: List<SpeakerTurn>,
    val voices: Map<Int, Voice>,
)

/**
 * Who speaks when, from sherpa-onnx's offline speaker diarization (pyannote segmentation, a speaker embedding,
 * fast clustering), and each speaker's voice print, run by the `diarize.py` bundled with the pipeline under [python].
 * Needs ffmpeg on PATH.
 */
open class SpeakerDiarizer(
    private val python: String,
    private val segmentation: String,
    private val embedding: String,
    private val threads: Int = 4,
    val timeoutSeconds: Long = TIMEOUT_MINUTES * 60,
    private val checkSeconds: Long = CHECK_MINUTES * 60,
) {
    /** What the turns depend on besides the audio; turns stored under any other are stale. */
    open val models: Map<String, Any> get() =
        mapOf(
            "segmentation" to name(segmentation),
            "embedding" to name(embedding),
            "threshold" to THRESHOLD,
        )

    /** That Python has sherpa-onnx, ffmpeg is on PATH and the models load: whatever fails after this is the file's. */
    open fun check() {
        val (exit, _, why) = run(listOf("--check"), checkSeconds) ?: throw SpeakerDiarizerFailed("The diarize check did not finish")
        if (exit != 0) throw SpeakerDiarizerFailed("The diarize check failed: $why")
    }

    open fun diarize(
        audioPath: Path,
        timeoutSeconds: Long = this.timeoutSeconds,
    ): Diarization = output(listOf(audioPath.toString()), audioPath, timeoutSeconds)

    /** Voice prints for [turns] already stored, without diarizing again. */
    open fun voices(
        audioPath: Path,
        turns: List<SpeakerTurn>,
        timeoutSeconds: Long = this.timeoutSeconds,
    ): Map<Int, Voice> {
        val file = Files.createTempFile("turns-", ".json")
        try {
            Files.writeString(file, mapper.writeValueAsString(turns.map { listOf(it.start, it.end, it.speaker) }))
            return output(listOf("--turns", file.toString(), audioPath.toString()), audioPath, timeoutSeconds).voices
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun output(
        args: List<String>,
        audioPath: Path,
        timeoutSeconds: Long,
    ): Diarization {
        val (exit, stdout, why) =
            run(args, timeoutSeconds)
                ?: throw EpisodeNotDiarized("Diarization did not finish on $audioPath within ${timeoutSeconds / 60} minutes")
        if (exit != 0) throw EpisodeNotDiarized("Diarization exited $exit on $audioPath: $why")
        return try {
            parse(stdout)
        } catch (error: SpeakerDiarizerFailed) {
            throw EpisodeNotDiarized("${error.message} on $audioPath", error)
        }
    }

    /**
     * Exit code, stdout and the last line of stderr; null if it ran out of time. The script is written afresh for each
     * run, since a run of days outlasts the temp folder's cleanup; a temp folder that can't be written is a setup failure.
     */
    private fun run(
        args: List<String>,
        seconds: Long,
    ): Triple<Int, String, String>? =
        try {
            attempt(args, seconds)
        } catch (error: SpeakerDiarizerFailed) {
            throw error
        } catch (error: IOException) {
            throw SpeakerDiarizerFailed("Cannot run diarization: ${error.message}", error)
        }

    private fun attempt(
        args: List<String>,
        seconds: Long,
    ): Triple<Int, String, String>? {
        val script = Files.createTempFile("diarize-", ".py")
        val outputFile = Files.createTempFile("diarize-", ".json")
        val errorFile = Files.createTempFile("diarize-", ".err")
        try {
            SpeakerDiarizer::class.java.getResourceAsStream("/diarize.py").use { input ->
                Files.write(script, requireNotNull(input) { "diarize.py is missing from the pipeline's resources" }.readBytes())
            }
            val command =
                listOf(python, script.toString(), "--segmentation", segmentation, "--embedding", embedding) +
                    listOf("--threshold", THRESHOLD.toString(), "--threads", threads.toString()) + args
            val process =
                try {
                    ProcessBuilder(command).redirectOutput(outputFile.toFile()).redirectError(Redirect.to(errorFile.toFile())).start()
                } catch (error: IOException) {
                    throw SpeakerDiarizerFailed("Cannot run $python: ${error.message}", error)
                }
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                // Or the ffmpeg it started decodes on without it.
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                return null
            }
            return Triple(
                process.exitValue(),
                Files.readString(outputFile),
                Files
                    .readString(errorFile)
                    .trim()
                    .lines()
                    .lastOrNull()
                    .orEmpty(),
            )
        } finally {
            Files.deleteIfExists(script)
            Files.deleteIfExists(outputFile)
            Files.deleteIfExists(errorFile)
        }
    }

    companion object {
        /** sherpa-onnx's default cosine distance at which two voices are one speaker. */
        const val THRESHOLD = 0.5

        private const val TIMEOUT_MINUTES = 60L
        private const val CHECK_MINUTES = 5L

        private val mapper = ObjectMapper()

        /** A model's file and the folder it sits in: the segmentation model is always `model.onnx`. */
        private fun name(path: String): String = Path.of(path).let { p -> listOfNotNull(p.parent?.fileName, p.fileName).joinToString("/") }

        fun parse(json: String): Diarization {
            val printed =
                try {
                    mapper.readValue(json, Map::class.java)
                } catch (error: IOException) {
                    throw SpeakerDiarizerFailed("Diarization printed something other than turns and voices: ${error.message}", error)
                }
            val turns =
                (printed["turns"] as? List<*> ?: throw SpeakerDiarizerFailed("Diarization printed no list of turns")).map { entry ->
                    turnOf(entry) ?: throw SpeakerDiarizerFailed("Diarization printed a turn that is not [start, end, speaker]: $entry")
                }
            val voices =
                (printed["voices"] as? Map<*, *> ?: throw SpeakerDiarizerFailed("Diarization printed no voices"))
                    .entries
                    .associate { (label, printedVoice) ->
                        val speaker = label.toString().toIntOrNull()
                        val voice = voiceOf(printedVoice)
                        if (speaker == null || voice == null) {
                            throw SpeakerDiarizerFailed("Diarization printed a voice it cannot read: $label")
                        }
                        speaker to voice
                    }
            return Diarization(turns, voices)
        }

        /** `{"seconds": s, "print": [...]}`, as diarize.py prints a voice and voice-prints.json stores it; null for anything else. */
        fun voiceOf(entry: Any?): Voice? {
            val voice = entry as? Map<*, *> ?: return null
            val seconds = (voice["seconds"] as? Number)?.toDouble() ?: return null
            val print = voice["print"] as? List<*> ?: return null
            if (print.isEmpty()) return null
            val values = print.map { (it as? Number)?.toFloat() ?: return null }
            return Voice(seconds, values.toFloatArray())
        }

        /** `[start, end, speaker]`, as diarize.py prints a turn and speaker-turns.json stores it; null for anything else. */
        fun turnOf(entry: Any?): SpeakerTurn? {
            val turn = entry as? List<*> ?: return null
            if (turn.size != 3) return null
            val start = (turn[0] as? Number)?.toDouble() ?: return null
            val end = (turn[1] as? Number)?.toDouble() ?: return null
            val speaker = (turn[2] as? Number)?.toInt() ?: return null
            return SpeakerTurn(start, end, speaker)
        }
    }
}
