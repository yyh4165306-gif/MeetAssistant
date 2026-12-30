from __future__ import annotations

import logging
import threading
import uuid
from typing import Any

from .config import Settings

logger = logging.getLogger("meeting_cloud.vector")

_POINT_NAMESPACE = uuid.UUID("6f0f5e3c-5f0c-4f4e-9f2e-8c8f3a0a6b11")


class VectorService:
    """Qdrant + fastembed semantic index for meeting search and cabinet auto-filing."""

    def __init__(self, settings: Settings):
        self.settings = settings
        self.enabled = settings.vector_enabled
        self._lock = threading.Lock()
        self._embedder = None
        self._client = None
        self._collection_ready = False
        self._warned = False

    # ------------------------------------------------------------------ lazy init
    def _ensure_ready(self) -> bool:
        if not self.enabled:
            return False
        with self._lock:
            if self._client is not None and self._embedder is not None and self._collection_ready:
                return True
            try:
                from fastembed import TextEmbedding
                from qdrant_client import QdrantClient
                from qdrant_client.http import models as qmodels

                if self._embedder is None:
                    try:
                        self._embedder = TextEmbedding(
                            model_name=self.settings.embedding_model,
                            cache_dir=self.settings.embedding_cache_dir,
                            local_files_only=True,
                        )
                    except TypeError:
                        self._embedder = TextEmbedding(
                            model_name=self.settings.embedding_model,
                            cache_dir=self.settings.embedding_cache_dir,
                        )
                if self._client is None:
                    self._client = QdrantClient(
                        url=self.settings.qdrant_url,
                        timeout=10,
                    )
                if not self._collection_ready:
                    names = {c.name for c in self._client.get_collections().collections}
                    collection = self.settings.qdrant_collection
                    if collection not in names:
                        self._client.create_collection(
                            collection_name=collection,
                            vectors_config=qmodels.VectorParams(
                                size=self.settings.embedding_dim,
                                distance=qmodels.Distance.COSINE,
                            ),
                        )
                    self._collection_ready = True
                return True
            except Exception as error:  # noqa: BLE001 - keyword search must still work
                if not self._warned:
                    logger.warning("vector service unavailable: %s", error)
                    self._warned = True
                return False

    def unavailable_reason(self) -> str | None:
        if not self.enabled:
            return "disabled"
        if self._ensure_ready():
            return None
        return "vector backend unavailable"

    def _embed(self, texts: list[str]) -> list[list[float]]:
        if not texts:
            return []
        vectors = list(self._embedder.embed(texts))
        return [vector.tolist() if hasattr(vector, "tolist") else list(vector) for vector in vectors]

    # ------------------------------------------------------------------ indexing
    def index_meeting(self, meeting: dict[str, Any], segments: list[dict[str, Any]]) -> bool:
        if not self._ensure_ready():
            return False
        try:
            from qdrant_client.http import models as qmodels

            meeting_id = meeting["id"]
            documents = build_meeting_documents(meeting, segments)
            if not documents:
                return False
            vectors = self._embed(documents)
            self._delete_points(meeting_id)
            points = []
            for index, (document, vector) in enumerate(zip(documents, vectors)):
                point_id = str(uuid.uuid5(_POINT_NAMESPACE, f"{meeting_id}:{index}"))
                points.append(
                    qmodels.PointStruct(
                        id=point_id,
                        vector=vector,
                        payload={
                            "meeting_id": meeting_id,
                            "account_id": meeting.get("account_id"),
                            "visibility": meeting.get("visibility") or "private",
                            "chunk_index": index,
                        },
                    )
                )
            self._client.upsert(collection_name=self.settings.qdrant_collection, points=points)
            return True
        except Exception as error:  # noqa: BLE001
            logger.warning("vector index failed for %s: %s", meeting.get("id"), error)
            return False

    def _delete_points(self, meeting_id: str) -> None:
        from qdrant_client.http import models as qmodels

        self._client.delete(
            collection_name=self.settings.qdrant_collection,
            points_selector=qmodels.FilterSelector(
                filter=qmodels.Filter(
                    must=[
                        qmodels.FieldCondition(
                            key="meeting_id",
                            match=qmodels.MatchValue(value=meeting_id),
                        )
                    ]
                )
            ),
        )

    def delete_meeting(self, meeting_id: str) -> None:
        if not self._ensure_ready():
            return
        try:
            self._delete_points(meeting_id)
        except Exception as error:  # noqa: BLE001
            logger.warning("vector delete failed for %s: %s", meeting_id, error)

    def update_visibility(self, meeting_id: str, visibility: str) -> None:
        if not self._ensure_ready():
            return
        try:
            from qdrant_client.http import models as qmodels

            self._client.set_payload(
                collection_name=self.settings.qdrant_collection,
                payload={"visibility": visibility},
                points=qmodels.Filter(
                    must=[
                        qmodels.FieldCondition(
                            key="meeting_id",
                            match=qmodels.MatchValue(value=meeting_id),
                        )
                    ]
                ),
            )
        except Exception as error:  # noqa: BLE001
            logger.warning("vector visibility update failed for %s: %s", meeting_id, error)

    # ------------------------------------------------------------------ search
    def search(
        self,
        query_text: str,
        account_id: str,
        allowed_meeting_ids: list[str] | None = None,
        limit: int = 20,
    ) -> list[tuple[str, float]]:
        if not query_text.strip() or not self._ensure_ready():
            return []
        if allowed_meeting_ids is not None and not allowed_meeting_ids:
            return []
        try:
            from qdrant_client.http import models as qmodels

            vector = self._embed([query_text])[0]
            access = qmodels.Filter(
                should=[
                    qmodels.FieldCondition(
                        key="account_id",
                        match=qmodels.MatchValue(value=account_id),
                    ),
                    qmodels.FieldCondition(
                        key="visibility",
                        match=qmodels.MatchValue(value="public"),
                    ),
                ]
            )
            query_filter = access
            if allowed_meeting_ids is not None:
                query_filter = qmodels.Filter(
                    must=[
                        access,
                        qmodels.Filter(
                            must=[
                                qmodels.FieldCondition(
                                    key="meeting_id",
                                    match=qmodels.MatchAny(any=list(allowed_meeting_ids)),
                                )
                            ]
                        ),
                    ]
                )
            results = self._client.search(
                collection_name=self.settings.qdrant_collection,
                query_vector=vector,
                query_filter=query_filter,
                limit=max(limit * 3, 30),
                with_payload=True,
            )
            best: dict[str, float] = {}
            for hit in results:
                payload = hit.payload or {}
                meeting_id = payload.get("meeting_id")
                if not meeting_id:
                    continue
                score = float(hit.score)
                if meeting_id not in best or score > best[meeting_id]:
                    best[meeting_id] = score
            ranked = sorted(best.items(), key=lambda item: item[1], reverse=True)
            return ranked[:limit]
        except Exception as error:  # noqa: BLE001
            logger.warning("vector search failed: %s", error)
            return []

    def similarity(self, left_texts: list[str], right_texts: list[str]) -> list[list[float]]:
        """Cosine similarity matrix between two text groups (embeddings are normalized)."""
        if not self._ensure_ready():
            return []
        try:
            left = self._embed(left_texts)
            right = self._embed(right_texts)
            matrix = []
            for left_vector in left:
                row = []
                for right_vector in right:
                    row.append(float(sum(a * b for a, b in zip(left_vector, right_vector))))
                matrix.append(row)
            return matrix
        except Exception as error:  # noqa: BLE001
            logger.warning("similarity failed: %s", error)
            return []


def build_meeting_documents(meeting: dict[str, Any], segments: list[dict[str, Any]]) -> list[str]:
    title = (meeting.get("title") or "").strip()
    summary = (meeting.get("summary_markdown") or "").strip()
    documents: list[str] = []
    header = "\n".join(part for part in (title, summary) if part).strip()
    if header:
        documents.append(header[:1200])
    transcript_lines = []
    for segment in segments:
        text = (segment.get("text") or "").strip()
        if text:
            transcript_lines.append(text)
    transcript = "\n".join(transcript_lines)
    # Split long transcripts into overlapping-ish chunks for semantic recall.
    chunk_size = 400
    for start in range(0, len(transcript), chunk_size):
        chunk = transcript[start : start + chunk_size].strip()
        if chunk:
            documents.append(f"标题：{title}\n{chunk}" if title else chunk)
    return documents[:200]
