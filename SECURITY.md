# 安全策略（Security Policy）

## 支持的版本

| 版本 | 安全更新支持 |
|---|---|
| `main` / `0.1.x` | 支持 |

## 报告安全漏洞

**请勿通过公开的 GitHub Issue、Discussion 或 Pull Request 报告安全漏洞。**

如果你在 SteadTrack 中发现了潜在的安全漏洞，请优先通过 GitHub **Private Vulnerability Reporting** 提交私密报告：

- [提交私密安全公告](https://github.com/sander-i/steadtrack/security/advisories/new)

请在报告中尽量包含以下信息，以便维护者快速定位与修复：

- 漏洞类型与受影响的模块/文件/接口路径
- 复现步骤或最小 PoC（请勿附带真实凭据或生产数据）
- 潜在影响范围与严重程度评估
- 如有可能，可附带修复建议

## 响应预期

本项目由维护者尽力而为进行维护：

- 通常会在收到报告后 **7 个工作日内** 确认收到并给出初步评估。
- 确认有效后，我们将尽快准备修复版本并协调披露时间；修复发布后会在公告或变更日志中说明影响与升级方式。

## 部署安全提示

- 生产环境必须通过环境变量注入强随机的 `STEADTRACK_JWT_SECRET`、`POSTGRES_PASSWORD` 以及 `STEADTRACK_ADMIN_PASSWORD_HASH`。
- 严禁将包含真实凭据的 `.env` 或 TLS 私钥文件提交至版本库。
- `application-dev.yml` 中的开发默认配置仅限本地开发使用，禁止用于任何共享或生产环境。
