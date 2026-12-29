# SPDX-License-Identifier: MIT
"""HTTP clients for the SteadTrack executor protocol and GitLab REST API."""
from __future__ import annotations

import json
import ssl
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable

from .util import redact


class ApiError(RuntimeError):
    def __init__(self, status: int, method: str, path: str, body: str, code: int | None = None):
        self.status = status
        self.method = method
        self.path = path
        self.body = body
        self.code = code
        super().__init__(f"HTTP {status} {method} {path}: {body[:300]}")

    @property
    def retryable(self) -> bool:
        return self.status == 429 or self.status >= 500


def build_ssl_context(tls_verify: bool, ca_bundle: Path | str | None = None) -> ssl.SSLContext:
    ctx = ssl.create_default_context()
    if not tls_verify:
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        return ctx
    if ca_bundle:
        path = Path(ca_bundle).expanduser()
        if not path.is_file():
            raise RuntimeError(f"CA bundle file not found: {path}")
        ctx.load_verify_locations(cafile=str(path))
    return ctx


class JsonApi:
    def __init__(
        self,
        base: str,
        token: str = "",
        header_name: str = "Authorization",
        header_prefix: str = "Bearer ",
        timeout: int = 60,
        tls_verify: bool = False,
        ca_bundle: Path | str | None = None,
        secrets: list[str] | None = None,
    ):
        self.base = base.rstrip("/")
        self.token = token
        self.header_name = header_name
        self.header_prefix = header_prefix
        self.timeout = timeout
        self.secrets = secrets or []
        self.ssl_ctx = build_ssl_context(tls_verify, ca_bundle)

    def _headers(self, has_body: bool) -> dict[str, str]:
        headers = {"Accept": "application/json"}
        if self.token:
            headers[self.header_name] = self.header_prefix + self.token
        if has_body:
            headers["Content-Type"] = "application/json; charset=utf-8"
        return headers

    def request(
        self,
        method: str,
        path: str,
        body: Any = None,
        timeout: int | None = None,
        pump: Callable[[], None] | None = None,
    ) -> Any:
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            self.base + path,
            data=data,
            headers=self._headers(body is not None),
            method=method,
        )
        try:
            with urllib.request.urlopen(
                req, context=self.ssl_ctx, timeout=timeout or self.timeout
            ) as resp:
                raw = resp.read()
                status = resp.status
        except urllib.error.HTTPError as exc:
            raw = exc.read()
            status = exc.code
        except Exception as exc:
            raise ConnectionError(redact(str(exc), self.secrets)) from exc
        text = raw.decode("utf-8", errors="replace")
        parsed = None
        if text.strip():
            try:
                parsed = json.loads(text)
            except Exception:
                parsed = None
        if status >= 400:
            code = parsed.get("code") if isinstance(parsed, dict) else None
            message = parsed.get("message") if isinstance(parsed, dict) else text
            raise ApiError(status, method, path, redact(str(message or text), self.secrets), code)
        return parsed


class SteadTrackExecutorApi:
    def __init__(self, cfg):
        self.cfg = cfg
        self.api = JsonApi(
            cfg.base_url.rstrip("/") + "/api/v1",
            token=cfg.token,
            header_name="Authorization",
            header_prefix="Bearer ",
            timeout=cfg.api_timeout_seconds,
            tls_verify=cfg.tls_verify,
            ca_bundle=getattr(cfg, "ca_bundle", None),
            secrets=cfg.secrets(),
        )

    def _call(self, method: str, path: str, body: Any = None, pump=None,
              retries: int = 3) -> Any:
        last: Exception | None = None
        for attempt in range(retries + 1):
            try:
                parsed = self.api.request(method, path, body=body, pump=pump)
                if isinstance(parsed, dict):
                    code = parsed.get("code")
                    if code not in (0, None):
                        raise ApiError(
                            200, method, path,
                            redact(str(parsed.get("message") or ""), self.cfg.secrets()),
                            code=code,
                        )
                    return parsed.get("data")
                return parsed
            except ApiError as exc:
                last = exc
                if not exc.retryable or attempt >= retries:
                    raise
            except ConnectionError as exc:
                last = exc
                if attempt >= retries:
                    raise
            time.sleep(min(2 ** attempt, 8))
            if pump:
                pump()
        raise last or RuntimeError("request failed")

    def heartbeat(
        self,
        capabilities: dict,
        status: str = "ONLINE",
        applied_config_version: int | None = None,
        applied_config: dict | None = None,
    ) -> dict:
        body: dict[str, Any] = {"capabilities": capabilities, "status": status}
        if applied_config_version is not None:
            body["appliedConfigVersion"] = applied_config_version
        if applied_config is not None:
            body["appliedConfig"] = applied_config
        return self._call(
            "POST", "/ai/executor/heartbeat",
            body, retries=1,
        )

    def claim(self) -> dict | None:
        return self._call("POST", "/ai/executor/claim", None, retries=1)

    def event(self, job_id: int, event_type: str, message: str,
              data: dict | None = None, pump=None) -> dict:
        body = {"eventType": event_type, "message": message, "data": data or {}}
        return self._call("POST", f"/ai/executor/jobs/{int(job_id)}/events", body, pump=pump)

    def complete(self, job_id: int, result: dict, summary: str | None,
                 log_tail: str | None = None) -> dict:
        body = {"result": result, "summary": summary, "logTail": log_tail}
        return self._call("POST", f"/ai/executor/jobs/{int(job_id)}/complete", body, retries=3)

    def fail(self, job_id: int, error_code: str, error_message: str,
             log_tail: str | None = None, retryable: bool = True) -> dict:
        body = {
            "errorCode": error_code,
            "errorMessage": error_message,
            "logTail": log_tail,
            "retryable": bool(retryable),
        }
        return self._call("POST", f"/ai/executor/jobs/{int(job_id)}/fail", body, retries=3)

    # -- 联合迭代发布无状态执行器协议 (/api/v1/release/executor/runs/*) -------

    DEFAULT_RELEASE_RUN_TYPES = (
        "RELEASE_PRECHECK",
        "RELEASE_RESOLVE",
        "RELEASE_BUILD_VERIFY",
        "RELEASE_PUBLISH",
        "RELEASE_ROLLBACK",
    )

    def release_claim(
        self,
        supported_run_types: list[str] | tuple[str, ...] | None = None,
        project_ids: list[int | str] | None = None,
    ) -> dict | None:
        types = list(supported_run_types) if supported_run_types else list(self.DEFAULT_RELEASE_RUN_TYPES)
        body: dict[str, Any] = {
            "supportedRunTypes": types,
            "projectIds": list(project_ids or []),
        }
        return self._call("POST", "/release/executor/runs/claim", body, retries=1)

    def release_heartbeat(
        self,
        run_id: int | str,
        *,
        phase: str | None = None,
        progress_percent: int | None = None,
        message: str | None = None,
    ) -> dict:
        body: dict[str, Any] = {}
        if phase is not None:
            body["phase"] = str(phase)
        if progress_percent is not None:
            body["progressPercent"] = int(progress_percent)
        if message is not None:
            body["message"] = str(message)
        return self._call(
            "POST", f"/release/executor/runs/{int(run_id)}/heartbeat", body, retries=1,
        )

    def release_event(
        self,
        run_id: int | str,
        event_type: str,
        message: str,
        data: dict | None = None,
        seq: int | None = None,
        pump=None,
    ) -> dict:
        body: dict[str, Any] = {
            "eventType": event_type,
            "message": message,
            "data": data or {},
        }
        if seq is not None:
            body["seq"] = int(seq)
        return self._call(
            "POST", f"/release/executor/runs/{int(run_id)}/events", body, pump=pump,
        )

    def release_complete(
        self,
        run_id: int | str,
        attempt_key: str,
        result: dict,
        summary: str | None = None,
        log_tail: str | None = None,
    ) -> dict:
        body: dict[str, Any] = {
            "attemptKey": attempt_key,
            "summary": summary,
            "logTail": log_tail,
            "result": result,
        }
        return self._call(
            "POST", f"/release/executor/runs/{int(run_id)}/complete", body, retries=3,
        )

    def release_fail(
        self,
        run_id: int | str,
        attempt_key: str,
        error_code: str,
        error_message: str,
        log_tail: str | None = None,
        retryable: bool = True,
        result: dict | None = None,
    ) -> dict:
        body: dict[str, Any] = {
            "attemptKey": attempt_key,
            "errorCode": error_code,
            "errorMessage": error_message,
            "logTail": log_tail,
            "retryable": bool(retryable),
            "result": result if isinstance(result, dict) else {},
        }
        return self._call(
            "POST", f"/release/executor/runs/{int(run_id)}/fail", body, retries=3,
        )


class GitLabApi:
    def __init__(self, base_url: str, token: str, timeout: int = 60,
                 tls_verify: bool = False, ca_bundle: Path | str | None = None,
                 secrets: list[str] | None = None):
        self.api = JsonApi(
            base_url.rstrip("/") + "/api/v4",
            token=token,
            header_name="PRIVATE-TOKEN",
            header_prefix="",
            timeout=timeout,
            tls_verify=tls_verify,
            ca_bundle=ca_bundle,
            secrets=secrets or ([token] if token else []),
        )

    def get(self, path: str, pump=None) -> Any:
        return self.api.request("GET", path, pump=pump)

    def post(self, path: str, body: Any = None, pump=None) -> Any:
        return self.api.request("POST", path, body=body, pump=pump)

    def put(self, path: str, body: Any = None, pump=None) -> Any:
        return self.api.request("PUT", path, body=body, pump=pump)


def quote_path(value: str) -> str:
    return urllib.parse.quote(str(value), safe="")
