#!/usr/bin/env python3
"""Download and verify the local embedding model used for vector search.

Uses fastembed (BAAI/bge-small-zh-v1.5 ONNX). Run inside the cloud image so the cache
directory matches the container path (/models/fastembed).
"""
from __future__ import annotations

import argparse
import os
from pathlib import Path


def main() -> int:
    parser = argparse.ArgumentParser(description="下载并校验本地向量检索模型 BAAI/bge-small-zh-v1.5")
    parser.add_argument("--models-dir", default="/models", help="模型目录（默认 /models）")
    parser.add_argument("--model", default="BAAI/bge-small-zh-v1.5")
    args = parser.parse_args()
    os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")
    cache_dir = Path(args.models_dir) / "fastembed"
    cache_dir.mkdir(parents=True, exist_ok=True)
    from fastembed import TextEmbedding

    embedder = TextEmbedding(model_name=args.model, cache_dir=str(cache_dir))
    vectors = list(embedder.embed(["会议纪要向量检索测试"]))
    print(f"embedding model ready: {args.model}, dim={len(vectors[0])}, cache={cache_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
