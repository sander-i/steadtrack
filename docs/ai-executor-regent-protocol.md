# Steadtrack × regent 执行器协议（REGENT 方言）联调基线

状态：**定稿（2026-12-31）**  
日期：2026-12-31

本文档是平台与 regent 联调的唯一协议基线（对应方案 `docs/2026-12-31-平台对接regent改造方案与任务拆分.md` 的 T-01/T-30），冻结路由、线格式、错误码、限制、幂等与 attempt 围栏规则。实现与本文档冲突时以本文档为准；字段名不再改动，新增字段只能增量且向后兼容。

依据与配套文档：
- `docs/2026-12-31-平台对接regent改造方案与任务拆分.md`（§3 协议面设计、§8 配置速查）
- regent `docs/2026-12-31-Steadtrack平台对接regent协议约定.md`（A1–F3 共 30 条 + §7 待实现清单）
- regent `docs/2026-12-31-regent对接Steadtrack平台改造方案.md`（R-01~R-11）
- regent 现有 wire 类型：`regent/src/steadtrack/protocol.ts`

范围：
- 覆盖 `POST /api/v1/ai/executor/{enroll,heartbeat,claim,events,complete,fail}` 与 `GET /api/v1/ai/executor/jobs/{jobId}` 的 **REGENT 方言**，以及同一路径下仍在服役的 **LEGACY 方言**分流规则。
- **不覆盖**联合迭代发布无状态执行器 `/api/v1/release/executor/runs/*`（见 `docs/ai-executor-contract.md`、`ReleaseExecutorDtos`），也不覆盖窗口/桌面端。

通用约定：
- 除 `enroll` 外，所有 REGENT 请求携带 `Authorization: Bearer <token>`；除只读对账 `GET /jobs/{jobId}` 外，REGENT 请求均携带 `Idempotency-Key`。
- REGENT 成功响应为**裸 JSON 对象**（不包 `ApiResponse.data`）；空队列为 `204` 无体；错误体为 `{"error":{"code":"...","message":"..."}}`。
- `nodeId`、`jobId`、`cancelJobIds[]` 元素均为 **JSON 字符串**（不是数字）；时间字段为 ISO-8601 UTC 字符串（如 `2026-12-31T08:00:00Z`）。
- 平台忽略 payload/result 中的未知字段，不拒收；regent 忽略响应中的未知键；regent 不把未知 payload 字段放进 prompt、不落原始 payload。
- 文档内所有样例均为假数据（token、路径、提交号等不可用于真实环境）。

---

## 1. 协议方言分流规则

### 1.1 节点级方言 `api_protocol`

`ai_executor_node.api_protocol` 取值 `LEGACY` | `REGENT`（`varchar(16) NOT NULL DEFAULT 'LEGACY'`，CHECK 约束）。方言是**节点属性**，同一路径按 token 对应节点的方言决定响应格式；不改变 regent 的路由常量。

| 节点来源 | 默认方言 | 说明 |
|---|---|---|
| `POST /api/v1/ai/executor/enroll` 新建节点（请求体不含任一 legacy 扩展字段） | `REGENT` | 返回裸 `{nodeId, nodeName, token, issuedAt}` |
| `POST /api/v1/ai/executor/enroll` 且请求体携带任一 legacy 扩展字段 `client` / `hostname` / `platform` / `version` / `capabilities` | `LEGACY` | 按旧规则返回 `ApiResponse<ExecutorEnrollResponse>` 信封，建 LEGACY 节点；旧 Agent 工具自助接入（D-7：保留兼容、不再新增投入、文档标 deprecated） |
| 引导节点 `steadtrack.ai.executor.nodes=name=token` | `LEGACY` | 要接 regent 需通过节点更新接口（T-12）把 `api_protocol` 置为 `REGENT` |
| 管理员手工创建节点（`AiConfigService.createExecutorNode`） | `LEGACY` | 同上 |

### 1.2 鉴权主体 `ExecutorPrincipal`

鉴权过滤器解析 token 得到 `ExecutorPrincipal(nodeId, nodeName, status, apiProtocol)`（`AiExecutorRegistry.authenticate` 是唯一构造点）。

- **共享路径 `heartbeat`、`claim`**：按 `principal.apiProtocol` 选择响应线格式。
  - `LEGACY`：`ApiResponse` 信封原样（`{code,message,data,traceId}`；空队列 `200` + `data:null`；`cancelJobIds` 数字数组；`jobId` 为数字 `id`）。
  - `REGENT`：裸对象 + `204` 空队列 + 字符串 `jobId`/`cancelJobIds`。
- **顶层 `POST /events`、`POST /complete`、`POST /fail` 与 `GET /jobs/{jobId}` 只服务 `REGENT` 节点**。LEGACY 节点调用这些路由按 404 处理（旧语义保持不冲突）；LEGACY 节点继续使用 `POST /jobs/{id}/events|complete|fail` 单条/旧信封端点，这些端点 100% 保留、不对 REGENT 节点开放为业务入口。

### 1.3 认证失败时的方言判定

认证失败时尚未得到节点方言，按以下顺序判定错误体：

1. 请求带 `Idempotency-Key` 请求头（regent 所有写请求都带）→ **REGENT 错误体** `{"error":{"code":"NODE_UNKNOWN","message":"..."}}`（HTTP 401）；
2. 或请求路径是 REGENT 独占路由（`POST /events`、`POST /complete`、`POST /fail`、`GET /jobs/{jobId}`）→ **REGENT 错误体**；
3. 否则 → 保持旧 `ApiResponse` 401 信封（LEGACY 节点行为不变）。

### 1.4 总开关

`steadtrack.ai.executor.regent-protocol-enabled`（默认 `true`）：关闭后所有 REGENT 节点请求按 `401 NODE_UNKNOWN` 拒绝（HTTP 状态为准；message 为实现文案，不属 §3.3 五条冻结文案），用于灰度止血与回滚。LEGACY 节点不受影响。

---

## 2. 路由与线格式

前缀：`/api/v1/ai/executor`。

### 2.1 路由总表

| # | 能力 | 方法与路径 | REGENT 线格式 | LEGACY（保留不动） |
|---|---|---|---|---|
| 1 | enroll | `POST /enroll` | 裸 `{nodeId:"123", nodeName, token, issuedAt}` | `ApiResponse<ExecutorEnrollResponse>` |
| 2 | heartbeat | `POST /heartbeat` | 裸 `{ok:true, serverTime, leaseSeconds, cancelJobIds:["123"], desiredConfig:{...}}` | `ApiResponse<ExecutorHeartbeatResponse>` |
| 3 | claim | `POST /claim`，body `{nodeId}` | `200` 裸 job，或 **`204` 无体**（空队列） | `ApiResponse<ExecutorJobResponse>`（空队列 `200` `data:null`） |
| 4 | events | `POST /events`，body `{nodeId, jobId, events:[...]}` | 裸 `{accepted, cancelRequested, leaseSeconds}` | 无（LEGACY 用 `POST /jobs/{id}/events` 单条） |
| 5 | complete | `POST /complete`，body `{nodeId, jobId, attempt?, result:{...}}` | 裸 `{ok:true, status:"ACCEPTED"\|"ALREADY_TERMINAL"}` | 无（LEGACY 用 `POST /jobs/{id}/complete` → `ApiResponse`） |
| 6 | fail | `POST /fail`，body `{nodeId, jobId, attempt?, errorCode, errorMessage, retryable, logTail}` | 同 complete 回执 | 无（LEGACY 用 `POST /jobs/{id}/fail` → `ApiResponse`） |
| 7 | 对账 | `GET /jobs/{jobId}` | 裸 `{jobId, status, attempt, leaseOwner, leaseExpiresAt, heartbeatAt, nextAttemptAt, cancelRequested, terminal, resultSummary?}` | 无 |
| 错误体 | — | — | `{error:{code,message}}` | `{code,message,data:null,traceId}` |

> 注：`POST /jobs/{id}/events|complete|fail` 仅 LEGACY；`GET /jobs/{jobId}`（对账）为 REGENT 独占，路径与方法均不与旧端点冲突。

### 2.2 `POST /enroll`

请求字段（`WireEnrollRequest`）：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `code` | string | 是 | 接入码。可复用；ACTIVE 即可用（撤销/过期除外），默认 `maxUses=64`（上限 64）、TTL 默认 30 分钟可配到 1440 分钟；`(接入码, nodeName)` 幂等 |
| `nodeName` | string | 是 | 节点唯一名；regent per-agent 命名 `<prefix>-<host>-<instance短id>-<agentId>`，aggregate 为 `<prefix>-<host>-<instance短id>` |
| `client` / `hostname` / `platform` / `version` / `capabilities` | 任意 | 否 | **legacy 扩展字段**：出现任一即走 LEGACY 信封并建 LEGACY 节点；REGENT 节点请求禁止携带 |

REGENT 响应字段（`WireEnrollResponse`，裸对象，无信封）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `nodeId` | string | 平台节点 ID 的字符串形式（`"123"`），后续所有请求携带 |
| `nodeName` | string | 与请求一致 |
| `token` | string | 新节点令牌，**仅本次响应返回一次**；平台只存 SHA-256 |
| `issuedAt` | string | ISO-8601 UTC 签发时间 |

语义：
- 同 `(code, nodeName)` 再次 enroll（含并发）→ 复用同一 `nodeId`，签发新 `token`；旧 token 写入 `previous_token_hash`，在 `token-grace-seconds`（默认 300s）内仍可鉴权，过期返回 401 `NODE_UNKNOWN`（轮换宽限过期文案）。
- `nodeName` 已被其他接入码/其他归属方占用 → `409 NODE_NAME_CONFLICT`。
- 新节点使节点总数超过 `max-nodes`（默认 64）或接入码绑定节点数达到 `maxUses` → `409 NODE_QUOTA_EXCEEDED`（计数口径：未删除节点；bootstrap 引导只告警不拒绝）。
- 管理端轮换：`POST /api/v1/ai-config/executor-nodes/{id}/rotate-token`（T-08）返回一次性新 token，旧 token 进入宽限期；regent 不自动轮换/不自动 enroll。

### 2.3 `POST /heartbeat`

请求字段（`WireHeartbeatRequest`）：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `nodeId` | string | 是 | 必须等于 token 所属节点，否则 `403 NODE_MISMATCH` |
| `status` | string | 是 | 常规心跳 `ONLINE`；白名单移出节点发**最后一次** `status:"OFFLINE"` 心跳作下线通知（A4）：平台将节点置 `OFFLINE` 并返回 `claimEnabled=false`，保留节点与 token 不删除；之后收到该节点 `status:"ONLINE"` 的正常心跳可恢复在线 |
| `appliedConfigVersion` | integer | 否 | 回显节点已应用的 `desiredConfig.configVersion`（用于配置回执与防回退） |
| `capabilities` | object | 是 | 能力上报，仅白名单 **13** 字段持久化，见 §2.3.2；`agents[]` 为 aggregate 节点各 agent 能力条目；未知键丢弃不落库 |

#### 2.3.1 响应字段（`WireHeartbeatResponse`，裸对象）

| 字段 | 类型 | 说明 |
|---|---|---|
| `ok` | boolean | 恒 `true` |
| `serverTime` | string | ISO-8601 UTC 服务器时间 |
| `leaseSeconds` | integer | 租约秒数，默认 `60`（心跳/events 响应返回值均以该字段为准续期） |
| `cancelJobIds` | string[] | 待取消任务的 `jobId` 字符串数组；可每次心跳重复下发直至平台观察到终态，regent 按 jobId 幂等处理，无需单独 ack；取消后租约立即失效、不重试 |
| `desiredConfig` | object | 期望配置（超集），见 §2.3.3 |

#### 2.3.2 `capabilities` 白名单（顶层 13 字段；`agents[]` 条目同一组字段 + 必填 `agentId`）

| # | 字段 | 类型/校验 | 说明 |
|---|---|---|---|
| 1 | `agentId` | string | **本次新增**：per-agent 节点在 `capabilities` 顶层上报；aggregate 节点顶层不带，只在 `agents[]` 条目中带 |
| 2 | `model` | string | 模型 ID，原样保留（如 `claude-sonnet-5-6`） |
| 3 | `contextWindow` | 正整数 | 上下文窗口 token 数；非法置空不猜测 |
| 4 | `thinkingLevels` | string[] | 枚举 `off` / `low` / `medium` / `high` |
| 5 | `defaultThinkingLevel` | string | 必须在 `thinkingLevels` 数组内，否则置空 |
| 6 | `class` | string | 节点/agent 建议分类，`main` \| `assistant` \| `subagent` \| `subtask`；平台下发 `desiredConfig.class` 可覆盖 |
| 7 | `adapter` | string | 适配器标识 |
| 8 | `transport` | string | 传输方式 |
| 9 | `stages` | string[] | 上报建议阶段（regent `steadtrack.stages` 本地建议值/本地上限） |
| 10 | `maxConcurrency` | 正整数 | agent 自报并发；探测失败（unresolvable/unexecutable/unsupported）的 agent **不上报**该字段，条目保留但不计入容量 |
| 11 | `version` | string | 执行器/适配器版本 |
| 12 | `platform` | string | 运行平台（如 `win32`） |
| 13 | `hostname` | string | 可选，节点所在主机名。per-agent 和 aggregate 节点均在心跳的 `capabilities.hostname` 上报 `os.hostname()`，旧节点可省略 |

- 节点顶层的 `hostname` 和 `agents[]` 条目中的 `hostname` 分别清洗。先去除首尾空白，空白值忽略，超过 255 个字符时只保留前 255 个字符。两处的主机名均只保存在节点的 `capabilities` JSON 中。
- 只持久化以上白名单字段；`bin` / `args` / `env` / 凭据路径 / 本机路径 / 内部状态文本一律丢弃不落库（未知键直接忽略）。
- 非法字段（类型错、枚举外、默认档位不在数组内）置 null，不猜测、不回落。
- **per-agent 节点 `agentId` 归属优先级**：`capabilities.agentId` > 节点名按 `<prefix>-<host>-<instance短id>-<agentId>` 取最后一段（仅缺省回退，且该 agentId 需已注册）。aggregate 节点以 `agents[]` 条目的 `agentId` 为准。
- aggregate 判定：`capabilities.agents[]` 非空且顶层无单一 agent 字段。

#### 2.3.3 `desiredConfig`（超集字段）

| 字段 | 类型 | REGENT 说明 |
|---|---|---|
| `configVersion` | integer ≥ 0 | **必填**（= 心跳响应顶层配置版本，配置变更即递增）；缺失/非法时 regent 整份 `desiredConfig` 失效、保持本地策略 |
| `maxConcurrency` | 正整数 | 平台下发的节点并发上限；regent 生效值 = `min(本地, 平台)` |
| `allowedStages` | string[] | 平台允许阶段。生效值 = `runtimeConfig.allowedStages` 非空取之，否则平台启用阶段（`CODING` / `TESTING` / `ACCEPTANCE`；`RELEASE` 已不在 AI 队列）；regent 生效 = 本地 ∩ 平台，空交集不领取 |
| `drainMode` | boolean | 排空模式：只停 claim，不中断在跑任务 |
| `claimEnabled` | boolean | `在线 && !drainMode && !inbox-queue && 在时间窗口内` 的综合结果，regent 据此停止领取（中断在跑任务只走 `cancelJobIds`） |
| `status` | string | `ONLINE` \| `DRAINING` \| `DISABLED` \| `OFFLINE`；`DISABLED`/`OFFLINE` 只停 claim，不中断在跑任务；心跳仍返回 200（禁用态由鉴权层 401 处理，不再抛 503） |
| `class` | string | **本次新增、可选**：`main` \| `assistant` \| `subagent` \| `subtask`。节点有 `agent_class` 覆盖用覆盖值，否则用 capabilities 中合法建议 class，无合法值则**不输出该键**（regent 侧出现但非法则整份配置失效） |
| `scheduleWindow` | string \| null | 旧字段保留（LEGACY 消费；REGENT 忽略未知键） |
| `scheduleTimezone` | string | 旧字段保留 |
| `nightAutoAdvance` | boolean | 旧字段保留 |
| `withinScheduleWindow` | boolean | 旧字段保留 |
| `runtimeConfig` | object | 旧字段保留（含 `allowedStages` 等平台运行时配置） |
| `allowReleaseRuns` | boolean | 旧字段保留（序列化别名 `allowMergeRuns` 仅供 LEGACY） |

> 说明：`desiredConfig` 对 LEGACY 保持旧字段不缺项；对 REGENT 是超集（新增 `configVersion`/`allowedStages`/`claimEnabled`/`status`/`class`），旧字段可一并返回，regent 的 `parseDesiredConfig` 只识别已声明键并忽略其余未知键。

### 2.4 `POST /claim`（共享路径，按方言输出）

请求（REGENT）：`{"nodeId":"123"}`；平台校验 body 的 `nodeId` 与 principal 不一致 → `403 NODE_MISMATCH`。
限流：单节点 `last_claim_at` 间隔 < `claim-min-interval-ms`（默认 1000ms）→ `429 RATE_LIMITED` + 响应头 `Retry-After: <整数秒>`（最小 1）。

响应：
- 有任务：`200` + 裸 job 对象（§2.5）。
- 空队列：`204 No Content`，**无响应体**（regent `parseClaimResponse` 视为空）。
- 单次 claim 最多 1 个；并发 claim 由平台原子抢占 + 租约（`leaseSeconds` 60）保证同一 job 只发一个节点。
- 派发口径：人工 `target_node_name` 硬绑定 > 任务 `target_agent`（该 agent 在线且上报的节点中选，同 agent 多节点按最少活跃任务 + 轮询兜底软指派）> 无目标（任意 `ONLINE` per-agent 节点可领）；aggregate 节点仅领取 `target_agent` 命中其 `agents[]` 的任务，且 payload 必带 `targetAgent`（`agentId` 同值）；带 `workspace` 的任务只重投/领取于原节点。

### 2.5 job 下发体（REGENT）

顶层字段（`WireExecutorJobResponse`）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `jobId` | string | 任务 ID 字符串（`"1234"`），后续 events/complete/fail/对账使用 |
| `targetNode` | string | **实际租约节点名**（= 领取节点自身的 `nodeName`）；regent 按它匹配本地节点/agent 映射，缺失则 `MISSING_TARGET_NODE` |
| `attempt` | integer | 本次投递的 attempt，从 1 起；重投递增。complete/fail 必须回显（缺省按当前 attempt 处理） |
| `payload` | object | 任务负载，见 §2.5.1；其余旧字段（`projectKey`/`itemKey`/`stage` 等）可附带，regent 忽略未知键 |

#### 2.5.1 `payload` 保留键（camelCase，C2）

| 键 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `agentId` | string | 否 | per-agent 节点可省略；若写必须等于该节点 `agentId`（否则 regent 拒单 `TARGET_CONFLICT`） |
| `targetAgent` | string | aggregate 必填 | aggregate 节点目标任务必带，值为 `agentId` 同值；与 `agentId` 同时出现且不同 → `TARGET_CONFLICT`；缺目标不回落默认 agent |
| `stage` | string | 是 | 平台阶段枚举：`CODING` / `TESTING` / `ACCEPTANCE`；regent 缺失拒单 `MISSING_STAGE` |
| `thinkingLevel` | string | 否 | `off`/`low`/`medium`/`high`：任务指定且 agent 支持 → 下发；未指定且有 `defaultThinkingLevel` → 下发默认值；否则省略该键 |
| `workspaceHint` | string | 否 | = 项目 `workspacePath`，项目配置了工作区才下发（仅提示，不绑定） |
| `workspace` | string | 否 | 节点本机绝对路径，项目配置了工作区才下发；带 `workspace` 的任务只重投/领取于原节点；路径不存在/越界 → regent `fail(retryable=false, errorCode="WORKSPACE_REJECTED")`，平台不重试不换节点 |
| `prompt` | string | 是 | 平台 `AiJobPromptRenderer` 生成的任务交代（§6）；默认 800–2500 字符，硬上限 64KB；regent **原样作为任务 goal**，缺失拒单 `MISSING_PROMPT` |
| `inputs` | object | 否 | 结构化任务输入：`projectKey` / `itemKey` / `itemType` / `title` / `description` / `stage` / `attempt` / `branch` / `baseBranch` / `acceptanceCriteria` / `previousSummary` / `previousArtifacts`；序列化后 ≤ 256KB |
| `continuationOf` | string | 否 | 续接来源旧 `jobId`，仅关联展示（D1；续接是新 job） |

旧键保留给 LEGACY，REGENT 节点 payload 同时含新旧键：`workspacePath`、`itemKey`、`projectKey`、`branch`、`baseBranch` 等；regent 只读保留键并忽略其余未知键。

### 2.6 `POST /events`（REGENT 独占，批量事件）

请求（`WireEventsRequest`）：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `nodeId` | string | 是 | 必须等于 token 所属节点，否则 `403 NODE_MISMATCH` |
| `jobId` | string | 是 | 目标任务 |
| `events` | array | 是 | 非空；单批 ≤ `event-max-batch`（100 条）；整批请求体 > 256KB → `413 PAYLOAD_TOO_LARGE` |
| `events[].seq` | integer | 是 | 正整数，批内严格递增（乱序/重复 → `400 INVALID_EVENT`）；按 `(jobId, seq)` 幂等去重 |
| `events[].type` | string | 是 | `STAGE_STARTED` / `TOOL_USE` / `TOOL_RESULT` / `STAGE_FAILED` / `PROGRESS` / `LOG`（`LOG` 可选，平台均接受）；枚举外 → `400 INVALID_EVENT` |
| `events[].ts` | string | 否 | 事件时间 ISO-8601；合并入平台事件 `data.ts` |
| `events[].message` | string | 否 | ≤ `event-max-chars`（4000 字符），超出截断 |
| `events[].data` | any | 否 | 结构化附加数据，原样落库 |

批次校验：`events` 为空/字段缺失/类型非法 → `400 INVALID_REQUEST`；条数 > 100 → `400 BATCH_TOO_LARGE`。
归属校验：job 不存在、`lease_owner ≠ principal.nodeName()` 或 job 非 `RUNNING` → `409 STALE_ATTEMPT`（不重试）。
副作用：续租 `renewJobLease`；以 `source='EXECUTOR'`、`executor_seq`、`event_type=type` 写入 `ai_job_event`（同时生成平台影子 `seq` 供现有时间线/前端复用）。

响应（`WireEventsResponse`，裸对象）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `accepted` | integer | 本批**新入库**条数；整批重放 `accepted=0` 且不重复写事件 |
| `cancelRequested` | boolean | 该 job 是否已收到取消；regent 中断任务并按 C5 回 `fail(retryable=false, errorCode="CANCELED")` |
| `leaseSeconds` | integer | 续期后的租约秒数 |

### 2.7 `POST /complete`（REGENT 独占）

请求（`WireCompleteRequest`）：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `nodeId` | string | 是 | 必须等于 token 所属节点，否则 `403 NODE_MISMATCH` |
| `jobId` | string | 是 | 目标任务；不存在或不属于该节点 → `404 JOB_NOT_FOUND` |
| `attempt` | integer | 否 | 缺省视为当前 `job.attempt`；≠ 当前 attempt → `409 STALE_ATTEMPT` |
| `result` | object | 是 | 保留键 `{status, summary, artifacts, checks, remaining, handoff_hint}`，结构见 §4；整体 JSON > 256KB → `413 PAYLOAD_TOO_LARGE` |

`result.status` 仅允许 `DONE` / `NEEDS_REVIEW` 走 complete；`FAILED`/`CANCELED` 等必须走 `/fail`。

响应（`WireTerminalResponse`，裸对象）：`{"ok":true,"status":"ACCEPTED"}`（首次受理）或 `{"ok":true,"status":"ALREADY_TERMINAL"}`（同内容重放，见 §8）。

长度守卫：`summary` > 16000 截断；`handoff_hint` > 4000 截断；`errorCode` 不在此路径。

### 2.8 `POST /fail`（REGENT 独占）

请求（`WireFailRequest`）：

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `nodeId` | string | 是 | 必须等于 token 所属节点，否则 `403 NODE_MISMATCH` |
| `jobId` | string | 是 | 目标任务；不存在或不属于该节点 → `404 JOB_NOT_FOUND` |
| `attempt` | integer | 否 | 缺省视为当前 attempt；≠ 当前 → `409 STALE_ATTEMPT` |
| `errorCode` | string | 是 | **不强枚举**，平台存原文（列宽 64，不强制大写、不截断；另存 `result.errorCodeNormalized` 供旧逻辑）；建议前缀 `VENDOR_*` / `ENV_*` / `TIMEOUT_*` / `QUOTA_*` / `BOUNDARY_*` / `AGENT_*` / `CANCELED`，以及协议固定码 `WORKSPACE_REJECTED` |
| `errorMessage` | string | 否 | ≤ `errmsg-max`（4000 字符），超出截断 |
| `retryable` | boolean | 是 | 平台**只按该布尔决策**（忽略旧 `isNonRetryable` 白名单覆盖）；`false` 绝不重投 |
| `logTail` | string | 否 | ≤ `logtail-max`（8000 字符），保留尾部的截断 |

响应：同 complete 回执 `{ok:true, status:"ACCEPTED"|"ALREADY_TERMINAL"}`。

失败/取消语义（T-22）：

| 条件 | 平台行为 |
|---|---|
| `retryable=false` | 绝不重试；`WORKSPACE_REJECTED`、`BOUNDARY_*`、`TARGET_CONFLICT` 等记审计事件 `EXECUTOR_REJECTED` |
| `retryable=true` 且 job `cancel_requested`，或 `errorCode` 前缀为 `CANCELED` | 不重试；`CANCELED` → 终态 `CANCELED`（非 FAILED），`result.executorCancelAcked=true` |
| `retryable=true` 其他 | 自动重投：优先原节点；连续失败 ≥ 3 次才允许换节点；最大重试默认 3 次；退避 30s / 120s / 600s；`payload.workspace` 非空的任务只重投原节点（不因 3 次失败放开，除人工转移）；原节点离线由清扫任务释放亲和并记审计 `RETRY_AFFINITY_RELEASED` |

### 2.9 对账 `GET /jobs/{jobId}`（REGENT 独占，只读）

响应（裸对象）：

| 字段 | 类型 | 说明 |
|---|---|---|
| `jobId` | string | 任务 ID 字符串 |
| `status` | string | 任务当前状态（`ai_job.status`） |
| `attempt` | integer | 当前 attempt |
| `leaseOwner` | string \| null | 当前租约节点名；无租约时 null |
| `leaseExpiresAt` | string \| null | 租约到期时间；无租约/终态后 null |
| `heartbeatAt` | string \| null | 最近心跳/续租时间 |
| `nextAttemptAt` | string \| null | 下次自动重试时间（无则 null） |
| `cancelRequested` | boolean | 是否已请求取消 |
| `terminal` | boolean | 是否已终态（终态后仍可查，租约类字段为 null） |
| `resultSummary` | string | 可选，终态结果摘要 |

可见性：`lease_owner = principal.nodeName()` 或 `target_node_name`/`assigned_node_name = principal.nodeName()` 或 `payload.lastExecutorName = principal.nodeName()`；否则 `404 JOB_NOT_FOUND`。
只读：**不续租、不改状态**；不参与 `Idempotency-Key` 去重（请求带该头也不影响）。

### 2.10 与 regent `protocol.ts` wire 类型对照

| regent 类型/解析器 | 本文档章节 |
|---|---|
| `WireEnrollRequest` / `WireEnrollResponse` / `parseEnrollResponse` | §2.2、G1 |
| `WireHeartbeatRequest` / `WireHeartbeatResponse` / `parseHeartbeatResponse` | §2.3、G2 |
| `WireDesiredConfig` / `parseDesiredConfig` | §2.3.3、G2 |
| `WireExecutorJobResponse` / `WireJobPayload` / `parseJobResponse` / `parseClaimResponse` | §2.5、G3、G4 |
| `WireEventsRequest` / `WireJobEvent` / `WireEventsResponse` | §2.6、G5 |
| `WireCompleteRequest` / `WireCompleteResult` | §2.7、G6、G7 |
| `WireFailRequest` | §2.8、G7 补充 |
| `WireErrorEnvelope` / `parseErrorEnvelope` | §3.1、G8 |

相对 `protocol.ts` 当前声明的新增/变更（均为增量、可选键，不破坏既有解析）：
1. `WireNodeCapabilities` 顶层新增可选 `agentId?: string`（per-agent 节点上报，R-09）。
2. `DESIRED_CONFIG_KEYS` 新增 `class`（R-03）。
3. `WireCompleteResult` 的 `artifacts` / `checks` 由数组改为冻结对象（§4，R-10）；旧数组形式平台仅作兼容读取。
4. 错误码新增/明确 `NODE_UNKNOWN`（401，五类 message）、`NODE_MISMATCH`（403）、`JOB_NOT_FOUND`（404）、`STALE_ATTEMPT` / `TERMINAL_CONFLICT` / `TARGET_CONFLICT` / `NODE_NAME_CONFLICT` / `NODE_QUOTA_EXCEEDED` / `IDEMPOTENCY_CONFLICT`（409）、`INVALID_REQUEST` / `INVALID_EVENT` / `BATCH_TOO_LARGE`（400）、`PAYLOAD_TOO_LARGE`（413）、`RATE_LIMITED`（429）。

---

## 3. 错误码、错误体与节点状态

### 3.1 错误体

REGENT 方言错误体（由 `ResponseEntity` 直接返回，不经 `GlobalExceptionHandler` 的 `ApiResponse` 包装）：

```json
{
  "error": {
    "code": "NODE_UNKNOWN",
    "message": "令牌无效或已被吊销：未匹配到任何有效执行节点，请使用管理员重新签发的接入码或凭据重新 enroll"
  }
}
```

- 仅 `error.code` 与 `error.message` 两个字段；不保证 `retryable` 等其它字段。
- 除 401 五条冻结文案外，其余 `message` 为可读说明（不冻结）；**regent 只按 HTTP 状态 + `error.code` 分类，不解析 message**（message 原文进日志用于定位）。
- LEGACY 节点仍返回旧 `{code,message,data:null,traceId}` 信封，行为不变。

### 3.2 错误码全表

| HTTP | `error.code` | 触发 |
|---|---|---|
| 401 | `NODE_UNKNOWN` | token 缺失/格式非法/无效/已吊销/轮换超过宽限期/节点禁用/节点已删除（F1、E4）；按 §3.3 五种 message 区分原因；总开关关闭时 REGENT 节点亦按 401 拒绝 |
| 403 | `NODE_MISMATCH` | 请求体 `nodeId` 与 token 所属节点不一致 |
| 400 | `INVALID_REQUEST` | 字段缺失/类型或取值非法（如 `result.status` 非法、`events` 为空） |
| 400 | `INVALID_EVENT` | 事件 `type` 不在枚举内，或 `seq` 非正整数/批内非严格递增 |
| 400 | `BATCH_TOO_LARGE` | 单批事件条数 > `event-max-batch`（100） |
| 404 | `JOB_NOT_FOUND` | complete/fail/对账中 job 不存在或不属于该节点；LEGACY 节点访问 REGENT 独占路由亦按 404 |
| 409 | `NODE_NAME_CONFLICT` | 不同接入码/不同归属方 enroll 已存在的 `nodeName`（A2） |
| 409 | `NODE_QUOTA_EXCEEDED` | 节点总数超过 `max-nodes`（A1），或接入码绑定节点数达到 `maxUses`（统一用本码） |
| 409 | `TARGET_CONFLICT` | 目标 agent 冲突、aggregate 节点缺/不支持 `targetAgent`（B2）；入队/指派阶段以 400 语义拒绝时同样给出该语义文案 |
| 409 | `STALE_ATTEMPT` | complete/fail 的 `attempt` ≠ 当前 attempt，或 job 非 RUNNING 且租约已不归本节点；events 所属 job 不存在/非 RUNNING/租约不属于该节点（A6） |
| 409 | `TERMINAL_CONFLICT` | job 已终态且本次回执内容与首次不一致（C4） |
| 409 | `IDEMPOTENCY_CONFLICT` | 同一 `Idempotency-Key` 对应不同请求体（E2） |
| 413 | `PAYLOAD_TOO_LARGE` | `payload.prompt` > 64KB，`payload.inputs` / `result` / events 请求体 JSON > 256KB（F2） |
| 429 | `RATE_LIMITED` + 响应头 `Retry-After: <秒>` | claim 间隔 < `claim-min-interval-ms`（1000ms）；平台内部限流（C1、E2）。`Retry-After` 为正整数秒，regent 截断单次 ≤ 60s |

### 3.3 401 `NODE_UNKNOWN` 五种 `message`（定案，逐字使用）

响应体：`{"error":{"code":"NODE_UNKNOWN","message":"<下表文案>"}}`。判定顺序自上而下：

| # | 判定条件 | message（逐字） |
|---|---|---|
| 1 | 请求头无 `Authorization: Bearer <token>`（或格式非法） | `缺少 Authorization Bearer 令牌：请在请求头携带 Authorization: Bearer <节点令牌>` |
| 2a | token 哈希匹配已删除节点（token 行存在但节点行不存在） | `执行节点已不存在：<nodeName>，请重新 enroll 注册节点` |
| 2b | 旧 token 命中 `previous_token_hash` 且已超过宽限期（`token-grace-seconds`，默认 300s） | `令牌已轮换且超过 5 分钟宽限期：请改用最近一次 enroll 或 rotate 返回的新令牌` |
| 3 | token 匹配节点且 `status=DISABLED` | `执行节点已禁用：<nodeName>，请联系管理员启用或重新签发令牌` |
| 4 | token 匹配 `previous_token_hash` 且在宽限期内 | 允许通过（不算 401） |
| 5 | token 未匹配任何有效或历史哈希（无效、已吊销、伪造） | `令牌无效或已被吊销：未匹配到任何有效执行节点，请使用管理员重新签发的接入码或凭据重新 enroll` |

补充：
- `<nodeName>` 直接拼接节点名原文（如 `regent-ws-dev-01-a1b2c3-claude`）；`<节点令牌>` 为字面占位文案，不替换为真实 token。
- 禁用、删除、轮换过期统一 401 `NODE_UNKNOWN`（不再有 503/404/410 分支）；LEGACY 节点仍返回旧 `ApiResponse` 401 信封。
- regent 侧按 HTTP 状态分类（401/403/404/410 记码），不依赖 message 分支；message 原文进错误日志便于运维定位。
- 总开关关闭导致的 401 使用 `NODE_UNKNOWN`，其 message 是实现文案，不属上表五条冻结文案。

### 3.4 `desiredConfig.status` 与 `claimEnabled`

- `status` 取值 `ONLINE` | `DRAINING` | `DISABLED` | `OFFLINE`。
- `claimEnabled = 在线 && !drainMode && !inbox-queue && 在时间窗口内`。
- `DISABLED` / `OFFLINE` / `drainMode=true` **只停 claim，不中断在跑任务**；立即中断在跑任务只走心跳/events 的 `cancelJobIds`。
- 收到 `status=OFFLINE` 心跳（A4 下线通知）→ 节点置 `OFFLINE`、响应 `claimEnabled=false`，保留节点与 token；后续 `ONLINE` 心跳恢复在线。
- 节点被禁用/删除 → 下一请求即 401 `NODE_UNKNOWN`（鉴权层拦截，不进入心跳业务分支）。

---

## 4. `result` 保留键与内层结构（§3.6 冻结）

`POST /complete` 的 `result` 保留键固定为 `{status, summary, artifacts, checks, remaining, handoff_hint}`。内层结构冻结如下，平台与 regent 双方实现以本节为准；`artifacts` 未知键保留原文于 `result.regent`，平台不消费。

### 4.1 `result.status`（仅 complete 路径）

| 值 | 含义 | 平台映射 |
|---|---|---|
| `DONE` | 本阶段正常完成 | 阶段成功（`success=true`），按阶段规则校验产物后推进/结束 |
| `NEEDS_REVIEW` | 产出可用但需要人工/后续复核 | 阶段保持 SUCCEEDED，`result.needsReview=true`，不自动推进下一阶段 |
| 其它（`FAILED` / `CANCELED` / …） | 不得走 complete | regent 走 `/fail`（`CANCELED` 必须 `fail(retryable=false, errorCode="CANCELED")`） |

### 4.2 `result.artifacts`（对象）

| 键 | 类型 | 约定 |
|---|---|---|
| `commitSha` | string（40 位十六进制） | ACCEPTANCE 完成必需；缺失或格式非法时先尝试现有 `AiJobCommitResolver` 的 `REMOTE_BRANCH` 分支 HEAD 解析，仍失败 → 平台判 `AI_INVALID_OUTPUT`（不再静默成功）；CODING 可选 |
| `sourceBranch` | string | 可选，提交来源分支 |
| `changed` | boolean | CODING 必需；`false` 表示无代码改动（对应旧 `noChanges` 判定），缺失视为非法输出 |
| `changedFiles` | string[] | 可选，改动文件仓库相对路径列表 |
| `previewUrl` | string | 可选，ACCEPTANCE 预览地址 |
| `acceptanceTestsRef` | string | 可选，验收测试引用 |
| `requirementSpecRef` | string | 可选，需求规格引用 |
| `acceptanceTestCommands` | string[] | 可选，ACCEPTANCE 验收命令列表 |
| `handoffDocPath` | string | 可选，D1/D3 交接文档路径（对应 `handoff_hint` 首行路径）；原样存 `result.regent.artifacts`，不单独映射 |

### 4.3 `result.checks`（对象；旧数组 `[{name,passed,note}]` 仅作兼容读取）

| 键 | 类型 | 约定 |
|---|---|---|
| `passed` | boolean | TESTING 必需；全部测试是否通过 |
| `accepted` | boolean | ACCEPTANCE 必需；验收标准是否全部满足 |
| `results` | 数组，元素 `{name, command?, exitCode?, status, summary?}` | 可选；`status ∈ PASSED \| FAILED \| SKIPPED \| UNKNOWN`；`command` 为实际执行命令；`exitCode` 为整数或 null |

### 4.4 `result.remaining` 与 `result.handoff_hint`

- `remaining`：`string[]`，未完成事项。
- `handoff_hint`：string，≤ 4000 字符（「handoff 文档绝对路径 + 一行剩余目标摘要」）；平台**原样存储展示、不强制解析**，不设 `handoffReady/handoffMissing`，**不触发旧 HANDOFF.md 自动续接**（旧续接只留 LEGACY，D1/D3）；无交接时为 `""` 或缺省。

### 4.5 平台 `RegentResultNormalizer`（T-21）映射与校验

complete 进入 `AiWorkflowOrchestrator.onStageComplete` 之前执行适配：

1. 原始 `artifacts` / `checks` / `remaining` / `handoff_hint` 原样存 `result.regent`；`summary` 取 `result.summary`；`status` 原样存 `result.regentStatus`。
2. `artifacts` → 内部键：`artifacts.changed`→`changed`、`artifacts.changedFiles`→`changedFiles`、`artifacts.commitSha`→`commitSha`、`artifacts.sourceBranch`→`sourceBranch`、`artifacts.previewUrl`→`previewUrl`、`artifacts.acceptanceTestsRef`→`acceptanceTestsRef`、`artifacts.requirementSpecRef`→`requirementSpecRef`、`artifacts.acceptanceTestCommands`→`acceptanceTestCommands`。
3. `checks` → 内部键：`checks.passed`→`passed`（并由 `checks.results` 派生 `passedCount`/`failedCount`/`skippedCount`）；`checks.accepted`→`accepted`（由 `checks.results` 派生 `criteria[]`）；`checks.results`→内部 `checks[]`。
4. **兼容优先级：旧扁平顶层键优先**（`result.changed` / `result.passed` / `result.accepted` / `result.commitSha` 等存在即用），否则从 `artifacts` / `checks` 取；旧数组 `checks:[{name,passed,note}]` 宽松读取 `.passed` / `.note`。
5. `status`：`DONE` → `success=true`，按阶段规则校验产物后推进/结束；`NEEDS_REVIEW` → 阶段保持 SUCCEEDED、`result.needsReview=true`，编排器不自动推进下一阶段。
6. `remaining` / `handoffHint` 写入结果并展示；不设置 `handoffReady` / `handoffMissing`。
7. `explicitFailure` 对 REGENT 节点改按适配后的 `success/passed/accepted` 判断；任务详情 DTO/查询视图增 `regentResult`（`regentStatus` / `handoffHint` / `remaining` / `artifacts` / `checks`）。
8. `commitSha` 来源：`artifacts.commitSha` 优先，其次现有 `AiJobCommitResolver` 的 `REMOTE_BRANCH` 分支 HEAD（ACCEPTANCE 阶段）。

**校验失败统一 `AI_INVALID_OUTPUT`**（错误文案需明确指出缺哪个键，如「ACCEPTANCE 结果缺少 artifacts.commitSha（40 位提交哈希）」）：

| 阶段 | 必需项（新结构） | 旧扁平键兼容回退 | 失败结果 |
|---|---|---|---|
| CODING | `artifacts.changed` | `result.changed` / `result.noChanges` | `AI_INVALID_OUTPUT` |
| TESTING | `checks.passed` | `result.passed` | `AI_INVALID_OUTPUT` |
| ACCEPTANCE | `checks.accepted` 且 `artifacts.commitSha`（40 位 hex，或 `REMOTE_BRANCH` 解析到提交） | `result.accepted` / `result.commitSha` | `AI_INVALID_OUTPUT` |
| 任意阶段 | 字段类型非法（如 `changed` 非布尔、`commitSha` 非 40 位 hex） | 同上 | `AI_INVALID_OUTPUT`（不再当成功） |

---

## 5. Golden JSON 样例（8 组）

以下 8 组样例为 T-28 `AiExecutorRegentProtocolIT` 与 regent 侧对拍的直接输入；所有样例均为合法 JSON、假数据。样例中 `nodeId`/`jobId` 为字符串，路径为示例 Windows 路径。

### G1 enroll 响应（REGENT 裸对象）

请求（参考）：

```json
{
  "code": "enroll-7f3c9a1e",
  "nodeName": "regent-ws-dev-01-a1b2c3-claude"
}
```

响应 `200`：

```json
{
  "nodeId": "123",
  "nodeName": "regent-ws-dev-01-a1b2c3-claude",
  "token": "stk_sample_not_a_real_token",
  "issuedAt": "2026-12-31T08:00:00Z"
}
```

### G2 heartbeat

请求：

```json
{
  "nodeId": "123",
  "status": "ONLINE",
  "appliedConfigVersion": 11,
  "capabilities": {
    "agentId": "claude",
    "model": "claude-sonnet-5-6",
    "contextWindow": 200000,
    "thinkingLevels": ["low", "medium", "high"],
    "defaultThinkingLevel": "medium",
    "class": "assistant",
    "adapter": "claude-code",
    "transport": "pipe",
    "stages": ["CODING", "TESTING", "ACCEPTANCE"],
    "maxConcurrency": 2,
    "version": "0.3.4",
    "platform": "win32",
    "hostname": "ws-dev-01"
  }
}
```

响应 `200`：

```json
{
  "ok": true,
  "serverTime": "2026-12-31T08:00:01Z",
  "leaseSeconds": 60,
  "cancelJobIds": ["1230"],
  "desiredConfig": {
    "configVersion": 12,
    "maxConcurrency": 3,
    "allowedStages": ["CODING", "TESTING", "ACCEPTANCE"],
    "drainMode": false,
    "claimEnabled": true,
    "status": "ONLINE",
    "class": "assistant",
    "scheduleWindow": null,
    "scheduleTimezone": "Asia/Shanghai",
    "nightAutoAdvance": false,
    "withinScheduleWindow": true,
    "runtimeConfig": {},
    "allowReleaseRuns": true
  }
}
```

说明：`cancelJobIds` 中 `"1230"` 为字符串；`desiredConfig.class` 仅在平台有覆盖值或 capabilities 有合法建议值时输出；`scheduleWindow`/`scheduleTimezone`/`nightAutoAdvance`/`withinScheduleWindow`/`runtimeConfig`/`allowReleaseRuns` 为 LEGACY 保留字段，REGENT 解析时忽略未知键。drain / 手动下线（`status=OFFLINE` 心跳后的响应）时 `drainMode`/`status`/`claimEnabled` 对应变化，其余字段不变。

### G3 claim `200`（REGENT 裸 job）

请求：

```json
{
  "nodeId": "123"
}
```

响应 `200`：

```json
{
  "jobId": "1234",
  "targetNode": "regent-ws-dev-01-a1b2c3-claude",
  "attempt": 1,
  "projectKey": "STEADTRACK",
  "itemKey": "STEADTRACK-44",
  "stage": "CODING",
  "payload": {
    "agentId": "claude",
    "stage": "CODING",
    "thinkingLevel": "medium",
    "workspaceHint": "D:\\work\\steadtrack",
    "workspace": "D:\\work\\steadtrack",
    "prompt": "这次想请你在 Steadtrack 仓库里完成一个小改动：把登录接口在密码错误时返回的提示统一成中文，并补上对应的单元测试。\n\n相关约定一般在 `docs\\auth-conventions.md`，请自己先在工作区里找找。只改和登录提示相关的文件，不要动密钥、CI 和部署脚本。改完后把改动提交并推送到 ai/STEADTRACK-44 分支，不用建 MR。\n\n交付时请用自然语言写清楚：改了哪些文件、是否已提交以及 40 位提交号、测试是否通过。结果里请保留这些键名：status/summary/artifacts/checks/remaining/handoff_hint；CODING 阶段请在 artifacts 里给出 changed 和 changedFiles。",
    "inputs": {
      "projectKey": "STEADTRACK",
      "itemKey": "STEADTRACK-44",
      "itemType": "TASK",
      "title": "统一登录失败提示为中文",
      "description": "密码错误、账号不存在、账号被锁定三种情况返回统一中文提示，并补充对应单元测试。",
      "stage": "CODING",
      "attempt": 1,
      "branch": "ai/STEADTRACK-44",
      "baseBranch": "main",
      "acceptanceCriteria": [
        "三种登录失败场景均返回中文提示",
        "新增单元测试覆盖三种场景且全部通过"
      ],
      "previousSummary": "",
      "previousArtifacts": []
    },
    "continuationOf": "1200",
    "itemKey": "STEADTRACK-44",
    "projectKey": "STEADTRACK",
    "workspacePath": "D:\\work\\steadtrack",
    "branch": "ai/STEADTRACK-44",
    "baseBranch": "main"
  }
}
```

说明：`targetNode` = 实际租约节点名；`payload.agentId` 对 per-agent 节点可省略，写了就必须等于该节点 agentId；aggregate 节点不写 `agentId` 而写 `targetAgent`（同值）。`itemKey`/`projectKey`/`workspacePath`/`branch`/`baseBranch` 为旧键保留，REGENT payload 同时含新旧键。`prompt` 中 `docs\\auth-conventions.md` 解码后为 `docs\auth-conventions.md`（第一轮仅相对路径）。

### G4 claim `204`（空队列，无 body）

描述符（仅文档表达，**不是**线路上的 body；真实响应无 `Content-Type`、无响应体）：

```json
{
  "httpStatus": 204,
  "body": null
}
```

说明：REGENT 方言空队列严格返回 `204 No Content` 且不写 body；regent `parseClaimResponse(undefined|null)` 得到「无任务」。LEGACY 方言空队列仍是 `200` + `ApiResponse{data:null}`，不要混用。

### G5 events

请求：

```json
{
  "nodeId": "123",
  "jobId": "1234",
  "events": [
    {
      "seq": 1,
      "type": "STAGE_STARTED",
      "ts": "2026-12-31T08:01:00Z",
      "message": "开始处理 CODING 阶段"
    },
    {
      "seq": 2,
      "type": "TOOL_USE",
      "ts": "2026-12-31T08:01:20Z",
      "message": "读取 docs\\auth-conventions.md",
      "data": { "path": "docs\\auth-conventions.md" }
    }
  ]
}
```

响应 `200`：

```json
{
  "accepted": 2,
  "cancelRequested": false,
  "leaseSeconds": 60
}
```

说明：同批重放（`(jobId, seq)` 已入库）→ `{"accepted":0,"cancelRequested":false,"leaseSeconds":60}`；取消中 → `cancelRequested:true`。

### G6 complete `ACCEPTED`

请求（CODING 阶段，`DONE`）：

```json
{
  "nodeId": "123",
  "jobId": "1234",
  "attempt": 1,
  "result": {
    "status": "DONE",
    "summary": "已把三种登录失败场景的提示统一为中文，并补充了对应单元测试，测试全部通过。",
    "artifacts": {
      "changed": true,
      "changedFiles": [
        "backend/steadtrack-platform/src/main/java/com/steadtrack/auth/LoginController.java",
        "backend/steadtrack-platform/src/test/java/com/steadtrack/auth/LoginControllerTest.java"
      ],
      "commitSha": "9f1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c",
      "sourceBranch": "ai/STEADTRACK-44"
    },
    "checks": {
      "results": [
        {
          "name": "认证模块单元测试",
          "command": "mvn -pl steadtrack-platform -Dtest=LoginControllerTest test",
          "exitCode": 0,
          "status": "PASSED",
          "summary": "12 个用例全部通过"
        }
      ]
    },
    "remaining": [],
    "handoff_hint": ""
  }
}
```

响应 `200`：

```json
{
  "ok": true,
  "status": "ACCEPTED"
}
```

补充样例 A（TESTING 阶段，`DONE`）：

```json
{
  "nodeId": "123",
  "jobId": "1234",
  "attempt": 1,
  "result": {
    "status": "DONE",
    "summary": "只读运行了认证模块测试与平台单测，全部通过。",
    "artifacts": {
      "changed": false,
      "changedFiles": []
    },
    "checks": {
      "passed": true,
      "results": [
        {
          "name": "认证模块单元测试",
          "command": "mvn -pl steadtrack-platform -Dtest=LoginControllerTest test",
          "exitCode": 0,
          "status": "PASSED",
          "summary": "12 个用例全部通过"
        },
        {
          "name": "平台回归测试",
          "status": "UNKNOWN",
          "summary": "本轮未执行"
        }
      ]
    },
    "remaining": [],
    "handoff_hint": ""
  }
}
```

补充样例 B（ACCEPTANCE 阶段，`DONE`）：

```json
{
  "nodeId": "123",
  "jobId": "1234",
  "attempt": 1,
  "result": {
    "status": "DONE",
    "summary": "逐条核对验收标准，三条全部满足；提交号 9f1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c 已在 ai/STEADTRACK-44 分支上。",
    "artifacts": {
      "commitSha": "9f1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c",
      "sourceBranch": "ai/STEADTRACK-44",
      "previewUrl": "https://preview.example.com/steadtrack/steadtrack-44",
      "acceptanceTestCommands": [
        "mvn -pl steadtrack-platform -Dtest=LoginControllerTest test"
      ]
    },
    "checks": {
      "accepted": true,
      "results": [
        {
          "name": "验收项 1：三种登录失败场景均返回中文提示",
          "status": "PASSED",
          "summary": "已通过接口与单测核对"
        },
        {
          "name": "验收项 2：新增单元测试覆盖三种场景且全部通过",
          "status": "PASSED",
          "summary": "12 个用例全部通过"
        }
      ]
    },
    "remaining": [],
    "handoff_hint": ""
  }
}
```

说明：`NEEDS_REVIEW` 时同一结构仅把 `result.status` 改为 `"NEEDS_REVIEW"`，平台阶段保持 SUCCEEDED 且不自动推进；ACCEPTANCE 缺 `artifacts.commitSha`（且 `REMOTE_BRANCH` 解析不到）或 `checks.accepted` 缺失时平台判 `AI_INVALID_OUTPUT`，不在本组样例内。

### G7 complete `ALREADY_TERMINAL`（同内容重放）

同一请求体再次到达终态路由（例如换用新的 `Idempotency-Key`，或幂等记录 24h 过期后重放）：

```json
{
  "nodeId": "123",
  "jobId": "1234",
  "attempt": 1,
  "result": {
    "status": "DONE",
    "summary": "已把三种登录失败场景的提示统一为中文，并补充了对应单元测试，测试全部通过。",
    "artifacts": {
      "changed": true,
      "changedFiles": [
        "backend/steadtrack-platform/src/main/java/com/steadtrack/auth/LoginController.java",
        "backend/steadtrack-platform/src/test/java/com/steadtrack/auth/LoginControllerTest.java"
      ],
      "commitSha": "9f1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c",
      "sourceBranch": "ai/STEADTRACK-44"
    },
    "checks": {
      "results": [
        {
          "name": "认证模块单元测试",
          "command": "mvn -pl steadtrack-platform -Dtest=LoginControllerTest test",
          "exitCode": 0,
          "status": "PASSED",
          "summary": "12 个用例全部通过"
        }
      ]
    },
    "remaining": [],
    "handoff_hint": ""
  }
}
```

响应 `200`：

```json
{
  "ok": true,
  "status": "ALREADY_TERMINAL"
}
```

说明：终端指纹只判「内容是否相同」，相同即 `ALREADY_TERMINAL` 且不重复推进状态机（不重复建子任务/评论）。若**同 `Idempotency-Key` 且在 24h 去重窗口内**，幂等中间件先命中并直接重放首次响应（`ACCEPTED`），不进入终态指纹逻辑。

补充：`fail` 请求与回执样例（取消确认）：

```json
{
  "nodeId": "123",
  "jobId": "1234",
  "attempt": 1,
  "errorCode": "CANCELED",
  "errorMessage": "收到平台取消请求，已停止当前任务",
  "retryable": false,
  "logTail": "…[截断]canceled by heartbeat cancelJobIds"
}
```

响应 `200`：

```json
{
  "ok": true,
  "status": "ACCEPTED"
}
```

### G8 错误样例（覆盖 §3.2 全部错误码；401 覆盖五条冻结 message）

除 401 五条冻结文案外，以下 message 为示例说明，不冻结。

**401 `NODE_UNKNOWN` #1 缺少令牌：**

```json
{
  "error": {
    "code": "NODE_UNKNOWN",
    "message": "缺少 Authorization Bearer 令牌：请在请求头携带 Authorization: Bearer <节点令牌>"
  }
}
```

**401 `NODE_UNKNOWN` #2a 节点已删除：**

```json
{
  "error": {
    "code": "NODE_UNKNOWN",
    "message": "执行节点已不存在：regent-ws-dev-01-a1b2c3-claude，请重新 enroll 注册节点"
  }
}
```

**401 `NODE_UNKNOWN` #2b 轮换超过 5 分钟宽限期：**

```json
{
  "error": {
    "code": "NODE_UNKNOWN",
    "message": "令牌已轮换且超过 5 分钟宽限期：请改用最近一次 enroll 或 rotate 返回的新令牌"
  }
}
```

**401 `NODE_UNKNOWN` #3 节点已禁用：**

```json
{
  "error": {
    "code": "NODE_UNKNOWN",
    "message": "执行节点已禁用：regent-ws-dev-01-a1b2c3-claude，请联系管理员启用或重新签发令牌"
  }
}
```

**401 `NODE_UNKNOWN` #5 令牌无效或已吊销：**

```json
{
  "error": {
    "code": "NODE_UNKNOWN",
    "message": "令牌无效或已被吊销：未匹配到任何有效执行节点，请使用管理员重新签发的接入码或凭据重新 enroll"
  }
}
```

**403 `NODE_MISMATCH`：**

```json
{
  "error": {
    "code": "NODE_MISMATCH",
    "message": "请求体 nodeId（1235）与令牌所属节点（123）不一致"
  }
}
```

**400 `INVALID_REQUEST`：**

```json
{
  "error": {
    "code": "INVALID_REQUEST",
    "message": "请求体缺少必填字段：nodeId"
  }
}
```

**400 `INVALID_EVENT`：**

```json
{
  "error": {
    "code": "INVALID_EVENT",
    "message": "事件类型不在允许枚举内：PLAN_STEP"
  }
}
```

**400 `BATCH_TOO_LARGE`：**

```json
{
  "error": {
    "code": "BATCH_TOO_LARGE",
    "message": "单批事件条数超过上限 100：实际 101"
  }
}
```

**404 `JOB_NOT_FOUND`：**

```json
{
  "error": {
    "code": "JOB_NOT_FOUND",
    "message": "任务不存在或不属于当前节点：1234"
  }
}
```

**409 `NODE_NAME_CONFLICT`：**

```json
{
  "error": {
    "code": "NODE_NAME_CONFLICT",
    "message": "节点名称已被其他接入码或归属方占用：regent-ws-dev-01-a1b2c3-claude"
  }
}
```

**409 `NODE_QUOTA_EXCEEDED`：**

```json
{
  "error": {
    "code": "NODE_QUOTA_EXCEEDED",
    "message": "节点池已达上限 64，无法注册新节点"
  }
}
```

**409 `TARGET_CONFLICT`：**

```json
{
  "error": {
    "code": "TARGET_CONFLICT",
    "message": "目标 agent 冲突：payload.agentId（antigravity）与 targetNode 所属 agent（claude）不一致"
  }
}
```

**409 `STALE_ATTEMPT`：**

```json
{
  "error": {
    "code": "STALE_ATTEMPT",
    "message": "任务 1234 当前 attempt 为 2，本次上报 attempt 为 1"
  }
}
```

**409 `TERMINAL_CONFLICT`：**

```json
{
  "error": {
    "code": "TERMINAL_CONFLICT",
    "message": "任务 1234 已终态，本次回执内容与首次不一致"
  }
}
```

**409 `IDEMPOTENCY_CONFLICT`：**

```json
{
  "error": {
    "code": "IDEMPOTENCY_CONFLICT",
    "message": "同一 Idempotency-Key 对应的请求体与首次请求不一致"
  }
}
```

**413 `PAYLOAD_TOO_LARGE`：**

```json
{
  "error": {
    "code": "PAYLOAD_TOO_LARGE",
    "message": "result JSON 大小超过上限 262144 字节"
  }
}
```

**429 `RATE_LIMITED`（响应头 `Retry-After: 1`，body 如下）：**

```json
{
  "error": {
    "code": "RATE_LIMITED",
    "message": "claim 间隔小于最小间隔 1000ms，请在 Retry-After 秒后重试"
  }
}
```

---

## 6. Prompt 约定（§3.7 定案：精简、拟人话术、相对文档路径）

### 6.1 归属与透传

- 平台 `AiJobPromptRenderer` 生成，经 `payload.prompt` 下发。
- **regent 原样作为任务 goal 使用：不改写、不拼接、不重新渲染、不 trim**；旧 `prompts.py` 不迁移。
- `payload.prompt` 是 regent `parseJobResponse` 必填项，缺失直接拒单 `MISSING_PROMPT`。
- CODING 阶段的提交/推送由 agent 完成、平台不执行 git；prompt 里自然说明「完成后提交并推送到指定分支（不建 MR）」；ACCEPTANCE `commitSha` 由 `artifacts.commitSha` 或现有 `AiJobCommitResolver` 的 `REMOTE_BRANCH` 分支 HEAD 解析。

### 6.2 风格

- 第二人称、自然口语化的简短任务交代：目标 → 背景/参考文档 → 约束 → 完成后怎么交付。
- 不用「字段说明表 / 固定 JSON 模板倾倒」；保留必要动词约束：只改相关文件、不要改密钥/CI/部署脚本、提交并推送分支、不建 MR、只读阶段不改文件。
- 默认 800–2500 字符，硬上限 64KB（`prompt-max-bytes=65536`）；超长任务描述截断（≤16000 字符）。
- 不出现任何密钥/凭据引用；`transferContext` 进度快照继续支持。

### 6.3 结果期望

- 用一两句自然话说明交付时要写清什么（改了哪些文件、是否已提交及 40 位提交号、测试是否通过/验收是否满足、剩余事项、交接文档路径），同时**原样列出关键结果键名** `status/summary/artifacts/checks/remaining/handoff_hint` 及其内层必需键，保证 agent 能产出可解析结果；不提供冗长 schema：
  - CODING：`artifacts.changed`、`artifacts.changedFiles`；
  - TESTING：`checks.passed`、`checks.results`；
  - ACCEPTANCE：`checks.accepted`、`artifacts.commitSha`。
- 状态只用 `DONE` / `NEEDS_REVIEW`，需要复核时在文字里说明。

### 6.4 文档引用分级

1. **第一轮只给仓库相对路径** `docs\xxx.md`（如「相关约定一般在 `docs\xxx.md`，请自己先在工作区里找找」），不写节点本机绝对路径、不列出完整目录树；让 agent 用自己的搜索/读取工具查找。
2. prompt 中约定：若 agent 确实找不到某份文档，停止猜测，在 `summary` / `remaining` 里写一行 `未找到文档：<相对路径>`，并说明已查过的位置。
3. 平台在**同一任务的下一轮**（自动重试、人工重试、续接新 job）检查上一轮 `summary` / `remaining` / `handoff_hint` / `errorMessage`：若命中「未找到文档」标记（`未找到文档` / `找不到文档` / `not found` 且出现对应相对路径），渲染器切到**补充模式**：在该文档引用处追加**完整绝对路径**（基于项目 `workspacePath` 或外部文档登记路径），其余引用仍用相对路径。
4. 重试接口提供可选 `includeAbsoluteDocPaths=true`，供人工直接触发补充模式。

### 6.5 各阶段内容

| 阶段 | prompt 要点 |
|---|---|
| CODING | 目标、分支 `branch -> baseBranch`、改动边界、只改相关文件、不改密钥/CI/部署脚本、完成后提交并推送到 `branch`、不建 MR、上轮摘要/改动文件 |
| TESTING | 只读验证、运行哪些测试命令及怎么在仓库里找、不要改文件、输出 `checks.passed` 与 `checks.results` |
| ACCEPTANCE | 逐条验收目标、只读、输出 `checks.accepted` 与 `artifacts.commitSha` |

### 6.6 验收要求

- 三阶段各一份黄金快照（含一份「找不到文档 → 下一轮绝对路径」双轮样例）。
- 单测断言：第一轮 prompt 不含绝对路径、≤64KB、必需键名齐全、命中「未找到文档」触发补充模式切换、不出现密钥。
- regent 测试断言：`payload.prompt` 原样进入任务 goal 未被改写（含中文与反斜杠相对路径）。

---

## 7. 限制、配额、幂等与配置速查

### 7.1 限制与配额（§3.4 全量）

| 项 | 值 | 配置键 / 说明 |
|---|---|---|
| 事件单条字符 / 单批条数 | 4000 / 100 | `event-max-chars` / `event-max-batch`；超出 4000 截断，单批 >100 → 400 `BATCH_TOO_LARGE` |
| `summary` / `logTail` / `errorMessage` / `handoff_hint` | 16000 / 8000 / 4000 / 4000（超出截断） | `summary-max` / `logtail-max` / `errmsg-max`；`handoff_hint` 固定 4000 字符 |
| `payload.prompt` | 64KB（65536 字节） | `prompt-max-bytes`；超限 413 `PAYLOAD_TOO_LARGE`（入队前拒绝 / claim 返回前 413） |
| `payload.inputs` / `result` JSON | 256KB（262144 字节） | `payload-max-bytes`；超限 413 `PAYLOAD_TOO_LARGE`；events 整批请求体 >256KB 同样 413 |
| `Idempotency-Key` 去重窗口 | 24h | `idempotency-ttl-hours=24`；按 `(nodeId, endpoint, key)` 去重，见 §7.2 |
| claim 最小间隔 | 1000ms | `claim-min-interval-ms`；超出 429 `RATE_LIMITED` + `Retry-After: 1`（整数秒） |
| 重试退避 / 最大重试 | 30s / 120s / 600s；默认 3 次 | `steadtrack.ai.retry-backoff-schedule-seconds=30,120,600`；`ai_project_config.max_retries` 默认由 2 改为 3（已有项目配置不覆盖）；越界取末值 |
| token 轮换宽限 | 300s | `token-grace-seconds`；旧 token 宽限期内可鉴权，过期 401 `NODE_UNKNOWN` |
| 节点池上限 | 64（计数口径：未删除节点） | `max-nodes`；超限 409 `NODE_QUOTA_EXCEEDED`；bootstrap 引导只告警不拒绝 |
| 租约 `leaseSeconds` | 60 | 默认值不变；以心跳/events 响应返回值为准 |
| 心跳间隔 / 心跳超时 | 15s / 45s（3×间隔） | 既有默认不变；超时由平台独立收敛为 `OFFLINE` |
| 接入码 | `maxUses` 默认 64（上限 64）；TTL 默认 30 分钟可配到 1440 分钟 | 同码同名重复 enroll 不消耗次数；超 `maxUses` → 409 `NODE_QUOTA_EXCEEDED` |
| capabilities 白名单 | 13 字段 | `agentId`/`model`/`contextWindow`/`thinkingLevels`/`defaultThinkingLevel`/`class`/`adapter`/`transport`/`stages`/`maxConcurrency`/`version`/`platform`/`hostname`；未知键与 `bin/args/env/路径` 不落库 |

### 7.2 `Idempotency-Key` 规则（E2）

- 请求头 `Idempotency-Key`（客户端生成；regent 所有写请求都带；平台不校验格式，建议长度 ≤128）。
- 去重键：`(nodeId, endpoint, key)`；`enroll` 尚未有 nodeId 时以 `0` 占位。`endpoint` 为路由标识（enroll/heartbeat/claim/events/complete/fail）。
- 存储：`ai_executor_idempotency`（`idem_key`、`request_hash`(请求体 SHA-256)、`http_status`、`response_body`、`created_at`、`expires_at`，`UNIQUE(node_id, scope, idem_key)`）；`expires_at` 索引供定时清理（`AiJobLeaseManager.purgeNow` 追加过期清理）。
- 同 key + 请求体哈希相同 → 重放已存状态码与响应体（落库，重启后仍可重放），不重复执行业务逻辑/不重复推进状态机。
- 同 key + 请求体哈希不同 → `409 IDEMPOTENCY_CONFLICT`。
- 覆盖 `enroll` / `heartbeat` / `claim` / `events` / `complete` / `fail` 六条写路径；保存响应包含业务冲突等 4xx（含 409），**排除 5xx**；只读 `GET /jobs/{jobId}` 不参与去重。
- 中间件在业务处理（终态指纹、attempt 围栏）之前生效。

### 7.3 配置键全表（§8 速查）

| 配置键 | 默认 | 用途 |
|---|---|---|
| `steadtrack.ai.executor.regent-protocol-enabled` | `true` | REGENT 方言总开关（回滚用；关闭后 REGENT 节点 401） |
| `steadtrack.ai.executor.max-nodes` | `64` | 节点池上限（A1） |
| `steadtrack.ai.executor.claim-min-interval-ms` | `1000` | 单节点 claim 最小间隔（C1） |
| `steadtrack.ai.executor.idempotency-ttl-hours` | `24` | `Idempotency-Key` 去重窗口（E2） |
| `steadtrack.ai.executor.token-grace-seconds` | `300` | 轮换后旧 token 宽限（F1） |
| `steadtrack.ai.executor.event-max-batch` / `event-max-chars` | `100` / `4000` | 事件批上限 / 单条长度（C3） |
| `steadtrack.ai.executor.summary-max` / `logtail-max` / `errmsg-max` | `16000` / `8000` / `4000` | 终态回执截断上限（C4） |
| `steadtrack.ai.executor.prompt-max-bytes` / `payload-max-bytes` | `65536` / `262144` | payload/result 大小守卫（F2） |
| `steadtrack.ai.retry-backoff-schedule-seconds` | `30,120,600` | 自动重试退避表（E1） |

> 既有默认值不变项：`leaseSeconds=60`、心跳间隔 15s、心跳超时 45s、节点 token 仅存 SHA-256；`ai_project_config.max_retries` 迁移默认值由 2 调整为 3。

---

## 8. attempt 围栏、终态幂等与取消

### 8.1 attempt 规则

- 每次投递 `attempt` 从 1 起，重投递增；claim 下发的 job 携带当前 `attempt`。
- `complete` / `fail` 的 `attempt` 可省略（视为当前 `job.attempt`）；若 ≠ 当前 attempt → `409 STALE_ATTEMPT`（停止重试并本地放弃，区别于 `TERMINAL_CONFLICT`）。
- `complete` / `fail` 时 job 不存在或不属于该节点 → `404 JOB_NOT_FOUND`；job 未终态但租约已不归本节点 → `409 STALE_ATTEMPT`。
- `events`：job 不存在、`lease_owner ≠ principal.nodeName()` 或 job 非 `RUNNING` → `409 STALE_ATTEMPT`，旧 attempt 的事件被拒绝/丢弃。
- 不变量：同一 job 任一时刻只有一个活跃租约（`lockClaim` + `markRunning`）。

### 8.2 终态幂等（内容指纹）

- job 首次在 `RUNNING` 且租约持有者 = principal 时受理 complete/fail：写入 `terminal_kind`（终态类型）、`terminal_request_hash`、`terminal_at`，走既有 `onStageComplete` / `onStageFail`（complete 经 `RegentResultNormalizer` 适配），同事务清 `lease_expires_at`；返回 `200 {"ok":true,"status":"ACCEPTED"}`。
- job 已终态时：计算本次请求指纹 = `terminal_kind` + 规范化 JSON 的 SHA-256；**规范化 = 固定键序、保留全部字段原样序列化（不剔除未知字段）**。
  - 与已存 `terminal_request_hash` 相同 → `200 {"ok":true,"status":"ALREADY_TERMINAL"}`，不重复推进状态机（不重复建子任务/评论）。
  - 不同 → `409 TERMINAL_CONFLICT`。
- 指纹判定对 complete 与 fail 均生效；`terminal_kind` 区分两条路径（complete 后收到 fail 同 attempt 通常为 `TERMINAL_CONFLICT`）。
- 与幂等键的关系：同 `Idempotency-Key` 且 24h 内 → 幂等中间件直接重放首次响应（`ACCEPTED`）；换 key 或幂等记录过期后的同内容重放才走指纹判定得到 `ALREADY_TERMINAL`。

### 8.3 取消语义

- `cancelJobIds`（字符串数组）可每次心跳重复下发，直至平台观察到终态；regent 按 jobId 幂等处理，无需单独 ack。
- 平台 `cancel()` 后立即清 `lease_expires_at`，在途 complete/fail 按 attempt 返回 `STALE_ATTEMPT` 或按指纹幂等重放。
- regent 中断任务后回一次 `fail(retryable=false, errorCode="CANCELED")` 作为终态；平台识别为 `CANCELED` 终态（`markCanceled`），`result.executorCancelAcked=true`，不重试、不换节点。
- `cancel_requested=true` 时即使 `retryable=true` 也不重试。

### 8.4 错误码与重试决策（E1/E3）

- `errorCode` 不枚举、存原文（`varchar(64)`，不强制大写/不截断），另存 `result.errorCodeNormalized` 供旧逻辑；`retryable=false` 绝不重投（忽略旧 `isNonRetryable` 白名单）。
- `retryable=true`：优先原节点重投，连续失败 ≥ 3 次允许换节点，最多 3 次，退避 30/120/600s；`payload.workspace` 非空的任务锁定原节点（除人工 transfer）。
- 审计：平台集中审计从 events 与 `fail.errorCode` 读取；`WORKSPACE_REJECTED` / `BOUNDARY_*` / `TARGET_CONFLICT` 等拒绝类记 `EXECUTOR_REJECTED` 审计事件。

---

## 9. 与 regent 待实现项对照验收表（联调打勾用）

| 协议项 | 平台任务 | regent 任务 | 联调验收点（逐项打勾） |
|---|---|---|---|
| A2 同名 enroll 409 `NODE_NAME_CONFLICT` | T-06、T-09 | R-01 | 同名不同码 enroll 返回 409 `NODE_NAME_CONFLICT`；同码同名复用 nodeId 并签新 token；节点名带 `<instance短id>` |
| A6 旧 attempt 409 `STALE_ATTEMPT` | T-19、T-20 | R-02 | 重投后旧 attempt 的 events/complete/fail 均 409 `STALE_ATTEMPT`；regent 识别后停止重试并放弃，区别于 `TERMINAL_CONFLICT` |
| B1 分类 `class` 下发 | T-11 | R-03 | 节点 `agent_class` 设置后下一次心跳 `desiredConfig.class` 生效且 `configVersion` 递增；非法 class 400；regent 将有效 class 反映到 capabilities.class |
| B4 `allowedStages` 下发与交集 | T-18 | R-04 | `desiredConfig.allowedStages` 为平台启用阶段；regent 上报 `stages` 后生效 = 本地 ∩ 平台，空交集不领取 |
| A4 下线通知与配额 | T-07、T-08 | R-05 | 移出白名单节点发一次 `status=OFFLINE` 心跳 → 节点 OFFLINE、`claimEnabled=false`、保留 token；再发 `ONLINE` 可恢复；节点池超 64 返回 `NODE_QUOTA_EXCEEDED` |
| E3 错误码前缀与 retryable | T-22 | R-07 | regent 按 `VENDOR_*`/`ENV_*`/`TIMEOUT_*`/`QUOTA_*`/`BOUNDARY_*`/`AGENT_*`/`CANCELED` 上报；平台原文存储、只按 `retryable` 决策；`retryable=false` 零重试；退避 30/120/600s |
| E4 401 分类与退避 | T-08 | R-06 | 禁用/删除/轮换过期统一 401 `NODE_UNKNOWN`；regent 记 ERROR、保留绑定、停 claim 退避、不自动 enroll |
| A9 对账接口 | T-24 | R-08（可选） | `GET /jobs/{jobId}` 本节点任务可见、他人任务 404、终态可查且租约字段为 null；regent 恢复时完成对账后才开启 claim |
| handoff / `handoff_hint` 真数据 | T-21 | R-10 | `remaining`（string[]）与 `handoff_hint`（≤4000）原样存储展示；不触发旧 HANDOFF.md 自动续接；`artifacts.handoffDocPath` 同步填充 |
| capabilities 顶层 `agentId` | T-10 | R-09 | per-agent 心跳 `capabilities.agentId` 入库并优先作为节点 agentId；缺失回退节点名末段；aggregate 仅 `agents[]` 条目带 `agentId`；`bin/args/env/路径` 不落库 |
| `artifacts` / `checks` 内层结构 | T-21 | R-10 | 三阶段样例（G6）经 `RegentResultNormalizer` 走通 `completeCoding/completeTesting/completeAcceptance`；`NEEDS_REVIEW` 不自动推进；缺 `commitSha`/`checks.passed`/`checks.accepted` 报 `AI_INVALID_OUTPUT`；旧扁平键优先兼容 |
| 401 五类 `message` | T-08 | R-06、R-11 | 缺令牌 / 已删除 / 宽限过期 / 禁用 / 无效吊销五类 message 逐字断言；regent 日志可见 message 原文并按状态码分类 |
| prompt 原样透传 | T-15 | R-11 | 平台三阶段 prompt 黄金快照（第一轮相对路径、键名齐全、≤64KB、无密钥）；regent 断言 `payload.prompt` 原样进入任务 goal 未被改写；「未找到文档 → 下一轮绝对路径」双轮通过 |

---

## 10. LEGACY 方言下线条件

同时满足以下全部条件后，方可评估下线 LEGACY 方言与旧端点（下线前 LEGACY 端点、`ApiResponse` 信封、`/jobs/{id}/events|complete|fail` 单条事件、HANDOFF.md 自动续接、legacy enroll 扩展字段保持 100% 兼容）：

1. 旧执行器 `tools/ai-executor` 不再消费 AI 任务队列（AI 队列消费方仅剩 REGENT 节点）。
2. 联合迭代发布执行器已完成从旧通道迁移，`/api/v1/release/executor/runs/*` 不再依赖 `tools/ai-executor` 的共享进程/信封实现（发布通道契约见 `docs/ai-executor-contract.md`）。
3. 存量节点 `api_protocol='LEGACY'` 数量为 0（已切换 `REGENT`、停用或删除），且连续 ≥ 30 天 `/jobs/{id}/events`、`/jobs/{id}/complete`、`/jobs/{id}/fail` 及携带 legacy enroll 扩展字段的 `/enroll` 调用量为 0。
4. 所有 AI 阶段由 `AiJobPromptRenderer` 与 `RegentResultNormalizer` 覆盖，旧 `prompts.py` 文案与 HANDOFF.md 自动续接无消费方。
5. 下线需另起独立任务：先关闭旧端点开关（404/410 灰度观察），再删除 `api_protocol='LEGACY'` 分支与旧响应构造；不得在本次改造中顺手删除。

---

## 11. 回滚手册

### 11.1 触发条件

- REGENT 方言上线后出现批量 401/403/409 误判、claim 异常、终态误推进、或 regent 联调阻塞影响线上任务；LEGACY 通道出现回归。

### 11.2 立即止血（分钟级，仅配置）

1. 设置 `steadtrack.ai.executor.regent-protocol-enabled=false` 并刷新（配置中心/重启生效按现网方式）。
2. 效果：REGENT 节点所有请求返回 `401 NODE_UNKNOWN`（regent 记 ERROR、停 claim 退避、不自动 enroll）；LEGACY 节点与旧执行器零影响；REGENT 节点 token 不删除。
3. 若需把个别节点切回旧执行器：通过节点更新接口（T-12）把该节点 `api_protocol` 置回 `LEGACY`，旧执行器沿用该节点 token 即可；不要新建同名节点（会 `NODE_NAME_CONFLICT`）。

### 11.3 数据与迁移

- 迁移 V34/V35 全部 **expand-only**：只加列/加表/放宽 `error_code` 到 `varchar(64)`，不删列、不改旧列语义，因此**无需回滚 DDL**，保留现状即可。
- 关闭开关期间产生的 `ai_executor_idempotency` 记录、`ai_job_event` 的 `source='EXECUTOR'` 事件、`terminal_request_hash` 等数据保留不清理（过期记录由定时清理回收），再次开启后行为连续。
- 禁止以「回退迁移」方式回滚：旧代码读取新增列时依赖默认值（`api_protocol='LEGACY'`、`MAX_RETRIES=3`、可空列 null）。

### 11.4 重新开启（回滚恢复）

1. 确认根因已修复（错误码分流、终态指纹、attempt 围栏或 prompt 渲染）。
2. 将 `steadtrack.ai.executor.regent-protocol-enabled` 置回 `true`。
3. REGENT 节点下一次心跳恢复（此前因 401 停 claim 的节点按退避探测后自动恢复，无需重新 enroll；token 未吊销）。若期间 token 被轮换/节点被删，按 §2.2 重新 enroll。
4. 对账核查：用 `GET /api/v1/ai/executor/jobs/{jobId}` 抽查回滚窗口内的任务状态，确认无重复终态推进（`terminal_at` 唯一、无重复子任务/评论）；必要时人工重试或取消。

### 11.5 值班速查

- 401 `NODE_UNKNOWN`：按 §3.3 五条 message 定位（缺令牌 / 节点已删 / 宽限过期 / 禁用 / 令牌无效）。
- 409 `STALE_ATTEMPT`：旧 attempt 或租约已转移，让 regent 停止重试即可，不要人工重放。
- 409 `TERMINAL_CONFLICT`：同 attempt 不同内容回执；核对 regent 是否重复/改写结果。
- 429 `RATE_LIMITED`：看 `Retry-After`，检查 claim 间隔是否 ≥1000ms。
- 413 `PAYLOAD_TOO_LARGE`：检查 prompt(64KB) / inputs / result / events(256KB) 大小。
- 开关关闭后仍报错：确认故障是否来自 LEGACY 通道（本开关不影响 LEGACY）。
