package com.rsstowhisper.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.rsstowhisper.AppConfig
import com.rsstowhisper.PodcastConfig
import com.rsstowhisper.audio.Id3Builder
import com.rsstowhisper.escapeFilename
import org.jdom2.Element
import org.jdom2.Namespace
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PodcastPipelineRunTest {
    @Test
    fun `run returns false when the data dir is missing`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, _, feedSvc) =
            buildPipeline(
                tempDir.resolve("not-created"),
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
            )

        assertFalse(pipeline.run())
        assertTrue(feedSvc.requestedUrls.isEmpty())
    }

    /**
     * The feed path writes the sidecar before transcript.json, so a crash
     * between the two leaves a sidecar with no transcript. The decode that
     * redoes the episode must not adopt it -- it describes a decode that was
     * thrown away, and the sidecar addresses cues by position.
     */
    @Test
    fun `a decode with no word timestamps clears a sidecar an earlier crash left behind`(
        @TempDir tempDir: Path,
    ) {
        val podcasts = listOf(PodcastConfig(name = "Show", url = "https://feed"))
        val (first, _, _) = buildPipeline(tempDir, podcasts, makeFeed(makeEntry("My Episode")))
        first.run()

        val episodeDir = Files.list(tempDir.resolve("Show")).use { it.toList() }.single()
        assertTrue(Files.exists(episodeDir.resolve("words.jsonl.gz")))
        Files.delete(episodeDir.resolve("transcript.json"))

        val (second, _, _) = buildPipeline(tempDir, podcasts, makeFeed(makeEntry("My Episode")), vtt = WORDLESS_JSON)
        second.run()

        assertTrue(Files.exists(episodeDir.resolve("transcript.json")))
        assertFalse(Files.exists(episodeDir.resolve("words.jsonl.gz")))
    }

    /**
     * writeWords swallows its exception, so without the check the run would go
     * on to write transcript.json and mark done an episode that will never get
     * its sidecar -- which is what writing words first exists to prevent.
     * Blocked by putting a directory where the staged sidecar has to go.
     */
    @Test
    fun `an episode whose sidecar cannot be written is left for the next run`(
        @TempDir tempDir: Path,
    ) {
        val podcasts = listOf(PodcastConfig(name = "Show", url = "https://feed"))
        val (blocked, _, _) =
            buildPipeline(
                tempDir,
                podcasts,
                makeFeed(makeEntry("My Episode")),
                onTranscribe = { audio -> Files.createDirectory(audio.parent.resolve(stagedWordsName())) },
            )
        blocked.run()

        val episodeDir = Files.list(tempDir.resolve("Show")).use { it.toList() }.single()
        assertFalse(Files.exists(episodeDir.resolve("transcript.json")))

        Files.deleteIfExists(episodeDir.resolve(stagedWordsName()))
        val (retry, _, _) = buildPipeline(tempDir, podcasts, makeFeed(makeEntry("My Episode")))
        retry.run()

        assertTrue(Files.exists(episodeDir.resolve("transcript.json")))
        assertTrue(Files.exists(episodeDir.resolve("words.jsonl.gz")))
    }

    @Test
    fun `run returns true when there is nothing to do`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, _, _) = buildPipeline(tempDir, emptyList(), makeFeed())

        assertTrue(pipeline.run())
    }

    @Test
    fun `run transcribes episode and writes json output`(
        @TempDir tempDir: Path,
    ) {
        val feed = makeFeed(makeEntry("My Episode"))
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
            )

        pipeline.run()

        val podcastDir = tempDir.resolve("Show")
        assertTrue(Files.isDirectory(podcastDir))
        val episodeDir = Files.list(podcastDir).use { it.toList() }.single()
        assertTrue(Files.exists(episodeDir.resolve("transcript.json")))
        assertTrue(Files.exists(episodeDir.resolve("audio.mp3"))) // mp3 retained
        assertFalse(Files.exists(episodeDir.resolve("audio.wav"))) // no wav produced
        assertEquals(1, txSvc.calls.size)
        assertEquals(
            "audio.mp3",
            txSvc.calls
                .single()
                .fileName
                .toString(),
        )

        val json = Files.readString(episodeDir.resolve("transcript.json"))
        assertTrue(json.contains("\"episode_title\""))
        assertTrue(json.contains("My Episode"))
        // The audio is beside the transcript; the path is not stored in it.
        assertFalse(json.contains("audio.mp3"))
    }

    /**
     * Regression: the download skip-check tests audio.mp3, but the old pipeline
     * deleted the mp3 and kept a wav, so the file it looked for never survived.
     * Re-transcribing an episode re-downloaded audio already on disk.
     */
    @Test
    fun `run does not re-download when the mp3 is already on disk`(
        @TempDir tempDir: Path,
    ) {
        val entry = makeEntry("My Episode")
        val (pipeline, txSvc, feedSvc) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(entry),
            )

        val episodeDir =
            Files.createDirectories(
                tempDir.resolve("Show").resolve(escapeFilename(EpisodeMetadata.getEpisodeDirName(entry))),
            )
        Files.writeString(episodeDir.resolve("audio.mp3"), "already-downloaded")

        pipeline.run()

        assertTrue(feedSvc.downloads.isEmpty())
        assertEquals(1, txSvc.calls.size)
        assertEquals("already-downloaded", Files.readString(episodeDir.resolve("audio.mp3")))
        assertTrue(Files.exists(episodeDir.resolve("transcript.json")))
    }

    @Test
    fun `run deletes a stale wav left behind by the old ffmpeg pipeline`(
        @TempDir tempDir: Path,
    ) {
        val entry = makeEntry("My Episode")
        val (pipeline, _, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(entry),
            )

        val episodeDir =
            Files.createDirectories(
                tempDir.resolve("Show").resolve(escapeFilename(EpisodeMetadata.getEpisodeDirName(entry))),
            )
        Files.writeString(episodeDir.resolve("audio.wav"), "stale-wav-bytes")

        pipeline.run()

        assertFalse(Files.exists(episodeDir.resolve("audio.wav")))
        assertTrue(Files.exists(episodeDir.resolve("audio.mp3")))
        assertTrue(Files.exists(episodeDir.resolve("transcript.json")))
    }

    @Test
    fun `run skips entries whose title matches excludes case-insensitively`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("Bonus: Patreon Only"),
                makeEntry("Episode 42: Real Content"),
            )
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(
                    PodcastConfig(
                        name = "Show",
                        url = "https://feed",
                        excludes = listOf("PATREON"),
                    ),
                ),
                feed,
            )

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
        val episodes = Files.list(tempDir.resolve("Show")).use { it.toList() }
        assertEquals(1, episodes.size)
        assertTrue(episodes[0].fileName.toString().contains("Real-Content"))
    }

    @Test
    fun `run skips entries matching the global keyword list on whole words only`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("Season 3, Trailer"),
                makeEntry("Curb Cuts (Repeat)"),
                makeEntry("Jack the Ripper [From the Archives]"),
                makeEntry("Another Repeater Found"),
                makeEntry("Inside the Archives"),
            )
        val (pipeline, txSvc, _) =
            buildPipeline(tempDir, listOf(PodcastConfig(name = "Show", url = "https://feed")), feed)

        pipeline.run()

        assertEquals(2, txSvc.calls.size)
        val kept = Files.list(tempDir.resolve("Show")).use { it.toList() }.map { it.fileName.toString() }
        assertTrue(kept.any { it.contains("Repeater") })
        assertTrue(kept.any { it.contains("Inside-the-Archives") })
    }

    @Test
    fun `run skips entries under the minimum duration but keeps ones with no duration`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("Short Promo", durationSeconds = 90),
                makeEntry("Real Episode", durationSeconds = 1800),
                makeEntry("Unknown Length"),
            )
        val (pipeline, txSvc, _) =
            buildPipeline(tempDir, listOf(PodcastConfig(name = "Show", url = "https://feed")), feed)

        pipeline.run()

        assertEquals(2, txSvc.calls.size)
        val kept = Files.list(tempDir.resolve("Show")).use { it.toList() }.map { it.fileName.toString() }
        assertFalse(kept.any { it.contains("Short-Promo") })
    }

    @Test
    fun `run lets a podcast override the global minimum duration`(
        @TempDir tempDir: Path,
    ) {
        val feed = makeFeed(makeEntry("Quick Answer", durationSeconds = 90))
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed", minEpisodeDurationSeconds = 0)),
                feed,
            )

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
    }

    @Test
    fun `run continues past isolated transcribed episodes and transcribes gaps`(
        @TempDir tempDir: Path,
    ) {
        val newEntry = makeEntry("New Episode", audioUrl = "https://cdn/new.mp3")
        val oldEntry = makeEntry("Old Episode", audioUrl = "https://cdn/old.mp3")
        val feed = makeFeed(newEntry, oldEntry)

        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
                skipAfterConsecutive = 2,
            )

        val podcastDir = Files.createDirectories(tempDir.resolve("Show"))
        val newEpisodeDir =
            Files.createDirectories(
                podcastDir.resolve(escapeFilename(EpisodeMetadata.getEpisodeDirName(newEntry))),
            )
        Files.writeString(newEpisodeDir.resolve("transcript.json"), "{}")

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
        val oldDir = podcastDir.resolve(escapeFilename(EpisodeMetadata.getEpisodeDirName(oldEntry)))
        assertTrue(Files.exists(oldDir.resolve("transcript.json")))
    }

    @Test
    fun `run skips remainder of feed after threshold consecutive transcribed`(
        @TempDir tempDir: Path,
    ) {
        val e1 = makeEntry("Ep One")
        val e2 = makeEntry("Ep Two")
        val e3 = makeEntry("Ep Three")
        val e4 = makeEntry("Ep Four")
        val feed = makeFeed(e1, e2, e3, e4)

        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
                skipAfterConsecutive = 3,
            )

        val podcastDir = Files.createDirectories(tempDir.resolve("Show"))
        for (entry in listOf(e1, e2, e3)) {
            val episodeDir =
                Files.createDirectories(
                    podcastDir.resolve(escapeFilename(EpisodeMetadata.getEpisodeDirName(entry))),
                )
            Files.writeString(episodeDir.resolve("transcript.json"), "{}")
        }

        pipeline.run()

        assertEquals(0, txSvc.calls.size)
        val fourthDir = podcastDir.resolve(escapeFilename(EpisodeMetadata.getEpisodeDirName(e4)))
        assertFalse(Files.exists(fourthDir))
    }

    @Test
    fun `run does not transcribe an episode whose download failed`(
        @TempDir tempDir: Path,
    ) {
        val feed = makeFeed(makeEntry("Unfetchable"))
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
                feedService = FakeFeedService(mapOf("https://feed" to feed), downloadFails = { true }),
            )

        pipeline.run()

        assertEquals(0, txSvc.calls.size)
        val episodeDirs = Files.list(tempDir.resolve("Show")).use { it.toList() }
        // The directory is created by the download attempt itself, so this has something to assert on.
        assertEquals(1, episodeDirs.size)
        assertFalse(episodeDirs.any { Files.exists(it.resolve("transcript.json")) })
    }

    @Test
    fun `run continues past podcasts whose feed fails to fetch`(
        @TempDir tempDir: Path,
    ) {
        val feeds = FakeFeedService(mapOf("https://down" to null, "https://feed" to makeFeed(makeEntry("One"))))
        val (pipeline, transcriber, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Broken", url = "https://down"), PodcastConfig(name = "Show", url = "https://feed")),
                feed = null,
                feedService = feeds,
            )

        assertTrue(pipeline.run())

        assertEquals(listOf("https://down", "https://feed"), feeds.requestedUrls)
        assertEquals(1, transcriber.calls.size)
    }

    @Test
    fun `run returns false when no feed can be fetched`(
        @TempDir tempDir: Path,
    ) {
        val podcasts = listOf(PodcastConfig(name = "Broken", url = "https://feed"))
        val (pipeline, _, _) = buildPipeline(tempDir, podcasts, feed = null)
        val (dryRun, _, _) = buildPipeline(tempDir, podcasts, feed = null, dryRun = true)

        assertFalse(pipeline.run())
        assertFalse(dryRun.run())
    }

    @Test
    fun `run skips entries without audio enclosure but processes siblings`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("No Audio", audioUrl = null),
                makeEntry("Has Audio"),
            )
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
            )

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
        val episodeDirs = Files.list(tempDir.resolve("Show")).use { it.toList() }
        assertEquals(1, episodeDirs.size)
        assertTrue(episodeDirs[0].fileName.toString().contains("Has-Audio"))
        assertTrue(Files.exists(episodeDirs[0].resolve("transcript.json")))
    }

    @Test
    fun `run skips entries with null title`(
        @TempDir tempDir: Path,
    ) {
        val feed = makeFeed(makeEntry(title = null), makeEntry("Good"))
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
            )

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
    }

    @Test
    fun `run bails out early when data directory is not writable`(
        @TempDir tempDir: Path,
    ) {
        val missing = tempDir.resolve("does-not-exist")
        val config =
            AppConfig(
                dataDirectory = missing.toAbsolutePath().toString(),
                whisperServerUrl = FAKE_SERVER_URL,
                podcasts = listOf(PodcastConfig(name = "Show", url = "https://feed")),
            )
        val feedSvc = FakeFeedService(mapOf("https://feed" to makeFeed(makeEntry("E"))))
        val txSvc = FakeTranscriber(FAKE_SERVER_URL, listOf(MINIMAL_VTT))
        val pipeline =
            PodcastPipeline(
                config = config,
                feedService = feedSvc,
                transcriber = txSvc,
            )

        pipeline.run()

        assertEquals(0, txSvc.calls.size)
        assertTrue(feedSvc.requestedUrls.isEmpty())
    }

    @Test
    fun `run produces transcript json with expected fields and content`(
        @TempDir tempDir: Path,
    ) {
        val vtt =
            whisperJson(
                Triple(0.0, 1.5, "First sentence."),
                Triple(1.5, 3.0, "Second sentence."),
            )
        val feed = makeFeed(makeEntry("Episode"))
        val (pipeline, _, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed", collections = listOf("tech"))),
                feed,
                vtt = vtt,
            )

        pipeline.run()

        val episodeDir = Files.list(tempDir.resolve("Show")).use { it.toList() }.single()
        val json = Files.readString(episodeDir.resolve("transcript.json"))
        assertTrue(json.contains("First sentence."))
        assertTrue(json.contains("Second sentence."))
        assertTrue(json.contains("\"podcast_collections\""))
        assertTrue(json.contains("tech"))
        // The key is the directory the file sits in; storing it only let the two drift.
        assertFalse(json.contains("\"episode_relative_audio_path\""))
    }

    /**
     * The one test that fails if either signal is not wired into the run: both default to
     * nothing when unread, so a unit test on the builder alone would still pass.
     */
    @Test
    fun `run captures the audio's chapters and the entry's libsyn ad markers`(
        @TempDir tempDir: Path,
    ) {
        val libsyn = Namespace.getNamespace("libsyn", "https://rss.libsyn.com/ns.xml")
        val entry =
            makeEntry("Episode").apply {
                foreignMarkup =
                    mutableListOf(
                        Element("ad-markers", libsyn).apply {
                            addContent(
                                Element("ad-marker", libsyn).apply {
                                    setAttribute("type", "pre")
                                    setAttribute("count", "2")
                                },
                            )
                            addContent(
                                Element("ad-marker", libsyn).apply {
                                    setAttribute("type", "mid")
                                    setAttribute("count", "1")
                                    setAttribute("timestamp", "1244")
                                },
                            )
                        },
                    )
            }
        val tag = Id3Builder.tag(3, listOf(Id3Builder.chap("ch1", 0, 92_000, "Advertisement", 3)))
        val (pipeline, _, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(entry),
                audioBytes = tag + ByteArray(2048) { 0x55 },
            )

        pipeline.run()

        val episodeDir = Files.list(tempDir.resolve("Show")).use { it.toList() }.single()
        val json = ObjectMapper().readTree(Files.readString(episodeDir.resolve("transcript.json")))

        val chapters = json["episode_chapters"]
        assertEquals(1, chapters.size())
        assertEquals(0.0, chapters[0]["start_s"].asDouble())
        assertEquals(92.0, chapters[0]["end_s"].asDouble())
        assertEquals("Advertisement", chapters[0]["title"].asText())

        val markers = json["episode_ad_markers"]
        assertEquals(2, markers.size())
        assertTrue(markers[0]["timestamp_publisher_s"].isNull, "a pre-roll carries no timestamp")
        assertEquals(1244.0, markers[1]["timestamp_publisher_s"].asDouble())
    }

    @Test
    fun `run downloads the next episode while the current one is decoding`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("Ep One", audioUrl = "https://cdn/one.mp3"),
                makeEntry("Ep Two", audioUrl = "https://cdn/two.mp3"),
                makeEntry("Ep Three", audioUrl = "https://cdn/three.mp3"),
            )
        val feedSvc = FakeFeedService(mapOf("https://feed" to feed))
        val downloadedDuringFirstDecode = mutableListOf<String>()
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
                feedService = feedSvc,
                onTranscribe = { audioPath ->
                    if (audioPath.parent.fileName
                            .toString()
                            .contains("Ep-One")
                    ) {
                        // The prefetch runs on its own thread, so give it a moment to be recorded.
                        awaitDownloads(feedSvc, 2)
                        downloadedDuringFirstDecode += synchronized(feedSvc.downloads) { feedSvc.downloads.map { it.first } }
                    }
                },
            )

        pipeline.run()

        assertEquals(listOf("https://cdn/one.mp3", "https://cdn/two.mp3"), downloadedDuringFirstDecode)
        assertEquals(3, txSvc.calls.size)
        assertEquals(3, feedSvc.downloads.size)
        val episodeDirs = Files.list(tempDir.resolve("Show")).use { it.toList() }
        assertEquals(3, episodeDirs.count { Files.exists(it.resolve("transcript.json")) })
    }

    /**
     * A feed that lists one guid twice used to be deduped by the first entry creating its
     * directory before the second was examined. Deciding before downloading removed that.
     */
    @Test
    fun `run transcribes an episode once when the feed lists its guid twice`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("Ep Twelve", guid = "https://example.com/guid/twelve"),
                makeEntry("Ep Twelve (fixed audio)", guid = "https://example.com/guid/twelve"),
            )
        val (pipeline, txSvc, feedSvc) =
            buildPipeline(tempDir, listOf(PodcastConfig(name = "Show", url = "https://feed")), feed)

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
        assertEquals(1, feedSvc.downloads.size)
        val episodeDirs = Files.list(tempDir.resolve("Show")).use { it.toList() }
        assertEquals(1, episodeDirs.size)
        assertTrue(Files.exists(episodeDirs.single().resolve("transcript.json")))
    }

    @Test
    fun `run skips an episode whose prefetched download failed and continues`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("Ep One", audioUrl = "https://cdn/one.mp3"),
                makeEntry("Ep Two", audioUrl = "https://cdn/two.mp3"),
                makeEntry("Ep Three", audioUrl = "https://cdn/three.mp3"),
            )
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
                feedService =
                    FakeFeedService(
                        mapOf("https://feed" to feed),
                        downloadFails = { url -> url.endsWith("two.mp3") },
                    ),
            )

        pipeline.run()

        val decoded = txSvc.calls.map { it.parent.fileName.toString() }
        assertEquals(2, decoded.size)
        assertTrue(decoded.any { it.contains("Ep-One") })
        assertTrue(decoded.any { it.contains("Ep-Three") })
    }

    @Test
    fun `run attempts every episode even when the transcriber fails on all of them`(
        @TempDir tempDir: Path,
    ) {
        val feed =
            makeFeed(
                makeEntry("Ep One", audioUrl = "https://cdn/one.mp3"),
                makeEntry("Ep Two", audioUrl = "https://cdn/two.mp3"),
                makeEntry("Ep Three", audioUrl = "https://cdn/three.mp3"),
            )
        val (pipeline, txSvc, feedSvc) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                feed,
                transcriberFails = { throw IllegalStateException("whisper is down") },
            )

        // False because nothing decoded, but only after every episode was tried.
        assertFalse(pipeline.run())

        assertEquals(3, txSvc.calls.size)
        assertEquals(3, feedSvc.downloads.size)
        val episodeDirs = Files.list(tempDir.resolve("Show")).use { it.toList() }
        assertFalse(episodeDirs.any { Files.exists(it.resolve("transcript.json")) })
    }

    private fun awaitDownloads(
        feedSvc: FakeFeedService,
        count: Int,
    ) {
        val deadline = System.currentTimeMillis() + 5_000
        while (feedSvc.downloads.size < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertEquals(count, feedSvc.downloads.size, "timed out waiting for $count downloads")
    }

    @Test
    fun `a podcast language overrides the top-level default`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed", language = "fr")),
                makeFeed(makeEntry("My Episode")),
                language = "de",
            )

        pipeline.run()

        assertEquals(listOf("fr"), txSvc.languages)
    }

    @Test
    fun `a podcast without a language falls back to the top-level one`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                language = "de",
            )

        pipeline.run()

        assertEquals(listOf("de"), txSvc.languages)
    }

    // ---------- quality gate ----------

    /** Identical cues repeated: the loop the gate exists to catch. */
    private fun loopingJson(): String =
        whisperJson(*(0 until 20).map { Triple(it * 3.0, it * 3.0 + 3.0, "And that is the thing about it, really.") }.toTypedArray())

    /** Looping AND unpunctuated: two flags, where [loopingJson] trips one. */
    private fun twoFlagJson(): String =
        whisperJson(*(0 until 20).map { Triple(it * 3.0, it * 3.0 + 3.0, "and that is the thing about it really") }.toTypedArray())

    private fun healthyJson(): String =
        whisperJson(
            Triple(0.0, 3.0, "So that is where the story begins, and it gets stranger."),
            Triple(3.0, 6.0, "We looked at the data again, carefully, and found something odd."),
        )

    @Test
    fun `a flagged transcript is decoded once more and the better one is kept`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(loopingJson(), healthyJson()),
            )

        pipeline.run()

        assertEquals(2, txSvc.calls.size, "expected exactly one retry")
        val json = transcriptJson(tempDir)
        assertTrue(
            "We looked at the data again" in json["episode_transcript"].toString(),
            "the retry's transcript should have been the one written",
        )
        @Suppress("UNCHECKED_CAST")
        val quality = json["episode_quality"] as Map<String, Any?>
        assertEquals(emptyList<String>(), quality["flags"])
    }

    @Test
    fun `decoding without history retries a flagged decode with it`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(twoFlagJson(), healthyJson()),
                decodeWithoutHistory = true,
            )

        pipeline.run()

        assertEquals(listOf(false, true), txSvc.conditioned)
        @Suppress("UNCHECKED_CAST")
        val run = transcriptJson(tempDir)["whisper_run"] as Map<String, Any?>
        assertEquals("true", (run["request"] as Map<*, *>)["carry_initial_prompt"])
    }

    @Test
    fun `decoding without history keeps a clean first decode`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(healthyJson()),
                decodeWithoutHistory = true,
            )

        pipeline.run()

        assertEquals(listOf(false), txSvc.conditioned)
        @Suppress("UNCHECKED_CAST")
        val run = transcriptJson(tempDir)["whisper_run"] as Map<String, Any?>
        assertEquals("0", (run["request"] as Map<*, *>)["max_context"])
    }

    @Test
    fun `--no-quality-retry keeps the first decode and makes one call`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(loopingJson(), healthyJson()),
                qualityRetry = false,
            )

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
        @Suppress("UNCHECKED_CAST")
        val quality = transcriptJson(tempDir)["episode_quality"] as Map<String, Any?>
        assertEquals(listOf("repetition-loop"), quality["flags"])
    }

    @Test
    fun `a healthy transcript is not decoded twice`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(healthyJson()),
            )

        pipeline.run()

        assertEquals(1, txSvc.calls.size)
    }

    @Test
    fun `a transcript flagged twice is written anyway with its flags recorded`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(loopingJson(), loopingJson()),
            )

        pipeline.run()

        assertEquals(2, txSvc.calls.size)
        @Suppress("UNCHECKED_CAST")
        val quality = transcriptJson(tempDir)["episode_quality"] as Map<String, Any?>
        assertEquals(listOf("repetition-loop"), quality["flags"])
    }

    /**
     * A retry that comes back with nothing must not replace a real transcript.
     * Before no-speech was a flag, the empty decode scored clean and won on flag
     * count, and the episode ended up with no transcript.json at all.
     */
    @Test
    fun `an empty retry does not discard the first decode`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(loopingJson(), """{"task":"transcribe","segments":[]}"""),
            )

        pipeline.run()

        assertEquals(2, txSvc.calls.size)
        val json = transcriptJson(tempDir)
        assertTrue(
            "And that is the thing about it" in json["episode_transcript"].toString(),
            "the flagged first decode should have been kept and written",
        )
        @Suppress("UNCHECKED_CAST")
        val quality = json["episode_quality"] as Map<String, Any?>
        assertEquals(listOf("repetition-loop"), quality["flags"])
    }

    /**
     * The punctuation tie-break saves the one-flag case above, because an empty
     * decode has no punctuation either. It cannot save this one: two flags lose
     * to the empty decode's one on count, before punctuation is ever consulted.
     */
    @Test
    fun `an empty retry does not discard a first decode that scored worse still`(
        @TempDir tempDir: Path,
    ) {
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("My Episode")),
                vtts = listOf(twoFlagJson(), """{"task":"transcribe","segments":[]}"""),
            )

        pipeline.run()

        assertEquals(2, txSvc.calls.size)
        val json = transcriptJson(tempDir)
        assertTrue(
            "and that is the thing about it" in json["episode_transcript"].toString(),
            "the worse first decode should still have been kept and written",
        )
        @Suppress("UNCHECKED_CAST")
        val quality = json["episode_quality"] as Map<String, Any?>
        assertEquals(listOf("unpunctuated", "repetition-loop"), quality["flags"])
    }

    private fun transcriptJson(dataDir: Path): Map<String, Any?> {
        val episodeDir = Files.list(dataDir.resolve("Show")).use { it.toList() }.single()
        @Suppress("UNCHECKED_CAST")
        return com.fasterxml.jackson.databind
            .ObjectMapper()
            .readValue(Files.readString(episodeDir.resolve("transcript.json")), Map::class.java) as Map<String, Any?>
    }

    @Test
    fun `a server that misplaces word times stops a feed run at the first episode`(
        @TempDir tempDir: Path,
    ) {
        val vadServer =
            """{"segments":[{"start":0.0,"end":1.0,"text":" Hello.","words":[""" +
                """{"word":" Hello.","start":50.0,"end":51.0,"probability":0.9}]}]}"""
        val (pipeline, txSvc, _) =
            buildPipeline(
                tempDir,
                listOf(PodcastConfig(name = "Show", url = "https://feed")),
                makeFeed(makeEntry("One"), makeEntry("Two")),
                vtt = vadServer,
            )

        assertFalse(pipeline.run())
        assertEquals(1, txSvc.calls.size)
    }
}
