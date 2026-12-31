from __future__ import annotations

import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.asr import clean_text, is_no_speech, normalize_language, parse_language
from app.config import Settings
from app.diarization import DiarizationTurn, Diarizer, assign_speakers
from app.main import create_app
from app.summary import SummaryService, format_transcript


def make_settings(tmp_path: Path, **overrides) -> Settings:
    base = dict(
        data_dir=tmp_path / "data",
        models_dir=tmp_path / "models",
        admin_token="admin-token",
        device_token="",
        session_secret="test-session-secret",
        summary_provider="none",
        asr_provider="mock",
        vector_enabled=False,
    )
    base.update(overrides)
    return Settings(**base)


def pcm_bytes(samples: int) -> bytes:
    # 16 kHz mono PCM16: 16 samples per millisecond.
    return b"\x00\x00" * samples


def receive_until(websocket, event_type: str) -> dict:
    while True:
        event = websocket.receive_json()
        if event.get("type") == event_type:
            return event


def test_helpers_clean_sensevoice_tokens() -> None:
    assert clean_text("<|zh|><|NEUTRAL|>你好 世界") == "你好世界"
    assert is_no_speech("<|nospeech|>院")
    assert parse_language("<|yue|>你好") == "yue"
    assert normalize_language("<|yue|>") == "yue"
    assert normalize_language("<|zh|>") == "zh"
    assert normalize_language("<|en|>") == "en"
    assert clean_text("<|nospeech|>") == ""


def test_verification_codes_are_two_digits_and_legacy_codes_migrate(tmp_path: Path) -> None:
    from app import auth
    from app.db import MeetingDb

    db = MeetingDb(tmp_path / "data" / "meetings.db")
    legacy = db.create_account(
        device_id="legacy-account",
        device_secret_hash=auth.hash_secret("secret-12345678"),
        verification_code="N4X5GN4Z",
        device_name="旧设备",
    )
    assert auth.generate_verification_code().isdigit()
    assert len(auth.generate_verification_code()) == 2
    assert auth.migrate_verification_codes(db) == 1
    migrated = db.get_account_by_id(legacy["id"])
    assert migrated is not None
    code = migrated["verification_code"]
    assert len(code) == 2 and code.isdigit()
    assert auth.login_with_code(db, code)["id"] == legacy["id"]
    assert auth.login_with_code(db, "N4X5GN4Z") is None


def test_summary_transcript_format_truncates() -> None:
    segments = [
        {"start_ms": 0, "text": "大家好"},
        {"start_ms": 65_000, "text": "开始开会"},
    ]
    formatted = format_transcript(segments, 100)
    assert formatted == "[00:00] 大家好\n[01:05] 开始开会"
    truncated = format_transcript(segments, 10)
    assert "截断" in truncated


def test_summary_transcript_format_includes_speaker_labels() -> None:
    segments = [
        {"start_ms": 0, "text": "大家好", "speaker_id": 1},
        {"start_ms": 65_000, "text": "开始开会", "speaker_id": 2},
        {"start_ms": 70_000, "text": "补充说明", "speaker_id": None},
    ]
    assert format_transcript(segments) == (
        "[00:00] 说话人1：大家好\n"
        "[01:05] 说话人2：开始开会\n"
        "[01:10] 补充说明"
    )


def test_assign_speakers_uses_largest_overlap_and_nearest_fallback() -> None:
    turns = [
        DiarizationTurn(start_ms=0, end_ms=10_000, speaker_id=1),
        DiarizationTurn(start_ms=10_000, end_ms=20_000, speaker_id=2),
    ]
    segments = [
        {"id": 1, "start_ms": 0, "end_ms": 6_000},
        {"id": 2, "start_ms": 7_000, "end_ms": 14_000},
        {"id": 3, "start_ms": 25_000, "end_ms": 30_000},
    ]
    assert assign_speakers(segments, turns) == {1: 1, 2: 2, 3: 2}
    assert assign_speakers(segments, []) == {}


def test_diarizer_handles_disabled_and_missing_models(tmp_path: Path) -> None:
    missing = make_settings(
        tmp_path,
        diarization_segmentation_model=str(tmp_path / "segmentation.onnx"),
        diarization_embedding_model=str(tmp_path / "embedding.onnx"),
    )
    assert Diarizer(missing).configured() is False
    assert Diarizer(missing).diarize_wav(tmp_path / "audio.wav").status == "model_missing"
    disabled = make_settings(tmp_path, diarization_enabled=False)
    assert Diarizer(disabled).diarize_wav(tmp_path / "audio.wav").status == "disabled"


@pytest.mark.asyncio
async def test_summary_service_calls_openai_compatible_endpoint(monkeypatch) -> None:
    settings = make_settings(
        Path("/tmp"),
        summary_provider="deepseek",
        summary_base_url="http://llm.local/v1",
        summary_api_key="secret",
        summary_model="deepseek-chat",
    )
    captured = {}

    class FakeResponse:
        status_code = 200
        text = ""

        def json(self):
            return {"choices": [{"message": {"content": "## 主题\n测试纪要"}}]}

    class FakeClient:
        def __init__(self, **kwargs):
            captured["timeout"] = kwargs.get("timeout")

        async def __aenter__(self):
            return self

        async def __aexit__(self, exc_type, exc, tb):
            return False

        async def post(self, url, headers=None, json=None):
            captured["url"] = url
            captured["headers"] = headers
            captured["payload"] = json
            return FakeResponse()

    import app.summary as summary_module

    monkeypatch.setattr(summary_module.httpx, "AsyncClient", FakeClient)
    service = SummaryService(settings)
    outcome = await service.summarize("周会", [{"start_ms": 0, "text": "大家好"}])
    assert outcome.status == "ready"
    assert outcome.markdown == "## 主题\n测试纪要"
    assert captured["url"] == "http://llm.local/v1/chat/completions"
    assert captured["headers"]["Authorization"] == "Bearer secret"
    assert captured["payload"]["model"] == "deepseek-chat"


@pytest.mark.asyncio
async def test_summary_service_chunks_long_transcripts(monkeypatch) -> None:
    settings = make_settings(
        Path("/tmp"),
        summary_provider="openai",
        summary_base_url="http://llm.local/v1",
        summary_api_key="secret",
        summary_model="qwen",
        summary_chunk_chars=1000,
        summary_max_chars=60000,
    )
    payloads = []

    class FakeResponse:
        status_code = 200
        text = ""

        def __init__(self, content):
            self.content = content

        def json(self):
            return {"choices": [{"message": {"content": self.content}}]}

    class FakeClient:
        def __init__(self, **kwargs):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, exc_type, exc, tb):
            return False

        async def post(self, url, headers=None, json=None):
            payloads.append(json)
            if len(payloads) <= 2:
                return FakeResponse(f"片段要点 {len(payloads)}")
            return FakeResponse("## 主题\n合并后的最终纪要")

    import app.summary as summary_module

    monkeypatch.setattr(summary_module.httpx, "AsyncClient", FakeClient)
    segments = [
        {"start_ms": index * 5000, "text": ("会议讨论内容" * 40) + str(index)}
        for index in range(5)
    ]
    outcome = await SummaryService(settings).summarize("长会议", segments)
    assert outcome.status == "ready"
    assert outcome.markdown == "## 主题\n合并后的最终纪要"
    assert len(payloads) >= 3
    assert "分段" in payloads[-1]["messages"][1]["content"] or "要点" in payloads[-1]["messages"][1]["content"]


def test_meeting_stream_storage_admin_and_delete(tmp_path: Path) -> None:
    settings = make_settings(tmp_path)
    app = create_app(settings)
    with TestClient(app) as client:
        # Device auth is disabled in this configuration.
        created = client.post("/api/v1/meetings", json={"title": "测试会议"})
        assert created.status_code == 200
        payload = created.json()
        meeting_id = payload["id"]
        assert payload["title"] == "测试会议"
        assert payload["websocket_path"].endswith(f"/{meeting_id}/stream")

        with client.websocket_connect(payload["websocket_path"]) as websocket:
            status = websocket.receive_json()
            assert status["type"] == "status"
            ready = websocket.receive_json()
            assert ready["type"] == "ready"
            assert ready["model"] == "mock"

            # 3.0 s of silence -> mock engine emits one segment.
            for _ in range(15):
                websocket.send_bytes(pcm_bytes(3200))
            event = websocket.receive_json()
            assert event["type"] == "segment"
            assert event["text"]
            assert event["start_ms"] == 0
            assert event["end_ms"] == 3000

            websocket.send_text(json.dumps({"type": "stop"}))
            done = receive_until(websocket, "done")
            assert done["type"] == "done"
            assert done["status"] == "completed"
            assert done["summary_status"] == "not_configured"
            assert len(done["segments"]) == 1
            assert done["duration_ms"] >= 3000

        # Admin API requires token.
        assert client.get("/api/v1/admin/meetings").status_code == 401
        headers = {"X-Admin-Token": "admin-token"}
        listed = client.get("/api/v1/admin/meetings", headers=headers)
        assert listed.status_code == 200
        meetings = listed.json()["meetings"]
        assert len(meetings) == 1
        assert meetings[0]["id"] == meeting_id
        assert meetings[0]["segment_count"] == 1

        detail = client.get(f"/api/v1/admin/meetings/{meeting_id}", headers=headers)
        assert detail.status_code == 200
        body = detail.json()
        assert body["title"] == "测试会议"
        assert body["segments"][0]["text"]
        assert body["audio_file"] == f"{meeting_id}.wav"
        assert body["audio_bytes"] > 44

        audio = client.get(f"/api/v1/admin/meetings/{meeting_id}/audio", headers=headers)
        assert audio.status_code == 200
        assert audio.content[:4] == b"RIFF"
        assert len(audio.content) == body["audio_bytes"] + 44

        deleted = client.delete(f"/api/v1/admin/meetings/{meeting_id}", headers=headers)
        assert deleted.status_code == 200
        assert client.get(f"/api/v1/admin/meetings/{meeting_id}", headers=headers).status_code == 404
        assert not (settings.audio_dir / f"{meeting_id}.wav").exists()


def test_device_and_admin_tokens_are_enforced(tmp_path: Path) -> None:
    settings = make_settings(tmp_path, device_token="device-secret")
    app = create_app(settings)
    with TestClient(app) as client:
        assert client.post("/api/v1/meetings", json={}).status_code == 401
        created = client.post(
            "/api/v1/meetings",
            json={},
            headers={"X-Device-Token": "device-secret"},
        )
        assert created.status_code == 200
        ws_path = created.json()["websocket_path"]
        with pytest.raises(Exception):
            with client.websocket_connect(ws_path) as websocket:
                websocket.receive_json()
        with client.websocket_connect(ws_path, headers={"X-Device-Token": "device-secret"}) as websocket:
            assert websocket.receive_json()["type"] == "status"
            assert websocket.receive_json()["type"] == "ready"
            websocket.send_text(json.dumps({"type": "stop"}))
            done = receive_until(websocket, "done")
            assert done["type"] == "done"


def test_health_lists_models_and_summary(tmp_path: Path) -> None:
    settings = make_settings(tmp_path, asr_provider="auto")
    app = create_app(settings)
    with TestClient(app) as client:
        health = client.get("/health").json()
        assert health["status"] == "ok"
        assert health["models"] == []
        assert health["summary_configured"] is False
        assert health["diarization_enabled"] is True
        assert health["diarization_configured"] is False


def test_public_apk_download_and_qr(tmp_path: Path) -> None:
    settings = make_settings(tmp_path, public_base_url="http://192.168.1.23:20000")
    app = create_app(settings)
    with TestClient(app) as client:
        info = client.get("/api/v1/public/app-download")
        assert info.status_code == 200
        assert info.json()["download_url"] == "http://192.168.1.23:20000/upload/meeting.apk"
        assert info.json()["exists"] is False
        assert client.get("/upload/meeting.apk").status_code == 404

        fake_apk = b"PK\x03\x04fake-meeting-apk"
        (settings.upload_dir / "meeting.apk").write_bytes(fake_apk)
        info = client.get("/api/v1/public/app-download").json()
        assert info["exists"] is True
        assert info["size_bytes"] == len(fake_apk)
        download = client.get("/upload/meeting.apk")
        assert download.status_code == 200
        assert download.content == fake_apk
        assert download.headers["content-type"].startswith("application/vnd.android.package-archive")

        qr = client.get("/api/v1/public/app-qr.svg")
        assert qr.status_code == 200
        assert qr.headers["content-type"].startswith("image/svg+xml")
        assert b"<svg" in qr.content

        update = client.get("/api/v1/public/app-update").json()
        assert update["available"] is False
        assert update["version_code"] == 0
        assert update["size_bytes"] == len(fake_apk)
        (settings.upload_dir / "app-update.json").write_text(
            json.dumps(
                {
                    "version_code": 1234,
                    "version_name": "0.2.1234",
                    "sha256": "abc123",
                    "notes": "测试更新",
                    "published_at": "2026-12-31T00:00:00Z",
                }
            ),
            encoding="utf-8",
        )
        update = client.get("/api/v1/public/app-update").json()
        assert update["available"] is True
        assert update["version_code"] == 1234
        assert update["version_name"] == "0.2.1234"
        assert update["download_url"] == "http://192.168.1.23:20000/upload/meeting.apk"
        assert update["sha256"] == "abc123"
        assert update["notes"] == "测试更新"
        assert update["published_at"] == "2026-12-31T00:00:00Z"


def test_device_account_cabinet_share_oa_and_search_operators(tmp_path: Path) -> None:
    settings = make_settings(tmp_path)
    app = create_app(settings)
    device_headers = {"X-Device-Id": "device-abc-12345", "X-Device-Secret": "secret-12345678"}
    other_headers = {"X-Device-Id": "device-other-678", "X-Device-Secret": "other-secret-1234"}
    with TestClient(app) as client:
        registered = client.post(
            "/api/v1/auth/device",
            json={
                "device_id": "device-abc-12345",
                "device_secret": "secret-12345678",
                "device_name": "测试手机",
            },
        )
        assert registered.status_code == 200
        code = registered.json()["verification_code"]
        assert len(code) == 2
        assert code.isdigit()
        assert 10 <= int(code) <= 99
        wrong = client.post(
            "/api/v1/auth/device",
            json={"device_id": "device-abc-12345", "device_secret": "wrong-secret-999"},
        )
        assert wrong.status_code == 401
        other_reg = client.post(
            "/api/v1/auth/device",
            json={"device_id": "device-other-678", "device_secret": "other-secret-1234"},
        )
        assert other_reg.status_code == 200

        created = client.post("/api/v1/meetings", json={"title": "合同评审会议"}, headers=device_headers)
        assert created.status_code == 200
        meeting_id = created.json()["id"]
        # Private meetings are not exposed through the unauthenticated public API.
        assert client.get(f"/api/v1/public/meetings/{meeting_id}").status_code == 404
        assert client.get(f"/api/v1/public/meetings/{meeting_id}/audio").status_code == 404
        assert client.get("/api/v1/public/meetings").status_code == 200
        ws_path = created.json()["websocket_path"]
        with client.websocket_connect(ws_path, headers=device_headers) as websocket:
            assert websocket.receive_json()["type"] == "status"
            assert websocket.receive_json()["type"] == "ready"
            for _ in range(15):
                websocket.send_bytes(pcm_bytes(3200))
            segment = receive_until(websocket, "segment")
            assert "模拟转写" in segment["text"]
            websocket.send_text(json.dumps({"type": "stop"}))
            done = receive_until(websocket, "done")
            assert done["summary_status"] == "not_configured"

        own = client.get("/api/v1/me/meetings", headers=device_headers).json()["meetings"]
        assert [item["id"] for item in own] == [meeting_id]
        assert own[0]["title"] == "合同评审会议"

        def search(query: str, **extra):
            response = client.get(
                "/api/v1/me/search",
                params={"q": query, **extra},
                headers=device_headers,
            )
            assert response.status_code == 200
            return response.json()["results"]

        assert any(item["id"] == meeting_id for item in search("合同"))
        assert any(item["id"] == meeting_id for item in search("合同 模拟"))
        assert not any(item["id"] == meeting_id for item in search("合同 -合同"))
        assert any(item["id"] == meeting_id for item in search('"合同评审"'))
        assert not any(item["id"] == meeting_id for item in search('"不存在的强匹配"'))
        assert search("合同")[0]["match_type"] == "keyword"

        # Another device cannot see private meetings; sharing exposes it in public space.
        assert client.get(f"/api/v1/me/meetings/{meeting_id}", headers=other_headers).status_code == 403
        shared = client.post(f"/api/v1/me/meetings/{meeting_id}/share", headers=device_headers)
        assert shared.status_code == 200
        assert shared.json()["visibility"] == "public"
        public = client.get("/api/v1/public/meetings", headers=other_headers).json()["meetings"]
        assert any(item["id"] == meeting_id for item in public)
        # Guests without a device code can browse and open public-space meetings.
        guest_list = client.get("/api/v1/public/meetings")
        assert guest_list.status_code == 200
        guest_items = guest_list.json()["meetings"]
        assert any(item["id"] == meeting_id for item in guest_items)
        assert all("owner_device_id" not in item and "account_id" not in item for item in guest_items)
        guest_detail = client.get(f"/api/v1/public/meetings/{meeting_id}")
        assert guest_detail.status_code == 200
        guest_body = guest_detail.json()
        assert guest_body["is_owner"] is False
        assert guest_body["segments"]
        assert "account_id" not in guest_body and "owner_device_id" not in guest_body
        guest_audio = client.get(f"/api/v1/public/meetings/{meeting_id}/audio")
        assert guest_audio.status_code == 200
        assert guest_audio.content[:4] == b"RIFF"
        other_detail = client.get(f"/api/v1/me/meetings/{meeting_id}", headers=other_headers)
        assert other_detail.status_code == 200
        assert other_detail.json()["is_owner"] is False
        assert client.delete(f"/api/v1/me/meetings/{meeting_id}", headers=other_headers).status_code == 403

        cabinet = client.post(
            "/api/v1/me/cabinets",
            json={"name": "合同管理", "description": "合同、评审、项目"},
            headers=device_headers,
        )
        assert cabinet.status_code == 200
        cabinet_id = cabinet.json()["id"]
        assigned = client.put(
            f"/api/v1/me/meetings/{meeting_id}/cabinet",
            json={"cabinet_id": cabinet_id},
            headers=device_headers,
        )
        assert assigned.status_code == 200
        assert assigned.json()["cabinet_id"] == cabinet_id
        in_cabinet = search("", cabinet_id=cabinet_id)
        assert any(item["id"] == meeting_id for item in in_cabinet)
        auto_file = client.post(f"/api/v1/me/meetings/{meeting_id}/auto-file", headers=device_headers)
        assert auto_file.status_code == 200
        assert auto_file.json()["ok"] is True

        oa = client.post(f"/api/v1/me/meetings/{meeting_id}/oa-task", headers=device_headers)
        assert oa.status_code == 200
        assert oa.json()["ok"] is True
        assert oa.json()["task_id"].startswith("OA-")

        login = client.post("/api/v1/auth/code-login", json={"code": code.lower()})
        assert login.status_code == 200
        session_token = login.json()["token"]
        assert login.json()["account"]["device_id"] == "device-abc-12345"
        profile = client.get(
            "/api/v1/me/profile",
            headers={"Authorization": f"Bearer {session_token}"},
        )
        assert profile.status_code == 200
        assert profile.json()["account"]["verification_code"] == code
        session_meetings = client.get(
            "/api/v1/me/meetings",
            headers={"Authorization": f"Bearer {session_token}"},
        ).json()["meetings"]
        assert any(item["id"] == meeting_id for item in session_meetings)
        detail = client.get(
            f"/api/v1/me/meetings/{meeting_id}",
            headers={"Authorization": f"Bearer {session_token}"},
        ).json()
        assert detail["oa_task_id"].startswith("OA-")
        assert detail["segments"]
        audio = client.get(
            f"/api/v1/me/meetings/{meeting_id}/audio?session={session_token}"
        )
        assert audio.status_code == 200
        assert audio.content[:4] == b"RIFF"
        invalid = client.post("/api/v1/auth/code-login", json={"code": "00"})
        assert invalid.status_code == 401


def test_search_query_parser_supports_operators() -> None:
    from app.search import parse_search_query

    query = parse_search_query('合同 评审 "项目 预算" -排期 -"内部 信息"')
    assert query.terms == ["合同", "评审"]
    assert query.phrases == ["项目 预算"]
    assert query.excludes == ["排期", "内部 信息"]
