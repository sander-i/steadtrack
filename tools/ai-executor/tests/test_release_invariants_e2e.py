# SPDX-License-Identifier: MIT
"""真实 bare Git + 内嵌受控 HTTP (SteadTrack + GitLab) 端到端不变量回归测试。"""
from __future__ import annotations

import json
import os
import subprocess
import tempfile
import threading
import unittest
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

from steadtrack_ai_executor import config
from steadtrack_ai_executor.daemon import ExecutorDaemon
from steadtrack_ai_executor.gitops import BranchProtectionError, assert_writable_branch
from steadtrack_ai_executor.release_stages import ReleaseRunExecutor

GIT_BASE = [
    "git",
    "-c", "user.name=invariants-bot",
    "-c", "user.email=invariants-bot@example.test",
    "-c", "commit.gpgsign=false",
    "-c", "core.autocrlf=false",
]


class _ControlledPlatformServer:
    """在同一内嵌 ThreadingHTTPServer 中同时托管 SteadTrack 执行器协议与 GitLab v4 API。"""

    def __init__(self, bare_repo: Path, seed_repo: Path, exec_token: str, gitlab_token: str):
        self.bare_repo = bare_repo
        self.seed_repo = seed_repo
        self.exec_token = exec_token
        self.gitlab_token = gitlab_token
        self.lock = threading.Lock()
        self.release_queue: list[dict] = []
        self.completed_runs: list[dict] = []
        self.failed_runs: list[dict] = []
        self.events: list[dict] = []
        self.mrs: dict[int, dict] = {}
        self.mr_notes: dict[int, list[str]] = {}
        self.next_mr_iid = 100
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), self._make_handler())
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    @property
    def base_url(self) -> str:
        host, port = self.httpd.server_address
        return f"http://{host}:{port}"

    def close(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=3)

    def enqueue_release_run(self, run: dict) -> None:
        with self.lock:
            self.release_queue.append(run)

    def add_open_mr(self, source_branch: str, target_branch: str, sha: str, title: str = "single") -> int:
        with self.lock:
            self.next_mr_iid += 1
            iid = self.next_mr_iid
            self.mrs[iid] = {
                "iid": iid,
                "source_branch": source_branch,
                "target_branch": target_branch,
                "sha": sha,
                "title": title,
                "description": "",
                "state": "opened",
                "web_url": f"{self.base_url}/gitlab/mr/{iid}",
                "has_conflicts": False,
                "detailed_merge_status": "mergeable",
                "head_pipeline": {"id": 900 + iid, "status": "success", "web_url": f"{self.base_url}/pipe/{iid}"},
            }
            return iid

    def _merge_branch_on_bare(self, source_branch: str, target_branch: str) -> str:
        def _git(cwd: Path, *args: str) -> str:
            res = subprocess.run(
                [*GIT_BASE, "-C", str(cwd), *args],
                capture_output=True, text=True, encoding="utf-8", errors="replace",
            )
            if res.returncode != 0:
                raise RuntimeError(f"git {args} failed: {res.stderr or res.stdout}")
            return res.stdout.strip()

        _git(self.seed_repo, "fetch", "-q", "origin")
        _git(self.seed_repo, "checkout", "-q", "-B", target_branch, f"origin/{target_branch}")
        _git(self.seed_repo, "reset", "-q", "--hard", f"origin/{target_branch}")
        _git(self.seed_repo, "merge", "--no-ff", "-m", f"merge {source_branch}", f"origin/{source_branch}")
        sha = _git(self.seed_repo, "rev-parse", "HEAD")
        _git(self.seed_repo, "push", "-q", "origin", f"HEAD:refs/heads/{target_branch}")
        return sha

    def _make_handler(self):
        srv = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                return

            def _read_json(self) -> dict:
                length = int(self.headers.get("Content-Length") or "0")
                raw = self.rfile.read(length) if length > 0 else b"{}"
                return json.loads(raw.decode("utf-8")) if raw.strip() else {}

            def _send(self, status: int, body: object) -> None:
                raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def _ok(self, data: object) -> None:
                self._send(200, {"code": 0, "message": "ok", "data": data, "traceId": "e2e"})

            def _require_exec_auth(self) -> bool:
                if self.headers.get("Authorization") != f"Bearer {srv.exec_token}":
                    self._send(401, {"code": 2005, "message": "unauthorized"})
                    return False
                return True

            def _require_gitlab_auth(self) -> bool:
                if self.headers.get("PRIVATE-TOKEN") != srv.gitlab_token:
                    self._send(401, {"message": "unauthorized"})
                    return False
                return True

            def do_GET(self):
                parsed = urllib.parse.urlsplit(self.path)
                path = parsed.path
                query = urllib.parse.parse_qs(parsed.query)
                if path.startswith("/api/v4/"):
                    if not self._require_gitlab_auth():
                        return
                    if path == "/api/v4/projects/6/merge_requests":
                        state = (query.get("state") or [""])[0]
                        src = (query.get("source_branch") or [""])[0]
                        tgt = (query.get("target_branch") or [""])[0]
                        with srv.lock:
                            items = [
                                dict(m) for m in srv.mrs.values()
                                if (not state or m["state"] == state)
                                and (not src or m["source_branch"] == src)
                                and (not tgt or m["target_branch"] == tgt)
                            ]
                        self._send(200, items)
                        return
                    if path.startswith("/api/v4/projects/6/merge_requests/"):
                        iid = int(path.rsplit("/", 1)[-1])
                        with srv.lock:
                            mr = srv.mrs.get(iid)
                        if not mr:
                            self._send(404, {"message": "not found"})
                        else:
                            self._send(200, dict(mr))
                        return
                self._send(404, {"message": f"unhandled GET {path}"})

            def do_POST(self):
                path = urllib.parse.urlsplit(self.path).path
                body = self._read_json()
                if path.startswith("/api/v1/"):
                    if not self._require_exec_auth():
                        return
                    if path == "/api/v1/ai/executor/heartbeat":
                        self._ok({
                            "nodeId": 1, "nodeName": "e2e-node", "status": "ONLINE",
                            "cancelJobIds": [], "leaseSeconds": 60, "heartbeatIntervalSeconds": 2,
                            "configVersion": 1, "configEtag": '"1"',
                            "desiredConfig": {
                                "maxConcurrency": 1, "drainMode": False, "withinScheduleWindow": True,
                                "allowReleaseRuns": True, "runtimeConfig": {},
                            },
                        })
                        return
                    if path == "/api/v1/ai/executor/claim":
                        self._ok(None)
                        return
                    if path == "/api/v1/release/executor/runs/claim":
                        with srv.lock:
                            run = srv.release_queue.pop(0) if srv.release_queue else None
                        self._ok(run)
                        return
                    if path.startswith("/api/v1/release/executor/runs/") and path.endswith("/heartbeat"):
                        rid = int(path.split("/")[-2])
                        self._ok({"runId": rid, "cancelRequested": False})
                        return
                    if path.startswith("/api/v1/release/executor/runs/") and path.endswith("/events"):
                        rid = int(path.split("/")[-2])
                        with srv.lock:
                            srv.events.append({"runId": rid, **body})
                        self._ok({"runId": rid, "cancelRequested": False})
                        return
                    if path.startswith("/api/v1/release/executor/runs/") and path.endswith("/complete"):
                        rid = int(path.split("/")[-2])
                        with srv.lock:
                            srv.completed_runs.append({"runId": rid, **body})
                        self._ok({"runId": rid, "status": "SUCCEEDED", "idempotentReplay": False})
                        return
                    if path.startswith("/api/v1/release/executor/runs/") and path.endswith("/fail"):
                        rid = int(path.split("/")[-2])
                        with srv.lock:
                            srv.failed_runs.append({"runId": rid, **body})
                        self._ok({"runId": rid, "status": "FAILED", "idempotentReplay": False})
                        return
                if path.startswith("/api/v4/"):
                    if not self._require_gitlab_auth():
                        return
                    if path == "/api/v4/projects/6/merge_requests":
                        iid = srv.add_open_mr(
                            body["source_branch"], body["target_branch"], "head", body.get("title", "")
                        )
                        with srv.lock:
                            mr = dict(srv.mrs[iid])
                        self._send(201, mr)
                        return
                    if path.endswith("/notes"):
                        iid = int(path.split("/")[-2])
                        with srv.lock:
                            srv.mr_notes.setdefault(iid, []).append(body.get("body", ""))
                        self._send(201, {"id": 1})
                        return
                    if path.endswith("/approve"):
                        self._send(201, {"approved": True})
                        return
                self._send(404, {"message": f"unhandled POST {path}"})

            def do_PUT(self):
                path = urllib.parse.urlsplit(self.path).path
                body = self._read_json()
                if path.startswith("/api/v4/"):
                    if not self._require_gitlab_auth():
                        return
                    if path.endswith("/merge"):
                        iid = int(path.split("/")[-2])
                        with srv.lock:
                            mr = srv.mrs[iid]
                            src = mr["source_branch"]
                            tgt = mr["target_branch"]
                        merge_sha = srv._merge_branch_on_bare(src, tgt)
                        with srv.lock:
                            srv.mrs[iid]["state"] = "merged"
                            srv.mrs[iid]["merge_commit_sha"] = merge_sha
                            mr_out = dict(srv.mrs[iid])
                        self._send(200, mr_out)
                        return
                    if path.startswith("/api/v4/projects/6/merge_requests/"):
                        iid = int(path.rsplit("/", 1)[-1])
                        with srv.lock:
                            mr = srv.mrs[iid]
                            if body.get("state_event") == "close":
                                mr["state"] = "closed"
                            for k in ("title", "description"):
                                if k in body:
                                    mr[k] = body[k]
                            mr_out = dict(mr)
                        self._send(200, mr_out)
                        return
                self._send(404, {"message": f"unhandled PUT {path}"})

        return Handler


class ReleaseInvariantsE2ETests(unittest.TestCase):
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

        holder = tempfile.TemporaryDirectory(prefix="steadtrack-release-e2e-")
        self.addCleanup(holder.cleanup)
        self.tmp = Path(holder.name)
        self.bare = self.tmp / "origin.git"
        self.seed = self.tmp / "seed"
        self._git(self.tmp, ["init", "--bare", "-q", str(self.bare)])
        self._git(self.tmp, ["init", "-q", "-b", "main", str(self.seed)])
        self._git(self.seed, ["remote", "add", "origin", str(self.bare)])
        self._write(self.seed, "shared.txt", "line0\nbase\nend\n")
        self._write(self.seed, "README.md", "init\n")
        self._git(self.seed, ["add", "-A"])
        self._git(self.seed, ["commit", "-q", "-m", "init main"])
        self._git(self.seed, ["push", "-q", "origin", "HEAD:refs/heads/main"])
        self.base_sha = self._git(self.seed, ["rev-parse", "HEAD"])

        self.server = _ControlledPlatformServer(
            self.bare, self.seed, "exec-e2e-token", "gitlab-e2e-token"
        )
        self.addCleanup(self.server.close)

        env_file = self.tmp / "executor.env"
        env_file.write_text(
            f"STEADTRACK_BASE_URL={self.server.base_url}\n"
            "STEADTRACK_EXECUTOR_NODE_NAME=e2e-node\n"
            "STEADTRACK_EXECUTOR_TOKEN=exec-e2e-token\n"
            f"STEADTRACK_EXECUTOR_WORK_ROOT={self.tmp / 'work'}\n"
            f"STEADTRACK_EXECUTOR_PROJECTS_FILE={self.tmp / 'projects.json'}\n"
            f"GITLAB_BASE_URL={self.server.base_url}\n"
            "GITLAB_DEV_TOKEN=gitlab-e2e-token\n"
            "GITLAB_APPROVER_TOKEN=gitlab-e2e-token\n"
            "WAIT_PREVIEW=false\n",
            encoding="utf-8",
        )
        projects_data = {
            "STEADTRACK": {
                "repositoryUrl": str(self.bare),
                "gitlabProjectId": 6,
                "previewUrlTemplate": None,
            }
        }
        (self.tmp / "projects.json").write_text(json.dumps(projects_data), encoding="utf-8")
        self.cfg = config.load_config(env_file)
        self.projects = config.load_projects(self.cfg)

    def _proc(self, args: list[str], cwd: Path | None = None, check: bool = True):
        cmd = list(GIT_BASE)
        if cwd is not None:
            cmd += ["-C", str(cwd)]
        cmd += list(args)
        res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
        if check and res.returncode != 0:
            raise AssertionError(f"git failed: {' '.join(cmd)}\nstdout: {res.stdout}\nstderr: {res.stderr}")
        return res

    def _git(self, cwd: Path, args: list[str], check: bool = True) -> str:
        return self._proc(args, cwd, check).stdout.strip()

    def _write(self, root: Path, rel: str, content: str) -> None:
        p = root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")

    def make_branch(self, branch_name: str, files: dict[str, str], parent: str | None = None) -> str:
        p = parent or self.base_sha
        self._git(self.seed, ["checkout", "-q", "-B", branch_name, p])
        self._git(self.seed, ["reset", "-q", "--hard", p])
        self._git(self.seed, ["clean", "-fdq"])
        for rel, content in files.items():
            self._write(self.seed, rel, content)
        self._git(self.seed, ["add", "-A"])
        self._git(self.seed, ["commit", "-q", "-m", f"commit {branch_name}"])
        sha = self._git(self.seed, ["rev-parse", "HEAD"])
        self._git(self.seed, ["push", "-q", "origin", f"HEAD:refs/heads/{branch_name}"])
        return sha

    def bare_head(self, branch: str) -> str | None:
        res = self._proc(["rev-parse", "--verify", f"refs/heads/{branch}"], self.bare, check=False)
        return res.stdout.strip() if res.returncode == 0 else None

    def bare_tag_commit(self, tag: str) -> str | None:
        res = self._proc(["rev-parse", "--verify", f"refs/tags/{tag}^{{commit}}"], self.bare, check=False)
        return res.stdout.strip() if res.returncode == 0 else None

    def show_file(self, rev: str, path: str) -> str:
        return self._git(self.bare, ["show", f"{rev}:{path}"])

    def _repo_ctx(self) -> dict:
        return {
            "repositoryUrl": str(self.bare),
            "gitlabProjectId": "6",
            "workspacePath": None,
            "previewUrlTemplate": None,
        }

    def test_e2e_daemon_runs_5_release_types_against_bare_git_and_http_gitlab(self):
        sha1 = self.make_branch("agent/STEADTRACK-1", {"shared.txt": "line0\nfeat1\nend\n", "f1.txt": "one\n"})
        sha2 = self.make_branch("agent/STEADTRACK-2", {"shared.txt": "line0\nfeat2\nend\n", "f2.txt": "two\n"})
        sha3 = self.make_branch("feat/STEADTRACK-3", {"f3.txt": "three\n"})

        single_mr_1 = self.server.add_open_mr("agent/STEADTRACK-1", "main", sha1, "STEADTRACK-1")
        single_mr_2 = self.server.add_open_mr("agent/STEADTRACK-2", "main", sha2, "STEADTRACK-2")

        m1 = {
            "memberId": 1, "workItemId": 101, "itemKey": "STEADTRACK-1", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-1", "sourceSha": sha1, "effectiveSha": sha1,
            "changedFiles": ["shared.txt", "f1.txt"],
            "acceptanceTestCommands": ["python -c \"assert 'feat1' in open('shared.txt').read()\""],
        }
        m2 = {
            "memberId": 2, "workItemId": 102, "itemKey": "STEADTRACK-2", "producerType": "HUMAN",
            "mergeOrder": 2, "sourceBranch": "agent/STEADTRACK-2", "sourceSha": sha2, "effectiveSha": sha2,
            "changedFiles": ["shared.txt", "f2.txt"],
            "acceptanceTestCommands": ["python -c \"assert 'feat2' in open('shared.txt').read()\""],
        }
        m3 = {
            "memberId": 3, "workItemId": 103, "itemKey": "STEADTRACK-3", "producerType": "AI",
            "mergeOrder": 3, "sourceBranch": "feat/STEADTRACK-3", "sourceSha": sha3, "effectiveSha": sha3,
            "changedFiles": ["f3.txt"],
            "acceptanceTestCommands": ["python -c \"assert 'three' in open('f3.txt').read()\""],
        }

        daemon = ExecutorDaemon(self.cfg, self.projects)

        # 1) RELEASE_PRECHECK r1 -> 侦测到 m2 与 m1 冲突，bare 仓库无新增分支
        self.server.enqueue_release_run({
            "id": 1001, "runType": "RELEASE_PRECHECK", "jointIterationId": 12,
            "jointIterationKey": "JI-12", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "baseSha": self.base_sha,
                "manifestHash": "mh-r1", "members": [m1, m2, m3],
                "highRiskPathPatterns": [], "mediumRiskPathPatterns": [],
            },
        })
        daemon.run(once=True)
        pre_r1 = self.server.completed_runs[-1]["result"]
        self.assertFalse(pre_r1["passed"])
        self.assertEqual(pre_r1["l1Conflicts"][0]["itemKey"], "STEADTRACK-2")
        self.assertIsNone(self.bare_head("resolve/ji-12/STEADTRACK-2/r1"))

        # 2) RELEASE_RESOLVE r1 -> 独立分支解冲突并真实执行双方测试命令
        def fake_claude(_ctx, _prompt, worktree, _label):
            (Path(worktree) / "shared.txt").write_text("line0\nfeat1\nfeat2\nend\n", encoding="utf-8")
            return {"decisionSummary": "融合 feat1 与 feat2", "suggestedRiskLevel": "MEDIUM"}

        self.server.enqueue_release_run({
            "id": 1002, "runType": "RELEASE_RESOLVE", "jointIterationId": 12,
            "jointIterationKey": "JI-12", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "resolutionKey": "res_12_1_102",
                "resolutionBranch": "resolve/ji-12/STEADTRACK-2/r1",
                "baseRef": "main", "baseSha": self.base_sha, "resolvedAgainstHash": "hash-m1",
                "targetMember": m2, "precedingMembers": [m1], "conflictFiles": ["shared.txt"],
            },
        })
        with mock.patch.object(ReleaseRunExecutor, "_claude", side_effect=fake_claude):
            daemon.run(once=True)
        res_out = self.server.completed_runs[-1]["result"]
        self.assertTrue(res_out["resolved"])
        self.assertTrue(res_out["allTestsPassed"])
        resolved_sha = res_out["resolvedCommitSha"]
        self.assertEqual(self.bare_head("resolve/ji-12/STEADTRACK-2/r1"), resolved_sha)
        self.assertEqual(self.bare_head("agent/STEADTRACK-2"), sha2)
        self.assertEqual(self.bare_head("main"), self.base_sha)

        # 3) RELEASE_PRECHECK r2 -> 链式三方 merge-tree 通过，输出 simulatedTreeSha
        m2_r2 = dict(m2, effectiveSha=resolved_sha, resolvedAgainstHash="hash-m1")
        self.server.enqueue_release_run({
            "id": 1003, "runType": "RELEASE_PRECHECK", "jointIterationId": 12,
            "jointIterationKey": "JI-12", "revisionId": 2, "revision": 2,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "baseSha": self.base_sha,
                "manifestHash": "mh-r2", "members": [m1, m2_r2, m3],
                "highRiskPathPatterns": [], "mediumRiskPathPatterns": [],
            },
        })
        daemon.run(once=True)
        pre_r2 = self.server.completed_runs[-1]["result"]
        self.assertTrue(pre_r2["passed"])
        sim_tree = pre_r2["simulatedTreeSha"]

        # 4) RELEASE_BUILD_VERIFY r2 -> 派生只读 integration/ji-12/r2 并真实调用 HTTP GitLab 建 MR
        self.server.enqueue_release_run({
            "id": 1004, "runType": "RELEASE_BUILD_VERIFY", "jointIterationId": 12,
            "jointIterationKey": "JI-12", "revisionId": 2, "revision": 2,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "baseSha": self.base_sha,
                "manifestHash": "mh-r2", "integrationBranch": "integration/ji-12/r2",
                "createMergeRequest": True, "mrTitle": "JI-12 r2", "members": [m1, m2_r2, m3],
                "impactedTestTargets": [
                    "python -c \"assert 'feat1' in open('shared.txt').read() and 'feat2' in open('shared.txt').read() and 'three' in open('f3.txt').read()\""
                ],
                "artifactTagPrefix": "rc",
            },
        })
        daemon.run(once=True)
        build_out = self.server.completed_runs[-1]["result"]
        self.assertTrue(build_out["passed"])
        self.assertEqual(build_out["verifiedTreeSha"], sim_tree)
        int_mr_iid = build_out["mrIid"]
        self.assertIsNotNone(int_mr_iid)
        self.assertEqual(self.bare_head("integration/ji-12/r2"), build_out["integrationHeadSha"])

        # 5) RELEASE_PUBLISH r2 -> 原子合入 main，树哈希精确匹配，打 Tag，关闭 MR 并清理临时分支
        self.server.enqueue_release_run({
            "id": 1005, "runType": "RELEASE_PUBLISH", "jointIterationId": 12,
            "jointIterationKey": "JI-12", "revisionId": 2, "revision": 2,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "expectedBaseSha": self.base_sha,
                "integrationBranch": "integration/ji-12/r2",
                "expectedIntegrationHeadSha": build_out["integrationHeadSha"],
                "expectedVerifiedTreeSha": sim_tree,
                "mrIid": int_mr_iid,
                "mergeStrategy": "NO_FF",
                "releaseTag": "release/JI-12-r2",
                "artifactRef": build_out["artifactRef"],
                "cleanupBranches": ["resolve/ji-12/STEADTRACK-2/r1"],
                "closeSingleItemMrIids": [single_mr_1, single_mr_2],
            },
        })
        daemon.run(once=True)
        pub_out = self.server.completed_runs[-1]["result"]
        self.assertTrue(pub_out["published"])
        rel_commit = pub_out["releaseCommitSha"]
        self.assertEqual(pub_out["verifiedTreeSha"], sim_tree)
        self.assertEqual(self.bare_head("main"), rel_commit)
        self.assertEqual(self.bare_tag_commit("release/JI-12-r2"), rel_commit)
        self.assertIsNone(self.bare_head("integration/ji-12/r2"))
        self.assertIsNone(self.bare_head("resolve/ji-12/STEADTRACK-2/r1"))
        self.assertEqual(self.server.mrs[int_mr_iid]["state"], "closed")
        self.assertEqual(self.server.mrs[single_mr_1]["state"], "closed")
        self.assertEqual(self.server.mrs[single_mr_2]["state"], "closed")

        # 6) RELEASE_ROLLBACK -> git revert -m 1 推送回滚分支，经 HTTP GitLab 合并回 main 并打 rollback Tag
        self.server.enqueue_release_run({
            "id": 1006, "runType": "RELEASE_ROLLBACK", "jointIterationId": 12,
            "jointIterationKey": "JI-12", "revisionId": 2, "revision": 2,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "releaseCommitSha": rel_commit,
                "originalMergeStrategy": "NO_FF", "rollbackMode": "STANDARD_REVERT",
                "artifactOnly": False, "rollbackBranch": "rollback/ji-12/1735361000",
                "rollbackTag": "rollback/JI-12", "targetArtifactRef": "release:prev",
                "reason": "线上异常全体回滚",
            },
        })
        daemon.run(once=True)
        rb_out = self.server.completed_runs[-1]["result"]
        self.assertTrue(rb_out["rolledBack"])
        rb_commit = rb_out["rollbackCommitSha"]
        self.assertEqual(self.bare_head("main"), rb_commit)
        self.assertEqual(self.bare_tag_commit("rollback/JI-12"), rb_commit)
        self.assertEqual(self.show_file(rb_commit, "shared.txt"), "line0\nbase\nend")
        self.assertEqual(len(self.server.completed_runs), 6)
        self.assertEqual(self.server.failed_runs, [])

    def test_four_branch_protection_violations_fail_non_retryable_via_daemon(self):
        sha1 = self.make_branch("agent/STEADTRACK-1", {"a.txt": "a\n"})
        m1 = {
            "memberId": 1, "workItemId": 101, "itemKey": "STEADTRACK-1", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-1", "sourceSha": sha1, "effectiveSha": sha1,
        }
        daemon = ExecutorDaemon(self.cfg, self.projects)

        # 1) RELEASE_PRECHECK 只读护栏
        with self.assertRaises(BranchProtectionError):
            assert_writable_branch("RELEASE_PRECHECK", "main")

        # 2) RELEASE_RESOLVE 越界写源分支 agent/STEADTRACK-1 -> Daemon 上报 BRANCH_PROTECTED (retryable=False)
        # 3) RELEASE_BUILD_VERIFY 越界写 main -> BRANCH_PROTECTED (retryable=False)
        # 4) RELEASE_ROLLBACK 越界写 integration/ji-12/r1 -> BRANCH_PROTECTED (retryable=False)
        # 5) RELEASE_PUBLISH cleanupBranches 企图删除 main -> BRANCH_PROTECTED (retryable=False)
        violations = [
            (2001, "RELEASE_RESOLVE", {
                "repo": self._repo_ctx(), "resolutionKey": "r1",
                "resolutionBranch": "agent/STEADTRACK-1", "baseRef": "main",
                "baseSha": self.base_sha, "resolvedAgainstHash": "h",
                "targetMember": m1, "precedingMembers": [], "conflictFiles": ["a.txt"],
            }),
            (2002, "RELEASE_BUILD_VERIFY", {
                "repo": self._repo_ctx(), "baseRef": "main", "baseSha": self.base_sha,
                "manifestHash": "mh", "integrationBranch": "main", "members": [m1],
            }),
            (2003, "RELEASE_ROLLBACK", {
                "repo": self._repo_ctx(), "baseRef": "main", "releaseCommitSha": self.base_sha,
                "originalMergeStrategy": "NO_FF", "rollbackMode": "STANDARD_REVERT",
                "artifactOnly": False, "rollbackBranch": "integration/ji-12/r1",
                "rollbackTag": "rollback/JI-12",
            }),
            (2004, "RELEASE_PUBLISH", {
                "repo": self._repo_ctx(), "baseRef": "main", "expectedBaseSha": self.base_sha,
                "integrationBranch": "integration/ji-12/r1",
                "expectedIntegrationHeadSha": sha1,
                "expectedVerifiedTreeSha": self._git(self.bare, ["rev-parse", f"{sha1}^{{tree}}"]),
                "mergeStrategy": "NO_FF", "releaseTag": "release/JI-12-r1",
                "cleanupBranches": ["main"],
            }),
        ]
        for rid, rtype, payload in violations:
            self.server.enqueue_release_run({
                "id": rid, "runType": rtype, "jointIterationId": 12,
                "jointIterationKey": "JI-12", "revisionId": 1, "revision": 1,
                "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1, "payload": payload,
            })
            daemon.run(once=True)

        self.assertEqual(len(self.server.failed_runs), 4)
        for fail in self.server.failed_runs:
            self.assertEqual(fail["errorCode"], "BRANCH_PROTECTED")
            self.assertFalse(fail["retryable"])

    def test_tree_mismatch_base_drift_and_revert_reapply_preserves_code(self):
        sha1 = self.make_branch("agent/STEADTRACK-88", {"feature88.txt": "feature-88-code\n"})
        m1 = {
            "memberId": 88, "workItemId": 880, "itemKey": "STEADTRACK-88", "producerType": "AI",
            "mergeOrder": 1, "sourceBranch": "agent/STEADTRACK-88", "sourceSha": sha1, "effectiveSha": sha1,
        }
        daemon = ExecutorDaemon(self.cfg, self.projects)

        # 构建验证
        self.server.enqueue_release_run({
            "id": 3001, "runType": "RELEASE_BUILD_VERIFY", "jointIterationId": 18,
            "jointIterationKey": "JI-18", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "baseSha": self.base_sha,
                "manifestHash": "mh-18", "integrationBranch": "integration/ji-18/r1",
                "createMergeRequest": False, "members": [m1],
            },
        })
        daemon.run(once=True)
        b_res = self.server.completed_runs[-1]["result"]

        # 1) 树哈希失配 -> TREE_SHA_MISMATCH (retryable=False)
        self.server.enqueue_release_run({
            "id": 3002, "runType": "RELEASE_PUBLISH", "jointIterationId": 18,
            "jointIterationKey": "JI-18", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "expectedBaseSha": self.base_sha,
                "integrationBranch": "integration/ji-18/r1",
                "expectedIntegrationHeadSha": b_res["integrationHeadSha"],
                "expectedVerifiedTreeSha": "0" * 40,
                "mergeStrategy": "NO_FF", "releaseTag": "release/JI-18-r1",
            },
        })
        daemon.run(once=True)
        self.assertEqual(self.server.failed_runs[-1]["errorCode"], "TREE_SHA_MISMATCH")
        self.assertFalse(self.server.failed_runs[-1]["retryable"])

        # 2) 正常发布并整体回滚
        self.server.enqueue_release_run({
            "id": 3003, "runType": "RELEASE_PUBLISH", "jointIterationId": 18,
            "jointIterationKey": "JI-18", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "expectedBaseSha": self.base_sha,
                "integrationBranch": "integration/ji-18/r1",
                "expectedIntegrationHeadSha": b_res["integrationHeadSha"],
                "expectedVerifiedTreeSha": b_res["verifiedTreeSha"],
                "mergeStrategy": "NO_FF", "releaseTag": "release/JI-18-r1",
            },
        })
        daemon.run(once=True)
        rel_commit = self.server.completed_runs[-1]["result"]["releaseCommitSha"]

        self.server.enqueue_release_run({
            "id": 3004, "runType": "RELEASE_ROLLBACK", "jointIterationId": 18,
            "jointIterationKey": "JI-18", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "releaseCommitSha": rel_commit,
                "originalMergeStrategy": "NO_FF", "rollbackMode": "STANDARD_REVERT",
                "artifactOnly": False, "rollbackBranch": "rollback/ji-18/1735362000",
                "rollbackTag": "rollback/JI-18",
            },
        })
        daemon.run(once=True)
        rb_commit = self.server.completed_runs[-1]["result"]["rollbackCommitSha"]

        # 3) 基线已前进至 rb_commit，旧 expectedBaseSha 触发 BASE_SHA_DRIFT (retryable=False)
        self.server.enqueue_release_run({
            "id": 3005, "runType": "RELEASE_PUBLISH", "jointIterationId": 18,
            "jointIterationKey": "JI-18", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "expectedBaseSha": self.base_sha,
                "integrationBranch": "integration/ji-18/r1",
                "expectedIntegrationHeadSha": b_res["integrationHeadSha"],
                "expectedVerifiedTreeSha": b_res["verifiedTreeSha"],
                "mergeStrategy": "NO_FF", "releaseTag": "release/JI-18-r1-retry",
            },
        })
        daemon.run(once=True)
        self.assertEqual(self.server.failed_runs[-1]["errorCode"], "BASE_SHA_DRIFT")
        self.assertFalse(self.server.failed_runs[-1]["retryable"])

        # 4) 验证回滚后防丢代码：直接重合并旧分支 sha1 会静默丢代码，而基于最新 main cherry-pick 重放后发布完整保留代码
        direct_remerge_tree = self._git(self.bare, ["merge-tree", "--write-tree", rb_commit, sha1]).splitlines()[0]
        ls_direct = self._git(self.bare, ["ls-tree", "-r", "--name-only", direct_remerge_tree]).splitlines()
        self.assertNotIn("feature88.txt", ls_direct)

        self._git(self.seed, ["checkout", "-q", "-B", "reapply/steadtrack-88", rb_commit])
        self._git(self.seed, ["cherry-pick", sha1])
        reapply_sha = self._git(self.seed, ["rev-parse", "HEAD"])
        self._git(self.seed, ["push", "-q", "origin", f"HEAD:refs/heads/reapply/steadtrack-88"])

        m1_reapply = dict(m1, sourceBranch="reapply/steadtrack-88", sourceSha=reapply_sha, effectiveSha=reapply_sha)
        self.server.enqueue_release_run({
            "id": 3006, "runType": "RELEASE_BUILD_VERIFY", "jointIterationId": 19,
            "jointIterationKey": "JI-19", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "baseSha": rb_commit,
                "manifestHash": "mh-19", "integrationBranch": "integration/ji-19/r1",
                "createMergeRequest": False, "members": [m1_reapply],
            },
        })
        daemon.run(once=True)
        b19 = self.server.completed_runs[-1]["result"]
        self.server.enqueue_release_run({
            "id": 3007, "runType": "RELEASE_PUBLISH", "jointIterationId": 19,
            "jointIterationKey": "JI-19", "revisionId": 1, "revision": 1,
            "projectId": 1, "projectKey": "STEADTRACK", "attempt": 1,
            "payload": {
                "repo": self._repo_ctx(), "baseRef": "main", "expectedBaseSha": rb_commit,
                "integrationBranch": "integration/ji-19/r1",
                "expectedIntegrationHeadSha": b19["integrationHeadSha"],
                "expectedVerifiedTreeSha": b19["verifiedTreeSha"],
                "mergeStrategy": "NO_FF", "releaseTag": "release/JI-19-r1",
            },
        })
        daemon.run(once=True)
        final_sha = self.server.completed_runs[-1]["result"]["releaseCommitSha"]
        self.assertEqual(self.show_file(final_sha, "feature88.txt"), "feature-88-code")


if __name__ == "__main__":
    unittest.main()
