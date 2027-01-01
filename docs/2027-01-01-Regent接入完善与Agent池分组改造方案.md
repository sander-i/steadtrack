# 2027-01-01 Regent 接入完善与 Agent 池分组改造方案（总览）

状态：**定稿**（2027-01-01）  
本文件为总览与分工索引；设计细节、执行命令与任务清单已按仓库拆分为独立文档。

## 0. 文档拆分

| 分册 | 位置 | 内容 |
|---|---|---|
| SteadTrack 平台侧改造方案 | `docs/2027-01-01-Regent接入完善-steadtrack改造方案.md`（本仓库） | W-A 平台侧（白名单 13 字段）、W-B、W-C、W-D、W-E；aggregate 路由现状；本地验证命令；OpenWrt 部署回滚；平台侧 DoD |
| SteadTrack 平台侧 OpenCode 任务 | `docs/2027-01-01-Regent接入完善-OpenCode任务Prompt.md`（本仓库） | ST-01 ~ ST-06，可按任务逐条交给 OpenCode 执行 |
| regent 侧改造方案 | `D:\Project\10-own\public\regent\docs\2027-01-01-Regent接入完善-regent改造方案.md` | W-A regent 侧：心跳 `capabilities` 顶层 `hostname` 上报 |
| regent 侧 OpenCode 任务 | `D:\Project\10-own\public\regent\docs\2027-01-01-Regent接入完善-OpenCode任务Prompt.md` | RG-01，一条任务，单独开一个会话 |

设计依据：
- 已确认的预览页：`docs/previews/agent-pool-regent-preview.html` / `agent-pool-regent-preview.png`，已发布预览：`https://4mvbapaqrpu89.doubao.link/app/app_17n0gr1jw33`
- 协议基准：`docs/ai-executor-regent-protocol.md`
- 上一期方案：`docs/2026-12-31-平台对接regent改造方案与任务拆分.md`（T-01~T-30、R-01~R-11）

---

## 1. 背景与结论先行

本轮解决 4 个已确认问题，并明确 1 个 aggregate 路由前置约束：

1. **补齐 hostname（协议 + 平台）**：regent 心跳 `capabilities` 顶层上报主机名，平台白名单接收并落库，节点管理「主机 / 平台」列自动展示 `hostname · platform`，让不同主机（即使同为 `win32`）的 regent 节点可区分。
2. **移除「强制上线」**：当前场景强制上线无实际作用且会制造假在线节点，前端移除入口，后端拒绝 `ONLINE` 手动覆盖，仅保留「强制下线」与「取消手动覆盖」；离线节点只能通过真实心跳恢复在线。
3. **REGENT 形态识别与配色**：区分 REGENT `per-agent` 与 `aggregate`；aggregate 统一使用青绿色 `#0F766E`，per-agent 保持紫色系，LEGACY 保持灰色。
4. **Agent 池分组展示**：Agent 池卡片按 `LEGACY → per-agent → aggregate` 三组展示，组头展示形态色标、节点数与说明。
5. **aggregate 任务路由约束（不在本次 UI 改造范围，接入前需产品拍板）**：aggregate 不是由 regent 自行选 agent；平台必须先确定 `target_agent` 并下发，否则 aggregate 节点不会领取任务（详见 SteadTrack 分册 §4）。

当前仓库状态（2027-01-01）：平台/前端/预览的改动已在本地工作区完成但**尚未提交**；regent 仓库存在其它进程并发修改，执行任务前须先核对工作区，已有改动不覆盖、不回退。

---

## 2. 改造范围与分工

| 编号 | 改造包 | 仓库 | 核心内容 | 任务 |
|---|---|---|---|---|
| W-A regent | hostname 上报 | regent | 心跳 `capabilities` 顶层增加 `hostname` | RG-01 |
| W-A platform | hostname 接收 | steadtrack | 白名单 12→13；接入指引/协议文档同步；单测 | ST-01 |
| W-B | 移除强制上线 | steadtrack | 后端拒绝 `ONLINE`；前端删按钮/动作；测试与审计同步 | ST-02（后端）、ST-03（前端） |
| W-C | REGENT 形态识别与配色 | steadtrack | 新增 `aiNodeKind()`；节点表、卡片、槽位环的 aggregate 青绿色区分 | ST-04（共享判定）、ST-05（配色） |
| W-D | Agent 池分组展示 | steadtrack | `LEGACY` / `per-agent` / `aggregate` 分组、组头计数与说明 | ST-05 |
| W-E | 预览同步 | steadtrack | 预览 HTML/PNG 与实现一致 | ST-06 |
| W-F | 构建、部署与回滚 | OpenWrt | 重新构建前后端镜像并部署到 `[PII_acaf03]`，验收与可回滚 | 人工执行（不交 OpenCode，见平台分册 §6） |

### 2.1 明确不做 / 不要改

- **不做数据库迁移**：`hostname` 只需进现有节点 `capabilities` JSON，不新增列；强制上线移除不新增 Flyway 脚本。
- **不改 regent 节点命名规则**：`prefix-host-instanceId[-agentId]` 保持不变，`hostname` 仅作为权威元数据字段补充展示。
- **不删除「强制下线」与「取消手动覆盖」**：仅删除强制上线；历史 `manual_override='ONLINE'` 数据保持只读兼容，不再允许新写入。
- **不让 regent 自行决定 aggregate 的目标 agent**：regent 只按 `payload.targetAgent`/`agentId` 路由，缺失或冲突直接拒单，不做默认回落。
- **不改 LEGACY 协议与旧执行器通道**；不动 `ai-executor-contract.md` 中 LEGACY 语义。
- **不改预览视觉基调与模拟数据映射**：分组顺序、青绿色 `#0F766E` 为已确认方案。

---

## 3. 跨仓接口约定（hostname）

- 心跳 `capabilities` JSON 顶层新增可选字段 `hostname?: string`；取值 `os.hostname()`（可被配置/测试注入覆盖），自动 trim，空串省略，平台侧最长保留 255 字符。
- aggregate 形态：`hostname` 只在节点顶层；`agents[]` 条目不携带 `hostname`。
- `parseWireCapabilities()` 透传 `hostname`，对未知键保持兼容；平台侧白名单之外字段仍丢弃。
- 无数据库迁移：`hostname` 存入节点现有 `capabilities` JSON。
- 详细设计：regent 侧见 regent 分册 §2；平台侧见 SteadTrack 分册 §3.1。

---

## 4. aggregate 任务路由现状与待拍板项

- 现状：平台在任务入队时把目标写进 `ai_job.target_agent`；aggregate 节点 claim 要求 `target_agent IS NOT NULL` 且节点 `ai_executor_node_agent` 有对应 ACTIVE 记录；payload 缺失目标 → `MISSING_TARGET_AGENT`，绝不回落默认 agent。**未指定 `targetAgent` 的定时任务/手工任务不会被 aggregate 节点领取**。
- 待拍板（接入 aggregate 前必须定，本轮不实施）：

| 选项 | 说明 | 影响 |
|---|---|---|
| A. 显式指定（最小改动） | 触发任务/定时配置必须选 `targetAgent`；不选时明确提示「仅有 per-agent 节点可承接」 | 无需改平台调度逻辑，但定时任务需补配置 |
| B. 平台默认 agent 策略 | 按阶段/项目配置默认 agent（或从节点池按 class/优先级选一个），在入队前写入 `target_agent` | 需新增配置项与选择算法，regent 仍不参与选择 |
| C. 混合节点池 | 自动任务不指定 agent 时仅由 per-agent 节点承接；aggregate 只接显式指定任务 | 规则简单，但 aggregate 利用率受限 |

要求：**本轮不擅自实现 4.2 中任何策略**；若产品确认选型，单独出一页任务拆分再改。完整现状见 SteadTrack 分册 §4。

---

## 5. 任务分工与执行顺序

| 任务 | 内容 | 依赖 | 执行方 |
|---|---|---|---|
| RG-01 | regent hostname 协议实现与测试 | 无 | OpenCode（regent 仓库） |
| ST-01 | 平台白名单 13 字段、guide、协议文档与测试 | 无 | OpenCode（steadtrack 仓库） |
| ST-02 | 后端移除强制上线 + 单测/IT 改写 | 无 | OpenCode |
| ST-03 | 前端移除强制上线入口与测试 | 无 | OpenCode |
| ST-04 | `aiNodeKind` / 元数据与单测 | 无 | OpenCode |
| ST-05 | Agent 池分组 + 形态配色 + 节点表色标与测试 | ST-03、ST-04 | OpenCode |
| ST-06 | 预览页本地同步（不对外发布） | ST-03、ST-05 | OpenCode |
| W-F | 构建镜像、部署 OpenWrt、线上冒烟与回滚演练 | ST/RG 完成 | 人工审批执行（不交 OpenCode） |
| WB-P1 | aggregate 未指定 `targetAgent` 的默认策略 | 产品确认 | 待拍板，不在本轮实施 |

OpenCode 执行规则适配：每条任务单独开一个会话，按 100 次模型调用预算控制（主线程约 70 次停止收尾）；只改任务列出的「允许修改」文件；不写 `HANDOFF.md`；不提交、不部署、不发布；已有实现只核对补齐，不重写。

---

## 6. 验收清单（汇总 Definition of Done）

- [ ] regent：per-agent 与 aggregate 心跳 `capabilities` 顶层均上报 `hostname`；aggregate `agents[]` 条目不重复带 hostname；`npm run typecheck` 与相关测试通过。
- [ ] 平台：白名单 13 字段包含 `hostname`（trim、≤255、未知键仍丢弃）；`docs/ai-executor-regent-protocol.md` 与接入 guide 同步为 13 字段。
- [ ] 平台：不存在「强制上线」入口；API 对 `ONLINE` 返回 400 且不改写 `manual_override`；`OFFLINE` 与取消覆盖行为、审计事件不回退。
- [ ] 前端：Agent 池按 `LEGACY → per-agent → aggregate` 分组展示；组头有色标、数量、说明；空组不显示。
- [ ] 前端：aggregate 在卡片/节点表/槽位环使用青绿 `#0F766E`，per-agent 保持紫色系，LEGACY 保持灰色；节点表显示形态文字 `per-agent` / `aggregate`。
- [ ] 前端：`npm run typecheck`、`aiFormat.spec.ts`、`AiAgentPoolPanel.spec.ts`、`AiExecutorNodeManager.spec.ts`、ESLint 全部通过；后端相关单测通过、bootstrap 测试代码编译通过。
- [ ] 预览页与实现一致，已更新并可在原链接查看；截图无布局截断或文字溢出。
- [ ] OpenWrt 完成部署（W-F）且冒烟通过、回滚 tag/dump 已记录；或者明确记录未部署原因。
- [ ] 不在本轮擅自实现 aggregate 自动选 agent 策略；如产品确认，单独拆任务推进。
