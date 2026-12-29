# SPDX-License-Identifier: MIT
import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from steadtrack_ai_executor import gitlab_ops, handoff, prompts, stages
from steadtrack_ai_executor.context import JobContext, StageFailure
from steadtrack_ai_executor.gitops import GitError, GitOps
from steadtrack_ai_executor.stages import Executor
from tests.test_core import make_cfg

FIVE_SECTIONS = (
    "# 交接文档\n\n"
    "## 1 当前总目标与验收标准\n完成功能\n\n"
    "## 2 已完成改动清单\n- a.py\n\n"
    "## 3 已运行验证与真实结果\n- 单测通过\n\n"
    "## 4 未完成事项与下一步第一条指令\n继续写测试\n\n"
    "## 5 关键约束与已排雷结论\n不要动密钥\n"
)
SENSITIVE_KEY_PARTS = (
    "token", "secret", "password", "passwd", "authorization", "cookie",
    "api_key", "apikey", "private_key", "credential", "session",
)


def assert_no_sensitive_keys(case: unittest.TestCase, mapping: dict) -> None:
    for key in mapping:
        lower = str(key).lower()
        for part in SENSITIVE_KEY_PARTS:
            case.assertNotIn(part, lower, f"sensitive key in payload: {key}")


def event_types(ctx) -> list[str]:
    return [call[0][1] for call in ctx.api.event.call_args_list
            if call[0][1] != "heartbeat"]


def events_of(ctx, event_type: str) -> list[tuple[str, dict]]:
    return [(call[0][2], call[0][3]) for call in ctx.api.event.call_args_list
            if call[0][1] == event_type]


class HandoffDetectionTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def _write(self, text: str) -> Path:
        path = self.root / handoff.HANDOFF_FILENAME
        path.write_text(text, encoding="utf-8")
        return path

    def test_baseline_and_ready_detection(self):
        self.assertIsNone(handoff.capture_baseline(self.root))
        path = self._write(FIVE_SECTIONS)
        raw_size = path.stat().st_size
        baseline = handoff.capture_baseline(self.root)
        self.assertIsInstance(baseline, dict)
        self.assertEqual(baseline["sizeBytes"], raw_size)
        unchanged = handoff.detect_handoff(self.root, baseline)
        self.assertEqual(unchanged, {"status": "none", "reason": "unchanged"})

        detection = handoff.detect_handoff(self.root, None)
        expected = FIVE_SECTIONS.strip() + "\n"
        self.assertEqual(detection["status"], "ready")
        self.assertEqual(detection["content"], expected)
        self.assertEqual(detection["sha256"],
                         hashlib.sha256(expected.encode("utf-8")).hexdigest())
        self.assertEqual(detection["sizeBytes"], len(expected.encode("utf-8")))
        self.assertEqual(detection["sourceSizeBytes"], raw_size)

    def test_changed_file_after_baseline_is_detected_as_ready(self):
        self._write(FIVE_SECTIONS)
        baseline = handoff.capture_baseline(self.root)
        self._write(FIVE_SECTIONS.replace("完成功能", "新功能"))
        detection = handoff.detect_handoff(self.root, baseline)
        self.assertEqual(detection["status"], "ready")
        self.assertIn("新功能", detection["content"])

    def test_detect_none_when_file_missing_or_empty_worktree(self):
        self.assertEqual(handoff.detect_handoff(self.root, None), {"status": "none"})
        self.assertEqual(handoff.detect_handoff(None, None), {"status": "none"})

    def test_missing_sections_detail(self):
        self._write("# 只有标题\n## 当前总目标\nx\n")
        detection = handoff.detect_handoff(self.root, None)
        self.assertEqual(detection["status"], "invalid")
        self.assertEqual(detection["reason"], "missing_sections")
        for label in ("已完成改动清单", "已运行验证与真实结果",
                      "未完成事项与下一步第一条指令", "关键约束与已排雷结论"):
            self.assertIn(label, detection["detail"])
        self.assertNotIn("当前总目标与验收标准", detection["detail"])

    def test_too_large_and_empty_are_invalid(self):
        path = self._write(FIVE_SECTIONS)
        too_large = handoff.detect_handoff(self.root, None, max_bytes=10)
        self.assertEqual((too_large["status"], too_large["reason"]), ("invalid", "too_large"))
        self.assertIn(f"{path.stat().st_size} bytes > 10 bytes", too_large["detail"])

        self._write("   \n\t\n")
        empty = handoff.detect_handoff(self.root, None)
        self.assertEqual((empty["status"], empty["reason"]), ("invalid", "empty"))

    def test_detection_redacts_known_secrets(self):
        secret = "exec-secret-123"
        self._write(FIVE_SECTIONS + f"\n调试 token={secret}\n")
        detection = handoff.detect_handoff(self.root, None, secrets=[secret])
        self.assertEqual(detection["status"], "ready")
        self.assertNotIn(secret, detection["content"])
        self.assertIn("token=***", detection["content"])

    def test_split_changed_files_and_root_handoff_matching(self):
        lines = [
            " M a.py",
            "?? HANDOFF.md",
            "?? sub/HANDOFF.md",
            "R  old.txt -> HANDOFF.md",
            '?? "docs/HANDOFF.md"',
            '?? "HANDOFF.md"',
            "",
            "   ",
        ]
        code, handoff_lines = handoff.split_changed_files(lines)
        self.assertEqual(code, [" M a.py", "?? sub/HANDOFF.md", '?? "docs/HANDOFF.md"'])
        self.assertEqual(handoff_lines,
                         ["?? HANDOFF.md", "R  old.txt -> HANDOFF.md", '?? "HANDOFF.md"'])
        self.assertTrue(handoff.is_root_handoff_changed("?? HANDOFF.md"))
        self.assertTrue(handoff.is_root_handoff_changed('?? "HANDOFF.md"'))
        self.assertFalse(handoff.is_root_handoff_changed("?? a/HANDOFF.md"))
        self.assertFalse(handoff.is_root_handoff_changed("?? MY_HANDOFF.md"))
        self.assertEqual(handoff.split_changed_files([]), ([], []))

    def test_usage_counts_and_threshold_reached(self):
        cfg = make_cfg(self.root)
        counts = handoff.usage_counts({
            "turns": "80", "inputTokens": 200000, "outputTokens": 15000,
            "totalTokens": 215000, "model": " claude-opus-5 ",
        })
        self.assertEqual(counts, {"turns": 80, "inputCount": 200000, "outputCount": 15000,
                                  "contextCount": 200000, "model": "claude-opus-5"})
        total_only = handoff.usage_counts({"totalTokens": 200000})
        self.assertEqual(total_only["contextCount"], 200000)
        self.assertEqual(total_only["inputCount"], 0)

        self.assertFalse(handoff.threshold_reached({}, cfg))
        self.assertFalse(handoff.threshold_reached(None, cfg))
        self.assertTrue(handoff.threshold_reached({"turns": 78}, cfg))
        self.assertTrue(handoff.threshold_reached({"inputTokens": 180000}, cfg))
        self.assertTrue(handoff.threshold_reached({"totalTokens": 200000}, cfg))
        self.assertFalse(handoff.threshold_reached(
            {"turns": 77, "inputTokens": 179999, "outputTokens": 500}, cfg))
        cfg.handoff_max_turns = 0
        cfg.handoff_max_tokens = 0
        self.assertFalse(handoff.threshold_reached(
            {"turns": 999, "inputTokens": 999999}, cfg))

    def test_max_bytes_from_cfg(self):
        cfg = make_cfg(self.root)
        self.assertEqual(handoff.max_bytes_from(cfg), 65536)
        cfg.handoff_max_bytes = 123
        self.assertEqual(handoff.max_bytes_from(cfg), 123)


class HandoffPromptTests(unittest.TestCase):
    def test_is_handoff_payload(self):
        self.assertTrue(prompts.is_handoff_payload({"triggerType": "HANDOFF"}))
        self.assertTrue(prompts.is_handoff_payload({"triggerType": "handoff"}))
        self.assertTrue(prompts.is_handoff_payload({"handoffFromJobId": 30}))
        self.assertFalse(prompts.is_handoff_payload({"triggerType": "RETRY"}))
        self.assertFalse(prompts.is_handoff_payload({}))

    def test_handoff_prompt_starts_with_fixed_sentence_and_context(self):
        payload = {
            "triggerType": "HANDOFF", "itemKey": "STEADTRACK-31", "itemTitle": "demo",
            "itemDescription": "desc", "branch": "agent/STEADTRACK-31", "baseBranch": "main",
            "handoffFromJobId": 30, "handoffRef": "ai-job-30:HANDOFF.md",
            "handoffCount": 2, "handoffBranch": "agent/STEADTRACK-31",
            "handoffCommitSha": "abc123", "handoffTurns": 80,
            "handoffInputCount": 200000, "handoffOutputCount": 15000,
            "handoffContextCount": 200000, "handoffModel": "claude-opus-5",
        }
        prompt = prompts.coding_prompt(payload)
        self.assertTrue(prompt.startswith("阅读 HANDOFF.md 继续执行\n"))
        self.assertIn("## 自动交接续接上下文（来自上一会话的 HANDOFF.md）", prompt)
        self.assertIn("- 原任务: #30", prompt)
        self.assertIn("- 交接引用: ai-job-30:HANDOFF.md", prompt)
        self.assertIn("- 交接次数: 2", prompt)
        self.assertIn("- 续接分支: agent/STEADTRACK-31 (基准: main)", prompt)
        self.assertIn("- 已知最新提交: abc123", prompt)
        self.assertIn("- 上一会话轮次: 80", prompt)
        self.assertIn("- 上一会话用量: 200000 入 / 15000 出 / 上下文 200000", prompt)
        self.assertIn("- 上一会话模型: claude-opus-5", prompt)
        self.assertIn("工作项: STEADTRACK-31 (ITEM) demo", prompt)

    def test_normal_coding_prompt_has_no_handoff_text(self):
        prompt = prompts.coding_prompt({
            "itemKey": "STEADTRACK-31", "itemTitle": "demo", "itemDescription": "desc",
            "branch": "agent/STEADTRACK-31", "baseBranch": "main",
        })
        self.assertTrue(prompt.startswith(
            "你是 SteadTrack 自动化任务池的编码 Agent。请直接在当前工作区修改代码完成任务"))
        self.assertNotIn("阅读 HANDOFF.md 继续执行", prompt)
        self.assertNotIn("自动交接续接上下文", prompt)


class CommitAndPushExcludeTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.cfg = make_cfg(Path(tmp.name))
        self.wt = Path("/wt")

    def _ops(self):
        ops = GitOps(self.cfg)
        ops._git = mock.MagicMock()
        ops._git_rc = mock.MagicMock()
        ops.head_sha = mock.MagicMock(return_value="sha-new")
        ops._origin = mock.MagicMock(return_value="https://gitlab.example.com/example-group/steadtrack.git")
        return ops

    def test_exclude_paths_stages_with_exclude_and_resets(self):
        ops = self._ops()
        sha = ops.commit_and_push(self.wt, "agent/STEADTRACK-31", "feat(STEADTRACK-31): demo",
                                  exclude_paths=("HANDOFF.md",))
        self.assertEqual(sha, "sha-new")
        add_call = ops._git.call_args_list[0]
        self.assertEqual(add_call.args,
                         (self.wt, "add", "-A", "--", ".", ":(exclude)HANDOFF.md"))
        self.assertEqual(add_call.kwargs, {"pump": None})
        ops._git_rc.assert_called_once_with(
            self.wt, "reset", "-q", "--", "HANDOFF.md", pump=None)
        commit_calls = [c for c in ops._git.call_args_list if "commit" in c.args]
        self.assertEqual(len(commit_calls), 1)
        self.assertEqual(commit_calls[0].args[-2:],
                         ("-m", "feat(STEADTRACK-31): demo"))
        push_calls = [c for c in ops._git.call_args_list if "push" in c.args]
        self.assertEqual(len(push_calls), 1)
        self.assertEqual(push_calls[0].args[1], "push")
        self.assertEqual(push_calls[0].args[2], "origin")
        self.assertEqual(push_calls[0].args[3], "HEAD:refs/heads/agent/STEADTRACK-31")
        self.assertEqual(push_calls[0].kwargs.get("url"),
                         "https://gitlab.example.com/example-group/steadtrack.git")

    def test_without_exclude_paths_uses_add_all(self):
        ops = self._ops()
        ops.commit_and_push(self.wt, "agent/STEADTRACK-31", "msg")
        add_call = ops._git.call_args_list[0]
        self.assertEqual(add_call.args, (self.wt, "add", "-A"))
        ops._git_rc.assert_not_called()

    def test_blank_exclude_paths_fall_back_to_add_all(self):
        ops = self._ops()
        ops.commit_and_push(self.wt, "agent/STEADTRACK-31", "msg", exclude_paths=("", "  "))
        self.assertEqual(ops._git.call_args_list[0].args, (self.wt, "add", "-A"))
        ops._git_rc.assert_not_called()


class CodingHandoffTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.wt = self.tmp / "wt"
        self.wt.mkdir()
        self.cfg = make_cfg(self.tmp)
        self.cfg.claude_model = "claude-sonnet-5"

    def _executor(self):
        ex = Executor(self.cfg, mock.MagicMock(), {"STEADTRACK": {"gitlabProjectId": 6}})
        ex.git = mock.MagicMock()
        ex.git.remove_worktree = mock.MagicMock()
        ex.git.changed_files.return_value = []
        ex.git.head_sha.return_value = "startsha"
        ex._prepare_worktree = mock.MagicMock(
            return_value=(Path("/repo"), self.wt, "startsha", False))
        return ex

    def _ctx(self, payload=None, job_id=31):
        base = {
            "itemKey": "STEADTRACK-31", "itemTitle": "demo",
            "branch": "agent/STEADTRACK-31", "baseBranch": "main",
        }
        if payload:
            base.update(payload)
        api = mock.MagicMock()
        api.heartbeat.return_value = {"cancelJobIds": []}
        api.event.return_value = {"cancelRequested": False}
        job = {"id": job_id, "stage": "CODING", "projectKey": "STEADTRACK",
               "itemKey": "STEADTRACK-31", "payload": base}
        return JobContext(self.cfg, api, job)

    def _assert_no_sensitive(self, result, ctx):
        assert_no_sensitive_keys(self, result)
        for call in ctx.api.event.call_args_list:
            assert_no_sensitive_keys(self, call[0][3] or {})

    def test_ready_commits_code_only_and_reports_handoff(self):
        ex = self._executor()
        ctx = self._ctx()
        meta = {"turns": 80, "inputTokens": 200000, "outputTokens": 15000,
                "totalTokens": 215000, "costUsd": 0.2, "model": "claude-opus-5"}

        def fake_claude(ctx_, prompt, worktree, label):
            (Path(worktree) / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
            return {"summary": "handoff written", "_log_tail": "log", "_meta": meta}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? HANDOFF.md", " M a.py"]
        ex.git.commit_and_push.return_value = "newsha"
        ex.git.diff_summary.return_value = "a.py | 1 +"
        with mock.patch.object(gitlab_ops, "wait_branch_pipeline") as wait_pipe, \
                mock.patch.object(gitlab_ops, "wait_preview") as wait_prev:
            result, summary, log_tail = ex.coding(ctx)
        expected = FIVE_SECTIONS.strip() + "\n"
        self.assertTrue(result["success"])
        self.assertTrue(result["handoffReady"])
        self.assertIs(result["changed"], True)
        self.assertIs(result["pushed"], True)
        self.assertEqual(result["branch"], "agent/STEADTRACK-31")
        self.assertEqual(result["commit"], "newsha")
        self.assertEqual(result["commitSha"], "newsha")
        self.assertEqual(result["handoffContent"], expected)
        self.assertEqual(result["handoffSha256"],
                         hashlib.sha256(expected.encode("utf-8")).hexdigest())
        self.assertEqual(result["handoffSizeBytes"], len(expected.encode("utf-8")))
        self.assertEqual(result["handoffCommitSha"], "newsha")
        self.assertIs(result["handoffPushed"], True)
        self.assertIs(result["handoffChanged"], True)
        self.assertEqual(result["handoffFromJobId"], 31)
        self.assertEqual(result["handoffStage"], "CODING")
        self.assertEqual(result["handoffCount"], 1)
        self.assertEqual(result["handoffRef"], "ai-job-31:HANDOFF.md")
        self.assertEqual(result["handoffBranch"], "agent/STEADTRACK-31")
        self.assertEqual(result["handoffTurns"], 80)
        self.assertEqual(result["handoffInputCount"], 200000)
        self.assertEqual(result["handoffOutputCount"], 15000)
        self.assertEqual(result["handoffContextCount"], 200000)
        self.assertEqual(result["handoffModel"], "claude-opus-5")
        self.assertEqual(summary, "handoff written")
        self.assertIn("a.py | 1 +", log_tail)
        ex.git.commit_and_push.assert_called_once()
        call = ex.git.commit_and_push.call_args
        self.assertEqual(call.args[0], self.wt)
        self.assertEqual(call.args[1], "agent/STEADTRACK-31")
        self.assertTrue(call.args[2].startswith("feat(STEADTRACK-31): "))
        self.assertEqual(call.kwargs.get("exclude_paths"), ("HANDOFF.md",))
        wait_pipe.assert_not_called()
        wait_prev.assert_not_called()
        self.assertEqual(event_types(ctx), ["phase", "phase", "HANDOFF_READY"])
        ready = events_of(ctx, "HANDOFF_READY")
        self.assertEqual(len(ready), 1)
        message, data = ready[0]
        self.assertIn("HANDOFF.md 已就绪", message)
        self.assertIn(f"{len(expected.encode('utf-8'))} 字节", message)
        self.assertIn("80 轮", message)
        self.assertNotIn("handoffContent", data)
        self.assertEqual(data["handoffSha256"], result["handoffSha256"])
        self.assertEqual(data["handoffTurns"], 80)
        self.assertEqual(data["handoffCount"], 1)
        self.assertIs(data["handoffPushed"], True)
        self.assertIs(data["handoffChanged"], True)
        self.assertEqual(data["commitSha"], "newsha")
        self.assertEqual(events_of(ctx, "phase")[0][1]["phase"], "commit")
        self.assertEqual(events_of(ctx, "phase")[1][1]["phase"], "push")
        self._assert_no_sensitive(result, ctx)
        ex.git.remove_worktree.assert_called_once_with(Path("/repo"), self.wt)

    def test_valid_handoff_below_threshold_is_still_ready(self):
        ex = self._executor()
        ctx = self._ctx()
        meta = {"turns": 3, "inputTokens": 100, "outputTokens": 20,
                "totalTokens": 120, "model": "claude-opus-5"}

        def fake_claude(ctx_, prompt, worktree, label):
            (Path(worktree) / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
            return {"summary": "done", "_log_tail": "log", "_meta": meta}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        result, summary, _ = ex.coding(ctx)
        self.assertTrue(result["handoffReady"])
        self.assertIs(result["changed"], False)
        self.assertIs(result["pushed"], False)
        self.assertEqual(result["handoffCommitSha"], "startsha")
        self.assertIs(result["handoffPushed"], False)
        self.assertEqual(result["handoffTurns"], 3)
        self.assertEqual(result["handoffContextCount"], 100)
        ex.git.commit_and_push.assert_not_called()
        self.assertEqual(event_types(ctx), ["HANDOFF_READY"])
        self.assertEqual(events_of(ctx, "HANDOFF_READY")[0][1]["commitSha"], "startsha")
        self._assert_no_sensitive(result, ctx)

    def test_threshold_without_handoff_reports_missing_and_pushes_code(self):
        ex = self._executor()
        ctx = self._ctx()
        meta = {"turns": 78, "inputTokens": 1000, "outputTokens": 100,
                "totalTokens": 1100, "model": "claude-opus-5"}
        ex._claude = mock.MagicMock(return_value={"summary": "done", "_log_tail": "log",
                                                  "_meta": meta})
        ex.git.changed_files.return_value = [" M a.py"]
        ex.git.commit_and_push.return_value = "newsha"
        ex.git.diff_summary.return_value = "a.py | 1 +"
        with mock.patch.object(gitlab_ops, "wait_branch_pipeline") as wait_pipe, \
                mock.patch.object(gitlab_ops, "wait_preview") as wait_prev:
            result, summary, _ = ex.coding(ctx)
        self.assertIs(result["success"], False)
        self.assertIs(result["handoffReady"], False)
        self.assertIs(result["handoffMissing"], True)
        self.assertEqual(result["handoffMissingReason"], "missing")
        self.assertIn("未创建或未更新 HANDOFF.md", result["handoffMissingDetail"])
        self.assertNotIn("handoffContent", result)
        self.assertIs(result["changed"], True)
        self.assertIs(result["pushed"], True)
        self.assertEqual(result["handoffCommitSha"], "newsha")
        self.assertIs(result["handoffPushed"], True)
        self.assertEqual(result["handoffTurns"], 78)
        self.assertEqual(result["handoffCount"], 1)
        self.assertEqual(result["handoffFromJobId"], 31)
        self.assertEqual(summary, "done")
        ex.git.commit_and_push.assert_called_once()
        wait_pipe.assert_not_called()
        wait_prev.assert_not_called()
        self.assertEqual(event_types(ctx), ["phase", "phase", "HANDOFF_MISSING"])
        message, data = events_of(ctx, "HANDOFF_MISSING")[0]
        self.assertIn("HANDOFF.md 未就绪（missing）", message)
        self.assertNotIn("handoffContent", data)
        self.assertEqual(data["handoffMissingReason"], "missing")
        self.assertEqual(data["commitSha"], "newsha")
        self._assert_no_sensitive(result, ctx)

    def test_unchanged_handoff_at_threshold_counts_as_missing(self):
        (self.wt / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
        ex = self._executor()
        ctx = self._ctx()
        meta = {"turns": 80, "inputTokens": 180000, "outputTokens": 100,
                "totalTokens": 180100, "model": "claude-opus-5"}
        ex._claude = mock.MagicMock(return_value={"_log_tail": "log", "_meta": meta})
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        result, summary, _ = ex.coding(ctx)
        self.assertTrue(result["handoffMissing"])
        self.assertEqual(result["handoffMissingReason"], "missing")
        self.assertIn("基线一致", result["handoffMissingDetail"])
        self.assertIs(result["pushed"], False)
        self.assertEqual(result["commit"], "startsha")
        ex.git.commit_and_push.assert_not_called()
        self.assertEqual(summary, "达到交接阈值但 HANDOFF.md 不可用（missing）")
        self.assertEqual(event_types(ctx), ["HANDOFF_MISSING"])

    def test_invalid_handoff_missing_sections(self):
        ex = self._executor()
        ctx = self._ctx()
        meta = {"turns": 80, "inputTokens": 180000}

        def fake_claude(ctx_, prompt, worktree, label):
            (Path(worktree) / "HANDOFF.md").write_text(
                "# 标题\n## 当前总目标与验收标准\nx\n", encoding="utf-8")
            return {"_log_tail": "log", "_meta": meta}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["handoffMissing"])
        self.assertEqual(result["handoffMissingReason"], "missing_sections")
        self.assertIn("缺少章节", result["handoffMissingDetail"])
        self.assertIn("已完成改动清单", result["handoffMissingDetail"])
        ex.git.commit_and_push.assert_not_called()

    def test_invalid_handoff_too_large(self):
        self.cfg.handoff_max_bytes = 20
        ex = self._executor()
        ctx = self._ctx()
        meta = {"turns": 80, "totalTokens": 200000}

        def fake_claude(ctx_, prompt, worktree, label):
            (Path(worktree) / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
            return {"_log_tail": "log", "_meta": meta}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["handoffMissing"])
        self.assertEqual(result["handoffMissingReason"], "too_large")
        self.assertIn("bytes > 20 bytes", result["handoffMissingDetail"])
        self.assertEqual(result["handoffContextCount"], 200000)
        ex.git.commit_and_push.assert_not_called()

    def test_missing_handoff_still_returns_result_when_push_fails(self):
        ex = self._executor()
        ctx = self._ctx()
        meta = {"turns": 78, "inputTokens": 180000}
        ex._claude = mock.MagicMock(return_value={"summary": "done", "_log_tail": "log",
                                                  "_meta": meta})
        ex.git.changed_files.return_value = [" M a.py"]
        ex.git.diff_summary.return_value = "a.py | 1 +"
        ex.git.commit_and_push.side_effect = GitError("push rejected")
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["handoffMissing"])
        self.assertIs(result["pushed"], False)
        self.assertIs(result["changed"], True)
        self.assertEqual(result["handoffPushError"], "push rejected")
        self.assertEqual(result["handoffCommitSha"], "startsha")
        data = events_of(ctx, "HANDOFF_MISSING")[0][1]
        self.assertEqual(data["handoffPushError"], "push rejected")
        ex.git.remove_worktree.assert_called_once()
        self._assert_no_sensitive(result, ctx)

    def test_continuation_seeds_handoff_and_uses_fixed_prompt(self):
        ex = self._executor()
        payload = {
            "triggerType": "HANDOFF", "handoffFromJobId": 30,
            "handoffRef": "ai-job-30:HANDOFF.md", "handoffCount": 1,
            "handoffContent": FIVE_SECTIONS, "handoffSha256": "abc",
            "handoffBranch": "agent/STEADTRACK-31", "handoffCommitSha": "abc123",
            "handoffTurns": 80, "handoffInputCount": 200000,
            "handoffOutputCount": 1000, "handoffContextCount": 200000,
            "handoffModel": "claude-opus-5",
        }
        ctx = self._ctx(payload)
        seen = {}

        def fake_claude(ctx_, prompt, worktree, label):
            seen["prompt"] = prompt
            seen["content"] = (Path(worktree) / "HANDOFF.md").read_text(encoding="utf-8")
            return {"summary": "noop", "_log_tail": "log",
                    "_meta": {"turns": 2, "inputTokens": 10, "outputTokens": 5,
                              "totalTokens": 15, "model": "claude-opus-5"}}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        result, summary, _ = ex.coding(ctx)
        self.assertTrue(ctx.is_handoff_continuation)
        self.assertEqual(ctx.snapshot_commit_sha, "abc123")
        self.assertTrue(seen["prompt"].startswith("阅读 HANDOFF.md 继续执行\n"))
        self.assertIn("自动交接续接上下文", seen["prompt"])
        self.assertEqual(seen["content"], FIVE_SECTIONS.strip() + "\n")
        self.assertIs(result["noChanges"], True)
        self.assertNotIn("handoffReady", result)
        ex.git.commit_and_push.assert_not_called()
        ex.git.remove_worktree.assert_called_once()

    def test_continuation_without_content_fails_before_claude(self):
        ex = self._executor()
        ctx = self._ctx({"triggerType": "HANDOFF", "handoffFromJobId": 30,
                         "handoffRef": "ai-job-30:HANDOFF.md"})
        ex._claude = mock.MagicMock()
        with self.assertRaises(StageFailure) as raised:
            ex.coding(ctx)
        self.assertEqual(raised.exception.code, "HANDOFF_CONTENT_MISSING")
        self.assertFalse(raised.exception.retryable)
        ex._claude.assert_not_called()
        ex.git.remove_worktree.assert_called_once_with(Path("/repo"), self.wt)

    def test_continuation_increments_handoff_count_when_new_handoff_written(self):
        ex = self._executor()
        payload = {
            "triggerType": "HANDOFF", "handoffFromJobId": 30, "handoffCount": 2,
            "handoffContent": FIVE_SECTIONS, "handoffCommitSha": "abc123",
        }
        ctx = self._ctx(payload)
        updated = FIVE_SECTIONS.replace("完成功能", "第二轮完成")

        def fake_claude(ctx_, prompt, worktree, label):
            path = Path(worktree) / "HANDOFF.md"
            self.assertEqual(path.read_text(encoding="utf-8"),
                             FIVE_SECTIONS.strip() + "\n")
            path.write_text(updated, encoding="utf-8")
            return {"summary": "still going", "_log_tail": "log",
                    "_meta": {"turns": 4, "inputTokens": 50, "outputTokens": 10,
                              "totalTokens": 60, "model": "claude-opus-5"}}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["handoffReady"])
        self.assertEqual(result["handoffCount"], 3)
        self.assertEqual(result["handoffFromJobId"], 31)
        self.assertEqual(result["handoffContent"], updated.strip() + "\n")
        self.assertEqual(result["handoffTurns"], 4)
        self.assertIs(result["pushed"], False)
        ex.git.commit_and_push.assert_not_called()

    def test_claude_failure_with_valid_handoff_must_fail_and_not_report_ready(self):
        ex = self._executor()
        ctx = self._ctx()

        def fake_claude(ctx_, prompt, worktree, label):
            (Path(worktree) / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
            raise StageFailure("AI_EXECUTION_TIMEOUT", "claude timed out", retryable=True,
                               log_tail="timeout log")

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        with self.assertRaises(StageFailure) as raised:
            ex.coding(ctx)
        exc = raised.exception
        self.assertEqual(exc.code, "AI_EXECUTION_TIMEOUT")
        self.assertTrue(exc.retryable)
        self.assertIn("claude timed out", exc.message)
        self.assertIn("未完成交接文件", exc.message)
        self.assertTrue(exc.data.get("handoffDetectedOnFailure"))
        self.assertEqual(exc.data.get("handoffStatus"), "ready")
        self.assertEqual(exc.log_tail, "timeout log")
        self.assertEqual(events_of(ctx, "HANDOFF_READY"), [])
        ex.git.commit_and_push.assert_not_called()
        ex.git.remove_worktree.assert_called_once_with(Path("/repo"), self.wt)

    def test_claude_failure_without_handoff_reraises(self):
        ex = self._executor()
        ctx = self._ctx()
        ex._claude = mock.MagicMock(
            side_effect=StageFailure("CLAUDE_FAILED", "boom", retryable=False, log_tail="log"))
        with self.assertRaises(StageFailure) as raised:
            ex.coding(ctx)
        self.assertEqual(raised.exception.code, "CLAUDE_FAILED")
        self.assertFalse(raised.exception.retryable)
        self.assertEqual(event_types(ctx), [])
        ex.git.remove_worktree.assert_called_once_with(Path("/repo"), self.wt)

    def test_stale_handoff_below_threshold_is_not_treated_as_handoff(self):
        (self.wt / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
        ex = self._executor()
        ctx = self._ctx()
        ex._claude = mock.MagicMock(return_value={
            "_log_tail": "log",
            "_meta": {"turns": 3, "inputTokens": 100, "totalTokens": 120}})
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        with mock.patch.object(gitlab_ops, "wait_branch_pipeline") as wait_pipe:
            result, _, _ = ex.coding(ctx)
        self.assertIs(result["noChanges"], True)
        self.assertNotIn("handoffReady", result)
        self.assertNotIn("handoffMissing", result)
        ex.git.commit_and_push.assert_not_called()
        wait_pipe.assert_not_called()
        self.assertEqual(event_types(ctx), [])

    def test_stale_handoff_rewritten_by_claude_reports_ready(self):
        old = FIVE_SECTIONS.replace("完成功能", "旧功能")
        (self.wt / "HANDOFF.md").write_text(old, encoding="utf-8")
        ex = self._executor()
        ctx = self._ctx()

        def fake_claude(ctx_, prompt, worktree, label):
            (Path(worktree) / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
            return {"summary": "updated", "_log_tail": "log",
                    "_meta": {"turns": 5, "inputTokens": 500, "outputTokens": 50,
                              "totalTokens": 550, "model": "claude-opus-5"}}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? HANDOFF.md"]
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["handoffReady"])
        self.assertEqual(result["handoffContent"], FIVE_SECTIONS.strip() + "\n")
        self.assertEqual(result["handoffTurns"], 5)
        self.assertEqual(result["handoffCount"], 1)
        self.assertIs(result["pushed"], False)
        ex.git.commit_and_push.assert_not_called()

    def test_nested_handoff_file_is_not_protocol_handoff(self):
        ex = self._executor()
        ctx = self._ctx()

        def fake_claude(ctx_, prompt, worktree, label):
            nested = Path(worktree) / "docs"
            nested.mkdir()
            (nested / "HANDOFF.md").write_text(FIVE_SECTIONS, encoding="utf-8")
            return {"summary": "nested", "_log_tail": "log",
                    "_meta": {"turns": 80, "inputTokens": 180000}}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        ex.git.changed_files.return_value = ["?? docs/HANDOFF.md"]
        ex.git.commit_and_push.return_value = "newsha"
        ex.git.diff_summary.return_value = "docs/HANDOFF.md | 10 +"
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["handoffMissing"])
        self.assertEqual(result["handoffMissingReason"], "missing")
        self.assertIn("未创建或未更新", result["handoffMissingDetail"])
        ex.git.commit_and_push.assert_called_once()
        self.assertEqual(ex.git.commit_and_push.call_args.kwargs.get("exclude_paths"),
                         ("HANDOFF.md",))
