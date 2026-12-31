from __future__ import annotations

import sqlite3
import uuid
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
CREATE TABLE IF NOT EXISTS accounts (
    id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL UNIQUE,
    device_secret_hash TEXT NOT NULL,
    verification_code TEXT NOT NULL UNIQUE,
    device_name TEXT,
    device_model TEXT,
    created_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS cabinets (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    name TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_cabinets_account ON cabinets(account_id);
"""

# Columns added after the first schema version; applied with ALTER TABLE for old databases.
MEETING_COLUMN_MIGRATIONS = {
    "account_id": "TEXT",
    "visibility": "TEXT NOT NULL DEFAULT 'private'",
    "cabinet_id": "TEXT",
    "oa_task_id": "TEXT",
    "oa_synced_at": "TEXT",
    "shared_at": "TEXT",
}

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
    "account_id",
    "visibility",
    "cabinet_id",
    "oa_task_id",
    "oa_synced_at",
    "shared_at",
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
            existing = {row["name"] for row in conn.execute("PRAGMA table_info(meetings)")}
            for column, ddl in MEETING_COLUMN_MIGRATIONS.items():
                if column not in existing:
                    conn.execute(f"ALTER TABLE meetings ADD COLUMN {column} {ddl}")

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

    # ------------------------------------------------------------------ accounts
    def create_account(
        self,
        *,
        device_id: str,
        device_secret_hash: str,
        verification_code: str,
        device_name: str | None = None,
        device_model: str | None = None,
    ) -> dict[str, Any]:
        account_id = uuid.uuid4().hex
        now = utc_now()
        with self.connect() as conn:
            conn.execute(
                """INSERT INTO accounts
                   (id, device_id, device_secret_hash, verification_code, device_name, device_model, created_at, last_seen_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    account_id,
                    device_id,
                    device_secret_hash,
                    verification_code,
                    device_name,
                    device_model,
                    now,
                    now,
                ),
            )
        return self.get_account_by_id(account_id) or {}

    def get_account_by_device_id(self, device_id: str) -> dict[str, Any] | None:
        with self.connect() as conn:
            row = conn.execute("SELECT * FROM accounts WHERE device_id = ?", (device_id,)).fetchone()
        return dict(row) if row else None

    def get_account_by_id(self, account_id: str) -> dict[str, Any] | None:
        with self.connect() as conn:
            row = conn.execute("SELECT * FROM accounts WHERE id = ?", (account_id,)).fetchone()
        return dict(row) if row else None

    def get_account_by_code(self, verification_code: str) -> dict[str, Any] | None:
        with self.connect() as conn:
            row = conn.execute(
                "SELECT * FROM accounts WHERE verification_code = ?",
                (verification_code,),
            ).fetchone()
        return dict(row) if row else None

    def list_accounts(self) -> list[dict[str, Any]]:
        with self.connect() as conn:
            rows = conn.execute("SELECT * FROM accounts ORDER BY created_at ASC").fetchall()
        return [dict(row) for row in rows]

    def update_account_verification_code(self, account_id: str, verification_code: str) -> None:
        with self.connect() as conn:
            conn.execute(
                "UPDATE accounts SET verification_code = ? WHERE id = ?",
                (verification_code, account_id),
            )

    def touch_account(
        self,
        account_id: str,
        *,
        device_name: str | None = None,
        device_model: str | None = None,
    ) -> None:
        assignments = ["last_seen_at = ?"]
        values: list[Any] = [utc_now()]
        if device_name:
            assignments.append("device_name = ?")
            values.append(device_name[:80])
        if device_model:
            assignments.append("device_model = ?")
            values.append(device_model[:80])
        values.append(account_id)
        with self.connect() as conn:
            conn.execute(f"UPDATE accounts SET {', '.join(assignments)} WHERE id = ?", values)

    # ------------------------------------------------------------------ meetings
    def create_meeting(
        self,
        meeting_id: str,
        title: str,
        client: str | None = None,
        account_id: str | None = None,
    ) -> dict[str, Any]:
        now = utc_now()
        with self.connect() as conn:
            conn.execute(
                """INSERT INTO meetings (id, title, status, created_at, client, account_id, visibility)
                   VALUES (?, ?, 'created', ?, ?, ?, 'private')""",
                (meeting_id, title, now, client, account_id),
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

    def update_segment_speakers(self, meeting_id: str, assignments: dict[int, int]) -> int:
        if not assignments:
            return 0
        rows = [
            (int(speaker_id), int(segment_id), meeting_id)
            for segment_id, speaker_id in assignments.items()
        ]
        with self.connect() as conn:
            cursor = conn.executemany(
                "UPDATE segments SET speaker_id = ? WHERE id = ? AND meeting_id = ?",
                rows,
            )
            return cursor.rowcount

    def list_meetings(self, limit: int = 100) -> list[dict[str, Any]]:
        with self.connect() as conn:
            rows = conn.execute(
                """SELECT m.*, (SELECT COUNT(*) FROM segments s WHERE s.meeting_id = m.id) AS segment_count,
                          c.name AS cabinet_name, a.device_name AS owner_name
                   FROM meetings m
                   LEFT JOIN cabinets c ON c.id = m.cabinet_id
                   LEFT JOIN accounts a ON a.id = m.account_id
                   ORDER BY m.created_at DESC LIMIT ?""",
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

    def list_account_meetings(self, account_id: str, limit: int = 200) -> list[dict[str, Any]]:
        with self.connect() as conn:
            rows = conn.execute(
                """SELECT m.*, (SELECT COUNT(*) FROM segments s WHERE s.meeting_id = m.id) AS segment_count,
                          c.name AS cabinet_name
                   FROM meetings m
                   LEFT JOIN cabinets c ON c.id = m.cabinet_id
                   WHERE m.account_id = ?
                   ORDER BY m.created_at DESC LIMIT ?""",
                (account_id, limit),
            ).fetchall()
        result = []
        for row in rows:
            item = dict(row)
            summary = item.get("summary_markdown") or ""
            item["summary_preview"] = summary[:240]
            item.pop("summary_markdown", None)
            result.append(item)
        return result

    def list_public_meetings(self, limit: int = 200) -> list[dict[str, Any]]:
        with self.connect() as conn:
            rows = conn.execute(
                """SELECT m.*, (SELECT COUNT(*) FROM segments s WHERE s.meeting_id = m.id) AS segment_count,
                          a.device_name AS owner_name, a.device_id AS owner_device_id
                   FROM meetings m
                   LEFT JOIN accounts a ON a.id = m.account_id
                   WHERE m.visibility = 'public'
                   ORDER BY COALESCE(m.shared_at, m.created_at) DESC LIMIT ?""",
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

    def search_candidates(self, account_id: str, cabinet_id: str | None = None) -> list[dict[str, Any]]:
        params: list[Any] = [account_id]
        cabinet_clause = ""
        if cabinet_id:
            cabinet_clause = " AND m.cabinet_id = ?"
            params.append(cabinet_id)
        with self.connect() as conn:
            rows = conn.execute(
                f"""SELECT m.*, c.name AS cabinet_name, a.device_name AS owner_name, a.device_id AS owner_device_id,
                           (SELECT COUNT(*) FROM segments s WHERE s.meeting_id = m.id) AS segment_count,
                           COALESCE((SELECT GROUP_CONCAT(s.text, ' ') FROM segments s WHERE s.meeting_id = m.id), '') AS transcript_text
                    FROM meetings m
                    LEFT JOIN cabinets c ON c.id = m.cabinet_id
                    LEFT JOIN accounts a ON a.id = m.account_id
                    WHERE (m.account_id = ? OR m.visibility = 'public') {cabinet_clause}
                    ORDER BY m.created_at DESC""",
                params,
            ).fetchall()
        return [dict(row) for row in rows]

    def get_meeting(self, meeting_id: str, include_segments: bool = False) -> dict[str, Any] | None:
        with self.connect() as conn:
            row = conn.execute(
                """SELECT m.*, c.name AS cabinet_name, a.device_name AS owner_name, a.device_id AS owner_device_id
                   FROM meetings m
                   LEFT JOIN cabinets c ON c.id = m.cabinet_id
                   LEFT JOIN accounts a ON a.id = m.account_id
                   WHERE m.id = ?""",
                (meeting_id,),
            ).fetchone()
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

    # ------------------------------------------------------------------ cabinets
    def list_cabinets(self, account_id: str) -> list[dict[str, Any]]:
        with self.connect() as conn:
            rows = conn.execute(
                """SELECT c.*, (SELECT COUNT(*) FROM meetings m WHERE m.cabinet_id = c.id AND m.account_id = c.account_id) AS meeting_count
                   FROM cabinets c WHERE c.account_id = ? ORDER BY c.created_at ASC""",
                (account_id,),
            ).fetchall()
        return [dict(row) for row in rows]

    def get_cabinet(self, cabinet_id: str) -> dict[str, Any] | None:
        with self.connect() as conn:
            row = conn.execute("SELECT * FROM cabinets WHERE id = ?", (cabinet_id,)).fetchone()
        return dict(row) if row else None

    def create_cabinet(self, account_id: str, name: str, description: str = "") -> dict[str, Any]:
        cabinet_id = uuid.uuid4().hex
        now = utc_now()
        with self.connect() as conn:
            conn.execute(
                """INSERT INTO cabinets (id, account_id, name, description, created_at, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?)""",
                (cabinet_id, account_id, name, description, now, now),
            )
        return self.get_cabinet(cabinet_id) or {}

    def update_cabinet(self, cabinet_id: str, account_id: str, name: str, description: str) -> dict[str, Any] | None:
        with self.connect() as conn:
            cursor = conn.execute(
                "UPDATE cabinets SET name = ?, description = ?, updated_at = ? WHERE id = ? AND account_id = ?",
                (name, description, utc_now(), cabinet_id, account_id),
            )
            if cursor.rowcount == 0:
                return None
        return self.get_cabinet(cabinet_id)

    def delete_cabinet(self, cabinet_id: str, account_id: str) -> bool:
        with self.connect() as conn:
            cabinet = conn.execute(
                "SELECT id FROM cabinets WHERE id = ? AND account_id = ?",
                (cabinet_id, account_id),
            ).fetchone()
            if cabinet is None:
                return False
            conn.execute(
                "UPDATE meetings SET cabinet_id = NULL WHERE cabinet_id = ? AND account_id = ?",
                (cabinet_id, account_id),
            )
            conn.execute("DELETE FROM cabinets WHERE id = ?", (cabinet_id,))
            return True

    def set_meeting_cabinet(self, meeting_id: str, cabinet_id: str | None) -> None:
        self.update_meeting(meeting_id, cabinet_id=cabinet_id)

    def set_meeting_visibility(self, meeting_id: str, visibility: str) -> str:
        shared_at = utc_now() if visibility == "public" else None
        self.update_meeting(meeting_id, visibility=visibility, shared_at=shared_at)
        return shared_at or ""

    def set_oa_task(self, meeting_id: str, task_id: str) -> None:
        self.update_meeting(meeting_id, oa_task_id=task_id, oa_synced_at=utc_now())
