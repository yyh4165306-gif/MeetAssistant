#!/usr/bin/env python3
"""Download and verify local ASR models for the cloud service.

Examples:
  python scripts/download_models.py --models-dir /models
  python scripts/download_models.py --models-dir /models --models sense-voice paraformer
  python scripts/download_models.py --models-dir /models --models funasr-nano
"""
from __future__ import annotations

import argparse
import hashlib
import shutil
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

GITHUB_RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
HF_MIRROR = "https://hf-mirror.com/csukuangfj"

MODELS = {
    "streaming-zipformer": {
        "type": "archive",
        "url": f"{GITHUB_RELEASES}/sherpa-onnx-streaming-zipformer-multi-zh-hans-int8-2023-12-13.tar.bz2",
        "archive_sha256": "1a6a02447bc3e7904ff285e40446ca8f368a951f0c64ae435d389a3592faaea1",
        "dir": "streaming-zipformer",
        "required": ["tokens.txt", "encoder*.onnx", "decoder*.onnx", "joiner*.onnx"],
    },
    "paraformer": {
        "type": "archive",
        "url": f"{GITHUB_RELEASES}/sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2",
        "archive_sha256": "da92b3db5218c5be53aad53e57d1b6e63e7fc98a0e054fbdd6dbe18e9c6b1450",
        "dir": "paraformer",
        "required": ["tokens.txt", "model.int8.onnx"],
    },
    "cantonese": {
        "type": "archive",
        "url": f"{GITHUB_RELEASES}/sherpa-onnx-wenetspeech-yue-u2pp-conformer-ctc-zh-en-cantonese-int8-2025-09-10.tar.bz2",
        "archive_sha256": "8636295785a43538a1b4620f167bcb89c10ce5ebdcee61c72a388738b783f992",
        "dir": "cantonese",
        "required": ["tokens.txt", "model.int8.onnx"],
    },
    "sense-voice": {
        "type": "archive",
        "url": f"{GITHUB_RELEASES}/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17.tar.bz2",
        "dir": "sense-voice",
        "required": ["tokens.txt", "model.int8.onnx"],
        "file_sha256": {
            "model.int8.onnx": "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
            "tokens.txt": "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
        },
    },
    "funasr-nano": {
        "type": "files",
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
    if destination.is_file() and destination.stat().st_size > 0:
        print(f"  已存在，跳过下载：{destination}")
        return
    print(f"  下载：{url}")
    tmp = destination.with_suffix(destination.suffix + ".part")
    request = urllib.request.Request(url, headers={"User-Agent": "meetassistant-cloud/1.0"})
    with urllib.request.urlopen(request, timeout=60) as response, tmp.open("wb") as output:
        total = int(response.headers.get("Content-Length") or 0)
        done = 0
        while True:
            block = response.read(1024 * 1024)
            if not block:
                break
            output.write(block)
            done += len(block)
            if total:
                print(f"\r  进度：{done * 100 // total}% ({done // (1024 * 1024)}MB/{total // (1024 * 1024)}MB)", end="")
        print()
    tmp.replace(destination)


def verify_files(directory: Path, spec: dict, label: str) -> None:
    for pattern in spec.get("required", []):
        if not list(directory.glob(pattern)):
            raise RuntimeError(f"{label} 缺少文件：{pattern}")
    for name, expected in spec.get("file_sha256", {}).items():
        path = directory / name
        if not path.is_file():
            raise RuntimeError(f"{label} 缺少文件：{name}")
        actual = sha256_file(path)
        if actual != expected:
            raise RuntimeError(f"{label} 校验失败 {name}: 期望 {expected}，实际 {actual}")


def install_archive(name: str, spec: dict, models_dir: Path) -> None:
    target = models_dir / spec["dir"]
    if target.is_dir() and all(list(target.glob(p)) for p in spec.get("required", [])):
        try:
            verify_files(target, spec, name)
            print(f"[{name}] 已安装：{target}")
            return
        except RuntimeError:
            pass
    archive_path = models_dir / "downloads" / Path(spec["url"]).name
    download(spec["url"], archive_path)
    expected_archive_sha = spec.get("archive_sha256")
    if expected_archive_sha:
        actual = sha256_file(archive_path)
        if actual != expected_archive_sha:
            archive_path.unlink(missing_ok=True)
            raise RuntimeError(f"{name} 压缩包校验失败：期望 {expected_archive_sha}，实际 {actual}")
    print(f"[{name}] 解压 {archive_path.name} ...")
    with tempfile.TemporaryDirectory(dir=str(models_dir)) as tmp_dir:
        tmp_path = Path(tmp_dir)
        with tarfile.open(archive_path, "r:bz2") as archive:
            archive.extractall(tmp_path, filter="data")
        candidates = [
            path for path in tmp_path.rglob("tokens.txt")
            if any((path.parent).glob("*.onnx"))
        ]
        if not candidates:
            raise RuntimeError(f"{name} 解压后找不到 tokens.txt 与模型文件")
        source = candidates[0].parent
        verify_files(source, spec, name)
        if target.exists():
            shutil.rmtree(target)
        target.mkdir(parents=True)
        for item in source.iterdir():
            if item.is_file():
                shutil.copy2(item, target / item.name)
    verify_files(target, spec, name)
    print(f"[{name}] 安装完成：{target}")


def install_files(name: str, spec: dict, models_dir: Path) -> None:
    target = models_dir / spec["dir"]
    target.mkdir(parents=True, exist_ok=True)
    for item in spec["files"]:
        destination = target / item["name"]
        download(item["url"], destination)
        actual = sha256_file(destination)
        if actual != item["sha256"]:
            destination.unlink(missing_ok=True)
            raise RuntimeError(f"{name} 校验失败 {item['name']}：期望 {item['sha256']}，实际 {actual}")
    print(f"[{name}] 安装完成：{target}")


def main() -> int:
    parser = argparse.ArgumentParser(description="下载云端 ASR 本地模型")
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
        spec = MODELS[name]
        print(f"==> 准备模型 {name}")
        try:
            if spec["type"] == "archive":
                install_archive(name, spec, models_dir)
            else:
                install_files(name, spec, models_dir)
        except Exception as error:  # noqa: BLE001
            failures += 1
            print(f"[{name}] 失败：{error}", file=sys.stderr)
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
