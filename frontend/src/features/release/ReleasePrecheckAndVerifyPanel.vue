<script setup lang="ts">
import { computed } from 'vue'
import type { ResolveConflictsRequest, RevisionDetailResponse } from '@/api/releases'
import CopyableCode from './CopyableCode.vue'
import ReleaseConflictPanel from './ReleaseConflictPanel.vue'
import {
  deriveGitLabBranchUrl,
  formatBranchShortName,
  manifestRevisionStatusText,
  manifestRevisionStatusTone,
  parseGitLabPipeline,
  parsePrecheckReport,
  resolveGitLabFailureLink,
  riskLevelText,
  riskLevelTone,
  safeExternalUrl,
  shortSha,
} from './releaseFormat'

const props = withDefaults(
  defineProps<{
    revision: RevisionDetailResponse
    canResolve?: boolean
    canApprove?: boolean
    readonly?: boolean
    busy?: boolean
  }>(),
  {
    canResolve: false,
    canApprove: false,
    readonly: false,
    busy: false,
  },
)

const emit = defineEmits<{
  (e: 'resolve-ai', memberWorkItemId?: string): void
  (e: 'resolve-manual', payload: ResolveConflictsRequest): void
  (e: 'approve-resolution', payload: { resolutionId: string; approved: boolean; note?: string }): void
}>()

const precheck = computed(() => parsePrecheckReport(props.revision.precheckReport))

const integrationBranchUrl = computed(() =>
  deriveGitLabBranchUrl(props.revision.mrUrl, props.revision.integrationBranch),
)

const pipelineInfo = computed(() => parseGitLabPipeline(props.revision.validationReport))
const pipelineUrl = computed(() => safeExternalUrl(pipelineInfo.value?.url))
const mrUrl = computed(() => safeExternalUrl(props.revision.mrUrl))

const failureJumpLink = computed(() =>
  resolveGitLabFailureLink({
    mrUrl: props.revision.mrUrl,
    integrationBranch: props.revision.integrationBranch,
    integrationHeadSha: props.revision.integrationHeadSha,
    pipelineUrl: pipelineUrl.value,
  }),
)

const validationEntries = computed<Array<{ key: string; value: string }>>(() => {
  const report = props.revision.validationReport
  if (!report || typeof report !== 'object') {
    return []
  }
  const labels: Record<string, string> = {
    summary: '验证摘要',
    pipelineStatus: '流水线状态',
    containsDbMigration: '包含数据库迁移',
    detectedRollbackMode: '回滚模式判定',
    ciJobUrl: 'CI 构建地址',
  }
  const entries: Array<{ key: string; value: string }> = []
  for (const [k, v] of Object.entries(report)) {
    if (v === null || v === undefined || v === '') continue
    const label = labels[k] ?? k
    if (typeof v === 'boolean') {
      entries.push({ key: label, value: v ? '是' : '否' })
    } else if (typeof v === 'string' || typeof v === 'number') {
      entries.push({ key: label, value: String(v) })
    }
  }
  return entries
})

const hasL1Findings = computed(
  () =>
    precheck.value.l1Conflicts.length > 0 ||
    precheck.value.migrationCollisions.length > 0 ||
    precheck.value.unmergeableBinaryOrLockFiles.length > 0,
)

const hasL2Findings = computed(
  () =>
    precheck.value.l2Overlaps.length > 0 ||
    precheck.value.hitHighRiskPaths.length > 0 ||
    precheck.value.hitMediumRiskPaths.length > 0,
)
</script>

<template>
  <div class="verify-grid" data-test="release-precheck-verify-panel">
    <!-- L1/L2 分层预检卡片 -->
    <section class="panel-card" data-test="precheck-report-card">
      <header class="panel-card__head">
        <div>
          <h3 class="panel-card__title">L1 / L2 分层冲突与影响预检</h3>
          <p class="panel-card__sub">
            L1 确定性预检（链式 git merge-tree、迁移版本碰撞、锁文件冲突）硬阻断；L2 语义重叠自动提级风险。
          </p>
        </div>
        <div class="panel-card__badges">
          <el-tag
            size="small"
            :type="riskLevelTone(revision.riskLevel)"
            data-test="revision-risk-tag"
          >
            确定性风险：{{ riskLevelText(revision.riskLevel) }}
          </el-tag>
          <el-tag
            v-if="revision.requiresHumanApproval"
            size="small"
            type="warning"
            data-test="revision-human-approval-tag"
          >
            需人工审批冻结
          </el-tag>
        </div>
      </header>

      <div class="panel-card__body">
        <div v-if="precheck.summary" class="precheck-summary" data-test="precheck-summary">
          {{ precheck.summary }}
        </div>

        <div v-if="hasL1Findings" class="finding-block finding-block--danger" data-test="precheck-l1-block">
          <div class="finding-block__title">L1 强阻断冲突矩阵</div>

          <div v-if="precheck.l1Conflicts.length > 0" class="l1-matrix">
            <div
              v-for="item in precheck.l1Conflicts"
              :key="`${item.itemKey}-${item.mergeOrder}`"
              class="l1-row"
              data-test="precheck-l1-conflict-row"
            >
              <div class="l1-row__head">
                <strong>#{{ item.mergeOrder }} {{ item.itemKey }}</strong>
                <span v-if="item.conflictWithWorkItemIds.length > 0" class="l1-row__with">
                  与前序工作项 {{ item.conflictWithWorkItemIds.join('、') }} 冲突
                </span>
              </div>
              <div v-if="item.conflictFiles.length > 0" class="l1-row__files">
                <code v-for="f in item.conflictFiles" :key="f">{{ f }}</code>
              </div>
              <div v-if="item.reason" class="l1-row__reason">{{ item.reason }}</div>
            </div>
          </div>

          <div
            v-if="precheck.migrationCollisions.length > 0"
            class="sub-finding"
            data-test="precheck-migration-collisions"
          >
            <strong>数据库迁移版本号碰撞：</strong>
            <ul>
              <li v-for="col in precheck.migrationCollisions" :key="col.migrationVersion">
                版本 <code>{{ col.migrationVersion }}</code>（涉及 {{ col.workItemIds.join('、') }}）：
                {{ col.files.join('、') }}
              </li>
            </ul>
          </div>

          <div
            v-if="precheck.unmergeableBinaryOrLockFiles.length > 0"
            class="sub-finding"
            data-test="precheck-binary-collisions"
          >
            <strong>不可自动合并的二进制或锁文件：</strong>
            <code v-for="file in precheck.unmergeableBinaryOrLockFiles" :key="file">{{ file }}</code>
          </div>
        </div>

        <div v-if="hasL2Findings" class="finding-block finding-block--warn" data-test="precheck-l2-block">
          <div class="finding-block__title">L2 模块重叠与敏感路径提示</div>

          <ul v-if="precheck.l2Overlaps.length > 0" class="l2-list">
            <li
              v-for="overlap in precheck.l2Overlaps"
              :key="overlap.pathOrModule"
              data-test="precheck-l2-overlap-row"
            >
              模块/路径 <code>{{ overlap.pathOrModule }}</code> 存在并发改动（涉及工作项：{{
                overlap.workItemIds.join('、') || '多成员'
              }}）
              <span v-if="overlap.reason"> — {{ overlap.reason }}</span>
            </li>
          </ul>

          <div v-if="precheck.hitHighRiskPaths.length > 0" class="path-hits" data-test="precheck-high-risk-paths">
            <span>命中高风险路径：</span>
            <code v-for="p in precheck.hitHighRiskPaths" :key="p">{{ p }}</code>
          </div>
          <div v-if="precheck.hitMediumRiskPaths.length > 0" class="path-hits">
            <span>命中中风险路径：</span>
            <code v-for="p in precheck.hitMediumRiskPaths" :key="p">{{ p }}</code>
          </div>
        </div>

        <div v-if="!hasL1Findings && !hasL2Findings" class="precheck-clean" data-test="precheck-clean">
          {{
            precheck.passed === true
              ? 'L1 链式模拟合并与 L2 模块影响检查全部通过，未发现阻断冲突。'
              : '尚未检测到 L1 冲突或 L2 模块重叠；点击「开始 L1/L2 预检」获取最新报告。'
          }}
        </div>

        <div v-if="precheck.impactedTestTargets.length > 0" class="impacted-tests">
          <span>建议扩大回归测试范围：</span>
          <code v-for="t in precheck.impactedTestTargets" :key="t">{{ t }}</code>
        </div>
      </div>
    </section>

    <!-- 冲突解决与高风险审批卡片 -->
    <section id="release-conflict-panel" class="panel-card">
      <div class="panel-card__body">
        <ReleaseConflictPanel
          :resolutions="revision.conflictResolutions"
          :members="revision.members"
          :mr-url="revision.mrUrl"
          :revision-status="revision.status"
          :can-resolve="canResolve"
          :can-approve="canApprove"
          :readonly="readonly"
          :busy="busy"
          @resolve-ai="emit('resolve-ai', $event)"
          @resolve-manual="emit('resolve-manual', $event)"
          @approve-resolution="emit('approve-resolution', $event)"
        />
      </div>
    </section>

    <!-- 只读集成分支、MR 与预发验证卡片 -->
    <section class="panel-card" data-test="integration-verify-card">
      <header class="panel-card__head">
        <div>
          <h3 class="panel-card__title">只读集成分支、不可变制品与预发验证</h3>
          <p class="panel-card__sub">
            集成分支由 Manifest Revision 确定性派生并受保护只读；发布时强制断言 release_commit^{tree} == verified_tree_sha。
          </p>
        </div>
        <el-tag
          size="small"
          :type="manifestRevisionStatusTone(revision.status)"
          data-test="verify-revision-status"
        >
          {{ manifestRevisionStatusText(revision.status) }}
        </el-tag>
      </header>

      <div class="panel-card__body">
        <el-alert
          v-if="revision.failureReason"
          class="mb-3"
          type="error"
          show-icon
          :closable="false"
          title="构建或验证失败原因"
          :description="revision.failureReason"
          data-test="revision-failure-reason"
        />
        <div
          v-if="revision.failureReason && failureJumpLink"
          class="failure-jump"
          data-test="failure-gitlab-jump"
        >
          <a
            :href="failureJumpLink.url"
            target="_blank"
            rel="noopener noreferrer"
            class="verify-link"
            data-test="failure-gitlab-link"
          >
            {{ failureJumpLink.label }} ↗
          </a>
        </div>

        <dl class="verify-kv">
          <div class="verify-kv__item">
            <dt>只读集成分支</dt>
            <dd>
              <a
                v-if="revision.integrationBranch && integrationBranchUrl"
                :href="integrationBranchUrl"
                target="_blank"
                rel="noopener noreferrer"
                class="verify-link"
                data-test="integration-branch-link"
              >
                {{ formatBranchShortName(revision.integrationBranch) }}
              </a>
              <code v-else-if="revision.integrationBranch" data-test="integration-branch-code">
                {{ formatBranchShortName(revision.integrationBranch) }}
              </code>
              <span v-else class="muted">尚未派生（预检无冲突后自动构建）</span>
            </dd>
          </div>

          <div class="verify-kv__item">
            <dt>GitLab 合并请求（MR）</dt>
            <dd>
              <a
                v-if="mrUrl"
                :href="mrUrl"
                target="_blank"
                rel="noopener noreferrer"
                class="verify-link"
                data-test="integration-mr-link"
              >
                {{ revision.mrIid ? `MR !${revision.mrIid}` : '查看合并请求' }}
              </a>
              <span v-else class="muted" data-test="integration-no-mr">尚未创建 MR</span>
            </dd>
          </div>

          <div class="verify-kv__item">
            <dt>GitLab CI 流水线</dt>
            <dd>
              <a
                v-if="pipelineUrl"
                :href="pipelineUrl"
                target="_blank"
                rel="noopener noreferrer"
                class="verify-link"
                data-test="integration-pipeline-link"
              >
                查看流水线{{ pipelineInfo?.status ? `（${pipelineInfo.status}）` : '' }}
              </a>
              <span v-else-if="pipelineInfo?.status" data-test="integration-pipeline-status">
                {{ pipelineInfo.status }}
              </span>
              <span v-else class="muted" data-test="integration-no-pipeline">—</span>
            </dd>
          </div>

          <div class="verify-kv__item">
            <dt>集成分支 Head SHA</dt>
            <dd>
              <CopyableCode
                v-if="revision.integrationHeadSha"
                :text="shortSha(revision.integrationHeadSha)"
                :copy-value="revision.integrationHeadSha"
                :title="revision.integrationHeadSha"
              />
              <span v-else class="muted">—</span>
            </dd>
          </div>

          <div class="verify-kv__item">
            <dt>已验证 Tree SHA（verifiedTreeSha）</dt>
            <dd>
              <CopyableCode
                v-if="revision.verifiedTreeSha"
                :text="shortSha(revision.verifiedTreeSha, 10)"
                :copy-value="revision.verifiedTreeSha"
                :title="revision.verifiedTreeSha"
                code-data-test="verified-tree-sha"
              />
              <span v-else class="muted">—</span>
            </dd>
          </div>

          <div class="verify-kv__item">
            <dt>不可变构建制品</dt>
            <dd>
              <CopyableCode
                v-if="revision.artifactRef"
                :text="revision.artifactRef"
                code-data-test="revision-artifact-ref"
                truncate
              />
              <span v-else class="muted">—</span>
            </dd>
          </div>

          <div class="verify-kv__item">
            <dt>动态预览 / 预发地址</dt>
            <dd>
              <a
                v-if="revision.previewUrl"
                :href="revision.previewUrl"
                target="_blank"
                rel="noopener noreferrer"
                class="verify-link"
                data-test="revision-preview-url"
              >
                {{ revision.previewUrl }}
              </a>
              <span v-else class="muted">—</span>
            </dd>
          </div>
        </dl>

        <div v-if="validationEntries.length > 0" class="validation-extra">
          <div v-for="entry in validationEntries" :key="entry.key" class="validation-extra__row">
            <span class="validation-extra__key">{{ entry.key }}：</span>
            <span>{{ entry.value }}</span>
          </div>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.verify-grid {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.panel-card {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  box-shadow: var(--v3-sh-1);
  overflow: hidden;
}

.panel-card__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 18px;
  border-bottom: 1px solid var(--v3-line);
  flex-wrap: wrap;
}

.panel-card__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
}

.panel-card__sub {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.panel-card__badges {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.panel-card__body {
  padding: 16px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.precheck-summary {
  font-size: 13px;
  color: var(--v3-ink-2, #544e44);
}

.finding-block {
  border-radius: var(--r-md, 10px);
  padding: 12px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 13px;
}

.finding-block--danger {
  background: var(--danger-bg, #fdebe7);
  border: 1px solid var(--danger-bd, #f4c3b7);
}

.finding-block--warn {
  background: var(--warning-bg, #fff1d6);
  border: 1px solid var(--warning-bd, #f2d29b);
}

.finding-block__title {
  font-weight: 600;
  font-size: 13px;
}

.l1-matrix {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.l1-row {
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--r-sm, 8px);
  padding: 8px 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.l1-row__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.l1-row__with,
.l1-row__reason {
  font-size: 12px;
  color: var(--v3-ink-2, #544e44);
}

.l1-row__files,
.path-hits,
.impacted-tests {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  font-size: 12px;
}

.panel-card code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
}

.sub-finding ul,
.l2-list {
  margin: 4px 0 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
}

.precheck-clean {
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  background: var(--v3-surface-2, #faf9f6);
  border: 1px solid var(--n-200, #e4dfd6);
  font-size: 12px;
  color: var(--v3-ink-2, #544e44);
}

.verify-kv {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 20px;
}

.verify-kv__item dt {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
  margin-bottom: 4px;
}

.verify-kv__item dd {
  margin: 0;
  font-size: 13px;
  word-break: break-all;
}

.verify-link {
  color: var(--v3-brand-ink, #4536b8);
  text-decoration: none;
  font-weight: 500;
}

.verify-link:hover {
  text-decoration: underline;
}

.muted {
  color: var(--v3-ink-3, #69635a);
}

.validation-extra {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding-top: 8px;
  border-top: 1px solid var(--v3-line);
  font-size: 12px;
}

.validation-extra__key {
  color: var(--v3-ink-3, #69635a);
}

.mb-3 {
  margin-bottom: 12px;
}

@media (max-width: 768px) {
  .verify-kv {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
