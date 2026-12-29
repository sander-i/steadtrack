# Changelog

本项目的所有重要变更都将记录在此文件中。

格式基于 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [0.1.0] - 2026-12-28

### Added

- 初始开源版本发布（以 **SteadTrack** 品牌发布，MIT License）。
- 核心项目管理能力：项目、成员与角色权限、工作流状态机、多级工作项、看板、迭代/里程碑、工时登记与 BUG 验收流程。
- 统计报表与 CSV 导出（月度/年度报表、工时与验收统计）。
- 站内通知中心、@提醒及可选 SMTP 异步邮件通知通道。
- 认证与安全：JWT 双令牌轮换与黑名单吊销、Personal Access Token（`steadtrack_pat_`）、健康检查限流接口 `/api/v1/steadtrack/health`。
- 可选 AI 自动化模块与外部执行器客户端（`tools/ai-executor/`），默认关闭（`STEADTRACK_AI_ENABLED=false`）。
- 开源社区与合规基线文档：`README.md`、`CONTRIBUTING.md`、`CODE_OF_CONDUCT.md`、`SECURITY.md`、Issue/PR 模板及 GitHub Actions CI。
