#!/usr/bin/env python3
"""Index podcast transcripts into a SQLite FTS5 database.

Usage:
    python3 index.py /path/to/data_directory [--db podcasts.db]

Walks the data directory for transcript.json files and inserts them into
a SQLite database with full-text search. Designed to run directly on the
machine hosting the files to avoid network filesystem overhead.
"""

import argparse
import contextlib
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


SMALLEST_SQLITE_INTEGER = -(2**63)
LARGEST_SQLITE_INTEGER = 2**63 - 1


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
UNREADABLE_SPEAKERS = {
    "episode_speakers": None,
    "episode_speaker_turns": None,
    "speakers_stamp": UNKNOWN_STAMP,
    "speakers_unreadable": True,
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

    An incremental run passes the records it read alongside a row for each file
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


class FileStamp(NamedTuple):
    """What a later run compares to tell whether a file has changed since it was indexed."""

    mtime: float
    size: int


class Scan(NamedTuple):
    """What a walk of the data directory found. A path is a transcript.json's, under that directory."""

    file_stamps: dict
    # A folder that could not be listed ends in a separator.
    unreachable: set
    speakers_stamps: dict


def scan_sources(data_dir):
    """Map every transcript.json under the data directory to its stamp.

    Stats only. Reading these is the cost an incremental run exists to avoid,
    and on the corpus sizes in the README it is minutes of network I/O.

    Size as well as mtime: a filesystem whose timestamps are coarse can give a
    rewrite the same mtime as the write before it, and a transcript that was
    re-indexed in between would otherwise stay stale until the next --full.

    A file that fails to stat goes in `unreachable`: it has not been shown to be
    gone, and an incremental run that treated the two alike would drop its row
    on a share that blinked.
    """
    file_stamps, unreachable, speakers_stamps = {}, set(), {}

    for podcast_name in sorted(os.listdir(data_dir)):
        podcast_path = os.path.join(data_dir, podcast_name)
        try:
            episode_names = os.listdir(podcast_path)
        except (NotADirectoryError, FileNotFoundError):
            continue
        except OSError as error:
            print(f"  WARNING: Could not list {podcast_path}, leaving it as it was: {error}", file=sys.stderr)
            unreachable.add(podcast_name + os.sep)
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
                unreachable.add(relative)
                continue
            if not stat.S_ISREG(info.st_mode):
                continue
            file_stamps[relative] = FileStamp(info.st_mtime, info.st_size)
            speakers_stamps[relative] = speakers_stamp_of(os.path.dirname(json_path))

    return Scan(file_stamps, unreachable, speakers_stamps)


def speakers_stamp_of(episode_dir):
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


def is_unreachable(source_path, unreachable):
    """Whether this run failed to establish what is at this path."""
    if source_path in unreachable:
        return True
    return any(source_path.startswith(p) for p in unreachable if p.endswith(os.sep))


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
    # Very deep nesting raises a RecursionError.
    except (ValueError, RecursionError):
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


def times_fit_in_floats(turns):
    """Whether every start and end fits. Adding a bigger whole number to a float raises an OverflowError."""
    return all(abs(seconds) <= sys.float_info.max for start, end, _ in turns for seconds in (start, end))


def speaker_columns(data_dir, source_path, audio_sha256, speakers_stamp):
    """The episode's speaker columns: who speaks, longest first, and each turn with the names by speaker number.

    Raises SpeakerFileUnreadable when a speaker file could not be read this time.
    """
    columns = {"episode_speakers": None, "episode_speaker_turns": None, "speakers_stamp": speakers_stamp}
    if speakers_stamp is None:
        return columns
    found = current_speakers(os.path.join(data_dir, os.path.dirname(source_path)), audio_sha256)
    if found is None:
        return columns
    turns, names = found
    turns = [turn for turn in turns if valid_turn(turn)]
    # A time too big for a float means the file is broken, so none of its turns are used.
    if not times_fit_in_floats(turns):
        return columns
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


def warn_speakers_unreadable(error):
    print(f"  WARNING: {error}; its speakers are looked at again next run", file=sys.stderr)


def episode_row(data_dir, source_path, file_stamp, speakers_stamp, episode):
    """The database columns for one parsed transcript.json. It must have an id and a transcript."""
    transcript = episode["episode_transcript"]
    whisper_run = episode.get("whisper_run")
    audio_sha256 = whisper_run.get("audio_sha256") if isinstance(whisper_run, dict) else None
    try:
        speakers = speaker_columns(data_dir, source_path, audio_sha256, speakers_stamp)
    except SpeakerFileUnreadable as error:
        warn_speakers_unreadable(error)
        speakers = UNREADABLE_SPEAKERS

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
        **speakers,
        "source_path": source_path,
        "source_mtime": file_stamp.mtime,
        "source_size": file_stamp.size,
        "source_id": episode["_id"],
    }


def storage_problem(row):
    """Why SQLite can't store this row, or None if it can."""
    for column, value in row.items():
        if isinstance(value, str):
            # JSON can escape half of a surrogate pair, which has no UTF-8 form.
            try:
                value.encode()
            except UnicodeEncodeError as error:
                return f"{column} has a broken character: {error}"
        elif isinstance(value, int):
            if not SMALLEST_SQLITE_INTEGER <= value <= LARGEST_SQLITE_INTEGER:
                return f"{column} is outside the range SQLite can store"
        elif value is not None and not isinstance(value, float):
            return f"{column} should be text or a number"
    return None


def warn_and_skip(json_path, problem):
    print(f"  WARNING: Skipping {json_path}: {problem}", file=sys.stderr)
    return "unindexable", None


def read_episode(data_dir, source_path, file_stamp, speakers_stamp):
    """The row a transcript.json becomes, paired with how it went.

    ("unreadable", None) is a file that could not be read this time, which is not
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
        return "unreadable", None
    # A byte that is not UTF-8 raises a ValueError that is not a JSONDecodeError.
    # Very deep nesting raises a RecursionError.
    except (ValueError, RecursionError) as error:
        print(f"  WARNING: Skipping {json_path}, it is not valid JSON: {error}", file=sys.stderr)
        return "unindexable", None

    if not isinstance(episode, dict):
        return warn_and_skip(json_path, "it is not a JSON object")

    if not episode.get("episode_transcript"):
        return "unindexable", None

    if not isinstance(episode["episode_transcript"], str):
        return warn_and_skip(json_path, "episode_transcript is not text")

    if not episode.get("_id"):
        return warn_and_skip(json_path, "missing _id")

    row = episode_row(data_dir, source_path, file_stamp, speakers_stamp, episode)
    problem = storage_problem(row)
    if problem is not None:
        return warn_and_skip(json_path, problem)

    return "ok", row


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


def rebuild_reason(conn):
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
    # One such row means the others may be out of date too.
    if conn.execute("SELECT 1 FROM episodes WHERE source_path IS NULL LIMIT 1").fetchone():
        return "Some rows predate change tracking"
    return None


def load_stored(conn):
    """What each indexed row remembers about the file it came from."""
    stored = {}
    for rowid, source_path, episode_id, source_id, mtime, size, audio, audio_sha256, speakers_stamp in conn.execute(
        "SELECT rowid, source_path, id, source_id, source_mtime, source_size, episode_relative_audio_path,"
        " audio_sha256, speakers_stamp FROM episodes"
    ):
        stored[source_path] = {
            "rowid": rowid,
            "id": episode_id,
            "source_id": source_id,
            "audio": audio,
            "file_stamp": FileStamp(mtime, size),
            "audio_sha256": audio_sha256,
            "speakers_stamp": speakers_stamp,
        }
    return stored


def load_skipped(conn):
    """The files a previous run walked and could not index, with their stamps."""
    return {
        source_path: FileStamp(mtime, size)
        for source_path, mtime, size in conn.execute(
            "SELECT source_path, source_mtime, source_size FROM skipped_sources"
        )
    }


NOTHING_TO_INDEX = "Nothing to index; leaving the existing database untouched"


class NotIndexed(Exception):
    """Why the run left the database unchanged."""


class Changes(NamedTuple):
    """The paths a run has to deal with, grouped by reason."""

    removed: set
    new: set
    changed: set
    speakers_changed: set


def find_changes(stored, skipped, scan):
    # Both tables together are what the last run knew about, and a file is only
    # worth opening again if it is new to both or has changed since.
    known_stamps = {path: row["file_stamp"] for path, row in stored.items()}
    known_stamps.update(skipped)
    scanned_paths = set(scan.file_stamps)

    changed = {path for path in scanned_paths & set(known_stamps) if known_stamps[path] != scan.file_stamps[path]}
    return Changes(
        # A path this run could not stat has not been shown to be gone.
        removed={path for path in set(known_stamps) - scanned_paths if not is_unreachable(path, scan.unreachable)},
        new=scanned_paths - set(known_stamps),
        changed=changed,
        # Naming speakers rewrites the speaker files and never the transcript, so
        # these rows only need their speaker columns read again.
        speakers_changed={
            path
            for path in (scanned_paths & set(stored)) - changed
            if scan.speakers_stamps[path] not in (UNKNOWN_STAMP, stored[path]["speakers_stamp"])
        },
    )


def read_speaker_updates(data_dir, speakers_changed, stored, speakers_stamps):
    speaker_updates = []
    for source_path in sorted(speakers_changed):
        try:
            columns = speaker_columns(
                data_dir, source_path, stored[source_path]["audio_sha256"], speakers_stamps[source_path]
            )
        except SpeakerFileUnreadable as error:
            # The row keeps its old stamp, so the next run reads its speakers again.
            warn_speakers_unreadable(error)
            continue
        speaker_updates.append({**columns, "rowid": stored[source_path]["rowid"]})
    return speaker_updates


class EpisodesRead(NamedTuple):
    """Rows to index, paths with nothing to index, and paths that could not be read."""

    records: list
    unindexable: list
    unreadable: list


def read_episodes(data_dir, source_paths, scan):
    records, unindexable, unreadable = [], [], []
    for source_path in sorted(source_paths):
        status, record = read_episode(
            data_dir, source_path, scan.file_stamps[source_path], scan.speakers_stamps[source_path]
        )
        if status == "ok":
            records.append(record)
        elif status == "unindexable":
            unindexable.append(source_path)
        else:
            unreadable.append(source_path)
    return EpisodesRead(records, unindexable, unreadable)


def refuse_to_empty(stored, paths_to_delete, records, db_path):
    # A bad restore can leave every transcript cut short but newly stamped, so every episode looks
    # unindexable at once. No fix is suggested: the data is more likely wrong than meant to be empty.
    every_row_would_go = set(stored) <= paths_to_delete
    any_new_episode = any(record["source_path"] not in stored for record in records)
    if stored and every_row_would_go and not any_new_episode:
        raise NotIndexed(
            f"Every indexed episode would be removed; leaving {db_path} as it is.\n"
            "Check the data directory is mounted and its transcripts are intact."
        )


def kept_row(source_path, stored_row):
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


def drop_rows(conn, stored, paths_to_delete, rebuild_fts):
    for source_path in sorted(paths_to_delete):
        rowid = stored[source_path]["rowid"]
        if not rebuild_fts:
            fts_delete(conn, rowid, fts_values(conn, rowid))
        conn.execute("DELETE FROM episodes WHERE rowid = ?", (rowid,))


def write_records(conn, stored, records, rebuild_fts):
    for record in records:
        row = stored.get(record["source_path"])
        if row:
            if not rebuild_fts:
                fts_delete(conn, row["rowid"], fts_values(conn, row["rowid"]))
            if record.get("speakers_unreadable"):
                record.update(stored_speakers(conn, row["rowid"]))
            conn.execute(UPDATE_SQL, {**record, "rowid": row["rowid"]})
            rowid = row["rowid"]
        else:
            rowid = conn.execute(INSERT_SQL, record).lastrowid
        if not rebuild_fts:
            fts_insert(conn, rowid, [record[column] for column in FTS_COLUMNS])


def update_kept_rows(conn, stored, kept_rows):
    # episodes_fts indexes neither column, so these writes are enough. The audio path is corrected here,
    # without re-reading the file: rows from an older build hold the pipeline's own value.
    for kept in kept_rows:
        row = stored[kept["source_path"]]
        if row["id"] != kept["id"]:
            conn.execute("UPDATE episodes SET id = ? WHERE rowid = ?", (kept["id"], row["rowid"]))
        if row["audio"] != kept["episode_relative_audio_path"]:
            conn.execute(
                "UPDATE episodes SET episode_relative_audio_path = ? WHERE rowid = ?",
                (kept["episode_relative_audio_path"], row["rowid"]),
            )


def update_skipped(conn, skipped_to_forget, unindexable, file_stamps):
    for source_path in sorted(skipped_to_forget):
        conn.execute("DELETE FROM skipped_sources WHERE source_path = ?", (source_path,))
    for source_path in unindexable:
        conn.execute(
            "INSERT OR REPLACE INTO skipped_sources(source_path, source_mtime, source_size) VALUES (?, ?, ?)",
            (source_path, *file_stamps[source_path]),
        )


def run_incremental(conn, data_dir, scan, db_path):
    """Bring the database up to date by reading only what changed."""
    stored = load_stored(conn)
    skipped = load_skipped(conn)
    changes = find_changes(stored, skipped, scan)

    if not any(changes):
        print(f"Already up to date: {len(scan.file_stamps)} transcripts, none changed")
        return

    print(f"{len(changes.new)} new, {len(changes.changed)} changed, {len(changes.removed)} removed")
    if changes.speakers_changed:
        print(f"{len(changes.speakers_changed)} with changed speakers")
    speaker_updates = read_speaker_updates(data_dir, changes.speakers_changed, stored, scan.speakers_stamps)
    # An unreadable file is left alone: no row dropped and no stamp written, so the next run tries it again.
    records, unindexable, unreadable = read_episodes(data_dir, changes.new | changes.changed, scan)

    # A file that can no longer be indexed would otherwise leave its old row behind for good.
    read_paths = {record["source_path"] for record in records}
    paths_to_delete = (changes.removed & set(stored)) | {path for path in unindexable if path in stored}
    skipped_to_forget = (changes.removed & set(skipped)) | (read_paths & set(skipped))
    refuse_to_empty(stored, paths_to_delete, records, db_path)

    # The files that are not being read still take part in deciding ids, so a
    # clash resolves the way a full rebuild would resolve it.
    kept_rows = [
        kept_row(path, stored[path]) for path in stored if path not in paths_to_delete and path not in read_paths
    ]
    disambiguate_ids(records + kept_rows)

    affected = len(records) + len(paths_to_delete)
    rebuild_fts = affected > len(stored) * FTS_REBUILD_SHARE
    if rebuild_fts:
        of_what = f" of {len(stored)}" if stored else ""
        print(f"  Rebuilding the FTS index: {affected}{of_what} rows are affected")

    with conn:
        move_ids_aside(conn, stored, records + kept_rows)
        drop_rows(conn, stored, paths_to_delete, rebuild_fts)
        write_records(conn, stored, records, rebuild_fts)
        update_kept_rows(conn, stored, kept_rows)
        conn.executemany(UPDATE_SPEAKERS_SQL, speaker_updates)
        if rebuild_fts:
            conn.execute("INSERT INTO episodes_fts(episodes_fts) VALUES('rebuild')")
        update_skipped(conn, skipped_to_forget, unindexable, scan.file_stamps)

    print(f"Done: {conn.execute('SELECT count(*) FROM episodes').fetchone()[0]} episodes indexed")
    if unreadable:
        transcripts = "1 transcript" if len(unreadable) == 1 else f"{len(unreadable)} transcripts"
        print(f"{transcripts} could not be read and will be tried again next run")


def recreate_tables(conn, db_path):
    """Drop the old tables and create empty ones. build_fts makes episodes_fts once the rows are in."""
    fts_exists = conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name='episodes_fts'").fetchone()
    if fts_exists:
        try:
            conn.execute("DROP TABLE IF EXISTS episodes_fts")
        except sqlite3.OperationalError as error:
            # The table was built with an FTS module this SQLite cannot load, such as FTS4 where only FTS5 is built in.
            # Python's sqlite3 refuses writes to sqlite_master, so the table can't be removed by hand either.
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


@contextlib.contextmanager
def timed(step):
    """Prints how long the block took, as "  Insert: 1.2s"."""
    started = time.time()
    yield
    print(f"  {step}: {time.time() - started:.1f}s")


def insert_episodes(conn, episodes):
    print(f"Inserting {len(episodes)} episodes...")
    with timed("Insert"):
        conn.executemany(INSERT_SQL, episodes)


def create_indexes(conn):
    print("Creating indexes...")
    with timed("Indexes"):
        conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_published ON episodes(episode_published_on DESC)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_podcast ON episodes(podcast_title)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_type ON episodes(episode_type)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_duration ON episodes(episode_duration)")
        conn.execute("CREATE INDEX IF NOT EXISTS idx_episodes_source ON episodes(source_path)")


def build_fts(conn):
    # Built once every row is in, which is much faster than indexing row by row.
    print("Building FTS index...")
    with timed("FTS build"):
        conn.execute(SCHEMA_FTS)
        conn.execute("INSERT INTO episodes_fts(episodes_fts) VALUES('rebuild')")
        conn.execute("INSERT OR REPLACE INTO index_meta(key, value) VALUES ('fts_built', '1')")


def run_full(conn, data_dir, scan, db_path):
    """Rebuild the whole database from every transcript.json."""
    episodes, unindexable, unreadable = read_episodes(data_dir, scan.file_stamps, scan)
    print(f"Found {len(episodes)} episodes to index")

    # A rebuild keeps only what it read, so a path it could not read would lose its row.
    # With nothing indexed yet there is no row to lose.
    unreadable_or_unreachable = sorted(set(unreadable) | scan.unreachable)
    if unreadable_or_unreachable and indexed_count(conn):
        raise NotIndexed(
            f"{len(unreadable_or_unreachable)} path(s) could not be read this time, and a rebuild keeps only\n"
            f"what it reads. Leaving {db_path} untouched; re-run when they are reachable.\n"
            + "".join(f"  {path}\n" for path in unreadable_or_unreachable[:10])
        )
    disambiguate_ids(episodes)

    if not episodes:
        raise NotIndexed(NOTHING_TO_INDEX)

    # One transaction, so the web server searches the old index until the new one is whole.
    conn.execute("BEGIN IMMEDIATE")

    recreate_tables(conn, db_path)
    update_skipped(conn, skipped_to_forget=(), unindexable=unindexable, file_stamps=scan.file_stamps)
    insert_episodes(conn, episodes)
    create_indexes(conn)
    build_fts(conn)
    conn.commit()
    print("Done")


def update_index(conn, data_dir, db_path, full):
    """Index what changed, or everything when asked to or when the database needs it."""
    started = time.time()
    scan = scan_sources(data_dir)
    print(f"Found {len(scan.file_stamps)} transcripts in {time.time() - started:.1f}s")

    # An unmounted share looks like an empty data folder. That must not delete every episode.
    if not scan.file_stamps:
        raise NotIndexed(NOTHING_TO_INDEX)

    if not full:
        reason = rebuild_reason(conn)
        if reason is None:
            run_incremental(conn, data_dir, scan, db_path)
            return
        print(f"{reason}; building it in full")

    run_full(conn, data_dir, scan, db_path)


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
