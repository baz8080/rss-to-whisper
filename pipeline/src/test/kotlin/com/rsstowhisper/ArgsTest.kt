package com.rsstowhisper

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ArgsTest {
    private fun command(vararg argv: String): Command = parseArgs(arrayOf(*argv)).command

    private fun overrides(vararg argv: String): ConfigOverrides = parseArgs(arrayOf(*argv)).overrides

    private fun refusal(vararg argv: String): String? = assertFailsWith<IllegalStateException> { parseArgs(arrayOf(*argv)) }.message

    private val abcd = Targets(ids = listOf("abcd1234"))

    @Test
    fun `no arguments, or an option first, is a normal run`() {
        assertEquals(Invocation(PipelineCommand.Run), parseArgs(emptyArray()))
        assertEquals(PipelineCommand.Run, command("--dry-run"))
        assertEquals(PipelineCommand.Run, command("run", "--dry-run"))
    }

    @Test
    fun `every config option reaches the overrides, on any command but the dumps`() {
        val argv =
            arrayOf(
                "--config",
                "/pods.yaml",
                "--data-dir",
                "/data",
                "--audio-dir",
                "/audio",
                "--whisper-url",
                "http://w:8081",
                "--whisper-model",
                "ggml-large-v3",
                "--verbose",
            )
        val expected =
            ConfigOverrides(
                configPath = "/pods.yaml",
                dataDirectory = "/data",
                audioDirectory = "/audio",
                whisperServerUrl = "http://w:8081",
                whisperModel = "ggml-large-v3",
                verbose = true,
            )

        assertEquals(expected, overrides(*argv))
        assertEquals(expected, overrides("verify", *argv))
        assertEquals(expected, overrides("retime", "abcd1234", *argv))
        assertEquals(
            "Unknown option for dump-feed-markup: --config (try transcribe dump-feed-markup --help)",
            refusal("dump-feed-markup", "http://feed", "--config", "/pods.yaml"),
        )
    }

    @Test
    fun `run options are tri-state so pods yaml can still decide`() {
        assertEquals(ConfigOverrides(), overrides())
        assertEquals(
            ConfigOverrides(verbose = false, recoverOrphans = false, orphanRecoveryLimit = 5, qualityRetry = false, dryRun = true),
            overrides("--no-verbose", "--no-recover-orphans", "--orphan-limit", "5", "--no-quality-retry", "--dry-run"),
        )
        assertEquals(true, overrides("--no-quality-retry", "--quality-retry").qualityRetry)
    }

    @Test
    fun `the last value wins when an option is repeated`() {
        assertEquals("/second", overrides("--config", "/first", "--config", "/second").configPath)
    }

    @Test
    fun `help before a command lists the commands, and after one shows its options`() {
        assertEquals(Command.Help(), command("--help"))
        assertEquals(Command.Help(), command("-h"))
        assertEquals(Command.Help(), command("--dry-run", "--help"))
        assertEquals(Command.Help("retime"), command("retime", "--help"))
        assertEquals(Command.Help("run"), command("run", "-h"))
    }

    @Test
    fun `the command list names every command, and each has its own help`() {
        val names =
            listOf(
                "run",
                "retranscribe",
                "retime",
                "diarize",
                "name-speakers",
                "verify",
                "list-defects",
                "find-recurring-audio",
                "add-recurring-audio",
                "add-voices",
                "dump-feed-markup",
                "dump-audio-chapters",
            )
        val list = usage(null)

        for (name in names) {
            assertContains(list, "\n  $name")
            assertTrue(usage(name).startsWith("Usage: transcribe "), name)
        }
        assertContains(usage("verify"), "--data-dir")
        assertContains(list, "--dry-run")
        assertTrue("--data-dir" !in usage("dump-feed-markup"))
    }

    @Test
    fun `an unknown command, option or argument is refused`() {
        assertEquals("Unknown command: pods.yaml (try --help)", refusal("pods.yaml"))
        assertEquals("Unknown option for run: --nope (try transcribe run --help)", refusal("--nope"))
        assertEquals("Unknown option for verify: --dry-run (try transcribe verify --help)", refusal("verify", "--dry-run"))
        assertEquals("Unexpected argument: stray (try transcribe run --help)", refusal("run", "stray"))
    }

    @Test
    fun `a value option needs a value that is not another option`() {
        assertEquals("--whisper-url needs a value (try --help)", refusal("--whisper-url"))
        assertEquals("--config needs a value (try --help)", refusal("--config", "--verbose"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["abc", "1.5", "99999999999"])
    fun `a limit needs a non-negative whole number`(value: String) {
        assertEquals("--orphan-limit needs a non-negative whole number (try --help)", refusal("--orphan-limit", value))
        assertEquals("--limit needs a non-negative whole number (try --help)", refusal("retranscribe", "--flagged", "--limit", value))
    }

    @Test
    fun `a flag from before commands names the command that replaced it`() {
        assertEquals("--verify-pairs is now transcribe verify (try --help)", refusal("--verify-pairs"))
        assertEquals("--retranscribe-flagged is now transcribe retranscribe --flagged (try --help)", refusal("--retranscribe-flagged"))
        assertEquals(
            "--diarize is now transcribe diarize <targets>, or transcribe retime --diarize <targets> (try --help)",
            refusal("retranscribe", "abcd1234", "--diarize"),
        )
        assertEquals(
            "--dump-limit is now --limit, on a dump command (try --help)",
            refusal("dump-feed-markup", "http://feed", "--dump-limit", "3"),
        )
    }

    @Test
    fun `targets are paths and ids told apart by shape, a list file, or the flagged scan`() {
        assertEquals(
            TargetedCommand.Retranscribe(Targets(paths = listOf("Show/2024-01-02-abcd1234-episode"), ids = listOf("abcd1234", "ABCD1234"))),
            command("retranscribe", "Show/2024-01-02-abcd1234-episode", "abcd1234", "ABCD1234"),
        )
        assertEquals(
            TargetedCommand.Retranscribe(Targets(list = "todo.txt", flagged = true, limit = 50)),
            command("retranscribe", "--list", "todo.txt", "--flagged", "--limit", "50"),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["retranscribe", "retime", "diarize", "name-speakers"])
    fun `a targeted command needs targets, and a limit needs the flagged scan`(name: String) {
        assertEquals(
            "$name needs targets: <podcast>/<episode> paths or ids, --list <file> or --flagged (try transcribe $name --help)",
            refusal(name),
        )
        assertEquals("--limit caps --flagged, so it needs it", refusal(name, "abcd1234", "--limit", "5"))
        assertEquals(abcd, (command(name, "abcd1234", "--dry-run") as TargetedCommand).targets)
        assertEquals(true, overrides(name, "abcd1234", "--dry-run").dryRun)
    }

    @Test
    fun `force keeps a worse decode of named targets, never of the flagged scan`() {
        assertEquals(TargetedCommand.Retranscribe(abcd, force = true), command("retranscribe", "abcd1234", "--force"))
        assertEquals(
            TargetedCommand.Retranscribe(Targets(list = "todo.txt"), force = true),
            command("retranscribe", "--list", "todo.txt", "--force"),
        )
        assertEquals("--force cannot be used with --flagged", refusal("retranscribe", "abcd1234", "--flagged", "--force"))
        assertEquals("Unknown option for retime: --force (try transcribe retime --help)", refusal("retime", "abcd1234", "--force"))
    }

    @Test
    fun `retime can diarize first`() {
        assertEquals(TargetedCommand.Retime(abcd), command("retime", "abcd1234"))
        assertEquals(TargetedCommand.Retime(abcd, diarize = true), command("retime", "abcd1234", "--diarize"))
        val flagged = Targets(flagged = true, limit = 50)
        assertEquals(TargetedCommand.Retime(flagged, diarize = true), command("retime", "--flagged", "--limit", "50", "--diarize"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["diarize", "name-speakers"])
    fun `diarize and name-speakers refuse a limit on the flagged scan, which would pick the same episodes every run`(name: String) {
        assertEquals(
            "$name --flagged --limit picks the same episodes every run; drop --limit, name the targets, or use retime --diarize",
            refusal(name, "--flagged", "--limit", "50"),
        )
        assertEquals(Targets(flagged = true), (command(name, "--flagged") as TargetedCommand).targets)
    }

    @Test
    fun `verify and list-defects take no options of their own`() {
        assertEquals(PipelineCommand.VerifyPairs, command("verify"))
        assertEquals(PipelineCommand.ListDefects, command("list-defects", "--verbose"))
        assertEquals("Unexpected argument: abcd1234 (try transcribe list-defects --help)", refusal("list-defects", "abcd1234"))
    }

    @Test
    fun `the recurring audio and voice commands take their files as arguments`() {
        assertEquals(PipelineCommand.FindRecurringAudio("Shite Talk", "/out"), command("find-recurring-audio", "Shite Talk", "/out"))
        assertEquals(
            "find-recurring-audio needs <podcast> <out-dir> (try transcribe find-recurring-audio --help)",
            refusal("find-recurring-audio", "Shite Talk"),
        )
        assertEquals(PipelineCommand.AddRecurringAudio("labels.tsv"), command("add-recurring-audio", "labels.tsv"))
        assertEquals(PipelineCommand.AddVoices("labels.tsv"), command("add-voices", "labels.tsv"))
        assertEquals("add-voices needs <labels.tsv> (try transcribe add-voices --help)", refusal("add-voices"))
        assertEquals(
            "Unknown option for add-voices: --dry-run (try transcribe add-voices --help)",
            refusal("add-voices", "labels.tsv", "--dry-run"),
        )
    }

    @Test
    fun `the dumps limit their entries to 10 by default, 0 for all`() {
        assertEquals(DumpCommand.FeedMarkup("http://feed", 10), command("dump-feed-markup", "http://feed"))
        assertEquals(DumpCommand.AudioChapters("/data", 0), command("dump-audio-chapters", "/data", "--limit", "0"))
        assertEquals(DumpCommand.AudioChaptersJson("/data"), command("dump-audio-chapters", "/data", "--json"))
        assertEquals(
            "--json prints every entry, so --limit does not apply",
            refusal("dump-audio-chapters", "/data", "--json", "--limit", "3"),
        )
        assertEquals(ConfigOverrides(), overrides("dump-audio-chapters", "/data"))
    }

    @Test
    fun `a word that is neither a path nor an id is refused, so a forgotten --limit cannot widen the scan`() {
        assertEquals(
            "10 is not an episode: give <podcast dir>/<episode dir> or the 8-hex id (try transcribe retranscribe --help)",
            refusal("retranscribe", "--flagged", "10"),
        )
    }

    @Test
    fun `config options may come before the command`() {
        val invocation = parseArgs(arrayOf("--config", "/pods-b.yaml", "--verbose", "retranscribe", "--flagged"))

        assertEquals(TargetedCommand.Retranscribe(Targets(flagged = true)), invocation.command)
        assertEquals(ConfigOverrides(configPath = "/pods-b.yaml", verbose = true), invocation.overrides)
        assertEquals(
            "Unknown option for dump-feed-markup: --config (try transcribe dump-feed-markup --help)",
            refusal("--config", "/p", "dump-feed-markup", "u"),
        )
    }

    @Test
    fun `help wins over options the command would refuse`() {
        assertEquals(Command.Help("retime"), command("retime", "--name-speakers", "--help"))
        assertEquals(Command.Help(), command("--retranscribe-flagged", "--help"))
    }
}
