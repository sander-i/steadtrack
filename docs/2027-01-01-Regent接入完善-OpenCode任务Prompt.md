# OpenCode 可执行 Prompt：Regent 接入完善与 Agent 池分组（SteadTrack 平台侧，2027-01-01）

适用仓库：`D:\Project\10-own\public\steadtrack`（后端 `backend/`、前端 `frontend/`、文档 `docs/`）
设计依据：`docs/2027-01-01-Regent接入完善-steadtrack改造方案.md`

执行方式：
- 顺序 ST-01 → ST-02 → ST-03 → ST-04 → ST-05 → ST-06，每条单独开一个会话；ST-05 必须等 ST-03、ST-04 完成后再开（与 ST-03 共用 `AiAgentPoolPanel.vue`）。
- 同一工作目录不要同时开多个 OpenCode 会话改同一批文件。
- 单会话按 100 次模型调用预算控制（主线程约 70 次即停止收尾）；本批任务不派发子代理。

通用约束：
- 只使用本地代码、本地测试与合成占位数据；不连接真实 SteadTrack 部署或模型，不访问 OpenWrt 或任何远端主机，不改真实配置，不使用真实凭据、`.env`、令牌。
- 不部署、不构建/推送镜像、不发布预览页到外部链接。
- 不写 `HANDOFF.md`；不执行 git add/commit/push。
- 只改各任务列出的「允许修改」文件，其它文件只读；工作区已有其它会话/并行任务的改动不覆盖、不回退。
- 若工作区已存在符合下述要求的实现，只做核对与补齐缺口，不要重写已符合要求的代码。
- 环境：前端命令在 `frontend/` 目录执行；后端命令用 JDK 21 容器执行（见各任务验证）。

---

## ST-01 平台 hostname 白名单接收

在 SteadTrack 平台后端受理 regent 心跳 `capabilities` 顶层新增字段 `hostname`，并同步接入指引与协议文档：

1. `AiExecutorCapabilityParser.WHITELIST` 由 12 字段扩为 13 字段，新增 `hostname`；完整白名单：`agentId / model / contextWindow / thinkingLevels / defaultThinkingLevel / class / adapter / transport / stages / maxConcurrency / version / platform / hostname`。
2. `sanitizeTopLevel` 与 `sanitizeAgentEntry` 均保留 `hostname`：`putString(..., "hostname", raw.get("hostname"), 255)`，trim，超长截断，未知键仍丢弃。
3. `AiExecutorEnrollService` 的 `requestSchema` 与 guide 文案中「白名单 12 字段」改为「白名单 13 字段」，字段列表补 `hostname`；若 guide 能力摘要处只列 12 项则同步为 13 项。
4. `docs/ai-executor-regent-protocol.md`：§2.3.2 标题改为顶层 13 字段并新增 `hostname` 行（说明 regent 上报 `os.hostname()`，per-agent 与 aggregate 均在节点顶层）；末尾摘要表同步 12→13。
5. 前端无需改展示逻辑：`nodeHostSummary()` 已读取 `capabilities.hostname` / `platform`，后端落库后「主机 / 平台」列自动显示 `hostname · platform`。
6. 单元测试断言：白名单大小为 13；`hostname` 被保留并清洗（trim、≤255）；`bin/args/env` 等未知键仍被丢弃；旧节点无 `hostname` 时展示回退不受影响。

允许修改：`backend/steadtrack-platform/src/main/java/com/steadtrack/ai/service/AiExecutorCapabilityParser.java`、`backend/steadtrack-platform/src/main/java/com/steadtrack/ai/service/AiExecutorEnrollService.java`、`backend/steadtrack-platform/src/test/java/com/steadtrack/ai/service/AiRegentCapabilityAndPromptTest.java`、`docs/ai-executor-regent-protocol.md`
禁止修改：其它后端/前端文件、数据库迁移、部署配置、`HANDOFF.md`

验证：`docker run --rm -v "D:/Project/10-own/public/steadtrack/backend:/build" -v "C:/Users/Administrator/.m2:/root/.m2" -w /build maven:3.9-eclipse-temurin-21 mvn -q -pl steadtrack-platform -am "-Dtest=AiRegentCapabilityAndPromptTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`

---

## ST-02 后端移除「强制上线」

移除节点手动覆盖中的「强制上线」能力，仅保留「强制下线」与「取消手动覆盖」：

1. `AiConfigService.updateNodeManualOverride`：
   - `status == "ONLINE"` 直接抛 `BadRequestException("强制上线功能已移除，离线节点只能通过自身心跳恢复在线")`。
   - 其余非 `OFFLINE` 抛 `BadRequestException("手动节点状态仅支持 OFFLINE（强制下线）")`。
   - 不再有 `ONLINE` 分支；审计文案固定为「管理员强制设置执行器节点「{name}」下线」；`pinReconciler` 仅在 `OFFLINE` 时触发。
2. 保留读取路径对历史 `manual_override='ONLINE'` 的兼容，不改 SQL、不做数据迁移。
3. `AiConfigServiceRuntimeOverrideTest`：权限校验继续覆盖；新增断言 `ONLINE` 返回 400 且 message 含「强制上线」；原 `ONLINE` 校验用例（reason 超长、节点不存在、禁用节点）改用 `OFFLINE`；手动覆盖取消用例的历史前置值改为 `OFFLINE`。
4. `AiRuntimeConfigAndManualOverrideIT`：
   - 先断言 `overrideNode(nodeId, "ONLINE", ...)` 返回 400、message 含「强制上线」、DB `manual_override` 保持 NULL；
   - 改为调用 `heartbeat()` 使节点真实上线后再触发任务；
   - 保留强制下线（心跳接受但有效状态离线、不可领取）、取消覆盖恢复在线、领取租约 90 秒等断言；
   - 断言 `AI_EXECUTOR_NODE_OVERRIDE_UPDATED` 与 `AI_EXECUTOR_NODE_OVERRIDE_CLEARED` 审计事件。

允许修改：`backend/steadtrack-platform/src/main/java/com/steadtrack/ai/service/AiConfigService.java`、`backend/steadtrack-platform/src/test/java/com/steadtrack/ai/service/AiConfigServiceRuntimeOverrideTest.java`、`backend/steadtrack-bootstrap/src/test/java/com/steadtrack/ai/AiRuntimeConfigAndManualOverrideIT.java`
禁止修改：其它后端/前端文件、数据库迁移、部署配置、`HANDOFF.md`

验证：
- 单测：`docker run --rm -v "D:/Project/10-own/public/steadtrack/backend:/build" -v "C:/Users/Administrator/.m2:/root/.m2" -w /build maven:3.9-eclipse-temurin-21 mvn -q -pl steadtrack-platform -am "-Dtest=AiConfigServiceRuntimeOverrideTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`
- 测试代码编译：`docker run --rm -v "D:/Project/10-own/public/steadtrack/backend:/build" -v "C:/Users/Administrator/.m2:/root/.m2" -w /build maven:3.9-eclipse-temurin-21 mvn -q -pl steadtrack-bootstrap -am "-DskipTests" test-compile`
- `AiRuntimeConfigAndManualOverrideIT` 依赖宿主 Docker/Testcontainers，至少保证编译通过与断言审阅，不强制实跑。

---

## ST-03 前端移除「强制上线」入口

1. 删除卡片操作区「强制上线」按钮（原 `canForce(node, 'ONLINE')` 区域）。
2. `OverrideAction` 收缩为 `'OFFLINE' | 'CLEAR'`；`canForce(node, status)` 只支持 `'OFFLINE'`。
3. 删除 `ONLINE` 成功/失败文案分支；成功文案只保留：
   - `OFFLINE`：`已将节点「{name}」强制下线`
   - `CLEAR`：`已取消节点「{name}」手动覆盖，恢复心跳自检`
   - 失败兜底：`强制下线失败，请稍后重试` / `取消手动覆盖失败，请稍后重试`
4. `MANUAL_OVERRIDE_LABELS` 保留历史 `ONLINE` 映射仅供旧数据只读展示，不再作为可写动作；`AiNodeManualOverride` 类型保留 `'ONLINE' | 'OFFLINE'` 以兼容历史数据和响应类型，注释注明强制上线已移除。
5. 页面提示/注释中的「强制上/下线」改为「强制下线」；`frontend/src/api/ai.ts` 仅补注释说明。
6. 测试：移除原「管理员强制上线」交互用例，改为断言离线无覆盖节点只渲染「强制下线」、不渲染 `ai-agent-pool-force-online`；错误处理用例改点「强制下线」按钮；不得残留未使用的 `deferred` / `AiExecutorNode` 导入。

允许修改：`frontend/src/features/ai/AiAgentPoolPanel.vue`、`frontend/src/features/ai/AiAgentPoolPanel.spec.ts`、`frontend/src/api/ai.ts`
禁止修改：其余前端文件（Agent 池分组与形态配色留给 ST-05）、后端、`docs/`、`HANDOFF.md`

验证（`frontend/` 目录）：
- `npm run typecheck`
- `npx vitest run src/features/ai/AiAgentPoolPanel.spec.ts`
- `npx eslint src/features/ai/AiAgentPoolPanel.vue src/features/ai/AiAgentPoolPanel.spec.ts src/api/ai.ts --max-warnings=0`

---

## ST-04 `aiNodeKind` 与形态元数据

在 `frontend/src/features/ai/aiFormat.ts` 新增判定与元数据，并补 `aiFormat.spec.ts`：

- 类型 `AiNodeKind = 'LEGACY' | 'PER_AGENT' | 'AGGREGATE'`。
- 常量 `AI_NODE_KIND_ORDER = ['LEGACY', 'PER_AGENT', 'AGGREGATE']`。
- 元数据 `AI_NODE_KIND_META`：
  - `LEGACY`: label `LEGACY`，描述「旧版执行器直连节点」，色标 class `kind-chip--legacy`。
  - `PER_AGENT`: label `per-agent`，描述「REGENT · 每个 agent 独立注册一个节点」，色标 class `kind-chip--per-agent`。
  - `AGGREGATE`: label `aggregate`，描述「REGENT · 单个节点聚合多个 agent」，色标 class `kind-chip--aggregate`。
- 判定函数 `aiNodeKind(node)`：`apiProtocol` trim/大写后不等于 `REGENT` → `LEGACY`；`capabilities.agents` 是非空数组 → `AGGREGATE`；其余 → `PER_AGENT`（空数组按 per-agent，与后端 `AiJobNodeAssigner` / claim SQL 的 `agents` 非空判断一致）。
- 测试新增：`aiNodeKind` 三分支 + 空 `agents` 数组 + 元数据断言；既有断言保持通过。

允许修改：`frontend/src/features/ai/aiFormat.ts`、`frontend/src/features/ai/aiFormat.spec.ts`
禁止修改：其余文件、`HANDOFF.md`

验证（`frontend/` 目录）：
- `npm run typecheck`
- `npx vitest run src/features/ai/aiFormat.spec.ts`

---

## ST-05 Agent 池分组 + REGENT 形态配色 + 节点表色标

依赖 ST-03、ST-04 完成后执行。

AiAgentPoolPanel.vue：
1. 节点卡片区域改为 `.agent-groups` 容器，按 `AI_NODE_KIND_ORDER` 分组渲染；空组不渲染。
2. 每组组头：`.kind-chip` 形态色标 + `data-test="ai-agent-pool-group-title"`；节点数 `{{ group.nodes.length }} 个节点`；说明 `{{ group.meta.description }}`。
3. 分组容器属性：`data-test="ai-agent-pool-group-legacy"` / `ai-agent-pool-group-per-agent` / `ai-agent-pool-group-aggregate`，并带 `data-kind`；外层保留 `data-test="ai-agent-pool-list"`。
4. 卡片节点仍保留 `data-test="ai-agent-pool-row"` 与 `data-node-id`；卡片头新增形态色标 `data-test="ai-agent-pool-node-kind"` 与 `data-kind`。
5. 分组后所有既有卡片测试仍成立（默认 fixture 为 LEGACY，单组内行顺序不变；混合节点按组排序）。

视觉配色（AiAgentPoolPanel.vue 与 AiExecutorNodeManager.vue）：

| 形态 | 协议标签 | 形态色标 | 卡片/其他 |
|---|---|---|---|
| LEGACY | 浅色描边 `LEGACY` | 灰 `kind-chip--legacy` | 默认卡片边框 |
| REGENT per-agent | 深色实心 `REGENT`（Element Plus primary / 品牌紫 `--v3-brand`） | 紫色 `kind-chip--per-agent` / `is-per-agent` | 默认卡片边框；在线槽位环保持品牌色（≥75% 仍用 warning） |
| REGENT aggregate | 青绿 `#0F766E` 实心 `REGENT`（`.protocol-tag--aggregate`） | 青绿 `kind-chip--aggregate` / `is-aggregate` | 卡片边框青绿 `rgba(15,118,110,.35)`；在线槽位环青绿 `#0f766e`（≥75% 仍用 warning） |

节点管理表（AiExecutorNodeManager.vue）：
1. 协议标签增加 `:class="{ 'protocol-tag--aggregate': nodeKind(node) === 'AGGREGATE' }"`、`:data-kind="nodeKind(node)"`；保留 `data-protocol="REGENT"` 与 `data-type="primary"`（兼容既有测试/样式）。
2. 协议标签后新增形态文字 `data-test="ai-node-manager-regent-mode"`：per-agent 显示 `per-agent`（primary 浅底），aggregate 显示 `aggregate`（青绿浅底）；LEGACY 不显示。
3. 通过 `:deep`/普通选择器覆盖 `.protocol-tag--aggregate.el-tag` 的 Element Plus 变量：`--el-tag-bg-color / --el-tag-border-color: #0f766e; --el-tag-text-color: #fff`。

测试：
- `AiAgentPoolPanel.spec.ts`：构造 LEGACY、REGENT per-agent、REGENT aggregate 三节点，断言 `.agent-group` `data-kind` 顺序为 `['LEGACY','PER_AGENT','AGGREGATE']`，组标题分别为 `LEGACY` / `per-agent` / `aggregate`；断言三种卡片 `data-kind` 与形态色标 class（`kind-chip--legacy` / `--per-agent` / `--aggregate`）。
- `AiExecutorNodeManager.spec.ts`：per-agent 协议标签 `data-kind="PER_AGENT"`、无 `protocol-tag--aggregate`、形态文字 `per-agent`；aggregate 协议标签 `data-kind="AGGREGATE"`、有 `protocol-tag--aggregate`、形态文字 `aggregate` 且带 `is-aggregate`。
- 既有测试兼容：`data-protocol="REGENT"`、`data-type="primary"`、`data-test="ai-agent-pool-row"`、`data-test="ai-agent-pool-node-id"` 等保持不变。

允许修改：`frontend/src/features/ai/AiAgentPoolPanel.vue`、`frontend/src/features/ai/AiAgentPoolPanel.spec.ts`、`frontend/src/features/ai/AiExecutorNodeManager.vue`、`frontend/src/features/ai/AiExecutorNodeManager.spec.ts`
禁止修改：其余文件、后端、`docs/`、`HANDOFF.md`

验证（`frontend/` 目录）：
- `npm run typecheck`
- `npx vitest run src/features/ai/AiAgentPoolPanel.spec.ts src/features/ai/AiExecutorNodeManager.spec.ts src/features/ai/aiFormat.spec.ts`
- `npx eslint src/features/ai/AiAgentPoolPanel.vue src/features/ai/AiExecutorNodeManager.vue src/features/ai/AiAgentPoolPanel.spec.ts src/features/ai/AiExecutorNodeManager.spec.ts --max-warnings=0`

---

## ST-06 预览页同步（本地，不对外发布）

核对并同步 `docs/previews/agent-pool-regent-preview.html` 与 `agent-pool-regent-preview.png`，使预览与实现一致：

1. 卡片按 `LEGACY（2）→ per-agent（3）→ aggregate（1）` 分组，组头色标、数量、说明齐全。
2. aggregate 卡片：青绿槽位环、青绿边框、`aggregate` 色标；节点表 `REGENT` 标签为青绿色并追加 `aggregate` 形态文字，其余 REGENT 行带 `per-agent` 形态文字。
3. 主机列示例：`win · win32`、`lab-02 · win32`（不同主机同平台）；LEGACY `win · win32`、`nas · linux`。
4. 无「强制上线」按钮；卡片能力摘要为 13 项 / aggregate 4 项（agents、hostname、platform、stages）。
5. 截图尺寸 1400×2189（Chrome headless 渲染并裁剪底部空白）。

允许修改：`docs/previews/agent-pool-regent-preview.html`、`docs/previews/agent-pool-regent-preview.png`
禁止修改：前端源码、后端、其它文档、`HANDOFF.md`；**不要发布到外部预览链接**（用户人工发布）

验证：本地打开 HTML 与 PNG 对照上述 5 点；如本机有 Chrome（`C:/Program Files/Google/Chrome/Application/chrome.exe`），用 `--headless` 重新渲染截图并核对尺寸 1400×2189；无 Chrome 时只更新 HTML 并在回复中说明 PNG 未重新生成。

---

## 不交给 OpenCode 的事项

- OpenWrt 构建、部署、线上冒烟与回滚（见改造方案 §6），需人工审批执行。
- 预览页对外发布。
- aggregate 未指定 `targetAgent` 默认策略的产品拍板（改造方案 §4.2）。
