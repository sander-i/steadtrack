# SPDX-License-Identifier: MIT
import json
import os
import tempfile
import time
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

from steadtrack_ai_executor import claude_runner, config, context, gitlab_ops, prompts
from steadtrack_ai_executor.claude_runner import (
    ClaudeError,
    ClaudeTimeout,
    build_command,
    extract_result_meta,
    load_json_objects,
    parse_claude_output,
    stream_event_to_progress,
)
from steadtrack_ai_executor.context import JobCancelled, JobContext, StageFailure
from steadtrack_ai_executor.daemon import ExecutorDaemon
from steadtrack_ai_executor.gitops import GitOps
from steadtrack_ai_executor.http_api import ApiError, SteadTrackExecutorApi
from steadtrack_ai_executor.stages import Executor
from steadtrack_ai_executor.util import clean_url, extract_json_object, redact, with_auth


def make_cfg(tmp: Path):
    env = tmp / "config.env"
    env.write_text(
        "STEADTRACK_BASE_URL=https://steadtrack.example.com\n"
        "STEADTRACK_EXECUTOR_NODE_NAME=win-runner-01\n"
        "STEADTRACK_EXECUTOR_TOKEN=exec-secret-123\n"
        "STEADTRACK_EXECUTOR_WORK_ROOT=" + str(tmp / "work") + "\n"
        "STEADTRACK_EXECUTOR_PROJECTS_FILE=" + str(tmp / "projects.json") + "\n"
        "GITLAB_DEV_TOKEN=dev-secret-456\n"
        "GITLAB_APPROVER_TOKEN=appr-secret-789\n"
        "HEARTBEAT_INTERVAL_SECONDS=2\n"
        "EVENT_INTERVAL_SECONDS=5\n"
        "POLL_INTERVAL_SECONDS=1\n",
        encoding="utf-8",
    )
    (tmp / "projects.json").write_text(json.dumps({
        "STEADTRACK": {"repositoryUrl": "https://gitlab.example.com/example-group/steadtrack.git",
                   "gitlabProjectId": 6, "previewUrlTemplate": "https://preview.example.com"},
    }), encoding="utf-8")
    return config.load_config(env)


class UtilTests(unittest.TestCase):
    def test_redact_hides_secrets_and_headers(self):
        text = ("Authorization: Bearer abc.def token=exec-secret-123 "
                "https://oauth2:glpat-xyz@gitlab.example.com/x PRIVATE-TOKEN: glpat-abc")
        out = redact(text, ["exec-secret-123"])
        self.assertNotIn("exec-secret-123", out)
        self.assertNotIn("abc.def", out)
        self.assertNotIn("glpat-xyz", out)
        self.assertNotIn("glpat-abc", out)

    def test_extract_json_object_tolerates_fences_and_noise(self):
        self.assertEqual(extract_json_object('```json\n{"a": 1}\n```'), {"a": 1})
        self.assertEqual(extract_json_object('log\n{"summary": "ok", "n": {"x": 2}}\nend'),
                         {"summary": "ok", "n": {"x": 2}})
        self.assertIsNone(extract_json_object("no json here"))

    def test_url_helpers(self):
        self.assertEqual(clean_url("https://oauth2:tok@gitlab.example.com/a/b.git"),
                         "https://gitlab.example.com/a/b.git")
        self.assertEqual(with_auth("https://gitlab.example.com/a.git", "t/x"),
                         "https://oauth2:t%2Fx@gitlab.example.com/a.git")
        self.assertEqual(with_auth("https://gitlab.example.com/a.git", ""),
                         "https://gitlab.example.com/a.git")


class ConfigTests(unittest.TestCase):
    def test_load_config_and_projects(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            self.assertEqual(cfg.node_name, "win-runner-01")
            self.assertEqual(cfg.token, "exec-secret-123")
            self.assertEqual(cfg.heartbeat_interval_seconds, 2)
            self.assertEqual(set(cfg.secrets()),
                             {"exec-secret-123", "dev-secret-456", "appr-secret-789"})
            self.assertEqual(cfg.capabilities()["stages"],
                             ["CODING", "TESTING", "ACCEPTANCE", "RELEASE"])
            projects = config.load_projects(cfg)
            self.assertIn("STEADTRACK", projects)
            self.assertEqual(projects["STEADTRACK"]["gitlabProjectId"], 6)

    def test_claude_model_and_capabilities(self):
        with tempfile.TemporaryDirectory() as d, \
                mock.patch.dict(os.environ, {"CLAUDE_MODEL": "", "CLAUDE_EXTRA_ARGS": ""}):
            tmp = Path(d)
            cfg = make_cfg(tmp)
            self.assertEqual(cfg.claude_model, "")
            self.assertEqual(cfg.capabilities()["model"], "default")
            default_args = build_command(cfg, tmp / "prompt.txt")
            self.assertNotIn("--model", default_args)
            self.assertIn("stream-json", default_args)
            self.assertIn("Read,Edit,Write,Glob,Grep,Bash", default_args)
            self.assertIn("--no-session-persistence", default_args)

            env = tmp / "config.env"
            env.write_text(
                "STEADTRACK_BASE_URL=https://steadtrack.example.com\n"
                "STEADTRACK_EXECUTOR_NODE_NAME=win-runner-01\n"
                "STEADTRACK_EXECUTOR_TOKEN=exec-secret-123\n"
                "STEADTRACK_EXECUTOR_WORK_ROOT=" + str(tmp / "work") + "\n"
                "STEADTRACK_EXECUTOR_PROJECTS_FILE=" + str(tmp / "projects.json") + "\n"
                "CLAUDE_MODEL=claude-sonnet-5\n"
                "CLAUDE_EXTRA_ARGS=--max-turns 12\n",
                encoding="utf-8",
            )
            cfg = config.load_config(env)
            self.assertEqual(cfg.claude_model, "claude-sonnet-5")
            self.assertEqual(cfg.capabilities()["model"], "claude-sonnet-5")
            args = build_command(cfg, tmp / "prompt.txt")
            self.assertIn("--verbose", args)
            index = args.index("--model")
            self.assertEqual(args[index + 1], "claude-sonnet-5")
            self.assertEqual(args[-2:], ["--max-turns", "12"])

    def test_reasoning_effort_defaults_to_auto_and_passes_explicit_level(self):
        with tempfile.TemporaryDirectory() as d, \
                mock.patch.dict(os.environ, {"CLAUDE_MODEL": "", "CLAUDE_EXTRA_ARGS": ""}):
            tmp = Path(d)
            cfg = make_cfg(tmp)
            self.assertEqual(cfg.effective_reasoning_effort(), "auto")
            self.assertNotIn("--effort", build_command(cfg, tmp / "prompt.txt"))

            cfg.apply_remote_config({
                "configVersion": "2",
                "desiredConfig": {"runtimeConfig": {"reasoningEffort": "auto"}},
            })
            self.assertEqual(cfg.effective_reasoning_effort(), "auto")
            self.assertNotIn("--effort", build_command(cfg, tmp / "prompt.txt"))

            cfg.apply_remote_config({
                "configVersion": "3",
                "desiredConfig": {"runtimeConfig": {"reasoningEffort": "HIGH"}},
            })
            self.assertEqual(cfg.effective_reasoning_effort(), "high")
            args = build_command(cfg, tmp / "prompt.txt")
            effort_index = args.index("--effort")
            self.assertEqual(args[effort_index + 1], "high")
            self.assertEqual(cfg.applied_config_summary()["reasoningEffort"], "HIGH")

            # 历史节点未配置 reasoningEffort 时回退 auto，不向 CLI 传 --effort
            cfg.apply_remote_config({
                "configVersion": "4",
                "desiredConfig": {"runtimeConfig": {}},
            })
            self.assertEqual(cfg.effective_reasoning_effort(), "auto")
            self.assertNotIn("--effort", build_command(cfg, tmp / "prompt.txt"))

    def test_missing_token_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / "c.env"
            p.write_text("STEADTRACK_EXECUTOR_NODE_NAME=n1\n", encoding="utf-8")
            with mock.patch.dict(os.environ, {}, clear=True):
                with self.assertRaises(RuntimeError):
                    config.load_config(p)

    def test_child_env_strips_executor_secrets(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            env = claude_runner.child_env(cfg)
            for key in ("STEADTRACK_EXECUTOR_TOKEN", "GITLAB_DEV_TOKEN"):
                self.assertNotIn(key, env)
            self.assertNotIn("exec-secret-123", env.values())


class ClaudeParseTests(unittest.TestCase):
    def test_parse_envelope_result_string(self):
        raw = json.dumps({"type": "result", "subtype": "success",
                          "result": '{"summary":"done","changed":true}'})
        self.assertEqual(parse_claude_output(raw), {"summary": "done", "changed": True})

    def test_parse_result_dict_and_structured(self):
        self.assertEqual(parse_claude_output(json.dumps(
            {"type": "result", "result": {"summary": "x"}})), {"summary": "x"})
        self.assertEqual(parse_claude_output(json.dumps(
            {"type": "result", "structured_output": {"accepted": True}})), {"accepted": True})
        self.assertIsNone(parse_claude_output(""))

    def test_parse_stream_json_lines_with_result_envelope(self):
        raw = "\n".join([
            json.dumps({"type": "system", "subtype": "init", "model": "claude-opus-5"}),
            json.dumps({"type": "assistant", "message": {"content": [
                {"type": "tool_use", "id": "t1", "name": "Read",
                 "input": {"file_path": "a.py"}},
            ]}}),
            json.dumps({
                "type": "result", "subtype": "success",
                "result": '{"summary":"streamed","changed":true}',
                "usage": {"input_tokens": 10, "output_tokens": 5},
                "total_cost_usd": 0.0123, "duration_ms": 4200, "num_turns": 2,
            }),
        ])
        self.assertEqual(parse_claude_output(raw), {"summary": "streamed", "changed": True})
        objects = load_json_objects(raw)
        self.assertEqual(len(objects), 3)
        self.assertEqual(extract_result_meta(objects[-1]), {
            "inputTokens": 10, "outputTokens": 5, "totalTokens": 15,
            "costUsd": 0.0123, "durationMs": 4200, "turns": 2,
        })

    def test_extract_result_meta_from_model_usage(self):
        env = {
            "type": "result",
            "modelUsage": {"claude-opus-5": {
                "inputTokens": 100, "cacheReadInputTokens": 40,
                "cacheCreationInputTokens": 10, "outputTokens": 30}},
            "total_cost_usd": 1.5,
        }
        meta = extract_result_meta(env)
        self.assertEqual(meta["model"], "claude-opus-5")
        self.assertEqual(meta["inputTokens"], 150)
        self.assertEqual(meta["outputTokens"], 30)
        self.assertEqual(meta["totalTokens"], 180)
        self.assertEqual(meta["cacheReadTokens"], 40)
        self.assertEqual(meta["costUsd"], 1.5)
        self.assertEqual(extract_result_meta(None), {})
        self.assertEqual(extract_result_meta({}), {})

    def test_stream_event_to_progress_translates_model_and_tools(self):
        self.assertEqual(
            stream_event_to_progress(
                {"type": "system", "subtype": "init", "model": "claude-opus-5"}),
            [("model", "Claude 模型：claude-opus-5",
              {"model": "claude-opus-5", "phase": "claude_init"})],
        )
        cwd = Path("/tmp/repo")
        assistant = {"type": "assistant", "message": {"content": [
            {"type": "tool_use", "id": "t1", "name": "Read",
             "input": {"file_path": "/tmp/repo/src/a.py"}},
            {"type": "tool_use", "id": "t2", "name": "Bash",
             "input": {"command": "mvn  test"}},
            {"type": "tool_use", "id": "t3", "name": "Glob",
             "input": {"pattern": "**/*.java", "path": "/tmp/repo/src"}},
            {"type": "text", "text": "hi"},
        ]}}
        events = stream_event_to_progress(assistant, cwd)
        self.assertEqual(len(events), 3)
        self.assertEqual(events[0], ("tool", "读取文件 src/a.py",
                                     {"tool": "Read", "phase": "claude_tool",
                                      "toolId": "t1", "target": "src/a.py"}))
        self.assertEqual(events[1][1], "执行命令 mvn test")
        self.assertEqual(events[1][2]["toolId"], "t2")
        self.assertEqual(events[2][1], "查找文件 **/*.java @ src")
        self.assertEqual(events[2][2]["target"], "**/*.java @ src")

        no_id = {"type": "assistant", "message": {"content": [
            {"type": "tool_use", "name": "Write", "input": {"file_path": "/other/b.py"}},
        ]}}
        write_event = stream_event_to_progress(no_id, cwd)[0]
        self.assertEqual(write_event[1], "写入文件 /other/b.py")
        self.assertNotIn("toolId", write_event[2])
        self.assertEqual(stream_event_to_progress({"type": "assistant", "message": {}}), [])
        self.assertEqual(stream_event_to_progress({"type": "unknown"}), [])
        self.assertEqual(stream_event_to_progress({"type": "system", "subtype": "init"}), [])

    def test_claude_error_attrs(self):
        err = ClaudeError("x", code="AI_CODING_FAILED", retryable=True)
        self.assertTrue(err.retryable)


class ContextTests(unittest.TestCase):
    def _ctx(self, tmp):
        cfg = make_cfg(Path(tmp))
        api = mock.MagicMock()
        api.heartbeat.return_value = {"cancelJobIds": []}
        api.event.return_value = {"cancelRequested": False}
        job = {"id": 9, "stage": "CODING", "projectKey": "STEADTRACK", "itemKey": "STEADTRACK-1",
               "payload": {"branch": "agent/STEADTRACK-1", "baseBranch": "main"}}
        return cfg, api, JobContext(cfg, api, job)

    def test_heartbeat_detects_cancel(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, api, ctx = self._ctx(d)
            api.heartbeat.return_value = {"cancelJobIds": [9]}
            ctx.pump(force_heartbeat=True)
            self.assertTrue(ctx.cancel_requested)
            with self.assertRaises(JobCancelled):
                ctx.ensure_not_cancelled()

    def test_payload_string_parsed(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ctx = JobContext(cfg, mock.MagicMock(), {
                "id": 3, "stage": "TESTING", "payload": '{"branch":"agent/X"}'})
            self.assertEqual(ctx.branch, "agent/X")
            self.assertEqual(ctx.stage, "TESTING")

    def test_event_reports_cancel(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, api, ctx = self._ctx(d)
            api.event.return_value = {"cancelRequested": True}
            ctx.progress("hi")
            self.assertTrue(ctx.cancel_requested)

    def test_progress_dedups_consecutive_and_attaches_metadata(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, api, ctx = self._ctx(d)
            ctx.progress("same message")
            ctx.progress("same message")
            ctx.progress("same message")
            self.assertEqual(api.event.call_count, 1)
            job_id, event_type, message, payload = api.event.call_args[0]
            self.assertEqual((job_id, event_type, message), (9, "progress", "same message"))
            self.assertEqual(payload["stage"], "CODING")
            self.assertIn("elapsedSeconds", payload)
            ctx.progress("same message", "phase", {"phase": "claude_tool"})
            self.assertEqual(api.event.call_count, 2)
            self.assertEqual(api.event.call_args[0][1], "phase")
            self.assertEqual(api.event.call_args[0][3]["step"], "same message")
            ctx.progress("same message", "phase", {"phase": "claude_tool"})
            self.assertEqual(api.event.call_count, 2)
            ctx.progress("next message")
            self.assertEqual(api.event.call_count, 3)

    def test_progress_redacts_secrets_in_message_and_nested_data(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, api, ctx = self._ctx(d)
            ctx.progress(
                "token exec-secret-123 leaked",
                "phase",
                {"phase": "claude_tool",
                 "command": "curl -H 'token: exec-secret-123'",
                 "nested": [{"url": "https://oauth2:glpat-xyz@gitlab.example.com"}, "dev-secret-456"]},
            )
            message = api.event.call_args[0][2]
            payload = api.event.call_args[0][3]
            self.assertNotIn("exec-secret-123", message)
            dumped = json.dumps(payload)
            self.assertNotIn("exec-secret-123", dumped)
            self.assertNotIn("glpat-xyz", dumped)
            self.assertNotIn("dev-secret-456", dumped)
            self.assertEqual(payload["phase"], "claude_tool")
            self.assertEqual(payload["step"], "token *** leaked")

    def test_pump_emits_heartbeat_event(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, api, ctx = self._ctx(d)
            ctx._started = time.monotonic() - 12
            ctx._last_event = -1000.0
            ctx.pump()
            args = api.event.call_args[0]
            self.assertEqual(args[0], 9)
            self.assertEqual(args[1], "heartbeat")
            self.assertEqual(args[2], "执行中，已用时 12 秒")
            self.assertTrue(args[3]["heartbeat"])
            self.assertEqual(args[3]["current"], "开始执行 CODING")
            self.assertEqual(args[3]["elapsedSeconds"], 12)
            self.assertEqual(args[3]["stage"], "CODING")


class HttpApiTests(unittest.TestCase):
    def test_api_error_retryable(self):
        self.assertTrue(ApiError(503, "GET", "/x", "down").retryable)
        self.assertTrue(ApiError(429, "GET", "/x", "slow").retryable)
        self.assertFalse(ApiError(403, "GET", "/x", "no").retryable)

    def test_executor_api_payloads(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = SteadTrackExecutorApi(cfg)
            api.api.request = mock.MagicMock(return_value={"code": 0, "data": {"ok": True}})
            self.assertEqual(api.claim(), {"ok": True})
            api.api.request.assert_called_once_with("POST", "/ai/executor/claim",
                                                    body=None, pump=None)
            api.complete(5, {"success": True}, "done", "log")
            args = api.api.request.call_args
            self.assertEqual(args[0][0], "POST")
            self.assertEqual(args[0][1], "/ai/executor/jobs/5/complete")
            self.assertEqual(args.kwargs["body"]["summary"], "done")
            api.fail(5, "AI_CODING_FAILED", "boom", "tail", retryable=False)
            body = api.api.request.call_args.kwargs["body"]
            self.assertFalse(body["retryable"])
            self.assertEqual(body["errorCode"], "AI_CODING_FAILED")

    def test_nonzero_code_raises(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = SteadTrackExecutorApi(cfg)
            api.api.request = mock.MagicMock(return_value={"code": 2013, "message": "forbidden"})
            with self.assertRaises(ApiError) as cm:
                api.heartbeat({})
            self.assertEqual(cm.exception.code, 2013)


class GitlabOpsTests(unittest.TestCase):
    def test_render_preview(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ctx = JobContext(cfg, mock.MagicMock(), {
                "id": 1, "stage": "CODING", "projectKey": "STEADTRACK", "itemKey": "STEADTRACK-35",
                "payload": {"branch": "agent/STEADTRACK-35"}})
            self.assertEqual(
                gitlab_ops.render_preview("https://preview.example.com/{projectKey}/{itemKey}?b={branch}", ctx),
                "https://preview.example.com/steadtrack/steadtrack-35?b=agent%2FSTEADTRACK-35")

    def test_wait_preview_success_and_timeout(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.preview_timeout_seconds = 10
            ctx = JobContext(cfg, mock.MagicMock(), {"id": 1, "stage": "CODING", "payload": {}})
            with mock.patch.object(gitlab_ops, "http_ok", return_value=(True, 200)):
                gitlab_ops.wait_preview(ctx, "https://preview.example.com")
            with mock.patch.object(gitlab_ops, "http_ok", return_value=(False, 502)), \
                    mock.patch.object(gitlab_ops, "_sleep", return_value=None):
                with self.assertRaises(StageFailure) as cm:
                    gitlab_ops.wait_preview(ctx, "https://preview.example.com")
                self.assertEqual(cm.exception.code, "AI_PREVIEW_TIMEOUT")

    def test_wait_pipeline_states(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            ctx = JobContext(cfg, mock.MagicMock(), {"id": 1, "stage": "CODING", "payload": {}})
            api = mock.MagicMock()
            api.get.side_effect = [
                [{"id": 7, "sha": "abc", "status": "running", "web_url": "https://gl.example.com/p/7"}],
                {"id": 7, "status": "success", "web_url": "https://gl.example.com/p/7"},
            ]
            with mock.patch.object(gitlab_ops, "gitlab_client", return_value=api), \
                    mock.patch.object(gitlab_ops, "_sleep", return_value=None):
                out = gitlab_ops.wait_branch_pipeline(ctx, 6, "agent/A", "abc")
            self.assertEqual(out["status"], "success")
            self.assertTrue(out["found"])
            api.get.side_effect = [
                [{"id": 8, "sha": "abc", "status": "failed", "web_url": "https://gl.example.com/p/8"}],
            ]
            with mock.patch.object(gitlab_ops, "gitlab_client", return_value=api), \
                    mock.patch.object(gitlab_ops, "_sleep", return_value=None):
                with self.assertRaises(StageFailure) as cm:
                    gitlab_ops.wait_branch_pipeline(ctx, 6, "agent/A", "abc")
                self.assertEqual(cm.exception.code, "AI_PIPELINE_FAILED")


class HotConfigAndConcurrencyTests(unittest.TestCase):
    def test_heartbeat_hot_reloads_desired_config_and_reports_applied_version(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            api.heartbeat.return_value = {
                "configVersion": 3,
                "configEtag": '"node-14-v3"',
                "heartbeatIntervalSeconds": 10,
                "desiredConfig": {
                    "maxConcurrency": 4,
                    "scheduleWindow": "22:00-08:00",
                    "scheduleTimezone": "Asia/Shanghai",
                    "nightAutoAdvance": True,
                    "drainMode": False,
                    "withinScheduleWindow": True,
                    "runtimeConfig": {
                        "cliEngine": "agy",
                        "jobTimeoutMinutes": 25,
                        "allowedStages": ["CODING", "TESTING"],
                    },
                },
            }
            daemon = ExecutorDaemon(cfg, {}, api=api)
            daemon.heartbeat_idle(force=True)
            self.assertEqual(cfg.max_concurrency, 4)
            self.assertEqual(cfg.schedule_window, "22:00-08:00")
            self.assertTrue(cfg.night_auto_advance)
            self.assertEqual(cfg.claude_timeout_seconds, 1500)
            self.assertEqual(cfg.heartbeat_interval_seconds, 10)
            self.assertEqual(cfg.applied_config_version, 3)
            self.assertEqual(cfg.applied_config_etag, '"node-14-v3"')
            self.assertEqual(cfg.capabilities()["stages"], ["CODING", "TESTING"])

            # 下一次心跳应回传已生效版本号与配置摘要
            daemon.heartbeat_idle(force=True)
            _, kwargs = api.heartbeat.call_args
            self.assertEqual(kwargs["applied_config_version"], 3)
            self.assertEqual(kwargs["applied_config"]["maxConcurrency"], 4)
            self.assertEqual(kwargs["applied_config"]["scheduleWindow"], "22:00-08:00")

    def test_daemon_skips_claim_when_draining_or_outside_window(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            api = mock.MagicMock()
            daemon = ExecutorDaemon(cfg, {}, api=api)
            self.assertTrue(daemon.can_claim())

            cfg.drain_mode = True
            self.assertFalse(daemon.can_claim())
            cfg.drain_mode = False

            cfg.within_schedule_window = False
            self.assertFalse(daemon.can_claim())
            cfg.within_schedule_window = True

            cfg.runtime_config = {"executionMode": "inbox-queue"}
            self.assertFalse(daemon.can_claim())

    def test_apply_remote_config_accepts_string_long_from_jackson_and_rejects_bool(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            # 后端 JacksonConfig 将 Long 序列化为字符串，例如 "configVersion": "5"
            changed = cfg.apply_remote_config({
                "configVersion": "5",
                "configEtag": '"node-14-v5"',
                "heartbeatIntervalSeconds": "12",
                "desiredConfig": {
                    "maxConcurrency": "3",
                    "scheduleWindow": "22:00-08:00",
                    "scheduleTimezone": "Asia/Shanghai",
                    "nightAutoAdvance": True,
                    "drainMode": False,
                    "withinScheduleWindow": True,
                    "runtimeConfig": {
                        "cliEngine": "agy",
                        "jobTimeoutMinutes": "30",
                    },
                },
            })
            self.assertTrue(changed)
            self.assertEqual(cfg.applied_config_version, 5)
            self.assertEqual(cfg.max_concurrency, 3)
            self.assertEqual(cfg.heartbeat_interval_seconds, 12)
            self.assertEqual(cfg.claude_timeout_seconds, 1800)

            # 同版本再次下发返回 False；布尔值不会被误判为整数 1
            changed_again = cfg.apply_remote_config({
                "configVersion": "5",
                "desiredConfig": {"maxConcurrency": True},
            })
            self.assertFalse(changed_again)
            self.assertEqual(cfg.max_concurrency, 3)

    def test_job_context_pump_reports_applied_config_and_hot_reloads(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.applied_config_version = 2
            cfg.max_concurrency = 2
            api = mock.MagicMock()
            api.heartbeat.return_value = {
                "configVersion": "3",
                "configEtag": '"node-14-v3"',
                "cancelJobIds": [],
                "desiredConfig": {
                    "maxConcurrency": 4,
                    "scheduleWindow": "22:00-08:00",
                    "drainMode": True,
                    "withinScheduleWindow": True,
                    "runtimeConfig": {"cliEngine": "claude"},
                },
            }
            ctx = JobContext(cfg, api, {"id": 99, "stage": "CODING", "itemKey": "STEADTRACK-51"})
            ctx.pump(force_heartbeat=True)

            _, kwargs = api.heartbeat.call_args
            self.assertEqual(kwargs["applied_config_version"], 2)
            self.assertEqual(kwargs["applied_config"]["maxConcurrency"], 2)
            self.assertEqual(cfg.applied_config_version, 3)
            self.assertEqual(cfg.max_concurrency, 4)
            self.assertTrue(cfg.drain_mode)

    def test_daemon_respects_max_concurrency_limit_with_alive_workers(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.max_concurrency = 2
            api = mock.MagicMock()
            daemon = ExecutorDaemon(cfg, {}, api=api)

            alive_worker_1 = mock.MagicMock()
            alive_worker_1.is_alive.return_value = True
            alive_worker_2 = mock.MagicMock()
            alive_worker_2.is_alive.return_value = True
            daemon._workers = [alive_worker_1]
            self.assertTrue(daemon.can_claim())

            daemon._workers.append(alive_worker_2)
            self.assertFalse(daemon.can_claim())

            # 一个 worker 完成后恢复可领单
            alive_worker_1.is_alive.return_value = False
            self.assertTrue(daemon.can_claim())

    def test_hot_reload_clearing_timeout_restores_default(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            initial_timeout = cfg.claude_timeout_seconds
            cfg.apply_remote_config({
                "configVersion": "2",
                "desiredConfig": {
                    "maxConcurrency": 2,
                    "runtimeConfig": {"jobTimeoutMinutes": 25},
                },
            })
            self.assertEqual(cfg.claude_timeout_seconds, 1500)

            cfg.apply_remote_config({
                "configVersion": "3",
                "desiredConfig": {
                    "maxConcurrency": 2,
                    "runtimeConfig": {},
                },
            })
            self.assertEqual(cfg.claude_timeout_seconds, initial_timeout)

    def test_daemon_hot_scales_concurrency_from_one_while_job_running(self):
        import threading

        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            cfg.max_concurrency = 1
            cfg.poll_interval_seconds = 0.05
            cfg.heartbeat_interval_seconds = 0.05

            job1_started = threading.Event()
            job2_started = threading.Event()
            release_jobs = threading.Event()

            api = mock.MagicMock()
            hb_count = {"n": 0}

            def fake_heartbeat(*_args, **_kwargs):
                hb_count["n"] += 1
                if job1_started.is_set():
                    return {
                        "configVersion": "2",
                        "configEtag": '"node-1-v2"',
                        "desiredConfig": {
                            "maxConcurrency": 2,
                            "withinScheduleWindow": True,
                            "drainMode": False,
                            "runtimeConfig": {},
                        },
                    }
                return {
                    "configVersion": "1",
                    "configEtag": '"node-1-v1"',
                    "desiredConfig": {
                        "maxConcurrency": 1,
                        "withinScheduleWindow": True,
                        "drainMode": False,
                        "runtimeConfig": {},
                    },
                }

            api.heartbeat.side_effect = fake_heartbeat
            jobs = [{"id": 101, "stage": "CODING"}, {"id": 102, "stage": "TESTING"}]
            api.claim.side_effect = lambda: jobs.pop(0) if jobs else None

            daemon = ExecutorDaemon(cfg, {}, api=api)

            def fake_handle(job):
                if job["id"] == 101:
                    job1_started.set()
                    release_jobs.wait(timeout=5)
                elif job["id"] == 102:
                    job2_started.set()
                    daemon.stop = True
                    release_jobs.set()

            daemon.handle_job = fake_handle  # type: ignore[method-assign]
            runner = threading.Thread(target=daemon.run, kwargs={"once": False})
            runner.start()
            try:
                self.assertTrue(job1_started.wait(timeout=3), "任务 1 未启动")
                self.assertTrue(
                    job2_started.wait(timeout=3),
                    "运行中将并发从 1 热调大到 2 后未能并发领取任务 2",
                )
            finally:
                daemon.stop = True
                release_jobs.set()
                runner.join(timeout=5)
            self.assertFalse(runner.is_alive())
            self.assertEqual(cfg.max_concurrency, 2)

    def test_claude_timeout_accepts_log_tail_and_sets_timeout_code(self):
        err = ClaudeTimeout("coding timed out after 1500s", log_tail="last line of output")
        self.assertEqual(err.code, "AI_EXECUTION_TIMEOUT")
        self.assertTrue(err.retryable)
        self.assertEqual(err.log_tail, "last line of output")

    def test_gitops_serializes_same_repo_and_allows_parallel_different_repos(self):
        import threading

        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            git = GitOps(cfg)

            same_repo_in_flight = 0
            same_repo_max_overlap = 0
            overlap_guard = threading.Lock()
            first_entered = threading.Event()
            release_first = threading.Event()
            pumped = threading.Event()

            def fake_git(repo, *args, **_kwargs):
                nonlocal same_repo_in_flight, same_repo_max_overlap
                if args[:1] == ("fetch",):
                    if repo == repo_a:
                        with overlap_guard:
                            same_repo_in_flight += 1
                            same_repo_max_overlap = max(same_repo_max_overlap, same_repo_in_flight)
                        if not first_entered.is_set():
                            first_entered.set()
                            release_first.wait(timeout=3)
                        with overlap_guard:
                            same_repo_in_flight -= 1
                elif args[:2] == ("remote", "get-url"):
                    return (
                        "https://gitlab.example.com/example-group/steadtrack.git"
                        if repo == repo_a
                        else "https://gitlab.example.com/private-domain/other.git"
                    )
                return ""

            # 预建 .git 目录以跳过真实 git init
            repo_a = git.repos_dir / "steadtrack"
            (repo_a / ".git").mkdir(parents=True, exist_ok=True)
            repo_b = git.repos_dir / "other"
            (repo_b / ".git").mkdir(parents=True, exist_ok=True)

            git._git = fake_git  # type: ignore[method-assign]

            t1 = threading.Thread(
                target=git.ensure_repo,
                args=("STEADTRACK", "https://gitlab.example.com/example-group/steadtrack.git"),
            )
            t2 = threading.Thread(
                target=git.ensure_repo,
                args=("STEADTRACK", "https://gitlab.example.com/example-group/steadtrack.git"),
                kwargs={"pump": lambda: pumped.set()},
            )
            t1.start()
            self.assertTrue(first_entered.wait(timeout=2))
            t2.start()

            # 不同仓库不应被 STEADTRACK 仓库锁阻塞
            other_done = threading.Event()

            def run_other():
                git.ensure_repo("OTHER", "https://gitlab.example.com/private-domain/other.git")
                other_done.set()

            t_other = threading.Thread(target=run_other)
            t_other.start()
            self.assertTrue(other_done.wait(timeout=2), "不同仓库不应被共享锁阻塞")

            # 等待 t2 至少触发一次 pump，再释放 t1
            self.assertTrue(pumped.wait(timeout=2), "等待同仓库锁期间应持续触发 pump 保持心跳")
            release_first.set()
            t1.join(timeout=3)
            t2.join(timeout=3)
            t_other.join(timeout=3)
            self.assertEqual(same_repo_max_overlap, 1, "同一仓库的 fetch 操作必须串行化")


class _ScriptedGitLabApi:
    """Scripted GitLab API fake: returns queued items, raises queued exceptions."""

    def __init__(self, responses=None):
        self.responses = list(responses or [])
        self.calls = []

    def _next(self, method, path, **kwargs):
        self.calls.append((method, path, kwargs))
        if not self.responses:
            return {}
        item = self.responses.pop(0)
        if isinstance(item, BaseException):
            raise item
        return item

    def get(self, path, **kwargs):
        return self._next("GET", path, **kwargs)

    def post(self, path, body=None, **kwargs):
        kwargs["body"] = body
        return self._next("POST", path, **kwargs)

    def put(self, path, body=None, **kwargs):
        kwargs["body"] = body
        return self._next("PUT", path, **kwargs)


class MergeConflictFailFastTests(unittest.TestCase):
    MR_PATH = "/projects/6/merge_requests/3"
    MERGE_PATH = "/projects/6/merge_requests/3/merge"

    def _ctx(self):
        return SimpleNamespace(
            pump=mock.MagicMock(return_value={"cancelRequested": False}),
            ensure_not_cancelled=mock.MagicMock(),
            log=mock.MagicMock(),
            progress=mock.MagicMock(),
            payload={},
            item_key="STEADTRACK-1",
        )

    def test_approve_and_merge_pre_has_conflicts_raises_immediately(self):
        ctx = self._ctx()
        pre = {"state": "opened", "has_conflicts": True,
               "conflict_files": ["a.py"], "web_url": "https://gl.example.com/mr/3"}
        api = _ScriptedGitLabApi([{}, pre])
        with self.assertRaises(StageFailure) as cm:
            gitlab_ops.approve_and_merge(ctx, api, api, 6, 3, wait_pipeline=True)
        exc = cm.exception
        self.assertEqual(exc.code, "AI_RELEASE_CONFLICT")
        self.assertFalse(exc.retryable)
        self.assertIn("MR !3", exc.message)
        self.assertIn("has_conflicts=true", exc.message)
        self.assertEqual(exc.data["conflictFiles"], ["a.py"])
        self.assertEqual(exc.data["mrIid"], 3)
        self.assertEqual(exc.data["mrUrl"], "https://gl.example.com/mr/3")
        self.assertEqual([c[0] for c in api.calls], ["POST", "GET"])

    def test_approve_and_merge_pre_detailed_conflict_fetches_changes(self):
        ctx = self._ctx()
        pre = {"state": "opened", "detailed_merge_status": "conflict",
               "web_url": "https://gl.example.com/mr/3"}
        changes = {"changes": [
            {"conflict": True, "new_path": "x.py"},
            {"conflict": False, "new_path": "y.py"},
            {"conflict": True, "old_path": "z.py"},
        ]}
        api = _ScriptedGitLabApi([{}, pre, changes])
        with self.assertRaises(StageFailure) as cm:
            gitlab_ops.approve_and_merge(ctx, api, api, 6, 3, wait_pipeline=True)
        exc = cm.exception
        self.assertEqual(exc.code, "AI_RELEASE_CONFLICT")
        self.assertFalse(exc.retryable)
        self.assertIn("MR !3", exc.message)
        self.assertIn("detailed_merge_status=conflict", exc.message)
        self.assertEqual(exc.data["conflictFiles"], ["x.py", "z.py"])
        self.assertEqual(exc.data["detailedMergeStatus"], "conflict")
        self.assertEqual([c[0] for c in api.calls], ["POST", "GET", "GET"])
        self.assertEqual(api.calls[2][1], f"{self.MR_PATH}/changes")

    def test_approve_and_merge_pre_merge_error_raises(self):
        ctx = self._ctx()
        pre = {"state": "opened", "merge_error": "Conflicts detected",
               "web_url": "https://gl.example.com/mr/3"}
        api = _ScriptedGitLabApi([{}, pre, {"changes": []}])
        with self.assertRaises(StageFailure) as cm:
            gitlab_ops.approve_and_merge(ctx, api, api, 6, 3, wait_pipeline=True)
        exc = cm.exception
        self.assertEqual(exc.code, "AI_RELEASE_CONFLICT")
        self.assertFalse(exc.retryable)
        self.assertIn("merge_error=Conflicts detected", exc.message)
        self.assertEqual(exc.data["mergeError"], "Conflicts detected")
        self.assertEqual(exc.data["conflictFiles"], [])
        self.assertEqual([c[0] for c in api.calls], ["POST", "GET", "GET"])

    def test_approve_and_merge_put_response_conflict_raises(self):
        ctx = self._ctx()
        pre = {"state": "opened", "detailed_merge_status": "mergeable",
               "web_url": "https://gl.example.com/mr/3"}
        response = {"state": "opened", "has_conflicts": True,
                    "detailed_merge_status": "conflict",
                    "conflict_files": ["q.py"], "web_url": "https://gl.example.com/mr/3"}
        api = _ScriptedGitLabApi([{}, pre, response])
        with self.assertRaises(StageFailure) as cm:
            gitlab_ops.approve_and_merge(ctx, api, api, 6, 3, wait_pipeline=False)
        exc = cm.exception
        self.assertEqual(exc.code, "AI_RELEASE_CONFLICT")
        self.assertFalse(exc.retryable)
        self.assertIn("MR !3", exc.message)
        self.assertIn("detailed_merge_status=conflict", exc.message)
        self.assertEqual(exc.data["conflictFiles"], ["q.py"])
        self.assertEqual([c[0] for c in api.calls], ["POST", "GET", "PUT"])

    def test_approve_and_merge_406_reread_conflict_raises(self):
        ctx = self._ctx()
        pre = {"state": "opened", "detailed_merge_status": "mergeable",
               "web_url": "https://gl.example.com/mr/3"}
        after = {"state": "opened", "has_conflicts": True,
                 "conflict_files": ["c.py"], "web_url": "https://gl.example.com/mr/3"}
        api = _ScriptedGitLabApi([
            {}, pre, ApiError(406, "PUT", self.MERGE_PATH, "conflict"), after,
        ])
        with self.assertRaises(StageFailure) as cm:
            gitlab_ops.approve_and_merge(ctx, api, api, 6, 3, wait_pipeline=False)
        exc = cm.exception
        self.assertEqual(exc.code, "AI_RELEASE_CONFLICT")
        self.assertFalse(exc.retryable)
        self.assertIn("MR !3", exc.message)
        self.assertIn("has_conflicts=true", exc.message)
        self.assertEqual(exc.data["conflictFiles"], ["c.py"])
        self.assertEqual([c[0] for c in api.calls], ["POST", "GET", "PUT", "GET"])

    def test_wait_mr_merged_conflict_raises_without_sleeping(self):
        ctx = self._ctx()
        api = mock.MagicMock()
        api.get.return_value = {
            "state": "opened", "has_conflicts": True,
            "detailed_merge_status": "conflict", "merge_error": "boom",
            "conflict_files": ["a.py"], "web_url": "https://gl.example.com/mr/11",
        }
        with mock.patch.object(gitlab_ops, "_sleep", return_value=None) as sleep:
            with self.assertRaises(StageFailure) as cm:
                gitlab_ops.wait_mr_merged(ctx, api, 6, 11, 900)
        exc = cm.exception
        self.assertEqual(exc.code, "AI_RELEASE_CONFLICT")
        self.assertFalse(exc.retryable)
        self.assertIn("MR !11", exc.message)
        self.assertIn("detailed_merge_status=conflict", exc.message)
        self.assertIn("merge_error=boom", exc.message)
        self.assertEqual(exc.data["conflictFiles"], ["a.py"])
        self.assertEqual(exc.data["mergeError"], "boom")
        self.assertIs(exc.data["mrIid"], 11)
        api.get.assert_called_once()
        sleep.assert_not_called()

    def test_wait_mr_merged_regression_pending_then_merged(self):
        ctx = self._ctx()
        api = mock.MagicMock()
        api.get.side_effect = [
            {"state": "opened", "detailed_merge_status": "ci_still_running"},
            {"state": "merged", "merge_commit_sha": "abc123"},
        ]
        with mock.patch.object(gitlab_ops, "get_mr", side_effect=[
                {"state": "opened", "detailed_merge_status": "ci_still_running"},
                {"state": "merged", "merge_commit_sha": "abc123"}]):
            with mock.patch.object(gitlab_ops, "_sleep", return_value=None) as sleep:
                out = gitlab_ops.wait_mr_merged(ctx, api, 6, 11, 900)
        self.assertEqual(out["state"], "merged")
        self.assertEqual(out["merge_commit_sha"], "abc123")
        sleep.assert_called_once()

    def test_wait_mr_merged_regression_pending_timeout_retryable(self):
        ctx = self._ctx()
        api = mock.MagicMock()
        pending = {"state": "opened", "detailed_merge_status": "ci_still_running"}
        fake_time = mock.MagicMock()
        fake_time.monotonic.side_effect = [0, 0.5, 2.0]
        with mock.patch.object(gitlab_ops, "get_mr", return_value=pending), \
                mock.patch.object(gitlab_ops, "_sleep", return_value=None) as sleep, \
                mock.patch.object(gitlab_ops, "time", fake_time):
            with self.assertRaises(StageFailure) as cm:
                gitlab_ops.wait_mr_merged(ctx, api, 6, 11, 1)
        self.assertEqual(cm.exception.code, "AI_RELEASE_MERGE_TIMEOUT")
        self.assertTrue(cm.exception.retryable)
        self.assertIn("MR !11 not merged after 1s", cm.exception.message)
        sleep.assert_called_once()

    def test_approve_and_merge_regression_non_conflict_merged(self):
        ctx = self._ctx()
        api = _ScriptedGitLabApi([
            {},
            {"state": "opened", "detailed_merge_status": "mergeable",
             "web_url": "https://gl.example.com/mr/3"},
            {"state": "merged", "merge_commit_sha": "abc",
             "web_url": "https://gl.example.com/mr/3"},
        ])
        result = gitlab_ops.approve_and_merge(ctx, api, api, 6, 3, wait_pipeline=False)
        self.assertEqual(result["status"], gitlab_ops.STATUS_MERGED)
        self.assertEqual(result["mergeCommitSha"], "abc")
        self.assertEqual([c[0] for c in api.calls], ["POST", "GET", "PUT"])

    def test_approve_and_merge_regression_pending_not_waited_returns_pending(self):
        ctx = self._ctx()
        api = _ScriptedGitLabApi([
            {},
            {"state": "opened", "detailed_merge_status": "ci_still_running",
             "web_url": "https://gl.example.com/mr/3"},
        ])
        result = gitlab_ops.approve_and_merge(ctx, api, api, 6, 3, wait_pipeline=False)
        self.assertEqual(result["status"], gitlab_ops.STATUS_PIPELINE_PENDING)
        self.assertEqual([c[0] for c in api.calls], ["POST", "GET"])


if __name__ == "__main__":
    unittest.main()
