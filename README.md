# SteadTrack

SteadTrack 是一个轻量级项目管理与协作平台，覆盖项目、成员、工作项、看板、统计报表、CSV 导出、站内通知、@提醒、迭代/里程碑、工时登记、BUG 验收流程，以及可选的 AI 自动化执行器与联合迭代发布能力。

## 核心功能

- **项目与工作项**：多项目隔离、工作流状态机、多级父子层级、工作项关联与评论、@提醒、Markdown 描述与文档外链识别。
- **协作与进度视图**：看板拖拽、迭代/里程碑管理、阶段任务分配与工时统计、个人工作台与模糊搜索。
- **统计与导出**：月度/年度报表、工时与验收统计、CSV 导出。
- **安全与访问控制**：JWT Access/Refresh 双令牌（支持并发刷新宽限期与主动吊销）、Personal Access Token（`steadtrack_pat_`）、项目级 RBAC、默认拒绝安全头与 CSP。
- **通知通道**：站内通知中心，可选 SMTP 异步邮件通知（默认关闭）。
- **AI 自动化（可选，默认关闭）**：通过 `STEADTRACK_AI_ENABLED` 开启，支持外部执行器节点注册、任务队列租约、预检与合并发布编排（客户端见 `tools/ai-executor/`）。

## 技术栈

| 层 | 技术 | 锁定版本 |
|---|---|---|
| 后端 | Spring Boot | 3.5.16 |
| 后端 | Java（Temurin） | 21 |
| 前端 | Vue | 3.5.47 |
| 前端 | Vite | 8.4.1 |
| 前端 | TypeScript | 5.9.3 |
| 数据库 | PostgreSQL | 16（`postgres:16-alpine`） |
| 入口 | nginx | 1.27-alpine（前端镜像运行层） |

## 目录结构

```text
steadtrack/
├─ backend/                 # Spring Boot 3.5 / Java 21 后端 API（com.steadtrack）
├─ frontend/                # Vue 3.5 + Vite + TypeScript strict 前端
├─ db/migration/            # Flyway 迁移源文件（与 backend/steadtrack-bootstrap/src/main/resources/db/migration 同步）
├─ deploy/
│  ├─ nginx/                # nginx 主配置与站点配置示例
│  ├─ backup/               # PostgreSQL 定时备份脚本
│  └─ certs/                # TLS 证书挂载点（不入库）
├─ plugins/                 # 外部集成插件目录（运行时加载，jar 不入库）
├─ tools/ai-executor/       # 可选远程 AI 执行器客户端（Python 标准库）
├─ docs/                    # 架构设计、数据库设计、部署手册与执行器契约
├─ .github/                 # CI 工作流、Issue/PR 模板
├─ docker-compose.yml       # Docker Compose 部署编排
├─ .env.example             # 环境变量模板（仅含占位符）
└─ LICENSE                  # MIT License
```

## 快速开始（本地开发）

### 1. 环境准备

- JDK 21（配置 `JAVA_HOME` 并加入 `PATH`）
- Maven 3.9+
- Node.js >= 22.12.0（推荐 24）
- Docker（运行后端 Testcontainers 集成测试或 Docker Compose 部署时需要）
- Python 3.9+（仅在使用/测试 `tools/ai-executor` 时需要）

验证 Java 环境：

```bash
java -version
```

### 2. 后端

```bash
cd backend
mvn test            # 编译 + 单元测试 + ArchUnit 架构守护
mvn verify          # 编译、单测、ArchUnit、Testcontainers 集成测试与 70% 汇总行覆盖率检查
# 可执行包位于 backend/steadtrack-bootstrap/target/steadtrack-api.jar
```

集成插件从 `plugins/` 只读加载。启用 `STEADTRACK_PLUGINS_VERIFY_CHECKSUM=true` 时，在插件旁提供同名 `.jar.sha256` 文件，首列为可信发布方的 SHA-256 摘要。仅部署可信插件，PF4J 的类加载隔离不提供进程沙箱。

托管凭据前，通过部署环境注入 `STEADTRACK_INTEGRATION_MASTER_KEY`（32 字节随机密钥的 Base64 编码）和 `STEADTRACK_INTEGRATION_ACTIVE_KEY_VERSION`。轮换时通过 Spring 配置 `steadtrack.integrations.crypto.master-keys[版本号]` 保留旧密钥，直到对应凭据和 Webhook 密钥全部重写。

### 3. 前端

```bash
cd frontend
npm ci              # 安装锁定依赖
npm run typecheck   # vue-tsc --noEmit
npm run lint        # ESLint（零警告）
npm run test        # Vitest 单元测试
npm run build       # 生产构建，产物位于 dist/
```

### 4. OpenAPI 类型生成

后端本地启动（默认 `http://localhost:8080`）后：

```bash
cd frontend
npm run openapi:generate   # 更新 src/api/generated/schema.d.ts
```

生成文件受 CI `openapi-diff` 检查保护，请勿手动编辑。

## Docker Compose 部署

```bash
cp .env.example .env
# 编辑 .env，替换全部 CHANGE_ME_* 占位符（必须使用强随机值与合法 BCrypt 哈希）
docker compose up -d --build
```

默认只暴露宿主 `443` / `80` 端口，`api` 与 `postgres` 仅在内部网络 `steadtrack_net` 可达。完整部署与备份说明见 [docs/deployment.md](docs/deployment.md)。

## API 用法示例

服务健康检查（匿名只读，按 IP 限流）：

```bash
curl https://steadtrack.example.com/api/v1/steadtrack/health
```

使用 Personal Access Token（`steadtrack_pat_xxx`）调用 REST API：

```bash
curl -H "Authorization: Bearer steadtrack_pat_xxx" \
  https://steadtrack.example.com/api/v1/projects/PAY/work-items

curl -X PATCH -H "Authorization: Bearer steadtrack_pat_xxx" \
  -H "Content-Type: application/json" \
  -d '{"title":"Updated title"}' \
  https://steadtrack.example.com/api/v1/work-items/PAY-1
```

## 文档

- [架构设计](docs/architecture.md)
- [数据库设计](docs/database.md)
- [部署手册](docs/deployment.md)
- [AI 执行器契约](docs/ai-executor-contract.md)
- [变更日志](CHANGELOG.md)

## 如何贡献

欢迎提交 Issue 和 Pull Request！请在参与前阅读以下文档：

- [贡献指南](CONTRIBUTING.md)
- [行为准则](CODE_OF_CONDUCT.md)
- [安全策略](SECURITY.md)

基本流程：

1. Fork 本仓库并基于 `main` 创建功能分支。
2. 完成修改后，确保后端、前端及（如涉及）`tools/ai-executor` 测试通过。
3. 提交 PR 并按模板说明改动范围、验证方式与影响面。

## 许可证

本项目基于 [MIT License](LICENSE) 开源。
