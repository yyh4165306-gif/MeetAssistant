#!/usr/bin/env python3
"""Download and verify speaker diarization models for the cloud service.

Installs pyannote segmentation 3.0 (int8) and 3D-Speaker CAM++ Chinese/English
speaker embedding models into <models-dir>/diarization/.

Example:
  python scripts/download_diarization.py --models-dir /models
"""
from __future__ import annotations

import argparse
import hashlib
import sys
import urllib.request
from pathlib import Path

HF_MIRROR = "https://hf-mirror.com/csukuangfj"

FILES = [
    (
        "segmentation.onnx",
        f"{HF_MIRROR}/sherpa-onnx-pyannote-segmentation-3-0/resolve/main/model.int8.onnx",
        "d582f4b4c6b48205de7e0643c57df0df5615a3c176189be3fc461e9d18827b5d",
    ),
    (
        "embedding.onnx",
        f"{HF_MIRROR}/speaker-embedding-models/resolve/main/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx",
        "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25",
    ),
]


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def download(url: str, destination: Path) -> None:
    tmp = destination.with_suffix(destination.suffix + ".part")
    request = urllib.request.Request(url, headers={"User-Agent": "meetassistant-cloud/1.0"})
    with urllib.request.urlopen(request, timeout=120) as response, tmp.open("wb") as output:
        total = int(response.headers.get("Content-Length") or 0)
        done = 0
        next_report = 0
        while True:
            block = response.read(1024 * 1024)
            if not block:
                break
            output.write(block)
            done += len(block)
            if total and done >= next_report:
                percent = done * 100 // total
                print(f"  {destination.name}: {percent}% ({done // (1024 * 1024)}/{total // (1024 * 1024)} MB)")
                next_report = done + max(total // 10, 1024 * 1024)
    tmp.replace(destination)


def main() -> int:
    parser = argparse.ArgumentParser(description="下载并校验云端说话人分离模型")
    parser.add_argument("--models-dir", default="/models", help="模型目录（默认 /models）")
    args = parser.parse_args()
    target = Path(args.models_dir) / "diarization"
    target.mkdir(parents=True, exist_ok=True)
    for name, url, expected in FILES:
        destination = target / name
        if destination.is_file() and sha256_file(destination) == expected:
            print(f"已存在并通过校验：{name}")
            continue
        if destination.is_file():
            print(f"校验不匹配，重新下载：{name}")
            destination.unlink()
        print(f"下载 {name} ...")
        download(url, destination)
        actual = sha256_file(destination)
        if actual != expected:
            destination.unlink(missing_ok=True)
            print(f"校验失败 {name}: 期望 {expected}，实际 {actual}", file=sys.stderr)
            return 1
        print(f"校验通过：{name}")
    print(f"安装完成：{target}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
