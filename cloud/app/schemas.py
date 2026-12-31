from __future__ import annotations

from typing import Literal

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


class DeviceRegisterRequest(BaseModel):
    device_id: str = Field(min_length=4, max_length=128)
    device_secret: str = Field(min_length=8, max_length=256)
    device_name: str | None = Field(default=None, max_length=80)
    device_model: str | None = Field(default=None, max_length=80)


class DeviceAccountResponse(BaseModel):
    account_id: str
    device_id: str
    verification_code: str
    device_name: str | None = None
    device_model: str | None = None


class CodeLoginRequest(BaseModel):
    code: str = Field(min_length=2, max_length=2, pattern=r"^\d{2}$")


class CodeLoginResponse(BaseModel):
    token: str
    account: DeviceAccountResponse


class VisibilityRequest(BaseModel):
    visibility: Literal["private", "public"]


class CabinetCreateRequest(BaseModel):
    name: str = Field(min_length=1, max_length=60)
    description: str = Field(default="", max_length=300)


class CabinetUpdateRequest(BaseModel):
    name: str = Field(min_length=1, max_length=60)
    description: str = Field(default="", max_length=300)


class CabinetAssignRequest(BaseModel):
    cabinet_id: str | None = None
