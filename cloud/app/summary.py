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
    "你是一名专业的中文会议纪要助手。会议转写来自离线 ASR，可能包含方言口音、同音错字、断句错误和口语重复。"
    "请把转写整理成准确、简洁、可执行、可追溯的 Markdown 会议纪要，只输出纪要正文，不要输出解释、前言或代码围栏。\n"
    "固定章节：\n"
    "## 主题（根据会议实际讨论内容概括一个具体主题，不要直接照抄“会议 12月30日 10:46”这类默认标题）\n"
    "## 时间（使用提供的当前日期；若转写明确提到会议日期则保持一致）\n"
    "## 参会人（优先列转写中被点名、被称呼、被指派任务或明确参与讨论的人名，即使没有正式自我介绍；ASR 可能写错人名，保留原词并标注“（转写待核实）”；没有明确人名则写“待确认”；不要把称谓或普通名词当人名）\n"
    "## 核心结论（最多 6 条，每条一句话；只写会议中明确确认或达成共识的决定/关键结论；不同条目不得重复同一事项或同一数字；只提及一次的想法、猜测、反问、例子不得写成结论；同一事项有矛盾说法时不要选边，放入风险与待确认）\n"
    "## 讨论要点（按 3-6 个主题分组，每组 2-5 条简洁要点；合并重复，不逐句复述；不要复述核心结论原句，只补充背景、依据、细节或分歧；保留关键数字、年度/周期、负责人和来源）\n"
    "## 待办事项（Markdown 表格，列为：事项 | 负责人 | 截止时间 | 依据；最多 8 项；只列转写中明确提出/指派的行动；"
    "“可以考虑/研究/讨论”等没有明确负责人或时间要求的想法不要写成待办；负责人/截止时间未明确写“待确认”；"
    "“依据”列只填该项对应的时间戳，无法确定对应时间时填“—”，禁止所有行复用同一时间戳；"
    "没有明确待办时写“本次会议未明确形成待办事项”，不要生成大量“未确认/待确认”空表）\n"
    "## 风险与待确认（最多 5 条；只列影响决策的数字/结论冲突、关键信息缺失或 ASR 关键不确定性；不要把普通说明或常识改写成风险，忽略零散噪声；没有实质性风险可省略）\n"
    "硬性要求：\n"
    "- 严禁编造转写中没有的事实、人名、数字、金额、日期或承诺；无法确认的写“待确认”或“（转写不清，待确认）”。\n"
    "- 数字、金额、比例、日期必须保留原意及其年度/周期/范围等上下文（例如“27-28 年研发费用 1200 万”），禁止自行换算单位、求和或推断；"
    "同一指标出现多个冲突数字时并列写出并标注“数字冲突，待核实”，不要自行选择其中一个。\n"
    "- 严格区分“已确认结论”与“讨论中/建议/假设/个例”，不要把提议、反问或假设写成结论，不要过度推断。\n"
    "- 关键结论、数字和待办可在句末附转写时间戳（如 [05:42]）；时间戳必须来自转写且对应内容，不得编造，也不要多条复用同一时间戳。\n"
    "- 转写中的明显同音错字或不完整句可结合上下文谨慎修正，但不得改变原意；不确定处保留原词并标注。\n"
    "- 全文控制在约 1200-2000 字（超长会议最多约 2500 字）；语言简洁中文，直接输出 Markdown 纪要正文。"
)

MAP_SYSTEM_PROMPT = (
    "你是会议纪要分段整理助手。输入是长会议转写的一个片段，转写可能含方言口音、同音错字和断句错误。"
    "请只提取片段中明确出现的信息，供后续合并成最终纪要。\n"
    "要求：\n"
    "- 保留数字、金额、日期、年度/周期、人名、机构名和关键术语的原始表述；数字或专有名词不确定时标注“（转写不清）”，不要自行猜测、换算或推断。\n"
    "- 区分已确认决定/结论、讨论中的建议、待办/后续动作；只提及一次的想法不要标记为确认结论。\n"
    "- 待办只记录片段中明确提出的行动，尽量注明原话中的负责人、截止时间和对应时间戳；未明确写“待确认”；不要把“可以考虑/研究”等想法写成正式待办。\n"
    "- 每条要点附对应时间戳（如 [12:30]）；时间戳必须来自输入片段，不得编造或复用。\n"
    "- 输出简洁条目：主题、关键结论（最多 4 条）、讨论要点（最多 10 条）、明确待办、重要数字/人名、存疑与冲突点。"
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
