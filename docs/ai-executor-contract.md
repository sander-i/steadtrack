# 联合迭代发布无状态执行器通信契约（JSON Schema）

> **注意**：本文件仅覆盖联合迭代发布无状态执行器（`/api/v1/release/executor/runs/*`），不涉及 AI 任务队列；AI 任务执行器（regent）协议见 `docs/ai-executor-regent-protocol.md`。

**版本**：v1.0（Wave 1 冻结契约）  
**对应后端 DTO**：`com.steadtrack.release.dto.ReleaseExecutorDtos`  
**对应数据库表**：`joint_iteration_run`、`joint_iteration_revision`、`joint_iteration_conflict_resolution`、`joint_iteration_release_snapshot`

---

## 1. 协议总览与安全铁律

1. **执行器无状态原则**：底层执行器（Python Agent / CI Runner）仅消费编排器派发的 5 类原子作业，不持有发布状态机，不得自审或降级风险等级。
2. **认证与节点准入**：
   - 所有接口统一挂载于 `/api/v1/release/executor/runs/*`，仅接受执行器 Service Token（`Authorization: Bearer <nodeToken>`）。
   - 执行节点需满足 `status != DISABLED` 且 `allow_release_runs = true` 方可领取发布作业；非 `claim` 接口必须严格校验 `lease_owner == principal.nodeName` 且作业处于 `RUNNING`。
3. **分支写保护白名单（`gitops.py` 强制拦截，越界抛不可重试 `BRANCH_PROTECTED`）**：
   - `RELEASE_PRECHECK`：**只读**，禁止对任何本地或远端分支执行写/推操作（全部在内存 `git merge-tree --write-tree` 模拟）。
   - `RELEASE_RESOLVE`：仅允许写 `resolve/ji-<jointIterationId>/<itemKey>/r<revision>`，严禁写入 `source_branch`、`base_ref` 或 `integration/*`。
   - `RELEASE_BUILD_VERIFY`：仅允许写只读集成候选分支 `integration/ji-<jointIterationId>/r<revision>`，且仅构建推送一次。
   - `RELEASE_PUBLISH`：仅允许在严格断言 `base_sha` 与 `verified_tree_sha` 一致后原子合并到 `base_ref`、打不可变标签 `release/JI-<id>-r<rev>` 并清理临时集成分支。
   - `RELEASE_ROLLBACK`：仅允许写 `rollback/ji-<jointIterationId>/<timestamp>` 经快速通道回滚合入 `base_ref` 并打 `rollback/JI-<id>` 标签。
4. **幂等与防重入**：
   - `complete` 与 `fail` 均携带 `attemptKey`（如 `run-<runId>-attempt-<attempt>`），服务端在同一终态重复回调时返回 `idempotentReplay = true` 与既有响应，禁止重复推进状态机。
5. **响应信封**：所有端点返回平台标准 `ApiResponse<T>`（`{ code, message, data, traceId }`）。

---

## 2. 调度端点契约（`/api/v1/release/executor/runs/*`）

### 2.1 `POST /api/v1/release/executor/runs/claim`
领取一个可执行发布作业并获取租约。

**请求体（可选）**：
```json
{
  "supportedRunTypes": ["RELEASE_PRECHECK", "RELEASE_RESOLVE", "RELEASE_BUILD_VERIFY", "RELEASE_PUBLISH", "RELEASE_ROLLBACK"],
  "projectIds": []
}
```

**响应 `data`（无待处理作业时 `data` 为 `null`）**：
```json
{
  "id": "501",
  "runType": "RELEASE_PRECHECK",
  "jointIterationId": "12",
  "jointIterationKey": "JI-12",
  "revisionId": "34",
  "revision": 3,
  "projectId": "101",
  "projectKey": "STEADTRACK",
  "attempt": 1,
  "leaseExpiresAt": "2026-12-28T14:05:00+08:00",
  "payload": {}
}
```

### 2.2 `POST /api/v1/release/executor/runs/{id}/heartbeat`
续租当前 `RUNNING` 作业并查询是否收到取消信号。

**请求体（可选）**：
```json
{
  "phase": "MERGE_TREE_SIMULATION",
  "progressPercent": 60,
  "message": "正在模拟第 2/3 个成员合并树"
}
```

**响应 `data`**：
```json
{
  "runId": "501",
  "cancelRequested": false,
  "leaseExpiresAt": "2026-12-28T14:07:00+08:00"
}
```

### 2.3 `POST /api/v1/release/executor/runs/{id}/events`
上报执行过程中的结构化审计事件并顺便续租。

**请求体**：
```json
{
  "eventType": "PRECHECK_STEP",
  "message": "发现 Flyway 迁移版本冲突或文件重叠",
  "data": { "memberItemKey": "STEADTRACK-44" },
  "seq": 2
}
```

**响应 `data`**：
```json
{
  "runId": "501",
  "cancelRequested": false,
  "leaseExpiresAt": "2026-12-28T14:07:00+08:00"
}
```

### 2.4 `POST /api/v1/release/executor/runs/{id}/complete`
上报作业执行成功及对应作业类型的结构化 `result`。

**请求体**：
```json
{
  "attemptKey": "run-501-attempt-1",
  "summary": "L1/L2 预检通过",
  "logTail": "...",
  "result": {}
}
```

**响应 `data`**：
```json
{
  "runId": "501",
  "status": "SUCCEEDED",
  "runType": "RELEASE_PRECHECK",
  "jointIterationId": "12",
  "revision": 3,
  "nextState": "BUILDING",
  "idempotentReplay": false
}
```

### 2.5 `POST /api/v1/release/executor/runs/{id}/fail`
上报作业失败原因；`retryable = false`（如 `BRANCH_PROTECTED`、`TREE_SHA_MISMATCH`、`BASE_SHA_DRIFT`）将直接进入失败态，不再重试。

**请求体**：
```json
{
  "attemptKey": "run-501-attempt-1",
  "errorCode": "BRANCH_PROTECTED",
  "errorMessage": "禁止向源分支写入",
  "logTail": "...",
  "retryable": false,
  "result": {}
}
```

**响应 `data`**：
```json
{
  "runId": "501",
  "status": "FAILED",
  "runType": "RELEASE_PRECHECK",
  "attempt": 1,
  "nextAttemptAt": null,
  "idempotentReplay": false
}
```

---

## 3. 共享公共子模式（`$defs`）

以下 JSON Schema 片段被第 4 节 5 类原子作业共同引用：

```json
{
  "$defs": {
    "RepoContext": {
      "type": "object",
      "required": ["repositoryUrl", "gitlabProjectId"],
      "properties": {
        "repositoryUrl": { "type": "string", "minLength": 1 },
        "gitlabProjectId": { "type": "string" },
        "workspacePath": { "type": ["string", "null"] },
        "previewUrlTemplate": { "type": ["string", "null"] }
      },
      "additionalProperties": true
    },
    "MemberExecutionSpec": {
      "type": "object",
      "required": [
        "memberId", "workItemId", "itemKey", "producerType",
        "mergeOrder", "sourceBranch", "sourceSha", "effectiveSha"
      ],
      "properties": {
        "memberId": { "type": ["integer", "string"] },
        "workItemId": { "type": ["integer", "string"] },
        "itemKey": { "type": "string" },
        "producerType": { "type": "string", "enum": ["AI", "HUMAN"] },
        "producerRef": { "type": ["string", "null"] },
        "mergeOrder": { "type": "integer", "minimum": 1 },
        "sourceBranch": { "type": "string" },
        "sourceSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
        "effectiveSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
        "resolvedAgainstHash": { "type": ["string", "null"] },
        "changedFiles": { "type": "array", "items": { "type": "string" } },
        "acceptanceTestCommands": { "type": "array", "items": { "type": "string" } },
        "requirementSpecRef": { "type": ["string", "null"] }
      },
      "additionalProperties": true
    },
    "RiskLevel": {
      "type": "string",
      "enum": ["LOW", "MEDIUM", "HIGH"]
    }
  }
}
```

---

## 4. 五类原子作业请求/响应 JSON Schema

### 4.1 `RELEASE_PRECHECK`（只读链式 `git merge-tree` 与 L1/L2 分析）

#### Payload JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "PrecheckPayload",
  "type": "object",
  "required": ["repo", "baseRef", "baseSha", "manifestHash", "members"],
  "properties": {
    "repo": { "$ref": "#/$defs/RepoContext" },
    "baseRef": { "type": "string", "minLength": 1 },
    "baseSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "manifestHash": { "type": "string", "minLength": 1 },
    "members": {
      "type": "array",
      "minItems": 1,
      "items": { "$ref": "#/$defs/MemberExecutionSpec" }
    },
    "highRiskPathPatterns": { "type": "array", "items": { "type": "string" } },
    "mediumRiskPathPatterns": { "type": "array", "items": { "type": "string" } }
  },
  "additionalProperties": false
}
```

#### Result JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "PrecheckResult",
  "type": "object",
  "required": ["passed", "baseSha", "l1Conflicts", "migrationCollisions", "unmergeableBinaryOrLockFiles", "l2Overlaps"],
  "properties": {
    "passed": { "type": "boolean" },
    "baseSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "simulatedTreeSha": { "type": ["string", "null"] },
    "l1Conflicts": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["workItemId", "itemKey", "mergeOrder", "sourceSha", "effectiveSha", "conflictWithWorkItemIds", "conflictFiles"],
        "properties": {
          "workItemId": { "type": ["integer", "string"] },
          "itemKey": { "type": "string" },
          "mergeOrder": { "type": "integer", "minimum": 1 },
          "sourceSha": { "type": "string" },
          "effectiveSha": { "type": "string" },
          "conflictWithWorkItemIds": { "type": "array", "items": { "type": ["integer", "string"] } },
          "conflictFiles": { "type": "array", "items": { "type": "string" } },
          "reason": { "type": ["string", "null"] }
        }
      }
    },
    "migrationCollisions": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["migrationVersion", "files", "workItemIds"],
        "properties": {
          "migrationVersion": { "type": "string" },
          "files": { "type": "array", "items": { "type": "string" } },
          "workItemIds": { "type": "array", "items": { "type": ["integer", "string"] } }
        }
      }
    },
    "unmergeableBinaryOrLockFiles": { "type": "array", "items": { "type": "string" } },
    "l2Overlaps": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["pathOrModule", "workItemIds"],
        "properties": {
          "pathOrModule": { "type": "string" },
          "workItemIds": { "type": "array", "items": { "type": ["integer", "string"] } },
          "reason": { "type": ["string", "null"] }
        }
      }
    },
    "hitHighRiskPaths": { "type": "array", "items": { "type": "string" } },
    "hitMediumRiskPaths": { "type": "array", "items": { "type": "string" } },
    "suggestedRiskLevel": { "$ref": "#/$defs/RiskLevel" },
    "impactedTestTargets": { "type": "array", "items": { "type": "string" } },
    "summary": { "type": ["string", "null"] }
  },
  "additionalProperties": true
}
```

---

### 4.2 `RELEASE_RESOLVE`（独立临时解决分支解冲突并运行双方验收测试）

#### Payload JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "ResolvePayload",
  "type": "object",
  "required": [
    "repo", "resolutionKey", "resolutionBranch", "baseRef",
    "baseSha", "resolvedAgainstHash", "targetMember", "precedingMembers", "conflictFiles"
  ],
  "properties": {
    "repo": { "$ref": "#/$defs/RepoContext" },
    "resolutionKey": { "type": "string", "minLength": 1 },
    "resolutionBranch": {
      "type": "string",
      "pattern": "^resolve/ji-[0-9]+/[^/]+/r[0-9]+$"
    },
    "baseRef": { "type": "string" },
    "baseSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "resolvedAgainstHash": { "type": "string", "minLength": 1 },
    "targetMember": { "$ref": "#/$defs/MemberExecutionSpec" },
    "precedingMembers": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["workItemId", "itemKey", "mergeOrder", "effectiveSha"],
        "properties": {
          "workItemId": { "type": ["integer", "string"] },
          "itemKey": { "type": "string" },
          "mergeOrder": { "type": "integer", "minimum": 1 },
          "effectiveSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
          "changedFiles": { "type": "array", "items": { "type": "string" } },
          "acceptanceTestCommands": { "type": "array", "items": { "type": "string" } },
          "requirementSpecRef": { "type": ["string", "null"] }
        }
      }
    },
    "conflictFiles": { "type": "array", "minItems": 1, "items": { "type": "string" } },
    "highRiskPathPatterns": { "type": "array", "items": { "type": "string" } }
  },
  "additionalProperties": false
}
```

#### Result JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "ResolveResult",
  "type": "object",
  "required": [
    "resolved", "resolutionKey", "resolutionBranch",
    "resolvedCommitSha", "resolvedAgainstHash", "allTestsPassed", "testResults"
  ],
  "properties": {
    "resolved": { "type": "boolean" },
    "resolutionKey": { "type": "string" },
    "resolutionBranch": { "type": "string" },
    "resolvedCommitSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "resolvedAgainstHash": { "type": "string" },
    "decisionSummary": { "type": ["string", "null"] },
    "impactAnalysis": { "type": "object" },
    "testResults": {
      "type": "array",
      "items": {
        "type": "object",
        "required": ["workItemId", "itemKey", "passed"],
        "properties": {
          "workItemId": { "type": ["integer", "string"] },
          "itemKey": { "type": "string" },
          "passed": { "type": "boolean" },
          "commands": { "type": "array", "items": { "type": "string" } },
          "durationMs": { "type": "integer", "minimum": 0 },
          "logTail": { "type": ["string", "null"] }
        }
      }
    },
    "allTestsPassed": { "type": "boolean" },
    "suggestedRiskLevel": { "$ref": "#/$defs/RiskLevel" },
    "modifiedFiles": { "type": "array", "items": { "type": "string" } }
  },
  "additionalProperties": true
}
```

---

### 4.3 `RELEASE_BUILD_VERIFY`（派生只读集成分支、建 MR、一次构建与预发验证）

#### Payload JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "BuildVerifyPayload",
  "type": "object",
  "required": ["repo", "baseRef", "baseSha", "manifestHash", "integrationBranch", "members"],
  "properties": {
    "repo": { "$ref": "#/$defs/RepoContext" },
    "baseRef": { "type": "string" },
    "baseSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "manifestHash": { "type": "string" },
    "integrationBranch": {
      "type": "string",
      "pattern": "^integration/ji-[0-9]+/r[0-9]+$"
    },
    "createMergeRequest": { "type": "boolean" },
    "mrTitle": { "type": ["string", "null"] },
    "mrDescription": { "type": ["string", "null"] },
    "members": {
      "type": "array",
      "minItems": 1,
      "items": { "$ref": "#/$defs/MemberExecutionSpec" }
    },
    "impactedTestTargets": { "type": "array", "items": { "type": "string" } },
    "artifactTagPrefix": { "type": ["string", "null"] }
  },
  "additionalProperties": false
}
```

#### Result JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "BuildVerifyResult",
  "type": "object",
  "required": ["passed", "baseSha", "integrationBranch", "integrationHeadSha", "verifiedTreeSha"],
  "properties": {
    "passed": { "type": "boolean" },
    "baseSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "integrationBranch": { "type": "string" },
    "integrationHeadSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "verifiedTreeSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "mrIid": { "type": ["integer", "string", "null"] },
    "mrUrl": { "type": ["string", "null"] },
    "artifactRef": { "type": ["string", "null"] },
    "previewUrl": { "type": ["string", "null"] },
    "detectedRollbackMode": { "type": ["string", "null"], "enum": ["STANDARD_REVERT", "FORWARD_FIX_ONLY", null] },
    "containsDbMigration": { "type": "boolean" },
    "validationReport": { "type": "object" },
    "summary": { "type": ["string", "null"] }
  },
  "additionalProperties": true
}
```

---

### 4.4 `RELEASE_PUBLISH`（树哈希强断言原子合入、打 Tag、回传构建产物引用、清理旧分支）

#### Payload JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "PublishPayload",
  "type": "object",
  "required": [
    "repo", "baseRef", "expectedBaseSha", "integrationBranch",
    "expectedIntegrationHeadSha", "expectedVerifiedTreeSha", "mergeStrategy", "releaseTag"
  ],
  "properties": {
    "repo": { "$ref": "#/$defs/RepoContext" },
    "baseRef": { "type": "string" },
    "expectedBaseSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "integrationBranch": { "type": "string" },
    "expectedIntegrationHeadSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "expectedVerifiedTreeSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "mrIid": { "type": ["integer", "string", "null"] },
    "mergeStrategy": { "type": "string", "enum": ["NO_FF", "SQUASH"] },
    "releaseTag": { "type": "string", "minLength": 1 },
    "artifactRef": { "type": ["string", "null"] },
    "commitMessage": { "type": ["string", "null"] },
    "cleanupBranches": { "type": "array", "items": { "type": "string" } },
    "closeSingleItemMrIids": { "type": "array", "items": { "type": ["integer", "string"] } }
  },
  "additionalProperties": false
}
```

#### Result JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "PublishResult",
  "type": "object",
  "required": ["published", "releaseCommitSha", "verifiedTreeSha", "releaseTag"],
  "properties": {
    "published": { "type": "boolean" },
    "releaseCommitSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "verifiedTreeSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "releaseTag": { "type": "string" },
    "artifactRef": {
      "type": ["string", "null"],
      "description": "构建阶段生成的原始构建产物引用；执行器不做制品晋升，真实晋升由平台 ReleaseArtifactPromotionPort 完成"
    },
    "cleanedBranches": { "type": "array", "items": { "type": "string" } },
    "summary": { "type": ["string", "null"] }
  },
  "additionalProperties": true
}
```

---

### 4.5 `RELEASE_ROLLBACK`（制品回切与代码 `git revert` 整体回滚）

#### Payload JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "RollbackPayload",
  "type": "object",
  "required": ["repo", "baseRef", "releaseCommitSha", "originalMergeStrategy", "rollbackMode", "artifactOnly", "rollbackTag"],
  "properties": {
    "repo": { "$ref": "#/$defs/RepoContext" },
    "baseRef": { "type": "string" },
    "releaseCommitSha": { "type": "string", "pattern": "^[0-9a-fA-F]{40}$" },
    "originalMergeStrategy": { "type": "string", "enum": ["NO_FF", "SQUASH"] },
    "rollbackMode": { "type": "string", "enum": ["STANDARD_REVERT", "FORWARD_FIX_ONLY"] },
    "artifactOnly": { "type": "boolean" },
    "rollbackBranch": { "type": ["string", "null"], "pattern": "^rollback/ji-[0-9]+/.+$" },
    "rollbackTag": { "type": "string" },
    "targetArtifactRef": { "type": ["string", "null"] },
    "reason": { "type": ["string", "null"] }
  },
  "additionalProperties": false
}
```

#### Result JSON Schema
```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "title": "RollbackResult",
  "type": "object",
  "required": ["rolledBack"],
  "properties": {
    "rolledBack": { "type": "boolean" },
    "rollbackCommitSha": { "type": ["string", "null"] },
    "rollbackTag": { "type": ["string", "null"] },
    "restoredArtifactRef": { "type": ["string", "null"] },
    "summary": { "type": ["string", "null"] }
  },
  "additionalProperties": true
}
```
