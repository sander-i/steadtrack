# Windows PowerShell 执行器（`win-gemini` / `agy-auto-executor-ps1`）

本目录纳管部署在 Windows 执行机上的 Antigravity PowerShell 执行器脚本，避免生产目录与仓库漂移。

- `daemon.ps1`：当前生产基线 `version=2.1.0`（原始来源：`%USERPROFILE%\.steadtrack-executor\daemon.ps1`，sha256 `a8a626255659a9b52c6f6e043caa02f11307ee37c98ed7baa3c220e0a9474dc6`）。
- 冲突错误码：与后端及 Python 执行器统一使用 `AI_RELEASE_CONFLICT`。
- 凭据与配置：全部通过运行目录下的 `config.env` 读取，**严禁向本目录提交任何 token、密码或证书文件**。
- 与 `backend/src/main/resources/enroll/daemon.ps1` 的区别：仓库 `enroll/daemon.ps1` 仅为轻量心跳脚本（`heartbeat-ps1`），本目录 `daemon.ps1` 为完整自动领取与执行守护脚本。
