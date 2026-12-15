package com.rsstowhisper

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArgsTest {
    @Test
    fun `parseArgs returns everything unset for empty argv`() {
        assertEquals(Args(), parseArgs(emptyArray()))
    }

    @Test
    fun `parseArgs reads every value flag`() {
        val args =
            parseArgs(
                arrayOf(
                    "--config",
                    "/tmp/pods.yaml",
                    "--data-dir",
                    "/tmp/data",
                    "--whisper-url",
                    "http://localhost:8081",
                ),
            )

        assertEquals("/tmp/pods.yaml", args.configPath)
        assertEquals("/tmp/data", args.dataDirectory)
        assertEquals("http://localhost:8081", args.whisperServerUrl)
    }

    @Test
    fun `parseArgs reads the audio directory`() {
        assertEquals("/tmp/audio", parseArgs(arrayOf("--audio-dir", "/tmp/audio")).audioDirectory)
        assertNull(parseArgs(arrayOf("--data-dir", "/tmp/data")).audioDirectory)
    }

    @Test
    fun `parseArgs maps verbose flags to true false and null`() {
        assertEquals(true, parseArgs(arrayOf("--verbose")).verbose)
        assertEquals(false, parseArgs(arrayOf("--no-verbose")).verbose)
        assertNull(parseArgs(arrayOf("--config", "/tmp/pods.yaml")).verbose)
    }

    @Test
    fun `parseArgs recognises both help spellings`() {
        assertTrue(parseArgs(arrayOf("--help")).help)
        assertTrue(parseArgs(arrayOf("-h")).help)
    }

    @Test
    fun `parseArgs takes the last value when a flag is repeated`() {
        assertEquals("/second", parseArgs(arrayOf("--config", "/first", "--config", "/second")).configPath)
    }

    @Test
    fun `parseArgs rejects an unknown option`() {
        val failure = assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--nope")) }
        assertEquals("Unknown option: --nope (try --help)", failure.message)
    }

    @Test
    fun `parseArgs rejects a bare positional`() {
        val failure = assertFailsWith<IllegalStateException> { parseArgs(arrayOf("pods.yaml")) }
        assertEquals("Unexpected argument: pods.yaml (try --help)", failure.message)
    }

    @Test
    fun `parseArgs rejects a value flag at the end of argv`() {
        val failure = assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--whisper-url")) }
        assertEquals("--whisper-url needs a value (try --help)", failure.message)
    }

    @Test
    fun `parseArgs rejects a value flag followed by another flag`() {
        val failure = assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--config", "--verbose")) }
        assertEquals("--config needs a value (try --help)", failure.message)
    }

    @Test
    fun `recover orphan flags are absent unless given`() {
        assertNull(parseArgs(arrayOf()).recoverOrphans)
        assertNull(parseArgs(arrayOf()).orphanRecoveryLimit)
        assertEquals(true, parseArgs(arrayOf("--recover-orphans")).recoverOrphans)
        assertEquals(false, parseArgs(arrayOf("--no-recover-orphans")).recoverOrphans)
    }

    @Test
    fun `orphan limit reads a non-negative number`() {
        assertEquals(25, parseArgs(arrayOf("--orphan-limit", "25")).orphanRecoveryLimit)
        assertEquals(0, parseArgs(arrayOf("--orphan-limit", "0")).orphanRecoveryLimit)
    }

    @Test
    fun `orphan limit rejects a missing or non-numeric value`() {
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--orphan-limit")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--orphan-limit", "lots")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--orphan-limit", "-1")) }
    }

    @Test
    fun `dump flags are absent unless given, and dump limit defaults to 10`() {
        assertNull(parseArgs(arrayOf()).dumpFeedMarkup)
        assertNull(parseArgs(arrayOf()).dumpAudioChapters)
        assertNull(parseArgs(arrayOf()).dumpAudioChaptersJson)
        assertEquals(10, parseArgs(arrayOf()).dumpLimit)
        assertEquals("https://example.com/feed", parseArgs(arrayOf("--dump-feed-markup", "https://example.com/feed")).dumpFeedMarkup)
        assertEquals("/data", parseArgs(arrayOf("--dump-audio-chapters", "/data")).dumpAudioChapters)
        assertEquals("/data", parseArgs(arrayOf("--dump-audio-chapters-json", "/data")).dumpAudioChaptersJson)
    }

    @Test
    fun `dump limit reads a non-negative number, 0 included`() {
        assertEquals(25, parseArgs(arrayOf("--dump-limit", "25")).dumpLimit)
        assertEquals(0, parseArgs(arrayOf("--dump-limit", "0")).dumpLimit)
    }

    @Test
    fun `dump limit rejects a missing or non-numeric value`() {
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--dump-limit")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--dump-limit", "lots")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--dump-limit", "-1")) }
    }

    @Test
    fun `re-transcription targets are repeatable and switch the run mode`() {
        val args =
            parseArgs(
                arrayOf(
                    "--retranscribe",
                    "Show/2024-01-01-abcd1234-a",
                    "--retranscribe",
                    "Show/2024-01-02-beefcafe-b",
                    "--retranscribe-id",
                    "abcd1234",
                    "--retranscribe-limit",
                    "5",
                ),
            )

        assertEquals(
            listOf("Show/2024-01-01-abcd1234-a", "Show/2024-01-02-beefcafe-b"),
            args.retranscribePaths,
        )
        assertEquals(listOf("abcd1234"), args.retranscribeIds)
        assertEquals(5, args.retranscribeLimit)
        assertTrue(args.isRetranscribe)
    }

    @Test
    fun `a run with no re-transcription target follows the feeds`() {
        assertFalse(parseArgs(arrayOf("--verbose")).isRetranscribe)
        // A limit on its own says nothing about what to redo.
        assertFalse(parseArgs(arrayOf("--retranscribe-limit", "5")).isRetranscribe)
        assertTrue(parseArgs(arrayOf("--retranscribe-flagged")).isRetranscribe)
    }

    @Test
    fun `quality retry is tri-state so pods yaml can still decide`() {
        assertNull(parseArgs(arrayOf()).qualityRetry)
        assertEquals(true, parseArgs(arrayOf("--quality-retry")).qualityRetry)
        assertEquals(false, parseArgs(arrayOf("--no-quality-retry")).qualityRetry)
    }

    @Test
    fun `force is off unless asked for`() {
        assertFalse(parseArgs(arrayOf("--retranscribe-id", "abcd1234")).retranscribeForce)
        assertTrue(
            parseArgs(arrayOf("--retranscribe-id", "abcd1234", "--retranscribe-force")).retranscribeForce,
        )
    }

    /**
     * The flagged scan runs at scale and must never make the corpus worse, so
     * the combination is refused rather than quietly applying to the named half.
     */
    @Test
    fun `force cannot be combined with the flagged scan`() {
        val failure =
            assertFailsWith<IllegalStateException> {
                parseArgs(arrayOf("--retranscribe-flagged", "--retranscribe-force"))
            }
        assertTrue(failure.message!!.contains("--retranscribe-flagged"), failure.message!!)

        // Including when a named target is present too: which half it applied to
        // would be invisible.
        assertFailsWith<IllegalStateException> {
            parseArgs(arrayOf("--retranscribe", "Show/ep", "--retranscribe-flagged", "--retranscribe-force"))
        }
    }

    /** isRetranscribe ignores it, so the run would quietly follow the feeds instead. */
    @Test
    fun `force on its own is refused rather than falling through to a feed run`() {
        val failure = assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--retranscribe-force")) }
        assertTrue(failure.message!!.contains("--retranscribe-force"), failure.message!!)
    }

    @Test
    fun `a list file is a re-transcription target that force can apply to`() {
        val args = parseArgs(arrayOf("--retranscribe-list", "todo.txt", "--retranscribe-force"))

        assertEquals("todo.txt", args.retranscribeList)
        assertTrue(args.isRetranscribe)
        assertTrue(args.retranscribeForce)
    }

    @Test
    fun `diarize needs targets and has no decode to force`() {
        assertTrue(parseArgs(arrayOf("--diarize", "--retranscribe-list", "episodes.txt")).diarize)
        assertFalse(parseArgs(arrayOf("--retranscribe-id", "abcd1234")).diarize)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--diarize")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--diarize", "--retranscribe-id", "abcd1234", "--retranscribe-force")) }
    }

    @Test
    fun `diarize alone refuses a limit on the flagged scan, which would select the same episodes every run`() {
        assertFailsWith<IllegalStateException> {
            parseArgs(arrayOf("--diarize", "--retranscribe-flagged", "--retranscribe-limit", "50"))
        }
        assertTrue(parseArgs(arrayOf("--diarize", "--retranscribe-flagged")).diarize)
        assertTrue(parseArgs(arrayOf("--diarize", "--retime", "--retranscribe-flagged", "--retranscribe-limit", "50")).diarize)
    }

    @Test
    fun `retime needs targets and has no decode to force`() {
        assertTrue(parseArgs(arrayOf("--retime", "--retranscribe-id", "abcd1234")).retime)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--retime")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--retime", "--retranscribe-id", "abcd1234", "--retranscribe-force")) }
    }

    @Test
    fun `list-defects only reads`() {
        assertTrue(parseArgs(arrayOf("--list-defects")).listDefects)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--list-defects", "--retranscribe-id", "abcd1234")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--list-defects", "--verify-pairs")) }
    }

    @Test
    fun `find-recurring-audio names where it writes, and runs on its own`() {
        val args = parseArgs(arrayOf("--find-recurring-audio", "Shite Talk", "--recurring-audio-out", "/tmp/out"))
        assertEquals("Shite Talk", args.findRecurringAudio)
        assertEquals("/tmp/out", args.recurringAudioOut)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--find-recurring-audio", "Shite Talk")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--recurring-audio-out", "/tmp/out")) }
        assertFailsWith<IllegalStateException> {
            parseArgs(arrayOf("--find-recurring-audio", "x", "--recurring-audio-out", "/tmp/out", "--retranscribe-id", "abcd1234"))
        }
        assertFailsWith<IllegalStateException> {
            parseArgs(arrayOf("--find-recurring-audio", "x", "--recurring-audio-out", "/tmp/out", "--list-defects"))
        }
    }

    @Test
    fun `add-recurring-audio writes, so a dry run is refused`() {
        assertEquals("labels.tsv", parseArgs(arrayOf("--add-recurring-audio", "labels.tsv")).addRecurringAudio)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--add-recurring-audio", "labels.tsv", "--dry-run")) }
    }

    @Test
    fun `add-voices writes and runs on its own`() {
        assertEquals("labels.tsv", parseArgs(arrayOf("--add-voices", "labels.tsv")).addVoices)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--add-voices", "labels.tsv", "--dry-run")) }
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--add-voices", "labels.tsv", "--retranscribe-id", "abcd1234")) }
    }

    @Test
    fun `name-speakers needs targets and has no decode to force`() {
        assertTrue(parseArgs(arrayOf("--name-speakers", "--retranscribe-list", "episodes.txt")).nameSpeakers)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--name-speakers")) }
        assertFailsWith<IllegalStateException> {
            parseArgs(
                arrayOf("--name-speakers", "--retranscribe-id", "abcd1234", "--retranscribe-force"),
            )
        }
        assertFailsWith<IllegalStateException> {
            parseArgs(
                arrayOf("--name-speakers", "--retranscribe-flagged", "--retranscribe-limit", "50"),
            )
        }
    }

    @Test
    fun `verify-pairs is its own run`() {
        assertTrue(parseArgs(arrayOf("--verify-pairs")).verifyPairs)
        assertFailsWith<IllegalStateException> { parseArgs(arrayOf("--verify-pairs", "--retranscribe-id", "abcd1234")) }
    }

    @Test
    fun `the whisper model is a free-text label`() {
        assertEquals("ggml-large-v3", parseArgs(arrayOf("--whisper-model", "ggml-large-v3")).whisperModel)
    }

    @Test
    fun `a dump wins over every other flag`() {
        assertEquals(
            DumpCommand.FeedMarkup("http://feed", 3),
            parseArgs(arrayOf("--dump-feed-markup", "http://feed", "--dump-limit", "3", "--verify-pairs")).toInvocation().command,
        )
        assertEquals(
            DumpCommand.AudioChapters("/data", 10, json = true),
            parseArgs(arrayOf("--dump-audio-chapters-json", "/data")).toInvocation().command,
        )
    }

    @Test
    fun `targeted flags become one command by what it does`() {
        val targets = Targets(ids = listOf("abcd1234"))
        val command = { flags: Array<String> ->
            parseArgs(arrayOf("--retranscribe-id", "abcd1234") + flags).toInvocation().command
        }

        assertEquals(TargetedCommand.Retranscribe(targets, force = true), command(arrayOf("--retranscribe-force")))
        assertEquals(TargetedCommand.Retime(targets, diarize = true), command(arrayOf("--retime", "--diarize")))
        assertEquals(TargetedCommand.Diarize(targets), command(arrayOf("--diarize")))
        assertEquals(TargetedCommand.NameSpeakers(targets), command(arrayOf("--name-speakers")))
    }

    @Test
    fun `config flags become overrides and no flags mean a normal run`() {
        val invocation = parseArgs(arrayOf("--config", "/pods.yaml", "--no-recover-orphans", "--dry-run")).toInvocation()

        assertEquals(PipelineCommand.Run, invocation.command)
        assertEquals(ConfigOverrides(configPath = "/pods.yaml", recoverOrphans = false, dryRun = true), invocation.overrides)
    }
}
