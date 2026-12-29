# SPDX-License-Identifier: MIT
"""真实本地 bare Git 仓库测试：分支写保护白名单与链式内存 git merge-tree --write-tree 预检。"""
from __future__ import annotations

import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from steadtrack_ai_executor.gitops import (
    BaseShaDriftError,
    BranchProtectionError,
    GitOps,
    TreeShaMismatchError,
    assert_deletable_temp_branch,
    assert_no_reverse_merge,
    assert_writable_branch,
    extract_flyway_migration_version,
    match_path_patterns,
)
from tests.test_core import make_cfg

GIT_BASE = [
    "git",
    "-c", "user.name=test-bot",
    "-c", "user.email=test-bot@example.test",
    "-c", "commit.gpgsign=false",
    "-c", "core.autocrlf=false",
]


class BranchProtectionWhitelistTests(unittest.TestCase):
    def test_dev_branch_whitelist(self):
        self.assertEqual(
            assert_writable_branch("CODING", "agent/STEADTRACK-42", item_key="STEADTRACK-42"),
            "agent/STEADTRACK-42",
        )
        for bad in ("main", "agent/set/1", "agent/STEADTRACK-99", "integration/ji-1/r1", "resolve/ji-1/A/r1"):
            with self.subTest(bad=bad):
                with self.assertRaises(BranchProtectionError) as cm:
                    assert_writable_branch("CODING", bad, item_key="STEADTRACK-42")
                self.assertIn("BRANCH_PROTECTED", str(cm.exception))

    def test_precheck_strictly_readonly(self):
        for b in ("agent/STEADTRACK-1", "resolve/ji-1/STEADTRACK-1/r1", "integration/ji-1/r1", "main"):
            with self.assertRaises(BranchProtectionError) as cm:
                assert_writable_branch("RELEASE_PRECHECK", b)
            self.assertIn("BRANCH_PROTECTED", str(cm.exception))

    def test_resolve_branch_whitelist(self):
        self.assertEqual(
            assert_writable_branch(
                "RELEASE_RESOLVE",
                "resolve/ji-12/STEADTRACK-44/r3",
                joint_iteration_id=12,
                item_key="STEADTRACK-44",
                revision=3,
            ),
            "resolve/ji-12/STEADTRACK-44/r3",
        )
        bad_cases = [
            ("agent/STEADTRACK-44", 12, "STEADTRACK-44", 3),
            ("main", 12, "STEADTRACK-44", 3),
            ("integration/ji-12/r3", 12, "STEADTRACK-44", 3),
            ("resolve/ji-99/STEADTRACK-44/r3", 12, "STEADTRACK-44", 3),
            ("resolve/ji-12/STEADTRACK-45/r3", 12, "STEADTRACK-44", 3),
            ("resolve/ji-12/STEADTRACK-44/r2", 12, "STEADTRACK-44", 3),
            ("resolve/ji-12/STEADTRACK-44/../r3", 12, "STEADTRACK-44", 3),
        ]
        for branch, ji, ik, rev in bad_cases:
            with self.subTest(branch=branch):
                with self.assertRaises(BranchProtectionError):
                    assert_writable_branch(
                        "RELEASE_RESOLVE",
                        branch,
                        joint_iteration_id=ji,
                        item_key=ik,
                        revision=rev,
                    )

    def test_build_verify_branch_whitelist(self):
        self.assertEqual(
            assert_writable_branch(
                "RELEASE_BUILD_VERIFY",
                "integration/ji-12/r3",
                joint_iteration_id=12,
                revision=3,
            ),
            "integration/ji-12/r3",
        )
        for bad in ("main", "agent/STEADTRACK-1", "resolve/ji-12/A/r3", "integration/ji-13/r3", "integration/ji-12/r2"):
            with self.subTest(bad=bad):
                with self.assertRaises(BranchProtectionError):
                    assert_writable_branch(
                        "RELEASE_BUILD_VERIFY",
                        bad,
                        joint_iteration_id=12,
                        revision=3,
                    )

    def test_rollback_branch_whitelist(self):
        self.assertEqual(
            assert_writable_branch("RELEASE_ROLLBACK", "rollback/ji-12/1735360000", joint_iteration_id=12),
            "rollback/ji-12/1735360000",
        )
        for bad in ("main", "integration/ji-12/r1", "rollback/ji-99/123", "rollback/ji-12/"):
            with self.subTest(bad=bad):
                with self.assertRaises(BranchProtectionError):
                    assert_writable_branch("RELEASE_ROLLBACK", bad, joint_iteration_id=12)

    def test_no_reverse_merge_and_temp_delete_guard(self):
        with self.assertRaises(BranchProtectionError):
            assert_no_reverse_merge("agent/STEADTRACK-1", "main", source_branch="agent/STEADTRACK-1")
        with self.assertRaises(BranchProtectionError):
            assert_no_reverse_merge("integration/ji-1/r1", "main")
        self.assertEqual(assert_deletable_temp_branch("integration/ji-1/r1"), "integration/ji-1/r1")
        self.assertEqual(assert_deletable_temp_branch("resolve/ji-1/A/r1"), "resolve/ji-1/A/r1")
        for protected in ("main", "master", "agent/STEADTRACK-1", "release/JI-1-r1"):
            with self.assertRaises(BranchProtectionError):
                assert_deletable_temp_branch(protected)

    def test_force_push_blocked_at_gitops_command_layer(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            git = GitOps(cfg)
            for flag in ("--force", "-f", "--force-with-lease", "+HEAD:refs/heads/main"):
                with self.subTest(flag=flag):
                    with self.assertRaises(BranchProtectionError):
                        git._run_rc(["git", "push", "origin", flag])


class ChainMergeTreePrecheckTests(unittest.TestCase):
    """使用真实 bare Git 仓库测试 git merge-tree --write-tree 链式预检与静态扫描。"""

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
        holder = tempfile.TemporaryDirectory(prefix="steadtrack-chain-precheck-")
        self.addCleanup(holder.cleanup)
        self.tmp = Path(holder.name)
        self.cfg = make_cfg(self.tmp)
        self.git = GitOps(self.cfg)
        self.bare = self.tmp / "origin.git"
        self._git(self.tmp, ["init", "--bare", "-q", str(self.bare)])
        self.seed = self.tmp / "seed"
        self._git(self.tmp, ["init", "-q", "-b", "main", str(self.seed)])
        self._git(self.seed, ["remote", "add", "origin", str(self.bare)])
        self._write(self.seed, "README.md", "init\n")
        self._write(self.seed, "shared.txt", "line1\nline2\nline3\n")
        self._write(self.seed, "base_only.txt", "v0\n")
        self._git(self.seed, ["add", "-A"])
        self._git(self.seed, ["commit", "-q", "-m", "initial base"])
        self._git(self.seed, ["push", "-q", "origin", "HEAD:refs/heads/main"])
        self.old_base_sha = self._git(self.seed, ["rev-parse", "HEAD"])
        self.base_sha = self.old_base_sha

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
        path = Path(root) / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(content, bytes):
            path.write_bytes(content)
        else:
            path.write_text(str(content), encoding="utf-8")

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

    def _bare_refs(self) -> list[str]:
        out = self._git(self.bare, ["for-each-ref", "--format=%(refname) %(objectname)"])
        return sorted(line for line in out.splitlines() if line.strip())

    def test_chain_precheck_clean_merge_and_readonly_invariant(self):
        sha1 = self.make_branch("agent/STEADTRACK-1", {"mod_a/a.py": "a = 1\n"})
        sha2 = self.make_branch("agent/STEADTRACK-2", {"mod_b/b.py": "b = 2\n"})
        refs_before = self._bare_refs()

        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        result = self.git.probe_chain_merge_tree(
            repo,
            self.base_sha,
            [
                {
                    "workItemId": 101,
                    "itemKey": "STEADTRACK-1",
                    "mergeOrder": 1,
                    "sourceSha": sha1,
                    "effectiveSha": sha1,
                    "acceptanceTestCommands": ["pytest tests/a.py"],
                },
                {
                    "workItemId": 102,
                    "itemKey": "STEADTRACK-2",
                    "mergeOrder": 2,
                    "sourceSha": sha2,
                    "effectiveSha": sha2,
                    "acceptanceTestCommands": ["pytest tests/b.py"],
                },
            ],
        )

        self.assertTrue(result["passed"])
        self.assertEqual(result["baseSha"], self.base_sha)
        self.assertEqual(len(result["simulatedTreeSha"]), 40)
        self.assertEqual(result["l1Conflicts"], [])
        self.assertEqual(result["migrationCollisions"], [])
        self.assertEqual(result["unmergeableBinaryOrLockFiles"], [])
        self.assertEqual(result["suggestedRiskLevel"], "LOW")
        self.assertEqual(self._bare_refs(), refs_before)
        # 本地克隆中绝不创建任何新分支
        local_heads = self._git(repo, ["for-each-ref", "refs/heads"])
        self.assertEqual(local_heads, "")

    def test_chain_precheck_preserves_advanced_base_changes_without_false_conflict(self):
        # 成员 A、B 均从 old_base_sha 分叉；随后 main 前进修改了 base_only.txt
        sha_a = self.make_branch("agent/STEADTRACK-10", {"a.txt": "from A\n"}, parent=self.old_base_sha)
        sha_b = self.make_branch("agent/STEADTRACK-11", {"b.txt": "from B\n"}, parent=self.old_base_sha)
        new_base = self.make_branch("main", {"base_only.txt": "main_advanced\n"}, parent=self.old_base_sha)

        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        result = self.git.probe_chain_merge_tree(
            repo,
            new_base,
            [
                {"workItemId": 10, "itemKey": "STEADTRACK-10", "mergeOrder": 1, "sourceSha": sha_a, "effectiveSha": sha_a},
                {"workItemId": 11, "itemKey": "STEADTRACK-11", "mergeOrder": 2, "sourceSha": sha_b, "effectiveSha": sha_b},
            ],
        )

        self.assertTrue(result["passed"])
        sim_tree = result["simulatedTreeSha"]
        # 校验最终模拟树中 base_only.txt 严格保留 main_advanced，未被回退成 v0
        base_only_blob = self._git(repo, ["cat-file", "-p", f"{sim_tree}:base_only.txt"])
        self.assertEqual(base_only_blob, "main_advanced")
        self.assertEqual(self._git(repo, ["cat-file", "-p", f"{sim_tree}:a.txt"]), "from A")
        self.assertEqual(self._git(repo, ["cat-file", "-p", f"{sim_tree}:b.txt"]), "from B")

    def test_chain_precheck_detects_three_way_conflict_and_resolved_replay(self):
        sha1 = self.make_branch("agent/STEADTRACK-21", {"shared.txt": "by-1\nline2\nline3\n"})
        sha2 = self.make_branch("agent/STEADTRACK-22", {"shared.txt": "by-2\nline2\nline3\n"})
        sha3 = self.make_branch("agent/STEADTRACK-23", {"c.txt": "independent\n"})

        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        res_conflict = self.git.probe_chain_merge_tree(
            repo,
            self.base_sha,
            [
                {"workItemId": 21, "itemKey": "STEADTRACK-21", "mergeOrder": 1, "sourceSha": sha1, "effectiveSha": sha1},
                {"workItemId": 22, "itemKey": "STEADTRACK-22", "mergeOrder": 2, "sourceSha": sha2, "effectiveSha": sha2},
                {"workItemId": 23, "itemKey": "STEADTRACK-23", "mergeOrder": 3, "sourceSha": sha3, "effectiveSha": sha3},
            ],
        )
        self.assertFalse(res_conflict["passed"])
        self.assertIsNone(res_conflict["simulatedTreeSha"])
        self.assertEqual(len(res_conflict["l1Conflicts"]), 1)
        c0 = res_conflict["l1Conflicts"][0]
        self.assertEqual(c0["itemKey"], "STEADTRACK-22")
        self.assertEqual(c0["conflictFiles"], ["shared.txt"])
        self.assertEqual(c0["conflictWithWorkItemIds"], [21])

        # 模拟 STEADTRACK-22 在 resolve 分支合并 sha1 后解决 shared.txt
        self._git(self.seed, ["checkout", "-q", "-B", "resolve/ji-1/STEADTRACK-22/r2", sha2])
        rc_m = self._proc(["merge", "--no-ff", "--no-commit", sha1], cwd=self.seed, check=False)
        self.assertNotEqual(rc_m.returncode, 0)
        self._write(self.seed, "shared.txt", "by-1-and-2\nline2\nline3\n")
        self._git(self.seed, ["add", "-A"])
        self._git(self.seed, ["commit", "-q", "-m", "resolve sha2 against sha1"])
        resolved_sha2 = self._git(self.seed, ["rev-parse", "HEAD"])
        self._git(self.seed, ["push", "-q", "origin", f"HEAD:refs/heads/resolve/ji-1/STEADTRACK-22/r2"])

        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        res_ok = self.git.probe_chain_merge_tree(
            repo,
            self.base_sha,
            [
                {"workItemId": 21, "itemKey": "STEADTRACK-21", "mergeOrder": 1, "sourceSha": sha1, "effectiveSha": sha1},
                {"workItemId": 22, "itemKey": "STEADTRACK-22", "mergeOrder": 2, "sourceSha": sha2, "effectiveSha": resolved_sha2},
                {"workItemId": 23, "itemKey": "STEADTRACK-23", "mergeOrder": 3, "sourceSha": sha3, "effectiveSha": sha3},
            ],
        )
        self.assertTrue(res_ok["passed"])
        self.assertEqual(res_ok["l1Conflicts"], [])
        self.assertEqual(
            self._git(repo, ["cat-file", "-p", f"{res_ok['simulatedTreeSha']}:shared.txt"]),
            "by-1-and-2\nline2\nline3",
        )

    def test_flyway_migration_collision_and_binary_lock_and_risk_scan(self):
        sha1 = self.make_branch("agent/STEADTRACK-31", {
            "backend/src/main/resources/db/migration/V32__add_user.sql": "CREATE TABLE u(id int);\n",
            "package-lock.json": '{"version": 1}\n',
            "assets/logo.bin": b"\x00\x01\x02\x03",
            "src/auth/login.py": "def login():\n    return 1\n",
        })
        sha2 = self.make_branch("agent/STEADTRACK-32", {
            "backend/src/main/resources/db/migration/V32__add_order.sql": "CREATE TABLE o(id int);\n",
            "package-lock.json": '{"version": 2}\n',
            "assets/logo.bin": b"\x00\x09\x08\x07",
            "src/auth/login.py": "def login():\n    return 1\n\ndef logout():\n    return 2\n",
        })

        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        result = self.git.probe_chain_merge_tree(
            repo,
            self.base_sha,
            [
                {"workItemId": 31, "itemKey": "STEADTRACK-31", "mergeOrder": 1, "sourceSha": sha1, "effectiveSha": sha1},
                {"workItemId": 32, "itemKey": "STEADTRACK-32", "mergeOrder": 2, "sourceSha": sha2, "effectiveSha": sha2},
            ],
            high_risk_patterns=["**/db/migration/**", "src/auth/**"],
            medium_risk_patterns=["src/**"],
        )

        self.assertFalse(result["passed"])
        self.assertEqual(len(result["migrationCollisions"]), 1)
        self.assertEqual(result["migrationCollisions"][0]["migrationVersion"], "V32")
        self.assertEqual(result["migrationCollisions"][0]["workItemIds"], [31, 32])
        self.assertIn("assets/logo.bin", result["unmergeableBinaryOrLockFiles"])
        self.assertIn("package-lock.json", result["unmergeableBinaryOrLockFiles"])
        self.assertIn("src/auth/login.py", result["hitHighRiskPaths"])
        self.assertEqual(result["suggestedRiskLevel"], "HIGH")

    def test_l2_overlap_same_file_different_regions(self):
        # 在 README.md 头尾分别追加内容，Git 三方合并时可能合并或报告重叠
        self._write(self.seed, "service.py", "def f1():\n    return 1\n\n\n\n\n\n\n\ndef f2():\n    return 2\n")
        self._git(self.seed, ["checkout", "-q", "main"])
        self._git(self.seed, ["add", "-A"])
        self._git(self.seed, ["commit", "-q", "-m", "add service.py"])
        self._git(self.seed, ["push", "-q", "origin", "HEAD:refs/heads/main"])
        self.base_sha = self._git(self.seed, ["rev-parse", "HEAD"])

        sha1 = self.make_branch("agent/STEADTRACK-41", {
            "service.py": "def f1():\n    return 10\n\n\n\n\n\n\n\ndef f2():\n    return 2\n",
        })
        sha2 = self.make_branch("agent/STEADTRACK-42", {
            "service.py": "def f1():\n    return 1\n\n\n\n\n\n\n\ndef f2():\n    return 20\n",
        })
        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        result = self.git.probe_chain_merge_tree(
            repo,
            self.base_sha,
            [
                {"workItemId": 41, "itemKey": "STEADTRACK-41", "mergeOrder": 1, "sourceSha": sha1, "effectiveSha": sha1},
                {"workItemId": 42, "itemKey": "STEADTRACK-42", "mergeOrder": 2, "sourceSha": sha2, "effectiveSha": sha2},
            ],
        )
        self.assertTrue(result["passed"])
        self.assertEqual(result["suggestedRiskLevel"], "MEDIUM")
        self.assertTrue(any(ov["pathOrModule"] == "service.py" and ov["workItemIds"] == [41, 42] for ov in result["l2Overlaps"]))

    def test_atomic_merge_rejects_base_drift_and_tree_mismatch(self):
        sha1 = self.make_branch("agent/STEADTRACK-51", {"feat.txt": "hello\n"})
        self._git(self.seed, ["checkout", "-q", "-B", "integration/ji-5/r1", self.base_sha])
        self._git(self.seed, ["merge", "--no-ff", "-m", "integrate", sha1])
        int_head = self._git(self.seed, ["rev-parse", "HEAD"])
        int_tree = self._git(self.seed, ["rev-parse", "HEAD^{tree}"])
        self._git(self.seed, ["push", "-q", "origin", f"HEAD:refs/heads/integration/ji-5/r1"])

        repo = self.git.ensure_repo("STEADTRACK", str(self.bare))
        # 1) tree sha 不匹配 -> 抛出 TreeShaMismatchError
        with self.assertRaises(TreeShaMismatchError):
            self.git.merge_to_base_atomic(
                repo, "main", self.base_sha, int_head, "0" * 40,
            )

        # 2) base 分支推进 -> 抛出 BaseShaDriftError
        self.make_branch("main", {"other.txt": "drift\n"}, parent=self.base_sha)
        with self.assertRaises(BaseShaDriftError):
            self.git.merge_to_base_atomic(
                repo, "main", self.base_sha, int_head, int_tree,
            )

    def test_helpers_glob_and_flyway_regex(self):
        self.assertTrue(match_path_patterns("backend/src/db/migration/V1__init.sql", ["**/db/migration/**"]))
        self.assertFalse(match_path_patterns("backend/src/service/App.java", ["**/db/migration/**"]))
        self.assertEqual(extract_flyway_migration_version("db/migration/V32_1__fix.sql"), "V32.1")
        self.assertIsNone(extract_flyway_migration_version("db/migration/R__repeatable.sql"))

    def test_repo_dir_sanitizes_project_key_against_path_traversal(self):
        with tempfile.TemporaryDirectory() as d:
            cfg = make_cfg(Path(d))
            git = GitOps(cfg)
            repos_root = git.repos_dir.resolve(strict=False)
            for raw_key in (
                "../../etc/passwd",
                "..\\..\\Windows\\System32",
                "..",
                ".",
                "///",
                "STEADTRACK/sub:proj*?",
                "my.org/proj-1",
            ):
                with self.subTest(raw_key=raw_key):
                    target = git.repo_dir(raw_key, "https://gitlab.example.com/a/b.git")
                    resolved = target.resolve(strict=False)
                    self.assertEqual(resolved.parent, repos_root)
                    self.assertRegex(target.name, r"^[a-z0-9._-]+$")
                    self.assertNotIn("..", target.name)
            self.assertEqual(
                git.repo_dir("STEADTRACK", "https://gitlab.example.com/a/b.git").name,
                "steadtrack",
            )


if __name__ == "__main__":
    unittest.main()
