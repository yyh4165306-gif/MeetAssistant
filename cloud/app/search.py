from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any

from .config import Settings
from .db import MeetingDb
from .vector import VectorService

QUOTE_TOKEN = re.compile(r'-?"[^"]+"|\S+')


@dataclass
class SearchQuery:
    terms: list[str] = field(default_factory=list)
    phrases: list[str] = field(default_factory=list)
    excludes: list[str] = field(default_factory=list)

    @property
    def empty(self) -> bool:
        return not self.terms and not self.phrases and not self.excludes

    def positive_text(self) -> str:
        return " ".join(self.terms + self.phrases).strip()

    def to_dict(self) -> dict[str, Any]:
        return {"terms": self.terms, "phrases": self.phrases, "excludes": self.excludes}


def parse_search_query(raw: str) -> SearchQuery:
    text = (raw or "").replace("“", '"').replace("”", '"').replace("‘", "'").replace("’", "'")
    query = SearchQuery()
    for token in QUOTE_TOKEN.findall(text):
        exclude = token.startswith("-")
        body = token[1:] if exclude else token
        if len(body) >= 2 and body.startswith('"') and body.endswith('"'):
            body = body[1:-1].strip()
            if not body:
                continue
            target = query.excludes if exclude else query.phrases
            lowered = body.lower()
            if lowered not in target:
                target.append(lowered)
        else:
            body = body.strip()
            if not body:
                continue
            target = query.excludes if exclude else query.terms
            lowered = body.lower()
            if lowered not in target:
                target.append(lowered)
    return query


def _meeting_haystack(meeting: dict[str, Any]) -> str:
    return "\n".join(
        part
        for part in (
            meeting.get("title") or "",
            meeting.get("summary_markdown") or "",
            meeting.get("transcript_text") or "",
        )
        if part
    ).lower()


def _lexical_score(meeting: dict[str, Any], haystack: str, query: SearchQuery) -> float:
    title = (meeting.get("title") or "").lower()
    summary = (meeting.get("summary_markdown") or "").lower()
    score = 0.0
    for phrase in query.phrases:
        count = haystack.count(phrase)
        if count:
            score += 8.0 + count * 3.0
            if phrase in title:
                score += 10.0
            if phrase in summary:
                score += 5.0
    for term in query.terms:
        count = haystack.count(term)
        if count:
            score += 3.0 + count * 1.5
            if term in title:
                score += 6.0
            if term in summary:
                score += 3.0
    return score


def _snippet(meeting: dict[str, Any], text: str, query: SearchQuery) -> str:
    original = "\n".join(
        part
        for part in (
            meeting.get("title") or "",
            meeting.get("summary_markdown") or "",
            meeting.get("transcript_text") or "",
        )
        if part
    )
    lowered = original.lower()
    needles = query.phrases + query.terms
    position = -1
    for needle in needles:
        index = lowered.find(needle)
        if index >= 0 and (position < 0 or index < position):
            position = index
    if position >= 0:
        start = max(0, position - 36)
        end = min(len(original), position + 120)
        snippet = original[start:end].replace("\n", " ").strip()
        return ("…" if start > 0 else "") + snippet + ("…" if end < len(original) else "")
    return (meeting.get("summary_markdown") or meeting.get("transcript_text") or "").replace("\n", " ")[:140]


class SearchService:
    def __init__(self, db: MeetingDb, vector: VectorService, settings: Settings):
        self.db = db
        self.vector = vector
        self.settings = settings

    def search(
        self,
        account_id: str,
        raw_query: str,
        cabinet_id: str | None = None,
        limit: int = 30,
    ) -> dict[str, Any]:
        query = parse_search_query(raw_query)
        candidates = self.db.search_candidates(account_id, cabinet_id)
        info: dict[str, tuple[dict[str, Any], str]] = {}
        for meeting in candidates:
            info[meeting["id"]] = (meeting, _meeting_haystack(meeting))

        def passes_excludes(text: str) -> bool:
            return all(term not in text for term in query.excludes)

        def passes_phrases(text: str) -> bool:
            return all(phrase in text for phrase in query.phrases)

        def passes_terms(text: str) -> bool:
            return all(term in text for term in query.terms)

        if query.empty:
            results = [self._result_item(item[0], "all", 0.0, query) for item in info.values()]
            results.sort(key=lambda item: item.get("created_at") or "", reverse=True)
            return {
                "query": query.to_dict(),
                "results": results[:limit],
                "vector_enabled": self.vector.enabled,
            }

        lexical: list[tuple[float, dict[str, Any]]] = []
        for meeting_id, (meeting, text) in info.items():
            if not passes_excludes(text):
                continue
            if query.phrases and not passes_phrases(text):
                continue
            if query.terms and not passes_terms(text):
                continue
            lexical.append((_lexical_score(meeting, text, query), meeting))
        lexical.sort(
            key=lambda pair: (pair[0], pair[1].get("created_at") or ""),
            reverse=True,
        )

        strong_ids: list[str] | None = None
        if query.phrases:
            strong_ids = [
                meeting_id
                for meeting_id, (_, text) in info.items()
                if passes_phrases(text) and passes_excludes(text)
            ]

        semantic: list[tuple[float, dict[str, Any]]] = []
        positive_text = query.positive_text()
        if positive_text and (strong_ids is None or strong_ids):
            hits = self.vector.search(
                positive_text,
                account_id=account_id,
                allowed_meeting_ids=strong_ids,
                limit=max(limit, 20),
            )
            lexical_ids = {meeting["id"] for _, meeting in lexical}
            for meeting_id, score in hits:
                if meeting_id in lexical_ids:
                    continue
                if meeting_id not in info:
                    continue
                meeting, text = info[meeting_id]
                if not passes_excludes(text):
                    continue
                if query.phrases and not passes_phrases(text):
                    continue
                semantic.append((score, meeting))

        results: list[dict[str, Any]] = []
        for score, meeting in lexical:
            results.append(self._result_item(meeting, "keyword", score, query))
            if len(results) >= limit:
                break
        if len(results) < limit:
            for score, meeting in semantic:
                results.append(self._result_item(meeting, "semantic", score, query))
                if len(results) >= limit:
                    break
        return {
            "query": query.to_dict(),
            "results": results,
            "vector_enabled": self.vector.enabled,
        }

    def _result_item(
        self,
        meeting: dict[str, Any],
        match_type: str,
        score: float,
        query: SearchQuery,
    ) -> dict[str, Any]:
        text = _meeting_haystack(meeting)
        return {
            "id": meeting["id"],
            "title": meeting.get("title") or "未命名会议",
            "created_at": meeting.get("created_at"),
            "duration_ms": meeting.get("duration_ms") or 0,
            "status": meeting.get("status"),
            "summary_status": meeting.get("summary_status"),
            "summary_preview": (meeting.get("summary_markdown") or "")[:200],
            "snippet": _snippet(meeting, text, query),
            "cabinet_id": meeting.get("cabinet_id"),
            "cabinet_name": meeting.get("cabinet_name"),
            "visibility": meeting.get("visibility") or "private",
            "owner_name": meeting.get("owner_name"),
            "oa_task_id": meeting.get("oa_task_id"),
            "segment_count": meeting.get("segment_count") or 0,
            "match_type": match_type,
            "score": round(float(score), 4),
        }

    def index_meeting(self, meeting_id: str) -> bool:
        meeting = self.db.get_meeting(meeting_id, include_segments=True)
        if not meeting:
            return False
        segments = meeting.pop("segments", [])
        return self.vector.index_meeting(meeting, segments)

    def auto_file(self, meeting_id: str, account_id: str) -> dict[str, Any]:
        meeting = self.db.get_meeting(meeting_id, include_segments=True)
        if not meeting or meeting.get("account_id") != account_id:
            return {"ok": False, "message": "会议不存在"}
        cabinets = self.db.list_cabinets(account_id)
        if not cabinets:
            return {"ok": False, "message": "还没有文件柜，请先创建文件柜"}
        transcript = " ".join(
            (segment.get("text") or "").strip() for segment in meeting.get("segments", [])
        )
        meeting_text = "\n".join(
            part
            for part in (
                meeting.get("title") or "",
                meeting.get("summary_markdown") or "",
                transcript[:1600],
            )
            if part
        )
        cabinet_texts = [
            f"{cabinet.get('name') or ''} {cabinet.get('description') or ''}".strip()
            for cabinet in cabinets
        ]
        matrix = self.vector.similarity([meeting_text], cabinet_texts)
        if matrix and matrix[0]:
            scores = matrix[0]
            best_index = max(range(len(scores)), key=lambda index: scores[index])
            best_score = float(scores[best_index])
            best_cabinet = cabinets[best_index]
            if best_score >= self.settings.auto_file_min_score:
                self.db.set_meeting_cabinet(meeting_id, best_cabinet["id"])
                return {
                    "ok": True,
                    "cabinet_id": best_cabinet["id"],
                    "cabinet_name": best_cabinet["name"],
                    "score": round(best_score, 4),
                    "message": f"已由 AI 放入文件柜「{best_cabinet['name']}」",
                }
            return {
                "ok": False,
                "message": "没有找到足够匹配的文件柜，请手动归档",
                "best_cabinet_id": best_cabinet["id"],
                "best_cabinet_name": best_cabinet["name"],
                "score": round(best_score, 4),
            }
        # Vector service unavailable: fall back to simple keyword overlap.
        lowered_text = meeting_text.lower()
        best_score = 0.0
        best_cabinet = None
        for cabinet in cabinets:
            raw = f"{cabinet.get('name') or ''} {cabinet.get('description') or ''}".lower()
            tokens = [
                token
                for token in re.split(r"[\s,，、;；|/:：]+", raw)
                if len(token) >= 2
            ]
            score = sum(1.0 for token in tokens if token in lowered_text)
            if score > best_score:
                best_score = score
                best_cabinet = cabinet
        if best_cabinet is not None:
            self.db.set_meeting_cabinet(meeting_id, best_cabinet["id"])
            return {
                "ok": True,
                "cabinet_id": best_cabinet["id"],
                "cabinet_name": best_cabinet["name"],
                "score": best_score,
                "message": f"已根据关键词放入文件柜「{best_cabinet['name']}」",
            }
        return {"ok": False, "message": "向量服务不可用且未匹配到合适文件柜"}
