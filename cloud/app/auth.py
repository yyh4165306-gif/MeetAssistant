from __future__ import annotations

import base64
import hashlib
import hmac
import json
import secrets
import sqlite3
import time

from .db import MeetingDb
from .config import Settings

CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"


class AuthError(Exception):
    pass


def hash_secret(secret: str) -> str:
    return hashlib.sha256(secret.encode("utf-8")).hexdigest()


def generate_verification_code(length: int = 8) -> str:
    return "".join(secrets.choice(CODE_ALPHABET) for _ in range(length))


def register_device(
    db: MeetingDb,
    device_id: str,
    device_secret: str,
    device_name: str | None = None,
    device_model: str | None = None,
) -> dict:
    device_id = (device_id or "").strip()
    device_secret = (device_secret or "").strip()
    if not device_id or len(device_id) > 128:
        raise AuthError("设备标识无效")
    if len(device_secret) < 8:
        raise AuthError("设备密钥无效")
    secret_hash = hash_secret(device_secret)
    existing = db.get_account_by_device_id(device_id)
    if existing is not None:
        if not hmac.compare_digest(existing["device_secret_hash"], secret_hash):
            raise AuthError("设备密钥不匹配")
        db.touch_account(existing["id"], device_name=device_name, device_model=device_model)
        return db.get_account_by_id(existing["id"]) or existing
    for _ in range(12):
        code = generate_verification_code()
        try:
            return db.create_account(
                device_id=device_id,
                device_secret_hash=secret_hash,
                verification_code=code,
                device_name=(device_name or "").strip()[:80] or None,
                device_model=(device_model or "").strip()[:80] or None,
            )
        except sqlite3.IntegrityError:
            continue
    raise AuthError("无法生成唯一验证码，请重试")


def ensure_legacy_account(db: MeetingDb) -> dict:
    existing = db.get_account_by_device_id("legacy-device")
    if existing is not None:
        db.touch_account(existing["id"])
        return db.get_account_by_id(existing["id"]) or existing
    for _ in range(12):
        try:
            return db.create_account(
                device_id="legacy-device",
                device_secret_hash="",
                verification_code=generate_verification_code(),
                device_name="旧版设备",
                device_model="legacy",
            )
        except sqlite3.IntegrityError:
            continue
    raise AuthError("无法创建旧版设备账号")


def login_with_code(db: MeetingDb, code: str) -> dict | None:
    normalized = (code or "").strip().upper()
    if not normalized:
        return None
    return db.get_account_by_code(normalized)


def _b64encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64decode(data: str) -> bytes:
    padding = "=" * (-len(data) % 4)
    return base64.urlsafe_b64decode(data + padding)


def create_session_token(account_id: str, secret: str, ttl_seconds: int = 7 * 24 * 3600) -> str:
    payload = _b64encode(
        json.dumps(
            {"sub": account_id, "exp": int(time.time()) + ttl_seconds, "typ": "console"},
            separators=(",", ":"),
        ).encode("utf-8")
    )
    signature = _b64encode(hmac.new(secret.encode("utf-8"), payload.encode("ascii"), hashlib.sha256).digest())
    return f"{payload}.{signature}"


def verify_session_token(token: str, secret: str) -> str | None:
    if not token or "." not in token:
        return None
    payload, signature = token.split(".", 1)
    expected = _b64encode(hmac.new(secret.encode("utf-8"), payload.encode("ascii"), hashlib.sha256).digest())
    if not hmac.compare_digest(expected, signature):
        return None
    try:
        data = json.loads(_b64decode(payload).decode("utf-8"))
    except Exception:
        return None
    if not isinstance(data, dict) or data.get("typ") != "console":
        return None
    if int(data.get("exp", 0)) < int(time.time()):
        return None
    subject = data.get("sub")
    return str(subject) if subject else None


def session_secret(settings: Settings) -> str:
    return settings.session_secret or "change-session-secret"
