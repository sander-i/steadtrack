# 贡献指南（Contributing Guide）

感谢你关注并参与 SteadTrack！以下规范旨在帮助协作保持高效与可维护。

## 开发环境

- JDK 21 & Maven 3.9+
- Node.js >= 22.12.0 & npm
- Docker（运行后端 `*IT.java` 集成测试与 Compose 栈需要）
- Python 3.9+（仅 `tools/ai-executor` 需要）

## 分支与提交规范

- 默认分支为 `main`，请基于 `main` 创建功能或修复分支（如 `feat/...`、`fix/...`、`docs/...`）。
- 推荐采用 Conventional Commits 提交格式，例如：
  - `feat(workitem): support custom filter presets`
  - `fix(auth): handle concurrent refresh rotation`
  - `docs: clarify deployment env variables`
- 严禁提交真实密钥、令牌、证书私钥、`.env` 文件或包含个人敏感信息/内网地址的配置与文档。

## 本地验证清单

在提交 PR 前，请根据改动范围运行对应检查：

```bash
# 后端（单元测试 + ArchUnit）
cd backend && mvn -B test
# 若本地已启动 Docker，建议跑完整验证
mvn -B verify

# 前端
cd frontend
npm ci
npm run typecheck
npm run lint
npm run test
npm run build

# AI 执行器（如改动 tools/ai-executor）
cd tools/ai-executor
python3 -m unittest discover -s tests
```

若修改了后端 REST 接口或 DTO，请在本地启动后端后运行 `npm run openapi:generate` 并一并提交更新后的 `frontend/src/api/generated/schema.d.ts`。

## 代码与文档约定

- **Java**：遵循项目现有包分层（由 ArchUnit 规则守护），合理使用 Record / Optional / Stream，公共 API 补充清晰 Javadoc。
- **Vue / TypeScript**：使用 Vue 3 `<script setup lang="ts">`，严禁使用 `any`，接口参数与组件 Props 需声明明确类型。
- **SQL / Flyway**：修改迁移时同步维护 `backend/src/main/resources/db/migration/` 与根 `db/migration/`。
- **许可证头**：新增手写源文件请保留 `SPDX-License-Identifier: MIT` 标识。

## Pull Request 流程

1. 确保 PR 聚焦单一主题，变更尽量小而清晰。
2. 完整填写 [PR 模板](.github/PULL_REQUEST_TEMPLATE.md)，贴出实际执行的测试结果，未验证项请如实说明。
3. 确保 CI（`Backend / mvn verify`、`Frontend`、`OpenAPI types diff`）全部通过。

## 行为准则

参与本项目即表示你同意遵守 [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)。

## 授权说明

向本项目提交的任何贡献，默认按仓库根目录 [LICENSE](LICENSE)（MIT License）授权。
