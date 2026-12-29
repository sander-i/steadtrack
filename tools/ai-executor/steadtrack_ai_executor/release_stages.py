# SPDX-License-Identifier: MIT
"""联合迭代发布 5 类无状态原子作业处理器。

对应契约：``docs/joint-iteration-executor-contract.md``
作业类型：
- ``RELEASE_PRECHECK``：只读链式 ``git merge-tree --write-tree`` 预检与 L1/L2 扫描
- ``RELEASE_RESOLVE``：在独立 ``resolve/ji-<id>/<itemKey>/r<rev>`` 分支解决冲突并跑通双方验收测试
- ``RELEASE_BUILD_VERIFY``：从干净 ``baseSha`` 派生 ``integration/ji-<id>/r<rev>``、建 MR、构建验证
- ``RELEASE_PUBLISH``：基线与树哈希强断言原子合并、打 Tag、晋升制品、清理临时分支
- ``RELEASE_ROLLBACK``：制品回切与代码 ``git revert (-m 1)`` 整体回滚
"""
from __future__ import annotations

import os
import re
import shlex
import shutil
import subprocess
import tempfile
import time
from pathlib import Path

from . import gitlab_ops, prompts
from .claude_runner import _kill_tree, child_env
from .context import JobCancelled, StageFailure
from .gitops import (
    BaseShaDriftError,
    BranchProtectionError,
    GitError,
    GitOps,
    TreeShaMismatchError,
    assert_no_reverse_merge,
    assert_writable_branch,
    extract_flyway_migration_version,
    match_path_patterns,
    normalize_path,
)
from .stages import project_for, stage_claude
from .util import as_bool, as_int, redact, tail

_DESTRUCTIVE_DDL_RE = re.compile(
    r"\b(DROP\s+TABLE|DROP\s+COLUMN|TRUNCATE\s+TABLE|DROP\s+SCHEMA|DROP\s+DATABASE)\b",
    re.IGNORECASE,
)
_DANGEROUS_SHELL_RE = re.compile(r"(;|&&|\|\||\||>>|>|<|\$\(|`|[\r\n\x00]|&)")
_RISK_RANK = {"LOW": 1, "MEDIUM": 2, "HIGH": 3}


def _short(sha: str | None) -> str:
    return str(sha or "").strip()[:7]


def _norm_files(value) -> list[str]:
    if isinstance(value, str):
        items = [part for part in re.split(r"[\r\n,]+", value) if part.strip()]
    elif isinstance(value, (list, tuple, set)):
        items = [str(item) for item in value if item is not None]
    else:
        items = []
    out: set[str] = set()
    for item in items:
        norm = normalize_path(item)
        if norm:
            out.add(norm)
    return sorted(out)


def _max_risk(*levels: str | None) -> str:
    best = "LOW"
    best_rank = 1
    for level in levels:
        norm = str(level or "").strip().upper()
        rank = _RISK_RANK.get(norm, 0)
        if rank > best_rank:
            best = norm
            best_rank = rank
    return best


def _strip_refs_heads(ref: str | None) -> str:
    text = str(ref or "").strip()
    if text.startswith("refs/heads/"):
        return text[len("refs/heads/"):]
    return text


def _looks_like_shell_command(entry) -> bool:
    """区分可执行的测试命令（含可疑注入串，以便显式拦截拒执）与纯文件路径/目标标识。"""
    if isinstance(entry, (list, tuple)):
        return len(entry) > 0
    text = str(entry or "").strip()
    if not text:
        return False
    if _DANGEROUS_SHELL_RE.search(text) or " " in text or "\t" in text:
        return True
    first = text.split()[0].lower()
    return first in {
        "pytest", "mvn", "gradle", "./gradlew", "npm", "pnpm", "yarn",
        "go", "cargo", "make", "bash", "sh", "pwsh", "python", "python3",
        "dotnet", "ctest",
    }


def _parse_safe_command(command, worktree: Path) -> tuple[list[str] | None, str]:
    """将命令安全解析为参数数组（绝不使用 shell=True）。

    返回 (argv, error_reason)；若被安全策略拒绝则返回 (None, reason)。
    """
    if isinstance(command, (list, tuple)):
        parts = [str(item) for item in command if item is not None and str(item).strip()]
        if not parts:
            return None, "命令参数数组不能为空"
        for part in parts:
            if "\r" in part or "\n" in part or "\x00" in part:
                return None, "命令参数包含非法控制字符"
        argv = parts
    elif isinstance(command, str):
        text = command.strip()
        if not text:
            return None, "命令字符串不能为空"
        match = _DANGEROUS_SHELL_RE.search(text)
        if match:
            return None, f"检测到危险 shell 元字符 {match.group(0)!r}，已拒绝执行"
        try:
            tokens = shlex.split(text, posix=(os.name != "nt"))
        except ValueError as exc:
            return None, f"命令语法解析失败: {exc}"
        if os.name == "nt":
            cleaned: list[str] = []
            for tok in tokens:
                if len(tok) >= 2 and tok[0] == tok[-1] and tok[0] in ('"', "'"):
                    tok = tok[1:-1]
                if tok:
                    cleaned.append(tok)
            argv = cleaned
        else:
            argv = [t for t in tokens if t]
        if not argv:
            return None, "解析后命令参数为空"
    else:
        return None, f"不支持的命令类型: {type(command).__name__}"

    exe_raw = argv[0]
    candidate = Path(exe_raw)
    if not candidate.is_absolute() and ("/" in exe_raw or "\\" in exe_raw):
        local_exe = (worktree / exe_raw).resolve(strict=False)
        if local_exe.exists():
            argv = [str(local_exe), *argv[1:]]
            return argv, ""
    resolved = shutil.which(exe_raw)
    if resolved:
        argv = [resolved, *argv[1:]]
    return argv, ""


def _format_command_display(command) -> str:
    if isinstance(command, (list, tuple)):
        return " ".join(str(x) for x in command)
    return str(command or "").strip()


class ReleaseRunExecutor:
    """无状态联合迭代发布原子作业执行器。"""

    def __init__(self, cfg, api, projects: dict[str, dict]):
        self.cfg = cfg
        self.api = api
        self.projects = projects
        self.git = GitOps(cfg)

    # -- 上下文解析辅助 ----------------------------------------------------
    def _project(self, ctx) -> dict:
        return project_for(self.projects, ctx)

    def _repo_context(self, ctx, proj: dict) -> tuple[str, int | str, str | None, str | None]:
        payload = ctx.payload
        repo_ctx = payload.get("repo") if isinstance(payload.get("repo"), dict) else {}
        url = str(
            repo_ctx.get("repositoryUrl")
            or payload.get("repositoryUrl")
            or proj.get("repositoryUrl")
            or proj.get("repository_url")
            or proj.get("repoUrl")
            or ""
        ).strip()
        pid = (
            repo_ctx.get("gitlabProjectId")
            or payload.get("gitlabProjectId")
            or proj.get("gitlabProjectId")
            or proj.get("gitlab_project_id")
            or 0
        )
        local_path = (
            repo_ctx.get("workspacePath")
            or payload.get("localPath")
            or proj.get("localPath")
            or proj.get("repoPath")
            or proj.get("path")
        )
        if "previewUrlTemplate" in repo_ctx:
            preview_tpl = repo_ctx.get("previewUrlTemplate")
        else:
            preview_tpl = (
                payload.get("previewUrlTemplate")
                or proj.get("previewUrlTemplate")
            )
        return (
            url,
            pid,
            str(local_path).strip() if local_path else None,
            str(preview_tpl).strip() if preview_tpl else None,
        )

    def _claude(self, ctx, prompt: str, worktree: Path, label: str) -> dict:
        return stage_claude(self.cfg, ctx, prompt, worktree, label)

    def _run_shell(self, ctx, command, worktree: Path) -> tuple[int, str]:
        argv, err_reason = _parse_safe_command(command, worktree)
        if not argv:
            return 126, f"[security-blocked] {err_reason}"
        with tempfile.TemporaryFile(mode="w+b") as out_file:
            try:
                proc = subprocess.Popen(
                    argv,
                    shell=False,
                    cwd=str(worktree),
                    env=child_env(self.cfg),
                    stdin=subprocess.DEVNULL,
                    stdout=out_file,
                    stderr=subprocess.STDOUT,
                )
            except OSError as exc:
                return 127, f"[exec-error] {exc}"
            deadline = time.monotonic() + max(30, int(self.cfg.test_timeout_seconds))
            timed_out = False
            try:
                while proc.poll() is None:
                    ctx.pump()
                    if ctx.check_cancel():
                        _kill_tree(proc)
                        try:
                            proc.wait(timeout=10)
                        except Exception:
                            pass
                        raise JobCancelled(f"release run {ctx.id} cancelled during tests")
                    if time.monotonic() > deadline:
                        timed_out = True
                        _kill_tree(proc)
                        try:
                            proc.wait(timeout=10)
                        except Exception:
                            pass
                        break
                    time.sleep(0.2)
            except BaseException:
                if proc.poll() is None:
                    _kill_tree(proc)
                raise
            out_file.seek(0)
            text = out_file.read().decode("utf-8", errors="replace")
            rc = 124 if timed_out else int(proc.returncode or 0)
            if timed_out:
                text += f"\n[timeout after {self.cfg.test_timeout_seconds}s]"
            return rc, text

    # -- 分发入口 ----------------------------------------------------------
    def execute(self, ctx) -> tuple[dict, str, str]:
        run_type = str(ctx.run_type or "").strip().upper()
        try:
            if run_type == "RELEASE_PRECHECK":
                return self._precheck(ctx)
            if run_type == "RELEASE_RESOLVE":
                return self._resolve(ctx)
            if run_type == "RELEASE_BUILD_VERIFY":
                return self._build_verify(ctx)
            if run_type == "RELEASE_PUBLISH":
                return self._publish(ctx)
            if run_type == "RELEASE_ROLLBACK":
                return self._rollback(ctx)
            raise StageFailure(
                "AI_INVALID_INPUT",
                f"unsupported release runType: {run_type}",
                retryable=False,
            )
        except StageFailure:
            raise
        except BranchProtectionError as exc:
            msg = redact(str(exc), ctx.secrets())
            raise StageFailure("BRANCH_PROTECTED", msg, retryable=False, log_tail=msg)
        except BaseShaDriftError as exc:
            msg = redact(str(exc), ctx.secrets())
            raise StageFailure("BASE_SHA_DRIFT", msg, retryable=False, log_tail=msg)
        except TreeShaMismatchError as exc:
            msg = redact(str(exc), ctx.secrets())
            raise StageFailure("TREE_SHA_MISMATCH", msg, retryable=False, log_tail=msg)
        except GitError as exc:
            msg = redact(str(exc), ctx.secrets())
            raise StageFailure("AI_GIT_FAILED", msg, retryable=True, log_tail=msg)

    # -- 1. RELEASE_PRECHECK（只读链式 merge-tree 与 L1/L2 预检） ----------
    def _precheck(self, ctx) -> tuple[dict, str, str]:
        payload = ctx.payload
        proj = self._project(ctx)
        url, _, local_path, _ = self._repo_context(ctx, proj)
        if not url:
            raise StageFailure("AI_INVALID_INPUT", "repositoryUrl missing", retryable=False)

        base_sha = str(payload.get("baseSha") or "").strip()
        if not base_sha:
            raise StageFailure("AI_INVALID_INPUT", "baseSha missing", retryable=False)
        members = payload.get("members")
        if not isinstance(members, list) or not members:
            raise StageFailure("AI_INVALID_INPUT", "members must not be empty", retryable=False)

        high_risk_patterns = [
            str(p).strip() for p in (payload.get("highRiskPathPatterns") or []) if str(p).strip()
        ]
        medium_risk_patterns = [
            str(p).strip() for p in (payload.get("mediumRiskPathPatterns") or []) if str(p).strip()
        ]

        ctx.progress(
            f"开始只读链式内存预检（基线 {_short(base_sha)}，成员 {len(members)} 个）",
            "PRECHECK_STARTED",
            {"baseSha": base_sha, "memberCount": len(members)},
            phase="MERGE_TREE_SIMULATION",
            progress_percent=15,
        )
        repo = self.git.ensure_repo(ctx.project_key, url, local_path, pump=ctx.pump)
        ctx.pump()
        ctx.ensure_not_cancelled()

        probe = self.git.probe_chain_merge_tree(
            repo,
            base_sha,
            members,
            high_risk_patterns=high_risk_patterns,
            medium_risk_patterns=medium_risk_patterns,
            pump=ctx.pump,
        )
        passed = bool(probe["passed"])
        if passed:
            summary = (
                f"L1/L2 预检通过（成员 {len(members)} 个，"
                f"模拟树 {_short(probe.get('simulatedTreeSha'))}，"
                f"建议风险 {probe.get('suggestedRiskLevel')}）"
            )
        else:
            reasons: list[str] = []
            if probe["l1Conflicts"]:
                reasons.append(f"L1文本/树冲突 {len(probe['l1Conflicts'])} 项")
            if probe["migrationCollisions"]:
                reasons.append(f"Flyway迁移版本碰撞 {len(probe['migrationCollisions'])} 项")
            if probe["unmergeableBinaryOrLockFiles"]:
                reasons.append(f"二进制/锁文件冲突 {len(probe['unmergeableBinaryOrLockFiles'])} 个")
            summary = "L1 预检阻断：" + "，".join(reasons)

        result = dict(probe)
        result["summary"] = summary
        ctx.progress(
            summary,
            "PRECHECK_STEP",
            {
                "passed": passed,
                "simulatedTreeSha": result.get("simulatedTreeSha"),
                "l1ConflictCount": len(result["l1Conflicts"]),
                "migrationCollisionCount": len(result["migrationCollisions"]),
                "suggestedRiskLevel": result["suggestedRiskLevel"],
            },
            phase="PRECHECK_DONE",
            progress_percent=100,
        )
        log_text = redact(
            "\n".join([
                f"baseRef={payload.get('baseRef')} baseSha={result['baseSha']}",
                f"manifestHash={payload.get('manifestHash')}",
                f"passed={passed} simulatedTreeSha={result.get('simulatedTreeSha')}",
                f"l1Conflicts={len(result['l1Conflicts'])} migrationCollisions={len(result['migrationCollisions'])}",
                f"unmergeableBinaryOrLockFiles={result['unmergeableBinaryOrLockFiles']}",
                f"l2Overlaps={len(result['l2Overlaps'])} suggestedRiskLevel={result['suggestedRiskLevel']}",
            ]),
            ctx.secrets(),
        )
        return result, summary, tail(log_text, 8000)

    # -- 2. RELEASE_RESOLVE（独立临时分支解冲突 + 双方验收测试） ----------
    def _collect_conflict_details(self, worktree: Path, files: list[str],
                                 ours_sha: str, theirs_sha: str, ctx) -> list[dict]:
        rc, out, _ = self.git._git_rc(worktree, "merge-base", ours_sha, theirs_sha, pump=ctx.pump)
        mb = out.strip() if rc == 0 else ""
        details: list[dict] = []
        for path in files:
            fp = worktree / path
            content = ""
            if fp.is_file():
                try:
                    raw = fp.read_bytes()
                    content = "[binary file]" if b"\x00" in raw[:8192] else raw.decode(
                        "utf-8", errors="replace"
                    )[:6000]
                except OSError:
                    content = ""
            ours_diff = ""
            theirs_diff = ""
            if mb:
                rc_o, out_o, _ = self.git._git_rc(
                    worktree, "diff", mb, ours_sha, "--", path, pump=ctx.pump
                )
                rc_t, out_t, _ = self.git._git_rc(
                    worktree, "diff", mb, theirs_sha, "--", path, pump=ctx.pump
                )
                ours_diff = out_o[:6000] if rc_o == 0 else ""
                theirs_diff = out_t[:6000] if rc_t == 0 else ""
            details.append({
                "path": path,
                "content": content,
                "oursDiff": ours_diff,
                "theirsDiff": theirs_diff,
            })
        return details

    def _run_acceptance_suite(self, ctx, worktree: Path, member_spec: dict,
                              log_parts: list[str]) -> dict:
        wid = member_spec.get("workItemId")
        item_key = str(member_spec.get("itemKey") or wid or "")
        raw_cmds = member_spec.get("acceptanceTestCommands") or []
        cmds: list = []
        for entry in raw_cmds:
            if isinstance(entry, (list, tuple)):
                cleaned = [str(item) for item in entry if item is not None and str(item).strip()]
                if cleaned:
                    cmds.append(cleaned)
            elif entry is not None and str(entry).strip():
                cmds.append(str(entry).strip())
        display_cmds = [_format_command_display(c) for c in cmds]
        if not cmds:
            log_parts.append(f"[test] {item_key}: no acceptanceTestCommands configured (pass)")
            return {
                "workItemId": wid,
                "itemKey": item_key,
                "passed": True,
                "commands": [],
                "durationMs": 0,
                "logTail": "",
            }
        started = time.monotonic()
        member_logs: list[str] = []
        passed = True
        for cmd, cmd_disp in zip(cmds, display_cmds):
            ctx.pump()
            ctx.ensure_not_cancelled()
            ctx.progress(f"运行 {item_key} 验收命令: {cmd_disp}", "RESOLVE_TEST")
            rc, out = self._run_shell(ctx, cmd, worktree)
            clean_out = redact(out, ctx.secrets())
            entry = f"$ {cmd_disp}\n{tail(clean_out, 3000)}\n[exit {rc}]"
            member_logs.append(entry)
            log_parts.append(f"[{item_key}] {entry}")
            if rc != 0:
                passed = False
                break
        duration_ms = int(max(0.0, (time.monotonic() - started) * 1000))
        return {
            "workItemId": wid,
            "itemKey": item_key,
            "passed": passed,
            "commands": display_cmds,
            "durationMs": duration_ms,
            "logTail": tail("\n".join(member_logs), 4000),
        }

    def _resolve(self, ctx) -> tuple[dict, str, str]:
        payload = ctx.payload
        proj = self._project(ctx)
        url, _, local_path, _ = self._repo_context(ctx, proj)
        if not url:
            raise StageFailure("AI_INVALID_INPUT", "repositoryUrl missing", retryable=False)

        resolution_key = str(payload.get("resolutionKey") or "").strip()
        resolution_branch = str(payload.get("resolutionBranch") or "").strip()
        base_ref = str(payload.get("baseRef") or "main").strip()
        base_sha = str(payload.get("baseSha") or "").strip()
        resolved_against_hash = str(payload.get("resolvedAgainstHash") or "").strip()
        target_member = payload.get("targetMember")
        if not isinstance(target_member, dict):
            raise StageFailure("AI_INVALID_INPUT", "targetMember missing", retryable=False)
        preceding_raw = payload.get("precedingMembers") or []
        preceding_members = [m for m in preceding_raw if isinstance(m, dict)]
        preceding_ordered = sorted(
            enumerate(preceding_members),
            key=lambda p: (as_int(p[1].get("mergeOrder"), 10 ** 9), p[0]),
        )
        declared_conflicts = _norm_files(payload.get("conflictFiles"))
        high_risk_patterns = [
            str(p).strip() for p in (payload.get("highRiskPathPatterns") or []) if str(p).strip()
        ]

        if not resolution_key or not base_sha or not resolved_against_hash:
            raise StageFailure(
                "AI_INVALID_INPUT",
                "resolutionKey / baseSha / resolvedAgainstHash missing",
                retryable=False,
            )

        target_item_key = str(target_member.get("itemKey") or "").strip()
        target_source_branch = str(target_member.get("sourceBranch") or "").strip()
        target_source_sha = str(target_member.get("sourceSha") or "").strip()
        if not target_source_sha:
            raise StageFailure("AI_INVALID_INPUT", "targetMember.sourceSha missing", retryable=False)

        # 强制分支白名单 + 严禁反向写源分支 / baseRef / integration/*
        safe_branch = assert_writable_branch(
            "RELEASE_RESOLVE",
            resolution_branch,
            joint_iteration_id=ctx.joint_iteration_id,
            item_key=target_item_key or None,
            revision=ctx.revision or None,
        )
        assert_no_reverse_merge(safe_branch, base_ref, source_branch=target_source_branch)

        ctx.progress(
            f"在独立解决分支 {safe_branch} 解决 {target_item_key} 冲突",
            "RESOLVE_STARTED",
            {"resolutionBranch": safe_branch, "targetItemKey": target_item_key},
            phase="RESOLVE_PREPARE",
            progress_percent=10,
        )

        repo = self.git.ensure_repo(ctx.project_key, url, local_path, pump=ctx.pump)
        clean_source_sha = self.git.fetch_sha(repo, target_source_sha, pump=ctx.pump)
        preceding_shas = [
            str(m.get("effectiveSha") or "").strip()
            for _, m in preceding_ordered
            if str(m.get("effectiveSha") or "").strip()
        ]
        preceding_head = self.git.build_preceding_tree_commit(
            repo, base_sha, preceding_shas, pump=ctx.pump
        )

        worktree = self.git.add_worktree(repo, f"rel-resolve-{ctx.id}", clean_source_sha, pump=ctx.pump)
        log_parts: list[str] = [
            f"resolve_branch={safe_branch} clean_source_sha={clean_source_sha}",
            f"preceding_head={preceding_head} preceding_count={len(preceding_shas)}",
        ]
        try:
            self.git.checkout_release_branch(
                worktree,
                "RELEASE_RESOLVE",
                safe_branch,
                clean_source_sha,
                pump=ctx.pump,
                joint_iteration_id=ctx.joint_iteration_id,
                item_key=target_item_key or None,
                revision=ctx.revision or None,
            )
            conflict, active_conflicts = self.git.merge_no_ff_no_commit(
                worktree, preceding_head, pump=ctx.pump
            )
            active_conflicts = _norm_files(active_conflicts)
            conflict_files = active_conflicts or declared_conflicts

            claude_summary = ""
            impact_analysis: dict = {}
            claude_risk = "MEDIUM"
            if conflict:
                log_parts.append(f"reproduced conflict files: {', '.join(conflict_files)}")
                ctx.progress(
                    f"已重现冲突（{len(conflict_files)} 个文件），调用 Claude 进行业务融合",
                    "RESOLVE_AI_STARTED",
                    {"conflictFiles": conflict_files},
                    phase="RESOLVE_AI",
                    progress_percent=35,
                )
                details = self._collect_conflict_details(
                    worktree, conflict_files, clean_source_sha, preceding_head, ctx
                )
                prompt_data = {
                    "projectKey": ctx.project_key,
                    "jointIterationKey": ctx.joint_iteration_key,
                    "revision": ctx.revision or 1,
                    "resolutionBranch": safe_branch,
                    "baseRef": base_ref,
                    "baseSha": base_sha,
                    "targetMember": target_member,
                    "precedingMembers": [m for _, m in preceding_ordered],
                    "conflictFiles": conflict_files,
                    "conflictFilesDetail": details,
                    "highRiskPathPatterns": high_risk_patterns,
                    "decisionHistory": payload.get("decisionHistory") or [],
                }
                prompt = prompts.release_resolve_prompt(prompt_data)
                parsed = self._claude(ctx, prompt, worktree, "release-resolve")
                log_tail_c = redact(str(parsed.get("_log_tail") or ""), ctx.secrets())
                if log_tail_c:
                    log_parts.append(tail(log_tail_c, 3000))
                claude_summary = redact(
                    str(parsed.get("decisionSummary") or parsed.get("summary") or ""),
                    ctx.secrets(),
                )[:2000]
                if isinstance(parsed.get("impactAnalysis"), dict):
                    impact_analysis = parsed["impactAnalysis"]
                claude_risk = str(parsed.get("suggestedRiskLevel") or "MEDIUM").strip().upper()

                markers = _norm_files(self.git.find_conflict_markers(worktree, pump=ctx.pump))
                if markers:
                    raise StageFailure(
                        "AI_MERGE_MARKERS_REMAIN",
                        f"冲突解决后仍残留冲突标记: {', '.join(markers)}",
                        retryable=False,
                        log_tail=redact("\n".join(log_parts), ctx.secrets()),
                        data={"conflictFiles": markers},
                    )
                self.git.stage_all(worktree, pump=ctx.pump)
                unmerged = _norm_files(self.git.unmerged_paths(worktree, pump=ctx.pump))
                if unmerged:
                    raise StageFailure(
                        "AI_MERGE_CONFLICT_UNRESOLVED",
                        f"仍存在未合并路径: {', '.join(unmerged)}",
                        retryable=False,
                        log_tail=redact("\n".join(log_parts), ctx.secrets()),
                        data={"conflictFiles": unmerged},
                    )
                commit_msg = (
                    f"resolve({ctx.joint_iteration_key or 'JI'}): "
                    f"resolve {target_item_key} against r{ctx.revision or 1}"
                )
                resolved_local_sha = self.git.commit(worktree, commit_msg, pump=ctx.pump)
                log_parts.append(f"committed resolution {resolved_local_sha}")
            else:
                if self.git.merge_in_progress(worktree, pump=ctx.pump) or self.git.has_staged_changes(
                    worktree, pump=ctx.pump
                ):
                    commit_msg = (
                        f"resolve({ctx.joint_iteration_key or 'JI'}): "
                        f"merge preceding tree into {target_item_key}"
                    )
                    resolved_local_sha = self.git.commit(worktree, commit_msg, pump=ctx.pump)
                    log_parts.append(f"clean merge committed {resolved_local_sha}")
                else:
                    resolved_local_sha = self.git.head_sha(worktree, pump=ctx.pump)
                    log_parts.append(f"clean merge already contained at {resolved_local_sha}")

            # 统计相对干净 sourceSha 修改的全部文件
            rc_diff, diff_out, _ = self.git._git_rc(
                worktree, "diff", "--name-only", "-z", clean_source_sha, resolved_local_sha,
                pump=ctx.pump,
            )
            modified_files = (
                sorted({normalize_path(p) for p in diff_out.split("\0") if normalize_path(p)})
                if rc_diff == 0 else list(conflict_files)
            )

            # 强制跑通自身及受影响前序任务的 acceptanceTestCommands
            ctx.progress(
                "开始运行本任务及受影响前序任务的验收测试",
                "RESOLVE_TESTS_STARTED",
                phase="RESOLVE_TESTS",
                progress_percent=70,
            )
            conflict_or_mod = set(conflict_files) | set(modified_files)
            test_specs: list[dict] = [target_member]
            for _, pm in preceding_ordered:
                pm_files = set(_norm_files(pm.get("changedFiles")))
                # 若前序成员修改了冲突/本次变更文件，或未声明 changedFiles 无法排除影响，则纳入验收回归
                if not pm_files or (pm_files & conflict_or_mod):
                    test_specs.append(pm)

            test_results: list[dict] = []
            for spec in test_specs:
                res = self._run_acceptance_suite(ctx, worktree, spec, log_parts)
                test_results.append(res)

            all_tests_passed = all(bool(r.get("passed")) for r in test_results)
            hit_high = any(match_path_patterns(p, high_risk_patterns) for p in modified_files)
            suggested_risk = _max_risk(
                "HIGH" if hit_high else "MEDIUM",
                claude_risk if claude_risk in _RISK_RANK else "MEDIUM",
            )

            if not all_tests_passed:
                failed_items = [r["itemKey"] for r in test_results if not r["passed"]]
                summary = f"冲突解决后验收测试未通过（失败项：{', '.join(failed_items)}），已拒绝推送解决分支"
                log_text = redact("\n".join(log_parts), ctx.secrets())
                fail_result = {
                    "resolved": False,
                    "resolutionKey": resolution_key,
                    "resolutionBranch": safe_branch,
                    "resolvedCommitSha": resolved_local_sha,
                    "resolvedAgainstHash": resolved_against_hash,
                    "decisionSummary": claude_summary or summary,
                    "impactAnalysis": impact_analysis,
                    "testResults": test_results,
                    "allTestsPassed": False,
                    "suggestedRiskLevel": suggested_risk,
                    "modifiedFiles": modified_files,
                }
                raise StageFailure(
                    "AI_RESOLVE_TESTS_FAILED",
                    summary,
                    retryable=False,
                    log_tail=tail(log_text, 8000),
                    data=fail_result,
                )

            pushed_sha = self.git.push_protected_branch(
                worktree,
                "RELEASE_RESOLVE",
                safe_branch,
                pump=ctx.pump,
                joint_iteration_id=ctx.joint_iteration_id,
                item_key=target_item_key or None,
                revision=ctx.revision or None,
            )
            log_parts.append(f"pushed {safe_branch} -> {pushed_sha}")
            summary = claude_summary or f"已在 {safe_branch} 解决冲突并跑通全部 {len(test_results)} 个任务验收测试"
            result = {
                "resolved": True,
                "resolutionKey": resolution_key,
                "resolutionBranch": safe_branch,
                "resolvedCommitSha": pushed_sha,
                "resolvedAgainstHash": resolved_against_hash,
                "decisionSummary": summary,
                "impactAnalysis": impact_analysis,
                "testResults": test_results,
                "allTestsPassed": True,
                "suggestedRiskLevel": suggested_risk,
                "modifiedFiles": modified_files,
            }
            log_text = redact("\n".join(log_parts), ctx.secrets())
            return result, summary, tail(log_text, 8000)
        finally:
            self.git.remove_worktree(repo, worktree)

    # -- 3. RELEASE_BUILD_VERIFY（派生只读集成分支、建 MR、构建验证） ------
    def _scan_migration_and_rollback_mode(
        self, worktree: Path, base_sha: str, head_sha: str, ctx
    ) -> tuple[bool, str]:
        rc, out, _ = self.git._git_rc(
            worktree, "diff", "--name-only", "-z", base_sha, head_sha, pump=ctx.pump
        )
        files = [normalize_path(p) for p in out.split("\0") if normalize_path(p)] if rc == 0 else []
        contains_migration = False
        forward_fix_only = False
        for f in files:
            low = f.lower()
            if extract_flyway_migration_version(f) or "db/migration/" in low:
                contains_migration = True
                fp = worktree / f
                if fp.is_file():
                    try:
                        text = fp.read_text(encoding="utf-8", errors="ignore")
                        if _DESTRUCTIVE_DDL_RE.search(text):
                            forward_fix_only = True
                    except OSError:
                        pass
        mode = "FORWARD_FIX_ONLY" if forward_fix_only else "STANDARD_REVERT"
        return contains_migration, mode

    def _build_verify(self, ctx) -> tuple[dict, str, str]:
        payload = ctx.payload
        proj = self._project(ctx)
        url, pid, local_path, preview_tpl = self._repo_context(ctx, proj)
        if not url:
            raise StageFailure("AI_INVALID_INPUT", "repositoryUrl missing", retryable=False)

        base_ref = str(payload.get("baseRef") or "main").strip()
        base_sha = str(payload.get("baseSha") or "").strip()
        integration_branch = str(payload.get("integrationBranch") or "").strip()
        members = payload.get("members")
        if not base_sha or not integration_branch or not isinstance(members, list) or not members:
            raise StageFailure(
                "AI_INVALID_INPUT",
                "baseSha / integrationBranch / members missing",
                retryable=False,
            )

        safe_branch = assert_writable_branch(
            "RELEASE_BUILD_VERIFY",
            integration_branch,
            joint_iteration_id=ctx.joint_iteration_id,
            revision=ctx.revision or None,
        )
        ordered = sorted(
            enumerate([m for m in members if isinstance(m, dict)]),
            key=lambda p: (as_int(p[1].get("mergeOrder"), 10 ** 9), p[0]),
        )

        ctx.progress(
            f"从基线 {_short(base_sha)} 派生只读集成分支 {safe_branch}",
            "BUILD_VERIFY_STARTED",
            {"integrationBranch": safe_branch, "baseSha": base_sha, "memberCount": len(ordered)},
            phase="BUILD_ASSEMBLE",
            progress_percent=15,
        )

        repo = self.git.ensure_repo(ctx.project_key, url, local_path, pump=ctx.pump)
        clean_base_sha = self.git.fetch_sha(repo, base_sha, pump=ctx.pump)
        worktree = self.git.add_worktree(repo, f"rel-build-{ctx.id}", clean_base_sha, pump=ctx.pump)
        log_parts: list[str] = [f"assemble {safe_branch} from base={clean_base_sha}"]
        try:
            self.git.checkout_release_branch(
                worktree,
                "RELEASE_BUILD_VERIFY",
                safe_branch,
                clean_base_sha,
                pump=ctx.pump,
                joint_iteration_id=ctx.joint_iteration_id,
                revision=ctx.revision or None,
            )

            all_member_cmds: list = []
            for _, member in ordered:
                ctx.pump()
                ctx.ensure_not_cancelled()
                item_key = str(member.get("itemKey") or member.get("workItemId") or "")
                eff_raw = str(member.get("effectiveSha") or member.get("sourceSha") or "").strip()
                if not eff_raw:
                    raise StageFailure(
                        "AI_INVALID_INPUT", f"member {item_key} missing effectiveSha", retryable=False
                    )
                eff_sha = self.git.fetch_sha(repo, eff_raw, pump=ctx.pump)
                conflict, conflict_files = self.git.merge_no_ff_no_commit(
                    worktree, eff_sha, pump=ctx.pump
                )
                if conflict:
                    c_files = _norm_files(conflict_files)
                    self.git.merge_abort(worktree, pump=ctx.pump)
                    raise StageFailure(
                        "AI_RELEASE_CONFLICT",
                        f"构建集成分支时成员 {item_key} 发生意外冲突: {', '.join(c_files)}",
                        retryable=False,
                        log_tail=redact("\n".join(log_parts), ctx.secrets()),
                        data={"itemKey": item_key, "conflictFiles": c_files},
                    )
                if self.git.merge_in_progress(worktree, pump=ctx.pump) or self.git.has_staged_changes(
                    worktree, pump=ctx.pump
                ):
                    msg = f"integrate({ctx.joint_iteration_key or 'JI'}): {item_key}@{_short(eff_sha)}"
                    c_sha = self.git.commit(worktree, msg, pump=ctx.pump)
                    log_parts.append(f"merged {item_key}@{_short(eff_sha)} -> {_short(c_sha)}")
                else:
                    log_parts.append(f"member {item_key}@{_short(eff_sha)} already contained")

                for cmd in (member.get("acceptanceTestCommands") or []):
                    if isinstance(cmd, (list, tuple)):
                        cleaned = [str(item) for item in cmd if item is not None and str(item).strip()]
                        if cleaned and cleaned not in all_member_cmds:
                            all_member_cmds.append(cleaned)
                    else:
                        c_str = str(cmd or "").strip()
                        if c_str and c_str not in all_member_cmds:
                            all_member_cmds.append(c_str)

            integration_head_sha = self.git.head_sha(worktree, pump=ctx.pump)
            verified_tree_sha = self.git.tree_sha(worktree, integration_head_sha, pump=ctx.pump)
            contains_migration, rollback_mode = self._scan_migration_and_rollback_mode(
                worktree, clean_base_sha, integration_head_sha, ctx
            )

            pushed_head = self.git.push_protected_branch(
                worktree,
                "RELEASE_BUILD_VERIFY",
                safe_branch,
                pump=ctx.pump,
                joint_iteration_id=ctx.joint_iteration_id,
                revision=ctx.revision or None,
            )
            log_parts.append(f"pushed {safe_branch} head={pushed_head} tree={verified_tree_sha}")

            # 自动创建/更新指向 base_ref 的 MR，并在配置了 GitLab 时等待流水线
            mr_iid = None
            mr_url = None
            pipeline_info: dict = {}
            if as_bool(payload.get("createMergeRequest"), True) and self.cfg.gitlab_dev_token and pid:
                dev_api = gitlab_ops.gitlab_client(self.cfg, self.cfg.gitlab_dev_token)
                mr_title = str(
                    payload.get("mrTitle")
                    or f"{ctx.joint_iteration_key or 'JI'} r{ctx.revision or 1}: 联合集成候选"
                ).strip()
                mr_desc = str(
                    payload.get("mrDescription")
                    or f"Manifest `{payload.get('manifestHash')}`\n"
                    f"Integration Branch: `{safe_branch}`\n"
                    f"Verified Tree: `{verified_tree_sha}`"
                ).strip()
                mr = gitlab_ops.create_or_update_release_mr(
                    ctx, dev_api, pid, safe_branch, base_ref, mr_title, mr_desc
                )
                mr_iid = mr.get("iid")
                mr_url = gitlab_ops.clean_url(str(mr.get("web_url") or "")) or None
                log_parts.append(f"MR !{mr_iid}: {mr_url}")
                if mr_iid is not None:
                    p_status, p_url = gitlab_ops.wait_mr_pipeline(
                        ctx, dev_api, pid, mr_iid, self.cfg.release_timeout_seconds
                    )
                    pipeline_info = {"status": p_status, "url": p_url}
                    if p_status in gitlab_ops.TERMINAL_BAD:
                        raise StageFailure(
                            "AI_RELEASE_PIPELINE_FAILED",
                            f"集成分支 MR !{mr_iid} CI 流水线失败 ({p_status}): {p_url}",
                            retryable=True,
                            log_tail=redact("\n".join(log_parts), ctx.secrets()),
                        )

            # 执行验证命令（从 impactedTestTargets 提取可执行命令 + 成员验收命令）
            raw_targets_raw = payload.get("impactedTestTargets") or []
            raw_targets: list[str] = []
            exec_commands: list = []
            for item in raw_targets_raw:
                if isinstance(item, (list, tuple)):
                    cleaned = [str(x) for x in item if x is not None and str(x).strip()]
                    if cleaned:
                        raw_targets.append(_format_command_display(cleaned))
                        if cleaned not in exec_commands:
                            exec_commands.append(cleaned)
                else:
                    text = str(item or "").strip()
                    if text:
                        raw_targets.append(text)
                        if _looks_like_shell_command(text) and text not in exec_commands:
                            exec_commands.append(text)
            for cmd in all_member_cmds:
                if cmd not in exec_commands:
                    exec_commands.append(cmd)

            cmd_reports: list[dict] = []
            passed = True
            for cmd in exec_commands:
                ctx.pump()
                ctx.ensure_not_cancelled()
                cmd_disp = _format_command_display(cmd)
                ctx.progress(f"执行集成验证命令: {cmd_disp}", "BUILD_VERIFY_TEST")
                rc, out = self._run_shell(ctx, cmd, worktree)
                clean_out = redact(out, ctx.secrets())
                log_parts.append(f"$ {cmd_disp}\n{tail(clean_out, 3000)}\n[exit {rc}]")
                cmd_reports.append({"command": cmd_disp, "exitCode": rc, "passed": rc == 0})
                if rc != 0:
                    passed = False
                    break

            tag_prefix = str(payload.get("artifactTagPrefix") or "rc").strip() or "rc"
            ji_slug = f"ji{ctx.joint_iteration_id}" if ctx.joint_iteration_id not in (None, "") else "ji"
            rev_num = ctx.revision or 1
            artifact_ref: str | None = None
            if passed:
                artifact_ref = f"{tag_prefix}-{ji_slug}-r{rev_num}-{verified_tree_sha[:8]}"
                # 仅当全部验证通过时才为不可变验证快照打 build/* 构建标签
                try:
                    self.git.create_and_push_tag(
                        repo,
                        f"build/{ji_slug}-r{rev_num}-{verified_tree_sha[:8]}",
                        pushed_head,
                        message=f"Verified integration build {artifact_ref} tree={verified_tree_sha}",
                        pump=ctx.pump,
                    )
                except Exception as tag_exc:
                    log_parts.append(f"build tag note: {redact(str(tag_exc), ctx.secrets())}")
            else:
                log_parts.append("build verify failed; skipped build/* tag and artifactRef")

            preview_url = gitlab_ops.render_release_preview(preview_tpl, ctx) or None
            if passed and preview_url and getattr(self.cfg, "wait_preview", False):
                gitlab_ops.wait_preview(ctx, preview_url)

            summary = (
                f"集成构建验证{'通过' if passed else '失败'}：{safe_branch} @ {_short(pushed_head)} "
                f"(tree={_short(verified_tree_sha)})"
            )
            result = {
                "passed": passed,
                "baseSha": clean_base_sha,
                "integrationBranch": safe_branch,
                "integrationHeadSha": pushed_head,
                "verifiedTreeSha": verified_tree_sha,
                "mrIid": mr_iid,
                "mrUrl": mr_url,
                "artifactRef": artifact_ref,
                "previewUrl": preview_url,
                "detectedRollbackMode": rollback_mode,
                "containsDbMigration": contains_migration,
                "validationReport": {
                    "commands": cmd_reports,
                    "impactedTargets": raw_targets,
                    "pipeline": pipeline_info,
                },
                "summary": summary,
            }
            log_text = redact("\n".join(log_parts), ctx.secrets())
            return result, summary, tail(log_text, 8000)
        finally:
            self.git.remove_worktree(repo, worktree)

    # -- 4. RELEASE_PUBLISH（树哈希强断言原子合并、打 Tag、晋升、清理） ---
    def _publish(self, ctx) -> tuple[dict, str, str]:
        payload = ctx.payload
        proj = self._project(ctx)
        url, pid, local_path, _ = self._repo_context(ctx, proj)
        if not url:
            raise StageFailure("AI_INVALID_INPUT", "repositoryUrl missing", retryable=False)

        base_ref = str(payload.get("baseRef") or "main").strip()
        expected_base_sha = str(payload.get("expectedBaseSha") or "").strip()
        integration_branch = str(payload.get("integrationBranch") or "").strip()
        expected_int_head = str(payload.get("expectedIntegrationHeadSha") or "").strip()
        expected_tree_sha = str(payload.get("expectedVerifiedTreeSha") or "").strip()
        merge_strategy = str(payload.get("mergeStrategy") or "NO_FF").strip().upper()
        release_tag = str(payload.get("releaseTag") or "").strip()
        if not all([expected_base_sha, expected_int_head, expected_tree_sha, release_tag]):
            raise StageFailure(
                "AI_INVALID_INPUT",
                "expectedBaseSha / expectedIntegrationHeadSha / expectedVerifiedTreeSha / releaseTag missing",
                retryable=False,
            )

        ctx.progress(
            f"校验基线与树哈希一致性并原子合入 {base_ref}",
            "PUBLISH_STARTED",
            {
                "baseRef": base_ref,
                "expectedBaseSha": expected_base_sha,
                "expectedVerifiedTreeSha": expected_tree_sha,
                "releaseTag": release_tag,
            },
            phase="PUBLISH_ATOMIC_MERGE",
            progress_percent=20,
        )

        repo = self.git.ensure_repo(ctx.project_key, url, local_path, pump=ctx.pump)
        release_commit_sha, verified_tree_sha = self.git.merge_to_base_atomic(
            repo,
            base_ref,
            expected_base_sha,
            expected_int_head,
            expected_tree_sha,
            merge_strategy=merge_strategy,
            commit_message=payload.get("commitMessage"),
            pump=ctx.pump,
        )
        log_parts: list[str] = [
            f"atomic merge into {base_ref} -> commit={release_commit_sha} tree={verified_tree_sha}"
        ]

        self.git.create_and_push_tag(
            repo,
            release_tag,
            release_commit_sha,
            message=f"Release {release_tag} (verifiedTree={verified_tree_sha})",
            pump=ctx.pump,
        )
        log_parts.append(f"pushed tag {release_tag} -> {release_commit_sha}")

        # 关闭关联 MR（集成分支 MR 与单任务旧 MR）
        if self.cfg.gitlab_dev_token and pid:
            dev_api = gitlab_ops.gitlab_client(self.cfg, self.cfg.gitlab_dev_token)
            mr_iid = payload.get("mrIid")
            if mr_iid is not None:
                try:
                    mr_info = gitlab_ops.get_mr(dev_api, pid, mr_iid, ctx)
                    if str(mr_info.get("state") or "").lower() == "opened":
                        gitlab_ops.close_mr(
                            dev_api, pid, mr_iid,
                            note=f"已通过联合迭代原子发布合并（commit={release_commit_sha[:10]}, tag={release_tag}）",
                        )
                except Exception as mr_exc:
                    log_parts.append(f"close integration mr note: {mr_exc}")
            single_iids = payload.get("closeSingleItemMrIids") or []
            if single_iids:
                closed = gitlab_ops.close_superseded_mrs(
                    dev_api, pid, single_iids,
                    note=f"已随联合迭代发布 {release_tag} 合入主干，自动关闭单任务 MR",
                )
                log_parts.append(f"closed single-item MRs: {closed}")

        # 安全清理临时分支（受白名单限制，仅允许删除 integration/ji-*、resolve/ji-*、rollback/ji-*）
        cleanup_targets: list[str] = []
        if integration_branch:
            cleanup_targets.append(integration_branch)
        for b in (payload.get("cleanupBranches") or []):
            text = str(b or "").strip()
            if text and text not in cleanup_targets:
                cleanup_targets.append(text)
        cleaned_branches: list[str] = []
        for branch in cleanup_targets:
            try:
                if self.git.delete_remote_branch(repo, branch, pump=ctx.pump):
                    cleaned_branches.append(branch)
            except BranchProtectionError as bp_exc:
                # 若调用方误传受保护分支，记录警告但不放行删除；若是显式越界保护测试，仍应上抛？
                # 注意：cleanupBranches 来自服务端清单，若传了 main 则立即拦截报错，防止悄然跳过越权指令！
                raise bp_exc
            except Exception as del_exc:
                log_parts.append(f"cleanup branch {branch} failed: {redact(str(del_exc), ctx.secrets())}")

        artifact_ref = str(payload.get("artifactRef") or "").strip()
        promoted_ref = (artifact_ref.replace("rc-", "release-", 1) if artifact_ref.startswith("rc-")
                        else (f"release:{artifact_ref}" if artifact_ref else None))
        summary = (
            f"联合迭代发布成功：{base_ref} <- {_short(release_commit_sha)} "
            f"(tag={release_tag}, tree={_short(verified_tree_sha)})"
        )
        result = {
            "published": True,
            "releaseCommitSha": release_commit_sha,
            "verifiedTreeSha": verified_tree_sha,
            "releaseTag": release_tag,
            "promotedArtifactRef": promoted_ref,
            "cleanedBranches": cleaned_branches,
            "summary": summary,
        }
        log_text = redact("\n".join(log_parts), ctx.secrets())
        return result, summary, tail(log_text, 8000)

    # -- 5. RELEASE_ROLLBACK（制品回切与代码 git revert 整体回滚） --------
    def _rollback(self, ctx) -> tuple[dict, str, str]:
        payload = ctx.payload
        proj = self._project(ctx)
        url, pid, local_path, _ = self._repo_context(ctx, proj)
        if not url:
            raise StageFailure("AI_INVALID_INPUT", "repositoryUrl missing", retryable=False)

        base_ref = str(payload.get("baseRef") or "main").strip()
        release_commit_sha = str(payload.get("releaseCommitSha") or "").strip()
        rollback_mode = str(payload.get("rollbackMode") or "STANDARD_REVERT").strip().upper()
        artifact_only = as_bool(payload.get("artifactOnly"), False)
        rollback_tag = str(payload.get("rollbackTag") or "").strip()
        target_artifact_ref = str(payload.get("targetArtifactRef") or "").strip() or None
        reason = str(payload.get("reason") or "").strip() or None

        if rollback_mode == "FORWARD_FIX_ONLY" and not artifact_only:
            raise StageFailure(
                "FORWARD_FIX_ONLY",
                "当前发布包含不可逆数据库迁移，禁止自动代码回滚，请执行向前修复（或仅回切制品）",
                retryable=False,
            )

        if artifact_only:
            summary = f"已执行仅制品回切：{target_artifact_ref or '(未指定目标制品)'}"
            result = {
                "rolledBack": True,
                "rollbackCommitSha": None,
                "rollbackTag": rollback_tag or None,
                "restoredArtifactRef": target_artifact_ref,
                "summary": summary,
            }
            return result, summary, summary

        if not release_commit_sha:
            raise StageFailure("AI_INVALID_INPUT", "releaseCommitSha missing", retryable=False)

        ji_id = ctx.joint_iteration_id if ctx.joint_iteration_id not in (None, "") else "0"
        rollback_branch = str(
            payload.get("rollbackBranch")
            or f"rollback/ji-{ji_id}/{int(time.time())}"
        ).strip()
        safe_branch = assert_writable_branch(
            "RELEASE_ROLLBACK", rollback_branch, joint_iteration_id=ctx.joint_iteration_id
        )

        ctx.progress(
            f"准备基于 {_short(release_commit_sha)} 生成代码回滚分支 {safe_branch}",
            "ROLLBACK_STARTED",
            {"rollbackBranch": safe_branch, "releaseCommitSha": release_commit_sha},
            phase="ROLLBACK_REVERT",
            progress_percent=25,
        )

        repo = self.git.ensure_repo(ctx.project_key, url, local_path, pump=ctx.pump)
        revert_sha = self.git.revert_commit_on_branch(
            repo,
            base_ref,
            release_commit_sha,
            safe_branch,
            joint_iteration_id=ctx.joint_iteration_id,
            reason=reason,
            pump=ctx.pump,
        )
        log_parts: list[str] = [
            f"reverted {release_commit_sha} on {safe_branch} -> {revert_sha}"
        ]
        final_commit_sha = revert_sha

        # 若配置了 GitLab，创建快速回滚 MR 并自动审批合并到 base_ref
        if self.cfg.gitlab_dev_token and pid:
            dev_api = gitlab_ops.gitlab_client(self.cfg, self.cfg.gitlab_dev_token)
            merge_token = self.cfg.gitlab_approver_token or self.cfg.gitlab_dev_token
            merge_api = gitlab_ops.gitlab_client(self.cfg, merge_token)
            mr = gitlab_ops.create_or_update_release_mr(
                ctx,
                dev_api,
                pid,
                safe_branch,
                base_ref,
                title=f"rollback({ctx.joint_iteration_key or f'JI-{ji_id}'}): 回滚发布提交 {_short(release_commit_sha)}",
                description=f"整体回滚原因: {reason or '人工触发'}\n目标提交: `{release_commit_sha}`",
            )
            iid = mr.get("iid")
            if iid is not None:
                merged_res = gitlab_ops.approve_and_merge(
                    ctx, dev_api, merge_api, pid, iid, wait_pipeline=False
                )
                if merged_res.get("status") == gitlab_ops.STATUS_PIPELINE_PENDING:
                    merged_mr = gitlab_ops.wait_mr_merged(
                        ctx, merge_api, pid, iid, self.cfg.release_timeout_seconds
                    )
                    m_sha = str(merged_mr.get("merge_commit_sha") or "").strip()
                else:
                    m_sha = str(merged_res.get("mergeCommitSha") or "").strip()
                if m_sha:
                    final_commit_sha = m_sha
                log_parts.append(f"fast-track rollback MR !{iid} merged -> {final_commit_sha}")

        if rollback_tag:
            self.git.create_and_push_tag(
                repo,
                rollback_tag,
                final_commit_sha,
                message=f"Rollback {rollback_tag}: revert {release_commit_sha}",
                pump=ctx.pump,
            )
            log_parts.append(f"pushed rollback tag {rollback_tag} -> {final_commit_sha}")

        summary = (
            f"联合迭代整体回滚成功：分支 {safe_branch}，回滚提交 {_short(final_commit_sha)}"
            + (f"，标签 {rollback_tag}" if rollback_tag else "")
        )
        result = {
            "rolledBack": True,
            "rollbackCommitSha": final_commit_sha,
            "rollbackTag": rollback_tag or None,
            "restoredArtifactRef": target_artifact_ref,
            "summary": summary,
        }
        log_text = redact("\n".join(log_parts), ctx.secrets())
        return result, summary, tail(log_text, 8000)
