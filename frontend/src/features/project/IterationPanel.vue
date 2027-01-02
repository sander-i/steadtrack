<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  createIteration,
  createMilestone,
  deleteIteration,
  deleteMilestone,
  listIterationStageSettings,
  listIterations,
  listMilestones,
  updateIteration,
  updateMilestone,
  type IterationRecord,
  type IterationStatus,
  type IterationWorkItemSummary,
  type MilestoneRecord,
} from '@/api/iterations'
import { fetchProjectRole } from '@/api/projects'
import { fetchProjectWorkspace } from '@/api/ai'
import { iterationKeys, iterationStageKeys, milestoneKeys, qk } from '@/api/queryKeys'
import { invalidateIterations, invalidateMilestones } from '@/api/invalidation'
import {
  isActiveJointIterationStatus,
  listJointIterations,
  listReleaseBranches,
  listReleaseCandidates,
  type DeliveryCandidateResponse,
  type JointIterationDetailResponse,
  type JointIterationSummaryResponse,
} from '@/api/releases'
import { ApiError } from '@/api/types'
import { isArchivedProject, roleAllows } from '@/features/project/projectPermissions'
import { useProjectContext } from '@/features/project/useProjectContext'
import CreateReleaseDialog from '@/features/release/CreateReleaseDialog.vue'
import {
  jointIterationStatusText,
  jointIterationStatusTone,
  resolveReleaseErrorMessage,
} from '@/features/release/releaseFormat'
import { releaseKeys } from '@/features/release/releaseQueryKeys'
import {
  iterationStageLabel,
  iterationStageTagType,
  normalizeStageSettings,
} from '@/features/project/iterationStage'
import IterationWorkItemPicker from '@/features/project/IterationWorkItemPicker.vue'
import { formatDateOnly } from '@/features/workitem/itemFormat'
import { errorMessage } from '@/utils/error'

/**
 * 项目设置 · 迭代与里程碑（M3-2 / 设计 §5.2）。
 *
 * - 上半区迭代表：名称、状态、起止、进度、操作；
 * - 下半区里程碑表：名称、日期、达成开关、进度、操作；
 * - 无 MANAGE_ITERATION 时只读展示，隐藏新建 / 编辑 / 删除入口；
 * - 3014 名称重复、3016 仍被引用均就地提示；
 * - 阶段选项读取项目阶段设置，只显示启用阶段；基线分支来自项目仓库分支。
 */
const { projectKey, project } = useProjectContext()
const queryClient = useQueryClient()
const router = useRouter()

const isReadOnly = computed(() => isArchivedProject(project.value))

const roleQuery = useQuery({
  queryKey: computed(() => qk.projectRole(projectKey.value)),
  queryFn: () => fetchProjectRole(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})
const canManage = computed(() => roleAllows(roleQuery.data.value?.role, 'MANAGE_ITERATION'))
const canWrite = computed(() => canManage.value && !isReadOnly.value)
const canManageRelease = computed(
  () => roleAllows(roleQuery.data.value?.role, 'MANAGE_PROJECT') && !isReadOnly.value,
)

const iterationError = ref('')
const milestoneError = ref('')

const iterationsQuery = useQuery({
  queryKey: computed(() => iterationKeys.list(projectKey.value)),
  queryFn: () => listIterations(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const milestonesQuery = useQuery({
  queryKey: computed(() => milestoneKeys.list(projectKey.value)),
  queryFn: () => listMilestones(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const stageSettingsQuery = useQuery({
  queryKey: computed(() => iterationStageKeys.settings(projectKey.value)),
  queryFn: () => listIterationStageSettings(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const stageSettings = computed(() =>
  normalizeStageSettings(stageSettingsQuery.data.value?.stages),
)

const enabledStageOptions = computed(() =>
  stageSettings.value
    .filter((stage) => stage.enabled)
    .map((stage) => ({ value: stage.stageCode, label: stage.label })),
)

const workspaceQuery = useQuery({
  queryKey: computed(() => ['projects', projectKey.value, 'workspace'] as const),
  queryFn: () => fetchProjectWorkspace(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})

/** 项目绑定仓库时基线分支必填（repositoryUrl / gitlabProjectId 任一配置）。 */
const repositoryConfigured = computed(() => {
  const workspace = workspaceQuery.data.value
  if (!workspace) {
    return false
  }
  return Boolean(workspace.repositoryUrl?.trim() || workspace.gitlabProjectId?.trim())
})

function stageLabelFor(status: string, label?: string | null): string {
  const fromSettings = stageSettings.value.find((stage) => stage.stageCode === status)
  return iterationStageLabel(status, label ?? fromSettings?.label)
}

/** 状态下拉只展示启用阶段；当前所在禁用阶段保留回显且不可再次选择。 */
function statusOptionsFor(currentStatus?: string | null): Array<{
  value: string
  label: string
  disabled?: boolean
}> {
  const options: Array<{ value: string; label: string; disabled?: boolean }> =
    enabledStageOptions.value.map((option) => ({ ...option }))
  if (currentStatus && !options.some((option) => option.value === currentStatus)) {
    const fromSettings = stageSettings.value.find((stage) => stage.stageCode === currentStatus)
    options.push({
      value: currentStatus,
      label: `${iterationStageLabel(currentStatus, fromSettings?.label)}（已禁用）`,
      disabled: true,
    })
  }
  return options
}

function defaultStageCode(): string {
  return enabledStageOptions.value[0]?.value ?? 'DEV'
}

const releasesQuery = useQuery({
  queryKey: computed(() => releaseKeys.list(projectKey.value, { page: 1, size: 100 })),
  queryFn: () =>
    listJointIterations(projectKey.value, { page: 1, size: 100 }, { silentError: true }),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})

const releasesByIterationId = computed<Map<string, JointIterationSummaryResponse[]>>(() => {
  const map = new Map<string, JointIterationSummaryResponse[]>()
  for (const rel of releasesQuery.data.value?.list ?? []) {
    if (!rel.iterationId) {
      continue
    }
    const bucket = map.get(rel.iterationId) ?? []
    bucket.push(rel)
    map.set(rel.iterationId, bucket)
  }
  for (const bucket of map.values()) {
    bucket.sort((left, right) => {
      const leftActive = isActiveJointIterationStatus(left.status) ? 0 : 1
      const rightActive = isActiveJointIterationStatus(right.status) ? 0 : 1
      if (leftActive !== rightActive) {
        return leftActive - rightActive
      }
      return (right.updatedAt || '').localeCompare(left.updatedAt || '')
    })
  }
  return map
})

function releasesForIteration(iterationId: string): JointIterationSummaryResponse[] {
  return releasesByIterationId.value.get(iterationId) ?? []
}

function openReleaseDetail(releaseId: string): void {
  if (!router) {
    return
  }
  void router.push({
    name: 'project-release-detail',
    params: { projectKey: projectKey.value, releaseId },
  })
}

function openProjectReleases(): void {
  if (!router) {
    return
  }
  void router.push({
    name: 'project-releases',
    params: { projectKey: projectKey.value },
    query: { tab: 'active' },
  })
}

const creatingReleaseIterationId = ref<string | null>(null)
const releaseDialogVisible = ref(false)
const releaseDialogIterationId = ref('')
const releaseDialogCandidates = ref<DeliveryCandidateResponse[]>([])

async function startCreateReleaseFromIteration(row: IterationRecord): Promise<void> {
  if (!canManageRelease.value || creatingReleaseIterationId.value) {
    return
  }
  creatingReleaseIterationId.value = row.id
  try {
    const candidates = await listReleaseCandidates(
      projectKey.value,
      { iterationId: row.id, status: 'AVAILABLE' },
      { silentError: true },
    )
    const available = candidates.filter(
      (item) => item.status === 'AVAILABLE' && !item.activeJointIterationId,
    )
    if (available.length === 0) {
      ElMessage.info(`迭代「${row.name}」暂无已验收且未入集的待集成候选需求`)
      return
    }
    releaseDialogIterationId.value = row.id
    releaseDialogCandidates.value = available
    releaseDialogVisible.value = true
  } catch (error) {
    ElMessage.error(resolveReleaseErrorMessage(error, '查询本迭代待集成候选需求失败，请稍后重试'))
  } finally {
    creatingReleaseIterationId.value = null
  }
}

async function onReleaseCreated(detail: JointIterationDetailResponse): Promise<void> {
  await queryClient.invalidateQueries({ queryKey: releaseKeys.all(projectKey.value) })
  openReleaseDetail(detail.id)
}

function sortRows<T extends { sort: number; name: string }>(rows: T[]): T[] {
  return [...rows].sort(
    (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
  )
}

const iterationRows = computed<IterationRecord[]>(() =>
  sortRows(iterationsQuery.data.value ?? []),
)
const milestoneRows = computed<MilestoneRecord[]>(() =>
  sortRows(milestonesQuery.data.value ?? []),
)

/** 迭代 / 里程碑分页：前端分页，避免长列表把设置页撑高。 */
const ROW_PAGE_SIZE = 8
const iterationPage = ref(1)
const milestonePage = ref(1)
const pagedIterationRows = computed(() =>
  iterationRows.value.slice(
    (iterationPage.value - 1) * ROW_PAGE_SIZE,
    iterationPage.value * ROW_PAGE_SIZE,
  ),
)
const pagedMilestoneRows = computed(() =>
  milestoneRows.value.slice(
    (milestonePage.value - 1) * ROW_PAGE_SIZE,
    milestonePage.value * ROW_PAGE_SIZE,
  ),
)
watch(iterationRows, (rows) => {
  const maxPage = Math.max(1, Math.ceil(rows.length / ROW_PAGE_SIZE))
  if (iterationPage.value > maxPage) {
    iterationPage.value = maxPage
  }
})
watch(milestoneRows, (rows) => {
  const maxPage = Math.max(1, Math.ceil(rows.length / ROW_PAGE_SIZE))
  if (milestonePage.value > maxPage) {
    milestonePage.value = maxPage
  }
})

function invalidateIterationSurfaces(): void {
  const key = projectKey.value
  if (key) {
    // 前缀失效同时覆盖 list 键。
    invalidateIterations(queryClient, key)
  }
}

function invalidateMilestoneSurfaces(): void {
  const key = projectKey.value
  if (key) {
    invalidateMilestones(queryClient, key)
  }
}

function setKnownError(target: typeof iterationError, error: unknown): void {
  if (!(error instanceof ApiError)) {
    target.value = '操作失败，请稍后重试'
    return
  }
  if (error.code === 3014) {
    target.value = '名称已被同项目的其他迭代 / 里程碑占用（HTTP 409，错误码 3014），请换一个名称。'
    return
  }
  if (error.code === 3016) {
    target.value = '该条目仍被工作项引用（HTTP 409，错误码 3016），请先把相关工作项移出后再删除。'
    return
  }
  if (error.code === 3017) {
    target.value = '迭代 / 里程碑不属于当前项目（HTTP 400，错误码 3017），请刷新后重试。'
    return
  }
  if (error.code === 3003) {
    target.value = '项目已归档，配置只读。'
    return
  }
  target.value = errorMessage(error.code, error.message)
}

/** el-table 的 slot row 类型为 DefaultRow；调用业务函数前收窄。 */
function asIteration(row: unknown): IterationRecord {
  return row as IterationRecord
}
function itemsForIteration(row: IterationRecord): IterationWorkItemSummary[] {
  return row.items ?? []
}
function asMilestone(row: unknown): MilestoneRecord {
  return row as MilestoneRecord
}

function progressText(done: number, total: number): string {
  return `${done} / ${total}`
}

// ---------------------------------------------------------------------------
// 迭代：状态切换
// ---------------------------------------------------------------------------
const iterationPending = ref(false)

async function onIterationStatusChange(row: IterationRecord, value: unknown): Promise<void> {
  if (!canWrite.value || iterationPending.value) {
    return
  }
  const status = value as IterationStatus
  if (!status || status === row.status) {
    return
  }
  iterationPending.value = true
  iterationError.value = ''
  try {
    await updateIteration(projectKey.value, row.id, { status })
    ElMessage.success(`迭代「${row.name}」已切换到「${stageLabelFor(status)}」`)
    invalidateIterationSurfaces()
  } catch (error) {
    setKnownError(iterationError, error)
    invalidateIterationSurfaces()
  } finally {
    iterationPending.value = false
  }
}

// ---------------------------------------------------------------------------
// 迭代：新建 / 编辑弹窗
// ---------------------------------------------------------------------------
const iterationDialogVisible = ref(false)
const iterationFormRef = ref<FormInstance>()
const iterationDialogError = ref('')
const editingIterationId = ref<string | null>(null)

interface IterationFormState {
  name: string
  goal: string
  status: IterationStatus
  baseBranch: string
  itemIds: string[]
  startDate: string
  endDate: string
  sort: number
}

const iterationForm = reactive<IterationFormState>({
  name: '',
  goal: '',
  status: 'DEV',
  baseBranch: '',
  itemIds: [],
  startDate: '',
  endDate: '',
  sort: 0,
})

const iterationRules = computed<FormRules>(() => ({
  name: [
    { required: true, message: '请输入迭代名称', trigger: 'blur' },
    { max: 64, message: '迭代名称最多 64 个字符', trigger: 'blur' },
  ],
  goal: [{ max: 512, message: '迭代目标最多 512 个字符', trigger: 'blur' }],
  baseBranch: repositoryConfigured.value
    ? [{ required: true, message: '请选择基线分支', trigger: 'change' }]
    : [],
}))

const editingInitialItems = ref<IterationWorkItemSummary[]>([])
const branchOptions = ref<string[]>([])
const defaultBranch = ref('')
const branchLoading = ref(false)

const branchSelectOptions = computed(() => {
  const options = new Set<string>()
  if (defaultBranch.value) {
    options.add(defaultBranch.value)
  }
  for (const branch of branchOptions.value) {
    if (branch) {
      options.add(branch)
    }
  }
  if (iterationForm.baseBranch) {
    options.add(iterationForm.baseBranch)
  }
  return [...options]
})

function branchOptionLabel(branch: string): string {
  return branch === defaultBranch.value ? `${branch}（默认）` : branch
}

async function loadBranches(keyword = ''): Promise<void> {
  if (!projectKey.value || branchLoading.value) {
    return
  }
  branchLoading.value = true
  try {
    const result = await listReleaseBranches(projectKey.value, keyword || undefined, {
      silentError: true,
    })
    if (result.defaultBranch) {
      defaultBranch.value = result.defaultBranch
    }
    const merged = new Set([...branchOptions.value, ...(result.branches ?? [])])
    branchOptions.value = [...merged]
    if (!iterationForm.baseBranch) {
      const fallback =
        defaultBranch.value || workspaceQuery.data.value?.defaultBranch?.trim() || ''
      if (fallback) {
        iterationForm.baseBranch = fallback
      }
    }
  } catch {
    const fallback = workspaceQuery.data.value?.defaultBranch?.trim() || ''
    if (!iterationForm.baseBranch && fallback) {
      iterationForm.baseBranch = fallback
    }
  } finally {
    branchLoading.value = false
  }
}

function searchBranches(keyword: string): void {
  void loadBranches(keyword.trim())
}

const nextIterationSort = computed(
  () => iterationRows.value.reduce((max, row) => Math.max(max, row.sort), 0) + 10,
)

function openIterationCreate(): void {
  if (!canWrite.value) {
    return
  }
  editingIterationId.value = null
  iterationForm.name = ''
  iterationForm.goal = ''
  iterationForm.status = defaultStageCode()
  iterationForm.baseBranch = workspaceQuery.data.value?.defaultBranch?.trim() || ''
  iterationForm.itemIds = []
  editingInitialItems.value = []
  iterationForm.startDate = ''
  iterationForm.endDate = ''
  iterationForm.sort = nextIterationSort.value
  iterationDialogError.value = ''
  iterationDialogVisible.value = true
  branchOptions.value = []
  void loadBranches()
}

function openIterationEdit(row: IterationRecord): void {
  if (!canWrite.value) {
    return
  }
  editingIterationId.value = row.id
  iterationForm.name = row.name
  iterationForm.goal = row.goal ?? ''
  iterationForm.status = row.status
  iterationForm.baseBranch = row.baseBranch ?? ''
  const items = row.items ?? []
  editingInitialItems.value = items
  iterationForm.itemIds = items.map((item) => String(item.id))
  iterationForm.startDate = row.startDate ?? ''
  iterationForm.endDate = row.endDate ?? ''
  iterationForm.sort = row.sort
  iterationDialogError.value = ''
  iterationDialogVisible.value = true
  branchOptions.value = []
  void loadBranches()
}

watch(iterationDialogVisible, (open) => {
  if (!open) {
    iterationDialogError.value = ''
  }
})

const iterationSaveMutation = useMutation({
  mutationFn: () => {
    const id = editingIterationId.value
    const payload = {
      name: iterationForm.name.trim(),
      goal: iterationForm.goal.trim(),
      status: iterationForm.status,
      baseBranch: iterationForm.baseBranch.trim() || null,
      itemIds: [...new Set(iterationForm.itemIds)],
      startDate: iterationForm.startDate || null,
      endDate: iterationForm.endDate || null,
      sort: iterationForm.sort,
    }
    return id
      ? updateIteration(projectKey.value, id, payload)
      : createIteration(projectKey.value, payload)
  },
  onSuccess: (saved) => {
    ElMessage.success(`迭代「${saved.name}」已保存`)
    iterationDialogVisible.value = false
    invalidateIterationSurfaces()
  },
  onError: (error) => {
    setKnownError(iterationDialogError, error)
  },
})

async function submitIteration(): Promise<void> {
  iterationDialogError.value = ''
  const valid = await iterationFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  if (iterationForm.startDate && iterationForm.endDate && iterationForm.endDate < iterationForm.startDate) {
    iterationDialogError.value = '结束日期不能早于开始日期'
    return
  }
  if (repositoryConfigured.value && !iterationForm.baseBranch.trim()) {
    iterationDialogError.value = '请选择基线分支'
    return
  }
  iterationSaveMutation.mutate()
}

// ---------------------------------------------------------------------------
// 迭代：删除
// ---------------------------------------------------------------------------
const iterationDeleteMutation = useMutation({
  mutationFn: (row: IterationRecord) => deleteIteration(projectKey.value, row.id),
  onSuccess: (_result, row) => {
    ElMessage.success(`已删除迭代「${row.name}」`)
    iterationError.value = ''
    invalidateIterationSurfaces()
  },
  onError: (error) => setKnownError(iterationError, error),
})

async function confirmDeleteIteration(row: IterationRecord): Promise<void> {
  if (!canWrite.value) {
    return
  }
  if (row.itemTotal > 0) {
    iterationError.value = `迭代「${row.name}」仍有 ${row.itemTotal} 个工作项，无法删除（HTTP 409，错误码 3016）。请先把这些工作项移出该迭代。`
    return
  }
  try {
    await ElMessageBox.confirm(
      `删除迭代「${row.name}」？删除后不可恢复。`,
      '删除迭代',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  iterationDeleteMutation.mutate(row)
}

// ---------------------------------------------------------------------------
// 里程碑：达成开关
// ---------------------------------------------------------------------------
const milestonePending = ref(false)

async function onReachedChange(row: MilestoneRecord, value: unknown): Promise<void> {
  if (!canWrite.value || milestonePending.value) {
    return
  }
  const reached = Boolean(value)
  if (reached === row.reached) {
    return
  }
  milestonePending.value = true
  milestoneError.value = ''
  try {
    await updateMilestone(projectKey.value, row.id, { reached })
    ElMessage.success(reached ? `里程碑「${row.name}」已标记达成` : `里程碑「${row.name}」已取消达成`)
    invalidateMilestoneSurfaces()
  } catch (error) {
    setKnownError(milestoneError, error)
    invalidateMilestoneSurfaces()
  } finally {
    milestonePending.value = false
  }
}

// ---------------------------------------------------------------------------
// 里程碑：新建 / 编辑弹窗
// ---------------------------------------------------------------------------
const milestoneDialogVisible = ref(false)
const milestoneFormRef = ref<FormInstance>()
const milestoneDialogError = ref('')
const editingMilestoneId = ref<string | null>(null)

interface MilestoneFormState {
  name: string
  description: string
  dueDate: string
  sort: number
}

const milestoneForm = reactive<MilestoneFormState>({
  name: '',
  description: '',
  dueDate: '',
  sort: 0,
})

const milestoneRules: FormRules = {
  name: [
    { required: true, message: '请输入里程碑名称', trigger: 'blur' },
    { max: 64, message: '里程碑名称最多 64 个字符', trigger: 'blur' },
  ],
  description: [{ max: 512, message: '里程碑描述最多 512 个字符', trigger: 'blur' }],
}

const nextMilestoneSort = computed(
  () => milestoneRows.value.reduce((max, row) => Math.max(max, row.sort), 0) + 10,
)

function openMilestoneCreate(): void {
  if (!canWrite.value) {
    return
  }
  editingMilestoneId.value = null
  milestoneForm.name = ''
  milestoneForm.description = ''
  milestoneForm.dueDate = ''
  milestoneForm.sort = nextMilestoneSort.value
  milestoneDialogError.value = ''
  milestoneDialogVisible.value = true
}

function openMilestoneEdit(row: MilestoneRecord): void {
  if (!canWrite.value) {
    return
  }
  editingMilestoneId.value = row.id
  milestoneForm.name = row.name
  milestoneForm.description = row.description ?? ''
  milestoneForm.dueDate = row.dueDate ?? ''
  milestoneForm.sort = row.sort
  milestoneDialogError.value = ''
  milestoneDialogVisible.value = true
}

watch(milestoneDialogVisible, (open) => {
  if (!open) {
    milestoneDialogError.value = ''
  }
})

const milestoneSaveMutation = useMutation({
  mutationFn: () => {
    const id = editingMilestoneId.value
    const payload = {
      name: milestoneForm.name.trim(),
      description: milestoneForm.description.trim(),
      dueDate: milestoneForm.dueDate || null,
      sort: milestoneForm.sort,
    }
    return id
      ? updateMilestone(projectKey.value, id, payload)
      : createMilestone(projectKey.value, payload)
  },
  onSuccess: (saved) => {
    ElMessage.success(`里程碑「${saved.name}」已保存`)
    milestoneDialogVisible.value = false
    invalidateMilestoneSurfaces()
  },
  onError: (error) => {
    setKnownError(milestoneDialogError, error)
  },
})

async function submitMilestone(): Promise<void> {
  milestoneDialogError.value = ''
  const valid = await milestoneFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  milestoneSaveMutation.mutate()
}

// ---------------------------------------------------------------------------
// 里程碑：删除
// ---------------------------------------------------------------------------
const milestoneDeleteMutation = useMutation({
  mutationFn: (row: MilestoneRecord) => deleteMilestone(projectKey.value, row.id),
  onSuccess: (_result, row) => {
    ElMessage.success(`已删除里程碑「${row.name}」`)
    milestoneError.value = ''
    invalidateMilestoneSurfaces()
  },
  onError: (error) => setKnownError(milestoneError, error),
})

async function confirmDeleteMilestone(row: MilestoneRecord): Promise<void> {
  if (!canWrite.value) {
    return
  }
  if (row.itemTotal > 0) {
    milestoneError.value = `里程碑「${row.name}」仍有 ${row.itemTotal} 个工作项，无法删除（HTTP 409，错误码 3016）。请先把这些工作项移出该里程碑。`
    return
  }
  try {
    await ElMessageBox.confirm(
      `删除里程碑「${row.name}」？删除后不可恢复。`,
      '删除里程碑',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  milestoneDeleteMutation.mutate(row)
}
</script>

<template>
  <div class="iteration-panel">
    <el-alert
      v-if="isReadOnly"
      class="mb-3"
      type="info"
      show-icon
      :closable="false"
      title="项目已归档，迭代与里程碑配置只读"
    />
    <el-alert
      v-else-if="!canManage"
      class="mb-3"
      type="info"
      show-icon
      :closable="false"
      title="当前角色只读：仅管理员 / 负责人可管理迭代与里程碑（MANAGE_ITERATION）"
    />

    <section class="panel">
      <div class="panel__head">
        <div>
          <div class="panel__title">迭代</div>
          <div class="panel__sub">
            同一阶段可并行多个迭代 · 共 {{ iterationRows.length }} 个迭代
          </div>
        </div>
        <el-button
          v-if="canWrite"
          type="primary"
          data-test="iteration-create"
          @click="openIterationCreate"
        >
          <span class="i-carbon-add mr-1" />新增迭代
        </el-button>
      </div>

      <div class="panel__body">
        <el-alert
          v-if="iterationError"
          class="mb-3"
          type="error"
          show-icon
          :closable="true"
          data-test="iteration-error"
          :title="iterationError"
          @close="iterationError = ''"
        />

        <el-table
          v-loading="iterationsQuery.isFetching.value"
          :data="pagedIterationRows"
          row-key="id"
          class="steadtrack-table"
          empty-text="暂无迭代"
        >
          <el-table-column label="名称" min-width="180">
            <template #default="{ row }">
              <span class="cell-name">{{ asIteration(row).name }}</span>
              <div v-if="asIteration(row).goal" class="cell-sub">
                {{ asIteration(row).goal }}
              </div>
            </template>
          </el-table-column>

          <el-table-column label="阶段" width="170">
            <template #default="{ row }">
              <el-select
                v-if="canWrite"
                :model-value="asIteration(row).status"
                size="small"
                :disabled="iterationPending"
                class="status-select"
                :data-test="`iteration-stage-select-${asIteration(row).id}`"
                @change="onIterationStatusChange(asIteration(row), $event)"
              >
                <el-option
                  v-for="option in statusOptionsFor(asIteration(row).status)"
                  :key="option.value"
                  :label="option.label"
                  :value="option.value"
                  :disabled="option.disabled"
                />
              </el-select>
              <el-tag
                v-else
                size="small"
                effect="plain"
                :type="iterationStageTagType(asIteration(row).status)"
              >
                {{ stageLabelFor(asIteration(row).status, asIteration(row).statusLabel) }}
              </el-tag>
            </template>
          </el-table-column>

          <el-table-column label="基线分支" width="150">
            <template #default="{ row }">
              <code
                v-if="asIteration(row).baseBranch"
                class="branch-code"
                data-test="iteration-base-branch"
              >
                {{ asIteration(row).baseBranch }}
              </code>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>

          <el-table-column label="关联工作项" min-width="190">
            <template #default="{ row }">
              <div class="iteration-items-cell" data-test="iteration-items">
                <span class="iteration-items-count">
                  {{ asIteration(row).itemTotal }} 项
                </span>
                <span
                  v-for="item in itemsForIteration(asIteration(row)).slice(0, 3)"
                  :key="item.id"
                  class="iteration-item-chip"
                  :title="`${item.itemKey} ${item.title}`"
                >
                  <code>{{ item.itemKey }}</code>
                </span>
                <span
                  v-if="itemsForIteration(asIteration(row)).length > 3"
                  class="iteration-items-more"
                >
                  +{{ itemsForIteration(asIteration(row)).length - 3 }}
                </span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="起止日期" width="190">
            <template #default="{ row }">
              <span class="tabular text-[12px] text-[var(--n-600)]">
                {{ formatDateOnly(asIteration(row).startDate) }} ~
                {{ formatDateOnly(asIteration(row).endDate) }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="进度" width="100" align="right">
            <template #default="{ row }">
              <span class="tabular text-[12px]">
                {{ progressText(asIteration(row).itemDone, asIteration(row).itemTotal) }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="联合发布" min-width="260">
            <template #default="{ row }">
              <div class="iteration-release-cell">
                <div
                  v-if="releasesForIteration(asIteration(row).id).length > 0"
                  class="iteration-release-badges"
                >
                  <button
                    v-for="rel in releasesForIteration(asIteration(row).id).slice(0, 2)"
                    :key="rel.id"
                    type="button"
                    class="iteration-release-badge"
                    data-test="iteration-release-badge"
                    :data-release-id="rel.id"
                    :data-release-key="rel.jointIterationKey"
                    @click="openReleaseDetail(rel.id)"
                  >
                    <code>{{ rel.jointIterationKey }}</code>
                    <el-tag size="small" :type="jointIterationStatusTone(rel.status)">
                      {{ jointIterationStatusText(rel.status) }}
                    </el-tag>
                    <span class="iteration-release-badge__rev">r{{ rel.currentRevision }}</span>
                  </button>
                  <button
                    v-if="releasesForIteration(asIteration(row).id).length > 2"
                    type="button"
                    class="iteration-release-more"
                    title="前往项目发布台查看全部关联集合"
                    data-test="iteration-release-more-btn"
                    @click="openProjectReleases"
                  >
                    +{{ releasesForIteration(asIteration(row).id).length - 2 }}
                  </button>
                </div>
                <span v-else class="iteration-release-empty">暂未关联</span>

                <el-button
                  v-if="canManageRelease"
                  size="small"
                  type="primary"
                  :plain="asIteration(row).status !== 'RELEASED'"
                  :text="asIteration(row).status === 'RELEASED'"
                  title="将本迭代已验收需求创建为联合迭代集"
                  :loading="creatingReleaseIterationId === asIteration(row).id"
                  data-test="iteration-create-release"
                  :data-iteration-id="asIteration(row).id"
                  @click="startCreateReleaseFromIteration(asIteration(row))"
                >
                  发起联合发布
                </el-button>
              </div>
            </template>
          </el-table-column>

          <el-table-column v-if="canWrite" label="" width="120" align="right">
            <template #default="{ row }">
              <el-button text size="small" @click="openIterationEdit(asIteration(row))">
                编辑
              </el-button>
              <el-button
                text
                size="small"
                type="danger"
                :loading="iterationDeleteMutation.isPending.value"
                @click="confirmDeleteIteration(asIteration(row))"
              >
                删除
              </el-button>
            </template>
          </el-table-column>
        </el-table>

        <div v-if="iterationRows.length > ROW_PAGE_SIZE" class="panel-pagination">
          <span class="panel-pagination__info">
            第 {{ (iterationPage - 1) * ROW_PAGE_SIZE + 1 }}–{{
              Math.min(iterationPage * ROW_PAGE_SIZE, iterationRows.length)
            }}
            条，共 {{ iterationRows.length }} 条
          </span>
          <el-pagination
            :current-page="iterationPage"
            :page-size="ROW_PAGE_SIZE"
            :total="iterationRows.length"
            layout="prev, pager, next"
            background
            size="small"
            @current-change="(value: number) => (iterationPage = value)"
          />
        </div>
      </div>
    </section>

    <section class="panel">
      <div class="panel__head">
        <div>
          <div class="panel__title">里程碑</div>
          <div class="panel__sub">达成状态由开关切换，服务端自动记录达成时间</div>
        </div>
        <el-button
          v-if="canWrite"
          type="primary"
          data-test="milestone-create"
          @click="openMilestoneCreate"
        >
          <span class="i-carbon-add mr-1" />新增里程碑
        </el-button>
      </div>

      <div class="panel__body">
        <el-alert
          v-if="milestoneError"
          class="mb-3"
          type="error"
          show-icon
          :closable="true"
          data-test="milestone-error"
          :title="milestoneError"
          @close="milestoneError = ''"
        />

        <el-table
          v-loading="milestonesQuery.isFetching.value"
          :data="pagedMilestoneRows"
          row-key="id"
          class="steadtrack-table"
          empty-text="暂无里程碑"
        >
          <el-table-column label="名称" min-width="180">
            <template #default="{ row }">
              <span class="cell-name">{{ asMilestone(row).name }}</span>
              <div v-if="asMilestone(row).description" class="cell-sub">
                {{ asMilestone(row).description }}
              </div>
            </template>
          </el-table-column>

          <el-table-column label="目标日期" width="120">
            <template #default="{ row }">
              <span class="tabular text-[12px] text-[var(--n-600)]">
                {{ formatDateOnly(asMilestone(row).dueDate) }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="达成" width="110" align="center">
            <template #default="{ row }">
              <el-switch
                v-if="canWrite"
                :model-value="asMilestone(row).reached"
                :disabled="milestonePending"
                @change="onReachedChange(asMilestone(row), $event)"
              />
              <el-tag v-else size="small" effect="plain" :type="asMilestone(row).reached ? 'success' : 'info'">
                {{ asMilestone(row).reached ? '已达成' : '未达成' }}
              </el-tag>
            </template>
          </el-table-column>

          <el-table-column label="达成时间" width="150">
            <template #default="{ row }">
              <span class="tabular text-[11.5px] text-[var(--n-500)]">
                {{ asMilestone(row).reachedAt ? formatDateOnly(asMilestone(row).reachedAt) : '—' }}
              </span>
            </template>
          </el-table-column>

          <el-table-column label="进度" width="100" align="right">
            <template #default="{ row }">
              <span class="tabular text-[12px]">
                {{ progressText(asMilestone(row).itemDone, asMilestone(row).itemTotal) }}
              </span>
            </template>
          </el-table-column>

          <el-table-column v-if="canWrite" label="" width="120" align="right">
            <template #default="{ row }">
              <el-button text size="small" @click="openMilestoneEdit(asMilestone(row))">
                编辑
              </el-button>
              <el-button
                text
                size="small"
                type="danger"
                :loading="milestoneDeleteMutation.isPending.value"
                @click="confirmDeleteMilestone(asMilestone(row))"
              >
                删除
              </el-button>
            </template>
          </el-table-column>
        </el-table>

        <div v-if="milestoneRows.length > ROW_PAGE_SIZE" class="panel-pagination">
          <span class="panel-pagination__info">
            第 {{ (milestonePage - 1) * ROW_PAGE_SIZE + 1 }}–{{
              Math.min(milestonePage * ROW_PAGE_SIZE, milestoneRows.length)
            }}
            条，共 {{ milestoneRows.length }} 条
          </span>
          <el-pagination
            :current-page="milestonePage"
            :page-size="ROW_PAGE_SIZE"
            :total="milestoneRows.length"
            layout="prev, pager, next"
            background
            size="small"
            @current-change="(value: number) => (milestonePage = value)"
          />
        </div>
      </div>
    </section>

    <el-dialog
      v-model="iterationDialogVisible"
      :title="editingIterationId ? '编辑迭代' : '新增迭代'"
      width="520px"
      destroy-on-close
      :close-on-click-modal="false"
    >
      <el-alert
        v-if="iterationDialogError"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        data-test="iteration-dialog-error"
        :title="iterationDialogError"
      />
      <el-form
        ref="iterationFormRef"
        :model="iterationForm"
        :rules="iterationRules"
        label-position="top"
        @submit.prevent
      >
        <el-form-item label="名称" prop="name">
          <el-input v-model="iterationForm.name" maxlength="64" show-word-limit placeholder="例如 2026-12 迭代" />
        </el-form-item>
        <el-form-item label="目标" prop="goal">
          <el-input
            v-model="iterationForm.goal"
            type="textarea"
            :rows="2"
            maxlength="512"
            show-word-limit
            placeholder="本迭代要达成的目标"
          />
        </el-form-item>
        <el-form-item
          :label="repositoryConfigured ? '基线分支（必填）' : '基线分支'"
          prop="baseBranch"
        >
          <el-select
            v-model="iterationForm.baseBranch"
            filterable
            remote
            clearable
            :remote-method="searchBranches"
            :loading="branchLoading"
            :placeholder="defaultBranch ? `默认分支：${defaultBranch}` : '选择基线分支'"
            no-match-text="无匹配分支"
            data-test="iteration-base-branch-select"
            style="width: 100%"
          >
            <el-option
              v-for="branch in branchSelectOptions"
              :key="branch"
              :label="branchOptionLabel(branch)"
              :value="branch"
            />
          </el-select>
          <div v-if="defaultBranch" class="form-hint" data-test="iteration-default-branch">
            默认分支：<code>{{ defaultBranch }}</code>
          </div>
        </el-form-item>
        <el-form-item label="关联需求 / 任务 / 子需求" prop="itemIds">
          <IterationWorkItemPicker
            v-model="iterationForm.itemIds"
            :project-key="projectKey"
            :initial-items="editingInitialItems"
          />
        </el-form-item>
        <div class="dialog-grid">
          <el-form-item label="阶段" prop="status">
            <el-select v-model="iterationForm.status" style="width: 100%" data-test="iteration-form-stage">
              <el-option
                v-for="option in statusOptionsFor(editingIterationId ? iterationForm.status : undefined)"
                :key="option.value"
                :label="option.label"
                :value="option.value"
                :disabled="option.disabled"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="排序" prop="sort">
            <el-input-number v-model="iterationForm.sort" :min="0" :max="9999" :step="10" style="width: 100%" />
          </el-form-item>
          <el-form-item label="开始日期" prop="startDate">
            <el-date-picker
              v-model="iterationForm.startDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="选择开始日期"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="结束日期" prop="endDate">
            <el-date-picker
              v-model="iterationForm.endDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="选择结束日期"
              style="width: 100%"
            />
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="iterationDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="iterationSaveMutation.isPending.value" @click="submitIteration">
          保存
        </el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="milestoneDialogVisible"
      :title="editingMilestoneId ? '编辑里程碑' : '新增里程碑'"
      width="520px"
      destroy-on-close
      :close-on-click-modal="false"
    >
      <el-alert
        v-if="milestoneDialogError"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        data-test="milestone-dialog-error"
        :title="milestoneDialogError"
      />
      <el-form
        ref="milestoneFormRef"
        :model="milestoneForm"
        :rules="milestoneRules"
        label-position="top"
        @submit.prevent
      >
        <el-form-item label="名称" prop="name">
          <el-input v-model="milestoneForm.name" maxlength="64" show-word-limit placeholder="例如 v1.0 发布" />
        </el-form-item>
        <el-form-item label="描述" prop="description">
          <el-input
            v-model="milestoneForm.description"
            type="textarea"
            :rows="2"
            maxlength="512"
            show-word-limit
            placeholder="里程碑说明"
          />
        </el-form-item>
        <div class="dialog-grid">
          <el-form-item label="目标日期" prop="dueDate">
            <el-date-picker
              v-model="milestoneForm.dueDate"
              type="date"
              value-format="YYYY-MM-DD"
              placeholder="选择目标日期"
              style="width: 100%"
            />
          </el-form-item>
          <el-form-item label="排序" prop="sort">
            <el-input-number v-model="milestoneForm.sort" :min="0" :max="9999" :step="10" style="width: 100%" />
          </el-form-item>
        </div>
      </el-form>
      <template #footer>
        <el-button @click="milestoneDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="milestoneSaveMutation.isPending.value" @click="submitMilestone">
          保存
        </el-button>
      </template>
    </el-dialog>

    <CreateReleaseDialog
      v-model="releaseDialogVisible"
      mode="create"
      :project-key="projectKey"
      :default-iteration-id="releaseDialogIterationId"
      :selected-candidates="releaseDialogCandidates"
      @completed="onReleaseCreated"
    />
  </div>
</template>

<style scoped>
.iteration-panel {
  display: grid;
  gap: 16px;
}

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

.cell-name {
  font-size: 13px;
  font-weight: 500;
  color: var(--n-800);
}

.cell-sub {
  margin-top: 2px;
  overflow: hidden;
  font-size: 12px;
  color: var(--n-500);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.status-select {
  width: 110px;
}

.dialog-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 16px;
}

.tabular {
  font-variant-numeric: tabular-nums;
}

.panel-pagination {
  display: flex;
  align-items: center;
  gap: 12px;
  padding-top: 10px;
}

.panel-pagination__info {
  font-size: 12px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.panel-pagination :deep(.el-pagination) {
  margin-left: auto;
}

.iteration-release-cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}

.iteration-release-badges {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.iteration-release-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border: 1px solid var(--n-200);
  border-radius: 999px;
  background: var(--n-50);
  color: var(--n-700);
  font-size: 12px;
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}

.iteration-release-badge:hover {
  border-color: var(--brand-400, #6366f1);
  background: var(--brand-50, #eef2ff);
}

.iteration-release-badge code {
  font-family: var(--font-mono, monospace);
  font-weight: 600;
  color: var(--n-800);
}

.iteration-release-badge__rev {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--n-500);
}

.iteration-release-more {
  border: 0;
  border-radius: 999px;
  padding: 1px 7px;
  background: var(--n-100);
  font-size: 12px;
  color: var(--n-600);
  cursor: pointer;
}

.iteration-release-more:hover {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.iteration-release-empty {
  font-size: 12px;
  color: var(--n-400);
}

.branch-code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--n-700);
}

.iteration-items-cell {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
}

.iteration-items-count {
  font-size: 12px;
  color: var(--n-700);
  font-variant-numeric: tabular-nums;
}

.iteration-item-chip {
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--n-100);
  font-size: 11px;
  color: var(--n-700);
}

.iteration-item-chip code {
  font-family: var(--font-mono, monospace);
}

.iteration-items-more {
  font-size: 11px;
  color: var(--n-500);
}

.form-hint {
  margin-top: 4px;
  font-size: 12px;
  color: var(--n-500);
}
</style>
