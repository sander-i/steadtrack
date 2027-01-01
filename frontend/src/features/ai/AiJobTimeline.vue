<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { aiStageLabel, type AiJob } from '@/api/ai'
import {
  aiJobLiveStatus,
  aiJobStatusText,
  aiJobStatusTone,
  buildTimelineGroups,
  eventLogTail,
  eventTypeLabel,
  eventTypeTone,
  executorEventMeta,
  formatAiDateTime,
  formatAiDuration,
  formatEventOffset,
  formatJobElapsed,
  isExecutorEvent,
  isHeartbeatEvent,
  jobLogTail,
  jobResultSummary,
  type TagTone,
} from '@/features/ai/aiFormat'

/**
 * AI 最近任务摘要与事件时间线（STEADTRACK-31 §6.2）。
 *
 * 展示最近错误、结果摘要与日志摘要；事件时间线默认收起，可展开逐条查看。
 * 允许在历史任务之间切换（父组件负责按 jobId 拉取完整详情）。
 */
const props = withDefaults(
  defineProps<{
    job: AiJob | null
    jobs?: AiJob[]
    selectedJobId?: string | null
    loading?: boolean
  }>(),
  { jobs: () => [], selectedJobId: null, loading: false },
)

const emit = defineEmits<{ (e: 'select', jobId: string): void }>()

const expanded = ref(false)
const showHeartbeats = ref(false)
const expandedExecutorKeys = ref<Record<string, boolean>>({})

watch(
  () => props.job?.id,
  () => {
    expanded.value = false
    showHeartbeats.value = false
    expandedExecutorKeys.value = {}
  },
)

const history = computed<AiJob[]>(() => props.jobs ?? [])
const events = computed(() => props.job?.events ?? [])
const activeHistoryId = computed(() => props.selectedJobId ?? props.job?.id ?? null)
const heartbeatCount = computed(() => events.value.filter((event) => isHeartbeatEvent(event)).length)
const visibleEvents = computed(() =>
  showHeartbeats.value ? events.value : events.value.filter((event) => !isHeartbeatEvent(event)),
)
const timelineGroups = computed(() => buildTimelineGroups(visibleEvents.value))
const liveStatus = computed(() => aiJobLiveStatus(props.job))
const liveVisible = computed(() => {
  if (!props.job) {
    return false
  }
  const status = liveStatus.value
  return Boolean(
    status.model ||
      status.phaseText ||
      status.tokenText ||
      status.costText ||
      status.toolCount > 0 ||
      status.elapsedText !== '—',
  )
})

const stageText = computed(() => {
  const job = props.job
  if (!job) {
    return ''
  }
  return job.stageLabel || aiStageLabel(job.stage)
})

const logTail = computed(() => {
  const job = props.job
  if (!job) {
    return ''
  }
  const fromResult = jobLogTail(job)
  if (fromResult) {
    return fromResult
  }
  for (let index = job.events.length - 1; index >= 0; index -= 1) {
    const tail = eventLogTail(job.events[index])
    if (tail) {
      return tail
    }
  }
  return ''
})

const resultSummary = computed(() => jobResultSummary(props.job))
const summaryLine = computed(() => {
  const job = props.job
  if (!job) {
    return ''
  }
  return job.eventSummary || resultSummary.value || ''
})

const toggleLabel = computed(() =>
  expanded.value ? '收起事件时间线' : `展开事件时间线（${visibleEvents.value.length}）`,
)

function selectHistory(jobId: string): void {
  if (jobId !== activeHistoryId.value) {
    emit('select', jobId)
  }
}

function eventMeta(event: AiJob['events'][number]): string {
  const parts = [formatAiDateTime(event.createdAt)]
  if (event.seq) {
    parts.unshift(`#${event.seq}`)
  }
  const offset = formatEventOffset(event.createdAt, props.job?.startedAt)
  if (offset) {
    parts.push(offset)
  }
  return parts.join(' · ')
}

function groupDuration(group: { durationSeconds: number | null }): string {
  if (group.durationSeconds === null || group.durationSeconds <= 0) {
    return ''
  }
  return formatAiDuration(group.durationSeconds)
}

// ---------------------------------------------------------------------------
// 执行器事件（source=EXECUTOR）与 regent 结果展示
// ---------------------------------------------------------------------------
function isExecutorDetailOpen(key: string): boolean {
  return Boolean(expandedExecutorKeys.value[key])
}

function toggleExecutorDetail(key: string): void {
  expandedExecutorKeys.value = {
    ...expandedExecutorKeys.value,
    [key]: !expandedExecutorKeys.value[key],
  }
}

function formatDetailValue(value: unknown): string {
  if (value === null || value === undefined || value === '') {
    return '—'
  }
  if (typeof value === 'string') {
    return value
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value)
  }
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return String(value)
  }
}

function executorDetailEntries(event: AiJob['events'][number]): Array<{ key: string; value: string }> {
  const data = event.data
  if (!data || typeof data !== 'object') {
    return []
  }
  return Object.entries(data)
    .filter(([, value]) => value !== undefined)
    .map(([key, value]) => ({ key, value: formatDetailValue(value) }))
}

function executorDetailText(event: AiJob['events'][number]): string {
  return executorDetailEntries(event)
    .map((entry) => `${entry.key}: ${entry.value}`)
    .join('\n')
}

const regentResult = computed(() => props.job?.regentResult ?? null)

const regentStatus = computed(() => String(regentResult.value?.status ?? '').trim())

const regentStatusTone = computed<TagTone>(() => {
  switch (regentStatus.value.toUpperCase()) {
    case 'DONE':
      return 'success'
    case 'NEEDS_REVIEW':
      return 'warning'
    case 'FAILED':
    case 'CANCELED':
      return 'danger'
    default:
      return 'info'
  }
})

const regentHandoffHint = computed(() => {
  const value = regentResult.value?.handoffHint
  return typeof value === 'string' ? value.trim() : ''
})

const regentRemaining = computed<string[]>(() => {
  const raw = regentResult.value?.remaining
  if (!Array.isArray(raw)) {
    return []
  }
  return raw.map((item) => String(item ?? '').trim()).filter(Boolean)
})

function regentValueText(value: unknown): string {
  if (value === null || value === undefined || value === '') {
    return '—'
  }
  if (typeof value === 'string') {
    return value
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value)
  }
  if (Array.isArray(value)) {
    if (value.length === 0) {
      return '—'
    }
    if (value.every((item) => typeof item !== 'object' || item === null)) {
      return value.map((item) => regentValueText(item)).join('、')
    }
    return value.map((item) => regentValueText(item)).join('；')
  }
  try {
    return JSON.stringify(value)
  } catch {
    return String(value)
  }
}

function regentRecordEntries(record: unknown): Array<{ key: string; value: string }> {
  if (!record || typeof record !== 'object' || Array.isArray(record)) {
    return []
  }
  return Object.entries(record as Record<string, unknown>)
    .filter(([, value]) => value !== undefined && value !== null)
    .map(([key, value]) => ({ key, value: regentValueText(value) }))
}

const regentArtifacts = computed(() => regentRecordEntries(regentResult.value?.artifacts))

const regentChecks = computed<{
  flags: Array<{ key: string; value: string }>
  results: Array<{ name: string; status: string; detail: string }>
}>(() => {
  const flags: Array<{ key: string; value: string }> = []
  const results: Array<{ name: string; status: string; detail: string }> = []
  const raw: unknown = regentResult.value?.checks
  if (!raw || typeof raw !== 'object') {
    return { flags, results }
  }
  if (Array.isArray(raw)) {
    for (const item of raw) {
      if (item && typeof item === 'object') {
        const record = item as Record<string, unknown>
        results.push({
          name: String(record.name ?? '检查项'),
          status: String(record.status ?? (record.passed === true ? 'PASSED' : record.passed === false ? 'FAILED' : '')),
          detail: String(record.note ?? record.summary ?? ''),
        })
      }
    }
    return { flags, results }
  }
  for (const [key, value] of Object.entries(raw as Record<string, unknown>)) {
    if (key === 'results' && Array.isArray(value)) {
      for (const item of value) {
        if (item && typeof item === 'object') {
          const record = item as Record<string, unknown>
          const detailParts: string[] = []
          if (record.command !== undefined && record.command !== null && String(record.command).trim()) {
            detailParts.push(String(record.command))
          }
          if (record.exitCode !== undefined && record.exitCode !== null) {
            detailParts.push(`exit ${String(record.exitCode)}`)
          }
          if (record.summary !== undefined && record.summary !== null && String(record.summary).trim()) {
            detailParts.push(String(record.summary))
          }
          results.push({
            name: String(record.name ?? '检查项'),
            status: String(record.status ?? ''),
            detail: detailParts.join(' · '),
          })
        } else {
          results.push({ name: regentValueText(item), status: '', detail: '' })
        }
      }
      continue
    }
    if (value !== undefined && value !== null) {
      flags.push({ key, value: regentValueText(value) })
    }
  }
  return { flags, results }
})

const hasRegentResult = computed(
  () =>
    Boolean(regentStatus.value) ||
    Boolean(regentHandoffHint.value) ||
    regentRemaining.value.length > 0 ||
    regentArtifacts.value.length > 0 ||
    regentChecks.value.flags.length > 0 ||
    regentChecks.value.results.length > 0,
)
</script>

<template>
  <div class="job-timeline" data-test="ai-job-timeline">
    <div v-if="history.length > 1" class="job-history" data-test="ai-job-history">
      <span class="job-history__label">历史任务</span>
      <div class="job-history__list">
        <button
          v-for="item in history"
          :key="item.id"
          type="button"
          class="job-history__item"
          :class="{ 'job-history__item--active': item.id === activeHistoryId }"
          :data-job-id="item.id"
          data-test="ai-job-history-item"
          @click="selectHistory(item.id)"
        >
          <span>{{ item.stageLabel || aiStageLabel(item.stage) }}</span>
          <span class="job-history__status">{{ aiJobStatusText(item.status) }}</span>
          <span class="job-history__time">{{ formatAiDateTime(item.createdAt) }}</span>
        </button>
      </div>
    </div>

    <div v-if="!job" class="job-empty" data-test="ai-job-empty">
      暂无 AI 任务记录。点击「开始 AI 流程」创建第一个任务。
    </div>

    <div v-else class="job-card" :data-job-id="job.id">
      <div class="job-card__head">
        <div class="job-card__title-row">
          <span class="job-card__title">最近任务：{{ stageText }}</span>
          <el-tag
            size="small"
            :type="aiJobStatusTone(job.status)"
            :disable-transitions="true"
            data-test="ai-job-status"
          >
            {{ aiJobStatusText(job.status) }}
          </el-tag>
          <span v-if="loading" class="job-card__loading" data-test="ai-job-loading">
            加载详情中…
          </span>
        </div>
        <span class="job-card__id">任务 #{{ job.id }}</span>
      </div>

      <div
        v-if="liveVisible"
        class="job-live"
        :class="{ 'job-live--active': liveStatus.isLive }"
        data-test="ai-job-live"
      >
        <div class="job-live__head">
          <span class="job-live__label">当前状态</span>
          <span v-if="liveStatus.isLive" class="job-live__pulse">实时更新中</span>
        </div>
        <div class="job-live__grid">
          <span v-if="liveStatus.model" class="job-live__chip" data-test="ai-job-live-model">
            <span class="job-live__k">模型</span>
            <span class="job-live__v job-live__v--mono">{{ liveStatus.model }}</span>
          </span>
          <span
            v-if="liveStatus.elapsedText !== '—'"
            class="job-live__chip"
            data-test="ai-job-live-elapsed"
          >
            <span class="job-live__k">已用时间</span>
            <span class="job-live__v">{{ liveStatus.elapsedText }}</span>
          </span>
          <span v-if="liveStatus.toolCount > 0" class="job-live__chip" data-test="ai-job-live-tools">
            <span class="job-live__k">工具调用</span>
            <span class="job-live__v">{{ liveStatus.toolCount }} 次</span>
          </span>
          <span v-if="liveStatus.tokenText" class="job-live__chip" data-test="ai-job-live-tokens">
            <span class="job-live__k">tokens</span>
            <span class="job-live__v job-live__v--mono">{{ liveStatus.tokenText }}</span>
          </span>
          <span v-if="liveStatus.costText" class="job-live__chip" data-test="ai-job-live-cost">
            <span class="job-live__k">费用</span>
            <span class="job-live__v job-live__v--mono">{{ liveStatus.costText }}</span>
          </span>
        </div>
        <div v-if="liveStatus.phaseText" class="job-live__phase" data-test="ai-job-live-phase">
          <span class="job-live__k">当前进度</span>
          <span class="job-live__phase-text">{{ liveStatus.phaseText }}</span>
        </div>
      </div>

      <div v-if="job.cancelRequested" class="job-card__notice" data-test="ai-job-cancel-requested">
        已请求取消任务{{ job.cancellationReason ? `：${job.cancellationReason}` : '' }}，等待执行器停止。
      </div>

      <el-alert
        v-if="job.errorMessage"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        :title="job.errorMessage"
        data-test="ai-job-error"
      />

      <dl class="job-meta">
        <div class="job-meta__item">
          <dt>尝试 / 重试</dt>
          <dd data-test="ai-job-attempt">第 {{ job.attempt }} 次尝试 · 重试 {{ job.retryCount }} 次</dd>
        </div>
        <div class="job-meta__item">
          <dt>指定节点</dt>
          <dd data-test="ai-job-target-node">{{ job.targetNode || '—' }}</dd>
        </div>
        <div v-if="job.targetAgent" class="job-meta__item">
          <dt>目标 Agent</dt>
          <dd data-test="ai-job-target-agent">{{ job.targetAgent }}</dd>
        </div>
        <div v-if="job.thinkingLevel" class="job-meta__item">
          <dt>思考等级</dt>
          <dd data-test="ai-job-thinking-level">{{ job.thinkingLevel }}</dd>
        </div>
        <div class="job-meta__item">
          <dt>实际执行器</dt>
          <dd data-test="ai-job-executor">{{ job.leaseOwner || '—' }}</dd>
        </div>
        <div class="job-meta__item">
          <dt>开始时间</dt>
          <dd>{{ formatAiDateTime(job.startedAt) }}</dd>
        </div>
        <div class="job-meta__item">
          <dt>结束时间</dt>
          <dd>{{ formatAiDateTime(job.finishedAt) }}</dd>
        </div>
        <div class="job-meta__item">
          <dt>耗时</dt>
          <dd data-test="ai-job-elapsed">{{ formatJobElapsed(job) }}</dd>
        </div>
        <div class="job-meta__item">
          <dt>创建</dt>
          <dd>{{ job.createdByName || '—' }} · {{ formatAiDateTime(job.createdAt) }}</dd>
        </div>
      </dl>

      <div v-if="summaryLine" class="job-summary" data-test="ai-job-summary">
        <span class="job-summary__label">摘要</span>
        <span>{{ summaryLine }}</span>
      </div>

      <div v-if="logTail" class="job-log" data-test="ai-job-log-section">
        <div class="job-log__title">日志摘要</div>
        <pre class="job-log__pre" data-test="ai-job-log-tail">{{ logTail }}</pre>
      </div>

      <div v-if="hasRegentResult" class="job-regent" data-test="ai-job-regent-result">
        <div class="job-regent__head">
          <span class="job-log__title">Regent 执行结果</span>
          <el-tag
            v-if="regentStatus"
            size="small"
            :type="regentStatusTone"
            effect="plain"
            data-test="ai-regent-status"
          >
            {{ regentStatus }}
          </el-tag>
        </div>
        <div v-if="regentHandoffHint" class="job-regent__block" data-test="ai-regent-handoff-hint">
          <div class="job-regent__label">交接提示</div>
          <div class="job-regent__text">{{ regentHandoffHint }}</div>
        </div>
        <div v-if="regentRemaining.length > 0" class="job-regent__block" data-test="ai-regent-remaining">
          <div class="job-regent__label">未完成事项</div>
          <ul class="job-regent__list">
            <li v-for="(item, index) in regentRemaining" :key="index">{{ item }}</li>
          </ul>
        </div>
        <div v-if="regentArtifacts.length > 0" class="job-regent__block" data-test="ai-regent-artifacts">
          <div class="job-regent__label">产物</div>
          <dl class="job-regent__kv">
            <template v-for="entry in regentArtifacts" :key="entry.key">
              <dt>{{ entry.key }}</dt>
              <dd>{{ entry.value }}</dd>
            </template>
          </dl>
        </div>
        <div
          v-if="regentChecks.flags.length > 0 || regentChecks.results.length > 0"
          class="job-regent__block"
          data-test="ai-regent-checks"
        >
          <div class="job-regent__label">检查</div>
          <div v-if="regentChecks.flags.length > 0" class="job-regent__flags">
            <span v-for="flag in regentChecks.flags" :key="flag.key">
              {{ flag.key }}：{{ flag.value }}
            </span>
          </div>
          <ul v-if="regentChecks.results.length > 0" class="job-regent__list">
            <li v-for="(result, index) in regentChecks.results" :key="index">
              <span v-if="result.status" class="job-regent__check-status">{{ result.status }}</span>
              {{ result.name }}
              <span v-if="result.detail" class="job-regent__check-detail">— {{ result.detail }}</span>
            </li>
          </ul>
        </div>
      </div>

      <div class="job-events">
        <button
          type="button"
          class="job-events__toggle"
          data-test="ai-timeline-toggle"
          @click="expanded = !expanded"
        >
          {{ toggleLabel }}
        </button>
        <div v-if="expanded" class="job-events__body" data-test="ai-timeline">
          <div v-if="heartbeatCount > 0" class="job-events__filters">
            <button
              type="button"
              class="job-events__heartbeat-toggle"
              data-test="ai-timeline-heartbeat-toggle"
              @click="showHeartbeats = !showHeartbeats"
            >
              {{ showHeartbeats ? '隐藏心跳事件' : `显示心跳事件（${heartbeatCount}）` }}
            </button>
            <span class="job-events__hint">心跳只表示执行器仍在运行，默认折叠。</span>
          </div>
          <div v-if="timelineGroups.length === 0" class="job-events__empty" data-test="ai-timeline-empty">
            {{ events.length === 0 ? '暂无事件记录' : '仅心跳事件，已折叠' }}
          </div>
          <ol v-else class="job-events__list">
            <li
              v-for="group in timelineGroups"
              :key="group.key"
              class="job-event"
              :class="
                isExecutorEvent(group.event)
                  ? ['job-event--executor', `job-event--executor-${executorEventMeta(group.event.eventType).tone}`]
                  : `job-event--${eventTypeTone(group.event.eventType)}`
              "
              data-test="ai-timeline-event"
              :data-source="isExecutorEvent(group.event) ? 'EXECUTOR' : undefined"
              :data-event-type="group.event.eventType"
            >
              <template v-if="isExecutorEvent(group.event)">
                <div class="job-event__head job-event__head--executor">
                  <span class="job-event__icon" data-test="ai-executor-event-icon" aria-hidden="true">{{
                    executorEventMeta(group.event.eventType).icon
                  }}</span>
                  <span class="job-event__badge job-event__badge--executor" data-test="ai-executor-event-badge">{{
                    executorEventMeta(group.event.eventType).label
                  }}</span>
                  <span class="job-event__type">{{ group.event.eventType }}</span>
                  <span v-if="group.count > 1" class="job-event__repeat">
                    ×{{ group.count }}
                    <template v-if="groupDuration(group)"> · 持续 {{ groupDuration(group) }}</template>
                  </span>
                  <span class="job-event__meta">{{ eventMeta(group.event) }}</span>
                  <button
                    v-if="executorDetailEntries(group.event).length > 0"
                    type="button"
                    class="job-event__detail-toggle"
                    data-test="ai-executor-event-toggle"
                    @click="toggleExecutorDetail(group.key)"
                  >
                    {{ isExecutorDetailOpen(group.key) ? '收起详情' : '查看详情' }}
                  </button>
                </div>
                <div v-if="group.event.message" class="job-event__message">
                  {{ group.event.message }}
                </div>
                <pre
                  v-if="isExecutorDetailOpen(group.key)"
                  class="job-log__pre job-event__log job-event__detail"
                  data-test="ai-executor-event-detail"
                >{{ executorDetailText(group.event) }}</pre>
              </template>
              <template v-else>
                <div class="job-event__head">
                  <span class="job-event__badge">{{ eventTypeLabel(group.event.eventType) }}</span>
                  <span class="job-event__type">{{ group.event.eventType }}</span>
                  <span v-if="group.count > 1" class="job-event__repeat">
                    ×{{ group.count }}
                    <template v-if="groupDuration(group)"> · 持续 {{ groupDuration(group) }}</template>
                  </span>
                  <span class="job-event__meta">{{ eventMeta(group.event) }}</span>
                </div>
                <div v-if="group.event.message" class="job-event__message">
                  {{ group.event.message }}
                </div>
                <pre
                  v-if="eventLogTail(group.event)"
                  class="job-log__pre job-event__log"
                >{{ eventLogTail(group.event) }}</pre>
              </template>
            </li>
          </ol>
          <div v-if="events.length > 0 && heartbeatCount > 0" class="job-events__footnote">
            共 {{ events.length }} 条事件，其中心跳 {{ heartbeatCount }} 条。
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.job-timeline {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.job-history {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}

.job-history__label {
  flex: none;
  padding-top: 4px;
  font-size: 11.5px;
  color: var(--n-500);
}

.job-history__list {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.job-history__item {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 8px;
  font-size: 11.5px;
  color: var(--n-700);
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-full);
  cursor: pointer;
}

.job-history__item:hover {
  border-color: var(--brand-300);
}

.job-history__item--active {
  color: var(--brand-700);
  background: var(--brand-50);
  border-color: var(--brand-400);
}

.job-history__status {
  color: var(--n-500);
}

.job-history__time {
  color: var(--n-400);
}

.job-empty {
  padding: 14px 16px;
  font-size: 12.5px;
  color: var(--n-500);
  background: var(--n-50);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.job-card {
  padding: 14px 16px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.job-card__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.job-card__title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.job-card__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.job-card__loading {
  font-size: 11.5px;
  color: var(--n-500);
}

.job-card__id {
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  color: var(--n-400);
}

.job-card__notice {
  margin-top: 8px;
  font-size: 12px;
  color: var(--warning-text);
}

.job-live {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 10px;
  padding: 9px 11px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-left: 3px solid var(--n-300);
  border-radius: var(--r-sm);
}

.job-live--active {
  background: var(--brand-50);
  border-color: var(--brand-200);
  border-left-color: var(--brand-500);
}

.job-live__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.job-live__label {
  font-size: 11px;
  font-weight: 600;
  color: var(--n-500);
}

.job-live__pulse {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  color: var(--brand-600);
}

.job-live__pulse::before {
  content: '';
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--brand-500);
  animation: job-live-pulse 1.6s ease-in-out infinite;
}

@keyframes job-live-pulse {
  0%,
  100% {
    opacity: 1;
  }
  50% {
    opacity: 0.35;
  }
}

@media (prefers-reduced-motion: reduce) {
  .job-live__pulse::before {
    animation: none;
  }
}

.job-live__grid {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 8px;
}

.job-live__chip {
  display: inline-flex;
  align-items: baseline;
  gap: 5px;
  padding: 2px 7px;
  font-size: 11.5px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-full);
}

.job-live__k {
  font-size: 11px;
  color: var(--n-500);
}

.job-live__v {
  color: var(--n-800);
}

.job-live__v--mono {
  font-family: var(--font-mono, ui-monospace, monospace);
}

.job-live__phase {
  display: flex;
  gap: 7px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-800);
}

.job-live__phase .job-live__k {
  flex: none;
  padding-top: 1px;
}

.job-live__phase-text {
  min-width: 0;
  word-break: break-word;
}

.job-meta {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px 14px;
  margin: 12px 0 0;
}

.job-meta__item {
  min-width: 0;
}

.job-meta__item dt {
  margin-bottom: 2px;
  font-size: 11px;
  color: var(--n-500);
}

.job-meta__item dd {
  margin: 0;
  font-size: 12px;
  color: var(--n-800);
  word-break: break-word;
}

.job-summary {
  display: flex;
  gap: 8px;
  margin-top: 10px;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-700);
}

.job-summary__label {
  flex: none;
  color: var(--n-500);
}

.job-log {
  margin-top: 10px;
}

.job-log__title {
  margin-bottom: 4px;
  font-size: 11.5px;
  color: var(--n-500);
}

.job-log__pre {
  max-height: 220px;
  margin: 0;
  padding: 9px 10px;
  overflow: auto;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  line-height: 17px;
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--n-800);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.job-events {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--n-100);
}

.job-events__toggle {
  padding: 0;
  font-size: 12px;
  color: var(--brand-600);
  background: none;
  border: none;
  cursor: pointer;
}

.job-events__toggle:hover {
  color: var(--brand-500);
  text-decoration: underline;
}

.job-events__body {
  margin-top: 8px;
}

.job-events__filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.job-events__heartbeat-toggle {
  padding: 0;
  font-size: 11.5px;
  color: var(--n-500);
  background: none;
  border: none;
  text-decoration: underline dotted;
  cursor: pointer;
}

.job-events__heartbeat-toggle:hover {
  color: var(--brand-600);
}

.job-events__hint {
  font-size: 11px;
  color: var(--n-400);
}

.job-events__empty {
  font-size: 12px;
  color: var(--n-500);
}

.job-events__footnote {
  margin-top: 8px;
  font-size: 11px;
  color: var(--n-400);
}

.job-events__list {
  display: flex;
  flex-direction: column;
  gap: 0;
  margin: 0;
  padding: 0;
  list-style: none;
}

.job-event {
  position: relative;
  margin-left: 5px;
  padding: 7px 0 7px 16px;
  font-size: 12px;
  border-left: 1px solid var(--n-200);
}

.job-event::before {
  content: '';
  position: absolute;
  top: 12px;
  left: -4px;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--n-400);
  box-shadow: 0 0 0 2px var(--n-0);
}

.job-event--primary::before {
  background: var(--brand-500);
}

.job-event--success::before {
  background: var(--success-text);
}

.job-event--warning::before {
  background: var(--warning-text);
}

.job-event--danger::before {
  background: var(--danger-text);
}

/* 执行器事件（source=EXECUTOR）：虚线标记 + 独立图标与标签，区别于平台事件 */
.job-event--executor {
  border-left-style: dashed;
  border-left-color: var(--brand-300, var(--n-300));
  background: var(--n-50);
  border-radius: var(--r-sm);
  padding-left: 18px;
}

.job-event--executor::before {
  background: var(--n-0);
  border: 2px solid var(--brand-500);
  box-sizing: border-box;
}

.job-event--executor-danger::before {
  border-color: var(--danger-text);
}

.job-event--executor-success::before {
  border-color: var(--success-text);
}

.job-event__head--executor {
  gap: 4px 6px;
}

.job-event__icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  font-size: 11px;
  line-height: 16px;
  color: var(--brand-700);
  background: var(--brand-50);
  border-radius: 4px;
}

.job-event__badge--executor {
  color: var(--brand-700);
  background: var(--brand-50);
  border: 1px dashed var(--brand-300, var(--brand-400));
}

.job-event__detail-toggle {
  padding: 0 4px;
  font-size: 11px;
  color: var(--brand-600);
  background: none;
  border: none;
  cursor: pointer;
  text-decoration: underline dotted;
}

.job-event__detail-toggle:hover {
  color: var(--brand-500);
}

.job-event__detail {
  max-height: 220px;
}

/* Regent 结果区块 */
.job-regent {
  margin-top: 10px;
  padding: 10px 11px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.job-regent__head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.job-regent__block {
  margin-top: 8px;
}

.job-regent__label {
  margin-bottom: 2px;
  font-size: 11.5px;
  color: var(--n-500);
}

.job-regent__text {
  font-size: 12px;
  line-height: 18px;
  color: var(--n-800);
  white-space: pre-wrap;
  word-break: break-word;
}

.job-regent__list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-800);
  word-break: break-word;
}

.job-regent__kv {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 2px 10px;
  margin: 0;
  font-size: 12px;
  line-height: 18px;
}

.job-regent__kv dt {
  color: var(--n-500);
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
}

.job-regent__kv dd {
  margin: 0;
  color: var(--n-800);
  word-break: break-word;
}

.job-regent__flags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 10px;
  font-size: 12px;
  color: var(--n-800);
}

.job-regent__check-status {
  display: inline-block;
  margin-right: 4px;
  padding: 0 4px;
  font-size: 10.5px;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: 3px;
}

.job-regent__check-detail {
  color: var(--n-500);
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
}

.job-event__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 7px;
}

.job-event__badge {
  display: inline-flex;
  align-items: center;
  height: 18px;
  padding: 0 6px;
  font-size: 11px;
  font-weight: 600;
  line-height: 18px;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: var(--r-sm);
}

.job-event--primary .job-event__badge {
  color: var(--brand-700);
  background: var(--brand-50);
}

.job-event--success .job-event__badge {
  color: var(--success-text);
  background: var(--success-bg);
}

.job-event--warning .job-event__badge {
  color: var(--warning-text);
  background: var(--warning-bg, var(--n-100));
}

.job-event--danger .job-event__badge {
  color: var(--danger-text);
  background: var(--danger-bg);
}

.job-event__type {
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  color: var(--n-800);
}

.job-event__repeat {
  padding: 0 6px;
  font-size: 11px;
  line-height: 17px;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: var(--r-full);
}

.job-event__meta {
  font-size: 11px;
  color: var(--n-500);
}

.job-event__message {
  margin-top: 2px;
  line-height: 18px;
  color: var(--n-700);
  word-break: break-word;
}

.job-event--primary .job-event__message {
  color: var(--n-800);
  font-weight: 500;
}

.job-event__log {
  margin-top: 4px;
  max-height: 140px;
}

@media (max-width: 820px) {
  .job-meta {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
