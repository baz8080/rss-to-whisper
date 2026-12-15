package com.rsstowhisper

import com.rsstowhisper.pipeline.RetranscribeRequest

/**
 * Reads `[command] [options] [arguments]`, where config options may also come before the command. With no command it
 * is a normal run. `--help` without a command shows the command list, and with one shows that command's own options.
 */
internal fun parseArgs(argv: Array<String>): Invocation {
    val at = commandIndex(argv)
    val name = argv.getOrNull(at)?.takeUnless { it.startsWith("-") }
    val spec =
        if (name == null) {
            RUN
        } else {
            COMMANDS.firstOrNull { it.name == name } ?: error("Unknown command: $name (try --help)")
        }
    val rest = if (name == null) argv.asList() else argv.filterIndexed { index, _ -> index != at }
    if (rest.any { it in HELP }) return Invocation(Command.Help(name?.let { spec.name }))
    val options = readOptions(spec, rest)
    return Invocation(spec.build(options), options.overrides())
}

/** Where the command name would be: after any config options, which a second instance's script often puts first. */
private fun commandIndex(argv: Array<String>): Int {
    var i = 0
    while (i < argv.size && (argv[i] in CONFIG_SWITCHES || argv[i] in CONFIG_VALUES)) {
        i += if (argv[i] in CONFIG_VALUES) 2 else 1
    }
    return i
}

/** The command list, or one command's options. */
internal fun usage(command: String?): String {
    val spec = COMMANDS.firstOrNull { it.name == command } ?: return USAGE
    val config = if (spec.takesConfig) "\n\n$CONFIG_OPTIONS" else ""
    return "Usage: transcribe ${spec.synopsis}\n\n${spec.help}$config"
}

private class CommandSpec(
    val name: String,
    val synopsis: String,
    val summary: String,
    val help: String,
    val switches: Set<String> = emptySet(),
    val valueOptions: Set<String> = emptySet(),
    val positionals: Boolean = false,
    /** False for the dumps, which need no pods.yaml and no data directory. */
    val takesConfig: Boolean = true,
    val build: (Options) -> Command,
)

private class Options(
    val command: String,
    val values: Map<String, String>,
    val switches: List<String>,
    val positionals: List<String>,
) {
    fun has(switch: String): Boolean = switch in switches

    /** Of a `--x`/`--no-x` pair, whichever came last; null if neither did. */
    fun lastOf(
        on: String,
        off: String,
    ): Boolean? =
        when (switches.lastOrNull { it == on || it == off }) {
            on -> true
            off -> false
            else -> null
        }

    fun int(option: String): Int? =
        values[option]?.let { value ->
            value.toIntOrNull()?.takeIf { it >= 0 } ?: error("$option needs a non-negative whole number (try --help)")
        }

    fun positionals(vararg names: String): List<String> {
        if (positionals.size != names.size) {
            error("$command needs ${names.joinToString(" ")} (try transcribe $command --help)")
        }
        return positionals
    }

    fun overrides(): ConfigOverrides =
        ConfigOverrides(
            configPath = values["--config"],
            dataDirectory = values["--data-dir"],
            audioDirectory = values["--audio-dir"],
            whisperServerUrl = values["--whisper-url"],
            whisperModel = values["--whisper-model"],
            verbose = lastOf("--verbose", "--no-verbose"),
            recoverOrphans = lastOf("--recover-orphans", "--no-recover-orphans"),
            orphanRecoveryLimit = int("--orphan-limit"),
            qualityRetry = lastOf("--quality-retry", "--no-quality-retry"),
            dryRun = has("--dry-run"),
        )
}

private val CONFIG_SWITCHES = setOf("--verbose", "--no-verbose")
private val CONFIG_VALUES = setOf("--config", "--data-dir", "--audio-dir", "--whisper-url", "--whisper-model")
private val HELP = setOf("-h", "--help")

private fun readOptions(
    spec: CommandSpec,
    argv: List<String>,
): Options {
    val switches = spec.switches + if (spec.takesConfig) CONFIG_SWITCHES else emptySet()
    val valueOptions = spec.valueOptions + if (spec.takesConfig) CONFIG_VALUES else emptySet()
    val values = mutableMapOf<String, String>()
    val seen = mutableListOf<String>()
    val positionals = mutableListOf<String>()
    var i = 0
    while (i < argv.size) {
        val token = argv[i]
        when {
            token in switches -> seen += token
            token in valueOptions -> values[token] = valueFor(token, argv, ++i)
            token.startsWith("-") -> error(unknownOption(spec, token))
            spec.positionals -> positionals += token
            else -> error("Unexpected argument: $token (try transcribe ${spec.name} --help)")
        }
        i++
    }
    return Options(spec.name, values, seen, positionals)
}

private fun valueFor(
    option: String,
    argv: List<String>,
    index: Int,
): String =
    argv.getOrNull(index)?.takeUnless { it.startsWith("-") }
        ?: error("$option needs a value (try --help)")

/** A flag from before commands existed names the command that replaced it. */
private fun unknownOption(
    spec: CommandSpec,
    option: String,
): String {
    val replacement = REPLACED_FLAGS[option] ?: return "Unknown option for ${spec.name}: $option (try transcribe ${spec.name} --help)"
    return "$option is now $replacement (try --help)"
}

private val REPLACED_FLAGS =
    mapOf(
        "--retranscribe" to "transcribe retranscribe <podcast>/<episode>",
        "--retranscribe-id" to "transcribe retranscribe <id>",
        "--retranscribe-list" to "transcribe retranscribe --list <file>",
        "--retranscribe-flagged" to "transcribe retranscribe --flagged",
        "--retranscribe-limit" to "--limit, with --flagged",
        "--retranscribe-force" to "transcribe retranscribe --force",
        "--retime" to "transcribe retime <targets>",
        "--diarize" to "transcribe diarize <targets>, or transcribe retime --diarize <targets>",
        "--name-speakers" to "transcribe name-speakers <targets>",
        "--verify-pairs" to "transcribe verify",
        "--list-defects" to "transcribe list-defects",
        "--find-recurring-audio" to "transcribe find-recurring-audio <podcast> <out-dir>",
        "--recurring-audio-out" to "transcribe find-recurring-audio <podcast> <out-dir>",
        "--add-recurring-audio" to "transcribe add-recurring-audio <labels.tsv>",
        "--add-voices" to "transcribe add-voices <labels.tsv>",
        "--dump-feed-markup" to "transcribe dump-feed-markup <url>",
        "--dump-audio-chapters" to "transcribe dump-audio-chapters <dir>",
        "--dump-audio-chapters-json" to "transcribe dump-audio-chapters <dir> --json",
        "--dump-limit" to "--limit, on a dump command",
    )

private val TARGET_SWITCHES = setOf("--flagged", "--dry-run")
private val TARGET_VALUES = setOf("--list", "--limit")

private fun Options.targets(): Targets {
    // A stray word must not pass as a path: `--flagged 10` with `--limit` forgotten would otherwise scan everything.
    positionals.firstOrNull { '/' !in it && !RetranscribeRequest.isId(it) }?.let {
        error("$it is not an episode: give <podcast dir>/<episode dir> or the 8-hex id (try transcribe $command --help)")
    }
    val (paths, ids) = RetranscribeRequest.splitTargets(positionals)
    val list = values["--list"]
    val flagged = has("--flagged")
    if (paths.isEmpty() && ids.isEmpty() && list == null && !flagged) {
        error("$command needs targets: <podcast>/<episode> paths or ids, --list <file> or --flagged (try transcribe $command --help)")
    }
    val limit = int("--limit")
    if (limit != null && !flagged) error("--limit caps --flagged, so it needs it")
    return Targets(paths, ids, list, flagged, limit ?: 0)
}

/**
 * Diarizing or naming marks no attempt, so with `--flagged` and a limit the least-recently-attempted window would
 * never move on.
 */
private fun Options.unmarkedTargets(): Targets {
    val targets = targets()
    if (targets.flagged && targets.limit > 0) {
        error("$command --flagged --limit picks the same episodes every run; drop --limit, name the targets, or use retime --diarize")
    }
    return targets
}

/**
 * `--force` applies only to named targets. With `--flagged` it is refused, not applied to the named half: the flagged
 * scan runs at scale and must never make the corpus worse.
 */
private fun Options.retranscribe(): Command {
    val targets = targets()
    val force = has("--force")
    if (force && targets.flagged) error("--force cannot be used with --flagged")
    return TargetedCommand.Retranscribe(targets, force)
}

private val RUN =
    CommandSpec(
        name = "run",
        synopsis = "[run] [options]",
        summary = "Follow every feed and transcribe what is new (the default)",
        help =
            """
            Follow every feed in pods.yaml, download what is new and transcribe it.

              --recover-orphans      Transcribe episodes that aged out of their feed (default)
              --no-recover-orphans   Follow the feed only
              --orphan-limit <n>     Recover at most n orphans this run; 0 means no limit
              --quality-retry        Decode a flagged transcript a second time (default)
              --no-quality-retry     Keep the first decode whatever it scores
              --dry-run              Report what the run would do and change nothing.
                                     Creates no directories, downloads nothing, and
                                     never contacts the whisper server
            """.trimIndent(),
        switches =
            setOf("--recover-orphans", "--no-recover-orphans", "--quality-retry", "--no-quality-retry", "--dry-run"),
        valueOptions = setOf("--orphan-limit"),
        build = { PipelineCommand.Run },
    )

private const val TARGETS_HELP = """

<targets> is any mix of <podcast dir>/<episode dir> paths and the 8-hex ids
in episode directory names, plus:

  --list <file>          One path or id per line; # comments and anything
                         after a tab are ignored, so the output of verify
                         and list-defects works as-is
  --flagged              Every episode with episode_quality flags. Reads
                         every transcript.json, which is slow on a network
                         volume. Least recently attempted first
  --limit <n>            Take at most n of --flagged; 0 means no limit
  --dry-run              List the episodes and change nothing"""

private val COMMANDS =
    listOf(
        RUN,
        CommandSpec(
            name = "retranscribe",
            synopsis = "retranscribe <targets> [options]",
            summary = "Decode episodes already on disk again",
            help =
                """
                Decode episodes already on disk again, keeping every field of
                transcript.json but the transcript. Skips the feeds. A new decode that
                scores worse than the old one is dropped.

                  --force                Keep the new decode even if it scores worse.
                                         Never with --flagged
                  --quality-retry        Decode a flagged transcript a second time (default)
                  --no-quality-retry     Keep the first decode whatever it scores
                """.trimIndent() + TARGETS_HELP,
            switches = TARGET_SWITCHES + setOf("--force", "--quality-retry", "--no-quality-retry"),
            valueOptions = TARGET_VALUES,
            positionals = true,
            build = { it.retranscribe() },
        ),
        CommandSpec(
            name = "retime",
            synopsis = "retime <targets> [options]",
            summary = "Move words timed before their speech to where VAD hears it; no decode",
            help =
                """
                Move words and cues whisper timed before their speech to where VAD hears
                it start. Nothing is decoded. Needs vad_binary and vad_model.

                  --diarize              Write each target's speaker turns first, so the
                                         retime can tell a repeat traded between voices
                                         from a loop
                """.trimIndent() + TARGETS_HELP,
            switches = TARGET_SWITCHES + "--diarize",
            valueOptions = TARGET_VALUES,
            positionals = true,
            build = { TargetedCommand.Retime(it.targets(), diarize = it.has("--diarize")) },
        ),
        CommandSpec(
            name = "diarize",
            synopsis = "diarize <targets> [options]",
            summary = "Write each episode's speaker turns and voice prints; no decode",
            help =
                """
                Write each target's speaker turns to speaker-turns.json and voice prints
                to voice-prints.json, keyed on its audio. Nothing is decoded. A repeat
                traded between voices is then not a loop or echo. Needs diarize_python
                and the diarize models. With voices set, names the speakers too.
                Refuses --flagged with --limit: it marks no attempt, so the same
                episodes would come up every run.
                """.trimIndent() + TARGETS_HELP,
            switches = TARGET_SWITCHES,
            valueOptions = TARGET_VALUES,
            positionals = true,
            build = { TargetedCommand.Diarize(it.unmarkedTargets()) },
        ),
        CommandSpec(
            name = "name-speakers",
            synopsis = "name-speakers <targets> [options]",
            summary = "Name each episode's speakers from the voices folder; no decode",
            help =
                """
                Write who each target's speakers are to speaker-names.json, from its
                voice prints and the voices folder. Nothing is decoded. Refuses
                --flagged with --limit, as diarize does.
                """.trimIndent() + TARGETS_HELP,
            switches = TARGET_SWITCHES,
            valueOptions = TARGET_VALUES,
            positionals = true,
            build = { TargetedCommand.NameSpeakers(it.unmarkedTargets()) },
        ),
        CommandSpec(
            name = "verify",
            synopsis = "verify [options]",
            summary = "List episodes whose transcript.json and words.jsonl.gz disagree",
            help =
                """
                Check that every episode's transcript.json and words.jsonl.gz came from
                one decode. Prints one <podcast>/<episode> and reason per offender, which
                retranscribe --list reads, and exits 1 if there are any. Never contacts
                whisper.
                """.trimIndent(),
            build = { PipelineCommand.VerifyPairs },
        ),
        CommandSpec(
            name = "list-defects",
            synopsis = "list-defects [options]",
            summary = "List episodes with loops, copies, echoes or prompt leaks",
            help =
                """
                List every episode with loops, stretch-copies, echoes or prompt leaks in
                it, with counts by kind, in a form retranscribe --list reads. Reads only.
                """.trimIndent(),
            build = { PipelineCommand.ListDefects },
        ),
        CommandSpec(
            name = "find-recurring-audio",
            synopsis = "find-recurring-audio <podcast> <out-dir> [options]",
            summary = "List the sounds heard in several of a show's episodes",
            help =
                """
                Fingerprint the podcast's episodes and list the sounds heard in several
                of them into <out-dir>, to be labelled by ear. Needs fingerprint_binary;
                reads only, never contacts whisper.
                """.trimIndent(),
            positionals = true,
            build = {
                val (podcast, outputDirectory) = it.positionals("<podcast>", "<out-dir>")
                PipelineCommand.FindRecurringAudio(podcast, outputDirectory)
            },
        ),
        CommandSpec(
            name = "add-recurring-audio",
            synopsis = "add-recurring-audio <labels.tsv> [options]",
            summary = "Store the labelled recurring sounds",
            help =
                """
                Store each labelled sound (I, O, M, A, S) in the recurring_audio folder,
                cut from its source episode's fingerprint. Never contacts whisper.
                """.trimIndent(),
            positionals = true,
            build = { PipelineCommand.AddRecurringAudio(it.positionals("<labels.tsv>").single()) },
        ),
        CommandSpec(
            name = "add-voices",
            synopsis = "add-voices <labels.tsv> [options]",
            summary = "Store the labelled speakers in the voices folder",
            help =
                """
                Store each labelled speaker (episode, speaker, name) in the voices folder,
                from its episode's voice-prints.json. Never contacts whisper.
                """.trimIndent(),
            positionals = true,
            build = { PipelineCommand.AddVoices(it.positionals("<labels.tsv>").single()) },
        ),
        CommandSpec(
            name = "dump-feed-markup",
            synopsis = "dump-feed-markup <url> [--limit <n>]",
            summary = "Print what a feed carries that the pipeline does not map",
            help =
                """
                Print what a feed carries per episode that the pipeline does not map:
                chapters, transcripts and anything else no ROME module claimed. Fetches
                the feed and exits; needs no config and no data dir.

                  --limit <n>            How many entries to show (default 10, 0 for all)
                """.trimIndent(),
            valueOptions = setOf("--limit"),
            positionals = true,
            takesConfig = false,
            build = { DumpCommand.FeedMarkup(it.positionals("<url>").single(), it.int("--limit") ?: DUMP_LIMIT) },
        ),
        CommandSpec(
            name = "dump-audio-chapters",
            synopsis = "dump-audio-chapters <dir> [--limit <n> | --json]",
            summary = "Report the ID3 chapters in every audio.mp3 under a folder",
            help =
                """
                Scan every audio.mp3 under <dir> for ID3 chapter frames and report which
                episodes carry them, with a tally of chapter titles. Reads tags only,
                never audio; needs no config and no network.

                  --limit <n>            How many entries to show (default 10, 0 for all)
                  --json                 The full survey as JSON on stdout, for a
                                         downstream consumer; every entry, so no --limit
                """.trimIndent(),
            switches = setOf("--json"),
            valueOptions = setOf("--limit"),
            positionals = true,
            takesConfig = false,
            build = {
                val directory = it.positionals("<dir>").single()
                val limit = it.int("--limit")
                when {
                    !it.has("--json") -> DumpCommand.AudioChapters(directory, limit ?: DUMP_LIMIT)
                    limit != null -> error("--json prints every entry, so --limit does not apply")
                    else -> DumpCommand.AudioChaptersJson(directory)
                }
            },
        ),
    )

private const val DUMP_LIMIT = 10

private const val CONFIG_OPTIONS = """Options for every command but the dumps, each overriding .env, which
overrides pods.yaml:

  --config <path>        Path to pods.yaml                  (PIPELINE_CONFIG_PATH)
  --data-dir <path>      Where transcripts go, and audio    (PIPELINE_DATA_DIRECTORY)
                         unless --audio-dir is given
  --audio-dir <path>     Where the mp3s go                  (PIPELINE_AUDIO_DIRECTORY)
  --whisper-url <url>    Base URL of the whisper.cpp server (PIPELINE_WHISPER_SERVER_URL)
  --whisper-model <name> The model that server loaded, recorded with each
                         decode; whisper does not report it (PIPELINE_WHISPER_MODEL)
  --verbose              Enable debug logging               (PIPELINE_VERBOSE)
  --no-verbose           Force debug logging off"""

private val USAGE =
    buildString {
        appendLine("Usage: transcribe [command] [options]")
        appendLine()
        appendLine("Commands:")
        for (spec in COMMANDS) {
            val name = spec.synopsis.substringBefore(" [").removeSurrounding("[", "]")
            if (name.length > 26) {
                appendLine("  $name")
                appendLine("  ${" ".repeat(26)}  ${spec.summary}")
            } else {
                appendLine("  ${name.padEnd(26)}  ${spec.summary}")
            }
        }
        appendLine()
        appendLine("transcribe <command> --help shows a command's own options. A normal run's are:")
        appendLine()
        appendLine(RUN.help.substringAfter("\n\n"))
        appendLine()
        appendLine(CONFIG_OPTIONS)
        appendLine()
        append(
            """
            Give a second instance its own --config and --whisper-url to run two feeds
            against two whisper servers.
            """.trimIndent(),
        )
    }
