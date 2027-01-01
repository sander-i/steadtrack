# 2027-01-01 Regent 接入完善与 Agent 池分组改造方案 · SteadTrack 平台侧

状态：**定稿**（2027-01-01）  
适用范围：SteadTrack 平台仓库 `D:\Project\10-own\public\steadtrack`（`backend/`、`frontend/`、`docs/`）  
配套文档：
- 总览与分工：`docs/2027-01-01-Regent接入完善与Agent池分组改造方案.md`
- regent 侧改造方案（regent 仓库）：`D:\Project\10-own\public\regent\docs\2027-01-01-Regent接入完善-regent改造方案.md`
- 平台侧 OpenCode 任务：`docs/2027-01-01-Regent接入完善-OpenCode任务Prompt.md`
- 协议基准：`docs/ai-executor-regent-protocol.md`
- 上一期方案：`docs/2026-12-31-平台对接regent改造方案与任务拆分.md`（T-01~T-30）
- 已确认预览页：`docs/previews/agent-pool-regent-preview.html` / `agent-pool-regent-preview.png`（已发布预览：`https://4mvbapaqrpu89.doubao.link/app/app_17n0gr1jw33`）

---

## 1. 背景与结论先行

本分册解决 SteadTrack 平台侧的 4 个已确认问题，并明确 1 个 aggregate 路由前置约束：

1. **补齐 hostname（平台侧接收）**：regent 心跳 `capabilities` 顶层上报主机名（上报方改造见 regent 分册），平台白名单接收并落库，节点管理「主机 / 平台」列自动展示 `hostname · platform`，让不同主机（即使同为 `win32`）的 regent 节点可区分。
2. **移除「强制上线」**：当前场景强制上线无实际作用且会制造假在线节点，前端移除入口，后端拒绝 `ONLINE` 手动覆盖，仅保留「强制下线」与「取消手动覆盖」；离线节点只能通过真实心跳恢复在线。
3. **REGENT 形态识别与配色**：区分 REGENT `per-agent` 与 `aggregate`；aggregate 统一使用青绿色 `#0F766E`，per-agent 保持紫色系，LEGACY 保持灰色。
4. **Agent 池分组展示**：Agent 池卡片按 `LEGACY → per-agent → aggregate` 三组展示，组头展示形态色标、节点数与说明。
5. **aggregate 任务路由约束（不在本次 UI 改造范围，接入前需产品拍板）**：aggregate 不是由 regent 自行选 agent；平台必须先确定 `target_agent` 并下发，否则 aggregate 节点不会领取任务（详见 §4）。

当前仓库状态（2027-01-01）：平台/前端/预览的改动已在本地工作区完成但**尚未提交**；regent 仓库存在其它进程并发修改，执行任务前须先核对工作区，已有改动不覆盖、不回退。

---

## 2. 改造范围与非目标

### 2.1 范围内

| 编号 | 改造包 | 核心内容 | 对应任务 |
|---|---|---|---|
| W-A 平台侧 | hostname 白名单接收 | 白名单 12→13 字段；接入指引/协议文档同步；单测 | ST-01 |
| W-B | 移除强制上线 | 后端拒绝 `ONLINE`、保留 `OFFLINE`/取消覆盖；前端删按钮/动作；单测与 IT 同步 | ST-02（后端）、ST-03（前端） |
| W-C | REGENT 形态识别与配色 | 新增 `aiNodeKind()`；节点表、卡片、槽位环的 aggregate 青绿色区分 | ST-04（共享判定）、ST-05（配色） |
| W-D | Agent 池分组展示 | `LEGACY` / `per-agent` / `aggregate` 分组、组头计数与说明 | ST-05 |
| W-E | 预览同步 | 预览 HTML/PNG 与实现一致 | ST-06 |
| W-F | 构建、部署与回滚 | OpenWrt 重新构建前后端镜像并部署到 `[PII_acaf03]`，验收与可回滚 | 人工执行（不交 OpenCode，见 §6） |

### 2.2 明确不做 / 不要改

- **不做数据库迁移**：`hostname` 只需进现有节点 `capabilities` JSON，不新增列；强制上线移除不新增 Flyway 脚本。
- **不改 regent 节点命名规则**：`prefix-host-instanceId[-agentId]` 保持不变，`hostname` 仅作为权威元数据字段补充展示。
- **不删除「强制下线」与「取消手动覆盖」**：仅删除强制上线；历史 `manual_override='ONLINE'` 数据保持只读兼容，不再允许新写入。
- **不让 regent 自行决定 aggregate 的目标 agent**：regent 只按 `payload.targetAgent`/`agentId` 路由，缺失或冲突直接拒单，不做默认回落。
- **不改 LEGACY 协议与旧执行器通道**；不动 `ai-executor-contract.md` 中 LEGACY 语义。
- **不改预览视觉基调与模拟数据映射**：分组顺序、青绿色 `#0F766E` 为已确认方案。

---

## 3. 详细改造设计

### 3.1 W-A 平台侧：hostname 白名单接收

文件：
- `backend/steadtrack-platform/src/main/java/com/steadtrack/ai/service/AiExecutorCapabilityParser.java`
- `backend/steadtrack-platform/src/main/java/com/steadtrack/ai/service/AiExecutorEnrollService.java`
- `docs/ai-executor-regent-protocol.md`
- `backend/steadtrack-platform/src/test/java/com/steadtrack/ai/service/AiRegentCapabilityAndPromptTest.java`

要求：
1. `AiExecutorCapabilityParser.WHITELIST` 由 12 字段扩为 13 字段，新增 `hostname`；完整白名单：
   `agentId / model / contextWindow / thinkingLevels / defaultThinkingLevel / class / adapter / transport / stages / maxConcurrency / version / platform / hostname`。
2. `sanitizeTopLevel` 与 `sanitizeAgentEntry` 均保留 `hostname`：`putString(..., "hostname", raw.get("hostname"), 255)`，trim，超长截断，未知键仍丢弃。
3. `AiExecutorEnrollService` 的 `requestSchema` 与 guide 文案中「白名单 12 字段」改为「白名单 13 字段」，字段列表补 `hostname`。
4. 协议文档 `docs/ai-executor-regent-protocol.md`：§2.3.2 标题改为顶层 13 字段并新增 `hostname` 行（说明 regent 上报 `os.hostname()`，per-agent 与 aggregate 均在节点顶层）；§末尾摘要表同步 12→13。
5. 前端无需改展示逻辑：`nodeHostSummary()` 已读取 `capabilities.hostname` / `platform`，后端落库后「主机 / 平台」列自动显示 `hostname · platform`。若后端 guide 中能力摘要处仍只列 12 项，需同步 13 项。

验收：
- 心跳上报 `hostname: " ws-dev-01 "` 时，落库 `capabilities.hostname = "ws-dev-01"`，响应中可见；`bin/args/env` 等仍被丢弃。
- 平台单元测试断言白名单大小为 13、`hostname` 被保留。
- 无数据库迁移；旧节点无 `hostname` 时页面保持现有展示回退。

---

### 3.2 W-B：移除「强制上线」

#### 前端

文件：
- `frontend/src/features/ai/AiAgentPoolPanel.vue`
- `frontend/src/features/ai/AiAgentPoolPanel.spec.ts`
- `frontend/src/api/ai.ts`（仅注释说明）

要求：
1. 删除卡片操作区「强制上线」按钮（原 `canForce(node, 'ONLINE')` 区域）。
2. `OverrideAction` 收缩为 `'OFFLINE' | 'CLEAR'`；`canForce(node, status)` 只支持 `'OFFLINE'`。
3. 删除 `ONLINE` 成功/失败文案分支；成功文案只保留：
   - `OFFLINE`：`已将节点「{name}」强制下线`
   - `CLEAR`：`已取消节点「{name}」手动覆盖，恢复心跳自检`
   - 失败兜底：`强制下线失败，请稍后重试` / `取消手动覆盖失败，请稍后重试`
4. `MANUAL_OVERRIDE_LABELS` 保留历史 `ONLINE` 映射仅供旧数据只读展示，不再作为可写动作；`AiNodeManualOverride` 类型保留 `'ONLINE' | 'OFFLINE'` 以兼容历史数据和响应类型，注释注明强制上线已移除。
5. 页面提示/注释中的「强制上/下线」改为「强制下线」。
6. 测试：
   - 移除原「管理员强制上线」交互用例，改为断言离线无覆盖节点只渲染「强制下线」、不渲染 `ai-agent-pool-force-online`。
   - 错误处理用例改点「强制下线」按钮。
   - 不得残留未使用的 `deferred` / `AiExecutorNode` 导入。

#### 后端

文件：
- `backend/steadtrack-platform/src/main/java/com/steadtrack/ai/service/AiConfigService.java`
- `backend/steadtrack-platform/src/test/java/com/steadtrack/ai/service/AiConfigServiceRuntimeOverrideTest.java`
- `backend/steadtrack-bootstrap/src/test/java/com/steadtrack/ai/AiRuntimeConfigAndManualOverrideIT.java`

要求：
1. `AiConfigService.updateNodeManualOverride`：
   - `status == "ONLINE"` 直接抛 `BadRequestException("强制上线功能已移除，离线节点只能通过自身心跳恢复在线")`。
   - 其余非 `OFFLINE` 抛 `BadRequestException("手动节点状态仅支持 OFFLINE（强制下线）")`。
   - 不再有 `ONLINE` 分支；审计文案固定为「管理员强制设置执行器节点「{name}」下线」；`pinReconciler` 仅在 `OFFLINE` 时触发。
2. 保留读取路径对历史 `manual_override='ONLINE'` 的兼容（不改 SQL、不迁移数据）；部署后可检查线上库是否仍有历史 ONLINE 覆盖，如有建议人工清除（属于运维动作，非本次迁移）。
3. 单元测试 `AiConfigServiceRuntimeOverrideTest`：
   - 权限校验继续覆盖；
   - 新增断言 `ONLINE` 返回 400 且 message 含「强制上线」；
   - 原 `ONLINE` 校验用例（reason 超长、节点不存在、禁用节点）改用 `OFFLINE`；
   - 手动覆盖取消用例的历史前置值改为 `OFFLINE`。
4. 集成测试 `AiRuntimeConfigAndManualOverrideIT`：
   - 先断言 `overrideNode(nodeId, "ONLINE", ...)` 返回 400、message 含「强制上线」、DB `manual_override` 保持 NULL；
   - 改为调用 `heartbeat()` 使节点真实上线后再触发任务；
   - 保留强制下线（心跳接受但有效状态离线、不可领取）、取消覆盖恢复在线、领取租约 90 秒等断言；
   - 断言 `AI_EXECUTOR_NODE_OVERRIDE_UPDATED` 与 `AI_EXECUTOR_NODE_OVERRIDE_CLEARED` 审计事件。

验收：
- 前端无可点击的强制上线入口；手动调用 `PUT /api/v1/ai-config/executor-nodes/{id}/manual-override` 传 `{"status":"ONLINE"}` 返回 400。
- 强制下线与取消覆盖功能不回退，既有权限/审计规则保持。
- `AiConfigServiceRuntimeOverrideTest`、`AiRegentCapabilityAndPromptTest` 通过。

---

### 3.3 W-C / W-D：REGENT 形态识别、配色与 Agent 池分组

#### 共享判定

文件：
- `frontend/src/features/ai/aiFormat.ts`
- `frontend/src/features/ai/aiFormat.spec.ts`

新增：
- 类型 `AiNodeKind = 'LEGACY' | 'PER_AGENT' | 'AGGREGATE'`。
- 常量 `AI_NODE_KIND_ORDER = ['LEGACY', 'PER_AGENT', 'AGGREGATE']`。
- 元数据 `AI_NODE_KIND_META`：
  - `LEGACY`: label `LEGACY`，描述「旧版执行器直连节点」，色标 class `kind-chip--legacy`。
  - `PER_AGENT`: label `per-agent`，描述「REGENT · 每个 agent 独立注册一个节点」，色标 class `kind-chip--per-agent`。
  - `AGGREGATE`: label `aggregate`，描述「REGENT · 单个节点聚合多个 agent」，色标 class `kind-chip--aggregate`。
- 判定函数 `aiNodeKind(node)`：
  - `apiProtocol` trim/大写后不等于 `REGENT` → `LEGACY`；
  - `capabilities.agents` 是非空数组 → `AGGREGATE`；
  - 其余 → `PER_AGENT`（空数组按 per-agent，与后端 `AiJobNodeAssigner` / claim SQL 的 `agents` 非空判断一致）。

#### Agent 池分组（AiAgentPoolPanel.vue）

要求：
1. 节点卡片区域改为 `.agent-groups` 容器，按 `AI_NODE_KIND_ORDER` 分组渲染；空组不渲染。
2. 每组包含组头：
   - `.kind-chip` 形态色标 + `data-test="ai-agent-pool-group-title"`；
   - 节点数 `{{ group.nodes.length }} 个节点`；
   - 说明 `{{ group.meta.description }}`。
3. 分组容器属性：`data-test="ai-agent-pool-group-legacy"` / `ai-agent-pool-group-per-agent` / `ai-agent-pool-group-aggregate`，并带 `data-kind`；外层保留 `data-test="ai-agent-pool-list"`。
4. 卡片节点仍保留 `data-test="ai-agent-pool-row"` 与 `data-node-id`；卡片头新增形态色标 `data-test="ai-agent-pool-node-kind"` 与 `data-kind`。
5. 分组后所有既有卡片测试仍成立（默认 fixture 为 LEGACY，单组内行顺序不变；混合节点按组排序）。

#### 视觉配色

文件：
- `frontend/src/features/ai/AiAgentPoolPanel.vue`
- `frontend/src/features/ai/AiExecutorNodeManager.vue`

规则：
| 形态 | 协议标签 | 形态色标 | 卡片/其他 |
|---|---|---|---|
| LEGACY | 浅色描边 `LEGACY` | 灰 `kind-chip--legacy` | 默认卡片边框 |
| REGENT per-agent | 深色实心 `REGENT`（Element Plus primary / 品牌紫 `--v3-brand`） | 紫色 `kind-chip--per-agent` / `is-per-agent` | 默认卡片边框；在线槽位环保持品牌色（≥75% 仍用 warning） |
| REGENT aggregate | 青绿 `#0F766E` 实心 `REGENT`（`.protocol-tag--aggregate`） | 青绿 `kind-chip--aggregate` / `is-aggregate` | 卡片边框青绿 `rgba(15,118,110,.35)`；在线槽位环青绿 `#0f766e`（≥75% 仍用 warning） |

节点管理表（`AiExecutorNodeManager.vue`）：
1. 协议标签增加 `:class="{ 'protocol-tag--aggregate': nodeKind(node) === 'AGGREGATE' }"`、`:data-kind="nodeKind(node)"`；保留 `data-protocol="REGENT"` 与 `data-type="primary"`（兼容既有测试/样式）。
2. 协议标签后新增形态文字 `data-test="ai-node-manager-regent-mode"`：per-agent 显示 `per-agent`（primary 浅底），aggregate 显示 `aggregate`（青绿浅底）；LEGACY 不显示。
3. 通过 `:deep`/普通选择器覆盖 `.protocol-tag--aggregate.el-tag` 的 Element Plus 变量：`--el-tag-bg-color / --el-tag-border-color: #0f766e; --el-tag-text-color: #fff`。

#### 测试

- `AiAgentPoolPanel.spec.ts` 新增分组/色标用例：
  - 构造 LEGACY、REGENT per-agent、REGENT aggregate 三节点，断言 `.agent-group` `data-kind` 顺序为 `['LEGACY','PER_AGENT','AGGREGATE']`，组标题分别为 `LEGACY` / `per-agent` / `aggregate`；
  - 断言三种卡片 `data-kind` 与形态色标 class（`kind-chip--legacy` / `--per-agent` / `--aggregate`）。
- `AiExecutorNodeManager.spec.ts` 新增用例：
  - per-agent：协议标签 `data-kind="PER_AGENT"`、无 `protocol-tag--aggregate`、形态文字 `per-agent`；
  - aggregate：协议标签 `data-kind="AGGREGATE"`、有 `protocol-tag--aggregate`、形态文字 `aggregate` 且带 `is-aggregate`。
- `aiFormat.spec.ts` 新增 `aiNodeKind` 三分支 + 空 `agents` 数组 + 元数据断言。
- 既有测试兼容：`data-protocol="REGENT"`、`data-type="primary"`、`data-test="ai-agent-pool-row"`、`data-test="ai-agent-pool-node-id"` 等保持不变。

---

### 3.4 W-E：预览同步

文件：
- `docs/previews/agent-pool-regent-preview.html`
- `docs/previews/agent-pool-regent-preview.png`
- 已发布页面：`app_17n0gr1jw33`（预览页更新需保持与代码一致）

预览需体现：
1. 卡片按 `LEGACY（2）→ per-agent（3）→ aggregate（1）` 分组，组头色标、数量、说明齐全。
2. aggregate 卡片：青绿槽位环、青绿边框、`aggregate` 色标；节点表 `REGENT` 标签为青绿色并追加 `aggregate` 形态文字，其余 REGENT 行带 `per-agent` 形态文字。
3. 主机列示例：`win · win32`、`lab-02 · win32`（不同主机同平台）；LEGACY `win · win32`、`nas · linux`。
4. 无「强制上线」按钮；卡片能力摘要为 13 项 / aggregate 4 项（agents、hostname、platform、stages）。
5. 截图尺寸 1400×2189（Chrome headless 渲染并裁剪底部空白）。

---

## 4. aggregate 任务路由现状与待拍板项（接入前置约束）

### 4.1 现状（已实现，不可误解）

- **不是 regent 自选 agent**。平台在任务入队时把目标写进 `ai_job.target_agent`；`targetNode` 可同时指定，平台会校验节点支持该 agent。
- 未指定 `targetNode` 时，平台 `AiJobNodeAssigner` 在支持该 `target_agent` 的在线 REGENT 节点中做软指派（运行中任务最少者，并列按最近指派时间轮转）。
- aggregate 节点 claim SQL 强制要求：`j.target_agent IS NOT NULL` 且该节点 `ai_executor_node_agent` 中存在对应 `agent_id` 且 `status='ACTIVE'`；per-agent 节点按节点绑定的 agent 匹配，允许 `target_agent IS NULL`。
- claim 下发 payload 同时写 `agentId = targetAgent` 与 `targetAgent`；regent `parseJobResponse`：
  - per-agent 节点：节点本地映射决定 agent，payload 指定的 agent 若与节点映射不同 → `TARGET_CONFLICT`；
  - aggregate 节点：payload 缺失目标 → `MISSING_TARGET_AGENT`；
  - `payload.agentId` 与 `payload.targetAgent` 不一致 → `TARGET_CONFLICT`；
  - 未知节点 → `UNKNOWN_TARGET_NODE`；绝不回落默认 agent。
- 当前触发弹窗 placeholder 为「不指定（平台自动选择）」，但平台目前不会替 aggregate 选择 agent；**未指定 `targetAgent` 的定时任务/手工任务不会被 aggregate 节点领取**。自动阶段推进任务会继承上一阶段 payload（包含可能存在的 `targetAgent`），但首阶段/定时触发没有该字段时仍为 NULL。

### 4.2 建议的后续决策（不阻塞本轮 UI 改造，但接入 aggregate 前必须定）

| 选项 | 说明 | 影响 |
|---|---|---|
| A. 显式指定（最小改动） | 触发任务/定时配置必须选 `targetAgent`；不选时明确提示「仅有 per-agent 节点可承接」 | 无需改平台调度逻辑，但定时任务需补配置 |
| B. 平台默认 agent 策略 | 按阶段/项目配置默认 agent（或从节点池按 class/优先级选一个），在入队前写入 `target_agent` | 需新增配置项与选择算法，regent 仍不参与选择 |
| C. 混合节点池 | 自动任务不指定 agent 时仅由 per-agent 节点承接；aggregate 只接显式指定任务 | 规则简单，但 aggregate 利用率受限 |

要求：**本轮不擅自实现 4.2 中任何策略**；若产品确认选型，单独出一页任务拆分再改。本轮只需保证 aggregate 路由行为与上文一致、不在前端伪造「自动选择」。

---

## 5. 本地验证命令

前端（`frontend/` 目录）：
- `npm run typecheck`
- `npx vitest run src/features/ai/aiFormat.spec.ts src/features/ai/AiAgentPoolPanel.spec.ts src/features/ai/AiExecutorNodeManager.spec.ts`
- `npx eslint <changed files> --max-warnings=0`

平台后端（本机默认 Java 17 不满足项目要求，用 JDK 21 容器；PowerShell 需给每个 `-D` 参数单独加引号）：
- `docker run --rm -v "D:/Project/10-own/public/steadtrack/backend:/build" -v "C:/Users/Administrator/.m2:/root/.m2" -w /build maven:3.9-eclipse-temurin-21 mvn -q -pl steadtrack-platform -am "-Dtest=AiRegentCapabilityAndPromptTest,AiConfigServiceRuntimeOverrideTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`
- 测试代码编译：`mvn -q -pl steadtrack-bootstrap -am "-DskipTests" test-compile`（同上容器参数）
- 集成测试 `AiRuntimeConfigAndManualOverrideIT` 依赖宿主 Docker/Testcontainers，需在有 Docker 的宿主机环境运行；至少保证编译通过并审阅断言。

regent 侧命令见 regent 仓库方案文档。

---

## 6. OpenWrt 部署与回滚（W-F，人工执行，不交 OpenCode）

目标主机：`root@[PII_acaf03]`（密钥 `~/.ssh/id_ed25519`）  
部署目录：`/opt/steadtrack/deploy/host`，compose 项目名必须为 `steadtrack`（切勿漏 `-p steadtrack`，否则会误建 `host` 项目）。  
入口：`https://st.internal`（宿主 nginx 443 → `127.0.0.1:27444`）。  
当前线上镜像：`ci-20270101-1709-iter`（api/web）；可回滚旧镜像：`ci-20261231-2232-iter`；数据库 Flyway 当前 v35（本轮无新迁移）。

执行步骤：
1. 部署前备份：
   - 备份 `.env`；
   - `docker compose -p steadtrack exec -T postgres pg_dump ...` 生成带时间戳的 DB dump（沿用既有备份命名）；记录当前 `TAG`。
2. 本地构建新 tag（建议 `ci-20270101-<HHMM>-iter`）：
   - `docker build -t steadtrack/api:<tag> backend`
   - `docker build -t steadtrack/web:<tag> frontend`（按仓库实际 Dockerfile 构建上下文）
   - `docker save` 分别导出 tar，`scp` 到 OpenWrt `/tmp`，在宿主 `docker load`。
3. 更新 `/opt/steadtrack/deploy/host/.env` 中 `TAG=<新 tag>`，执行 `docker compose -p steadtrack up -d`；确认 4 容器 healthy、无反复重启。
4. 线上冒烟：
   - 管理员打开 Agent 池：确认三分组、aggregate 青绿标、无强制上线按钮；
   - 节点管理表无强制上线相关入口/操作；
   - 接口冒烟：`PUT /api/v1/ai-config/executor-nodes/{id}/manual-override` 传 `{"status":"ONLINE"}` 返回 400 且 message 为「强制上线功能已移除，离线节点只能通过自身心跳恢复在线」；传 `OFFLINE`/`DELETE` 仍正常；
   - 如已有 REGENT 节点心跳，检查数据库节点 `capabilities` 中 `hostname` 已落库、页面主机列显示 `hostname · platform`；没有 REGENT 节点时至少确认指南/文档与接口白名单行为；
   - 检查平台健康接口、错误日志无 500 激增。
5. 回滚：将 `.env` 的 `TAG` 改回部署前记录的旧值，执行 `docker compose -p steadtrack up -d`；如有 DB 异常可用部署前 dump 恢复（本轮无迁移通常无需回滚 DB）。

---

## 7. 验收清单（平台侧 Definition of Done）

- [ ] 平台：白名单 13 字段包含 `hostname`（trim、≤255、未知键仍丢弃）；`docs/ai-executor-regent-protocol.md` 与接入 guide 同步为 13 字段。
- [ ] 平台：不存在「强制上线」入口；API 对 `ONLINE` 返回 400 且不改写 `manual_override`；`OFFLINE` 与取消覆盖行为、审计事件不回退。
- [ ] 前端：Agent 池按 `LEGACY → per-agent → aggregate` 分组展示；组头有色标、数量、说明；空组不显示。
- [ ] 前端：aggregate 在卡片/节点表/槽位环使用青绿 `#0F766E`，per-agent 保持紫色系，LEGACY 保持灰色；节点表显示形态文字 `per-agent` / `aggregate`。
- [ ] 前端：`npm run typecheck`、`aiFormat.spec.ts`、`AiAgentPoolPanel.spec.ts`、`AiExecutorNodeManager.spec.ts`、ESLint 全部通过；后端相关单测通过、bootstrap 测试代码编译通过。
- [ ] 预览页与实现一致，已更新并可在原链接查看；截图无布局截断或文字溢出。
- [ ] OpenWrt 完成部署（W-F）且冒烟通过、回滚 tag/dump 已记录；或者明确记录未部署原因。
- [ ] 不在本轮擅自实现 aggregate 自动选 agent 策略；如产品确认，单独拆任务按 §4.2 推进。

---

## 8. OpenCode 任务映射（平台侧）

任务清单见 `docs/2027-01-01-Regent接入完善-OpenCode任务Prompt.md`：

| 任务 | 章节 | 依赖 |
|---|---|---|
| ST-01 平台 hostname 白名单接收 | §3.1 | 无 |
| ST-02 后端移除强制上线 | §3.2 后端 | 无 |
| ST-03 前端移除强制上线入口 | §3.2 前端 | 无（须先于 ST-05 完成） |
| ST-04 `aiNodeKind` 与形态元数据 | §3.3 共享判定 | 无 |
| ST-05 Agent 池分组 + 形态配色 + 节点表色标 | §3.3 | ST-03、ST-04 |
| ST-06 预览页同步（本地，不对外发布） | §3.4 | ST-03、ST-05 |

不交 OpenCode：§6 OpenWrt 部署与回滚、预览页对外发布、§4.2 产品拍板。
