# SPDX-License-Identifier: MIT
"""Stage orchestration: CODING, TESTING, ACCEPTANCE (legacy direct RELEASE deprecated)."""
from __future__ import annotations

import re
from pathlib import Path

from . import gitlab_ops, handoff, prompts
from .claude_runner import ClaudeCancelled, ClaudeError, run_claude
from .context import JobCancelled, StageFailure
from .gitops import GitError, GitOps, normalize_path
from .util import as_bool, as_int, redact, tail

_FULL_SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")


def project_for(projects: dict[str, dict], ctx) -> dict:
    return projects.get(str(ctx.project_key or "").upper(), {})


def repo_url_for(ctx, proj: dict) -> str:
    return str(ctx.payload.get("repositoryUrl")
               or proj.get("repositoryUrl") or proj.get("repository_url")
               or proj.get("repoUrl") or "").strip()


def stage_claude(cfg, ctx, prompt: str, worktree: Path, label: str) -> dict:
    ctx.progress(f"调用 Claude 执行 {label}")
    try:
        return run_claude(cfg, prompt, worktree, ctx.pump, ctx.check_cancel, label)
    except ClaudeCancelled as exc:
        raise JobCancelled(str(exc))
    except ClaudeError as exc:
        raise StageFailure(exc.code, str(exc), exc.retryable, exc.log_tail)


def _format_duration(seconds: float) -> str:
    total = int(max(0, round(seconds)))
    minutes, sec = divmod(total, 60)
    if minutes:
        return f"{minutes} 分 {sec} 秒"
    return f"{sec} 秒"


class Executor:
    def __init__(self, cfg, api, projects: dict[str, dict]):
        self.cfg = cfg
        self.api = api
        self.projects = projects
        self.git = GitOps(cfg)

    # -- project resolution -------------------------------------------------
    def _project(self, ctx) -> dict:
        return project_for(self.projects, ctx)

    def _repo_url(self, ctx, proj: dict) -> str:
        return repo_url_for(ctx, proj)

    def _local_path(self, proj: dict) -> str | None:
        raw = proj.get("localPath") or proj.get("repoPath") or proj.get("path")
        return str(raw).strip() if raw else None

    def _gitlab_pid(self, ctx, proj: dict) -> int:
        pid = ctx.payload.get("gitlabProjectId") or proj.get("gitlabProjectId") \
            or proj.get("gitlab_project_id")
        return as_int(pid, 0)

    def _preview_template(self, ctx, proj: dict) -> str:
        return str(ctx.payload.get("previewUrlTemplate") or proj.get("previewUrlTemplate")
                   or gitlab_ops.DEFAULT_PREVIEW_TEMPLATE)

    def _claude(self, ctx, prompt: str, worktree: Path, label: str) -> dict:
        model = str(getattr(self.cfg, "claude_model", "") or "").strip()
        start_data: dict = {"phase": "claude_start", "label": label}
        if model:
            start_data["model"] = model
        ctx.progress(f"调用 Claude 执行 {label}", "phase", start_data)
        seen_tool_ids: set[str] = set()

        def on_event(event_type: str, message: str, data: dict) -> None:
            if event_type == "tool":
                tool_id = str((data or {}).get("toolId") or "")
                if tool_id:
                    if tool_id in seen_tool_ids:
                        return
                    seen_tool_ids.add(tool_id)
            ctx.progress(message, event_type, data)

        try:
            parsed = run_claude(self.cfg, prompt, worktree, ctx.pump, ctx.check_cancel,
                                label, on_event=on_event)
        except ClaudeCancelled as exc:
            raise JobCancelled(str(exc))
        except ClaudeError as exc:
            raise StageFailure(exc.code, str(exc), exc.retryable, exc.log_tail)
        self._report_claude_result(ctx, parsed)
        return parsed

    def _report_claude_result(self, ctx, parsed: dict) -> None:
        if not isinstance(parsed, dict):
            return
        meta = parsed.get("_meta") if isinstance(parsed.get("_meta"), dict) else {}
        data: dict = dict(meta)
        data["phase"] = "claude_done"
        duration = parsed.get("_duration_seconds")
        if isinstance(duration, (int, float)) and not isinstance(duration, bool):
            data["durationSeconds"] = round(float(duration), 1)
        elif isinstance(meta.get("durationMs"), (int, float)):
            data["durationSeconds"] = round(float(meta["durationMs"]) / 1000.0, 1)
        if not data.get("model"):
            model = str(getattr(self.cfg, "claude_model", "") or "").strip()
            if model:
                data["model"] = model
        parts: list[str] = []
        if data.get("model"):
            parts.append(f"模型 {data['model']}")
        seconds = data.get("durationSeconds")
        if isinstance(seconds, (int, float)) and seconds > 0:
            parts.append(f"用时 {_format_duration(float(seconds))}")
        turns = data.get("turns")
        if isinstance(turns, int) and turns > 0:
            parts.append(f"{turns} 轮")
        total_tokens = data.get("totalTokens")
        if isinstance(total_tokens, int) and total_tokens > 0:
            parts.append(f"tokens {data.get('inputTokens', 0)} 入 / {data.get('outputTokens', 0)} 出")
        message = "Claude 执行完成" + ("：" + " · ".join(parts) if parts else "")
        ctx.progress(message, "result", data)

    def _prepare_worktree(self, ctx, proj: dict, need_branch: bool) -> tuple[Path, Path, str, bool]:
        ctx.ensure_not_cancelled()
        url = self._repo_url(ctx, proj)
        if not url:
            raise StageFailure("AI_INVALID_INPUT",
                               f"项目 {ctx.project_key} 缺少 repositoryUrl 映射", retryable=False)
        repo = self.git.ensure_repo(ctx.project_key, url, self._local_path(proj), pump=ctx.pump)
        preferred_sha = getattr(ctx, "snapshot_commit_sha", "") or ""
        snapshot = getattr(ctx, "progress_snapshot", None) or {}
        handoff_ctx = bool(getattr(ctx, "is_handoff_continuation", False))
        if snapshot:
            from_node = snapshot.get("fromNode") or "原节点"
            from_job = snapshot.get("fromJobId") or getattr(ctx, "transferred_from_job_id", "")
            sha_hint = f"（参考提交 {preferred_sha[:10]}）" if preferred_sha else ""
            ctx.progress(
                f"接力任务恢复上下文（来自节点 {from_node}，原任务 #{from_job}），"
                f"优先拉取已有分支 {ctx.branch}{sha_hint}",
                "phase",
                {"phase": "resume", "branch": ctx.branch,
                 "commitSha": preferred_sha or None,
                 "fromNode": from_node, "fromJobId": from_job},
            )
        elif handoff_ctx:
            from_job = getattr(ctx, "handoff_from_job_id", "") or ""
            count = as_int(getattr(ctx, "handoff_count", 0), 0)
            sha_hint = f"（参考提交 {preferred_sha[:10]}）" if preferred_sha else ""
            ctx.progress(
                f"交接续接任务恢复上下文（来自任务 #{from_job}，第 {count} 次交接），"
                f"优先拉取已有分支 {ctx.branch}{sha_hint}",
                "phase",
                {"phase": "resume", "branch": ctx.branch,
                 "commitSha": preferred_sha or None,
                 "fromJobId": from_job, "handoffCount": count},
            )
        if preferred_sha:
            sha, exists = self.git.start_sha(
                repo, ctx.branch, ctx.base_branch, pump=ctx.pump, preferred_sha=preferred_sha
            )
        else:
            sha, exists = self.git.start_sha(repo, ctx.branch, ctx.base_branch, pump=ctx.pump)
        if need_branch and not exists:
            raise StageFailure("AI_BRANCH_NOT_FOUND", f"remote branch not found: {ctx.branch}",
                               retryable=True)
        if not exists:
            ctx.progress(f"远端分支 {ctx.branch} 不存在，从 {ctx.base_branch} 创建", "phase",
                         {"phase": "prepare", "branch": ctx.branch,
                          "baseBranch": ctx.base_branch, "pushed": False})
        elif snapshot or handoff_ctx:
            ctx.progress(f"已复用既有分支 {ctx.branch}（起点提交 {sha[:10]}）", "phase",
                         {"phase": "prepare", "branch": ctx.branch, "commitSha": sha,
                          "pushed": True})
        worktree = self.git.add_worktree(repo, ctx.id, sha, pump=ctx.pump)
        return repo, worktree, sha, exists

    # -- dispatch -----------------------------------------------------------
    def execute(self, ctx) -> tuple[dict, str, str]:
        stage = ctx.stage
        if stage == "CODING":
            return self.coding(ctx)
        if stage == "TESTING":
            return self.testing(ctx)
        if stage == "ACCEPTANCE":
            return self.acceptance(ctx)
        if stage == "RELEASE":
            return self.release(ctx)
        raise StageFailure("AI_INVALID_INPUT", f"unsupported stage: {stage}", retryable=False)

    # -- CODING -------------------------------------------------------------
    def _seed_handoff(self, ctx, worktree: Path) -> None:
        raw = str(getattr(ctx, "handoff_content", "") or "")
        if not raw.strip():
            ref = str(getattr(ctx, "handoff_ref", "") or "").strip()
            raise StageFailure(
                "HANDOFF_CONTENT_MISSING",
                f"交接续接任务缺少 HANDOFF.md 内容（handoffRef={ref or '(空)'}）",
                retryable=False,
            )
        content = redact(raw, ctx.secrets()).strip() + "\n"
        path = Path(worktree) / handoff.HANDOFF_FILENAME
        try:
            path.write_text(content, encoding="utf-8")
        except OSError as exc:
            raise StageFailure("HANDOFF_SEED_FAILED", f"写入 HANDOFF.md 失败: {exc}",
                               retryable=False)

    def _handoff_meta(self, ctx, counts: dict) -> dict:
        model = str(counts.get("model") or "").strip()
        if not model:
            model = str(getattr(self.cfg, "claude_model", "") or "").strip()
        return {
            "handoffFromJobId": ctx.id,
            "handoffStage": ctx.stage,
            "handoffCount": as_int(getattr(ctx, "handoff_count", 0), 0) + 1,
            "handoffRef": f"ai-job-{ctx.id}:{handoff.HANDOFF_FILENAME}",
            "handoffBranch": ctx.branch,
            "handoffTurns": as_int(counts.get("turns"), 0),
            "handoffInputCount": as_int(counts.get("inputCount"), 0),
            "handoffOutputCount": as_int(counts.get("outputCount"), 0),
            "handoffContextCount": as_int(counts.get("contextCount"), 0),
            "handoffModel": model,
        }

    def _push_code_changes(self, ctx, worktree: Path, start_sha: str, head: str,
                           code_files: list[str], log_tail: str = "") -> tuple[str, bool, str]:
        push_log = ""
        # 推送前检查本次执行新建提交是否混入 HANDOFF.md，若混入则安全剔除，防止污染远端分支
        if head != start_sha:
            strip_fn = getattr(self.git, "strip_file_from_new_commits", None)
            if callable(strip_fn):
                try:
                    stripped_res = strip_fn(
                        worktree, start_sha, handoff.HANDOFF_FILENAME, pump=ctx.pump
                    )
                except GitError as exc:
                    raise StageFailure("AI_PUSH_FAILED", str(exc), retryable=True, log_tail=log_tail)
                if (
                    isinstance(stripped_res, tuple)
                    and len(stripped_res) == 2
                    and isinstance(stripped_res[0], str)
                ):
                    new_head, stripped = stripped_res
                    if stripped:
                        head = new_head
                        ctx.progress(
                            f"已从本次新建提交中剔除 {handoff.HANDOFF_FILENAME}，避免污染远端分支",
                            "phase",
                            {"phase": "strip_handoff", "branch": ctx.branch, "commitSha": head},
                        )
        if code_files:
            diff_stat = self.git.diff_summary(worktree, start_sha, pump=ctx.pump)
            commit_msg = f"feat({ctx.item_key}): {ctx.payload.get('itemTitle') or 'AI 自动化改动'}"
            commit_msg = redact(commit_msg.strip(), ctx.secrets())[:500]
            ctx.progress(f"提交改动 {len(code_files)} 个文件并推送 {ctx.branch}", "phase",
                         {"phase": "commit", "branch": ctx.branch,
                          "fileCount": len(code_files)})
            try:
                commit_sha = self.git.commit_and_push(
                    worktree, ctx.branch, commit_msg, pump=ctx.pump,
                    exclude_paths=(handoff.HANDOFF_FILENAME,),
                )
            except GitError as exc:
                raise StageFailure("AI_PUSH_FAILED", str(exc), retryable=True, log_tail=log_tail)
            if diff_stat:
                push_log = "\n" + str(diff_stat)
        elif head != start_sha:
            commit_sha = head
            ctx.progress(f"Claude 已提交 {commit_sha[:10]}，推送到 {ctx.branch}", "phase",
                         {"phase": "push", "branch": ctx.branch, "commitSha": commit_sha})
            origin = self.git._origin(worktree)
            try:
                self.git._git(worktree, "push", "origin", f"HEAD:refs/heads/{ctx.branch}",
                              url=origin, pump=ctx.pump, timeout=600)
            except GitError as exc:
                raise StageFailure("AI_PUSH_FAILED", str(exc), retryable=True, log_tail=log_tail)
        else:
            return head, False, ""
        ctx.progress(
            f"分支 {ctx.branch} 已推送提交 {commit_sha[:10]}",
            "phase",
            {"phase": "push", "branch": ctx.branch, "commitSha": commit_sha, "pushed": True},
        )
        return commit_sha, True, push_log

    def _finish_handoff_ready(self, ctx, worktree: Path, start_sha: str, parsed: dict,
                              detection: dict, meta: dict, log_tail: str,
                              claude_failure: StageFailure | None = None
                              ) -> tuple[dict, str, str]:
        raw_lines = self.git.changed_files(worktree, pump=ctx.pump)
        code_files, _ = handoff.split_changed_files(raw_lines)
        head = self.git.head_sha(worktree, pump=ctx.pump)
        ctx.pump(force_heartbeat=True)
        ctx.ensure_not_cancelled()
        commit_sha, pushed, push_log = self._push_code_changes(
            ctx, worktree, start_sha, head, code_files, log_tail)
        changed = bool(code_files) or commit_sha != start_sha
        if push_log:
            log_tail += push_log
        counts = handoff.usage_counts(meta)
        base = self._handoff_meta(ctx, counts)
        size_bytes = as_int(detection.get("sizeBytes"), 0)
        sha256 = str(detection.get("sha256") or "")
        summary = redact(str(parsed.get("summary") or "").strip(), ctx.secrets())[:4000] or (
            "已生成 HANDOFF.md，等待平台创建续接任务")
        event_data = dict(base)
        event_data.update({
            "handoffSha256": sha256,
            "handoffSizeBytes": size_bytes,
            "handoffCommitSha": commit_sha or "",
            "handoffPushed": bool(pushed),
            "handoffChanged": bool(changed),
            "branch": ctx.branch,
            "commitSha": commit_sha or "",
        })
        result = {
            "success": True, "changed": bool(changed), "pushed": bool(pushed),
            "branch": ctx.branch, "commit": commit_sha, "commitSha": commit_sha,
            "summary": summary, "logTail": tail(log_tail),
            "handoffReady": True, "handoffContent": str(detection.get("content") or ""),
            "handoffSha256": sha256, "handoffSizeBytes": size_bytes,
            "handoffCommitSha": commit_sha or "",
            "handoffPushed": bool(pushed), "handoffChanged": bool(changed),
        }
        result.update(base)
        if claude_failure is not None:
            error_message = redact(str(claude_failure.message or str(claude_failure)),
                                   ctx.secrets())[:500]
            event_data["handoffClaudeError"] = claude_failure.code
            event_data["handoffClaudeErrorMessage"] = error_message
            result["handoffClaudeError"] = claude_failure.code
            result["handoffClaudeErrorMessage"] = error_message
        ctx.progress(
            f"HANDOFF.md 已就绪（{size_bytes} 字节，{base['handoffTurns']} 轮），等待平台创建续接任务",
            "HANDOFF_READY", event_data)
        return result, summary, tail(log_tail)

    def _finish_handoff_missing(self, ctx, worktree: Path, start_sha: str, parsed: dict,
                                meta: dict, log_tail: str, reason: str, detail: str
                                ) -> tuple[dict, str, str]:
        ctx.pump(force_heartbeat=True)
        ctx.ensure_not_cancelled()
        raw_lines = self.git.changed_files(worktree, pump=ctx.pump)
        code_files, _ = handoff.split_changed_files(raw_lines)
        head = self.git.head_sha(worktree, pump=ctx.pump)
        changed = bool(code_files) or head != start_sha
        commit_sha = head
        pushed = False
        push_error = ""
        if changed:
            try:
                commit_sha, pushed, push_log = self._push_code_changes(
                    ctx, worktree, start_sha, head, code_files, log_tail)
                if push_log:
                    log_tail += push_log
            except StageFailure as exc:
                push_error = redact(str(exc.message or str(exc)), ctx.secrets())[:500]
        counts = handoff.usage_counts(meta)
        base = self._handoff_meta(ctx, counts)
        detail_safe = redact(detail or "", ctx.secrets())[:500]
        summary = redact(str(parsed.get("summary") or "").strip(), ctx.secrets())[:4000] or (
            f"达到交接阈值但 HANDOFF.md 不可用（{reason}）")
        event_data = dict(base)
        event_data.update({
            "handoffMissingReason": reason,
            "handoffMissingDetail": detail_safe,
            "handoffPushed": bool(pushed),
            "handoffChanged": bool(changed),
            "branch": ctx.branch,
            "commitSha": commit_sha or "",
        })
        result = {
            "success": False, "changed": bool(changed), "pushed": bool(pushed),
            "branch": ctx.branch, "commit": commit_sha, "commitSha": commit_sha,
            "summary": summary, "logTail": tail(log_tail),
            "handoffReady": False, "handoffMissing": True,
            "handoffMissingReason": reason, "handoffMissingDetail": detail_safe,
            "handoffSha256": "", "handoffSizeBytes": 0,
            "handoffCommitSha": commit_sha or "",
            "handoffPushed": bool(pushed), "handoffChanged": bool(changed),
        }
        result.update(base)
        if push_error:
            event_data["handoffPushError"] = push_error
            result["handoffPushError"] = push_error
        ctx.progress(
            f"达到交接阈值但 HANDOFF.md 未就绪（{reason}），上报平台处理",
            "HANDOFF_MISSING", event_data)
        return result, summary, tail(log_tail)

    # -- structured output helpers ------------------------------------------
    @staticmethod
    def _is_full_sha(value: str | None) -> bool:
        return bool(_FULL_SHA_RE.match(str(value or "").strip()))

    @classmethod
    def _require_full_sha(cls, sha: str | None, stage_label: str) -> str:
        text = str(sha or "").strip()
        if not cls._is_full_sha(text):
            raise StageFailure(
                "AI_INVALID_SHA",
                f"{stage_label} 阶段未获取完整 40 位 sourceSha（实际值: {text or '(空)'}）",
                retryable=False,
            )
        return text.lower()

    def _resolve_head_sha40(self, ctx, worktree: Path, stage_label: str,
                            candidate: str = "") -> str:
        """校验并返回完整 40 位小写提交 SHA（TESTING/ACCEPTANCE 强制由 git rev-parse HEAD 获取）。"""
        cand = str(candidate or "").strip()
        if cand and self._is_full_sha(cand):
            return cand.lower()
        head = str(self.git.head_sha(worktree, pump=ctx.pump) or "").strip()
        return self._require_full_sha(head or cand, stage_label)

    def _git_rc_safe(self, worktree: Path, *args: str, pump=None) -> tuple[int, str, str] | None:
        fn = getattr(self.git, "_git_rc", None)
        if not callable(fn):
            return None
        res = fn(worktree, *args, pump=pump)
        if isinstance(res, tuple) and len(res) == 3 and isinstance(res[0], int):
            return res[0], str(res[1] or ""), str(res[2] or "")
        return None

    def _resolve_diff_base_sha(self, ctx, worktree: Path, head_sha: str,
                               fallback_sha: str = "") -> str:
        """解析用于 ``git diff --name-only <base_sha>..<head_sha>`` 的基线 SHA。"""
        base_ref_sha = ""
        payload_base = str(ctx.payload.get("baseSha") or "").strip()
        if payload_base and re.match(r"^[0-9a-fA-F]{7,40}$", payload_base):
            res = self._git_rc_safe(
                worktree, "rev-parse", "--verify", f"{payload_base}^{{commit}}", pump=ctx.pump
            )
            if res is not None and res[0] == 0 and self._is_full_sha(res[1]):
                base_ref_sha = res[1].strip().lower()

        if not base_ref_sha:
            base_branch = str(getattr(ctx, "base_branch", "") or "main").strip()
            if base_branch.startswith("refs/heads/"):
                base_branch = base_branch[len("refs/heads/"):]
            for ref in (
                f"refs/remotes/origin/{base_branch}^{{commit}}",
                f"origin/{base_branch}^{{commit}}",
                f"refs/heads/{base_branch}^{{commit}}",
            ):
                res = self._git_rc_safe(worktree, "rev-parse", "--verify", ref, pump=ctx.pump)
                if res is not None and res[0] == 0 and self._is_full_sha(res[1]):
                    base_ref_sha = res[1].strip().lower()
                    break

        if base_ref_sha and self._is_full_sha(head_sha):
            if base_ref_sha == head_sha.lower():
                return base_ref_sha
            res_mb = self._git_rc_safe(
                worktree, "merge-base", base_ref_sha, head_sha, pump=ctx.pump
            )
            if res_mb is not None and res_mb[0] == 0:
                first_line = res_mb[1].strip().splitlines()[0] if res_mb[1].strip() else ""
                if self._is_full_sha(first_line):
                    return first_line.strip().lower()
            return base_ref_sha

        fb = str(fallback_sha or "").strip()
        if self._is_full_sha(fb):
            return fb.lower()
        return ""

    @staticmethod
    def _normalize_file_lines(lines) -> list[str]:
        seen: set[str] = set()
        for line in lines or []:
            norm = normalize_path(line)
            if norm:
                seen.add(norm)
        return sorted(seen)

    def _extract_changed_files(
        self,
        ctx,
        worktree: Path,
        base_sha: str,
        head_sha: str,
        fallback_porcelain: list[str] | None = None,
    ) -> list[str]:
        if base_sha and head_sha:
            res = self._git_rc_safe(
                worktree, "diff", "--name-only", f"{base_sha}..{head_sha}", pump=ctx.pump
            )
            if res is not None and res[0] == 0:
                return self._normalize_file_lines(res[1].splitlines())
        if fallback_porcelain:
            paths = []
            for line in fallback_porcelain:
                p = handoff._porcelain_path(str(line))
                paths.append(p if p else str(line))
            return self._normalize_file_lines(paths)
        payload_files = ctx.payload.get("changedFiles")
        if isinstance(payload_files, list):
            return self._normalize_file_lines(payload_files)
        return []

    @staticmethod
    def _normalize_command_list(ctx, *sources) -> list[str]:
        secrets = ctx.secrets()
        seen: set[str] = set()
        commands: list[str] = []
        for src in sources:
            if isinstance(src, str):
                items = [src]
            elif isinstance(src, (list, tuple)):
                items = list(src)
            else:
                continue
            for raw in items:
                if raw is None or isinstance(raw, (dict, list, bool)):
                    continue
                cmd = redact(str(raw).strip(), secrets)[:300]
                if cmd and cmd not in seen:
                    seen.add(cmd)
                    commands.append(cmd)
                    if len(commands) >= 30:
                        return commands
        return commands

    @staticmethod
    def _build_acceptance_tests_ref(
        ctx, accepted: bool, criteria: list[dict], commands: list[str], parsed: dict
    ) -> str:
        explicit = parsed.get("acceptanceTestsRef") if isinstance(parsed, dict) else None
        if not (isinstance(explicit, str) and explicit.strip()):
            explicit = ctx.payload.get("acceptanceTestsRef")
        if isinstance(explicit, str) and explicit.strip():
            return redact(explicit.strip(), ctx.secrets())[:2000]
        parts = [f"ai-job-{ctx.id}:ACCEPTANCE", f"accepted={'true' if accepted else 'false'}"]
        if criteria:
            passed_cnt = sum(1 for c in criteria if isinstance(c, dict) and c.get("passed"))
            parts.append(f"criteria={passed_cnt}/{len(criteria)}")
        if commands:
            parts.append("commands=" + "; ".join(commands[:10]))
        return redact(" | ".join(parts), ctx.secrets())[:2000]

    def coding(self, ctx) -> tuple[dict, str, str]:
        proj = self._project(ctx)
        repo = worktree = None
        log_tail = ""
        try:
            repo, worktree, start_sha, existed = self._prepare_worktree(ctx, proj, need_branch=False)
            if getattr(ctx, "is_handoff_continuation", False):
                self._seed_handoff(ctx, worktree)
            baseline = handoff.capture_baseline(worktree)
            claude_failure: StageFailure | None = None
            parsed: dict = {}
            try:
                parsed = self._claude(ctx, prompts.coding_prompt(ctx.payload), worktree,
                                      f"coding {ctx.item_key}")
            except StageFailure as exc:
                claude_failure = exc
            if isinstance(parsed, dict):
                log_tail = str(parsed.get("_log_tail") or "")
            if not log_tail and claude_failure is not None:
                log_tail = claude_failure.log_tail
            meta = parsed.get("_meta") if isinstance(parsed, dict) \
                and isinstance(parsed.get("_meta"), dict) else {}
            detection = handoff.detect_handoff(
                worktree, baseline, handoff.max_bytes_from(self.cfg), ctx.secrets())
            status = detection.get("status")
            # 仅当 Claude 正常完成（claude_failure is None）时才允许按 HANDOFF_READY 上报成功；
            # 若 Claude 超时或非零退出，即便工作区残留看似完整的 HANDOFF.md 也严禁误报成功。
            if claude_failure is not None:
                if status in ("ready", "invalid"):
                    hint = "（检测到未完成交接文件 HANDOFF.md，因 Claude 异常退出已拒绝交接成功上报）"
                    base_msg = str(claude_failure.message or str(claude_failure))
                    data = dict(claude_failure.data or {})
                    data["handoffDetectedOnFailure"] = True
                    data["handoffStatus"] = status
                    raise StageFailure(
                        claude_failure.code,
                        f"{base_msg}{hint}",
                        retryable=claude_failure.retryable,
                        log_tail=claude_failure.log_tail or log_tail,
                        data=data,
                    )
                raise claude_failure
            if status == "ready":
                return self._finish_handoff_ready(
                    ctx, worktree, start_sha, parsed if isinstance(parsed, dict) else {},
                    detection, meta, log_tail, None)
            if handoff.threshold_reached(meta, self.cfg):
                if status == "invalid":
                    reason = str(detection.get("reason") or "invalid")
                    detail = str(detection.get("detail") or "")
                else:
                    reason = "missing"
                    if detection.get("reason") == "unchanged":
                        detail = "达到交接阈值但 HANDOFF.md 与运行前基线一致，未更新交接文件"
                    else:
                        detail = "达到交接阈值但未创建或未更新 HANDOFF.md"
                return self._finish_handoff_missing(
                    ctx, worktree, start_sha, parsed, meta, log_tail, reason, detail)

            changed_files = self.git.changed_files(worktree, pump=ctx.pump)
            code_files, _ = handoff.split_changed_files(changed_files)
            head = self.git.head_sha(worktree, pump=ctx.pump)
            changed = bool(code_files) or head != start_sha
            summary = redact(str(parsed.get("summary") or "").strip(), ctx.secrets())[:4000]
            if not changed:
                summary = summary or "无需代码改动"
                result = {
                    "success": True, "changed": False, "noChanges": True,
                    "summary": summary, "logTail": tail(log_tail),
                }
                if self._is_full_sha(head):
                    result["sourceBranch"] = ctx.branch
                    result["sourceSha"] = head.lower()
                    result["changedFiles"] = []
                return result, summary, tail(log_tail)
            # 推送前强制同步取消状态，避免已被转移取消的原节点仍推送污染接力分支
            ctx.pump(force_heartbeat=True)
            ctx.ensure_not_cancelled()
            commit_sha, pushed, push_log = self._push_code_changes(
                ctx, worktree, start_sha, head, code_files, log_tail)
            if push_log:
                log_tail += push_log
            if not pushed:
                summary = summary or "无需代码改动"
                result = {
                    "success": True, "changed": False, "noChanges": True,
                    "summary": summary, "logTail": tail(log_tail),
                }
                if self._is_full_sha(head):
                    result["sourceBranch"] = ctx.branch
                    result["sourceSha"] = head.lower()
                    result["changedFiles"] = []
                return result, summary, tail(log_tail)
            source_sha = self._resolve_head_sha40(ctx, worktree, "CODING", candidate=commit_sha)
            diff_base = self._resolve_diff_base_sha(
                ctx, worktree, source_sha, fallback_sha=start_sha
            )
            norm_changed_files = self._extract_changed_files(
                ctx, worktree, diff_base, source_sha, fallback_porcelain=code_files
            )
            test_commands = self._normalize_command_list(
                ctx,
                parsed.get("acceptanceTestCommands") if isinstance(parsed, dict) else None,
                parsed.get("commands") if isinstance(parsed, dict) else None,
                parsed.get("testsRun") if isinstance(parsed, dict) else None,
                ctx.payload.get("acceptanceTestCommands"),
                ctx.payload.get("testCommands"),
            )
            pid = self._gitlab_pid(ctx, proj)
            pipe = gitlab_ops.wait_branch_pipeline(ctx, pid, ctx.branch, source_sha)
            preview_url = gitlab_ops.render_preview(self._preview_template(ctx, proj), ctx)
            if preview_url and preview_url.startswith("http"):
                ctx.progress(f"等待预览环境就绪: {preview_url}", "phase",
                             {"phase": "preview", "previewUrl": preview_url})
                gitlab_ops.wait_preview(ctx, preview_url)
            summary = summary or f"已完成编码并推送 {source_sha[:10]}"
            result = {
                "success": True, "changed": True, "noChanges": False,
                "commit": source_sha, "commitSha": source_sha,
                "sourceBranch": ctx.branch, "sourceSha": source_sha,
                "changedFiles": norm_changed_files,
                "acceptanceTestCommands": test_commands,
                "pushed": True, "branch": ctx.branch, "summary": summary,
                "previewUrl": preview_url,
                "pipelineStatus": pipe.get("status"), "pipelineUrl": pipe.get("url"),
                "logTail": tail(log_tail),
            }
            return result, summary, tail(log_tail)
        finally:
            if repo is not None and worktree is not None:
                self.git.remove_worktree(repo, worktree)

    # -- TESTING ------------------------------------------------------------
    def testing(self, ctx) -> tuple[dict, str, str]:
        proj = self._project(ctx)
        repo = worktree = None
        try:
            repo, worktree, _, _ = self._prepare_worktree(ctx, proj, need_branch=True)
            parsed = self._claude(ctx, prompts.testing_prompt(ctx.payload), worktree,
                                  f"testing {ctx.item_key}")
            if not isinstance(parsed, dict):
                parsed = {}
            log_tail = parsed.get("_log_tail", "")
            success = as_bool(parsed.get("passed"), as_bool(parsed.get("success"), False))
            if "success" not in parsed and "passed" in parsed:
                success = as_bool(parsed.get("passed"), False)
            commands = self._normalize_command_list(ctx, parsed.get("commands"))
            acceptance_cmds = self._normalize_command_list(
                ctx,
                parsed.get("acceptanceTestCommands"),
                commands,
                parsed.get("testsRun"),
                ctx.payload.get("acceptanceTestCommands"),
                ctx.payload.get("testCommands"),
                ctx.payload.get("commands"),
                ctx.payload.get("testsRun"),
            )
            source_sha = self._resolve_head_sha40(ctx, worktree, "TESTING")
            diff_base = self._resolve_diff_base_sha(ctx, worktree, source_sha)
            norm_changed_files = self._extract_changed_files(ctx, worktree, diff_base, source_sha)
            summary = redact(str(parsed.get("summary") or "").strip(), ctx.secrets())[:4000]
            result = {
                "success": bool(success), "passed": bool(success),
                "passedCount": as_int(parsed.get("passedCount"), 0),
                "failedCount": as_int(parsed.get("failedCount"), 0),
                "skippedCount": as_int(parsed.get("skippedCount"), 0),
                "commands": commands,
                "sourceBranch": ctx.branch,
                "sourceSha": source_sha,
                "changedFiles": norm_changed_files,
                "acceptanceTestCommands": acceptance_cmds,
                "summary": summary or ("测试通过" if success else "测试失败"),
                "logTail": tail(log_tail),
            }
            return result, result["summary"], tail(log_tail)
        finally:
            if repo is not None and worktree is not None:
                self.git.remove_worktree(repo, worktree)

    # -- ACCEPTANCE ---------------------------------------------------------
    def acceptance(self, ctx) -> tuple[dict, str, str]:
        proj = self._project(ctx)
        repo = worktree = None
        try:
            repo, worktree, _, _ = self._prepare_worktree(ctx, proj, need_branch=True)
            parsed = self._claude(ctx, prompts.acceptance_prompt(ctx.payload), worktree,
                                  f"acceptance {ctx.item_key}")
            if not isinstance(parsed, dict):
                parsed = {}
            log_tail = parsed.get("_log_tail", "")
            accepted = as_bool(parsed.get("accepted"), as_bool(parsed.get("success"), False))
            criteria = parsed.get("criteria")
            cleaned = []
            if isinstance(criteria, list):
                for item in criteria[:50]:
                    if isinstance(item, dict):
                        cleaned.append({
                            "name": redact(str(item.get("name") or ""), ctx.secrets())[:500],
                            "passed": as_bool(item.get("passed"), False),
                            "note": redact(str(item.get("note") or ""), ctx.secrets())[:500],
                        })
                    else:
                        cleaned.append({"name": redact(str(item), ctx.secrets())[:500],
                                        "passed": as_bool(item, False)})
            source_sha = self._resolve_head_sha40(ctx, worktree, "ACCEPTANCE")
            diff_base = self._resolve_diff_base_sha(ctx, worktree, source_sha)
            norm_changed_files = self._extract_changed_files(ctx, worktree, diff_base, source_sha)
            acceptance_cmds = self._normalize_command_list(
                ctx,
                parsed.get("acceptanceTestCommands"),
                parsed.get("commands"),
                parsed.get("testsRun"),
                ctx.payload.get("acceptanceTestCommands"),
                ctx.payload.get("testCommands"),
                ctx.payload.get("commands"),
                ctx.payload.get("testsRun"),
            )
            acceptance_tests_ref = self._build_acceptance_tests_ref(
                ctx, bool(accepted), cleaned, acceptance_cmds, parsed
            )
            summary = redact(str(parsed.get("summary") or "").strip(), ctx.secrets())[:4000]
            result = {
                "success": bool(accepted), "accepted": bool(accepted),
                "criteria": cleaned,
                "sourceBranch": ctx.branch,
                "sourceSha": source_sha,
                "changedFiles": norm_changed_files,
                "acceptanceTestCommands": acceptance_cmds,
                "acceptanceTestsRef": acceptance_tests_ref,
                "summary": summary or ("验收通过" if accepted else "验收未通过"),
                "logTail": tail(log_tail),
            }
            return result, result["summary"], tail(log_tail)
        finally:
            if repo is not None and worktree is not None:
                self.git.remove_worktree(repo, worktree)

    # -- RELEASE (deprecated) -----------------------------------------------
    def release(self, ctx) -> tuple[dict, str, str]:
        raise StageFailure(
            "RELEASE_STAGE_DEPRECATED",
            "单任务直通合并 main 路径已下线，请通过联合迭代发布内核执行发布",
            retryable=False,
        )
