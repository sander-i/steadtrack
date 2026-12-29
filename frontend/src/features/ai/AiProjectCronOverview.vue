<script setup lang="ts">
import { computed, ref } from 'vue'
import { AI_CONFIG_MODE_LABELS, type AiProjectCronSetting } from '@/api/ai'
import { describeAiCron } from '@/features/ai/aiCron'
import { projectColorFor } from '@/features/ai/aiDashboardMetrics'
import { formatAiDateTime } from '@/features/ai/aiFormat'

/**
 * 项目定时配置概览（STEADTRACK-34 / STEADTRACK-59 v3.0）：
 * - 顶部胶囊筛选：已开启 / 自定义覆盖 / 未开启 / 全部 + 默认基线 Cron 展示；
 * - 行内呈现项目头像、项目名称/Key、中文描述、Cron 表达式、状态与来源胶囊、最近更新与「去设置 →」；
 * - 保留全部既有 data-test 标识。
 */
const props = withDefaults(
  defineProps<{
    settings?: AiProjectCronSetting[]
    baselineCron?: string
  }>(),
  { settings: () => [], baselineCron: '0 0 2 * * *' },
)

type CronFilter = 'ALL' | 'ON' | 'CUSTOM' | 'OFF'

const filter = ref<CronFilter>('ALL')

const counts = computed(() => {
  const list = props.settings
  return {
    ON: list.filter((item) => item.cronEnabled).length,
    CUSTOM: list.filter((item) => item.configMode === 'CUSTOM').length,
    OFF: list.filter((item) => !item.cronEnabled).length,
    ALL: list.length,
  }
})

const filteredSettings = computed<AiProjectCronSetting[]>(() => {
  const list = props.settings
  if (filter.value === 'ON') {
    return list.filter((item) => item.cronEnabled)
  }
  if (filter.value === 'OFF') {
    return list.filter((item) => !item.cronEnabled)
  }
  if (filter.value === 'CUSTOM') {
    return list.filter((item) => item.configMode === 'CUSTOM')
  }
  return list
})

const filterPills = computed<Array<{ key: CronFilter; label: string; count: number }>>(() => [
  { key: 'ON', label: '已开启', count: counts.value.ON },
  { key: 'CUSTOM', label: '自定义覆盖', count: counts.value.CUSTOM },
  { key: 'OFF', label: '未开启', count: counts.value.OFF },
  { key: 'ALL', label: '全部', count: counts.value.ALL },
])

const effectiveBaselineCron = computed(() => props.baselineCron?.trim() || '0 0 2 * * *')

function modeText(mode: string | null | undefined): string {
  if (mode === 'GLOBAL' || mode === 'CUSTOM') {
    return `${AI_CONFIG_MODE_LABELS[mode]}（${mode}）`
  }
  return mode ?? '—'
}

function updaterText(setting: AiProjectCronSetting): string {
  return setting.updatedByName || setting.updatedBy || '—'
}

function cronDescription(expression: string | null | undefined): string {
  return describeAiCron(expression)
}

function avatarLabel(setting: AiProjectCronSetting): string {
  const name = (setting.projectName || setting.projectKey || '?').trim()
  return name.slice(0, 1).toUpperCase()
}

function settingsHref(projectKey: string): string {
  return `/projects/${encodeURIComponent(projectKey)}/settings`
}
</script>

<template>
  <section class="cron-v3" data-test="ai-cron-overview">
    <div v-if="settings.length === 0" class="v3-card cron-empty" data-test="ai-cron-overview-empty">
      <el-empty description="暂无项目定时配置" :image-size="72" />
    </div>

    <template v-else>
      <div class="cron-bar">
        <div class="cron-pills" role="tablist" aria-label="定时配置筛选">
          <button
            v-for="pill in filterPills"
            :key="pill.key"
            type="button"
            role="tab"
            class="v3-pill"
            :class="{ 'is-active': filter === pill.key }"
            :aria-selected="filter === pill.key"
            :data-test="`ai-cron-filter-${pill.key}`"
            @click="filter = pill.key"
          >
            {{ pill.label }}
            <b>{{ pill.count }}</b>
          </button>
        </div>
        <span class="cron-baseline" data-test="ai-cron-baseline">
          默认基线
          <code>{{ effectiveBaselineCron }}</code>
          · {{ cronDescription(effectiveBaselineCron) }}
        </span>
      </div>

      <div class="v3-card cron-list-card">
        <div v-if="filteredSettings.length === 0" class="cron-empty-inline">
          当前筛选条件下暂无项目定时配置。
        </div>
        <div v-else class="cron-rows">
          <article
            v-for="setting in filteredSettings"
            :key="setting.projectKey"
            class="cron-row"
            :class="{ 'is-off': !setting.cronEnabled }"
            data-test="ai-cron-overview-row"
          >
            <span
              class="cron-avatar"
              :style="{ background: projectColorFor(setting.projectKey) }"
              aria-hidden="true"
            >
              {{ avatarLabel(setting) }}
            </span>

            <div class="cron-proj">
              <a
                class="cron-project__name"
                :href="settingsHref(setting.projectKey)"
              >
                {{ setting.projectName || setting.projectKey }}
              </a>
              <span class="cron-sub" data-test="ai-cron-overview-project-key">
                {{ setting.projectKey }}
              </span>
            </div>

            <div class="cron-schedule">
              <div class="cron-description" data-test="ai-cron-overview-description">
                {{ cronDescription(setting.cronExpression) }}
              </div>
              <code class="cron-expression" data-test="ai-cron-overview-expression">
                {{ setting.cronExpression || '—' }}
              </code>
            </div>

            <div class="cron-tags">
              <el-tag
                size="small"
                :type="setting.cronEnabled ? 'success' : 'info'"
                :disable-transitions="true"
                data-test="ai-cron-overview-enabled"
              >
                {{ setting.cronEnabled ? '已开启' : '未开启' }}
              </el-tag>
              <span
                class="mode-pill"
                :class="{ 'is-custom': setting.configMode === 'CUSTOM' }"
                data-test="ai-cron-overview-mode"
              >
                {{ modeText(setting.configMode) }}
              </span>
              <div
                v-if="setting.effectiveSource && setting.effectiveSource !== setting.configMode"
                class="cron-sub"
                data-test="ai-cron-overview-effective-source"
              >
                生效来源：{{ modeText(setting.effectiveSource) }}
              </div>
            </div>

            <div class="cron-meta">
              <div class="cron-updater" data-test="ai-cron-overview-updater">
                {{ updaterText(setting) }}
              </div>
              <div class="cron-sub" data-test="ai-cron-overview-updated-at">
                {{ formatAiDateTime(setting.updatedAt) }}
              </div>
            </div>

            <a
              class="cron-go"
              :href="settingsHref(setting.projectKey)"
            >
              去设置 →
            </a>
          </article>
        </div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.cron-v3 {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.v3-card {
  background: var(--v3-surface);
  border-radius: var(--v3-r-card);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.cron-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.cron-pills {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.v3-pill {
  height: 34px;
  padding: 0 13px;
  border-radius: 99px;
  border: 0;
  background: var(--v3-surface);
  box-shadow: 0 0 0 1px var(--v3-line);
  color: var(--v3-ink-2);
  font-size: 13px;
  font-weight: 560;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.v3-pill b {
  font-size: 11.5px;
  background: rgba(var(--v3-rgb), 0.07);
  padding: 0 7px;
  border-radius: 99px;
  line-height: 18px;
}

.v3-pill.is-active {
  background: var(--v3-ink);
  color: var(--v3-bg);
  box-shadow: none;
}

.v3-pill.is-active b {
  background: var(--v3-pill-active-badge-bg);
  color: inherit;
}

.cron-baseline {
  font-size: 12.5px;
  color: var(--v3-ink-3);
}

.cron-baseline code {
  padding: 2px 7px;
  border-radius: 6px;
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink);
  font-family: var(--font-mono);
  font-size: 12px;
}

.cron-empty,
.cron-empty-inline {
  padding: 28px 16px;
  text-align: center;
  color: var(--v3-ink-3);
  font-size: 13px;
}

.cron-list-card {
  overflow: hidden;
}

.cron-row {
  display: grid;
  grid-template-columns: 40px minmax(0, 1.2fr) minmax(0, 1.5fr) minmax(170px, auto) 150px auto;
  gap: 16px;
  align-items: center;
  padding: 14px 18px;
}

.cron-row + .cron-row {
  box-shadow: 0 -1px 0 var(--v3-line);
}

.cron-row.is-off {
  opacity: 0.78;
}

.cron-avatar {
  width: 40px;
  height: 40px;
  border-radius: 12px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  color: #ffffff;
  font-size: 15px;
  font-weight: 700;
  line-height: 1;
  flex-shrink: 0;
}

.cron-proj {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.cron-project__name {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--v3-ink);
  text-decoration: none;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.cron-project__name:hover {
  color: var(--v3-brand-ink);
  text-decoration: underline;
}

.cron-schedule {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.cron-description {
  font-size: 13px;
  font-weight: 560;
  color: var(--v3-ink);
}

.cron-expression {
  display: inline-block;
  align-self: flex-start;
  padding: 1px 7px;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--v3-ink-2);
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
  border-radius: 6px;
}

.cron-tags {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.mode-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 9px;
  font-size: 11.5px;
  font-weight: 600;
  color: var(--v3-ink-2);
  background: rgba(var(--v3-rgb), 0.06);
  border-radius: 99px;
  white-space: nowrap;
}

.mode-pill.is-custom {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.cron-meta {
  min-width: 0;
}

.cron-updater {
  font-size: 12.5px;
  color: var(--v3-ink);
  white-space: nowrap;
}

.cron-sub {
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--v3-ink-3);
}

.cron-go {
  display: inline-flex;
  align-items: center;
  height: 28px;
  padding: 0 10px;
  border-radius: 9px;
  font-size: 12.5px;
  font-weight: 560;
  color: var(--v3-brand-ink);
  white-space: nowrap;
  text-decoration: none;
}

.cron-go:hover {
  background: var(--v3-brand-soft);
  text-decoration: none;
}

@media (max-width: 960px) {
  .cron-row {
    grid-template-columns: 40px minmax(0, 1fr) auto;
    gap: 8px 12px;
  }

  .cron-schedule {
    grid-column: 2 / 4;
  }

  .cron-tags,
  .cron-meta {
    display: none;
  }
}
</style>
