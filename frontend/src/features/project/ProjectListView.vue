<script setup lang="ts">
import { computed, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  archiveProject,
  createProject,
  fetchProject,
  listProjects,
  type ProjectCreatePayload,
  type ProjectResponse,
} from '@/api/projects'
import { fetchPreferences } from '@/api/preferences'
import { listUsers } from '@/api/users'
import { qk } from '@/api/queryKeys'
import { ApiError } from '@/api/types'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import { useProjectFavorites } from '@/features/project/useProjectFavorites'
import {
  formatCompletionRate,
  formatCount,
  formatDateTime,
  initialOf,
  projectKeyGradient,
} from '@/features/project/projectFormat'
import { normalizeProjectKey, PROJECT_KEY_PATTERN } from '@/features/project/projectValidation'
import {
  PROJECT_PAGE_SIZES,
  PROJECT_TABS,
  parseProjectListQuery,
  serializeProjectListQuery,
  type ProjectListFilter,
  type ProjectTab,
} from '@/features/project/projectListQuery'
import { useAuthStore } from '@/stores/auth'

/**
 * 项目列表 / 新建（v3.0 扁平化重构）。
 *
 * - 容器收敛至标准宽度 --page-max（1440px），与工作台/收件箱/用户管理齐平；
 * - 轻量 KPI 汇总条 + SegmentedControl 视图切换 + 渐变项目标识徽标 + 对齐进度条；
 * - 收藏写入用户偏好（跨设备），行点击进入项目概览。
 */
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const { isStarred, toggle: toggleStar, pending: starPending } = useProjectFavorites()

const filter = computed(() => parseProjectListQuery(route.query))
const keywordInput = ref(filter.value.keyword ?? '')
let keywordTimer: number | undefined

/** 每页条数：URL 显式指定时以 URL 为准。 */
const pageSize = computed(() => filter.value.size)

const activeTab = computed<ProjectTab>(() => filter.value.tab ?? 'all')

/** 合并 patch 写回 URL；未显式传 page 时回到第 1 页。 */
function updateFilter(patch: Partial<ProjectListFilter>): void {
  const next: ProjectListFilter = { ...filter.value, ...patch }
  if (!('page' in patch)) {
    next.page = 1
  }
  void router.replace({ query: serializeProjectListQuery(next) })
}

function applyKeyword(): void {
  window.clearTimeout(keywordTimer)
  const value = keywordInput.value.trim()
  if (value === (filter.value.keyword ?? '')) {
    return
  }
  updateFilter({ keyword: value || undefined, page: 1 })
}

function clearKeyword(): void {
  keywordInput.value = ''
  applyKeyword()
}

watch(keywordInput, (value) => {
  window.clearTimeout(keywordTimer)
  keywordTimer = window.setTimeout(() => {
    const trimmed = value.trim()
    if (trimmed !== (filter.value.keyword ?? '')) {
      updateFilter({ keyword: trimmed || undefined, page: 1 })
    }
  }, 300)
})

watch(
  () => filter.value.keyword,
  (value) => {
    if ((value ?? '') !== keywordInput.value.trim()) {
      keywordInput.value = value ?? ''
    }
  },
)

onUnmounted(() => {
  window.clearTimeout(keywordTimer)
  window.clearTimeout(ownerTimer)
})

function setTab(tab: ProjectTab): void {
  updateFilter({
    tab: tab === 'all' ? undefined : tab,
    status: tab === 'archived' ? 'ARCHIVED' : 'ACTIVE',
    page: 1,
  })
}

function onSegmentChange(value: string): void {
  setTab(value as ProjectTab)
}

function onPageChange(value: number): void {
  if (value !== filter.value.page) {
    updateFilter({ page: value })
  }
}

function onSizeChange(value: number): void {
  if (value !== filter.value.size) {
    updateFilter({ size: value, page: 1 })
  }
}

interface ProjectListData {
  list: ProjectResponse[]
  total: number
}

/** 已收藏页签：先按 key 取详情，再客户端过滤 / 排序 / 分页。 */
async function loadStarred(current: ProjectListFilter, starredKeys: string[]): Promise<ProjectListData> {
  const results = await Promise.allSettled(starredKeys.map((key) => fetchProject(key)))
  let list = results
    .filter((result): result is PromiseFulfilledResult<ProjectResponse> => result.status === 'fulfilled')
    .map((result) => result.value)
    .filter((project) => project.status === 'ACTIVE')
  const keyword = current.keyword?.toLowerCase()
  if (keyword) {
    list = list.filter(
      (project) =>
        project.key.toLowerCase().includes(keyword) ||
        project.name.toLowerCase().includes(keyword),
    )
  }
  const [field, direction] = (current.sort ?? 'updatedAt,desc').split(',')
  list.sort((left, right) => {
    const delta =
      field === 'name'
        ? left.name.localeCompare(right.name, 'zh-CN')
        : field === 'key'
          ? left.key.localeCompare(right.key)
          : new Date(left.updatedAt).getTime() - new Date(right.updatedAt).getTime()
    return direction === 'asc' ? delta : -delta
  })
  const start = (current.page - 1) * current.size
  return { list: list.slice(start, start + current.size), total: list.length }
}

const prefsQuery = useQuery({
  queryKey: qk.preferences(),
  queryFn: fetchPreferences,
})
const starredKeys = computed<string[]>(() => {
  const raw = prefsQuery.data.value?.extra?.starredProjects
  return Array.isArray(raw) ? raw.filter((entry): entry is string => typeof entry === 'string') : []
})

/** 轻量汇总查询：与侧栏/收件箱共享活跃项目缓存，补充归档数用于顶部 KPI 统计条。 */
const activeSummaryQuery = useQuery({
  queryKey: qk.projects({ page: 1, size: 100 }),
  queryFn: () => listProjects({ status: 'ACTIVE', page: 1, size: 100 }),
})
const archivedSummaryQuery = useQuery({
  queryKey: qk.projects({ status: 'ARCHIVED', page: 1, size: 1 }),
  queryFn: () => listProjects({ status: 'ARCHIVED', page: 1, size: 1 }),
})

const activeProjectCount = computed(() => activeSummaryQuery.data.value?.total ?? total.value)
const archivedProjectCount = computed(() => archivedSummaryQuery.data.value?.total ?? 0)
const allProjectCount = computed(() => activeProjectCount.value + archivedProjectCount.value)
const activeOpenItemCount = computed(() => {
  const list = activeSummaryQuery.data.value?.list ?? projects.value
  return list.reduce((sum, item) => {
    const count = item.itemCount ?? 0
    const done = item.doneItemCount ?? 0
    return sum + Math.max(count - done, 0)
  }, 0)
})

const tabOptions = computed<ReadonlyArray<SegmentOption>>(() =>
  PROJECT_TABS.map((tab) => ({
    value: tab.key,
    label: tab.label,
    badge:
      tab.key === 'starred' && starredKeys.value.length > 0
        ? starredKeys.value.length
        : tab.key === 'archived' && archivedProjectCount.value > 0
          ? archivedProjectCount.value
          : null,
    dataTest: `project-tab-${tab.key}`,
  })),
)

const { data, isFetching } = useQuery({
  queryKey: computed(() => [
    'projects',
    'list',
    {
      status: activeTab.value === 'archived' ? 'ARCHIVED' : 'ACTIVE',
      tab: activeTab.value,
      keyword: filter.value.keyword ?? '',
      sort: filter.value.sort ?? 'updatedAt,desc',
      page: filter.value.page,
      size: pageSize.value,
      starred: activeTab.value === 'starred' ? starredKeys.value : [],
    },
  ]),
  queryFn: () => {
    if (activeTab.value === 'starred') {
      return loadStarred({ ...filter.value, size: pageSize.value }, starredKeys.value)
    }
    return listProjects({
      status: activeTab.value === 'archived' ? 'ARCHIVED' : 'ACTIVE',
      keyword: filter.value.keyword,
      mine: activeTab.value === 'mine' ? true : undefined,
      sort: filter.value.sort,
      page: filter.value.page,
      size: pageSize.value,
    })
  },
  placeholderData: keepPreviousData,
})

const projects = computed<ProjectResponse[]>(() => data.value?.list ?? [])
const total = computed(() => data.value?.total ?? 0)

watch(
  () => data.value,
  (value) => {
    if (!value) {
      return
    }
    const maxPage = Math.max(1, Math.ceil(value.total / pageSize.value))
    if (filter.value.page > maxPage) {
      updateFilter({ page: maxPage })
    }
  },
)

const rangeStart = computed(() =>
  total.value === 0 ? 0 : (filter.value.page - 1) * pageSize.value + 1,
)
const rangeEnd = computed(() => Math.min(filter.value.page * pageSize.value, total.value))

const summary = computed(() => {
  const tab = PROJECT_TABS.find((entry) => entry.key === activeTab.value)?.label ?? '全部项目'
  return `${tab} · 共 ${total.value} 个 · 归档项目只读，仍可查询与导出`
})

const hasKeyword = computed(() => Boolean(filter.value.keyword))
const isEmpty = computed(() => !isFetching.value && projects.value.length === 0)

function openProject(project: ProjectResponse): void {
  void router.push({
    name: 'project-overview',
    params: { projectKey: project.key },
  })
}

function openProjectSettings(project: ProjectResponse): void {
  void router.push({
    name: 'project-settings',
    params: { projectKey: project.key },
  })
}

function projectPercent(project: {
  itemCount?: number | null
  doneItemCount?: number | null
}): number {
  if (!project.itemCount || project.itemCount <= 0) {
    return 0
  }
  return Math.round(((project.doneItemCount ?? 0) / project.itemCount) * 100)
}

// ---------------------------------------------------------------------------
// 新建项目（仅系统管理员）
// ---------------------------------------------------------------------------
const createVisible = ref(false)
const createFormRef = ref<FormInstance>()
const createError = ref('')
const createForm = reactive({
  key: '',
  name: '',
  description: '',
  ownerId: '',
})

const ownerKeyword = ref('')
const ownerDebounced = ref('')
let ownerTimer: number | undefined
watch(ownerKeyword, (value) => {
  window.clearTimeout(ownerTimer)
  ownerTimer = window.setTimeout(() => {
    ownerDebounced.value = value.trim()
  }, 300)
})
const ownersQuery = useQuery({
  queryKey: computed(() => ['users', { keyword: ownerDebounced.value, page: 1, size: 20 }]),
  queryFn: () => listUsers({ keyword: ownerDebounced.value, page: 1, size: 20 }),
  enabled: computed(() => createVisible.value && auth.isSystemAdmin),
})
const ownerOptions = computed(() => ownersQuery.data.value?.list ?? [])

function onOwnerSearch(value: string): void {
  ownerKeyword.value = value
}

const createRules: FormRules = {
  key: [
    { required: true, message: '请输入项目 key', trigger: 'blur' },
    {
      pattern: PROJECT_KEY_PATTERN,
      message: '2–10 位大写字母，创建后不可修改',
      trigger: 'blur',
    },
  ],
  name: [
    { required: true, message: '请输入项目名称', trigger: 'blur' },
    { max: 128, message: '项目名称最多 128 个字符', trigger: 'blur' },
  ],
}

function openCreate(): void {
  if (!auth.isSystemAdmin) {
    return
  }
  createForm.key = ''
  createForm.name = ''
  createForm.description = ''
  createForm.ownerId = auth.user?.id ?? ''
  createError.value = ''
  createVisible.value = true
}

function onKeyInput(value: string): void {
  createForm.key = normalizeProjectKey(value)
  if (createError.value) {
    createError.value = ''
  }
}

const createMutation = useMutation({
  mutationFn: (payload: ProjectCreatePayload) => createProject(payload),
  onSuccess: (project) => {
    ElMessage.success(`项目「${project.name}」已创建`)
    createVisible.value = false
    void queryClient.invalidateQueries({ queryKey: qk.projects() })
    openProject(project)
  },
  onError: (error) => {
    if (!(error instanceof ApiError)) {
      return
    }
    if (error.code === 3002) {
      createError.value = `项目 key「${createForm.key}」已存在（HTTP 409）。请更换一个 key，或联系管理员确认。`
      return
    }
    if (error.code === 3004) {
      createError.value = '项目 key 必须为 2–10 位大写字母（错误码 3004）。'
    }
  },
})

async function submitCreate(): Promise<void> {
  createError.value = ''
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  createMutation.mutate({
    key: createForm.key,
    name: createForm.name.trim(),
    description: createForm.description.trim() || undefined,
    ownerId: createForm.ownerId || undefined,
  })
}

// ---------------------------------------------------------------------------
// 归档
// ---------------------------------------------------------------------------
const archiveMutation = useMutation({
  mutationFn: (project: ProjectResponse) => archiveProject(project.key),
  onSuccess: (_result, project) => {
    ElMessage.success(`项目「${project.name}」已归档`)
    void queryClient.invalidateQueries({ queryKey: qk.projects() })
    void queryClient.invalidateQueries({ queryKey: qk.project(project.key) })
  },
})

async function confirmArchive(project: ProjectResponse): Promise<void> {
  try {
    await ElMessageBox.confirm(
      `归档后「${project.name}」变为只读，不再出现在默认项目列表，但数据仍可查询与导出。归档操作不可通过前端撤销。`,
      '归档项目？',
      {
        type: 'warning',
        confirmButtonText: '归档项目',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  archiveMutation.mutate(project)
}

function onProjectAction(command: string, project: ProjectResponse): void {
  if (command === 'settings') {
    openProjectSettings(project)
    return
  }
  if (command === 'archive') {
    void confirmArchive(project)
  }
}

function onTableRowClick(row: unknown): void {
  openProject(row as ProjectResponse)
}

function onRowCommand(command: string, row: unknown): void {
  onProjectAction(command, row as ProjectResponse)
}
</script>

<template>
  <section class="project-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">
          项目
          <span class="count-badge">{{ total }}</span>
        </h1>
        <p class="page-sub">{{ summary }}</p>
      </div>
      <div class="page-head__actions">
        <el-input
          v-model="keywordInput"
          placeholder="搜索项目名称或 key"
          clearable
          class="project-search"
          @keyup.enter="applyKeyword"
          @clear="applyKeyword"
        >
          <template #prefix><span class="i-carbon-search text-[14px]" /></template>
        </el-input>
        <el-button v-if="auth.isSystemAdmin" type="primary" @click="openCreate">
          <span class="i-carbon-add mr-1" />新建项目
        </el-button>
      </div>
    </header>

    <div class="proj-kpis" data-test="project-kpi-strip">
      <div class="proj-kpi is-static" data-test="project-kpi-total">
        <span class="proj-kpi__label">项目总数</span>
        <strong class="proj-kpi__value">{{ formatCount(allProjectCount) }}</strong>
        <span class="proj-kpi__hint">含 {{ formatCount(archivedProjectCount) }} 个归档</span>
      </div>

      <button
        type="button"
        class="proj-kpi"
        :class="{ 'is-active': activeTab === 'all' }"
        data-test="project-kpi-active"
        @click="setTab('all')"
      >
        <span class="proj-kpi__label">活跃项目</span>
        <strong class="proj-kpi__value is-brand">{{ formatCount(activeProjectCount) }}</strong>
        <span class="proj-kpi__hint">点击查看全部活跃项目</span>
      </button>

      <button
        type="button"
        class="proj-kpi"
        :class="{ 'is-active': activeTab === 'starred' }"
        data-test="project-kpi-starred"
        @click="setTab('starred')"
      >
        <span class="proj-kpi__label">已收藏</span>
        <strong class="proj-kpi__value is-warn">{{ formatCount(starredKeys.length) }}</strong>
        <span class="proj-kpi__hint">点击查看收藏清单</span>
      </button>

      <div class="proj-kpi is-static" data-test="project-kpi-open-items">
        <span class="proj-kpi__label">进行中工作项</span>
        <strong class="proj-kpi__value">{{ formatCount(activeOpenItemCount) }}</strong>
        <span class="proj-kpi__hint">活跃项目未完成汇总</span>
      </div>
    </div>

    <div class="v3-surface-card proj-table-wrap">
      <div class="proj-toolbar">
        <SegmentedControl
          :model-value="activeTab"
          :options="tabOptions"
          aria-label="项目视图筛选"
          list-data-test="project-tabs"
          @change="onSegmentChange"
        />

        <div class="proj-toolbar__right">
          <div v-if="hasKeyword" class="proj-keyword-chip">
            <span>关键词：{{ filter.keyword }}</span>
            <button type="button" class="proj-keyword-chip__clear" aria-label="清除搜索关键词" @click="clearKeyword">
              <span class="i-carbon-close text-[12px]" />
            </button>
          </div>
          <el-select
            :model-value="filter.sort ?? 'updatedAt,desc'"
            class="proj-toolbar__sort"
            @change="(value: string) => updateFilter({ sort: value === 'updatedAt,desc' ? undefined : value, page: 1 })"
          >
            <el-option label="最近更新" value="updatedAt,desc" />
            <el-option label="名称 A→Z" value="name,asc" />
            <el-option label="名称 Z→A" value="name,desc" />
            <el-option label="项目 key" value="key,asc" />
          </el-select>
        </div>
      </div>

      <el-skeleton v-if="isFetching && projects.length === 0" :rows="6" animated class="proj-skeleton" />

      <div v-else-if="isEmpty" class="empty">
        <div class="empty__art"><span class="i-carbon-folder text-[26px]" /></div>
        <div class="empty__title">{{ hasKeyword ? '没有匹配的项目' : '这里还没有项目' }}</div>
        <div class="empty__desc">
          {{
            hasKeyword
              ? '试试其他关键字，或切换页签。'
              : '新建第一个项目，开始管理需求、任务与缺陷。'
          }}
        </div>
        <el-button v-if="auth.isSystemAdmin && !hasKeyword" type="primary" class="mt-4" @click="openCreate">
          <span class="i-carbon-add mr-1" />新建项目
        </el-button>
      </div>

      <el-table
        v-else
        v-loading="isFetching"
        :data="projects"
        row-key="key"
        height="100%"
        class="proj-table"
        @row-click="onTableRowClick"
      >
        <el-table-column label="" width="48" align="center">
          <template #default="{ row }">
            <button
              type="button"
              class="star-btn"
              :class="{ 'is-on': isStarred(row.key) }"
              :disabled="starPending"
              :aria-label="isStarred(row.key) ? `取消收藏 ${row.name}` : `收藏 ${row.name}`"
              @click.stop="toggleStar(row.key)"
            >
              <span :class="isStarred(row.key) ? 'i-carbon-star-filled' : 'i-carbon-star'" />
            </button>
          </template>
        </el-table-column>

        <el-table-column label="项目" min-width="310">
          <template #default="{ row }">
            <div class="proj-cell">
              <span
                class="proj-key"
                :style="{ background: projectKeyGradient(row.key) }"
                :title="row.key"
              >
                {{ row.key.slice(0, 3) }}
              </span>
              <div class="proj-cell__main">
                <div class="proj-cell__name">
                  <span class="truncate">{{ row.name }}</span>
                  <span class="proj-cell__key-code">{{ row.key }}</span>
                  <el-tag v-if="row.status === 'ARCHIVED'" size="small" type="info" effect="plain">
                    已归档
                  </el-tag>
                </div>
                <div class="proj-cell__desc">{{ row.description || '暂无描述' }}</div>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="负责人" min-width="148">
          <template #default="{ row }">
            <div class="owner-cell">
              <el-avatar :size="24" :src="row.ownerAvatarUrl || undefined" class="owner-cell__avatar">
                {{ initialOf(row.ownerName) }}
              </el-avatar>
              <span class="truncate">{{ row.ownerName }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="完成进度" min-width="192">
          <template #default="{ row }">
            <div class="proj-progress">
              <div class="progress">
                <i :style="{ width: `${projectPercent(row)}%` }" />
              </div>
              <span class="proj-progress__text">
                {{ formatCompletionRate(row.doneItemCount, row.itemCount) }}
              </span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="工作项" width="96" align="right">
          <template #default="{ row }">
            <span class="tabular proj-num">{{ formatCount(row.itemCount) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="成员" width="80" align="right">
          <template #default="{ row }">
            <span class="tabular proj-num">{{ formatCount(row.memberCount) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="最近更新" width="154">
          <template #default="{ row }">
            <span class="proj-updated">{{ formatDateTime(row.updatedAt) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="" width="56" align="right">
          <template #default="{ row }">
            <div @click.stop>
              <el-dropdown trigger="click" @command="onRowCommand($event, row)">
                <button class="icon-btn icon-btn--sm" type="button" aria-label="项目操作">
                  <span class="i-carbon-overflow-menu-horizontal text-[15px]" />
                </button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item command="settings">项目设置</el-dropdown-item>
                    <el-dropdown-item
                      v-if="row.status !== 'ARCHIVED'"
                      command="archive"
                      divided
                    >
                      归档项目
                    </el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </div>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="!isEmpty" class="proj-pagination">
        <span class="proj-pagination__info">
          第 {{ rangeStart }}–{{ rangeEnd }} 条，共 {{ total }} 条
        </span>
        <el-pagination
          :current-page="filter.page"
          :page-size="pageSize"
          size="small"
          background
          layout="sizes, prev, pager, next"
          :total="total"
          :page-sizes="[...PROJECT_PAGE_SIZES]"
          @current-change="onPageChange"
          @size-change="onSizeChange"
        />
      </div>
    </div>

    <el-dialog
      v-model="createVisible"
      title="新建项目"
      width="520px"
      align-center
      destroy-on-close
      :close-on-click-modal="false"
    >
      <el-alert
        v-if="createError"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        :title="createError"
      />
      <el-form
        ref="createFormRef"
        :model="createForm"
        :rules="createRules"
        label-position="top"
        @submit.prevent
      >
        <el-form-item label="项目 key" prop="key">
          <el-input
            v-model="createForm.key"
            placeholder="例如 PAY"
            maxlength="10"
            show-word-limit
            style="width: 200px"
            @input="onKeyInput"
          >
            <template #prefix><span class="i-carbon-key text-[14px]" /></template>
          </el-input>
          <div class="form-hint">
            2–10 位大写字母，全局唯一，创建后不可修改。工作项编号将以
            <code>{{ createForm.key || 'KEY' }}-序号</code> 生成。
          </div>
        </el-form-item>

        <el-form-item label="项目名称" prop="name">
          <el-input
            v-model="createForm.name"
            placeholder="例如 支付网关重构"
            maxlength="128"
            show-word-limit
          />
        </el-form-item>

        <el-form-item label="描述">
          <el-input
            v-model="createForm.description"
            type="textarea"
            :rows="3"
            placeholder="一句话说明项目目标与范围"
          />
        </el-form-item>

        <el-form-item label="项目负责人">
          <el-select
            v-model="createForm.ownerId"
            filterable
            clearable
            remote
            remote-show-suffix
            :remote-method="onOwnerSearch"
            :loading="ownersQuery.isFetching.value"
            placeholder="默认当前用户"
            no-match-text="无匹配项"
            style="width: 100%"
          >
            <el-option
              v-for="user in ownerOptions"
              :key="user.id"
              :label="`${user.displayName}（${user.username}）`"
              :value="user.id"
            />
          </el-select>
          <div class="form-hint">从用户列表选择；留空时默认当前登录用户。</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="createMutation.isPending.value" @click="submitCreate">
          新建项目
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.project-page {
  max-width: var(--page-max);
  margin-inline: auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.project-search {
  width: 230px;
}

.proj-kpis {
  flex: none;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.proj-kpi {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  padding: 13px 16px;
  text-align: left;
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  box-shadow: var(--v3-sh-1);
  cursor: pointer;
  transition:
    border-color 0.15s var(--ease),
    background 0.15s var(--ease);
}

.proj-kpi:hover:not(.is-static) {
  border-color: var(--v3-line-2);
  background: var(--v3-surface-2);
}

.proj-kpi.is-active {
  border-color: var(--brand-200);
}

.proj-kpi.is-static {
  cursor: default;
}

.proj-kpi__label {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.proj-kpi__value {
  font-size: 22px;
  line-height: 28px;
  font-weight: 700;
  color: var(--v3-ink);
  font-variant-numeric: tabular-nums;
}

.proj-kpi__value.is-brand {
  color: var(--v3-brand-ink);
}

.proj-kpi__value.is-warn {
  color: var(--v3-warn);
}

.proj-kpi__hint {
  font-size: 11px;
  color: var(--v3-ink-3);
}

.proj-table-wrap {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.proj-toolbar {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--v3-line);
}

.proj-toolbar__right {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}

.proj-toolbar__sort {
  width: 144px;
}

.proj-keyword-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 8px 0 10px;
  font-size: 12px;
  color: var(--v3-brand-ink);
  background: var(--v3-brand-soft);
  border-radius: var(--r-full);
}

.proj-keyword-chip__clear {
  display: grid;
  place-items: center;
  width: 18px;
  height: 18px;
  padding: 0;
  color: inherit;
  background: transparent;
  border: 0;
  border-radius: 50%;
  cursor: pointer;
}

.proj-keyword-chip__clear:hover {
  background: rgba(var(--v3-rgb), 0.1);
}

.proj-table-wrap > .proj-table,
.proj-table-wrap > .proj-skeleton,
.proj-table-wrap > .empty {
  flex: 1;
  min-height: 0;
}

.proj-table-wrap > .proj-table {
  overflow: hidden;
}

.proj-skeleton {
  padding: 20px;
}

.proj-table {
  --el-table-border-color: var(--v3-line);
  --el-table-header-bg-color: var(--v3-surface-2);
  --el-table-row-hover-bg-color: var(--v3-surface-2);
  --el-table-text-color: var(--v3-ink-2);
  --el-table-header-text-color: var(--v3-ink-3);
  font-size: 13px;
}

.proj-table :deep(th.el-table__cell) {
  height: 44px;
  padding: 0;
  font-size: 12px;
  font-weight: 600;
  background: var(--v3-surface-2) !important;
}

.proj-table :deep(td.el-table__cell) {
  height: 56px;
  padding: 0;
}

.proj-table :deep(.cell) {
  padding: 0 14px;
}

.proj-table :deep(.el-table__row) {
  cursor: pointer;
}

.star-btn {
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
  transition: background 0.15s var(--ease), color 0.15s var(--ease);
}

.star-btn:hover {
  color: var(--warning);
  background: rgba(var(--v3-rgb), 0.06);
}

.star-btn.is-on {
  color: #e3a008;
}

.proj-cell {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.proj-key {
  width: 36px;
  height: 36px;
  flex: none;
  display: grid;
  place-items: center;
  padding: 0 4px;
  overflow: hidden;
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.02em;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: #fff;
  border-radius: 10px;
}

.proj-cell__main {
  min-width: 0;
  flex: 1;
}

.proj-cell__name {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink);
}

.proj-cell__key-code {
  flex: none;
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 500;
  color: var(--v3-ink-3);
}

.proj-cell__desc {
  overflow: hidden;
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.owner-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  font-size: 13px;
  color: var(--v3-ink-2);
  white-space: nowrap;
}

.owner-cell__avatar {
  flex: none;
  font-size: 11px;
  font-weight: 600;
  background: var(--v3-brand);
}

.proj-progress {
  display: flex;
  align-items: center;
  gap: 10px;
}

.proj-progress .progress {
  flex: 1;
  height: 6px;
  overflow: hidden;
  background: rgba(var(--v3-rgb), 0.08);
  border-radius: var(--r-full);
}

.proj-progress .progress i {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, #8b78f0, #5b4bd6);
}

.proj-progress__text {
  flex: none;
  min-width: 44px;
  text-align: right;
  font-size: 12px;
  color: var(--v3-ink-2);
  font-variant-numeric: tabular-nums;
}

.proj-num {
  font-size: 13px;
  color: var(--v3-ink-2);
}

.proj-updated {
  font-size: 12px;
  color: var(--v3-ink-3);
  font-variant-numeric: tabular-nums;
}

.proj-pagination {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: auto;
  padding: 12px 16px;
  background: var(--v3-surface-2);
  border-top: 1px solid var(--v3-line);
}

.proj-pagination__info {
  font-size: 12px;
  color: var(--v3-ink-3);
  font-variant-numeric: tabular-nums;
}

.empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 280px;
  padding: 40px 20px;
  text-align: center;
}

.empty__art {
  display: grid;
  place-items: center;
  width: 56px;
  height: 56px;
  margin-bottom: 12px;
  color: var(--v3-ink-3);
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
  border-radius: 50%;
}

.empty__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink);
}

.empty__desc {
  max-width: 420px;
  margin-top: 6px;
  font-size: 12px;
  line-height: 19px;
  color: var(--v3-ink-3);
}

.form-hint {
  margin-top: 5px;
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-3);
}

.form-hint code {
  padding: 1px 4px;
  color: var(--v3-ink-2);
  background: rgba(var(--v3-rgb), 0.06);
  border-radius: var(--r-xs);
}

@media (max-width: 1024px) {
  .proj-kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 760px) {
  .page-head__actions {
    width: 100%;
    flex-wrap: wrap;
  }

  .project-search {
    flex: 1 1 180px;
    width: auto;
  }

  .proj-toolbar {
    padding: 12px 14px;
  }

  .proj-toolbar__right {
    width: 100%;
    margin-left: 0;
  }

  .proj-toolbar__sort {
    width: 100%;
  }
}

@media (max-height: 800px) {
  .page-head {
    margin-bottom: 12px;
  }

  .proj-kpis {
    margin-bottom: 10px;
  }

  .proj-kpi {
    padding: 10px 14px;
  }

  .proj-table :deep(th.el-table__cell) {
    height: 38px;
  }

  .proj-table :deep(td.el-table__cell) {
    height: 44px;
  }

  .proj-pagination {
    padding: 8px 14px;
  }
}
</style>
