# SPDX-License-Identifier: MIT
"""联合迭代发布 5 类原子作业处理器、协议客户端、上下文与守护进程端到端测试（真实 bare 仓库）。"""
from __future__ import annotations

import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from steadtrack_ai_executor import gitlab_ops
from steadtrack_ai_executor.context import (
    JobCancelled,
    ReleaseRunContext,
    StageFailure,
    is_release_runs_allowed,
)
from steadtrack_ai_executor.daemon import ExecutorDaemon
from steadtrack_ai_executor.gitops import GitOps
from steadtrack_ai_executor.http_api import ApiError, SteadTrackExecutorApi
from steadtrack_ai_executor.release_stages import ReleaseRunExecutor
from tests.test_core import make_cfg

GIT_BASE = [
    "git",
    "-c", "user.name=test-bot",
    "-c", "user.email=test-bot@example.com",
    "-c", "commit.gpgsign=false",
    "-c", "core.autocrlf=false",
]


class ReleaseBareCase(unittest.TestCase):
    def setUp(self):
        super().setUp()
        env = mock.patch.dict(os.environ, {
            "GIT_CONFIG_COUNT": "1",
            "GIT_CONFIG_KEY_0": "core.autocrlf",
            "GIT_CONFIG_VALUE_0": "false",
            "GIT_TERMINAL_PROMPT": "0",
            "LC_ALL": "C",
            "GIT_CONFIG_NOSYSTEM": "1",
        })
        env.start()
        self.addCleanup(env.stop)
        holder = tempfile.TemporaryDirectory(prefix="steadtrack-release-stage-test-")
        self.addCleanup(holder.cleanup)
        self.tmp = Path(holder.name)
        self.cfg = make_cfg(self.tmp)
        self.cfg.wait_preview = False
        self.cfg.gitlab_dev_token = ""
        self.cfg.gitlab_approver_token = ""
        self.git = GitOps(self.cfg)
        self.bare = self.tmp / "origin.git"
        self._git(self.tmp, ["init", "--bare", "-q", str(self.bare)])
        self.seed = self.tmp / "seed"
        self._git(self.tmp, ["init", "-q", "-b", "main", str(self.seed)])
        self._git(self.seed, ["remote", "add", "origin", str(self.bare)])
        self._write(self.seed, "shared.txt", "header\noriginal\nfooter\n")
        self._write(self.seed, "app.py", "def run():\n    return 'base'\n")
        self._git(self.seed, ["add", "-A"])
        self._git(self.seed, ["commit", "-q", "-m", "init main"])
        self._git(self.seed, ["push", "-q", "origin", "HEAD:refs/heads/main"])
        self.base_sha = self._git(self.seed, ["rev-parse", "HEAD"])

    def _proc(self, args, cwd=None, check=True):
        cmd = list(GIT_BASE)
        if cwd is not None:
            cmd += ["-C", str(cwd)]
        cmd += list(args)
        res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
        if check and res.returncode != 0:
            raise AssertionError(f"git failed: {' '.join(cmd)}\nstdout: {res.stdout}\nstderr: {res.stderr}")
        return res

    def _git(self, cwd, args, check=True):
        return self._proc(args, cwd, check).stdout.strip()

    def _write(self, root, rel, content):
        p = Path(root) / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(content, bytes):
            p.write_bytes(content)
        else:
            p.write_text(str(content), encoding="utf-8")

    def make_branch(self, branch_name: str, files: dict[str, str | bytes], parent: str | None = None) -> str:
        p = parent or self.base_sha
        self._git(self.seed, ["checkout", "-q", "-B", branch_name, p])
        self._git(self.seed, ["reset", "-q", "--hard", p])
        self._git(self.seed, ["clean", "-fdq"])
        for rel, content in files.items():
            self._write(self.seed, rel, content)
        self._git(self.seed, ["add", "-A"])
        self._git(self.seed, ["commit", "-q", "--allow-empty", "-m", f"feat {branch_name}"])
        sha = self._git(self.seed, ["rev-parse", "HEAD"])
        self._git(self.seed, ["push", "-q", "origin", f"HEAD:refs/heads/{branch_name}"])
        return sha

    def origin_head(self, branch: str) -> str | None:
        res = self._proc(["rev-parse", "--verify", f"refs/heads/{branch}"], self.bare, check=False)
        return res.stdout.strip() if res.returncode == 0 else None

    def origin_tag_sha(self, tag: str) -> str | None:
        res = self._proc(["rev-parse", "--verify", f"refs/tags/{tag}^{{commit}}"], self.bare, check=False)
        return res.stdout.strip() if res.returncode == 0 else None

    def show_file(self, rev: str, path: str) -> str:
        return self._git(self.bare, ["show", f"{rev}:{path}"])

    def make_ctx(self, run_type: str, payload: dict, *, run_id: int = 501, ji_id: int = 12, revision: int = 1):
        api = mock.MagicMock()
        api.release_heartbeat.return_value = {"runId": run_id, "cancelRequested": False}
        api.release_event.return_value = {"runId": run_id, "cancelRequested": False}
        run = {
            "id": run_id,
            "runType": run_type,
            "jointIterationId": ji_id,
            "jointIterationKey": f"JI-{ji_id}",
            "revisionId": 100 + revision,
            "revision": revision,
            "projectId": 101,
            "projectKey": "STEADTRACK",
            "attempt": 1,
            "payload": payload,
        }
        return ReleaseRunContext(self.cfg, api, run), api

    def executor(self, api=None) -> ReleaseRunExecutor:
        return ReleaseRunExecutor(
            self.cfg,
            api or mock.MagicMock(),
            {"STEADTRACK": {"repositoryUrl": str(self.bare), "gitlabProjectId": 6}},
        )

    def _repo_dict(self, **over) -> dict:
        d = {
            "repositoryUrl": str(self.bare),
            "gitlabProjectId": "6",
            "workspacePath": None,
            "previewUrlTemplate": None,
        }
        d.update(over)
        return d


class ReleaseLifecycleEndToEndTests(ReleaseBareCase):
    def test_full_pipeline_precheck_resolve_build_publish_and_rollback(self):
        # 成员 1 和成员 2 在 shared.txt 冲突
        sha1 = self.make_branch("agent/STEADTRACK-1", {"shared.txt": "header\nfeat1\nfooter\n", "m1.txt": "1\n"})
        sha2 = self.make_branch("agent/STEADTRACK-2", {"shared.txt": "header\nfeat2\nfooter\n", "m2.txt": "2\n"})

        m1 = {
            "memberId": 1,
            "workItemId": 101,
            "itemKey": "STEADTRACK-1",
            "producerType": "AI",
            "producerRef": "job:11",
            "mergeOrder": 1,
            "sourceBranch": "agent/STEADTRACK-1",
            "sourceSha": sha1,
            "effectiveSha": sha1,
            "changedFiles": ["shared.txt", "m1.txt"],
            "acceptanceTestCommands": ["python -c \"assert 'feat1' in open('shared.txt').read()\""],
            "requirementSpecRef": "实现特性 feat1",
        }
        m2 = {
            "memberId": 2,
            "workItemId": 102,
            "itemKey": "STEADTRACK-2",
            "producerType": "HUMAN",
            "producerRef": "user:7",
            "mergeOrder": 2,
            "sourceBranch": "agent/STEADTRACK-2",
            "sourceSha": sha2,
            "effectiveSha": sha2,
            "changedFiles": ["shared.txt", "m2.txt"],
            "acceptanceTestCommands": ["python -c \"assert 'feat2' in open('shared.txt').read()\""],
            "requirementSpecRef": "实现特性 feat2",
        }

        # 1) RELEASE_PRECHECK r1 -> 侦测到 L1 冲突，未写入任何分支
        pre_ctx, _ = self.make_ctx("RELEASE_PRECHECK", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh-r1",
            "members": [m1, m2],
            "highRiskPathPatterns": ["**/db/migration/**"],
            "mediumRiskPathPatterns": [],
        }, revision=1)
        pre_res, _, _ = self.executor().execute(pre_ctx)
        self.assertFalse(pre_res["passed"])
        self.assertEqual(len(pre_res["l1Conflicts"]), 1)
        self.assertEqual(pre_res["l1Conflicts"][0]["conflictFiles"], ["shared.txt"])
        self.assertEqual(pre_res["suggestedRiskLevel"], "MEDIUM")
        self.assertIsNone(self.origin_head("resolve/ji-12/STEADTRACK-2/r1"))

        # 2) RELEASE_RESOLVE -> 在 resolve/ji-12/STEADTRACK-2/r1 解决冲突并跑通双方验收测试
        captured_prompt: list[str] = []

        def fake_claude(_ctx, prompt, worktree, _label):
            captured_prompt.append(prompt)
            (Path(worktree) / "shared.txt").write_text("header\nfeat1\nfeat2\nfooter\n", encoding="utf-8")
            return {
                "summary": "同时保留 feat1 与 feat2",
                "decisionSummary": "融合双方改动于 shared.txt",
                "impactAnalysis": {"affectedModules": ["shared"]},
                "suggestedRiskLevel": "LOW",  # 故意报 LOW，校验执行器至少保持 MEDIUM 且不降级
                "modifiedFiles": ["shared.txt"],
                "_log_tail": "claude resolved",
            }

        res_ctx, _ = self.make_ctx("RELEASE_RESOLVE", {
            "repo": self._repo_dict(),
            "resolutionKey": "res-1",
            "resolutionBranch": "resolve/ji-12/STEADTRACK-2/r1",
            "baseRef": "main",
            "baseSha": self.base_sha,
            "resolvedAgainstHash": "hash-p1",
            "targetMember": m2,
            "precedingMembers": [m1],
            "conflictFiles": ["shared.txt"],
            "highRiskPathPatterns": [],
        }, revision=1)

        with mock.patch.object(ReleaseRunExecutor, "_claude", side_effect=fake_claude):
            resolve_res, _, _ = self.executor().execute(res_ctx)

        self.assertTrue(resolve_res["resolved"])
        self.assertTrue(resolve_res["allTestsPassed"])
        self.assertEqual(len(resolve_res["testResults"]), 2)
        self.assertTrue(all(t["passed"] for t in resolve_res["testResults"]))
        self.assertEqual(resolve_res["suggestedRiskLevel"], "MEDIUM")
        resolved_sha = resolve_res["resolvedCommitSha"]
        self.assertEqual(self.origin_head("resolve/ji-12/STEADTRACK-2/r1"), resolved_sha)
        # 源分支与 main 绝对未被污染
        self.assertEqual(self.origin_head("agent/STEADTRACK-2"), sha2)
        self.assertEqual(self.origin_head("main"), self.base_sha)
        self.assertIn("实现特性 feat1", captured_prompt[0])
        self.assertIn("实现特性 feat2", captured_prompt[0])

        # 3) r2 再次 RELEASE_PRECHECK -> 零冲突通过
        m2_r2 = dict(m2, effectiveSha=resolved_sha, resolvedAgainstHash="hash-p1")
        pre_r2_ctx, _ = self.make_ctx("RELEASE_PRECHECK", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh-r2",
            "members": [m1, m2_r2],
            "highRiskPathPatterns": [],
            "mediumRiskPathPatterns": [],
        }, revision=2)
        pre_r2_res, _, _ = self.executor().execute(pre_r2_ctx)
        self.assertTrue(pre_r2_res["passed"])
        sim_tree = pre_r2_res["simulatedTreeSha"]
        self.assertIsNotNone(sim_tree)

        # 4) RELEASE_BUILD_VERIFY -> 派生只读 integration/ji-12/r2，自动建 MR，验证 verifiedTreeSha
        self.cfg.gitlab_dev_token = "dev-secret-456"
        self.cfg.gitlab_approver_token = "appr-secret-789"
        fake_gl = mock.MagicMock()
        fake_gl.get.return_value = []
        fake_gl.post.return_value = {"iid": 88, "web_url": "https://gitlab.example.com/steadtrack/-/merge_requests/88"}
        build_ctx, _ = self.make_ctx("RELEASE_BUILD_VERIFY", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh-r2",
            "integrationBranch": "integration/ji-12/r2",
            "createMergeRequest": True,
            "mrTitle": "JI-12 r2",
            "mrDescription": "联合发布 r2",
            "members": [m1, m2_r2],
            "impactedTestTargets": ["shared.txt", "python -c \"assert 'feat1' in open('shared.txt').read() and 'feat2' in open('shared.txt').read()\""],
            "artifactTagPrefix": "rc",
        }, revision=2)

        with mock.patch.object(gitlab_ops, "gitlab_client", return_value=fake_gl), \
                mock.patch.object(gitlab_ops, "wait_mr_pipeline", return_value=("success", "https://gl.example.com/p/1")):
            build_res, _, _ = self.executor().execute(build_ctx)

        self.assertTrue(build_res["passed"])
        self.assertEqual(build_res["integrationBranch"], "integration/ji-12/r2")
        self.assertEqual(build_res["verifiedTreeSha"], sim_tree)
        self.assertEqual(build_res["mrIid"], 88)
        self.assertTrue(build_res["artifactRef"].startswith("rc-ji12-r2-"))
        self.assertEqual(build_res["detectedRollbackMode"], "STANDARD_REVERT")
        self.assertFalse(build_res["containsDbMigration"])
        self.assertEqual(self.origin_head("integration/ji-12/r2"), build_res["integrationHeadSha"])

        # 5) RELEASE_PUBLISH -> 树哈希强断言原子合并到 main，打 release/JI-12-r2 tag，清理临时分支
        fake_gl_pub = mock.MagicMock()
        fake_gl_pub.get.return_value = {"state": "opened"}
        pub_ctx, _ = self.make_ctx("RELEASE_PUBLISH", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "expectedBaseSha": self.base_sha,
            "integrationBranch": "integration/ji-12/r2",
            "expectedIntegrationHeadSha": build_res["integrationHeadSha"],
            "expectedVerifiedTreeSha": build_res["verifiedTreeSha"],
            "mrIid": 88,
            "mergeStrategy": "NO_FF",
            "releaseTag": "release/JI-12-r2",
            "artifactRef": build_res["artifactRef"],
            "cleanupBranches": ["resolve/ji-12/STEADTRACK-2/r1"],
            "closeSingleItemMrIids": [11, 12],
        }, revision=2)
        with mock.patch.object(gitlab_ops, "gitlab_client", return_value=fake_gl_pub):
            pub_res, _, _ = self.executor().execute(pub_ctx)

        self.assertTrue(pub_res["published"])
        rel_commit = pub_res["releaseCommitSha"]
        self.assertEqual(pub_res["verifiedTreeSha"], build_res["verifiedTreeSha"])
        self.assertEqual(self.origin_head("main"), rel_commit)
        self.assertEqual(self.origin_tag_sha("release/JI-12-r2"), rel_commit)
        self.assertIsNone(self.origin_head("integration/ji-12/r2"))
        self.assertIsNone(self.origin_head("resolve/ji-12/STEADTRACK-2/r1"))
        self.assertIn("feat2", self.show_file(rel_commit, "shared.txt"))

        # 6) RELEASE_ROLLBACK -> git revert -m 1 推送 rollback/ji-12/<ts>，建快速 MR 合并并打 rollback/JI-12 tag
        fake_gl_rb = mock.MagicMock()
        fake_gl_rb.get.return_value = []
        fake_gl_rb.post.return_value = {"iid": 99, "web_url": "https://gl.example.com/mr/99"}
        rb_ctx, _ = self.make_ctx("RELEASE_ROLLBACK", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "releaseCommitSha": rel_commit,
            "originalMergeStrategy": "NO_FF",
            "rollbackMode": "STANDARD_REVERT",
            "artifactOnly": False,
            "rollbackBranch": "rollback/ji-12/1735360100",
            "rollbackTag": "rollback/JI-12",
            "targetArtifactRef": "release:prev-stable",
            "reason": "线上回归",
        }, revision=2)
        def fake_approve_and_merge(_ctx, _dev_api, _merge_api, _pid, _iid, wait_pipeline=False):
            self._git(self.seed, ["fetch", "-q", "origin"])
            rb_sha = self.origin_head("rollback/ji-12/1735360100")
            self._git(self.seed, ["checkout", "-q", "main"])
            self._git(self.seed, ["reset", "-q", "--hard", self.origin_head("main")])
            self._git(self.seed, ["merge", "--no-ff", "-m", "merge rollback", rb_sha])
            m_sha = self._git(self.seed, ["rev-parse", "HEAD"])
            self._git(self.seed, ["push", "-q", "origin", "HEAD:refs/heads/main"])
            return {"status": "MERGED", "mergeCommitSha": m_sha}

        with mock.patch.object(gitlab_ops, "gitlab_client", return_value=fake_gl_rb), \
                mock.patch.object(gitlab_ops, "approve_and_merge", side_effect=fake_approve_and_merge):
            rb_res, _, _ = self.executor().execute(rb_ctx)

        self.assertTrue(rb_res["rolledBack"])
        self.assertEqual(rb_res["rollbackTag"], "rollback/JI-12")
        self.assertEqual(rb_res["restoredArtifactRef"], "release:prev-stable")
        self.assertEqual(rb_res["rollbackCommitSha"], self.origin_head("main"))
        self.assertEqual(self.origin_tag_sha("rollback/JI-12"), rb_res["rollbackCommitSha"])
        rb_branch_head = self.origin_head("rollback/ji-12/1735360100")
        self.assertIsNotNone(rb_branch_head)
        # 回滚分支与主干上 shared.txt 均已恢复为初始值
        self.assertEqual(self.show_file(rb_branch_head, "shared.txt"), "header\noriginal\nfooter")
        self.assertEqual(self.show_file(self.origin_head("main"), "shared.txt"), "header\noriginal\nfooter")


class ReleaseEdgeAndProtectionTests(ReleaseBareCase):
    def test_resolve_blocks_push_when_acceptance_tests_fail(self):
        sha1 = self.make_branch("agent/STEADTRACK-1", {"shared.txt": "header\nfeat1\nfooter\n"})
        sha2 = self.make_branch("agent/STEADTRACK-2", {"shared.txt": "header\nfeat2\nfooter\n"})
        m1 = {
            "memberId": 1, "workItemId": 101, "itemKey": "STEADTRACK-1", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-1", "sourceSha": sha1, "effectiveSha": sha1,
            "changedFiles": ["shared.txt"],
            "acceptanceTestCommands": ["python -c \"raise SystemExit(1)\""],
        }
        m2 = {
            "memberId": 2, "workItemId": 102, "itemKey": "STEADTRACK-2", "producerType": "AI",
            "mergeOrder": 2, "sourceBranch": "agent/STEADTRACK-2", "sourceSha": sha2, "effectiveSha": sha2,
            "changedFiles": ["shared.txt"],
            "acceptanceTestCommands": ["python -c \"print('ok')\""],
        }

        def fake_claude(_ctx, _prompt, worktree, _label):
            (Path(worktree) / "shared.txt").write_text("header\nfeat1\nfeat2\nfooter\n", encoding="utf-8")
            return {"summary": "resolved"}

        ctx, _ = self.make_ctx("RELEASE_RESOLVE", {
            "repo": self._repo_dict(),
            "resolutionKey": "res-fail",
            "resolutionBranch": "resolve/ji-12/STEADTRACK-2/r1",
            "baseRef": "main",
            "baseSha": self.base_sha,
            "resolvedAgainstHash": "h1",
            "targetMember": m2,
            "precedingMembers": [m1],
            "conflictFiles": ["shared.txt"],
        }, revision=1)

        with mock.patch.object(ReleaseRunExecutor, "_claude", side_effect=fake_claude):
            with self.assertRaises(StageFailure) as cm:
                self.executor().execute(ctx)
        self.assertEqual(cm.exception.code, "AI_RESOLVE_TESTS_FAILED")
        self.assertFalse(cm.exception.retryable)
        self.assertFalse(cm.exception.data["allTestsPassed"])
        # 测试失败绝不能把解决分支推到远端
        self.assertIsNone(self.origin_head("resolve/ji-12/STEADTRACK-2/r1"))

    def test_resolve_rejects_remaining_conflict_markers(self):
        sha1 = self.make_branch("agent/STEADTRACK-1", {"shared.txt": "header\nfeat1\nfooter\n"})
        sha2 = self.make_branch("agent/STEADTRACK-2", {"shared.txt": "header\nfeat2\nfooter\n"})
        m1 = {
            "memberId": 1, "workItemId": 101, "itemKey": "STEADTRACK-1", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-1", "sourceSha": sha1, "effectiveSha": sha1,
        }
        m2 = {
            "memberId": 2, "workItemId": 102, "itemKey": "STEADTRACK-2", "producerType": "AI",
            "mergeOrder": 2, "sourceBranch": "agent/STEADTRACK-2", "sourceSha": sha2, "effectiveSha": sha2,
        }

        ctx, _ = self.make_ctx("RELEASE_RESOLVE", {
            "repo": self._repo_dict(),
            "resolutionKey": "res-markers",
            "resolutionBranch": "resolve/ji-12/STEADTRACK-2/r1",
            "baseRef": "main",
            "baseSha": self.base_sha,
            "resolvedAgainstHash": "h1",
            "targetMember": m2,
            "precedingMembers": [m1],
            "conflictFiles": ["shared.txt"],
        }, revision=1)

        # Claude 未清除冲突标记
        with mock.patch.object(ReleaseRunExecutor, "_claude", return_value={"summary": "oops"}):
            with self.assertRaises(StageFailure) as cm:
                self.executor().execute(ctx)
        self.assertEqual(cm.exception.code, "AI_MERGE_MARKERS_REMAIN")
        self.assertFalse(cm.exception.retryable)
        self.assertIsNone(self.origin_head("resolve/ji-12/STEADTRACK-2/r1"))

    def test_branch_protection_errors_are_mapped_to_non_retryable_branch_protected(self):
        sha1 = self.make_branch("agent/STEADTRACK-1", {"a.txt": "a\n"})
        m1 = {
            "memberId": 1, "workItemId": 101, "itemKey": "STEADTRACK-1", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-1", "sourceSha": sha1, "effectiveSha": sha1,
        }
        # 1) RESOLVE 企图写入 sourceBranch agent/STEADTRACK-1
        ctx_r, _ = self.make_ctx("RELEASE_RESOLVE", {
            "repo": self._repo_dict(),
            "resolutionKey": "r",
            "resolutionBranch": "agent/STEADTRACK-1",
            "baseRef": "main",
            "baseSha": self.base_sha,
            "resolvedAgainstHash": "h",
            "targetMember": m1,
            "precedingMembers": [],
            "conflictFiles": ["a.txt"],
        }, revision=1)
        with self.assertRaises(StageFailure) as cm1:
            self.executor().execute(ctx_r)
        self.assertEqual(cm1.exception.code, "BRANCH_PROTECTED")
        self.assertFalse(cm1.exception.retryable)

        # 2) BUILD_VERIFY 企图写入 main
        ctx_b, _ = self.make_ctx("RELEASE_BUILD_VERIFY", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh",
            "integrationBranch": "main",
            "members": [m1],
        }, revision=1)
        with self.assertRaises(StageFailure) as cm2:
            self.executor().execute(ctx_b)
        self.assertEqual(cm2.exception.code, "BRANCH_PROTECTED")
        self.assertFalse(cm2.exception.retryable)

    def test_build_verify_detects_destructive_ddl_as_forward_fix_only_and_blocks_rollback(self):
        sha1 = self.make_branch("agent/STEADTRACK-60", {
            "backend/src/main/resources/db/migration/V35__drop_old.sql": "DROP TABLE legacy_tmp;\n",
        })
        m1 = {
            "memberId": 60, "workItemId": 600, "itemKey": "STEADTRACK-60", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-60", "sourceSha": sha1, "effectiveSha": sha1,
        }
        b_ctx, _ = self.make_ctx("RELEASE_BUILD_VERIFY", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh-ddl",
            "integrationBranch": "integration/ji-12/r1",
            "createMergeRequest": False,
            "members": [m1],
        }, revision=1)
        b_res, _, _ = self.executor().execute(b_ctx)
        self.assertTrue(b_res["containsDbMigration"])
        self.assertEqual(b_res["detectedRollbackMode"], "FORWARD_FIX_ONLY")

        # FORWARD_FIX_ONLY 非仅制品回切必须拒绝代码回滚
        rb_ctx, _ = self.make_ctx("RELEASE_ROLLBACK", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "releaseCommitSha": b_res["integrationHeadSha"],
            "originalMergeStrategy": "NO_FF",
            "rollbackMode": "FORWARD_FIX_ONLY",
            "artifactOnly": False,
            "rollbackBranch": "rollback/ji-12/1735360200",
            "rollbackTag": "rollback/JI-12",
        }, revision=1)
        with self.assertRaises(StageFailure) as cm:
            self.executor().execute(rb_ctx)
        self.assertEqual(cm.exception.code, "FORWARD_FIX_ONLY")
        self.assertFalse(cm.exception.retryable)

        # artifactOnly=True 允许回切制品
        rb_art_ctx, _ = self.make_ctx("RELEASE_ROLLBACK", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "releaseCommitSha": b_res["integrationHeadSha"],
            "originalMergeStrategy": "NO_FF",
            "rollbackMode": "FORWARD_FIX_ONLY",
            "artifactOnly": True,
            "rollbackTag": "rollback/JI-12",
            "targetArtifactRef": "release:rc-old",
        }, revision=1)
        art_res, _, _ = self.executor().execute(rb_art_ctx)
        self.assertTrue(art_res["rolledBack"])
        self.assertIsNone(art_res["rollbackCommitSha"])
        self.assertEqual(art_res["restoredArtifactRef"], "release:rc-old")

    def test_publish_squash_and_drift_failure_mapping(self):
        sha1 = self.make_branch("agent/STEADTRACK-70", {"sq.txt": "squash\n"})
        m1 = {
            "memberId": 70, "workItemId": 700, "itemKey": "STEADTRACK-70", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-70", "sourceSha": sha1, "effectiveSha": sha1,
        }
        b_ctx, _ = self.make_ctx("RELEASE_BUILD_VERIFY", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh-sq",
            "integrationBranch": "integration/ji-12/r1",
            "createMergeRequest": False,
            "members": [m1],
        }, revision=1)
        b_res, _, _ = self.executor().execute(b_ctx)

        # 树哈希不匹配 -> 映射为 TREE_SHA_MISMATCH
        p_bad_tree, _ = self.make_ctx("RELEASE_PUBLISH", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "expectedBaseSha": self.base_sha,
            "integrationBranch": "integration/ji-12/r1",
            "expectedIntegrationHeadSha": b_res["integrationHeadSha"],
            "expectedVerifiedTreeSha": "f" * 40,
            "mergeStrategy": "SQUASH",
            "releaseTag": "release/JI-12-r1",
        }, revision=1)
        with self.assertRaises(StageFailure) as cm:
            self.executor().execute(p_bad_tree)
        self.assertEqual(cm.exception.code, "TREE_SHA_MISMATCH")
        self.assertFalse(cm.exception.retryable)

        # 正确 SQUASH 发布成功，且仅产生单亲提交，随后可用单亲 git revert 回滚
        p_ok, _ = self.make_ctx("RELEASE_PUBLISH", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "expectedBaseSha": self.base_sha,
            "integrationBranch": "integration/ji-12/r1",
            "expectedIntegrationHeadSha": b_res["integrationHeadSha"],
            "expectedVerifiedTreeSha": b_res["verifiedTreeSha"],
            "mergeStrategy": "SQUASH",
            "releaseTag": "release/JI-12-r1",
            "artifactRef": b_res["artifactRef"],
        }, revision=1)
        pub_res, _, _ = self.executor().execute(p_ok)
        self.assertTrue(pub_res["published"])
        rel_sha = pub_res["releaseCommitSha"]
        parents = self._git(self.bare, ["rev-list", "--parents", "-n", "1", rel_sha]).split()[1:]
        self.assertEqual(len(parents), 1)
        self.assertEqual(pub_res["promotedArtifactRef"], "release-" + b_res["artifactRef"][3:])

        # 单亲 SQUASH 提交回滚
        rb_ctx, _ = self.make_ctx("RELEASE_ROLLBACK", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "releaseCommitSha": rel_sha,
            "originalMergeStrategy": "SQUASH",
            "rollbackMode": "STANDARD_REVERT",
            "artifactOnly": False,
            "rollbackBranch": "rollback/ji-12/1735360300",
            "rollbackTag": "rollback/JI-12-sq",
        }, revision=1)
        rb_res, _, _ = self.executor().execute(rb_ctx)
        self.assertTrue(rb_res["rolledBack"])
        rb_head = self.origin_head("rollback/ji-12/1735360300")
        ls = self._git(self.bare, ["ls-tree", "-r", "--name-only", rb_head])
        self.assertNotIn("sq.txt", ls.splitlines())


class ReleaseProtocolAndDaemonTests(unittest.TestCase):
    def test_http_api_release_endpoints_match_contract(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = SteadTrackExecutorApi(cfg)
            api.api.request = mock.MagicMock(return_value={"code": 0, "data": {"id": 501}})

            api.release_claim()
            m, p = api.api.request.call_args[0][:2]
            self.assertEqual((m, p), ("POST", "/release/executor/runs/claim"))
            self.assertIn("RELEASE_PRECHECK", api.api.request.call_args.kwargs["body"]["supportedRunTypes"])

            api.release_heartbeat(501, phase="PRECHECK", progress_percent=50, message="halfway")
            self.assertEqual(api.api.request.call_args[0][:2], ("POST", "/release/executor/runs/501/heartbeat"))
            self.assertEqual(api.api.request.call_args.kwargs["body"], {
                "phase": "PRECHECK", "progressPercent": 50, "message": "halfway",
            })

            api.release_event(501, "PRECHECK_STEP", "msg", {"k": 1}, seq=2)
            self.assertEqual(api.api.request.call_args[0][:2], ("POST", "/release/executor/runs/501/events"))
            self.assertEqual(api.api.request.call_args.kwargs["body"]["seq"], 2)

            api.release_complete(501, "run-501-attempt-1", {"passed": True}, "ok", "tail")
            self.assertEqual(api.api.request.call_args[0][:2], ("POST", "/release/executor/runs/501/complete"))
            self.assertEqual(api.api.request.call_args.kwargs["body"]["attemptKey"], "run-501-attempt-1")

            api.release_fail(501, "run-501-attempt-1", "BRANCH_PROTECTED", "bad", "tail", retryable=False, result={"x": 1})
            self.assertEqual(api.api.request.call_args[0][:2], ("POST", "/release/executor/runs/501/fail"))
            fbody = api.api.request.call_args.kwargs["body"]
            self.assertFalse(fbody["retryable"])
            self.assertEqual(fbody["attemptKey"], "run-501-attempt-1")
            self.assertEqual(fbody["errorCode"], "BRANCH_PROTECTED")
            self.assertEqual(fbody["result"], {"x": 1})

    def test_allow_release_runs_and_legacy_allow_merge_runs_compatibility(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            self.assertTrue(is_release_runs_allowed(cfg))

            cfg.runtime_config = {"allowMergeRuns": False}
            self.assertFalse(is_release_runs_allowed(cfg))

            # 新键 allowReleaseRuns 优先级高于旧键 allowMergeRuns
            cfg.runtime_config = {"allowReleaseRuns": True, "allowMergeRuns": False}
            self.assertTrue(is_release_runs_allowed(cfg))

            cfg.runtime_config = {"allowReleaseRuns": False}
            api = mock.MagicMock()
            daemon = ExecutorDaemon(cfg, {}, api=api)
            self.assertIsNone(daemon._claim_release_run())
            api.release_claim.assert_not_called()

            # releaseRunsEnabled=False 与 mergeRunsEnabled=False 均阻止领取
            cfg.runtime_config = {"releaseRunsEnabled": False}
            self.assertFalse(is_release_runs_allowed(cfg))
            self.assertIsNone(daemon._claim_release_run())
            api.release_claim.assert_not_called()

            # apply_remote_config 热加载 desiredConfig.allowReleaseRuns=False
            cfg.runtime_config = {}
            changed = cfg.apply_remote_config({
                "configVersion": 5,
                "configEtag": '"node-1-v5"',
                "desiredConfig": {
                    "allowReleaseRuns": False,
                    "runtimeConfig": {"releaseRunsEnabled": True},
                },
            })
            self.assertTrue(changed)
            self.assertFalse(cfg.allow_release_runs)
            self.assertFalse(is_release_runs_allowed(cfg))
            self.assertIsNone(daemon._claim_release_run())
            api.release_claim.assert_not_called()

    def test_release_context_redacts_secrets_and_cancels_on_409(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.release_event.return_value = {"cancelRequested": False}
            api.release_heartbeat.side_effect = ApiError(409, "POST", "/release/executor/runs/9/heartbeat", "lost")
            ctx = ReleaseRunContext(cfg, api, {
                "id": 9, "runType": "RELEASE_PRECHECK", "jointIterationId": 2,
                "revision": 1, "attempt": 3, "payload": {},
            })
            self.assertEqual(ctx.attempt_key, "run-9-attempt-3")
            ctx.progress("leaked exec-secret-123 and dev-secret-456", "PRECHECK_STEP", {"tok": "appr-secret-789"})
            msg_sent = api.release_event.call_args[0][2]
            data_sent = api.release_event.call_args[0][3]
            self.assertNotIn("exec-secret-123", msg_sent)
            self.assertNotIn("dev-secret-456", msg_sent)
            self.assertNotIn("appr-secret-789", str(data_sent))

            with self.assertRaises(JobCancelled):
                ctx.pump(force_heartbeat=True)
            self.assertTrue(ctx.cancel_requested)

    def test_daemon_handles_release_run_once_and_forwards_attempt_key(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.heartbeat.return_value = {"cancelJobIds": []}
            api.claim.return_value = None
            api.release_claim.return_value = {
                "id": 505,
                "runType": "RELEASE_PRECHECK",
                "jointIterationId": 12,
                "jointIterationKey": "JI-12",
                "revision": 3,
                "projectKey": "STEADTRACK",
                "attempt": 2,
                "payload": {},
            }
            api.release_heartbeat.return_value = {"cancelRequested": False}
            api.release_event.return_value = {"cancelRequested": False}
            api.release_complete.return_value = {"status": "SUCCEEDED", "idempotentReplay": False}

            daemon = ExecutorDaemon(cfg, {}, api=api)
            daemon.release_executor.execute = mock.MagicMock(
                return_value=({"passed": True}, "precheck ok", "log")
            )
            rc = daemon.run(once=True)
            self.assertEqual(rc, 0)
            api.release_complete.assert_called_once_with(
                505, "run-505-attempt-2", {"passed": True}, "precheck ok", "log",
            )

    def test_release_daemon_routes_non_retryable_branch_protected_to_fail(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.heartbeat.return_value = {"cancelJobIds": []}
            api.claim.return_value = None
            api.release_claim.return_value = {
                "id": 506,
                "runType": "RELEASE_PRECHECK",
                "jointIterationId": 12,
                "revision": 1,
                "projectKey": "STEADTRACK",
                "attempt": 1,
                "payload": {},
            }
            api.release_heartbeat.return_value = {"cancelRequested": False}
            api.release_event.return_value = {"cancelRequested": False}
            daemon = ExecutorDaemon(cfg, {}, api=api)
            daemon.release_executor.execute = mock.MagicMock(
                side_effect=StageFailure("BRANCH_PROTECTED", "secret exec-secret-123", retryable=False)
            )
            daemon.run(once=True)
            api.release_fail.assert_called_once()
            args, kwargs = api.release_fail.call_args
            self.assertEqual(args[0], 506)
            self.assertEqual(args[1], "run-506-attempt-1")
            self.assertEqual(args[2], "BRANCH_PROTECTED")
            self.assertNotIn("exec-secret-123", args[3])
            self.assertFalse(kwargs["retryable"])

    def test_ca_bundle_propagated_to_release_gitlab_and_gitops(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            bundle = tmp / "ca.pem"
            bundle.write_text("dummy", encoding="utf-8")
            cfg = make_cfg(tmp)
            cfg.tls_verify = True
            cfg.git_ssl_verify = True
            cfg.ca_bundle = bundle
            ex = ReleaseRunExecutor(cfg, mock.MagicMock(), {})
            git_env = ex.git._auth_env("https://gitlab.example.com/a/b.git")
            self.assertEqual(git_env.get("GIT_SSL_CAINFO"), str(bundle))
            with mock.patch("steadtrack_ai_executor.http_api.build_ssl_context") as build_ssl:
                gitlab_ops.gitlab_client(cfg, cfg.gitlab_dev_token)
                SteadTrackExecutorApi(cfg)
                self.assertEqual(build_ssl.call_args_list, [mock.call(True, bundle), mock.call(True, bundle)])


class ReleaseCommandInjectionAndBuildTagSecurityTests(ReleaseBareCase):
    def test_run_shell_rejects_injection_and_never_uses_shell_true(self):
        ex = self.executor()
        ctx, _ = self.make_ctx("RELEASE_RESOLVE", {})
        dangerous_cmds = [
            "pytest; rm -rf /",
            "pytest && curl evil.example.com",
            "pytest || id",
            "pytest | tee out.log",
            "pytest > /tmp/pwned",
            "pytest < /etc/passwd",
            "python $(whoami)",
            "python `id`",
            "pytest\nrm -rf /",
            "pytest & calc",
        ]
        for bad in dangerous_cmds:
            with self.subTest(bad=bad):
                with mock.patch("steadtrack_ai_executor.release_stages.subprocess.Popen") as popen_mock:
                    rc, out = ex._run_shell(ctx, bad, self.tmp)
                self.assertNotEqual(rc, 0)
                self.assertIn("security-blocked", out)
                popen_mock.assert_not_called()

        # 验证合法带参字符串与 list 形式均以 shell=False 正常执行
        real_popen = subprocess.Popen
        seen_shell_flags: list[bool] = []

        def spy_popen(*args, **kwargs):
            seen_shell_flags.append(bool(kwargs.get("shell", False)))
            return real_popen(*args, **kwargs)

        with mock.patch("steadtrack_ai_executor.release_stages.subprocess.Popen", side_effect=spy_popen):
            rc1, out1 = ex._run_shell(ctx, 'python -c "print(\'safe-ok\')"', self.tmp)
            rc2, out2 = ex._run_shell(ctx, ["python", "-c", "print('list-ok')"], self.tmp)
        self.assertEqual(rc1, 0)
        self.assertIn("safe-ok", out1)
        self.assertEqual(rc2, 0)
        self.assertIn("list-ok", out2)
        self.assertEqual(seen_shell_flags, [False, False])

    def test_build_verify_failed_tests_does_not_create_build_tag(self):
        sha1 = self.make_branch("agent/STEADTRACK-81", {"f81.txt": "x\n"})
        m1 = {
            "memberId": 81, "workItemId": 810, "itemKey": "STEADTRACK-81", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-81", "sourceSha": sha1, "effectiveSha": sha1,
            "acceptanceTestCommands": ["python -c \"raise SystemExit(2)\""],
        }
        b_ctx, _ = self.make_ctx("RELEASE_BUILD_VERIFY", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh-fail-tag",
            "integrationBranch": "integration/ji-12/r1",
            "createMergeRequest": False,
            "members": [m1],
        }, revision=1)
        b_res, _, _ = self.executor().execute(b_ctx)
        self.assertFalse(b_res["passed"])
        self.assertIsNone(b_res["artifactRef"])
        tags = self._git(self.bare, ["for-each-ref", "refs/tags/build/"])
        self.assertEqual(tags, "")

        # 注入测试命令同样阻断构建通过，且不生成 build/* 标签
        b_inj_ctx, _ = self.make_ctx("RELEASE_BUILD_VERIFY", {
            "repo": self._repo_dict(),
            "baseRef": "main",
            "baseSha": self.base_sha,
            "manifestHash": "mh-inj-tag",
            "integrationBranch": "integration/ji-12/r2",
            "createMergeRequest": False,
            "members": [dict(m1, acceptanceTestCommands=[])],
            "impactedTestTargets": ["pytest; rm -rf /"],
        }, revision=2)
        b_inj_res, _, _ = self.executor().execute(b_inj_ctx)
        self.assertFalse(b_inj_res["passed"])
        self.assertIsNone(b_inj_res["artifactRef"])
        tags_after = self._git(self.bare, ["for-each-ref", "refs/tags/build/"])
        self.assertEqual(tags_after, "")


if __name__ == "__main__":
    unittest.main()
