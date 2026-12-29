# SPDX-License-Identifier: MIT
"""Configuration and project mapping loader for the remote executor."""
from __future__ import annotations

import json
import os
import socket
import sys
import threading
from dataclasses import dataclass, field
from pathlib import Path

from .util import as_bool, as_int

VERSION = "1.1.0"
CONTRACT_VERSION = "2"
REASONING_EFFORT_DEFAULT = "auto"
EXPLICIT_REASONING_EFFORTS = frozenset({"low", "medium", "high", "xhigh"})


def _parse_int_opt(value: object) -> int | None:
    """严格解析整数字段（兼容后端 Jackson Long-as-String 序列化，拒绝 bool）。"""
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        text = value.strip()
        if text and (text.isdigit() or (text[0] in ("+", "-") and text[1:].isdigit())):
            try:
                return int(text)
            except ValueError:
                return None
    return None


def parse_env_file(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        values[key.strip()] = value
    return values


def default_config_path() -> Path:
    override = os.environ.get("STEADTRACK_EXECUTOR_CONFIG")
    if override:
        return Path(override).expanduser()
    return Path.home() / ".steadtrack" / "executor" / "config.env"


@dataclass
class ExecutorConfig:
    base_url: str
    node_name: str
    token: str
    work_root: Path
    projects_file: Path
    gitlab_base_url: str = "https://gitlab.example.com"
    gitlab_dev_token: str = ""
    gitlab_approver_token: str = ""
    claude_exe: str = "claude"
    claude_model: str = ""
    claude_timeout_seconds: int = 5400
    handoff_max_turns: int = 78
    handoff_max_tokens: int = 180000
    handoff_max_bytes: int = 65536
    test_timeout_seconds: int = 1800
    poll_interval_seconds: float = 2.0
    heartbeat_interval_seconds: int = 15
    event_interval_seconds: int = 20
    branch_pipeline_timeout_seconds: int = 900
    preview_timeout_seconds: int = 180
    release_timeout_seconds: int = 900
    api_timeout_seconds: int = 60
    wait_preview: bool = True
    git_ssl_verify: bool = False
    tls_verify: bool = False
    ca_bundle: Path | None = None
    keep_worktrees: bool = False
    git_user_name: str = "steadtrack-dev-bot"
    git_user_email: str = "steadtrack-dev-bot@example.com"
    max_concurrency: int = 1
    schedule_window: str | None = None
    schedule_timezone: str = "Asia/Shanghai"
    night_auto_advance: bool = False
    drain_mode: bool = False
    within_schedule_window: bool = True
    allow_release_runs: bool | None = None
    runtime_config: dict = field(default_factory=dict)
    applied_config_version: int | None = None
    applied_config_etag: str | None = None
    extra: dict[str, str] = field(default_factory=dict)
    _default_claude_timeout_seconds: int = field(default=5400, init=False, repr=False, compare=False)
    _config_lock: threading.RLock = field(
        default_factory=threading.RLock, init=False, repr=False, compare=False
    )

    def __post_init__(self) -> None:
        self._default_claude_timeout_seconds = self.claude_timeout_seconds

    def claim_gate_snapshot(self) -> tuple[bool, bool, str, int]:
        """线程安全返回领单闸门快照：(drain_mode, within_schedule_window, execution_mode, max_concurrency)。"""
        with self._config_lock:
            mode = str(self.runtime_config.get("executionMode", "")).strip().lower()
            return (
                bool(self.drain_mode),
                bool(self.within_schedule_window),
                mode,
                max(1, int(self.max_concurrency or 1)),
            )

    def effective_reasoning_effort(self) -> str:
        """线程安全返回生效推理强度；auto/未配置时表示不传 --effort，使用 CLI 默认强度。"""
        with self._config_lock:
            raw = self.runtime_config.get("reasoningEffort")
        value = str(raw).strip().lower() if raw is not None else ""
        if value in EXPLICIT_REASONING_EFFORTS:
            return value
        return REASONING_EFFORT_DEFAULT

    def heartbeat_sync_state(self) -> tuple[dict, int | None, dict | None]:
        """线程安全返回心跳所需的 (capabilities, applied_config_version, applied_config_summary)。"""
        with self._config_lock:
            ver = self.applied_config_version
            summary = self.applied_config_summary() if ver is not None else None
            return self.capabilities(), ver, summary

    def secrets(self) -> list[str]:
        values = [self.token, self.gitlab_dev_token, self.gitlab_approver_token]
        return [v for v in values if v]

    def apply_remote_config(self, heartbeat_resp: dict | None) -> bool:
        """从服务端心跳响应热加载节点期望配置，返回版本是否变更。"""
        if not isinstance(heartbeat_resp, dict):
            return False
        with self._config_lock:
            hb_interval = _parse_int_opt(heartbeat_resp.get("heartbeatIntervalSeconds"))
            if hb_interval is not None and hb_interval >= 2:
                self.heartbeat_interval_seconds = hb_interval

            desired = heartbeat_resp.get("desiredConfig")
            raw_version = _parse_int_opt(heartbeat_resp.get("configVersion"))
            raw_etag = heartbeat_resp.get("configEtag")
            if not isinstance(desired, dict):
                return False

            prev_version = self.applied_config_version
            max_conc = _parse_int_opt(desired.get("maxConcurrency"))
            if max_conc is not None:
                self.max_concurrency = max(1, min(10, max_conc))
            window = desired.get("scheduleWindow")
            self.schedule_window = str(window).strip() if window else None
            tz = desired.get("scheduleTimezone")
            if isinstance(tz, str) and tz.strip():
                self.schedule_timezone = tz.strip()
            if "nightAutoAdvance" in desired:
                self.night_auto_advance = bool(desired.get("nightAutoAdvance"))
            if "drainMode" in desired:
                self.drain_mode = bool(desired.get("drainMode"))
            if "withinScheduleWindow" in desired:
                self.within_schedule_window = bool(desired.get("withinScheduleWindow"))
            if "allowReleaseRuns" in desired and desired.get("allowReleaseRuns") is not None:
                self.allow_release_runs = bool(desired.get("allowReleaseRuns"))
            rc = desired.get("runtimeConfig")
            if isinstance(rc, dict):
                self.runtime_config = dict(rc)
                timeout_min = _parse_int_opt(rc.get("jobTimeoutMinutes"))
                if timeout_min is not None and 1 <= timeout_min <= 1440:
                    self.claude_timeout_seconds = timeout_min * 60
                else:
                    self.claude_timeout_seconds = self._default_claude_timeout_seconds

            if raw_version is not None and raw_version >= 1:
                self.applied_config_version = raw_version
            if isinstance(raw_etag, str) and raw_etag.strip():
                self.applied_config_etag = raw_etag.strip()
            return self.applied_config_version != prev_version

    def applied_config_summary(self) -> dict:
        """返回供心跳回传给服务端的脱敏生效配置摘要。"""
        with self._config_lock:
            summary: dict = {
                "maxConcurrency": self.max_concurrency,
                "scheduleWindow": self.schedule_window,
                "scheduleTimezone": self.schedule_timezone,
                "nightAutoAdvance": self.night_auto_advance,
                "drainMode": self.drain_mode,
            }
            if self.allow_release_runs is not None:
                summary["allowReleaseRuns"] = self.allow_release_runs
            if self.runtime_config:
                for key in (
                    "executionMode",
                    "cliEngine",
                    "defaultModel",
                    "reasoningEffort",
                    "jobTimeoutMinutes",
                    "allowedStages",
                    "releaseRunsEnabled",
                    "mergeRunsEnabled",
                    "projectTags",
                    "qualityGates",
                    "deliveryStrategy",
                ):
                    if key in self.runtime_config:
                        summary[key] = self.runtime_config[key]
            return summary

    def capabilities(self) -> dict:
        with self._config_lock:
            stages = self.runtime_config.get("allowedStages")
            if not isinstance(stages, list) or not stages:
                stages = ["CODING", "TESTING", "ACCEPTANCE", "RELEASE"]
            else:
                stages = list(stages)
            caps: dict = {
                "client": "steadtrack-ai-executor",
                "version": VERSION,
                "contractVersion": CONTRACT_VERSION,
                "platform": sys.platform,
                "hostname": socket.gethostname(),
                "stages": stages,
                "releaseRuns": True,
                "releaseRunTypes": [
                    "RELEASE_PRECHECK",
                    "RELEASE_RESOLVE",
                    "RELEASE_BUILD_VERIFY",
                    "RELEASE_PUBLISH",
                    "RELEASE_ROLLBACK",
                ],
                "claude": True,
                "model": self.claude_model or "default",
                "supportsCancel": True,
                "supportsHotConfig": True,
                "supportsFailFastMergeConflict": True,
                "conflictErrorCode": "AI_RELEASE_CONFLICT",
                "maxConcurrency": self.max_concurrency,
            }
            raw = self.extra.get("STEADTRACK_EXECUTOR_CAPABILITIES", "").strip()
            if raw:
                try:
                    parsed = json.loads(raw)
                    if isinstance(parsed, dict):
                        caps.update(parsed)
                except Exception:
                    pass
            return caps


def load_config(path: Path | None = None) -> ExecutorConfig:
    cfg_path = (path or default_config_path()).expanduser()
    if not cfg_path.exists():
        raise RuntimeError(f"executor config file not found: {cfg_path}")
    env = parse_env_file(cfg_path)

    def get(key: str, default: str = "") -> str:
        value = env.get(key)
        if value is None or value == "":
            value = os.environ.get(key, default)
        return value.strip()

    def get_explicit(key: str) -> str | None:
        value = env.get(key)
        if value is not None and value.strip() != "":
            return value.strip()
        env_val = os.environ.get(key)
        if env_val is not None and env_val.strip() != "":
            return env_val.strip()
        return None

    base_url = get("STEADTRACK_BASE_URL", "https://steadtrack.example.com").rstrip("/")
    node_name = get("STEADTRACK_EXECUTOR_NODE_NAME")
    token = get("STEADTRACK_EXECUTOR_TOKEN")
    if not node_name:
        raise RuntimeError("STEADTRACK_EXECUTOR_NODE_NAME is required")
    if not token:
        raise RuntimeError("STEADTRACK_EXECUTOR_TOKEN is required")
    if not base_url.startswith(("http://", "https://")):
        raise RuntimeError("STEADTRACK_BASE_URL must be an http(s) URL")

    work_root_raw = get("STEADTRACK_EXECUTOR_WORK_ROOT", str(Path.home() / ".steadtrack" / "executor" / "work"))
    projects_raw = get("STEADTRACK_EXECUTOR_PROJECTS_FILE", str(cfg_path.parent / "projects.json"))
    claude_exe = get("CLAUDE_EXE", "claude")
    ca_bundle_raw = (
        get("CA_BUNDLE")
        or get("STEADTRACK_CA_BUNDLE")
        or get("SSL_CERT_FILE")
        or get("GIT_SSL_CAINFO")
    )
    ca_bundle = Path(ca_bundle_raw).expanduser() if ca_bundle_raw else None
    if ca_bundle is not None and not ca_bundle.is_file():
        raise RuntimeError(f"CA bundle file not found: {ca_bundle}")

    tls_verify_explicit = get_explicit("TLS_VERIFY")
    git_ssl_verify_explicit = get_explicit("GIT_SSL_VERIFY")
    if ca_bundle is not None:
        # 配置了自定义 CA_BUNDLE 时，除非用户显式强制关闭，否则自动启用 TLS 与 Git SSL 校验
        if tls_verify_explicit is None:
            tls_verify = True
        else:
            tls_verify = as_bool(tls_verify_explicit, True)
            if not tls_verify:
                print(
                    f"[警告] 已配置 CA_BUNDLE={ca_bundle}，但因显式设置 TLS_VERIFY=false，"
                    "CA_BUNDLE 在 HTTP/API 证书校验中未生效",
                    file=sys.stderr,
                    flush=True,
                )
        if git_ssl_verify_explicit is None:
            git_ssl_verify = True
        else:
            git_ssl_verify = as_bool(git_ssl_verify_explicit, True)
            if not git_ssl_verify:
                print(
                    f"[警告] 已配置 CA_BUNDLE={ca_bundle}，但因显式设置 GIT_SSL_VERIFY=false，"
                    "CA_BUNDLE 在 Git 证书校验中未生效",
                    file=sys.stderr,
                    flush=True,
                )
    else:
        tls_verify = as_bool(tls_verify_explicit, False)
        git_ssl_verify = as_bool(git_ssl_verify_explicit, False)

    return ExecutorConfig(
        base_url=base_url,
        node_name=node_name,
        token=token,
        work_root=Path(work_root_raw).expanduser(),
        projects_file=Path(projects_raw).expanduser(),
        gitlab_base_url=get("GITLAB_BASE_URL", "https://gitlab.example.com").rstrip("/"),
        gitlab_dev_token=get("GITLAB_DEV_TOKEN"),
        gitlab_approver_token=get("GITLAB_APPROVER_TOKEN"),
        claude_exe=claude_exe,
        claude_model=get("CLAUDE_MODEL"),
        claude_timeout_seconds=max(60, as_int(get("CLAUDE_TIMEOUT_SECONDS", "5400"), 5400)),
        handoff_max_turns=as_int(get("HANDOFF_MAX_TURNS", "78"), 78),
        handoff_max_tokens=as_int(get("HANDOFF_MAX_TOKENS", "180000"), 180000),
        handoff_max_bytes=as_int(get("HANDOFF_MAX_BYTES", "65536"), 65536),
        test_timeout_seconds=max(30, as_int(get("TEST_TIMEOUT_SECONDS", "1800"), 1800)),
        poll_interval_seconds=max(0.5, float(get("POLL_INTERVAL_SECONDS", "2") or "2")),
        heartbeat_interval_seconds=max(2, as_int(get("HEARTBEAT_INTERVAL_SECONDS", "15"), 15)),
        event_interval_seconds=max(5, as_int(get("EVENT_INTERVAL_SECONDS", "20"), 20)),
        branch_pipeline_timeout_seconds=max(30, as_int(get("BRANCH_PIPELINE_TIMEOUT_SECONDS", "900"), 900)),
        preview_timeout_seconds=max(10, as_int(get("PREVIEW_TIMEOUT_SECONDS", "180"), 180)),
        release_timeout_seconds=max(30, as_int(get("RELEASE_TIMEOUT_SECONDS", "900"), 900)),
        api_timeout_seconds=max(5, as_int(get("API_TIMEOUT_SECONDS", "60"), 60)),
        wait_preview=as_bool(get("WAIT_PREVIEW", "true"), True),
        git_ssl_verify=git_ssl_verify,
        tls_verify=tls_verify,
        ca_bundle=ca_bundle,
        keep_worktrees=as_bool(get("KEEP_WORKTREES", "false"), False),
        git_user_name=get("GIT_USER_NAME", "steadtrack-dev-bot") or "steadtrack-dev-bot",
        git_user_email=get("GIT_USER_EMAIL", "steadtrack-dev-bot@example.com")
        or "steadtrack-dev-bot@example.com",
        max_concurrency=max(1, min(10, as_int(get("STEADTRACK_EXECUTOR_MAX_CONCURRENCY", "1"), 1))),
        extra=env,
    )


def load_projects(cfg: ExecutorConfig) -> dict[str, dict]:
    if not cfg.projects_file.exists():
        return {}
    try:
        data = json.loads(cfg.projects_file.read_text(encoding="utf-8"))
    except Exception as exc:
        raise RuntimeError(f"invalid projects file {cfg.projects_file}: {exc}") from exc
    if not isinstance(data, dict):
        raise RuntimeError(f"projects file must contain an object: {cfg.projects_file}")
    result: dict[str, dict] = {}
    for key, value in data.items():
        if isinstance(value, dict):
            result[str(key).upper()] = value
    return result
