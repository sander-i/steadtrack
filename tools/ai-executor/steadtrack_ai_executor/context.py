# SPDX-License-Identifier: MIT
"""Job execution context: heartbeats, lease renewal, events and cancellation."""
from __future__ import annotations

import json
import sys
import threading
import time
from typing import Any

from .http_api import ApiError
from .util import as_bool, as_int, redact

DEFAULT_HEARTBEAT_FAILURE_THRESHOLD = 3


def _is_lease_lost_error(exc: Exception) -> bool:
    """判断异常是否明确代表后端租约已丢失或任务已非 RUNNING（HTTP 409）。"""
    return isinstance(exc, ApiError) and exc.status == 409


def _default_lease_seconds(cfg, job: dict | None = None) -> int:
    raw = 0
    if isinstance(job, dict):
        raw = as_int(job.get("leaseSeconds"), 0)
    if raw <= 0:
        raw = as_int(getattr(cfg, "lease_seconds", 0), 0)
    if raw > 0:
        return max(10, raw)
    hb = max(2, as_int(getattr(cfg, "heartbeat_interval_seconds", 15), 15))
    return max(60, hb * 4)


class HeartbeatCoordinator:
    """多线程共享心跳节流协调器，避免并发任务与主循环触发心跳风暴。"""

    def __init__(self, cfg, api):
        self.cfg = cfg
        self.api = api
        self._lock = threading.Lock()
        self._last_attempt_at = 0.0
        self._last_success_at = time.monotonic()
        self._last_response: dict | None = None
        self._consecutive_failures = 0
        self._lease_seconds = _default_lease_seconds(cfg)

    @property
    def lease_seconds(self) -> int:
        with self._lock:
            return self._lease_seconds

    @property
    def last_success_at(self) -> float:
        with self._lock:
            return self._last_success_at

    @property
    def consecutive_failures(self) -> int:
        with self._lock:
            return self._consecutive_failures

    def beat(self, force: bool = False) -> tuple[dict | None, bool, bool]:
        """按节流窗口串行执行心跳。

        返回 (心跳响应字典, 本次是否实际发起网络请求, 远端配置版本是否变更)。
        """
        with self._lock:
            now = time.monotonic()
            interval = max(0.01, float(getattr(self.cfg, "heartbeat_interval_seconds", 15) or 15))
            if not force and self._last_attempt_at > 0.0 and (now - self._last_attempt_at) < interval:
                return self._last_response, False, False

            self._last_attempt_at = now
            if hasattr(self.cfg, "heartbeat_sync_state"):
                caps, applied_ver, applied_summary = self.cfg.heartbeat_sync_state()
            else:
                caps = self.cfg.capabilities()
                applied_ver = getattr(self.cfg, "applied_config_version", None)
                applied_summary = (
                    self.cfg.applied_config_summary()
                    if applied_ver is not None and hasattr(self.cfg, "applied_config_summary")
                    else None
                )
            try:
                if applied_ver is not None and applied_summary is not None:
                    resp = self.api.heartbeat(
                        caps,
                        applied_config_version=applied_ver,
                        applied_config=applied_summary,
                    )
                else:
                    resp = self.api.heartbeat(caps)
            except Exception:
                self._consecutive_failures += 1
                raise

            self._last_success_at = time.monotonic()
            self._consecutive_failures = 0
            resp_dict = resp if isinstance(resp, dict) else {}
            self._last_response = resp_dict
            lease = as_int(resp_dict.get("leaseSeconds"), 0)
            if lease > 0:
                self._lease_seconds = max(10, lease)
            changed = False
            if resp_dict and hasattr(self.cfg, "apply_remote_config"):
                changed = bool(self.cfg.apply_remote_config(resp_dict))
            return resp_dict, True, changed


class JobCancelled(Exception):
    pass


class StageFailure(Exception):
    def __init__(self, code: str, message: str, retryable: bool = True,
                 log_tail: str | None = None, data: dict | None = None):
        super().__init__(message)
        self.code = code
        self.message = message
        self.retryable = retryable
        self.log_tail = log_tail or ""
        self.data = dict(data or {})
        for key, value in self.data.items():
            setattr(self, key, value)
            snake = "".join(
                ("_" + ch.lower()) if ch.isupper() else ch for ch in str(key)
            ).lstrip("_")
            if snake and snake != key:
                setattr(self, snake, value)


def _redact_data(value, secrets: list[str]):
    if isinstance(value, str):
        return redact(value, secrets)
    if isinstance(value, list):
        return [_redact_data(item, secrets) for item in value]
    if isinstance(value, dict):
        return {key: _redact_data(item, secrets) for key, item in value.items()}
    return value


def log(message: str, secrets: list[str] | None = None) -> None:
    stamp = time.strftime("%Y-%m-%d %H:%M:%S")
    line = redact(message, secrets or [])
    print(f"[{stamp}] {line}", flush=True)
    try:
        sys.stdout.flush()
    except Exception:
        pass


class JobContext:
    def __init__(self, cfg, api, job: dict, heartbeat_coordinator: HeartbeatCoordinator | None = None):
        self.cfg = cfg
        self.api = api
        self.job = job
        self.heartbeat_coordinator = heartbeat_coordinator
        self.id = as_int(job.get("id"), 0)
        raw_payload = job.get("payload")
        if isinstance(raw_payload, str):
            try:
                raw_payload = json.loads(raw_payload)
            except Exception:
                raw_payload = {}
        self.payload: dict = raw_payload if isinstance(raw_payload, dict) else {}
        raw_snapshot = self.payload.get("progressSnapshot")
        if isinstance(raw_snapshot, str):
            try:
                raw_snapshot = json.loads(raw_snapshot)
            except Exception:
                raw_snapshot = {}
        self.progress_snapshot: dict = raw_snapshot if isinstance(raw_snapshot, dict) else {}
        self.transferred_from_job_id = self.payload.get("transferredFromJobId") or self.progress_snapshot.get("fromJobId")
        self.transfer_reason = str(
            self.payload.get("transferReason") or self.progress_snapshot.get("transferReason") or ""
        ).strip()
        self.stage = str(job.get("stage") or self.payload.get("stage") or "").upper()
        self.project_key = str(job.get("projectKey") or self.payload.get("projectKey") or "").upper()
        self.item_key = str(job.get("itemKey") or self.payload.get("itemKey") or "")
        self.branch = str(
            self.payload.get("branch")
            or self.progress_snapshot.get("branch")
            or f"agent/{self.item_key}"
        )
        self.base_branch = str(
            self.payload.get("baseBranch")
            or self.progress_snapshot.get("baseBranch")
            or "main"
        )
        self.snapshot_commit_sha = str(
            self.progress_snapshot.get("commitSha")
            or self.progress_snapshot.get("commit")
            or ""
        ).strip()
        self.handoff_from_job_id = str(self.payload.get("handoffFromJobId") or "").strip()
        self.handoff_ref = str(self.payload.get("handoffRef") or "").strip()
        self.handoff_count = as_int(self.payload.get("handoffCount"), 0)
        raw_handoff_content = self.payload.get("handoffContent")
        self.handoff_content = raw_handoff_content if isinstance(raw_handoff_content, str) else ""
        self.handoff_sha256 = str(self.payload.get("handoffSha256") or "").strip()
        self.handoff_branch = str(self.payload.get("handoffBranch") or "").strip()
        self.handoff_commit_sha = str(self.payload.get("handoffCommitSha") or "").strip()
        self.handoff_turns = as_int(self.payload.get("handoffTurns"), 0)
        self.handoff_input_count = as_int(self.payload.get("handoffInputCount"), 0)
        self.handoff_output_count = as_int(self.payload.get("handoffOutputCount"), 0)
        self.handoff_context_count = as_int(self.payload.get("handoffContextCount"), 0)
        self.handoff_model = str(self.payload.get("handoffModel") or "").strip()
        self.is_handoff_continuation = bool(
            self.handoff_from_job_id
            or str(self.payload.get("triggerType") or "").strip().upper() == "HANDOFF"
        )
        if not self.snapshot_commit_sha and self.handoff_commit_sha:
            self.snapshot_commit_sha = self.handoff_commit_sha
        self._last_heartbeat = 0.0
        self._last_heartbeat_success = time.monotonic()
        self._last_event = 0.0
        self._started = time.monotonic()
        self._last_progress_key: tuple[str, str] | None = None
        self._message = f"开始执行 {self.stage}"
        self.cancel_requested = False
        self._heartbeat_failures = 0
        self._lease_seconds = _default_lease_seconds(cfg, job)
        self._max_heartbeat_failures = max(
            1, as_int(getattr(cfg, "heartbeat_failure_threshold", DEFAULT_HEARTBEAT_FAILURE_THRESHOLD),
                      DEFAULT_HEARTBEAT_FAILURE_THRESHOLD)
        )

    def secrets(self) -> list[str]:
        return self.cfg.secrets()

    def log(self, message: str) -> None:
        log(f"job={self.id} stage={self.stage} {message}", self.secrets())

    def elapsed_seconds(self) -> int:
        return int(max(0.0, time.monotonic() - self._started))

    def _apply_heartbeat_response(self, resp: dict, changed: bool = False) -> None:
        if changed:
            self.log(
                f"热加载节点配置 version={self.cfg.applied_config_version} "
                f"maxConcurrency={self.cfg.max_concurrency} "
                f"drain={self.cfg.drain_mode}"
            )
        lease = as_int(resp.get("leaseSeconds"), 0)
        if lease > 0:
            self._lease_seconds = max(10, lease)
        if resp.get("leaseLost") is True or resp.get("leaseExpired") is True:
            self.cancel_requested = True
            raise JobCancelled(f"job {self.id} 心跳返回租约已丢失，主动中止本地任务")
        cancels = resp.get("cancelJobIds") or []
        if self.id in [as_int(x, -1) for x in cancels]:
            self.cancel_requested = True

    def _handle_heartbeat_error(self, exc: Exception, now: float) -> None:
        self._heartbeat_failures += 1
        self.log(f"heartbeat failed ({self._heartbeat_failures}): {exc}")
        if _is_lease_lost_error(exc):
            self.cancel_requested = True
            raise JobCancelled(f"job {self.id} 租约丢失或状态已非 RUNNING (HTTP 409): {exc}")
        since_ok = now - self._last_heartbeat_success
        lease = self._lease_seconds
        if self.heartbeat_coordinator is not None:
            lease = self.heartbeat_coordinator.lease_seconds
            since_ok = now - max(self._last_heartbeat_success, self.heartbeat_coordinator.last_success_at)
        if self._heartbeat_failures >= self._max_heartbeat_failures and since_ok >= lease:
            self.cancel_requested = True
            raise JobCancelled(
                f"job {self.id} 连续心跳失败 {self._heartbeat_failures} 次且距上次成功心跳 "
                f"{int(since_ok)}s 已超过租约时长 {lease}s，主动中止本地任务"
            )

    def pump(self, force_heartbeat: bool = False) -> None:
        now = time.monotonic()
        if force_heartbeat or now - self._last_heartbeat >= self.cfg.heartbeat_interval_seconds:
            self._last_heartbeat = now
            try:
                if self.heartbeat_coordinator is not None:
                    resp, did_send, changed = self.heartbeat_coordinator.beat(force=force_heartbeat)
                    if did_send or self.heartbeat_coordinator.consecutive_failures == 0:
                        self._heartbeat_failures = 0
                        self._last_heartbeat_success = max(
                            self._last_heartbeat_success,
                            self.heartbeat_coordinator.last_success_at,
                        )
                    if isinstance(resp, dict):
                        self._apply_heartbeat_response(resp, changed=changed)
                else:
                    if hasattr(self.cfg, "heartbeat_sync_state"):
                        caps, applied_ver, applied_summary = self.cfg.heartbeat_sync_state()
                    else:
                        caps = self.cfg.capabilities()
                        applied_ver = getattr(self.cfg, "applied_config_version", None)
                        applied_summary = (
                            self.cfg.applied_config_summary()
                            if applied_ver is not None and hasattr(self.cfg, "applied_config_summary")
                            else None
                        )
                    if applied_ver is not None and applied_summary is not None:
                        resp = self.api.heartbeat(
                            caps,
                            applied_config_version=applied_ver,
                            applied_config=applied_summary,
                        ) or {}
                    else:
                        resp = self.api.heartbeat(caps) or {}
                    self._heartbeat_failures = 0
                    self._last_heartbeat_success = time.monotonic()
                    changed = False
                    if isinstance(resp, dict) and hasattr(self.cfg, "apply_remote_config"):
                        changed = bool(self.cfg.apply_remote_config(resp))
                    if isinstance(resp, dict):
                        self._apply_heartbeat_response(resp, changed=changed)
            except JobCancelled:
                raise
            except Exception as exc:
                self._handle_heartbeat_error(exc, time.monotonic())
        if now - self._last_event >= self.cfg.event_interval_seconds:
            self._last_event = now
            elapsed = self.elapsed_seconds()
            self._send_event(
                "heartbeat",
                f"执行中，已用时 {elapsed} 秒",
                {"heartbeat": True, "current": self._message},
            )

    def _send_event(self, event_type: str, message: str, data: dict | None = None) -> None:
        payload = dict(data or {})
        payload.setdefault("elapsedSeconds", self.elapsed_seconds())
        if self.stage:
            payload.setdefault("stage", self.stage)
        if str(event_type or "").strip().lower() == "phase":
            payload.setdefault("step", message)
        payload = _redact_data(payload, self.secrets())
        try:
            resp = self.api.event(self.id, event_type, redact(message, self.secrets())[:1000],
                                  payload)
            if isinstance(resp, dict) and resp.get("cancelRequested"):
                self.cancel_requested = True
        except Exception as exc:
            if _is_lease_lost_error(exc):
                self.cancel_requested = True
                self.log(f"event 收到 HTTP 409，任务已非 RUNNING 或租约丢失: {exc}")
                raise JobCancelled(f"job {self.id} 租约丢失或状态已非 RUNNING (HTTP 409): {exc}")
            self.log(f"event send failed: {exc}")

    def progress(self, message: str, event_type: str = "progress",
                 data: dict | None = None) -> None:
        key = (str(event_type or "progress").strip().lower(), message)
        if key == self._last_progress_key:
            return
        self._last_progress_key = key
        self._message = message
        self.log(message)
        self._send_event(event_type, message, data or {})
        self._last_event = time.monotonic()

    def check_cancel(self) -> bool:
        return self.cancel_requested

    def ensure_not_cancelled(self) -> None:
        if self.cancel_requested:
            raise JobCancelled(f"job {self.id} cancelled")


def is_release_runs_allowed(cfg) -> bool:
    """判断节点是否允许领取并执行联合迭代发布运行。

    优先级：
    1. 节点显式禁用 ``cfg.allow_release_runs is False``（如来自心跳 ``desiredConfig.allowReleaseRuns``）；
    2. ``cfg.runtime_config`` 按 ``allowReleaseRuns -> releaseRunsEnabled -> allowMergeRuns -> mergeRunsEnabled`` 顺序判定；
    3. ``cfg.allow_release_runs`` / ``cfg.allow_merge_runs``；
    4. ``cfg.extra`` 中的 ``STEADTRACK_ALLOW_RELEASE_RUNS`` / ``ALLOW_RELEASE_RUNS`` / ``ALLOW_MERGE_RUNS``；
    5. 默认返回 ``True``。
    """
    direct = getattr(cfg, "allow_release_runs", None)
    if direct is False:
        return False
    runtime_cfg = getattr(cfg, "runtime_config", None)
    if isinstance(runtime_cfg, dict):
        for key in ("allowReleaseRuns", "releaseRunsEnabled", "allowMergeRuns", "mergeRunsEnabled"):
            if key in runtime_cfg and runtime_cfg[key] is not None:
                return as_bool(runtime_cfg[key], True)
    if direct is not None:
        return as_bool(direct, True)
    direct_legacy = getattr(cfg, "allow_merge_runs", None)
    if direct_legacy is not None:
        return as_bool(direct_legacy, True)
    extra = getattr(cfg, "extra", None)
    if isinstance(extra, dict):
        for key in (
            "STEADTRACK_ALLOW_RELEASE_RUNS",
            "ALLOW_RELEASE_RUNS",
            "STEADTRACK_ALLOW_MERGE_RUNS",
            "ALLOW_MERGE_RUNS",
        ):
            raw = extra.get(key)
            if raw is not None and str(raw).strip() != "":
                return as_bool(raw, True)
    return True


class ReleaseRunContext:
    """联合迭代发布无状态原子作业上下文（对应 ``/api/v1/release/executor/runs/*``）。"""

    def __init__(self, cfg, api, run: dict,
                 heartbeat_coordinator: HeartbeatCoordinator | None = None):
        self.cfg = cfg
        self.api = api
        self.run = run
        self.heartbeat_coordinator = heartbeat_coordinator
        self.id = as_int(run.get("id"), 0)
        raw_payload = run.get("payload")
        if isinstance(raw_payload, str):
            try:
                raw_payload = json.loads(raw_payload)
            except Exception:
                raw_payload = {}
        self.payload: dict = raw_payload if isinstance(raw_payload, dict) else {}
        self.run_type = str(
            run.get("runType") or run.get("run_type") or self.payload.get("runType") or ""
        ).strip().upper()
        self.joint_iteration_id = (
            run.get("jointIterationId")
            or run.get("joint_iteration_id")
            or self.payload.get("jointIterationId")
        )
        self.joint_iteration_key = str(
            run.get("jointIterationKey")
            or self.payload.get("jointIterationKey")
            or (f"JI-{self.joint_iteration_id}" if self.joint_iteration_id not in (None, "") else "")
        ).strip()
        self.revision_id = run.get("revisionId") or self.payload.get("revisionId")
        self.revision = as_int(run.get("revision") or self.payload.get("revision"), 0)
        self.project_id = as_int(run.get("projectId") or self.payload.get("projectId"), 0)
        self.project_key = str(
            run.get("projectKey") or self.payload.get("projectKey") or ""
        ).strip().upper()
        self.attempt = max(1, as_int(run.get("attempt"), 1))
        self.attempt_key = f"run-{self.id}-attempt-{self.attempt}"
        self.lease_expires_at = run.get("leaseExpiresAt")

        # 兼容部分共用 helper（如 gitlab_ops.render_preview）期望的属性名
        self.stage = self.run_type
        self.item_key = self.joint_iteration_key
        self.branch = str(
            self.payload.get("integrationBranch")
            or self.payload.get("resolutionBranch")
            or self.payload.get("rollbackBranch")
            or ""
        ).strip()
        self.base_branch = str(self.payload.get("baseRef") or "main").strip()
        if self.base_branch.startswith("refs/heads/"):
            self.base_branch = self.base_branch[len("refs/heads/"):]

        self.cancel_requested = False
        self._last_heartbeat = 0.0
        self._last_heartbeat_success = time.monotonic()
        self._last_event = 0.0
        self._started = time.monotonic()
        self._phase: str | None = self.run_type or "INIT"
        self._progress_percent: int | None = 0
        self._message = f"开始执行 {self.run_type} {self.joint_iteration_key}".strip()
        self._heartbeat_failures = 0
        self._lease_seconds = _default_lease_seconds(cfg, run)
        self._max_heartbeat_failures = max(
            1, as_int(getattr(cfg, "heartbeat_failure_threshold", DEFAULT_HEARTBEAT_FAILURE_THRESHOLD),
                      DEFAULT_HEARTBEAT_FAILURE_THRESHOLD)
        )
        self._seq = 0

    def secrets(self) -> list[str]:
        return self.cfg.secrets()

    def log(self, message: str) -> None:
        log(
            f"release_run={self.id} runType={self.run_type} ji={self.joint_iteration_key} "
            f"rev=r{self.revision} {message}",
            self.secrets(),
        )

    def elapsed_seconds(self) -> int:
        return int(max(0.0, time.monotonic() - self._started))

    def pump(self, force_heartbeat: bool = False) -> None:
        now = time.monotonic()
        if force_heartbeat or now - self._last_heartbeat >= self.cfg.heartbeat_interval_seconds:
            self._last_heartbeat = now
            try:
                if self.heartbeat_coordinator is not None:
                    try:
                        self.heartbeat_coordinator.beat(force=False)
                    except Exception:
                        pass
                resp = self.api.release_heartbeat(
                    self.id,
                    phase=self._phase,
                    progress_percent=self._progress_percent,
                    message=redact(self._message, self.secrets())[:500],
                ) or {}
                self._heartbeat_failures = 0
                self._last_heartbeat_success = time.monotonic()
                if isinstance(resp, dict):
                    lease = as_int(resp.get("leaseSeconds"), 0)
                    if lease > 0:
                        self._lease_seconds = max(10, lease)
                    if resp.get("cancelRequested"):
                        self.cancel_requested = True
            except JobCancelled:
                raise
            except Exception as exc:
                self._heartbeat_failures += 1
                self.log(f"release heartbeat failed ({self._heartbeat_failures}): {exc}")
                if _is_lease_lost_error(exc):
                    self.cancel_requested = True
                    raise JobCancelled(
                        f"release run {self.id} 租约丢失或状态已非 RUNNING (HTTP 409): {exc}"
                    )
                since_ok = time.monotonic() - self._last_heartbeat_success
                if self._heartbeat_failures >= self._max_heartbeat_failures and since_ok >= self._lease_seconds:
                    self.cancel_requested = True
                    raise JobCancelled(
                        f"release run {self.id} 连续心跳失败 {self._heartbeat_failures} 次且超过租约时长 "
                        f"{self._lease_seconds}s，主动中止本地任务"
                    )
        if now - self._last_event >= self.cfg.event_interval_seconds:
            self._last_event = now
            self._send_event("PROGRESS", self._message, {"elapsedSeconds": self.elapsed_seconds()})

    def _send_event(self, event_type: str, message: str, data: dict | None = None) -> None:
        self._seq += 1
        payload = _redact_data(dict(data or {}), self.secrets())
        try:
            resp = self.api.release_event(
                self.id,
                event_type,
                redact(message, self.secrets())[:1000],
                payload,
                seq=self._seq,
            )
            if isinstance(resp, dict) and resp.get("cancelRequested"):
                self.cancel_requested = True
        except Exception as exc:
            if _is_lease_lost_error(exc):
                self.cancel_requested = True
                self.log(f"release event 收到 HTTP 409，运行已非 RUNNING 或租约丢失: {exc}")
                raise JobCancelled(
                    f"release run {self.id} 租约丢失或状态已非 RUNNING (HTTP 409): {exc}"
                )
            self.log(f"release event send failed: {exc}")

    def progress(
        self,
        message: str,
        event_type: str = "PROGRESS",
        data: dict | None = None,
        *,
        phase: str | None = None,
        progress_percent: int | None = None,
    ) -> None:
        self._message = message
        if phase is not None:
            self._phase = str(phase)
        if progress_percent is not None:
            self._progress_percent = max(0, min(100, int(progress_percent)))
        self.log(message)
        self._send_event(event_type, message, data or {})
        self._last_event = time.monotonic()

    def check_cancel(self) -> bool:
        return self.cancel_requested

    def ensure_not_cancelled(self) -> None:
        if self.cancel_requested:
            raise JobCancelled(f"release run {self.id} cancelled")
