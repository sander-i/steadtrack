<script setup lang="ts">
import { computed } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchPreferences, updatePreferences } from '@/api/preferences'
import { listStates } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import type { ItemFilter } from '@/api/workitems'
import {
  createSavedView,
  normalizeSavedViews,
  sameViewFilter,
  type SavedView,
  type SavedViewLayout,
  type ViewPreset,
} from '@/features/workitem/savedViews'
import { useAuthStore } from '@/stores/auth'

/**
 * 保存视图条（M6 / 设计 §7.4、§8.3）。
 *
 * 常用条件一键切换；「保存当前视图」写入用户偏好（个人视图）。
 * 列表与看板共用同一组视图，切换不丢条件。
 */
const props = defineProps<{
  projectKey: string
  layout: SavedViewLayout
  filter: ItemFilter
}>()

const emit = defineEmits<{
  (event: 'apply', view: ViewPreset): void
}>()

const auth = useAuthStore()
const queryClient = useQueryClient()

const prefsQuery = useQuery({
  queryKey: qk.preferences(),
  queryFn: fetchPreferences,
})

const statesQuery = useQuery({
  queryKey: computed(() => qk.states(props.projectKey)),
  queryFn: () => listStates(props.projectKey),
  enabled: computed(() => Boolean(props.projectKey)),
})

const savedViews = computed(() => normalizeSavedViews(prefsQuery.data.value?.extra?.savedViews))

const nonDoneStateIds = computed(() =>
  (statesQuery.data.value ?? [])
    .filter((state) => state.active !== false && state.category !== 'done' && state.category !== 'canceled')
    .map((state) => state.id),
)

const currentUserId = computed(() => auth.user?.id ?? '')

const presets = computed<ViewPreset[]>(() => [
  {
    key: 'mine',
    label: '我的工作项',
    layout: props.layout,
    filter: { assignee: currentUserId.value ? [currentUserId.value] : [] },
  },
  {
    key: 'pending',
    label: '未完成',
    layout: props.layout,
    filter: { state: nonDoneStateIds.value },
  },
  { key: 'overdue', label: '逾期', layout: props.layout, filter: { overdue: true } },
  { key: 'all', label: '全部', layout: props.layout, filter: {} },
])

function sameStringSet(left: string[] = [], right: string[] = []): boolean {
  if (left.length !== right.length) {
    return false
  }
  const set = new Set(left)
  return right.every((entry) => set.has(entry))
}

const hasAnyFilter = computed(() => {
  const filter = props.filter
  return Boolean(
    filter.type?.length ||
      filter.state?.length ||
      filter.assignee?.length ||
      filter.module?.length ||
      filter.priority?.length ||
      filter.label?.length ||
      filter.iteration?.length ||
      filter.milestone?.length ||
      filter.q ||
      filter.overdue ||
      filter.createdFrom ||
      filter.createdTo ||
      filter.dueFrom ||
      filter.dueTo,
  )
})

const activeKey = computed(() => {
  const filter = props.filter
  if (filter.overdue === true) {
    return 'overdue'
  }
  if (
    currentUserId.value &&
    sameStringSet(filter.assignee ?? [], [currentUserId.value]) &&
    (filter.state ?? []).length === 0
  ) {
    return 'mine'
  }
  if (
    nonDoneStateIds.value.length > 0 &&
    sameStringSet(filter.state ?? [], nonDoneStateIds.value) &&
    (filter.assignee ?? []).length === 0
  ) {
    return 'pending'
  }
  if (!hasAnyFilter.value) {
    return 'all'
  }
  const saved = savedViews.value.find((view) => sameViewFilter(view.filter, filter))
  return saved ? `saved:${saved.id}` : ''
})

function applyPreset(preset: ViewPreset): void {
  emit('apply', preset)
}

function applySaved(view: SavedView): void {
  emit('apply', {
    key: `saved:${view.id}`,
    label: view.name,
    filter: view.filter,
    layout: view.layout,
  })
}

const saveMutation = useMutation({
  mutationFn: async (name: string) => {
    const current = await fetchPreferences()
    const list = normalizeSavedViews(current.extra?.savedViews)
    const view = createSavedView(name, props.layout, props.filter)
    const next = [...list.filter((entry) => entry.name !== view.name), view]
    await updatePreferences({ extra: { ...(current.extra ?? {}), savedViews: next } })
    return view
  },
  onSuccess: () => {
    void queryClient.invalidateQueries({ queryKey: qk.preferences() })
    ElMessage.success('视图已保存')
  },
  onError: () => {
    ElMessage.error('保存视图失败，请稍后重试')
  },
})

async function saveCurrentView(): Promise<void> {
  try {
    const { value } = await ElMessageBox.prompt('为当前筛选 + 排序命名，便于下次一键恢复', '保存当前视图', {
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputPlaceholder: '例如：我的 P0 未完成',
      inputValidator: (input) => (input?.trim() ? true : '名称不能为空'),
    })
    if (value?.trim()) {
      saveMutation.mutate(value)
    }
  } catch {
    // 取消
  }
}

const deleteMutation = useMutation({
  mutationFn: async (id: string) => {
    const current = await fetchPreferences()
    const list = normalizeSavedViews(current.extra?.savedViews).filter((view) => view.id !== id)
    await updatePreferences({ extra: { ...(current.extra ?? {}), savedViews: list } })
  },
  onSuccess: () => {
    void queryClient.invalidateQueries({ queryKey: qk.preferences() })
    ElMessage.success('视图已删除')
  },
  onError: () => {
    ElMessage.error('删除视图失败，请稍后重试')
  },
})

async function removeSavedView(view: SavedView): Promise<void> {
  try {
    await ElMessageBox.confirm(`删除视图「${view.name}」？`, '删除视图', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  deleteMutation.mutate(view.id)
}
</script>

<template>
  <div class="saved-view-bar">
    <div class="saved-view-bar__presets">
      <button
        v-for="preset in presets"
        :key="preset.key"
        type="button"
        class="saved-view"
        :class="{ 'is-active': activeKey === preset.key }"
        @click="applyPreset(preset)"
      >
        {{ preset.label }}
      </button>

      <span
        v-for="view in savedViews"
        :key="view.id"
        class="saved-view saved-view--custom"
        :class="{ 'is-active': activeKey === `saved:${view.id}` }"
      >
        <button type="button" class="saved-view__apply" @click="applySaved(view)">
          {{ view.name }}
        </button>
        <button
          type="button"
          class="saved-view__remove"
          :aria-label="`删除视图 ${view.name}`"
          @click.stop="removeSavedView(view)"
        >
          ×
        </button>
      </span>
    </div>

    <button type="button" class="saved-view-bar__save" @click="saveCurrentView">
      <span class="i-carbon-add text-[12px]" />
      保存当前视图
    </button>
  </div>
</template>

<style scoped>
.saved-view-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 10px;
}

.saved-view-bar__presets {
  min-width: 0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.saved-view {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 28px;
  padding: 0 11px;
  font-size: 12px;
  color: var(--n-600);
  background: transparent;
  border: 1px solid transparent;
  border-radius: var(--r-full);
  cursor: pointer;
}

.saved-view:hover {
  color: var(--n-900);
  background: var(--n-100);
}

.saved-view.is-active {
  font-weight: 500;
  color: var(--brand-700);
  background: var(--n-0);
  border-color: var(--brand-200);
  box-shadow: 0 0 0 3px rgba(91, 75, 214, 0.06);
}

.saved-view--custom {
  padding-right: 4px;
}

.saved-view__apply {
  padding: 0;
  font: inherit;
  color: inherit;
  background: none;
  border: 0;
  cursor: pointer;
}

.saved-view__remove {
  display: grid;
  place-items: center;
  width: 18px;
  height: 18px;
  padding: 0;
  font-size: 12px;
  line-height: 1;
  color: var(--n-400);
  background: transparent;
  border: 0;
  border-radius: var(--r-full);
  cursor: pointer;
}

.saved-view__remove:hover {
  color: var(--danger-text);
  background: var(--danger-bg);
}

.saved-view-bar__save {
  flex: none;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-left: auto;
  padding: 0 4px;
  font-size: 12px;
  color: var(--n-500);
  background: none;
  border: 0;
  cursor: pointer;
  white-space: nowrap;
}

.saved-view-bar__save:hover {
  color: var(--brand-600);
}

@media (max-width: 760px) {
  .saved-view-bar {
    flex-wrap: wrap;
  }

  .saved-view-bar__save {
    margin-left: 0;
  }
}
</style>
