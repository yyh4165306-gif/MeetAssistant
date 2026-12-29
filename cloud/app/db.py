from __future__ import annotations

import sqlite3
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterator


SCHEMA = """
CREATE TABLE IF NOT EXISTS meetings (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'created',
    created_at TEXT NOT NULL,
    started_at TEXT,
    ended_at TEXT,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    language TEXT,
    asr_model TEXT,
    summary_status TEXT NOT NULL DEFAULT 'not_started',
    summary_markdown TEXT,
    summary_model TEXT,
    audio_file TEXT,
    audio_bytes INTEGER NOT NULL DEFAULT 0,
    client TEXT,
    error TEXT
);
CREATE TABLE IF NOT EXISTS segments (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    meeting_id TEXT NOT NULL,
    seq INTEGER NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER NOT NULL,
    text TEXT NOT NULL,
    speaker_id INTEGER,
    language TEXT,
    model TEXT,
    FOREIGN KEY(meeting_id) REFERENCES meetings(id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_segments_meeting ON segments(meeting_id, seq);
"""

ALLOWED_MEETING_FIELDS = {
    "title",
    "status",
    "started_at",
    "ended_at",
    "duration_ms",
    "language",
    "asr_model",
    "summary_status",
    "summary_markdown",
    "summary_model",
    "audio_file",
    "audio_bytes",
    "client",
    "error",
}


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


class MeetingDb:
    def __init__(self, path: Path):
        self.path = path
        path.parent.mkdir(parents=True, exist_ok=True)
        with self.connect() as conn:
            conn.execute("PRAGMA journal_mode=WAL")
            conn.executescript(SCHEMA)

    @contextmanager
    def connect(self) -> Iterator[sqlite3.Connection]:
        conn = sqlite3.connect(str(self.path), timeout=30)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys=ON")
        try:
            yield conn
            conn.commit()
        except Exception:
            conn.rollback()
            raise
        finally:
            conn.close()

    def create_meeting(self, meeting_id: str, title: str, client: str | None = None) -> dict[str, Any]:
        now = utc_now()
        with self.connect() as conn:
            conn.execute(
                "INSERT INTO meetings (id, title, status, created_at, client) VALUES (?, ?, 'created', ?, ?)",
                (meeting_id, title, now, client),
            )
        return self.get_meeting(meeting_id) or {}

    def update_meeting(self, meeting_id: str, **fields: Any) -> None:
        unknown = set(fields) - ALLOWED_MEETING_FIELDS
        if unknown:
            raise ValueError(f"unsupported meeting fields: {sorted(unknown)}")
        if not fields:
            return
        assignments = ", ".join(f"{key} = ?" for key in fields)
        values = list(fields.values()) + [meeting_id]
        with self.connect() as conn:
            conn.execute(f"UPDATE meetings SET {assignments} WHERE id = ?", values)

    def add_segment(
        self,
        meeting_id: str,
        start_ms: int,
        end_ms: int,
        text: str,
        language: str | None = None,
        model: str | None = None,
        speaker_id: int | None = None,
    ) -> dict[str, Any]:
        with self.connect() as conn:
            row = conn.execute(
                "SELECT COALESCE(MAX(seq), 0) + 1 AS next_seq FROM segments WHERE meeting_id = ?",
                (meeting_id,),
            ).fetchone()
            seq = int(row["next_seq"])
            cursor = conn.execute(
                """INSERT INTO segments
                   (meeting_id, seq, start_ms, end_ms, text, speaker_id, language, model)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                (meeting_id, seq, start_ms, end_ms, text, speaker_id, language, model),
            )
            segment_id = cursor.lastrowid
        return {
            "id": segment_id,
            "seq": seq,
            "start_ms": start_ms,
            "end_ms": end_ms,
            "text": text,
            "language": language,
            "model": model,
            "speaker_id": speaker_id,
        }

    def list_meetings(self, limit: int = 100) -> list[dict[str, Any]]:
        with self.connect() as conn:
            rows = conn.execute(
                """SELECT m.*, (SELECT COUNT(*) FROM segments s WHERE s.meeting_id = m.id) AS segment_count
                   FROM meetings m ORDER BY m.created_at DESC LIMIT ?""",
                (limit,),
            ).fetchall()
        result = []
        for row in rows:
            item = dict(row)
            summary = item.get("summary_markdown") or ""
            item["summary_preview"] = summary[:240]
            item.pop("summary_markdown", None)
            result.append(item)
        return result

    def get_meeting(self, meeting_id: str, include_segments: bool = False) -> dict[str, Any] | None:
        with self.connect() as conn:
            row = conn.execute("SELECT * FROM meetings WHERE id = ?", (meeting_id,)).fetchone()
            if row is None:
                return None
            item = dict(row)
            if include_segments:
                segments = conn.execute(
                    """SELECT id, seq, start_ms, end_ms, text, speaker_id, language, model
                       FROM segments WHERE meeting_id = ? ORDER BY seq ASC""",
                    (meeting_id,),
                ).fetchall()
                item["segments"] = [dict(segment) for segment in segments]
                item["segment_count"] = len(item["segments"])
        return item

    def delete_meeting(self, meeting_id: str) -> bool:
        with self.connect() as conn:
            cursor = conn.execute("DELETE FROM meetings WHERE id = ?", (meeting_id,))
            return cursor.rowcount > 0
