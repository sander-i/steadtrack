# SPDX-License-Identifier: MIT
"""Run the local Claude CLI with heartbeats and cancellation support."""
from __future__ import annotations

import json
import os
import shutil
import signal
import subprocess
import tempfile
import threading
import time
from collections import deque
from pathlib import Path

from .util import extract_json_object, redact, tail

TOOL_LABELS = {
    "Read": "读取文件",
    "Edit": "编辑文件",
    "Write": "写入文件",
    "Glob": "查找文件",
    "Grep": "搜索内容",
    "Bash": "执行命令",
}

SENSITIVE_ENV_KEYS = (
    "STEADTRACK_EXECUTOR_TOKEN",
    "STEADTRACK_AI_EXECUTOR_TOKEN",
    "STEADTRACK_AI_EXECUTOR_NODES",
    "GITLAB_DEV_TOKEN",
    "GITLAB_APPROVER_TOKEN",
    "GITLAB_TOKEN",
    "CI_JOB_TOKEN",
)


DEFAULT_MAX_RAW_OUTPUT_BYTES = 4 * 1024 * 1024  # 4MB 内存滚动窗口上限


class _BoundedByteBuffer:
    """有界字节缓冲区：保留头部与尾部滚动窗口，避免长耗时 stream-json 输出撑爆内存。"""

    def __init__(self, max_bytes: int = DEFAULT_MAX_RAW_OUTPUT_BYTES):
        self.max_bytes = max(4096, int(max_bytes))
        self._head_limit = self.max_bytes // 4
        self._tail_limit = self.max_bytes - self._head_limit
        self._head: list[bytes] = []
        self._head_size = 0
        self._tail: deque[bytes] = deque()
        self._tail_size = 0
        self.total_bytes = 0
        self.truncated = False

    def append(self, chunk: bytes) -> None:
        if not chunk:
            return
        self.total_bytes += len(chunk)
        if not self.truncated and self._head_size + self._tail_size + len(chunk) <= self.max_bytes:
            if self._head_size < self._head_limit:
                take = min(len(chunk), self._head_limit - self._head_size)
                self._head.append(chunk[:take])
                self._head_size += take
                rest = chunk[take:]
                if rest:
                    self._tail.append(rest)
                    self._tail_size += len(rest)
            else:
                self._tail.append(chunk)
                self._tail_size += len(chunk)
            return
        self.truncated = True
        if len(chunk) >= self._tail_limit:
            self._tail.clear()
            self._tail.append(chunk[-self._tail_limit:])
            self._tail_size = self._tail_limit
            return
        self._tail.append(chunk)
        self._tail_size += len(chunk)
        while self._tail_size > self._tail_limit and self._tail:
            excess = self._tail_size - self._tail_limit
            first = self._tail[0]
            if len(first) <= excess:
                self._tail.popleft()
                self._tail_size -= len(first)
            else:
                self._tail[0] = first[excess:]
                self._tail_size -= excess

    @property
    def buffered_bytes(self) -> int:
        return self._head_size + self._tail_size

    def getbytes(self) -> bytes:
        if not self.truncated:
            return b"".join(self._head) + b"".join(self._tail)
        marker = b"\n... [stream-json output truncated in memory] ...\n"
        return b"".join(self._head) + marker + b"".join(self._tail)


class ClaudeError(RuntimeError):
    def __init__(self, message: str, code: str = "AI_CODING_FAILED",
                 retryable: bool = True, log_tail: str = ""):
        super().__init__(message)
        self.code = code
        self.retryable = retryable
        self.log_tail = log_tail


class ClaudeCancelled(ClaudeError):
    def __init__(self, message: str = "cancelled"):
        super().__init__(message, code="AI_CANCELLED", retryable=False)


class ClaudeTimeout(ClaudeError):
    def __init__(self, message: str = "claude timed out", log_tail: str = ""):
        super().__init__(message, code="AI_EXECUTION_TIMEOUT", retryable=True, log_tail=log_tail)


def child_env(cfg) -> dict[str, str]:
    env = os.environ.copy()
    for key in list(env.keys()):
        if key in SENSITIVE_ENV_KEYS or key.startswith("STEADTRACK_EXECUTOR_") \
                or key.startswith("STEADTRACK_AI_EXECUTOR_"):
            env.pop(key, None)
    for secret in cfg.secrets():
        for key, value in list(env.items()):
            if value == secret:
                env.pop(key, None)
    return env


def _kill_tree(proc: subprocess.Popen) -> None:
    try:
        if os.name == "nt":
            subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           timeout=30, check=False)
        else:
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
            except Exception:
                proc.terminate()
            try:
                proc.wait(timeout=5)
            except Exception:
                try:
                    os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
                except Exception:
                    proc.kill()
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass


def build_command(cfg, prompt_file: Path) -> list[str]:
    exe = cfg.claude_exe
    # Allow a configured command with arguments while keeping the core flags.
    if Path(exe).exists() or shutil.which(exe):
        base = [exe]
    else:
        base = exe.split()
    args = base + [
        "-p",
        "--output-format", "stream-json",
        "--verbose",
        "--allowedTools", "Read,Edit,Write,Glob,Grep,Bash",
        "--no-session-persistence",
    ]
    model = str(getattr(cfg, "claude_model", "") or "").strip()
    if model:
        args.extend(["--model", model])
    effort = cfg.effective_reasoning_effort()
    if effort != "auto":
        args.extend(["--effort", effort])
    extra = (cfg.extra.get("CLAUDE_EXTRA_ARGS") or "").strip()
    if extra:
        args.extend(extra.split())
    return args


def run_claude(cfg, prompt: str, cwd: Path, pump, check_cancel, label: str = "claude",
               on_event=None) -> dict:
    """Execute Claude CLI and return the parsed JSON result object.

    *pump* is called frequently; it raises on cancellation and sends heartbeats.
    *check_cancel* returns True when the job was cancelled.
    *on_event* (optional) receives structured progress tuples parsed from
    stream-json output: (event_type, message, data).
    """
    tmpdir = Path(tempfile.mkdtemp(prefix="steadtrack-claude-"))
    prompt_file = tmpdir / "prompt.txt"
    prompt_file.write_text(prompt, encoding="utf-8")
    err_path = tmpdir / "stderr.txt"
    cmd = build_command(cfg, prompt_file)
    started = time.monotonic()
    err_f = open(err_path, "wb")
    in_f = open(prompt_file, "rb")
    kwargs: dict = {}
    if os.name == "nt":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NEW_PROCESS_GROUP", 0)
    else:
        kwargs["start_new_session"] = True
    try:
        proc = subprocess.Popen(
            cmd, cwd=str(cwd), env=child_env(cfg),
            stdin=in_f, stdout=subprocess.PIPE, stderr=err_f, **kwargs,
        )
    except FileNotFoundError as exc:
        err_f.close(); in_f.close()
        _cleanup(tmpdir)
        raise ClaudeError(f"claude executable not found: {cfg.claude_exe}",
                          code="AI_EXECUTOR_MISCONFIGURED", retryable=False) from exc
    max_raw_bytes = int(
        getattr(cfg, "claude_max_output_bytes", DEFAULT_MAX_RAW_OUTPUT_BYTES)
        or DEFAULT_MAX_RAW_OUTPUT_BYTES
    )
    raw_buffer = _BoundedByteBuffer(max_raw_bytes)
    queue: deque[bytes] = deque()
    seen_tool_ids: set[str] = set()
    streamed_result_envelope: list[dict] = []

    def _read_stdout() -> None:
        try:
            stdout = proc.stdout
            if stdout is None:
                return
            while True:
                chunk = stdout.readline()
                if not chunk:
                    break
                raw_buffer.append(chunk)
                queue.append(chunk)
        except Exception:
            pass

    def _handle_object(obj: dict) -> None:
        if obj.get("type") == "result":
            streamed_result_envelope.clear()
            streamed_result_envelope.append(obj)
        if on_event is None:
            return
        for event_type, message, data in stream_event_to_progress(obj, cwd):
            if event_type == "tool":
                tool_id = str(data.get("toolId") or "")
                if tool_id:
                    if tool_id in seen_tool_ids:
                        continue
                    seen_tool_ids.add(tool_id)
            try:
                on_event(event_type, message, data)
            except Exception:
                pass

    def _drain_queue() -> None:
        while True:
            try:
                chunk = queue.popleft()
            except IndexError:
                break
            text = chunk.decode("utf-8", errors="replace").strip()
            if not text:
                continue
            try:
                obj = json.loads(text)
            except Exception:
                continue
            if isinstance(obj, dict):
                _handle_object(obj)

    reader = threading.Thread(target=_read_stdout, daemon=True)
    reader.start()
    timed_out = False
    cancelled = False
    try:
        while proc.poll() is None:
            _drain_queue()
            try:
                pump()
            except BaseException:
                _kill_tree(proc)
                cancelled = True
                raise
            if check_cancel():
                _kill_tree(proc)
                cancelled = True
                raise ClaudeCancelled(f"{label} cancelled")
            if time.monotonic() - started > cfg.claude_timeout_seconds:
                _kill_tree(proc)
                timed_out = True
                break
            time.sleep(0.25)
    finally:
        try:
            reader.join(timeout=5)
        except Exception:
            pass
        _drain_queue()
        for handle in (in_f, err_f):
            try:
                handle.close()
            except Exception:
                pass
        try:
            if proc.stdout is not None:
                proc.stdout.close()
        except Exception:
            pass
        raw_out = raw_buffer.getbytes().decode("utf-8", errors="replace")
        raw_err = err_path.read_text(encoding="utf-8", errors="replace") if err_path.exists() else ""
        duration = time.monotonic() - started
        _cleanup(tmpdir)
    raw_out = redact(raw_out, cfg.secrets())
    raw_err = redact(raw_err, cfg.secrets())
    combined_tail = tail((raw_out + "\n" + raw_err).strip(), 8000)
    if timed_out:
        raise ClaudeTimeout(f"{label} timed out after {int(duration)}s", log_tail=tail(combined_tail))
    if cancelled:
        raise ClaudeCancelled(f"{label} cancelled")
    rc = proc.returncode if proc is not None else -1
    if rc != 0:
        raise ClaudeError(
            f"{label} exited with code {rc}: {tail(raw_err or raw_out, 500)}",
            code="AI_CODING_FAILED", retryable=True, log_tail=combined_tail,
        )
    # 优先使用流式阶段已完整捕获的 result envelope，即使原始日志超大触发内存截断也不丢失摘要与元数据
    captured_env = streamed_result_envelope[-1] if streamed_result_envelope else None
    parsed = None
    if captured_env is not None:
        parsed = parse_claude_output(redact(json.dumps(captured_env, ensure_ascii=False), cfg.secrets()))
    if parsed is None:
        parsed = parse_claude_output(raw_out)
    if parsed is None:
        raise ClaudeError(
            f"{label} returned no JSON result: {tail(raw_out or raw_err, 500)}",
            code="AI_INVALID_OUTPUT", retryable=True, log_tail=combined_tail,
        )
    meta_env = captured_env if captured_env is not None else pick_result_envelope(load_json_objects(raw_out))
    meta = extract_result_meta(meta_env)
    if meta:
        parsed["_meta"] = meta
    parsed["_log_tail"] = combined_tail
    parsed["_duration_seconds"] = round(duration, 2)
    return parsed


def load_json_objects(raw: str) -> list[dict]:
    """Load JSON objects from a single JSON document, array, or JSONL stream."""
    if not raw or not raw.strip():
        return []
    text = raw.strip()
    try:
        loaded = json.loads(text)
    except Exception:
        loaded = None
    if isinstance(loaded, dict):
        return [loaded]
    if isinstance(loaded, list):
        return [item for item in loaded if isinstance(item, dict)]
    objects: list[dict] = []
    for line in text.splitlines():
        line = line.strip()
        if not line.startswith("{"):
            continue
        try:
            item = json.loads(line)
        except Exception:
            continue
        if isinstance(item, dict):
            objects.append(item)
    return objects


def pick_result_envelope(objects: list[dict]) -> dict | None:
    for item in reversed(objects):
        if item.get("type") == "result":
            return item
    return None


def _as_int(value) -> int:
    try:
        if isinstance(value, bool):
            return 0
        return int(value or 0)
    except Exception:
        return 0


def extract_result_meta(env: dict | None) -> dict:
    """Extract model, usage, cost and timing from a stream-json result envelope."""
    if not isinstance(env, dict):
        return {}
    meta: dict = {}
    model = env.get("model")
    model_usage = env.get("modelUsage")
    if isinstance(model_usage, dict) and model_usage and not model:
        model = next(iter(model_usage.keys()), "")
    if model:
        meta["model"] = str(model)
    usage = env.get("usage")
    tokens_in = tokens_out = cache_read = 0
    found = False
    if isinstance(usage, dict):
        found = True
        tokens_in += _as_int(usage.get("input_tokens"))
        tokens_in += _as_int(usage.get("cache_creation_input_tokens"))
        cache_read = _as_int(usage.get("cache_read_input_tokens"))
        tokens_in += cache_read
        tokens_out += _as_int(usage.get("output_tokens"))
    elif isinstance(model_usage, dict) and model_usage:
        found = True
        for item in model_usage.values():
            if not isinstance(item, dict):
                continue
            cache_read += _as_int(item.get("cacheReadInputTokens"))
            tokens_in += _as_int(item.get("inputTokens"))
            tokens_in += _as_int(item.get("cacheReadInputTokens"))
            tokens_in += _as_int(item.get("cacheCreationInputTokens"))
            tokens_out += _as_int(item.get("outputTokens"))
    if found:
        meta["inputTokens"] = tokens_in
        meta["outputTokens"] = tokens_out
        meta["totalTokens"] = tokens_in + tokens_out
        if cache_read:
            meta["cacheReadTokens"] = cache_read
    cost = env.get("total_cost_usd")
    if isinstance(cost, (int, float)) and not isinstance(cost, bool):
        meta["costUsd"] = round(float(cost), 4)
    duration_ms = env.get("duration_ms")
    if isinstance(duration_ms, (int, float)) and not isinstance(duration_ms, bool):
        meta["durationMs"] = int(duration_ms)
    turns = env.get("num_turns")
    if isinstance(turns, (int, float)) and not isinstance(turns, bool):
        meta["turns"] = int(turns)
    return meta


def _relative_path(value: str, cwd: Path | None) -> str:
    value = value.strip()
    if not value or cwd is None:
        return value
    try:
        return Path(value).resolve().relative_to(Path(cwd).resolve()).as_posix()
    except Exception:
        return value


def _tool_use_progress(block: dict, cwd: Path | None) -> list[tuple[str, str, dict]]:
    name = str(block.get("name") or "Tool")
    tool_input = block.get("input")
    if not isinstance(tool_input, dict):
        tool_input = {}
    label = TOOL_LABELS.get(name, name)
    if name in ("Read", "Edit", "Write"):
        target = _relative_path(str(tool_input.get("file_path") or ""), cwd)
    elif name == "Bash":
        target = " ".join(str(tool_input.get("command") or "").split())
    elif name in ("Glob", "Grep"):
        target = str(tool_input.get("pattern") or "")
        path = str(tool_input.get("path") or "")
        if path:
            target = f"{target} @ {_relative_path(path, cwd)}"
    else:
        target = json.dumps(tool_input, ensure_ascii=False, default=str)
        target = " ".join(target.split())
    target = target[:200]
    message = f"{label} {target}".strip()
    data: dict = {"tool": name, "phase": "claude_tool"}
    tool_id = str(block.get("id") or "")
    if tool_id:
        data["toolId"] = tool_id
    if target:
        data["target"] = target
    return [("tool", message, data)]


def stream_event_to_progress(obj: dict, cwd: Path | None = None) -> list[tuple[str, str, dict]]:
    """Translate one Claude stream-json object into executor progress events."""
    if not isinstance(obj, dict):
        return []
    kind = str(obj.get("type") or "")
    if kind == "system" and str(obj.get("subtype") or "") == "init":
        model = str(obj.get("model") or "").strip()
        if not model:
            return []
        return [("model", f"Claude 模型：{model}", {"model": model, "phase": "claude_init"})]
    if kind == "assistant":
        message = obj.get("message")
        blocks = message.get("content") if isinstance(message, dict) else None
        events: list[tuple[str, str, dict]] = []
        if isinstance(blocks, list):
            for block in blocks:
                if isinstance(block, dict) and block.get("type") == "tool_use":
                    events.extend(_tool_use_progress(block, cwd))
        return events
    return []


def parse_claude_output(raw: str) -> dict | None:
    """Parse Claude CLI output envelope (json array or stream-json) and embedded JSON result."""
    if not raw or not raw.strip():
        return None
    text = raw.strip()
    objects = load_json_objects(raw)
    whole_json = None
    try:
        whole_json = json.loads(text)
    except Exception:
        whole_json = None
    env_obj = pick_result_envelope(objects)
    if env_obj is None and whole_json is not None and objects:
        env_obj = objects[-1]
    if env_obj is not None:
        result = env_obj.get("result")
        if isinstance(result, dict):
            return result
        if isinstance(result, str):
            inner = extract_json_object(result)
            if inner is not None:
                return inner
        # Some CLIs return structured_output
        structured = env_obj.get("structured_output")
        if isinstance(structured, dict):
            return structured
        if env_obj.get("type") != "result" and any(
            k in env_obj for k in ("success", "accepted", "passed", "summary", "changed")
        ):
            return env_obj
    inner = extract_json_object(text)
    return inner


def _cleanup(tmpdir: Path) -> None:
    try:
        shutil.rmtree(tmpdir, ignore_errors=True)
    except Exception:
        pass
