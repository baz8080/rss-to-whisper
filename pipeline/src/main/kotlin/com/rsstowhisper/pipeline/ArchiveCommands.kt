package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.escapeFilename
import com.rsstowhisper.external.Cue
import com.rsstowhisper.external.Fingerprinter
import com.rsstowhisper.external.WhisperTranscription
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.TRANSCRIPT_FILENAME
import com.rsstowhisper.pipeline.PodcastPipeline.Companion.podcastForDir
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/** The commands that read or add to what earlier runs stored, without decoding anything. */
internal class ArchiveCommands(
    private val config: AppConfig,
    private val paths: EpisodePaths,
    private val diarization: SpeakerDiarization,
    private val jsonMapper: ObjectMapper,
) {
    fun verifyPairs(output: Appendable): Boolean {
        val dataDir = Path.of(config.dataDirectory)
        if (!Files.isDirectory(dataDir)) {
            logger.error("The data_dir $dataDir is missing. Cannot check it")
            return false
        }
        val dirs = transcribedEpisodes(dataDir) ?: return false
        logger.info("Checking ${dirs.size} episodes")
        // Over a network volume the reads dominate, so they overlap.
        val verdicts = inParallel(dirs) { TranscriptPair.check(it) }

        var diverged = 0
        var unreadable = 0
        var unpaired = 0
        for ((dir, verdict) in dirs.zip(verdicts)) {
            when (verdict) {
                is TranscriptPair.Diverged -> {
                    diverged++
                    output.append("${dir.parent.fileName}/${dir.fileName}\t${verdict.reason}\n")
                }
                // Listed too, so a re-run over the list checks them again once they can be read.
                is TranscriptPair.Unreadable -> {
                    unreadable++
                    output.append("${dir.parent.fileName}/${dir.fileName}\tcould not be checked: ${verdict.reason}\n")
                }
                TranscriptPair.Unpaired -> unpaired++
                TranscriptPair.Consistent -> Unit
            }
        }
        val summary =
            "${dirs.size} episodes: $diverged with a transcript and words from different decodes, " +
                "$unreadable that could not be read, $unpaired with no words"
        if (diverged + unreadable > 0) logger.error(summary) else logger.info(summary)
        return diverged + unreadable == 0
    }

    fun listDefects(output: Appendable): Boolean {
        val dataDir = Path.of(config.dataDirectory)
        if (!Files.isDirectory(dataDir)) {
            logger.error("The data_dir $dataDir is missing. Cannot list its defects")
            return false
        }
        val dirs = transcribedEpisodes(dataDir) ?: return false
        logger.info("Listing defects in ${dirs.size} episodes")
        val lines = inParallel(dirs) { defectLine(it) }
        var found = 0
        var unreadable = 0
        var diarized = 0
        var traded = 0
        var cleared = 0
        for (line in lines) {
            line.fold(
                onSuccess = { defect ->
                    if (defect.text != null) {
                        output.append(defect.text).append('\n')
                        found++
                    }
                    if (defect.diarized) diarized++
                    if (defect.traded > 0) traded++
                    if (defect.traded > 0 && defect.text == null) cleared++
                },
                onFailure = {
                    logger.warn(it.message)
                    unreadable++
                },
            )
        }
        logger.info(
            "$found of ${dirs.size} episodes have defects" + if (unreadable > 0) "; $unreadable could not be read" else "",
        )
        logger.info("$diarized episodes have speaker turns; $traded hold repeats traded between voices, which cleared $cleared")
        return unreadable == 0
    }

    private fun transcribedEpisodes(dataDir: Path): List<Path>? =
        try {
            RetranscribeTargets.episodeDirs(dataDir, strict = true).filter { Files.exists(it.resolve(TRANSCRIPT_FILENAME)) }
        } catch (error: Exception) {
            logger.error("Cannot list every episode under $dataDir, so cannot check them all", error)
            null
        }

    private fun <T> inParallel(
        dirs: List<Path>,
        work: (Path) -> T,
    ): List<T> {
        val pool = Executors.newFixedThreadPool(VERIFY_THREADS)
        return try {
            dirs.map { dir -> pool.submit(Callable { work(dir) }) }.map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    /** An episode's list-defects line, null if it has none, and how many cues speaker turns cleared. */
    private class DefectLine(
        val text: String?,
        val diarized: Boolean,
        val traded: Int,
    )

    private fun defectLine(dir: Path): Result<DefectLine> {
        val label = "${dir.parent.fileName}/${dir.fileName}"
        return try {
            @Suppress("UNCHECKED_CAST")
            val existing = jsonMapper.readValue(Files.readString(dir.resolve(TRANSCRIPT_FILENAME)), Map::class.java) as Map<String, Any?>
            val parsed = TranscriptPair.parseCues(existing["episode_transcript"]?.toString().orEmpty())
            if (parsed.any { it.start == null || it.end == null }) {
                return Result.failure(IllegalStateException("$label: a cue timestamp does not parse"))
            }
            val cues = parsed.map { Cue(it.start!!, it.end!!, it.text.trimEnd('\n')) }
            val podcast = podcastForDir(config.podcasts, dir.parent.fileName.toString())
            val prompt = TranscriptDefects.Prompt(podcast?.initialPrompt ?: config.defaultPrompt)
            val speakers = diarization.speakersFor(dir, existing)
            val unheard = TranscriptDefects.defectsByKind(cues, prompt)
            // Turns clear only loops and echoes, so the words are read only for an episode with one.
            val repeats = unheard.getValue("loop").isNotEmpty() || unheard.getValue("echo").isNotEmpty()
            val byKind =
                if (speakers != null && repeats) {
                    TranscriptDefects.defectsByKind(
                        cues,
                        prompt,
                        diarization.voicesFor(dir, speakers),
                    )
                } else {
                    unheard
                }
            val defects = TranscriptDefects.defectCues(cues, byKind)
            val tradedCues = TranscriptDefects.defectCues(cues, unheard) - defects
            val traded = tradedCues.size
            if (traded > 0) {
                val tradedAt = tradedCues.sorted().joinToString(", ") { "%.2f".format(Locale.ROOT, cues[it].start) }
                logger.debug("$label: traded between voices at $tradedAt s")
            }
            if (defects.isEmpty()) return Result.success(DefectLine(null, speakers != null, traded))
            val kinds = byKind.entries.joinToString("\t") { "${it.key}=${it.value.size}" }
            val text = "$label\tdefects=${defects.size}\t$kinds"
            Result.success(DefectLine(if (speakers == null) text else "$text\ttraded=$traded", speakers != null, traded))
        } catch (error: Exception) {
            Result.failure(IllegalStateException("$label could not be read: ${error.message}", error))
        }
    }

    fun findRecurringAudio(
        podcastName: String,
        outputDir: Path,
    ): Boolean {
        val binary = config.fingerprintBinary
        if (binary == null) {
            logger.error("find-recurring-audio needs fingerprint_binary in pods.yaml")
            return false
        }
        val podcast = podcastForDir(config.podcasts, podcastName)
        if (podcast == null) {
            logger.error("No podcast in pods.yaml is called $podcastName")
            return false
        }
        val showDir = paths.dataRoot.resolve(escapeFilename(podcast.name))
        if (!Files.isDirectory(showDir)) {
            logger.error("$showDir is missing")
            return false
        }
        val listed =
            try {
                Files.list(showDir).use { it.toList() }
            } catch (error: IOException) {
                logger.error("Cannot list $showDir (${error.message})")
                return false
            }
        val episodes =
            listed
                .filter { Files.exists(it.resolve(TRANSCRIPT_FILENAME)) && Files.exists(paths.audioFileFor(it)) }
                .sortedBy { it.fileName.toString() }
                .map { RecurringAudioSurvey.Episode(it.fileName.toString(), it, paths.audioFileFor(it)) }
        logger.info("Fingerprinting ${episodes.size} episodes of ${podcast.name}")
        val fingerprinter = fingerprinter(binary)
        return RecurringAudioSurvey(fingerprinter, VERIFY_THREADS) {
            TranscriptPair.readWords(it.resolve(WhisperTranscription.WORDS_FILENAME))
        }.write(episodes, outputDir.resolve(escapeFilename(podcast.name)))
    }

    private fun fingerprinter(binary: String) = Fingerprinter(binary, config.fingerprintCache?.let { Path.of(it) })

    fun addVoices(labels: Path): Boolean {
        val dir = config.voices?.let { Path.of(it) }
        if (dir == null) {
            logger.error("add-voices needs voices in pods.yaml")
            return false
        }
        val lines = readLabels(labels) ?: return false
        val (rows, problems) = SpeakerVoices.parseLabels(lines)
        problems.forEach { logger.error("$labels: $it; not added") }
        var allAdded = problems.isEmpty()
        for ((show, showRows) in rows.groupBy { it.episode.substringBefore('/') }) {
            val podcast = podcastForDir(config.podcasts, show)
            if (podcast == null) {
                logger.error("No podcast in pods.yaml has the directory $show")
                allAdded = false
                continue
            }
            val added = mutableListOf<NamedVoice>()
            for ((episode, episodeRows) in showRows.groupBy { it.episode }) {
                if (!collectVoices(show, episode, episodeRows, added)) allAdded = false
            }
            if (added.isEmpty()) continue
            try {
                SpeakerVoices.add(dir, show, podcast.name, added)
            } catch (error: Exception) {
                logger.error("Cannot store $show's voices in $dir: ${error.message}")
                allAdded = false
                continue
            }
            logger.info("Stored ${added.size} voices for $show: ${added.map { it.name }.toSet().sorted().joinToString(", ")}")
        }
        return allAdded
    }

    private fun readLabels(labels: Path): List<String>? =
        try {
            Files.readAllLines(labels)
        } catch (error: IOException) {
            logger.error("Cannot read $labels (${error.message})")
            null
        }

    /** Adds the episode's labelled voices to [added]; false, having said why, for any it cannot. */
    private fun collectVoices(
        show: String,
        episode: String,
        episodeRows: List<VoiceLabel>,
        added: MutableList<NamedVoice>,
    ): Boolean {
        val prints =
            try {
                printsOf(Path.of(config.dataDirectory).resolve(episode))
            } catch (error: Exception) {
                logger.error("Cannot read the voice prints of $episode (${error.message}); not added")
                return false
            }
        if (prints == null) {
            logger.error("$episode has no voice prints for its audio; run diarize on it first. Not added")
            return false
        }
        var allAdded = true
        for (row in episodeRows) {
            val voice = prints.voices[row.speaker]
            if (voice == null) {
                logger.error("$episode has no speaker ${row.speaker}; not added")
                allAdded = false
                continue
            }
            added += NamedVoice(row.name, show, episode, row.speaker, voice)
        }
        return allAdded
    }

    private fun printsOf(episodeDir: Path): VoicePrints.Stored? {
        if (!Files.isDirectory(episodeDir)) return null
        val sha256 = diarization.recordedRun(episodeDir)?.get("audio_sha256") as? String
        val bytes = if (sha256 == null) paths.audioFileFor(episodeDir).takeIf { Files.exists(it) }?.let { Files.size(it) } else null
        return VoicePrints.read(episodeDir, sha256, bytes)
    }

    fun addRecurringAudio(labels: Path): Boolean {
        val dir = config.recurringAudio?.let { Path.of(it) }
        val binary = config.fingerprintBinary
        if (dir == null || binary == null) {
            logger.error("add-recurring-audio needs recurring_audio and fingerprint_binary in pods.yaml")
            return false
        }
        val stored =
            try {
                RecurringReferences.load(dir)
            } catch (error: Exception) {
                logger.error("Cannot read the recurring_audio folder $dir: ${error.message}")
                return false
            }
        val fingerprinter = fingerprinter(binary)
        val lines = readLabels(labels) ?: return false
        val (rows, problems) = RecurringReferences.parseLabels(lines)
        problems.forEach { logger.error("$labels: $it; not added") }
        var allAdded = problems.isEmpty()
        for ((show, showRows) in rows.groupBy { it.show }) {
            val podcast = podcastForDir(config.podcasts, show)
            if (podcast == null) {
                logger.error("No podcast in pods.yaml has the directory $show")
                allAdded = false
                continue
            }
            val existing = stored.of(podcast).map { it.id }.toSet()
            val labelled = mutableSetOf<String>()
            val added = mutableListOf<Reference>()
            for (row in showRows) {
                if (!collectReference(podcast, row, labels, fingerprinter, existing, labelled, added)) allAdded = false
            }
            if (added.isNotEmpty() && !storeReferences(dir, podcast, added)) allAdded = false
        }
        return allAdded
    }

    /** Adds the row's sound to [added] unless it is already stored; false, having said why, when it cannot. */
    private fun collectReference(
        podcast: PodcastConfig,
        row: LabelRow,
        labels: Path,
        fingerprinter: Fingerprinter,
        existing: Set<String>,
        labelled: MutableSet<String>,
        added: MutableList<Reference>,
    ): Boolean {
        val show = row.show
        val kind = LABEL_KINDS[row.label] ?: return true
        val id = "${kind.label}-${row.candidate}"
        if (id in existing) {
            logger.info("$show already has $id; skipped")
            return true
        }
        if (!labelled.add(id)) {
            logger.error("$show $id is labelled twice in $labels; only the first is tried")
            return false
        }
        val (episode, from, to) = Triple(row.episode, row.from, row.to)
        val showDir = paths.dataRoot.resolve(escapeFilename(podcast.name))
        val values =
            try {
                fingerprinter.fingerprint(paths.audioFileFor(showDir.resolve(episode))).values
            } catch (error: IOException) {
                logger.error("$show $id: cannot fingerprint $episode (${error.message}); not added")
                return false
            }
        val cut = RecurringReferences.cut(values, from, to)
        val found = cut?.let { RecurringAudio.matches(it, values).filter { w -> w.start < to && from < w.end } }.orEmpty()
        if (cut == null || found.sumOf { it.end - it.start } < 0.75 * (to - from)) {
            logger.error("$show $id, cut from $episode $from-$to s, does not find itself there again; not added")
            return false
        }
        added += Reference(id, kind, episode, from, to, cut, row.note)
        return true
    }

    private fun storeReferences(
        dir: Path,
        podcast: PodcastConfig,
        added: List<Reference>,
    ): Boolean {
        try {
            RecurringReferences.add(dir, escapeFilename(podcast.name), podcast.name, added)
            logger.info("${podcast.name}: ${added.size} references added")
        } catch (error: Exception) {
            logger.error("Cannot add ${podcast.name}'s references: ${error.message}")
            return false
        }
        return true
    }

    companion object {
        private val logger = LoggerFactory.getLogger(ArchiveCommands::class.java)

        private const val VERIFY_THREADS = 8

        /** The listening page's letters. X (not one sound) and ? (unsure) are not stored. */
        private val LABEL_KINDS =
            mapOf(
                "I" to Reference.Kind.INTRO,
                "O" to Reference.Kind.OUTRO,
                "M" to Reference.Kind.MUSIC,
                "A" to Reference.Kind.AD,
                "S" to Reference.Kind.SPEECH,
            )
    }
}
