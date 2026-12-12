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
    val args = parseArgsOrExit(argv)
    if (args.help) {
        println(USAGE)
        return
    }
    if (ranDumpCommand(args)) return

    val config = loadConfigOrExit(args)
    configureLogging(args, config)
    val logPath = installErrorLog(config.dataDirectory)
    val tally = installRunTally()
    val (listedPaths, listedIds) = readRetranscribeListOrExit(args)

    val pipeline = PodcastPipeline(config)
    val succeeded =
        try {
            runCommand(pipeline, args, listedPaths, listedIds)
        } finally {
            reportRun(args, config, tally, logPath)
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

/** True when the args asked for a dump, which runs without pods.yaml and ends the run. */
private fun ranDumpCommand(args: Args): Boolean {
    args.dumpFeedMarkup?.let { url ->
        val feed = FeedService().fetchFeed(url)
        if (feed == null) {
            System.err.println("Could not fetch $url")
            exitProcess(1)
        }
        print(feedMarkupReport(feed, args.dumpLimit))
        return true
    }

    args.dumpAudioChapters?.let { directory ->
        print(audioChapterReport(surveyAudioChapters(directoryOrExit(directory)), args.dumpLimit))
        return true
    }

    args.dumpAudioChaptersJson?.let { directory ->
        print(audioChapterJson(surveyAudioChapters(directoryOrExit(directory))))
        return true
    }
    return false
}

private fun directoryOrExit(directory: String): Path {
    val path = Path.of(directory)
    if (!Files.isDirectory(path)) {
        System.err.println("Not a directory: $directory")
        exitProcess(1)
    }
    return path
}

private fun loadConfigOrExit(args: Args): AppConfig =
    try {
        AppConfig.load(args)
    } catch (e: Exception) {
        System.err.println("Cannot load configuration: ${e.message}")
        exitProcess(1)
    }

private fun configureLogging(
    args: Args,
    config: AppConfig,
) {
    // Its stdout is the list --retranscribe-list reads back, so everything else goes to stderr.
    if (args.verifyPairs || args.listDefects) logToStderr()

    if (config.verbose) {
        val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
        loggerContext.getLogger("com.rsstowhisper").level = Level.DEBUG
    }
}

private fun readRetranscribeListOrExit(args: Args): Pair<List<String>, List<String>> {
    val (listedPaths, listedIds) =
        args.retranscribeList?.let { file ->
            try {
                RetranscribeRequest.parseList(Files.readAllLines(Path.of(file)))
            } catch (e: Exception) {
                System.err.println("Cannot read --retranscribe-list $file: ${e.message}")
                exitProcess(1)
            }
        } ?: (emptyList<String>() to emptyList())
    if (args.retranscribeList != null && listedPaths.isEmpty() && listedIds.isEmpty()) {
        // Otherwise an empty list would fall through to following the feeds.
        System.err.println("--retranscribe-list ${args.retranscribeList} names no episodes")
        exitProcess(1)
    }
    return listedPaths to listedIds
}

private fun runCommand(
    pipeline: PodcastPipeline,
    args: Args,
    listedPaths: List<String>,
    listedIds: List<String>,
): Boolean =
    if (args.verifyPairs) {
        pipeline.verifyPairs()
    } else if (args.listDefects) {
        pipeline.listDefects()
    } else if (args.addVoices != null) {
        pipeline.addVoices(Path.of(args.addVoices))
    } else if (args.addRecurringAudio != null) {
        pipeline.addRecurringAudio(Path.of(args.addRecurringAudio))
    } else if (args.findRecurringAudio != null) {
        pipeline.findRecurringAudio(args.findRecurringAudio, Path.of(args.recurringAudioOut!!))
    } else if (args.isRetranscribe) {
        pipeline.retranscribe(
            RetranscribeRequest(
                paths = args.retranscribePaths + listedPaths,
                ids = args.retranscribeIds + listedIds,
                flagged = args.retranscribeFlagged,
                limit = args.retranscribeLimit,
                force = args.retranscribeForce,
                retime = args.retime,
                diarize = args.diarize,
                nameSpeakers = args.nameSpeakers,
            ),
        )
    } else {
        pipeline.run()
    }

private fun reportRun(
    args: Args,
    config: AppConfig,
    tally: RunTally,
    logPath: Path?,
) {
    // A run that died still has to say so: silence is the one outcome
    // indistinguishable from a run that never launched.
    (if (args.verifyPairs || args.listDefects) System.err else System.out).println(tally.summary(logPath))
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
