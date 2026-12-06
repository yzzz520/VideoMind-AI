"""Content-addressed cache for completed ASR results."""

from __future__ import annotations

import hashlib
import json
import os
import tempfile
from pathlib import Path
from typing import Any


CACHE_VERSION = 4


def file_digest(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def cache_key(media: Path, source: str, model: Path | str, options: dict[str, Any]) -> str:
    model_path = Path(model)
    identity = {
        "cacheVersion": CACHE_VERSION,
        "mediaSha256": file_digest(media),
        "source": source,
        "model": model_path.name or str(model_path),
        "options": options,
    }
    return hashlib.sha256(
        json.dumps(identity, ensure_ascii=False, sort_keys=True).encode("utf-8")
    ).hexdigest()


def load(cache_dir: Path, key: str) -> dict[str, Any] | None:
    path = cache_dir / f"{key}.json"
    try:
        payload = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, TypeError):
        return None
    if (
        not isinstance(payload, dict)
        or payload.get("cacheVersion") != CACHE_VERSION
        or payload.get("cacheKey") != key
        or not isinstance(payload.get("result"), dict)
    ):
        return None
    return payload["result"]


def save(cache_dir: Path, key: str, result: dict[str, Any]) -> None:
    cache_dir.mkdir(parents=True, exist_ok=True)
    target = cache_dir / f"{key}.json"
    temporary: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            dir=cache_dir,
            delete=False,
        ) as output:
            temporary = Path(output.name)
            json.dump(
                {"cacheVersion": CACHE_VERSION, "cacheKey": key, "result": result},
                output,
                ensure_ascii=False,
                indent=2,
            )
        os.replace(temporary, target)
    except OSError:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
