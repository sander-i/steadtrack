<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import type {
  ConflictResolutionResponse,
  ReleaseMemberResponse,
  ResolveConflictsRequest,
  RiskLevel,
} from '@/api/releases'
import {
  conflictApprovalStatusText,
  conflictApprovalStatusTone,
  deriveGitLabBranchUrl,
  formatBranchShortName,
  formatImpactAnalysisEntries,
  formatReleaseDateTime,
  parseConflictTestResults,
  producerTypeText,
  riskLevelText,
  riskLevelTone,
  shortSha,
} from './releaseFormat'

const props = withDefaults(
  defineProps<{
    resolutions: ReadonlyArray<ConflictResolutionResponse>
    members: ReadonlyArray<ReleaseMemberResponse>
    mrUrl?: string | null
    revisionStatus?: string | null
    canResolve?: boolean
    canApprove?: boolean
    readonly?: boolean
    busy?: boolean
  }>(),
  {
    mrUrl: null,
    revisionStatus: null,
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

const manualDialogVisible = ref(false)
const approvalNoteDrafts = reactive<Record<string, string>>({})
const manualError = ref('')

const manualForm = reactive({
  memberWorkItemId: '',
  resolutionBranch: '',
  resolvedCommitSha: '',
  decisionSummary: '',
  suggestedRiskLevel: 'MEDIUM' as RiskLevel,
})

const conflictMembers = computed<ReleaseMemberResponse[]>(() =>
  props.members.filter((item) => item.memberStatus === 'CONFLICT' || item.conflictFiles.length > 0),
)

const showManualTrigger = computed(
  () => !props.readonly && props.canResolve && props.revisionStatus === 'CONFLICT',
)

function openManualDialog(): void {
  manualError.value = ''
  manualForm.memberWorkItemId = conflictMembers.value[0]?.workItemId ?? ''
  manualForm.resolutionBranch = conflictMembers.value[0]?.resolutionBranch ?? ''
  manualForm.resolvedCommitSha = ''
  manualForm.decisionSummary = ''
  manualForm.suggestedRiskLevel = 'MEDIUM'
  manualDialogVisible.value = true
}

function submitManualResolve(): void {
  manualError.value = ''
  const resolutionBranch = manualForm.resolutionBranch.trim()
  if (!resolutionBranch) {
    manualError.value = '请填写独立解决分支名称（如 resolve/ji-12/STEADTRACK-44/r2）'
    return
  }
  const resolvedCommitSha = manualForm.resolvedCommitSha.trim()
  if (!/^[0-9a-fA-F]{7,40}$/.test(resolvedCommitSha)) {
    manualError.value = '请填写合法的解决提交 SHA（7~40 位十六进制字符）'
    return
  }
  const decisionSummary = manualForm.decisionSummary.trim()
  if (!decisionSummary) {
    manualError.value = '请填写冲突解决决策摘要'
    return
  }

  emit('resolve-manual', {
    mode: 'HUMAN',
    memberWorkItemId: manualForm.memberWorkItemId || null,
    resolutionBranch,
    resolvedCommitSha,
    decisionSummary,
    suggestedRiskLevel: manualForm.suggestedRiskLevel,
  })
  manualDialogVisible.value = false
}

function branchLink(branch: string | null | undefined): string {
  return deriveGitLabBranchUrl(props.mrUrl, branch)
}

function needsHumanApproval(res: ConflictResolutionResponse): boolean {
  return res.approvalStatus === 'PENDING'
}

function isHighRiskPending(res: ConflictResolutionResponse): boolean {
  return res.finalRiskLevel === 'HIGH' && res.approvalStatus === 'PENDING'
}
</script>

<template>
  <section class="conflict-panel" data-test="release-conflict-panel">
    <div class="conflict-panel__head">
      <div>
        <h3 class="conflict-panel__title">冲突解决与高风险复核</h3>
        <p class="conflict-panel__sub">
          所有冲突必须在独立临时分支 resolve/* 处理并跑通双方验收测试，确定性风险等级严禁 AI 降级。
        </p>
      </div>
      <div v-if="showManualTrigger" class="conflict-panel__head-actions">
        <el-button
          size="small"
          type="warning"
          :disabled="busy"
          data-test="conflict-dispatch-ai-btn"
          @click="emit('resolve-ai')"
        >
          派发 AI 解决冲突
        </el-button>
        <el-button
          size="small"
          :disabled="busy"
          data-test="conflict-open-manual-btn"
          @click="openManualDialog"
        >
          登记人工解决分支
        </el-button>
      </div>
    </div>

    <div
      v-if="resolutions.length === 0"
      class="conflict-panel__empty"
      data-test="conflict-resolutions-empty"
    >
      {{
        revisionStatus === 'CONFLICT'
          ? '检测到合并冲突，尚未生成解决记录。请派发 AI 冲突解决或在独立解决分支完成验证后登记提交 SHA。'
          : '当前版本暂无冲突解决记录。'
      }}
    </div>

    <div v-else class="resolution-list">
      <article
        v-for="res in resolutions"
        :key="res.id"
        class="resolution-card"
        :class="{
          'is-high-pending': isHighRiskPending(res),
          'is-pending': needsHumanApproval(res),
        }"
        data-test="conflict-resolution-card"
        :data-resolution-id="res.id"
        :data-risk-level="res.finalRiskLevel"
        :data-approval-status="res.approvalStatus"
      >
        <header class="resolution-card__head">
          <div class="resolution-card__badges">
            <code class="resolution-card__key">{{ res.resolutionKey }}</code>
            <span v-if="res.memberItemKey" class="resolution-card__item">
              {{ res.memberItemKey }} {{ res.memberItemTitle ?? '' }}
            </span>
            <el-tag size="small" :type="res.resolverType === 'AI' ? 'primary' : 'info'">
              {{ producerTypeText(res.resolverType) }}解决
            </el-tag>
            <el-tag size="small" :type="riskLevelTone(res.finalRiskLevel)" data-test="resolution-risk-tag">
              最终风险：{{ riskLevelText(res.finalRiskLevel) }}
            </el-tag>
            <el-tag
              size="small"
              :type="conflictApprovalStatusTone(res.approvalStatus)"
              data-test="resolution-approval-tag"
            >
              {{ conflictApprovalStatusText(res.approvalStatus) }}
            </el-tag>
          </div>
          <div class="resolution-card__meta">
            <span>规则引擎下界：{{ riskLevelText(res.ruleRiskLevel) }}</span>
            <span v-if="res.aiSuggestedRiskLevel">
              解决者建议：{{ riskLevelText(res.aiSuggestedRiskLevel) }}
            </span>
          </div>
        </header>

        <div class="resolution-card__branch">
          <span>独立解决分支：</span>
          <a
            v-if="branchLink(res.resolutionBranch)"
            :href="branchLink(res.resolutionBranch)"
            target="_blank"
            rel="noopener noreferrer"
            class="branch-link"
            data-test="resolution-branch-link"
          >
            {{ formatBranchShortName(res.resolutionBranch) }}
          </a>
          <code v-else data-test="resolution-branch-code">
            {{ formatBranchShortName(res.resolutionBranch) }}
          </code>
          <span v-if="res.resolvedCommitSha">
            解决提交：
            <code :title="res.resolvedCommitSha" data-test="resolution-commit-sha">
              {{ shortSha(res.resolvedCommitSha) }}
            </code>
          </span>
        </div>

        <div v-if="res.conflictFiles.length > 0" class="resolution-card__files">
          <span>涉及冲突文件：</span>
          <code v-for="file in res.conflictFiles" :key="file">{{ file }}</code>
        </div>

        <div class="resolution-card__summary" data-test="resolution-decision-summary">
          <strong>决策摘要：</strong>
          <span>{{ res.decisionSummary || '等待冲突解决执行器回传决策摘要' }}</span>
        </div>

        <div
          v-if="formatImpactAnalysisEntries(res.impactAnalysis).length > 0"
          class="resolution-card__impact"
        >
          <div
            v-for="entry in formatImpactAnalysisEntries(res.impactAnalysis)"
            :key="entry.label"
            class="impact-row"
          >
            <span class="impact-row__label">{{ entry.label }}：</span>
            <span>{{ entry.value }}</span>
          </div>
        </div>

        <div
          v-if="parseConflictTestResults(res.testResults).length > 0"
          class="resolution-card__tests"
          data-test="resolution-test-results"
        >
          <div class="tests-title">双方验收测试验证明细</div>
          <ul class="tests-list">
            <li
              v-for="test in parseConflictTestResults(res.testResults)"
              :key="`${test.workItemId}-${test.itemKey}`"
              class="test-item-block"
            >
              <div class="test-item">
                <el-tag size="small" :type="test.passed ? 'success' : 'danger'">
                  {{ test.passed ? '通过' : '失败' }}
                </el-tag>
                <strong>{{ test.itemKey }}</strong>
                <code v-if="test.commands.length > 0">{{ test.commands.join(' && ') }}</code>
                <span v-if="test.durationMs !== null" class="test-duration">
                  {{ test.durationMs }} ms
                </span>
              </div>
              <details
                v-if="test.logTail"
                class="test-log-details"
                data-test="resolution-test-log"
              >
                <summary class="test-log-summary">查看测试日志尾部</summary>
                <pre class="test-log-pre">{{ test.logTail }}</pre>
              </details>
            </li>
          </ul>
        </div>

        <div v-if="res.approvedBy" class="resolution-card__approved-meta">
          审批人：{{ res.approvedBy }} · {{ formatReleaseDateTime(res.approvedAt) }}
          <span v-if="res.approvalNote"> · 备注：{{ res.approvalNote }}</span>
        </div>

        <div
          v-if="!readonly && needsHumanApproval(res)"
          class="resolution-card__approval-bar"
          data-test="resolution-approval-bar"
        >
          <div class="approval-warning">
            <span v-if="isHighRiskPending(res)">
              高风险冲突解决必须经项目负责人复核批准后，方可执行冻结入队。
            </span>
            <span v-else>该冲突解决记录待复核确认。</span>
          </div>
          <div v-if="canApprove" class="approval-actions">
            <el-input
              v-model="approvalNoteDrafts[res.id]"
              size="small"
              class="approval-note-input"
              placeholder="审批备注（可选）"
              data-test="resolution-approval-note"
            />
            <el-button
              size="small"
              type="primary"
              :disabled="busy"
              data-test="resolution-approve-btn"
              @click="
                emit('approve-resolution', {
                  resolutionId: res.id,
                  approved: true,
                  note: approvalNoteDrafts[res.id]?.trim() || undefined,
                })
              "
            >
              复核并批准此冲突解决
            </el-button>
            <el-button
              size="small"
              type="danger"
              plain
              :disabled="busy"
              data-test="resolution-reject-btn"
              @click="
                emit('approve-resolution', {
                  resolutionId: res.id,
                  approved: false,
                  note: approvalNoteDrafts[res.id]?.trim() || undefined,
                })
              "
            >
              驳回
            </el-button>
          </div>
          <div v-else class="approval-no-perm" data-test="resolution-no-approve-perm">
            当前角色无高风险冲突审批权限，请联系项目负责人复核。
          </div>
        </div>
      </article>
    </div>

    <el-dialog
      v-model="manualDialogVisible"
      title="登记人工冲突解决分支"
      width="min(540px, calc(100vw - 24px))"
      data-test="manual-resolve-dialog"
    >
      <el-alert
        v-if="manualError"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        :title="manualError"
      />
      <el-form label-position="top" @submit.prevent="submitManualResolve">
        <el-form-item label="目标冲突成员">
          <el-select
            v-model="manualForm.memberWorkItemId"
            class="w-full"
            filterable
            placeholder="选择冲突成员（可选）"
            no-match-text="无匹配项"
            data-test="manual-resolve-member-select"
          >
            <el-option
              v-for="m in members"
              :key="m.workItemId"
              :label="`${m.itemKey} · ${m.itemTitle ?? ''}`"
              :value="m.workItemId"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="独立冲突解决分支（必填）">
          <el-input
            v-model="manualForm.resolutionBranch"
            placeholder="例如 resolve/ji-12/STEADTRACK-44/r2"
            data-test="manual-resolve-branch"
          />
        </el-form-item>

        <el-form-item label="解决提交 SHA（必填）">
          <el-input
            v-model="manualForm.resolvedCommitSha"
            maxlength="40"
            placeholder="已跑通双方验收测试的提交 SHA"
            data-test="manual-resolve-sha"
          />
        </el-form-item>

        <el-form-item label="自评风险等级（编排器规则下界不可降低）">
          <el-select
            v-model="manualForm.suggestedRiskLevel"
            class="w-full"
            placeholder="选择风险等级"
            data-test="manual-resolve-risk"
          >
            <el-option label="低风险（LOW）" value="LOW" />
            <el-option label="中风险（MEDIUM）" value="MEDIUM" />
            <el-option label="高风险（HIGH）" value="HIGH" />
          </el-select>
        </el-form-item>

        <el-form-item label="冲突解决决策摘要（必填）">
          <el-input
            v-model="manualForm.decisionSummary"
            type="textarea"
            :rows="3"
            placeholder="说明冲突原因、合并取舍逻辑以及已验证的验收测试结果"
            data-test="manual-resolve-summary"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="manualDialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          data-test="manual-resolve-submit"
          @click="submitManualResolve"
        >
          确认登记并生成新版本
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.conflict-panel {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.conflict-panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.conflict-panel__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
}

.conflict-panel__sub {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.conflict-panel__head-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.conflict-panel__empty {
  padding: 12px 14px;
  border-radius: var(--r-md, 10px);
  background: var(--v3-surface-2, #faf9f6);
  border: 1px dashed var(--n-200, #e4dfd6);
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.resolution-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.resolution-card {
  border: 1px solid var(--n-200, #e4dfd6);
  border-radius: var(--r-md, 10px);
  padding: 14px;
  background: var(--v3-surface-2, #faf9f6);
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 13px;
}

.resolution-card.is-high-pending {
  border-color: var(--danger-bd);
  background: var(--danger-bg);
}

.resolution-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.resolution-card__badges,
.resolution-card__meta,
.resolution-card__branch,
.resolution-card__files {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.resolution-card__key {
  font-weight: 700;
}

.resolution-card__item {
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
}

.resolution-card__meta {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.resolution-card code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
}

.branch-link {
  color: var(--v3-brand-ink, #4536b8);
  text-decoration: none;
  font-family: var(--font-mono, monospace);
  font-size: 12px;
}

.branch-link:hover {
  text-decoration: underline;
}

.resolution-card__summary,
.resolution-card__impact {
  font-size: 13px;
  line-height: 20px;
  color: var(--v3-ink-2, #544e44);
}

.impact-row__label {
  color: var(--v3-ink-3, #69635a);
}

.resolution-card__tests {
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  background: var(--v3-surface, #ffffff);
  border: 0;
}

.tests-title {
  font-size: 12px;
  font-weight: 600;
  margin-bottom: 6px;
  color: var(--v3-ink-2, #544e44);
}

.tests-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.test-item-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.test-item {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
}

.test-log-details {
  border: 1px solid var(--v3-line);
  border-radius: var(--r-sm, 8px);
  background: var(--v3-surface-2);
  padding: 6px 10px;
}

.test-log-summary {
  font-size: 12px;
  color: var(--v3-brand-ink);
  cursor: pointer;
  user-select: none;
}

.test-log-pre {
  margin: 6px 0 0;
  padding: 8px;
  border-radius: 6px;
  background: var(--v3-surface);
  color: var(--v3-ink-2);
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  line-height: 1.5;
  max-height: 220px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}

.test-duration {
  color: var(--v3-ink-3, #69635a);
}

.resolution-card__approved-meta {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.resolution-card__approval-bar {
  margin-top: 4px;
  padding-top: 10px;
  border-top: 1px dashed var(--n-300, #d2cbc0);
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.approval-warning {
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-err, #b83521);
}

.approval-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.approval-note-input {
  width: 240px;
}

.approval-no-perm {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.w-full {
  width: 100%;
}

.mb-3 {
  margin-bottom: 12px;
}
</style>
