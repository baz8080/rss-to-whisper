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

    def query(self, sql, *values, db_path=None):
        with contextlib.closing(sqlite3.connect(db_path or self.db_path)) as conn:
            return conn.execute(sql, values).fetchall()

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
        # FTS5's own check that the index matches the table it shadows.
        self.query("INSERT INTO episodes_fts(episodes_fts) VALUES('integrity-check')")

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


if __name__ == "__main__":
    unittest.main()
