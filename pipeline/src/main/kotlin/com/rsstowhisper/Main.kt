package com.rsstowhisper

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.ConsoleAppender
import com.rsstowhisper.audio.audioChapterJson
import com.rsstowhisper.audio.audioChapterReport
import com.rsstowhisper.audio.surveyAudioChapters
import com.rsstowhisper.feed.FeedService
import com.rsstowhisper.feed.feedMarkupReport
import com.rsstowhisper.pipeline.PodcastPipeline
import com.rsstowhisper.pipeline.RetranscribeRequest
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

fun main(argv: Array<String>) {
    val invocation = parseArgsOrExit(argv).toInvocation()
    when (val command = invocation.command) {
        Command.Help -> println(USAGE)
        is DumpCommand -> runDump(command)
        is PipelineCommand -> runPipelineCommand(command, invocation.overrides)
    }
}

private fun runPipelineCommand(
    command: PipelineCommand,
    overrides: ConfigOverrides,
) {
    val config = loadConfigOrExit(overrides)
    configureLogging(command, config)
    val logPath = installErrorLog(config.dataDirectory)
    val tally = installRunTally()
    val listed = readRetranscribeListOrExit((command as? TargetedCommand)?.targets?.list)

    val pipeline = PodcastPipeline(config)
    val succeeded =
        try {
            runCommand(pipeline, command, listed)
        } finally {
            reportRun(command, config, tally, logPath)
        }
    if (!succeeded) {
        exitProcess(1)
    }
}

private fun parseArgsOrExit(argv: Array<String>): Args =
    try {
        parseArgs(argv)
    } catch (e: IllegalStateException) {
        System.err.println(e.message)
        exitProcess(2)
    }

private fun runDump(command: DumpCommand) {
    when (command) {
        is DumpCommand.FeedMarkup -> {
            val feed = FeedService().fetchFeed(command.url)
            if (feed == null) {
                System.err.println("Could not fetch ${command.url}")
                exitProcess(1)
            }
            print(feedMarkupReport(feed, command.limit))
        }
        is DumpCommand.AudioChapters -> {
            val survey = surveyAudioChapters(directoryOrExit(command.directory))
            print(if (command.json) audioChapterJson(survey) else audioChapterReport(survey, command.limit))
        }
    }
}

private fun directoryOrExit(directory: String): Path {
    val path = Path.of(directory)
    if (!Files.isDirectory(path)) {
        System.err.println("Not a directory: $directory")
        exitProcess(1)
    }
    return path
}

private fun loadConfigOrExit(overrides: ConfigOverrides): AppConfig =
    try {
        AppConfig.load(overrides)
    } catch (e: Exception) {
        System.err.println("Cannot load configuration: ${e.message}")
        exitProcess(1)
    }

private fun configureLogging(
    command: PipelineCommand,
    config: AppConfig,
) {
    if (command.printsList) logToStderr()

    if (config.verbose) {
        val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
        loggerContext.getLogger("com.rsstowhisper").level = Level.DEBUG
    }
}

/** The paths and ids in a `--retranscribe-list` file. */
internal data class Listed(
    val paths: List<String> = emptyList(),
    val ids: List<String> = emptyList(),
)

private fun readRetranscribeListOrExit(list: String?): Listed {
    if (list == null) return Listed()
    val (paths, ids) =
        try {
            RetranscribeRequest.parseList(Files.readAllLines(Path.of(list)))
        } catch (e: Exception) {
            System.err.println("Cannot read --retranscribe-list $list: ${e.message}")
            exitProcess(1)
        }
    if (paths.isEmpty() && ids.isEmpty()) {
        // Otherwise an empty list would fall through to following the feeds.
        System.err.println("--retranscribe-list $list names no episodes")
        exitProcess(1)
    }
    return Listed(paths, ids)
}

private fun runCommand(
    pipeline: PodcastPipeline,
    command: PipelineCommand,
    listed: Listed,
): Boolean =
    when (command) {
        PipelineCommand.Run -> pipeline.run()
        PipelineCommand.VerifyPairs -> pipeline.verifyPairs()
        PipelineCommand.ListDefects -> pipeline.listDefects()
        is PipelineCommand.AddVoices -> pipeline.addVoices(Path.of(command.labels))
        is PipelineCommand.AddRecurringAudio -> pipeline.addRecurringAudio(Path.of(command.labels))
        is PipelineCommand.FindRecurringAudio ->
            pipeline.findRecurringAudio(command.podcast, Path.of(command.outputDirectory))
        is TargetedCommand -> pipeline.retranscribe(retranscribeRequest(command, listed))
    }

internal fun retranscribeRequest(
    command: TargetedCommand,
    listed: Listed,
): RetranscribeRequest {
    val targets = command.targets
    val request =
        RetranscribeRequest(
            paths = targets.paths + listed.paths,
            ids = targets.ids + listed.ids,
            flagged = targets.flagged,
            limit = targets.limit,
        )
    return when (command) {
        is TargetedCommand.Retranscribe -> request.copy(force = command.force)
        is TargetedCommand.Retime ->
            request.copy(retime = true, diarize = command.diarize, nameSpeakers = command.nameSpeakers)
        is TargetedCommand.Diarize -> request.copy(diarize = true, nameSpeakers = command.nameSpeakers)
        is TargetedCommand.NameSpeakers -> request.copy(nameSpeakers = true)
    }
}

/** Its stdout is the list `--retranscribe-list` reads back, so everything else goes to stderr. */
private val PipelineCommand.printsList: Boolean
    get() = this == PipelineCommand.VerifyPairs || this == PipelineCommand.ListDefects

private fun reportRun(
    command: PipelineCommand,
    config: AppConfig,
    tally: RunTally,
    logPath: Path?,
) {
    // A run that died still has to say so: silence is the one outcome
    // indistinguishable from a run that never launched.
    (if (command.printsList) System.err else System.out).println(tally.summary(logPath))
    // Without the log path -- it is a local filesystem path, and the
    // notification may land on a public topic.
    config.notifyUrl?.takeIf { it.isNotBlank() }?.let { Notifier().notify(it, tally.summary(null)) }
}

private fun logToStderr() {
    val root = (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    root.iteratorForAppenders().asSequence().filterIsInstance<ConsoleAppender<*>>().forEach {
        it.stop()
        it.target = "System.err"
        it.start()
    }
}
