# SPDX-License-Identifier: MIT
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from steadtrack_ai_executor import gitlab_ops, prompts, stages
from steadtrack_ai_executor.context import JobCancelled, JobContext, StageFailure
from steadtrack_ai_executor.daemon import ExecutorDaemon
from steadtrack_ai_executor.gitops import GitError, GitOps
from steadtrack_ai_executor.stages import Executor
from tests.test_core import make_cfg

START_SHA = "1" * 40
NEW_SHA = "a" * 40
BASE_SHA = "0" * 40

GIT_BASE = [
    "git",
    "-c", "user.name=test-bot",
    "-c", "user.email=test-bot@example.com",
    "-c", "commit.gpgsign=false",
    "-c", "core.autocrlf=false",
]


def release_ctx(cfg, **payload):
    base = {"branch": "agent/STEADTRACK-9", "baseBranch": "main",
            "itemKey": "STEADTRACK-9", "itemTitle": "demo",
            "releaseRequireApproval": True, "mergeApproved": False}
    base.update(payload)
    api = mock.MagicMock()
    api.heartbeat.return_value = {"cancelJobIds": []}
    api.event.return_value = {"cancelRequested": False}
    return JobContext(cfg, api, {"id": 21, "stage": "RELEASE", "projectKey": "STEADTRACK",
                                 "itemKey": "STEADTRACK-9", "payload": base})


class ReleaseTests(unittest.TestCase):
    def test_execute_rejects_deprecated_release_stage(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = Executor(cfg, mock.MagicMock(), {"STEADTRACK": {"gitlabProjectId": 6}})
            ctx = release_ctx(cfg, mergeApproved=True, autoMerge=True)
            with mock.patch.object(gitlab_ops, "find_or_create_mr") as find_mr, \
                    mock.patch.object(gitlab_ops, "approve_and_merge") as approve_merge:
                with self.assertRaises(StageFailure) as cm:
                    ex.execute(ctx)
            self.assertEqual(cm.exception.code, "RELEASE_STAGE_DEPRECATED")
            self.assertEqual(
                cm.exception.message,
                "单任务直通合并 main 路径已下线，请通过联合迭代发布内核执行发布",
            )
            self.assertFalse(cm.exception.retryable)
            find_mr.assert_not_called()
            approve_merge.assert_not_called()

    def test_direct_release_call_raises_non_retryable_deprecated(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = Executor(cfg, mock.MagicMock(), {"STEADTRACK": {"gitlabProjectId": 6}})
            ctx = release_ctx(cfg, releaseRequireApproval=False, autoMerge=True)
            with mock.patch.object(gitlab_ops, "gitlab_client") as gl_client:
                with self.assertRaises(StageFailure) as cm:
                    ex.release(ctx)
            self.assertEqual(cm.exception.code, "RELEASE_STAGE_DEPRECATED")
            self.assertFalse(cm.exception.retryable)
            gl_client.assert_not_called()


class CodingStageTests(unittest.TestCase):
    def _executor_with_mocks(self, cfg):
        ex = Executor(cfg, mock.MagicMock(), {"STEADTRACK": {"gitlabProjectId": 6}})
        ex.git = mock.MagicMock()
        ex.git.remove_worktree = mock.MagicMock()
        ex._prepare_worktree = mock.MagicMock(
            return_value=(Path("/repo"), Path("/wt"), START_SHA, False))
        return ex

    def _ctx(self, cfg, **extra_payload):
        api = mock.MagicMock()
        api.heartbeat.return_value = {"cancelJobIds": []}
        api.event.return_value = {"cancelRequested": False}
        payload = {"branch": "agent/STEADTRACK-31", "baseBranch": "main"}
        payload.update(extra_payload)
        return JobContext(cfg, api, {"id": 31, "stage": "CODING", "projectKey": "STEADTRACK",
                                     "itemKey": "STEADTRACK-31", "payload": payload})

    def test_coding_no_changes(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor_with_mocks(cfg)
            ex._claude = mock.MagicMock(return_value={"summary": "nothing to do", "_log_tail": "log"})
            ex.git.changed_files.return_value = []
            ex.git.head_sha.return_value = START_SHA
            result, summary, _ = ex.coding(self._ctx(cfg))
            self.assertTrue(result["noChanges"])
            self.assertFalse(result["changed"])
            self.assertEqual(summary, "nothing to do")
            self.assertEqual(result["sourceBranch"], "agent/STEADTRACK-31")
            self.assertEqual(result["sourceSha"], START_SHA)
            self.assertEqual(result["changedFiles"], [])
            ex.git.commit_and_push.assert_not_called()
            ex.git.remove_worktree.assert_called_once()

    def test_coding_commits_pushes_waits_pipeline_and_preview(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor_with_mocks(cfg)
            ex._claude = mock.MagicMock(return_value={
                "summary": "fixed",
                "testsRun": ["pytest -q tests/test_a.py"],
                "_log_tail": "log",
            })
            ex.git.changed_files.return_value = [" M a.py"]
            ex.git.head_sha.return_value = START_SHA
            ex.git.commit_and_push.return_value = NEW_SHA
            ex.git.diff_summary.return_value = "a.py | 1 +"
            with mock.patch.object(gitlab_ops, "wait_branch_pipeline",
                                   return_value={"found": True, "status": "success",
                                                 "url": "https://gl.example.com/p/3"}) as wp, \
                    mock.patch.object(gitlab_ops, "wait_preview") as prev:
                result, summary, _ = ex.coding(self._ctx(cfg))
            self.assertTrue(result["changed"])
            self.assertEqual(result["commit"], NEW_SHA)
            self.assertEqual(result["commitSha"], NEW_SHA)
            self.assertEqual(result["sourceSha"], NEW_SHA)
            self.assertEqual(result["sourceBranch"], "agent/STEADTRACK-31")
            self.assertEqual(result["changedFiles"], ["a.py"])
            self.assertEqual(result["acceptanceTestCommands"], ["pytest -q tests/test_a.py"])
            self.assertEqual(result["pipelineStatus"], "success")
            self.assertEqual(result["previewUrl"], "https://preview.example.com/steadtrack/steadtrack-31")
            wp.assert_called_once()
            prev.assert_called_once()
            ex.git.commit_and_push.assert_called_once()

    def test_coding_extracts_changed_files_via_git_diff_and_normalizes_paths(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor_with_mocks(cfg)
            ex._claude = mock.MagicMock(return_value={"summary": "ok", "_log_tail": "log"})
            ex.git.changed_files.return_value = [" M src\\sub\\a.py"]
            ex.git.head_sha.side_effect = [START_SHA, NEW_SHA]
            ex.git.commit_and_push.return_value = NEW_SHA
            ex.git.diff_summary.return_value = "2 files changed"

            def fake_git_rc(_wt, *args, **_kwargs):
                if args[:2] == ("rev-parse", "--verify"):
                    return (0, BASE_SHA + "\n", "")
                if args[:1] == ("merge-base",):
                    return (0, BASE_SHA + "\n", "")
                if args[:2] == ("diff", "--name-only"):
                    self.assertEqual(args[2], f"{BASE_SHA}..{NEW_SHA}")
                    return (0, "\n  ./src\\sub\\a.py \n\ndocs/guide.md\nsrc/sub/a.py\n", "")
                return (1, "", "")

            ex.git._git_rc.side_effect = fake_git_rc
            with mock.patch.object(gitlab_ops, "wait_branch_pipeline",
                                   return_value={"found": False, "status": "none", "url": ""}), \
                    mock.patch.object(gitlab_ops, "wait_preview"):
                result, _, _ = ex.coding(self._ctx(cfg, baseSha=BASE_SHA))
            self.assertEqual(result["sourceSha"], NEW_SHA)
            self.assertEqual(result["changedFiles"], ["docs/guide.md", "src/sub/a.py"])

    def test_coding_rejects_non_40_char_sha_after_push(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor_with_mocks(cfg)
            ex._claude = mock.MagicMock(return_value={"summary": "fixed", "_log_tail": "log"})
            ex.git.changed_files.return_value = [" M a.py"]
            ex.git.head_sha.return_value = "short12"
            ex.git.commit_and_push.return_value = "short12"
            with self.assertRaises(StageFailure) as cm:
                ex.coding(self._ctx(cfg))
            self.assertEqual(cm.exception.code, "AI_INVALID_SHA")
            self.assertFalse(cm.exception.retryable)

    def test_coding_push_failure_maps_to_stage_failure(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor_with_mocks(cfg)
            ex._claude = mock.MagicMock(return_value={"summary": "fixed", "_log_tail": "log"})
            ex.git.changed_files.return_value = ["M a.py"]
            ex.git.head_sha.return_value = START_SHA
            ex.git.commit_and_push.side_effect = GitError("push rejected")
            with self.assertRaises(StageFailure) as cm:
                ex.coding(self._ctx(cfg))
            self.assertEqual(cm.exception.code, "AI_PUSH_FAILED")
            self.assertTrue(cm.exception.retryable)
            ex.git.remove_worktree.assert_called_once()

    def test_coding_reports_claude_model_tools_result_and_phase_events(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor_with_mocks(cfg)
            ex.git.changed_files.return_value = [" M a.py"]
            ex.git.head_sha.return_value = START_SHA
            ex.git.commit_and_push.return_value = NEW_SHA
            ex.git.diff_summary.return_value = "a.py | 1 +"
            ctx = self._ctx(cfg)

            def fake_run_claude(cfg_, prompt, worktree, pump, check_cancel, label, on_event=None):
                self.assertEqual(label, "coding STEADTRACK-31")
                self.assertIsNotNone(on_event)
                on_event("model", "Claude 模型：claude-opus-5",
                         {"model": "claude-opus-5", "phase": "claude_init"})
                on_event("tool", "读取文件 a.py",
                         {"tool": "Read", "toolId": "t1", "phase": "claude_tool"})
                on_event("tool", "读取文件 a.py",
                         {"tool": "Read", "toolId": "t1", "phase": "claude_tool"})
                on_event("tool", "编辑文件 a.py",
                         {"tool": "Edit", "toolId": "t2", "phase": "claude_tool"})
                return {
                    "summary": "fixed", "_log_tail": "log", "_duration_seconds": 42.6,
                    "_meta": {"model": "claude-opus-5", "inputTokens": 100,
                              "outputTokens": 20, "totalTokens": 120,
                              "turns": 3, "costUsd": 0.1},
                }

            with mock.patch.object(stages, "run_claude", side_effect=fake_run_claude) as rc, \
                    mock.patch.object(gitlab_ops, "wait_branch_pipeline",
                                      return_value={"found": True, "status": "success",
                                                    "url": "https://gl.example.com/p/3"}), \
                    mock.patch.object(gitlab_ops, "wait_preview"):
                result, summary, _ = ex.coding(ctx)

            rc.assert_called_once()
            self.assertEqual(result["commit"], NEW_SHA)
            self.assertEqual(result["sourceSha"], NEW_SHA)
            self.assertEqual(summary, "fixed")
            events = [(call[0][1], call[0][2], call[0][3])
                      for call in ctx.api.event.call_args_list]
            types = [item[0] for item in events]
            self.assertEqual(types[0], "phase")
            self.assertEqual(events[0][2]["phase"], "claude_start")
            self.assertEqual(events[0][2]["label"], "coding STEADTRACK-31")
            self.assertEqual(events[0][1], "调用 Claude 执行 coding STEADTRACK-31")
            self.assertEqual(types[1], "model")
            self.assertEqual(events[1][2]["model"], "claude-opus-5")
            tool_messages = [item[1] for item in events if item[0] == "tool"]
            self.assertEqual(tool_messages, ["读取文件 a.py", "编辑文件 a.py"])
            result_events = [item for item in events if item[0] == "result"]
            self.assertEqual(len(result_events), 1)
            self.assertEqual(
                result_events[0][1],
                "Claude 执行完成：模型 claude-opus-5 · 用时 43 秒 · 3 轮 · tokens 100 入 / 20 出")
            result_data = result_events[0][2]
            self.assertEqual(result_data["phase"], "claude_done")
            self.assertEqual(result_data["model"], "claude-opus-5")
            self.assertEqual(result_data["durationSeconds"], 42.6)
            self.assertEqual(result_data["totalTokens"], 120)
            self.assertEqual(result_data["costUsd"], 0.1)
            phases = [item[2]["phase"] for item in events if item[0] == "phase"]
            self.assertEqual(phases, ["claude_start", "commit", "push", "preview"])
            for event_type, message, data in events:
                self.assertIn("elapsedSeconds", data)
                self.assertEqual(data["stage"], "CODING")
                if event_type == "phase":
                    self.assertEqual(data["step"], message)
            push_events = [item for item in events
                           if item[0] == "phase" and item[2]["phase"] == "push"]
            self.assertEqual(len(push_events), 1)
            self.assertTrue(push_events[0][2]["pushed"])
            self.assertEqual(push_events[0][2]["commitSha"], NEW_SHA)

    def test_coding_claude_start_includes_configured_model(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.claude_model = "claude-sonnet-5"
            ex = self._executor_with_mocks(cfg)
            ex.git.changed_files.return_value = []
            ex.git.head_sha.return_value = START_SHA
            ctx = self._ctx(cfg)
            with mock.patch.object(stages, "run_claude",
                                   return_value={"summary": "noop", "_log_tail": "log"}):
                ex.coding(ctx)
            first = ctx.api.event.call_args_list[0][0]
            self.assertEqual(first[1], "phase")
            self.assertEqual(first[3]["phase"], "claude_start")
            self.assertEqual(first[3]["model"], "claude-sonnet-5")
            result_events = [call[0] for call in ctx.api.event.call_args_list
                             if call[0][1] == "result"]
            self.assertEqual(len(result_events), 1)
            self.assertEqual(result_events[0][2], "Claude 执行完成：模型 claude-sonnet-5")
            self.assertEqual(result_events[0][3]["model"], "claude-sonnet-5")


class ClaudeReportTests(unittest.TestCase):
    def test_report_claude_result_falls_back_to_configured_model_and_duration_ms(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.claude_model = "claude-sonnet-5"
            api = mock.MagicMock()
            api.event.return_value = {"cancelRequested": False}
            ex = Executor(cfg, api, {})
            ctx = JobContext(cfg, api, {"id": 61, "stage": "CODING", "projectKey": "STEADTRACK",
                                        "itemKey": "STEADTRACK-61", "payload": {}})
            ex._report_claude_result(ctx, {"_meta": {"durationMs": 91200}})
            job_id, event_type, message, data = api.event.call_args[0]
            self.assertEqual((job_id, event_type), (61, "result"))
            self.assertEqual(message, "Claude 执行完成：模型 claude-sonnet-5 · 用时 1 分 31 秒")
            self.assertEqual(data["phase"], "claude_done")
            self.assertEqual(data["model"], "claude-sonnet-5")
            self.assertEqual(data["durationSeconds"], 91.2)
            self.assertIn("elapsedSeconds", data)
            self.assertEqual(data["stage"], "CODING")

            cfg.claude_model = ""
            ex._report_claude_result(ctx, {})
            message = api.event.call_args[0][2]
            data = api.event.call_args[0][3]
            self.assertEqual(message, "Claude 执行完成")
            self.assertEqual(data["phase"], "claude_done")
            self.assertNotIn("model", data)
            self.assertNotIn("durationSeconds", data)

            ex._report_claude_result(ctx, None)
            self.assertEqual(api.event.call_count, 2)


class VerifyStageTests(unittest.TestCase):
    def _executor(self, cfg, head_sha=NEW_SHA):
        ex = Executor(cfg, mock.MagicMock(), {"STEADTRACK": {}})
        ex.git = mock.MagicMock()
        ex.git.head_sha.return_value = head_sha
        ex._prepare_worktree = mock.MagicMock(
            return_value=(Path("/repo"), Path("/wt"), head_sha, True))
        return ex

    def _ctx(self, cfg, stage, **extra_payload):
        api = mock.MagicMock()
        payload = {"branch": "agent/STEADTRACK-41", "baseBranch": "main"}
        payload.update(extra_payload)
        return JobContext(cfg, api, {"id": 41, "stage": stage, "projectKey": "STEADTRACK",
                                     "itemKey": "STEADTRACK-41",
                                     "payload": payload})

    def test_testing_normalizes_result(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor(cfg)
            ex._claude = mock.MagicMock(return_value={
                "passed": True, "passedCount": "12", "failedCount": 0, "skippedCount": 1,
                "commands": ["mvn test"], "summary": "all green", "_log_tail": "t"})

            def fake_git_rc(_wt, *args, **_kwargs):
                if args[:2] == ("rev-parse", "--verify"):
                    return (0, BASE_SHA + "\n", "")
                if args[:1] == ("merge-base",):
                    return (0, BASE_SHA + "\n", "")
                if args[:2] == ("diff", "--name-only"):
                    return (0, "backend\\A.java\n\nfrontend/B.vue\n", "")
                return (1, "", "")

            ex.git._git_rc.side_effect = fake_git_rc
            result, summary, _ = ex.testing(self._ctx(cfg, "TESTING", baseSha=BASE_SHA))
            self.assertTrue(result["success"])
            self.assertEqual(result["passedCount"], 12)
            self.assertEqual(result["commands"], ["mvn test"])
            self.assertEqual(result["sourceBranch"], "agent/STEADTRACK-41")
            self.assertEqual(result["sourceSha"], NEW_SHA)
            self.assertEqual(result["changedFiles"], ["backend/A.java", "frontend/B.vue"])
            self.assertEqual(result["acceptanceTestCommands"], ["mvn test"])
            self.assertEqual(summary, "all green")

    def test_testing_failure_returned(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor(cfg)
            ex._claude = mock.MagicMock(return_value={
                "passed": False, "failedCount": 2, "summary": "2 failed", "_log_tail": "t"})
            result, _, _ = ex.testing(self._ctx(cfg, "TESTING"))
            self.assertFalse(result["passed"])
            self.assertEqual(result["failedCount"], 2)
            self.assertEqual(result["sourceBranch"], "agent/STEADTRACK-41")
            self.assertEqual(result["sourceSha"], NEW_SHA)

    def test_acceptance_criteria_cleaned_and_returns_candidate_fields(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor(cfg)
            ex._claude = mock.MagicMock(return_value={
                "accepted": True,
                "criteria": [{"name": "c1", "passed": True, "note": "ok"}, "plain"],
                "commands": ["pytest -q tests/test_ok.py"],
                "summary": "accepted", "_log_tail": "t"})

            def fake_git_rc(_wt, *args, **_kwargs):
                if args[:2] == ("rev-parse", "--verify"):
                    return (0, BASE_SHA + "\n", "")
                if args[:1] == ("merge-base",):
                    return (0, BASE_SHA + "\n", "")
                if args[:2] == ("diff", "--name-only"):
                    return (0, "src/feature.py\n", "")
                return (1, "", "")

            ex.git._git_rc.side_effect = fake_git_rc
            ctx = self._ctx(
                cfg, "ACCEPTANCE",
                baseSha=BASE_SHA,
                acceptanceTestCommands=["mvn -q test"],
            )
            result, summary, _ = ex.acceptance(ctx)
            self.assertTrue(result["accepted"])
            self.assertEqual(result["criteria"][0]["name"], "c1")
            self.assertFalse(result["criteria"][1]["passed"])
            self.assertEqual(result["sourceBranch"], "agent/STEADTRACK-41")
            self.assertEqual(result["sourceSha"], NEW_SHA)
            self.assertEqual(result["changedFiles"], ["src/feature.py"])
            self.assertEqual(
                result["acceptanceTestCommands"],
                ["pytest -q tests/test_ok.py", "mvn -q test"],
            )
            self.assertIn("ai-job-41:ACCEPTANCE", result["acceptanceTestsRef"])
            self.assertIn("accepted=true", result["acceptanceTestsRef"])
            self.assertEqual(summary, "accepted")

    def test_testing_and_acceptance_reject_invalid_head_sha_without_guessing(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            for stage in ("TESTING", "ACCEPTANCE"):
                with self.subTest(stage=stage):
                    ex = self._executor(cfg, head_sha="2bbfe19")
                    ex._claude = mock.MagicMock(return_value={"passed": True, "accepted": True})
                    # 即使载荷里带了完整 commitSha/sourceSha，也绝不模糊猜测替代真实 git rev-parse HEAD
                    ctx = self._ctx(cfg, stage, commitSha=NEW_SHA, sourceSha=NEW_SHA)
                    with self.assertRaises(StageFailure) as cm:
                        ex.execute(ctx)
                    self.assertEqual(cm.exception.code, "AI_INVALID_SHA")
                    self.assertFalse(cm.exception.retryable)

    def test_unsupported_stage(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = self._executor(cfg)
            ctx = JobContext(cfg, mock.MagicMock(), {"id": 1, "stage": "UNKNOWN", "payload": {}})
            with self.assertRaises(StageFailure) as cm:
                ex.execute(ctx)
            self.assertEqual(cm.exception.code, "AI_INVALID_INPUT")
            self.assertFalse(cm.exception.retryable)


class RealGitStagePipelineTests(unittest.TestCase):
    """使用真实 bare 仓库验证 CODING -> TESTING -> ACCEPTANCE 40 位 SHA 与 diff 提取。"""

    def setUp(self):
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
        holder = tempfile.TemporaryDirectory(prefix="steadtrack-stage-realgit-")
        self.addCleanup(holder.cleanup)
        self.tmp = Path(holder.name)
        self.cfg = make_cfg(self.tmp)
        self.cfg.gitlab_dev_token = ""
        self.cfg.wait_preview = False
        self.bare = self.tmp / "origin.git"
        self.seed = self.tmp / "seed"
        self._run(GIT_BASE + ["init", "--bare", "-q", str(self.bare)])
        self._run(GIT_BASE + ["init", "-q", "-b", "main", str(self.seed)])
        self._run(GIT_BASE + ["-C", str(self.seed), "remote", "add", "origin", str(self.bare)])
        (self.seed / "README.md").write_text("base\n", encoding="utf-8")
        self._run(GIT_BASE + ["-C", str(self.seed), "add", "-A"])
        self._run(GIT_BASE + ["-C", str(self.seed), "commit", "-q", "-m", "base"])
        self._run(GIT_BASE + ["-C", str(self.seed), "push", "-q", "origin", "HEAD:refs/heads/main"])
        self.base_sha = self._out(GIT_BASE + ["-C", str(self.seed), "rev-parse", "HEAD"])

    def _run(self, cmd):
        subprocess.run(cmd, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def _out(self, cmd) -> str:
        return subprocess.check_output(cmd, text=True, encoding="utf-8").strip()

    def test_coding_testing_acceptance_extract_real_sha40_and_changed_files(self):
        ex = Executor(self.cfg, mock.MagicMock(), {
            "STEADTRACK": {"repositoryUrl": str(self.bare), "gitlabProjectId": 6}
        })

        def make_ctx(stage: str, job_id: int, **extra):
            api = mock.MagicMock()
            api.heartbeat.return_value = {"cancelJobIds": []}
            api.event.return_value = {"cancelRequested": False}
            payload = {
                "branch": "agent/STEADTRACK-100",
                "baseBranch": "main",
                "baseSha": self.base_sha,
                "repositoryUrl": str(self.bare),
                "itemTitle": "联合迭代开发产出",
            }
            payload.update(extra)
            return JobContext(self.cfg, api, {
                "id": job_id, "stage": stage, "projectKey": "STEADTRACK",
                "itemKey": "STEADTRACK-100", "payload": payload,
            })

        def fake_coding(_ctx, _prompt, worktree, _label):
            sub = Path(worktree) / "src" / "pkg"
            sub.mkdir(parents=True, exist_ok=True)
            (sub / "service.py").write_text("def ok():\n    return True\n", encoding="utf-8")
            (Path(worktree) / "top.txt").write_text("hi\n", encoding="utf-8")
            return {
                "summary": "完成业务编码",
                "changed": True,
                "testsRun": ["pytest -q tests/test_service.py"],
                "_log_tail": "coding log",
            }

        with mock.patch.object(ex, "_claude", side_effect=fake_coding):
            c_res, _, _ = ex.execute(make_ctx("CODING", 101))

        remote_head = self._out(
            GIT_BASE + ["-C", str(self.bare), "rev-parse", "refs/heads/agent/STEADTRACK-100"]
        )
        self.assertEqual(len(remote_head), 40)
        self.assertEqual(c_res["sourceSha"], remote_head)
        self.assertEqual(c_res["commit"], remote_head)
        self.assertEqual(c_res["commitSha"], remote_head)
        self.assertEqual(c_res["sourceBranch"], "agent/STEADTRACK-100")
        self.assertEqual(c_res["changedFiles"], ["src/pkg/service.py", "top.txt"])
        self.assertEqual(c_res["acceptanceTestCommands"], ["pytest -q tests/test_service.py"])

        # 模拟主干在开发后前进（其他人合入了 other.txt），确保 changedFiles 不被主干前进污染
        (self.seed / "other.txt").write_text("other\n", encoding="utf-8")
        self._run(GIT_BASE + ["-C", str(self.seed), "add", "-A"])
        self._run(GIT_BASE + ["-C", str(self.seed), "commit", "-q", "-m", "other commit"])
        self._run(GIT_BASE + ["-C", str(self.seed), "push", "-q", "origin", "HEAD:refs/heads/main"])

        with mock.patch.object(ex, "_claude", return_value={
            "passed": True, "passedCount": 3, "failedCount": 0, "skippedCount": 0,
            "commands": ["pytest -q tests/test_service.py", "python -m unittest"],
            "summary": "测试全部通过", "_log_tail": "test log",
        }):
            t_res, _, _ = ex.execute(make_ctx("TESTING", 102))

        self.assertTrue(t_res["passed"])
        self.assertEqual(t_res["sourceBranch"], "agent/STEADTRACK-100")
        self.assertEqual(t_res["sourceSha"], remote_head)
        self.assertEqual(t_res["changedFiles"], ["src/pkg/service.py", "top.txt"])
        self.assertEqual(
            t_res["acceptanceTestCommands"],
            ["pytest -q tests/test_service.py", "python -m unittest"],
        )

        with mock.patch.object(ex, "_claude", return_value={
            "accepted": True,
            "criteria": [{"name": "功能完整", "passed": True, "note": "已验证"}],
            "summary": "验收通过，可入联合迭代候选池",
            "_log_tail": "acc log",
        }):
            a_res, a_sum, _ = ex.execute(make_ctx(
                "ACCEPTANCE", 103,
                acceptanceTestCommands=t_res["acceptanceTestCommands"],
            ))

        self.assertTrue(a_res["accepted"])
        self.assertEqual(a_res["sourceBranch"], "agent/STEADTRACK-100")
        self.assertEqual(a_res["sourceSha"], remote_head)
        self.assertEqual(a_res["changedFiles"], ["src/pkg/service.py", "top.txt"])
        self.assertEqual(
            a_res["acceptanceTestCommands"],
            ["pytest -q tests/test_service.py", "python -m unittest"],
        )
        self.assertIn("ai-job-103:ACCEPTANCE", a_res["acceptanceTestsRef"])
        self.assertIn("criteria=1/1", a_res["acceptanceTestsRef"])
        self.assertEqual(a_res["summary"], "验收通过，可入联合迭代候选池")
        self.assertEqual(a_sum, "验收通过，可入联合迭代候选池")


class DaemonTests(unittest.TestCase):
    def _daemon(self, cfg):
        api = mock.MagicMock()
        api.heartbeat.return_value = {"cancelJobIds": []}
        api.event.return_value = {"cancelRequested": False}
        api.complete.return_value = {"status": "SUCCEEDED", "idempotentReplay": False}
        d = ExecutorDaemon(cfg, {"STEADTRACK": {}}, api=api)
        return d, api

    def _job(self):
        return {"id": 51, "stage": "CODING", "projectKey": "STEADTRACK", "itemKey": "STEADTRACK-51",
                "payload": {"branch": "agent/STEADTRACK-51"}}

    def test_handle_job_complete(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            daemon, api = self._daemon(cfg)
            daemon.executor.execute = mock.MagicMock(return_value=({"success": True}, "done", "log"))
            daemon.handle_job(self._job())
            api.complete.assert_called_once()
            api.fail.assert_not_called()

    def test_handle_job_stage_failure(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            daemon, api = self._daemon(cfg)
            daemon.executor.execute = mock.MagicMock(
                side_effect=StageFailure("AI_CODING_FAILED", "boom", retryable=True, log_tail="t"))
            daemon.handle_job(self._job())
            api.fail.assert_called_once_with(51, "AI_CODING_FAILED", "boom", "t", retryable=True)

    def test_handle_job_cancelled(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            daemon, api = self._daemon(cfg)
            daemon.executor.execute = mock.MagicMock(side_effect=JobCancelled("cancelled"))
            daemon.handle_job(self._job())
            api.fail.assert_called_once_with(51, "AI_CANCELLED", "executor cancelled job",
                                             retryable=False)
            api.heartbeat.assert_called()

    def test_handle_job_unexpected_error(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            daemon, api = self._daemon(cfg)
            daemon.executor.execute = mock.MagicMock(side_effect=RuntimeError("oops"))
            daemon.handle_job(self._job())
            args = api.fail.call_args
            self.assertEqual(args[0][1], "AI_EXECUTOR_ERROR")
            self.assertTrue(kwargs_flag(args))

    def test_once_no_job_exits(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            daemon, api = self._daemon(cfg)
            api.claim.return_value = None
            self.assertEqual(daemon.run(once=True), 0)
            api.heartbeat.assert_called()


class TransferRelayTests(unittest.TestCase):
    def test_prompts_inject_progress_snapshot_and_remain_backward_compatible(self):
        base_payload = {
            "projectKey": "STEADTRACK",
            "itemKey": "STEADTRACK-83",
            "itemType": "REQUIREMENT",
            "itemTitle": "节点转移",
            "itemDescription": "同步进度快照",
            "branch": "agent/STEADTRACK-83",
            "baseBranch": "main",
        }
        plain_prompt = prompts.coding_prompt(base_payload)
        self.assertNotIn("任务接力上下文", plain_prompt)

        relay_payload = dict(base_payload)
        relay_payload["transferredFromJobId"] = 82
        relay_payload["transferReason"] = "订阅额度耗尽"
        relay_payload["progressSnapshot"] = {
            "fromJobId": 82,
            "fromNode": "win-claude",
            "branch": "agent/STEADTRACK-83",
            "baseBranch": "main",
            "commitSha": "abc123456789",
            "pushed": True,
            "summary": "已完成后端转移接口",
            "completedSteps": ["实现 transfer 接口", "补充快照采集"],
            "verification": {"testsRun": ["mvn test"]},
            "recentEvents": [
                {"seq": 2, "eventType": "PROGRESS", "message": "推送阶段提交 abc123456789"}
            ],
            "logTail": "BUILD SUCCESS",
        }
        coding = prompts.coding_prompt(relay_payload)
        testing = prompts.testing_prompt(relay_payload)
        self.assertIn("任务接力上下文", coding)
        self.assertIn("win-claude", coding)
        self.assertIn("订阅额度耗尽", coding)
        self.assertIn("abc123456789", coding)
        self.assertIn("已完成后端转移接口", coding)
        self.assertIn("实现 transfer 接口", coding)
        self.assertIn("任务接力上下文", testing)

    def test_prepare_worktree_passes_snapshot_commit_sha_and_reuses_branch(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ex = Executor(cfg, mock.MagicMock(), {
                "STEADTRACK": {"repositoryUrl": "https://gitlab.example.com/steadtrack.git"}
            })
            ex.git = mock.MagicMock()
            ex.git.ensure_repo.return_value = Path("/repo")
            ex.git.start_sha.return_value = ("abc123456789", True)
            ex.git.add_worktree.return_value = Path("/wt")

            api = mock.MagicMock()
            api.event.return_value = {"cancelRequested": False}
            ctx = JobContext(cfg, api, {
                "id": 83,
                "stage": "CODING",
                "projectKey": "STEADTRACK",
                "itemKey": "STEADTRACK-83",
                "payload": {
                    "branch": "agent/STEADTRACK-83",
                    "baseBranch": "main",
                    "transferredFromJobId": 82,
                    "progressSnapshot": {
                        "fromJobId": 82,
                        "fromNode": "win-claude",
                        "branch": "agent/STEADTRACK-83",
                        "baseBranch": "main",
                        "commitSha": "abc123456789",
                        "pushed": True,
                    },
                },
            })
            repo, wt, sha, exists = ex._prepare_worktree(ctx, ex._project(ctx), need_branch=False)
            self.assertEqual(repo, Path("/repo"))
            self.assertEqual(wt, Path("/wt"))
            self.assertEqual(sha, "abc123456789")
            self.assertTrue(exists)
            ex.git.start_sha.assert_called_once_with(
                Path("/repo"), "agent/STEADTRACK-83", "main",
                pump=ctx.pump, preferred_sha="abc123456789",
            )
            events = [(call[0][2], call[0][3])
                      for call in api.event.call_args_list if call[0][1] == "phase"]
            self.assertEqual([data["phase"] for _, data in events], ["resume", "prepare"])
            resume_message, resume = events[0]
            self.assertIn("接力任务恢复上下文", resume_message)
            self.assertEqual(resume["branch"], "agent/STEADTRACK-83")
            self.assertEqual(resume["commitSha"], "abc123456789")
            self.assertEqual(resume["fromNode"], "win-claude")
            self.assertEqual(resume["fromJobId"], 82)
            prepare_message, prepare = events[1]
            self.assertIn("已复用既有分支 agent/STEADTRACK-83", prepare_message)
            self.assertEqual(prepare["branch"], "agent/STEADTRACK-83")
            self.assertEqual(prepare["commitSha"], "abc123456789")
            self.assertTrue(prepare["pushed"])
            for message, data in events:
                self.assertEqual(data["step"], message)
                self.assertEqual(data["stage"], "CODING")
                self.assertIn("elapsedSeconds", data)

    def test_gitops_start_sha_falls_back_to_preferred_sha_when_branch_missing(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ops = GitOps(cfg)
            ops._origin = mock.MagicMock(return_value="https://gitlab.example.com/steadtrack.git")
            ops.remote_branch_exists = mock.MagicMock(return_value=False)
            ops._git = mock.MagicMock(side_effect=["", "abc1234567890\n"])
            sha, exists = ops.start_sha(
                Path("/repo"), "agent/STEADTRACK-83", "main", preferred_sha="abc1234567890"
            )
            self.assertEqual(sha, "abc1234567890")
            self.assertTrue(exists)
            self.assertEqual(ops._git.call_args_list[0][0][1:4],
                             ("fetch", "origin", "abc1234567890"))

    def test_acceptance_prompt_injects_progress_snapshot_and_is_backward_compatible(self):
        base_payload = {
            "projectKey": "STEADTRACK",
            "itemKey": "STEADTRACK-83",
            "itemType": "REQUIREMENT",
            "itemTitle": "节点转移",
            "itemDescription": "同步进度快照",
            "branch": "agent/STEADTRACK-83",
            "baseBranch": "main",
            "criteria": ["转移后不丢失进度"],
        }
        plain = prompts.acceptance_prompt(base_payload)
        self.assertNotIn("任务接力上下文", plain)
        self.assertIn("转移后不丢失进度", plain)

        relay_payload = dict(base_payload)
        relay_payload["progressSnapshot"] = {
            "fromJobId": 82,
            "fromNode": "win-claude",
            "branch": "agent/STEADTRACK-83",
            "commitSha": "abc123456789",
            "pushed": True,
            "summary": "已完成验收前自检",
        }
        relayed = prompts.acceptance_prompt(relay_payload)
        self.assertIn("任务接力上下文", relayed)
        self.assertIn("win-claude", relayed)
        self.assertIn("已完成验收前自检", relayed)

    def test_handle_job_cancels_before_complete_when_transfer_cancel_arrives_at_finish(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.heartbeat.return_value = {"cancelJobIds": [51]}
            api.event.return_value = {"cancelRequested": True}
            daemon = ExecutorDaemon(cfg, {}, api=api)
            daemon.executor.execute = mock.MagicMock(
                return_value=({"success": True}, "done", "log")
            )
            daemon.handle_job({"id": 51, "stage": "CODING", "projectKey": "STEADTRACK",
                               "itemKey": "STEADTRACK-51", "payload": {}})
            api.complete.assert_not_called()
            api.fail.assert_called_once()
            self.assertEqual(api.fail.call_args[0][1], "AI_CANCELLED")
            self.assertGreaterEqual(api.heartbeat.call_count, 2)

    def test_coding_aborts_before_push_when_transfer_cancel_arrives_after_claude(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.heartbeat.return_value = {"cancelJobIds": [82]}
            api.event.return_value = {"cancelRequested": False}
            ex = Executor(cfg, api, {
                "STEADTRACK": {"repositoryUrl": "https://gitlab.example.com/steadtrack.git"}
            })
            ex.git = mock.MagicMock()
            ex._prepare_worktree = mock.MagicMock(
                return_value=(Path("/repo"), Path("/wt"), "startsha", True)
            )
            ex._claude = mock.MagicMock(return_value={"summary": "partial", "_log_tail": "log"})
            ex.git.changed_files.return_value = ["M a.py"]
            ex.git.head_sha.return_value = "startsha"
            ctx = JobContext(cfg, api, {
                "id": 82, "stage": "CODING", "projectKey": "STEADTRACK", "itemKey": "STEADTRACK-83",
                "payload": {"branch": "agent/STEADTRACK-83", "baseBranch": "main"},
            })
            with self.assertRaises(JobCancelled):
                ex.coding(ctx)
            ex.git.commit_and_push.assert_not_called()
            ex.git.remove_worktree.assert_called_once()


def kwargs_flag(call):
    if "retryable" in call.kwargs:
        return call.kwargs["retryable"]
    return call[0][4] if len(call[0]) > 4 else True


if __name__ == "__main__":
    unittest.main()
