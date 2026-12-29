<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import { listMembers, listProjects } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import { invalidateItemSurfaces } from '@/api/invalidation'
import {
  createWorkItem,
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
import { useDebouncedKeyword } from '@/features/user/useDebouncedKeyword'

/**
 * 快速创建工作项（M6 / 设计 §8.2）。
 *
 * <p>第一屏只要求标题；类型 / 项目 / 负责人 / 优先级 / 截止日期按需填写，
 * 其余字段收进「更多字段」。看板列头与列表页共用同一个组件。</p>
 */
const props = withDefaults(
  defineProps<{
    modelValue: boolean
    /** 预选项目（项目作用域打开时锁定）。 */
    projectKey?: string
    /** 锁定项目选择（从看板列头 / 项目内列表打开）。 */
    projectLocked?: boolean
  }>(),
  { projectKey: '', projectLocked: false },
)

const emit = defineEmits<{
  (event: 'update:modelValue', value: boolean): void
  (event: 'created', item: WorkItemResponse): void
}>()

const queryClient = useQueryClient()

const visible = computed({
  get: () => props.modelValue,
  set: (value: boolean) => emit('update:modelValue', value),
})

const form = ref({
  projectKey: props.projectKey,
  type: 'TASK' as WorkItemType,
  title: '',
  description: '',
  assigneeId: '',
  priority: 'P2' as WorkItemPriority,
  severity: '' as WorkItemSeverity | '',
  affectedScope: '',
  fixVersion: '',
  dueDate: '',
  module: '',
  labels: [] as string[],
})

const moreOpen = ref(false)
const errorMessage = ref('')

const { keywordDraft: projectKeyword, appliedKeyword: debouncedProjectKeyword } =
  useDebouncedKeyword({ delay: 200 })

const projectsQuery = useQuery({
  queryKey: computed(() => qk.projects({ keyword: debouncedProjectKeyword.value, page: 1, size: 20 })),
  queryFn: () => listProjects({ keyword: debouncedProjectKeyword.value, page: 1, size: 20 }),
  enabled: computed(() => visible.value && !props.projectLocked),
})

const projectOptions = computed(() => projectsQuery.data.value?.list ?? [])

const membersQuery = useQuery({
  queryKey: computed(() => qk.members(form.value.projectKey)),
  queryFn: () => listMembers(form.value.projectKey),
  enabled: computed(() => visible.value && Boolean(form.value.projectKey)),
})
const members = computed(() => membersQuery.data.value ?? [])

const createMutation = useMutation({
  mutationFn: () => {
    if (!form.value.projectKey) {
      throw new Error('请选择项目')
    }
    if (!form.value.title.trim()) {
      throw new Error('标题不能为空')
    }
    if (form.value.type === 'BUG' && !form.value.severity) {
      throw new Error('Bug 必须选择严重程度')
    }
    return createWorkItem(form.value.projectKey, {
      type: form.value.type,
      title: form.value.title.trim(),
      description: form.value.description.trim() || null,
      assigneeId: form.value.assigneeId || null,
      priority: form.value.priority,
      severity: form.value.type === 'BUG' ? (form.value.severity as WorkItemSeverity) : undefined,
      affectedScope: form.value.type === 'BUG' ? form.value.affectedScope.trim() || null : undefined,
      fixVersion: form.value.type === 'BUG' ? form.value.fixVersion.trim() || null : undefined,
      dueDate: form.value.dueDate || null,
      module: form.value.module.trim() || null,
      labels: form.value.labels,
    })
  },
  onSuccess: (item) => {
    invalidateItemSurfaces(queryClient, item.projectKey, {
      itemKey: item.itemKey,
      events: true,
    })
    ElMessage.success(`已创建工作项 ${item.itemKey}`)
    emit('created', item)
    reset()
    visible.value = false
  },
  onError: (error: unknown) => {
    errorMessage.value =
      (error as { message?: string } | undefined)?.message ?? '创建失败，请稍后重试'
  },
})

function reset(): void {
  form.value = {
    projectKey: props.projectKey,
    type: 'TASK',
    title: '',
    description: '',
    assigneeId: '',
    priority: 'P2',
    severity: '',
    affectedScope: '',
    fixVersion: '',
    dueDate: '',
    module: '',
    labels: [],
  }
  moreOpen.value = false
  errorMessage.value = ''
}

watch(visible, (value) => {
  if (value) {
    reset()
    form.value.projectKey = props.projectKey
  }
})

function submit(): void {
  errorMessage.value = ''
  createMutation.mutate()
}

function onProjectSearch(value: string): void {
  projectKeyword.value = value
}

function onSubmitShortcut(event: KeyboardEvent): void {
  if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
    event.preventDefault()
    submit()
  }
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="新建工作项"
    width="560px"
    align-center
    :close-on-click-modal="false"
    @keydown="onSubmitShortcut"
  >
    <div v-if="errorMessage" class="quick-error" role="alert">{{ errorMessage }}</div>

    <el-form label-position="top" @submit.prevent>
      <el-form-item v-if="!projectLocked" label="项目" required>
        <el-select
          v-model="form.projectKey"
          filterable
          remote
          remote-show-suffix
          :remote-method="onProjectSearch"
          :loading="projectsQuery.isFetching.value"
          placeholder="选择项目"
          no-match-text="无匹配项"
          style="width: 100%"
        >
          <el-option
            v-for="project in projectOptions"
            :key="project.key"
            :label="`${project.key} · ${project.name}`"
            :value="project.key"
          />
        </el-select>
      </el-form-item>

      <el-form-item label="类型">
        <el-radio-group v-model="form.type">
          <el-radio-button
            v-for="option in WORK_ITEM_TYPE_OPTIONS"
            :key="option.value"
            :value="option.value"
            class="type-option"
          >
            {{ option.label }}
          </el-radio-button>
        </el-radio-group>
      </el-form-item>

      <el-form-item label="标题" required>
        <el-input
          v-model="form.title"
          placeholder="一句话说明要做什么，例如：支付回调幂等处理"
          maxlength="256"
          show-word-limit
          autofocus
        />
      </el-form-item>

      <el-form-item label="描述">
        <el-input
          v-model="form.description"
          type="textarea"
          :rows="2"
          placeholder="可空；支持 Markdown"
          maxlength="4000"
        />
      </el-form-item>

      <section v-if="form.type === 'BUG'" class="quick-bug">
        <div class="quick-bug__title">BUG 专属字段</div>
        <div class="quick-row">
          <el-form-item label="严重程度" required>
            <el-select
              v-model="form.severity"
              placeholder="选择严重程度"
              style="width: 100%"
            >
              <el-option
                v-for="option in WORK_ITEM_SEVERITY_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </el-form-item>
          <el-form-item label="影响范围">
            <el-input v-model="form.affectedScope" placeholder="可空" maxlength="256" />
          </el-form-item>
          <el-form-item label="修复版本">
            <el-input v-model="form.fixVersion" placeholder="可空" maxlength="64" />
          </el-form-item>
        </div>
      </section>

      <div class="quick-row">
        <el-form-item label="负责人">
          <el-select
            v-model="form.assigneeId"
            clearable
            filterable
            placeholder="未指派"
            no-match-text="无匹配项"
            :disabled="!form.projectKey"
            style="width: 100%"
          >
            <el-option
              v-for="member in members"
              :key="member.userId"
              :label="member.displayName"
              :value="member.userId"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="优先级">
          <el-select v-model="form.priority" style="width: 100%">
            <el-option
              v-for="option in WORK_ITEM_PRIORITY_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="截止日期">
          <el-date-picker
            v-model="form.dueDate"
            type="date"
            value-format="YYYY-MM-DD"
            placeholder="选择截止日期"
            style="width: 100%"
          />
        </el-form-item>
      </div>

      <button type="button" class="quick-more" @click="moreOpen = !moreOpen">
        <span :class="moreOpen ? 'i-carbon-chevron-up' : 'i-carbon-chevron-down'" />
        {{ moreOpen ? '收起更多字段' : '更多字段' }}
      </button>

      <div v-if="moreOpen" class="quick-row">
        <el-form-item label="模块">
          <el-input v-model="form.module" placeholder="例如 支付核心" maxlength="64" />
        </el-form-item>
        <el-form-item label="标签">
          <el-select
            v-model="form.labels"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="输入后回车创建"
            no-match-text="无匹配项"
            style="width: 100%"
          />
        </el-form-item>
      </div>
    </el-form>

    <template #footer>
      <span class="quick-hint">Ctrl + Enter 提交</span>
      <el-button @click="visible = false">取消</el-button>
      <el-button
        type="primary"
        :loading="createMutation.isPending.value"
        :disabled="!form.title.trim() || !form.projectKey"
        @click="submit"
      >
        创建
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.quick-error {
  padding: 8px 10px;
  margin-bottom: 12px;
  font-size: 12px;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-md);
}

.quick-bug {
  padding: 10px 12px 2px;
  margin-bottom: 12px;
  background: var(--n-25);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.quick-bug__title {
  margin-bottom: 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--n-700);
}

.quick-row {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0 12px;
}

.quick-more {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 0;
  margin-bottom: 10px;
  font-size: 12px;
  color: var(--brand-600);
  background: none;
  border: 0;
  cursor: pointer;
}

.quick-more:hover {
  color: var(--brand-700);
}

.quick-hint {
  margin-right: auto;
  font-size: 11px;
  color: var(--n-400);
}

@media (max-width: 640px) {
  .quick-row {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
