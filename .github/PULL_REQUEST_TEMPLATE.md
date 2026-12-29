## 变更摘要

<!-- 简洁说明本次 PR 做了什么、为什么做。 -->

## 改动类型

- [ ] Bug 修复（`fix`）
- [ ] 新功能（`feat`）
- [ ] 文档更新（`docs`）
- [ ] 重构/清理（`refactor` / `chore`）
- [ ] 测试补充（`test`）

## 验证结果

<!-- 请贴出实际运行过的命令与结果；未验证项请明确标注「未验证」。 -->

- [ ] 后端：`cd backend && mvn -B test`（或 `mvn -B verify`）
- [ ] 前端：`cd frontend && npm run typecheck && npm run lint && npm run test && npm run build`
- [ ] 执行器：`cd tools/ai-executor && python3 -m unittest discover -s tests`（如涉及）
- [ ] 若修改后端 API/DTO，已重新生成并提交 `frontend/src/api/generated/schema.d.ts`

## 合规与安全自查

- [ ] 未包含任何真实密钥、令牌、私钥、`.env` 或内部/个人敏感信息
- [ ] 新增手写源文件包含 `SPDX-License-Identifier: MIT`
- [ ] 如涉及数据库迁移，已同步更新 `db/migration/` 与 `backend/src/main/resources/db/migration/`
