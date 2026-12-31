from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path


def _env_bool(name: str, default: bool = False) -> bool:
    raw = os.getenv(name)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _env_int(name: str, default: int) -> int:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return default
    try:
        return int(raw)
    except ValueError:
        return default


def _env_float(name: str, default: float) -> float:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return default
    try:
        return float(raw)
    except ValueError:
        return default


@dataclass(frozen=True)
class Settings:
    data_dir: Path = Path("/data")
    models_dir: Path = Path("/models")
    public_base_url: str = "http://192.168.1.23:20000"
    admin_token: str = "change-me"
    device_token: str = ""
    session_secret: str = "change-session-secret"

    # Vector search: Qdrant + local fastembed (BGE-small-zh-v1.5)
    vector_enabled: bool = True
    qdrant_url: str = "http://qdrant:6333"
    qdrant_collection: str = "meeting_chunks"
    embedding_model: str = "BAAI/bge-small-zh-v1.5"
    embedding_cache_dir: str = "/models/fastembed"
    embedding_dim: int = 512
    auto_file_min_score: float = 0.35

    # summary provider: deepseek | ollama | openai | none
    summary_provider: str = "deepseek"
    summary_base_url: str = "https://api.deepseek.com/v1"
    summary_api_key: str = ""
    summary_model: str = "deepseek-chat"
    summary_max_chars: int = 60000
    summary_chunk_chars: int = 5000
    summary_map_tokens: int = 500
    summary_final_tokens: int = 1800
    summary_timeout_seconds: float = 300.0

    # ASR: auto | sense-voice | paraformer | cantonese | streaming-zipformer | funasr-nano | mock | none
    asr_provider: str = "auto"
    asr_num_threads: int = 4
    asr_max_chunk_ms: int = 6000
    asr_silence_ms: int = 800
    asr_final_repass: bool = False
    # Models used by auto routing once the language is known.
    asr_zh_model: str = "sense-voice"
    asr_yue_model: str = "cantonese"
    asr_default_model: str = "sense-voice"
    asr_mock_text: str = "模拟转写：云端已收到音频"

    # Offline speaker diarization: pyannote segmentation + CAM++ speaker embeddings.
    # mode=segments (default, fast): cluster CAM++ embeddings of each ASR segment.
    # mode=full: pyannote segmentation + embeddings + clustering over the whole recording.
    diarization_enabled: bool = True
    diarization_mode: str = "segments"
    diarization_segmentation_model: str = "/models/diarization/segmentation.onnx"
    diarization_embedding_model: str = "/models/diarization/embedding.onnx"
    diarization_num_threads: int = 6
    diarization_cluster_threshold: float = 0.55
    diarization_min_segment_ms: int = 800
    diarization_min_duration_on: float = 0.6
    diarization_min_duration_off: float = 0.5

    @property
    def db_path(self) -> Path:
        return self.data_dir / "meetings.db"

    @property
    def audio_dir(self) -> Path:
        return self.data_dir / "audio"

    @property
    def upload_dir(self) -> Path:
        return self.data_dir / "upload"


def load_settings() -> Settings:
    data_dir = Path(os.getenv("MEETING_DATA_DIR", "/data"))
    models_dir = Path(os.getenv("MEETING_MODELS_DIR", "/models"))
    return Settings(
        data_dir=data_dir,
        models_dir=models_dir,
        public_base_url=os.getenv("PUBLIC_BASE_URL", "http://192.168.1.23:20000").rstrip("/"),
        admin_token=os.getenv("ADMIN_TOKEN", "change-me"),
        device_token=os.getenv("DEVICE_TOKEN", ""),
        session_secret=os.getenv("SESSION_SECRET", "change-session-secret"),
        vector_enabled=_env_bool("VECTOR_ENABLED", True),
        qdrant_url=os.getenv("QDRANT_URL", "http://qdrant:6333"),
        qdrant_collection=os.getenv("QDRANT_COLLECTION", "meeting_chunks"),
        embedding_model=os.getenv("EMBEDDING_MODEL", "BAAI/bge-small-zh-v1.5"),
        embedding_cache_dir=os.getenv("EMBEDDING_CACHE_DIR", "/models/fastembed"),
        embedding_dim=_env_int("EMBEDDING_DIM", 512),
        auto_file_min_score=float(os.getenv("AUTO_FILE_MIN_SCORE", "0.35")),
        summary_provider=os.getenv("SUMMARY_PROVIDER", "deepseek").strip().lower(),
        summary_base_url=os.getenv("SUMMARY_BASE_URL", "https://api.deepseek.com/v1"),
        summary_api_key=os.getenv("SUMMARY_API_KEY", ""),
        summary_model=os.getenv("SUMMARY_MODEL", "deepseek-chat"),
        summary_max_chars=_env_int("SUMMARY_MAX_CHARS", 60000),
        summary_chunk_chars=_env_int("SUMMARY_CHUNK_CHARS", 5000),
        summary_map_tokens=_env_int("SUMMARY_MAP_TOKENS", 500),
        summary_final_tokens=_env_int("SUMMARY_FINAL_TOKENS", 1800),
        summary_timeout_seconds=float(os.getenv("SUMMARY_TIMEOUT_SECONDS", "300")),
        asr_provider=os.getenv("ASR_PROVIDER", "auto").strip().lower(),
        asr_num_threads=_env_int("ASR_NUM_THREADS", 4),
        asr_max_chunk_ms=_env_int("ASR_MAX_CHUNK_MS", 6000),
        asr_silence_ms=_env_int("ASR_SILENCE_MS", 800),
        asr_final_repass=_env_bool("ASR_FINAL_REPASS", False),
        asr_zh_model=os.getenv("ASR_ZH_MODEL", "sense-voice").strip().lower(),
        asr_yue_model=os.getenv("ASR_YUE_MODEL", "cantonese").strip().lower(),
        asr_default_model=os.getenv("ASR_DEFAULT_MODEL", "sense-voice").strip().lower(),
        asr_mock_text=os.getenv("ASR_MOCK_TEXT", "模拟转写：云端已收到音频"),
        diarization_enabled=_env_bool("DIARIZATION_ENABLED", True),
        diarization_mode=os.getenv("DIARIZATION_MODE", "segments").strip().lower(),
        diarization_segmentation_model=os.getenv(
            "DIARIZATION_SEGMENTATION_MODEL",
            "/models/diarization/segmentation.onnx",
        ),
        diarization_embedding_model=os.getenv(
            "DIARIZATION_EMBEDDING_MODEL",
            "/models/diarization/embedding.onnx",
        ),
        diarization_num_threads=_env_int("DIARIZATION_NUM_THREADS", 6),
        diarization_cluster_threshold=_env_float("DIARIZATION_CLUSTER_THRESHOLD", 0.55),
        diarization_min_segment_ms=_env_int("DIARIZATION_MIN_SEGMENT_MS", 800),
        diarization_min_duration_on=_env_float("DIARIZATION_MIN_DURATION_ON", 0.6),
        diarization_min_duration_off=_env_float("DIARIZATION_MIN_DURATION_OFF", 0.5),
    )
