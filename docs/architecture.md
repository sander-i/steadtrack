# SteadTrack 项目管理服务 架构设计

## 1. 文档信息

| 项 | 内容 |
|---|---|
| 文档名 | 2026-12-06-SteadTrack-架构设计.md |
| 版本 | v1.1（按评审决策同步） |
| 日期 | 2026-12-06 |
| 上游文档 | `docs/2026-12-06-SteadTrack-项目管理服务需求文档.md`（v1.2）<br>`docs/2026-12-06-SteadTrack-评审决策记录.md`（v1.0） |
| 状态 | 评审通过（2026-12-06） |
| 读者 | 研发、测试、运维 |
| 范围 | 需求文档 §4.1 本期范围（M0–M2）的工程落地设计 |

本文所有需求条目以 `FR-xxx-nn` 引用，均可回溯到需求文档 §6。本文自身的章节引用写作「本文 §n」或直接 `§n`（指本文），引用需求文档时显式写「需求 §n」。凡本文给出的版本号、库 API、SQL 行为，标注「未验证」的条目必须在落地首周核对（见 §12.1）。

## 2. 设计目标与约束

### 2.1 从需求继承的硬约束

| 约束 | 来源（需求文档） | 架构落点 |
|---|---|---|
| 列表 P95 < 500 ms（5000 条/项目） | 需求 §9 性能 | 复合索引 + 键集/偏移分页上限 + 单项目数据量假设 |
| 统计页 P95 < 1.5 s | 需求 §9 性能 | 预计算 `stat_daily`，报表只查快照表；仅完成率分子与周期中位数按窗口现算（ADR-14），走区间表索引 |
| 带版本资源的写接口乐观锁 | 需求 §9 并发、FR-ITEM-02 | `If-Match` + `version` 双保险，服务端强制。**范围**：`work_item` 的 PATCH/状态流转/删除，`project` 的 PATCH。不带版本列的资源（登录、评论、成员、状态配置、批量操作的子操作）不适用，改由权限与业务约束保护 |
| 编号并发不重号 | FR-ITEM-01 | `UPDATE ... RETURNING` 行锁自增，禁止 select+1 |
| 事件为唯一事实源 | 需求 §7 约定 | 区间表、日快照均可由事件全量重建 |
| 软删除保留删除前历史 | 需求 §7 约定、FR-ITEM-07、D-05 | 删除写事件；最后区间在 `deleted_at` 闭合；聚合按区间有效终点截断 |
| 时间统一 Asia/Shanghai | 需求 §9、FR-STAT-07 | JVM/DB/JDBC 三处固定时区 + Java 侧算月界 |
| 单机 compose，只暴露 443 | 需求 §10.3 | nginx 唯一入口，postgres/api 仅内网 |
| RPO ≤ 24h / RTO ≤ 4h | 需求 §9 数据 | 每日 `pg_dump -Fc` + 保留策略 + 恢复演练脚本 |
| 前端类型不手写 | 需求 §8、§10.2 | openapi-typescript 生成 + CI diff 校验 |

### 2.2 架构决策摘要（ADR）

| 编号 | 决策 | 理由 | 被否方案 |
|---|---|---|---|
| ADR-01 | 模块化单体（modular monolith），单进程单镜像 | 单机 compose、团队规模小、事务边界简单（改工作项+写事件同事务） | 微服务（分布式事务成本远超收益） |
| ADR-02 | `work_item_event` 为唯一事实源，`fact_state_interval`/`stat_daily` 为可重建派生表 | 口径变更可重放，修复数据不用手工订正 | 实时聚合（口径一变就要洗数据） |
| ADR-03 | refresh token 存 PostgreSQL 表，不引入 Redis | 单机部署不引入第二个有状态组件；需要吊销与审计；重启不丢 | Redis（多一个运维对象，本项目无其他缓存需求） |
| ADR-04 | 登录失败计数存 PostgreSQL 表 | 同上；锁定状态必须跨重启存活 | 内存 Map（重启即解锁，可被绕过） |
| ADR-05 | 项目权限用自定义 `@perm` Bean + 服务内对象级策略，不用 Spring `PermissionEvaluator` | 需要 `projectKey` + 动作 + 目标对象三重输入，`PermissionEvaluator` 的 `(auth, target, permission)` 签名无法自然表达路径变量 | 纯 `@PreAuthorize("hasRole(...)")`（无法表达项目级角色） |
| ADR-06 | 编号用 `UPDATE project SET seq_counter = seq_counter + 1 ... RETURNING` | 单条语句原子自增，行锁保证唯一；与插入同事务可做到无空洞 | `SELECT max(seq)+1`（并发必重号）、序列（跨项目共享、回滚留洞） |
| ADR-07 | access token 只存内存（Pinia），refresh token 存 httpOnly+Secure+SameSite=Strict Cookie | 降低 XSS 窃取面；同源部署（nginx 同时托管 SPA 与 /api）使 Cookie 方案成立 | localStorage 存 refresh（XSS 可直接窃取） |
| ADR-08 | 统计走「集合式 SQL 全量重建」，不做增量 | 5000 项量级全量重建 < 1 s/项目；增量在重开、跨月、软删场景极易错 | 事件驱动增量（幂等难保证） |
| ADR-09 | 状态 `category` 创建后不可修改，只允许改名/排序/停用 | 否则历史区间的类别会随配置漂移，统计不可复现 | 允许改 category + 事件快照类别（复杂度高） |
| ADR-10 | 所有时间列 `timestamptz`，月界在 Java 侧用 `ZoneId.of("Asia/Shanghai")` 计算后作为参数传入 | 避免依赖 DB 会话时区，SQL 可走索引（`>= :from AND < :to`） | DB 内 `date_trunc` + `AT TIME ZONE` 双层转换（易写错且难走索引） |
| ADR-11 | 登出后 access token 立即失效：`jti` 黑名单表 + 每请求点查 | 需求方明确要求「立即失效」，不接受 2h 窗口 | 无状态 + 2h 容忍窗口（被否） |
| ADR-12 | 软删除保留删除前历史：区间有效终点取 `min(left_at, deleted_at)` | 历史月报不能因后续删除而改写 | 全量排除（被否） |
| FR-STAT-03 | 完成率分子用去重工作项数（`done_item_cnt`），月度完成数仍用次数（`done_cnt`） | 避免重开再完成导致完成率 > 100% | 统一用次数（被否） |
| ADR-14 | 月度/年度完成率分子从 `fact_state_interval` 按窗口现算去重，不对 `stat_daily.done_item_cnt` 求和 | `done_item_cnt` 是日粒度去重，跨日重开会重复计数（实测 1 月得 3 而非 2） | 日列求和（被实测否决） |

## 3. 总体架构

### 3.1 部署拓扑

```mermaid
flowchart TB
    U["浏览器<br/>Chrome / Edge 最近两个大版本"]

    subgraph HOST["单机 Docker Host（仅暴露 443）"]
        subgraph NET["bridge 网络 steadtrack_net"]
            NGX["nginx 容器（镜像 steadtrack/web）<br/>:443 TLS 终止<br/>同源托管 SPA + /api 反代"]
            API["api<br/>Spring Boot 3 / Java 21<br/>:8080 仅内网"]
            PG["postgres:16-alpine<br/>:5432 仅内网"]
            BK["backup<br/>postgres:16-alpine + cron<br/>pg_dump -Fc"]
        end
        VOL1[("named volume: pgdata")]
        VOL2[("named volume: backups")]
        VOL3[("bind mount: ./deploy/certs")]
    end

    U -- "HTTPS 443" --> NGX
    NGX -- "/api/v1/* → http://api:8080" --> API
    API -- "JDBC 5432" --> PG
    BK -- "pg_dump 5432" --> PG
    PG --- VOL1
    BK --- VOL2
    NGX --- VOL3
```

等价的纯文本视图（便于在纯文本环境阅读）：

```
浏览器 ──HTTPS:443──► [nginx 容器]
                        ├─ /            → /usr/share/nginx/html（SPA，history fallback）
                        └─ /api/v1/*    → http://api:8080（反向代理，注入 X-Request-Id）
                                             │
                                             ▼
                                        [api 容器] ──JDBC:5432──► [postgres 容器] ──► pgdata 卷
                                             ▲                        ▲
                                             └── healthcheck          │
                                                                 [backup 容器] ──pg_dump──┘
                                                                      └──► backups 卷
```

### 3.2 分层职责

| 层 | 组件 | 职责 | 明确不做 |
|---|---|---|---|
| 接入层 | nginx | TLS 终止、HTTP/2、SPA history fallback、`/api` 反代、gzip/brotli、静态资源强缓存、`X-Request-Id` 透传 | 不做业务鉴权，不做请求体改写 |
| 表现层 | Vue 3 SPA | 路由、视图、表单校验、乐观 UI、错误提示 | 不做权限的最终判定（仅隐藏入口），不缓存敏感数据到 localStorage |
| 应用层 | Spring Boot `api` | REST 接口、鉴权、权限、事务、校验、审计、统计重建 | 不直接拼 SQL 到 controller；不在 controller 里写业务规则 |
| 数据层 | PostgreSQL 16 | 事务、约束、唯一索引、行锁、分区（事件表） | 不写业务逻辑存储过程（除统计重建的纯 SQL 批量语句外） |
| 备份层 | `backup` 容器 | 每日全量 `pg_dump -Fc`、保留 N 天、校验可读性、失败告警日志 | 不做逻辑导出（CSV 由 API 生成） |

### 3.3 请求链路与 traceId

```
Browser
  └─ nginx: 生成/透传 X-Request-Id（若无则 $request_id）
       └─ api: TraceIdFilter 读 X-Request-Id → MDC.put("traceId")
            ├─ 响应体 traceId 字段 = MDC 值
            ├─ 响应头 X-Request-Id = MDC 值（便于前端报错上报）
            └─ 日志 pattern 含 %X{traceId}
```

- nginx 侧：`proxy_set_header X-Request-Id $request_id;`（`$request_id` 为 nginx 内置 16 字节十六进制，**未验证** 是否在所用 nginx 版本默认可用，落地时 `nginx -V` 核对；不可用则退化为 `$http_x_request_id` 或 `map` + `$connection-$connection_requests-$msec` 组合）。
- 前端侧：axios 请求拦截器生成 `crypto.randomUUID()` 放入 `X-Request-Id`，后端优先采用该值（限制长度 ≤ 64 且字符集 `[A-Za-z0-9-]`，否则丢弃并自生成）。
- 跨线程：`@Async`、`@Scheduled` 线程需 `MDC.put` 手动传播或使用 `TaskDecorator`；统计任务使用固定 traceId 前缀 `job-<yyyyMMddHHmmss>`。

### 3.4 端口与网络暴露

| 服务 | 容器端口 | 宿主暴露 | 说明 |
|---|---|---|---|
| nginx | 80, 443 | `0.0.0.0:443`（80 仅用于 301 跳转，可选暴露） | 唯一入口 |
| api | 8080 | 不暴露 | 仅 `steadtrack_net` 内可达 |
| postgres | 5432 | 不暴露 | 仅 `steadtrack_net` 内可达 |
| backup | — | 不暴露 | 一次性/定时任务容器 |

## 4. 后端模块划分

### 4.1 模块与依赖方向

模块依赖是**严格分层**的（上层可依赖下层，禁止反向）：

```
第 4 层   stats        （只读 workitem，写自己的派生表）
            │
第 3 层   workitem     （依赖 project 取号/权限，依赖 user 校验负责人）
            │
第 2 层   project   auth   （auth 依赖 user 读账号；project 依赖 user 校验负责人）
            │        │
第 1 层        user
            │
第 0 层      common    （无业务依赖，被所有层使用）
```

对应的允许边：`stats → {workitem, project, user, common}`、`workitem → {project, user, common}`、`project → {user, common}`、`auth → {user, common}`、`user → {common}`。

（若画成「依赖箭头」，方向是自上而下；本文的「层号越大越靠上」表示越接近业务编排。`common` 在最底层，被依赖最多。）

**依赖矩阵**（行 = 依赖方，列 = 被依赖方；`✓` 允许，`✗` 禁止）：

| 依赖方 \ 被依赖 | common | auth | user | project | workitem | stats |
|---|---|---|---|---|---|---|
| common | — | ✗ | ✗ | ✗ | ✗ | ✗ |
| auth | ✓ | — | ✓ | ✗ | ✗ | ✗ |
| user | ✓ | ✗ | — | ✗ | ✗ | ✗ |
| project | ✓ | ✗ | ✓ | — | ✗ | ✗ |
| workitem | ✓ | ✗ | ✓ | ✓ | — | ✗ |
| stats | ✓ | ✗ | ✓ | ✓ | ✓(只读) | — |

说明与例外：

- `auth → user`：登录需读 `app_user`；通过 `user` 模块暴露的 `UserQueryPort`（接口）调用，不直接注入 `UserMapper`。
- `project → user`：项目负责人需校验用户存在，通过 `UserQueryPort`。
- `workitem → project`：需 `project.seq_counter` 自增、状态配置校验、成员角色校验；通过 `ProjectAccessPort`（查询角色）与 `SequencePort`（取号）。
- `stats → workitem`：只读，通过 `WorkItemFactQueryPort` 读取事件与工作项，**不写** workitem 的表；统计写自己的 `fact_state_interval`、`stat_daily`。
- `stats → project`：实时逾期查询需要 `work_item.state_id → workflow_state.category` 的映射。为守住模块边界，只读视图 `v_state_category(state_id, project_id, category)` 由 V5 迁移创建（见数据库设计 §5.16），stats 只查该视图；**不直接 JOIN `workflow_state` 物理表，也不写它**。状态表规模小（每项目数十行），视图无性能代价。
- **禁止反向依赖**：`common` 不得 import 任何业务模块；`user`/`project` 不得 import `workitem`；任何模块不得 import `stats`。
- 强制手段（可执行，不靠自觉）：
  1. Maven 单模块 + ArchUnit 测试 `ModuleDependencyTest`（见 §11）。
  2. 包可见性：模块间只通过 `com.steadtrack.<module>.api`（对外接口/DTO）暴露，`internal` 子包类声明为 package-private 或加 `@Internal` 注解 + ArchUnit 规则禁止跨模块引用 `..internal..`。
  3. code review checklist 一项：新增跨模块 import 必须落在 `api` 包。

### 4.2 包路径树

根包 `com.steadtrack`。每个业务模块统一五层：`api`（对外契约）/ `controller` / `service` / `repository` / `domain` / `dto` / `mapper`（MapStruct）。

```
com.steadtrack
├── SteadTrackApplication.java
├── common
│   ├── api
│   │   ├── ApiResponse.java              # {code,message,data,traceId}
│   │   ├── PageResult.java               # {list,total,page,size}
│   │   └── ErrorCode.java                # 4 位错误码枚举
│   ├── config
│   │   ├── MybatisPlusConfig.java        # 分页插件、乐观锁插件、逻辑删除
│   │   ├── JacksonConfig.java            # JavaTimeModule、时区、Long→String
│   │   ├── OpenApiConfig.java
│   │   ├── SecurityConfig.java
│   │   ├── SchedulingConfig.java         # @EnableScheduling + TaskScheduler 池
│   │   ├── WebMvcConfig.java             # CORS（仅 dev）、TraceIdFilter 注册
│   │   └── AsyncConfig.java
│   ├── security
│   │   ├── JwtProperties.java            # @ConfigurationProperties("steadtrack.jwt")
│   │   ├── JwtTokenProvider.java         # 签发/解析/校验 access token
│   │   ├── TokenRevocationPort.java      # 接口：isRevoked(jti) / epochOf(userId)；由 auth 实现
│   │   ├── JwtAuthenticationFilter.java  # OncePerRequestFilter；依赖 TokenRevocationPort
│   │   ├── SteadTrackPrincipal.java          # record(userId, username, systemAdmin)
│   │   ├── ProjectRole.java              # enum ADMIN/OWNER/MEMBER/VIEWER
│   │   ├── ProjectPermission.java        # enum 动作：VIEW/CREATE_ITEM/EDIT_ANY/EDIT_OWN/DELETE_ITEM/MANAGE_PROJECT/EXPORT
│   │   ├── ProjectRolePort.java          # 接口：roleOf(projectKey,userId) / isItemOwnerOrReporter(...)；由 project 实现
│   │   ├── PermissionService.java        # @Component("perm")；只依赖 ProjectRolePort，不 import project/
│   │   └── CurrentUser.java              # @AuthenticationPrincipal 便捷封装
│   ├── web
│   │   ├── TraceIdFilter.java
│   │   ├── GlobalExceptionHandler.java   # @RestControllerAdvice
│   │   ├── BusinessException.java
│   │   ├── NotFoundException.java
│   │   ├── ConflictException.java        # 携带 currentVersion
│   │   ├── ForbiddenException.java
│   │   └── LockedException.java          # 423
│   ├── mybatis
│   │   ├── BaseEntity.java               # id/createdAt/updatedAt/deletedAt/version
│   │   ├── MetaObjectHandlerImpl.java    # 自动填充 createdAt/updatedAt
│   │   └── typehandler/
│   │       ├── JsonbTypeHandler.java     # labels text[] 或 jsonb
│   │       └── StringArrayTypeHandler.java
│   ├── util
│   │   ├── MonthRange.java               # Asia/Shanghai 月界计算
│   │   ├── CsvWriter.java                # UTF-8 BOM + 转义
│   │   └── Etag.java                     # version ↔ "W/\"3\"" 解析/生成
│   └── audit
│       └── AuditLogger.java
│
├── auth
│   ├── api
│   │   ├── AuthFacade.java
│   │   └── dto/ (LoginRequest, TokenResponse, RefreshRequest)
│   ├── controller
│   │   └── AuthController.java           # /api/v1/auth/login|refresh|logout
│   ├── service
│   │   ├── AuthService.java
│   │   ├── RefreshTokenService.java
│   │   ├── LoginAttemptService.java      # 失败计数 + 锁定
│   │   ├── TokenRotationService.java
│   │   └── AccessTokenRevocationService.java  # 实现 TokenRevocationPort（查黑名单 + token_epoch）
│   ├── repository
│   │   ├── RefreshTokenMapper.java
│   │   ├── LoginAttemptMapper.java
│   │   └── AccessTokenBlacklistMapper.java
│   ├── domain
│   │   ├── RefreshToken.java
│   │   └── LoginAttempt.java
│   └── dto
│       ├── LoginCommand.java
│       └── TokenPair.java
│
├── user
│   ├── api
│   │   ├── UserQueryPort.java            # findById/findByUsername/existsActive
│   │   └── UserSummary.java
│   ├── controller
│   │   ├── UserController.java           # /api/v1/users (管理员)
│   │   └── ProfileController.java        # /api/v1/me
│   ├── service
│   │   ├── UserService.java
│   │   └── ProfileService.java
│   ├── repository
│   │   └── AppUserMapper.java
│   ├── domain
│   │   └── AppUser.java
│   ├── dto
│   │   ├── UserCreateRequest.java
│   │   ├── UserUpdateRequest.java
│   │   ├── UserResponse.java
│   │   └── ProfileUpdateRequest.java
│   └── mapper
│       └── UserMapperStruct.java
│
├── project
│   ├── api
│   │   ├── ProjectAccessPort.java        # roleOf(projectId,userId), requireRole(...), defaultTodoStateId(projectId)
│   │   ├── ProjectQueryPort.java         # activeProjectIds() / allProjectIds()（统计任务用）
│   │   ├── SequencePort.java             # nextSeq(projectId) -> long
│   │   ├── WorkflowStatePort.java        # stateById / validateCategory
│   │   └── ProjectSummary.java
│   ├── controller
│   │   ├── ProjectController.java        # /api/v1/projects
│   │   ├── MemberController.java         # /api/v1/projects/{key}/members
│   │   ├── WorkflowStateController.java  # /api/v1/projects/{key}/states
│   │   └── ProjectArchiveController.java
│   ├── service
│   │   ├── ProjectService.java
│   │   ├── MemberService.java
│   │   ├── WorkflowStateService.java
│   │   └── ProjectAccessService.java     # 实现 ProjectAccessPort 与 common.security.ProjectRolePort，带 60s Caffeine 缓存
│   ├── repository
│   │   ├── ProjectMapper.java            # 含 nextSeq 的 @Update ... RETURNING
│   │   ├── ProjectMemberMapper.java
│   │   └── WorkflowStateMapper.java
│   ├── domain
│   │   ├── Project.java
│   │   ├── ProjectMember.java
│   │   ├── ProjectStatus.java            # ACTIVE / ARCHIVED
│   │   └── WorkflowState.java
│   ├── dto
│   │   ├── ProjectCreateRequest.java
│   │   ├── ProjectUpdateRequest.java
│   │   ├── ProjectResponse.java
│   │   ├── MemberUpsertRequest.java
│   │   ├── StateCreateRequest.java
│   │   └── StateResponse.java
│   └── mapper
│       └── ProjectMapperStruct.java
│
├── workitem
│   ├── api
│   │   ├── WorkItemFactQueryPort.java    # stats 只读入口
│   │   ├── WorkItemSummary.java
│   │   └── ItemEventView.java
│   ├── controller
│   │   ├── WorkItemController.java       # /api/v1/projects/{key}/work-items, /api/v1/work-items/{itemKey}
│   │   ├── WorkItemEventController.java  # /events
│   │   ├── CommentController.java        # /comments
│   │   └── BatchController.java          # /work-items/batch
│   ├── service
│   │   ├── WorkItemService.java          # 查询
│   │   ├── WorkItemCommandService.java   # 创建/更新/状态流转/删除（事务边界在此）
│   │   ├── WorkItemEventService.java     # 追加事件
│   │   ├── WorkItemKeyService.java       # KEY-序号 组装
│   │   ├── CommentService.java
│   │   ├── BatchService.java
│   │   └── ProgressService.java          # 父项子项进度
│   ├── repository
│   │   ├── WorkItemMapper.java
│   │   ├── WorkItemEventMapper.java
│   │   ├── CommentMapper.java
│   │   └── WorkItemQueryRepository.java  # 复杂筛选（XML/注解 SQL）
│   ├── domain
│   │   ├── WorkItem.java
│   │   ├── WorkItemType.java             # REQUIREMENT / BUG / TASK
│   │   ├── ItemPriority.java             # P0..P3
│   │   ├── BugSeverity.java
│   │   ├── WorkItemEvent.java
│   │   └── Comment.java
│   ├── dto
│   │   ├── WorkItemCreateRequest.java
│   │   ├── WorkItemPatchRequest.java     # 所有字段可空，null 表示不改
│   │   ├── WorkItemResponse.java
│   │   ├── WorkItemFilter.java           # 对应 FR-ITEM-09
│   │   ├── BatchRequest.java
│   │   ├── BatchResult.java              # {success:[], failed:[{itemKey,code,message}]}
│   │   ├── CommentCreateRequest.java
│   │   └── EventResponse.java
│   └── mapper
│       └── WorkItemMapperStruct.java
│
└── stats
    ├── api
    │   ├── StatsFacade.java
    │   └── dto/ (MonthlyRow, AnnualRow, CycleRow, OverdueRow)
    ├── controller
    │   ├── StatsController.java          # /api/v1/stats/monthly|annual|overdue
    │   └── ExportController.java         # /api/v1/stats/export
    ├── service
    │   ├── IntervalRebuildService.java   # 重建 fact_state_interval
    │   ├── DailySnapshotService.java     # 重建 stat_daily（upsert）
    │   ├── StatsQueryService.java        # 报表查询
    │   ├── StatsJobScheduler.java        # @Scheduled
    │   └── CsvExportService.java
    ├── repository
    │   ├── FactIntervalMapper.java
    │   ├── StatDailyMapper.java
    │   └── StatsRebuildRepository.java   # 批量 SQL
    ├── domain
    │   ├── FactStateInterval.java
    │   ├── StatDaily.java
    │   └── StateCategory.java            # TODO/DOING/DONE/CANCELED
    └── dto
        ├── MonthlyStatRow.java
        ├── AnnualStatRow.java
        ├── CycleStatRow.java
        └── OverdueStatRow.java
```

### 4.3 模块内分层规则

| 层 | 允许依赖 | 禁止 |
|---|---|---|
| controller | service、dto、common.web | 直接注入 Mapper；写业务分支 |
| service | repository、domain、api（其他模块）、common | 返回 Entity 给 controller（必须转 DTO） |
| repository | domain、common.mybatis | 依赖 service；跨模块表 JOIN（统计模块例外，只读） |
| domain | 无（纯 POJO/枚举） | Spring 注解（除 MyBatis-Plus `@TableName/@Version`） |
| dto | 无 | 携带持久层注解 |

## 5. 关键横切设计

### 5.1 鉴权链（FR-AUTH-01/02/03）

#### 5.1.1 令牌模型

| 项 | access token | refresh token |
|---|---|---|
| 形态 | JWT（HS256，`steadtrack.jwt.secret` 环境变量，≥ 32 字节随机） | 不透明随机串（32 字节 `SecureRandom` → Base64URL，43 字符） |
| 有效期 | 2h | 7d（滑动：每次刷新签发新 token，旧 token 立即吊销） |
| 存放 | 前端内存（Pinia `authStore.accessToken`），不落 localStorage | httpOnly + Secure + SameSite=Strict Cookie，`Path=/api/v1/auth` |
| 服务端状态 | 无状态签名，但**每请求查一次 `access_token_blacklist`（jti 主键点查）并校验 `epoch`**（D-06） | 有状态，存 `refresh_token` 表（存 SHA-256 哈希） |
| 载荷 | `sub`(userId), `usr`(username), `adm`(系统管理员 bool), `epoch`(用户令牌纪元), `iat`, `exp`, `jti`, `typ:"access"` | — |

**为什么 refresh token 用表而不是 Redis（ADR-03）**：

1. 本项目无其他缓存/会话需求，引入 Redis 只为存 token 不划算：多一个有状态组件、多一份备份与监控、单机 compose 复杂度上升。
2. 刷新频率低（每人 2h 一次），QPS 可忽略，PostgreSQL 完全够用。
3. 需要「吊销 + 复用检测 + 审计」：表天然可查、可审计、可随备份恢复；Redis 重启（未开 AOF）会丢失全部会话。
4. 若未来 QPS 上升，`refresh_token(token_hash)` 唯一索引点查 < 1 ms，无瓶颈。

#### 5.1.2 refresh_token 表

```sql
-- V1__baseline.sql 片段
CREATE TABLE refresh_token (
    id            bigserial PRIMARY KEY,
    user_id       bigint      NOT NULL REFERENCES app_user(id),
    token_hash    char(64)    NOT NULL,              -- sha256 hex
    family_id     uuid        NOT NULL,              -- 同一登录链共享，用于复用检测
    issued_at     timestamptz NOT NULL DEFAULT now(),
    expires_at    timestamptz NOT NULL,
    revoked_at    timestamptz,
    replaced_by   bigint      REFERENCES refresh_token(id),
    revoke_reason varchar(32),                       -- LOGOUT / ROTATED / REUSE / ADMIN / PASSWORD_CHANGED
    user_agent    varchar(256),
    ip            inet
);
CREATE UNIQUE INDEX uk_refresh_token_hash ON refresh_token (token_hash);
CREATE INDEX idx_refresh_token_user ON refresh_token (user_id) WHERE revoked_at IS NULL;
CREATE INDEX idx_refresh_token_expires ON refresh_token (expires_at);
```

清理：每日 03:10 `DELETE FROM refresh_token WHERE expires_at < now() - interval '30 days';`（保留 30 天供审计追溯）。

#### 5.1.3 登录流程

```
POST /api/v1/auth/login {username, password}
  1. LoginAttemptService.assertNotLocked(username)
       查 login_attempt：locked_until > now() → 423 LOCKED（body 带 retryAfterSeconds）
  2. UserQueryPort.findByUsername → 不存在 / status != ACTIVE → 401（统一文案，不区分）
  3. BCryptPasswordEncoder.matches
       失败 → LoginAttemptService.onFailure(username)   ← 一条原子 upsert，见下
              返回 401；若该次累加后 locked_until 被置为未来时刻，仍返回 401（第 5 次失败）
              下一次请求起 assertNotLocked 命中 → 423
       成功 → LoginAttemptService.onSuccess(username)（删除该行）
  4. 签发 access JWT（载荷含 `epoch` = 当前 `app_user.token_epoch`）+ refresh 随机串
  5. INSERT refresh_token(hash, family_id = gen_random_uuid(), expires_at = now()+7d)
  6. Set-Cookie: steadtrack_rt=<raw>; HttpOnly; Secure; SameSite=Strict; Path=/api/v1/auth; Max-Age=604800
  7. 响应 {accessToken, expiresIn:7200, user:{...}}   ← refresh 不出现在 body

> access JWT 必须带 `jti`（UUID）与 `epoch`：`jti` 供登出黑名单，`epoch` 供全设备下线（D-06）。
```

`login_attempt` 表（ADR-04）：

```sql
CREATE TABLE login_attempt (
    username_lower varchar(64) PRIMARY KEY,   -- 统一小写，防大小写绕过
    fail_count     smallint    NOT NULL DEFAULT 0,
    locked_until   timestamptz,
    last_failed_at timestamptz NOT NULL DEFAULT now(),
    last_ip        inet
);
-- 原子累加：一次往返完成「读-判-写」，并发登录不会丢计数
-- 语义：锁定期间再失败不累加；锁过期后从 0 重新计数；第 5 次失败时置锁并清零
INSERT INTO login_attempt AS la (username_lower, fail_count, locked_until, last_failed_at, last_ip)
VALUES (#{u}, 1, NULL, now(), #{ip})
ON CONFLICT (username_lower) DO UPDATE
SET fail_count = CASE
        WHEN la.locked_until IS NOT NULL AND la.locked_until > now() THEN la.fail_count   -- 锁定期内不累加
        WHEN la.locked_until IS NOT NULL AND la.locked_until <= now() THEN 1              -- 锁已过期，重新计数
        WHEN la.fail_count + 1 >= 5 THEN 0                                                -- 本次触发锁定，计数清零
        ELSE la.fail_count + 1 END,
    locked_until = CASE
        WHEN la.locked_until IS NOT NULL AND la.locked_until > now() THEN la.locked_until  -- 保持原锁
        WHEN la.locked_until IS NOT NULL AND la.locked_until <= now() THEN NULL            -- 旧锁已过期，先清
        WHEN la.fail_count + 1 >= 5 THEN now() + interval '15 minutes'
        ELSE NULL END,
    last_failed_at = now(),
    last_ip = EXCLUDED.last_ip
RETURNING fail_count, locked_until;
```

> 注意 `ON CONFLICT ... DO UPDATE` 的 `SET` 子句里，右侧引用的 `la.*` 一律是**冲突前的旧行值**（PostgreSQL 语义），因此 `fail_count` 与 `locked_until` 两个 CASE 都基于同一份旧值判断，不会互相污染。这是本 SQL 能保持原子性的关键；不要拆成「先 SELECT 再 UPDATE」。

补充防护（不改变 FR 口径，仅防用户名枚举型 DoS）：额外按 IP 限流，`ip_attempt` 维度阈值 50 次/15 分钟，用同一张表以 `username_lower = '#ip:' || ip` 的命名空间存放，或独立 `login_attempt_ip` 表。**这是建议项，需求未要求，M0 可不做**。

#### 5.1.4 刷新与轮换（含复用检测）

```
POST /api/v1/auth/refresh   （Cookie 携带 steadtrack_rt，无 body）
  1. 取 Cookie → sha256 → 查 refresh_token
  2. 不存在 → 401 AUTH_REFRESH_INVALID（清 Cookie）
  3. revoked_at IS NOT NULL → 复用检测命中：
       UPDATE refresh_token SET revoked_at = now(), revoke_reason = 'REUSE'
        WHERE family_id = :familyId AND revoked_at IS NULL;   -- 吊销整条链
       审计日志 WARN；返回 401
  4. expires_at <= now() → 401（revoke_reason = 'EXPIRED'）
  5. 用户 status != ACTIVE → 401
  6. 轮换（同一事务）：
       INSERT 新 refresh_token(family_id 继承)
       UPDATE 旧行 SET revoked_at = now(), revoke_reason='ROTATED', replaced_by = 新 id
       WHERE id = :oldId AND revoked_at IS NULL;   -- 条件更新，防并发双刷
       若 affected rows = 0 → 说明被并发刷新抢先，返回 401（前端重新登录）
  7. 新 access JWT（重新读取 `app_user.token_epoch` 写入载荷）+ 新 Cookie
```

**并发刷新**：前端 axios 侧用单飞（single-flight）Promise 排队（见 §7.5），正常不会并发；服务端条件更新兜底，保证一个 refresh 只能用一次。

#### 5.1.5 登出与全局吊销

```
POST /api/v1/auth/logout
  1. 读 Cookie → 按 token_hash 更新 revoked_at = now(), reason='LOGOUT'
  2. 读 Authorization 中的 access token → 取 jti/exp →
       INSERT INTO access_token_blacklist (jti, user_id, expires_at, reason)
       VALUES (:jti, :uid, :exp, 'LOGOUT') ON CONFLICT (jti) DO NOTHING
     （评审决策 D-06：access token 立即失效，不再有 2h 窗口）
  3. 清 Cookie（Max-Age=0）
  4. 返回 204
  —— 幂等：重复登出不报错；无 access 头时仅吊销 refresh

需要「全设备下线」时（改密码、管理员停用）：
  UPDATE refresh_token SET revoked_at = now(), revoke_reason='PASSWORD_CHANGED'
   WHERE user_id = :uid AND revoked_at IS NULL;
  UPDATE app_user SET token_epoch = token_epoch + 1 WHERE id = :uid;
  -- 递增 epoch 使所有已签发 access token 失效（无状态 token 无法枚举）
```

access token 无状态，**但登出后立即失效**（评审决策 D-06）：

```sql
CREATE TABLE access_token_blacklist (
    jti        uuid        PRIMARY KEY,
    user_id    bigint      NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz NOT NULL DEFAULT now(),
    reason     varchar(32) NOT NULL DEFAULT 'LOGOUT'
);
CREATE INDEX idx_atb_expires ON access_token_blacklist (expires_at);
CREATE INDEX idx_atb_user    ON access_token_blacklist (user_id);
```

- JWT 载荷必须含 `jti`（UUID）与 `exp`。
- `JwtAuthenticationFilter` 解析通过后查黑名单主键：命中 → 401 `AUTH_TOKEN_REVOKED`。
- 登出：写黑名单 + 吊销 refresh + 清 Cookie。
- 清理：每日 03:20 `DELETE FROM access_token_blacklist WHERE expires_at < now() - interval '1 day';`
- **全设备下线**（改密、管理员停用）：无状态 token 无法枚举，改用 `app_user.token_epoch`。JWT 载荷含 `epoch`，与库值不一致即失效。改密/停用/强制下线时 `UPDATE app_user SET token_epoch = token_epoch + 1 WHERE id = ?`。
- 代价：每请求一次主键点查（< 1 ms）。**不做应用层缓存**——缓存会把「立即失效」退化为「缓存期内仍有效」。
- 若未来 P95 超标（**未验证**，需压测），再评估进程内短 TTL 缓存（≤ 5 s）并明确告知容忍窗口。

#### 5.1.6 Spring Security 过滤链

```java
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    SecurityFilterChain chain(HttpSecurity http, JwtAuthenticationFilter jwtFilter) throws Exception {
        http
          .csrf(csrf -> csrf.disable())                 // 纯 Bearer + SameSite=Strict Cookie，无表单
          .cors(Customizer.withDefaults())
          .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
          .authorizeHttpRequests(auth -> auth
              .requestMatchers("/api/v1/auth/login", "/api/v1/auth/refresh").permitAll()
              .requestMatchers("/actuator/health", "/v3/api-docs/**", "/swagger-ui/**").permitAll()
              .anyRequest().authenticated())
          .exceptionHandling(e -> e
              .authenticationEntryPoint((req, res, ex) ->
                  writeJson(res, 401, ErrorCode.AUTH_UNAUTHENTICATED, req))
              .accessDeniedHandler((req, res, ex) ->
                  writeJson(res, 403, ErrorCode.AUTH_FORBIDDEN, req)))
          .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(12); }
}
```

`JwtAuthenticationFilter` 要点：

- 只解析 `Authorization: Bearer`；解析失败不抛异常，直接放行（由 EntryPoint 返回 401），避免过滤器内异常绕过统一响应。
- 校验 `typ == "access"`，防止 refresh 串被当 access 用。
- 构造 `UsernamePasswordAuthenticationToken(principal, null, List.of(new SimpleGrantedAuthority("ROLE_USER")))`，系统管理员额外 `ROLE_SYS_ADMIN`。
- 每请求做两次点查（评审决策 D-06）：`access_token_blacklist` 按 `jti`（主键）与 `app_user.token_epoch` 按 `id`。命中黑名单或 `epoch` 不一致 → 401 `AUTH_TOKEN_REVOKED`。因此「登出立即失效」与「停用/改密立即生效」都成立，不再有 2h 延迟。
- **模块依赖**：`JwtAuthenticationFilter` 属 `common`，不能直接依赖 `auth`/`user` 的 Mapper。common 声明接口 `TokenRevocationPort`（`boolean isRevoked(UUID jti)`、`int epochOf(long userId)`），由 `auth.AccessTokenRevocationService` 实现；依赖方向仍是 `auth → common`，Spring 运行时注入。ArchUnit 规则允许 common 只依赖自身接口、禁止反向依赖。

### 5.2 权限模型（需求 §5 角色表）

#### 5.2.1 角色到能力的映射

`ProjectRole` 枚举携带能力集，避免散落的 if：

```java
public enum ProjectRole {
    ADMIN(EnumSet.allOf(ProjectPermission.class)),
    OWNER(EnumSet.of(VIEW, CREATE_ITEM, EDIT_ANY, EDIT_OWN, DELETE_ITEM,
                     MANAGE_PROJECT, MANAGE_MEMBER, CONFIG_STATE, EXPORT)),
    MEMBER(EnumSet.of(VIEW, CREATE_ITEM, EDIT_OWN, EXPORT)),
    VIEWER(EnumSet.of(VIEW, EXPORT));

    private final Set<ProjectPermission> permissions;
    public boolean allows(ProjectPermission p) { return permissions.contains(p); }
}
```

系统管理员（`app_user.system_admin = true`）在 `ProjectAccessService` 中短路为 `ADMIN`，且可查看归档项目。

#### 5.2.2 落地方案：`@PreAuthorize` + 自定义 `perm` Bean（ADR-05）

不用 Spring 的 `PermissionEvaluator`，原因：其方法签名 `hasPermission(Authentication, Object target, Object permission)` 中 `target` 需要先解析出领域对象，而多数接口只有路径上的 `projectKey`；且项目角色查询需要 `projectId`，用 `target` 传字符串再二次查库反而绕。改用命名 Bean + SpEL，语义更直接：

```java
@Component("perm")
@RequiredArgsConstructor
public class PermissionService {

    private final ProjectRolePort access;     // 接口在 common.security，实现由 project 模块提供（避免 common → project 反向依赖）

    /** 判断当前用户对 projectKey 是否具备动作权限 */
    public boolean has(String projectKey, ProjectPermission action) {
        SteadTrackPrincipal p = currentPrincipal();
        if (p == null) return false;
        if (p.systemAdmin()) return true;
        ProjectRole role = access.roleOf(projectKey, p.userId());  // 非成员返回 null
        return role != null && role.allows(action);
    }

    /** 编辑「自己的」任务：创建人或负责人 */
    public boolean canEditOwn(String projectKey, long itemId) {
        SteadTrackPrincipal p = currentPrincipal();
        if (p == null) return false;
        if (p.systemAdmin()) return true;
        if (has(projectKey, ProjectPermission.EDIT_ANY)) return true;
        return access.isItemOwnerOrReporter(projectKey, itemId, p.userId());
    }
}
```

Controller 骨架：

```java
@RestController
@RequestMapping("/api/v1/projects/{projectKey}/work-items")
@RequiredArgsConstructor
public class WorkItemController {

    private final WorkItemCommandService commandService;

    @PostMapping
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).CREATE_ITEM)")
    public ApiResponse<WorkItemResponse> create(@PathVariable String projectKey,
                                                @Valid @RequestBody WorkItemCreateRequest req) {
        return ApiResponse.ok(commandService.create(projectKey, req));
    }

    @PatchMapping("/{seq}")
    @PreAuthorize("@perm.has(#projectKey, T(com.steadtrack.common.security.ProjectPermission).VIEW)")
    public ApiResponse<WorkItemResponse> patch(@PathVariable String projectKey,
                                               @PathVariable long seq,
                                               @RequestHeader("If-Match") String ifMatch,
                                               @Valid @RequestBody WorkItemPatchRequest req) {
        // 细粒度「编辑他人任务」在服务层判定，因为需要 item 的 reporter/assignee
        return ApiResponse.ok(commandService.patch(projectKey, seq, Etag.parse(ifMatch), req));
    }
}
```

服务层细粒度判定：

```java
@Service
@RequiredArgsConstructor
public class WorkItemCommandService {

    private final PermissionService perm;
    private final WorkItemMapper itemMapper;

    @Transactional(rollbackFor = Exception.class)
    public WorkItemResponse patch(String projectKey, long seq, long expectedVersion, WorkItemPatchRequest req) {
        // 注意：这里刻意不用 SELECT ... FOR UPDATE。
        // 行锁会把并发写串行化，第二个请求会「等」而不是「拿到 409」，乐观锁语义就失效了。
        WorkItem item = itemMapper.findByKey(projectKey, seq)
                .orElseThrow(() -> new NotFoundException(ErrorCode.ITEM_NOT_FOUND));
        if (!perm.canEditOwn(projectKey, item.getId())) {
            throw new ForbiddenException(ErrorCode.PROJECT_ROLE_INSUFFICIENT);  // 3011
        }
        // ... 乐观锁（UPDATE ... WHERE version = expected）+ 字段更新 + 事件
    }
}
```

> **`FOR UPDATE` 与乐观锁互斥**：一旦在读取时加行锁，并发请求会阻塞等待而不是收到 409，FR-ITEM-02 与 FR-BOARD-01 的「并发冲突回弹」验收就无法成立。只有在「需要读-改-写且必须成功」的场景（如编号自增）才用行锁；工作项编辑一律用版本条件更新。

**双保险原则**：`@PreAuthorize` 只做「项目级粗粒度」拦截（防越权访问他人项目）；「对象级」判定（编辑他人任务、删除他人评论）必须在 service 内做，因为路径参数不含对象归属信息。两者都不可省。

**注意**：`@PreAuthorize` 引用 `#projectKey` 需要编译参数 `-parameters`（`spring-boot-starter-parent` 默认开启，**需在 pom 中显式确认** `maven-compiler-plugin` 的 `<parameters>true</parameters>`）。若关闭，SpEL 解析不到参数名会抛 `IllegalArgumentException`，表现为 500，属易踩坑点。

#### 5.2.3 成员变更的即时生效（FR-PROJ-02）

`ProjectAccessService.roleOf` 加 Caffeine 缓存 `maximumSize=10_000, expireAfterWrite=60s`。移除成员时主动 `cache.invalidate(new Key(projectId, userId))`，同时广播到同进程（单实例，无需跨节点）。60s 上限保证「漏失效」时最长延迟 60s；需求要求「立即失去权限」，主动失效路径覆盖正常流程。

若要求严格即时且零缓存，可去掉缓存：`project_member(project_id, user_id)` 主键点查，单次 < 0.2 ms，每写请求一次可接受。**建议 M0 直接不缓存**，M2 压测后再决定。

### 5.3 乐观锁（FR-ITEM-02）

#### 5.3.1 两层机制与职责划分

| 层 | 机制 | 作用 |
|---|---|---|
| HTTP 协议层 | `If-Match: "3"` / 响应 `ETag: "3"` | 显式契约，可被任何客户端遵守；缺失时可直接 428 |
| 数据库层 | `work_item.version` + `UPDATE ... WHERE id=? AND version=?` | 最终一致性保障，防绕过、防 TOCTOU |
| MyBatis-Plus | `@Version` 注解 + `OptimisticLockerInnerInterceptor` | 自动拼 `version` 条件与自增 |

**关系说明**：`@Version` 只在「先 select 出实体、再 `updateById(entity)`」的路径生效；它自动生成 `SET version = version + 1 WHERE id = ? AND version = ?`，影响行数 0 时 MyBatis-Plus 返回 `0`（不抛异常）。因此：

- **自定义校验（推荐主路径）**：Service 显式比对 `If-Match` 的版本与 DB 当前版本，再执行带条件的 `UPDATE`，影响行数 0 → 抛 `ConflictException`。这能区分「版本不匹配」与「记录不存在/已删」，错误码更精确。
- **`@Version` 作为兜底**：所有 `updateById` 走拦截器，防止有人漏写 version 条件。
- 二者不冲突：显式 SQL 里也带 `AND version = #{expected}`，`@Version` 只在实体更新路径生效。**不允许**混用同一条记录的两套更新语句（一处显式 SQL、一处 `updateById`），Code Review 检查。

#### 5.3.2 ETag 解析

```java
public final class Etag {
    /** 接受 "3" / W/"3" / 3；不合法抛 400 INVALID_IF_MATCH */
    public static long parse(String header) {
        if (header == null || header.isBlank()) throw new BadRequestException(ErrorCode.VALIDATION_IF_MATCH_REQUIRED);
        String v = header.trim();
        if (v.startsWith("W/")) v = v.substring(2);
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
        try {
            long n = Long.parseLong(v);
            if (n < 0) throw new NumberFormatException();
            return n;
        } catch (NumberFormatException e) {
            throw new BadRequestException(ErrorCode.VALIDATION_IF_MATCH_INVALID);
        }
    }

    public static String format(long version) { return "\"" + version + "\""; }
}
```

响应封装：所有返回单个工作项/项目的接口，`ResponseEntity` 或 `@ResponseBody` 后置切面写 `ETag` 头。实现方式二选一，推荐显式：

```java
@GetMapping("/api/v1/work-items/{itemKey}")
public ResponseEntity<ApiResponse<WorkItemResponse>> get(@PathVariable String itemKey) {
    WorkItemResponse r = queryService.getByKey(itemKey);
    return ResponseEntity.ok()
            .eTag(Etag.format(r.version()))     // Spring 会输出 ETag: "3"
            .body(ApiResponse.ok(r));
}
```

#### 5.3.3 更新 SQL 与冲突处理

```java
// WorkItemMapper
@Update("""
    UPDATE work_item
       SET title = #{p.title}, description = #{p.description}, state_id = #{p.stateId},
           priority = #{p.priority}, severity = #{p.severity}, assignee_id = #{p.assigneeId},
           module = #{p.module}, labels = #{p.labels}, estimate_hours = #{p.estimateHours},
           start_date = #{p.startDate}, due_date = #{p.dueDate},
           version = version + 1, updated_at = now()
     WHERE id = #{id} AND version = #{expectedVersion} AND deleted_at IS NULL
    """)
int updateWithVersion(@Param("id") long id, @Param("expectedVersion") long expectedVersion,
                      @Param("p") WorkItemPatchRequest p);
```

```java
int affected = itemMapper.updateWithVersion(item.getId(), expectedVersion, req);
if (affected == 0) {
    WorkItem current = itemMapper.findById(item.getId()).orElseThrow(...);
    throw new ConflictException(ErrorCode.ITEM_VERSION_CONFLICT, current.getVersion());
}
```

**注意**：`@Update` 手写 SQL 不会自动忽略 null 字段。`PATCH` 的部分更新语义需在 Service 侧把 `WorkItemPatchRequest` 的 null 字段用「当前值」填充后再传（merge 语义）；这同时解决了「显式传 null 表示清空」与「未传表示不改」的歧义——本项目采用**未传=不改，传 `null` 不支持清空**（清空用空串/0 表达），需在 API 文档中写明。若确需支持「显式置空」，改用 `JsonNullable` 包装（`org.openapitools.jackson.nullable`），复杂度上升，**本期不做**。

#### 5.3.4 409 响应体

```json
{
  "code": 4003,
  "message": "工作项已被他人修改，请刷新后重试",
  "data": {
    "itemKey": "PAY-123",
    "yourVersion": 3,
    "currentVersion": 5,
    "lastModifiedBy": "张三",
    "lastModifiedAt": "2026-12-06T14:22:31+08:00"
  },
  "traceId": "9f1c0a7e2b3d4c5e"
}
```

HTTP 状态 `409 Conflict`。前端据 `data.currentVersion` 决定：看板回弹 + Toast + 触发该 item 的 query 失效（§7.6）。

### 5.4 统一响应与异常（需求 §8 接口约定）

#### 5.4.1 响应信封

```java
public record ApiResponse<T>(int code, String message, T data, String traceId) {
    public static <T> ApiResponse<T> ok(T data) { return new ApiResponse<>(0, "ok", data, MDC.get("traceId")); }
    public static ApiResponse<Void> ok() { return ok(null); }
}
```

约定：

- 成功 `code = 0`，HTTP 2xx。
- 业务失败 `code` 为 4 位数字（见下表），HTTP 状态与语义一致。
- `traceId` 必填；`data` 在错误时可为 `null` 或错误上下文对象（如 409 的版本信息）。
- 分页 `data` 为 `{list,total,page,size}`（`PageResult<T>`）。
- 不使用 HTTP 200 包所有错误（明确禁止），避免前端与监控误判。

#### 5.4.2 错误码分段表

| 段 | 模块 | 已分配编码 |
|---|---|---|
| 0 | 成功 | `0` |
| 1xxx | 通用 / 校验 / 系统 | `1000` 系统内部错误；`1001` 参数校验失败；`1002` 请求体不可解析；`1003` 资源不存在（通用）；`1004` 方法不允许；`1005` 请求频率过高；`1006` 不支持的内容类型；`1010` 数据库约束冲突（未归类）；`1011` 并发修改冲突（通用） |
| 2xxx | 认证 / 用户 | `2001` 用户名或密码错误；`2002` 账号已停用；`2003` 账号锁定中（423）；`2004` access token 缺失；`2005` access token 无效/过期；`2006` refresh token 无效；`2007` refresh token 已吊销；`2008` refresh token 复用检测命中；`2009` 无权限（通用 403）；`2011` access token 已吊销（黑名单命中或 epoch 过期）；`2010` 用户名已存在；`2020` 用户不存在；`2021` 不能停用自己；`2022` 最后一个系统管理员不可停用 |
| 3xxx | 项目 / 成员 / 状态 | `3001` 项目不存在；`3002` 项目 key 重复（409）；`3003` 项目已归档（只读）；`3004` 项目 key 格式非法；`3010` 非项目成员；`3011` 项目角色不足；`3012` 不能移除项目负责人；`3013` 成员已存在；`3020` 状态不存在；`3021` 状态类别非法；`3022` 项目至少保留一个 done 类别状态；`3023` 状态仍被工作项引用，不可删除；`3024` 状态 category 不可修改 |
| 4xxx | 工作项 / 事件 / 评论 | `4001` 工作项不存在；`4002` 工作项已删除；`4003` 版本冲突（409）；`4004` 缺少 If-Match（428）；`4005` If-Match 格式非法；`4006` 非法状态流转；`4007` 父项类型不合法；`4008` 父子循环引用；`4009` 子项数量超限；`4010` 类型特有字段不匹配（如非 Bug 传 severity / affected_scope / fix_version）；`4020` 评论不存在；`4021` 评论编辑超时（>5 分钟）；`4022` 非评论作者不可编辑；`4030` 批量操作超过 100 条；`4031` 批量操作部分失败（HTTP 200，明细在 data） |
| 5xxx | 统计 / 导出 | `5001` 统计区间非法；`5002` 年份超出范围；`5003` 项目未指定（多项目必填）；`5010` 导出数据量为 0；`5011` 导出超过上限（如 10 万行）；`5012` 导出类型不支持；`5020` 统计重建任务正在运行（409） |
| 6xxx | 预留（P3/P4 集成） | — |

规则：

- 4 位数字，首位表模块，后三位模块内顺序分配；新增码必须在本表登记，禁止复用已废弃码。
- 通用码（1xxx）不得被模块专用语义借用；模块内不得重复定义跨模块含义。
- 前端按 `code` 做特判（仅少数：`2005` 触发刷新、`4003` 回弹、`2003` 展示锁定倒计时），其余只展示 `message`。

#### 5.4.3 全局异常处理骨架

```java
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Object>> handleBusiness(BusinessException ex, HttpServletRequest req) {
        ErrorCode ec = ex.getErrorCode();
        log.warn("biz error code={} path={} traceId={}", ec.code(), req.getRequestURI(), MDC.get("traceId"));
        return ResponseEntity.status(ec.httpStatus())
                .body(new ApiResponse<>(ec.code(), ex.getMessage(), ex.getPayload(), MDC.get("traceId")));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Object>> handleValidation(MethodArgumentNotValidException ex) {
        List<FieldError> errors = ex.getBindingResult().getFieldErrors();
        Map<String, String> detail = errors.stream()
                .collect(Collectors.toMap(FieldError::getField, fe -> Objects.toString(fe.getDefaultMessage(), ""),
                        (a, b) -> a, LinkedHashMap::new));
        return ResponseEntity.badRequest()
                .body(new ApiResponse<>(1001, "参数校验失败", detail, MDC.get("traceId")));
    }

    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Object>> handleDenied(AccessDeniedException ex) {
        return ResponseEntity.status(403).body(new ApiResponse<>(2009, "无权限", null, MDC.get("traceId")));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Object>> handleOther(Exception ex) {
        log.error("unhandled error traceId={}", MDC.get("traceId"), ex);
        return ResponseEntity.status(500).body(new ApiResponse<>(1000, "系统内部错误", null, MDC.get("traceId")));
    }
}
```

**易踩坑**：

- `@PreAuthorize` 抛出的 `AccessDeniedException` 在 Spring Security 6 中可能先被 `ExceptionTranslationFilter` 捕获（过滤器层），不走 `@RestControllerAdvice`。需在 `SecurityConfig` 的 `accessDeniedHandler` 里也写同一份 JSON，二者都要有。
- `@ExceptionHandler(Exception.class)` 会吞掉 `AsyncRequestTimeoutException` 等容器异常，需显式放行（`@ExceptionHandler` 更具体的优先，但 `ErrorResponse` 系列要单独处理）。

### 5.5 事务边界（需求 §10.1 事务规则）

**规则**：改 `work_item` 与写 `work_item_event` 必须在同一事务，且事件写失败整体回滚。

落点：`WorkItemCommandService` 的每个写方法标注 `@Transactional(rollbackFor = Exception.class)`；`WorkItemEventService.append` 用 `REQUIRED` 传播（默认），随外层事务提交/回滚。

```java
@Service
@RequiredArgsConstructor
public class WorkItemCommandService {

    private final WorkItemMapper itemMapper;
    private final WorkItemEventService eventService;
    private final SequencePort sequencePort;
    private final ProjectAccessPort access;

    @Transactional(rollbackFor = Exception.class)
    public WorkItemResponse create(String projectKey, WorkItemCreateRequest req) {
        ProjectRef project = access.requireProject(projectKey);          // 校验存在/未归档
        long seq = sequencePort.nextSeq(project.id());                    // 行锁自增，同事务
        WorkItem item = WorkItemMapperStruct.INSTANCE.toEntity(req);
        item.setProjectId(project.id());
        item.setSeq(seq);
        item.setItemKey(project.key() + "-" + seq);
        item.setVersion(0L);
        // 未指定状态时取项目内「category=todo 且 active」中 sort 最小的状态（FR-ITEM-01 不含 state）。
        // 项目必须至少有 1 个 active 的 todo 状态，否则返回 3021；不要在这里写死状态 id。
        if (item.getStateId() == null) item.setStateId(access.defaultTodoStateId(project.id()));
        itemMapper.insert(item);

        eventService.append(item.getId(), "created", null, item.getItemKey(), currentUserId());
        // 必须同时写初始状态事件：old_value IS NULL 是区间重建判定「初始状态」的唯一依据（§6.4.2）。
        // 只写 created 事件会让重建退回「用当前 state_id 当初始状态」，历史区间被污染。
        eventService.append(item.getId(), "state_id", null, String.valueOf(item.getStateId()), currentUserId());
        return WorkItemMapperStruct.INSTANCE.toResponse(item);
    }

    @Transactional(rollbackFor = Exception.class)
    public WorkItemResponse changeState(String projectKey, long seq, long expectedVersion,
                                        long newStateId, String note) {
        // 与 patch 同理：不加 FOR UPDATE，否则并发会阻塞而非 409
        WorkItem item = itemMapper.findByKey(projectKey, seq)
                .orElseThrow(() -> new NotFoundException(ErrorCode.ITEM_NOT_FOUND));
        if (item.getVersion() != expectedVersion) {
            throw new ConflictException(ErrorCode.ITEM_VERSION_CONFLICT, item.getVersion());
        }
        long oldStateId = item.getStateId();
        if (oldStateId == newStateId) return WorkItemMapperStruct.INSTANCE.toResponse(item);

        int affected = itemMapper.updateState(item.getId(), expectedVersion, newStateId);
        if (affected == 0) throw new ConflictException(ErrorCode.ITEM_VERSION_CONFLICT, null);

        eventService.append(item.getId(), "state_id", String.valueOf(oldStateId),
                            String.valueOf(newStateId), currentUserId());
        // closed_at 的维护也在同事务：done → now()，done → 非 done → null
        itemMapper.syncClosedAt(item.getId());
        return WorkItemMapperStruct.INSTANCE.toResponse(itemMapper.findById(item.getId()).orElseThrow());
    }
}
```

关键点：

- **不要**在 `@Transactional` 方法内调用本类另一个 `@Transactional` 方法（自调用不走代理）；事件写入抽到独立 Bean `WorkItemEventService`，保证代理生效（虽然 `REQUIRED` 下即使不走代理也在同一连接，但显式分离更安全）。
- `closed_at` 由「状态类别」决定：`done → now()`，从 done 离开 → `NULL`。这样统计可直接用 `closed_at` 做粗筛，区间表重建仍以事件为准（`closed_at` 只是冗余加速列）。
- 批量操作 `BatchService`：**每条一个事务**（`REQUIRED` 循环），不整批一个事务。理由：FR-ITEM-08 要求返回成功/失败明细，整批回滚会让「部分成功」语义无法表达。用 `TransactionTemplate` 逐条执行并收集结果：

```java
@Service
@RequiredArgsConstructor
public class BatchService {
    private final TransactionTemplate tx;
    private final WorkItemCommandService command;

    public BatchResult execute(String projectKey, BatchRequest req) {
        if (req.itemKeys().size() > 100) throw new BadRequestException(ErrorCode.BATCH_LIMIT_EXCEEDED);
        List<BatchItemResult> ok = new ArrayList<>(), failed = new ArrayList<>();
        for (String key : req.itemKeys()) {
            try {
                tx.executeWithoutResult(s -> command.applyBatchOne(projectKey, key, req));
                ok.add(new BatchItemResult(key, null, null));
            } catch (BusinessException e) {
                failed.add(new BatchItemResult(key, e.getErrorCode().code(), e.getMessage()));
            }
        }
        return new BatchResult(ok, failed);
    }
}
```

- **批量操作与乐观锁**：`BatchRequest` 不带 `If-Match`（一次最多 100 个 key，逐个传版本不现实）。`applyBatchOne` 在单条事务内「读当前 version → 条件更新 `WHERE version = 刚读到的值`」，即 compare-and-swap：能挡住并发写入造成的丢失更新，但不能阻止「用户在页面上看到的是旧值」——批量操作本身就是「以当前值为准」的语义，页面须提示。批量返回 409 的条目计入 failed 明细。
- 统计重建：见 §6。区间表重建是「单项目一个事务」（`DELETE + INSERT` 原子），日快照是「单日/单段 upsert」，二者分开事务，避免长事务持锁过久；隔离级别 `READ COMMITTED` 足够（见 §6.4.4）。

### 5.6 编号生成 `KEY-序号`（FR-ITEM-01）

#### 5.6.1 方案：`UPDATE ... RETURNING` 行锁自增（ADR-06）

```sql
-- ProjectMapper.nextSeq
UPDATE project
   SET seq_counter = seq_counter + 1,
       updated_at  = now()
 WHERE id = #{projectId}
RETURNING seq_counter;
```

```java
@Select("""
    UPDATE project SET seq_counter = seq_counter + 1, updated_at = now()
     WHERE id = #{projectId}
    RETURNING seq_counter
    """)
long nextSeq(@Param("projectId") long projectId);
```

**为什么不能用 `SELECT seq_counter + 1`**：

- 两个并发事务同时读到 `n`，都写 `n+1`，后提交者覆盖或产生重复编号（取决于是否有唯一索引；无唯一索引则重号，有则报错重试）。
- `SELECT ... FOR UPDATE` + 应用层 +1 可行但多一次往返，且容易在「读后未提交」窗口被误用。
- PostgreSQL 序列（`CREATE SEQUENCE`）：`nextval` 非事务性，回滚会留空洞；且跨项目共享需每项目一个序列（DDL 动态建序列，运维复杂）。需求未要求编号连续无空洞，但空洞会让用户困惑，且序列与项目生命周期绑定麻烦。
- `UPDATE ... RETURNING` 在单条语句内完成「加锁 + 自增 + 返回」，PostgreSQL 对同一行的并发 UPDATE 串行化，天然无重号；且与 `INSERT work_item` 同事务，回滚时 `seq_counter` 也回滚（**注意**：这会导致回滚后编号被复用，属于期望行为，不产生空洞）。

#### 5.6.2 唯一约束兜底

```sql
ALTER TABLE work_item ADD CONSTRAINT uk_work_item_key UNIQUE (project_id, item_key);
-- item_key 全局也可唯一（KEY 全局唯一 → 直接 UNIQUE(item_key)）
CREATE UNIQUE INDEX uk_work_item_item_key ON work_item (item_key);
```

即使应用层出 bug，DB 唯一索引也会拒绝重号，接口返回 `1010`（数据库约束冲突）。**上线前必须用并发测试验证**：100 线程并发创建同一项目工作项，断言 `COUNT(DISTINCT item_key) = 100` 且无异常（Testcontainers，见 §11）。

#### 5.6.3 项目 key 校验

`key` 2–10 位大写字母（FR-PROJ-01）：`^[A-Z]{2,10}$`。创建时 `UNIQUE(key)` 冲突 → `3002`（409）。`item_key` 展示形如 `PAY-123`，其中 `123` 为 `seq_counter` 当前值（从 1 开始）。

### 5.7 软删除（FR-ITEM-07）

#### 5.7.1 MyBatis-Plus 配置

```yaml
mybatis-plus:
  global-config:
    db-config:
      logic-delete-field: deletedAt      # 实体字段名
      logic-delete-value: "now()"        # 注意：MP 默认只支持常量，见下
      logic-not-delete-value: "null"
```

**问题**：MyBatis-Plus 的逻辑删除值默认拼进 SQL 为字面量，`now()` 需要写成 `logic-delete-value: now()` 且 SQL 生成时是否加引号取决于版本（**未验证**）。更稳妥的做法：**不用 MP 的全局逻辑删除**，改为：

- 实体 `WorkItem` 含 `deletedAt` 字段，查询统一在 XML/注解 SQL 里显式 `AND deleted_at IS NULL`（通过 `WorkItemQueryRepository` 集中）。
- 删除用显式 SQL：`UPDATE work_item SET deleted_at = now(), version = version + 1 WHERE id = ? AND deleted_at IS NULL`。
- 优点：删除时间精确、可审计、可与事件写入同事务；缺点：每处查询都要记得加条件 → 用 ArchUnit/自定义 MyBatis 拦截器兜底（见下）。

**折中方案（推荐）**：保留 MP `@TableLogic` 用于「简单 CRUD」（按 id 查、按 id 删），复杂查询用 XML 手写并显式加条件；同时用 MyBatis 拦截器 `SoftDeleteGuardInterceptor` 在 `SELECT` 语句缺少 `deleted_at` 条件且表名在白名单时打 WARN 日志（不阻断，避免误伤 JOIN）。M0 先用显式 SQL，M1 再评估是否引入拦截器。

#### 5.7.2 删除流程

```
DELETE /api/v1/work-items/{itemKey}   (If-Match 可选，删除不强制版本)
  1. 权限：DELETE_ITEM（负责人/管理员）
  2. 事务：
       UPDATE work_item SET deleted_at = now(), version = version + 1
        WHERE id = ? AND deleted_at IS NULL
       INSERT work_item_event(item_id, field='deleted', old_value=null, new_value=null, actor_id, at=now())
       -- 子项处理：不级联删除，子项保留；父项删除后子项 parent_id 置空？→ 保留 parent_id，查询时父项已删则子项视为顶层
  3. 返回 204
```

恢复（管理员）：`UPDATE work_item SET deleted_at = NULL WHERE id = ?` + 事件 `restored`。恢复后区间表需重建（§6.4）。

#### 5.7.3 统计口径：保留删除前历史

- 区间表重建时**不**过滤 `deleted_at`：已删除项仍写入区间，最后一段在 `deleted_at` 闭合（便于审计与「恢复」后复用）。
- 聚合到 `stat_daily` 时按**区间有效终点**截断，而不是整项排除：
  ```
  区间有效终点 = LEAST(COALESCE(fsi.left_at, 'infinity'::timestamptz),
                       COALESCE(wi.deleted_at, 'infinity'::timestamptz))
  ```
  各 CTE 的具体条件见 §6.5.2。
- 口径（评审决策 D-05）：删除发生在 `T` 时刻，则 `T` 之前的历史统计**保持不变**；`T` 之后不再计入未完成、逾期；删除当日及之前已发生的创建与完成仍计入（新增按 `created_at`，完成按 `entered_at`）。
- 与旧版（全量排除）的差别：旧版会让删除动作**改写历史月报**，月报数字随时间变化，不可信；新版保证历史月报一经生成即稳定。
- 恢复（`deleted_at = NULL`）后区间表需重建，历史随之恢复（§6.4）。
- 事件表永不删除（需求 §12 风险应对）。

### 5.8 时区（FR-STAT-07）

#### 5.8.1 三处配置

| 位置 | 配置 | 说明 |
|---|---|---|
| JVM | `-Duser.timezone=Asia/Shanghai`（Dockerfile `JAVA_TOOL_OPTIONS`） | 影响 `LocalDate.now()`、日志时间 |
| JDBC | `spring.datasource.url=jdbc:postgresql://postgres:5432/steadtrack?options=-c%20TimeZone%3DAsia%2FShanghai` 或 `spring.jpa.properties.hibernate.jdbc.time_zone`（MyBatis 无此属性，用连接参数） | 保证 `timestamptz` 读写按上海时区解释 |
| PostgreSQL | `TZ=Asia/Shanghai` 环境变量 + `timezone = 'Asia/Shanghai'`（postgresql.conf 或 `ALTER DATABASE steadtrack SET timezone TO 'Asia/Shanghai'`） | `now()` 显示、`date_trunc` 行为 |
| 应用 | `steadtrack.timezone: Asia/Shanghai`（`@ConfigurationProperties`），`MonthRange` 用它计算 | 业务月界以此为准，不依赖默认时区 |

Dockerfile 片段：

```dockerfile
FROM eclipse-temurin:21-jre-alpine
ENV TZ=Asia/Shanghai \
    JAVA_TOOL_OPTIONS="-Duser.timezone=Asia/Shanghai -XX:MaxRAMPercentage=75"
```

compose 片段：

```yaml
postgres:
  image: postgres:16-alpine
  environment:
    TZ: Asia/Shanghai
    PGTZ: Asia/Shanghai
  command: ["postgres", "-c", "timezone=Asia/Shanghai", "-c", "log_timezone=Asia/Shanghai"]
```

#### 5.8.2 `timestamptz` 处理

- 所有时间列 `timestamptz`（需求 §7 约定）。JDBC 写入用 `OffsetDateTime` / `Instant`，**不用** `LocalDateTime`（会丢失偏移）。
- 实体字段类型：`OffsetDateTime`（MyBatis-Plus 3.5.x 支持；**未验证** 具体 typeHandler 行为，落地时用 Testcontainers 验证读写往返）。
- JSON 序列化：`OffsetDateTime` → ISO-8601 带偏移（`2026-12-06T14:22:31+08:00`）。Jackson 配置 `WRITE_DATES_AS_TIMESTAMPS=false`，并注册 `JavaTimeModule`。

#### 5.8.3 月界计算

```java
public record MonthRange(OffsetDateTime fromInclusive, OffsetDateTime toExclusive) {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    public static MonthRange of(YearMonth ym) {
        return new MonthRange(
            ym.atDay(1).atStartOfDay(ZONE).toOffsetDateTime(),
            ym.plusMonths(1).atDay(1).atStartOfDay(ZONE).toOffsetDateTime());
    }

    /** 2026-12 的 31 天，每天 [d 00:00, d+1 00:00) */
    public static List<MonthRange> daysOf(YearMonth ym) { ... }
}
```

SQL 写法（**不要**在 SQL 里 `AT TIME ZONE` 两次，直接用半开区间走索引）：

```sql
-- 某月完成数（按完成时间归属）
SELECT wi.type, count(*) AS done_cnt
  FROM work_item wi
 WHERE wi.project_id = #{projectId}
   AND wi.deleted_at IS NULL
   AND wi.closed_at >= #{from}      -- 2026-12-01T00:00+08:00
   AND wi.closed_at <  #{to}        -- 2027-01-01T00:00+08:00
   AND EXISTS (SELECT 1 FROM workflow_state s WHERE s.id = wi.state_id AND s.category = 'done')
 GROUP BY wi.type;
```

若必须在 SQL 内按月分组（年度报表 12 个月一次查出）：

```sql
SELECT to_char(date_trunc('month', wi.closed_at AT TIME ZONE 'Asia/Shanghai'), 'YYYY-MM') AS ym,
       wi.type, count(*)
  FROM work_item wi
 WHERE wi.closed_at >= #{yearFrom} AND wi.closed_at < #{yearTo}
   AND wi.deleted_at IS NULL AND wi.project_id = #{projectId}
 GROUP BY 1, 2
 ORDER BY 1, 2;
```

**关键**：`closed_at AT TIME ZONE 'Asia/Shanghai'` 把 `timestamptz` 转成该时区的 `timestamp`（无时区），再 `date_trunc('month')` 得到上海月。这是唯一正确的「按上海月分组」写法；直接 `date_trunc('month', closed_at)` 会按 DB 会话时区（若已设为上海则等价，但依赖会话状态，不可靠）。

**月末 23:30 边界验证**（FR-STAT-07 验收）：构造 `2026-12-31T23:30:00+08:00` 完成的任务，断言归属 `2026-12`，不归属 `2027-01`。测试用 Testcontainers + 显式 `OffsetDateTime` 写入，断言 SQL 分组结果。

### 5.9 审计

- `work_item_event` 即业务审计（谁在何时改了什么）。
- 认证/权限类操作（登录成功/失败、锁定、refresh 复用、登出、token 吊销、成员变更）写应用日志（JSON 格式，含 `traceId`、`userId`、`ip`），保留 90 天（logrotate）。
- 不在本期引入独立 `audit_log` 表（评审决策 D-02）；若合规要求，M3 再加。
- 需求 §9「操作留审计」的落地口径：工作项变更 = `work_item_event`；认证与成员变更 = 结构化应用日志。二者合计覆盖全部写操作，但**不可 SQL 查询认证日志**（需从日志系统检索）。

## 6. 统计子系统设计（FR-STAT-01 ~ 08）

### 6.1 设计原则

1. **事件是唯一事实源**：`work_item_event` 只追加，永不修改；`fact_state_interval`、`stat_daily` 都是派生数据，任何时刻可 `TRUNCATE` 后全量重建（需求 §7 约定）。
2. **报表不扫事件表**：报表查询只读 `stat_daily`（日粒度）与 `fact_state_interval`（周期、中位数），保证 P95 < 1.5 s。
3. **口径版本化**：口径变更时新增 `stat_meta` 行（`calc_version`、生效日期、说明），旧报表可按旧版本重算；页面展示当前 `calc_version` 与口径说明（需求 §12 风险应对）。
4. **全量重建优先**（ADR-08）：5000 项/项目的量级，单项目全量重建实测应在 1 s 内（**未验证**，M2 用真实数据压测）；增量在重开、软删、恢复、跨月场景下极易错，收益不足以抵消风险。

### 6.2 三层数据链路

```
work_item_event (append-only, 事实源)
   │  ① 按 item 排序的状态事件 + workflow_state.category 映射
   ▼
fact_state_interval (连续类别区间，可重建)
   │  ② 按日展开、与自然日求交、聚合
   ▼
stat_daily (日快照，幂等 upsert)
   │  ③ 按月/年汇总
   ▼
/stats/monthly | /stats/annual | /stats/export
```

补充：`work_item.created_at / closed_at / due_date / deleted_at` 是快照型事实，参与「新增数、逾期、周期」计算，但**不替代**事件用于状态区间。

### 6.3 表结构（相对需求 §7 的扩展）

需求 §7 只列核心列，以下为实现所需的完整定义（新增列已在注释标注，不改变需求语义）。

```sql
-- V5__stats_tables.sql
CREATE TABLE fact_state_interval (
    id               bigserial PRIMARY KEY,
    item_id          bigint      NOT NULL,
    project_id       bigint      NOT NULL,
    item_type        varchar(16) NOT NULL,          -- REQUIREMENT/BUG/TASK（冗余，避免每次 join）
    category         varchar(16) NOT NULL,          -- todo/doing/done/canceled
    entered_at       timestamptz NOT NULL,
    left_at          timestamptz,                   -- NULL = 仍在进行
    duration_seconds bigint,                        -- 由重建 SQL 写入；不能用生成列，见下方说明
    is_reopen        boolean     NOT NULL DEFAULT false, -- 该区间由 done→doing 产生（FR-STAT-05 便捷列）
    calc_version     smallint    NOT NULL DEFAULT 1, -- 新增：口径版本
    created_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_fsi_category  CHECK (category IN ('todo','doing','done','canceled')),
    CONSTRAINT ck_fsi_item_type CHECK (item_type IN ('REQUIREMENT','BUG','TASK')),
    CONSTRAINT ck_fsi_span      CHECK (left_at IS NULL OR left_at >= entered_at)
);
CREATE INDEX idx_fsi_item ON fact_state_interval (item_id, entered_at);
CREATE INDEX idx_fsi_proj_time ON fact_state_interval (project_id, entered_at, left_at);
CREATE INDEX idx_fsi_proj_cat ON fact_state_interval (project_id, category, entered_at);
-- 另有：uk_fsi_open (item_id) WHERE left_at IS NULL、ex_fsi_no_overlap 排他约束，见 V5 迁移文件
```

> **为什么 `duration_seconds` 不能用生成列**：`GENERATED ALWAYS AS ... STORED` 要求表达式 immutable，而 `COALESCE(left_at, now())` 中的 `now()` 是 stable 而非 immutable，PostgreSQL 会直接拒绝建表（`ERROR: generation expression is not immutable`）。因此 `duration_seconds` 是普通列，在重建 `INSERT ... SELECT` 中一次性求值写入（§6.4.3）；进行中区间的实时时长在查询侧用 `now() - entered_at` 现算。**不要改成生成列。**

```sql
CREATE TABLE stat_daily (
    stat_date        date        NOT NULL,
    project_id       bigint      NOT NULL,
    item_type        varchar(16) NOT NULL,
    open_cnt         int         NOT NULL DEFAULT 0,   -- 日终未完成数（todo+doing）
    new_cnt          int         NOT NULL DEFAULT 0,
    done_cnt         int         NOT NULL DEFAULT 0,   -- 当日进入 done 的次数（重开再完成计多次）
    done_item_cnt    int         NOT NULL DEFAULT 0,   -- 当日完成去重项数（D-03；仅单日可用，不可跨日相加）
    reopen_cnt       int         NOT NULL DEFAULT 0,
    canceled_cnt     int         NOT NULL DEFAULT 0,   -- 当日进入 canceled 的次数
    avg_cycle_hours  numeric(10,2),                    -- 当日完成项的平均周期（展示用）
    cycle_sum_hours  numeric(14,2) NOT NULL DEFAULT 0, -- 新增：供区间平均，非中位数
    cycle_cnt        int         NOT NULL DEFAULT 0,   -- 新增
    median_cycle_hours numeric(10,2),                  -- 当日完成项周期中位数（仅单日；月度中位数须现算）
    overdue_cnt      int         NOT NULL DEFAULT 0,   -- 新增：日终逾期数（快照）
    calc_version     smallint    NOT NULL DEFAULT 1,
    created_at       timestamptz NOT NULL DEFAULT now(),
    updated_at       timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (stat_date, project_id, item_type)
);
CREATE INDEX idx_stat_daily_proj_date ON stat_daily (project_id, stat_date);
```

> `avg_cycle_hours` 不能支撑 FR-STAT-04 的**中位数**（中位数不可由日聚合再聚合）。FR-STAT-04 由 `fact_state_interval` 实时算（§6.8），`avg_cycle_hours` 仅用于趋势图。此点必须在报表页口径说明中写明，避免把「日均值」误当「中位数」。

### 6.4 区间表重建算法

#### 6.4.1 语义定义

- 一个区间 = 工作项处于**同一状态类别**的连续时间段，半开区间 `[entered_at, left_at)`。
- 类别相同但状态 id 不同的相邻事件（如 `todo:待评估 → todo:待排期`）**合并**为一个区间（统计只关心 4 类）。
- 重开 `done → doing`：产生两个独立的 `done` 区间，前一个 `left_at = 重开时刻`，后一个 `entered_at = 再次完成时刻`。FR-STAT-05 要求两个 done 区间各计一次，天然满足。
- 删除：最后一个区间在 `deleted_at` 闭合。**恢复（本期限制）**：`work_item.deleted_at` 是单值，恢复后置 NULL，重建 SQL 无法表达「删除期间的空档」，会把删除到恢复之间算作原状态持续。本期按此实现并在页面标注；M1 用 `deleted`/`restored` 事件对区间做二次切分（见 §12.2 风险）。
- 进行中的区间 `left_at = NULL`。

#### 6.4.2 前置条件：创建时必须写初始状态事件

为了让重建只依赖事件，创建接口在同一事务写：

```sql
INSERT INTO work_item_event (item_id, field, old_value, new_value, actor_id, at)
VALUES (?, 'state_id', NULL, ?::text, ?, now());
```

`old_value IS NULL` 表示「初始状态」。若历史数据缺失该事件，重建 SQL 用 `work_item.state_id + created_at` 兜底（见 §6.4.3 的 `seed` CTE）。

#### 6.4.3 纯 SQL 重建（推荐，集合式）

按项目重建，一条 `INSERT ... SELECT` 完成。核心是 gaps-and-islands：

```sql
-- StatsRebuildRepository.rebuildIntervals(projectId)
WITH seed AS (
    -- 初始状态：优先取 old_value IS NULL 的初始事件；
    -- 缺失则用「最早一条状态事件的 old_value」回推；再缺失才用当前状态兜底（仅限脏数据）
    SELECT wi.id AS item_id, wi.project_id, wi.type,
           COALESCE(
             (SELECT MIN(e.at) FROM work_item_event e
               WHERE e.item_id = wi.id AND e.field = 'state_id' AND e.old_value IS NULL),
             wi.created_at) AS at,
           COALESCE(
             (SELECT (e.new_value)::bigint FROM work_item_event e
               WHERE e.item_id = wi.id AND e.field = 'state_id' AND e.old_value IS NULL
               ORDER BY e.at, e.id LIMIT 1),
             (SELECT (e.old_value)::bigint FROM work_item_event e
               WHERE e.item_id = wi.id AND e.field = 'state_id' AND e.old_value IS NOT NULL
               ORDER BY e.at, e.id LIMIT 1),
             wi.state_id) AS state_id,
           0::bigint AS ord                       -- 稳定排序用：seed 排最前
      FROM work_item wi
     WHERE wi.project_id = #{projectId}
),
events AS (
    SELECT s.item_id, s.project_id, s.type, s.at, s.state_id, s.ord FROM seed s
    UNION ALL
    SELECT e.item_id, wi.project_id, wi.type, e.at, (e.new_value)::bigint, e.id
      FROM work_item_event e
      JOIN work_item wi ON wi.id = e.item_id
     WHERE e.field = 'state_id' AND e.old_value IS NOT NULL
       AND wi.project_id = #{projectId}
),
categorized AS (
    SELECT ev.item_id, ev.project_id, ev.type, ev.at, ev.ord, ws.category
      FROM events ev
      JOIN workflow_state ws ON ws.id = ev.state_id
),
marked AS (
    SELECT c.*,
           CASE WHEN c.category IS DISTINCT FROM
                     LAG(c.category) OVER (PARTITION BY c.item_id ORDER BY c.at, c.ord)
                THEN 1 ELSE 0 END AS is_new_island
      FROM categorized c
),
islands AS (
    SELECT m.*,
           SUM(m.is_new_island) OVER (PARTITION BY m.item_id ORDER BY m.at, m.ord
                                      ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS island_no
      FROM marked m
),
agg AS (
    SELECT item_id, project_id, type, category,
           MIN(at) AS entered_at,
           MIN(island_no) AS island_no,
           LEAD(MIN(at)) OVER (PARTITION BY item_id ORDER BY MIN(at), MIN(island_no)) AS next_entered_at
      FROM islands
     GROUP BY item_id, project_id, type, category, island_no
),
agg2 AS (
    SELECT a.*,
           LAG(a.category) OVER (PARTITION BY a.item_id ORDER BY a.entered_at, a.island_no) AS prev_category
      FROM agg a
)
INSERT INTO fact_state_interval
      (item_id, project_id, item_type, category, entered_at, left_at, duration_seconds,
       is_reopen, calc_version)
SELECT a.item_id, a.project_id, a.type, a.category, a.entered_at,
       COALESCE(a.next_entered_at,
                CASE WHEN w.deleted_at IS NOT NULL THEN w.deleted_at END) AS left_at,
       EXTRACT(EPOCH FROM (
           COALESCE(a.next_entered_at,
                    CASE WHEN w.deleted_at IS NOT NULL THEN w.deleted_at END,
                    now()) - a.entered_at))::bigint,
       COALESCE(a.prev_category = 'done' AND a.category IN ('todo','doing'), false) AS is_reopen,  -- 首区间 prev 为 NULL，须 COALESCE
       #{calcVersion}
  FROM agg2 a
  JOIN work_item w ON w.id = a.item_id;
```

> `ORDER BY c.at, c.ord` 的 `ord` 是稳定排序的第二键：`work_item_event.id` 单调递增，同一微秒内两条事件也不会并列；否则窗口函数在并列行上的顺序不确定，会产生错误区间。这是纯 SQL 重建最容易出错的地方。

说明与边界：

| 场景 | 处理 | 验证点 |
|---|---|---|
| 重开 done→doing | `category` 变化 → 新 island；两个 done 区间 | FR-STAT-05：两个 done 区间各计一次 |
| 同类别换状态 | `category` 不变 → 同一 island，合并 | 不产生碎片区间 |
| 跨月 | 区间**不物理拆分**，报表按日/月用 `[from,to)` 求交（§6.6） | 月末 23:30 归属正确（FR-STAT-07） |
| 软删除 | 最后区间在 `deleted_at` 闭合；聚合按区间有效终点截断（D-05） | 删除前历史保留；删除后不计未完成/逾期 |
| 恢复 | `deleted_at = NULL` → 最后区间重新开放；**删除期间会被计入原状态**（本期已知限制，§12.2） | 恢复后统计回归；跨删除期数字偏高 |
| 事件乱序（同微秒） | 窗口排序必须 `ORDER BY at, ord`（`ord = work_item_event.id`），否则并列行顺序不确定 | 同一微秒内两次流转不丢 |
| 进行中 | `left_at = NULL` | open_cnt 计算依赖 |

> 物理拆分跨月区间的方案（每跨一个月就切一行）被否决：行数膨胀 2–12 倍、重建复杂度上升，而按日求交的 SQL 同样准确且可走索引。若未来需要「每月区间明细」报表，用视图 `v_state_interval_month` 做 `generate_series` 拆分即可，不落表。

#### 6.4.4 重建的执行方式

```java
@Service
@RequiredArgsConstructor
public class IntervalRebuildService {

    private final StatsRebuildRepository repo;
    private final TransactionTemplate tx;

    /** 单项目全量重建：删旧 + 插新，同一事务 */
    public int rebuildProject(long projectId, int calcVersion) {
        return tx.execute(status -> {
            repo.deleteIntervals(projectId);
            return repo.rebuildIntervals(projectId, calcVersion);
        });
    }
}
```

- 事务隔离级别 `READ COMMITTED` 足够：重建只读 `work_item`/`work_item_event`/`workflow_state`，写入新表；`DELETE + INSERT` 在同一事务，读方（报表）看到的是旧数据或新数据，不会看到空表（MVCC）。
- 大批量项目（> 50 万行）时用 `COPY` 或分批；本项目规模不需要。
- 每次重建写 `stat_rebuild_log(project_id, started_at, finished_at, interval_rows, status, calc_version)` 便于排障。

### 6.5 日快照重建（stat_daily 幂等 upsert）

#### 6.5.1 幂等策略

两种，按场景选用：

| 场景 | 策略 | 幂等性 |
|---|---|---|
| 全量重建（夜间） | `DELETE FROM stat_daily WHERE project_id=? AND stat_date BETWEEN ? AND ?` 后整段 `INSERT` | 天然幂等：同输入必得同输出 |
| 单日重算（手动修复/当日刷新） | `INSERT ... ON CONFLICT (stat_date, project_id, item_type) DO UPDATE SET ...` | 幂等：重复执行结果一致 |

需求明确要求 upsert，故单日与增量路径统一用 upsert：

```sql
INSERT INTO stat_daily
      (stat_date, project_id, item_type, open_cnt, new_cnt, done_cnt, done_item_cnt, reopen_cnt,
       canceled_cnt, cycle_sum_hours, cycle_cnt, avg_cycle_hours, median_cycle_hours,
       overdue_cnt, calc_version, updated_at)
VALUES (#{statDate}, #{projectId}, #{itemType}, #{openCnt}, #{newCnt}, #{doneCnt}, #{doneItemCnt}, #{reopenCnt},
        #{canceledCnt},
        #{cycleSumHours}, #{cycleCnt},
        CASE WHEN #{cycleCnt} = 0 THEN NULL
             ELSE ROUND(#{cycleSumHours} / #{cycleCnt}, 2) END,
        #{medianCycleHours},
        #{overdueCnt}, #{calcVersion}, now())
ON CONFLICT (stat_date, project_id, item_type) DO UPDATE
   SET open_cnt        = EXCLUDED.open_cnt,
       new_cnt         = EXCLUDED.new_cnt,
       done_cnt        = EXCLUDED.done_cnt,
       done_item_cnt   = EXCLUDED.done_item_cnt,
       reopen_cnt      = EXCLUDED.reopen_cnt,
       canceled_cnt    = EXCLUDED.canceled_cnt,
       cycle_sum_hours = EXCLUDED.cycle_sum_hours,
       cycle_cnt       = EXCLUDED.cycle_cnt,
       avg_cycle_hours = EXCLUDED.avg_cycle_hours,
       median_cycle_hours = EXCLUDED.median_cycle_hours,
       overdue_cnt     = EXCLUDED.overdue_cnt,
       calc_version    = EXCLUDED.calc_version,
       updated_at      = now();
```

> `done_item_cnt` 只写当日去重值，**不得**在月度汇总里相加（ADR-14）。`median_cycle_hours` 同理，月度中位数必须从区间表现算。

> 注意 `ON CONFLICT` 依赖主键 `(stat_date, project_id, item_type)`；若后续按 `project_id` 分区，主键需含分区键（已是）。upsert 的并发安全由 PostgreSQL 保证（冲突时行锁），两个重建任务并发也不会写出重复行——但仍需 advisory lock 防重复劳动。

#### 6.5.2 按日聚合 SQL（核心）

一次生成某项目某日期区间的全部行。用 `generate_series` 生成日桶，与区间求交：

```sql
-- 参数：projectId, fromDate, toDate（含）, calcVersion
-- 软删除口径（评审决策 D-05）：区间有效终点 = LEAST(left_at, deleted_at)
--   * 删除之前的统计保持不变；删除之后不计未完成/逾期；已发生的创建与完成保留。
--   * 因此不能写 wi.deleted_at IS NULL，必须按「有效终点是否覆盖该日」判断。
WITH bounds AS (
    SELECT d::date AS stat_date,
           (d::timestamp AT TIME ZONE 'Asia/Shanghai')                AS day_start,
           ((d + interval '1 day')::timestamp AT TIME ZONE 'Asia/Shanghai') AS day_end
      FROM generate_series(#{fromDate}::date, #{toDate}::date, interval '1 day') AS d
),
open_cnt AS (   -- 日终仍处于 todo/doing 的项数（按类别，不按具体状态）
    -- 半开区间语义：日终时刻 = day_end（次日 00:00），left_at = day_end 视为已关闭
    SELECT b.stat_date, fsi.item_type, count(DISTINCT fsi.item_id) AS cnt
      FROM bounds b
      JOIN fact_state_interval fsi
        ON fsi.project_id = #{projectId}
       AND fsi.category IN ('todo','doing')
       AND fsi.entered_at <  b.day_end
       AND LEAST(COALESCE(fsi.left_at, 'infinity'::timestamptz),
                 COALESCE((SELECT wi.deleted_at FROM work_item wi WHERE wi.id = fsi.item_id),
                          'infinity'::timestamptz)) >= b.day_end
     GROUP BY b.stat_date, fsi.item_type
),
new_cnt AS (    -- 新增：按创建日计；删除不改写创建日的数字（D-05）
    SELECT b.stat_date, wi.type AS item_type, count(*) AS cnt
      FROM bounds b
      JOIN work_item wi
        ON wi.project_id = #{projectId}
       AND wi.created_at >= b.day_start
       AND wi.created_at <  b.day_end
     GROUP BY b.stat_date, wi.type
),
done_cnt AS (   -- 当日进入 done 的次数（重开再完成各计一次）
    SELECT b.stat_date, fsi.item_type,
           count(*) AS cnt,
           count(DISTINCT fsi.item_id) AS item_cnt,          -- D-03 完成率分子
           sum(EXTRACT(EPOCH FROM (fsi.entered_at - wi.created_at)) / 3600.0) AS sum_hours,
           percentile_cont(0.5) WITHIN GROUP (               -- 当日中位数（仅单日指标）
               ORDER BY EXTRACT(EPOCH FROM (fsi.entered_at - wi.created_at)) / 3600.0) AS median_hours
      FROM bounds b
      JOIN fact_state_interval fsi
        ON fsi.project_id = #{projectId}
       AND fsi.category = 'done'
       AND fsi.entered_at >= b.day_start
       AND fsi.entered_at <  b.day_end
      JOIN work_item wi ON wi.id = fsi.item_id
     WHERE wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at   -- 删除后不会再有新完成
     GROUP BY b.stat_date, fsi.item_type
),
canceled_cnt AS ( -- 当日进入 canceled 的次数
    SELECT b.stat_date, fsi.item_type, count(*) AS cnt
      FROM bounds b
      JOIN fact_state_interval fsi
        ON fsi.project_id = #{projectId}
       AND fsi.category = 'canceled'
       AND fsi.entered_at >= b.day_start
       AND fsi.entered_at <  b.day_end
      JOIN work_item wi ON wi.id = fsi.item_id
     WHERE wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at
     GROUP BY b.stat_date, fsi.item_type
),
reopen_cnt AS ( -- done 区间在当日闭合，且下一个区间类别为 todo/doing
    SELECT b.stat_date, fsi.item_type, count(*) AS cnt
      FROM bounds b
      JOIN fact_state_interval fsi
        ON fsi.project_id = #{projectId}
       AND fsi.category = 'done'
       AND fsi.left_at >= b.day_start
       AND fsi.left_at <  b.day_end
      JOIN work_item wi ON wi.id = fsi.item_id
     WHERE (wi.deleted_at IS NULL OR fsi.left_at < wi.deleted_at)
       AND EXISTS (
         SELECT 1 FROM fact_state_interval nxt
          WHERE nxt.item_id = fsi.item_id
            AND nxt.entered_at = fsi.left_at
            AND nxt.category IN ('todo','doing'))
     GROUP BY b.stat_date, fsi.item_type
),
overdue_cnt AS ( -- 日终未完成且 due_date < 当日
    SELECT b.stat_date, wi.type AS item_type, count(*) AS cnt
      FROM bounds b
      JOIN work_item wi
        ON wi.project_id = #{projectId}
       AND wi.due_date IS NOT NULL
       AND wi.due_date < b.stat_date
       AND (wi.deleted_at IS NULL OR wi.deleted_at >= b.day_end)      -- D-05
       AND NOT EXISTS (
           SELECT 1 FROM fact_state_interval fsi
            WHERE fsi.item_id = wi.id
              AND fsi.category IN ('done','canceled')
              AND fsi.entered_at <  b.day_end
              AND (fsi.left_at IS NULL OR fsi.left_at >= b.day_end))
     GROUP BY b.stat_date, wi.type
)
SELECT b.stat_date, t.item_type,
       COALESCE(o.cnt,0), COALESCE(n.cnt,0), COALESCE(d.cnt,0), COALESCE(d.item_cnt,0),
       COALESCE(r.cnt,0), COALESCE(d.sum_hours,0), COALESCE(d.cnt,0),
       COALESCE(d.median_hours, NULL), COALESCE(ov.cnt,0), COALESCE(ca.cnt,0)
  FROM bounds b
  CROSS JOIN (VALUES ('REQUIREMENT'),('BUG'),('TASK')) AS t(item_type)
  LEFT JOIN open_cnt o    ON o.stat_date = b.stat_date    AND o.item_type = t.item_type
  LEFT JOIN new_cnt n     ON n.stat_date = b.stat_date    AND n.item_type = t.item_type
  LEFT JOIN done_cnt d    ON d.stat_date = b.stat_date    AND d.item_type = t.item_type
  LEFT JOIN reopen_cnt r  ON r.stat_date = b.stat_date    AND r.item_type = t.item_type
  LEFT JOIN overdue_cnt ov ON ov.stat_date = b.stat_date  AND ov.item_type = t.item_type
  LEFT JOIN canceled_cnt ca ON ca.stat_date = b.stat_date AND ca.item_type = t.item_type;
```

**注意 `new_cnt` 不再过滤 `deleted_at`**（D-05）：删除发生在 2 月，不改变 1 月的新增数。

`open_cnt` 用相关子查询取 `deleted_at` 会让计划器在区间数较大时变慢。若实测慢，把 `deleted_at` 冗余进 `fact_state_interval`（重建时写入 `deleted_at` 快照），或先 `LEFT JOIN work_item` 再判断——**M2 压测后择一**。

**性能要点**：

- `idx_fsi_proj_time (project_id, entered_at, left_at)` 支撑区间与日桶的求交；5000 项 × 平均 6 个区间 = 3 万行，全年 365 天 × 3 类型 ≈ 110 万组合，但 JOIN 后只保留有数据的行。实测应在数百毫秒级（**未验证**，M2 压测）。
- 若年度全量重建慢，按项目分片 + 每 31 天一段分批 upsert，避免单条 SQL 过长。
- 逾期查询依赖 `work_item(project_id, due_date) WHERE deleted_at IS NULL` 部分索引（§8.3 索引清单）。
- **时间点定义必须统一**：`day_start = 当日 00:00+08`，`day_end = 次日 00:00+08`（半开）。判定「某时刻 t 是否在区间内」一律 `entered_at <= t AND (left_at IS NULL OR left_at > t)`；判定「日终仍处于某状态」把 t 换成 `day_end` 后**取反边界**（`entered_at < day_end AND left_at >= day_end`），因为 `left_at = day_end` 表示恰在日终关闭，日终快照不应计入。这两套写法容易混，落地时抽成 SQL 片段常量或视图，禁止各写各的。

### 6.6 跨月与月界

- 区间不拆月，月报通过 `[monthStart, nextMonthStart)` 与区间求交。例：一个 `doing` 区间从 2026-11-28 到 2026-12-03，则 11 月与 12 月的 `open_cnt` 各自在对应日桶被计入，无需拆分。
- 月报的「期初未完成」= 上月最后一天日终的 `open_cnt`（直接查 `stat_daily`），不做额外计算。
- 月界计算只在 Java 侧做一次（§5.8.3），SQL 只接收 `timestamptz` 参数，避免 `AT TIME ZONE` 散落各处。
- 年度报表的 12 个月求和必须等于年度值：二者都从 `stat_daily` 汇总（年度 = `sum(monthly)`），从构造上保证（FR-STAT-02 验收）。

### 6.7 夜间任务

```java
@Component
@RequiredArgsConstructor
@Slf4j
public class StatsJobScheduler {

    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final StatsRebuildRepository repo;
    private final IntervalRebuildService intervalService;
    private final DailySnapshotService dailyService;
    private final ProjectQueryPort projectQuery;
    private final DataSource dataSource;              // 用于取固定连接持锁

    /** 每日 02:30 Asia/Shanghai 全量重建（仅 ACTIVE 项目，评审决策 D-07） */
    @Scheduled(cron = "0 30 2 * * *", zone = "Asia/Shanghai")
    public void nightlyFullRebuild() {
        try (Connection conn = dataSource.getConnection()) {
            if (!repo.tryAdvisoryLock(conn, "steadtrack:stats:rebuild")) {
                log.warn("stats rebuild skipped: another run in progress");
                return;
            }
            try {
                YearMonth to = YearMonth.now(SHANGHAI);
                YearMonth from = to.minusMonths(rebuildMonths);
                for (long projectId : projectQuery.activeProjectIds()) {   // D-07：仅 ACTIVE
                    long t0 = System.nanoTime();
                    try {
                        int rows = intervalService.rebuildProject(projectId, CALC_VERSION);  // 独立事务
                        dailyService.rebuildRange(projectId, from, to);                      // 独立事务
                        repo.logRebuild(projectId, rows, System.nanoTime() - t0, "OK");
                    } catch (Exception e) {
                        log.error("stats rebuild failed projectId={}", projectId, e);         // 继续下一个项目
                        repo.logRebuild(projectId, 0, System.nanoTime() - t0, "FAILED");
                    }
                }
            } finally {
                repo.advisoryUnlock(conn, "steadtrack:stats:rebuild");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("stats rebuild cannot acquire connection", e);
        }
    }

    /** 每小时 :05 刷新当日快照，供看板/报表当日数据。
     *  注意：stat_daily 的聚合读取 fact_state_interval，而区间表只在夜间重建；
     *  若只 upsert 当日快照，当天状态变更不会出现在区间里（读到的是昨天的状态）。
     *  因此必须「先重建区间，再算当日快照」。
     *  规模：5000 项 × 平均 6 区间 = 3 万行，单项目重建 < 1 s（未验证，M2 压测）；
     *  10 个项目每小时约 10 s，可接受。若增长到不可接受，改为「只重建当日有事件的 item」。 */
    @Scheduled(cron = "0 5 * * * *", zone = "Asia/Shanghai")
    public void refreshToday() {
        try (Connection conn = dataSource.getConnection()) {
            if (!repo.tryAdvisoryLock(conn, "steadtrack:stats:rebuild")) {
                log.warn("hourly refresh skipped: nightly rebuild in progress");
                return;
            }
            try {
                LocalDate today = LocalDate.now(SHANGHAI);
                for (long projectId : projectQuery.activeProjectIds()) {   // D-07：仅 ACTIVE
                    intervalService.rebuildProject(projectId, CALC_VERSION);  // 先修区间
                    dailyService.upsertDay(projectId, today);                 // 再算当日
                }
            } finally {
                repo.advisoryUnlock(conn, "steadtrack:stats:rebuild");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("hourly refresh cannot acquire connection", e);
        }
    }
}
```

**advisory lock 与事务/连接池的坑（必须按此实现）**：

- `pg_try_advisory_lock()` 是**会话级**锁，绑定在具体连接上；MyBatis + HikariCP 下，`SELECT pg_try_advisory_lock(...)` 与后续 `SELECT pg_advisory_unlock(...)` 若不在同一连接上执行，会出现「加锁成功、解锁无效」或解锁报错（锁泄漏，后续任务永远拿不到）。
- 两种正确做法，二选一：
  1. **事务级锁** `pg_try_advisory_xact_lock(key)`：事务结束自动释放。适合「整个重建是一个事务」。但本项目要求「单项目失败不中断其他项目」，与「一个大事务」冲突，故不采用。
  2. **会话级锁 + 固定连接**：用 `DataSource.getConnection()` 手动取一条连接，全程用它执行 `pg_try_advisory_lock` / 业务 SQL / `pg_advisory_unlock`，`finally` 中 `connection.close()` 归还。适合「多事务、逐项目提交」。**本项目采用此方案**（上面代码即此写法）。
- 注意：业务 SQL 仍走 MyBatis 的连接池（不同连接），这没问题——advisory lock 只要求「加锁与解锁同一连接」，不要求业务 SQL 也在该连接上。锁的语义是「全局互斥」，不是「行锁」。

- 手动触发接口 `POST /api/v1/admin/stats/rebuild` 复用同一把锁：拿不到 → `5020`（409）。

任务步骤（夜间全量）：

1. 固定连接上 `pg_try_advisory_lock(hashtext('steadtrack:stats:rebuild'))`，拿不到直接退出（防重叠）。
2. 遍历项目，**过滤归档**（评审决策 D-07）：`WHERE status = 'ACTIVE' AND deleted_at IS NULL`。归档项目在归档时已做最终重建，之后冻结。
3. 每项目：`DELETE fact_state_interval WHERE project_id=?` → 执行 §6.4.3 的 `INSERT ... SELECT`（同一事务）。
4. 每项目：重算「最早工作项创建月 ~ 当前月」的 `stat_daily`（默认回溯 24 个月，可配置 `steadtrack.stats.rebuild-months`）。
5. 写 `stat_rebuild_log`；失败记录 `status=FAILED` + 异常摘要，不中断其他项目（逐项目 try/catch）。
6. `finally` 中释放 advisory lock（同一连接）。
7. 结束后 `ANALYZE fact_state_interval, stat_daily;`（可选，帮助计划器）。

并发保护：`@Scheduled` 在单实例下不会重叠（默认单线程调度器），但仍加 advisory lock，防止「手动触发重建」与「定时任务」撞车；手动接口 `POST /api/v1/admin/stats/rebuild` 返回 `5020`（409）若已在运行。

超时：重建事务内 `SET LOCAL statement_timeout = '10min'`；超过则该项目回滚，记录 FAILED，其余项目继续。

### 6.8 各指标口径与 SQL（FR-STAT-01 ~ 08）

> 口径已按《评审决策记录》（2026-12-06）冻结，对应 `calc_version = 1`。任何变更须递增 `calc_version` 并写进 `stat_meta`。

#### FR-STAT-01 月度完成数（按类型，按完成时间归月）

口径：`stat_daily.done_cnt` 按月求和；完成时间 = 进入 `done` 类别的时刻；重开再完成计两次（与 FR-STAT-05 一致）。

```sql
SELECT to_char(stat_date, 'YYYY-MM') AS ym, item_type, sum(done_cnt) AS done_cnt
  FROM stat_daily
 WHERE project_id = #{projectId}
   AND stat_date >= #{from} AND stat_date < #{to}
 GROUP BY 1, 2 ORDER BY 1, 2;
```

跨月任务只计入完成月（因为 `done_cnt` 按 `entered_at` 落桶），不计入创建月。FR-STAT-01 验收点。

#### FR-STAT-02 年度完成数（可按项目下钻）

```sql
-- 年度 = 12 个月之和，从同一张表汇总，天然一致
SELECT item_type, sum(done_cnt) AS done_cnt
  FROM stat_daily
 WHERE stat_date >= make_date(#{year},1,1) AND stat_date < make_date(#{year}+1,1,1)
   AND (#{projectId} IS NULL OR project_id = #{projectId})
 GROUP BY item_type;
```

下钻 = 同一 SQL 加 `project_id` 条件；「全部项目」视图不指定项目。

#### FR-STAT-03 月度新增、期初未完成、完成率

```sql
WITH m AS (
  SELECT sum(new_cnt)  AS new_cnt,
         sum(done_cnt) AS done_cnt          -- 仅用于「完成次数」展示，不作完成率分子
    FROM stat_daily
   WHERE project_id = #{projectId}
     AND stat_date >= #{monthStart} AND stat_date < #{nextMonthStart}
),
opening AS (   -- 上月最后一天日终未完成
  SELECT COALESCE(sum(open_cnt), 0) AS open_cnt
    FROM stat_daily
   WHERE project_id = #{projectId}
     AND stat_date = #{monthStart} - 1
),
done_items AS (   -- 分子：窗口内去重工作项数（ADR-14，必须现算）
  SELECT count(DISTINCT fsi.item_id) AS done_item_cnt
    FROM fact_state_interval fsi
    JOIN work_item wi ON wi.id = fsi.item_id
   WHERE fsi.project_id = #{projectId}
     AND fsi.category = 'done'
     AND fsi.entered_at >= #{monthStart} AND fsi.entered_at < #{nextMonthStart}
     AND (wi.deleted_at IS NULL OR fsi.entered_at < wi.deleted_at)
)
SELECT m.new_cnt, o.open_cnt, m.done_cnt, d.done_item_cnt,
       CASE WHEN (o.open_cnt + m.new_cnt) = 0 THEN NULL
            ELSE LEAST(1.0, ROUND(d.done_item_cnt::numeric / (o.open_cnt + m.new_cnt), 4)) END AS done_rate
  FROM m, opening o, done_items d;
```

**为什么不能 `sum(stat_daily.done_item_cnt)`**（ADR-14）：该列是**日粒度**去重。同一工作项若在 1 月 20 日完成、1 月 25 日重开、1 月 28 日再完成，两天各记 1，月度求和得 2，而实际只完成了 1 个项。实测已复现（1 月 3 项变 3 个去重项）。因此月度分子必须回到区间表现算。

`LEAST(1.0, ...)` 是兜底：口径正确时分子 ≤ 分母；若因数据异常（如期初快照缺失）导致超过 1，截断并打 WARN 日志，避免页面出现 120%。

**口径风险**：分子用去重项数时，完成率上限 100%，但「重开再完成」的项只算一次，与「月度完成数」（次数）口径不同。页面必须同时展示两者并注明差异（需求 FR-STAT-03 UI 标注口径）。

#### FR-STAT-04 平均周期（中位数，按类型）

口径：`完成时刻 - 创建时刻`；重开任务取**最后一次完成**（FR-STAT-04 明确）；中位数用 `percentile_cont(0.5)`。

```sql
WITH last_done AS (
    SELECT DISTINCT ON (fsi.item_id)
           fsi.item_id, fsi.item_type, fsi.entered_at AS done_at
      FROM fact_state_interval fsi
      JOIN work_item wi ON wi.id = fsi.item_id AND wi.deleted_at IS NULL
     WHERE fsi.project_id = #{projectId}
       AND fsi.category = 'done'
     ORDER BY fsi.item_id, fsi.entered_at DESC
)
SELECT item_type,
       percentile_cont(0.5) WITHIN GROUP (
           ORDER BY EXTRACT(EPOCH FROM (done_at - wi.created_at)) / 3600.0) AS median_hours,
       count(*) AS n
  FROM last_done d
  JOIN work_item wi ON wi.id = d.item_id
 WHERE d.done_at >= #{from} AND d.done_at < #{to}
 GROUP BY item_type;
```

说明：`DISTINCT ON` 取每个 item 的最后一次 done，再按时间窗口过滤——若某 item 最后一次完成在窗口外，则不计入本期（评审决策 D-04：**按最终完成**）。

#### FR-STAT-05 重开统计

```sql
SELECT to_char(stat_date, 'YYYY-MM') AS ym, sum(reopen_cnt) AS reopen_cnt
  FROM stat_daily
 WHERE project_id = #{projectId} AND stat_date >= #{from} AND stat_date < #{to}
 GROUP BY 1 ORDER BY 1;
```

定义：`done` 区间闭合且下一区间类别为 `todo`/`doing`（`done → canceled` 不算重开）。明细可在工作项事件页查看（`field='state_id'`，旧类别 done、新类别 doing）。

#### FR-STAT-06 逾期任务数与逾期率

口径：逾期 = 未完成且 `due_date < 今天`（`due_date` 为 `date`，按上海日期比较）。

**当前状态必须取 `work_item.state_id → workflow_state.category`，不能查区间表**：`fact_state_interval` 只在夜间全量重建，当天状态变更要到次日才反映；逾期是「当前时点」指标，用区间表会最多滞后 24h。

```sql
-- 分子与分母同时取，一次往返（D-10）
WITH cur AS (
    SELECT wi.id, wi.type, v.category, wi.due_date
      FROM work_item wi
      JOIN v_state_category v ON v.state_id = wi.state_id
     WHERE wi.project_id = #{projectId}
       AND wi.deleted_at IS NULL
),
overdue AS (
    SELECT count(*) AS cnt FROM cur
     WHERE category NOT IN ('done','canceled')
       AND due_date IS NOT NULL
       AND due_date < (now() AT TIME ZONE 'Asia/Shanghai')::date
),
open_all AS (
    SELECT count(*) AS cnt FROM cur WHERE category IN ('todo','doing')
)
SELECT (SELECT cnt FROM overdue) AS overdue_cnt,
       (SELECT cnt FROM open_all) AS open_cnt,
       CASE WHEN (SELECT cnt FROM open_all) = 0 THEN NULL
            ELSE ROUND((SELECT cnt FROM overdue)::numeric / (SELECT cnt FROM open_all), 4) END AS overdue_rate;
```

按类型分组时把 `overdue` 的 `count(*)` 换成 `GROUP BY type`。

注意：逾期率是**当前时点快照**，不是区间累计；报表页须注明「逾期率为当前时点快照，不随月份变化」。历史每日逾期率用 `stat_daily.overdue_cnt / stat_daily.open_cnt`。

#### FR-STAT-07 时区

见 §5.8。验收用例：`2026-12-31T23:30:00+08:00` 创建/关闭的任务归 `2026-12`；`2027-01-01T00:10:00+08:00` 归 `2027-01`。用 Testcontainers 写参数化测试，断言 `stat_daily.stat_date` 与月报 SQL 结果。

#### FR-STAT-08 报表页数据

| 图表 | 数据源 | 接口 |
|---|---|---|
| 月度柱状（完成/新增） | `stat_daily` 按月 sum | `GET /api/v1/stats/monthly?project=&from=&to=` |
| 年度折线 | `stat_daily` 按年 sum，可多年 | `GET /api/v1/stats/annual?year=&project=` |
| 项目完成率 | `stat_daily`（期初/新增）+ `fact_state_interval`（去重分子） | `GET /api/v1/stats/monthly` 返回 `doneRate` |
| 类型周期 | `fact_state_interval` 中位数 | `GET /api/v1/stats/cycle?project=&from=&to=` |

响应示例（月度）：

```json
{
  "code": 0, "message": "ok", "traceId": "…",
  "data": {
    "projectKey": "PAY", "from": "2026-01", "to": "2026-12",
    "calcVersion": 1,
    "months": [
      {"month":"2026-01","byType":{"REQUIREMENT":3,"BUG":5,"TASK":8},
       "newCnt":20,"doneCnt":16,"doneItemCnt":15,"openingCnt":12,
       "doneRate":0.46875,"reopenCnt":1}
    ],
    "totals": {"newCnt":210,"doneCnt":180,"doneItemCnt":172}
  }
}
```

字段说明（D-03 / ADR-14）：

- `doneCnt`：完成**次数**，重开再完成计多次，用于「月度完成数」图表（FR-STAT-01）。
- `doneItemCnt`：去重完成**项数**，从区间表按窗口现算，是 `doneRate` 的分子。
- `doneRate = doneItemCnt / (openingCnt + newCnt)`，上限 1.0；分母为 0 返回 `null`。
- 前端须同时展示 `doneCnt` 与 `doneRate`，并注明两者口径不同。

`calcVersion` 随响应返回，前端在图表下方展示口径说明（需求 §12 风险应对：口径冻结并写进页面）。

### 6.9 增量 vs 全量

| 维度 | 全量重建（采用） | 增量 |
|---|---|---|
| 正确性 | 与事件源强一致 | 重开/删除/恢复/补录事件都可能漏算 |
| 实现复杂度 | 一条 SQL + 删除重插 | 需处理「事件迟到」「跨月边界重算」「删除回溯」 |
| 耗时（5000 项/项目） | 预计 < 1 s（**未验证**） | 更快但收益可忽略 |
| 失败恢复 | 重跑即可 | 需补偿日志 |

结论：夜间全量 + 每小时「重建区间 + 刷新当日快照」+ 手动触发接口。注意每小时的区间重建仍是全量（否则当日状态变更进不了区间表），只是范围是活跃项目；若未来项目数或数据量增长到全量 > 5 min，再按「近 3 个月增量 + 历史冻结」或「只重建当日有事件的 item」演进，不提前优化。

### 6.10 CSV 导出（FR-EXPORT-01）

- 流式写出：`HttpServletResponse` + `OutputStreamWriter(UTF-8)`，先写 BOM `﻿`，再写表头与口径说明行（以 `#` 开头），最后写数据；不把全量数据加载进内存。
- 上限 10 万行（`5011`），超过提示缩小范围。
- 文件名：`steadtrack-{type}-{projectKey}-{yyyyMMdd}.csv`，`Content-Disposition: attachment; filename*=UTF-8''...`。
- 字段含逗号/引号/换行时按 RFC 4180 转义（`"` → `""`，整体加引号）。
- 导出同样受项目权限约束（`EXPORT` 能力，四种角色都有）。

## 7. 前端架构

### 7.1 目录结构

```
frontend/
├── index.html
├── vite.config.ts
├── tsconfig.json                 # strict: true, noUncheckedIndexedAccess: true
├── uno.config.ts
├── eslint.config.js
├── .prettierrc
├── package.json
├── playwright.config.ts
├── vitest.config.ts
├── src/
│   ├── main.ts
│   ├── App.vue
│   ├── api/
│   │   ├── generated/
│   │   │   └── schema.d.ts       # openapi-typescript 生成，禁止手改
│   │   ├── client.ts             # axios 实例 + 拦截器
│   │   ├── types.ts              # 从 schema.d.ts 提取的便捷别名
│   │   ├── auth.ts               # login/refresh/logout
│   │   ├── projects.ts
│   │   ├── workitems.ts
│   │   ├── comments.ts
│   │   ├── stats.ts
│   │   └── users.ts
│   ├── features/
│   │   ├── auth/
│   │   │   ├── LoginView.vue
│   │   │   ├── useAuth.ts
│   │   │   └── auth.schema.ts    # zod 校验（可选）
│   │   ├── project/
│   │   │   ├── ProjectListView.vue
│   │   │   ├── ProjectHomeView.vue
│   │   │   ├── ProjectSettingsView.vue
│   │   │   ├── MemberPanel.vue
│   │   │   ├── WorkflowStatePanel.vue
│   │   │   └── useProjects.ts
│   │   ├── workitem/
│   │   │   ├── WorkItemListView.vue
│   │   │   ├── WorkItemDetailView.vue
│   │   │   ├── WorkItemFormDrawer.vue
│   │   │   ├── WorkItemFilterBar.vue
│   │   │   ├── WorkItemTable.vue
│   │   │   ├── CommentThread.vue
│   │   │   ├── EventTimeline.vue
│   │   │   └── useWorkItems.ts
│   │   ├── board/
│   │   │   ├── BoardView.vue
│   │   │   ├── BoardColumn.vue
│   │   │   ├── BoardCard.vue
│   │   │   ├── useBoardDrag.ts
│   │   │   └── useBoardData.ts
│   │   ├── stats/
│   │   │   ├── StatsView.vue
│   │   │   ├── MonthlyBarChart.vue
│   │   │   ├── AnnualLineChart.vue
│   │   │   ├── CycleTable.vue
│   │   │   └── useStats.ts
│   │   └── user/
│   │       ├── UserListView.vue
│   │       └── ProfileView.vue
│   ├── components/
│   │   ├── AppLayout.vue
│   │   ├── AppSidebar.vue
│   │   ├── AppHeader.vue
│   │   ├── UserAvatar.vue
│   │   ├── PriorityTag.vue
│   │   ├── StateTag.vue
│   │   ├── EmptyState.vue
│   │   ├── ConfirmDialog.vue
│   │   ├── NotFoundView.vue
│   │   └── ErrorBoundary.vue
│   ├── composables/
│   │   ├── useQueryParams.ts     # URL ↔ 筛选条件
│   │   ├── usePagination.ts
│   │   ├── useDebouncedRef.ts
│   │   ├── usePermission.ts      # 前端权限判断（仅 UI 隐藏）
│   │   └── useTraceId.ts
│   ├── stores/
│   │   ├── auth.ts               # accessToken、当前用户
│   │   ├── preferences.ts        # 表格列显隐、看板排序、主题
│   │   └── ui.ts                 # 侧栏折叠、全局 loading
│   ├── router/
│   │   ├── index.ts
│   │   ├── routes.ts
│   │   └── guards.ts
│   ├── layouts/
│   │   ├── DefaultLayout.vue
│   │   ├── AuthLayout.vue
│   │   └── ProjectLayout.vue
│   ├── styles/
│   │   ├── tokens.css            # 设计 token（颜色/间距/圆角/字号）
│   │   ├── element-overrides.scss
│   │   └── main.css
│   └── utils/
│       ├── date.ts               # Asia/Shanghai 格式化
│       ├── error.ts              # 错误码 → 提示文案
│       └── download.ts
├── e2e/
│   ├── auth.spec.ts
│   ├── workitem-crud.spec.ts
│   ├── board-drag.spec.ts
│   └── stats.spec.ts
└── tests/
    └── unit/
```

### 7.2 路由表

| path | name | 组件 | 布局 | meta.requiresAuth | meta.projectScoped | meta.perm |
|---|---|---|---|---|---|---|
| `/login` | `login` | `LoginView` | AuthLayout | false | false | — |
| `/` | `root` | 重定向 `/projects` | Default | true | false | — |
| `/projects` | `project-list` | `ProjectListView` | Default | true | false | — |
| `/projects/:projectKey` | `project-home` | `ProjectHomeView` | ProjectLayout | true | true | `VIEW` |
| `/projects/:projectKey/board` | `board` | `BoardView` | ProjectLayout | true | true | `VIEW` |
| `/projects/:projectKey/items` | `workitem-list` | `WorkItemListView` | ProjectLayout | true | true | `VIEW` |
| `/projects/:projectKey/items/:itemKey` | `workitem-detail` | `WorkItemDetailView` | ProjectLayout | true | true | `VIEW` |
| `/projects/:projectKey/stats` | `stats` | `StatsView` | ProjectLayout | true | true | `VIEW` |
| `/projects/:projectKey/settings` | `project-settings` | `ProjectSettingsView` | ProjectLayout | true | true | `MANAGE_PROJECT` |
| `/projects/:projectKey/members` | `project-members` | `MemberPanel`（嵌在 ProjectSettingsView 内的子路由） | ProjectLayout | true | true | `MANAGE_MEMBER` |
| `/projects/:projectKey/states` | `project-states` | `WorkflowStatePanel`（同上，子路由） | ProjectLayout | true | true | `CONFIG_STATE` |
| `/users` | `user-list` | `UserListView` | Default | true | false | 系统管理员 |
| `/me` | `profile` | `ProfileView` | Default | true | false | — |
| `/:pathMatch(.*)*` | `not-found` | `NotFoundView` | Default | false | false | — |

**路由级守卫**（`router/guards.ts`）：

```ts
import type { Router } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { fetchProjectRole } from '@/api/projects'
import type { ProjectPermission } from '@/api/types'

const roleCache = new Map<string, { role: ProjectRole; at: number }>()
const ROLE_TTL = 60_000

export function installGuards(router: Router) {
  router.beforeEach(async (to) => {
    const auth = useAuthStore()

    if (to.meta.requiresAuth && !auth.isAuthenticated) {
      return { name: 'login', query: { redirect: to.fullPath } }
    }
    if (to.name === 'login' && auth.isAuthenticated) {
      return { name: 'project-list' }
    }

    // 系统管理员页
    if (to.meta.systemAdmin && !auth.user?.systemAdmin) {
      return { name: 'project-list' }
    }

    // 项目级权限
    if (to.meta.projectScoped) {
      const key = String(to.params.projectKey)
      const need = to.meta.perm as ProjectPermission | undefined
      const role = await resolveRole(key)
      if (!role) return { name: 'project-list' }        // 非成员
      if (need && !roleAllows(role, need)) return { name: 'project-home' }
    }
    return true
  })
}

async function resolveRole(key: string): Promise<ProjectRole | null> {
  const cached = roleCache.get(key)
  if (cached && Date.now() - cached.at < ROLE_TTL) return cached.role
  try {
    const { role } = await fetchProjectRole(key)      // GET /projects/{key}/my-role
    roleCache.set(key, { role, at: Date.now() })
    return role
  } catch {
    return null
  }
}
```

**重要**：前端守卫只是 UX，**不是安全边界**；所有权限最终由后端 `@PreAuthorize` + service 判定（§5.2）。角色缓存 60 s，成员被移除后最长 60 s 内前端仍可能显示入口，点击后后端返回 403，前端提示并跳回。

### 7.3 路由与菜单映射

菜单由路由表派生，避免两处维护：

```ts
// components/AppSidebar.vue
const menu = computed(() =>
  router.getRoutes()
    .filter(r => r.meta.menu && r.meta.projectScoped)
    .sort((a, b) => (a.meta.menuOrder as number) - (b.meta.menuOrder as number))
    .map(r => ({
      label: r.meta.menuTitle as string,
      icon: r.meta.menuIcon as string,
      to: { name: r.name, params: route.params },
      perm: r.meta.perm as ProjectPermission | undefined,
    }))
    .filter(item => !item.perm || can(item.perm))
)
```

- 菜单项 `meta`：`{ menu: true, menuTitle: '看板', menuIcon: 'i-carbon-board', menuOrder: 20 }`。
- 侧栏底部显示当前项目切换器；点击后打开**居中命令面板**（`ProjectSwitcher.vue`）。
  - **交互约束（2026-12-08 修订，第二次）**：项目规模可达上千个，**禁止**一次性
    预加载项目列表再本地过滤——本地过滤只能覆盖已加载部分，用户会以为项目丢了。
  - 搜索必须走服务端 `GET /projects?keyword=`（前端防抖 200ms，结果上限 50 条）。
  - 面板分三段：当前项目 → 最近访问（localStorage，按 userId 隔离，最多 5 条）→ 搜索结果。
  - 键盘：`↑`/`↓` 移动、`Enter` 打开、`Esc` 关闭；`Ctrl/⌘ K` 全局唤起；遮罩点击关闭。
  - 面板 `max-height: 72vh` 内部滚动，不得影响页面高度。

### 7.4 TanStack Query 约定

#### 7.4.1 queryKey 规范

统一层级：`[domain, scope, params]`，全部可序列化、无 undefined（用 `null` 占位）。

```ts
// api/queryKeys.ts
export const qk = {
  me: ['me'] as const,
  projects: () => ['projects'] as const,
  project: (key: string) => ['projects', key] as const,
  projectRole: (key: string) => ['projects', key, 'my-role'] as const,
  members: (key: string) => ['projects', key, 'members'] as const,
  states: (key: string) => ['projects', key, 'states'] as const,
  items: (key: string, filter: ItemFilter) =>
    ['projects', key, 'items', normalizeFilter(filter)] as const,
  item: (itemKey: string) => ['items', itemKey] as const,
  events: (itemKey: string) => ['items', itemKey, 'events'] as const,
  comments: (itemKey: string) => ['items', itemKey, 'comments'] as const,
  board: (key: string, filter: ItemFilter, swimlane: 'assignee' | 'module') =>
    ['projects', key, 'board', normalizeFilter(filter), swimlane] as const,
  statsMonthly: (key: string, from: string, to: string) =>
    ['projects', key, 'stats', 'monthly', from, to] as const,
  statsAnnual: (key: string, year: number) =>
    ['projects', key, 'stats', 'annual', year] as const,
}

function normalizeFilter(f: ItemFilter) {
  const keys = Object.keys(f).sort() as (keyof ItemFilter)[]
  return Object.fromEntries(keys.filter(k => f[k] != null).map(k => [k, f[k]]))
}
```

规则：

- 禁止在组件内手写字符串 key；一律走 `qk`。
- 过滤条件必须先 `normalizeFilter`（去空、排序），否则 `{type: 'BUG', state: null}` 与 `{type:'BUG'}` 会生成不同缓存。
- 分页参数也进 key（`page`、`size`、`sort`）。

#### 7.4.2 默认参数与失效策略

```ts
const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 30_000,
      gcTime: 5 * 60_000,
      retry: (count, err) => {
        const code = (err as ApiError)?.code
        if (code === 401 || code === 403 || code === 404 || code === 409) return false
        return count < 2
      },
      refetchOnWindowFocus: false,
    },
    mutations: { retry: 0 },
  },
})
```

| 变更 | 失效范围 |
|---|---|
| 创建工作项 | `items(projectKey, *)`（用 predicate）、`board(projectKey, *)`、`statsMonthly(projectKey, *)` |
| 更新工作项 | `item(itemKey)`、`items(projectKey, *)`、`board(projectKey, *)` |
| 状态流转/拖拽 | 同上 + `events(itemKey)`、`statsMonthly/Annual` |
| 删除/恢复 | `items`、`board`、`stats*` |
| 评论增删改 | `comments(itemKey)`、`item(itemKey)`（评论数） |
| 成员变更 | `members(projectKey)`、`projectRole(projectKey)`、`projects()` |
| 状态配置变更 | `states(projectKey)`、`board`、`items` |

```ts
// 示例：拖拽改状态
const qc = useQueryClient()
const { mutate } = useMutation({
  mutationFn: (v: { itemKey: string; version: number; stateId: number }) =>
    patchWorkItem(v.itemKey, { stateId: v.stateId }, v.version),
  onSuccess: (_data, v) => {
    qc.invalidateQueries({ queryKey: qk.item(v.itemKey) })
    qc.invalidateQueries({ predicate: q => q.queryKey[2] === 'board' })
    qc.invalidateQueries({ predicate: q => q.queryKey[2] === 'items' })
  },
})
```

#### 7.4.3 与 Pinia 的边界

| 数据 | 归属 | 理由 |
|---|---|---|
| accessToken、当前用户摘要 | Pinia `auth` | 跨请求、非服务端缓存；刷新后需立即恢复 |
| 表格列显隐、看板排序、主题 | Pinia `preferences`（持久化到 localStorage + 后端 `/me/preferences`） | 纯客户端 UI 偏好 |
| 侧栏折叠、全局 loading | Pinia `ui` | 纯 UI |
| 项目列表、工作项、看板、统计、成员 | **TanStack Query** | 服务端状态，需缓存/失效/重试 |
| 当前项目 key | 路由参数（`useRoute().params.projectKey`） | URL 即状态，可分享 |

**禁止**：把 `items`、`projects` 等接口数据复制进 Pinia。需要跨组件读取时用 `useQuery` 同一 key（缓存共享），或 `queryClient.getQueryData(qk.item(key))`。

### 7.5 axios 拦截器

```ts
// api/client.ts
import axios, { AxiosError, type InternalAxiosRequestConfig } from 'axios'
import { useAuthStore } from '@/stores/auth'
import { ElMessage } from 'element-plus'

const http = axios.create({ baseURL: '/api/v1', timeout: 20_000, withCredentials: true })

// ---------- 请求：注入 token + traceId ----------
http.interceptors.request.use((config: InternalAxiosRequestConfig) => {
  const auth = useAuthStore()
  if (auth.accessToken) config.headers.Authorization = `Bearer ${auth.accessToken}`
  config.headers['X-Request-Id'] = crypto.randomUUID()
  return config
})

// ---------- 401 静默刷新：单飞 + 排队 ----------
let refreshing: Promise<string> | null = null

async function refreshOnce(): Promise<string> {
  if (!refreshing) {
    refreshing = axios
      .post<ApiResponse<{ accessToken: string }>>('/api/v1/auth/refresh', null, { withCredentials: true })
      .then(r => {
        const token = r.data.data.accessToken
        useAuthStore().setAccessToken(token)
        return token
      })
      .finally(() => { refreshing = null })
  }
  return refreshing
}

http.interceptors.response.use(
  res => res.data,                       // 返回 ApiResponse（含 code/message/data/traceId），不是 data 层
  async (err: AxiosError<ApiResponse<unknown>>) => {
    const cfg = err.config as InternalAxiosRequestConfig & { _retried?: boolean }
    const status = err.response?.status
    const code = err.response?.data?.code

    // 401 且非 refresh 接口本身 → 刷新一次并重放
    if (status === 401 && !cfg.url?.includes('/auth/refresh') && !cfg._retried) {
      cfg._retried = true
      try {
        const token = await refreshOnce()
        cfg.headers.Authorization = `Bearer ${token}`
        return http.request(cfg)
      } catch {
        useAuthStore().logoutLocal()
        window.location.assign(`/login?redirect=${encodeURIComponent(location.pathname + location.search)}`)
        return Promise.reject(err)
      }
    }

    // 409 乐观锁冲突：只 reject，不在这里弹提示。
    // 原因：看板需要「回弹 + 自定义文案」，列表需要「刷新行」，两者提示不同；
    // 全局再弹一次会重复。由调用方（useBoardDrag / 列表 mutation）决定 UI。
    if (status === 409 && code === 4003) {
      return Promise.reject(err)
    }
    if (status === 423) {
      ElMessage.error(err.response?.data?.message ?? '账号已锁定，请稍后再试')
      return Promise.reject(err)
    }
    if (status === 403) {
      ElMessage.error('无权限执行该操作')
      return Promise.reject(err)
    }
    if (!err.response) {
      ElMessage.error('网络异常，请检查连接')
      return Promise.reject(err)
    }
    ElMessage.error(err.response.data?.message ?? `请求失败（${status}）`)
    return Promise.reject(err)
  }
)

export default http
```

要点：

- **单飞**：`refreshing` 为全局 Promise，10 个并发 401 只触发一次 `/auth/refresh`，其余 await 同一 Promise 后重放。
- **防死循环**：`_retried` 标记，每个请求最多重试一次；`/auth/refresh` 自身的 401 不再触发刷新。
- **重放顺序**：`http.request(cfg)` 会再次经过请求拦截器，注入新 token（`cfg.headers.Authorization` 已设置，会被覆盖为新值，无副作用）。
- **刷新失败**：清本地 token 并跳登录，带 `redirect` 参数。
- 响应拦截器直接返回 `res.data`（即 `ApiResponse`），API 封装函数再取 `.data`，类型由 openapi-typescript 提供：

```ts
// api/workitems.ts
import http from './client'
import type { components } from './generated/schema'
type WorkItem = components['schemas']['WorkItemResponse']
type Page = components['schemas']['PageResultWorkItemResponse']

export async function listWorkItems(projectKey: string, params: ItemQuery): Promise<Page> {
  const res = await http.get<ApiResponse<Page>>(`/projects/${projectKey}/work-items`, { params })
  return res.data          // ApiResponse<Page>.data
}
```

> 类型细节：拦截器改变了返回结构（`AxiosResponse` → `ApiResponse`），TS 需自定义 `http` 的泛型或使用 `axios.create` 后声明模块扩展。落地时用 `declare module 'axios'` 覆盖 `AxiosInstance` 的返回类型，或在 `client.ts` 导出强类型包装 `request<T>()`。**未验证**：拦截器返回非 `AxiosResponse` 时 axios 类型定义的兼容写法，落地首日确认。

### 7.6 看板拖拽

#### 7.6.1 技术选型

| 候选 | 结论 |
|---|---|
| **`vue-draggable-plus`**（SortableJS 的 Vue 3 封装） | **采用**。支持多列 `group`、`onEnd` 回调拿到 `from/to` 索引、轻量、Vue 3 兼容好 |
| `vuedraggable@next` | 可用，但维护活跃度低于 vue-draggable-plus |
| `@dnd-kit/vue` | 能力更强但 API 更重，本项目不需要 |
| 原生 HTML5 DnD | 移动端与触摸支持差，不采用 |

（**未验证**：`vue-draggable-plus` 与 Vue 3.5 的兼容性、最新版本号，落地时核对 npm。）

#### 7.6.2 拖拽流程与乐观更新

```ts
// features/board/useBoardDrag.ts
export function useBoardDrag(
  projectKey: string,
  filter: Ref<ItemFilter>,                 // 当前筛选（来自 URL，见 §7.7）
  swimlane: Ref<'assignee' | 'module'>,
) {
  const qc = useQueryClient()
  const boardKey = computed(() => qk.board(projectKey, filter.value, swimlane.value))

  async function onDragEnd(evt: { item: WorkItem; from: string; to: string; newIndex: number }) {
    const { item, from, to } = evt
    if (from === to) return                       // 同列排序：仅本地，不写后端（本期不做手动排序持久化）
    const targetState = Number(to)                // 列 id = stateId
    const key = boardKey.value
    const snapshot = qc.getQueryData(key)

    // 1) 乐观更新：直接把卡片移动到目标列
    qc.setQueryData(key, (old: BoardData | undefined) => {
      if (!old) return old
      return moveCard(old, item.itemKey, from, to)
    })

    // 2) 发请求（带 version）
    try {
      await patchWorkItem(item.itemKey, { stateId: targetState }, item.version)
      // 3) 成功：失效重取（拿到新 version 与服务端排序）
      qc.invalidateQueries({ queryKey: key })
    } catch (e) {
      // 4) 失败：回滚到快照
      qc.setQueryData(key, snapshot)
      const code = (e as ApiError).code
      if (code === 4003) {
        ElMessage.warning('该任务已被他人修改，已回弹到最新状态')
        qc.invalidateQueries({ queryKey: qk.item(item.itemKey) })
      }
      // 其他错误：全局拦截器已提示
    }
  }
  return { onDragEnd }
}
```

> `filter` 与 `swimlane` 必须来自同一个 `boardKey`，否则「乐观更新写到一个 key、回滚读另一个 key」会导致卡片错位。上面用 `computed` 固定 key 引用，是必须的写法。

关键设计：

- **列 id 用 `stateId`**（数字），不用状态名（可改名）。拖拽库 `group: 'board'` 允许跨列。
- **同列拖拽不持久化**：FR-BOARD-02 只要求「列内按优先级/更新时间排序」，排序是服务端排序规则，不是手工顺序。若未来要手工排序，加 `sort_order` 字段（本期不做）。
- **乐观更新的粒度**：只移动被拖的卡片，不重排其他卡片（服务端返回后再整体替换）。
- **409 回弹**：先回滚快照（立即视觉回弹），再 `invalidate` 触发重取（拿到最新 version 与真实位置）。两步都做，避免「回弹后仍显示旧 version」导致下次拖拽又 409。
- **防抖/节流**：拖拽期间禁用其他写操作（`uiStore.dragging = true`），避免同一卡片并发两个请求。
- **触摸**：SortableJS 的 `delay: 200, delayOnTouchOnly: true`，避免移动端误触；需求只要求 1280×720 起可用，移动端非目标，但不应崩。

### 7.7 筛选条件与 URL 同步（FR-ITEM-09）

```ts
// composables/useQueryParams.ts
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { ItemFilter } from '@/api/types'

const FILTER_KEYS = ['type','state','assignee','module','priority','label','q',
                     'createdFrom','createdTo','dueFrom','dueTo','overdue',
                     'sort','page','size'] as const

const DEFAULTS = { sort: 'updatedAt,desc', page: 1, size: 20 } as const

export function useItemFilter() {
  const route = useRoute()
  const router = useRouter()

  const filter = computed<ItemFilter>(() => {
    const f: Record<string, unknown> = {}
    for (const k of FILTER_KEYS) {
      const v = route.query[k]
      if (v == null || v === '') continue
      f[k] = v
    }
    return normalize(f)          // 多值 → 数组；数字字段转 number；bool 转 boolean
  })

  /** 实际请求用：在 URL 值之上补默认值，不回写 URL */
  const effective = computed<ItemFilter>(() => ({ ...DEFAULTS, ...filter.value }))

  function update(patch: Partial<ItemFilter>) {
    const next: Record<string, unknown> = { ...filter.value, ...patch }
    if (patch.page === undefined) next.page = 1     // 改筛选回到第一页
    // 默认值不写回 URL，保持可读
    for (const [k, v] of Object.entries(DEFAULTS)) if (next[k] === v) delete next[k]
    router.replace({ query: serialize(next) })       // replace，不污染历史
  }

  return { filter, effective, update }
}
```

规则：

- URL 是筛选条件的唯一来源（single source of truth）；组件不另存一份 `ref`，否则「刷新后条件保留」会失效。
- `router.replace` 而非 `push`：连续调筛选不产生大量历史记录；但「应用筛选」按钮可用 `push` 以便后退。
- 多值参数用重复 key（`?type=BUG&type=TASK`），Vue Router 自动解析为数组；序列化时数组展开。
- 后端筛选接口参数与 URL key 同名（`type`、`state`、`assignee`…），减少映射层。
- 分享：复制当前 URL 即可（含项目 key 与全部筛选），接收方打开后由路由守卫校验项目权限。
- 默认值不写入 URL（`sort=updatedAt,desc`、`size=20`、`page=1`），保持 URL 简洁；`useItemFilter` 在请求时补默认。

### 7.8 openapi-typescript 生成与 CI 校验

```json
// package.json
{
  "scripts": {
    "api:generate": "openapi-typescript http://localhost:8080/v3/api-docs -o src/api/generated/schema.d.ts",
    "api:check": "openapi-typescript http://localhost:8080/v3/api-docs -o /tmp/schema.check.d.ts && diff -u src/api/generated/schema.d.ts /tmp/schema.check.d.ts"
  }
}
```

补充：生成时固定 `openapi-typescript` 大版本（`devDependencies` 锁版本），避免工具升级导致 diff 噪音；springdoc 侧固定 `springdoc.api-docs.version=openapi_3_1` 或 `3_0`（**未验证** 所用 springdoc 版本对 3.1 的支持完整度，落地核对），二者只能选一个并写进 CI 脚本。

CI 流程（`.github/workflows/ci.yml` 或等价）：

1. `mvn -q -DskipTests package` 构建后端。
2. `docker compose -f docker-compose.ci.yml up -d postgres`（Testcontainers 也可）。
3. 启动后端（`java -jar target/steadtrack.jar --spring.profiles.active=ci`），等待 `/actuator/health` 为 UP。
4. `npm run api:generate` 重新生成，`git diff --exit-code src/api/generated/schema.d.ts`：**有差异即失败**（需求 §12 风险应对：前端类型与后端漂移）。
5. `vue-tsc --noEmit` + `vitest run` + `eslint`。
6. E2E：`playwright test`（对 compose 起的完整环境）。

生成文件提交入库（便于 review 变更），但加 `.gitattributes` 标记 `linguist-generated=true`，并禁止手改（CI 会覆盖比对）。

### 7.9 前端质量门禁

| 检查 | 命令 | 失败即阻断 |
|---|---|---|
| 类型 | `vue-tsc --noEmit` | 是 |
| Lint | `eslint . --max-warnings=0` | 是 |
| 格式 | `prettier --check .` | 是 |
| 单测 | `vitest run --coverage`（关键 composable/util 覆盖率 ≥ 70%） | 是 |
| E2E | `playwright test`（登录、CRUD、拖拽 409、统计页） | 是 |
| API 类型 | `npm run api:check` | 是 |

## 8. 数据库设计

### 8.1 表清单与职责

| 表 | 模块 | 可重建 | 说明 |
|---|---|---|---|
| `app_user` | user | 否 | 用户；`system_admin` 标记系统管理员 |
| `project` | project | 否 | 项目；`seq_counter` 编号计数器；`status` ACTIVE/ARCHIVED |
| `project_member` | project | 否 | (project_id, user_id) 主键 + role |
| `workflow_state` | project | 否 | 每项目一组状态；`category` 四类；`sort` 排序 |
| `work_item` | workitem | 否 | 工作项；`version` 乐观锁；`deleted_at` 软删 |
| `work_item_event` | workitem | 否（事实源） | 只追加；按月分区（M2 视数据量决定） |
| `comment` | workitem | 否 | 软删；编辑 5 分钟窗口 |
| `external_link` | workitem | 否 | P4 预留，本期只建表 |
| `refresh_token` | auth | 否 | 刷新令牌（哈希） |
| `login_attempt` | auth | 否 | 失败计数与锁定 |
| `user_preference` | user | 否 | 表格列显隐、看板排序等（FR-LIST-01 持久化；V1 建表） |
| `fact_state_interval` | stats | **是** | 状态区间，由事件重建 |
| `stat_daily` | stats | **是** | 日快照，由区间重建 |
| `stat_rebuild_log` | stats | 否 | 重建审计 |
| `stat_meta` | stats | 否 | 口径版本 |

### 8.2 关键 DDL 片段

```sql
-- V1__baseline.sql
CREATE TABLE app_user (
    id            bigserial PRIMARY KEY,
    username      varchar(64)  NOT NULL,
    username_lower varchar(64) NOT NULL,          -- 唯一性用，避免 citext 扩展依赖
    password_hash varchar(100) NOT NULL,          -- BCrypt 60 字符，留余量
    display_name  varchar(64)  NOT NULL,
    email         varchar(128),
    avatar_url    varchar(512),
    status        varchar(16)  NOT NULL DEFAULT 'ACTIVE',   -- ACTIVE/DISABLED
    system_admin  boolean      NOT NULL DEFAULT false,
    created_at    timestamptz  NOT NULL DEFAULT now(),
    updated_at    timestamptz  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uk_app_user_username_lower ON app_user (username_lower);
CREATE UNIQUE INDEX uk_app_user_email ON app_user (lower(email)) WHERE email IS NOT NULL;

CREATE TABLE project (
    id          bigserial PRIMARY KEY,
    key         varchar(10)  NOT NULL,
    name        varchar(128) NOT NULL,
    description text,
    owner_id    bigint       NOT NULL REFERENCES app_user(id),
    status      varchar(16)  NOT NULL DEFAULT 'ACTIVE',     -- ACTIVE/ARCHIVED
    seq_counter bigint       NOT NULL DEFAULT 0,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    updated_at  timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_project_key CHECK (key ~ '^[A-Z]{2,10}$')
);
CREATE UNIQUE INDEX uk_project_key ON project (key);

CREATE TABLE project_member (
    project_id bigint      NOT NULL REFERENCES project(id),
    user_id    bigint      NOT NULL REFERENCES app_user(id),
    role       varchar(16) NOT NULL,              -- ADMIN/OWNER/MEMBER/VIEWER
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (project_id, user_id)
);
CREATE INDEX idx_pm_user ON project_member (user_id);

CREATE TABLE workflow_state (
    id         bigserial PRIMARY KEY,
    project_id bigint      NOT NULL REFERENCES project(id),
    name       varchar(32) NOT NULL,
    category   varchar(16) NOT NULL,              -- todo/doing/done/canceled
    sort       int         NOT NULL DEFAULT 0,
    active     boolean     NOT NULL DEFAULT true, -- 停用而非删除（保护历史引用）
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_state_category CHECK (category IN ('todo','doing','done','canceled'))
);
CREATE UNIQUE INDEX uk_state_project_name ON workflow_state (project_id, name);
CREATE INDEX idx_state_project ON workflow_state (project_id, sort);

CREATE TABLE work_item (
    id             bigserial PRIMARY KEY,
    project_id     bigint       NOT NULL REFERENCES project(id),
    seq            bigint       NOT NULL,
    item_key       varchar(24)  NOT NULL,          -- KEY-序号
    type           varchar(16)  NOT NULL,          -- REQUIREMENT/BUG/TASK
    parent_id      bigint       REFERENCES work_item(id),
    title          varchar(256) NOT NULL,
    description    text,
    state_id       bigint       NOT NULL REFERENCES workflow_state(id),
    priority       varchar(8)   NOT NULL DEFAULT 'P2',  -- P0..P3
    severity       varchar(16),                    -- Bug: blocker/critical/major/minor
    assignee_id    bigint       REFERENCES app_user(id),
    reporter_id    bigint       NOT NULL REFERENCES app_user(id),
    module         varchar(64),
    labels         text[]       NOT NULL DEFAULT '{}',
    estimate_hours numeric(6,2),
    start_date     date,
    due_date       date,
    version        bigint       NOT NULL DEFAULT 0,
    closed_at      timestamptz,                    -- 进入 done 类别的时间（冗余加速）
    created_at     timestamptz  NOT NULL DEFAULT now(),
    updated_at     timestamptz  NOT NULL DEFAULT now(),
    deleted_at     timestamptz,
    CONSTRAINT ck_item_type CHECK (type IN ('REQUIREMENT','BUG','TASK')),
    CONSTRAINT ck_item_priority CHECK (priority IN ('P0','P1','P2','P3')),
    CONSTRAINT ck_item_severity CHECK (
        (type = 'BUG' AND severity IN ('blocker','critical','major','minor'))
        OR (type <> 'BUG' AND severity IS NULL))
);
-- V4__bug_fields.sql（评审决策 D-08）
ALTER TABLE work_item
    ADD COLUMN affected_scope varchar(128),
    ADD COLUMN fix_version    varchar(32);
ALTER TABLE work_item ADD CONSTRAINT ck_item_bug_fields CHECK (
    type = 'BUG' OR (affected_scope IS NULL AND fix_version IS NULL));
CREATE INDEX idx_wi_fix_version ON work_item (project_id, fix_version)
    WHERE deleted_at IS NULL AND fix_version IS NOT NULL;
CREATE UNIQUE INDEX uk_work_item_item_key ON work_item (item_key);
CREATE UNIQUE INDEX uk_work_item_project_seq ON work_item (project_id, seq);
CREATE INDEX idx_wi_project_updated ON work_item (project_id, updated_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_project_state ON work_item (project_id, state_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_assignee ON work_item (project_id, assignee_id) WHERE deleted_at IS NULL;
CREATE INDEX idx_wi_due ON work_item (project_id, due_date) WHERE deleted_at IS NULL AND due_date IS NOT NULL;
CREATE INDEX idx_wi_parent ON work_item (parent_id) WHERE parent_id IS NOT NULL;
CREATE INDEX idx_wi_closed ON work_item (project_id, closed_at) WHERE deleted_at IS NULL AND closed_at IS NOT NULL;
CREATE INDEX idx_wi_labels ON work_item USING gin (labels);

CREATE TABLE work_item_event (
    id        bigserial PRIMARY KEY,
    item_id   bigint      NOT NULL,
    field     varchar(32) NOT NULL,               -- state_id/title/assignee_id/priority/deleted/restored/created
    old_value text,
    new_value text,
    actor_id  bigint      NOT NULL,
    at        timestamptz NOT NULL DEFAULT clock_timestamp()   -- 微秒精度，避免同毫秒并列
);
CREATE INDEX idx_wie_item_at ON work_item_event (item_id, at, id);
CREATE INDEX idx_wie_at ON work_item_event (at);

CREATE TABLE comment (
    id         bigserial PRIMARY KEY,
    item_id    bigint      NOT NULL REFERENCES work_item(id),
    author_id  bigint      NOT NULL REFERENCES app_user(id),
    body       text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    deleted_at timestamptz
);
CREATE INDEX idx_comment_item ON comment (item_id, created_at) WHERE deleted_at IS NULL;
```

> `work_item_event` 无外键（分区友好、写入快）；`item_id` 的逻辑完整性由应用保证。若要求强约束，M0 可加 `REFERENCES work_item(id)`，分区时再移除。

### 8.3 索引与性能预算

- 列表默认查询 `WHERE project_id=? AND deleted_at IS NULL ORDER BY updated_at DESC LIMIT 20`：走 `idx_wi_project_updated`，5000 行项目预计 < 5 ms。
- 筛选 `state_id` / `assignee_id` / `due_date` 各有部分索引；组合筛选（如 state + assignee）依赖 PG 位图扫描，5000 行量级足够；若慢，加 `(project_id, state_id, assignee_id)` 复合索引，M2 压测后决定。
- 统计查询只读 `stat_daily`（每年每项目每类型 ≤ 365 行）与区间表聚合，`idx_fsi_proj_time` 覆盖。
- 分页深度：`LIMIT 100 OFFSET 4900` 仍可接受（5000 行上限）；超过则建议键集分页，本期不做。
- V4 新增两个 Bug 筛选索引（`idx_wi_fix_version`、`idx_wi_affected_scope`）；V6 新增鉴权点查索引（`access_token_blacklist` 主键、`idx_atb_expires`、`idx_atb_user`）。完整清单见数据库设计 §6。

### 8.4 迁移文件清单（Flyway）

命名：`V<序号>__<描述>.sql`，序号连续、不跳号、不复用；已执行的迁移文件**禁止修改**（Flyway checksum 会失败），修正用新迁移。

**执行时点**：V1–V6 在 v1 首次部署时**一次性按序全部应用**（Flyway 线性、不可跳号）。下表「功能启用」列指该表结构支撑的功能在哪个里程碑可用，**不是**迁移执行时点。

| 版本 | 文件 | 内容 | 功能启用 |
|---|---|---|---|
| V1 | `V1__baseline.sql` | `app_user`、`project`、`project_member`、`workflow_state`、`work_item`、`work_item_event`、`comment`、`external_link`、`refresh_token`、`login_attempt`、`user_preference` | M0 |
| V2 | `V2__seed_system_admin.sql` | 初始管理员（密码哈希由环境变量注入，见下） | M0 |
| V3 | `V3__work_item_indexes.sql` | 全部索引（工作项筛选/排序/搜索、看板、统计） | M0 |
| V4 | `V4__bug_fields.sql` | Bug 影响范围与修复版本（评审决策 D-08） | M1 |
| V5 | `V5__stats_tables.sql` | `fact_state_interval`、`stat_daily`（含 `done_item_cnt`）、`stat_rebuild_log`、`stat_meta`、`v_state_category` 视图 | M2 |
| V6 | `V6__access_token_blacklist.sql` | access token 黑名单 + `app_user.token_epoch`（评审决策 D-06） | M0 |
| V7 | `V7__event_partition.sql` | `work_item_event` 按月分区（**预案，不随 v1 应用**；触发条件见 §8.5） | M2+ |

`V2` 的种子管理员不能写死密码。方案：Flyway placeholder + 环境变量：

```sql
-- V2__seed_system_admin.sql
INSERT INTO app_user (username, username_lower, password_hash, display_name, system_admin)
VALUES ('admin', 'admin', '${admin_password_hash}', '系统管理员', true)
ON CONFLICT (username_lower) DO NOTHING;
```

```yaml
spring:
  flyway:
    placeholders:
      admin_password_hash: ${STEADTRACK_ADMIN_PASSWORD_HASH}
```

首次部署由运维执行 `htpasswd -bnBC 12 "" '初始密码' | tr -d ':\n'` 生成 BCrypt 哈希注入环境变量；登录后强制改密（M0 可仅提示）。**若环境变量缺失，迁移失败并阻止启动**——这是有意的 fail-fast。

### 8.5 事件表分区（M2 可选）

- 触发条件：`work_item_event` 行数 > 500 万或单表 > 2 GB。
- 方案：`PARTITION BY RANGE (at)`，按月分区；`pg_partman` 或自建 `@Scheduled` 每月 25 日预建下月分区。
- 本期（5000 项/项目，假设 10 项目 × 5000 × 8 事件 = 40 万行）**不需要分区**，保留 `V7` 作为预案，不提前实施（V6 已用于 access token 黑名单）。

## 9. 部署与运维

### 9.1 docker-compose.yml

```yaml
name: steadtrack

x-logging: &default-logging
  driver: json-file
  options: { max-size: "20m", max-file: "5" }

services:
  nginx:
    # 前端镜像 = 多阶段构建：node 构建 dist → nginx:1.27-alpine COPY dist
    image: steadtrack/web:${TAG:-latest}
    build:
      context: ./frontend
      dockerfile: Dockerfile
    restart: unless-stopped
    ports:
      - "443:443"
      - "80:80"            # 仅用于 301 → https，可关闭
    volumes:
      - ./deploy/nginx/nginx.conf:/etc/nginx/nginx.conf:ro
      - ./deploy/nginx/conf.d:/etc/nginx/conf.d:ro
      - ./deploy/certs:/etc/nginx/certs:ro
    depends_on:
      api:
        condition: service_healthy
    healthcheck:
      test: ["CMD", "wget", "-qO-", "http://127.0.0.1/healthz"]
      interval: 30s
      timeout: 5s
      retries: 3
    networks: [steadtrack_net]
    logging: *default-logging

  api:
    image: steadtrack/api:${TAG:-latest}
    build:
      context: ./backend
      dockerfile: Dockerfile
    restart: unless-stopped
    environment:
      TZ: Asia/Shanghai
      SPRING_PROFILES_ACTIVE: prod
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/steadtrack?options=-c%20TimeZone%3DAsia%2FShanghai
      SPRING_DATASOURCE_USERNAME: steadtrack
      SPRING_DATASOURCE_PASSWORD: ${POSTGRES_PASSWORD}
      STEADTRACK_JWT_SECRET: ${JWT_SECRET}
      STEADTRACK_JWT_ACCESS_TTL: PT2H
      STEADTRACK_JWT_REFRESH_TTL: P7D
      STEADTRACK_ADMIN_PASSWORD_HASH: ${ADMIN_PASSWORD_HASH}
      STEADTRACK_TIMEZONE: Asia/Shanghai
      STEADTRACK_STATS_REBUILD_MONTHS: "24"
      JAVA_TOOL_OPTIONS: "-Duser.timezone=Asia/Shanghai -XX:MaxRAMPercentage=75 -XX:+UseG1GC"
    expose: ["8080"]
    depends_on:
      postgres:
        condition: service_healthy
    healthcheck:
      test: ["CMD", "wget", "-qO-", "http://127.0.0.1:8080/actuator/health"]
      interval: 20s
      timeout: 5s
      retries: 5
      start_period: 60s
    networks: [steadtrack_net]
    logging: *default-logging

  postgres:
    image: postgres:16-alpine
    restart: unless-stopped
    environment:
      TZ: Asia/Shanghai
      PGTZ: Asia/Shanghai
      POSTGRES_DB: steadtrack
      POSTGRES_USER: steadtrack
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD}
    command:
      - postgres
      - -c
      - timezone=Asia/Shanghai
      - -c
      - log_timezone=Asia/Shanghai
      - -c
      - max_connections=100
      - -c
      - shared_buffers=512MB
      - -c
      - work_mem=16MB
      - -c
      - maintenance_work_mem=128MB
    volumes:
      - pgdata:/var/lib/postgresql/data
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U steadtrack -d steadtrack"]
      interval: 10s
      timeout: 5s
      retries: 5
    networks: [steadtrack_net]
    logging: *default-logging

  backup:
    image: postgres:16-alpine
    restart: unless-stopped
    environment:
      TZ: Asia/Shanghai
      PGHOST: postgres
      PGDATABASE: steadtrack
      PGUSER: steadtrack
      PGPASSWORD: ${POSTGRES_PASSWORD}
      BACKUP_KEEP_DAYS: "14"
      BACKUP_DIR: /backups
    volumes:
      - backups:/backups
      - ./deploy/backup/backup.sh:/usr/local/bin/backup.sh:ro
      - ./deploy/backup/entrypoint.sh:/usr/local/bin/entrypoint.sh:ro
    entrypoint: ["/bin/sh", "/usr/local/bin/entrypoint.sh"]
    depends_on:
      postgres:
        condition: service_healthy
    networks: [steadtrack_net]
    logging: *default-logging

networks:
  steadtrack_net:
    driver: bridge

volumes:
  pgdata:
  backups:
```

补充说明：

- 前端镜像 `steadtrack/web:<tag>` 用多阶段构建（`node:22-alpine` 构建 → `nginx:1.27-alpine` 拷贝 `dist`），与后端镜像独立打 tag、独立回滚；`docker-compose.yml` 里 nginx 服务即该镜像，无需额外卷挂载静态文件。
- 前端 `Dockerfile` 骨架：

```dockerfile
FROM node:22-alpine AS build
WORKDIR /app
COPY package*.json ./
RUN npm ci
COPY . .
RUN npm run build            # 产出 /app/dist

FROM nginx:1.27-alpine
COPY --from=build /app/dist /usr/share/nginx/html
# nginx.conf 由 compose 挂载覆盖，镜像内保留默认即可
```

- `api` 用 `expose` 而非 `ports`，确保不映射到宿主。
- 所有服务 `restart: unless-stopped`；`postgres` 与 `backup` 不设 `ports`。
- 资源限制（单机建议）：`api` `mem_limit: 1g`，`postgres` `mem_limit: 2g`（compose v2 支持 `deploy.resources.limits`，非 swarm 模式下需 `mem_limit`；**未验证** 具体 compose 版本的字段行为，落地核对）。

### 9.2 nginx 配置要点

```nginx
# deploy/nginx/conf.d/steadtrack.conf
map $http_x_request_id $req_id {
    default $http_x_request_id;
    ""      $request_id;
}

server {
    listen 80;
    server_name _;
    return 301 https://$host$request_uri;
}

server {
    listen 443 ssl;
    http2 on;
    server_name steadtrack.example.com;          # 替换为实际域名

    ssl_certificate     /etc/nginx/certs/fullchain.pem;
    ssl_certificate_key /etc/nginx/certs/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    ssl_ciphers HIGH:!aNULL:!MD5;
    ssl_session_cache shared:SSL:10m;
    ssl_session_timeout 1d;

    add_header X-Content-Type-Options nosniff always;
    add_header X-Frame-Options DENY always;
    add_header Referrer-Policy strict-origin-when-cross-origin always;
    add_header Strict-Transport-Security "max-age=31536000" always;

    root /usr/share/nginx/html;
    index index.html;

    # ---- API 反代 ----
    location /api/ {
        proxy_pass http://api:8080;
        proxy_http_version 1.1;
        proxy_set_header Host              $host;
        proxy_set_header X-Real-IP         $remote_addr;
        proxy_set_header X-Forwarded-For   $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Request-Id      $req_id;
        proxy_read_timeout 60s;
        proxy_send_timeout 60s;
        client_max_body_size 2m;
        # 不缓存 API 响应
        add_header Cache-Control "no-store" always;
    }

    # ---- 静态资源：带 hash 的强缓存 ----
    location /assets/ {
        expires 1y;
        add_header Cache-Control "public, immutable";
        try_files $uri =404;
    }

    # ---- SPA history fallback ----
    location / {
        try_files $uri $uri/ /index.html;
    }

    # index.html 不缓存，保证发版后立即生效
    location = /index.html {
        add_header Cache-Control "no-cache, must-revalidate";
    }

    # 健康检查（给 compose healthcheck 用）
    location = /healthz {
        access_log off;
        return 200 "ok\n";
    }

    gzip on;
    gzip_vary on;
    gzip_min_length 1024;
    gzip_comp_level 6;
    gzip_types text/plain text/css application/json application/javascript
               application/xml image/svg+xml font/woff2;
}
```

要点：

- **SPA fallback**：`try_files $uri $uri/ /index.html`，否则刷新 `/projects/PAY/board` 会 404。
- **`/api` 反代**：`proxy_pass http://api:8080;`（**不带**末尾 `/`，保留 `/api/v1` 前缀，与后端 `server.servlet.context-path` 或 controller 路径一致；本项目 controller 已含 `/api/v1`，故不带斜杠）。
- **gzip**：只压文本类型；图片/字体已压缩，不重复压。
- **缓存**：`/assets/*` 一年 immutable（Vite 产物带 content hash）；`index.html` no-cache。
- **安全头**：HSTS、nosniff、DENY frame；CSP 视 Element Plus 内联样式情况在 M2 再加（**未验证** 是否需要 `style-src 'unsafe-inline'`）。
- **请求体上限** 2 MB（评论 Markdown 足够）；导出是响应体，不受此限。

### 9.3 备份任务

#### 9.3.1 脚本

```bash
#!/bin/sh
# deploy/backup/backup.sh
set -eu
STAMP=$(date +%Y%m%d-%H%M%S)
FILE="${BACKUP_DIR}/steadtrack-${STAMP}.dump"

echo "[backup] start ${FILE}"
pg_dump -Fc --no-owner --no-privileges -f "${FILE}.tmp"
mv "${FILE}.tmp" "${FILE}"

# 校验可读性（不恢复，只列目录）
pg_restore -l "${FILE}" > /dev/null
echo "[backup] ok $(du -h "${FILE}" | cut -f1)"

# 保留策略：删除超过 N 天的
find "${BACKUP_DIR}" -name 'steadtrack-*.dump' -type f -mtime "+${BACKUP_KEEP_DAYS}" -print -delete

# 每周日额外保留一份「周备份」到 weeklies/（可选，防日备份被连续覆盖）
if [ "$(date +%u)" = "7" ]; then
  mkdir -p "${BACKUP_DIR}/weeklies"
  cp "${FILE}" "${BACKUP_DIR}/weeklies/"
  find "${BACKUP_DIR}/weeklies" -name 'steadtrack-*.dump' -mtime +56 -delete
fi
```

```bash
#!/bin/sh
# deploy/backup/entrypoint.sh —— 极简 cron：每日 01:30 执行
set -eu
echo "30 1 * * * /bin/sh /usr/local/bin/backup.sh >> /proc/1/fd/1 2>&1" > /etc/crontabs/root
exec crond -f -l 2
```

（`postgres:16-alpine` 基于 Alpine，自带 `crond`；**未验证** 该镜像是否包含 `crond` 与 `find -mtime` 的 busybox 实现差异，落地时 `docker run --rm postgres:16-alpine which crond` 核对。备选：用 `busybox` 镜像或宿主 cron 调 `docker exec`。）

#### 9.3.2 保留策略

| 类型 | 频率 | 保留 | 存储 |
|---|---|---|---|
| 日备份 | 每日 01:30 | 14 天 | `backups` 卷 |
| 周备份 | 每周日复制 | 8 周 | `backups/weeklies` |
| 月备份（可选） | 每月 1 日 | 12 个月 | 建议异地（对象存储/另一台机器） |

RPO ≤ 24h：日备份间隔 24h，最坏丢失 24h 数据（含当日变更）。若要求更小 RPO，需开 WAL 归档（`archive_mode=on` + `archive_command`），本期不要求。

RTO ≤ 4h 的达成路径：

1. 备份文件在本地卷，恢复不需网络传输（单机）。
2. 恢复命令一条：`pg_restore -d steadtrack --clean --if-exists -j 4 steadtrack-YYYYMMDD-HHMMSS.dump`；5000 项量级数据 < 1 MB～数十 MB，恢复 < 5 分钟。
3. 容器重建 + Flyway 校验 + 健康检查 < 15 分钟。
4. 剩余 3.5h 为缓冲，用于定位问题与验证。

#### 9.3.3 恢复演练步骤（每季度一次，写入运维手册）

```bash
# 0. 准备：另起一个临时库，绝不在生产库上试
docker compose exec postgres createdb -U steadtrack steadtrack_restore_test

# 1. 恢复
docker compose exec -T postgres \
  pg_restore -U steadtrack -d steadtrack_restore_test --no-owner --no-privileges \
  /backups/steadtrack-20261206-013000.dump

# 2. 校验（行数与关键约束）
docker compose exec postgres psql -U steadtrack -d steadtrack_restore_test -c "
  SELECT 'app_user' t, count(*) FROM app_user
  UNION ALL SELECT 'project', count(*) FROM project
  UNION ALL SELECT 'work_item', count(*) FROM work_item
  UNION ALL SELECT 'work_item_event', count(*) FROM work_item_event;"

# 3. 校验 Flyway 版本一致
docker compose exec postgres psql -U steadtrack -d steadtrack_restore_test \
  -c "SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 3;"

# 4. 抽样比对（与生产同一条 SQL，结果应一致）
docker compose exec postgres psql -U steadtrack -d steadtrack_restore_test \
  -c "SELECT count(*) FROM work_item WHERE deleted_at IS NULL AND closed_at >= '2026-12-01';"

# 5. 清理
docker compose exec postgres dropdb -U steadtrack steadtrack_restore_test
```

演练记录表（日期、备份文件、行数比对、耗时、结论）存入 `docs/ops/restore-drill.md`。**未做过演练 = 未验证**，M2 出口前必须完成一次。

#### 9.3.4 备份告警（轻量）

- 备份脚本失败 → 容器退出码非 0，`restart: unless-stopped` 不会重启一次性任务（entrypoint 是 crond，脚本失败不影响容器）。需在脚本内写失败标记文件，并在 `api` 的 `/actuator/health` 之外增加 `GET /api/v1/admin/backup-status`（读标记文件/最近备份时间），供外部监控轮询。
- 更简单：备份成功后 `touch /backups/.last_success`；监控检查该文件 mtime < 26h。M2 接入。

### 9.4 日志与 traceId

```yaml
# logback-spring.xml 关键片段
<appender name="JSON" class="ch.qos.logback.core.ConsoleAppender">
  <encoder class="net.logstash.logback.encoder.LogstashEncoder">
    <includeMdcKeyName>traceId</includeMdcKeyName>
    <includeMdcKeyName>userId</includeMdcKeyName>
    <customFields>{"app":"steadtrack-api"}</customFields>
  </encoder>
</appender>
<root level="INFO"><appender-ref ref="JSON"/></root>
```

- `TraceIdFilter`：`MDC.put("traceId", resolved)`，`finally` 中 `MDC.clear()`（线程池复用必须清理，否则串号）。
- `userId`：JWT 解析成功后 `MDC.put("userId", ...)`。
- 统计任务：`MDC.put("traceId", "job-stats-" + timestamp)`。
- 日志落盘：容器 `json-file` driver，`max-size 20m × 5`；生产若需长期保留，接 Loki/ELK（本期不做，M3 评估）。
- 前端错误上报：捕获 `ApiResponse.traceId`，展示在错误 Toast 的「详情」中，便于对日志。

### 9.5 环境变量清单

| 变量 | 必填 | 示例 | 说明 |
|---|---|---|---|
| `POSTGRES_PASSWORD` | 是 | 随机 32 位 | DB 密码 |
| `JWT_SECRET` | 是 | 随机 64 字节 Base64 | HS256 密钥，≥ 32 字节 |
| `ADMIN_PASSWORD_HASH` | 首次 | `$2a$12$...` | 初始管理员 BCrypt 哈希 |
| `TAG` | 否 | `v1.0.0` | 镜像标签 |
| `STEADTRACK_PUBLIC_BASE_URL` | 否 | `https://steadtrack.example.com` | 站点公开访问基址；执行器接入链接未取到请求 Host 时回退使用 |
| `STEADTRACK_DOCMOST_BASE_URL` | 否 | `https://docmost.example.com` | Docmost 外链来源基址（白名单源） |
| `STEADTRACK_DOCMOST_TOKEN` | 否 | 空 | Docmost 只读 Token；仅通过环境变量注入 |
| `STEADTRACK_STATS_REBUILD_MONTHS` | 否 | `24` | 统计回溯月数 |
| `BACKUP_KEEP_DAYS` | 否 | `14` | 日备份保留天数 |
| `SPRING_PROFILES_ACTIVE` | 否 | `prod` | — |

`.env` 文件权限 600，不入库；`.env.example` 入库（无真实值）。

## 10. 里程碑工程拆分（M0 / M1 / M2）

### 10.1 M0 骨架（出口：改状态后历史可查；并发创建编号不重复）

**后端模块**

| 模块 | 交付 |
|---|---|
| common | `ApiResponse`、`ErrorCode`、`GlobalExceptionHandler`、`TraceIdFilter`、`MybatisPlusConfig`、`JacksonConfig`、`SecurityConfig`、`JwtTokenProvider`、`JwtAuthenticationFilter`、`PermissionService`、`Etag`、`MonthRange` |
| auth | 登录、刷新、登出、锁定计数（FR-AUTH-01/02/03） |
| user | 用户 CRUD（管理员）、`/me` 资料（FR-USER-01/02）、`UserQueryPort` |
| project | 项目 CRUD、key 唯一（FR-PROJ-01）、成员管理（FR-PROJ-02）、状态配置（FR-PROJ-03）、归档（FR-PROJ-04）、`SequencePort`、`ProjectAccessPort` |
| workitem | 创建/编辑/状态流转/删除、事件追加、列表查询（基础筛选）、`GET /events`（FR-ITEM-01/02/03/07/10） |
| stats | 无 |

**前端页面**：登录页、项目列表、项目设置（成员/状态）、工作项列表（基础表格）、工作项详情（含事件时间线）、个人资料。

**迁移文件**：V1–V6 在 v1 部署时一次性应用（见 §8.4）。M0 功能依赖 V1/V2/V3/V6。

**测试**：Testcontainers 并发创建编号测试（100 线程）、登录锁定测试、权限矩阵测试（四角色 × 能力）。

**出口验证脚本**：`mvn verify` 全绿；手工：创建项目 → 创建 3 个工作项 → 改状态 → `GET /events` 看到 3 条状态事件。

### 10.2 M1 进度（出口：双人并发拖拽，后者 409 并回弹）

**后端增量**

| 模块 | 交付 |
|---|---|
| workitem | 评论（FR-ITEM-06）、父子关系与进度（FR-ITEM-05）、批量操作（FR-ITEM-08）、完整筛选 + 排序分页（FR-ITEM-09/10）、类型特有字段校验（FR-ITEM-04）、看板数据接口（按状态分组 + 泳道） |
| project | 成员变更缓存失效 |
| common | 409 响应体完善、`If-Match` 解析、`@Version` 兜底 |

**前端增量**：看板（拖拽 + 乐观更新 + 回弹）、列表筛选与 URL 同步、批量操作、评论、父子项进度、表格列配置持久化（FR-LIST-01）。

**功能启用依赖**：V4（Bug 两字段）。迁移本身已在部署时应用。

**测试**：Playwright `board-drag.spec.ts`（两个 context 模拟并发，断言第二个收到 409 且卡片回弹）；筛选 URL 往返测试；Bug 字段互斥校验（非 BUG 填 `affected_scope` 返回 400）。

**出口验证**：两个浏览器窗口同时拖同一卡片 → 一个成功、一个 409 + 回弹 + 提示。

### 10.3 M2 统计（出口：手工造跨月 + 重开数据，报表与手算完全一致）

**后端增量**

| 模块 | 交付 |
|---|---|
| stats | `IntervalRebuildService`、`DailySnapshotService`、`StatsJobScheduler`、`StatsQueryService`、`CsvExportService`、`/stats/monthly|annual|cycle|overdue`、`/stats/export` |
| workitem | `WorkItemFactQueryPort` 实现（供 stats 只读） |
| common | 统计重建管理接口（手动触发 + advisory lock） |

**前端增量**：报表页（月度柱状、年度折线、完成率、类型周期、逾期）、CSV 导出、口径说明展示（`calcVersion`）。

**功能启用依赖**：V5（统计四表）。迁移本身已在部署时应用。

**测试**（最关键）：

1. **跨月用例**：任务 2026-11-28 创建、2026-12-03 完成 → 11 月 `new_cnt` 含它、12 月 `done_cnt` 含它、11 月 `done_cnt` 不含。
2. **重开用例**：done(12-05) → doing(12-08) → done(12-20) → 12 月 `done_cnt = 2`、`done_item_cnt = 1`、`reopen_cnt = 1`；完成率分子为 1（ADR-14）；FR-STAT-04 中位数取 12-20 那次。
3. **月末 23:30**：`2026-12-31T23:30+08:00` 完成 → 归 12 月。
4. **软删保留历史**（D-05）：1 月完成、2 月删除 → 1 月 `done_cnt` 不变；2 月 1 日起 `open_cnt` 不再计入。
5. **幂等**：连续重建两次，`stat_daily` 完全一致（逐行 diff）。
6. **年度 = 12 月之和**（FR-STAT-02）。
7. **归档不参与**（D-07）：归档后改数据、跑夜间任务，`stat_daily` 不变。
8. **性能**：造 5000 项 × 24 个月数据，统计接口 P95 < 1.5 s。

**出口验证**：手工 Excel 计算与系统报表逐格比对（跨月 + 重开 + 软删各 1 例），差异为 0。

### 10.4 里程碑依赖与并行

```
M0 ──► M1 ──► M2
 │      │      │
 └──────┴──────┴──► 每个里程碑末做一次备份恢复演练（M2 出口必做）
```

- M1 的看板依赖 M0 的状态配置与工作项接口；可并行开发「筛选 URL 同步」与「评论」。
- M2 的统计依赖 M0 的事件写入格式（`field='state_id'`、`old_value/new_value` 语义）——**M0 必须冻结事件 schema**，否则 M2 重建 SQL 要改。

## 11. 测试策略

| 层 | 工具 | 范围 | 要求 |
|---|---|---|---|
| 单元 | JUnit 5 + Mockito | Service 逻辑、`Etag`、`MonthRange`、错误码映射 | 关键分支覆盖 |
| 集成 | Testcontainers PostgreSQL 16 | Repository SQL、事务回滚、并发编号、统计重建 | 每个 SQL 至少一个测试 |
| API | `@SpringBootTest` + `MockMvc` | 鉴权、权限矩阵、409、423、分页 | 四角色 × 写接口全覆盖 |
| 架构 | ArchUnit | 模块依赖矩阵（§4.1）、分层规则 | CI 阻断 |
| 前端单测 | Vitest | composable、utils、store | 覆盖率 ≥ 70% |
| E2E | Playwright | 登录、CRUD、拖拽 409、统计页 | 关键路径 |
| 契约 | openapi-typescript diff | 前后端类型一致 | CI 阻断 |
| 恢复 | 脚本 | 备份恢复演练 | 每季度 + M2 出口 |

ArchUnit 规则示例：

```java
@AnalyzeClasses(packages = "com.steadtrack")
class ModuleDependencyTest {

    @ArchTest
    static final ArchRule common_must_not_depend_on_business =
        noClasses().that().resideInAPackage("com.steadtrack.common..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("com.steadtrack.auth..", "com.steadtrack.user..",
                                "com.steadtrack.project..", "com.steadtrack.workitem..",
                                "com.steadtrack.stats..");

    @ArchTest
    static final ArchRule controllers_must_not_use_mappers =
        noClasses().that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAPackage("..repository..");

    @ArchTest
    static final ArchRule no_cross_module_internal_access =
        noClasses().that().resideOutsideOfPackage("com.steadtrack.stats..")
            .should().dependOnClassesThat().resideInAPackage("com.steadtrack.stats.internal..");
}
```

## 12. 风险与未验证项

### 12.1 需落地时核对（标注「未验证」）

| 编号 | 项 | 影响 | 核对方式 |
|---|---|---|---|
| U-01 | Java 21 与 Spring Boot 3.x 的具体兼容版本（Boot 3.3/3.4/3.5 与 Java 21/25 支持矩阵） | 构建失败或运行时告警 | 查 Spring Boot 官方 Wiki 支持矩阵 |
| U-02 | MyBatis-Plus 3.5.x 对 `@Version` + 手写 `@Update` 的交互、`OffsetDateTime` typeHandler | 乐观锁失效或时间偏移 | Testcontainers 读写往返测试 |
| U-03 | MyBatis-Plus 逻辑删除 `logic-delete-value: now()` 是否被当字面量加引号 | 删除时间错误 | 直接看生成 SQL（`logging.level.com.steadtrack=DEBUG`） |
| U-04 | `vue-draggable-plus` 最新版本与 Vue 3.5 兼容性 | 拖拽不可用 | npm 安装 + 冒烟 |
| U-05 | axios 拦截器返回 `res.data` 后 TS 类型定义兼容写法 | 类型报错 | 落地首日 `vue-tsc` 验证 |
| U-06 | `postgres:16-alpine` 是否含 `crond`、`find -mtime` 行为 | 备份不执行 | `docker run --rm postgres:16-alpine which crond` |
| U-07 | nginx `$request_id` 可用性 | traceId 断链 | `nginx -V` + 实际请求头检查 |
| U-08 | Element Plus 在 CSP 下是否需要 `style-src 'unsafe-inline'` | 样式失效或 CSP 放宽 | M2 加 CSP 时验证 |
| U-09 | `openapi-typescript` 对 springdoc 生成的 `oneOf`/`nullable` 处理 | 生成类型不精确 | 生成后人工抽查关键 schema |
| U-10 | compose `mem_limit` 在所用 compose 版本的行为 | 资源限制不生效 | `docker compose config` 校验 |
| U-11 | 统计重建在 5000 项 × 24 月数据下的实际耗时 | 夜间任务超时 | M2 压测 |
| U-12 | PostgreSQL `GENERATED ALWAYS AS ... STORED` 不支持 `now()`（已在 §6.3 修正为普通列） | — | 已修正，落地按普通列实现 |
| U-13 | `clock_timestamp()` 作为列默认值的精度与并发并列 | 事件排序不稳定 | 集成测试同毫秒双事件 |
| U-14 | Spring Security 6 中 `@PreAuthorize` 的 `AccessDeniedException` 是否被 `ExceptionTranslationFilter` 先行捕获 | 403 响应体格式不一致 | 集成测试断言 JSON 结构 |
| U-15 | `INSERT ... ON CONFLICT ... DO UPDATE` 在 `SET` 中引用别名 `la.*` 的语义（PG 9.5+ 支持 `INSERT INTO t AS alias`） | 登录失败计数错误 | 集成测试：连续 6 次错误密码，断言第 5 次后 locked |
| U-16 | HikariCP 下 advisory lock 的连接归属（见 §6.7） | 锁泄漏，统计任务永久跳过 | 集成测试：并发触发两次重建，断言第二次被拒且第一次完成后可再次获取 |
| U-17 | `pg_try_advisory_lock(bigint)` 与 `hashtext()` 返回 int4 的类型匹配 | 函数重载选错、锁 key 不一致 | 显式 `hashtextextended(text, 0)` 返回 bigint，或固定常量 key |
| U-18 | Vue Router 4 对重复 query key（`?type=BUG&type=TASK`）的解析与 `router.replace` 序列化 | 多值筛选丢失 | Vitest 单测 `useItemFilter` 往返 |

### 12.2 设计层面的已知风险

| 风险 | 等级 | 应对 |
|---|---|---|
| 统计口径歧义 | 已关闭 | 2026-12-06 评审定稿，见 §12.3 与《评审决策记录》；口径变更须递增 `calc_version` |
| 日粒度去重列被误当月度可加 | 中 | `done_item_cnt` 仅用于单日指标，月度分子必须从区间表现算（ADR-14）；代码注释与页面均须注明 |
| 黑名单点查拖慢写接口 | 低 | 主键点查 < 1 ms；M2 压测确认，超标再评估 ≤5 s 进程内缓存 |
| 归档项目统计冻结后数据仍可被改动 | 低 | 归档项目只读（FR-PROJ-04）；如需刷新走管理员手动重建 |
| 删除→恢复跨期统计偏高 | 中 | 本期重建用 `deleted_at` 单值，恢复后删除期间计入原状态；M1 改为按 `deleted`/`restored` 事件对区间二次切分，并补恢复场景测试 |
| 单机无高可用 | 中 | 需求已接受；维护窗口提前通知；备份可快速重建 |
| 事件表长期膨胀 | 中 | 分区预案（V7）；归档策略 M3 评估 |
| 前端角色缓存 60s 导致权限提示延迟 | 低 | 后端强制校验；前端仅 UX |
| `@Scheduled` 与手动重建并发 | 低 | advisory lock + `5020` 409 |
| 时区配置遗漏（如某处用 `LocalDateTime`） | 中 | Code Review 检查 + ArchUnit 禁止 `LocalDateTime` 作为实体时间字段（可加规则） |

### 12.3 评审决策结论（2026-12-06 已定稿）

全部待确认项已决策，详见 `docs/2026-12-06-SteadTrack-评审决策记录.md`：

| 议题 | 决策 | 本文落点 |
|---|---|---|
| 完成率分子 | 去重工作项数；月度分子从区间表现算（ADR-14） | §6.8 FR-STAT-03 |
| 平均周期 | 按最终完成 | §6.8 FR-STAT-04 |
| 软删除历史 | 保留删除前数据 | §5.7.3、§6.5.2 |
| 登出后 access token | 立即失效（黑名单 + token_epoch） | §5.1.5 |
| 归档项目 | 不参与夜间重建，归档时做一次最终重建 | §6.7 |
| `state_category` 冗余 | 不冗余 | §8.2 |
| 独立 `audit_log` | 本期不做 | §5.9 |
| Bug 影响范围/修复版本 | 纳入 v1 | §8.2、V4 |
| 逾期率 | 逾期数 / 当前未完成数 | §6.8 FR-STAT-06 |

**遗留的未验证项**见 §12.1，不因本次决策消失；其中 U-11（5000 项 × 24 月重建耗时）与新增的「黑名单点查对 P95 的影响」需在 M2 压测确认。

## 13. 附录

### 13.1 需求 ID 到设计章节对照

| 需求 ID | 设计章节（本文） |
|---|---|
| FR-AUTH-01/02/03 | §5.1 |
| FR-USER-01/02 | §4.2（user 模块）、§7.2（/users、/me） |
| FR-PROJ-01/02/03/04 | §5.2、§5.6.3、§4.2（project 模块） |
| FR-ITEM-01 | §5.6（编号）、§5.5（事务） |
| FR-ITEM-02 | §5.3（乐观锁） |
| FR-ITEM-03 | §5.5（事件同事务） |
| FR-ITEM-04 | §8.2（`ck_item_severity` + `ck_item_bug_fields` 约束，见 V4） |
| FR-ITEM-05 | §4.2（`ProgressService`） |
| FR-ITEM-06 | §7.1（`CommentThread`）、§8.2（comment 表） |
| FR-ITEM-07 | §5.7（软删除） |
| FR-ITEM-08 | §5.5（批量逐条事务） |
| FR-ITEM-09 | §7.7（URL 同步） |
| FR-ITEM-10 | §8.3（索引）、§7.4（queryKey 含分页） |
| FR-BOARD-01/02/03 | §7.6（拖拽） |
| FR-LIST-01 | §7.4.3（preferences）、§8.2（user_preference） |
| FR-STAT-01 ~ 08 | §6.8 |
| FR-EXPORT-01 | §6.10 |
| 需求 §9 性能 | §8.3、§6.5.2 |
| 需求 §9 数据（RPO/RTO） | §9.3 |
| 需求 §10.3 部署 | §9.1、§9.2 |

### 13.2 关键文件清单（落地时创建）

```
backend/pom.xml
backend/Dockerfile
backend/src/main/resources/application.yml
backend/src/main/resources/application-prod.yml
backend/src/main/resources/db/migration/V1__baseline.sql ... V7__event_partition.sql
backend/src/main/java/com/steadtrack/SteadTrackApplication.java
backend/src/main/java/com/steadtrack/common/...（见 §4.2）
backend/src/test/java/com/steadtrack/arch/ModuleDependencyTest.java
frontend/package.json
frontend/vite.config.ts
frontend/src/api/client.ts
frontend/src/router/guards.ts
frontend/src/features/board/useBoardDrag.ts
deploy/nginx/nginx.conf
deploy/nginx/conf.d/steadtrack.conf
deploy/backup/backup.sh
deploy/backup/entrypoint.sh
docker-compose.yml
.env.example
docs/ops/restore-drill.md
```

### 13.3 术语

| 术语 | 含义 |
|---|---|
| 区间（interval） | 工作项处于同一状态类别的连续时间段 |
| 日快照（stat_daily） | 按日、项目、类型聚合的统计行 |
| 事实源 | `work_item_event`，只追加，其他统计表可重建 |
| 口径版本（calc_version） | 统计规则版本号，变更时递增，历史可按旧版重算 |
| 泳道 | 看板按负责人/模块分组的横向分组 |

---

**文档结束**。本文与需求文档同步评审；§12.3 的 5 项已在 2026-12-06 评审闭环，见《评审决策记录》。

