package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.external.WhisperRun
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.TRANSCRIPT_FILENAME
import org.slf4j.LoggerFactory
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.UUID

/** Writes an episode's `transcript.json` and `words.jsonl.gz` together, the one way either file is written. */
internal class PairWriter(
    private val jsonMapper: ObjectMapper,
) {
    /**
     * The only writer of `transcript.json` and `words.jsonl.gz`, staged and checked before either lands. A replace
     * names the run it read in [replacing] and is refused if that changed. False when the pair on disk is not this one.
     */
    fun writeTranscriptArtifacts(
        episodeDirPath: Path,
        label: String,
        transcription: WhisperTranscription,
        episodeDict: Map<String, Any?>,
        replace: Boolean = false,
        replacing: String? = null,
    ): Boolean {
        val jsonPath = episodeDirPath.resolve(TRANSCRIPT_FILENAME)
        // Only the download creates it when audio lives in its own tree.
        Files.createDirectories(episodeDirPath)

        // Re-checked here rather than only at the callers: transcription takes minutes,
        // and a second instance over the same data directory may have finished this
        // episode while this one was decoding it.
        if (!replace && Files.exists(jsonPath)) {
            logger.warn("$label was transcribed by something else while this run was working on it")
            return false
        }

        val record = transcription.run?.let { episodeDict + (WhisperRun.FIELD to it.toMap()) } ?: episodeDict
        val stagedJson = episodeDirPath.resolve("$TRANSCRIPT_FILENAME${stagingSuffix()}")
        val stagedWords = episodeDirPath.resolve("${WhisperTranscription.WORDS_FILENAME}${stagingSuffix()}")
        try {
            val haveWords = stagePair(record, transcription, stagedJson, stagedWords, label) ?: return false
            val swapped =
                withPairLock(episodeDirPath, label) {
                    swapUnlessChanged(episodeDirPath, stagedJson, stagedWords.takeIf { haveWords }, replace, replacing, label)
                }
            if (swapped != true) return false
        } catch (e: Exception) {
            logger.error("Could not write the transcript of $label", e)
            return false
        } finally {
            runCatching { Files.deleteIfExists(stagedJson) }
            runCatching { Files.deleteIfExists(stagedWords) }
        }
        return verifyPair(episodeDirPath, label)
    }

    /** Writes the pair beside the live one and reads it back. Whether it has words, or null when it must not land. */
    private fun stagePair(
        record: Map<String, Any?>,
        transcription: WhisperTranscription,
        stagedJson: Path,
        stagedWords: Path,
        label: String,
    ): Boolean? {
        Files.writeString(stagedJson, jsonMapper.writeValueAsString(record))
        val haveWords = writeWords(transcription, stagedWords, label)
        // A replace would otherwise take the old sidecar's word times down with it.
        if (!haveWords && transcription.words.isNotEmpty()) {
            logger.error("Not writing $label: its word timestamps could not be written")
            return null
        }
        when (val staged = TranscriptPair.check(jsonMapper.valueToTree(record), stagedWords)) {
            is TranscriptPair.Diverged -> {
                logger.error("Not writing $label: the pair it would write disagrees: ${staged.reason}")
                return null
            }
            is TranscriptPair.Unreadable -> {
                logger.error("Not writing $label: the pair it would write could not be read back: ${staged.reason}")
                return null
            }
            else -> Unit
        }
        return haveWords
    }

    /** Under the pair lock: false when another writer got there first. */
    private fun swapUnlessChanged(
        episodeDirPath: Path,
        stagedJson: Path,
        stagedWords: Path?,
        replace: Boolean,
        replacing: String?,
        label: String,
    ): Boolean {
        val jsonPath = episodeDirPath.resolve(TRANSCRIPT_FILENAME)
        return when {
            !replace && Files.exists(jsonPath) -> {
                logger.warn("$label was transcribed by something else while this run was working on it")
                false
            }
            replace && runIdOnDisk(jsonPath) != replacing -> {
                logger.warn("$label was rewritten by something else while this run was working on it; leaving it")
                false
            }
            else -> {
                swapPair(episodeDirPath, stagedJson, stagedWords, replace)
                true
            }
        }
    }

    /**
     * Words first, then the transcript: interrupted between them, the old transcript sits beside another run's
     * words, which every check calls diverged. A failure puts the old words back.
     */
    private fun swapPair(
        episodeDirPath: Path,
        stagedJson: Path,
        stagedWords: Path?,
        replace: Boolean,
    ) {
        val jsonPath = episodeDirPath.resolve(TRANSCRIPT_FILENAME)
        val wordsPath = episodeDirPath.resolve(WhisperTranscription.WORDS_FILENAME)
        val backup =
            episodeDirPath.resolve("${WhisperTranscription.WORDS_FILENAME}.${ProcessHandle.current().pid()}.old").takeIf {
                Files.exists(wordsPath)
            }
        backup?.let { Files.copy(wordsPath, it, StandardCopyOption.REPLACE_EXISTING) }
        var landed = false
        try {
            stagedWords?.let { replaceWith(it, wordsPath) }
            // transcript.json is what marks an episode done, so a new one goes last.
            if (replace) replaceWith(stagedJson, jsonPath) else Files.move(stagedJson, jsonPath)
            landed = true
            if (stagedWords == null) Files.deleteIfExists(wordsPath)
        } finally {
            if (!landed) {
                if (backup != null) {
                    runCatching { replaceWith(backup, wordsPath) }
                } else if (stagedWords != null) {
                    runCatching { Files.deleteIfExists(wordsPath) }
                }
            }
            backup?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    /** One writer swaps an episode's pair at a time. Null when another writer kept the lock throughout. */
    private fun <T> withPairLock(
        episodeDirPath: Path,
        label: String,
        block: () -> T,
    ): T? {
        val lock = episodeDirPath.resolve(PAIR_LOCK_FILENAME)
        val token = "${Instant.now().toEpochMilli()} ${ProcessHandle.current().pid()} ${UUID.randomUUID()}"
        repeat(LOCK_TRIES) {
            try {
                Files.writeString(lock, token, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            } catch (_: FileAlreadyExistsException) {
                if (!clearIfStale(lock)) Thread.sleep(LOCK_WAIT_MILLIS)
                return@repeat
            }
            try {
                return block()
            } finally {
                runCatching { if (Files.readString(lock) == token) Files.delete(lock) }
            }
        }
        logger.warn("$label is being written by another run; leaving it to that one")
        return null
    }

    /**
     * A swap takes milliseconds, so a lock older than [STALE_LOCK_SECONDS] by its writer's own clock was left by a
     * run that died. Moved aside rather than deleted, so of two waiters only one takes it, and only the lock it judged.
     */
    private fun clearIfStale(lock: Path): Boolean {
        val held = runCatching { Files.readString(lock) }.getOrNull() ?: return false
        val since =
            held.substringBefore(' ').toLongOrNull()
                // Empty: its writer died between creating it and writing to it.
                ?: runCatching { Files.getLastModifiedTime(lock).toMillis() }.getOrNull()
                ?: return false
        if (Instant.now().toEpochMilli() - since < STALE_LOCK_SECONDS * 1000) return false
        val aside = lock.resolveSibling("$PAIR_LOCK_FILENAME.${ProcessHandle.current().pid()}.stale")
        try {
            Files.move(lock, aside, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            return false
        }
        if (runCatching { Files.readString(aside) }.getOrNull() != held) {
            runCatching { Files.move(aside, lock, StandardCopyOption.ATOMIC_MOVE) }
        }
        runCatching { Files.deleteIfExists(aside) }
        return true
    }

    private fun runIdOnDisk(jsonPath: Path): String? =
        if (Files.exists(
                jsonPath,
            )
        ) {
            jsonMapper.readTree(Files.readString(jsonPath)).path(WhisperRun.FIELD).path("run_id").textValue()
        } else {
            null
        }

    private fun verifyPair(
        episodeDirPath: Path,
        label: String,
    ): Boolean {
        when (val verdict = TranscriptPair.check(episodeDirPath)) {
            is TranscriptPair.Diverged ->
                logger.error(
                    "$label: transcript.json and words.jsonl.gz disagree after writing them: ${verdict.reason}",
                )
            is TranscriptPair.Unreadable -> logger.error("$label: the pair just written could not be read back: ${verdict.reason}")
            else -> return true
        }
        return false
    }

    /**
     * Two instances over one data directory select the same episodes --
     * `--retranscribe-flagged` scans the whole tree, whatever podcasts the
     * config names -- so a shared staging name would let one move the other's
     * half-written file over a transcript.
     *
     * It stops that, and nothing more: the swap is two moves, not one, so two
     * instances re-transcribing the same episode can still interleave into a
     * transcript and a sidecar from different decodes. Nothing here locks, so
     * do not point two runs at the same episode.
     */
    private fun stagingSuffix(): String = ".${ProcessHandle.current().pid()}$STAGING_SUFFIX"

    /** A move rather than a write, so an interrupted replace cannot truncate the target. */
    private fun replaceWith(
        staged: Path,
        target: Path,
    ) {
        try {
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            // Some network volumes refuse an atomic move across the same
            // directory. A plain replace is still better than a partial write.
            Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** False when no sidecar was written, which is what tells a replace to clear the stale one. */
    private fun writeWords(
        transcription: WhisperTranscription,
        path: Path,
        label: String,
    ): Boolean {
        if (transcription.words.isEmpty()) {
            if (transcription.cues.isNotEmpty()) logger.warn("No word timestamps for $label; is token_timestamps still set?")
            return false
        }
        return try {
            transcription.writeWords(path)
            true
        } catch (e: Exception) {
            // Not fatal. The transcript is the artifact the pipeline exists to
            // produce; the sidecar is an enrichment and can be rebuilt.
            logger.error("Could not write word timestamps for $label", e)
            // A half-written file would otherwise be moved into place as if it were whole.
            runCatching { Files.deleteIfExists(path) }
            false
        }
    }

    companion object {
        internal const val STAGING_SUFFIX = ".new"

        /** Held while a pair is swapped; hidden and extension-less, so nothing walking the tree reads it. */
        internal const val PAIR_LOCK_FILENAME = ".pair-lock"

        private const val STALE_LOCK_SECONDS = 60

        private const val LOCK_TRIES = 50

        private const val LOCK_WAIT_MILLIS = 100L

        private val logger = LoggerFactory.getLogger(PairWriter::class.java)
    }
}
