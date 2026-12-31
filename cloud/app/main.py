from __future__ import annotations

import asyncio
import hmac
import io
import json
import logging
import uuid
from datetime import datetime
from pathlib import Path
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, RedirectResponse, Response
from fastapi.staticfiles import StaticFiles

from . import auth
from .asr import ModelManager, SessionTranscriber, normalize_language
from .config import Settings, load_settings
from .db import MeetingDb, utc_now
from .diarization import Diarizer, assign_speakers
from .schemas import (
    CabinetAssignRequest,
    CabinetCreateRequest,
    CabinetUpdateRequest,
    CodeLoginRequest,
    CodeLoginResponse,
    CreateMeetingRequest,
    CreateMeetingResponse,
    DeviceAccountResponse,
    DeviceRegisterRequest,
    VisibilityRequest,
)
from .search import SearchService
from .session import CloudMeetingSession
from .summary import SummaryService
from .vector import VectorService

logger = logging.getLogger("meeting_cloud")

ADMIN_DIR = Path(__file__).parent / "admin"


def _segment_event(saved: dict[str, Any]) -> dict[str, Any]:
    return {
        "type": "segment",
        "id": saved.get("id"),
        "seq": saved.get("seq"),
        "start_ms": saved.get("start_ms", 0),
        "end_ms": saved.get("end_ms", 0),
        "text": saved.get("text", ""),
        "language": saved.get("language"),
        "model": saved.get("model"),
        "speaker_id": saved.get("speaker_id"),
    }


async def _safe_send(websocket: WebSocket, payload: dict[str, Any]) -> bool:
    try:
        await websocket.send_json(payload)
        return True
    except Exception:  # noqa: BLE001 - client may already be gone
        return False


def _account_payload(account: dict[str, Any]) -> DeviceAccountResponse:
    return DeviceAccountResponse(
        account_id=account["id"],
        device_id=account["device_id"],
        verification_code=account["verification_code"],
        device_name=account.get("device_name"),
        device_model=account.get("device_model"),
    )


def create_app(settings: Settings | None = None) -> FastAPI:
    cfg = settings or load_settings()
    db = MeetingDb(cfg.db_path)
    cfg.upload_dir.mkdir(parents=True, exist_ok=True)
    migrated_codes = auth.migrate_verification_codes(db)
    if migrated_codes:
        logger.info("migrated %d verification codes to 2 digits", migrated_codes)
    model_manager = ModelManager(cfg.models_dir)
    diarizer = Diarizer(cfg)
    summary_service = SummaryService(cfg)
    vector_service = VectorService(cfg)
    search_service = SearchService(db, vector_service, cfg)
    active_meetings: set[str] = set()
    session_secret = auth.session_secret(cfg)

    app = FastAPI(title="MeetAssistant Cloud", version="2.0.0")
    app.state.settings = cfg
    app.state.db = db
    app.state.model_manager = model_manager
    app.state.diarizer = diarizer
    app.state.summary_service = summary_service
    app.state.vector_service = vector_service
    app.state.search_service = search_service
    app.state.active_meetings = active_meetings

    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_credentials=False,
        allow_methods=["*"],
        allow_headers=["*"],
    )

    # ------------------------------------------------------------------ auth helpers
    def legacy_account_from_token(token: str | None) -> dict[str, Any] | None:
        if not token:
            return None
        if cfg.device_token and hmac.compare_digest(cfg.device_token, token):
            return auth.ensure_legacy_account(db)
        return None

    def device_from_headers(
        device_id: str | None,
        device_secret: str | None,
        legacy_token: str | None = None,
        query_token: str | None = None,
    ) -> dict[str, Any] | None:
        if device_id and device_secret:
            account = db.get_account_by_device_id(device_id.strip())
            if account is None:
                return None
            if not hmac.compare_digest(
                account["device_secret_hash"],
                auth.hash_secret(device_secret.strip()),
            ):
                return None
            db.touch_account(account["id"])
            return account
        legacy = legacy_account_from_token(legacy_token) or legacy_account_from_token(query_token)
        if legacy is not None:
            return legacy
        if not cfg.device_token and not device_id and not device_secret:
            # Explicit unsecured legacy mode (used by old tests/local dev when DEVICE_TOKEN is empty).
            return auth.ensure_legacy_account(db)
        return None

    def account_from_session(token: str | None) -> dict[str, Any] | None:
        if not token:
            return None
        account_id = auth.verify_session_token(token, session_secret)
        if not account_id:
            return None
        return db.get_account_by_id(account_id)

    def require_account(
        x_device_id: str | None = Header(default=None),
        x_device_secret: str | None = Header(default=None),
        x_device_token: str | None = Header(default=None),
        authorization: str | None = Header(default=None),
        session: str | None = Query(default=None),
    ) -> dict[str, Any]:
        if authorization and authorization.lower().startswith("bearer "):
            account = account_from_session(authorization[7:].strip())
            if account:
                return account
        if session:
            account = account_from_session(session)
            if account:
                return account
        account = device_from_headers(x_device_id, x_device_secret, x_device_token)
        if account:
            return account
        raise HTTPException(status_code=401, detail="设备认证失败或验证码登录已过期")

    def require_admin(
        authorization: str | None = Header(default=None),
        x_admin_token: str | None = Header(default=None),
        token: str | None = Query(default=None),
    ) -> None:
        supplied = x_admin_token or token
        if not supplied and authorization and authorization.lower().startswith("bearer "):
            supplied = authorization[7:].strip()
        if not cfg.admin_token or supplied != cfg.admin_token:
            raise HTTPException(status_code=401, detail="invalid admin token")

    def get_owned_meeting(meeting_id: str, account: dict[str, Any]) -> dict[str, Any]:
        meeting = db.get_meeting(meeting_id)
        if meeting is None:
            raise HTTPException(status_code=404, detail="会议不存在")
        if meeting.get("account_id") != account["id"]:
            raise HTTPException(status_code=403, detail="无权操作该会议")
        return meeting

    def get_accessible_meeting(meeting_id: str, account: dict[str, Any]) -> dict[str, Any]:
        meeting = db.get_meeting(meeting_id, include_segments=True)
        if meeting is None:
            raise HTTPException(status_code=404, detail="会议不存在")
        if meeting.get("account_id") != account["id"] and meeting.get("visibility") != "public":
            raise HTTPException(status_code=403, detail="无权查看该会议")
        return meeting

    def get_public_meeting(meeting_id: str) -> dict[str, Any]:
        meeting = db.get_meeting(meeting_id, include_segments=True)
        if meeting is None or meeting.get("visibility") != "public":
            raise HTTPException(status_code=404, detail="公共会议不存在")
        meeting["audio_url"] = f"/api/v1/public/meetings/{meeting_id}/audio"
        meeting["is_owner"] = False
        meeting["speaker_count"] = len(
            {
                segment.get("speaker_id")
                for segment in meeting.get("segments", [])
                if segment.get("speaker_id") is not None
            }
        )
        meeting.pop("account_id", None)
        meeting.pop("owner_device_id", None)
        return meeting

    # ------------------------------------------------------------------ basic routes
    @app.get("/")
    async def root() -> RedirectResponse:
        return RedirectResponse(url="/admin/")

    @app.get("/upload/meeting.apk")
    async def download_meeting_apk() -> FileResponse:
        path = cfg.upload_dir / "meeting.apk"
        if not path.is_file():
            raise HTTPException(status_code=404, detail="安装包尚未上传")
        return FileResponse(
            path,
            media_type="application/vnd.android.package-archive",
            filename="meeting.apk",
            headers={"Cache-Control": "no-cache"},
        )

    @app.get("/api/v1/public/app-download")
    async def public_app_download() -> dict[str, Any]:
        base = cfg.public_base_url.rstrip("/")
        path = cfg.upload_dir / "meeting.apk"
        return {
            "download_url": f"{base}/upload/meeting.apk",
            "admin_url": f"{base}/admin/",
            "exists": path.is_file(),
            "size_bytes": path.stat().st_size if path.is_file() else 0,
        }

    @app.get("/api/v1/public/app-update")
    async def public_app_update() -> dict[str, Any]:
        base = cfg.public_base_url.rstrip("/")
        apk_path = cfg.upload_dir / "meeting.apk"
        metadata_path = cfg.upload_dir / "app-update.json"
        metadata: dict[str, Any] = {}
        if metadata_path.is_file():
            try:
                loaded = json.loads(metadata_path.read_text(encoding="utf-8"))
                if isinstance(loaded, dict):
                    metadata = loaded
            except Exception as error:  # noqa: BLE001 - keep update endpoint usable
                logger.warning("invalid app-update.json: %s", error)
        try:
            version_code = int(metadata.get("version_code") or 0)
        except (TypeError, ValueError):
            version_code = 0
        try:
            size_bytes = int(metadata.get("size_bytes") or 0)
        except (TypeError, ValueError):
            size_bytes = 0
        if size_bytes <= 0 and apk_path.is_file():
            size_bytes = apk_path.stat().st_size
        return {
            "available": version_code > 0 and apk_path.is_file(),
            "version_code": version_code,
            "version_name": str(metadata.get("version_name") or ""),
            "download_url": str(metadata.get("download_url") or f"{base}/upload/meeting.apk"),
            "size_bytes": size_bytes,
            "sha256": str(metadata.get("sha256") or ""),
            "notes": str(metadata.get("notes") or ""),
            "published_at": metadata.get("published_at"),
        }

    @app.get("/api/v1/public/app-qr.svg")
    async def public_app_qr() -> Response:
        import segno

        download_url = f"{cfg.public_base_url.rstrip('/')}/upload/meeting.apk"
        qr = segno.make(download_url, error="m")
        buffer = io.BytesIO()
        qr.save(buffer, kind="svg", scale=4, border=2, xmldecl=False)
        return Response(
            content=buffer.getvalue(),
            media_type="image/svg+xml",
            headers={"Cache-Control": "public, max-age=300"},
        )

    @app.get("/health")
    async def health() -> dict[str, Any]:
        return {
            "status": "ok",
            "version": "2.0.0",
            "asr_provider": cfg.asr_provider,
            "models": model_manager.installed_names(),
            "summary_provider": cfg.summary_provider,
            "summary_model": cfg.summary_model,
            "summary_configured": summary_service.configured(),
            "diarization_enabled": cfg.diarization_enabled,
            "diarization_configured": diarizer.configured(),
            "diarization_model": "pyannote-segmentation-3.0 + 3dspeaker-campplus-zh-cn-16k",
            "vector_enabled": cfg.vector_enabled,
            "embedding_model": cfg.embedding_model,
        }

    # ------------------------------------------------------------------ auth routes
    @app.post("/api/v1/auth/device", response_model=DeviceAccountResponse)
    async def auth_device(request: DeviceRegisterRequest) -> DeviceAccountResponse:
        try:
            account = auth.register_device(
                db,
                device_id=request.device_id,
                device_secret=request.device_secret,
                device_name=request.device_name,
                device_model=request.device_model,
            )
        except auth.AuthError as error:
            raise HTTPException(status_code=401, detail=str(error)) from error
        return _account_payload(account)

    @app.post("/api/v1/auth/code-login", response_model=CodeLoginResponse)
    async def auth_code_login(request: CodeLoginRequest) -> CodeLoginResponse:
        account = auth.login_with_code(db, request.code)
        if account is None:
            raise HTTPException(status_code=401, detail="验证码无效")
        db.touch_account(account["id"])
        token = auth.create_session_token(account["id"], session_secret)
        return CodeLoginResponse(token=token, account=_account_payload(account))

    # ------------------------------------------------------------------ meeting create + websocket
    @app.post("/api/v1/meetings", response_model=CreateMeetingResponse)
    async def create_meeting(
        request: CreateMeetingRequest,
        account: dict[str, Any] = Depends(require_account),
    ) -> CreateMeetingResponse:
        meeting_id = uuid.uuid4().hex
        title = (request.title or "").strip()[:120]
        if not title:
            title = "会议 " + datetime.now().strftime("%m-%d %H:%M")
        created = db.create_meeting(
            meeting_id,
            title,
            client=request.dialect or "android",
            account_id=account["id"],
        )
        language = normalize_language(request.language)
        if language:
            db.update_meeting(meeting_id, language=language)
        return CreateMeetingResponse(
            id=meeting_id,
            title=created.get("title", title),
            created_at=created.get("created_at", utc_now()),
            websocket_path=f"/api/v1/meetings/{meeting_id}/stream",
        )

    @app.websocket("/api/v1/meetings/{meeting_id}/stream")
    async def stream_meeting(
        websocket: WebSocket,
        meeting_id: str,
        token: str | None = Query(default=None),
        session: str | None = Query(default=None),
    ) -> None:
        headers = websocket.headers
        account = (
            account_from_session(headers.get("authorization", "")[7:].strip())
            if headers.get("authorization", "").lower().startswith("bearer ")
            else None
        ) or account_from_session(session) or device_from_headers(
            headers.get("x-device-id"),
            headers.get("x-device-secret"),
            headers.get("x-device-token"),
            token,
        )
        if account is None:
            await websocket.close(code=4401)
            return
        meeting = db.get_meeting(meeting_id)
        if meeting is None:
            await websocket.close(code=4404)
            return
        if meeting.get("account_id") and meeting["account_id"] != account["id"]:
            await websocket.close(code=4403)
            return
        if meeting_id in active_meetings:
            await websocket.close(code=4409)
            return

        active_meetings.add(meeting_id)
        await websocket.accept()
        ws_session: CloudMeetingSession | None = None
        stopped = False
        interrupted = False
        try:
            await _safe_send(websocket, {"type": "status", "stage": "loading_model"})
            try:
                transcriber = await asyncio.to_thread(
                    SessionTranscriber,
                    model_manager,
                    cfg,
                    meeting.get("language"),
                )
            except Exception as error:  # noqa: BLE001 - report model/engine errors to client
                message = str(error)
                logger.exception("failed to create transcriber for meeting %s", meeting_id)
                db.update_meeting(meeting_id, status="failed", error=message, ended_at=utc_now())
                await _safe_send(websocket, {"type": "error", "message": message})
                await websocket.close(code=1011)
                return

            audio_path = cfg.audio_dir / f"{meeting_id}.wav"
            ws_session = CloudMeetingSession(audio_path, transcriber)
            db.update_meeting(
                meeting_id,
                status="recording",
                started_at=utc_now(),
                asr_model=transcriber.model_name,
                audio_file=audio_path.name,
                audio_bytes=0,
            )
            await _safe_send(
                websocket,
                {
                    "type": "ready",
                    "meeting_id": meeting_id,
                    "model": transcriber.model_name,
                    "language": transcriber.language,
                },
            )
            logger.info("meeting stream started id=%s model=%s", meeting_id, transcriber.model_name)

            while True:
                message = await websocket.receive()
                if message["type"] == "websocket.disconnect":
                    interrupted = True
                    break
                data = message.get("bytes")
                if data is not None:
                    try:
                        output = await asyncio.to_thread(ws_session.feed_pcm, data)
                    except Exception as error:  # noqa: BLE001
                        logger.exception("ASR feed failed id=%s", meeting_id)
                        await _safe_send(websocket, {"type": "error", "message": f"转写失败：{error}"})
                        interrupted = True
                        break
                    for segment in output.segments:
                        saved = db.add_segment(
                            meeting_id=meeting_id,
                            start_ms=segment.start_ms,
                            end_ms=segment.end_ms,
                            text=segment.text,
                            language=segment.language,
                            model=segment.model,
                        )
                        await _safe_send(websocket, _segment_event(saved))
                        if segment.language:
                            db.update_meeting(meeting_id, language=segment.language)
                    if output.partial:
                        await _safe_send(websocket, {"type": "partial", "text": output.partial})
                    db.update_meeting(
                        meeting_id,
                        audio_bytes=ws_session.audio_bytes,
                        duration_ms=ws_session.duration_ms,
                    )
                    continue

                text = message.get("text")
                if not text:
                    continue
                try:
                    payload = json.loads(text)
                except json.JSONDecodeError:
                    continue
                kind = payload.get("type")
                if kind == "stop":
                    stopped = True
                    break
                if kind == "pause":
                    ws_session.paused = True
                    await _safe_send(websocket, {"type": "status", "stage": "paused"})
                elif kind == "resume":
                    ws_session.paused = False
                    await _safe_send(websocket, {"type": "status", "stage": "recording"})
                elif kind == "ping":
                    await _safe_send(websocket, {"type": "pong"})

        except WebSocketDisconnect:
            interrupted = True
        except Exception as error:  # noqa: BLE001
            logger.exception("meeting websocket error id=%s", meeting_id)
            interrupted = True
            db.update_meeting(meeting_id, error=str(error))
            await _safe_send(websocket, {"type": "error", "message": str(error)})
        finally:
            if ws_session is not None:
                try:
                    await _finalize_meeting(
                        websocket=websocket,
                        meeting_id=meeting_id,
                        session=ws_session,
                        stopped=stopped,
                        interrupted=interrupted,
                        db=db,
                        diarizer=diarizer,
                        summary_service=summary_service,
                        search_service=search_service,
                        cfg=cfg,
                    )
                except Exception as error:  # noqa: BLE001
                    logger.exception("finalize meeting failed id=%s", meeting_id)
                    db.update_meeting(
                        meeting_id,
                        status="failed",
                        error=f"整理失败：{error}",
                        ended_at=utc_now(),
                    )
                    await _safe_send(websocket, {"type": "error", "message": f"整理失败：{error}"})
            try:
                await websocket.close()
            except Exception:  # noqa: BLE001
                pass
            active_meetings.discard(meeting_id)

    # ------------------------------------------------------------------ account/device API
    @app.get("/api/v1/me/profile")
    async def me_profile(account: dict[str, Any] = Depends(require_account)) -> dict[str, Any]:
        account = db.get_account_by_id(account["id"]) or account
        account = auth.ensure_account_code(db, account)
        own = db.list_account_meetings(account["id"], limit=1000)
        return {
            "account": _account_payload(account).model_dump(),
            "meeting_count": len(own),
            "cabinet_count": len(db.list_cabinets(account["id"])),
        }

    @app.get("/api/v1/me/meetings")
    async def me_meetings(
        limit: int = Query(default=200, ge=1, le=1000),
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        meetings = db.list_account_meetings(account["id"], limit)
        return {"meetings": meetings, "count": len(meetings)}

    @app.get("/api/v1/public/meetings")
    async def public_meetings(
        limit: int = Query(default=200, ge=1, le=1000),
    ) -> dict[str, Any]:
        meetings = db.list_public_meetings(limit)
        for meeting in meetings:
            meeting.pop("account_id", None)
            meeting.pop("owner_device_id", None)
        return {"meetings": meetings, "count": len(meetings)}

    @app.get("/api/v1/public/meetings/{meeting_id}")
    async def public_meeting_detail(meeting_id: str) -> dict[str, Any]:
        return get_public_meeting(meeting_id)

    @app.get("/api/v1/public/meetings/{meeting_id}/audio")
    async def public_meeting_audio(meeting_id: str) -> FileResponse:
        meeting = get_public_meeting(meeting_id)
        audio_file = meeting.get("audio_file")
        if not audio_file:
            raise HTTPException(status_code=404, detail="录音不存在")
        path = (cfg.audio_dir / audio_file).resolve()
        if cfg.audio_dir.resolve() not in path.parents or not path.is_file():
            raise HTTPException(status_code=404, detail="录音不存在")
        return FileResponse(path, media_type="audio/wav", filename=f"{meeting_id}.wav")

    @app.get("/api/v1/me/meetings/{meeting_id}")
    async def me_meeting_detail(
        meeting_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        meeting = get_accessible_meeting(meeting_id, account)
        meeting["audio_url"] = f"/api/v1/me/meetings/{meeting_id}/audio"
        meeting["is_owner"] = meeting.get("account_id") == account["id"]
        meeting["speaker_count"] = len(
            {
                segment.get("speaker_id")
                for segment in meeting.get("segments", [])
                if segment.get("speaker_id") is not None
            }
        )
        return meeting

    @app.get("/api/v1/me/meetings/{meeting_id}/audio")
    async def me_meeting_audio(
        meeting_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> FileResponse:
        meeting = get_accessible_meeting(meeting_id, account)
        audio_file = meeting.get("audio_file")
        if not audio_file:
            raise HTTPException(status_code=404, detail="录音不存在")
        path = (cfg.audio_dir / audio_file).resolve()
        if cfg.audio_dir.resolve() not in path.parents or not path.is_file():
            raise HTTPException(status_code=404, detail="录音不存在")
        return FileResponse(path, media_type="audio/wav", filename=f"{meeting_id}.wav")

    @app.delete("/api/v1/me/meetings/{meeting_id}")
    async def me_delete_meeting(
        meeting_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        meeting = get_owned_meeting(meeting_id, account)
        audio_file = meeting.get("audio_file")
        if audio_file:
            try:
                (cfg.audio_dir / audio_file).unlink(missing_ok=True)
            except OSError:
                pass
        await asyncio.to_thread(vector_service.delete_meeting, meeting_id)
        return {"ok": db.delete_meeting(meeting_id), "id": meeting_id}

    @app.post("/api/v1/me/meetings/{meeting_id}/share")
    async def me_share_meeting(
        meeting_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        get_owned_meeting(meeting_id, account)
        db.set_meeting_visibility(meeting_id, "public")
        await asyncio.to_thread(vector_service.update_visibility, meeting_id, "public")
        return db.get_meeting(meeting_id) or {}

    @app.delete("/api/v1/me/meetings/{meeting_id}/share")
    async def me_unshare_meeting(
        meeting_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        get_owned_meeting(meeting_id, account)
        db.set_meeting_visibility(meeting_id, "private")
        await asyncio.to_thread(vector_service.update_visibility, meeting_id, "private")
        return db.get_meeting(meeting_id) or {}

    @app.put("/api/v1/me/meetings/{meeting_id}/visibility")
    async def me_set_visibility(
        meeting_id: str,
        request: VisibilityRequest,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        get_owned_meeting(meeting_id, account)
        db.set_meeting_visibility(meeting_id, request.visibility)
        await asyncio.to_thread(vector_service.update_visibility, meeting_id, request.visibility)
        return db.get_meeting(meeting_id) or {}

    @app.post("/api/v1/me/meetings/{meeting_id}/oa-task")
    async def me_generate_oa_task(
        meeting_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        meeting = get_owned_meeting(meeting_id, account)
        existing = meeting.get("oa_task_id")
        task_id = existing or f"OA-{datetime.now().strftime('%Y%m%d')}-{uuid.uuid4().hex[:6].upper()}"
        if not existing:
            db.set_oa_task(meeting_id, task_id)
        updated = db.get_meeting(meeting_id) or meeting
        return {
            "ok": True,
            "task_id": task_id,
            "synced_at": updated.get("oa_synced_at"),
            "message": "已生成 OA 任务待办（模拟成功）",
        }

    # ------------------------------------------------------------------ cabinets & search
    @app.get("/api/v1/me/cabinets")
    async def me_cabinets(account: dict[str, Any] = Depends(require_account)) -> dict[str, Any]:
        cabinets = db.list_cabinets(account["id"])
        return {"cabinets": cabinets, "count": len(cabinets)}

    @app.post("/api/v1/me/cabinets")
    async def me_create_cabinet(
        request: CabinetCreateRequest,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        cabinet = db.create_cabinet(account["id"], request.name.strip(), request.description.strip())
        return cabinet

    @app.put("/api/v1/me/cabinets/{cabinet_id}")
    async def me_update_cabinet(
        cabinet_id: str,
        request: CabinetUpdateRequest,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        cabinet = db.update_cabinet(cabinet_id, account["id"], request.name.strip(), request.description.strip())
        if cabinet is None:
            raise HTTPException(status_code=404, detail="文件柜不存在")
        return cabinet

    @app.delete("/api/v1/me/cabinets/{cabinet_id}")
    async def me_delete_cabinet(
        cabinet_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        deleted = db.delete_cabinet(cabinet_id, account["id"])
        if not deleted:
            raise HTTPException(status_code=404, detail="文件柜不存在")
        return {"ok": True, "id": cabinet_id}

    @app.put("/api/v1/me/meetings/{meeting_id}/cabinet")
    async def me_assign_cabinet(
        meeting_id: str,
        request: CabinetAssignRequest,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        get_owned_meeting(meeting_id, account)
        if request.cabinet_id:
            cabinet = db.get_cabinet(request.cabinet_id)
            if cabinet is None or cabinet.get("account_id") != account["id"]:
                raise HTTPException(status_code=400, detail="文件柜不存在")
        db.set_meeting_cabinet(meeting_id, request.cabinet_id)
        return db.get_meeting(meeting_id) or {}

    @app.post("/api/v1/me/meetings/{meeting_id}/auto-file")
    async def me_auto_file(
        meeting_id: str,
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        get_owned_meeting(meeting_id, account)
        return await asyncio.to_thread(search_service.auto_file, meeting_id, account["id"])

    @app.get("/api/v1/me/search")
    async def me_search(
        q: str = Query(default="", max_length=300),
        cabinet_id: str | None = Query(default=None),
        limit: int = Query(default=30, ge=1, le=100),
        account: dict[str, Any] = Depends(require_account),
    ) -> dict[str, Any]:
        if cabinet_id:
            cabinet = db.get_cabinet(cabinet_id)
            if cabinet is None or cabinet.get("account_id") != account["id"]:
                raise HTTPException(status_code=400, detail="文件柜不存在")
        return await asyncio.to_thread(search_service.search, account["id"], q, cabinet_id, limit)

    # ------------------------------------------------------------------ legacy admin API
    @app.get("/api/v1/admin/meetings", dependencies=[Depends(require_admin)])
    async def admin_list_meetings(limit: int = Query(default=100, ge=1, le=500)) -> dict[str, Any]:
        meetings = db.list_meetings(limit)
        return {"meetings": meetings, "count": len(meetings)}

    @app.get("/api/v1/admin/meetings/{meeting_id}", dependencies=[Depends(require_admin)])
    async def admin_get_meeting(meeting_id: str) -> dict[str, Any]:
        meeting = db.get_meeting(meeting_id, include_segments=True)
        if meeting is None:
            raise HTTPException(status_code=404, detail="meeting not found")
        return meeting

    @app.get("/api/v1/admin/meetings/{meeting_id}/audio", dependencies=[Depends(require_admin)])
    async def admin_get_audio(meeting_id: str) -> FileResponse:
        meeting = db.get_meeting(meeting_id)
        if meeting is None:
            raise HTTPException(status_code=404, detail="meeting not found")
        audio_file = meeting.get("audio_file")
        if not audio_file:
            raise HTTPException(status_code=404, detail="audio not found")
        path = (cfg.audio_dir / audio_file).resolve()
        if cfg.audio_dir.resolve() not in path.parents or not path.is_file():
            raise HTTPException(status_code=404, detail="audio not found")
        return FileResponse(path, media_type="audio/wav", filename=f"{meeting_id}.wav")

    @app.delete("/api/v1/admin/meetings/{meeting_id}", dependencies=[Depends(require_admin)])
    async def admin_delete_meeting(meeting_id: str) -> dict[str, Any]:
        meeting = db.get_meeting(meeting_id)
        if meeting is None:
            raise HTTPException(status_code=404, detail="meeting not found")
        audio_file = meeting.get("audio_file")
        if audio_file:
            try:
                (cfg.audio_dir / audio_file).unlink(missing_ok=True)
            except OSError:
                pass
        await asyncio.to_thread(vector_service.delete_meeting, meeting_id)
        deleted = db.delete_meeting(meeting_id)
        return {"ok": deleted, "id": meeting_id}

    if ADMIN_DIR.is_dir():
        app.mount("/admin", StaticFiles(directory=str(ADMIN_DIR), html=True), name="admin")

    return app


async def _finalize_meeting(
    *,
    websocket: WebSocket,
    meeting_id: str,
    session: CloudMeetingSession,
    stopped: bool,
    interrupted: bool,
    db: MeetingDb,
    diarizer: Diarizer,
    summary_service: SummaryService,
    search_service: SearchService,
    cfg: Settings,
) -> None:
    segments: list[dict[str, Any]]
    try:
        flushed, duration_ms, audio_bytes = await asyncio.to_thread(session.flush)
    finally:
        session.close()

    for segment in flushed:
        saved = db.add_segment(
            meeting_id=meeting_id,
            start_ms=segment.start_ms,
            end_ms=segment.end_ms,
            text=segment.text,
            language=segment.language,
            model=segment.model,
        )
        await _safe_send(websocket, _segment_event(saved))

    db.update_meeting(
        meeting_id,
        status="finalizing",
        duration_ms=duration_ms,
        audio_bytes=audio_bytes,
        ended_at=utc_now(),
        asr_model=session.transcriber.model_name,
    )
    if session.transcriber.language:
        db.update_meeting(meeting_id, language=session.transcriber.language)

    if diarizer.configured():
        await _safe_send(websocket, {"type": "status", "stage": "diarizing"})
        try:
            meeting_for_speakers = db.get_meeting(meeting_id, include_segments=True) or {}
            audio_file = meeting_for_speakers.get("audio_file")
            audio_path = cfg.audio_dir / audio_file if audio_file else cfg.audio_dir / "__missing__"
            transcript_segments = meeting_for_speakers.get("segments") or []
            diarization = await asyncio.to_thread(
                diarizer.diarize_wav,
                audio_path,
                transcript_segments,
            )
            if diarization.status == "ready":
                assignments = diarization.assignments or assign_speakers(
                    transcript_segments,
                    diarization.turns,
                )
                updated = db.update_segment_speakers(meeting_id, assignments)
                logger.info(
                    "diarization finished id=%s mode=%s speakers=%d turns=%d assigned=%d elapsed_ms=%d",
                    meeting_id,
                    cfg.diarization_mode,
                    diarization.speaker_count,
                    len(diarization.turns),
                    updated,
                    diarization.elapsed_ms,
                )
            else:
                logger.warning(
                    "diarization skipped id=%s mode=%s status=%s error=%s",
                    meeting_id,
                    cfg.diarization_mode,
                    diarization.status,
                    diarization.error,
                )
        except Exception as error:  # noqa: BLE001 - speaker labels are optional
            logger.exception("diarization failed id=%s", meeting_id)

    await _safe_send(websocket, {"type": "status", "stage": "summarizing"})

    meeting = db.get_meeting(meeting_id, include_segments=True) or {}
    transcript_segments = meeting.get("segments") or []
    outcome = await summary_service.summarize(meeting.get("title", ""), transcript_segments)

    final_status = "completed" if stopped else "interrupted"
    summary_status = outcome.status
    error = outcome.error
    if outcome.status == "ready":
        summary_status = "ready"
    elif outcome.status == "not_configured":
        summary_status = "not_configured"
    elif outcome.status == "empty_transcript":
        summary_status = "empty_transcript"
    else:
        summary_status = "failed"

    db.update_meeting(
        meeting_id,
        status=final_status,
        summary_status=summary_status,
        summary_markdown=outcome.markdown,
        summary_model=outcome.model or cfg.summary_model,
        error=error,
    )
    try:
        await asyncio.to_thread(search_service.index_meeting, meeting_id)
        meeting_after = db.get_meeting(meeting_id)
        if (
            meeting_after
            and meeting_after.get("account_id")
            and not meeting_after.get("cabinet_id")
            and (meeting_after.get("summary_markdown") or transcript_segments)
        ):
            await asyncio.to_thread(
                search_service.auto_file,
                meeting_id,
                meeting_after["account_id"],
            )
    except Exception as error:  # noqa: BLE001 - index failures never block meeting completion
        logger.warning("post-meeting indexing failed id=%s: %s", meeting_id, error)

    logger.info(
        "meeting finished id=%s status=%s segments=%d duration_ms=%d summary=%s",
        meeting_id,
        final_status,
        len(transcript_segments),
        duration_ms,
        summary_status,
    )
    await _safe_send(
        websocket,
        {
            "type": "done",
            "meeting_id": meeting_id,
            "status": final_status,
            "summary_status": summary_status,
            "summary": outcome.markdown,
            "summary_model": outcome.model or cfg.summary_model,
            "duration_ms": duration_ms,
            "segments": [
                {
                    "id": segment.get("id"),
                    "start_ms": segment.get("start_ms", 0),
                    "end_ms": segment.get("end_ms", 0),
                    "text": segment.get("text", ""),
                    "language": segment.get("language"),
                    "model": segment.get("model"),
                    "speaker_id": segment.get("speaker_id"),
                }
                for segment in transcript_segments
            ],
        },
    )


app = create_app()
