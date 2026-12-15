package com.rsstowhisper

/** What the command line asked for: the one command to run, and the settings it overrides. */
internal data class Invocation(
    val command: Command,
    val overrides: ConfigOverrides = ConfigOverrides(),
)

/** Null means "not given", so each field can fall through to .env and then pods.yaml. */
internal data class ConfigOverrides(
    val configPath: String? = null,
    val dataDirectory: String? = null,
    val audioDirectory: String? = null,
    val whisperServerUrl: String? = null,
    val whisperModel: String? = null,
    val verbose: Boolean? = null,
    val recoverOrphans: Boolean? = null,
    val orphanRecoveryLimit: Int? = null,
    val qualityRetry: Boolean? = null,
    val dryRun: Boolean = false,
)

/** Episodes already on disk: named by path or id, listed in a file, or every flagged one. */
internal data class Targets(
    val paths: List<String> = emptyList(),
    val ids: List<String> = emptyList(),
    val list: String? = null,
    val flagged: Boolean = false,
    val limit: Int = 0,
)

internal sealed interface Command {
    /** The command list, or with a [command] name that command's own options. */
    data class Help(
        val command: String? = null,
    ) : Command
}

/** A survey that needs no pods.yaml and no data directory. */
internal sealed interface DumpCommand : Command {
    data class FeedMarkup(
        val url: String,
        val limit: Int,
    ) : DumpCommand

    data class AudioChapters(
        val directory: String,
        val limit: Int,
    ) : DumpCommand

    data class AudioChaptersJson(
        val directory: String,
    ) : DumpCommand
}

/** A command that loads the configuration and works on the data directory. */
internal sealed interface PipelineCommand : Command {
    data object Run : PipelineCommand

    data object VerifyPairs : PipelineCommand

    data object ListDefects : PipelineCommand

    data class FindRecurringAudio(
        val podcast: String,
        val outputDirectory: String,
    ) : PipelineCommand

    data class AddRecurringAudio(
        val labels: String,
    ) : PipelineCommand

    data class AddVoices(
        val labels: String,
    ) : PipelineCommand
}

/** A command that redoes episodes already on disk, so it skips the feeds. */
internal sealed interface TargetedCommand : PipelineCommand {
    val targets: Targets

    data class Retranscribe(
        override val targets: Targets,
        val force: Boolean = false,
    ) : TargetedCommand

    data class Retime(
        override val targets: Targets,
        val diarize: Boolean = false,
    ) : TargetedCommand

    data class Diarize(
        override val targets: Targets,
    ) : TargetedCommand

    data class NameSpeakers(
        override val targets: Targets,
    ) : TargetedCommand
}
