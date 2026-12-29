<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { listWorklogs, deleteWorklog, type WorklogRecord } from '@/api/worklogs'
import { worklogKeys } from '@/api/queryKeys'
import { invalidateWorklogs } from '@/api/invalidation'
import { ApiError, type ProjectRole } from '@/api/types'
import { formatDateOnly, formatEstimateHours } from '@/features/workitem/itemFormat'
import { roleAllows } from '@/features/project/projectPermissions'
import WorklogDialog from '@/features/workitem/WorklogDialog.vue'

/**
 * 工作项详情 · 工时区块（M3-2 / 设计 §5.3）。
 *
 * - 合计：`已登记 11.75 小时 / 预估 20 小时`，预估为空只显示已登记；
 * - 列表按 work_date DESC，默认展示最近 5 条，可展开全部 / 收起；
 * - 仅 `editable` 的行显示编辑 / 删除；
 * - 「登记工时」按钮：具备 EDIT_OWN 或 EDIT_ANY 且项目未归档。
 */
interface Props {
  itemKey: string
  estimateHours?: number | null
  role?: ProjectRole | null
  projectKey?: string
  projectArchived?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  estimateHours: null,
  role: null,
  projectKey: '',
  projectArchived: false,
})

const queryClient = useQueryClient()

const worklogsQuery = useQuery({
  queryKey: computed(() => worklogKeys.list(props.itemKey)),
  queryFn: () => listWorklogs(props.itemKey),
  enabled: computed(() => Boolean(props.itemKey)),
})

const worklogs = computed<WorklogRecord[]>(() => worklogsQuery.data.value?.list ?? [])
const totalHours = computed<number>(() => worklogsQuery.data.value?.totalHours ?? 0)
const estimate = computed<number | null>(
  () => worklogsQuery.data.value?.estimateHours ?? props.estimateHours ?? null,
)
const isPending = computed(() => worklogsQuery.isPending.value)

/**
 * 默认只渲染最近 5 条，避免跨季度工作项把评论区挤出首屏。
 * 接口返回按 work_date DESC 排好序，直接取前 N 条即为最近记录。
 */
const COLLAPSED_LIMIT = 5
const expanded = ref(false)

const visibleWorklogs = computed<WorklogRecord[]>(() =>
  expanded.value ? worklogs.value : worklogs.value.slice(0, COLLAPSED_LIMIT),
)
const hasMoreWorklogs = computed(() => worklogs.value.length > COLLAPSED_LIMIT)

watch(
  () => props.itemKey,
  () => {
    expanded.value = false
  },
)

/** 登记权限：EDIT_ANY 或 EDIT_OWN，且项目未归档。 */
const canLogHours = computed(
  () =>
    !props.projectArchived &&
    (roleAllows(props.role, 'EDIT_OWN') || roleAllows(props.role, 'EDIT_ANY')),
)

const totalText = computed(() => `已登记 ${formatEstimateHours(totalHours.value)}`)
const estimateText = computed(() =>
  estimate.value === null ? '' : ` / 预估 ${formatEstimateHours(estimate.value)}`,
)

function refresh(): void {
  invalidateWorklogs(queryClient, props.itemKey, props.projectKey)
}

// ---------------------------------------------------------------------------
// 登记 / 编辑
// ---------------------------------------------------------------------------
const dialogVisible = ref(false)
const editingWorklog = ref<WorklogRecord | null>(null)

function openCreate(): void {
  if (!canLogHours.value) {
    return
  }
  editingWorklog.value = null
  dialogVisible.value = true
}

function openEdit(row: WorklogRecord): void {
  if (!row.editable || props.projectArchived) {
    return
  }
  editingWorklog.value = row
  dialogVisible.value = true
}

function onSaved(): void {
  refresh()
}

// ---------------------------------------------------------------------------
// 删除
// ---------------------------------------------------------------------------
const deleteMutation = useMutation({
  mutationFn: (row: WorklogRecord) => deleteWorklog(row.id),
  onSuccess: () => {
    ElMessage.success('工时已删除')
    refresh()
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 3031) {
      ElMessage.warning('非本人工时不可删除')
      return
    }
    // 其余错误由拦截器统一提示。
  },
})

async function confirmDelete(row: WorklogRecord): Promise<void> {
  if (!row.editable || props.projectArchived) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `删除 ${row.userName} 在 ${row.workDate} 登记的 ${formatEstimateHours(row.hours)}？删除后不可恢复。`,
      '删除工时',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  deleteMutation.mutate(row)
}
</script>

<template>
  <section class="worklog-section">
    <div class="worklog-section__title">
      工时
      <span class="worklog-total" data-test="worklog-total">
        {{ totalText }}<template v-if="estimateText">{{ estimateText }}</template>
      </span>
      <el-button
        v-if="canLogHours"
        size="small"
        type="primary"
        class="worklog-section__add"
        data-test="worklog-create"
        @click="openCreate"
      >
        <span class="i-carbon-add mr-1" />登记工时
      </el-button>
    </div>

    <el-skeleton v-if="isPending" :rows="3" animated />

    <div v-else-if="worklogs.length === 0" class="worklog-empty" data-test="worklog-empty">
      暂无工时记录<template v-if="canLogHours">，点击「登记工时」记录投入。</template>
    </div>

    <div v-else class="worklog-list">
      <div
        v-for="row in visibleWorklogs"
        :key="row.id"
        class="worklog-row"
        data-test="worklog-row"
      >
        <span class="worklog-row__person">{{ row.userName }}</span>
        <span class="worklog-row__date tabular">{{ formatDateOnly(row.workDate) }}</span>
        <span class="worklog-row__hours tabular">{{ formatEstimateHours(row.hours) }}</span>
        <span class="worklog-row__note" :title="row.note ?? ''">{{ row.note || '—' }}</span>
        <span class="worklog-row__actions">
          <template v-if="row.editable && !projectArchived">
            <el-button text size="small" data-test="worklog-edit" @click="openEdit(row)">
              编辑
            </el-button>
            <el-button
              text
              size="small"
              type="danger"
              data-test="worklog-delete"
              :loading="deleteMutation.isPending.value"
              @click="confirmDelete(row)"
            >
              删除
            </el-button>
          </template>
          <span v-else class="worklog-row__readonly">—</span>
        </span>
      </div>

      <div v-if="hasMoreWorklogs" class="worklog-more">
        <el-button
          v-if="!expanded"
          text
          size="small"
          data-test="worklog-expand"
          @click="expanded = true"
        >
          展开全部（{{ worklogs.length }} 条）
        </el-button>
        <el-button
          v-else
          text
          size="small"
          data-test="worklog-collapse"
          @click="expanded = false"
        >
          收起
        </el-button>
      </div>
    </div>

    <WorklogDialog
      v-model="dialogVisible"
      :item-key="itemKey"
      :worklog="editingWorklog"
      :disabled="projectArchived"
      @saved="onSaved"
    />
  </section>
</template>

<style scoped>
.worklog-section {
  margin-bottom: 24px;
}

.worklog-section__title {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 8px;
  margin-bottom: 10px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.03em;
  color: var(--n-500);
  border-bottom: 1px solid var(--n-200);
}

.worklog-total {
  font-size: 11.5px;
  font-weight: 400;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.worklog-section__add {
  margin-left: auto;
}

.worklog-empty {
  padding: 14px 16px;
  font-size: 12px;
  color: var(--n-500);
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.worklog-list {
  overflow: hidden;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.worklog-row {
  display: grid;
  grid-template-columns: 110px 92px 80px minmax(0, 1fr) auto;
  align-items: center;
  gap: 10px;
  padding: 8px 12px;
  font-size: 12.5px;
}

.worklog-row + .worklog-row {
  border-top: 1px solid var(--n-100);
}

.worklog-row:hover {
  background: var(--n-25);
}

.worklog-row__person {
  overflow: hidden;
  color: var(--n-700);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.worklog-row__date {
  font-size: 11.5px;
  color: var(--n-500);
}

.worklog-row__hours {
  font-weight: 500;
  color: var(--n-800);
}

.worklog-row__note {
  overflow: hidden;
  color: var(--n-600);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.worklog-row__actions {
  display: inline-flex;
  gap: 2px;
  opacity: 0;
}

.worklog-row__readonly {
  color: var(--n-300);
}

.worklog-row:hover .worklog-row__actions,
.worklog-row:focus-within .worklog-row__actions {
  opacity: 1;
}

.worklog-more {
  display: flex;
  justify-content: center;
  padding: 6px 12px;
  border-top: 1px solid var(--n-100);
}

.tabular {
  font-variant-numeric: tabular-nums;
}
</style>
