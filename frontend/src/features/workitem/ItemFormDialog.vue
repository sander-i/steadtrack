<script setup lang="ts">
import { computed, nextTick, reactive, ref, watch } from 'vue'
import { useMutation, useQuery } from '@tanstack/vue-query'
import { ElMessage, type FormInstance, type FormItemRule, type FormRules } from 'element-plus'
import { listIterations, listMilestones } from '@/api/iterations'
import { iterationKeys, milestoneKeys, qk } from '@/api/queryKeys'
import type { MemberResponse } from '@/api/projects'
import { ApiError } from '@/api/types'
import {
  createWorkItem,
  listWorkItemFacets,
  patchWorkItem,
  type WorkItemCreatePayload,
  type WorkItemPatchPayload,
  type WorkItemPriority,
  type WorkItemResponse,
  type WorkItemSeverity,
  type WorkItemType,
} from '@/api/workitems'
import {
  WORK_ITEM_PRIORITY_OPTIONS,
  WORK_ITEM_SEVERITY_OPTIONS,
  WORK_ITEM_TYPE_OPTIONS,
} from '@/features/workitem/itemFormat'
import {
  normalizeLabels,
  validateEstimateHours,
  validateItemDates,
  validateItemForm,
  validateItemTitle,
  validateLabels,
} from '@/features/workitem/itemValidation'
import { facetOptions, withSelectedFacets } from '@/features/workitem/itemFacets'
import ItemPerson from '@/features/workitem/components/ItemPerson.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import RequirementEstimateSummary from '@/features/workitem/RequirementEstimateSummary.vue'
import { errorMessage } from '@/utils/error'

/**
 * 新建 / 编辑工作项共用弹窗（FR-ITEM-01/02/04）。
 *
 * 编辑：类型只读；提交仅发送表单可编辑字段（清空字段发送 null），
 * 携带 If-Match；409 + 4003 时保留弹窗与用户草稿，由父级刷新最新版本。
 */
interface Props {
  modelValue: boolean
  mode: 'create' | 'edit'
  projectKey: string
  item?: WorkItemResponse | null
  members?: MemberResponse[]
  disabled?: boolean
}

const props = withDefaults(defineProps<Props>(), {
  item: null,
  members: () => [],
  disabled: false,
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'created', item: WorkItemResponse): void
  (e: 'saved', item: WorkItemResponse): void
  (e: 'conflict'): void
}>()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const isEdit = computed(() => props.mode === 'edit')

interface ItemFormState {
  type: WorkItemType
  title: string
  description: string
  assigneeId: string
  priority: WorkItemPriority
  module: string
  labels: string[]
  startDate: string
  dueDate: string
  estimateHours: number | undefined
  severity: WorkItemSeverity | ''
  affectedScope: string
  fixVersion: string
  iterationId: string
  milestoneId: string
}

const form = reactive<ItemFormState>({
  type: 'REQUIREMENT',
  title: '',
  description: '',
  assigneeId: '',
  priority: 'P2',
  module: '',
  labels: [],
  startDate: '',
  dueDate: '',
  estimateHours: undefined,
  severity: '',
  affectedScope: '',
  fixVersion: '',
  iterationId: '',
  milestoneId: '',
})

const formRef = ref<FormInstance>()
const formError = ref('')
/** 打开编辑弹窗时的版本；冲突后由父级刷新 item，版本随之更新。 */
const baseVersion = ref('')
/** 仅在 409 冲突后接受详情刷新带来的新版本，避免无关刷新静默提升版本。 */
const awaitingLatestVersion = ref(false)

const isBug = computed(() => form.type === 'BUG')

/**
 * STEADTRACK-32：编辑 REQUIREMENT 时预估工时为只读自动汇总，不发送 estimateHours，
 * 避免触发后端 8009；新建时仍可填初始预估，BUG/TASK 保持手工编辑。
 */
const isRequirementEstimateReadOnly = computed(
  () => isEdit.value && form.type === 'REQUIREMENT',
)

/** 迭代 / 里程碑下拉数据源（M3-2）：弹窗打开时才请求，避免列表页空转。 */
const iterationsQuery = useQuery({
  queryKey: computed(() => iterationKeys.list(props.projectKey)),
  queryFn: () => listIterations(props.projectKey),
  enabled: computed(() => props.modelValue && Boolean(props.projectKey)),
})
const milestonesQuery = useQuery({
  queryKey: computed(() => milestoneKeys.list(props.projectKey)),
  queryFn: () => listMilestones(props.projectKey),
  enabled: computed(() => props.modelValue && Boolean(props.projectKey)),
})
/** 模块 / 标签候选（facets）：与列表页共享缓存；失败时降级为仅当前值。 */
const facetsQuery = useQuery({
  queryKey: computed(() => qk.itemFacets(props.projectKey)),
  queryFn: () => listWorkItemFacets(props.projectKey),
  enabled: computed(() => props.modelValue && Boolean(props.projectKey)),
  staleTime: 5 * 60_000,
})

const iterationOptions = computed(() =>
  [...(iterationsQuery.data.value ?? [])].sort(
    (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
  ),
)
const milestoneOptions = computed(() =>
  [...(milestonesQuery.data.value ?? [])].sort(
    (left, right) => left.sort - right.sort || left.name.localeCompare(right.name, 'zh-CN'),
  ),
)

/** 模块候选：facets + 当前值，历史模块（超出上限或已无工作项）仍可回显。 */
const moduleOptions = computed(() =>
  withSelectedFacets(
    facetOptions(facetsQuery.data.value, 'modules'),
    form.module ? [form.module] : [],
  ),
)

/** 标签候选：facets + 已填标签（编辑时历史标签可能不在前 100 个）。 */
const labelOptions = computed(() =>
  withSelectedFacets(facetOptions(facetsQuery.data.value, 'labels'), form.labels),
)

/** 历史负责人被移出项目时仍能回显，避免编辑弹窗下拉空白。 */
const assigneeOptions = computed(() => {
  const options = props.members.map((member) => ({
    id: member.userId,
    name: member.displayName,
    avatarUrl: member.avatarUrl,
    selectable: true,
  }))
  const current = isEdit.value ? props.item : null
  if (current?.assigneeId && !options.some((option) => option.id === current.assigneeId)) {
    options.unshift({
      id: current.assigneeId,
      name: current.assigneeName ?? current.assigneeId,
      avatarUrl: current.assigneeAvatarUrl,
      selectable: false,
    })
  }
  return options
})

function resetForm(): void {
  const item = isEdit.value ? props.item : null
  form.type = item ? item.type : 'REQUIREMENT'
  form.title = item?.title ?? ''
  form.description = item?.description ?? ''
  form.assigneeId = item?.assigneeId ?? ''
  form.priority = item?.priority ?? 'P2'
  form.module = item?.module ?? ''
  form.labels = [...(item?.labels ?? [])]
  form.startDate = item?.startDate ?? ''
  form.dueDate = item?.dueDate ?? ''
  form.estimateHours = item?.estimateHours ?? undefined
  form.severity = item?.severity ?? ''
  form.affectedScope = item?.affectedScope ?? ''
  form.fixVersion = item?.fixVersion ?? ''
  form.iterationId = item?.iterationId ?? ''
  form.milestoneId = item?.milestoneId ?? ''
  baseVersion.value = item?.version ?? ''
  awaitingLatestVersion.value = false
}

watch(
  () => props.modelValue,
  (open) => {
    if (!open) {
      return
    }
    resetForm()
    formError.value = ''
    void nextTick(() => formRef.value?.clearValidate())
  },
)

// 冲突后父级刷新详情：同步最新版本，但不动用户已填内容。
watch(
  () => props.item?.version,
  (version) => {
    if (props.modelValue && isEdit.value && version && awaitingLatestVersion.value) {
      baseVersion.value = version
      awaitingLatestVersion.value = false
    }
  },
)

function selectType(type: WorkItemType): void {
  if (isEdit.value) {
    return
  }
  form.type = type
  if (type !== 'BUG') {
    form.severity = ''
    form.affectedScope = ''
    form.fixVersion = ''
  }
  void nextTick(() => formRef.value?.clearValidate(['severity']))
}

const titleRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const message = validateItemTitle(typeof value === 'string' ? value : '')
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'blur',
}

const dueDateRule: FormItemRule = {
  validator: (_rule, _value, callback) => {
    const message = validateItemDates(form.startDate || null, form.dueDate || null)
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'change',
}

const estimateRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const message = validateEstimateHours(typeof value === 'number' ? value : null)
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'change',
}

const labelsRule: FormItemRule = {
  validator: (_rule, value, callback) => {
    const labels = Array.isArray(value) ? value.map((entry) => String(entry)) : null
    const message = validateLabels(labels)
    if (message) {
      callback(new Error(message))
      return
    }
    callback()
  },
  trigger: 'change',
}

const rules = computed<FormRules>(() => ({
  title: [{ required: true, message: '请输入标题', trigger: 'blur' }, titleRule],
  dueDate: [dueDateRule],
  ...(isRequirementEstimateReadOnly.value ? {} : { estimateHours: [estimateRule] }),
  labels: [labelsRule],
  ...(isBug.value
    ? { severity: [{ required: true, message: 'Bug 必须选择严重程度', trigger: 'change' }] }
    : {}),
}))

function buildCreatePayload(): WorkItemCreatePayload {
  const payload: WorkItemCreatePayload = {
    type: form.type,
    title: form.title.trim(),
    priority: form.priority,
  }
  const description = form.description.trim()
  if (description) {
    payload.description = description
  }
  if (form.assigneeId) {
    payload.assigneeId = form.assigneeId
  }
  if (form.module.trim()) {
    payload.module = form.module.trim()
  }
  const labels = normalizeLabels(form.labels)
  if (labels.length > 0) {
    payload.labels = labels
  }
  if (form.startDate) {
    payload.startDate = form.startDate
  }
  if (form.dueDate) {
    payload.dueDate = form.dueDate
  }
  if (form.estimateHours !== undefined && form.estimateHours !== null) {
    payload.estimateHours = form.estimateHours
  }
  if (form.iterationId) {
    payload.iterationId = form.iterationId
  }
  if (form.milestoneId) {
    payload.milestoneId = form.milestoneId
  }
  if (form.type === 'BUG') {
    if (form.severity) {
      payload.severity = form.severity
    }
    if (form.affectedScope.trim()) {
      payload.affectedScope = form.affectedScope.trim()
    }
    if (form.fixVersion.trim()) {
      payload.fixVersion = form.fixVersion.trim()
    }
  }
  return payload
}

function buildPatchPayload(): WorkItemPatchPayload {
  const labels = normalizeLabels(form.labels)
  const payload: WorkItemPatchPayload = {
    title: form.title.trim(),
    description: form.description.trim() || null,
    priority: form.priority,
    assigneeId: form.assigneeId || null,
    module: form.module.trim() || null,
    labels: labels.length > 0 ? labels : null,
    startDate: form.startDate || null,
    dueDate: form.dueDate || null,
    // 出现且 null = 清空归属（M3-2）。
    iterationId: form.iterationId || null,
    milestoneId: form.milestoneId || null,
  }
  // STEADTRACK-32：REQUIREMENT 预估工时为派生字段，编辑时不发送（否则 8009）。
  if (!isRequirementEstimateReadOnly.value) {
    payload.estimateHours = form.estimateHours ?? null
  }
  // 非 Bug 绝不发送三个 Bug 字段（后端 4010）。
  if (form.type === 'BUG') {
    if (form.severity) {
      payload.severity = form.severity
    }
    payload.affectedScope = form.affectedScope.trim() || null
    payload.fixVersion = form.fixVersion.trim() || null
  }
  return payload
}

function resolveError(error: unknown): string {
  if (!(error instanceof ApiError)) {
    return '保存失败，请稍后重试'
  }
  if (error.code === 4010) {
    return '类型与专属字段不匹配：非 Bug 不得填写严重程度 / 影响范围 / 修复版本，Bug 必须填写严重程度（HTTP 400，错误码 4010）。'
  }
  if (error.code === 4001 || error.code === 4002) {
    return '工作项不存在或已被删除，请返回列表刷新。'
  }
  if (error.code === 3003) {
    return '项目已归档，工作项只读。'
  }
  return errorMessage(error.code, error.message)
}

const createMutation = useMutation({
  mutationFn: (payload: WorkItemCreatePayload) => createWorkItem(props.projectKey, payload),
  onSuccess: (created) => {
    ElMessage.success(`工作项「${created.itemKey}」已创建`)
    visible.value = false
    emit('created', created)
  },
  onError: (error) => {
    formError.value = resolveError(error)
  },
})

const editMutation = useMutation({
  mutationFn: (variables: { itemKey: string; version: string; payload: WorkItemPatchPayload }) =>
    patchWorkItem(variables.itemKey, variables.payload, variables.version),
  onSuccess: (saved) => {
    ElMessage.success(`工作项「${saved.itemKey}」已保存`)
    visible.value = false
    emit('saved', saved)
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 4003) {
      awaitingLatestVersion.value = true
      formError.value =
        '该工作项已被他人修改，已刷新最新版本；你的修改仍在表单中，请确认后重新保存。'
      emit('conflict')
      return
    }
    formError.value = resolveError(error)
  },
})

const pending = computed(() => createMutation.isPending.value || editMutation.isPending.value)

async function submit(): Promise<void> {
  formError.value = ''
  if (props.disabled) {
    formError.value = '项目已归档，工作项只读，无法保存。'
    return
  }
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  const errors = validateItemForm({
    type: form.type,
    title: form.title,
    startDate: form.startDate || null,
    dueDate: form.dueDate || null,
    estimateHours: isRequirementEstimateReadOnly.value ? null : form.estimateHours ?? null,
    severity: form.severity || null,
    labels: form.labels,
  })
  const firstError = Object.values(errors)[0]
  if (firstError) {
    formError.value = firstError
    return
  }
  if (!isEdit.value) {
    createMutation.mutate(buildCreatePayload())
    return
  }
  const item = props.item
  if (!item) {
    formError.value = '工作项尚未加载完成，请稍后重试。'
    return
  }
  editMutation.mutate({
    itemKey: item.itemKey,
    version: baseVersion.value || item.version,
    payload: buildPatchPayload(),
  })
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="isEdit ? '编辑工作项' : '新建工作项'"
    width="640px"
    align-center
    destroy-on-close
    :close-on-click-modal="false"
  >
    <div v-if="formError" class="form-error">
      <span class="i-carbon-warning-filled form-error__icon" />
      <div>{{ formError }}</div>
    </div>
    <el-alert
      v-if="disabled"
      class="mb-3"
      type="info"
      show-icon
      :closable="false"
      title="项目已归档，工作项只读"
    />

    <el-form
      ref="formRef"
      :model="form"
      :rules="rules"
      label-position="top"
      class="dialog-form"
      @submit.prevent
    >
      <el-form-item label="类型" prop="type">
        <div v-if="!isEdit" class="type-picker">
          <button
            v-for="option in WORK_ITEM_TYPE_OPTIONS"
            :key="option.value"
            type="button"
            class="type-option"
            :class="{ 'is-active': form.type === option.value }"
            @click="selectType(option.value)"
          >
            <ItemTypeTag :type="option.value" icon-only />
            <span class="type-option__text">
              <span class="type-option__name">{{ option.label }}</span>
              <span class="type-option__desc">{{ option.description }}</span>
            </span>
          </button>
        </div>
        <div v-else class="type-readonly">
          <ItemTypeTag :type="form.type" />
          <span class="form-hint">类型创建后不可修改</span>
        </div>
      </el-form-item>

      <el-form-item label="标题" prop="title">
        <el-input
          v-model="form.title"
          placeholder="一句话说明要做什么，例如：支付回调幂等处理"
          maxlength="256"
          show-word-limit
        />
      </el-form-item>

      <el-form-item label="描述" prop="description">
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="4"
          placeholder="支持 Markdown。可写背景、期望结果、验收标准。"
        />
        <div class="form-hint">支持 Markdown：标题、列表、代码块、引用、表格。</div>
      </el-form-item>

      <div class="form-section">属性</div>
      <div class="form-grid">
        <el-form-item label="负责人" prop="assigneeId">
          <el-select
            v-model="form.assigneeId"
            placeholder="选择负责人"
            clearable
            filterable
            no-match-text="无匹配项"
            style="width: 100%"
            @clear="form.assigneeId = ''"
          >
            <el-option
              v-for="option in assigneeOptions"
              :key="option.id"
              :label="option.name"
              :value="option.id"
              :disabled="!option.selectable"
            >
              <ItemPerson :name="option.name" :avatar-url="option.avatarUrl" />
            </el-option>
          </el-select>
        </el-form-item>

        <el-form-item label="优先级" prop="priority">
          <el-select v-model="form.priority" style="width: 100%">
            <el-option
              v-for="option in WORK_ITEM_PRIORITY_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="模块" prop="module">
          <el-select
            v-model="form.module"
            placeholder="选择或输入模块"
            clearable
            filterable
            allow-create
            default-first-option
            no-match-text="无匹配项"
            style="width: 100%"
            @clear="form.module = ''"
          >
            <el-option
              v-for="option in moduleOptions"
              :key="option.value"
              :label="option.value"
              :value="option.value"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="开始日期" prop="startDate">
          <el-date-picker
            v-model="form.startDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="选择开始日期"
            style="width: 100%"
          />
        </el-form-item>

        <el-form-item label="截止日期" prop="dueDate">
          <el-date-picker
            v-model="form.dueDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="选择截止日期"
            style="width: 100%"
          />
        </el-form-item>

        <el-form-item label="预估工时" prop="estimateHours">
          <RequirementEstimateSummary
            v-if="isRequirementEstimateReadOnly"
            :estimate-hours="item?.estimateHours ?? null"
          />
          <el-input-number
            v-else
            v-model="form.estimateHours"
            :min="0"
            :max="9999.99"
            :step="0.5"
            :precision="2"
            controls-position="right"
            placeholder="小时"
            style="width: 100%"
          />
        </el-form-item>

        <el-form-item label="迭代" prop="iterationId">
          <el-select
            v-model="form.iterationId"
            placeholder="未归属迭代"
            clearable
            filterable
            no-match-text="无匹配项"
            style="width: 100%"
          >
            <el-option
              v-for="option in iterationOptions"
              :key="option.id"
              :label="option.name"
              :value="option.id"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="里程碑" prop="milestoneId">
          <el-select
            v-model="form.milestoneId"
            placeholder="未归属里程碑"
            clearable
            filterable
            no-match-text="无匹配项"
            style="width: 100%"
          >
            <el-option
              v-for="option in milestoneOptions"
              :key="option.id"
              :label="option.name"
              :value="option.id"
            />
          </el-select>
        </el-form-item>

        <el-form-item label="标签" prop="labels" class="form-grid__full">
          <el-select
            v-model="form.labels"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="选择或输入标签，回车确认"
            no-match-text="无匹配项"
            style="width: 100%"
          >
            <el-option
              v-for="option in labelOptions"
              :key="option.value"
              :label="option.value"
              :value="option.value"
            >
              <span>{{ option.value }}</span>
              <span v-if="option.count > 0" class="option-count">{{ option.count }}</span>
            </el-option>
          </el-select>
          <div class="form-hint">候选项来自项目历史标签；输入新标签后按回车即可创建。</div>
        </el-form-item>
      </div>

      <template v-if="isBug">
        <div class="form-section">BUG 专属字段</div>
        <div class="form-grid">
          <el-form-item label="严重程度" prop="severity">
            <el-select v-model="form.severity" placeholder="Bug 必填" style="width: 100%">
              <el-option
                v-for="option in WORK_ITEM_SEVERITY_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="影响范围" prop="affectedScope">
            <el-input
              v-model="form.affectedScope"
              placeholder="例如 支付回调全量商户"
              maxlength="128"
            />
          </el-form-item>
          <el-form-item label="修复版本" prop="fixVersion">
            <el-input v-model="form.fixVersion" placeholder="例如 v1.4.2" maxlength="32" />
          </el-form-item>
        </div>
      </template>
    </el-form>

    <template #footer>
      <div class="dialog-footer">
        <span v-if="isEdit" class="dialog-footer__hint">
          <span class="i-carbon-locked text-[12px]" />
          保存时会校验版本，冲突将提示刷新
        </span>
        <span v-else class="dialog-footer__hint">编号由系统自动生成</span>
        <el-button @click="visible = false">取消</el-button>
        <el-button type="primary" :loading="pending" @click="submit">
          {{ isEdit ? '保存修改' : '创建' }}
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.form-error {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 11px;
  margin-bottom: 16px;
  font-size: 12px;
  line-height: 19px;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-md);
}

.form-error__icon {
  flex: none;
  margin-top: 1px;
  color: var(--danger);
}

.dialog-form :deep(.el-form-item) {
  margin-bottom: 16px;
}

.dialog-form :deep(.el-form-item__label) {
  padding-bottom: 4px !important;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--n-700);
}

.form-section {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 4px 0 12px;
  font-size: 11.5px;
  font-weight: 600;
  letter-spacing: 0.04em;
  color: var(--n-400);
  text-transform: uppercase;
}

.form-section::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--n-200);
}

.form-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0 16px;
}

.form-grid__full {
  grid-column: 1 / -1;
}

.form-hint {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.option-count {
  margin-left: 6px;
  font-size: 11px;
  color: var(--n-400);
  font-variant-numeric: tabular-nums;
}

.type-picker {
  display: flex;
  gap: 8px;
  width: 100%;
}

.type-option {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 7px;
  padding: 7px 9px;
  text-align: left;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  cursor: pointer;
  transition:
    border-color 0.12s ease,
    background 0.12s ease;
}

.type-option:hover {
  border-color: var(--n-300);
}

.type-option.is-active {
  background: var(--brand-50);
  border-color: var(--brand-500);
  box-shadow: 0 0 0 1px var(--brand-500);
}

.type-option__text {
  min-width: 0;
  display: flex;
  flex-direction: column;
}

.type-option__name {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--n-800);
}

.type-option__desc {
  overflow: hidden;
  font-size: 11px;
  color: var(--n-500);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.type-readonly {
  display: flex;
  align-items: center;
  gap: 10px;
}

.dialog-footer {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}

.dialog-footer__hint {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-right: auto;
  font-size: 11.5px;
  color: var(--n-400);
}

@media (max-width: 720px) {
  .form-grid {
    grid-template-columns: 1fr;
  }
}
</style>
