# SPDX-License-Identifier: MIT
"""CLI for the SteadTrack remote AI executor."""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

from .config import VERSION, load_config, load_projects
from .daemon import ExecutorDaemon
from .http_api import SteadTrackExecutorApi
from .util import redact


def _fix_stdio() -> None:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except Exception:
            pass


def _summary(cfg, projects) -> str:
    lines = [
        f"node_name={cfg.node_name}",
        f"base_url={cfg.base_url}",
        f"work_root={cfg.work_root}",
        f"projects_file={cfg.projects_file}",
        f"projects={len(projects)} keys={','.join(sorted(projects.keys()))}",
        f"claude_exe={cfg.claude_exe}",
        f"gitlab_base_url={cfg.gitlab_base_url}",
        f"gitlab_dev_token_configured={bool(cfg.gitlab_dev_token)}",
        f"gitlab_approver_token_configured={bool(cfg.gitlab_approver_token)}",
        f"executor_token_configured={bool(cfg.token)}",
        f"wait_preview={cfg.wait_preview} tls_verify={cfg.tls_verify} "
        f"git_ssl_verify={cfg.git_ssl_verify} ca_bundle={cfg.ca_bundle or '-'}",
        f"heartbeat={cfg.heartbeat_interval_seconds}s poll={cfg.poll_interval_seconds}s "
        f"claude_timeout={cfg.claude_timeout_seconds}s",
    ]
    return "\n".join(lines)


def _cmd_run(args) -> int:
    cfg = load_config(Path(args.config) if args.config else None)
    projects = load_projects(cfg)
    daemon = ExecutorDaemon(cfg, projects)
    return daemon.run(once=args.once)


def _cmd_check(args) -> int:
    cfg = load_config(Path(args.config) if args.config else None)
    projects = load_projects(cfg)
    print(_summary(cfg, projects))
    print("config OK")
    return 0


def _cmd_heartbeat(args) -> int:
    cfg = load_config(Path(args.config) if args.config else None)
    api = SteadTrackExecutorApi(cfg)
    resp = api.heartbeat(cfg.capabilities()) or {}
    safe = {k: resp.get(k) for k in ("nodeId", "nodeName", "status", "heartbeatAt",
                                     "leaseSeconds", "heartbeatIntervalSeconds",
                                     "cancelJobIds", "serverTime")}
    print(redact(str(safe), cfg.secrets()))
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="steadtrack-executor",
                                     description="SteadTrack remote AI executor (REMOTE_AGENT)")
    parser.add_argument("--version", action="version", version=f"steadtrack-executor {VERSION}")
    sub = parser.add_subparsers(dest="command", required=True)
    p_run = sub.add_parser("run", help="start daemon loop")
    p_run.add_argument("--config", help="path to config.env")
    p_run.add_argument("--once", action="store_true", help="claim and run at most one job")
    p_run.set_defaults(func=_cmd_run)
    p_chk = sub.add_parser("check-config", help="validate config and print non-secret summary")
    p_chk.add_argument("--config", help="path to config.env")
    p_chk.set_defaults(func=_cmd_check)
    p_hb = sub.add_parser("heartbeat", help="send one heartbeat and print response")
    p_hb.add_argument("--config", help="path to config.env")
    p_hb.set_defaults(func=_cmd_heartbeat)
    return parser


def main(argv: list[str] | None = None) -> int:
    _fix_stdio()
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        return int(args.func(args) or 0)
    except Exception as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1
