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
  formatAiDateTime,
  formatAiDuration,
  formatEventOffset,
  formatJobElapsed,
  isHeartbeatEvent,
  jobLogTail,
  jobResultSummary,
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

watch(
  () => props.job?.id,
  () => {
    expanded.value = false
    showHeartbeats.value = false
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
              :class="`job-event--${eventTypeTone(group.event.eventType)}`"
              data-test="ai-timeline-event"
            >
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
