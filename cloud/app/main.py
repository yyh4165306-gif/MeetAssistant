from __future__ import annotations

import asyncio
import json
import logging
import uuid
from datetime import datetime
from pathlib import Path
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, RedirectResponse
from fastapi.staticfiles import StaticFiles

from .asr import ModelManager, Segment, SessionTranscriber, normalize_language
from .config import Settings, load_settings
from .db import MeetingDb, utc_now
from .schemas import CreateMeetingRequest, CreateMeetingResponse
from .session import CloudMeetingSession
from .summary import SummaryService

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
    }


async def _safe_send(websocket: WebSocket, payload: dict[str, Any]) -> bool:
    try:
        await websocket.send_json(payload)
        return True
    except Exception:  # noqa: BLE001 - client may already be gone
        return False


def create_app(settings: Settings | None = None) -> FastAPI:
    cfg = settings or load_settings()
    db = MeetingDb(cfg.db_path)
    model_manager = ModelManager(cfg.models_dir)
    summary_service = SummaryService(cfg)
    active_meetings: set[str] = set()

    app = FastAPI(title="MeetAssistant Cloud", version="1.0.0")
    app.state.settings = cfg
    app.state.db = db
    app.state.model_manager = model_manager
    app.state.summary_service = summary_service
    app.state.active_meetings = active_meetings

    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_credentials=False,
        allow_methods=["*"],
        allow_headers=["*"],
    )

    def device_authorized(header_token: str | None, query_token: str | None) -> bool:
        if not cfg.device_token:
            return True
        supplied = header_token or query_token or ""
        return supplied == cfg.device_token

    def require_device(
        x_device_token: str | None = Header(default=None),
        token: str | None = Query(default=None),
    ) -> None:
        if not device_authorized(x_device_token, token):
            raise HTTPException(status_code=401, detail="invalid device token")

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

    @app.get("/")
    async def root() -> RedirectResponse:
        return RedirectResponse(url="/admin/")

    @app.get("/health")
    async def health() -> dict[str, Any]:
        return {
            "status": "ok",
            "version": "1.0.0",
            "asr_provider": cfg.asr_provider,
            "models": model_manager.installed_names(),
            "summary_provider": cfg.summary_provider,
            "summary_model": cfg.summary_model,
            "summary_configured": summary_service.configured(),
        }

    @app.post("/api/v1/meetings", response_model=CreateMeetingResponse, dependencies=[Depends(require_device)])
    async def create_meeting(request: CreateMeetingRequest) -> CreateMeetingResponse:
        meeting_id = uuid.uuid4().hex
        title = (request.title or "").strip()[:120]
        if not title:
            title = "会议 " + datetime.now().strftime("%m-%d %H:%M")
        created = db.create_meeting(meeting_id, title, client=request.dialect or "android")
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
    ) -> None:
        header_token = websocket.headers.get("x-device-token")
        if not device_authorized(header_token, token):
            await websocket.close(code=4401)
            return
        meeting = db.get_meeting(meeting_id)
        if meeting is None:
            await websocket.close(code=4404)
            return
        if meeting_id in active_meetings:
            await websocket.close(code=4409)
            return

        active_meetings.add(meeting_id)
        await websocket.accept()
        session: CloudMeetingSession | None = None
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
            session = CloudMeetingSession(audio_path, transcriber)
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
            logger.info(
                "meeting stream started id=%s model=%s",
                meeting_id,
                transcriber.model_name,
            )

            while True:
                message = await websocket.receive()
                if message["type"] == "websocket.disconnect":
                    interrupted = True
                    break
                data = message.get("bytes")
                if data is not None:
                    try:
                        output = await asyncio.to_thread(session.feed_pcm, data)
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
                        audio_bytes=session.audio_bytes,
                        duration_ms=session.duration_ms,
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
                    session.paused = True
                    await _safe_send(websocket, {"type": "status", "stage": "paused"})
                elif kind == "resume":
                    session.paused = False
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
            if session is not None:
                try:
                    await _finalize_meeting(
                        websocket=websocket,
                        meeting_id=meeting_id,
                        session=session,
                        stopped=stopped,
                        interrupted=interrupted,
                        db=db,
                        summary_service=summary_service,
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
            path = cfg.audio_dir / audio_file
            try:
                path.unlink(missing_ok=True)
            except OSError:
                pass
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
    summary_service: SummaryService,
    cfg: Settings,
) -> None:
    segments: list[Segment]
    try:
        segments, duration_ms, audio_bytes = await asyncio.to_thread(session.flush)
    finally:
        session.close()

    for segment in segments:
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
                }
                for segment in transcript_segments
            ],
        },
    )


app = create_app()
