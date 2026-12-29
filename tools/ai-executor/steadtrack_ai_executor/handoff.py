# SPDX-License-Identifier: MIT
"""HANDOFF.md detection for long-running Claude coding sessions."""
from __future__ import annotations

import hashlib
from pathlib import Path

from .util import as_int, redact

HANDOFF_FILENAME = "HANDOFF.md"
DEFAULT_MAX_BYTES = 65536
DEFAULT_MAX_TURNS = 78
DEFAULT_MAX_INPUT_TOKENS = 180000
REQUIRED_SECTIONS = (
    ("当前总目标", "当前总目标与验收标准"),
    ("已完成改动", "已完成改动清单"),
    ("已运行验证", "已运行验证与真实结果"),
    ("未完成事项", "未完成事项与下一步第一条指令"),
    ("关键约束", "关键约束与已排雷结论"),
)
_CHUNK = 64 * 1024


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(_CHUNK)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def capture_baseline(worktree: Path | str | None) -> dict | None:
    """Record sha256/size of an existing root HANDOFF.md before Claude runs."""
    if not worktree:
        return None
    path = Path(worktree) / HANDOFF_FILENAME
    try:
        if not path.is_file():
            return None
        size = path.stat().st_size
        return {"sha256": _file_sha256(path), "sizeBytes": size}
    except OSError:
        return None


def _invalid(reason: str, detail: str) -> dict:
    return {"status": "invalid", "reason": reason, "detail": detail}


def detect_handoff(worktree: Path | str | None, baseline: dict | None = None,
                   max_bytes: int = DEFAULT_MAX_BYTES,
                   secrets: list[str] | tuple[str, ...] = ()) -> dict:
    """Detect a new or changed HANDOFF.md and validate its five sections."""
    if not worktree:
        return {"status": "none"}
    path = Path(worktree) / HANDOFF_FILENAME
    try:
        if not path.is_file():
            return {"status": "none"}
        source_size = path.stat().st_size
    except OSError as exc:
        return _invalid("unreadable", str(exc))
    if isinstance(baseline, dict) and as_int(baseline.get("sizeBytes"), -1) == source_size:
        try:
            if baseline.get("sha256") == _file_sha256(path):
                return {"status": "none", "reason": "unchanged"}
        except OSError as exc:
            return _invalid("unreadable", str(exc))
    limit = as_int(max_bytes, DEFAULT_MAX_BYTES)
    if limit > 0 and source_size > limit:
        return _invalid("too_large", f"{source_size} bytes > {limit} bytes")
    try:
        raw = path.read_bytes()
    except OSError as exc:
        return _invalid("unreadable", str(exc))
    text = raw.decode("utf-8-sig", errors="replace").replace("\r\n", "\n").replace("\r", "\n")
    if not text.strip():
        return _invalid("empty", "HANDOFF.md is empty")
    safe = redact(text, secrets)
    content = safe.strip() + "\n"
    missing = [label for token, label in REQUIRED_SECTIONS if token not in content]
    if missing:
        return _invalid("missing_sections", "缺少章节: " + "、".join(missing))
    encoded = content.encode("utf-8")
    return {
        "status": "ready",
        "content": content,
        "sha256": _sha256_bytes(encoded),
        "sizeBytes": len(encoded),
        "sourceSizeBytes": source_size,
    }


def _porcelain_path(line: str) -> str:
    if len(line) < 4:
        return ""
    rest = line[3:]
    if " -> " in rest:
        rest = rest.split(" -> ", 1)[1]
    path = rest.strip()
    if len(path) >= 2 and path[0] == '"' and path[-1] == '"':
        path = path[1:-1]
    return path


def is_root_handoff_changed(line: str) -> bool:
    return _porcelain_path(line) == HANDOFF_FILENAME


def split_changed_files(lines) -> tuple[list[str], list[str]]:
    """Split porcelain lines into code changes and root HANDOFF.md entries."""
    code: list[str] = []
    handoff: list[str] = []
    for line in lines or []:
        if not str(line).strip():
            continue
        if is_root_handoff_changed(line):
            handoff.append(line)
        else:
            code.append(line)
    return code, handoff


def usage_counts(meta: dict | None) -> dict:
    meta = meta if isinstance(meta, dict) else {}
    turns = as_int(meta.get("turns"), 0)
    input_count = as_int(meta.get("inputTokens"), 0)
    output_count = as_int(meta.get("outputTokens"), 0)
    total = as_int(meta.get("totalTokens"), 0)
    context_count = input_count if input_count > 0 else total
    return {
        "turns": turns,
        "inputCount": input_count,
        "outputCount": output_count,
        "contextCount": context_count,
        "model": str(meta.get("model") or "").strip(),
    }


def threshold_reached(meta: dict | None, cfg) -> bool:
    if not isinstance(meta, dict) or not meta:
        return False
    max_turns = as_int(getattr(cfg, "handoff_max_turns", DEFAULT_MAX_TURNS), DEFAULT_MAX_TURNS)
    max_ctx = as_int(getattr(cfg, "handoff_max_tokens", DEFAULT_MAX_INPUT_TOKENS),
                     DEFAULT_MAX_INPUT_TOKENS)
    counts = usage_counts(meta)
    if max_turns > 0 and counts["turns"] >= max_turns:
        return True
    if max_ctx > 0 and counts["contextCount"] >= max_ctx:
        return True
    return False


def max_bytes_from(cfg) -> int:
    return as_int(getattr(cfg, "handoff_max_bytes", DEFAULT_MAX_BYTES), DEFAULT_MAX_BYTES)
