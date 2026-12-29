# SPDX-License-Identifier: MIT
"""Git operations for per-job worktrees without persisting tokens on disk."""
from __future__ import annotations

import base64
import contextlib
import os
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import uuid
from collections import deque
from pathlib import Path

from .util import redact

DEV_BRANCH_RE = re.compile(r"^agent/([A-Za-z0-9][A-Za-z0-9._-]*)$")
RESOLVE_BRANCH_RE = re.compile(r"^resolve/ji-([0-9]+)/([^/]+)/r([0-9]+)$")
INTEGRATION_BRANCH_RE = re.compile(r"^integration/ji-([0-9]+)/r([0-9]+)$")
ROLLBACK_BRANCH_RE = re.compile(r"^rollback/ji-([0-9]+)/([A-Za-z0-9._-]+)$")
RELEASE_TAG_RE = re.compile(r"^release/JI-([0-9]+)-r([0-9]+)$")
ROLLBACK_TAG_RE = re.compile(r"^rollback/JI-([0-9]+)(?:[-_][A-Za-z0-9._-]+)?$")

_SHA_RE = re.compile(r"^[0-9a-fA-F]{7,64}$")
_FULL_SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")
_MARKER_START_RE = re.compile(r"^(<{7}|={7}|>{7})(\s|$)")
_FLYWAY_MIGRATION_RE = re.compile(
    r"(?:^|/)V([0-9]+(?:[._][0-9]+)*)__([^/]+)\.sql$",
    re.IGNORECASE,
)
_BINARY_EXTENSIONS = frozenset({
    ".png", ".jpg", ".jpeg", ".gif", ".bmp", ".webp", ".ico", ".pdf",
    ".zip", ".tar", ".gz", ".bz2", ".xz", ".7z", ".rar",
    ".jar", ".war", ".ear", ".class", ".pyc", ".pyo", ".so", ".dll",
    ".dylib", ".exe", ".bin", ".dat", ".wasm", ".woff", ".woff2",
    ".ttf", ".eot", ".otf", ".mp3", ".mp4", ".wav", ".avi", ".mov",
    ".sqlite", ".db",
})
_RELEASE_LOCKFILE_NAMES = frozenset({
    "package-lock.json", "npm-shrinkwrap.json", "yarn.lock", "pnpm-lock.yaml",
    "bun.lockb", "cargo.lock", "go.sum", "poetry.lock", "pipfile.lock",
    "composer.lock", "gemfile.lock", "uv.lock", "gradle.lockfile",
    "packages.lock.json", "mix.lock", "podfile.lock", "pubspec.lock",
    "flake.lock",
})
_MAX_PIPE_CHARS = 16 * 1024 * 1024


class _PipeCollector:
    """有界流式管道收集器，防止子进程大量输出导致 OS 管道阻塞死锁或撑爆内存。"""

    def __init__(self, max_chars: int = _MAX_PIPE_CHARS):
        self.max_chars = max(4096, int(max_chars))
        self._head_limit = self.max_chars // 4
        self._tail_limit = self.max_chars - self._head_limit
        self._head: list[str] = []
        self._head_len = 0
        self._tail: deque[str] = deque()
        self._tail_len = 0
        self.truncated = False

    def append(self, text: str) -> None:
        if not text:
            return
        if not self.truncated and self._head_len + self._tail_len + len(text) <= self.max_chars:
            if self._head_len < self._head_limit:
                take = min(len(text), self._head_limit - self._head_len)
                self._head.append(text[:take])
                self._head_len += take
                rest = text[take:]
                if rest:
                    self._tail.append(rest)
                    self._tail_len += len(rest)
            else:
                self._tail.append(text)
                self._tail_len += len(text)
            return
        self.truncated = True
        if len(text) >= self._tail_limit:
            self._tail.clear()
            self._tail.append(text[-self._tail_limit:])
            self._tail_len = self._tail_limit
            return
        self._tail.append(text)
        self._tail_len += len(text)
        while self._tail_len > self._tail_limit and self._tail:
            excess = self._tail_len - self._tail_limit
            first = self._tail[0]
            if len(first) <= excess:
                self._tail.popleft()
                self._tail_len -= len(first)
            else:
                self._tail[0] = first[excess:]
                self._tail_len -= excess

    def value(self) -> str:
        if not self.truncated:
            return "".join(self._head) + "".join(self._tail)
        return "".join(self._head) + "\n... [输出超出上限已截断] ...\n" + "".join(self._tail)


def _git_log_warn(message: str, secrets: list[str] | tuple[str, ...] = ()) -> None:
    """输出脱敏后的 Git 操作告警日志。"""
    stamp = time.strftime("%Y-%m-%d %H:%M:%S")
    safe = redact(message, secrets)
    try:
        print(f"[{stamp}] [gitops-warn] {safe}", file=sys.stderr, flush=True)
    except Exception:
        pass


def _handle_remove_readonly(func, path, _exc_info) -> None:
    """Windows 下清理包含只读属性（如 .git 对象）目录时的权限补偿回调。"""
    try:
        os.chmod(path, stat.S_IWRITE | stat.S_IREAD)
        func(path)
    except Exception:
        pass


class GitError(RuntimeError):
    pass


class BranchProtectionError(GitError):
    """当执行器试图越权写入受保护分支或执行强制推送时抛出（不可重试）。"""


class BaseShaDriftError(GitError):
    """发布前检测到目标分支基线已前进漂移（不可重试 BASE_SHA_DRIFT）。"""


class TreeShaMismatchError(GitError):
    """发布提交树哈希与已验证集成树哈希不一致（不可重试 TREE_SHA_MISMATCH）。"""


def _strip_refs_heads(branch: str | None) -> str:
    text = str(branch or "").strip()
    if text.startswith("refs/heads/"):
        return text[len("refs/heads/"):]
    return text


def _validate_ref_common(text: str) -> str:
    """基础分支名合法性校验，防止路径穿越、refspec 注入与非法字符。"""
    if (
        not text
        or ".." in text
        or "//" in text
        or text.startswith("/")
        or text.endswith("/")
        or text.endswith(".lock")
        or text.startswith("refs/heads/")
        or "@{" in text
        or any(ch.isspace() or ch in "~^:?*[\\" for ch in text)
    ):
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: 非法或受保护的分支名称 {text or '<empty>'}"
        )
    return text


def assert_dev_branch(branch: str | None, item_key: str | None = None) -> str:
    """开发作业仅允许写入 ``agent/<itemKey>``，严禁写入合并集/集成/主干分支。"""
    text = _validate_ref_common(str(branch or "").strip())
    if text.startswith("agent/set/"):
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: 开发作业禁止写入历史合并集分支 {text}"
        )
    match = DEV_BRANCH_RE.match(text)
    if not match or "/" in match.group(1):
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: 开发作业仅允许写入 agent/<itemKey>，当前为 {text}"
        )
    if item_key is not None:
        expected = str(item_key).strip()
        if not expected or match.group(1) != expected:
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 开发作业分支必须为 agent/{expected or '<itemKey>'}，当前为 {text}"
            )
    return text


def assert_resolve_branch(
    branch: str | None,
    *,
    joint_iteration_id=None,
    item_key: str | None = None,
    revision: int | str | None = None,
) -> str:
    """RELEASE_RESOLVE 仅允许写入 ``resolve/ji-<id>/<itemKey>/r<rev>``。"""
    text = _validate_ref_common(str(branch or "").strip())
    match = RESOLVE_BRANCH_RE.match(text)
    if not match:
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: RELEASE_RESOLVE 仅允许写入 resolve/ji-<id>/<itemKey>/r<rev>，"
            f"当前为 {text}"
        )
    ji_part, key_part, rev_part = match.groups()
    if joint_iteration_id is not None and str(joint_iteration_id).strip() != "":
        if ji_part != str(joint_iteration_id).strip():
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 解决分支 ji-{ji_part} 与当前迭代集 {joint_iteration_id} 不匹配"
            )
    if item_key is not None and str(item_key).strip() != "":
        if key_part != str(item_key).strip():
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 解决分支工作项 {key_part} 与目标成员 {item_key} 不匹配"
            )
    if revision is not None and str(revision).strip() != "":
        if rev_part != str(revision).strip():
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 解决分支版本 r{rev_part} 与当前 revision r{revision} 不匹配"
            )
    return text


def assert_integration_branch(
    branch: str | None,
    *,
    joint_iteration_id=None,
    revision: int | str | None = None,
) -> str:
    """RELEASE_BUILD_VERIFY 仅允许写入 ``integration/ji-<id>/r<rev>``。"""
    text = _validate_ref_common(str(branch or "").strip())
    match = INTEGRATION_BRANCH_RE.match(text)
    if not match:
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: RELEASE_BUILD_VERIFY 仅允许写入 integration/ji-<id>/r<rev>，"
            f"当前为 {text}"
        )
    ji_part, rev_part = match.groups()
    if joint_iteration_id is not None and str(joint_iteration_id).strip() != "":
        if ji_part != str(joint_iteration_id).strip():
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 集成分支 ji-{ji_part} 与当前迭代集 {joint_iteration_id} 不匹配"
            )
    if revision is not None and str(revision).strip() != "":
        if rev_part != str(revision).strip():
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 集成分支版本 r{rev_part} 与当前 revision r{revision} 不匹配"
            )
    return text


def assert_rollback_branch(branch: str | None, *, joint_iteration_id=None) -> str:
    """RELEASE_ROLLBACK 仅允许写入 ``rollback/ji-<id>/<ts>``。"""
    text = _validate_ref_common(str(branch or "").strip())
    match = ROLLBACK_BRANCH_RE.match(text)
    if not match:
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: RELEASE_ROLLBACK 仅允许写入 rollback/ji-<id>/<ts>，"
            f"当前为 {text}"
        )
    ji_part = match.group(1)
    if joint_iteration_id is not None and str(joint_iteration_id).strip() != "":
        if ji_part != str(joint_iteration_id).strip():
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 回滚分支 ji-{ji_part} 与当前迭代集 {joint_iteration_id} 不匹配"
            )
    return text


def assert_writable_branch(job_type: str | None, branch: str | None, **params) -> str:
    """按作业类型强制校验可写分支白名单；任何越界一律抛出不可重试的 BranchProtectionError。"""
    kind = str(job_type or "").strip().upper()
    if kind == "RELEASE_PRECHECK":
        raise BranchProtectionError(
            "BRANCH_PROTECTED: RELEASE_PRECHECK 为只读作业，严禁创建、提交或推送任何分支"
        )
    if kind in ("CODING", "DEV", "DEVELOPMENT"):
        return assert_dev_branch(branch, item_key=params.get("item_key"))
    if kind == "RELEASE_RESOLVE":
        return assert_resolve_branch(
            branch,
            joint_iteration_id=params.get("joint_iteration_id"),
            item_key=params.get("item_key"),
            revision=params.get("revision"),
        )
    if kind == "RELEASE_BUILD_VERIFY":
        return assert_integration_branch(
            branch,
            joint_iteration_id=params.get("joint_iteration_id"),
            revision=params.get("revision"),
        )
    if kind == "RELEASE_ROLLBACK":
        return assert_rollback_branch(
            branch,
            joint_iteration_id=params.get("joint_iteration_id"),
        )
    if kind == "RELEASE_PUBLISH":
        text = _validate_ref_common(_strip_refs_heads(branch))
        expected = _strip_refs_heads(params.get("expected_base_ref"))
        if not expected or text != expected:
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: RELEASE_PUBLISH 仅允许原子写入目标基线 {expected or '<baseRef>'}，"
                f"当前为 {text}"
            )
        if text.startswith(("integration/", "resolve/", "rollback/", "agent/")):
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 禁止将 {text} 作为发布目标基线"
            )
        return text
    raise BranchProtectionError(
        f"BRANCH_PROTECTED: 未授权写入分支 {branch or '<empty>'}（未知作业类型 {kind or '<empty>'}）"
    )


def assert_no_reverse_merge(target_branch: str | None, base_ref: str | None,
                            source_branch: str | None = None) -> None:
    """严禁向源分支或 integration/* 反向合并目标基线。"""
    target = _strip_refs_heads(target_branch)
    base = _strip_refs_heads(base_ref)
    source = _strip_refs_heads(source_branch)
    if source and target == source:
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: 禁止向源分支 {source} 反向合并或直接写入"
        )
    if target.startswith("integration/"):
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: 集成分支 {target} 为只读产物，禁止反向合并 {base or '目标分支'}"
        )
    if target.startswith("agent/"):
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: 禁止向任务源分支 {target} 反向合并目标分支"
        )


def assert_deletable_temp_branch(branch: str | None) -> str:
    """清理临时分支白名单：仅允许删除 integration/ji-*、resolve/ji-*、rollback/ji-*。"""
    text = _validate_ref_common(_strip_refs_heads(branch))
    if not (
        INTEGRATION_BRANCH_RE.match(text)
        or RESOLVE_BRANCH_RE.match(text)
        or ROLLBACK_BRANCH_RE.match(text)
    ):
        raise BranchProtectionError(
            f"BRANCH_PROTECTED: 拒绝删除非临时发布分支 {text}"
        )
    return text


def _glob_to_regex(pattern: str) -> re.Pattern[str]:
    """将支持 `**`、`*`、`?` 的路径规则编译为正则表达式（纯标准库实现）。"""
    norm = normalize_path(pattern).lstrip("/")
    if not norm:
        return re.compile(r"^$")
    out: list[str] = ["^"]
    i = 0
    n = len(norm)
    while i < n:
        ch = norm[i]
        if ch == "*":
            if i + 1 < n and norm[i + 1] == "*":
                if i + 2 < n and norm[i + 2] == "/":
                    out.append("(?:.*/)?")
                    i += 3
                    continue
                out.append(".*")
                i += 2
                continue
            out.append("[^/]*")
            i += 1
        elif ch == "?":
            out.append("[^/]")
            i += 1
        else:
            out.append(re.escape(ch))
            i += 1
    out.append("$")
    return re.compile("".join(out))


def match_path_patterns(path: str, patterns: list[str] | tuple[str, ...] | None) -> bool:
    """判断规范化路径是否命中给定 glob 规则列表。"""
    norm = normalize_path(path).lstrip("/")
    if not norm or not patterns:
        return False
    for pat in patterns:
        text = str(pat or "").strip()
        if not text:
            continue
        if _glob_to_regex(text).match(norm):
            return True
    return False


def extract_flyway_migration_version(path: str) -> str | None:
    """从 Flyway SQL 迁移路径提取规范版本号（如 `V32`、`V32.1`）。"""
    norm = normalize_path(path)
    match = _FLYWAY_MIGRATION_RE.search(norm)
    if not match:
        return None
    ver = match.group(1).replace("_", ".")
    return f"V{ver}"


def _is_binary_or_lock_path(path: str) -> bool:
    norm = normalize_path(path).lower()
    if not norm:
        return False
    base = norm.rsplit("/", 1)[-1]
    if base in _RELEASE_LOCKFILE_NAMES:
        return True
    for ext in _BINARY_EXTENSIONS:
        if norm.endswith(ext):
            return True
    return False


def _assert_no_force_push_args(args: list[str]) -> None:
    """底线护栏：在所有 git 命令执行前拦截任何 `--force` / `-f` / `+ref` 推送。"""
    if not args or Path(str(args[0])).name.lower().rstrip(".exe") != "git":
        return
    # 跳过 git -C <dir> / -c k=v 等全局选项找到子命令
    idx = 1
    subcmd = ""
    while idx < len(args):
        tok = str(args[idx])
        if tok in ("-C", "-c", "--git-dir", "--work-tree", "--namespace"):
            idx += 2
            continue
        if tok.startswith(("-C", "-c", "--git-dir=", "--work-tree=")):
            idx += 1
            continue
        if tok.startswith("-"):
            idx += 1
            continue
        subcmd = tok
        idx += 1
        break
    if subcmd != "push":
        return
    for tok_raw in args[idx:]:
        tok = str(tok_raw)
        if tok in ("-f", "--force", "--mirror") or tok.startswith(
            ("--force-with-lease", "--force-if-includes")
        ):
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 严禁执行强制推送参数 {tok}"
            )
        if tok.startswith("+") and not tok.startswith("+-"):
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: 严禁使用强制 refspec 推送 {tok}"
            )


def normalize_path(path: str | None) -> str:
    value = str(path or "").strip().replace("\\", "/")
    while value.startswith("./"):
        value = value[2:]
    return value


def assert_commit_sha(value: str | None, label: str = "sha") -> str:
    """Merge-set inputs must be immutable commit SHAs, never branch names."""
    text = str(value or "").strip()
    if not _SHA_RE.match(text):
        raise GitError(f"{label} must be a commit SHA, got {text or '<empty>'}")
    return text


class GitOps:
    def __init__(self, cfg):
        self.cfg = cfg
        self.work_root = cfg.work_root
        self.repos_dir = self.work_root / "repos"
        self.worktrees_dir = self.work_root / "worktrees"
        self._locks_guard = threading.Lock()
        self._repo_locks: dict[str, threading.RLock] = {}

    def _repo_lock(self, repo: Path) -> threading.RLock:
        key = str(repo.expanduser().resolve(strict=False))
        with self._locks_guard:
            lock = self._repo_locks.get(key)
            if lock is None:
                lock = threading.RLock()
                self._repo_locks[key] = lock
            return lock

    @contextlib.contextmanager
    def _locked_repo(self, repo: Path, pump=None):
        """按仓库目录加细粒度互斥锁，避免并发任务同时操作同一主仓库触发 .git/*.lock 冲突。"""
        lock = self._repo_lock(repo)
        while not lock.acquire(timeout=0.5):
            if pump:
                pump()
        try:
            yield
        finally:
            lock.release()

    # -- subprocess helpers -------------------------------------------------
    def _auth_env(self, url: str | None = None) -> dict[str, str]:
        env = os.environ.copy()
        env["GIT_TERMINAL_PROMPT"] = "0"
        env.setdefault("GIT_ASKPASS", "")
        env["LC_ALL"] = "C"
        configs: list[tuple[str, str]] = []
        try:
            inherited = int(env.get("GIT_CONFIG_COUNT") or 0)
        except ValueError:
            inherited = 0
        for index in range(inherited):
            key = env.get(f"GIT_CONFIG_KEY_{index}")
            if key:
                configs.append((key, env.get(f"GIT_CONFIG_VALUE_{index}", "")))
        configs.append(("credential.helper", ""))
        ca_bundle = getattr(self.cfg, "ca_bundle", None)
        if not self.cfg.git_ssl_verify:
            env["GIT_SSL_NO_VERIFY"] = "1"
            env.pop("GIT_SSL_CAINFO", None)
        else:
            env.pop("GIT_SSL_NO_VERIFY", None)
            if ca_bundle:
                ca_str = str(ca_bundle)
                env["GIT_SSL_CAINFO"] = ca_str
                configs.append(("http.sslCAInfo", ca_str))
        token = self.cfg.gitlab_dev_token
        if url:
            try:
                parts = urllib.parse.urlsplit(url)
            except ValueError:
                parts = None
            if parts and parts.scheme in ("http", "https") and parts.hostname:
                scope = f"{parts.scheme}://{parts.netloc}/"
                if token:
                    basic = base64.b64encode(("oauth2:" + token).encode("utf-8")).decode("ascii")
                    configs.append((f"http.{scope}.extraHeader", f"Authorization: Basic {basic}"))
                if self.cfg.git_ssl_verify and ca_bundle:
                    configs.append((f"http.{scope}.sslCAInfo", str(ca_bundle)))
        if configs:
            env["GIT_CONFIG_COUNT"] = str(len(configs))
            for index, (key, value) in enumerate(configs):
                env[f"GIT_CONFIG_KEY_{index}"] = key
                env[f"GIT_CONFIG_VALUE_{index}"] = value
        return env

    def _run_rc(self, args: list[str], cwd: Path | None = None, url: str | None = None,
                timeout: int | None = None, pump=None,
                extra_env: dict[str, str] | None = None) -> tuple[int, str, str]:
        _assert_no_force_push_args(args)
        env = self._auth_env(url)
        if extra_env:
            env.update(extra_env)
        proc = subprocess.Popen(
            args, cwd=str(cwd) if cwd else None, env=env,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            encoding="utf-8", errors="replace", stdin=subprocess.DEVNULL,
        )
        out_collector = _PipeCollector()
        err_collector = _PipeCollector()

        def _drain(stream, collector: _PipeCollector) -> None:
            if stream is None:
                return
            try:
                while True:
                    chunk = stream.read(8192)
                    if not chunk:
                        break
                    collector.append(chunk)
            except Exception:
                pass

        t_out = threading.Thread(target=_drain, args=(proc.stdout, out_collector), daemon=True)
        t_err = threading.Thread(target=_drain, args=(proc.stderr, err_collector), daemon=True)
        t_out.start()
        t_err.start()

        def _close_pipes() -> None:
            for stream in (proc.stdout, proc.stderr):
                if stream is not None:
                    try:
                        stream.close()
                    except Exception:
                        pass

        def _kill_and_reap() -> None:
            try:
                if proc.poll() is None:
                    proc.kill()
            except Exception:
                pass
            try:
                proc.wait(timeout=5)
            except Exception:
                pass
            t_out.join(timeout=2)
            t_err.join(timeout=2)
            _close_pipes()
            if t_out.is_alive():
                t_out.join(timeout=2)
            if t_err.is_alive():
                t_err.join(timeout=2)

        limit = timeout or 600
        deadline = time.monotonic() + limit
        try:
            while proc.poll() is None:
                if pump:
                    pump()
                if time.monotonic() > deadline:
                    _kill_and_reap()
                    raise GitError(
                        f"git timeout after {limit}s: "
                        f"{redact(' '.join(args), self.cfg.secrets())[:200]}"
                    )
                time.sleep(0.05)
        except BaseException:
            _kill_and_reap()
            raise
        try:
            proc.wait(timeout=5)
        except Exception:
            pass
        t_out.join(timeout=10)
        t_err.join(timeout=10)
        _close_pipes()
        if t_out.is_alive():
            t_out.join(timeout=2)
        if t_err.is_alive():
            t_err.join(timeout=2)
        return proc.returncode, out_collector.value(), err_collector.value()

    def _run(self, args: list[str], cwd: Path | None = None, url: str | None = None,
             timeout: int | None = None, pump=None) -> str:
        rc, out, err = self._run_rc(args, cwd=cwd, url=url, timeout=timeout, pump=pump)
        if rc != 0:
            message = redact((err or out or "").strip(), self.cfg.secrets())[-600:]
            safe_args = redact(" ".join(args[:4]), self.cfg.secrets())[:200]
            raise GitError(f"git failed ({rc}) {safe_args}: {message}")
        return out

    def _git(self, repo: Path, *args: str, url: str | None = None, pump=None,
             timeout: int | None = None) -> str:
        return self._run(["git", "-C", str(repo), *args], cwd=None, url=url,
                         timeout=timeout, pump=pump)

    def _git_rc(self, repo: Path, *args: str, url: str | None = None, pump=None,
                timeout: int | None = None,
                extra_env: dict[str, str] | None = None) -> tuple[int, str, str]:
        return self._run_rc(["git", "-C", str(repo), *args], cwd=None, url=url,
                            timeout=timeout, pump=pump, extra_env=extra_env)

    def assert_writable_branch(self, job_type: str | None, branch: str | None, **params) -> str:
        return assert_writable_branch(job_type, branch, **params)

    # -- repository management ---------------------------------------------
    def repo_dir(self, project_key: str, repository_url: str, local_path: str | None = None) -> Path:
        if local_path:
            p = Path(local_path).expanduser()
            if (p / ".git").exists():
                return p
        raw = str(project_key or "").strip().lower()
        # 仅保留 [a-z0-9._-]，消除 \ / .. 等路径穿越成分
        slug = re.sub(r"[^a-z0-9._-]+", "_", raw).strip("._-")
        if not slug or slug in (".", ".."):
            slug = "repo"
        repos_root = self.repos_dir.resolve(strict=False)
        candidate = (self.repos_dir / slug).resolve(strict=False)
        try:
            candidate.relative_to(repos_root)
        except ValueError:
            slug = "repo"
        return self.repos_dir / slug

    def ensure_repo(self, project_key: str, repository_url: str,
                    local_path: str | None = None, pump=None) -> Path:
        repo = self.repo_dir(project_key, repository_url, local_path)
        clean = repository_url.rstrip("/")
        if not clean:
            raise GitError("repositoryUrl missing")
        with self._locked_repo(repo, pump=pump):
            if not (repo / ".git").exists():
                repo.parent.mkdir(parents=True, exist_ok=True)
                self._run(["git", "init", str(repo)], pump=pump)
                self._git(repo, "remote", "add", "origin", clean, pump=pump)
            else:
                current = self._git(repo, "remote", "get-url", "origin", pump=pump).strip()
                if current != clean:
                    self._git(repo, "remote", "set-url", "origin", clean, pump=pump)
            self._git(repo, "fetch", "--prune", "origin", url=clean, pump=pump, timeout=900)
        return repo

    def remote_branch_exists(self, repo: Path, branch: str, pump=None) -> bool:
        return self.remote_head(repo, branch, pump=pump) is not None

    def _origin(self, repo: Path) -> str:
        return self._git(repo, "remote", "get-url", "origin").strip()

    def fetch_remote_branch(self, repo: Path, branch: str, pump=None) -> str:
        origin = self._origin(repo)
        self._git(repo, "fetch", "origin",
                  f"+refs/heads/{branch}:refs/remotes/origin/{branch}",
                  url=origin, pump=pump, timeout=600)
        return self._git(repo, "rev-parse",
                         f"refs/remotes/origin/{branch}^{{commit}}", pump=pump).strip()

    def start_sha(self, repo: Path, branch: str, base_branch: str,
                  pump=None, preferred_sha: str | None = None) -> tuple[str, bool]:
        """Resolve start commit and whether remote branch (or snapshot commit) already exists."""
        with self._locked_repo(repo, pump=pump):
            origin = self._origin(repo)
            exists = self.remote_branch_exists(repo, branch, pump=pump)
            if exists:
                try:
                    sha = self.fetch_remote_branch(repo, branch, pump=pump)
                except GitError as exc:
                    raise GitError(f"cannot resolve ref {branch}: {exc}") from exc
                return sha, True

            candidate_sha = (preferred_sha or "").strip()
            if candidate_sha:
                try:
                    self._git(repo, "fetch", "origin", candidate_sha,
                              url=origin, pump=pump, timeout=300)
                    sha = self._git(repo, "rev-parse", f"{candidate_sha}^{{commit}}",
                                    pump=pump).strip()
                    if sha:
                        return sha, True
                except GitError:
                    pass

            self._git(repo, "fetch", "origin",
                      f"+refs/heads/{base_branch}:refs/remotes/origin/{base_branch}",
                      url=origin, pump=pump, timeout=600)
            try:
                sha = self._git(repo, "rev-parse", f"refs/remotes/origin/{base_branch}^{{commit}}",
                                pump=pump).strip()
            except GitError as exc:
                raise GitError(f"cannot resolve ref {base_branch}: {exc}") from exc
            return sha, False

    def add_worktree(self, repo: Path, job_id: int | str, sha: str, pump=None) -> Path:
        with self._locked_repo(repo, pump=pump):
            self.worktrees_dir.mkdir(parents=True, exist_ok=True)
            # 每次创建均附带短随机后缀，确保重试/并发绝不复用脏工作树目录
            path = self.worktrees_dir / f"job-{job_id}-{os.getpid()}-{uuid.uuid4().hex[:8]}"
            while path.exists():
                path = self.worktrees_dir / f"job-{job_id}-{os.getpid()}-{uuid.uuid4().hex[:8]}"
            self._git(repo, "worktree", "add", "--detach", "--force", str(path), sha,
                      pump=pump, timeout=300)
            return path

    def remove_worktree(self, repo: Path, path: Path) -> None:
        if getattr(self.cfg, "keep_worktrees", False):
            return
        secrets = self.cfg.secrets()
        with self._locked_repo(repo):
            last_remove_err: Exception | None = None
            if repo.exists():
                for attempt in range(1, 4):
                    try:
                        self._run(
                            ["git", "-C", str(repo), "worktree", "remove", "--force", str(path)],
                            timeout=120,
                        )
                        last_remove_err = None
                        break
                    except Exception as exc:
                        last_remove_err = exc
                        if not path.exists():
                            last_remove_err = None
                            break
                        if attempt < 3:
                            time.sleep(0.2 * attempt)
                if last_remove_err is not None:
                    _git_log_warn(
                        f"git worktree remove 失败（将回退目录清理）path={path}: {last_remove_err}",
                        secrets,
                    )

            if path.exists():
                last_rm_err: Exception | None = None
                for attempt in range(1, 4):
                    try:
                        shutil.rmtree(path, onerror=_handle_remove_readonly)
                        if not path.exists():
                            last_rm_err = None
                            break
                        last_rm_err = OSError(f"worktree 目录仍存在: {path}")
                    except Exception as exc:
                        last_rm_err = exc
                    if attempt < 3:
                        time.sleep(0.2 * attempt)
                if last_rm_err is not None and path.exists():
                    _git_log_warn(
                        f"清理 worktree 目录失败（重试耗尽）path={path}: {last_rm_err}",
                        secrets,
                    )

            if repo.exists():
                for attempt in range(1, 3):
                    try:
                        self._run(["git", "-C", str(repo), "worktree", "prune"], timeout=60)
                        break
                    except Exception as exc:
                        if attempt == 2:
                            _git_log_warn(
                                f"git worktree prune 失败 repo={repo}: {exc}",
                                secrets,
                            )
                        else:
                            time.sleep(0.2)

    # -- worktree state -----------------------------------------------------
    def head_sha(self, worktree: Path, pump=None) -> str:
        return self._git(worktree, "rev-parse", "HEAD", pump=pump).strip()

    def changed_files(self, worktree: Path, pump=None) -> list[str]:
        out = self._git(worktree, "status", "--porcelain", pump=pump)
        return [line for line in out.splitlines() if line.strip()]

    def diff_summary(self, worktree: Path, base_sha: str, pump=None) -> str:
        try:
            return self._git(worktree, "diff", "--stat", base_sha, pump=pump).strip()
        except Exception:
            return ""

    def strip_file_from_new_commits(
        self,
        worktree: Path,
        start_sha: str,
        rel_path: str,
        pump=None,
    ) -> tuple[str, bool]:
        """仅针对本次执行新建提交区间 start_sha..HEAD，安全剔除指定文件（如 HANDOFF.md）。

        - 绝不修改 start_sha 及更早的历史提交；
        - 绝不破坏工作区磁盘上的文件与未提交代码改动；
        - 若某新提交仅包含被剔除文件（剔除后变为空提交），则自动省略该提交。
        返回 (更新后的 HEAD SHA, 是否发生过剔除)。
        """
        norm_rel = normalize_path(rel_path)
        head = self.head_sha(worktree, pump=pump)
        base = str(start_sha or "").strip()
        if not norm_rel or not base or head == base:
            return head, False

        rc_anc, _, _ = self._git_rc(
            worktree, "merge-base", "--is-ancestor", base, head, pump=pump
        )
        if rc_anc != 0:
            return head, False

        rc_log, touched_out, _ = self._git_rc(
            worktree, "log", "--format=%H", f"{base}..{head}", "--", norm_rel, pump=pump
        )
        if rc_log != 0 or not touched_out.strip():
            return head, False

        # 检查 start_sha 中原本是否已存在该文件，若存在则恢复为原版本而非强制删除
        orig_entry: tuple[str, str] | None = None
        rc_ls, ls_out, _ = self._git_rc(worktree, "ls-tree", base, "--", norm_rel, pump=pump)
        if rc_ls == 0 and ls_out.strip():
            first_line = ls_out.splitlines()[0]
            header = first_line.split("\t", 1)[0].split()
            if len(header) >= 3:
                orig_entry = (header[0], header[2])

        rev_out = self._git(worktree, "rev-list", "--reverse", f"{base}..{head}", pump=pump)
        commits = [line.strip() for line in rev_out.splitlines() if line.strip()]
        if not commits:
            return head, False

        commit_map: dict[str, str] = {base: base}
        last_parent = base
        with tempfile.TemporaryDirectory(prefix="steadtrack-strip-") as tmpdir:
            tmp_index = Path(tmpdir) / "index"
            msg_file = Path(tmpdir) / "commit-msg.txt"
            idx_env = {"GIT_INDEX_FILE": str(tmp_index)}
            for commit in commits:
                parents_line = self._git(
                    worktree, "rev-list", "--parents", "-n", "1", commit, pump=pump
                ).strip()
                orig_parents = parents_line.split()[1:]
                new_parents: list[str] = []
                for parent in orig_parents:
                    mapped = commit_map.get(parent, parent)
                    if mapped not in new_parents:
                        new_parents.append(mapped)
                if not new_parents:
                    new_parents = [last_parent]

                if tmp_index.exists():
                    try:
                        tmp_index.unlink()
                    except OSError:
                        pass
                rc_rt, _, err_rt = self._run_rc(
                    ["git", "-C", str(worktree), "read-tree", commit],
                    pump=pump,
                    extra_env=idx_env,
                )
                if rc_rt != 0:
                    raise GitError(
                        f"剔除 {norm_rel} 时 read-tree 失败: "
                        f"{redact(err_rt.strip(), self.cfg.secrets())[-400:]}"
                    )
                if orig_entry is None:
                    self._run_rc(
                        ["git", "-C", str(worktree), "update-index", "--force-remove", "--", norm_rel],
                        pump=pump,
                        extra_env=idx_env,
                    )
                else:
                    mode, blob_sha = orig_entry
                    self._run_rc(
                        [
                            "git", "-C", str(worktree), "update-index", "--add",
                            "--cacheinfo", f"{mode},{blob_sha},{norm_rel}",
                        ],
                        pump=pump,
                        extra_env=idx_env,
                    )
                rc_wt, tree_out, err_wt = self._run_rc(
                    ["git", "-C", str(worktree), "write-tree"],
                    pump=pump,
                    extra_env=idx_env,
                )
                if rc_wt != 0 or not tree_out.strip():
                    raise GitError(
                        f"剔除 {norm_rel} 时 write-tree 失败: "
                        f"{redact(err_wt.strip(), self.cfg.secrets())[-400:]}"
                    )
                new_tree = tree_out.strip()

                # 若单亲提交在剔除目标文件后与父节点树完全一致，说明为空提交，直接跳过
                if len(new_parents) == 1:
                    parent_tree = self._git(
                        worktree, "rev-parse", f"{new_parents[0]}^{{tree}}", pump=pump
                    ).strip()
                    if new_tree == parent_tree:
                        commit_map[commit] = new_parents[0]
                        last_parent = new_parents[0]
                        continue

                meta_raw = self._git(
                    worktree, "show", "-s",
                    "--format=%an%x00%ae%x00%ad%x00%cn%x00%ce%x00%cd%x00%B",
                    "--date=raw", commit, pump=pump,
                )
                parts = meta_raw.split("\0", 6)
                if len(parts) < 7:
                    raise GitError(f"无法解析提交元数据: {commit}")
                a_name, a_email, a_date, c_name, c_email, c_date, message = parts
                msg_file.write_text(message, encoding="utf-8")
                ct_args = ["git", "-C", str(worktree), "commit-tree", new_tree]
                for parent in new_parents:
                    ct_args.extend(["-p", parent])
                ct_args.extend(["-F", str(msg_file)])
                ct_env = {
                    "GIT_AUTHOR_NAME": a_name,
                    "GIT_AUTHOR_EMAIL": a_email,
                    "GIT_AUTHOR_DATE": a_date,
                    "GIT_COMMITTER_NAME": c_name,
                    "GIT_COMMITTER_EMAIL": c_email,
                    "GIT_COMMITTER_DATE": c_date,
                }
                rc_ct, ct_out, err_ct = self._run_rc(ct_args, pump=pump, extra_env=ct_env)
                if rc_ct != 0 or not ct_out.strip():
                    raise GitError(
                        f"剔除 {norm_rel} 时 commit-tree 失败: "
                        f"{redact(err_ct.strip(), self.cfg.secrets())[-400:]}"
                    )
                new_sha = ct_out.strip()
                commit_map[commit] = new_sha
                last_parent = new_sha

        new_head = commit_map.get(head, last_parent)
        if new_head == head:
            return head, False
        # 仅移动 HEAD 与同步目标文件暂存状态，保留工作区所有未提交改动及磁盘上的目标文件
        self._git(worktree, "reset", "--soft", new_head, pump=pump)
        if orig_entry is None:
            self._git_rc(
                worktree, "rm", "--cached", "-q", "--ignore-unmatch", "--", norm_rel, pump=pump
            )
        else:
            self._git_rc(worktree, "reset", "-q", new_head, "--", norm_rel, pump=pump)
        return new_head, True

    def commit_and_push(self, worktree: Path, branch: str, message: str,
                        pump=None, exclude_paths=None) -> str:
        excludes = [str(p).strip() for p in (exclude_paths or []) if str(p).strip()]
        if excludes:
            args = ["add", "-A", "--", "."]
            args.extend(f":(exclude){p}" for p in excludes)
            self._git(worktree, *args, pump=pump)
            for p in excludes:
                # Keep excluded files in the working tree but out of the index.
                self._git_rc(worktree, "reset", "-q", "--", p, pump=pump)
        else:
            self._git(worktree, "add", "-A", pump=pump)
        name = self.cfg.git_user_name
        email = self.cfg.git_user_email
        self._git(worktree, "-c", f"user.name={name}", "-c", f"user.email={email}",
                  "commit", "-m", message, pump=pump, timeout=300)
        sha = self.head_sha(worktree, pump=pump)
        origin = self._origin(worktree)
        self._git(worktree, "push", "origin", f"HEAD:refs/heads/{branch}",
                  url=origin, pump=pump, timeout=600)
        return sha

    # -- merge-set helpers ---------------------------------------------------
    def remote_head(self, repo: Path, branch: str, pump=None) -> str | None:
        if not str(branch or "").strip():
            return None
        out = self._git(repo, "ls-remote", "--heads", "origin", f"refs/heads/{branch}",
                        url=self._origin(repo), pump=pump, timeout=120)
        for line in out.splitlines():
            parts = line.split()
            if len(parts) >= 2 and parts[1] == f"refs/heads/{branch}":
                return parts[0].strip()
        return None

    def fetch_sha(self, repo: Path, sha: str, pump=None) -> str:
        """Make *sha* available locally without touching any branch; return full sha."""
        text = assert_commit_sha(sha)
        rc, out, _ = self._git_rc(repo, "rev-parse", "--verify", f"{text}^{{commit}}",
                                  pump=pump)
        if rc == 0 and out.strip():
            return out.strip()
        origin = self._origin(repo)
        last = ""
        for args in (["fetch", "origin", text], ["fetch", "--prune", "origin"]):
            try:
                self._git(repo, *args, url=origin, pump=pump, timeout=600)
                rc, out, _ = self._git_rc(repo, "rev-parse", "--verify", f"{text}^{{commit}}",
                                          pump=pump)
                if rc == 0 and out.strip():
                    return out.strip()
            except GitError as exc:
                last = str(exc)
        raise GitError(f"cannot fetch commit {text}: {redact(last, self.cfg.secrets())[-300:]}")

    def unmerged_paths(self, worktree: Path, pump=None) -> list[str]:
        paths: set[str] = set()
        rc, out, _ = self._git_rc(worktree, "diff", "--name-only", "--diff-filter=U",
                                  pump=pump)
        if rc == 0:
            for line in out.splitlines():
                norm = normalize_path(line)
                if norm:
                    paths.add(norm)
        rc, out, _ = self._git_rc(worktree, "ls-files", "-u", "-z", pump=pump)
        if rc == 0:
            for record in out.split("\0"):
                if not record or "\t" not in record:
                    continue
                norm = normalize_path(record.rsplit("\t", 1)[1])
                if norm:
                    paths.add(norm)
        return sorted(paths)

    def merge_no_ff_no_commit(self, worktree: Path, sha: str,
                              pump=None) -> tuple[bool, list[str]]:
        """Run ``git merge --no-ff --no-commit <sha>`` -> (conflict, conflict files)."""
        source = assert_commit_sha(sha, "source_sha")
        rc, out, err = self._git_rc(worktree, "merge", "--no-ff", "--no-commit", source,
                                    pump=pump, timeout=600)
        if rc == 0:
            return False, []
        conflicts = self.unmerged_paths(worktree, pump=pump)
        if conflicts:
            return True, conflicts
        message = redact((err or out or "").strip(), self.cfg.secrets())[-600:]
        raise GitError(f"git merge failed ({rc}): {message}")

    def merge_in_progress(self, worktree: Path, pump=None) -> bool:
        rc, _, _ = self._git_rc(worktree, "rev-parse", "-q", "--verify", "MERGE_HEAD",
                                pump=pump)
        return rc == 0

    def merge_abort(self, worktree: Path, pump=None) -> None:
        rc, out, err = self._git_rc(worktree, "merge", "--abort", pump=pump, timeout=120)
        if rc == 0:
            return
        if self.merge_in_progress(worktree, pump=pump):
            raise GitError(f"git merge --abort failed ({rc}): "
                           f"{redact((err or out or '').strip(), self.cfg.secrets())[-400:]}")

    def has_staged_changes(self, worktree: Path, pump=None) -> bool:
        rc, _, _ = self._git_rc(worktree, "diff", "--cached", "--quiet", pump=pump)
        return rc == 1

    def stage_all(self, worktree: Path, pump=None) -> None:
        self._git(worktree, "add", "-A", pump=pump)

    def commit(self, worktree: Path, message: str, pump=None) -> str:
        unmerged = self.unmerged_paths(worktree, pump=pump)
        if unmerged:
            raise GitError("refusing to commit with unmerged paths: "
                           + ", ".join(unmerged[:20]))
        markers = self.find_conflict_markers(worktree, pump=pump)
        if markers:
            raise GitError("refusing to commit: conflict markers remain in "
                           + ", ".join(markers[:20]))
        self._git(worktree, "add", "-A", pump=pump)
        name = self.cfg.git_user_name
        email = self.cfg.git_user_email
        self._git(worktree, "-c", f"user.name={name}", "-c", f"user.email={email}",
                  "commit", "-m", message, pump=pump, timeout=300)
        return self.head_sha(worktree, pump=pump)

    def changed_paths(self, worktree: Path, pump=None) -> list[str]:
        rc, out, err = self._git_rc(worktree, "status", "--porcelain", "-z", pump=pump)
        if rc != 0:
            raise GitError(f"git status failed ({rc}): "
                           f"{redact((err or out or '').strip(), self.cfg.secrets())[-400:]}")
        records = out.split("\0")
        paths: set[str] = set()
        index = 0
        while index < len(records):
            record = records[index]
            index += 1
            if not record:
                continue
            status = record[:2]
            raw_path = record[3:] if len(record) > 3 else ""
            if status and status[0] in ("R", "C"):
                if index < len(records):
                    index += 1
            norm = normalize_path(raw_path)
            if norm:
                paths.add(norm)
        return sorted(paths)

    def find_conflict_markers(self, worktree: Path, files=None, pump=None) -> list[str]:
        """Return files containing git conflict markers (``<<<<<<<`` / ``=======`` / ``>>>>>>>``).

        Files default to tracked files plus untracked non-ignored files.
        """
        names: list[str] = []
        if files is None:
            rc, out, err = self._git_rc(worktree, "ls-files", "-z", pump=pump)
            if rc != 0:
                raise GitError(f"git ls-files failed ({rc}): "
                               f"{redact((err or '').strip(), self.cfg.secrets())[-400:]}")
            names.extend(part for part in out.split("\0") if part)
            rc, out, _ = self._git_rc(worktree, "ls-files", "-o", "--exclude-standard", "-z",
                                      pump=pump)
            if rc == 0:
                names.extend(part for part in out.split("\0") if part)
        else:
            names.extend(str(item) for item in files if str(item or "").strip())
        hits: set[str] = set()
        for name in names:
            norm = normalize_path(name)
            if not norm or norm in hits:
                continue
            path = Path(name)
            if not path.is_absolute():
                path = worktree / name
            if not path.is_file():
                continue
            try:
                raw = path.read_bytes()
            except OSError:
                continue
            if b"\x00" in raw[:8192]:
                continue
            text = raw.decode("utf-8", errors="ignore")
            for line in text.splitlines():
                if _MARKER_START_RE.match(line):
                    hits.add(norm)
                    break
        return sorted(hits)

    def _probe_conflict_with_worktree(self, repo: Path, source: str, target: str,
                                      pump=None) -> dict:
        worktree = self.add_worktree(repo, f"probe-{uuid.uuid4().hex[:10]}", target,
                                     pump=pump)
        try:
            conflict, files = self.merge_no_ff_no_commit(worktree, source, pump=pump)
            try:
                self.merge_abort(worktree, pump=pump)
            except GitError:
                pass
            return {
                "conflict": bool(conflict),
                "conflictFiles": files if conflict else [],
                "method": "worktree",
                "targetSha": target,
                "sourceSha": source,
            }
        finally:
            self.remove_worktree(repo, worktree)

    # -- 联合迭代发布 GitOps 与链式内存预检 -------------------------------
    def tree_sha(self, repo: Path, rev: str, pump=None) -> str:
        """获取指定提交或引用的 40 位 tree SHA。"""
        text = str(rev or "").strip()
        if not text:
            raise GitError("tree_sha requires a revision")
        out = self._git(repo, "rev-parse", "--verify", f"{text}^{{tree}}", pump=pump).strip()
        return out

    def _merge_base(self, repo: Path, left: str, right: str, pump=None) -> str | None:
        rc, out, _ = self._git_rc(repo, "merge-base", left, right, pump=pump)
        if rc == 0 and out.strip():
            return out.strip().splitlines()[0].strip()
        return None

    def _is_ancestor(self, repo: Path, ancestor: str, descendant: str, pump=None) -> bool:
        rc, _, _ = self._git_rc(repo, "merge-base", "--is-ancestor", ancestor, descendant,
                                  pump=pump)
        return rc == 0

    def _virtual_merge_commit(self, repo: Path, tree_sha: str,
                              parents: list[str], message: str = "precheck-sim",
                              pump=None) -> str:
        """在对象库构造仅用于传递 DAG 祖先关系的孤立模拟提交（绝不写入任何分支/Tag ref）。"""
        args = ["commit-tree", tree_sha]
        seen: set[str] = set()
        for p in parents:
            if p and p not in seen:
                seen.add(p)
                args.extend(["-p", p])
        args.extend(["-m", message])
        bot_env = {
            "GIT_AUTHOR_NAME": self.cfg.git_user_name,
            "GIT_AUTHOR_EMAIL": self.cfg.git_user_email,
            "GIT_AUTHOR_DATE": "2026-01-01T00:00:00Z",
            "GIT_COMMITTER_NAME": self.cfg.git_user_name,
            "GIT_COMMITTER_EMAIL": self.cfg.git_user_email,
            "GIT_COMMITTER_DATE": "2026-01-01T00:00:00Z",
        }
        rc, out, err = self._git_rc(repo, *args, pump=pump, extra_env=bot_env)
        if rc != 0 or not out.strip():
            raise GitError(
                f"git commit-tree failed ({rc}): "
                f"{redact((err or out or '').strip(), self.cfg.secrets())[-400:]}"
            )
        return out.strip()

    def _parse_merge_tree_z(self, out: str) -> tuple[str, list[str], list[str]]:
        """解析 ``git merge-tree --write-tree -z --name-only`` 输出。

        返回 (tree_sha, conflict_files, conflict_messages)。
        """
        parts = out.split("\0")
        tree_oid = parts[0].strip() if parts else ""
        conflict_files: list[str] = []
        idx = 1
        while idx < len(parts):
            entry = parts[idx]
            idx += 1
            if entry == "":
                break
            norm = normalize_path(entry)
            if norm and norm not in conflict_files:
                conflict_files.append(norm)
        messages: list[str] = []
        while idx < len(parts):
            # 格式：<num_paths>\0<path1>...\0<conflict_type>\0<human_message>\0
            cnt_raw = parts[idx]
            if not cnt_raw:
                idx += 1
                continue
            try:
                cnt = int(cnt_raw)
            except ValueError:
                messages.append(cnt_raw.strip())
                idx += 1
                continue
            msg_idx = idx + 1 + cnt + 1
            if msg_idx < len(parts):
                msg_text = parts[msg_idx].strip()
                if msg_text:
                    messages.append(msg_text)
                idx = msg_idx + 1
            else:
                break
        return tree_oid, sorted(conflict_files), messages

    def _changed_files_against_base(self, repo: Path, base_sha: str, commit_sha: str,
                                    pump=None) -> tuple[list[str], set[str]]:
        """返回相对 merge-base(base_sha, commit_sha) 的变更文件路径列表，以及 Git 判定的二进制文件路径集合。"""
        mb = self._merge_base(repo, base_sha, commit_sha, pump=pump) or base_sha
        rc, out, _ = self._git_rc(repo, "diff", "--numstat", "-z", mb, commit_sha, pump=pump)
        files: list[str] = []
        binary_files: set[str] = set()
        if rc == 0 and out:
            records = out.split("\0")
            i = 0
            while i < len(records):
                rec = records[i]
                i += 1
                if not rec:
                    continue
                parts = rec.split("\t", 2)
                if len(parts) < 3:
                    continue
                added, deleted, raw_path = parts
                # rename 在 -z 模式下 raw_path 为空，后面跟 old\0new\0
                if raw_path == "" and i + 1 < len(records):
                    _old_p = records[i]
                    new_p = records[i + 1]
                    i += 2
                    path_str = new_p
                else:
                    path_str = raw_path
                norm = normalize_path(path_str)
                if not norm:
                    continue
                if norm not in files:
                    files.append(norm)
                if added == "-" and deleted == "-":
                    binary_files.add(norm)
            return sorted(files), binary_files

        rc2, out2, _ = self._git_rc(repo, "diff", "--name-only", "-z", mb, commit_sha, pump=pump)
        if rc2 == 0 and out2:
            for item in out2.split("\0"):
                norm = normalize_path(item)
                if norm and norm not in files:
                    files.append(norm)
        return sorted(files), binary_files

    def _is_blob_binary(self, repo: Path, rev: str, path: str, pump=None) -> bool:
        if _is_binary_or_lock_path(path):
            return True
        rc, out, _ = self._git_rc(repo, "diff", "--numstat", "-z", f"{rev}~1", rev, "--", path,
                                  pump=pump)
        if rc == 0 and out:
            first = out.split("\0", 1)[0]
            if first.startswith("-\t-\t"):
                return True
        return False

    def build_preceding_tree_commit(self, repo: Path, base_sha: str,
                                    preceding_shas: list[str], pump=None) -> str:
        """在内存中按序使用 ``git merge-tree --write-tree`` 构造基线 + 前序成员的累加提交。

        绝不创建或更新任何本地/远端分支 ref。
        """
        current_commit = self.fetch_sha(repo, base_sha, pump=pump)
        for raw_sha in preceding_shas:
            eff_sha = self.fetch_sha(repo, raw_sha, pump=pump)
            if eff_sha == current_commit or self._is_ancestor(repo, eff_sha, current_commit, pump=pump):
                continue
            if self._is_ancestor(repo, current_commit, eff_sha, pump=pump):
                current_commit = eff_sha
                continue
            rc, out, err = self._git_rc(
                repo, "merge-tree", "--write-tree", "-z", "--name-only",
                current_commit, eff_sha, pump=pump, timeout=300,
            )
            if rc == 1:
                _, c_files, _ = self._parse_merge_tree_z(out)
                raise GitError(
                    "preceding members conflict during chain aggregation: "
                    + ", ".join(c_files[:20])
                )
            if rc != 0:
                msg = redact((err or out or "").strip(), self.cfg.secrets())[-400:]
                raise GitError(f"git merge-tree failed ({rc}): {msg}")
            next_tree, _, _ = self._parse_merge_tree_z(out)
            if not _FULL_SHA_RE.match(next_tree):
                raise GitError(f"unexpected merge-tree output: {next_tree!r}")
            current_commit = self._virtual_merge_commit(
                repo, next_tree, [current_commit, eff_sha],
                message=f"preceding-sim:{eff_sha[:7]}", pump=pump,
            )
        return current_commit

    def probe_chain_merge_tree(
        self,
        repo: Path,
        base_sha: str,
        members: list[dict],
        *,
        high_risk_patterns: list[str] | None = None,
        medium_risk_patterns: list[str] | None = None,
        pump=None,
    ) -> dict:
        """只读链式内存 ``git merge-tree --write-tree`` 预检 + Flyway/二进制/锁文件/L2/敏感路径扫描。

        严格不创建、修改或推送任何分支/标签，完全满足 RELEASE_PRECHECK 只读铁律。
        """
        base = self.fetch_sha(repo, base_sha, pump=pump)
        base_tree = self.tree_sha(repo, base, pump=pump)
        ordered = sorted(
            enumerate([m for m in members if isinstance(m, dict)]),
            key=lambda pair: (int(pair[1].get("mergeOrder") or 10 ** 9), pair[0]),
        )

        current_commit = base
        current_tree = base_tree
        l1_conflicts: list[dict] = []
        merged_history: list[dict] = []  # {"workItemId", "itemKey", "files"}
        member_files_map: dict[str, set[str]] = {}  # itemKey/workItemId -> files
        work_item_order: list[tuple[int | str, str]] = []
        all_binary_detected: set[str] = set()
        migration_hits: dict[str, dict] = {}  # version -> {"files": set, "workItemIds": list}
        file_touch_map: dict[str, list[int | str]] = {}  # file -> [workItemIds]
        hit_high_risk: set[str] = set()
        hit_medium_risk: set[str] = set()
        all_test_targets: list[str] = []
        impacted_work_items: set[str] = set()

        for _, member in ordered:
            if pump:
                pump()
            work_item_id = member.get("workItemId")
            item_key = str(member.get("itemKey") or work_item_id or "")
            merge_order = int(member.get("mergeOrder") or 1)
            source_raw = str(member.get("sourceSha") or "").strip()
            eff_raw = str(member.get("effectiveSha") or source_raw).strip()
            source_sha = self.fetch_sha(repo, source_raw, pump=pump) if source_raw else ""
            eff_sha = self.fetch_sha(repo, eff_raw, pump=pump)

            # 收集该成员的变更文件（真实 git diff 为准，辅以 payload 传入的 changedFiles）
            git_files, bin_files = self._changed_files_against_base(repo, base, eff_sha, pump=pump)
            declared_files = [
                normalize_path(f) for f in (member.get("changedFiles") or [])
                if normalize_path(f)
            ]
            member_files = sorted(set(git_files) | set(declared_files))
            all_binary_detected.update(bin_files)
            for path in member_files:
                if _is_binary_or_lock_path(path):
                    all_binary_detected.add(path)
                if match_path_patterns(path, high_risk_patterns):
                    hit_high_risk.add(path)
                if match_path_patterns(path, medium_risk_patterns):
                    hit_medium_risk.add(path)
                mig_ver = extract_flyway_migration_version(path)
                if mig_ver:
                    entry = migration_hits.setdefault(
                        mig_ver, {"files": set(), "workItemIds": []}
                    )
                    entry["files"].add(path)
                    if work_item_id not in entry["workItemIds"]:
                        entry["workItemIds"].append(work_item_id)
                touched = file_touch_map.setdefault(path, [])
                if work_item_id not in touched:
                    touched.append(work_item_id)

            member_files_map[item_key] = set(member_files)
            work_item_order.append((work_item_id, item_key))

            # 链式内存 git merge-tree --write-tree
            mb = self._merge_base(repo, current_commit, eff_sha, pump=pump)
            if mb is None:
                l1_conflicts.append({
                    "workItemId": work_item_id,
                    "itemKey": item_key,
                    "mergeOrder": merge_order,
                    "sourceSha": source_sha or eff_sha,
                    "effectiveSha": eff_sha,
                    "conflictWithWorkItemIds": [h["workItemId"] for h in merged_history],
                    "conflictFiles": [],
                    "reason": "不存在共同祖先（unrelated histories），无法在内存中自动合并",
                })
                continue

            if eff_sha == current_commit or self._is_ancestor(repo, eff_sha, current_commit, pump=pump):
                # 已完全包含于前序树，零冲突且树不变
                merged_history.append({
                    "workItemId": work_item_id,
                    "itemKey": item_key,
                    "files": set(member_files),
                })
                continue

            if self._is_ancestor(repo, current_commit, eff_sha, pump=pump):
                # 快进等价：eff_sha 已严格包含 current_commit（常见于冲突解决提交）
                current_tree = self.tree_sha(repo, eff_sha, pump=pump)
                current_commit = eff_sha
                merged_history.append({
                    "workItemId": work_item_id,
                    "itemKey": item_key,
                    "files": set(member_files),
                })
                continue

            rc, out, err = self._git_rc(
                repo, "merge-tree", "--write-tree", "-z", "--name-only",
                current_commit, eff_sha, pump=pump, timeout=300,
            )
            if rc == 0:
                next_tree, _, _ = self._parse_merge_tree_z(out)
                if not _FULL_SHA_RE.match(next_tree):
                    raise GitError(f"git merge-tree 未返回有效 tree SHA: {next_tree!r}")
                current_tree = next_tree
                current_commit = self._virtual_merge_commit(
                    repo, next_tree, [current_commit, eff_sha],
                    message=f"precheck:{item_key}", pump=pump,
                )
                merged_history.append({
                    "workItemId": work_item_id,
                    "itemKey": item_key,
                    "files": set(member_files),
                })
            elif rc == 1:
                _, conflict_files, conflict_msgs = self._parse_merge_tree_z(out)
                if not conflict_files:
                    probe = self._probe_conflict_with_worktree(
                        repo, eff_sha, current_commit, pump=pump
                    )
                    conflict_files = list(probe.get("conflictFiles") or [])
                conflict_set = set(conflict_files)
                conflict_with = [
                    h["workItemId"] for h in merged_history
                    if h["files"] & conflict_set
                ]
                for c_path in conflict_files:
                    if self._is_blob_binary(repo, eff_sha, c_path, pump=pump) or (
                        self._is_blob_binary(repo, current_commit, c_path, pump=pump)
                    ):
                        all_binary_detected.add(c_path)
                    if match_path_patterns(c_path, high_risk_patterns):
                        hit_high_risk.add(c_path)
                    if match_path_patterns(c_path, medium_risk_patterns):
                        hit_medium_risk.add(c_path)
                reason_text = "; ".join(conflict_msgs[:3]) if conflict_msgs else (
                    "与前序累加树或 base_sha 发生文本/结构合并冲突"
                )
                l1_conflicts.append({
                    "workItemId": work_item_id,
                    "itemKey": item_key,
                    "mergeOrder": merge_order,
                    "sourceSha": source_sha or eff_sha,
                    "effectiveSha": eff_sha,
                    "conflictWithWorkItemIds": conflict_with,
                    "conflictFiles": conflict_files,
                    "reason": reason_text,
                })
                impacted_work_items.add(item_key)
                # 跳过冲突成员继续对剩余成员试探性预检，确保一次返回全部独立冲突
            else:
                msg = redact((err or out or "").strip(), self.cfg.secrets())[-600:]
                if "unrelated histories" in msg.lower():
                    l1_conflicts.append({
                        "workItemId": work_item_id,
                        "itemKey": item_key,
                        "mergeOrder": merge_order,
                        "sourceSha": source_sha or eff_sha,
                        "effectiveSha": eff_sha,
                        "conflictWithWorkItemIds": [h["workItemId"] for h in merged_history],
                        "conflictFiles": [],
                        "reason": "refusing to merge unrelated histories",
                    })
                    continue
                raise GitError(f"git merge-tree failed ({rc}): {msg}")

        # 汇总 Flyway 迁移版本碰撞（仅当同一版本号涉及 >=2 个工作项）
        migration_collisions: list[dict] = []
        for mig_ver in sorted(migration_hits):
            info = migration_hits[mig_ver]
            if len(info["workItemIds"]) >= 2:
                migration_collisions.append({
                    "migrationVersion": mig_ver,
                    "files": sorted(info["files"]),
                    "workItemIds": list(info["workItemIds"]),
                })

        # 汇总不可自动合并的二进制/锁文件冲突（存在于 L1 冲突中或被 >=2 个任务同时触碰）
        conflict_file_union = {
            f for c in l1_conflicts for f in (c.get("conflictFiles") or [])
        }
        unmergeable_binary_or_lock: list[str] = sorted(
            path for path in all_binary_detected
            if path in conflict_file_union or len(file_touch_map.get(path, [])) >= 2
        )

        # 汇总 L2 同文件/同模块重叠（非 L1 文本冲突但多个成员触碰同一文件或同子模块）
        l2_overlaps: list[dict] = []
        multi_touch_files: set[str] = set()
        for path in sorted(file_touch_map):
            wids = file_touch_map[path]
            if len(wids) >= 2:
                multi_touch_files.add(path)
                if path not in conflict_file_union:
                    l2_overlaps.append({
                        "pathOrModule": path,
                        "workItemIds": list(wids),
                        "reason": "多个成员同时修改同一文件，存在语义重叠风险",
                    })

        # 同一非根目录模块有 >=2 个成员修改（仅在无同文件明细重叠时补充模块级提示）
        module_touch_map: dict[str, list[int | str]] = {}
        for _, member in ordered:
            wid = member.get("workItemId")
            ikey = str(member.get("itemKey") or wid or "")
            seen_dirs: set[str] = set()
            for f in member_files_map.get(ikey, set()):
                if "/" not in f:
                    continue
                parts = f.split("/")[:-1]
                mod = "/".join(parts[:3]) if len(parts) >= 3 else "/".join(parts)
                if mod and mod not in seen_dirs:
                    seen_dirs.add(mod)
                    wids = module_touch_map.setdefault(mod, [])
                    if wid not in wids:
                        wids.append(wid)
        existing_overlap_keys = {item["pathOrModule"] for item in l2_overlaps}
        for mod in sorted(module_touch_map):
            wids = module_touch_map[mod]
            if len(wids) >= 2 and mod not in existing_overlap_keys:
                if not any(p.startswith(mod + "/") for p in multi_touch_files):
                    l2_overlaps.append({
                        "pathOrModule": mod,
                        "workItemIds": list(wids),
                        "reason": "多个成员并发修改同一模块目录，建议回归模块测试",
                    })

        # 受影响测试命令汇总
        overlap_wids = {
            wid for ov in l2_overlaps for wid in ov.get("workItemIds", [])
        } | {
            c.get("workItemId") for c in l1_conflicts
        }
        for _, member in ordered:
            cmds = member.get("acceptanceTestCommands") or []
            wid = member.get("workItemId")
            ikey = str(member.get("itemKey") or wid or "")
            if not overlap_wids or wid in overlap_wids or ikey in impacted_work_items:
                for cmd in cmds:
                    c_str = str(cmd or "").strip()
                    if c_str and c_str not in all_test_targets:
                        all_test_targets.append(c_str)

        # 确定性风险等级建议
        max_touch = max((len(v) for v in file_touch_map.values()), default=0)
        if (
            hit_high_risk
            or migration_collisions
            or unmergeable_binary_or_lock
            or max_touch >= 3
        ):
            suggested_risk = "HIGH"
        elif l1_conflicts or l2_overlaps or hit_medium_risk:
            suggested_risk = "MEDIUM"
        else:
            suggested_risk = "LOW"

        passed = (
            not l1_conflicts
            and not migration_collisions
            and not unmergeable_binary_or_lock
        )
        return {
            "passed": passed,
            "baseSha": base,
            "simulatedTreeSha": current_tree if passed else None,
            "l1Conflicts": l1_conflicts,
            "migrationCollisions": migration_collisions,
            "unmergeableBinaryOrLockFiles": unmergeable_binary_or_lock,
            "l2Overlaps": l2_overlaps,
            "hitHighRiskPaths": sorted(hit_high_risk),
            "hitMediumRiskPaths": sorted(hit_medium_risk),
            "suggestedRiskLevel": suggested_risk,
            "impactedTestTargets": all_test_targets,
        }

    def checkout_release_branch(
        self,
        worktree: Path,
        job_type: str,
        branch: str,
        start_sha: str,
        *,
        pump=None,
        **guard_params,
    ) -> str:
        """在 worktree 中按作业类型白名单安全创建/切出分支（绝不修改远端或其他分支）。"""
        safe_branch = assert_writable_branch(job_type, branch, **guard_params)
        target = self.fetch_sha(worktree, start_sha, pump=pump)
        self._git(worktree, "checkout", "-B", safe_branch, target, pump=pump, timeout=300)
        return self.head_sha(worktree, pump=pump)

    def push_protected_branch(
        self,
        worktree: Path,
        job_type: str,
        branch: str,
        *,
        pump=None,
        **guard_params,
    ) -> str:
        """白名单校验 + 无冲突标记校验 + 严格禁止 --force 推送。"""
        safe_branch = assert_writable_branch(job_type, branch, **guard_params)
        rc, out, _ = self._git_rc(worktree, "symbolic-ref", "--short", "-q", "HEAD", pump=pump)
        current = out.strip() if rc == 0 else ""
        if current and current != safe_branch:
            raise BranchProtectionError(
                f"BRANCH_PROTECTED: worktree 当前位于 {current}，拒绝推送至 {safe_branch}"
            )
        unmerged = self.unmerged_paths(worktree, pump=pump)
        if unmerged:
            raise GitError("refusing to push with unmerged paths: " + ", ".join(unmerged[:20]))
        markers = self.find_conflict_markers(worktree, pump=pump)
        if markers:
            raise GitError("refusing to push: conflict markers remain in " + ", ".join(markers[:20]))
        origin = self._origin(worktree)
        self._git(worktree, "push", "origin", f"HEAD:refs/heads/{safe_branch}",
                  url=origin, pump=pump, timeout=600)
        return self.head_sha(worktree, pump=pump)

    def create_and_push_tag(
        self,
        repo: Path,
        tag_name: str,
        target_sha: str,
        message: str = "",
        *,
        pump=None,
    ) -> str:
        """创建不可变标签并推送到远端（绝不使用 --force）。"""
        tag = str(tag_name or "").strip()
        if not tag or ".." in tag or any(ch.isspace() for ch in tag):
            raise BranchProtectionError(f"BRANCH_PROTECTED: 非法标签名 {tag or '<empty>'}")
        sha = self.fetch_sha(repo, target_sha, pump=pump)
        origin = self._origin(repo)
        # 若远端已存在相同 tag 且指向一致 commit，实现幂等
        rc_ls, ls_out, _ = self._git_rc(
            repo, "ls-remote", "--tags", "origin", f"refs/tags/{tag}",
            url=origin, pump=pump, timeout=120,
        )
        if rc_ls == 0 and ls_out.strip():
            # 存在 annotated tag 的 peeled 值 refs/tags/<tag>^{} 时优先取之
            resolved = ""
            for line in ls_out.splitlines():
                parts = line.split()
                if len(parts) >= 2:
                    if parts[1] == f"refs/tags/{tag}^{{}}":
                        resolved = parts[0].strip()
                        break
                    if parts[1] == f"refs/tags/{tag}":
                        resolved = parts[0].strip()
            if resolved == sha:
                return tag
        bot_env = {
            "GIT_AUTHOR_NAME": self.cfg.git_user_name,
            "GIT_AUTHOR_EMAIL": self.cfg.git_user_email,
            "GIT_COMMITTER_NAME": self.cfg.git_user_name,
            "GIT_COMMITTER_EMAIL": self.cfg.git_user_email,
        }
        msg = (message or f"Release tag {tag}").strip()
        rc_t, _, err_t = self._git_rc(
            repo, "tag", "-a", tag, sha, "-m", msg,
            pump=pump, extra_env=bot_env,
        )
        if rc_t != 0:
            # 本地同名 tag 已指向同一提交时直接推送
            rc_v, rev_out, _ = self._git_rc(repo, "rev-parse", "--verify", f"refs/tags/{tag}^{{commit}}", pump=pump)
            if rc_v != 0 or rev_out.strip() != sha:
                raise GitError(
                    f"git tag {tag} failed ({rc_t}): "
                    f"{redact(err_t.strip(), self.cfg.secrets())[-400:]}"
                )
        self._git(repo, "push", "origin", f"refs/tags/{tag}:refs/tags/{tag}",
                  url=origin, pump=pump, timeout=300)
        return tag

    def delete_remote_branch(self, repo: Path, branch: str, *, pump=None) -> bool:
        """安全删除临时发布分支（仅限 integration/ji-*、resolve/ji-*、rollback/ji-*）。"""
        safe_branch = assert_deletable_temp_branch(branch)
        head = self.remote_head(repo, safe_branch, pump=pump)
        if not head:
            return False
        origin = self._origin(repo)
        self._git(repo, "push", "origin", "--delete", f"refs/heads/{safe_branch}",
                  url=origin, pump=pump, timeout=300)
        return True

    def merge_to_base_atomic(
        self,
        repo: Path,
        base_ref: str,
        expected_base_sha: str,
        integration_head_sha: str,
        expected_verified_tree_sha: str,
        *,
        merge_strategy: str = "NO_FF",
        commit_message: str | None = None,
        pump=None,
    ) -> tuple[str, str]:
        """校验基线与树哈希强一致后，将集成分支以单一原子提交合入目标基线。

        返回 (release_commit_sha, verified_tree_sha)。
        """
        base_branch = assert_writable_branch(
            "RELEASE_PUBLISH", base_ref, expected_base_ref=base_ref
        )
        exp_base = assert_commit_sha(expected_base_sha, "expectedBaseSha")
        int_head = assert_commit_sha(integration_head_sha, "expectedIntegrationHeadSha")
        exp_tree = assert_commit_sha(expected_verified_tree_sha, "expectedVerifiedTreeSha")
        strategy = str(merge_strategy or "NO_FF").strip().upper()
        if strategy not in ("NO_FF", "SQUASH"):
            raise GitError(f"unsupported mergeStrategy: {strategy}")

        remote_base = self.remote_head(repo, base_branch, pump=pump)
        if not remote_base:
            raise BaseShaDriftError(f"BASE_SHA_DRIFT: 远端基线分支 {base_branch} 不存在")
        if remote_base.lower() != exp_base.lower():
            raise BaseShaDriftError(
                f"BASE_SHA_DRIFT: 远端 {base_branch} 当前为 {remote_base}，"
                f"与预期 expectedBaseSha={exp_base} 不一致"
            )

        base_full = self.fetch_sha(repo, exp_base, pump=pump)
        int_full = self.fetch_sha(repo, int_head, pump=pump)
        actual_int_tree = self.tree_sha(repo, int_full, pump=pump)
        if actual_int_tree.lower() != exp_tree.lower():
            raise TreeShaMismatchError(
                f"TREE_SHA_MISMATCH: integration_head^{{tree}}={actual_int_tree} "
                f"!= expectedVerifiedTreeSha={exp_tree}"
            )

        worktree = self.add_worktree(repo, f"publish-{uuid.uuid4().hex[:8]}", base_full, pump=pump)
        try:
            msg = (commit_message or f"release: merge {int_full[:7]} into {base_branch}").strip()
            name = self.cfg.git_user_name
            email = self.cfg.git_user_email
            if strategy == "NO_FF":
                rc, out, err = self._git_rc(
                    worktree, "-c", f"user.name={name}", "-c", f"user.email={email}",
                    "merge", "--no-ff", "-m", msg, int_full,
                    pump=pump, timeout=600,
                )
                if rc != 0:
                    self.merge_abort(worktree, pump=pump)
                    raise GitError(
                        f"atomic merge --no-ff failed ({rc}): "
                        f"{redact((err or out or '').strip(), self.cfg.secrets())[-400:]}"
                    )
            else:
                rc, out, err = self._git_rc(
                    worktree, "merge", "--squash", int_full, pump=pump, timeout=600
                )
                if rc != 0:
                    self.merge_abort(worktree, pump=pump)
                    raise GitError(
                        f"atomic merge --squash failed ({rc}): "
                        f"{redact((err or out or '').strip(), self.cfg.secrets())[-400:]}"
                    )
                if self.has_staged_changes(worktree, pump=pump):
                    self._git(
                        worktree, "-c", f"user.name={name}", "-c", f"user.email={email}",
                        "commit", "-m", msg, pump=pump, timeout=300,
                    )
            release_commit_sha = self.head_sha(worktree, pump=pump)
            release_tree_sha = self.tree_sha(worktree, release_commit_sha, pump=pump)
            if release_tree_sha.lower() != exp_tree.lower():
                raise TreeShaMismatchError(
                    f"TREE_SHA_MISMATCH: release_commit^{{tree}}={release_tree_sha} "
                    f"!= expectedVerifiedTreeSha={exp_tree}"
                )
            origin = self._origin(repo)
            self._git(
                worktree, "push", "origin",
                f"{release_commit_sha}:refs/heads/{base_branch}",
                url=origin, pump=pump, timeout=600,
            )
            return release_commit_sha, release_tree_sha
        finally:
            self.remove_worktree(repo, worktree)

    def revert_commit_on_branch(
        self,
        repo: Path,
        base_ref: str,
        release_commit_sha: str,
        rollback_branch: str,
        *,
        joint_iteration_id=None,
        reason: str | None = None,
        pump=None,
    ) -> str:
        """基于最新基线创建 rollback 分支，执行 ``git revert (-m 1)`` 并推送。"""
        safe_branch = assert_writable_branch(
            "RELEASE_ROLLBACK", rollback_branch, joint_iteration_id=joint_iteration_id
        )
        base_branch = _validate_ref_common(_strip_refs_heads(base_ref))
        base_head_raw = self.remote_head(repo, base_branch, pump=pump)
        if not base_head_raw:
            raise GitError(f"base branch not found: {base_branch}")
        base_head = self.fetch_sha(repo, base_head_raw, pump=pump)
        rel_sha = self.fetch_sha(repo, release_commit_sha, pump=pump)

        parents_line = self._git(
            repo, "rev-list", "--parents", "-n", "1", rel_sha, pump=pump
        ).strip()
        parent_count = max(0, len(parents_line.split()) - 1)

        worktree = self.add_worktree(repo, f"rollback-{uuid.uuid4().hex[:8]}", base_head, pump=pump)
        try:
            self.checkout_release_branch(
                worktree, "RELEASE_ROLLBACK", safe_branch, base_head,
                pump=pump, joint_iteration_id=joint_iteration_id,
            )
            name = self.cfg.git_user_name
            email = self.cfg.git_user_email
            revert_args = [
                "-c", f"user.name={name}", "-c", f"user.email={email}",
                "revert", "--no-edit",
            ]
            if parent_count >= 2:
                revert_args.extend(["-m", "1"])
            revert_args.append(rel_sha)
            rc, out, err = self._git_rc(worktree, *revert_args, pump=pump, timeout=300)
            if rc != 0:
                self._git_rc(worktree, "revert", "--abort", pump=pump)
                raise GitError(
                    f"git revert failed ({rc}): "
                    f"{redact((err or out or '').strip(), self.cfg.secrets())[-400:]}"
                )
            if reason:
                orig_msg = self._git(worktree, "log", "-1", "--pretty=%B", pump=pump).strip()
                new_msg = f"{orig_msg}\n\nRollback reason: {reason.strip()}"
                self._git(
                    worktree, "-c", f"user.name={name}", "-c", f"user.email={email}",
                    "commit", "--amend", "-m", new_msg, pump=pump, timeout=120,
                )
            return self.push_protected_branch(
                worktree, "RELEASE_ROLLBACK", safe_branch,
                pump=pump, joint_iteration_id=joint_iteration_id,
            )
        finally:
            self.remove_worktree(repo, worktree)
