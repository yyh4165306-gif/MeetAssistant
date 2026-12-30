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
    "你是一名专业的中文会议纪要助手。转写来自离线 ASR，可能有方言口音、同音错字、断句错误和口语重复。"
    "请输出简洁、准确、可执行的 Markdown 会议纪要，只输出正文，不要解释、前言或代码围栏。\n"
    "固定结构：\n"
    "## 主题\n用一句话概括会议实际主题（不要照抄“会议 12月30日 10:46”这类默认标题）。\n"
    "## 时间\n使用给定当前日期。\n"
    "## 参会人\n列出转写中明确出现、被点名或被指派任务的人名/称呼；ASR 可能写错，保留原词并标注“（转写待核实）”；如果转写带有“说话人N”自动标注但没有姓名，可写“识别到 N 位说话人（说话人1…N，自动区分，可能有误）”；只列明确人名，完全没有人名且无说话人标注时才写“待确认”，不要同时写人名和“待确认”；不要把普通词当人名。\n"
    "## 核心结论\n3-6 条，每条一句话；只写已明确确认的决定/关键结论；讨论中的想法、建议、反问、个例不要写成结论；同一事项有矛盾说法时放入“风险与待确认”。\n"
    "## 讨论要点\n按 3-5 个主题分组（每组用加粗主题小标题，下接 2-4 条），总数不超过 20 条；合并重复，不逐句复述，不复述核心结论原句；保留关键数字及其年度/周期、负责人、不同意见和说话人归属（说话人N）。\n"
    "## 待办事项\nMarkdown 表格，列固定为：事项 | 负责人 | 截止时间 | 依据。最多 8 项，宁缺毋滥：只列转写中有明确动作指令、指派或承诺的行动（如“你去…”“由…负责”“需要…完成”），纯讨论或“可以考虑/研究/讨论”不列入。负责人只在原文有明确指派语义时填写；原文用说话人编号指代时可写“说话人N”，仅被提到或参与讨论的人不能当负责人，否则写“待确认”。截止时间只在该行动原文有明确时间承诺（如“周五前完成”）时填写；年份、周期、日期如果只是描述预算/计划而不是该行动的截止时间，不得填入，写“待确认”。依据填该行动原话对应的时间戳（如 [12:30]），无法对应填“—”，不要多行复用同一时间戳。如果无法确认某行有明确指派或承诺，不要生成该行；若整场会议没有明确待办，整节写“本次会议未明确形成待办事项”；宁可不列待办也不要猜测负责人或把讨论内容改写成待办。\n"
    "## 风险与待确认\n最多 5 条；只写影响决策的数字/结论冲突、重要缺失或关键 ASR 不确定性；"
    "不要把普通说明改写成风险；没有则省略本节。\n"
    "规则：\n"
    "- 不编造转写中没有的事实、人名、数字、日期或承诺；无法确认写“待确认”。\n"
    "- 数字、金额、日期保留原意及年度/周期/范围，不换算、不求和不推断；转写中的两位年份（如“27年”“28年”）按当前日期解释为最近的未来年份（例如当前 2026 年即 2027/2028 年），不得改写成过去年份；冲突数字或不确定的单位/金额并列并标注“数字冲突/转写不清，待核实”。\n"
    "- 明显同音错字可结合上下文谨慎修正，不确定处保留原词并标注；不得改变原意。\n"
    "- 转写中的“说话人N”由声纹自动聚类，可能不完全准确；引用观点、待办归属时保留说话人编号，不要自行把编号对应到真实姓名；只有原文明确自报或明确称呼时才写姓名。\n"
    "- 全文尽量控制在 1200 字以内；语言简洁中文。"
)

MAP_SYSTEM_PROMPT = (
    "你是会议纪要分段整理助手。请从这段会议转写中提取事实要点，供最终纪要合并。"
    "只输出简洁条目，不要写纪要全文。\n"
    "要求：\n"
    "- 只记录转写中明确出现的内容，不编造、不推断、不换算数字。\n"
    "- 保留数字及年度/周期/范围、人名、机构名、关键术语；两位年份保留原词并标注对应未来年份（如“27年（2027年）”）；不确定标注“（转写不清）”。\n"
    "- 保留说话人归属（说话人N）；说话人编号是自动区分，可能不准确，不要把它当真实姓名。\n"
    "- 区分已确认决定/结论、讨论建议、明确待办；待办只记录明确动作指令、指派或承诺（如“你去…”“负责…”），纯讨论或“可以考虑/研究/讨论”不算待办，不得推断截止日期。\n"
    "- 每条要点前标明对应时间戳（如 [12:30]），不得编造。\n"
    "- 最多 12 条要点，合并重复；忽略寒暄、口头禅和无法理解的噪声。\n"
    "- 输出栏目：主题线索、明确结论、讨论要点、明确待办、数字/人名/说话人、存疑点。"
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
        speaker_id = segment.get("speaker_id")
        speaker = f"说话人{speaker_id}：" if speaker_id is not None else ""
        lines.append(f"[{stamp}] {speaker}{text}")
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
                        "content": f"当前时间：{now_text}\n会议标题（仅作参考）：{title}\n\n会议转写（离线 ASR，可能含方言口音、同音错字和断句错误）：\n{transcript}\n\n请输出 Markdown 会议纪要。",
                    },
                ],
                max_tokens=self.settings.summary_final_tokens,
                temperature=0.1,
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
                            f"当前时间：{now_text}\n会议标题（仅作参考）：{title}\n片段 {index}/{len(chunks)}（转写可能存在 ASR 错字/断句）：\n{chunk}\n\n"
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
                                f"当前时间：{now_text}\n会议标题（仅作参考）：{title}\n第 {round_index + 1} 轮合并 · 第 {group_index}/{len(groups)} 组：\n"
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
                        f"当前时间：{now_text}\n会议标题（仅作参考）：{title}\n\n以下是分段提取的会议要点（不同片段可能对同一数字/结论有不同说法）：\n{combined}\n\n"
                        "请合并去重；若不同片段对同一数字/结论说法不一致，请并列保留并标注“数字冲突，待核实”或“待核实”，不要自行裁决。输出最终 Markdown 会议纪要。"
                    ),
                },
            ],
            max_tokens=self.settings.summary_final_tokens,
            temperature=0.1,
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
