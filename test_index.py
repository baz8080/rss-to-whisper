import contextlib
import hashlib
import io
import json
import os
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import index


def vtt(text):
    return f"WEBVTT\n\n00:00:00.000 --> 00:00:02.000\n{text}\n"


class IndexTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.data_dir = Path(folder.name) / "data"
        self.data_dir.mkdir()
        self.db_path = self.data_dir / "podcasts.db"

    def write_episode(self, name, text, **fields):
        folder = self.data_dir / "Show" / name
        folder.mkdir(parents=True, exist_ok=True)
        record = {"podcast_title": "Show", "episode_transcript": vtt(text), **fields}
        (folder / "transcript.json").write_text(json.dumps(record))
        return folder

    def write_speakers(self, folder):
        turns = {"audio_sha256": "abc", "audio_bytes": 1, "turns": [[0.0, 1.5, 0], [1.5, 2.0, 1]]}
        prints = json.dumps({"audio_sha256": "abc", "audio_bytes": 1, "voices": {}})
        names = {
            "audio_sha256": "abc",
            "prints_sha256": hashlib.sha256(prints.encode()).hexdigest(),
            "names": {
                "0": {"name": "Host Name", "similarity": 0.9},
                "1": {"name": "ad:Sponsor", "similarity": 0.8},
            },
        }
        (folder / "speaker-turns.json").write_text(json.dumps(turns))
        (folder / "voice-prints.json").write_text(prints)
        (folder / "speaker-names.json").write_text(json.dumps(names))

    def run_index(self, *options):
        output = io.StringIO()
        with (
            mock.patch("sys.argv", ["index.py", str(self.data_dir), *options]),
            contextlib.redirect_stdout(output),
            contextlib.redirect_stderr(output),
        ):
            index.main()
        return output.getvalue()

    def refused_run(self, *options):
        with self.assertRaises(SystemExit) as stopped, contextlib.redirect_stderr(io.StringIO()):
            self.run_index(*options)
        self.assertEqual(stopped.exception.code, 1)

    def query(self, sql, *values, db_path=None):
        with contextlib.closing(sqlite3.connect(db_path or self.db_path)) as conn:
            return conn.execute(sql, values).fetchall()

    def assert_search_index_matches_its_table(self):
        # FTS5's own check. Only with rank 1 does it compare the index with the episodes table.
        self.query("INSERT INTO episodes_fts(episodes_fts, rank) VALUES('integrity-check', 1)")

    def search(self, words):
        return [
            title for (title,) in self.query("SELECT episode_title FROM episodes_fts WHERE episodes_fts MATCH ?", words)
        ]

    def test_indexes_an_episode_and_skips_one_without_an_id(self):
        self.write_episode("ep1", "kotlin coroutines.", _id="ep1", episode_title="Kotlin episode")
        self.write_episode("ep2", "should be skipped.", episode_title="Missing id")

        self.run_index()

        self.assertEqual(
            self.query("SELECT id, episode_relative_audio_path FROM episodes"), [("ep1", "Show/ep1/audio.mp3")]
        )
        self.assertEqual(self.search("coroutines"), ["Kotlin episode"])

    def test_second_run_reads_nothing(self):
        self.write_episode("ep1", "kotlin coroutines.", _id="ep1")
        self.write_episode("ep2", "should be skipped.")
        self.run_index()

        with mock.patch("index.read_episode") as read_episode:
            output = self.run_index()

        self.assertIn("none changed", output)
        read_episode.assert_not_called()

    def test_stale_audio_path_is_corrected_without_rereading_its_transcript(self):
        self.write_episode("ep1", "kotlin coroutines.", _id="ep1")
        skipped = self.write_episode("ep2", "should be skipped.")
        self.run_index()
        with contextlib.closing(sqlite3.connect(self.db_path)) as conn, conn:
            conn.execute("UPDATE episodes SET episode_relative_audio_path = 'Stale/ep/audio.mp3'")

        os.utime(skipped / "transcript.json", (1, 1))
        self.run_index()

        self.assertEqual(self.query("SELECT episode_relative_audio_path FROM episodes"), [("Show/ep1/audio.mp3",)])

    def test_edited_transcript_replaces_its_old_words(self):
        self.write_episode("ep1", "kotlin coroutines.", _id="ep1", episode_title="Kotlin episode")
        self.run_index()

        self.write_episode("ep1", "kotlin flows instead.", _id="ep1", episode_title="Kotlin episode")
        output = self.run_index()

        self.assertIn("0 new, 1 changed, 0 removed", output)
        self.assertEqual(self.search("flows"), ["Kotlin episode"])
        self.assertEqual(self.search("coroutines"), [])
        self.assert_search_index_matches_its_table()

    def test_few_changes_among_many_episodes_update_the_search_index_row_by_row(self):
        for number in range(20):
            self.write_episode(f"ep{number:02}", f"episode {number} text.", _id=f"ep{number:02}", episode_title="Old")
        self.run_index()

        self.write_episode("ep00", "kotlin flows instead.", _id="ep00", episode_title="Edited")
        (self.data_dir / "Show" / "ep01" / "transcript.json").unlink()
        self.write_episode("ep20", "a new episode.", _id="ep20", episode_title="Added")
        output = self.run_index()

        self.assertIn("1 new, 1 changed, 1 removed", output)
        self.assertNotIn("Rebuilding the FTS index", output)
        self.assertEqual(self.search("flows"), ["Edited"])
        self.assertEqual(self.search("new"), ["Added"])
        # ep00 no longer says "episode", ep01 is gone and ep20 is new.
        self.assertEqual(len(self.search("episode")), 20 - 2 + 1)
        self.assert_search_index_matches_its_table()

    def test_speaker_names_reach_the_row_until_the_prints_change(self):
        folder = self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.run_index()
        self.write_speakers(folder)

        self.assertIn("1 with changed speakers", self.run_index())
        [(speakers, turns)] = self.query("SELECT episode_speakers, episode_speaker_turns FROM episodes")
        self.assertEqual(json.loads(speakers), ["Host Name"])
        self.assertEqual(json.loads(turns)["names"], {"0": "Host Name", "1": "ad:Sponsor"})

        with (folder / "voice-prints.json").open("a") as prints:
            prints.write(" \n")
        self.run_index()
        self.assertEqual(self.query("SELECT episode_speakers, episode_speaker_turns FROM episodes"), [(None, None)])

    def index_and_assert_speakers_are_left_out(self):
        self.write_episode("ep2", "kotlin channels.", _id="ep2")

        self.run_index()

        self.assertEqual(
            self.query("SELECT id, episode_speakers, episode_speaker_turns FROM episodes ORDER BY id"),
            [("ep1", None, None), ("ep2", None, None)],
        )
        self.assertIn("none changed", self.run_index())

    def test_speaker_file_nested_too_deeply_leaves_the_speakers_out(self):
        folder = self.write_episode("ep1", "kotlin flows.", _id="ep1")
        for filename in index.SPEAKER_FILENAMES:
            with self.subTest(filename):
                self.write_speakers(folder)
                (folder / filename).write_text("[" * 1_000_000)
                self.index_and_assert_speakers_are_left_out()

    def test_turn_time_too_big_for_a_float_leaves_the_speakers_out(self):
        folder = self.write_episode("ep1", "kotlin flows.", _id="ep1")
        too_big = 10**400
        odd_turns = {
            "end of a named speaker": [0.0, too_big, 0],
            "start of a named speaker": [-too_big, 1.5, 0],
            "end of an ad": [0.0, too_big, 1],
        }
        for case, odd_turn in odd_turns.items():
            with self.subTest(case):
                self.write_speakers(folder)
                turns_path = folder / "speaker-turns.json"
                record = json.loads(turns_path.read_text())
                record["turns"].append(odd_turn)
                turns_path.write_text(json.dumps(record))
                self.index_and_assert_speakers_are_left_out()

    def test_odd_speaker_file_does_not_stop_an_incremental_run(self):
        folder = self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.write_speakers(folder)
        self.run_index()
        (folder / "speaker-names.json").write_text("[" * 1_000_000)

        self.index_and_assert_speakers_are_left_out()

    def rename_host(self, folder, name):
        names_path = folder / "speaker-names.json"
        names = json.loads(names_path.read_text())
        names["names"]["0"]["name"] = name
        names_path.write_text(json.dumps(names))

    def test_speaker_file_that_cannot_be_read_keeps_the_stored_names_and_is_read_next_run(self):
        folder = self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.write_speakers(folder)
        self.run_index()
        self.rename_host(folder, "Another Host")

        with mock.patch("index.read_json_file", side_effect=index.SpeakerFileUnreadable("Could not read it")):
            output = self.run_index()

        self.assertIn("Could not read it; its speakers are looked at again next run", output)
        self.assertEqual(self.query("SELECT episode_speakers FROM episodes"), [('["Host Name"]',)])
        self.run_index()
        self.assertEqual(self.query("SELECT episode_speakers FROM episodes"), [('["Another Host"]',)])

    def test_edited_transcript_whose_speaker_file_cannot_be_read_keeps_the_stored_names(self):
        folder = self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.write_speakers(folder)
        self.run_index()
        self.write_episode("ep1", "kotlin flows, edited at greater length.", _id="ep1", episode_title="Edited")
        self.rename_host(folder, "Another Host")

        with mock.patch("index.read_json_file", side_effect=index.SpeakerFileUnreadable("Could not read it")):
            output = self.run_index()

        self.assertIn("Could not read it; its speakers are looked at again next run", output)
        self.assertEqual(
            self.query("SELECT episode_title, episode_speakers FROM episodes"), [("Edited", '["Host Name"]')]
        )
        self.run_index()
        self.assertEqual(self.query("SELECT episode_speakers FROM episodes"), [('["Another Host"]',)])

    def test_row_from_before_change_tracking_brings_a_full_rebuild(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.write_episode("ep2", "kotlin channels.", _id="ep2")
        self.run_index()
        with contextlib.closing(sqlite3.connect(self.db_path)) as conn, conn:
            conn.execute("UPDATE episodes SET source_path = NULL WHERE id = 'ep2'")

        output = self.run_index()

        self.assertIn("Some rows predate change tracking; building it in full", output)
        self.assertEqual(
            self.query("SELECT source_path FROM episodes ORDER BY id"),
            [("Show/ep1/transcript.json",), ("Show/ep2/transcript.json",)],
        )

    def test_incremental_and_full_runs_agree(self):
        self.write_speakers(self.write_episode("ep1", "kotlin flows.", _id="ep1"))
        removed = self.write_episode("ep2", "gone soon.", _id="ep2")
        self.run_index()
        self.write_episode("ep3", "third episode text.", _id="ep3")
        (removed / "transcript.json").unlink()
        self.run_index()

        rebuilt = self.data_dir / "rebuilt.db"
        self.run_index("--db", str(rebuilt), "--full")

        columns = ",".join(column for column in index.COLUMNS if column != "source_mtime")
        rows = f"SELECT {columns} FROM episodes ORDER BY id"
        self.assertEqual([row[0] for row in self.query(rows)], ["ep1", "ep3"])
        self.assertEqual(self.query(rows), self.query(rows, db_path=rebuilt))

    def test_new_episode_sharing_an_id_renumbers_the_others_as_a_rebuild_would(self):
        self.write_episode("ep-b", "second copy.", _id="shared")
        self.write_episode("ep-c", "third copy.", _id="shared")
        self.run_index()
        self.write_episode("ep-a", "first copy.", _id="shared")
        self.run_index()

        rebuilt = self.data_dir / "rebuilt.db"
        self.run_index("--db", str(rebuilt), "--full")

        ids_by_path = "SELECT source_path, id FROM episodes ORDER BY source_path"
        self.assertEqual(
            self.query(ids_by_path),
            [
                ("Show/ep-a/transcript.json", "shared"),
                ("Show/ep-b/transcript.json", "shared-2"),
                ("Show/ep-c/transcript.json", "shared-3"),
            ],
        )
        self.assertEqual(self.query(ids_by_path), self.query(ids_by_path, db_path=rebuilt))

    def test_empty_data_directory_exits_1(self):
        self.refused_run()

    def test_transcripts_without_ids_exit_1(self):
        self.write_episode("ep1", "no id.")
        self.refused_run()

    def test_run_that_would_remove_every_episode_exits_1_and_keeps_them(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.run_index()
        self.write_episode("ep1", "", _id="ep1", episode_transcript=None)

        self.refused_run()

        self.assertEqual(self.query("SELECT id FROM episodes"), [("ep1",)])

    def test_run_that_replaces_every_episode_with_a_new_one_goes_ahead(self):
        folder = self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.run_index()
        folder.rename(folder.with_name("ep1-moved"))

        self.run_index()

        self.assertEqual(self.query("SELECT source_path FROM episodes"), [("Show/ep1-moved/transcript.json",)])

    def test_rebuild_that_cannot_read_a_transcript_exits_1_and_keeps_it(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.run_index()

        with mock.patch("index.read_episode", return_value=("unreadable", None)):
            self.refused_run("--full")

        self.assertEqual(self.search("flows"), [None])

    def index_and_assert_broken_episode_is_skipped(self, text_after_path):
        self.write_episode("ep1", "kotlin flows.", _id="ep1")

        output = self.run_index()

        broken_path = self.data_dir / "Show" / "broken" / "transcript.json"
        self.assertIn(f"WARNING: Skipping {broken_path}{text_after_path}", output)
        self.assertEqual(self.query("SELECT id FROM episodes"), [("ep1",)])
        self.assertIn("none changed", self.run_index())

    def test_transcript_that_is_not_utf8_is_skipped_and_the_rest_indexed(self):
        broken = self.write_episode("broken", "never read.", _id="broken")
        (broken / "transcript.json").write_bytes(b'{"_id": "broken", "episode_transcript": "\xff"}')

        self.index_and_assert_broken_episode_is_skipped(", it is not valid JSON: ")

    def test_transcript_nested_too_deeply_is_skipped_and_the_rest_indexed(self):
        broken = self.write_episode("broken", "never read.", _id="broken")
        (broken / "transcript.json").write_text("[" * 1_000_000)

        self.index_and_assert_broken_episode_is_skipped(", it is not valid JSON: ")

    def test_lone_surrogate_in_a_field_is_skipped_and_the_rest_indexed(self):
        self.write_episode("broken", "never indexed.", _id="broken", episode_title="a \ud800 b")

        self.index_and_assert_broken_episode_is_skipped(": episode_title has a broken character: ")

    def test_transcript_that_is_not_text_is_skipped_and_the_rest_indexed(self):
        self.write_episode("broken", "", _id="broken", episode_transcript=["a"])

        self.index_and_assert_broken_episode_is_skipped(": episode_transcript is not text")

    def test_integer_too_big_for_sqlite_is_skipped_and_the_rest_indexed(self):
        self.write_episode("broken", "never indexed.", _id="broken", episode_number=index.LARGEST_SQLITE_INTEGER + 1)

        self.index_and_assert_broken_episode_is_skipped(": episode_number is outside the range SQLite can store")

    def test_field_holding_an_object_is_skipped_and_the_rest_indexed(self):
        self.write_episode("broken", "never indexed.", _id="broken", episode_title={"text": "a"})

        self.index_and_assert_broken_episode_is_skipped(": episode_title should be text or a number")

    def test_largest_sqlite_integer_is_indexed(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1", episode_number=index.LARGEST_SQLITE_INTEGER)

        self.run_index()

        self.assertEqual(self.query("SELECT episode_number FROM episodes"), [(index.LARGEST_SQLITE_INTEGER,)])

    def test_unindexable_transcript_does_not_stop_an_incremental_run(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1")
        self.run_index()
        self.write_episode("broken", "never indexed.", _id="broken", episode_number=index.LARGEST_SQLITE_INTEGER + 1)
        self.write_episode("ep2", "kotlin channels.", _id="ep2")

        self.assertIn("episode_number is outside the range SQLite can store", self.run_index())

        self.assertEqual(self.query("SELECT id FROM episodes ORDER BY id"), [("ep1",), ("ep2",)])

    def test_changed_transcript_that_cannot_be_read_keeps_its_row_and_is_read_next_run(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1", episode_title="Old title")
        self.run_index()
        self.write_episode("ep1", "kotlin channels now.", _id="ep1", episode_title="New title")

        with mock.patch("index.read_episode", return_value=("unreadable", None)):
            output = self.run_index()

        self.assertIn("1 transcript could not be read and will be tried again next run", output)
        self.assertEqual(self.search("flows"), ["Old title"])

        self.run_index()
        self.assertEqual(self.search("channels"), ["New title"])

    def test_readers_keep_the_old_index_until_a_rebuild_is_whole(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1", episode_title="Old title")
        self.run_index()
        self.write_episode("ep1", "kotlin flows.", _id="ep1", episode_title="New title")

        found_during_rebuild = []
        real_print = print

        def search_then_print(*args, **options):
            found_during_rebuild.append(self.search("flows"))
            real_print(*args, **options)

        with mock.patch("index.print", search_then_print, create=True):
            self.run_index("--full")

        *before_commit, _, _ = found_during_rebuild
        self.assertEqual({title for titles in before_commit for title in titles}, {"Old title"})
        self.assertNotIn([], before_commit)
        self.assertEqual(self.search("flows"), ["New title"])

    def test_interrupted_rebuild_keeps_the_old_index(self):
        self.write_episode("ep1", "kotlin flows.", _id="ep1", episode_title="Old title")
        self.run_index()

        with mock.patch("index.SCHEMA_FTS", "not SQL"), self.assertRaises(sqlite3.OperationalError):
            self.run_index("--full")

        self.assertEqual(self.search("flows"), ["Old title"])


if __name__ == "__main__":
    unittest.main()
