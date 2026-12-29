<script setup lang="ts">
import { computed, ref } from 'vue'
import type { PublishQueueEntry, PublishQueueResponse } from '@/api/releases'
import CopyableCode from './CopyableCode.vue'
import {
  formatBranchShortName,
  formatReleaseDateTime,
  manifestRevisionStatusText,
  riskLevelText,
  riskLevelTone,
  shortSha,
} from './releaseFormat'

const props = withDefaults(
  defineProps<{
    baseBranch: string
    branchOptions: ReadonlyArray<string>
    queue: PublishQueueResponse | null | undefined
    loading?: boolean
    errorMessage?: string
  }>(),
  {
    loading: false,
    errorMessage: '',
  },
)

const emit = defineEmits<{
  (e: 'update:baseBranch', value: string): void
  (e: 'open-release', releaseId: string): void
  (e: 'refresh'): void
}>()

const normalizedOptions = computed<Array<{ value: string; label: string }>>(() => {
  const seen = new Set<string>()
  const result: Array<{ value: string; label: string }> = []
  const append = (raw: string): void => {
    const cleaned = raw.trim()
    if (!cleaned || seen.has(cleaned)) {
      return
    }
    seen.add(cleaned)
    result.push({ value: cleaned, label: formatBranchShortName(cleaned) })
  }
  append(props.baseBranch)
  for (const item of props.branchOptions) {
    append(item)
  }
  if (!seen.has('main')) {
    append('main')
  }
  return result
})

const publishing = computed<PublishQueueEntry | null>(() => props.queue?.publishing ?? null)
const queuedEntries = computed<PublishQueueEntry[]>(() => props.queue?.queued ?? [])
const totalInQueue = computed(() => (publishing.value ? 1 : 0) + queuedEntries.value.length)
const driftedCount = computed(
  () => queuedEntries.value.filter((entry) => entry.baseDrifted).length,
)
const mobileExpanded = ref(false)
const mobileSummaryText = computed(() => {
  if (totalInQueue.value === 0) {
    return '队列空闲'
  }
  const parts: string[] = []
  if (publishing.value) parts.push('发布中 1')
  if (queuedEntries.value.length > 0) parts.push(`排队 ${queuedEntries.value.length}`)
  if (driftedCount.value > 0) parts.push(`${driftedCount.value} 漂移`)
  return parts.join(' · ')
})

function onBranchChange(value: string | undefined): void {
  const next = (value ?? '').trim() || 'main'
  if (next !== props.baseBranch) {
    emit('update:baseBranch', next)
  }
}

function openEntry(entry: PublishQueueEntry): void {
  emit('open-release', entry.jointIterationId)
}
</script>

<template>
  <section class="queue-bar" data-test="release-queue-bar">
    <div class="queue-bar__head">
      <div class="queue-bar__title-group">
        <span class="queue-bar__badge">串行发布队列</span>
        <span class="queue-bar__branch-label">目标基线分支</span>
        <el-select
          :model-value="baseBranch"
          class="queue-bar__select"
          size="small"
          filterable
          allow-create
          default-first-option
          no-match-text="无匹配项"
          placeholder="选择目标分支"
          data-test="queue-branch-select"
          @change="onBranchChange"
        >
          <el-option
            v-for="opt in normalizedOptions"
            :key="opt.value"
            :label="opt.label"
            :value="opt.value"
          />
        </el-select>
        <span class="queue-bar__sha" data-test="queue-base-sha">
          当前基线 SHA：
          <CopyableCode
            v-if="queue?.latestBaseSha"
            :text="shortSha(queue?.latestBaseSha)"
            :copy-value="queue?.latestBaseSha"
            :title="queue?.latestBaseSha"
          />
          <code v-else>—</code>
        </span>
      </div>
      <div class="queue-bar__meta">
        <span class="queue-bar__count" data-test="queue-count">
          队列中 {{ totalInQueue }} 个集合
        </span>
        <el-button
          v-if="totalInQueue > 0"
          class="queue-mobile-toggle"
          size="small"
          plain
          data-test="queue-mobile-toggle"
          @click="mobileExpanded = !mobileExpanded"
        >
          {{ mobileExpanded ? '收起队列' : `展开（${mobileSummaryText}）` }}
        </el-button>
        <el-button
          size="small"
          :loading="loading"
          data-test="queue-refresh-btn"
          @click="emit('refresh')"
        >
          刷新队列
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="errorMessage"
      class="queue-bar__alert"
      type="warning"
      show-icon
      :closable="false"
      :title="errorMessage"
      data-test="queue-error"
    />

    <div v-else-if="loading && !queue" class="queue-bar__skeleton" data-test="queue-loading">
      <el-skeleton :rows="1" animated />
    </div>

    <div v-else-if="totalInQueue === 0" class="queue-bar__empty" data-test="queue-empty">
      当前分支 <code>{{ formatBranchShortName(baseBranch) }}</code> 发布队列空闲：同一时刻仅允许 1 个已冻结联合迭代集原子合并到目标分支。
    </div>

    <div v-else class="queue-bar__lanes-wrap">
      <div v-if="mobileExpanded" class="queue-mobile-hint">
        左右滑动查看全部排队集
      </div>
      <div class="queue-bar__lanes" :class="{ 'is-mobile-expanded': mobileExpanded }">
      <div
        v-if="publishing"
        class="queue-entry queue-entry--publishing"
        role="button"
        tabindex="0"
        data-test="queue-publishing-entry"
        :data-release-id="publishing.jointIterationId"
        @click="openEntry(publishing)"
        @keydown.enter="openEntry(publishing)"
      >
        <div class="queue-entry__top">
          <el-tag size="small" type="primary" effect="dark">正在发布</el-tag>
          <code class="queue-entry__key">{{ publishing.jointIterationKey }}</code>
          <span class="queue-entry__rev">r{{ publishing.frozenRevision ?? publishing.currentRevision }}</span>
          <el-tag size="small" :type="riskLevelTone(publishing.riskLevel)">
            {{ riskLevelText(publishing.riskLevel) }}
          </el-tag>
        </div>
        <div class="queue-entry__title">{{ publishing.title }}</div>
        <div class="queue-entry__foot">
          <span>状态：{{ manifestRevisionStatusText(publishing.currentRevisionStatus) }}</span>
          <span v-if="publishing.enqueuedAt">入队：{{ formatReleaseDateTime(publishing.enqueuedAt) }}</span>
        </div>
      </div>

      <div
        v-for="(entry, index) in queuedEntries"
        :key="entry.jointIterationId"
        class="queue-entry queue-entry--queued"
        :class="{ 'is-drifted': entry.baseDrifted }"
        role="button"
        tabindex="0"
        data-test="queue-queued-entry"
        :data-release-id="entry.jointIterationId"
        @click="openEntry(entry)"
        @keydown.enter="openEntry(entry)"
      >
        <div class="queue-entry__top">
          <el-tag size="small" type="warning">排队 #{{ entry.queuePosition ?? index + 1 }}</el-tag>
          <code class="queue-entry__key">{{ entry.jointIterationKey }}</code>
          <span class="queue-entry__rev">r{{ entry.frozenRevision ?? entry.currentRevision }}</span>
          <el-tag size="small" :type="riskLevelTone(entry.riskLevel)">
            {{ riskLevelText(entry.riskLevel) }}
          </el-tag>
        </div>
        <div class="queue-entry__title">{{ entry.title }}</div>
        <div class="queue-entry__foot">
          <span
            v-if="entry.baseDrifted"
            class="queue-entry__drift"
            data-test="queue-entry-drift"
          >
            基线已前进 · 正在/等待基于新基线 r{{ entry.currentRevision }} 重验（{{ manifestRevisionStatusText(entry.currentRevisionStatus) }}）
          </span>
          <span v-else>
            版本状态：{{ manifestRevisionStatusText(entry.currentRevisionStatus) }}
          </span>
        </div>
      </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.queue-bar {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  box-shadow: var(--v3-sh-1);
  padding: 14px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.queue-bar__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.queue-bar__title-group {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.queue-bar__badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 10px;
  border-radius: 999px;
  background: var(--v3-brand-soft, #efecff);
  color: var(--v3-brand-ink, #4536b8);
  font-size: 12px;
  font-weight: 600;
}

.queue-bar__branch-label {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.queue-bar__select {
  width: 170px;
}

.queue-bar__sha {
  font-size: 12px;
  color: var(--v3-ink-2, #544e44);
}

.queue-bar__sha code,
.queue-bar__empty code {
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
  font-family: var(--font-mono, monospace);
  font-size: 12px;
}

.queue-bar__meta {
  display: flex;
  align-items: center;
  gap: 10px;
}

.queue-bar__count {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.queue-bar__empty {
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  background: var(--v3-surface-2, #faf9f6);
  border: 1px dashed var(--n-200, #e4dfd6);
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.queue-bar__lanes {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(260px, 1fr));
  gap: 10px;
}

.queue-entry {
  border: 1px solid transparent;
  border-radius: var(--r-md, 10px);
  padding: 10px 12px;
  background: var(--v3-surface-2, #faf9f6);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 6px;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.queue-entry:hover {
  border-color: var(--brand-400, #8b78f0);
  box-shadow: var(--v3-sh-1);
}

.queue-entry--publishing {
  border-color: var(--brand-300, #b4a7ff);
  background: var(--brand-50, #efecff);
}

.queue-entry.is-drifted {
  border-color: var(--warning-bd, #f2d29b);
  background: var(--warning-bg, #fff1d6);
}

.queue-entry__top {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.queue-entry__key {
  font-weight: 700;
  font-size: 13px;
  color: var(--v3-ink, #1f1b16);
}

.queue-entry__rev {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
  font-family: var(--font-mono, monospace);
}

.queue-entry__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.queue-entry__foot {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.queue-entry__drift {
  color: var(--v3-warn, #955402);
  font-weight: 500;
}

.queue-mobile-toggle,
.queue-mobile-hint {
  display: none;
}

@media (max-width: 768px) {
  .queue-bar {
    padding: 12px 14px;
    gap: 10px;
  }

  .queue-bar__count {
    display: none;
  }

  .queue-mobile-toggle {
    display: inline-flex;
  }

  .queue-bar__lanes:not(.is-mobile-expanded) {
    display: none;
  }

  .queue-mobile-hint {
    display: block;
    margin-bottom: 6px;
    font-size: 12px;
    color: var(--v3-ink-3, #69635a);
  }

  .queue-bar__lanes.is-mobile-expanded {
    display: flex;
    overflow-x: auto;
    gap: 10px;
    padding-bottom: 4px;
    scroll-snap-type: x proximity;
  }

  .queue-bar__lanes.is-mobile-expanded .queue-entry {
    flex: 0 0 min(260px, 82vw);
    scroll-snap-align: start;
  }
}
</style>
