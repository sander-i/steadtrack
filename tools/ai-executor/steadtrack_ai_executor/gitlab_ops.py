# SPDX-License-Identifier: MIT
"""GitLab API and preview helpers for the RELEASE and CODING stages."""
from __future__ import annotations

import ssl
import time
import urllib.error
import urllib.request

from .context import StageFailure
from .http_api import ApiError, GitLabApi, build_ssl_context, quote_path
from .util import as_bool, clean_url, redact

DEFAULT_PREVIEW_TEMPLATE = "https://preview.example.com/{projectKey}/{itemKey}"
TERMINAL_OK = {"success", "skipped", "manual"}
TERMINAL_BAD = {"failed", "canceled", "cancelled"}

# GitLab detailed_merge_status classification.
CONFLICT_DETAILED_STATUSES = {
    "conflict", "cannot_be_merged", "cannot_be_merged_recheck", "not_mergeable",
    "broken_status",
}
AMBIGUOUS_CONFLICT_STATUSES = {"checking", "unchecked"}
PIPELINE_PENDING_STATUSES = {"ci_still_running", "ci_must_pass",
                             "merge_when_pipeline_succeeds"}
STATUS_MERGED = "MERGED"
STATUS_CONFLICT = "CONFLICT"
STATUS_PIPELINE_PENDING = "PIPELINE_PENDING"
STATUS_FAILED = "FAILED"


def gitlab_client(cfg, token: str) -> GitLabApi:
    return GitLabApi(cfg.gitlab_base_url, token, timeout=cfg.api_timeout_seconds,
                     tls_verify=cfg.tls_verify, ca_bundle=getattr(cfg, "ca_bundle", None),
                     secrets=cfg.secrets())


def _sleep(ctx, seconds: float) -> None:
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        ctx.pump()
        ctx.ensure_not_cancelled()
        time.sleep(min(0.5, max(0.05, end - time.monotonic())))


def http_ok(url: str, timeout: int = 10,
            ssl_ctx: ssl.SSLContext | None = None) -> tuple[bool, int]:
    if not url:
        return False, 0
    req = urllib.request.Request(url, method="GET", headers={"Accept": "text/html,application/json,*/*"})
    if ssl_ctx is None:
        ssl_ctx = build_ssl_context(False)
    try:
        with urllib.request.urlopen(req, context=ssl_ctx, timeout=timeout) as resp:
            return 200 <= resp.status < 400, resp.status
    except urllib.error.HTTPError as exc:
        return 200 <= exc.code < 400, exc.code
    except Exception:
        return False, 0


def wait_preview(ctx, preview_url: str) -> None:
    if not preview_url or not ctx.cfg.wait_preview:
        return
    ssl_ctx = build_ssl_context(ctx.cfg.tls_verify, getattr(ctx.cfg, "ca_bundle", None))
    deadline = time.monotonic() + ctx.cfg.preview_timeout_seconds
    status_code = 0
    while time.monotonic() < deadline:
        ctx.pump()
        ctx.ensure_not_cancelled()
        ok, status_code = http_ok(preview_url, ssl_ctx=ssl_ctx)
        if not ok:
            ok, status_code = http_ok(preview_url.rstrip("/") + "/healthz", ssl_ctx=ssl_ctx)
        if ok:
            ctx.progress(f"preview 可访问 ({status_code}): {preview_url}")
            return
        _sleep(ctx, 3)
    raise StageFailure("AI_PREVIEW_TIMEOUT",
                       f"preview not ready after {ctx.cfg.preview_timeout_seconds}s: {preview_url} (last HTTP {status_code})",
                       retryable=True)


def _find_pipeline(api: GitLabApi, pid, ref: str, sha: str, ctx) -> dict | None:
    query = f"per_page=10&order_by=id&sort=desc&ref={quote_path(ref)}"
    if sha:
        query += f"&sha={quote_path(sha)}"
    items = api.get(f"/projects/{pid}/pipelines?{query}", pump=ctx.pump) or []
    if isinstance(items, list):
        for item in items:
            if isinstance(item, dict) and (not sha or item.get("sha") in (None, sha)):
                return item
    return None


def wait_branch_pipeline(ctx, pid, ref: str, sha: str, timeout: int | None = None,
                         appear_grace: int = 60, fail_code: str = "AI_PIPELINE_FAILED") -> dict:
    """Wait for pipeline on *sha*; returns {found, status, url, id}."""
    cfg = ctx.cfg
    if not cfg.gitlab_dev_token or not pid:
        return {"found": False, "status": "none", "url": "", "id": None}
    api = gitlab_client(cfg, cfg.gitlab_dev_token)
    deadline = time.monotonic() + (timeout or cfg.branch_pipeline_timeout_seconds)
    appear_deadline = time.monotonic() + appear_grace
    pipeline = None
    while time.monotonic() < deadline:
        ctx.pump()
        ctx.ensure_not_cancelled()
        try:
            pipeline = _find_pipeline(api, pid, ref, sha, ctx)
        except ApiError as exc:
            ctx.log(f"pipeline query failed: {exc}")
            pipeline = None
        if pipeline:
            break
        if time.monotonic() > appear_deadline:
            return {"found": False, "status": "none", "url": "", "id": None}
        _sleep(ctx, 5)
    if not pipeline:
        raise StageFailure(fail_code, f"pipeline not found for {ref}@{sha[:10]}", retryable=True)
    pipe_id = pipeline.get("id")
    url = clean_url(pipeline.get("web_url") or "")
    status = str(pipeline.get("status") or "unknown")
    ctx.progress(f"pipeline #{pipe_id} 状态 {status}", "progress")
    while status not in TERMINAL_OK and status not in TERMINAL_BAD:
        if time.monotonic() > deadline:
            raise StageFailure("AI_PIPELINE_TIMEOUT",
                               f"pipeline #{pipe_id} still {status} after timeout",
                               retryable=True)
        _sleep(ctx, 5)
        try:
            fresh = api.get(f"/projects/{pid}/pipelines/{pipe_id}", pump=ctx.pump) or {}
            status = str(fresh.get("status") or status)
            url = clean_url(fresh.get("web_url") or url)
        except ApiError as exc:
            ctx.log(f"pipeline poll failed: {exc}")
    if status in TERMINAL_BAD:
        raise StageFailure(fail_code, f"pipeline #{pipe_id} {status}: {url}", retryable=True)
    return {"found": True, "status": status, "url": url, "id": pipe_id}


def render_preview(template: str | None, ctx) -> str:
    if not template:
        template = DEFAULT_PREVIEW_TEMPLATE
    item_key = str(ctx.item_key or ctx.payload.get("itemKey") or "").lower()
    project_key = str(ctx.project_key or ctx.payload.get("projectKey") or "").lower()
    branch = quote_path(str(ctx.branch))
    url = str(template)
    for key, value in (("{itemKey}", item_key), ("{branch}", branch),
                       ("{projectKey}", project_key)):
        url = url.replace(key, value)
    return clean_url(url)


# -- RELEASE stage helpers --------------------------------------------------

def _as_list(value) -> list:
    if isinstance(value, list):
        return value
    return []


def _first_text(data: dict, *keys: str) -> str:
    for key in keys:
        value = data.get(key)
        if value is not None and str(value).strip():
            return str(value).strip()
    return ""


def _member_children(member: dict) -> list:
    for key in ("children", "members", "childMembers", "nestedMembers", "childSets"):
        items = _as_list(member.get(key))
        if items:
            return items
    return []


def _member_tree_lines(payload: dict) -> list[str]:
    roots = _as_list(payload.get("memberTree")) or _as_list(payload.get("members"))
    lines: list[str] = []

    def walk(items: list, depth: int) -> None:
        for member in items:
            if not isinstance(member, dict):
                continue
            mtype = _first_text(member, "memberType", "type").upper() or "TASK"
            mref = _first_text(member, "memberRef", "taskItemKey", "itemKey",
                               "childSetId", "memberId")
            order = member.get("mergeOrder")
            source_branch = _first_text(member, "sourceBranch", "branchName")
            sha = _first_text(member, "sourceSha", "childSetHeadSha",
                              "sourceBranchSha")[:12]
            status = _first_text(member, "childSetStatus", "mergeStatus",
                                 "status")
            parts = [f"- {'  ' * depth}[{mtype}] {mref or '(unknown)'}"]
            if order is not None and str(order).strip() != "":
                parts.append(f"order={order}")
            if source_branch:
                parts.append(f"sourceBranch=`{source_branch}`")
            if sha:
                parts.append(f"sha={sha}")
            if status:
                parts.append(f"status={status}")
            lines.append(" ".join(parts))
            walk(_member_children(member), depth + 1)

    walk(roots, 0)
    return lines


def find_or_create_mr(ctx, dev_api: GitLabApi, pid, branch: str, base: str,
                      title: str) -> dict:
    query = (f"/projects/{pid}/merge_requests?state=opened"
             f"&source_branch={quote_path(branch)}&target_branch={quote_path(base)}")
    items = dev_api.get(query, pump=ctx.pump) or []
    if isinstance(items, list) and items:
        return items[0]
    description = (
        f"由 SteadTrack AI 自动化任务池创建。\n\n工作项: {ctx.item_key} {title}\n"
        f"来源分支: `{branch}` → `{base}`\n"
    )
    tree_lines = _member_tree_lines(ctx.payload if isinstance(ctx.payload, dict) else {})
    if tree_lines:
        description += "\n成员树（source branches）:\n" + "\n".join(tree_lines) + "\n"
    else:
        description += f"成员树（source branches）: 单个来源分支 `{branch}`\n"
    body = {
        "source_branch": branch,
        "target_branch": base,
        "title": f"{ctx.item_key}: {title}"[:200],
        "description": description[:12000],
        "remove_source_branch": False,
    }
    try:
        created = dev_api.post(f"/projects/{pid}/merge_requests", body=body, pump=ctx.pump)
        if isinstance(created, dict):
            return created
    except ApiError as exc:
        if exc.status != 409:
            raise StageFailure("AI_RELEASE_MR_FAILED",
                               f"create merge request failed: {exc}", retryable=True)
    items = dev_api.get(f"/projects/{pid}/merge_requests?state=opened&source_branch={quote_path(branch)}",
                        pump=ctx.pump) or []
    if isinstance(items, list) and items:
        return items[0]
    raise StageFailure("AI_RELEASE_MR_FAILED", "merge request not found after 409", retryable=True)


def get_mr(api: GitLabApi, pid, iid, ctx) -> dict:
    mr = api.get(f"/projects/{pid}/merge_requests/{iid}", pump=ctx.pump)
    return mr if isinstance(mr, dict) else {}


def mr_pipeline_info(mr: dict) -> tuple[str, str]:
    pipe = mr.get("head_pipeline") or {}
    if isinstance(pipe, dict) and pipe:
        return str(pipe.get("status") or "unknown"), clean_url(pipe.get("web_url") or "")
    return "", ""


def wait_mr_pipeline(ctx, api: GitLabApi, pid, iid, timeout: int) -> tuple[str, str]:
    deadline = time.monotonic() + timeout
    appear_deadline = time.monotonic() + 60
    status, url = "", ""
    while time.monotonic() < deadline:
        ctx.pump()
        ctx.ensure_not_cancelled()
        try:
            mr = get_mr(api, pid, iid, ctx)
            status, url = mr_pipeline_info(mr)
        except ApiError as exc:
            ctx.log(f"MR poll failed: {exc}")
        if status in TERMINAL_OK or status in TERMINAL_BAD:
            return status, url
        if status and status not in ("created", "waiting_for_resource", "preparing", "pending", "running"):
            return status, url
        if not status and time.monotonic() > appear_deadline:
            return "none", ""
        _sleep(ctx, 5)
    raise StageFailure("AI_RELEASE_PIPELINE_TIMEOUT",
                       f"MR !{iid} pipeline still {status or 'missing'} after timeout",
                       retryable=True)


def _detailed_merge_status(mr: dict) -> str:
    if not isinstance(mr, dict):
        return ""
    return _first_text(mr, "detailed_merge_status", "detailedMergeStatus").lower()


def _has_conflicts(mr: dict) -> bool:
    if not isinstance(mr, dict):
        return False
    if "has_conflicts" in mr:
        return as_bool(mr.get("has_conflicts"), False)
    return as_bool(mr.get("hasConflicts"), False)


def _merge_commit_sha(mr: dict) -> str:
    if not isinstance(mr, dict):
        return ""
    return _first_text(mr, "merge_commit_sha", "mergeCommitSha")


def _merge_error(mr: dict) -> str:
    if not isinstance(mr, dict):
        return ""
    return _first_text(mr, "merge_error", "mergeError")


def _merge_conflict_reason(mr: dict) -> str:
    """Return GitLab-provided conflict reason when MR is definitely conflicted."""
    if not isinstance(mr, dict):
        return ""
    if str(mr.get("state") or "").lower() == "merged" or _merge_commit_sha(mr):
        return ""
    has_conflicts = _has_conflicts(mr)
    dms = _detailed_merge_status(mr)
    merge_error = _merge_error(mr)
    conflict = (has_conflicts or dms in CONFLICT_DETAILED_STATUSES
                or (dms in AMBIGUOUS_CONFLICT_STATUSES and has_conflicts)
                or bool(merge_error))
    if not conflict:
        return ""
    parts: list[str] = []
    if dms:
        parts.append(f"detailed_merge_status={dms}")
    if has_conflicts:
        parts.append("has_conflicts=true")
    if merge_error:
        parts.append(f"merge_error={merge_error}")
    return "; ".join(parts) or "conflict"


def classify_mr(mr: dict) -> str:
    """Classify MR snapshot: merged > conflict > pipeline pending > failed."""
    if not isinstance(mr, dict):
        return STATUS_FAILED
    if str(mr.get("state") or "").lower() == "merged" or _merge_commit_sha(mr):
        return STATUS_MERGED
    has_conflicts = _has_conflicts(mr)
    dms = _detailed_merge_status(mr)
    if (has_conflicts or dms in CONFLICT_DETAILED_STATUSES
            or (dms in AMBIGUOUS_CONFLICT_STATUSES and has_conflicts)):
        return STATUS_CONFLICT
    if not has_conflicts and dms in PIPELINE_PENDING_STATUSES:
        return STATUS_PIPELINE_PENDING
    return STATUS_FAILED


def _conflict_files_from_mr(mr: dict) -> list[str]:
    if not isinstance(mr, dict):
        return []
    for key in ("conflictFiles", "conflict_files"):
        raw = mr.get(key)
        if isinstance(raw, list):
            return [str(x) for x in raw if str(x or "").strip()]
    return []


def _fetch_conflict_files(api: GitLabApi, pid, iid, ctx, mr: dict | None = None) -> list[str]:
    inline = _conflict_files_from_mr(mr or {})
    if inline:
        return inline
    changes: dict = {}
    try:
        raw = api.get(f"/projects/{pid}/merge_requests/{iid}/changes", pump=ctx.pump)
        if isinstance(raw, dict):
            changes = raw
    except ApiError as exc:
        ctx.log(f"conflict files query failed: {exc}")
        return []
    files: list[str] = []
    entries = changes.get("changes")
    if isinstance(entries, list):
        for change in entries:
            if not isinstance(change, dict):
                continue
            if not as_bool(change.get("conflict"), False):
                continue
            path = _first_text(change, "new_path", "newPath", "old_path", "oldPath")
            if path and path not in files:
                files.append(path)
    return files


def _merge_result(mr: dict, status: str, conflict_files: list[str] | None = None,
                  message: str = "", mr_url: str = "") -> dict:
    out = dict(mr) if isinstance(mr, dict) else {}
    url = mr_url or clean_url(str(out.get("web_url") or out.get("mrUrl") or ""))
    out.update({
        "status": status,
        "conflictFiles": list(conflict_files or []),
        "hasConflicts": _has_conflicts(mr),
        "detailedMergeStatus": _detailed_merge_status(mr),
        "mergeCommitSha": _merge_commit_sha(mr),
        "mrUrl": url,
    })
    if message:
        out["message"] = message
    else:
        out.pop("message", None)
    return out


def _raise_merge_conflict(ctx, api: GitLabApi, pid, iid, mr: dict,
                          mr_url: str = "") -> None:
    files = _fetch_conflict_files(api, pid, iid, ctx, mr)
    reason = _merge_conflict_reason(mr) or "conflict"
    url = clean_url(str(mr.get("web_url") or mr_url or "")) if isinstance(mr, dict) else mr_url
    detail = {
        "conflictFiles": files,
        "detailedMergeStatus": _detailed_merge_status(mr),
        "mrUrl": url,
        "mrIid": iid,
    }
    merge_error = _merge_error(mr)
    if merge_error:
        detail["mergeError"] = merge_error
    msg = f"MR !{iid} 合并冲突: {', '.join(files) or 'unknown'} ({reason})"
    if url:
        msg = f"{msg} {url}"
    ctx.log(msg)
    ctx.progress(msg, "CONFLICT_DETECTED", detail)
    raise StageFailure("AI_RELEASE_CONFLICT", msg, retryable=False, data=detail)


def approve_and_merge(ctx, dev_api: GitLabApi, merge_api: GitLabApi, pid, iid,
                      wait_pipeline: bool) -> dict:
    try:
        # 优先使用审批账号（merge_api）执行 approve，避免 dev_api 自审被 GitLab 拒绝
        merge_api.post(f"/projects/{pid}/merge_requests/{iid}/approve", body={}, pump=ctx.pump)
    except ApiError as exc:
        if exc.status not in (401, 403, 409, 422):
            ctx.log(f"approve failed: {exc}")
        else:
            ctx.log(f"approve note: HTTP {exc.status}")

    pre: dict = {}
    try:
        pre = get_mr(merge_api, pid, iid, ctx)
    except ApiError as exc:
        ctx.log(f"pre-merge MR read failed: {exc}")
    pre_status = classify_mr(pre)
    mr_url = clean_url(str(pre.get("web_url") or "")) if pre else ""
    if pre_status == STATUS_MERGED:
        ctx.log(f"MR !{iid} already merged before merge API call")
        return _merge_result(pre, STATUS_MERGED, mr_url=mr_url)
    if pre_status == STATUS_CONFLICT or _merge_conflict_reason(pre):
        ctx.log(f"MR !{iid} has conflicts before merge")
        _raise_merge_conflict(ctx, merge_api, pid, iid, pre, mr_url)
    if pre_status == STATUS_PIPELINE_PENDING and not wait_pipeline:
        return _merge_result(pre, STATUS_PIPELINE_PENDING, mr_url=mr_url)

    mwps = bool(wait_pipeline and pre_status == STATUS_PIPELINE_PENDING)
    body = {
        "remove_source_branch": False,
        "should_remove_source_branch": False,
        "merge_when_pipeline_succeeds": mwps,
    }
    put_ok = False
    put_status = 0
    response: dict = {}
    try:
        result = merge_api.put(f"/projects/{pid}/merge_requests/{iid}/merge", body=body,
                               pump=ctx.pump)
        put_ok = True
        if isinstance(result, dict):
            response = result
            response_status = classify_mr(response)
            response_url = clean_url(str(response.get("web_url") or mr_url))
            if response_status == STATUS_MERGED:
                return _merge_result(response, STATUS_MERGED, mr_url=response_url)
            if response_status == STATUS_CONFLICT or _merge_conflict_reason(response):
                ctx.log(f"MR !{iid} merge conflict in merge response")
                _raise_merge_conflict(ctx, merge_api, pid, iid, response, response_url)
            if response_status == STATUS_PIPELINE_PENDING:
                return _merge_result(response, STATUS_PIPELINE_PENDING,
                                     mr_url=response_url)
    except ApiError as exc:
        put_status = exc.status
        if exc.status not in (405, 406, 409, 422):
            raise StageFailure("AI_RELEASE_MERGE_FAILED",
                               f"merge MR !{iid} failed: {exc}", retryable=True)
        ctx.log(f"merge deferred by GitLab (HTTP {exc.status}); re-reading MR")

    after: dict = {}
    try:
        after = get_mr(merge_api, pid, iid, ctx)
    except ApiError as exc:
        ctx.log(f"post-merge MR read failed: {exc}")
    after_status = classify_mr(after)
    after_url = clean_url(str(after.get("web_url") or mr_url))
    if after_status == STATUS_MERGED:
        return _merge_result(after, STATUS_MERGED, mr_url=after_url)
    if after_status == STATUS_CONFLICT or _merge_conflict_reason(after):
        ctx.log(f"MR !{iid} re-read conflict after deferred merge")
        _raise_merge_conflict(ctx, merge_api, pid, iid, after, after_url)
    if after_status == STATUS_PIPELINE_PENDING:
        return _merge_result(after, STATUS_PIPELINE_PENDING, mr_url=after_url)
    base = after or response or pre
    message = "GitLab 合并未完成" if put_ok else f"GitLab 合并失败 HTTP {put_status}"
    return _merge_result(base, STATUS_FAILED, message=message,
                         mr_url=clean_url(str(base.get("web_url") or mr_url)))


def close_mr(api: GitLabApi, pid, iid, note: str = "") -> dict:
    """Best-effort close an MR with optional note. Never deletes any branch."""
    result: dict = {}
    text = str(note or "").strip()
    try:
        if text:
            api.post(f"/projects/{pid}/merge_requests/{iid}/notes",
                     body={"body": text[:4000]})
    except Exception:
        pass
    try:
        closed = api.put(f"/projects/{pid}/merge_requests/{iid}",
                         body={"state_event": "close"})
        if isinstance(closed, dict):
            result = closed
    except Exception:
        return {}
    return result


def wait_mr_merged(ctx, api: GitLabApi, pid, iid, timeout: int) -> dict:
    deadline = time.monotonic() + timeout
    last: dict = {}
    while time.monotonic() < deadline:
        ctx.pump()
        ctx.ensure_not_cancelled()
        try:
            last = get_mr(api, pid, iid, ctx)
        except ApiError as exc:
            ctx.log(f"MR state poll failed: {exc}")
            last = last or {}
        state = str(last.get("state") or "")
        if state == "merged":
            return last
        if state == "closed":
            raise StageFailure("AI_RELEASE_REJECTED", f"MR !{iid} was closed", retryable=False)
        if _merge_conflict_reason(last):
            _raise_merge_conflict(ctx, api, pid, iid, last)
        _sleep(ctx, 5)
    raise StageFailure("AI_RELEASE_MERGE_TIMEOUT",
                       f"MR !{iid} not merged after {timeout}s (state={last.get('state')})",
                       retryable=True)


def wait_main_pipeline(ctx, pid, base_branch: str, merge_sha: str,
                       timeout: int) -> tuple[str, str]:
    if not merge_sha:
        return "none", ""
    cfg = ctx.cfg
    if not cfg.gitlab_dev_token:
        return "unknown", ""
    api = gitlab_client(cfg, cfg.gitlab_dev_token)
    deadline = time.monotonic() + timeout
    appear_deadline = time.monotonic() + 90
    pipeline = None
    while time.monotonic() < deadline:
        ctx.pump()
        ctx.ensure_not_cancelled()
        try:
            pipeline = _find_pipeline(api, pid, base_branch, merge_sha, ctx)
        except ApiError as exc:
            ctx.log(f"main pipeline query failed: {exc}")
        if pipeline:
            break
        if time.monotonic() > appear_deadline:
            return "none", ""
        _sleep(ctx, 5)
    if not pipeline:
        return "none", ""
    pipe_id = pipeline.get("id")
    status = str(pipeline.get("status") or "unknown")
    url = clean_url(pipeline.get("web_url") or "")
    ctx.progress(f"main pipeline #{pipe_id} 状态 {status}", "progress")
    while status not in TERMINAL_OK and status not in TERMINAL_BAD:
        if time.monotonic() > deadline:
            raise StageFailure("AI_DEPLOY_TIMEOUT",
                               f"main pipeline #{pipe_id} still {status}", retryable=True)
        _sleep(ctx, 5)
        try:
            fresh = api.get(f"/projects/{pid}/pipelines/{pipe_id}", pump=ctx.pump) or {}
            status = str(fresh.get("status") or status)
            url = clean_url(fresh.get("web_url") or url)
        except ApiError as exc:
            ctx.log(f"main pipeline poll failed: {exc}")
    if status in TERMINAL_BAD:
        raise StageFailure("AI_DEPLOY_FAILED",
                           f"main pipeline #{pipe_id} {status}: {url}", retryable=True)
    return status, url


# -- 联合迭代发布 GitLab MR 与预览辅助 --------------------------------------

def create_or_update_release_mr(
    ctx,
    dev_api: GitLabApi,
    pid,
    source_branch: str,
    target_branch: str,
    title: str,
    description: str = "",
) -> dict:
    """为只读集成候选分支或回滚分支创建/更新指向 target_branch 的 MR（绝不删除源分支）。"""
    clean_target = target_branch[len("refs/heads/"):] if str(target_branch).startswith("refs/heads/") else str(target_branch)
    query = (
        f"/projects/{pid}/merge_requests?state=opened"
        f"&source_branch={quote_path(source_branch)}&target_branch={quote_path(clean_target)}"
    )
    items = dev_api.get(query, pump=ctx.pump) or []
    safe_title = str(title or f"{source_branch} -> {clean_target}").strip()[:200]
    safe_desc = str(description or f"联合迭代发布 MR: `{source_branch}` -> `{clean_target}`").strip()[:12000]
    if isinstance(items, list) and items:
        existing = items[0]
        iid = existing.get("iid")
        if iid is not None:
            try:
                updated = dev_api.put(
                    f"/projects/{pid}/merge_requests/{iid}",
                    body={"title": safe_title, "description": safe_desc},
                    pump=ctx.pump,
                )
                if isinstance(updated, dict):
                    return updated
            except ApiError as exc:
                ctx.log(f"更新既有 MR !{iid} 失败（将沿用原 MR）: {exc}")
        return existing

    body = {
        "source_branch": source_branch,
        "target_branch": clean_target,
        "title": safe_title,
        "description": safe_desc,
        "remove_source_branch": False,
    }
    try:
        created = dev_api.post(f"/projects/{pid}/merge_requests", body=body, pump=ctx.pump)
        if isinstance(created, dict):
            return created
    except ApiError as exc:
        if exc.status != 409:
            raise StageFailure("AI_RELEASE_MR_FAILED",
                               f"create release merge request failed: {exc}", retryable=True)
    items = dev_api.get(
        f"/projects/{pid}/merge_requests?state=opened&source_branch={quote_path(source_branch)}",
        pump=ctx.pump,
    ) or []
    if isinstance(items, list) and items:
        return items[0]
    raise StageFailure("AI_RELEASE_MR_FAILED", "release merge request not found after 409", retryable=True)


def close_superseded_mrs(api: GitLabApi, pid, mr_iids: list, note: str = "") -> list:
    """尽力关闭被联合发布替代的单任务或旧 Revision MR（绝不删除分支）。"""
    closed: list = []
    for iid in mr_iids or []:
        if iid is None or str(iid).strip() == "":
            continue
        res = close_mr(api, pid, iid, note=note)
        if res:
            closed.append(iid)
    return closed


def render_release_preview(template: str | None, ctx) -> str:
    """渲染联合迭代发布预览地址模板（兼容 {jointIterationKey}/{revision}/{projectKey}/{branch}）。"""
    if not template:
        return ""
    ji_key = str(getattr(ctx, "joint_iteration_key", "") or getattr(ctx, "item_key", "") or "").lower()
    ji_id = str(getattr(ctx, "joint_iteration_id", "") or "").lower()
    rev = str(getattr(ctx, "revision", "") or "")
    project_key = str(getattr(ctx, "project_key", "") or "").lower()
    branch = quote_path(str(getattr(ctx, "branch", "") or ""))
    url = str(template)
    for key, value in (
        ("{jointIterationKey}", ji_key),
        ("{jointIterationId}", ji_id),
        ("{revision}", rev),
        ("{itemKey}", ji_key),
        ("{branch}", branch),
        ("{projectKey}", project_key),
    ):
        url = url.replace(key, value)
    return clean_url(url)
