<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  createState,
  deleteState,
  listStates,
  updateState,
  type WorkflowStateResponse,
} from '@/api/projects'
import { qk } from '@/api/queryKeys'
import { invalidateStates as invalidateStateSurfaces } from '@/api/invalidation'
import { ApiError, type StateCategory } from '@/api/types'
import { formatCount } from '@/features/project/projectFormat'
import { isArchivedProject } from '@/features/project/projectPermissions'
import { useProjectContext } from '@/features/project/useProjectContext'
import { errorMessage } from '@/utils/error'

/**
 * 项目设置 · 状态配置（FR-PROJ-03）。
 *
 * 类别创建后不可修改；删除被引用状态返回 3023，删除最后一个 done 返回 3022。
 * 这里在请求前做一次可读性更好的前置提示，服务端仍会做最终校验。
 */
interface StateDraft extends WorkflowStateResponse {
  draftName: string
}

const STATE_CATEGORY_OPTIONS: ReadonlyArray<{ value: StateCategory; label: string }> = [
  { value: 'todo', label: '待办' },
  { value: 'doing', label: '进行中' },
  { value: 'done', label: '已完成' },
  { value: 'canceled', label: '已取消' },
]

const { projectKey, project } = useProjectContext()
const queryClient = useQueryClient()

const isReadOnly = computed(() => isArchivedProject(project.value))
const stateError = ref('')
const updatePending = ref(false)

const { data, isFetching } = useQuery({
  queryKey: computed(() => qk.states(projectKey.value)),
  queryFn: () => listStates(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const stateRows = ref<StateDraft[]>([])

watch(
  data,
  (list) => {
    const sorted = [...(list ?? [])].sort(
      (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
    )
    stateRows.value = sorted.map((state) => ({ ...state, draftName: state.name }))
  },
  { immediate: true },
)

const doneCount = computed(
  () => stateRows.value.filter((state) => state.category === 'done').length,
)

const nextSort = computed(
  () => stateRows.value.reduce((max, state) => Math.max(max, state.sort), 0) + 10,
)

/** el-table 的 slot row 类型为 DefaultRow；调用业务函数前收窄。 */
function asState(row: unknown): StateDraft {
  return row as StateDraft
}

function invalidateStates(): void {
  const key = projectKey.value
  if (!key) {
    return
  }
  // 状态配置变更会影响列表状态列与看板列（架构 §7.4.2）。
  invalidateStateSurfaces(queryClient, key)
}

function setKnownStateError(error: unknown): void {
  if (!(error instanceof ApiError)) {
    return
  }
  if (error.code === 3022) {
    stateError.value =
      '每个项目至少需要保留 1 个「已完成」类状态，当前删除会使项目没有 done 状态（HTTP 409，错误码 3022）。'
    return
  }
  if (error.code === 3023) {
    stateError.value =
      '该状态仍被工作项引用，无法删除（HTTP 409，错误码 3023）。请先把相关工作项迁移到其他状态。'
    return
  }
  if (error.code === 3024) {
    stateError.value = '状态类别创建后不可修改（HTTP 409，错误码 3024）。'
    return
  }
  if (error.code === 3025) {
    stateError.value = '项目已存在启用中的验收状态，同一项目只能有一个（HTTP 409，错误码 3025）。'
    return
  }
  if (error.code === 3020) {
    stateError.value = '状态不存在，可能已被其他成员删除，请刷新后重试。'
  }
}

function setDraftName(row: StateDraft, value: unknown): void {
  if (isReadOnly.value) {
    return
  }
  row.draftName = value === null || value === undefined ? '' : String(value)
}

async function saveStateName(row: StateDraft): Promise<void> {
  if (isReadOnly.value || updatePending.value) {
    return
  }
  const name = row.draftName.trim()
  if (!name) {
    stateError.value = '状态名称不能为空。'
    row.draftName = row.name
    return
  }
  row.draftName = name
  if (name === row.name) {
    return
  }

  updatePending.value = true
  try {
    await updateState(projectKey.value, row.id, { name })
    stateError.value = ''
    ElMessage.success(`状态名称已改为「${name}」`)
    invalidateStates()
  } catch (error) {
    row.draftName = row.name
    setKnownStateError(error)
  } finally {
    updatePending.value = false
  }
}

async function toggleActive(row: StateDraft, value: unknown): Promise<void> {
  if (isReadOnly.value || updatePending.value) {
    return
  }
  const active = Boolean(value)
  if (active === row.active) {
    return
  }
  updatePending.value = true
  try {
    await updateState(projectKey.value, row.id, { active })
    stateError.value = ''
    ElMessage.success(active ? `状态「${row.name}」已启用` : `状态「${row.name}」已停用`)
    invalidateStates()
  } catch (error) {
    setKnownStateError(error)
    invalidateStates()
  } finally {
    updatePending.value = false
  }
}

/** STEADTRACK-20：标记/取消 BUG 验收状态；仅 doing 类别可选。 */
async function toggleVerification(row: StateDraft, value: unknown): Promise<void> {
  if (isReadOnly.value || updatePending.value || row.category !== 'doing') {
    return
  }
  const verification = Boolean(value)
  if (verification === row.verification) {
    return
  }
  updatePending.value = true
  try {
    await updateState(projectKey.value, row.id, { verification })
    stateError.value = ''
    ElMessage.success(
      verification ? `状态「${row.name}」已设为 BUG 验收状态` : `状态「${row.name}」已取消验收标记`,
    )
    invalidateStates()
  } catch (error) {
    setKnownStateError(error)
    invalidateStates()
  } finally {
    updatePending.value = false
  }
}

async function moveState(index: number, direction: -1 | 1): Promise<void> {
  if (isReadOnly.value || updatePending.value) {
    return
  }
  const targetIndex = index + direction
  const moved = stateRows.value[index]
  if (!moved || targetIndex < 0 || targetIndex >= stateRows.value.length) {
    return
  }

  const nextRows = [...stateRows.value]
  nextRows.splice(index, 1)
  nextRows.splice(targetIndex, 0, moved)

  const updates: Array<{ id: string; sort: number }> = []
  nextRows.forEach((state, position) => {
    const sort = (position + 1) * 10
    if (state.sort !== sort) {
      updates.push({ id: state.id, sort })
    }
  })
  if (updates.length === 0) {
    return
  }

  updatePending.value = true
  try {
    await Promise.all(
      updates.map((item) => updateState(projectKey.value, item.id, { sort: item.sort })),
    )
    stateError.value = ''
    ElMessage.success('状态顺序已更新')
    invalidateStates()
  } catch (error) {
    setKnownStateError(error)
    invalidateStates()
  } finally {
    updatePending.value = false
  }
}

// ---------------------------------------------------------------------------
// 新增状态
// ---------------------------------------------------------------------------
const createVisible = ref(false)
const createFormRef = ref<FormInstance>()
const createError = ref('')
const createForm = reactive<{
  name: string
  category: StateCategory
  sort: number
  verification: boolean
}>({
  name: '',
  category: 'todo',
  sort: 10,
  verification: false,
})

const createRules: FormRules = {
  name: [
    { required: true, message: '请输入状态名称', trigger: 'blur' },
    { max: 12, message: '状态名称最多 12 个字符', trigger: 'blur' },
  ],
  category: [{ required: true, message: '请选择状态类别', trigger: 'change' }],
  sort: [{ required: true, message: '请输入排序值', trigger: 'change' }],
}

function openCreate(): void {
  if (isReadOnly.value) {
    return
  }
  createForm.name = ''
  createForm.category = 'todo'
  createForm.sort = nextSort.value
  createForm.verification = false
  createError.value = ''
  createVisible.value = true
}

const createMutation = useMutation({
  mutationFn: () =>
    createState(projectKey.value, {
      name: createForm.name.trim(),
      category: createForm.category,
      sort: createForm.sort,
      verification: createForm.category === 'doing' ? createForm.verification : false,
    }),
  onSuccess: (state) => {
    ElMessage.success(`状态「${state.name}」已创建`)
    createVisible.value = false
    invalidateStates()
  },
  onError: (error) => {
    createError.value =
      error instanceof ApiError ? errorMessage(error.code, error.message) : '创建失败，请稍后重试'
  },
})

async function submitCreate(): Promise<void> {
  createError.value = ''
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  createMutation.mutate()
}

// ---------------------------------------------------------------------------
// 删除状态
// ---------------------------------------------------------------------------
const deleteMutation = useMutation({
  mutationFn: (row: StateDraft) => deleteState(projectKey.value, row.id),
  onSuccess: (_result, row) => {
    ElMessage.success(`已删除状态「${row.name}」`)
    stateError.value = ''
    invalidateStates()
  },
  onError: (error) => setKnownStateError(error),
})

async function confirmDelete(row: StateDraft): Promise<void> {
  if (isReadOnly.value) {
    return
  }
  const itemCount = row.itemCount ?? 0
  if (itemCount > 0) {
    stateError.value = `该状态仍有 ${itemCount} 个工作项使用，无法删除（HTTP 409，错误码 3023）。请先把这些工作项迁移到其他状态。`
    return
  }
  if (row.category === 'done' && doneCount.value <= 1) {
    stateError.value =
      '每个项目至少需要保留 1 个「已完成」类状态（HTTP 409，错误码 3022）。请先新增另一个 done 状态。'
    return
  }
  try {
    await ElMessageBox.confirm(
      `删除状态「${row.name}」？该状态当前未被任何工作项使用，删除后不可恢复。`,
      '删除状态',
      {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  deleteMutation.mutate(row)
}
</script>

<template>
  <section class="panel">
    <div class="panel__head">
      <div>
        <div class="panel__title">状态列表</div>
        <div class="panel__sub">
          可改名、排序、启停；类别固定 4 类，创建后不可修改 · 共
          {{ stateRows.length }} 个状态，其中 {{ doneCount }} 个已完成类
        </div>
      </div>
      <el-button type="primary" :disabled="isReadOnly" @click="openCreate">
        <span class="i-carbon-add mr-1" />新增状态
      </el-button>
    </div>

    <div class="panel__body">
      <el-alert
        v-if="isReadOnly"
        class="mb-3"
        type="info"
        show-icon
        :closable="false"
        title="项目已归档，状态配置只读"
      />
      <el-alert
        v-if="stateError"
        class="mb-3"
        type="error"
        show-icon
        :closable="true"
        :title="stateError"
        @close="stateError = ''"
      />

      <el-table
        v-loading="isFetching"
        :data="stateRows"
        row-key="id"
        class="steadtrack-table state-table"
      >
        <el-table-column label="状态名" min-width="230">
          <template #default="{ row }">
            <el-input
              :model-value="asState(row).draftName"
              size="small"
              maxlength="12"
              :disabled="isReadOnly || updatePending"
              @update:model-value="setDraftName(asState(row), $event)"
              @change="saveStateName(asState(row))"
              @keyup.enter="saveStateName(asState(row))"
            />
          </template>
        </el-table-column>

        <el-table-column label="类别（锁定）" width="180">
          <template #default="{ row }">
            <div class="state-category" title="类别创建后不可修改">
              <el-select
                :model-value="asState(row).category"
                size="small"
                disabled
                style="width: 116px"
              >
                <el-option
                  v-for="option in STATE_CATEGORY_OPTIONS"
                  :key="option.value"
                  :label="option.label"
                  :value="option.value"
                />
              </el-select>
              <span class="i-carbon-locked state-category__lock" />
            </div>
          </template>
        </el-table-column>

        <el-table-column label="工作项" width="90" align="right">
          <template #default="{ row }">
            <span class="tabular text-[12px] text-[var(--n-600)]">
              {{ formatCount(asState(row).itemCount) }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="排序" width="140">
          <template #default="{ row, $index }">
            <div class="sort-cell">
              <span class="sort-cell__value tabular">{{ asState(row).sort }}</span>
              <button
                class="sort-btn"
                type="button"
                title="上移"
                aria-label="上移"
                :disabled="isReadOnly || updatePending || $index === 0"
                @click="moveState($index, -1)"
              >
                <span class="i-carbon-arrow-up text-[12px]" />
              </button>
              <button
                class="sort-btn"
                type="button"
                title="下移"
                aria-label="下移"
                :disabled="isReadOnly || updatePending || $index === stateRows.length - 1"
                @click="moveState($index, 1)"
              >
                <span class="i-carbon-arrow-down text-[12px]" />
              </button>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="验收状态" width="106" align="center">
          <template #default="{ row }">
            <el-tooltip
              content="仅「进行中」类别可设为 BUG 验收状态，每个项目最多一个启用中的验收状态"
              placement="top"
            >
              <el-switch
                :model-value="asState(row).verification"
                :disabled="
                  isReadOnly || updatePending || asState(row).category !== 'doing'
                "
                @change="toggleVerification(asState(row), $event)"
              />
            </el-tooltip>
          </template>
        </el-table-column>

        <el-table-column label="启用" width="86" align="center">
          <template #default="{ row }">
            <el-switch
              :model-value="asState(row).active"
              :disabled="isReadOnly || updatePending"
              @change="toggleActive(asState(row), $event)"
            />
          </template>
        </el-table-column>

        <el-table-column label="" width="82" align="right">
          <template #default="{ row }">
            <el-button
              text
              size="small"
              type="danger"
              :disabled="isReadOnly"
              @click="confirmDelete(asState(row))"
            >
              删除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="state-notes">
        <p>
          <b>类别（category）不可自定义、不可修改</b>，只有待办 / 进行中 / 已完成 / 已取消四个固定值。
          状态名称可自由修改，但每个项目至少保留 1 个「已完成」类状态。
        </p>
        <p>
          删除限制：仍有工作项使用的状态不可删除；停用状态用于隐藏历史状态，不会断开已有工作项的引用。
        </p>
        <p>
          <b>验收状态</b>：仅「进行中」类别可开启，每个项目最多一个启用中的验收状态。
          BUG 进入该状态后，只有具备验收权限的成员（成员及以上）能提交结论；项目未配置验收状态时
          BUG 保持普通工作流。
        </p>
      </div>
    </div>

    <el-dialog
      v-model="createVisible"
      title="新增状态"
      width="460px"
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
        <el-form-item label="状态名称" prop="name">
          <el-input
            v-model="createForm.name"
            maxlength="12"
            show-word-limit
            placeholder="例如 待验收"
          />
        </el-form-item>
        <el-form-item label="类别" prop="category">
          <el-select v-model="createForm.category" style="width: 100%">
            <el-option
              v-for="option in STATE_CATEGORY_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <div class="form-hint">类别创建后不可修改，请确认后选择。</div>
        </el-form-item>
        <el-form-item label="排序" prop="sort">
          <el-input-number v-model="createForm.sort" :min="0" :max="9999" :step="10" />
          <div class="form-hint">数值越小越靠前；默认排在当前状态之后。</div>
        </el-form-item>
        <el-form-item label="BUG 验收状态">
          <el-checkbox
            v-model="createForm.verification"
            :disabled="createForm.category !== 'doing'"
          >
            设为「待验证」状态（仅进行中类别）
          </el-checkbox>
          <div class="form-hint">
            开启后 BUG 可进入该状态，由具备验收权限的成员提交通过/不通过结论。
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="createMutation.isPending.value"
          @click="submitCreate"
        >
          保存
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.panel {
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 18px;
  border-bottom: 1px solid var(--n-100);
}

.panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.panel__sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-500);
}

.panel__body {
  padding: 14px 18px 18px;
}

.state-category {
  position: relative;
  display: inline-flex;
  align-items: center;
}

.state-category__lock {
  position: absolute;
  right: 8px;
  color: var(--n-400);
  font-size: 11px;
  pointer-events: none;
}

.sort-cell {
  display: flex;
  align-items: center;
  gap: 2px;
}

.sort-cell__value {
  min-width: 26px;
  font-size: 12px;
  color: var(--n-500);
}

.sort-btn {
  display: grid;
  place-items: center;
  width: 22px;
  height: 22px;
  color: var(--n-500);
  background: transparent;
  border: 0;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.sort-btn:hover:not(:disabled) {
  color: var(--n-700);
  background: var(--n-100);
}

.sort-btn:disabled {
  color: var(--n-300);
  cursor: not-allowed;
}

.state-notes {
  display: grid;
  gap: 6px;
  margin-top: 14px;
  padding: 10px 12px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-600);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.state-notes b {
  color: var(--n-700);
}

.form-hint {
  margin-top: 5px;
  font-size: 12px;
  line-height: 17px;
  color: var(--n-500);
}
</style>
