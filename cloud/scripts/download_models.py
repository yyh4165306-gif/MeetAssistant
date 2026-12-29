#!/usr/bin/env python3
"""Download and verify local ASR models for the cloud service.

Uses the hf-mirror file endpoints with known SHA-256 values (same files as the Android app).

Examples:
  python scripts/download_models.py --models-dir /models
  python scripts/download_models.py --models-dir /models --models sense-voice paraformer
"""
from __future__ import annotations

import argparse
import hashlib
import sys
import urllib.request
from pathlib import Path

HF_MIRROR = "https://hf-mirror.com/csukuangfj"

MODELS = {
    "sense-voice": {
        "dir": "sense-voice",
        "files": [
            {
                "name": "model.int8.onnx",
                "url": f"{HF_MIRROR}/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
                "sha256": "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
            },
            {
                "name": "tokens.txt",
                "url": f"{HF_MIRROR}/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
                "sha256": "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
            },
        ],
    },
    "paraformer": {
        "dir": "paraformer",
        "files": [
            {
                "name": "model.int8.onnx",
                "url": f"{HF_MIRROR}/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/model.int8.onnx",
                "sha256": "3ef6c19369b912f7caf3cef8e545c5ccd1a33d9d7ec792a46668dc41c4b229ec",
            },
            {
                "name": "tokens.txt",
                "url": f"{HF_MIRROR}/sherpa-onnx-paraformer-zh-small-2024-03-09/resolve/main/tokens.txt",
                "sha256": "4b2d964e18b9cf139b473003b6698fb2ed9a2a5ec55b93daa677b28f578897aa",
            },
        ],
    },
    "cantonese": {
        "dir": "cantonese",
        "files": [
            {
                "name": "model.int8.onnx",
                "url": f"{HF_MIRROR}/sherpa-onnx-wenetspeech-yue-u2pp-conformer-ctc-zh-en-cantonese-int8-2025-09-10/resolve/main/model.int8.onnx",
                "sha256": "201bfd9e12ec4ac9ee3b23c5e071d9fa2381a8b21df317e2e08a170d6f1f55d3",
            },
            {
                "name": "tokens.txt",
                "url": f"{HF_MIRROR}/sherpa-onnx-wenetspeech-yue-u2pp-conformer-ctc-zh-en-cantonese-int8-2025-09-10/resolve/main/tokens.txt",
                "sha256": "c7750677a1183606d2fd6f16d792e06e70d9843dba8a0c6e23a9dec78e06977a",
            },
        ],
    },
    "streaming-zipformer": {
        "dir": "streaming-zipformer",
        "files": [
            {
                "name": "encoder-epoch-20-avg-1-chunk-16-left-128.int8.onnx",
                "url": f"{HF_MIRROR}/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13/resolve/main/encoder-epoch-20-avg-1-chunk-16-left-128.int8.onnx",
                "sha256": "9676d3e8861a9f758d6dfd1621b179b2cab4210b47ba095cbb04bc1bcb81297f",
            },
            {
                "name": "decoder-epoch-20-avg-1-chunk-16-left-128.onnx",
                "url": f"{HF_MIRROR}/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13/resolve/main/decoder-epoch-20-avg-1-chunk-16-left-128.onnx",
                "sha256": "93f0df50c2834fe225bbabd664d59fc2488b15736fbc6acaabddec3188dea9b4",
            },
            {
                "name": "joiner-epoch-20-avg-1-chunk-16-left-128.int8.onnx",
                "url": f"{HF_MIRROR}/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13/resolve/main/joiner-epoch-20-avg-1-chunk-16-left-128.int8.onnx",
                "sha256": "7fa442b8b35b1ab217dbceadb57a7da5388ee445c6c722eab576a57071e0dcea",
            },
            {
                "name": "tokens.txt",
                "url": f"{HF_MIRROR}/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13/resolve/main/tokens.txt",
                "sha256": "6722bd1585f46f84456b29c3550a343a3cc375b971645773c02ed8e0b4e2405c",
            },
            {
                "name": "bpe.model",
                "url": f"{HF_MIRROR}/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13/resolve/main/bpe.model",
                "sha256": "867a7355801cb43939962ad757ba1cb7941b6171b5a6902772483b4e3a623377",
            },
        ],
    },
    "funasr-nano": {
        "dir": "funasr-nano",
        "files": [
            {
                "name": "model.int8.onnx",
                "url": f"{HF_MIRROR}/sherpa-onnx-sense-voice-funasr-nano-int8-2025-12-17/resolve/main/model.int8.onnx",
                "sha256": "9dc6e72aa8bc6f5966cf2857a0ce3a425b1d72e91500e147d66329f407c017a1",
            },
            {
                "name": "tokens.txt",
                "url": f"{HF_MIRROR}/sherpa-onnx-sense-voice-funasr-nano-int8-2025-12-17/resolve/main/tokens.txt",
                "sha256": "2db4bb25d046e8849e336c9465e248e1694914d996c58c71bdeca18cfb722992",
            },
        ],
    },
}

DEFAULT_MODELS = ["sense-voice", "paraformer", "cantonese", "streaming-zipformer"]


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def download(url: str, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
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


def install_model(name: str, spec: dict, models_dir: Path) -> None:
    target = models_dir / spec["dir"]
    target.mkdir(parents=True, exist_ok=True)
    for item in spec["files"]:
        destination = target / item["name"]
        if destination.is_file() and sha256_file(destination) == item["sha256"]:
            print(f"[{name}] 已存在并通过校验：{item['name']}")
            continue
        if destination.is_file():
            print(f"[{name}] 校验不匹配，重新下载：{item['name']}")
            destination.unlink()
        print(f"[{name}] 下载 {item['name']} ...")
        download(item["url"], destination)
        actual = sha256_file(destination)
        if actual != item["sha256"]:
            destination.unlink(missing_ok=True)
            raise RuntimeError(f"{name} 校验失败 {item['name']}：期望 {item['sha256']}，实际 {actual}")
        print(f"[{name}] {item['name']} 校验通过")
    print(f"[{name}] 安装完成：{target}")


def main() -> int:
    parser = argparse.ArgumentParser(description="下载并校验云端 ASR 本地模型")
    parser.add_argument("--models-dir", default="/models", help="模型目录（默认 /models）")
    parser.add_argument(
        "--models",
        nargs="*",
        default=DEFAULT_MODELS,
        choices=sorted(MODELS.keys()),
        help=f"要下载的模型，默认：{' '.join(DEFAULT_MODELS)}",
    )
    args = parser.parse_args()
    models_dir = Path(args.models_dir)
    models_dir.mkdir(parents=True, exist_ok=True)
    failures = 0
    for name in args.models:
        print(f"==> 准备模型 {name}")
        try:
            install_model(name, MODELS[name], models_dir)
        except Exception as error:  # noqa: BLE001
            failures += 1
            print(f"[{name}] 失败：{error}", file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
