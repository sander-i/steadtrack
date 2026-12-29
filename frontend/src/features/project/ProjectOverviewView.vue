<script setup lang="ts">
import { computed, ref } from 'vue'
import { RouterLink } from 'vue-router'
import { useQuery } from '@tanstack/vue-query'
import { listProjectActivity } from '@/api/activity'
import { listIterations } from '@/api/iterations'
import { listMyWorkItems } from '@/api/me'
import { iterationKeys, qk } from '@/api/queryKeys'
import { listWorkItems, type WorkItemResponse } from '@/api/workitems'
import { activityActionLabel } from '@/features/activity/activityFormat'
import { useProjectFavorites } from '@/features/project/useProjectFavorites'
import {
  formatCount,
  formatDate,
  formatDateTime,
  projectKeyGradient,
} from '@/features/project/projectFormat'
import { useProjectContext } from '@/features/project/useProjectContext'
import ItemPriorityTag from '@/features/workitem/components/ItemPriorityTag.vue'
import ItemStateTag from '@/features/workitem/components/ItemStateTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import QuickCreateDialog from '@/features/workitem/QuickCreateDialog.vue'
import { formatDateOnly } from '@/features/workitem/itemFormat'
import { usePeek } from '@/features/workitem/usePeek'
import { formatRelativeTime } from '@/features/notification/notificationFormat'

/**
 * 项目概览（M6 / 设计 §7.3）：进入项目先看健康度与当前迭代。
 *
 * KPI 只有三个：完成率 / 未完成 / 逾期；迭代数字只保留在迭代卡与侧栏。
 */
const { projectKey, project, isFetching } = useProjectContext()
const { openPeek } = usePeek()
const { isStarred, toggle: toggleStar, pending: starPending } = useProjectFavorites()

const isArchived = computed(() => project.value?.status === 'ARCHIVED')

const iterationsQuery = useQuery({
  queryKey: computed(() => iterationKeys.list(projectKey.value)),
  queryFn: () => listIterations(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const iterations = computed(() => iterationsQuery.data.value ?? [])
const activeIteration = computed(
  () => iterations.value.find((iteration) => iteration.status === 'ACTIVE') ?? null,
)
const iterationPercent = computed(() => {
  const iteration = activeIteration.value
  if (!iteration || iteration.itemTotal <= 0) {
    return 0
  }
  return Math.round((iteration.itemDone / iteration.itemTotal) * 100)
})
const iterationRemainingDays = computed(() => {
  const end = activeIteration.value?.endDate
  if (!end) {
    return null
  }
  const target = new Date(`${end}T00:00:00`).getTime()
  return Math.ceil((target - Date.now()) / 86_400_000)
})

const myWorkQuery = useQuery({
  queryKey: computed(() =>
    qk.meWork({
      project: projectKey.value,
      stateCategory: ['todo', 'doing'],
      sort: 'dueDate,asc',
      page: 1,
      size: 5,
    }),
  ),
  queryFn: () =>
    listMyWorkItems({
      project: projectKey.value,
      stateCategory: ['todo', 'doing'],
      sort: 'dueDate,asc',
      page: 1,
      size: 5,
    }),
  enabled: computed(() => Boolean(projectKey.value)),
})
const myWork = computed(() => myWorkQuery.data.value?.list ?? [])

const overdueQuery = useQuery({
  queryKey: computed(() => qk.items(projectKey.value, { overdue: true, page: 1, size: 1 })),
  queryFn: () => listWorkItems(projectKey.value, { overdue: true, page: 1, size: 1 }),
  enabled: computed(() => Boolean(projectKey.value)),
})
const overdueCount = computed(() => overdueQuery.data.value?.total ?? 0)

const activityQuery = useQuery({
  queryKey: computed(() => qk.projectActivity(projectKey.value)),
  queryFn: () => listProjectActivity(projectKey.value, 5),
  enabled: computed(() => Boolean(projectKey.value)),
})

const completion = computed(() => {
  const total = project.value?.itemCount ?? 0
  const done = project.value?.doneItemCount ?? 0
  return {
    percent: total > 0 ? Math.round((done / total) * 100) : 0,
    done,
    total,
    pending: Math.max(total - done, 0),
  }
})

const createOpen = ref(false)

function openItem(item: WorkItemResponse): void {
  openPeek(item.itemKey)
}

function openActivity(itemKey: string): void {
  openPeek(itemKey)
}
</script>

<template>
  <section class="overview-page">
    <el-skeleton v-if="isFetching && !project" :rows="5" animated class="overview-skeleton" />

    <template v-else-if="project">
      <header class="overview-head">
        <span
          class="overview-head__key"
          :style="{ background: projectKeyGradient(project.key) }"
        >
          {{ project.key }}
        </span>
        <div class="overview-head__main">
          <div class="overview-head__title">
            {{ project.name }}
            <el-tag :type="isArchived ? 'info' : 'success'" size="small" effect="plain">
              {{ isArchived ? '已归档' : '进行中' }}
            </el-tag>
            <button
              type="button"
              class="overview-head__star"
              :class="{ 'is-on': isStarred(project.key) }"
              :disabled="starPending"
              :aria-label="isStarred(project.key) ? '取消收藏项目' : '收藏项目'"
              @click="toggleStar(project.key)"
            >
              <span
                :class="isStarred(project.key) ? 'i-carbon-star-filled' : 'i-carbon-star'"
              />
            </button>
          </div>
          <div class="overview-head__meta">
            <span>负责人 {{ project.ownerName }}</span>
            <span>·</span>
            <span>{{ formatCount(project.memberCount) }} 名成员</span>
            <span>·</span>
            <span>更新于 {{ formatDateTime(project.updatedAt) }}</span>
            <span>·</span>
            <span>创建于 {{ formatDate(project.createdAt) }}</span>
          </div>
        </div>
        <div class="overview-head__actions">
          <el-button @click="$router.push({ name: 'project-settings', params: { projectKey } })">
            项目设置
          </el-button>
          <el-button type="primary" :disabled="isArchived" @click="createOpen = true">
            <span class="i-carbon-add mr-1" />新建工作项
          </el-button>
        </div>
      </header>

      <div class="overview-grid">
        <div class="overview-main">
          <div class="overview-kpis">
            <div class="kpi">
              <span class="kpi__k">完成率</span>
              <b class="kpi__v">{{ completion.percent }}%</b>
              <div class="progress">
                <i :style="{ width: `${completion.percent}%` }" />
              </div>
              <span class="kpi__sub">{{ formatCount(completion.done) }} / {{ formatCount(completion.total) }} 已完成</span>
            </div>
            <div class="kpi">
              <span class="kpi__k">未完成</span>
              <b class="kpi__v">{{ formatCount(completion.pending) }}</b>
              <span class="kpi__sub">工作项</span>
            </div>
            <div class="kpi">
              <span class="kpi__k">逾期</span>
              <b class="kpi__v" :class="{ 'is-danger': overdueCount > 0 }">
                {{ formatCount(overdueCount) }}
              </b>
              <span class="kpi__sub">项已逾期</span>
            </div>
          </div>

          <section class="overview-card">
            <div class="overview-card__head">
              <div>
                <div class="overview-card__title">当前迭代</div>
                <div class="overview-card__sub">项目内最多一个进行中迭代</div>
              </div>
              <RouterLink
                :to="{ name: 'project-iterations', params: { projectKey } }"
                class="overview-card__more"
              >
                全部迭代
                <span class="i-carbon-arrow-right text-[12px]" />
              </RouterLink>
            </div>
            <div v-if="iterationsQuery.isPending.value" class="overview-iteration">
              <el-skeleton :rows="2" animated />
            </div>
            <div v-else-if="!activeIteration" class="overview-empty">
              当前没有进行中的迭代。
              <RouterLink :to="{ name: 'project-iterations', params: { projectKey } }">
                去规划迭代
              </RouterLink>
            </div>
            <div v-else class="overview-iteration">
              <div class="overview-iteration__top">
                <b>{{ activeIteration.name }}</b>
                <span class="overview-iteration__nums">
                  {{ activeIteration.itemDone }}/{{ activeIteration.itemTotal }}
                </span>
              </div>
              <div class="progress">
                <i :style="{ width: `${iterationPercent}%` }" />
              </div>
              <div class="overview-iteration__foot">
                <span>
                  {{ formatDateOnly(activeIteration.startDate) }} –
                  {{ formatDateOnly(activeIteration.endDate) }}
                </span>
                <span v-if="iterationRemainingDays !== null">
                  · 剩余 {{ Math.max(iterationRemainingDays, 0) }} 天
                </span>
                <span>· {{ iterationPercent }}% 已完成</span>
              </div>
            </div>
          </section>

          <section class="overview-card">
            <div class="overview-card__head">
              <div class="overview-card__title">我的工作项</div>
              <RouterLink
                :to="{ name: 'project-items', params: { projectKey }, query: { assignee: 'me' } }"
                class="overview-card__more"
              >
                查看全部
                <span class="i-carbon-arrow-right text-[12px]" />
              </RouterLink>
            </div>
            <div v-if="myWorkQuery.isPending.value" class="overview-list-skeleton">
              <el-skeleton :rows="3" animated />
            </div>
            <div v-else-if="myWork.length === 0" class="overview-empty">
              这个项目里没有分配给你的未完成工作项。
            </div>
            <ul v-else class="overview-items">
              <li
                v-for="item in myWork"
                :key="item.itemKey"
                class="overview-item"
                @click="openItem(item)"
              >
                <ItemTypeTag :type="item.type" icon-only />
                <span class="overview-item__key">{{ item.itemKey }}</span>
                <span class="overview-item__title">{{ item.title }}</span>
                <ItemStateTag :name="item.stateName" :category="item.stateCategory" />
                <ItemPriorityTag :value="item.priority" />
                <span class="overview-item__due">{{ formatDateOnly(item.dueDate) }}</span>
              </li>
            </ul>
          </section>
        </div>

        <aside class="overview-aside">
          <section class="overview-card">
            <div class="overview-card__head">
              <div class="overview-card__title">项目动态</div>
            </div>
            <div v-if="activityQuery.isPending.value" class="overview-list-skeleton">
              <el-skeleton :rows="4" animated />
            </div>
            <div v-else-if="(activityQuery.data.value ?? []).length === 0" class="overview-empty">
              暂无动态
            </div>
            <ul v-else class="activity">
              <li
                v-for="activity in activityQuery.data.value ?? []"
                :key="activity.id"
                class="activity__item"
                @click="openActivity(activity.itemKey)"
              >
                <el-avatar :size="24" class="activity__avatar">
                  {{ (activity.actorName ?? '?').slice(0, 1) }}
                </el-avatar>
                <div class="activity__main">
                  <p class="activity__text">
                    <b>{{ activity.actorName ?? '系统' }}</b>
                    {{ activityActionLabel(activity.field) }}
                    <span class="activity__target">{{ activity.itemTitle }}</span>
                  </p>
                  <span class="activity__meta">{{ formatRelativeTime(activity.at) }}</span>
                </div>
              </li>
            </ul>
          </section>
        </aside>
      </div>

      <QuickCreateDialog
        v-model="createOpen"
        :project-key="projectKey"
        project-locked
        @created="(item) => openPeek(item.itemKey)"
      />
    </template>
  </section>
</template>

<style scoped>
.overview-page {
  max-width: var(--page-max);
  margin-inline: auto;
}

.overview-skeleton {
  padding: 24px;
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
}

.overview-head {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 16px 20px;
  margin-bottom: 14px;
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  box-shadow: var(--v3-sh-1);
}

.overview-head__key {
  width: 48px;
  height: 48px;
  flex: none;
  display: grid;
  place-items: center;
  padding: 0 4px;
  overflow: hidden;
  font-family: var(--font-mono);
  font-size: 12px;
  font-weight: 700;
  color: #fff;
  background: linear-gradient(150deg, #7c68ef, #5240c9);
  border-radius: 12px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.overview-head__main {
  min-width: 0;
  flex: 1;
}

.overview-head__title {
  display: flex;
  align-items: center;
  gap: 8px;
  overflow: hidden;
  font-size: 22px;
  line-height: 1.3;
  font-weight: 700;
  letter-spacing: -0.02em;
  color: var(--v3-ink);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.overview-head__star {
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  font-size: 15px;
  color: var(--n-300);
  background: none;
  border: 0;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.overview-head__star:hover {
  color: var(--warning);
  background: rgba(var(--v3-rgb), 0.06);
}

.overview-head__star.is-on {
  color: #e3a008;
}

.overview-head__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  margin-top: 4px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.overview-head__actions {
  flex: none;
  display: flex;
  gap: 8px;
}

.overview-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 340px;
  gap: 14px;
  align-items: start;
}

.overview-main,
.overview-aside {
  min-width: 0;
}

.overview-aside {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.overview-kpis {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.kpi {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 15px 18px;
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  box-shadow: var(--v3-sh-1);
}

.kpi__k {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.kpi__v {
  font-size: 24px;
  line-height: 30px;
  font-weight: 700;
  color: var(--v3-ink);
  font-variant-numeric: tabular-nums;
}

.kpi__v.is-danger {
  color: var(--v3-err);
}

.kpi__sub {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.progress {
  height: 6px;
  margin-top: 2px;
  overflow: hidden;
  background: rgba(var(--v3-rgb), 0.08);
  border-radius: var(--r-full);
}

.progress i {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, #8b78f0, #5b4bd6);
}

.overview-card {
  margin-bottom: 14px;
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  box-shadow: var(--v3-sh-1);
  overflow: hidden;
}

.overview-card__head {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 15px 18px 10px;
}

.overview-card__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink);
}

.overview-card__sub {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.overview-card__more {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 12px;
  color: var(--n-500);
}

.overview-card__more:hover {
  color: var(--brand-600);
  text-decoration: none;
}

.overview-iteration {
  padding: 0 18px 16px;
}

.overview-iteration__top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 8px;
  font-size: 13px;
  color: var(--n-800);
}

.overview-iteration__nums {
  font-size: 12px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.overview-iteration__foot {
  margin-top: 7px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.overview-empty {
  padding: 6px 18px 18px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.overview-empty a {
  margin-left: 4px;
}

.overview-list-skeleton {
  padding: 0 18px 16px;
}

.overview-items {
  display: flex;
  flex-direction: column;
}

.overview-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 18px;
  border-top: 1px solid var(--v3-line);
  cursor: pointer;
  transition: background 0.15s var(--ease);
}

.overview-item:hover {
  background: var(--v3-surface-2);
}

.overview-item__key {
  flex: none;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--v3-ink-3);
}

.overview-item__title {
  min-width: 0;
  flex: 1;
  overflow: hidden;
  font-size: 13px;
  font-weight: 500;
  color: var(--v3-ink);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.overview-item__due {
  flex: none;
  font-size: 12px;
  color: var(--v3-ink-3);
  font-variant-numeric: tabular-nums;
}

.activity {
  display: flex;
  flex-direction: column;
  padding: 0 10px 10px;
  max-height: 420px;
  overflow-y: auto;
}

.activity__item {
  display: flex;
  gap: 9px;
  padding: 8px;
  border-radius: var(--r-md);
  cursor: pointer;
}

.activity__item:hover {
  background: var(--v3-surface-2);
}

.activity__avatar {
  flex: none;
  font-size: 11px;
  background: var(--v3-brand);
}

.activity__main {
  min-width: 0;
  flex: 1;
}

.activity__text {
  margin: 0;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-600);
}

.activity__text b {
  font-weight: 600;
  color: var(--n-800);
}

.activity__target {
  color: var(--n-800);
}

.activity__meta {
  display: block;
  margin-top: 1px;
  font-size: 11px;
  color: var(--n-400);
}

@media (max-width: 1100px) {
  .overview-grid {
    grid-template-columns: minmax(0, 1fr) 300px;
  }
}

@media (max-width: 900px) {
  .overview-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  .overview-head {
    flex-wrap: wrap;
  }
}
</style>
