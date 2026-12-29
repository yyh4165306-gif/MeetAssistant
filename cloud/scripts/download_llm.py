#!/usr/bin/env python3
"""Download and verify Qwen2.5-7B-Instruct Q4_K_M GGUF files for local summary.

Source: ModelScope Qwen/Qwen2.5-7B-Instruct-GGUF (split GGUF, two files).
Example:
  python scripts/download_llm.py --models-dir /models
"""
from __future__ import annotations

import argparse
import hashlib
import sys
import urllib.request
from pathlib import Path

MODELSCOPE_BASE = "https://www.modelscope.cn/models/Qwen/Qwen2.5-7B-Instruct-GGUF/resolve/master"
FILES = [
    (
        "qwen2.5-7b-instruct-q4_k_m-00001-of-00002.gguf",
        "dfce12e3862a5283ccfb88221b48480e58745165de856439950d0f22590580db",
    ),
    (
        "qwen2.5-7b-instruct-q4_k_m-00002-of-00002.gguf",
        "539cf93f78e887edea1c04e2d7d8cdaca9d01dae9c9025bcb8accbe29df3d72a",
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
            block = response.read(2 * 1024 * 1024)
            if not block:
                break
            output.write(block)
            done += len(block)
            if total and done >= next_report:
                print(f"  {destination.name}: {done * 100 // total}% ({done // (1024 * 1024)}/{total // (1024 * 1024)} MB)")
                next_report = done + max(total // 10, 8 * 1024 * 1024)
    tmp.replace(destination)


def main() -> int:
    parser = argparse.ArgumentParser(description="下载并校验本地总结模型 Qwen2.5-7B-Instruct Q4_K_M")
    parser.add_argument("--models-dir", default="/models", help="模型目录（默认 /models）")
    args = parser.parse_args()
    target = Path(args.models_dir) / "llm"
    target.mkdir(parents=True, exist_ok=True)
    for name, expected in FILES:
        destination = target / name
        if destination.is_file() and sha256_file(destination) == expected:
            print(f"已存在并通过校验：{name}")
            continue
        if destination.is_file():
            destination.unlink()
        print(f"下载 {name} ...")
        download(f"{MODELSCOPE_BASE}/{name}", destination)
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
