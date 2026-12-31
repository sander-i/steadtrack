# SPDX-License-Identifier: MIT
"""执行器长期根治修复的专项回归单元测试。"""
from __future__ import annotations

import io
import json
import os
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

from steadtrack_ai_executor import claude_runner, gitlab_ops, handoff
from steadtrack_ai_executor.claude_runner import _BoundedByteBuffer, run_claude
from steadtrack_ai_executor.context import HeartbeatCoordinator, JobCancelled, JobContext
from steadtrack_ai_executor.daemon import ExecutorDaemon
from steadtrack_ai_executor.gitops import GitError, GitOps
from steadtrack_ai_executor.http_api import ApiError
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

GIT_BASE = [
    "git",
    "-c", "user.name=test-bot",
    "-c", "user.email=test-bot@example.com",
    "-c", "commit.gpgsign=false",
    "-c", "core.autocrlf=false",
]


class GitOpsPipeAndWorktreeTests(unittest.TestCase):
    def setUp(self):
        holder = tempfile.TemporaryDirectory(prefix="steadtrack-gitops-root-")
        self.addCleanup(holder.cleanup)
        self.tmp = Path(holder.name)
        self.cfg = make_cfg(self.tmp)
        self.git = GitOps(self.cfg)

    def test_run_rc_handles_large_stdout_and_stderr_without_pipe_deadlock(self):
        # 同时向 stdout 和 stderr 各输出 256KB（远超 OS 管道缓冲区），验证不会死锁且数据完整
        script = (
            "import sys\n"
            "chunk_out = 'O' * 4096 + '\\n'\n"
            "chunk_err = 'E' * 4096 + '\\n'\n"
            "for _ in range(64):\n"
            "    sys.stdout.write(chunk_out)\n"
            "    sys.stderr.write(chunk_err)\n"
            "sys.stdout.flush()\n"
            "sys.stderr.flush()\n"
        )
        pumps = []
        rc, out, err = self.git._run_rc(
            [sys.executable, "-c", script],
            timeout=15,
            pump=lambda: pumps.append(1),
        )
        self.assertEqual(rc, 0)
        self.assertEqual(len(out), 64 * 4097)
        self.assertEqual(len(err), 64 * 4097)

    def test_run_rc_timeout_kills_process_and_raises_git_error(self):
        script = "import time, sys\nsys.stdout.write('hi\\n'); sys.stdout.flush()\ntime.sleep(30)\n"
        started = time.monotonic()
        with self.assertRaises(GitError) as cm:
            self.git._run_rc([sys.executable, "-c", script], timeout=1)
        elapsed = time.monotonic() - started
        self.assertIn("git timeout", str(cm.exception))
        self.assertLess(elapsed, 10.0)

    def test_add_worktree_isolates_directories_for_same_job_id(self):
        repo = self.tmp / "repo"
        subprocess.run(GIT_BASE + ["init", "-q", "-b", "main", str(repo)], check=True)
        (repo / "a.txt").write_text("base\n", encoding="utf-8")
        subprocess.run(GIT_BASE + ["-C", str(repo), "add", "-A"], check=True)
        subprocess.run(GIT_BASE + ["-C", str(repo), "commit", "-q", "-m", "init"], check=True)
        sha = subprocess.check_output(
            GIT_BASE + ["-C", str(repo), "rev-parse", "HEAD"], text=True
        ).strip()

        wt1 = self.git.add_worktree(repo, 99, sha)
        wt2 = self.git.add_worktree(repo, 99, sha)
        try:
            self.assertNotEqual(wt1, wt2)
            self.assertTrue(wt1.is_dir())
            self.assertTrue(wt2.is_dir())
        finally:
            self.git.remove_worktree(repo, wt1)
            self.git.remove_worktree(repo, wt2)
        self.assertFalse(wt1.exists())
        self.assertFalse(wt2.exists())

    def test_remove_worktree_retries_logs_redacted_warning_and_removes_readonly(self):
        repo = self.tmp / "repo"
        repo.mkdir()
        wt = self.tmp / "wt-dirty"
        wt.mkdir()
        ro_file = wt / "readonly.txt"
        ro_file.write_text("locked", encoding="utf-8")
        os.chmod(ro_file, stat.S_IREAD)

        err_buf = io.StringIO()
        call_count = {"n": 0}

        def flaky_run(args, timeout=None):
            call_count["n"] += 1
            if "remove" in args:
                raise GitError("failed with secret exec-secret-123")
            return ""

        with mock.patch.object(self.git, "_run", side_effect=flaky_run), \
                mock.patch.object(sys, "stderr", err_buf):
            self.git.remove_worktree(repo, wt)

        # git worktree remove 应重试 3 次，随后回退删除只读目录并打印脱敏告警
        self.assertGreaterEqual(call_count["n"], 4)
        self.assertFalse(wt.exists())
        stderr_text = err_buf.getvalue()
        self.assertIn("git worktree remove 失败", stderr_text)
        self.assertNotIn("exec-secret-123", stderr_text)


class StripHandoffFromNewCommitsTests(unittest.TestCase):
    def setUp(self):
        holder = tempfile.TemporaryDirectory(prefix="steadtrack-strip-handoff-")
        self.addCleanup(holder.cleanup)
        self.tmp = Path(holder.name)
        self.cfg = make_cfg(self.tmp)
        self.git = GitOps(self.cfg)
        self.bare = self.tmp / "origin.git"
        self.seed = self.tmp / "seed"
        self._run(GIT_BASE + ["init", "--bare", "-q", str(self.bare)])
        self._run(GIT_BASE + ["init", "-q", "-b", "main", str(self.seed)])
        self._run(GIT_BASE + ["-C", str(self.seed), "remote", "add", "origin", str(self.bare)])
        (self.seed / "base.py").write_text("print('base')\n", encoding="utf-8")
        self._run(GIT_BASE + ["-C", str(self.seed), "add", "-A"])
        self._run(GIT_BASE + ["-C", str(self.seed), "commit", "-q", "-m", "base"])
        self._run(GIT_BASE + ["-C", str(self.seed), "push", "-q", "origin", "HEAD:refs/heads/main"])
        self.base_sha = self._out(GIT_BASE + ["-C", str(self.seed), "rev-parse", "HEAD"])

    def _run(self, cmd):
        subprocess.run(cmd, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE)

    def _out(self, cmd) -> str:
        return subprocess.check_output(cmd, text=True, encoding="utf-8").strip()

    def _tree_files(self, repo: Path, rev: str) -> list[str]:
        out = self._out(GIT_BASE + ["-C", str(repo), "ls-tree", "-r", "--name-only", rev])
        return [line for line in out.splitlines() if line.strip()]

    def _make_ctx(self):
        api = mock.MagicMock()
        api.heartbeat.return_value = {"cancelJobIds": []}
        api.event.return_value = {"cancelRequested": False}
        return JobContext(self.cfg, api, {
            "id": 77,
            "stage": "CODING",
            "projectKey": "STEADTRACK",
            "itemKey": "STEADTRACK-77",
            "payload": {
                "branch": "agent/STEADTRACK-77",
                "baseBranch": "main",
                "repositoryUrl": str(self.bare),
                "itemTitle": "测试剔除 HANDOFF",
            },
        })

    def test_strip_handoff_from_mixed_and_multi_commits_before_push(self):
        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        wt = self.git.add_worktree(repo, 77, self.base_sha)
        try:
            # 提交 1：Claude 将代码 a.py 与 HANDOFF.md 一并提交
            (wt / "a.py").write_text("x = 1\n", encoding="utf-8")
            (wt / handoff.HANDOFF_FILENAME).write_text(FIVE_SECTIONS, encoding="utf-8")
            self._run(GIT_BASE + ["-C", str(wt), "add", "-A"])
            self._run(GIT_BASE + ["-C", str(wt), "commit", "-q", "-m", "feat: add a and handoff"])
            # 提交 2：继续修改 b.py 并更新 HANDOFF.md
            (wt / "b.py").write_text("y = 2\n", encoding="utf-8")
            (wt / handoff.HANDOFF_FILENAME).write_text(FIVE_SECTIONS + "\n补充\n", encoding="utf-8")
            self._run(GIT_BASE + ["-C", str(wt), "add", "-A"])
            self._run(GIT_BASE + ["-C", str(wt), "commit", "-q", "-m", "feat: add b"])

            new_head, stripped = self.git.strip_file_from_new_commits(
                wt, self.base_sha, handoff.HANDOFF_FILENAME
            )
            self.assertTrue(stripped)
            self.assertNotEqual(new_head, self.base_sha)
            # 验证所有新提交中均彻底剔除 HANDOFF.md，且代码改动 a.py/b.py 完整保留
            commits = self._out(
                GIT_BASE + ["-C", str(wt), "rev-list", f"{self.base_sha}..{new_head}"]
            ).splitlines()
            self.assertEqual(len(commits), 2)
            for c in commits:
                self.assertNotIn(handoff.HANDOFF_FILENAME, self._tree_files(wt, c))
            self.assertEqual(sorted(self._tree_files(wt, new_head)), ["a.py", "b.py", "base.py"])
            # 本地工作区磁盘上的 HANDOFF.md 仍完好保留
            self.assertTrue((wt / handoff.HANDOFF_FILENAME).is_file())
            self.assertIn("补充", (wt / handoff.HANDOFF_FILENAME).read_text(encoding="utf-8"))
        finally:
            self.git.remove_worktree(repo, wt)

    def test_coding_strips_handoff_only_commit_and_does_not_push_remote_branch(self):
        ex = Executor(self.cfg, mock.MagicMock(), {"STEADTRACK": {"repositoryUrl": str(self.bare)}})
        ctx = self._make_ctx()

        def fake_claude(_ctx, _prompt, worktree, _label):
            # Claude 仅写入并自行 commit 了 HANDOFF.md
            (Path(worktree) / handoff.HANDOFF_FILENAME).write_text(FIVE_SECTIONS, encoding="utf-8")
            self._run(GIT_BASE + ["-C", str(worktree), "add", handoff.HANDOFF_FILENAME])
            self._run(GIT_BASE + ["-C", str(worktree), "commit", "-q", "-m", "chore: handoff"])
            return {"summary": "交接完成", "_log_tail": "log", "_meta": {"turns": 10}}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["success"])
        self.assertTrue(result["handoffReady"])
        self.assertFalse(result["pushed"])
        self.assertFalse(result["changed"])
        self.assertEqual(result["commitSha"], self.base_sha)
        # 远端分支不应被推送创建
        ls_out = self._out(GIT_BASE + ["-C", str(self.bare), "for-each-ref", "refs/heads/agent/STEADTRACK-77"])
        self.assertEqual(ls_out, "")

    def test_coding_pushes_code_without_committed_handoff_to_remote(self):
        ex = Executor(self.cfg, mock.MagicMock(), {"STEADTRACK": {"repositoryUrl": str(self.bare)}})
        ctx = self._make_ctx()

        def fake_claude(_ctx, _prompt, worktree, _label):
            (Path(worktree) / "feature.py").write_text("ok = True\n", encoding="utf-8")
            (Path(worktree) / handoff.HANDOFF_FILENAME).write_text(FIVE_SECTIONS, encoding="utf-8")
            self._run(GIT_BASE + ["-C", str(worktree), "add", "-A"])
            self._run(GIT_BASE + ["-C", str(worktree), "commit", "-q", "-m", "feat: feature + handoff"])
            return {"summary": "已完成部分功能", "_log_tail": "log", "_meta": {"turns": 12}}

        ex._claude = mock.MagicMock(side_effect=fake_claude)
        result, _, _ = ex.coding(ctx)
        self.assertTrue(result["success"])
        self.assertTrue(result["handoffReady"])
        self.assertTrue(result["pushed"])
        remote_head = self._out(
            GIT_BASE + ["-C", str(self.bare), "rev-parse", "refs/heads/agent/STEADTRACK-77"]
        )
        self.assertEqual(result["commitSha"], remote_head)
        remote_files = self._tree_files(self.bare, remote_head)
        self.assertIn("feature.py", remote_files)
        self.assertNotIn(handoff.HANDOFF_FILENAME, remote_files)


class ClaudeMemoryBoundTests(unittest.TestCase):
    def test_bounded_byte_buffer_caps_memory_and_keeps_head_and_tail(self):
        buf = _BoundedByteBuffer(max_bytes=4096)
        buf.append(b"HEAD_MARKER\n")
        for i in range(200):
            buf.append(f"line-{i:04d}-".encode("utf-8") + (b"x" * 100) + b"\n")
        buf.append(b"TAIL_MARKER\n")
        self.assertTrue(buf.truncated)
        self.assertLessEqual(buf.buffered_bytes, 4096)
        data = buf.getbytes()
        self.assertIn(b"HEAD_MARKER", data)
        self.assertIn(b"TAIL_MARKER", data)
        self.assertIn(b"truncated in memory", data)

    def test_run_claude_large_stream_bounds_memory_and_preserves_result_and_events(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            fake_cli = tmp / "fake_claude.py"
            fake_cli.write_text(
                "import json, sys\n"
                "sys.stdin.read()\n"
                "print(json.dumps({'type': 'system', 'subtype': 'init', 'model': 'claude-opus-5'}), flush=True)\n"
                "print(json.dumps({'type': 'assistant', 'message': {'content': [{'type': 'tool_use', 'id': 't1', 'name': 'Read', 'input': {'file_path': 'a.py'}}]}}), flush=True)\n"
                "pad = 'Z' * 1024\n"
                "for i in range(40):\n"
                "    print(json.dumps({'type': 'assistant', 'message': {'content': [{'type': 'text', 'text': pad}]}}), flush=True)\n"
                "print(json.dumps({'type': 'result', 'subtype': 'success', 'result': json.dumps({'summary': '大输出测试通过', 'changed': True}), 'usage': {'input_tokens': 123, 'output_tokens': 45}, 'num_turns': 7}), flush=True)\n",
                encoding="utf-8",
            )
            cfg = make_cfg(tmp)
            cfg.claude_exe = f"{sys.executable} {fake_cli}"
            cfg.claude_max_output_bytes = 4096
            events = []
            # 使用 patch 替换 build_command 以直接运行 python 脚本（兼容路径含空格）
            with mock.patch.object(
                claude_runner, "build_command", return_value=[sys.executable, str(fake_cli)]
            ):
                parsed = run_claude(
                    cfg,
                    "hello",
                    tmp,
                    pump=lambda: None,
                    check_cancel=lambda: False,
                    label="mem-test",
                    on_event=lambda et, msg, data: events.append((et, msg, data)),
                )
            self.assertEqual(parsed["summary"], "大输出测试通过")
            self.assertTrue(parsed["changed"])
            self.assertEqual(parsed["_meta"]["turns"], 7)
            self.assertEqual(parsed["_meta"]["inputTokens"], 123)
            self.assertTrue(any(e[0] == "model" for e in events))
            self.assertTrue(any(e[0] == "tool" for e in events))


class GitLabApproveAccountTests(unittest.TestCase):
    def test_approve_and_merge_uses_merge_api_not_dev_api_for_approve(self):
        ctx = SimpleNamespace(
            pump=mock.MagicMock(),
            ensure_not_cancelled=mock.MagicMock(),
            log=mock.MagicMock(),
            progress=mock.MagicMock(),
        )
        dev_api = mock.MagicMock()
        merge_api = mock.MagicMock()
        merge_api.post.return_value = {}
        merge_api.get.return_value = {
            "state": "opened",
            "detailed_merge_status": "mergeable",
            "web_url": "https://gl.example.com/mr/8",
        }
        merge_api.put.return_value = {
            "state": "merged",
            "merge_commit_sha": "abc1234567890",
            "web_url": "https://gl.example.com/mr/8",
        }

        result = gitlab_ops.approve_and_merge(ctx, dev_api, merge_api, 6, 8, wait_pipeline=False)
        self.assertEqual(result["status"], gitlab_ops.STATUS_MERGED)
        dev_api.post.assert_not_called()
        dev_api.put.assert_not_called()
        merge_api.post.assert_called_once_with(
            "/projects/6/merge_requests/8/approve", body={}, pump=ctx.pump
        )
        merge_api.put.assert_called_once()


class HeartbeatThrottleAndLeaseProtectionTests(unittest.TestCase):
    def test_shared_heartbeat_coordinator_throttles_concurrent_threads(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.heartbeat_interval_seconds = 10
            api = mock.MagicMock()
            api.heartbeat.return_value = {"cancelJobIds": [], "leaseSeconds": 60}
            coord = HeartbeatCoordinator(cfg, api)

            barrier = threading.Barrier(6)
            errors = []

            def worker(idx: int):
                try:
                    barrier.wait(timeout=5)
                    ctx = JobContext(
                        cfg, api,
                        {"id": 100 + idx, "stage": "CODING", "payload": {}},
                        heartbeat_coordinator=coord,
                    )
                    ctx.pump(force_heartbeat=False)
                except Exception as exc:
                    errors.append(exc)

            threads = [threading.Thread(target=worker, args=(i,)) for i in range(6)]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=5)

            self.assertEqual(errors, [])
            # 6 个并发线程在同一心跳窗口内仅发起 1 次真实 heartbeat HTTP 请求
            self.assertEqual(api.heartbeat.call_count, 1)

    def test_pump_raises_job_cancelled_on_http_409_lease_lost(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.heartbeat.side_effect = ApiError(409, "POST", "/ai/executor/heartbeat", "lease lost")
            ctx = JobContext(cfg, api, {"id": 55, "stage": "CODING", "payload": {}})
            with self.assertRaises(JobCancelled) as cm:
                ctx.pump(force_heartbeat=True)
            self.assertTrue(ctx.cancel_requested)
            self.assertIn("409", str(cm.exception))

    def test_event_raises_job_cancelled_on_http_409_not_running(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.event.side_effect = ApiError(409, "POST", "/ai/executor/jobs/56/events", "not RUNNING")
            ctx = JobContext(cfg, api, {"id": 56, "stage": "CODING", "payload": {}})
            with self.assertRaises(JobCancelled):
                ctx.progress("尝试上报进度")
            self.assertTrue(ctx.cancel_requested)

    def test_pump_raises_job_cancelled_after_consecutive_failures_exceed_lease(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.heartbeat_interval_seconds = 2
            api = mock.MagicMock()
            api.heartbeat.side_effect = ConnectionError("network down")
            ctx = JobContext(
                cfg, api,
                {"id": 57, "stage": "CODING", "leaseSeconds": 30, "payload": {}},
            )
            # 模拟距离上次成功心跳已超过租约时长
            ctx._last_heartbeat_success = time.monotonic() - 35
            # 前 2 次失败未达阈值（3 次），尚未抛 JobCancelled
            ctx.pump(force_heartbeat=True)
            ctx.pump(force_heartbeat=True)
            self.assertFalse(ctx.cancel_requested)
            # 第 3 次连续失败且已超过租约时长 -> 抛出 JobCancelled 主动中止
            with self.assertRaises(JobCancelled) as cm:
                ctx.pump(force_heartbeat=True)
            self.assertTrue(ctx.cancel_requested)
            self.assertIn("超过租约时长", str(cm.exception))

    def test_daemon_shares_heartbeat_coordinator_with_jobs(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.heartbeat_interval_seconds = 15
            api = mock.MagicMock()
            api.heartbeat.return_value = {"cancelJobIds": []}
            api.event.return_value = {"cancelRequested": False}
            api.complete.return_value = {"status": "SUCCEEDED"}
            daemon = ExecutorDaemon(cfg, {}, api=api)
            seen_coord = []

            def fake_execute(ctx):
                seen_coord.append(ctx.heartbeat_coordinator)
                ctx.pump(force_heartbeat=False)
                return {"success": True}, "ok", ""

            daemon.executor.execute = fake_execute  # type: ignore[method-assign]
            daemon.heartbeat_idle(force=True)
            self.assertEqual(api.heartbeat.call_count, 1)
            daemon.handle_job({"id": 88, "stage": "CODING", "projectKey": "STEADTRACK",
                               "itemKey": "STEADTRACK-88", "payload": {}})
            self.assertEqual(seen_coord, [daemon._heartbeat])
            # execute 中的非强制 pump 应被节流复用，仅 handle_job 结束前的 force_heartbeat 触发第 2 次
            self.assertEqual(api.heartbeat.call_count, 2)


if __name__ == "__main__":
    unittest.main()
