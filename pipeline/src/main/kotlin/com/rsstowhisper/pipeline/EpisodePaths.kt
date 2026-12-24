package com.rsstowhisper.pipeline

import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Where an episode's files live when audio may sit in a tree of its own. */
internal class EpisodePaths(
    private val config: AppConfig,
) {
    val dataRoot = Path.of(config.dataDirectory).normalize()
    val audioRoot = Path.of(config.audioRoot).normalize()
    val separateAudio = audioRoot != dataRoot

    /** The same `<podcast>/<episode>` path, under the audio directory. */
    fun audioDirFor(dataPath: Path): Path = if (separateAudio) audioRoot.resolve(dataRoot.relativize(dataPath.normalize())) else dataPath

    /** Both trees' copies of a path, or the one when audio shares the data directory. */
    fun episodeDirsFor(dataPath: Path): List<Path> = if (separateAudio) listOf(dataPath, audioDirFor(dataPath)) else listOf(dataPath)

    fun audioFileFor(episodeDirPath: Path): Path = audioDirFor(episodeDirPath).resolve(PodcastPipeline.AUDIO_FILENAME)

    /**
     * The mp3 is now the retained artifact -- the whisper server decodes and resamples it itself, so an old audio.wav
     * is dead weight. Called once a new pair has landed, so a decode that is not kept takes nothing with it.
     */
    fun dropLegacyFiles(episodeDirPath: Path) {
        try {
            episodeDirsFor(episodeDirPath).forEach { Files.deleteIfExists(it.resolve("audio.wav")) }
            Files.deleteIfExists(episodeDirPath.resolve("transcript.txt"))
        } catch (error: IOException) {
            logger.warn("Could not remove the legacy audio.wav or transcript.txt of $episodeDirPath (${error.message})")
        }
    }

    /** Matches the directory back to its feed so the decode keeps the podcast's language. */
    fun podcastFor(episodeDirPath: Path): PodcastConfig {
        val podcastDir = episodeDirPath.parent.fileName.toString()
        PodcastPipeline.podcastForDir(config.podcasts, podcastDir)?.let { return it }

        // Renamed or dropped from pods.yaml: the top-level language may be wrong for it, so say so.
        logger.warn("No podcast in pods.yaml matches $podcastDir; using the default language and prompt for it")
        return PodcastConfig(name = podcastDir, url = "")
    }

    companion object {
        private val logger = LoggerFactory.getLogger(EpisodePaths::class.java)
    }
}
