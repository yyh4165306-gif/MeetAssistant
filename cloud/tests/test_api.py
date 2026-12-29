from __future__ import annotations

import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.asr import clean_text, is_no_speech, normalize_language, parse_language
from app.config import Settings
from app.main import create_app
from app.summary import SummaryService, format_transcript


def make_settings(tmp_path: Path, **overrides) -> Settings:
    base = dict(
        data_dir=tmp_path / "data",
        models_dir=tmp_path / "models",
        admin_token="admin-token",
        device_token="",
        summary_provider="none",
        asr_provider="mock",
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


def test_summary_transcript_format_truncates() -> None:
    segments = [
        {"start_ms": 0, "text": "大家好"},
        {"start_ms": 65_000, "text": "开始开会"},
    ]
    formatted = format_transcript(segments, 100)
    assert formatted == "[00:00] 大家好\n[01:05] 开始开会"
    truncated = format_transcript(segments, 10)
    assert "截断" in truncated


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
