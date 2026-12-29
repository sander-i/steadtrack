# SPDX-License-Identifier: MIT
"""Daemon loop: heartbeat with config hot-reload, claim jobs up to max_concurrency and execute."""
from __future__ import annotations

import signal
import threading
import time
import traceback

from .context import (
    HeartbeatCoordinator,
    JobCancelled,
    JobContext,
    ReleaseRunContext,
    StageFailure,
    is_release_runs_allowed,
    log,
)
from .http_api import ApiError, SteadTrackExecutorApi
from .release_stages import ReleaseRunExecutor
from .stages import Executor
from .util import redact, tail


class ExecutorDaemon:
    def __init__(self, cfg, projects: dict[str, dict], api: SteadTrackExecutorApi | None = None):
        self.cfg = cfg
        self.projects = projects
        self.api = api or SteadTrackExecutorApi(cfg)
        self.executor = Executor(cfg, self.api, projects)
        self.release_executor = ReleaseRunExecutor(cfg, self.api, projects)
        self.stop = False
        self._heartbeat = HeartbeatCoordinator(cfg, self.api)
        self._last_heartbeat = 0.0
        self._workers: list[threading.Thread] = []
        self._release_poll_enabled = True
        self._prefer_release = False

    def _handle_signal(self, signum, _frame) -> None:
        self.stop = True
        log(f"收到信号 {signum}，当前任务完成后退出")

    def install_signals(self) -> None:
        for name in ("SIGINT", "SIGTERM"):
            sig = getattr(signal, name, None)
            if sig is not None:
                try:
                    signal.signal(sig, self._handle_signal)
                except Exception:
                    pass

    def _prune_workers(self) -> int:
        self._workers = [t for t in self._workers if t.is_alive()]
        return len(self._workers)

    def can_claim(self) -> bool:
        if hasattr(self.cfg, "claim_gate_snapshot"):
            drain_mode, within_window, exec_mode, max_conc = self.cfg.claim_gate_snapshot()
        else:
            drain_mode = bool(getattr(self.cfg, "drain_mode", False))
            within_window = bool(getattr(self.cfg, "within_schedule_window", True))
            runtime_cfg = getattr(self.cfg, "runtime_config", None) or {}
            exec_mode = str(runtime_cfg.get("executionMode", "")).strip().lower()
            max_conc = max(1, int(getattr(self.cfg, "max_concurrency", 1) or 1))
        if drain_mode or not within_window or exec_mode == "inbox-queue":
            return False
        return self._prune_workers() < max_conc

    def heartbeat_idle(self, force: bool = False) -> dict | None:
        try:
            resp, did_send, changed = self._heartbeat.beat(force=force)
            if did_send:
                self._last_heartbeat = time.monotonic()
            if changed:
                log(
                    f"热加载节点配置成功 version={self.cfg.applied_config_version} "
                    f"etag={self.cfg.applied_config_etag} "
                    f"maxConcurrency={self.cfg.max_concurrency} "
                    f"window={self.cfg.schedule_window or '全天'} "
                    f"drain={self.cfg.drain_mode}"
                )
            return resp if did_send else None
        except Exception as exc:
            log(f"空闲心跳失败: {redact(str(exc), self.cfg.secrets())}")
        return None

    def _sleep(self, seconds: float) -> None:
        end = time.monotonic() + seconds
        while time.monotonic() < end and not self.stop:
            self.heartbeat_idle()
            self._prune_workers()
            time.sleep(min(0.5, max(0.05, end - time.monotonic())))

    def _wait_workers(self) -> None:
        for worker in list(self._workers):
            worker.join()
        self._prune_workers()

    def _spawn_worker(self, kind: str, payload: dict, target) -> None:
        ident = payload.get("id", "x") if isinstance(payload, dict) else "x"
        worker = threading.Thread(
            target=target,
            args=(payload,),
            name=f"steadtrack-{kind}-{ident}",
            daemon=False,
        )
        self._workers.append(worker)
        worker.start()

    def _claim_release_run(self) -> dict | None:
        if not self._release_poll_enabled or not is_release_runs_allowed(self.cfg):
            return None
        claim = getattr(self.api, "release_claim", None)
        if not callable(claim):
            self._release_poll_enabled = False
            return None
        try:
            run = claim()
        except ApiError as exc:
            if exc.status in (404, 405, 501):
                self._release_poll_enabled = False
                log(f"后端不支持 release runs 接口（HTTP {exc.status}），本进程停止轮询发布运行")
                return None
            log(f"release claim 失败: {redact(str(exc), self.cfg.secrets())}")
            return None
        except Exception as exc:
            log(f"release claim 失败: {redact(str(exc), self.cfg.secrets())}")
            return None
        if isinstance(run, dict) and run.get("id") is not None and run.get("runType"):
            return run
        return None

    def _claim_job(self) -> dict | None:
        try:
            job = self.api.claim()
        except Exception as exc:
            log(f"claim 失败: {redact(str(exc), self.cfg.secrets())}")
            return None
        if isinstance(job, dict):
            return job
        return None

    def run(self, once: bool = False) -> int:
        log(f"执行器启动 node={self.cfg.node_name} base={self.cfg.base_url} "
            f"projects={len(self.projects)} claude={self.cfg.claude_exe} "
            f"maxConcurrency={getattr(self.cfg, 'max_concurrency', 1)}")
        self.install_signals()
        self.heartbeat_idle(force=True)
        while not self.stop:
            self.heartbeat_idle()
            if not self.can_claim():
                if once:
                    log("节点当前处于排空/非执行窗口或并发已满，跳过领单")
                    break
                self._sleep(self.cfg.poll_interval_seconds)
                continue
            release_run = None
            job = None
            if self._prefer_release:
                release_run = self._claim_release_run()
                if not release_run:
                    self._prefer_release = False
            if not release_run:
                job = self._claim_job()
            if not job and not release_run and not self._prefer_release:
                release_run = self._claim_release_run()
            if job:
                self._prefer_release = True
                if once:
                    self.handle_job(job)
                    break
                # 守护模式统一由后台工作线程执行，确保节点在运行中将 maxConcurrency 从 1
                # 热调大至 >1 时，主循环可在下一个心跳周期立即感知并并发领取新任务。
                self._spawn_worker("job", job, self.handle_job)
                continue
            if release_run:
                self._prefer_release = False
                if once:
                    self.handle_release_run(release_run)
                    break
                self._spawn_worker("release", release_run, self.handle_release_run)
                continue
            if once:
                log("当前没有可领取任务")
                break
            self._sleep(self.cfg.poll_interval_seconds)
        self._wait_workers()
        log("执行器退出")
        return 0

    def handle_job(self, job: dict) -> None:
        ctx = JobContext(self.cfg, self.api, job, heartbeat_coordinator=self._heartbeat)
        ctx.log(f"领取任务 project={ctx.project_key} item={ctx.item_key} branch={ctx.branch} "
                f"attempt={job.get('attempt')}")
        try:
            result, summary, log_tail = self.executor.execute(ctx)
            ctx.pump(force_heartbeat=True)
            ctx.ensure_not_cancelled()
            ctx.progress("任务阶段执行完成，上报结果", "phase", {"phase": "done"})
            ctx.ensure_not_cancelled()
            resp = self.api.complete(ctx.id, result, tail(summary, 4000), tail(log_tail, 8000))
            status = resp.get("status") if isinstance(resp, dict) else "?"
            ctx.log(f"complete 成功 status={status} replay={resp.get('idempotentReplay') if isinstance(resp, dict) else None}")
        except JobCancelled as exc:
            ctx.log(f"任务取消: {exc}")
            try:
                self.api.fail(ctx.id, "AI_CANCELLED", "executor cancelled job", retryable=False)
            except Exception as fail_exc:
                ctx.log(f"上报取消失败: {fail_exc}")
            self.heartbeat_idle(force=True)
        except StageFailure as exc:
            ctx.log(f"阶段失败 code={exc.code} retryable={exc.retryable}: {exc.message}")
            try:
                self.api.fail(ctx.id, exc.code, tail(redact(exc.message, ctx.secrets()), 1000),
                              tail(exc.log_tail, 8000), retryable=exc.retryable)
            except Exception as fail_exc:
                ctx.log(f"上报失败出错: {fail_exc}")
        except Exception as exc:  # pragma: no cover - defensive
            text = redact(traceback.format_exc(), ctx.secrets())
            ctx.log(f"执行器未知异常: {text[-1500:]}")
            try:
                self.api.fail(ctx.id, "AI_EXECUTOR_ERROR", tail(text, 1000),
                              tail(text, 8000), retryable=True)
            except Exception as fail_exc:
                ctx.log(f"上报异常失败: {fail_exc}")

    def handle_release_run(self, run: dict) -> None:
        ctx = ReleaseRunContext(self.cfg, self.api, run, heartbeat_coordinator=self._heartbeat)
        ctx.log(
            f"领取发布原子作业 type={ctx.run_type} project={ctx.project_key} "
            f"ji={ctx.joint_iteration_key} rev=r{ctx.revision} attempt={ctx.attempt}"
        )
        try:
            result, summary, log_tail = self.release_executor.execute(ctx)
            ctx.pump(force_heartbeat=True)
            ctx.ensure_not_cancelled()
            ctx.progress("发布作业执行完成，上报结果", "PROGRESS", phase="REPORTING", progress_percent=99)
            ctx.ensure_not_cancelled()
            resp = self.api.release_complete(
                ctx.id,
                ctx.attempt_key,
                result,
                tail(summary, 4000),
                tail(log_tail, 8000),
            )
            status = resp.get("status") if isinstance(resp, dict) else "?"
            replay = resp.get("idempotentReplay") if isinstance(resp, dict) else None
            ctx.log(f"release complete 成功 status={status} replay={replay}")
        except JobCancelled as exc:
            ctx.log(f"发布作业取消: {exc}")
            try:
                self.api.release_fail(
                    ctx.id,
                    ctx.attempt_key,
                    "AI_CANCELLED",
                    "executor cancelled release run",
                    retryable=False,
                )
            except Exception as fail_exc:
                ctx.log(f"上报取消失败: {fail_exc}")
            self.heartbeat_idle(force=True)
        except StageFailure as exc:
            ctx.log(f"发布作业失败 code={exc.code} retryable={exc.retryable}: {exc.message}")
            try:
                self.api.release_fail(
                    ctx.id,
                    ctx.attempt_key,
                    exc.code,
                    tail(redact(exc.message, ctx.secrets()), 1000),
                    tail(exc.log_tail, 8000),
                    retryable=exc.retryable,
                    result=exc.data if isinstance(exc.data, dict) else None,
                )
            except Exception as fail_exc:
                ctx.log(f"上报发布失败出错: {fail_exc}")
        except Exception:  # pragma: no cover - defensive
            text = redact(traceback.format_exc(), ctx.secrets())
            ctx.log(f"发布作业未知异常: {text[-1500:]}")
            try:
                self.api.release_fail(
                    ctx.id,
                    ctx.attempt_key,
                    "AI_EXECUTOR_ERROR",
                    tail(text, 1000),
                    tail(text, 8000),
                    retryable=True,
                )
            except Exception as fail_exc:
                ctx.log(f"上报异常失败: {fail_exc}")
