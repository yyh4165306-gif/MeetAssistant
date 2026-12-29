from __future__ import annotations

import logging
import re
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import numpy as np

from .config import Settings

logger = logging.getLogger("meeting_cloud.asr")

SAMPLE_RATE = 16000
SPECIAL_TOKEN = re.compile(r"<\|[^|<>]+\|>")
SILENCE_RMS = 0.003
MIN_DECODE_RMS = 0.005
MIN_DECODE_PEAK = 0.002
LANGUAGE_TOKEN = re.compile(r"<\|(zh|en|ja|ko|yue)\|>", re.IGNORECASE)
CJK_SPACE = re.compile(r"(?<=[\u3400-\u4dbf\u4e00-\u9fff])\s+(?=[\u3400-\u4dbf\u4e00-\u9fff])")

ALIASES = {
    "sensevoice": "sense-voice",
    "sense_voice": "sense-voice",
    "sense-voice": "sense-voice",
    "paraformer": "paraformer",
    "cantonese": "cantonese",
    "yue": "cantonese",
    "wenet": "cantonese",
    "streaming": "streaming-zipformer",
    "streaming_zipformer": "streaming-zipformer",
    "streaming-zipformer": "streaming-zipformer",
    "funasr-nano": "funasr-nano",
    "funasr_nano": "funasr-nano",
    "mock": "mock",
    "none": "none",
}


class AsrUnavailable(RuntimeError):
    pass


@dataclass
class Segment:
    start_ms: int
    end_ms: int
    text: str
    language: str | None = None
    model: str | None = None


@dataclass
class EngineOutput:
    segments: list[Segment] = field(default_factory=list)
    partial: str = ""


@dataclass
class ModelInfo:
    name: str
    kind: str  # sense_voice | paraformer | wenet_ctc | streaming_transducer
    files: dict[str, Path]


def normalize_language(raw: Any) -> str | None:
    if raw is None:
        return None
    value = str(raw).strip().lower()
    tag = re.fullmatch(r"<\|([a-z0-9_-]+)\|>", value)
    if tag:
        value = tag.group(1)
    if not value or value == "auto":
        return None
    mapping = {
        "chinese": "zh",
        "mandarin": "zh",
        "zh-cn": "zh",
        "cantonese": "yue",
        "english": "en",
        "japanese": "ja",
        "korean": "ko",
    }
    value = mapping.get(value, value)
    if value.startswith("zh"):
        return "zh"
    if value.startswith("yue"):
        return "yue"
    if value.startswith("en"):
        return "en"
    if value.startswith("ja"):
        return "ja"
    if value.startswith("ko"):
        return "ko"
    return value[:8]


def parse_language(raw: str) -> str | None:
    match = LANGUAGE_TOKEN.search(raw or "")
    return match.group(1).lower() if match else None


def is_no_speech(raw: str) -> bool:
    return "<|nospeech|>" in (raw or "").lower()


def clean_text(raw: str) -> str:
    text = SPECIAL_TOKEN.sub("", raw or "").strip()
    if not text:
        return ""
    text = re.sub(r"\s+", " ", text)
    text = CJK_SPACE.sub("", text)
    return text.strip()


def _pick_file(directory: Path, patterns: list[str]) -> Path | None:
    for pattern in patterns:
        matches = sorted(directory.glob(pattern))
        if matches:
            # Prefer int8 quantized files when both variants exist.
            matches.sort(key=lambda path: (0 if "int8" in path.name else 1, path.name))
            return matches[0]
    return None


def discover_models(models_dir: Path) -> dict[str, ModelInfo]:
    models: dict[str, ModelInfo] = {}
    if not models_dir.is_dir():
        return models

    def add(name: str, kind: str, files: dict[str, Path]) -> None:
        if all(path.is_file() for path in files.values()):
            models[name] = ModelInfo(name=name, kind=kind, files=files)

    for name in ("sense-voice", "paraformer", "cantonese", "funasr-nano"):
        directory = models_dir / name
        if not directory.is_dir():
            continue
        tokens = directory / "tokens.txt"
        model = _pick_file(directory, ["model.int8.onnx", "model.onnx", "*.onnx"])
        if tokens.is_file() and model is not None:
            kind = {
                "sense-voice": "sense_voice",
                "paraformer": "paraformer",
                "cantonese": "wenet_ctc",
                "funasr-nano": "sense_voice",
            }[name]
            add(name, kind, {"model": model, "tokens": tokens})

    streaming_dir = models_dir / "streaming-zipformer"
    if streaming_dir.is_dir():
        tokens = streaming_dir / "tokens.txt"
        encoder = _pick_file(streaming_dir, ["encoder*.int8.onnx", "encoder*.onnx"])
        decoder = _pick_file(streaming_dir, ["decoder*.int8.onnx", "decoder*.onnx"])
        joiner = _pick_file(streaming_dir, ["joiner*.int8.onnx", "joiner*.onnx"])
        if tokens.is_file() and encoder and decoder and joiner:
            add(
                "streaming-zipformer",
                "streaming_transducer",
                {
                    "tokens": tokens,
                    "encoder": encoder,
                    "decoder": decoder,
                    "joiner": joiner,
                },
            )
    return models


class _OfflineEngine:
    """Chunked offline recognizer with silence/max-duration splitting."""

    def __init__(self, info: ModelInfo, settings: Settings):
        import sherpa_onnx  # lazy import: keeps mock/none modes usable without native lib

        self.info = info
        self.settings = settings
        self.model_name = info.name
        files = info.files
        threads = max(1, settings.asr_num_threads)
        if info.kind == "sense_voice":
            self.recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
                model=str(files["model"]),
                tokens=str(files["tokens"]),
                num_threads=threads,
                language="auto",
                use_itn=True,
            )
        elif info.kind == "paraformer":
            self.recognizer = sherpa_onnx.OfflineRecognizer.from_paraformer(
                paraformer=str(files["model"]),
                tokens=str(files["tokens"]),
                num_threads=threads,
            )
        elif info.kind == "wenet_ctc":
            self.recognizer = sherpa_onnx.OfflineRecognizer.from_wenet_ctc(
                model=str(files["model"]),
                tokens=str(files["tokens"]),
                num_threads=threads,
            )
        else:
            raise AsrUnavailable(f"不支持的离线模型类型：{info.kind}")

        self._chunks: list[np.ndarray] = []
        self._buffer_samples = 0
        self._buffer_start_abs = 0
        self._buffer_sum_squares = 0.0
        self._buffer_peak = 0.0
        self._silence_ms = 0.0

    def feed(self, samples: np.ndarray, offset_samples: int) -> EngineOutput:
        if samples.size == 0:
            return EngineOutput()
        if self._buffer_samples == 0:
            self._buffer_start_abs = offset_samples
        samples = samples.astype(np.float32, copy=False)
        self._chunks.append(samples)
        self._buffer_samples += samples.size
        self._buffer_sum_squares += float(np.sum(samples * samples))
        self._buffer_peak = max(self._buffer_peak, float(np.max(np.abs(samples))))

        duration_ms = samples.size * 1000.0 / SAMPLE_RATE
        rms = float(np.sqrt(np.mean(samples * samples))) if samples.size else 0.0
        if rms < SILENCE_RMS:
            self._silence_ms += duration_ms
        else:
            self._silence_ms = 0.0
        chunk_ms = self._buffer_samples * 1000.0 / SAMPLE_RATE
        should_split = (
            self._silence_ms >= self.settings.asr_silence_ms and chunk_ms >= 1000
        ) or chunk_ms >= self.settings.asr_max_chunk_ms
        if not should_split:
            return EngineOutput()
        segment = self._decode_pending()
        return EngineOutput(segments=[segment] if segment else [])

    def flush(self, offset_samples: int) -> list[Segment]:
        segment = self._decode_pending()
        return [segment] if segment else []

    def _decode_pending(self) -> Segment | None:
        if self._buffer_samples <= 0:
            return None
        start_abs = self._buffer_start_abs
        end_abs = start_abs + self._buffer_samples
        peak = self._buffer_peak
        rms = (
            float(np.sqrt(self._buffer_sum_squares / self._buffer_samples))
            if self._buffer_samples
            else 0.0
        )
        data = (
            self._chunks[0]
            if len(self._chunks) == 1
            else np.concatenate(self._chunks)
        )
        self._chunks.clear()
        self._buffer_samples = 0
        self._buffer_sum_squares = 0.0
        self._buffer_peak = 0.0
        self._silence_ms = 0.0
        if peak < MIN_DECODE_PEAK or rms < MIN_DECODE_RMS:
            return None

        stream = self.recognizer.create_stream()
        stream.accept_waveform(SAMPLE_RATE, data)
        self.recognizer.decode_stream(stream)
        result = stream.result
        raw = getattr(result, "text", "") or ""
        if is_no_speech(raw):
            return None
        text = clean_text(raw)
        if not text:
            return None
        language = normalize_language(
            getattr(result, "lang", None)
            or getattr(result, "language", None)
            or parse_language(raw)
        )
        return Segment(
            start_ms=start_abs * 1000 // SAMPLE_RATE,
            end_ms=end_abs * 1000 // SAMPLE_RATE,
            text=text,
            language=language,
            model=self.model_name,
        )

    def close(self) -> None:
        pass


class _StreamingEngine:
    """Streaming transducer with partial text and endpoint detection."""

    def __init__(self, info: ModelInfo, settings: Settings):
        import sherpa_onnx

        self.info = info
        self.settings = settings
        self.model_name = info.name
        files = info.files
        self.recognizer = sherpa_onnx.OnlineRecognizer.from_transducer(
            tokens=str(files["tokens"]),
            encoder=str(files["encoder"]),
            decoder=str(files["decoder"]),
            joiner=str(files["joiner"]),
            num_threads=max(1, settings.asr_num_threads),
            sample_rate=SAMPLE_RATE,
            feature_dim=80,
            enable_endpoint_detection=True,
            rule1_min_trailing_silence=2.4,
            rule2_min_trailing_silence=1.2,
            rule3_min_utterance_length=20.0,
            decoding_method="greedy_search",
        )
        self._stream = self.recognizer.create_stream()
        self._segment_start_abs: int | None = None

    def feed(self, samples: np.ndarray, offset_samples: int) -> EngineOutput:
        if samples.size == 0:
            return EngineOutput()
        if self._segment_start_abs is None:
            self._segment_start_abs = offset_samples
        self._stream.accept_waveform(SAMPLE_RATE, samples.astype(np.float32, copy=False))
        while self.recognizer.is_ready(self._stream):
            self.recognizer.decode_stream(self._stream)
        result = self.recognizer.get_result(self._stream)
        raw = getattr(result, "text", "") or ""
        partial = clean_text(raw)
        end_abs = offset_samples + samples.size
        start_abs = self._segment_start_abs
        duration_ms = (end_abs - start_abs) * 1000 / SAMPLE_RATE
        if self.recognizer.is_endpoint(self._stream) or duration_ms >= 15000:
            segment = None
            if partial and not is_no_speech(raw):
                segment = Segment(
                    start_ms=start_abs * 1000 // SAMPLE_RATE,
                    end_ms=end_abs * 1000 // SAMPLE_RATE,
                    text=partial,
                    language="zh",
                    model=self.model_name,
                )
            self.recognizer.reset(self._stream)
            self._segment_start_abs = None
            return EngineOutput(segments=[segment] if segment else [])
        return EngineOutput(partial=partial)

    def flush(self, offset_samples: int) -> list[Segment]:
        if self._segment_start_abs is None:
            return []
        self._stream.input_finished()
        while self.recognizer.is_ready(self._stream):
            self.recognizer.decode_stream(self._stream)
        result = self.recognizer.get_result(self._stream)
        raw = getattr(result, "text", "") or ""
        text = clean_text(raw)
        start_abs = self._segment_start_abs
        end_abs = offset_samples
        self.recognizer.reset(self._stream)
        self._segment_start_abs = None
        if not text or is_no_speech(raw) or end_abs <= start_abs:
            return []
        return [
            Segment(
                start_ms=start_abs * 1000 // SAMPLE_RATE,
                end_ms=end_abs * 1000 // SAMPLE_RATE,
                text=text,
                language="zh",
                model=self.model_name,
            )
        ]

    def close(self) -> None:
        pass


class _MockEngine:
    """Deterministic engine used by tests and local UI plumbing checks."""

    def __init__(self, settings: Settings):
        self.settings = settings
        self.model_name = "mock"
        self._samples = 0
        self._start_abs = 0

    def feed(self, samples: np.ndarray, offset_samples: int) -> EngineOutput:
        if samples.size == 0:
            return EngineOutput()
        if self._samples == 0:
            self._start_abs = offset_samples
        self._samples += samples.size
        chunk_ms = self._samples * 1000 / SAMPLE_RATE
        if chunk_ms < 3000:
            return EngineOutput()
        segment = self._segment()
        return EngineOutput(segments=[segment])

    def flush(self, offset_samples: int) -> list[Segment]:
        if self._samples == 0:
            return []
        return [self._segment()]

    def _segment(self) -> Segment:
        end_abs = self._start_abs + self._samples
        segment = Segment(
            start_ms=self._start_abs * 1000 // SAMPLE_RATE,
            end_ms=end_abs * 1000 // SAMPLE_RATE,
            text=self.settings.asr_mock_text,
            language="zh",
            model="mock",
        )
        self._samples = 0
        return segment

    def close(self) -> None:
        pass


class _AudioOnlyEngine:
    """Stores audio without ASR (ASR_PROVIDER=none)."""

    def __init__(self):
        self.model_name = "none"

    def feed(self, samples: np.ndarray, offset_samples: int) -> EngineOutput:
        return EngineOutput()

    def flush(self, offset_samples: int) -> list[Segment]:
        return []

    def close(self) -> None:
        pass


class ModelManager:
    def __init__(self, models_dir: Path):
        self.models_dir = models_dir
        self._lock = threading.Lock()
        self._models: dict[str, ModelInfo] = {}
        self.refresh()

    def refresh(self) -> dict[str, ModelInfo]:
        with self._lock:
            self._models = discover_models(self.models_dir)
            return dict(self._models)

    def models(self) -> dict[str, ModelInfo]:
        with self._lock:
            return dict(self._models)

    def installed_names(self) -> list[str]:
        return sorted(self.models().keys())

    def resolve(self, name: str | None) -> str | None:
        if not name:
            return None
        key = name.strip().lower()
        return ALIASES.get(key, key)

    def create_engine(self, name: str, settings: Settings):
        resolved = self.resolve(name)
        if resolved == "mock":
            return _MockEngine(settings)
        if resolved == "none":
            return _AudioOnlyEngine()
        models = self.models()
        info = models.get(resolved or "")
        if info is None:
            raise AsrUnavailable(
                f"模型 {name} 未安装；已安装模型：{', '.join(self.installed_names()) or '无'}"
            )
        if info.kind == "streaming_transducer":
            return _StreamingEngine(info, settings)
        return _OfflineEngine(info, settings)


class SessionTranscriber:
    """Selects an ASR model automatically and streams decoded segments."""

    def __init__(
        self,
        manager: ModelManager,
        settings: Settings,
        hint_language: str | None = None,
    ):
        self.manager = manager
        self.settings = settings
        self.hint_language = normalize_language(hint_language)
        self._total_samples = 0
        self._detected_language: str | None = self.hint_language
        self._routed = self.hint_language is not None
        self._engine = self._initial_engine()

    @property
    def model_name(self) -> str:
        return self._engine.model_name

    @property
    def language(self) -> str | None:
        return self._detected_language

    def _installed(self) -> list[str]:
        return self.manager.installed_names()

    def _installed_or_none(self, name: str) -> str | None:
        resolved = self.manager.resolve(name)
        if resolved and resolved in self.manager.models():
            return resolved
        return None

    def _preferred_for_language(self, language: str | None) -> str | None:
        installed = self._installed()
        if not installed:
            return None
        if language == "yue":
            candidates = [self.settings.asr_yue_model, "cantonese", self.settings.asr_default_model]
        elif language == "zh":
            candidates = [
                self.settings.asr_zh_model,
                "sense-voice",
                "paraformer",
                self.settings.asr_default_model,
            ]
        else:
            candidates = [self.settings.asr_default_model, "sense-voice", "paraformer"]
        for candidate in candidates:
            resolved = self._installed_or_none(candidate)
            if resolved:
                return resolved
        return installed[0]

    def _initial_engine(self):
        provider = self.manager.resolve(self.settings.asr_provider) or "auto"
        if provider == "none":
            return _AudioOnlyEngine()
        if provider == "mock":
            return _MockEngine(self.settings)
        if provider != "auto":
            return self.manager.create_engine(provider, self.settings)

        target = self._preferred_for_language(self.hint_language)
        if target is None:
            # Auto mode without installed models: fail loudly instead of silently dropping text.
            raise AsrUnavailable(
                f"云端未安装 ASR 模型（{self.settings.models_dir}）。"
                "请运行 scripts/download_models.py 下载模型，或设置 ASR_PROVIDER=mock。"
            )
        return self.manager.create_engine(target, self.settings)

    def _route(self, language: str) -> None:
        self._detected_language = language
        if self._routed:
            return
        self._routed = True
        if self._engine.model_name in {"mock", "none"}:
            return
        target = self._preferred_for_language(language)
        if not target or target == self._engine.model_name:
            return
        try:
            new_engine = self.manager.create_engine(target, self.settings)
        except Exception as error:  # noqa: BLE001 - keep current engine on switch failure
            logger.warning("switch ASR model to %s failed: %s", target, error)
            return
        logger.info("ASR routed language=%s model=%s", language, target)
        old = self._engine
        self._engine = new_engine
        old.close()

    def feed(self, samples: np.ndarray) -> EngineOutput:
        output = self._engine.feed(samples, self._total_samples)
        self._total_samples += int(samples.size)
        if not self._routed:
            for segment in output.segments:
                if segment.language:
                    self._route(segment.language)
                    break
        return output

    def flush(self) -> list[Segment]:
        segments = self._engine.flush(self._total_samples)
        if not self._routed:
            for segment in segments:
                if segment.language:
                    self._route(segment.language)
                    break
        return segments

    def close(self) -> None:
        self._engine.close()
