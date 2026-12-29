<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useQuery } from '@tanstack/vue-query'
import { useRoute, useRouter } from 'vue-router'
import { fetchProject } from '@/api/projects'
import { globalSearch } from '@/api/search'
import { qk } from '@/api/queryKeys'
import type { WorkItemResponse } from '@/api/workitems'
import { useAuthStore } from '@/stores/auth'
import {
  GROUP_LABELS,
  buildRows,
  moveIndex,
  readRecent,
  resolveProjectSwitchTarget,
  type RecentProject,
  type SwitchRow,
} from '@/features/project/projectSwitch'
import { WORK_ITEM_TYPE_META } from '@/features/workitem/itemFormat'

/**
 * 全局命令面板（M6 / 设计 §8.1）。
 *
 * 统一入口：⌘/Ctrl K、顶栏搜索框。空查询显示「当前项目 / 最近访问 / 操作」，
 * 输入后走服务端 `/search`（工作项 + 项目），↑↓ 移动、Enter 打开、Esc 关闭。
 *
 * 类名沿用 `.proj-palette*`，与项目切换 E2E 选择器保持兼容。
 */
const props = defineProps<{
  /** 当前路由上的项目 key；空串表示全局视图。 */
  currentKey: string
}>()

const emit = defineEmits<{
  (event: 'close'): void
}>()

interface ProjectPaletteRow extends SwitchRow {
  kind: 'project'
}

interface ItemPaletteRow {
  kind: 'item'
  key: string
  item: WorkItemResponse
}

interface ActionPaletteRow {
  kind: 'action'
  key: string
  label: string
  icon: string
  to: string
}

type PaletteRow = ProjectPaletteRow | ItemPaletteRow | ActionPaletteRow

interface PaletteGroup {
  group: string
  label: string
  rows: PaletteRow[]
}

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()

const open = ref(true)
const keyword = ref('')
const activeIndex = ref(0)
const inputRef = ref<HTMLInputElement | null>(null)
const listRef = ref<HTMLElement | null>(null)

/** 搜索防抖：输入停止 200ms 后才发请求。 */
const debouncedKeyword = ref('')
let debounceTimer: ReturnType<typeof setTimeout> | null = null
watch(keyword, (value) => {
  if (debounceTimer) {
    clearTimeout(debounceTimer)
  }
  debounceTimer = setTimeout(() => {
    debouncedKeyword.value = value.trim()
  }, 200)
})

const trimmedKeyword = computed(() => debouncedKeyword.value)
const searching = computed(() => trimmedKeyword.value.length > 0)

/** 全局搜索：工作项 + 项目（服务端按权限过滤）。 */
const { data: searchResult, isFetching: searchPending } = useQuery({
  queryKey: computed(() => qk.search(trimmedKeyword.value, 8)),
  queryFn: () => globalSearch(trimmedKeyword.value, 8),
  enabled: computed(() => searching.value),
})

const { data: currentProject } = useQuery({
  queryKey: computed(() => qk.project(props.currentKey)),
  queryFn: () => fetchProject(props.currentKey),
  enabled: computed(() => Boolean(props.currentKey)),
})

/** 最近访问：按用户隔离存在 localStorage。 */
const recentKey = computed(() => auth.user?.id ?? '')
const recents = ref<RecentProject[]>(readRecent(window.localStorage, recentKey.value))
watch(recentKey, (id) => {
  recents.value = readRecent(window.localStorage, id)
})

const projectRows = computed<SwitchRow[]>(() =>
  buildRows({
    recents: recents.value,
    current: currentProject.value
      ? {
          key: currentProject.value.key,
          name: currentProject.value.name,
          status: currentProject.value.status,
        }
      : props.currentKey
        ? { key: props.currentKey, name: props.currentKey }
        : null,
    results: searchResult.value?.projects ?? [],
    searching: searching.value,
  }),
)

const actions = computed<ActionPaletteRow[]>(() => {
  const projectAction = props.currentKey
    ? `/projects/${props.currentKey}/items?create=1`
    : '/projects'
  return [
    {
      kind: 'action',
      key: 'action:new-item',
      label: '新建工作项',
      icon: 'i-carbon-add',
      to: projectAction,
    },
    { kind: 'action', key: 'action:home', label: '回到工作台', icon: 'i-carbon-home', to: '/home' },
    {
      kind: 'action',
      key: 'action:my-work',
      label: '我的工作项',
      icon: 'i-carbon-task',
      to: '/my-work',
    },
    {
      kind: 'action',
      key: 'action:inbox',
      label: '收件箱',
      icon: 'i-carbon-notification',
      to: '/inbox',
    },
    {
      kind: 'action',
      key: 'action:projects',
      label: '项目列表',
      icon: 'i-carbon-folder',
      to: '/projects',
    },
    {
      kind: 'action',
      key: 'action:stats',
      label: '团队报表',
      icon: 'i-carbon-chart-line',
      to: '/stats',
    },
  ]
})

const groups = computed<PaletteGroup[]>(() => {
  const order: Array<'current' | 'recent' | 'search'> = ['current', 'recent', 'search']
  const result: PaletteGroup[] = []
  for (const group of order) {
    const rows = projectRows.value
      .filter((row) => row.group === group)
      .map<ProjectPaletteRow>((row) => ({ ...row, kind: 'project' }))
    if (rows.length > 0) {
      result.push({ group, label: GROUP_LABELS[group], rows })
    }
  }

  const itemRows = (searchResult.value?.workItems ?? []).map<ItemPaletteRow>((item) => ({
    kind: 'item',
    key: `item:${item.itemKey}`,
    item,
  }))
  if (itemRows.length > 0) {
    result.push({ group: 'items', label: '工作项', rows: itemRows })
  }

  if (!searching.value) {
    result.push({
      group: 'actions',
      label: '操作',
      rows: actions.value,
    })
  }
  return result
})

/** 平铺下标：用于键盘导航。 */
const flatRows = computed(() => groups.value.flatMap((group) => group.rows))

watch(flatRows, () => {
  activeIndex.value = 0
})

// 组件由父级 v-if 挂载，open 初值即 true，watch 不会触发；
// 挂载后主动聚焦一次，否则键盘输入会落到页面上。
onMounted(async () => {
  await nextTick()
  inputRef.value?.focus()
})

async function close(): Promise<void> {
  open.value = false
  emit('close')
}

function rowIndex(row: PaletteRow): number {
  return flatRows.value.findIndex((entry) => entry.key === row.key)
}

function scrollActiveIntoView(): void {
  const row = listRef.value?.querySelector<HTMLElement>('.proj-palette__row.is-active')
  row?.scrollIntoView({ block: 'nearest' })
}

function onKeydown(event: KeyboardEvent): void {
  if (event.key === 'Escape') {
    event.preventDefault()
    void close()
    return
  }
  if (event.key === 'ArrowDown') {
    event.preventDefault()
    activeIndex.value = moveIndex(activeIndex.value, 1, flatRows.value.length)
    scrollActiveIntoView()
    return
  }
  if (event.key === 'ArrowUp') {
    event.preventDefault()
    activeIndex.value = moveIndex(activeIndex.value, -1, flatRows.value.length)
    scrollActiveIntoView()
    return
  }
  if (event.key === 'Enter') {
    const row = flatRows.value[activeIndex.value]
    if (row) {
      event.preventDefault()
      select(row)
    }
  }
}

async function select(row: PaletteRow): Promise<void> {
  await close()
  if (row.kind === 'action') {
    await router.push(row.to)
    return
  }
  if (row.kind === 'item') {
    await router.push({
      path: `/projects/${row.item.projectKey}/items`,
      query: { peek: row.item.itemKey },
    })
    return
  }
  const target = resolveProjectSwitchTarget(
    route.name,
    route.query as Record<string, unknown>,
    row.key,
  )
  await router.push(target)
}

function onOverlayClick(event: MouseEvent): void {
  if (event.target === event.currentTarget) {
    void close()
  }
}

onBeforeUnmount(() => {
  if (debounceTimer) {
    clearTimeout(debounceTimer)
  }
})
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="proj-palette__overlay"
      role="presentation"
      @mousedown="onOverlayClick"
    >
      <div
        class="proj-palette"
        role="dialog"
        aria-modal="true"
        aria-label="命令面板"
        @keydown="onKeydown"
      >
        <div class="proj-palette__search">
          <span class="i-carbon-search proj-palette__search-icon" />
          <input
            ref="inputRef"
            v-model="keyword"
            class="proj-palette__input"
            type="text"
            placeholder="搜索工作项、项目，或输入操作…"
            aria-label="搜索工作项、项目或操作"
            autocomplete="off"
            spellcheck="false"
          />
          <span v-if="searchPending" class="proj-palette__spinner i-carbon-circle-dash" />
          <kbd class="proj-palette__kbd">Esc</kbd>
        </div>

        <div ref="listRef" class="proj-palette__body" role="listbox">
          <template v-for="group in groups" :key="group.group">
            <div class="proj-palette__group">{{ group.label }}</div>

            <template v-for="row in group.rows" :key="row.key">
              <button
                v-if="row.kind === 'project'"
                type="button"
                class="proj-palette__row"
                :class="{
                  'is-active': rowIndex(row) === activeIndex,
                  'is-current': row.current,
                }"
                role="option"
                :aria-selected="row.current"
                @mouseenter="activeIndex = rowIndex(row)"
                @click="select(row)"
              >
                <span class="proj-palette__key">{{ row.key }}</span>
                <span class="proj-palette__name">{{ row.name }}</span>
                <span v-if="row.archived" class="proj-palette__tag">已归档</span>
                <span v-if="row.current" class="proj-palette__current">当前</span>
                <span class="proj-palette__enter i-carbon-arrow-right" />
              </button>

              <button
                v-else-if="row.kind === 'item'"
                type="button"
                class="proj-palette__row"
                :class="{ 'is-active': rowIndex(row) === activeIndex }"
                role="option"
                @mouseenter="activeIndex = rowIndex(row)"
                @click="select(row)"
              >
                <span class="proj-palette__type" :class="`is-${WORK_ITEM_TYPE_META[row.item.type].tone}`">
                  {{ WORK_ITEM_TYPE_META[row.item.type].short }}
                </span>
                <span class="proj-palette__item">
                  <b>{{ row.item.title }}</b>
                  <span>
                    {{ row.item.itemKey }} · {{ row.item.projectName ?? row.item.projectKey }} ·
                    {{ row.item.stateName }}
                  </span>
                </span>
                <span class="proj-palette__enter i-carbon-arrow-right" />
              </button>

              <button
                v-else
                type="button"
                class="proj-palette__row"
                :class="{ 'is-active': rowIndex(row) === activeIndex }"
                role="option"
                @mouseenter="activeIndex = rowIndex(row)"
                @click="select(row)"
              >
                <span class="proj-palette__action-icon" :class="row.icon" />
                <span class="proj-palette__name">{{ row.label }}</span>
                <span class="proj-palette__enter i-carbon-arrow-right" />
              </button>
            </template>
          </template>

          <div v-if="groups.length === 0" class="proj-palette__empty">
            <template v-if="searching && !searchPending">
              没有匹配「{{ trimmedKeyword }}」的工作项或项目
            </template>
            <template v-else-if="!searching">
              输入关键字搜索工作项 / 项目，或选择下方操作
            </template>
          </div>
        </div>

        <div class="proj-palette__foot">
          <span><kbd>↑</kbd><kbd>↓</kbd> 移动</span>
          <span><kbd>Enter</kbd> 打开</span>
          <span><kbd>Esc</kbd> 关闭</span>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.proj-palette__overlay {
  position: fixed;
  inset: 0;
  z-index: 2000;
  display: flex;
  justify-content: center;
  align-items: flex-start;
  padding-top: 12vh;
  background: var(--el-mask-color);
}

.proj-palette {
  width: min(640px, calc(100vw - 32px));
  max-height: 72vh;
  display: flex;
  flex-direction: column;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: 18px;
  box-shadow: var(--sh-pop);
  overflow: hidden;
}

.proj-palette__search {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 14px;
  border-bottom: 1px solid var(--n-200);
  transition: border-color 0.15s ease;
}

.proj-palette__search:focus-within {
  border-bottom-color: var(--focus-border);
}

.proj-palette__search-icon {
  flex: none;
  font-size: 16px;
  color: var(--n-400);
}

.proj-palette__input {
  flex: 1;
  min-width: 0;
  border: 0;
  outline: none;
  background: transparent;
  font: inherit;
  font-size: 14px;
  color: var(--n-900);
}

.proj-palette__input:focus,
.proj-palette__input:focus-visible {
  outline: none;
  box-shadow: none;
}

.proj-palette__spinner {
  flex: none;
  font-size: 14px;
  color: var(--brand-500);
  animation: proj-palette-spin 0.9s linear infinite;
}

@keyframes proj-palette-spin {
  to {
    transform: rotate(360deg);
  }
}

.proj-palette__kbd,
.proj-palette__foot kbd {
  flex: none;
  padding: 1px 5px;
  font-family: var(--font-sans);
  font-size: 11px;
  line-height: 16px;
  color: var(--n-500);
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: 6px;
  box-shadow: 0 1px 0 var(--n-200);
}

.proj-palette__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 6px 8px 8px;
  overscroll-behavior: contain;
}

.proj-palette__group {
  padding: 10px 8px 4px;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.08em;
  text-transform: uppercase;
  color: var(--n-400);
}

.proj-palette__row {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px 10px;
  background: transparent;
  border: 0;
  border-radius: var(--r-md);
  font: inherit;
  text-align: left;
  color: var(--n-700);
  cursor: pointer;
}

.proj-palette__row.is-active {
  background: var(--brand-100);
  color: var(--brand-700);
}

.proj-palette__row.is-current {
  font-weight: 600;
}

.proj-palette__key {
  flex: none;
  min-width: 64px;
  padding: 1px 6px;
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 600;
  text-align: center;
  color: var(--brand-700);
  background: var(--brand-100);
  border-radius: var(--r-full);
}

.proj-palette__row.is-active .proj-palette__key {
  background: var(--n-0);
}

.proj-palette__name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
}

.proj-palette__tag,
.proj-palette__current {
  flex: none;
  padding: 0 6px;
  font-size: 11px;
  line-height: 18px;
  border-radius: var(--r-full);
}

.proj-palette__tag {
  color: var(--n-500);
  background: var(--n-100);
}

.proj-palette__current {
  color: var(--brand-700);
  background: var(--brand-100);
}

.proj-palette__enter {
  flex: none;
  font-size: 13px;
  color: var(--n-300);
  opacity: 0;
}

.proj-palette__row.is-active .proj-palette__enter {
  opacity: 1;
}

.proj-palette__type {
  flex: none;
  display: grid;
  place-items: center;
  width: 20px;
  height: 20px;
  font-size: 11px;
  font-weight: 700;
  color: #fff;
  border-radius: 6px;
}

.proj-palette__type.is-req {
  background: var(--brand-500);
}

.proj-palette__type.is-bug {
  background: var(--danger);
}

.proj-palette__type.is-task {
  background: var(--success);
}

.proj-palette__item {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 1px;
}

.proj-palette__item b {
  overflow: hidden;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--n-900);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.proj-palette__item span {
  overflow: hidden;
  font-size: 11px;
  color: var(--n-400);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.proj-palette__action-icon {
  flex: none;
  font-size: 15px;
  color: var(--n-500);
}

.proj-palette__empty {
  padding: 32px 16px;
  font-size: 12.5px;
  line-height: 20px;
  text-align: center;
  color: var(--n-400);
}

.proj-palette__foot {
  display: flex;
  gap: 16px;
  padding: 8px 14px;
  font-size: 11px;
  color: var(--n-400);
  border-top: 1px solid var(--n-200);
  background: var(--n-25);
}

.proj-palette__foot span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
</style>
