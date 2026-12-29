from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Any

import httpx

from .config import Settings

logger = logging.getLogger("meeting_cloud.summary")


@dataclass
class SummaryOutcome:
    status: str  # ready | failed | not_configured | empty_transcript
    markdown: str | None = None
    model: str | None = None
    error: str | None = None


SYSTEM_PROMPT = (
    "你是一名专业的中文会议纪要助手。请根据会议转写内容生成结构清晰、忠于原文的 Markdown 纪要。"
    "不要编造转写中没有的信息；无法确认的内容标注“待确认”。"
    "建议包含：## 主题、## 时间、## 参会人（如无法判断写待确认）、## 核心结论、## 讨论要点、## 待办事项。"
    "待办事项使用 Markdown 表格列出事项、负责人、截止时间，无法确认时填“待确认”。"
)


def format_transcript(segments: list[dict[str, Any]], max_chars: int) -> str:
    lines = []
    for segment in segments:
        text = (segment.get("text") or "").strip()
        if not text:
            continue
        start_ms = int(segment.get("start_ms") or 0)
        seconds = max(0, start_ms // 1000)
        stamp = f"{seconds // 60:02d}:{seconds % 60:02d}"
        lines.append(f"[{stamp}] {text}")
    transcript = "\n".join(lines)
    if len(transcript) > max_chars:
        transcript = transcript[:max_chars] + "\n…（转写内容过长，后续已截断）"
    return transcript


class SummaryService:
    def __init__(self, settings: Settings):
        self.settings = settings

    def configured(self) -> bool:
        s = self.settings
        if s.summary_provider == "none":
            return False
        if not s.summary_base_url.strip() or not s.summary_model.strip():
            return False
        if s.summary_provider == "deepseek" and not s.summary_api_key.strip():
            return False
        return True

    async def summarize(self, title: str, segments: list[dict[str, Any]]) -> SummaryOutcome:
        if not segments or not any((segment.get("text") or "").strip() for segment in segments):
            return SummaryOutcome(status="empty_transcript")
        if not self.configured():
            return SummaryOutcome(status="not_configured")

        transcript = format_transcript(segments, self.settings.summary_max_chars)
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            {
                "role": "user",
                "content": f"会议标题：{title}\n\n会议转写：\n{transcript}\n\n请输出 Markdown 会议纪要。",
            },
        ]
        url = self.settings.summary_base_url.rstrip("/") + "/chat/completions"
        headers = {"Content-Type": "application/json"}
        api_key = self.settings.summary_api_key.strip()
        if api_key:
            headers["Authorization"] = f"Bearer {api_key}"
        payload = {
            "model": self.settings.summary_model,
            "messages": messages,
            "temperature": 0.2,
            "stream": False,
        }
        try:
            async with httpx.AsyncClient(timeout=self.settings.summary_timeout_seconds) as client:
                response = await client.post(url, headers=headers, json=payload)
            if response.status_code >= 400:
                message = f"LLM HTTP {response.status_code}: {response.text[:300]}"
                logger.warning("summary failed: %s", message)
                return SummaryOutcome(status="failed", error=message, model=self.settings.summary_model)
            data = response.json()
            content = (
                data.get("choices", [{}])[0]
                .get("message", {})
                .get("content", "")
            )
            content = (content or "").strip()
            if not content:
                return SummaryOutcome(
                    status="failed",
                    error="LLM 返回了空内容",
                    model=self.settings.summary_model,
                )
            return SummaryOutcome(status="ready", markdown=content, model=self.settings.summary_model)
        except Exception as error:  # noqa: BLE001 - report any provider/network error
            message = f"{type(error).__name__}: {error}"
            logger.warning("summary request error: %s", message)
            return SummaryOutcome(status="failed", error=message, model=self.settings.summary_model)
