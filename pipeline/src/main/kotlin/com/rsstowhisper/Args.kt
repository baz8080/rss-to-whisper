package com.rsstowhisper

internal val USAGE =
    """
    Usage: pipeline [options]

    Options:
      --config <path>        Path to pods.yaml                  (PIPELINE_CONFIG_PATH)
      --data-dir <path>      Where transcripts go, and audio    (PIPELINE_DATA_DIRECTORY)
                             unless --audio-dir is given
      --audio-dir <path>     Where the mp3s go                  (PIPELINE_AUDIO_DIRECTORY)
      --whisper-url <url>    Base URL of the whisper.cpp server (PIPELINE_WHISPER_SERVER_URL)
      --whisper-model <name> The model that server loaded, recorded with each
                             decode; whisper does not report it (PIPELINE_WHISPER_MODEL)
      --verbose              Enable debug logging               (PIPELINE_VERBOSE)
      --no-verbose           Force debug logging off
      --recover-orphans      Transcribe episodes that aged out of their feed (default)
      --no-recover-orphans   Follow the feed only
      --orphan-limit <n>     Recover at most n orphans this run; 0 means no limit
      --quality-retry        Decode a flagged transcript a second time (default)
      --no-quality-retry     Keep the first decode whatever it scores
      --dry-run              Report what the run would do and change nothing.
                             Creates no directories, downloads nothing, and
                             never contacts the whisper server
      --dump-feed-markup <url>
                             Print what a feed carries per episode that the
                             pipeline does not map -- chapters, transcripts and
                             anything else no ROME module claimed. Fetches the
                             feed and exits; needs no config and no data dir
      --dump-audio-chapters <dir>
                             Scan every audio.mp3 under <dir> for ID3 chapter
                             frames and report which episodes carry them, with
                             a tally of chapter titles. Reads tags only, never
                             audio; needs no config and no network
      --dump-audio-chapters-json <dir>
                             Same scan as --dump-audio-chapters, machine-readable:
                             the full ChapterSurvey as JSON on stdout, ignoring
                             --dump-limit -- for a downstream consumer, not eyes
      --dump-limit <n>       How many entries --dump-feed-markup or
                             --dump-audio-chapters shows (default 10, 0 for all)
      --verify-pairs         Check every episode's transcript.json and
                             words.jsonl.gz came from one decode. Prints one
                             <podcast>/<episode> and reason per offender, exits
                             1 if there are any. Never contacts whisper
      --list-defects         List every episode with loops, copies, echoes or
                             leaks in it, with counts by kind; works as a
                             --retranscribe-list. Reads only
      --find-recurring-audio <podcast>
                             Fingerprint the podcast's episodes and list the
                             sounds heard in several of them, into
                             --recurring-audio-out <dir>. Needs fingerprint_binary;
                             reads only, never contacts whisper
      --add-recurring-audio <labels.tsv>
                             Store each labelled sound (I, O, M, A, S) in the
                             recurring_audio folder, cut from its source
                             episode's fingerprint. Never contacts whisper
      --add-voices <labels.tsv>
                             Store each labelled speaker (episode, speaker,
                             name) in the voices folder, from its episode's
                             voice-prints.json. Never contacts whisper
      -h, --help             Show this message

    Re-transcription (any of these skips the feeds entirely and redoes episodes
    already on disk, keeping every field of transcript.json but the transcript):

      --retranscribe <dir>       <podcast dir>/<episode dir>; repeatable
      --retranscribe-id <hex8>   The id in an episode directory name; repeatable
      --retranscribe-list <file> One path or id per line; # comments and
                                 anything after a tab are ignored, so
                                 --verify-pairs output works as-is
      --retranscribe-flagged     Every episode with episode_quality flags. Reads
                                 every transcript.json, which is slow on a
                                 network volume
      --retranscribe-limit <n>   Cap --retranscribe-flagged; 0 means no limit
      --retime                   Move words and cues timed before their speech
                                 to where VAD hears it start, with no decode.
                                 Needs vad_binary and vad_model
      --diarize                  Write each target's speaker turns to
                                 speaker-turns.json and voice prints to
                                 voice-prints.json, keyed on its audio, before
                                 any --retime; alone, nothing is decoded.
                                 A repeat traded between voices is then not a
                                 loop or echo. Needs diarize_python and the
                                 diarize models. With voices, names them too
      --name-speakers            Write who each target's speakers are to
                                 speaker-names.json, from its voice prints and
                                 the voices folder; nothing is decoded
      --retranscribe-force      Keep the new decode even if it scores worse.
                                 Only with --retranscribe, --retranscribe-id or
                                 --retranscribe-list,
                                 never with --retranscribe-flagged

    Options override .env, which overrides pods.yaml. Give a second instance its
    own --config and --whisper-url to run two feeds against two whisper servers.
    """.trimIndent()

/** Null means "not given", so each field can fall through to .env and then pods.yaml. */
internal data class Args(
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
    val dumpFeedMarkup: String? = null,
    val dumpAudioChapters: String? = null,
    val dumpAudioChaptersJson: String? = null,
    val dumpLimit: Int = 10,
    val retranscribePaths: List<String> = emptyList(),
    val retranscribeIds: List<String> = emptyList(),
    val retranscribeFlagged: Boolean = false,
    val retranscribeLimit: Int = 0,
    val retranscribeForce: Boolean = false,
    val retranscribeList: String? = null,
    val verifyPairs: Boolean = false,
    val listDefects: Boolean = false,
    val findRecurringAudio: String? = null,
    val recurringAudioOut: String? = null,
    val addRecurringAudio: String? = null,
    val retime: Boolean = false,
    val diarize: Boolean = false,
    val nameSpeakers: Boolean = false,
    val addVoices: String? = null,
    val help: Boolean = false,
) {
    val isRetranscribe: Boolean
        get() = retranscribePaths.isNotEmpty() || retranscribeIds.isNotEmpty() || retranscribeFlagged || retranscribeList != null
}

/** The command these flags ask for, with dumps first and then the order main has always tried them in. */
internal fun Args.toInvocation(): Invocation = Invocation(command(), overrides())

private fun Args.overrides(): ConfigOverrides =
    ConfigOverrides(
        configPath = configPath,
        dataDirectory = dataDirectory,
        audioDirectory = audioDirectory,
        whisperServerUrl = whisperServerUrl,
        whisperModel = whisperModel,
        verbose = verbose,
        recoverOrphans = recoverOrphans,
        orphanRecoveryLimit = orphanRecoveryLimit,
        qualityRetry = qualityRetry,
        dryRun = dryRun,
    )

private fun Args.command(): Command {
    if (help) return Command.Help
    dumpFeedMarkup?.let { return DumpCommand.FeedMarkup(it, dumpLimit) }
    dumpAudioChapters?.let { return DumpCommand.AudioChapters(it, dumpLimit, json = false) }
    dumpAudioChaptersJson?.let { return DumpCommand.AudioChapters(it, dumpLimit, json = true) }
    return when {
        verifyPairs -> PipelineCommand.VerifyPairs
        listDefects -> PipelineCommand.ListDefects
        addVoices != null -> PipelineCommand.AddVoices(addVoices)
        addRecurringAudio != null -> PipelineCommand.AddRecurringAudio(addRecurringAudio)
        findRecurringAudio != null -> PipelineCommand.FindRecurringAudio(findRecurringAudio, recurringAudioOut!!)
        isRetranscribe -> targetedCommand()
        else -> PipelineCommand.Run
    }
}

private fun Args.targetedCommand(): TargetedCommand {
    val targets = Targets(retranscribePaths, retranscribeIds, retranscribeList, retranscribeFlagged, retranscribeLimit)
    return when {
        retime -> TargetedCommand.Retime(targets, diarize = diarize, nameSpeakers = nameSpeakers)
        diarize -> TargetedCommand.Diarize(targets, nameSpeakers = nameSpeakers)
        nameSpeakers -> TargetedCommand.NameSpeakers(targets)
        else -> TargetedCommand.Retranscribe(targets, force = retranscribeForce)
    }
}

internal fun parseArgs(argv: Array<String>): Args {
    val args = readFlags(argv)
    checkForceHasTargets(args)
    checkTargetedModes(args)
    checkAddVoicesRunsAlone(args)
    checkDiarizeAndRetimeRefuseForce(args)
    checkArchiveCommandCombinations(args)
    return args
}

private fun readFlags(argv: Array<String>): Args {
    var args = Args()
    var i = 0
    while (i < argv.size) {
        val flag = argv[i]
        args =
            when (flag) {
                "--config" -> args.copy(configPath = valueFor(flag, argv, ++i))
                "--data-dir" -> args.copy(dataDirectory = valueFor(flag, argv, ++i))
                "--audio-dir" -> args.copy(audioDirectory = valueFor(flag, argv, ++i))
                "--whisper-url" -> args.copy(whisperServerUrl = valueFor(flag, argv, ++i))
                "--whisper-model" -> args.copy(whisperModel = valueFor(flag, argv, ++i))
                "--verify-pairs" -> args.copy(verifyPairs = true)
                "--list-defects" -> args.copy(listDefects = true)
                "--find-recurring-audio" -> args.copy(findRecurringAudio = valueFor(flag, argv, ++i))
                "--recurring-audio-out" -> args.copy(recurringAudioOut = valueFor(flag, argv, ++i))
                "--add-recurring-audio" -> args.copy(addRecurringAudio = valueFor(flag, argv, ++i))
                "--retime" -> args.copy(retime = true)
                "--diarize" -> args.copy(diarize = true)
                "--name-speakers" -> args.copy(nameSpeakers = true)
                "--add-voices" -> args.copy(addVoices = valueFor(flag, argv, ++i))
                "--retranscribe-list" -> args.copy(retranscribeList = valueFor(flag, argv, ++i))
                "--verbose" -> args.copy(verbose = true)
                "--no-verbose" -> args.copy(verbose = false)
                "--recover-orphans" -> args.copy(recoverOrphans = true)
                "--no-recover-orphans" -> args.copy(recoverOrphans = false)
                "--orphan-limit" -> args.copy(orphanRecoveryLimit = intValueFor(flag, argv, ++i))
                "--quality-retry" -> args.copy(qualityRetry = true)
                "--no-quality-retry" -> args.copy(qualityRetry = false)
                "--dry-run" -> args.copy(dryRun = true)
                "--dump-feed-markup" -> args.copy(dumpFeedMarkup = valueFor(flag, argv, ++i))
                "--dump-audio-chapters" -> args.copy(dumpAudioChapters = valueFor(flag, argv, ++i))
                "--dump-audio-chapters-json" -> args.copy(dumpAudioChaptersJson = valueFor(flag, argv, ++i))
                "--dump-limit" -> args.copy(dumpLimit = intValueFor(flag, argv, ++i))
                "--retranscribe" ->
                    args.copy(retranscribePaths = args.retranscribePaths + valueFor(flag, argv, ++i))
                "--retranscribe-id" ->
                    args.copy(retranscribeIds = args.retranscribeIds + valueFor(flag, argv, ++i))
                "--retranscribe-flagged" -> args.copy(retranscribeFlagged = true)
                "--retranscribe-limit" -> args.copy(retranscribeLimit = intValueFor(flag, argv, ++i))
                "--retranscribe-force" -> args.copy(retranscribeForce = true)
                "-h", "--help" -> args.copy(help = true)
                else ->
                    if (flag.startsWith("-")) {
                        error("Unknown option: $flag (try --help)")
                    } else {
                        error("Unexpected argument: $flag (try --help)")
                    }
            }
        i++
    }
    return args
}

/**
 * `--retranscribe-force` applies only to targets named by path, id or list.
 *
 * With `--retranscribe-flagged` it is refused, not applied to the named half: the flagged scan runs at scale and must
 * never make the corpus worse. With no named target it is refused too, since `isRetranscribe` would ignore it and the
 * run would quietly follow the feeds instead, which is what a script whose target list came out empty would do.
 */
private fun checkForceHasTargets(args: Args) {
    if (args.retranscribeForce && args.retranscribeFlagged) {
        error("--retranscribe-force cannot be used with --retranscribe-flagged")
    }
    if (args.retranscribeForce && args.retranscribePaths.isEmpty() && args.retranscribeIds.isEmpty() &&
        args.retranscribeList == null
    ) {
        error("--retranscribe-force needs a target: --retranscribe, --retranscribe-id or --retranscribe-list")
    }
}

/**
 * `--retime`, `--diarize` and `--name-speakers` work only on re-transcription targets.
 *
 * Diarizing or naming alone marks no attempt, so with `--retranscribe-flagged` and a limit the least-recently-attempted
 * window would never move on; that pairing is refused. Naming decodes nothing, so `--retranscribe-force` is refused too.
 */
private fun checkTargetedModes(args: Args) {
    if (args.retime && !args.isRetranscribe) {
        error("--retime needs targets: --retranscribe, --retranscribe-id, --retranscribe-list or --retranscribe-flagged")
    }
    if (args.diarize && !args.isRetranscribe) {
        error("--diarize needs targets: --retranscribe, --retranscribe-id, --retranscribe-list or --retranscribe-flagged")
    }
    if (args.diarize && args.retranscribeFlagged && args.retranscribeLimit > 0 && !args.retime) {
        error("--diarize alone selects the same --retranscribe-limit episodes every run; drop the limit or name the targets")
    }
    if (args.nameSpeakers && !args.isRetranscribe) {
        error("--name-speakers needs targets: --retranscribe, --retranscribe-id, --retranscribe-list or --retranscribe-flagged")
    }
    if (args.nameSpeakers && args.retranscribeFlagged && args.retranscribeLimit > 0 && !args.retime) {
        error("--name-speakers alone selects the same --retranscribe-limit episodes every run; drop the limit or name the targets")
    }
    if (args.nameSpeakers && args.retranscribeForce) {
        error("--name-speakers decodes nothing, so --retranscribe-force does not apply")
    }
}

/** `--add-voices` writes the voices folder, so it runs with no other command and never as a dry run. */
private fun checkAddVoicesRunsAlone(args: Args) {
    if (args.addVoices != null &&
        (args.isRetranscribe || args.verifyPairs || args.listDefects || args.findRecurringAudio != null || args.addRecurringAudio != null)
    ) {
        error("--add-voices runs on its own")
    }
    if (args.addVoices != null && args.dryRun) {
        error("--add-voices writes the voices folder, so --dry-run does not apply")
    }
}

/** `--retranscribe-force` keeps a worse decode; `--diarize` and `--retime` make no decode, so it has nothing to keep. */
private fun checkDiarizeAndRetimeRefuseForce(args: Args) {
    if (args.diarize && args.retranscribeForce) {
        error("--diarize decodes nothing, so --retranscribe-force does not apply")
    }
    if (args.retime && args.retranscribeForce) {
        error("--retime moves word times without a decode, so --retranscribe-force does not apply")
    }
}

/**
 * `--verify-pairs`, `--list-defects`, `--find-recurring-audio` and `--add-recurring-audio` each run on their own, never
 * with re-transcription. `--find-recurring-audio` needs `--recurring-audio-out` and the other way round, and
 * `--add-recurring-audio` writes, so it refuses `--dry-run`.
 */
private fun checkArchiveCommandCombinations(args: Args) {
    if (args.verifyPairs && args.isRetranscribe) {
        error("--verify-pairs cannot be combined with re-transcription; it runs after every batch anyway")
    }
    if (args.listDefects && (args.isRetranscribe || args.verifyPairs)) {
        error("--list-defects only reads; run its output with --retranscribe-list")
    }
    if ((args.findRecurringAudio == null) != (args.recurringAudioOut == null)) {
        error("--find-recurring-audio and --recurring-audio-out are given together")
    }
    if (args.findRecurringAudio != null && (args.isRetranscribe || args.verifyPairs || args.listDefects)) {
        error("--find-recurring-audio only reads, and runs on its own")
    }
    if (args.addRecurringAudio != null &&
        (args.isRetranscribe || args.verifyPairs || args.listDefects || args.findRecurringAudio != null)
    ) {
        error("--add-recurring-audio runs on its own")
    }
    if (args.addRecurringAudio != null && args.dryRun) {
        error("--add-recurring-audio writes the recurring_audio folder, so --dry-run does not apply")
    }
}

private fun intValueFor(
    flag: String,
    argv: Array<String>,
    index: Int,
): Int =
    valueFor(flag, argv, index).toIntOrNull()?.takeIf { it >= 0 }
        ?: error("$flag needs a non-negative whole number (try --help)")

private fun valueFor(
    flag: String,
    argv: Array<String>,
    index: Int,
): String =
    argv.getOrNull(index)?.takeUnless { it.startsWith("-") }
        ?: error("$flag needs a value (try --help)")
