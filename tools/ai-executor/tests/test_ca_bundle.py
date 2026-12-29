# SPDX-License-Identifier: MIT
import base64
import os
import ssl
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from steadtrack_ai_executor import config, gitlab_ops, http_api
from steadtrack_ai_executor.context import JobContext
from steadtrack_ai_executor.http_api import (
    GitLabApi,
    JsonApi,
    SteadTrackExecutorApi,
    build_ssl_context,
)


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


def env_patch(**updates):
    drop = {
        "CA_BUNDLE", "STEADTRACK_CA_BUNDLE", "SSL_CERT_FILE", "GIT_SSL_CAINFO",
        "TLS_VERIFY", "GIT_SSL_VERIFY",
    }
    env = {k: v for k, v in os.environ.items() if k not in drop}
    env.update({k: str(v) for k, v in updates.items()})
    return mock.patch.dict(os.environ, env, clear=True)


class CaBundleConfigTests(unittest.TestCase):
    def test_ca_bundle_loaded_and_expanduser(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            home = tmp / "home"
            bundle = home / "ca" / "bundle.pem"
            bundle.parent.mkdir(parents=True)
            bundle.write_text("dummy-pem", encoding="utf-8")
            env_path = write_config(
                tmp,
                "TLS_VERIFY=true\nGIT_SSL_VERIFY=true\nCA_BUNDLE=~/ca/bundle.pem\n",
            )
            with env_patch(USERPROFILE=str(home), HOME=str(home), HOMEDRIVE="", HOMEPATH=""):
                cfg = config.load_config(env_path)
            self.assertEqual(cfg.ca_bundle, bundle)
            self.assertTrue(cfg.tls_verify)
            self.assertTrue(cfg.git_ssl_verify)

    def test_ca_bundle_env_fallback_priority_and_default(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            files = []
            for name in ("a.pem", "b.pem", "c.pem"):
                path = tmp / name
                path.write_text("dummy-pem", encoding="utf-8")
                files.append(path)
            a, b, c = files
            base = write_config(tmp)
            with env_patch(SSL_CERT_FILE=a, GIT_SSL_CAINFO=b):
                self.assertEqual(config.load_config(base).ca_bundle, a)
            with env_patch(GIT_SSL_CAINFO=b):
                self.assertEqual(config.load_config(base).ca_bundle, b)
            with env_patch(CA_BUNDLE=c, SSL_CERT_FILE=a, GIT_SSL_CAINFO=b):
                self.assertEqual(config.load_config(base).ca_bundle, c)
            with env_patch(SSL_CERT_FILE=a):
                configured_dir = tmp / "configured"
                configured_dir.mkdir()
                configured = write_config(configured_dir, f"CA_BUNDLE={c}\n")
                self.assertEqual(config.load_config(configured).ca_bundle, c)
            with env_patch():
                cfg_none = config.load_config(base)
                self.assertIsNone(cfg_none.ca_bundle)
                self.assertFalse(cfg_none.tls_verify)
                self.assertFalse(cfg_none.git_ssl_verify)

    def test_ca_bundle_auto_enables_tls_and_git_ssl_verify_unless_explicitly_disabled(self):
        import io

        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            bundle = tmp / "ca.pem"
            bundle.write_text("dummy-pem", encoding="utf-8")

            # 仅配置 CA_BUNDLE，未配置 TLS_VERIFY / GIT_SSL_VERIFY -> 自动开启校验
            cfg_file = write_config(tmp, f"CA_BUNDLE={bundle}\n")
            with env_patch():
                cfg = config.load_config(cfg_file)
            self.assertEqual(cfg.ca_bundle, bundle)
            self.assertTrue(cfg.tls_verify)
            self.assertTrue(cfg.git_ssl_verify)

            # 通过环境变量 STEADTRACK_CA_BUNDLE / SSL_CERT_FILE 配置同样自动开启校验
            base_cfg = write_config(tmp / "sub" if False else tmp)
            with env_patch(STEADTRACK_CA_BUNDLE=bundle):
                cfg_env = config.load_config(base_cfg)
            self.assertEqual(cfg_env.ca_bundle, bundle)
            self.assertTrue(cfg_env.tls_verify)
            self.assertTrue(cfg_env.git_ssl_verify)

            # 显式强制关闭 TLS_VERIFY=false 与 GIT_SSL_VERIFY=false -> 保持 false 并打印中文告警
            disabled_dir = tmp / "disabled"
            disabled_dir.mkdir()
            disabled_cfg = write_config(
                disabled_dir,
                f"CA_BUNDLE={bundle}\nTLS_VERIFY=false\nGIT_SSL_VERIFY=false\n",
            )
            err_buf = io.StringIO()
            with env_patch(), mock.patch.object(config.sys, "stderr", err_buf):
                cfg_off = config.load_config(disabled_cfg)
            self.assertEqual(cfg_off.ca_bundle, bundle)
            self.assertFalse(cfg_off.tls_verify)
            self.assertFalse(cfg_off.git_ssl_verify)
            warning_text = err_buf.getvalue()
            self.assertIn("TLS_VERIFY=false", warning_text)
            self.assertIn("GIT_SSL_VERIFY=false", warning_text)
            self.assertIn("未生效", warning_text)

    def test_missing_ca_bundle_fails_fast(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            missing = tmp / "missing.pem"
            configured = write_config(tmp, f"CA_BUNDLE={missing}\n")
            with env_patch():
                with self.assertRaises(RuntimeError) as cm:
                    config.load_config(configured)
            self.assertIn("CA bundle file not found", str(cm.exception))
            self.assertIn(str(missing), str(cm.exception))
            fallback = write_config(tmp)
            with env_patch(GIT_SSL_CAINFO=missing):
                with self.assertRaises(RuntimeError):
                    config.load_config(fallback)


class SslContextTests(unittest.TestCase):
    def test_disabled_verification_uses_cert_none(self):
        ctx = build_ssl_context(False)
        self.assertEqual(ctx.verify_mode, ssl.CERT_NONE)
        self.assertFalse(ctx.check_hostname)
        with tempfile.TemporaryDirectory() as d:
            missing = Path(d) / "missing.pem"
            ctx = build_ssl_context(False, missing)
            self.assertEqual(ctx.verify_mode, ssl.CERT_NONE)
            self.assertFalse(ctx.check_hostname)

    def test_enabled_without_bundle_uses_system_roots(self):
        ctx = build_ssl_context(True)
        self.assertEqual(ctx.verify_mode, ssl.CERT_REQUIRED)
        self.assertTrue(ctx.check_hostname)

    def test_bundle_loaded_on_default_context_without_weakening_verification(self):
        with tempfile.TemporaryDirectory() as d:
            bundle = Path(d) / "ca.pem"
            bundle.write_text("dummy", encoding="utf-8")
            fake = mock.MagicMock()
            fake.check_hostname = True
            fake.verify_mode = ssl.CERT_REQUIRED
            with mock.patch.object(ssl, "create_default_context", return_value=fake) as create:
                ctx = build_ssl_context(True, str(bundle))
            create.assert_called_once_with()
            self.assertIs(ctx, fake)
            fake.load_verify_locations.assert_called_once_with(cafile=str(bundle))
            self.assertTrue(fake.check_hostname)
            self.assertEqual(fake.verify_mode, ssl.CERT_REQUIRED)

    def test_disabled_verification_ignores_bundle(self):
        with tempfile.TemporaryDirectory() as d:
            bundle = Path(d) / "ca.pem"
            bundle.write_text("dummy", encoding="utf-8")
            fake = mock.MagicMock()
            with mock.patch.object(ssl, "create_default_context", return_value=fake):
                ctx = build_ssl_context(False, str(bundle))
            self.assertIs(ctx, fake)
            self.assertFalse(fake.check_hostname)
            self.assertEqual(fake.verify_mode, ssl.CERT_NONE)
            fake.load_verify_locations.assert_not_called()

    def test_enabled_with_bundle_rejects_missing_file(self):
        with tempfile.TemporaryDirectory() as d:
            missing = Path(d) / "missing.pem"
            with self.assertRaises(RuntimeError) as cm:
                build_ssl_context(True, str(missing))
            self.assertIn("CA bundle file not found", str(cm.exception))

    def test_enabled_with_real_ca_file_loads_successfully(self):
        enum = getattr(ssl, "enum_certificates", None)
        if not enum:
            self.skipTest("no Windows certificate store")
        der = next((cert for cert, enc, _trust in enum("ROOT") if enc == "x509_asn"), None)
        if der is None:
            self.skipTest("no DER CA certificate available")
        with tempfile.TemporaryDirectory() as d:
            bundle = Path(d) / "ca.pem"
            body = base64.encodebytes(der).decode("ascii")
            bundle.write_text(
                "-----BEGIN CERTIFICATE-----\n" + body + "-----END CERTIFICATE-----\n",
                encoding="ascii",
            )
            ctx = build_ssl_context(True, bundle)
            self.assertEqual(ctx.verify_mode, ssl.CERT_REQUIRED)
            self.assertTrue(ctx.check_hostname)


class ApiSslPropagationTests(unittest.TestCase):
    def test_steadtrack_executor_api_forwards_ca_bundle(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            bundle = tmp / "ca.pem"
            bundle.write_text("dummy", encoding="utf-8")
            cfg = config.load_config(
                write_config(tmp, f"TLS_VERIFY=true\nCA_BUNDLE={bundle}\n"))
            fake_ctx = mock.MagicMock()
            with mock.patch.object(http_api, "build_ssl_context", return_value=fake_ctx) as build:
                api = SteadTrackExecutorApi(cfg)
            build.assert_called_once_with(True, bundle)
            self.assertIs(api.api.ssl_ctx, fake_ctx)
            self.assertEqual(api.api.secrets, cfg.secrets())

    def test_json_api_and_gitlab_api_forward_ca_bundle(self):
        with tempfile.TemporaryDirectory() as d:
            bundle = Path(d) / "ca.pem"
            bundle.write_text("dummy", encoding="utf-8")
            fake_ctx = mock.MagicMock()
            with mock.patch.object(http_api, "build_ssl_context", return_value=fake_ctx) as build:
                raw = JsonApi("https://steadtrack.example.com", tls_verify=True, ca_bundle=bundle)
                gl = GitLabApi("https://gitlab.example.com", "token",
                               tls_verify=True, ca_bundle=bundle)
            self.assertIs(raw.ssl_ctx, fake_ctx)
            self.assertIs(gl.api.ssl_ctx, fake_ctx)
            self.assertEqual(build.call_args_list,
                             [mock.call(True, bundle), mock.call(True, bundle)])

    def test_gitlab_client_forwards_tls_and_ca_bundle(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            bundle = tmp / "ca.pem"
            bundle.write_text("dummy", encoding="utf-8")
            cfg = config.load_config(
                write_config(tmp, f"TLS_VERIFY=true\nCA_BUNDLE={bundle}\n"))
            fake_ctx = mock.MagicMock()
            with mock.patch.object(http_api, "build_ssl_context", return_value=fake_ctx) as build:
                api = gitlab_ops.gitlab_client(cfg, cfg.gitlab_dev_token)
            build.assert_called_once_with(True, bundle)
            self.assertIs(api.api.ssl_ctx, fake_ctx)

    def test_wait_preview_uses_configured_ssl_context_for_all_probes(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            bundle = tmp / "ca.pem"
            bundle.write_text("dummy", encoding="utf-8")
            cfg = config.load_config(write_config(
                tmp, f"TLS_VERIFY=true\nCA_BUNDLE={bundle}\nWAIT_PREVIEW=true\n"))
            ctx = JobContext(cfg, mock.MagicMock(),
                             {"id": 1, "stage": "CODING", "payload": {}})
            fake_ctx = mock.MagicMock()
            with mock.patch.object(gitlab_ops, "build_ssl_context",
                                   return_value=fake_ctx) as build, \
                    mock.patch.object(gitlab_ops, "http_ok",
                                      side_effect=[(False, 502), (True, 200)]) as ok:
                gitlab_ops.wait_preview(ctx, "https://preview.example.com")
            build.assert_called_once_with(True, bundle)
            self.assertEqual(ok.call_args_list, [
                mock.call("https://preview.example.com", ssl_ctx=fake_ctx),
                mock.call("https://preview.example.com/healthz", ssl_ctx=fake_ctx),
            ])

    def test_http_ok_uses_supplied_context_and_defaults_to_cert_none(self):
        with tempfile.TemporaryDirectory() as d:
            fake_ctx = mock.MagicMock()
            resp = mock.MagicMock()
            resp.__enter__.return_value = resp
            resp.status = 200
            with mock.patch.object(gitlab_ops.urllib.request, "urlopen",
                                   return_value=resp) as open_:
                self.assertEqual(
                    gitlab_ops.http_ok("https://preview.example.com", ssl_ctx=fake_ctx),
                    (True, 200),
                )
            self.assertIs(open_.call_args.kwargs["context"], fake_ctx)
            with mock.patch.object(gitlab_ops, "build_ssl_context",
                                   return_value=fake_ctx) as build, \
                    mock.patch.object(gitlab_ops.urllib.request, "urlopen",
                                      return_value=resp) as open_:
                gitlab_ops.http_ok("https://preview.example.com")
            build.assert_called_once_with(False)
            self.assertIs(open_.call_args.kwargs["context"], fake_ctx)
