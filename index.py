#!/usr/bin/env python3
"""Index podcast transcripts into a SQLite FTS5 database.

Usage:
    python3 index.py /path/to/data_directory [--db podcasts.db]

Walks the data directory for transcript.json files and inserts them into
a SQLite database with full-text search. Designed to run directly on the
machine hosting the files to avoid network filesystem overhead.
"""

import argparse
import hashlib
import json
import os
import re
import stat
import sys
import time
from typing import NamedTuple

try:
    import pysqlite3 as sqlite3
except ImportError:
    # Fall back to the stdlib module — fine anywhere its SQLite has FTS5
    # (checked at startup in main()).
    import sqlite3


SCHEMA_EPISODES = """
CREATE TABLE IF NOT EXISTS episodes (
    id TEXT PRIMARY KEY,
    podcast_title TEXT,
    podcast_link TEXT,
    podcast_language TEXT,
    podcast_copyright TEXT,
    podcast_author TEXT,
    podcast_image TEXT,
    podcast_type TEXT,
    podcast_collections TEXT,
    episode_title TEXT,
    episode_published_on TEXT,
    episode_audio_link TEXT,
    episode_web_link TEXT,
    episode_image TEXT,
    episode_summary TEXT,
    episode_subtitle TEXT,
    episode_authors TEXT,
    episode_number INTEGER,
    episode_season INTEGER,
    episode_type TEXT,
    episode_duration INTEGER,
    episode_transcript TEXT,
    episode_transcript_plain TEXT,
    episode_relative_audio_path TEXT,
    all_tags TEXT,
    audio_sha256 TEXT,
    episode_speakers TEXT,
    episode_speaker_turns TEXT,
    speakers_stamp TEXT,
    -- Where the row came from and what it looked like, so a re-index can tell
    -- which files it still has to read. source_id is the _id as written, before
    -- disambiguate_ids has had a chance to suffix it.
    source_path TEXT,
    source_mtime REAL,
    source_size INTEGER,
    source_id TEXT
)
"""

# The files walked but deliberately not indexed -- no _id, no transcript, or
# unreadable. Without them a skipped file looks new on every run, and gets
# opened again every time, which is the cost this is all here to avoid.
SCHEMA_SKIPPED = """
CREATE TABLE IF NOT EXISTS skipped_sources (
    source_path TEXT PRIMARY KEY,
    source_mtime REAL,
    source_size INTEGER
)
"""

# Written in the same transaction as the FTS rebuild. A database without it may have an
# empty FTS table, left when an older index.py was interrupted.
SCHEMA_META = """
CREATE TABLE IF NOT EXISTS index_meta (
    key TEXT PRIMARY KEY,
    value TEXT
)
"""

# FTS indexes episode_transcript_plain (VTT timing lines stripped) rather than
# episode_transcript (raw VTT), so searches never match on timestamps.
SCHEMA_FTS = """
CREATE VIRTUAL TABLE IF NOT EXISTS episodes_fts USING fts5(
    episode_title,
    episode_transcript_plain,
    podcast_title,
    all_tags,
    content='episodes',
    content_rowid='rowid'
)
"""

COLUMNS = (
    "id",
    "podcast_title",
    "podcast_link",
    "podcast_language",
    "podcast_copyright",
    "podcast_author",
    "podcast_image",
    "podcast_type",
    "podcast_collections",
    "episode_title",
    "episode_published_on",
    "episode_audio_link",
    "episode_web_link",
    "episode_image",
    "episode_summary",
    "episode_subtitle",
    "episode_authors",
    "episode_number",
    "episode_season",
    "episode_type",
    "episode_duration",
    "episode_transcript",
    "episode_transcript_plain",
    "episode_relative_audio_path",
    "all_tags",
    "audio_sha256",
    "episode_speakers",
    "episode_speaker_turns",
    "speakers_stamp",
    "source_path",
    "source_mtime",
    "source_size",
    "source_id",
)

# Built from COLUMNS rather than written out: an incremental run needs the same
# column list twice, and two hand-maintained lists is one more than can be kept
# in step.
INSERT_SQL = "INSERT OR REPLACE INTO episodes ({}) VALUES ({})".format(
    ", ".join(COLUMNS),
    ", ".join(":" + c for c in COLUMNS),
)

# By rowid, not by id: episodes_fts is an external-content table keyed on the
# rowid, and INSERT OR REPLACE would allocate a new one and strand the index.
UPDATE_SQL = "UPDATE episodes SET {} WHERE rowid = :rowid".format(
    ", ".join(f"{c} = :{c}" for c in COLUMNS),
)

# The columns episodes_fts indexes, in its own order.
FTS_COLUMNS = ("episode_title", "episode_transcript_plain", "podcast_title", "all_tags")

# Past this share of the corpus, one rebuild beats a delete and an insert per
# row -- and sidesteps any chance of the hand-maintained index drifting.
FTS_REBUILD_SHARE = 0.2


SPEAKER_COLUMNS = ("episode_speakers", "episode_speaker_turns", "speakers_stamp")

UPDATE_SPEAKERS_SQL = "UPDATE episodes SET {} WHERE rowid = :rowid".format(
    ", ".join(f"{c} = :{c}" for c in SPEAKER_COLUMNS),
)

TURNS_FILENAME = "speaker-turns.json"
PRINTS_FILENAME = "voice-prints.json"
NAMES_FILENAME = "speaker-names.json"
SPEAKER_FILENAMES = (TURNS_FILENAME, PRINTS_FILENAME, NAMES_FILENAME)

# The pipeline's prefix for a voice matched in every show: an ad read, not a person in the episode.
AD_PREFIX = "ad:"

# A stamp for a speaker file this run could not stat. It never equals a stored
# stamp, so the episode is looked at again next run rather than taken as unchanged.
UNKNOWN_STAMP = "unknown"

# Marks a re-read row whose speaker files could not be read: run_incremental
# keeps the row's stored speakers in its place.
UNREAD_SPEAKERS = {
    "episode_speakers": None,
    "episode_speaker_turns": None,
    "speakers_stamp": UNKNOWN_STAMP,
    "speakers_unread": True,
}


_VTT_TIMING_RE = re.compile(r"\d{2}:\d{2}:\d{2}\.\d{3} --> \d{2}:\d{2}:\d{2}\.\d{3}")


def strip_vtt(text):
    """Return plain text from a WebVTT string, suitable for FTS indexing."""
    words = []
    for line in text.splitlines():
        stripped = line.strip()
        if stripped and stripped != "WEBVTT" and not _VTT_TIMING_RE.match(stripped):
            words.append(stripped)
    return " ".join(words)


def join_list(value):
    """Join a list into a comma-separated string, or return None."""
    if not isinstance(value, list):
        return None
    return ", ".join(str(item) for item in value if item is not None)


def disambiguate_ids(records):
    """Give every record a unique `id`, warning about every clash.

    source_id is md5(guid)[:8], so two feed entries sharing a GUID -- which
    publishers do get wrong -- collapse into one row under INSERT OR REPLACE
    and the loser silently vanishes from search. Suffix the later ones instead
    so both stay reachable, ordered by audio path so the ids are stable across
    re-indexes.

    An incremental run passes the records it read alongside stubs for the files
    it did not, so a clash is resolved the same way whether or not the episode
    it lands on happened to change.
    """
    by_id = {}
    for record in records:
        record["id"] = record["source_id"]
        by_id.setdefault(record["source_id"], []).append(record)

    clashes = 0
    for episode_id, group in by_id.items():
        if len(group) == 1:
            continue
        clashes += 1
        # source_path breaks a tie the audio path cannot: both are NULL often
        # enough, and a stable sort would otherwise settle it on the order the
        # records happened to be assembled in, which differs between an
        # incremental run and a rebuild. The id is a URL.
        group.sort(key=lambda e: (e["episode_relative_audio_path"] or "", e["source_path"]))
        print(f"  WARNING: {len(group)} episodes share _id {episode_id}:", file=sys.stderr)
        for copy_number, record in enumerate(group, start=1):
            if copy_number > 1:
                record["id"] = f"{episode_id}-{copy_number}"
            print(f"    {record['id']}  {record['episode_relative_audio_path']}", file=sys.stderr)

    if clashes:
        print(f"  {clashes} duplicate _id group(s) disambiguated", file=sys.stderr)
    return records


def scan_sources(data_dir):
    """Map every transcript.json under the data directory to its stamp.

    Stats only. Reading these is the cost an incremental run exists to avoid,
    and on the corpus sizes in the README it is minutes of network I/O.

    Size as well as mtime: a filesystem whose timestamps are coarse can give a
    rewrite the same mtime as the write before it, and a transcript that was
    re-indexed in between would otherwise stay stale until the next --full.

    Returns the stamps alongside the paths whose state could not be
    established, and each transcript's speaker_stamp. A file that fails to stat
    has not been shown to be gone, and an incremental run that treated the two
    alike would drop its row on a share that blinked.
    """
    sources, unknown, speaker_stamps = {}, set(), {}

    for podcast_name in sorted(os.listdir(data_dir)):
        podcast_path = os.path.join(data_dir, podcast_name)
        try:
            episode_names = os.listdir(podcast_path)
        except (NotADirectoryError, FileNotFoundError):
            continue
        except OSError as error:
            print(f"  WARNING: Could not list {podcast_path}, leaving it as it was: {error}", file=sys.stderr)
            unknown.add(podcast_name + os.sep)
            continue

        for episode_name in episode_names:
            json_path = os.path.join(podcast_path, episode_name, "transcript.json")
            relative = os.path.relpath(json_path, data_dir)
            try:
                info = os.stat(json_path)
            except (NotADirectoryError, FileNotFoundError):
                continue
            except OSError as error:
                print(f"  WARNING: Could not stat {json_path}, leaving it as it was: {error}", file=sys.stderr)
                unknown.add(relative)
                continue
            if not stat.S_ISREG(info.st_mode):
                continue
            sources[relative] = (info.st_mtime, info.st_size)
            speaker_stamps[relative] = speaker_stamp(os.path.dirname(json_path))

    return sources, unknown, speaker_stamps


def speaker_stamp(episode_dir):
    """The speaker files' mtimes and sizes as one string, None when the episode has none.

    One listing, then a stat only for the files present: most episodes have
    none, and on a network share each stat is a round trip.
    """
    try:
        present = set(os.listdir(episode_dir)) & set(SPEAKER_FILENAMES)
    except (NotADirectoryError, FileNotFoundError):
        return None
    except OSError as error:
        print(f"  WARNING: Could not list {episode_dir}: {error}", file=sys.stderr)
        return UNKNOWN_STAMP
    if not present:
        return None
    stamps = []
    for filename in SPEAKER_FILENAMES:
        if filename not in present:
            stamps.append(None)
            continue
        try:
            info = os.stat(os.path.join(episode_dir, filename))
        except FileNotFoundError:
            stamps.append(None)
            continue
        except OSError as error:
            print(f"  WARNING: Could not stat {filename} in {episode_dir}: {error}", file=sys.stderr)
            return UNKNOWN_STAMP
        stamps.append([info.st_mtime, info.st_size])
    return json.dumps(stamps)


def is_unknown(source_path, unknown):
    """Whether this run failed to establish what is at this path."""
    if source_path in unknown:
        return True
    return any(source_path.startswith(p) for p in unknown if p.endswith(os.sep))


# The audio has the transcript's relative path, so it is derived rather than read:
# the field the pipeline used to store drifted from the file's own location
# (a missing id segment, a re-cased show slug, an accented directory), and old
# transcripts still carry whichever value they were written with.
AUDIO_BASENAME = "audio.mp3"


def audio_path(source_path):
    """Where the episode's audio is, relative to the data or audio directory."""
    return os.path.join(os.path.dirname(source_path), AUDIO_BASENAME)


class SpeakerFileUnreadable(Exception):
    pass


def read_json_file(path):
    """The parsed file and its bytes' SHA-256; None when it is missing or not a JSON object."""
    try:
        with open(path, "rb") as json_file:
            content = json_file.read()
    except FileNotFoundError:
        return None
    except OSError as error:
        raise SpeakerFileUnreadable(f"Could not read {path}: {error}") from error
    try:
        parsed = json.loads(content)
    except ValueError:
        return None
    if not isinstance(parsed, dict):
        return None
    return parsed, hashlib.sha256(content).hexdigest()


def models_of(record, payload_key):
    """What the pipeline keyed a turns or prints file on, besides the audio: the models that made it."""
    return {key: value for key, value in record.items() if key != payload_key}


def current_speakers(episode_dir, audio_sha256):
    """The turns and names, when the names were matched from these turns' prints; else None.

    The pipeline writes the three files at different times, and a re-diarized
    episode numbers its speakers afresh, so names from older prints would label
    the wrong voices. A transcript without an audio hash predates decodes
    recording one, and takes the turns as they are.
    """
    loaded = [read_json_file(os.path.join(episode_dir, filename)) for filename in SPEAKER_FILENAMES]
    if None in loaded:
        return None
    (turns_record, _), (prints_record, prints_sha256), (names_record, _) = loaded
    audio = turns_record.get("audio_sha256")
    if audio_sha256 is not None and audio != audio_sha256:
        return None
    if prints_record.get("audio_sha256") != audio or names_record.get("audio_sha256") != audio:
        return None
    if models_of(turns_record, "turns") != models_of(prints_record, "voices"):
        return None
    if names_record.get("prints_sha256") != prints_sha256:
        return None
    turns = turns_record.get("turns")
    names = names_record.get("names")
    if not isinstance(turns, list) or not isinstance(names, dict):
        return None
    return turns, names


def valid_turn(turn):
    if not isinstance(turn, list) or len(turn) != 3:
        return False
    start, end, speaker = turn
    times_are_numbers = all(isinstance(value, (int, float)) and not isinstance(value, bool) for value in (start, end))
    return times_are_numbers and isinstance(speaker, int) and not isinstance(speaker, bool) and end >= start


def speaker_columns(data_dir, source_path, audio_sha256, stamp):
    """The episode's speaker columns: who speaks, longest first, and each turn with the names by speaker number.

    None when a speaker file could not be read this time.
    """
    columns = {"episode_speakers": None, "episode_speaker_turns": None, "speakers_stamp": stamp}
    if stamp is None:
        return columns
    try:
        found = current_speakers(os.path.join(data_dir, os.path.dirname(source_path)), audio_sha256)
    except SpeakerFileUnreadable as error:
        print(f"  WARNING: {error}; its speakers are looked at again next run", file=sys.stderr)
        return None
    if found is None:
        return columns
    turns, names = found
    turns = [turn for turn in turns if valid_turn(turn)]
    names = {
        speaker: entry["name"]
        for speaker, entry in names.items()
        if isinstance(entry, dict) and isinstance(entry.get("name"), str)
    }
    talk = {}
    for start, end, speaker in turns:
        name = names.get(str(speaker))
        if name is not None and not name.startswith(AD_PREFIX):
            talk[name] = talk.get(name, 0.0) + end - start
    speakers = sorted(talk, key=lambda name: (-talk[name], name))
    columns["episode_speakers"] = json.dumps(speakers)
    columns["episode_speaker_turns"] = json.dumps({"names": names, "turns": turns}, separators=(",", ":"))
    return columns


def episode_row(data_dir, source_path, stamp, speakers_stamp, episode):
    """The database columns for one parsed transcript.json. It must have an id and a transcript."""
    transcript = episode["episode_transcript"]
    whisper_run = episode.get("whisper_run")
    audio_sha256 = whisper_run.get("audio_sha256") if isinstance(whisper_run, dict) else None

    return {
        "podcast_title": episode.get("podcast_title"),
        "podcast_link": episode.get("podcast_link"),
        "podcast_language": episode.get("podcast_language"),
        "podcast_copyright": episode.get("podcast_copyright"),
        "podcast_author": episode.get("podcast_author"),
        "podcast_image": episode.get("podcast_image"),
        "podcast_type": episode.get("podcast_type"),
        "podcast_collections": join_list(episode.get("podcast_collections")),
        "episode_title": episode.get("episode_title"),
        "episode_published_on": episode.get("episode_published_on"),
        "episode_audio_link": episode.get("episode_audio_link"),
        "episode_web_link": episode.get("episode_web_link"),
        "episode_image": episode.get("episode_image"),
        "episode_summary": episode.get("episode_summary"),
        "episode_subtitle": episode.get("episode_subtitle"),
        "episode_authors": join_list(episode.get("episode_authors")),
        "episode_number": episode.get("episode_number"),
        "episode_season": episode.get("episode_season"),
        "episode_type": episode.get("episode_type"),
        "episode_duration": episode.get("episode_duration"),
        "episode_transcript": transcript,
        "episode_transcript_plain": strip_vtt(transcript),
        "episode_relative_audio_path": audio_path(source_path),
        "all_tags": join_list(episode.get("all_tags")),
        "audio_sha256": audio_sha256,
        **(speaker_columns(data_dir, source_path, audio_sha256, speakers_stamp) or UNREAD_SPEAKERS),
        "source_path": source_path,
        "source_mtime": stamp[0],
        "source_size": stamp[1],
        "source_id": episode["_id"],
    }


def read_episode(data_dir, source_path, stamp, speakers_stamp=None):
    """The row a transcript.json becomes, paired with how it went.

    ("error", None) is a file that could not be read this time, which is not
    the same as one that cannot be indexed: a share that blinks must not cost
    an episode its row, and must not be remembered as skipped either, or it
    would never be looked at again.
    """
    json_path = os.path.join(data_dir, source_path)
    try:
        with open(json_path, encoding="utf-8") as json_file:
            episode = json.load(json_file)
    except OSError as error:
        print(f"  WARNING: Could not read {json_path}, leaving it as it was: {error}", file=sys.stderr)
        return "error", None
    # A byte that is not UTF-8 raises a ValueError that is not a JSONDecodeError.
    except ValueError as error:
        print(f"  WARNING: Skipping {json_path}, it is not valid JSON: {error}", file=sys.stderr)
        return "skip", None

    if not isinstance(episode, dict):
        print(f"  WARNING: Skipping {json_path}: it is not a JSON object", file=sys.stderr)
        return "skip", None

    if not episode.get("episode_transcript"):
        return "skip", None

    if not episode.get("_id"):
        print(f"  WARNING: Skipping {json_path}: missing _id", file=sys.stderr)
        return "skip", None

    return "ok", episode_row(data_dir, source_path, stamp, speakers_stamp, episode)


def fts_values(conn, rowid):
    """What episodes_fts holds for a row, which is what deleting it needs."""
    return conn.execute(f"SELECT {', '.join(FTS_COLUMNS)} FROM episodes WHERE rowid = ?", (rowid,)).fetchone()


def fts_delete(conn, rowid, values):
    conn.execute(
        "INSERT INTO episodes_fts(episodes_fts, rowid, {}) VALUES('delete', ?, ?, ?, ?, ?)".format(
            ", ".join(FTS_COLUMNS)
        ),
        (rowid, *values),
    )


def fts_insert(conn, rowid, values):
    conn.execute(
        "INSERT INTO episodes_fts(rowid, {}) VALUES (?, ?, ?, ?, ?)".format(", ".join(FTS_COLUMNS)),
        (rowid, *values),
    )


def stored_speakers(conn, rowid):
    """A row's speaker columns as stored, with the stamp that has it read again next run."""
    speakers, turns = conn.execute(
        "SELECT episode_speakers, episode_speaker_turns FROM episodes WHERE rowid = ?", (rowid,)
    ).fetchone()
    return {"episode_speakers": speakers, "episode_speaker_turns": turns, "speakers_stamp": UNKNOWN_STAMP}


def indexed_count(conn):
    """How many episodes are already indexed, zero if there is no table yet."""
    if not conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name='episodes'").fetchone():
        return 0
    return conn.execute("SELECT count(*) FROM episodes").fetchone()[0]


def schema_problem(conn):
    """Why this database must be rebuilt rather than updated in place; None when it need not be."""
    tables = {row[0] for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    if not {"episodes", "episodes_fts", "skipped_sources", "index_meta"} <= tables:
        return "This database has no change tracking yet"
    built = conn.execute("SELECT value FROM index_meta WHERE key = 'fts_built'").fetchone()
    if built is None:
        return "This database has no change tracking yet"
    columns = {row[1] for row in conn.execute("PRAGMA table_info(episodes)")}
    if not {"source_path", "source_mtime", "source_size", "source_id"} <= columns:
        return "This database has no change tracking yet"
    if not {"audio_sha256", *SPEAKER_COLUMNS} <= columns:
        return "This database has no speaker columns yet"
    return None


def load_stored(conn):
    """What each indexed row remembers about the file it came from.

    None when any row predates the tracking columns: the rest of the corpus
    cannot be trusted to be up to date either, so the caller rebuilds.
    """
    stored = {}
    for rowid, source_path, episode_id, source_id, mtime, size, audio, audio_sha256, speakers_stamp in conn.execute(
        "SELECT rowid, source_path, id, source_id, source_mtime, source_size, episode_relative_audio_path,"
        " audio_sha256, speakers_stamp FROM episodes"
    ):
        if source_path is None:
            return None
        stored[source_path] = {
            "rowid": rowid,
            "id": episode_id,
            "source_id": source_id,
            "audio": audio,
            "stamp": (mtime, size),
            "audio_sha256": audio_sha256,
            "speakers_stamp": speakers_stamp,
        }
    return stored


def load_skipped(conn):
    """The files a previous run walked and could not index, with their stamps."""
    return {
        row[0]: (row[1], row[2])
        for row in conn.execute("SELECT source_path, source_mtime, source_size FROM skipped_sources")
    }


NOTHING_TO_INDEX = "Nothing to index; leaving the existing database untouched"


class NotIndexed(Exception):
    """Why the run left the database unchanged."""


class Changes(NamedTuple):
    """The paths a run has to deal with, grouped by reason."""

    gone: set
    fresh: set
    touched: set
    renamed: set


def find_changes(stored, skipped, sources, unknown, speaker_stamps):
    # Both tables together are what the last run knew about, and a file is only
    # worth opening again if it is new to both or has changed since.
    known = {path: row["stamp"] for path, row in stored.items()}
    known.update(skipped)

    touched = {path for path in set(sources) & set(known) if known[path] != sources[path]}
    return Changes(
        # A path this run could not stat has not been shown to be gone.
        gone={path for path in set(known) - set(sources) if not is_unknown(path, unknown)},
        fresh=set(sources) - set(known),
        touched=touched,
        # Naming speakers rewrites the speaker files and never the transcript, so
        # these rows only need their speaker columns read again.
        renamed={
            path
            for path in (set(sources) & set(stored)) - touched
            if speaker_stamps[path] not in (UNKNOWN_STAMP, stored[path]["speakers_stamp"])
        },
    )


def read_speaker_updates(data_dir, renamed, stored, speaker_stamps):
    speaker_updates = []
    for source_path in sorted(renamed):
        columns = speaker_columns(
            data_dir, source_path, stored[source_path]["audio_sha256"], speaker_stamps[source_path]
        )
        # Unreadable this time: the row keeps what it had, and its old stamp brings it back next run.
        if columns is not None:
            speaker_updates.append({**columns, "rowid": stored[source_path]["rowid"]})
    return speaker_updates


class EpisodesRead(NamedTuple):
    """Rows for the transcripts that were read, then the paths with nothing to index and the paths not read."""

    records: list
    unindexable: list
    unreadable: list


def read_episodes(data_dir, source_paths, sources, speaker_stamps):
    records, unindexable, unreadable = [], [], []
    for source_path in sorted(source_paths):
        status, record = read_episode(data_dir, source_path, sources[source_path], speaker_stamps[source_path])
        if status == "ok":
            records.append(record)
        elif status == "skip":
            unindexable.append(source_path)
        else:
            unreadable.append(source_path)
    return EpisodesRead(records, unindexable, unreadable)


def refuse_to_empty(stored, drop, records, db_path):
    # The same refusal a full rebuild makes when nothing is indexable, and
    # reachable here in a way it is not there: a restore that leaves every
    # transcript truncated but freshly stamped reads as the whole corpus going
    # unindexable at once, and this is the routine run, not the deliberate one.
    remaining = len(set(stored) - drop) + len([record for record in records if record["source_path"] not in stored])
    if stored and remaining == 0:
        # No remedy offered on purpose: a rebuild refuses this too, and deleting
        # the database and re-running leaves no tables at all when there is
        # nothing indexable to put in them. Far likelier that the corpus is
        # wrong than that it is meant to be empty.
        raise NotIndexed(
            f"Every indexed episode would be removed; leaving {db_path} as it is.\n"
            "Check the data directory is mounted and its transcripts are intact."
        )


def unread_row(source_path, stored_row):
    return {
        "source_path": source_path,
        "source_id": stored_row["source_id"],
        "episode_relative_audio_path": audio_path(source_path),
    }


def move_ids_aside(conn, stored, rows):
    # Every id that is about to move goes somewhere unique first: a clash
    # group gaining a member shuffles the suffixes, and two rows would
    # otherwise hold the same id for the moment between their updates.
    final_ids = {row["source_path"]: row["id"] for row in rows}
    for source_path, new_id in final_ids.items():
        row = stored.get(source_path)
        if row and row["id"] != new_id:
            conn.execute(
                "UPDATE episodes SET id = ? WHERE rowid = ?",
                (f"__reindexing__{row['rowid']}", row["rowid"]),
            )


def drop_rows(conn, stored, drop, bulk):
    for source_path in sorted(drop):
        rowid = stored[source_path]["rowid"]
        if not bulk:
            fts_delete(conn, rowid, fts_values(conn, rowid))
        conn.execute("DELETE FROM episodes WHERE rowid = ?", (rowid,))


def write_records(conn, stored, records, bulk):
    for record in records:
        row = stored.get(record["source_path"])
        if row:
            if not bulk:
                fts_delete(conn, row["rowid"], fts_values(conn, row["rowid"]))
            if record.get("speakers_unread"):
                record.update(stored_speakers(conn, row["rowid"]))
            conn.execute(UPDATE_SQL, {**record, "rowid": row["rowid"]})
            rowid = row["rowid"]
        else:
            rowid = conn.execute(INSERT_SQL, record).lastrowid
        if not bulk:
            fts_insert(conn, rowid, [record[column] for column in FTS_COLUMNS])


def update_unread_rows(conn, stored, stubs):
    # Only the id and the audio path move, and episodes_fts indexes neither,
    # so these rows need no more than the column writes. The audio path is
    # written even though the file was not re-read: rows indexed by an older
    # build hold whatever the pipeline stored, which is the value this
    # derives away from, and nothing else would ever correct them.
    for stub in stubs:
        row = stored[stub["source_path"]]
        if row["id"] != stub["id"]:
            conn.execute("UPDATE episodes SET id = ? WHERE rowid = ?", (stub["id"], row["rowid"]))
        if row["audio"] != stub["episode_relative_audio_path"]:
            conn.execute(
                "UPDATE episodes SET episode_relative_audio_path = ? WHERE rowid = ?",
                (stub["episode_relative_audio_path"], row["rowid"]),
            )


def update_skipped(conn, forget, unindexable, sources):
    for source_path in sorted(forget):
        conn.execute("DELETE FROM skipped_sources WHERE source_path = ?", (source_path,))
    for source_path in unindexable:
        conn.execute(
            "INSERT OR REPLACE INTO skipped_sources(source_path, source_mtime, source_size) VALUES (?, ?, ?)",
            (source_path, *sources[source_path]),
        )


def run_incremental(conn, data_dir, sources, unknown, speaker_stamps, db_path):
    """Bring the database up to date by reading only what changed.

    False when it cannot, and the caller should rebuild instead.
    """
    stored = load_stored(conn)
    if stored is None:
        return False
    skipped = load_skipped(conn)
    changes = find_changes(stored, skipped, sources, unknown, speaker_stamps)

    if not any(changes):
        print(f"Already up to date: {len(sources)} transcripts, none changed")
        return True

    print(f"{len(changes.fresh)} new, {len(changes.touched)} changed, {len(changes.gone)} removed")
    if changes.renamed:
        print(f"{len(changes.renamed)} with changed speakers")
    speaker_updates = read_speaker_updates(data_dir, changes.renamed, stored, speaker_stamps)
    # An unreadable file is left alone: no row dropped and no stamp written, so the next run tries it again.
    records, unindexable, unreadable = read_episodes(data_dir, changes.fresh | changes.touched, sources, speaker_stamps)

    # A file that can no longer be indexed would otherwise leave its old row behind for good.
    read = {record["source_path"] for record in records}
    drop = (changes.gone & set(stored)) | {path for path in unindexable if path in stored}
    forget = (changes.gone & set(skipped)) | (read & set(skipped))
    refuse_to_empty(stored, drop, records, db_path)

    # The files that are not being read still take part in deciding ids, so a
    # clash resolves the way a full rebuild would resolve it.
    stubs = [unread_row(path, stored[path]) for path in stored if path not in drop and path not in read]
    disambiguate_ids(records + stubs)

    affected = len(records) + len(drop)
    bulk = affected > len(stored) * FTS_REBUILD_SHARE
    if bulk:
        of_what = f" of {len(stored)}" if stored else ""
        print(f"  Rebuilding the FTS index: {affected}{of_what} rows are affected")

    with conn:
        move_ids_aside(conn, stored, records + stubs)
        drop_rows(conn, stored, drop, bulk)
        write_records(conn, stored, records, bulk)
        update_unread_rows(conn, stored, stubs)
        conn.executemany(UPDATE_SPEAKERS_SQL, speaker_updates)
        if bulk:
            conn.execute("INSERT INTO episodes_fts(episodes_fts) VALUES('rebuild')")
        update_skipped(conn, forget, unindexable, sources)

    print(f"Done: {conn.execute('SELECT count(*) FROM episodes').fetchone()[0]} episodes indexed")
    if unreadable:
        transcripts = "1 transcript" if len(unreadable) == 1 else f"{len(unreadable)} transcripts"
        print(f"{transcripts} could not be read and will be tried again next run")
    return True


def recreate_tables(conn, db_path):
    """Drop the old tables and create empty ones. build_fts makes episodes_fts once the rows are in."""
    # Use raw sqlite_master to drop FTS table safely - DROP TABLE on a
    # virtual table requires the module to be loaded, which may not be
    # available if the table was created with a different FTS version.
    fts_exists = conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name='episodes_fts'").fetchone()
    if fts_exists:
        try:
            conn.execute("DROP TABLE IF EXISTS episodes_fts")
        except sqlite3.OperationalError as error:
            # The existing episodes_fts was built by an FTS module this SQLite
            # cannot load (e.g. a legacy FTS4 table under an FTS5-only build),
            # so DROP TABLE cannot take it apart. Editing sqlite_master by hand
            # is not an option: the Python sqlite3 module refuses writes to it
            # even with PRAGMA writable_schema=ON (unlike the sqlite3 CLI), and
            # dropping only the shadow tables would leave a dangling schema
            # entry that breaks the CREATE VIRTUAL TABLE below. Rebuilding from
            # scratch is safe here -- the database is derived data, rebuilt in
            # full on every run.
            raise NotIndexed(
                f"Cannot drop the existing episodes_fts table: {error}\n"
                f"       Delete {db_path} and re-run to rebuild from scratch."
            ) from error
    conn.execute("DROP TABLE IF EXISTS episodes")
    conn.execute("DROP TABLE IF EXISTS skipped_sources")
    conn.execute("DROP TABLE IF EXISTS index_meta")
    conn.execute(SCHEMA_EPISODES)
    conn.execute(SCHEMA_SKIPPED)
    conn.execute(SCHEMA_META)


def insert_episodes(conn, episodes):
    t0 = time.time()
    print(f"Inserting {len(episodes)} episodes...")
    conn.executemany(INSERT_SQL, episodes)
    print(f"  Insert: {time.time() - t0:.1f}s")

    t0 = time.time()
    print("Creating indexes...")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_published ON episodes(episode_published_on DESC)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_podcast ON episodes(podcast_title)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_type ON episodes(episode_type)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_duration ON episodes(episode_duration)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_source ON episodes(source_path)")
    print(f"  Indexes: {time.time() - t0:.1f}s")


def build_fts(conn):
    # Build FTS index after all rows are in place - much faster than
    # inserting into FTS incrementally or rebuilding at the end.
    t0 = time.time()
    print("Building FTS index...")
    conn.execute(SCHEMA_FTS)
    conn.execute("INSERT INTO episodes_fts(episodes_fts) VALUES('rebuild')")
    conn.execute("INSERT OR REPLACE INTO index_meta(key, value) VALUES ('fts_built', '1')")
    print(f"  FTS build: {time.time() - t0:.1f}s")


def run_full(conn, data_dir, sources, unknown, speaker_stamps, db_path):
    """Rebuild both tables from every transcript.json."""
    # Collect before dropping anything. The rebuild below is destructive and
    # episodes_fts is only recreated at the very end, so bailing out after the
    # drops would leave a previously working database truncated and without its
    # FTS index -- and every episode can be skipped legitimately (e.g. none of
    # the transcript.json files carry an _id).
    episodes, unindexable, unreadable = read_episodes(
        data_dir, source_paths=sources, sources=sources, speaker_stamps=speaker_stamps
    )
    print(f"Found {len(episodes)} episodes to index")

    # A rebuild keeps only what it read, so anything it could not look at this
    # time is dropped -- and this is the path every database without the
    # tracking columns takes, which is every first run after this change. With
    # nothing yet indexed there is nothing to lose and the next run picks the
    # rest up; with rows already there, losing them is not recoverable.
    blind = sorted(set(unreadable) | unknown)
    if blind and indexed_count(conn):
        raise NotIndexed(
            f"{len(blind)} path(s) could not be read this time, and a rebuild keeps only\n"
            f"what it reads. Leaving {db_path} untouched; re-run when they are reachable.\n"
            + "".join(f"  {p}\n" for p in blind[:10])
        )
    disambiguate_ids(episodes)

    if not episodes:
        raise NotIndexed(NOTHING_TO_INDEX)

    # One transaction, so the web server searches the old index until the new one is whole.
    conn.execute("BEGIN IMMEDIATE")

    recreate_tables(conn, db_path)
    update_skipped(conn, forget=(), unindexable=unindexable, sources=sources)
    insert_episodes(conn, episodes)
    build_fts(conn)
    conn.commit()
    print("Done")


def update_index(conn, data_dir, db_path, full):
    """Index what changed, or everything when asked to or when the database needs it."""
    t0 = time.time()
    sources, unknown, speaker_stamps = scan_sources(data_dir)
    print(f"Found {len(sources)} transcripts in {time.time() - t0:.1f}s")

    # An unmounted share looks like an empty data folder. That must not delete every episode.
    if not sources:
        raise NotIndexed(NOTHING_TO_INDEX)

    if not full:
        problem = schema_problem(conn)
        if problem is None and run_incremental(conn, data_dir, sources, unknown, speaker_stamps, db_path):
            return
        print(f"{problem or 'Some rows predate change tracking'}; building it in full")

    run_full(conn, data_dir, sources, unknown, speaker_stamps, db_path)


def main():
    parser = argparse.ArgumentParser(description="Index podcast transcripts into SQLite FTS5")
    parser.add_argument("data_dir", help="Path to the podcast data directory")
    parser.add_argument("--db", default=None, help="Path to SQLite database (default: <data_dir>/podcasts.db)")
    parser.add_argument(
        "--full",
        action="store_true",
        help="Rebuild both tables from every transcript, instead of reading only what changed",
    )
    args = parser.parse_args()

    if not os.path.isdir(args.data_dir):
        print(f"ERROR: Data directory does not exist: {args.data_dir}", file=sys.stderr)
        sys.exit(1)

    db_path = args.db or os.path.join(args.data_dir, "podcasts.db")
    print(f"Data directory: {args.data_dir}")
    print(f"Database: {db_path}")

    conn = sqlite3.connect(db_path)

    try:
        conn.execute("CREATE VIRTUAL TABLE IF NOT EXISTS _fts5_check USING fts5(x)")
        conn.execute("DROP TABLE IF EXISTS _fts5_check")
    except sqlite3.OperationalError:
        print(
            "ERROR: This SQLite build has no FTS5 support. Install pysqlite3: pip install pysqlite3",
            file=sys.stderr,
        )
        conn.close()
        sys.exit(1)

    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute("PRAGMA foreign_keys=ON")

    try:
        update_index(conn, args.data_dir, db_path, args.full)
    except NotIndexed as error:
        print(f"ERROR: {error}", file=sys.stderr)
        sys.exit(1)
    finally:
        conn.close()


if __name__ == "__main__":
    main()
