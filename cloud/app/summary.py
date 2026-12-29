from __future__ import annotations

import logging
from dataclasses import dataclass
from datetime import datetime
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

MAP_SYSTEM_PROMPT = (
    "你是会议纪要整理助手。请从给定的会议转写片段中提取关键信息，供后续合并成最终会议纪要。"
    "只记录片段中明确出现的内容，不要编造。请用简洁的中文条目输出：讨论主题、关键结论、重要数字/决定、"
    "待办事项（事项/负责人/截止时间，无法确认写待确认）、发言人线索。"
)


def format_transcript(segments: list[dict[str, Any]], max_chars: int | None = None) -> str:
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
    if max_chars is not None and max_chars > 0 and len(transcript) > max_chars:
        transcript = transcript[:max_chars] + "\n…（转写内容过长，后续已截断）"
    return transcript


def split_transcript_chunks(transcript: str, chunk_chars: int) -> list[str]:
    """Splits long transcripts on line boundaries into LLM-sized chunks."""
    if chunk_chars <= 0:
        return [transcript]
    lines = transcript.splitlines()
    chunks: list[str] = []
    current: list[str] = []
    size = 0
    for line in lines:
        line_size = len(line) + 1
        if current and size + line_size > chunk_chars:
            chunks.append("\n".join(current))
            current = []
            size = 0
        if line_size > chunk_chars:
            # A single oversized line: append what fits then hard-split the rest.
            if current:
                chunks.append("\n".join(current))
                current = []
                size = 0
            remaining = line
            while len(remaining) > chunk_chars:
                chunks.append(remaining[:chunk_chars])
                remaining = remaining[chunk_chars:]
            if remaining:
                current.append(remaining)
                size = len(remaining)
            continue
        current.append(line)
        size += line_size
    if current:
        chunks.append("\n".join(current))
    return [chunk for chunk in chunks if chunk.strip()]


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
        now_text = datetime.now().astimezone().strftime("%Y-%m-%d %H:%M")
        chunk_chars = max(1000, self.settings.summary_chunk_chars)
        if len(transcript) <= chunk_chars:
            content, error = await self._chat(
                messages=[
                    {"role": "system", "content": SYSTEM_PROMPT},
                    {
                        "role": "user",
                        "content": f"当前时间：{now_text}\n会议标题：{title}\n\n会议转写：\n{transcript}\n\n请输出 Markdown 会议纪要。",
                    },
                ],
                max_tokens=self.settings.summary_final_tokens,
                temperature=0.2,
            )
            return self._outcome(content, error)

        chunks = split_transcript_chunks(transcript, chunk_chars)
        partials: list[str] = []
        for index, chunk in enumerate(chunks, start=1):
            content, error = await self._chat(
                messages=[
                    {"role": "system", "content": MAP_SYSTEM_PROMPT},
                    {
                        "role": "user",
                        "content": (
                            f"当前时间：{now_text}\n会议标题：{title}\n片段 {index}/{len(chunks)}：\n{chunk}\n\n"
                            "请提取该片段的关键要点、结论、待办和重要数字。"
                        ),
                    },
                ],
                max_tokens=self.settings.summary_map_tokens,
                temperature=0.1,
            )
            if error is not None:
                return self._outcome(None, f"分段 {index}/{len(chunks)} 处理失败：{error}")
            partials.append(f"### 片段 {index}/{len(chunks)} 要点\n{content}")

        combined = "\n\n".join(partials)
        max_chars = self.settings.summary_max_chars
        if max_chars > 0 and len(combined) > max_chars:
            combined = combined[:max_chars] + "\n…（要点过长，后续已截断）"
        # Keep the reduce prompt inside the local model's context window by merging partial
        # notes in batches when a long meeting produced many chunks.
        round_index = 0
        while len(combined) > chunk_chars and round_index < 4:
            groups = split_transcript_chunks(combined, chunk_chars)
            merged: list[str] = []
            for group_index, group in enumerate(groups, start=1):
                content, error = await self._chat(
                    messages=[
                        {"role": "system", "content": MAP_SYSTEM_PROMPT},
                        {
                            "role": "user",
                            "content": (
                                f"当前时间：{now_text}\n会议标题：{title}\n第 {round_index + 1} 轮合并 · 第 {group_index}/{len(groups)} 组：\n"
                                f"{group}\n\n请合并去重并提炼关键要点、结论、待办和重要数字。"
                            ),
                        },
                    ],
                    max_tokens=self.settings.summary_map_tokens,
                    temperature=0.1,
                )
                if error is not None:
                    return self._outcome(None, f"要点合并失败：{error}")
                merged.append(f"### 合并要点 {round_index + 1}-{group_index}\n{content}")
            combined = "\n\n".join(merged)
            round_index += 1
        if len(combined) > chunk_chars:
            combined = combined[:chunk_chars]
        content, error = await self._chat(
            messages=[
                {"role": "system", "content": SYSTEM_PROMPT},
                {
                    "role": "user",
                    "content": (
                        f"当前时间：{now_text}\n会议标题：{title}\n\n以下是分段提取的会议要点：\n{combined}\n\n"
                        "请合并去重，输出最终 Markdown 会议纪要。"
                    ),
                },
            ],
            max_tokens=self.settings.summary_final_tokens,
            temperature=0.2,
        )
        return self._outcome(content, error)

    def _outcome(self, content: str | None, error: str | None) -> SummaryOutcome:
        if error is not None:
            return SummaryOutcome(status="failed", error=error, model=self.settings.summary_model)
        return SummaryOutcome(status="ready", markdown=content, model=self.settings.summary_model)

    async def _chat(
        self,
        *,
        messages: list[dict[str, str]],
        max_tokens: int,
        temperature: float,
    ) -> tuple[str | None, str | None]:
        url = self.settings.summary_base_url.rstrip("/") + "/chat/completions"
        headers = {"Content-Type": "application/json"}
        api_key = self.settings.summary_api_key.strip()
        if api_key:
            headers["Authorization"] = f"Bearer {api_key}"
        payload = {
            "model": self.settings.summary_model,
            "messages": messages,
            "temperature": temperature,
            "max_tokens": max_tokens,
            "stream": False,
        }
        last_error = "未知错误"
        for attempt in range(2):
            try:
                async with httpx.AsyncClient(timeout=self.settings.summary_timeout_seconds) as client:
                    response = await client.post(url, headers=headers, json=payload)
                if response.status_code >= 500 and attempt == 0:
                    last_error = f"LLM HTTP {response.status_code}: {response.text[:300]}"
                    continue
                if response.status_code >= 400:
                    message = f"LLM HTTP {response.status_code}: {response.text[:300]}"
                    logger.warning("summary failed: %s", message)
                    return None, message
                data = response.json()
                content = (
                    data.get("choices", [{}])[0]
                    .get("message", {})
                    .get("content", "")
                )
                content = (content or "").strip()
                if not content:
                    return None, "LLM 返回了空内容"
                return content, None
            except Exception as error:  # noqa: BLE001 - report any provider/network error
                last_error = f"{type(error).__name__}: {error}"
                logger.warning("summary request attempt %d failed: %s", attempt + 1, last_error)
        return None, last_error
