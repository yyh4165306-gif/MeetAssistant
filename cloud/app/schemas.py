from __future__ import annotations

from pydantic import BaseModel, Field


class CreateMeetingRequest(BaseModel):
    title: str | None = Field(default=None, max_length=120)
    language: str | None = Field(default=None, max_length=16)
    dialect: str | None = Field(default=None, max_length=32)


class CreateMeetingResponse(BaseModel):
    id: str
    title: str
    created_at: str
    websocket_path: str
