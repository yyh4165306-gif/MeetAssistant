from __future__ import annotations

import struct
from pathlib import Path

import numpy as np

from .asr import EngineOutput, SAMPLE_RATE, SessionTranscriber, Segment


def _wav_header(data_bytes: int) -> bytes:
    channels = 1
    bits_per_sample = 16
    byte_rate = SAMPLE_RATE * channels * bits_per_sample // 8
    block_align = channels * bits_per_sample // 8
    return struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF",
        36 + data_bytes,
        b"WAVE",
        b"fmt ",
        16,
        1,  # PCM
        channels,
        SAMPLE_RATE,
        byte_rate,
        block_align,
        bits_per_sample,
        b"data",
        data_bytes,
    )


class CloudMeetingSession:
    """Owns the meeting WAV file and feeds received PCM16 to the transcriber."""

    def __init__(self, audio_path: Path, transcriber: SessionTranscriber):
        self.audio_path = audio_path
        self.transcriber = transcriber
        self.paused = False
        self._pcm_bytes = 0
        audio_path.parent.mkdir(parents=True, exist_ok=True)
        self._file = open(audio_path, "wb")
        self._file.write(_wav_header(0))
        self._closed = False

    @property
    def audio_bytes(self) -> int:
        return self._pcm_bytes

    @property
    def duration_ms(self) -> int:
        samples = self._pcm_bytes // 2
        return samples * 1000 // SAMPLE_RATE

    def feed_pcm(self, data: bytes) -> EngineOutput:
        if self._closed or not data:
            return EngineOutput()
        usable = len(data) - (len(data) % 2)
        if usable <= 0:
            return EngineOutput()
        data = data[:usable]
        self._file.write(data)
        self._pcm_bytes += len(data)
        pcm = np.frombuffer(data, dtype="<i2").astype(np.float32) / 32768.0
        return self.transcriber.feed(pcm)

    def flush(self) -> tuple[list[Segment], int, int]:
        segments = self.transcriber.flush()
        self._finalize_file()
        return segments, self.duration_ms, self._pcm_bytes

    def _finalize_file(self) -> None:
        if self._closed:
            return
        self._closed = True
        try:
            self._file.seek(0)
            self._file.write(_wav_header(self._pcm_bytes))
            self._file.flush()
        finally:
            self._file.close()

    def close(self) -> None:
        self._finalize_file()
        self.transcriber.close()
