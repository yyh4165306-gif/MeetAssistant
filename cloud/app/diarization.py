from __future__ import annotations

import logging
import re
import time
import wave
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import numpy as np

from .config import Settings

logger = logging.getLogger("meeting_cloud.diarization")

DIARIZATION_SAMPLE_RATE = 16000
HAS_SPEECH_TEXT = re.compile(r"[\w\u3400-\u4dbf\u4e00-\u9fff]")


@dataclass
class DiarizationTurn:
    """One speaker turn in absolute milliseconds; speaker ids are one-based."""

    start_ms: int
    end_ms: int
    speaker_id: int
    confidence: float = 0.0


@dataclass
class DiarizationOutcome:
    status: str  # ready | disabled | model_missing | failed | empty
    turns: list[DiarizationTurn] = field(default_factory=list)
    assignments: dict[int, int] = field(default_factory=dict)
    speaker_count: int = 0
    error: str | None = None
    elapsed_ms: int = 0


def assign_speakers(
    segments: list[dict[str, Any]],
    turns: list[DiarizationTurn],
) -> dict[int, int]:
    """Assigns each transcript segment to the speaker with the largest turn overlap.

    Returns a mapping of segment id -> one-based speaker id. Segments that have no
    overlap with any turn fall back to the nearest turn so every segment gets a stable
    label when diarization produced usable turns.
    """
    if not turns or not segments:
        return {}
    assignments: dict[int, int] = {}
    for segment in segments:
        segment_id = segment.get("id")
        if segment_id is None:
            continue
        start_ms = int(segment.get("start_ms") or 0)
        end_ms = int(segment.get("end_ms") or 0)
        if end_ms < start_ms:
            start_ms, end_ms = end_ms, start_ms
        overlap_by_speaker: dict[int, int] = {}
        for turn in turns:
            overlap = min(end_ms, turn.end_ms) - max(start_ms, turn.start_ms)
            if overlap > 0:
                overlap_by_speaker[turn.speaker_id] = (
                    overlap_by_speaker.get(turn.speaker_id, 0) + overlap
                )
        if overlap_by_speaker:
            speaker_id = max(
                overlap_by_speaker.items(),
                key=lambda item: (item[1], -item[0]),
            )[0]
        else:
            nearest = min(
                turns,
                key=lambda turn: (
                    max(0, turn.start_ms - end_ms, start_ms - turn.end_ms),
                    turn.start_ms,
                    turn.speaker_id,
                ),
            )
            speaker_id = nearest.speaker_id
        assignments[int(segment_id)] = int(speaker_id)
    return assignments


class Diarizer:
    """Offline speaker diarization using sherpa-onnx (pyannote + CAM++ embeddings)."""

    def __init__(self, settings: Settings):
        self.settings = settings

    @property
    def segmentation_model(self) -> Path:
        return Path(self.settings.diarization_segmentation_model)

    @property
    def embedding_model(self) -> Path:
        return Path(self.settings.diarization_embedding_model)

    def configured(self) -> bool:
        if not self.settings.diarization_enabled:
            return False
        if not self.embedding_model.is_file():
            return False
        if self.settings.diarization_mode == "full":
            return self.segmentation_model.is_file()
        return True

    def diarize_wav(
        self,
        audio_path: Path,
        segments: list[dict[str, Any]] | None = None,
    ) -> DiarizationOutcome:
        if not self.settings.diarization_enabled:
            return DiarizationOutcome(status="disabled")
        if not self.embedding_model.is_file() or (
            self.settings.diarization_mode == "full" and not self.segmentation_model.is_file()
        ):
            return DiarizationOutcome(status="model_missing", error="说话人分离模型未安装")
        if not audio_path.is_file():
            return DiarizationOutcome(status="failed", error="录音文件不存在")

        started = time.monotonic()
        try:
            samples = _read_wav_samples(audio_path)
        except Exception as error:  # noqa: BLE001 - report readable error to caller/log
            logger.warning("read audio for diarization failed path=%s: %s", audio_path, error)
            return DiarizationOutcome(status="failed", error=str(error))
        if samples.size == 0:
            return DiarizationOutcome(status="empty", error="录音为空")

        try:
            if self.settings.diarization_mode == "full":
                turns, raw_speaker_count = self._run_sherpa(samples)
            else:
                if not segments:
                    return DiarizationOutcome(status="empty", error="没有可用于区分说话人的转写片段")
                assignments, raw_speaker_count = self._run_segment_embeddings(samples, segments)
                elapsed_ms = int((time.monotonic() - started) * 1000)
                if not assignments:
                    return DiarizationOutcome(
                        status="empty",
                        error="未检测到可区分的说话人片段",
                        elapsed_ms=elapsed_ms,
                    )
                return DiarizationOutcome(
                    status="ready",
                    assignments=assignments,
                    speaker_count=len(set(assignments.values())) or raw_speaker_count,
                    elapsed_ms=elapsed_ms,
                )
        except Exception as error:  # noqa: BLE001 - diarization failure must not drop transcript
            logger.exception("speaker diarization failed path=%s", audio_path)
            return DiarizationOutcome(status="failed", error=str(error))

        elapsed_ms = int((time.monotonic() - started) * 1000)
        if not turns:
            return DiarizationOutcome(
                status="empty",
                error="未检测到可区分的说话人片段",
                elapsed_ms=elapsed_ms,
            )
        speaker_count = len({turn.speaker_id for turn in turns})
        return DiarizationOutcome(
            status="ready",
            turns=turns,
            speaker_count=speaker_count or raw_speaker_count,
            elapsed_ms=elapsed_ms,
        )

    def _run_segment_embeddings(
        self,
        samples: np.ndarray,
        segments: list[dict[str, Any]],
    ) -> tuple[dict[int, int], int]:
        """Fast mode: cluster CAM++ embeddings of each ASR segment.

        ASR segments already provide speech boundaries; extracting a speaker embedding
        per segment is roughly an order of magnitude faster than segmenting the whole
        recording with pyannote, while still producing stable labels for meetings.
        """
        import sherpa_onnx

        settings = self.settings
        extractor = sherpa_onnx.SpeakerEmbeddingExtractor(
            sherpa_onnx.SpeakerEmbeddingExtractorConfig(
                model=str(self.embedding_model),
                num_threads=max(1, settings.diarization_num_threads),
                provider="cpu",
            )
        )
        min_samples = max(4000, int(settings.diarization_min_segment_ms * DIARIZATION_SAMPLE_RATE // 1000))
        candidates: list[tuple[dict[str, Any], np.ndarray]] = []
        for segment in sorted(
            segments,
            key=lambda item: (int(item.get("start_ms") or 0), int(item.get("seq") or 0)),
        ):
            if segment.get("id") is None:
                continue
            text = str(segment.get("text") or "").strip()
            if not HAS_SPEECH_TEXT.search(text):
                continue
            start_ms = max(0, int(segment.get("start_ms") or 0))
            end_ms = max(start_ms, int(segment.get("end_ms") or 0))
            start_index = start_ms * DIARIZATION_SAMPLE_RATE // 1000
            end_index = min(samples.size, end_ms * DIARIZATION_SAMPLE_RATE // 1000)
            chunk = samples[start_index:end_index]
            if chunk.size < min_samples:
                continue
            stream = extractor.create_stream()
            stream.accept_waveform(DIARIZATION_SAMPLE_RATE, chunk)
            stream.input_finished()
            if not extractor.is_ready(stream):
                continue
            embedding = np.asarray(extractor.compute(stream), dtype=np.float32)
            norm = float(np.linalg.norm(embedding))
            if not np.isfinite(norm) or norm <= 1e-6:
                continue
            candidates.append((segment, embedding / norm))

        if not candidates:
            return {}, 0

        threshold = settings.diarization_cluster_threshold
        centroids: list[np.ndarray] = []
        centroid_sums: list[np.ndarray] = []
        labels: list[int] = []
        for _, embedding in candidates:
            if centroids:
                similarities = np.stack(centroids) @ embedding
                best_index = int(np.argmax(similarities))
                if float(similarities[best_index]) >= threshold:
                    labels.append(best_index + 1)
                    centroid_sums[best_index] += embedding
                    norm = float(np.linalg.norm(centroid_sums[best_index]))
                    centroids[best_index] = centroid_sums[best_index] / max(norm, 1e-6)
                    continue
            labels.append(len(centroids) + 1)
            centroids.append(embedding.copy())
            centroid_sums.append(embedding.copy())

        # Turn each clustered segment into a turn; assign_speakers fills skipped
        # (short / punctuation-only) segments from the nearest clustered segment.
        turns = [
            DiarizationTurn(
                start_ms=max(0, int(segment.get("start_ms") or 0)),
                end_ms=max(0, int(segment.get("end_ms") or 0)),
                speaker_id=labels[index],
            )
            for index, (segment, _) in enumerate(candidates)
        ]
        assignments = assign_speakers(segments, turns)
        return assignments, len(centroids)

    def _run_sherpa(self, samples: np.ndarray) -> tuple[list[DiarizationTurn], int]:
        import sherpa_onnx

        settings = self.settings
        config = sherpa_onnx.OfflineSpeakerDiarizationConfig(
            segmentation=sherpa_onnx.OfflineSpeakerSegmentationModelConfig(
                pyannote=sherpa_onnx.OfflineSpeakerSegmentationPyannoteModelConfig(
                    model=str(self.segmentation_model),
                ),
                num_threads=max(1, settings.diarization_num_threads),
                provider="cpu",
            ),
            embedding=sherpa_onnx.SpeakerEmbeddingExtractorConfig(
                model=str(self.embedding_model),
                num_threads=max(1, settings.diarization_num_threads),
                provider="cpu",
            ),
            clustering=sherpa_onnx.FastClusteringConfig(
                num_clusters=-1,
                threshold=settings.diarization_cluster_threshold,
                compute_confidence=True,
            ),
            min_duration_on=settings.diarization_min_duration_on,
            min_duration_off=settings.diarization_min_duration_off,
        )
        diarization = sherpa_onnx.OfflineSpeakerDiarization(config)
        if int(diarization.sample_rate) != DIARIZATION_SAMPLE_RATE:
            raise RuntimeError(f"不支持的说话人分离采样率：{diarization.sample_rate}")

        last_report = 0

        def progress(processed_chunks: int, total_chunks: int) -> int:
            nonlocal last_report
            if total_chunks > 0:
                percent = processed_chunks * 100 // total_chunks
                if percent >= last_report + 20 or processed_chunks >= total_chunks:
                    last_report = percent
                    logger.info("diarization progress %d%% (%d/%d)", percent, processed_chunks, total_chunks)
            return 0

        result = diarization.process(samples, callback=progress)
        raw_segments = list(result.sort_by_start_time())
        if not raw_segments:
            return [], int(result.num_speakers)

        duration_ms = samples.size * 1000 // DIARIZATION_SAMPLE_RATE
        # Preserve first-appearance order so 说话人1 is the first speaker heard.
        first_start: dict[int, float] = {}
        for segment in raw_segments:
            raw_speaker = int(segment.speaker)
            start = max(0.0, float(segment.start))
            first_start[raw_speaker] = min(first_start.get(raw_speaker, start), start)
        speaker_mapping = {
            raw_speaker: index + 1
            for index, raw_speaker in enumerate(
                sorted(first_start, key=lambda speaker: (first_start[speaker], speaker))
            )
        }

        turns: list[DiarizationTurn] = []
        for segment in raw_segments:
            start_ms = max(0, min(duration_ms, int(round(float(segment.start) * 1000))))
            end_ms = max(start_ms, min(duration_ms, int(round(float(segment.end) * 1000))))
            if end_ms <= start_ms:
                continue
            raw_speaker = int(segment.speaker)
            turns.append(
                DiarizationTurn(
                    start_ms=start_ms,
                    end_ms=end_ms,
                    speaker_id=speaker_mapping[raw_speaker],
                    confidence=float(getattr(segment, "confidence", 0.0)),
                )
            )
        turns.sort(key=lambda turn: (turn.start_ms, turn.end_ms, turn.speaker_id))
        return turns, len(speaker_mapping)


def _read_wav_samples(audio_path: Path) -> np.ndarray:
    with wave.open(str(audio_path), "rb") as handle:
        channels = handle.getnchannels()
        sample_width = handle.getsampwidth()
        sample_rate = handle.getframerate()
        if channels != 1 or sample_width != 2:
            raise ValueError(f"仅支持 16-bit 单声道 WAV（当前 channels={channels}, width={sample_width}）")
        if sample_rate != DIARIZATION_SAMPLE_RATE:
            raise ValueError(f"仅支持 {DIARIZATION_SAMPLE_RATE} Hz 录音（当前 {sample_rate} Hz）")
        raw = handle.readframes(handle.getnframes())
    if not raw:
        return np.empty(0, dtype=np.float32)
    return np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
