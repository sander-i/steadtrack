# SPDX-License-Identifier: MIT
import base64
import io
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from steadtrack_ai_executor import cli, config
from steadtrack_ai_executor.gitops import GitOps

URL = "https://gitlab.example.com/example-group/steadtrack.git"
SCOPE = "https://gitlab.example.com/"


def env_patch(**updates):
    drop = {
        "CA_BUNDLE", "STEADTRACK_CA_BUNDLE", "SSL_CERT_FILE", "GIT_SSL_CAINFO",
        "GIT_SSL_NO_VERIFY", "TLS_VERIFY", "GIT_SSL_VERIFY",
        "GIT_CONFIG_COUNT", "GIT_CONFIG_GLOBAL", "GIT_CONFIG_NOSYSTEM",
        "GITLAB_DEV_TOKEN", "GITLAB_APPROVER_TOKEN",
    }
    env = {
        k: v for k, v in os.environ.items()
        if k not in drop
        and not k.startswith("GIT_CONFIG_KEY_")
        and not k.startswith("GIT_CONFIG_VALUE_")
    }
    env.update({k: str(v) for k, v in updates.items()})
    return mock.patch.dict(os.environ, env, clear=True)


def write_config(tmp: Path, extra: str = "") -> Path:
    path = tmp / "config.env"
    path.write_text(
        "STEADTRACK_BASE_URL=https://steadtrack.example.com\n"
        "STEADTRACK_EXECUTOR_NODE_NAME=win-runner-01\n"
        "STEADTRACK_EXECUTOR_TOKEN=exec-secret-123\n"
        "STEADTRACK_EXECUTOR_WORK_ROOT=" + str(tmp / "work") + "\n"
        "STEADTRACK_EXECUTOR_PROJECTS_FILE=" + str(tmp / "projects.json") + "\n"
        "GITLAB_DEV_TOKEN=dev-secret-456\n"
        "GITLAB_APPROVER_TOKEN=appr-secret-789\n" + extra,
        encoding="utf-8",
    )
    return path


def make_ca_cfg(tmp: Path, git_ssl_verify: bool = True, tls_verify: bool = True,
                token: str = "dev-secret-456"):
    bundle = tmp / "ca" / "bundle.pem"
    bundle.parent.mkdir(parents=True, exist_ok=True)
    bundle.write_text("dummy-pem", encoding="utf-8")
    path = tmp / "config.env"
    path.write_text(
        "STEADTRACK_BASE_URL=https://steadtrack.example.com\n"
        "STEADTRACK_EXECUTOR_NODE_NAME=win-runner-01\n"
        "STEADTRACK_EXECUTOR_TOKEN=exec-secret-123\n"
        "STEADTRACK_EXECUTOR_WORK_ROOT=" + str(tmp / "work") + "\n"
        "STEADTRACK_EXECUTOR_PROJECTS_FILE=" + str(tmp / "projects.json") + "\n"
        "GITLAB_DEV_TOKEN=" + token + "\n"
        "GITLAB_APPROVER_TOKEN=appr-secret-789\n"
        f"TLS_VERIFY={str(tls_verify).lower()}\n"
        f"GIT_SSL_VERIFY={str(git_ssl_verify).lower()}\n"
        f"CA_BUNDLE={bundle}\n",
        encoding="utf-8",
    )
    with env_patch():
        cfg = config.load_config(path)
    return cfg, bundle


def env_config(env: dict[str, str]) -> list[tuple[str, str]]:
    count = int(env.get("GIT_CONFIG_COUNT", "0") or "0")
    return [
        (env.get(f"GIT_CONFIG_KEY_{i}", ""), env.get(f"GIT_CONFIG_VALUE_{i}", ""))
        for i in range(count)
    ]


class GitAuthEnvTests(unittest.TestCase):
    def test_ssl_verify_true_injects_ca_env_and_url_scoped_config(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, bundle = make_ca_cfg(Path(d))
            ops = GitOps(cfg)
            with env_patch():
                env = ops._auth_env(URL)
            entries = env_config(env)
            configs = dict(entries)
            self.assertEqual(env.get("GIT_SSL_CAINFO"), str(bundle))
            self.assertNotIn("GIT_SSL_NO_VERIFY", env)
            self.assertEqual(len(entries), 4)
            self.assertEqual(configs.get("credential.helper"), "")
            self.assertEqual(configs.get("http.sslCAInfo"), str(bundle))
            self.assertEqual(configs.get(f"http.{SCOPE}.sslCAInfo"), str(bundle))
            expected = "Authorization: Basic " + base64.b64encode(
                b"oauth2:dev-secret-456").decode("ascii")
            self.assertEqual(configs.get(f"http.{SCOPE}.extraHeader"), expected)
            self.assertNotIn("dev-secret-456", env.values())
            self.assertNotIn("exec-secret-123", env.values())

    def test_scoped_ca_injected_even_without_token(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, bundle = make_ca_cfg(Path(d), token="")
            ops = GitOps(cfg)
            with env_patch():
                env = ops._auth_env(URL)
            entries = env_config(env)
            self.assertIn((f"http.{SCOPE}.sslCAInfo", str(bundle)), entries)
            self.assertFalse(any(key.endswith(".extraHeader") for key, _ in entries))

    def test_git_ssl_verify_false_disables_verify_without_ca_config(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, bundle = make_ca_cfg(Path(d), git_ssl_verify=False)
            ops = GitOps(cfg)
            with env_patch(GIT_SSL_CAINFO=str(bundle)):
                env = ops._auth_env(URL)
            configs = dict(env_config(env))
            self.assertEqual(env.get("GIT_SSL_NO_VERIFY"), "1")
            self.assertNotIn("GIT_SSL_CAINFO", env)
            self.assertNotIn("http.sslCAInfo", configs)
            self.assertNotIn(f"http.{SCOPE}.sslCAInfo", configs)
            self.assertIn(f"http.{SCOPE}.extraHeader", configs)

    def test_ca_bundle_only_config_auto_enables_git_ssl_cainfo(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            bundle = tmp / "ca.pem"
            bundle.write_text("dummy-pem", encoding="utf-8")
            env_path = write_config(tmp, f"CA_BUNDLE={bundle}\n")
            with env_patch():
                cfg = config.load_config(env_path)
                self.assertTrue(cfg.git_ssl_verify)
                self.assertTrue(cfg.tls_verify)
                env = GitOps(cfg)._auth_env(URL)
            configs = dict(env_config(env))
            self.assertEqual(env.get("GIT_SSL_CAINFO"), str(bundle))
            self.assertEqual(configs.get("http.sslCAInfo"), str(bundle))
            self.assertEqual(configs.get(f"http.{SCOPE}.sslCAInfo"), str(bundle))
            self.assertNotIn("GIT_SSL_NO_VERIFY", env)

    def test_ssl_verify_true_clears_inherited_no_verify_and_keeps_system_roots_when_no_bundle(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            path = write_config(tmp, "TLS_VERIFY=true\nGIT_SSL_VERIFY=true\n")
            with env_patch():
                cfg = config.load_config(path)
            self.assertIsNone(cfg.ca_bundle)
            with env_patch(GIT_SSL_NO_VERIFY="1"):
                env = GitOps(cfg)._auth_env(URL)
            configs = dict(env_config(env))
            self.assertNotIn("GIT_SSL_NO_VERIFY", env)
            self.assertNotIn("GIT_SSL_CAINFO", env)
            self.assertNotIn("http.sslCAInfo", configs)
            self.assertNotIn(f"http.{SCOPE}.sslCAInfo", configs)

    def test_inherited_git_config_entries_are_preserved_before_new_entries(self):
        with tempfile.TemporaryDirectory() as d:
            cfg, bundle = make_ca_cfg(Path(d))
            ops = GitOps(cfg)
            inherited = (
                "core.autocrlf", "false",
                f"http.{SCOPE}.sslCAInfo", "/old/bundle.pem",
            )
            with env_patch(
                GIT_CONFIG_COUNT="2",
                GIT_CONFIG_KEY_0=inherited[0], GIT_CONFIG_VALUE_0=inherited[1],
                GIT_CONFIG_KEY_1=inherited[2], GIT_CONFIG_VALUE_1=inherited[3],
            ):
                env = ops._auth_env(URL)
            entries = env_config(env)
            self.assertEqual(entries[:2], [(inherited[0], inherited[1]),
                                           (inherited[2], inherited[3])])
            self.assertIn((f"http.{SCOPE}.sslCAInfo", str(bundle)), entries[2:])

    def test_url_scoped_ca_overrides_global_stale_url_scoped_bundle(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            cfg, bundle = make_ca_cfg(tmp)
            old = tmp / "old-ca.pem"
            old.write_text("old", encoding="utf-8")
            global_cfg = tmp / "global.gitconfig"
            global_cfg.write_text(
                f'[http "{SCOPE}"]\n'
                f"\tsslCAInfo = {str(old).replace(chr(92), '/')}\n",
                encoding="utf-8",
            )
            ops = GitOps(cfg)
            with env_patch(GIT_CONFIG_GLOBAL=str(global_cfg), GIT_CONFIG_NOSYSTEM="1"):
                env = ops._auth_env(URL)
            env["GIT_CEILING_DIRECTORIES"] = str(tmp.parent)
            proc = subprocess.run(
                ["git", "config", "--get-urlmatch", "http.sslCAInfo", URL],
                cwd=str(tmp), env=env, capture_output=True, text=True,
                encoding="utf-8", errors="replace",
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            self.assertEqual(Path(proc.stdout.strip()), bundle)


class CliSummaryTests(unittest.TestCase):
    def test_check_config_prints_ca_bundle_without_secrets(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            _cfg, bundle = make_ca_cfg(tmp)
            out = io.StringIO()
            with env_patch(), mock.patch.object(cli.sys, "stdout", out):
                rc = cli.main(["check-config", "--config", str(tmp / "config.env")])
            self.assertEqual(rc, 0)
            text = out.getvalue()
            self.assertIn(f"ca_bundle={bundle}", text)
            self.assertNotIn("dev-secret-456", text)
            self.assertNotIn("exec-secret-123", text)
            self.assertNotIn("appr-secret-789", text)

    def test_check_config_prints_dash_when_ca_bundle_unset(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            env_path = write_config(
                tmp, "TLS_VERIFY=false\nGIT_SSL_VERIFY=false\n")
            out = io.StringIO()
            with env_patch(), mock.patch.object(cli.sys, "stdout", out):
                rc = cli.main(["check-config", "--config", str(env_path)])
            self.assertEqual(rc, 0)
            self.assertIn("ca_bundle=-", out.getvalue())
