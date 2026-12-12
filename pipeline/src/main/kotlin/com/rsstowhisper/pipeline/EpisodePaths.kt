package com.rsstowhisper.pipeline

import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import org.slf4j.LoggerFactory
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

    /** Matches the directory back to its feed so the decode keeps the podcast's language. */
    fun podcastFor(episodeDirPath: Path): PodcastConfig {
        val podcastDir = episodeDirPath.parent.fileName.toString()
        PodcastPipeline.podcastForDir(config.podcasts, podcastDir)?.let { return it }

        // Renamed or dropped from pods.yaml, but its episodes are still on
        // disk. The language then falls through to the top-level one, which is
        // the wrong language for a feed that opted out of it, so say so rather
        // than quietly decoding the episode as English.
        logger.warn("No podcast in pods.yaml matches $podcastDir; re-transcribing it in the default language")
        return PodcastConfig(name = podcastDir, url = "")
    }

    companion object {
        private val logger = LoggerFactory.getLogger(EpisodePaths::class.java)
    }
}
