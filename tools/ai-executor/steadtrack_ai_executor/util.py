# SPDX-License-Identifier: MIT
"""Small shared helpers: redaction, JSON extraction and URL handling."""
from __future__ import annotations

import json
import re
import urllib.parse

_OAUTH_RE = re.compile(r"(oauth2:)[^@\s]+@")
_BEARER_RE = re.compile(r"(Bearer\s+)[^\s,;\"']+", re.IGNORECASE)
_HEADER_SECRET_RE = re.compile(
    r"((?:PRIVATE-TOKEN|Authorization)\s*[:=]\s*)[^\s,;\"']+", re.IGNORECASE
)


def redact(text: str | None, secrets: list[str] | tuple[str, ...] = ()) -> str:
    """Return *text* with all known secret values and common auth patterns masked."""
    if not text:
        return ""
    out = str(text)
    for secret in secrets:
        if secret:
            out = out.replace(secret, "***")
    out = _OAUTH_RE.sub(r"\1***@", out)
    out = _BEARER_RE.sub(r"\1***", out)
    out = _HEADER_SECRET_RE.sub(r"\1***", out)
    return out


def tail(text: str | None, limit: int = 8000) -> str:
    if not text:
        return ""
    value = str(text)
    if len(value) <= limit:
        return value
    return value[-limit:]


def extract_json_object(raw: str | None) -> dict | None:
    """Extract the first valid JSON object from CLI output (tolerates code fences)."""
    if not raw:
        return None
    text = str(raw).strip()
    if text.startswith("```"):
        text = re.sub(r"^```[a-zA-Z0-9_-]*\s*", "", text)
        text = re.sub(r"\s*```$", "", text)
    try:
        value = json.loads(text)
        if isinstance(value, dict):
            return value
    except Exception:
        pass
    decoder = json.JSONDecoder()
    for match in re.finditer(r"\{", text):
        try:
            value, _ = decoder.raw_decode(text[match.start():])
        except Exception:
            continue
        if isinstance(value, dict):
            return value
    return None


def clean_url(url: str | None) -> str:
    """Strip embedded userinfo from a URL (keeps scheme/host/path)."""
    if not url:
        return ""
    try:
        parts = urllib.parse.urlsplit(url.strip())
    except ValueError:
        return url
    if parts.scheme in ("http", "https") and "@" in parts.netloc:
        host = parts.netloc.rsplit("@", 1)[1]
        parts = parts._replace(netloc=host)
        return urllib.parse.urlunsplit(parts)
    return url.strip()


def with_auth(url: str | None, token: str | None) -> str:
    """Inject GitLab HTTPS token userinfo for one-off git fetch/push commands."""
    if not url:
        return ""
    if not token:
        return url.strip()
    try:
        parts = urllib.parse.urlsplit(url.strip())
    except ValueError:
        return url.strip()
    if parts.scheme not in ("http", "https"):
        return url.strip()
    host = parts.netloc.rsplit("@", 1)[-1]
    userinfo = "oauth2:" + urllib.parse.quote(token, safe="")
    return urllib.parse.urlunsplit(parts._replace(netloc=userinfo + "@" + host))


def as_bool(value: object, default: bool = False) -> bool:
    if value is None:
        return default
    if isinstance(value, bool):
        return value
    text = str(value).strip().lower()
    if text in ("1", "true", "yes", "on"):
        return True
    if text in ("0", "false", "no", "off"):
        return False
    return default


def as_int(value: object, default: int = 0) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return default
