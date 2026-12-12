package com.rsstowhisper.pipeline

import com.rsstowhisper.AppConfig
import java.nio.file.Path

/** Where an episode's files live when audio may sit in a tree of its own. */
internal class EpisodePaths(
    config: AppConfig,
) {
    val dataRoot = Path.of(config.dataDirectory).normalize()
    val audioRoot = Path.of(config.audioRoot).normalize()
    val separateAudio = audioRoot != dataRoot

    /** The same `<podcast>/<episode>` path, under the audio directory. */
    fun audioDirFor(dataPath: Path): Path = if (separateAudio) audioRoot.resolve(dataRoot.relativize(dataPath.normalize())) else dataPath

    /** Both trees' copies of a path, or the one when audio shares the data directory. */
    fun episodeDirsFor(dataPath: Path): List<Path> = if (separateAudio) listOf(dataPath, audioDirFor(dataPath)) else listOf(dataPath)

    fun audioFileFor(episodeDirPath: Path): Path = audioDirFor(episodeDirPath).resolve(PodcastPipeline.AUDIO_FILENAME)
}
