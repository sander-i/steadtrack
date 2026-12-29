<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import {
  createAiIdempotencyKey,
  createBugFromAiJob,
  fetchSimilarAiErrors,
  linkBugToAiJobs,
  type AiBugPriority,
  type AiBugSeverity,
  type AiCreateBugFromJobResponse,
  type AiJob,
  type AiLinkedBug,
  type AiSimilarErrorJob,
  type AiSimilarErrorsResponse,
} from '@/api/ai'
import {
  aiJobStatusText,
  aiJobStatusTone,
  formatAiDateTime,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import {
  WORK_ITEM_PRIORITY_OPTIONS,
  WORK_ITEM_SEVERITY_OPTIONS,
} from '@/features/workitem/itemFormat'

/**
 * 任务池异常单「提交 BUG 修复单」与相似错误归并弹窗（STEADTRACK-73）。
 *
 * - 打开时加载同项目、同阶段、同错误码且归一化指纹一致的相似异常单；
 * - 若当前异常单已关联未关闭 BUG，默认给出防重提示，支持一键预览、追加关联或显式确认新建；
 * - 提交时携带 Idempotency-Key 防止重复建单。
 */
const props = defineProps<{
  modelValue: boolean
  job: AiJob | null
}>()

const emit = defineEmits<{
  'update:modelValue': [value: boolean]
  created: [response: AiCreateBugFromJobResponse, mode: 'create' | 'link']
  'peek-bug': [itemKey: string]
}>()

const loading = ref(false)
const loadError = ref('')
const submitError = ref('')
const submitting = ref(false)
const linking = ref(false)
const data = ref<AiSimilarErrorsResponse | null>(null)
const selectedIds = ref<string[]>([])
const descriptionTouched = ref(false)
const confirmCreateNew = ref(false)
const idempotencyKey = ref('')
let fetchToken = 0

const form = reactive<{
  title: string
  description: string
  severity: AiBugSeverity
  priority: AiBugPriority
  takeoverLinked: boolean
}>({
  title: '',
  description: '',
  severity: 'major',
  priority: 'P1',
  takeoverLinked: false,
})

const dialogVisible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const primaryOpenBug = computed<AiLinkedBug | null>(() => {
  const list = data.value?.openLinkedBugs ?? []
  return list[0] ?? null
})

const similarJobs = computed<AiSimilarErrorJob[]>(() => data.value?.similarJobs ?? [])

const selectedSet = computed(() => new Set(selectedIds.value))

const selectedCount = computed(() => selectedIds.value.length)

/** 尚未关联到 primaryOpenBug 的已勾选异常单 ID，用于精准追加关联与按钮计数。 */
const unlinkedIdsForPrimaryBug = computed<string[]>(() => {
  const primary = primaryOpenBug.value
  if (!primary) {
    return []
  }
  return similarJobs.value
    .filter(
      (entry) =>
        selectedSet.value.has(entry.id) &&
        !entry.linkedBugs.some((bug) => bug.itemKey === primary.itemKey),
    )
    .map((entry) => entry.id)
})

const unlinkedForPrimaryBugCount = computed(() => unlinkedIdsForPrimaryBug.value.length)

const showCreateForm = computed(() => {
  if (!data.value) {
    return false
  }
  return !data.value.hasOpenLinkedBug || confirmCreateNew.value
})

const canSubmitCreate = computed(() => {
  if (!data.value || !data.value.canCreateBug || !showCreateForm.value) {
    return false
  }
  return (
    !submitting.value &&
    !linking.value &&
    form.title.trim().length > 0 &&
    form.title.trim().length <= 200 &&
    selectedIds.value.length > 0
  )
})

const canSubmitLink = computed(() => {
  if (!data.value || !data.value.canCreateBug || !primaryOpenBug.value) {
    return false
  }
  return !submitting.value && !linking.value && unlinkedForPrimaryBugCount.value > 0
})

function refreshIdempotencyKey(): void {
  idempotencyKey.value = createAiIdempotencyKey('ai-bug')
}

function resetState(): void {
  loadError.value = ''
  submitError.value = ''
  submitting.value = false
  linking.value = false
  data.value = null
  selectedIds.value = []
  descriptionTouched.value = false
  confirmCreateNew.value = false
  form.title = ''
  form.description = ''
  form.severity = 'major'
  form.priority = 'P1'
  form.takeoverLinked = false
  refreshIdempotencyKey()
}

async function loadSimilarErrors(jobId: string): Promise<void> {
  const token = (fetchToken += 1)
  loading.value = true
  loadError.value = ''
  submitError.value = ''
  try {
    const res = await fetchSimilarAiErrors(jobId, 50)
    if (token !== fetchToken || !props.modelValue || props.job?.id !== jobId) {
      return
    }
    data.value = res
    form.title = res.suggestedTitle
    form.description = res.suggestedDescription
    form.severity = res.suggestedSeverity || 'major'
    form.priority = res.suggestedPriority || 'P1'
    form.takeoverLinked = false
    descriptionTouched.value = false
    confirmCreateNew.value = !res.hasOpenLinkedBug

    const defaults = res.similarJobs.filter((item) => item.defaultSelected).map((item) => item.id)
    selectedIds.value = defaults.length > 0 ? defaults : [res.jobId]
    refreshIdempotencyKey()
  } catch (error) {
    if (token !== fetchToken) {
      return
    }
    loadError.value = resolveAiErrorMessage(error, '加载相似异常任务失败，请稍后重试')
  } finally {
    if (token === fetchToken) {
      loading.value = false
    }
  }
}

watch(
  () => [props.modelValue, props.job?.id] as const,
  ([visible, jobId]) => {
    if (!visible || !jobId) {
      fetchToken += 1
      resetState()
      return
    }
    resetState()
    void loadSimilarErrors(jobId)
  },
  { immediate: true },
)

function escapeMarkdownCell(text: string): string {
  return text.replace(/[\r\n]+/g, ' ').replace(/\|/g, '\\|').trim()
}

function rebuildTableInDescription(ids: readonly string[]): void {
  if (descriptionTouched.value || !data.value) {
    return
  }
  const marker = '## 待修复关联异常任务清单'
  const idx = form.description.indexOf(marker)
  if (idx < 0) {
    return
  }
  const chosenSet = new Set(ids)
  const chosenRows = data.value.similarJobs.filter((entry) => chosenSet.has(entry.id))
  const lines = [
    marker,
    '',
    '| 任务 ID | 来源工作项 | 阶段 | 执行器节点 | 发生时间 | 状态 |',
    '| --- | --- | --- | --- | --- | --- |',
    ...chosenRows.map((row) => {
      const itemText = escapeMarkdownCell(
        row.itemTitle ? `${row.itemKey} ${row.itemTitle.slice(0, 60)}` : row.itemKey,
      )
      const nodeText = escapeMarkdownCell(row.leaseOwner || '—')
      const timeText = escapeMarkdownCell(formatAiDateTime(row.occurredAt || row.createdAt))
      const statusText = escapeMarkdownCell(aiJobStatusText(row.status))
      return `| #${row.id} | ${itemText} | ${escapeMarkdownCell(row.stageLabel)} | ${nodeText} | ${timeText} | ${statusText} |`
    }),
  ]
  form.description = `${form.description.slice(0, idx)}${lines.join('\n')}\n`
}

function toggleJobSelection(jobId: string, checked: boolean): void {
  const next = new Set(selectedIds.value)
  if (checked) {
    next.add(jobId)
  } else {
    next.delete(jobId)
  }
  selectedIds.value = similarJobs.value.filter((item) => next.has(item.id)).map((item) => item.id)
  rebuildTableInDescription(selectedIds.value)
  refreshIdempotencyKey()
}

function selectAllUnlinked(): void {
  selectedIds.value = similarJobs.value
    .filter((item) => item.current || !item.hasOpenLinkedBug)
    .map((item) => item.id)
  rebuildTableInDescription(selectedIds.value)
  refreshIdempotencyKey()
}

function onFormFieldChanged(): void {
  submitError.value = ''
  refreshIdempotencyKey()
}

function onDescriptionInput(): void {
  descriptionTouched.value = true
  onFormFieldChanged()
}

function openBugPeek(itemKey: string): void {
  emit('peek-bug', itemKey)
}

function revealCreateForm(): void {
  confirmCreateNew.value = true
  submitError.value = ''
}

async function handleCreateSubmit(): Promise<void> {
  const currentJob = props.job
  if (!currentJob || !canSubmitCreate.value) {
    return
  }
  submitting.value = true
  submitError.value = ''
  try {
    const response = await createBugFromAiJob(currentJob.id, {
      title: form.title.trim(),
      description: form.description.trim() || null,
      severity: form.severity,
      priority: form.priority,
      linkJobIds: [...selectedIds.value],
      takeoverLinked: form.takeoverLinked && Boolean(data.value?.canTakeover),
      idempotencyKey: idempotencyKey.value,
    })
    emit('created', response, 'create')
    dialogVisible.value = false
  } catch (error) {
    submitError.value = resolveAiErrorMessage(error, '创建 BUG 修复单失败，请稍后重试')
  } finally {
    submitting.value = false
  }
}

async function handleLinkToExisting(): Promise<void> {
  const currentJob = props.job
  const primary = primaryOpenBug.value
  const targetIds = [...unlinkedIdsForPrimaryBug.value]
  if (!currentJob || !primary || !canSubmitLink.value || targetIds.length === 0) {
    return
  }
  linking.value = true
  submitError.value = ''
  try {
    const response = await linkBugToAiJobs(currentJob.id, {
      bugItemKey: primary.itemKey,
      linkJobIds: targetIds,
      takeoverLinked: form.takeoverLinked && Boolean(data.value?.canTakeover),
    })
    emit('created', response, 'link')
    dialogVisible.value = false
  } catch (error) {
    submitError.value = resolveAiErrorMessage(error, '追加关联 BUG 修复单失败，请稍后重试')
  } finally {
    linking.value = false
  }
}

function retryLoad(): void {
  if (props.job?.id) {
    void loadSimilarErrors(props.job.id)
  }
}
</script>

<template>
  <el-dialog
    v-model="dialogVisible"
    title="提交 BUG 修复单并归并相似错误"
    width="820px"
    :z-index="1100"
    destroy-on-close
    append-to-body
    class="ai-create-bug-dialog"
    data-test="ai-create-bug-dialog"
  >
    <div v-if="loading" class="bug-dialog__state" data-test="ai-create-bug-loading">
      <el-skeleton :rows="6" animated />
    </div>

    <div v-else-if="loadError" class="bug-dialog__state" data-test="ai-create-bug-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="ai-create-bug-retry-load" @click="retryLoad">
        重试加载
      </el-button>
    </div>

    <div v-else-if="data" class="bug-dialog__body">
      <!-- 归属项目与归一化指纹概览 -->
      <div class="bug-dialog__context" data-test="ai-create-bug-context">
        <div class="ctx-item">
          <span class="ctx-item__label">归属项目</span>
          <span class="ctx-item__val">{{ data.projectName }}（{{ data.projectKey }}）</span>
        </div>
        <div class="ctx-item">
          <span class="ctx-item__label">阶段 / 错误码</span>
          <span class="ctx-item__val mono">{{ data.stageLabel }} · {{ data.errorCode }}</span>
        </div>
        <div class="ctx-item">
          <span class="ctx-item__label">归一化指纹</span>
          <span class="ctx-item__val mono" data-test="ai-create-bug-fingerprint">
            {{ data.errorFingerprint }}
          </span>
        </div>
      </div>

      <!-- 防重提醒：当前异常单已关联未关闭 BUG -->
      <div
        v-if="data.hasOpenLinkedBug && primaryOpenBug"
        class="bug-dialog__dup-banner"
        data-test="ai-create-bug-dup-banner"
      >
        <el-alert
          type="warning"
          show-icon
          :closable="false"
          :title="`当前异常单已关联未关闭修复单 ${primaryOpenBug.itemKey}（${primaryOpenBug.stateName || '处理中'}）`"
          description="建议直接查看已有修复单，或将下方未关联的相似异常单追加关联至该修复单，避免重复建单。"
        />
        <div class="dup-actions">
          <el-button
            size="small"
            type="primary"
            plain
            data-test="ai-create-bug-peek-existing"
            @click="openBugPeek(primaryOpenBug.itemKey)"
          >
            查看修复单 {{ primaryOpenBug.itemKey }}
          </el-button>
          <el-button
            v-if="data.canCreateBug"
            size="small"
            type="warning"
            plain
            :disabled="!canSubmitLink"
            :loading="linking"
            data-test="ai-create-bug-append-existing"
            @click="handleLinkToExisting"
          >
            追加关联至 {{ primaryOpenBug.itemKey }}（{{ unlinkedForPrimaryBugCount }} 条新增）
          </el-button>
          <el-button
            v-if="!confirmCreateNew && data.canCreateBug"
            size="small"
            text
            data-test="ai-create-bug-force-new"
            @click="revealCreateForm"
          >
            仍要新建 BUG 修复单
          </el-button>
        </div>
      </div>

      <!-- 权限不可建单提示 -->
      <el-alert
        v-if="!data.canCreateBug"
        type="info"
        show-icon
        :closable="false"
        title="当前无权在此项目创建 BUG 工作项（项目已归档或缺少创建工作项权限）。"
        data-test="ai-create-bug-no-permission"
      />

      <!-- 相似错误清单选择 -->
      <section class="similar-section" data-test="ai-similar-jobs-section">
        <div class="similar-head">
          <div>
            <h3 class="similar-title">
              同项目相似异常单
              <span class="similar-count">{{ similarJobs.length }} 条</span>
            </h3>
            <p class="similar-sub">
              按「同项目 + 同阶段 + 同错误码 + 归一化错误指纹」匹配；已勾选
              <strong data-test="ai-similar-selected-count">{{ selectedCount }}</strong> 条归并关联。
              <span v-if="selectedCount === 0" class="similar-warn" data-test="ai-similar-empty-selection">
                请至少勾选一条异常单
              </span>
            </p>
          </div>
          <el-button
            size="small"
            text
            data-test="ai-similar-select-default"
            @click="selectAllUnlinked"
          >
            恢复默认勾选
          </el-button>
        </div>

        <ul class="similar-list" data-test="ai-similar-jobs-list">
          <li
            v-for="entry in similarJobs"
            :key="entry.id"
            class="similar-row"
            :class="{ 'is-linked': entry.hasOpenLinkedBug && !entry.current }"
            data-test="ai-similar-job-row"
            :data-job-id="entry.id"
          >
            <label class="similar-check">
              <input
                type="checkbox"
                :checked="selectedSet.has(entry.id)"
                :data-test="`ai-similar-check-${entry.id}`"
                @change="toggleJobSelection(entry.id, ($event.target as HTMLInputElement).checked)"
              />
            </label>
            <div class="similar-row__main">
              <div class="similar-row__top">
                <span class="mono similar-row__id">#{{ entry.id }}</span>
                <span class="mono similar-row__key">{{ entry.itemKey }}</span>
                <span class="similar-row__item-title">{{ entry.itemTitle || '（未命名）' }}</span>
                <el-tag
                  v-if="entry.current"
                  size="small"
                  type="primary"
                  effect="plain"
                  :disable-transitions="true"
                >
                  当前异常单
                </el-tag>
                <el-tag
                  size="small"
                  :type="aiJobStatusTone(entry.status)"
                  :disable-transitions="true"
                >
                  {{ aiJobStatusText(entry.status) }}
                </el-tag>
              </div>
              <div class="similar-row__meta">
                <span>{{ entry.projectName }}（{{ entry.projectKey }}）</span>
                <span>·</span>
                <span>{{ entry.stageLabel }}</span>
                <span>·</span>
                <span>节点 {{ entry.leaseOwner || '—' }}</span>
                <span>·</span>
                <span>{{ formatAiDateTime(entry.occurredAt || entry.createdAt) }}</span>
              </div>
              <div v-if="entry.errorSummary" class="similar-row__err">
                {{ entry.errorSummary }}
              </div>
              <div v-if="entry.linkedBugs.length > 0" class="similar-row__bugs">
                <button
                  v-for="bug in entry.linkedBugs"
                  :key="bug.itemKey"
                  type="button"
                  class="linked-bug-chip"
                  :class="{ 'is-closed': bug.closed }"
                  data-test="ai-similar-linked-bug"
                  @click.stop="openBugPeek(bug.itemKey)"
                >
                  已关联 {{ bug.itemKey }}
                  <span v-if="bug.stateName">（{{ bug.stateName }}）</span>
                </button>
              </div>
            </div>
          </li>
        </ul>
      </section>

      <!-- 新建 BUG 表单 -->
      <section v-if="showCreateForm" class="bug-form-section" data-test="ai-create-bug-form">
        <el-form label-position="top">
          <el-form-item label="BUG 标题" required>
            <el-input
              v-model="form.title"
              maxlength="200"
              show-word-limit
              placeholder="请输入 BUG 标题"
              data-test="ai-create-bug-title"
              @input="onFormFieldChanged"
            />
          </el-form-item>

          <div class="bug-form-row">
            <el-form-item label="严重程度">
              <el-select
                v-model="form.severity"
                class="w-full"
                data-test="ai-create-bug-severity"
                @change="onFormFieldChanged"
              >
                <el-option
                  v-for="opt in WORK_ITEM_SEVERITY_OPTIONS"
                  :key="opt.value"
                  :label="opt.label"
                  :value="opt.value"
                />
              </el-select>
            </el-form-item>

            <el-form-item label="优先级">
              <el-select
                v-model="form.priority"
                class="w-full"
                data-test="ai-create-bug-priority"
                @change="onFormFieldChanged"
              >
                <el-option
                  v-for="opt in WORK_ITEM_PRIORITY_OPTIONS"
                  :key="opt.value"
                  :label="opt.label"
                  :value="opt.value"
                />
              </el-select>
            </el-form-item>
          </div>

          <el-form-item label="描述正文（Markdown，已自动脱敏）">
            <el-input
              v-model="form.description"
              type="textarea"
              :rows="10"
              placeholder="自动填入脱敏后的异常上下文与关联任务清单"
              data-test="ai-create-bug-description"
              @input="onDescriptionInput"
            />
          </el-form-item>

          <div class="takeover-row">
            <label class="takeover-label">
              <input
                v-model="form.takeoverLinked"
                type="checkbox"
                :disabled="!data.canTakeover"
                data-test="ai-create-bug-takeover"
                @change="onFormFieldChanged"
              />
              <span>提交后同时将所选失败任务标记为人工接管</span>
            </label>
            <span v-if="!data.canTakeover" class="takeover-hint">
              需要项目负责人或系统管理员权限
            </span>
          </div>
        </el-form>
      </section>

      <el-alert
        v-if="submitError"
        type="error"
        show-icon
        :closable="false"
        :title="submitError"
        data-test="ai-create-bug-submit-error"
      />
    </div>

    <template #footer>
      <div class="dialog-footer">
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button
          v-if="showCreateForm"
          type="primary"
          :disabled="!canSubmitCreate"
          :loading="submitting"
          data-test="ai-create-bug-submit"
          @click="handleCreateSubmit"
        >
          创建 BUG 修复单（关联 {{ selectedCount }} 条）
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.bug-dialog__state {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 10px;
  padding: 12px 0;
}

.bug-dialog__body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.bug-dialog__context {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  padding: 10px 14px;
  border-radius: 12px;
  background: var(--v3-surface-2, #f7f8fa);
  border: 1px solid var(--v3-line, #e6e8ec);
}

.ctx-item {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}

.ctx-item__label {
  font-size: 11.5px;
  color: var(--v3-ink-3, #7a8194);
}

.ctx-item__val {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--v3-ink, #1f2430);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mono {
  font-family: var(--font-mono, ui-monospace, monospace);
}

.bug-dialog__dup-banner {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.dup-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.similar-section {
  border: 1px solid var(--v3-line, #e6e8ec);
  border-radius: 12px;
  padding: 12px 14px;
  background: var(--v3-surface, #ffffff);
}

.similar-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.similar-title {
  font-size: 13.5px;
  font-weight: 650;
  color: var(--v3-ink, #1f2430);
  display: flex;
  align-items: center;
  gap: 8px;
}

.similar-count {
  font-size: 11.5px;
  font-weight: 560;
  padding: 1px 8px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb, 31, 36, 48), 0.06);
  color: var(--v3-ink-2, #4b5264);
}

.similar-sub {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3, #7a8194);
}

.similar-warn {
  margin-left: 6px;
  color: var(--v3-err, #d93025);
  font-weight: 560;
}

.similar-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 220px;
  overflow-y: auto;
  padding-right: 4px;
}

.similar-row {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--v3-surface-2, #f7f8fa);
  border: 1px solid transparent;
}

.similar-row.is-linked {
  opacity: 0.72;
  background: rgba(var(--v3-rgb, 31, 36, 48), 0.03);
}

.similar-check {
  padding-top: 2px;
  cursor: pointer;
}

.similar-row__main {
  min-width: 0;
  flex: 1;
}

.similar-row__top {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.similar-row__id {
  font-size: 11.5px;
  color: var(--v3-ink-3, #7a8194);
}

.similar-row__key {
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-brand-ink, #3b5ccc);
}

.similar-row__item-title {
  font-size: 12.5px;
  font-weight: 560;
  color: var(--v3-ink, #1f2430);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 340px;
}

.similar-row__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 6px;
  margin-top: 3px;
  font-size: 11.5px;
  color: var(--v3-ink-3, #7a8194);
}

.similar-row__err {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--v3-err, #d93025);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.similar-row__bugs {
  margin-top: 5px;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.linked-bug-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: 99px;
  border: 1px solid var(--warning-bd, rgba(217, 119, 6, 0.35));
  background: var(--warning-bg, rgba(245, 158, 11, 0.12));
  color: var(--warning-text, #b45309);
  font-size: 11.5px;
  font-weight: 560;
  cursor: pointer;
}

.linked-bug-chip:hover {
  text-decoration: underline;
}

.linked-bug-chip.is-closed {
  border-color: var(--success-bd, rgba(16, 185, 129, 0.35));
  background: var(--success-bg, rgba(16, 185, 129, 0.1));
  color: var(--success-text, #047857);
}

.bug-form-section {
  padding-top: 4px;
}

.bug-form-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
}

.w-full {
  width: 100%;
}

.takeover-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.takeover-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  color: var(--v3-ink-2, #4b5264);
  cursor: pointer;
}

.takeover-hint {
  font-size: 11.5px;
  color: var(--v3-ink-3, #7a8194);
}

.dialog-footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

@media (max-width: 720px) {
  .bug-dialog__context,
  .bug-form-row {
    grid-template-columns: 1fr;
  }
}
</style>
