# SPDX-License-Identifier: MIT
"""Prompt builders for each executor stage."""
from __future__ import annotations

MAX_DESC = 16000


def _field(payload: dict, *names: str, default: str = "") -> str:
    for name in names:
        value = payload.get(name)
        if value is not None and str(value).strip():
            return str(value).strip()
    return default


def item_header(payload: dict) -> str:
    item_key = _field(payload, "itemKey", default="ITEM")
    item_type = _field(payload, "itemType", default="ITEM")
    title = _field(payload, "itemTitle", default="")
    description = _field(payload, "itemDescription", default="")
    branch = _field(payload, "branch", default="")
    base = _field(payload, "baseBranch", default="main")
    project_key = _field(payload, "projectKey", default="")
    lines = [
        f"项目 key: {project_key}",
        f"工作项: {item_key} ({item_type}) {title}",
        f"分支: {branch} -> {base}",
        "描述:",
        description[:MAX_DESC] if description else "(空)",
    ]
    return "\n".join(lines)


def transfer_context(payload: dict) -> str:
    """将节点转移同步的 progressSnapshot 格式化为中文接力提示词（无快照时返回空串）。"""
    snapshot = payload.get("progressSnapshot")
    if not isinstance(snapshot, dict) or not snapshot:
        return ""
    lines = [
        "\n\n## 任务接力上下文（来自原执行节点的进度快照）",
        "当前任务由原执行节点取消并转移至本节点接力执行。请基于当前工作区已有分支和下方既有进度继续推进剩余开发/验证，不要丢弃已完成改动或从头重做。",
    ]
    from_job = snapshot.get("fromJobId") or payload.get("transferredFromJobId")
    from_node = str(snapshot.get("fromNode") or payload.get("transferredFromNode") or "").strip()
    reason = str(snapshot.get("transferReason") or payload.get("transferReason") or "").strip()
    branch = str(snapshot.get("branch") or payload.get("branch") or "").strip()
    base_branch = str(snapshot.get("baseBranch") or payload.get("baseBranch") or "").strip()
    commit_sha = str(snapshot.get("commitSha") or snapshot.get("commit") or "").strip()
    pushed = snapshot.get("pushed")
    if from_job:
        lines.append(f"- 原任务: #{from_job}")
    if from_node:
        lines.append(f"- 原执行节点: {from_node}")
    if reason:
        lines.append(f"- 转移原因: {reason}")
    if branch:
        lines.append(f"- 接力分支: {branch} (基准: {base_branch or 'main'})")
    if commit_sha:
        pushed_text = "已推送" if pushed is True else ("未推送" if pushed is False else "未知")
        lines.append(f"- 已知最新提交: {commit_sha} ({pushed_text})")
    summary = str(snapshot.get("summary") or "").strip()
    if summary:
        lines.append(f"- 原节点输出摘要: {summary[:2000]}")
    steps = snapshot.get("completedSteps")
    if isinstance(steps, list) and steps:
        lines.append("- 已完成步骤:")
        for step in steps[:15]:
            text = str(step).strip()
            if text:
                lines.append(f"  - {text[:300]}")
    verification = snapshot.get("verification")
    if isinstance(verification, dict) and verification:
        ver_parts = [f"{k}={v}" for k, v in verification.items() if v is not None and str(v).strip()]
        if ver_parts:
            lines.append("- 已有验证信息: " + "; ".join(ver_parts)[:1000])
    recent_events = snapshot.get("recentEvents")
    if isinstance(recent_events, list) and recent_events:
        lines.append("- 最近阶段事件:")
        for ev in recent_events[-10:]:
            if isinstance(ev, dict):
                ev_type = str(ev.get("eventType") or "").strip()
                ev_msg = str(ev.get("message") or "").strip()
                seq = ev.get("seq")
                prefix = f"#{seq} " if seq is not None else ""
                lines.append(f"  - {prefix}[{ev_type}] {ev_msg[:300]}")
    log_tail = str(snapshot.get("logTail") or "").strip()
    if log_tail:
        lines.append("- 原节点日志摘要:\n" + log_tail[-2000:])
    return "\n".join(lines)


def is_handoff_payload(payload: dict) -> bool:
    if not isinstance(payload, dict):
        return False
    from_job = _field(payload, "handoffFromJobId")
    trigger = _field(payload, "triggerType").upper()
    return bool(from_job or trigger == "HANDOFF")


def handoff_context(payload: dict) -> str:
    lines = [
        "\n\n## 自动交接续接上下文（来自上一会话的 HANDOFF.md）",
        "工作区根目录已由平台写入 HANDOFF.md。请先完整读取 HANDOFF.md 与其中提到的关键文件，从「未完成事项与下一步第一条指令」继续推进，不要重复已完成改动。",
    ]
    from_job = _field(payload, "handoffFromJobId")
    if from_job:
        lines.append(f"- 原任务: #{from_job}")
    ref = _field(payload, "handoffRef")
    if ref:
        lines.append(f"- 交接引用: {ref}")
    count = _field(payload, "handoffCount")
    if count:
        lines.append(f"- 交接次数: {count}")
    branch = _field(payload, "handoffBranch") or _field(payload, "branch")
    base_branch = _field(payload, "baseBranch", default="main")
    if branch:
        lines.append(f"- 续接分支: {branch} (基准: {base_branch})")
    commit_sha = _field(payload, "handoffCommitSha")
    if commit_sha:
        lines.append(f"- 已知最新提交: {commit_sha}")
    turns = _field(payload, "handoffTurns")
    if turns:
        lines.append(f"- 上一会话轮次: {turns}")
    input_count = _field(payload, "handoffInputCount")
    output_count = _field(payload, "handoffOutputCount")
    context_count = _field(payload, "handoffContextCount")
    if input_count or output_count or context_count:
        lines.append(
            f"- 上一会话用量: {input_count or '0'} 入 / {output_count or '0'} 出"
            f" / 上下文 {context_count or '0'}"
        )
    model = _field(payload, "handoffModel")
    if model:
        lines.append(f"- 上一会话模型: {model}")
    return "\n".join(lines)


def coding_prompt(payload: dict) -> str:
    if is_handoff_payload(payload):
        return (
            "阅读 HANDOFF.md 继续执行\n"
            "你是 SteadTrack 自动化任务池的编码 Agent。请先完整读取当前工作区根目录的 HANDOFF.md 及其提到的关键文件，"
            "从「未完成事项与下一步第一条指令」继续执行剩余开发与验证，不要重复已完成改动。\n"
            "规则：\n"
            "- 只修改与需求相关的文件，保持现有代码风格与最小改动。\n"
            "- 不要执行 git commit / git push / git rebase / git reset --hard，由执行器统一提交推送。\n"
            "- 不要访问网络上的外部服务，不要修改密钥、CI 配置或部署脚本（除非任务明确要求）。\n"
            "- 不要将 HANDOFF.md 加入提交；需要更新交接进度时直接覆盖工作区根目录的 HANDOFF.md。\n"
            "- 若接近 78~80 轮或上下文接近 180K~200K tokens，先按规则将完整进度覆盖写入工作区根目录 HANDOFF.md，再收尾输出 JSON。\n"
            "- 如果任务无需任何代码改动，保持工作区干净并在结果中说明原因。\n"
            "- 完成后只输出一个 JSON 对象（不要 markdown 代码块外的任何文字），字段：\n"
            '  {"summary": "中文简要说明改动", "changed": true/false, "files": ["relative/path"],'
            ' "testsRun": ["命令"], "risks": "可选风险说明"}\n\n'
            + item_header(payload)
            + handoff_context(payload)
            + transfer_context(payload)
        )
    return (
        "你是 SteadTrack 自动化任务池的编码 Agent。请直接在当前工作区修改代码完成任务，不要输出多余解释。\n"
        "规则：\n"
        "- 只修改与需求相关的文件，保持现有代码风格与最小改动。\n"
        "- 不要执行 git commit / git push / git rebase / git reset --hard，由执行器统一提交推送。\n"
        "- 不要访问网络上的外部服务，不要修改密钥、CI 配置或部署脚本（除非任务明确要求）。\n"
        "- 如果任务无需任何代码改动，保持工作区干净并在结果中说明原因。\n"
        "- 完成后只输出一个 JSON 对象（不要 markdown 代码块外的任何文字），字段：\n"
        '  {"summary": "中文简要说明改动", "changed": true/false, "files": ["relative/path"],'
        ' "testsRun": ["命令"], "risks": "可选风险说明"}\n\n'
        + item_header(payload)
        + transfer_context(payload)
    )


def testing_prompt(payload: dict) -> str:
    return (
        "你是 SteadTrack 自动化任务池的测试 Agent。请只读验证当前分支的改动，不要修改业务代码。\n"
        "规则：\n"
        "- 识别受影响模块并运行最相关的现有测试/构建/类型检查命令，允许必要的只读检查。\n"
        "- 不要提交、推送或修改文件；如测试失败可记录失败原因但不要修复。\n"
        "- 完成后只输出一个 JSON 对象，字段：\n"
        '  {"success": true/false, "passed": true/false, "passedCount": 0, "failedCount": 0,'
        ' "skippedCount": 0, "commands": ["执行的命令"], "summary": "中文结果摘要"}\n\n'
        + item_header(payload)
        + transfer_context(payload)
    )


def acceptance_prompt(payload: dict) -> str:
    criteria = payload.get("criteria") or payload.get("acceptanceCriteria") or []
    criteria_text = ""
    if isinstance(criteria, list) and criteria:
        criteria_text = "\n验收项:\n" + "\n".join(f"- {str(c).strip()}" for c in criteria)
    return (
        "你是 SteadTrack 自动化任务池的验收 Agent。请只读检查当前工作区实现是否满足工作项需求与验收标准。\n"
        "规则：\n"
        "- 不要修改任何文件、不要提交或推送；可以运行只读命令与测试辅助判断。\n"
        "- 逐条评估验收标准，给出名称与是否通过。\n"
        "- 完成后只输出一个 JSON 对象，字段：\n"
        '  {"success": true/false, "accepted": true/false,'
        ' "criteria": [{"name": "验收项", "passed": true/false, "note": "说明"}],'
        ' "summary": "中文验收结论"}\n\n'
        + item_header(payload) + criteria_text + transfer_context(payload)
    )


def release_resolve_prompt(data: dict) -> str:
    """构造联合迭代发布 RELEASE_RESOLVE 冲突解决提示词（包含双方需求描述、冲突 diff 与历史决策）。"""
    ji_key = str(data.get("jointIterationKey") or "JI").strip()
    revision = data.get("revision") or 1
    resolution_branch = str(data.get("resolutionBranch") or "").strip()
    base_ref = str(data.get("baseRef") or "main").strip()
    base_sha = str(data.get("baseSha") or "").strip()
    target = data.get("targetMember") if isinstance(data.get("targetMember"), dict) else {}
    t_key = str(target.get("itemKey") or "").strip()
    t_branch = str(target.get("sourceBranch") or "").strip()
    t_sha = str(target.get("sourceSha") or "").strip()
    t_spec = str(target.get("requirementSpecRef") or target.get("requirementSpec") or "").strip()
    t_cmds = target.get("acceptanceTestCommands") or []

    preceding = data.get("precedingMembers") or []
    preceding_blocks: list[str] = []
    if isinstance(preceding, list) and preceding:
        for item in preceding:
            if not isinstance(item, dict):
                continue
            p_key = str(item.get("itemKey") or "").strip()
            p_order = item.get("mergeOrder")
            p_sha = str(item.get("effectiveSha") or "")[:12]
            p_spec = str(item.get("requirementSpecRef") or item.get("requirementSpec") or "").strip()
            p_files = ", ".join(str(f) for f in (item.get("changedFiles") or [])[:20])
            p_cmds = "; ".join(str(c) for c in (item.get("acceptanceTestCommands") or [])[:10])
            lines = [f"- [order={p_order}] {p_key} (sha={p_sha})"]
            if p_spec:
                lines.append(f"  需求规格/说明: {p_spec[:2000]}")
            if p_files:
                lines.append(f"  变更文件: {p_files}")
            if p_cmds:
                lines.append(f"  验收测试: {p_cmds}")
            preceding_blocks.append("\n".join(lines))
    preceding_text = "\n".join(preceding_blocks) if preceding_blocks else "- (无前序成员，仅与基线 baseSha 冲突)"

    conflict_files = data.get("conflictFiles") or []
    conflict_text = "\n".join(f"- {path}" for path in conflict_files) or "- (未提供)"
    details = data.get("conflictFilesDetail") or []
    detail_blocks: list[str] = []
    if isinstance(details, list):
        for detail in details:
            if not isinstance(detail, dict):
                continue
            detail_blocks.append(
                f"\n### 冲突文件: {detail.get('path')}\n"
                "当前工作区内容（含冲突标记）:\n"
                "```\n" + str(detail.get("content") or "")[:6000] + "\n```\n"
                "本侧（ours，当前待解决成员）相对 merge-base 的差异:\n"
                "```diff\n" + str(detail.get("oursDiff") or "")[:6000] + "\n```\n"
                "对侧（theirs，基线与前序累加树）相对 merge-base 的差异:\n"
                "```diff\n" + str(detail.get("theirsDiff") or "")[:6000] + "\n```"
            )
    details_text = "\n".join(detail_blocks)

    history = data.get("decisionHistory") or []
    history_text = ""
    if isinstance(history, list) and history:
        history_text = "\n## 历史冲突决策参考\n" + "\n".join(
            f"- {str(h)[:500]}" for h in history[:10]
        ) + "\n"

    high_risk = data.get("highRiskPathPatterns") or []
    risk_text = ""
    if isinstance(high_risk, list) and high_risk:
        risk_text = "\n高风险敏感路径规则:\n" + "\n".join(f"- {str(p)}" for p in high_risk[:20]) + "\n"

    target_cmds_text = "\n".join(f"- {str(c)}" for c in t_cmds[:15]) if isinstance(t_cmds, list) and t_cmds else "- (无)"

    return (
        "你是 SteadTrack 联合迭代发布平台的冲突解决 Agent。你当前工作在独立临时解决分支 "
        f"`{resolution_branch}` 上（从干净 `{t_sha[:12]}` 派生并正合入基线与前序成员累加树）。\n"
        "硬性铁律（违者直接阻断）：\n"
        "- 只允许修改当前工作区的文件来解决冲突；严禁执行 git commit / git push / git checkout / "
        "git switch / git merge / git rebase / git reset 等任何 Git 写命令。\n"
        "- 严禁写入、切换或推送源分支（`agent/*`）、目标基线（`main` 等）或只读集成分支（`integration/*`）。\n"
        "- 必须同时保留本侧（当前需求）与对侧（前序需求与基线）的正确业务意图，严禁粗暴丢弃任一方实现。\n"
        "- 必须彻底清除全部冲突标记（<<<<<<<、=======、>>>>>>>）。\n"
        "- 严禁自行降低风险等级；若涉及数据库迁移、鉴权、支付、公共契约变更，suggestedRiskLevel 必须上报 HIGH。\n"
        "- 完成后只输出一个 JSON 对象（不要 markdown 代码块外的任何文字），字段：\n"
        '  {"summary": "中文一句话总结", "decisionSummary": "详细的融合决策说明", '
        '"impactAnalysis": {"affectedModules": ["模块"], "notes": "影响面分析"}, '
        '"suggestedRiskLevel": "LOW|MEDIUM|HIGH", "modifiedFiles": ["relative/path"]}\n\n'
        f"项目 key: {data.get('projectKey') or ''}\n"
        f"联合迭代集: {ji_key} (revision=r{revision})\n"
        f"解决分支: {resolution_branch}\n"
        f"目标基线: {base_ref} ({base_sha})\n\n"
        "## 本侧待解决成员需求\n"
        f"- 工作项: {t_key}\n"
        f"- 源分支: {t_branch} @ {t_sha}\n"
        f"- 需求规格/说明: {t_spec[:4000] if t_spec else '(未提供)'}\n"
        f"- 验收测试命令:\n{target_cmds_text}\n\n"
        "## 对侧基线与前序成员需求\n"
        + preceding_text + "\n\n"
        "## 冲突文件清单\n"
        + conflict_text + "\n"
        + risk_text
        + history_text
        + "\n## 冲突文件内容与双向 Diff"
        + details_text
    )
