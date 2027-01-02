<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { routerKey } from 'vue-router'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  MERGE_STRATEGY_LABELS,
  PREVIEW_STRATEGY_LABELS,
  QUEUE_DRIFT_POLICY_LABELS,
  fetchProjectReleasePolicy,
  updateProjectReleasePolicy,
  type ProjectReleasePolicyResponse,
  type UpdateProjectReleasePolicyRequest,
} from '@/api/releases'
import {
  addPathPattern,
  buildUpdateProjectReleasePolicyPayload,
  emptyProjectReleasePolicyForm,
  formFromProjectReleasePolicy,
  formatReleaseDateTime,
  isReleaseErrorCode,
  resolveReleaseErrorMessage,
  validateProjectReleasePolicyForm,
  type ProjectReleasePolicyForm,
} from './releaseFormat'
import ReleaseBranchSelect from './ReleaseBranchSelect.vue'
import { releaseKeys } from './releaseQueryKeys'
import { useReleaseBranches } from './useReleaseBranches'

const props = withDefaults(
  defineProps<{
    projectKey: string
    canManage?: boolean
  }>(),
  {
    canManage: true,
  },
)

const emit = defineEmits<{
  (e: 'saved', policy: ProjectReleasePolicyResponse): void
}>()

const queryClient = useQueryClient()

const form = reactive<ProjectReleasePolicyForm>(emptyProjectReleasePolicyForm())
const formError = ref('')
const conflictMessage = ref('')
const highRiskDraft = ref('')
const highRiskPatternError = ref('')
const mediumRiskDraft = ref('')
const mediumRiskPatternError = ref('')

const branchesQuery = useReleaseBranches(() => props.projectKey)
const policyQuery = useQuery({
  queryKey: computed(() => releaseKeys.policy(props.projectKey)),
  queryFn: () => fetchProjectReleasePolicy(props.projectKey, { silentError: true }),
  enabled: computed(() => Boolean(props.projectKey)),
  retry: false,
})

const policy = computed<ProjectReleasePolicyResponse | null>(
  () => policyQuery.data.value ?? null,
)
const isPending = computed(() => policyQuery.isPending.value && !policy.value)
const loadError = computed(() =>
  policyQuery.isError.value && !policy.value
    ? resolveReleaseErrorMessage(policyQuery.error.value, '加载项目发布策略失败，请稍后重试')
    : '',
)

const readonly = computed(() => !props.canManage)

function applyPolicy(value: ProjectReleasePolicyResponse): void {
  const next = formFromProjectReleasePolicy(value)
  form.defaultBaseRef = next.defaultBaseRef
  form.queueDriftPolicy = next.queueDriftPolicy
  form.mergeStrategy = next.mergeStrategy
  form.previewStrategy = next.previewStrategy
  form.requireApprovalForLowRisk = next.requireApprovalForLowRisk
  form.aiAutoResolveEnabled = next.aiAutoResolveEnabled
  form.maxResolveAttempts = next.maxResolveAttempts
  form.autoCreateSingleItemRelease = next.autoCreateSingleItemRelease
  form.highRiskPathPatterns = [...next.highRiskPathPatterns]
  form.mediumRiskPathPatterns = [...next.mediumRiskPathPatterns]
}

watch(
  policy,
  (value) => {
    if (!value) {
      return
    }
    applyPolicy(value)
    formError.value = ''
    conflictMessage.value = ''
    highRiskDraft.value = ''
    highRiskPatternError.value = ''
    mediumRiskDraft.value = ''
    mediumRiskPatternError.value = ''
  },
  { immediate: true },
)

const saveMutation = useMutation({
  mutationFn: (variables: { version: string; payload: UpdateProjectReleasePolicyRequest }) =>
    updateProjectReleasePolicy(props.projectKey, variables.version, variables.payload, {
      silentError: true,
    }),
  onSuccess: (saved) => {
    queryClient.setQueryData(releaseKeys.policy(props.projectKey), saved)
    applyPolicy(saved)
    formError.value = ''
    conflictMessage.value = ''
    ElMessage.success('项目发布策略已保存')
    emit('saved', saved)
  },
  onError: (error) => {
    if (isReleaseErrorCode(error, 9016) || isReleaseErrorCode(error, 4003)) {
      conflictMessage.value =
        '发布策略已被他人修改（ETag 版本冲突），当前输入已保留，请先刷新最新策略后再保存。'
      return
    }
    formError.value = resolveReleaseErrorMessage(error, '保存项目发布策略失败，请稍后重试')
  },
})

const isSaving = computed(() => saveMutation.isPending.value)
const baselineSnapshot = computed(() =>
  policy.value
    ? JSON.stringify(buildUpdateProjectReleasePolicyPayload(formFromProjectReleasePolicy(policy.value)))
    : '',
)
const isDirty = computed(() => {
  if (!policy.value || readonly.value) {
    return false
  }
  return JSON.stringify(buildUpdateProjectReleasePolicyPayload(form)) !== baselineSnapshot.value
})
const saveDisabled = computed(
  () => readonly.value || isSaving.value || !policy.value || !isDirty.value,
)

const router = inject(routerKey, null)
let unregisterGuard: (() => void) | null = null

function resetToBaseline(): void {
  if (!policy.value || isSaving.value) {
    return
  }
  applyPolicy(policy.value)
  formError.value = ''
  conflictMessage.value = ''
  highRiskDraft.value = ''
  highRiskPatternError.value = ''
  mediumRiskDraft.value = ''
  mediumRiskPatternError.value = ''
}

onMounted(() => {
  if (router) {
    unregisterGuard = router.beforeEach(async () => {
      if (!isDirty.value || readonly.value) {
        return true
      }
      try {
        await ElMessageBox.confirm(
          '项目发布策略存在未保存的修改，确定离开并放弃这些更改吗？',
          '放弃未保存修改',
          {
            type: 'warning',
            confirmButtonText: '离开并放弃',
            cancelButtonText: '留在此页',
          },
        )
        return true
      } catch {
        return false
      }
    })
  }
})

onBeforeUnmount(() => {
  unregisterGuard?.()
  unregisterGuard = null
})

function reloadPolicy(): void {
  formError.value = ''
  conflictMessage.value = ''
  void policyQuery.refetch()
  void branchesQuery.refetch()
}

function savePolicy(): void {
  const current = policy.value
  if (readonly.value || isSaving.value || !current) {
    return
  }
  const validation = validateProjectReleasePolicyForm(form)
  if (validation) {
    formError.value = validation
    return
  }
  formError.value = ''
  conflictMessage.value = ''
  saveMutation.mutate({
    version: current.version,
    payload: buildUpdateProjectReleasePolicyPayload(form),
  })
}

function addHighRiskPattern(): void {
  if (readonly.value) {
    return
  }
  highRiskPatternError.value = addPathPattern(form.highRiskPathPatterns, highRiskDraft.value)
  if (!highRiskPatternError.value) {
    highRiskDraft.value = ''
  }
}

function removeHighRiskPattern(pattern: string): void {
  if (readonly.value) {
    return
  }
  form.highRiskPathPatterns = form.highRiskPathPatterns.filter((item) => item !== pattern)
}

function addMediumRiskPattern(): void {
  if (readonly.value) {
    return
  }
  mediumRiskPatternError.value = addPathPattern(
    form.mediumRiskPathPatterns,
    mediumRiskDraft.value,
  )
  if (!mediumRiskPatternError.value) {
    mediumRiskDraft.value = ''
  }
}

function removeMediumRiskPattern(pattern: string): void {
  if (readonly.value) {
    return
  }
  form.mediumRiskPathPatterns = form.mediumRiskPathPatterns.filter((item) => item !== pattern)
}
</script>

<template>
  <section class="release-policy-panel" data-test="release-policy-panel">
    <header class="panel__head">
      <div>
        <div class="panel__title">联合迭代发布策略</div>
        <div class="panel__sub">
          配置项目默认目标基线、串行发布队列漂移策略、高风险路径规则、AI 冲突解决与预发环境隔离策略。
        </div>
      </div>
      <div class="panel__actions">
        <el-tag
          v-if="!readonly && isDirty"
          size="small"
          type="warning"
          data-test="policy-dirty-badge"
        >
          有未保存修改
        </el-tag>
        <el-button
          v-if="!readonly && isDirty"
          size="small"
          :disabled="isSaving"
          data-test="policy-reset-btn"
          @click="resetToBaseline"
        >
          放弃修改
        </el-button>
        <el-button
          size="small"
          :disabled="isPending || isSaving"
          data-test="policy-reload-btn"
          @click="reloadPolicy"
        >
          刷新
        </el-button>
        <el-button
          v-if="!readonly"
          size="small"
          type="primary"
          :disabled="saveDisabled"
          :loading="isSaving"
          data-test="policy-save-btn"
          @click="savePolicy"
        >
          保存策略
        </el-button>
      </div>
    </header>

    <div v-if="isPending" class="state-block" data-test="policy-loading">
      <el-skeleton :rows="5" animated />
    </div>

    <div v-else-if="loadError" class="state-block" data-test="policy-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="policy-retry-btn" @click="reloadPolicy">
        重新加载
      </el-button>
    </div>

    <div v-else-if="policy" class="panel__body">
      <el-alert
        v-if="readonly"
        class="mb-4"
        type="info"
        show-icon
        :closable="false"
        title="当前角色只读：发布策略仅可查看"
        description="修改项目联合迭代发布策略需要 MANAGE_PROJECT 权限。"
        data-test="policy-readonly-alert"
      />

      <div v-if="conflictMessage" class="inline-alert" data-test="policy-conflict-alert">
        <el-alert type="warning" show-icon :closable="false" :title="conflictMessage" />
        <el-button
          size="small"
          type="warning"
          plain
          data-test="policy-conflict-refresh-btn"
          @click="reloadPolicy"
        >
          加载最新策略
        </el-button>
      </div>

      <el-alert
        v-if="formError"
        class="mb-4"
        type="error"
        show-icon
        :closable="false"
        :title="formError"
        data-test="policy-form-error"
      />

      <div class="policy-meta" data-test="policy-meta">
        <span>策略版本（ETag）：<code>{{ policy.version }}</code></span>
        <span>
          最近更新：{{ policy.updatedBy || '—' }} · {{ formatReleaseDateTime(policy.updatedAt) }}
        </span>
      </div>

      <!-- 基线与队列策略 -->
      <section class="policy-section">
        <h3 class="policy-section__title">目标基线与发布队列</h3>

        <div class="policy-grid-2">
          <div class="field-block">
            <span class="field-label">默认目标基线分支</span>
            <ReleaseBranchSelect
              v-model="form.defaultBaseRef"
              :remote="branchesQuery.data.value"
              :failed="branchesQuery.isError.value"
              :extra-branches="[policy.defaultBaseRef]"
              class="w-full"
              :disabled="readonly"
              data-test="policy-default-base-ref"
            />
            <span class="field-hint">新建联合迭代集与发布队列默认使用的基线分支（如 main）。</span>
          </div>

          <div class="field-block">
            <span class="field-label">队列基线漂移策略</span>
            <el-select
              v-model="form.queueDriftPolicy"
              class="w-full"
              :disabled="readonly"
              placeholder="选择基线漂移策略"
              data-test="policy-queue-drift"
            >
              <el-option
                v-for="(label, key) in QUEUE_DRIFT_POLICY_LABELS"
                :key="key"
                :label="label"
                :value="key"
              />
            </el-select>
            <span class="field-hint">
              队头发布成功导致后续排队集合 baseSha 前进时的处理策略。
            </span>
          </div>

          <div class="field-block">
            <span class="field-label">原子合并策略</span>
            <el-select
              v-model="form.mergeStrategy"
              class="w-full"
              :disabled="readonly"
              placeholder="选择合并策略"
              data-test="policy-merge-strategy"
            >
              <el-option
                v-for="(label, key) in MERGE_STRATEGY_LABELS"
                :key="key"
                :label="label"
                :value="key"
              />
            </el-select>
            <span class="field-hint">控制原子发布到目标分支与整体回滚 revert 的 Git 提交方式。</span>
          </div>

          <div class="field-block">
            <span class="field-label">预发验证环境策略</span>
            <el-select
              v-model="form.previewStrategy"
              class="w-full"
              :disabled="readonly"
              placeholder="选择预发环境策略"
              data-test="policy-preview-strategy"
            >
              <el-option
                v-for="(label, key) in PREVIEW_STRATEGY_LABELS"
                :key="key"
                :label="label"
                :value="key"
              />
            </el-select>
            <span class="field-hint">
              动态环境按 Revision 独立部署；若共享单套预发，启用槽位锁避免并发覆盖。
            </span>
          </div>
        </div>
      </section>

      <!-- 自动化与审批门禁 -->
      <section class="policy-section">
        <h3 class="policy-section__title">自动化执行与审批门禁</h3>

        <div class="switch-row">
          <div>
            <div class="field-label">低风险版本也需要人工审批冻结</div>
            <div class="field-hint">
              关闭后，L1/L2 无冲突且未命中敏感路径的 LOW 风险集合可直接审批推进；高风险始终强制人工复核。
            </div>
          </div>
          <el-switch
            v-model="form.requireApprovalForLowRisk"
            :disabled="readonly"
            data-test="policy-low-risk-approval"
          />
        </div>

        <div class="switch-row">
          <div>
            <div class="field-label">启用 AI 自动解冲突</div>
            <div class="field-hint">
              L1 预检命中冲突时自动派发独立 resolve/* 分支由 AI 执行器处理并跑通双方验收测试。
            </div>
          </div>
          <el-switch
            v-model="form.aiAutoResolveEnabled"
            :disabled="readonly"
            data-test="policy-ai-auto-resolve"
          />
        </div>

        <div class="field-block field-block--narrow">
          <span class="field-label">单集 AI 冲突解决最大尝试次数（0–10）</span>
          <el-input-number
            v-model="form.maxResolveAttempts"
            :min="0"
            :max="10"
            :step="1"
            :disabled="readonly"
            controls-position="right"
            data-test="policy-max-resolve-attempts"
          />
        </div>

        <div class="switch-row">
          <div>
            <div class="field-label">单需求验收通过后自动创建联合迭代集</div>
            <div class="field-hint">
              开启后，AI 交付验收通过除登记候选池外，还将自动创建单成员联合迭代集进入统一发布队列。
            </div>
          </div>
          <el-switch
            v-model="form.autoCreateSingleItemRelease"
            :disabled="readonly"
            data-test="policy-auto-create-single"
          />
        </div>
      </section>

      <!-- 高/中风险路径匹配规则 -->
      <section class="policy-section">
        <h3 class="policy-section__title">确定性风险分级路径规则</h3>

        <div class="field-block">
          <span class="field-label">高风险路径匹配规则（命中即强制 HIGH 风险 + 人工逐项审批）</span>
          <div class="pattern-tags" data-test="policy-high-risk-tags">
            <el-tag
              v-for="pattern in form.highRiskPathPatterns"
              :key="pattern"
              type="danger"
              :closable="!readonly"
              :disable-transitions="true"
              data-test="policy-high-risk-tag"
              @close="removeHighRiskPattern(pattern)"
            >
              {{ pattern }}
            </el-tag>
            <span v-if="form.highRiskPathPatterns.length === 0" class="field-hint">
              暂无自定义高风险路径规则（编排器内置 DB 迁移与权限核心路径兜底）
            </span>
          </div>
          <div v-if="!readonly" class="pattern-add">
            <el-input
              v-model="highRiskDraft"
              placeholder="输入路径 Glob，如 db/migration/** 或 auth/**"
              maxlength="200"
              data-test="policy-high-risk-input"
              @keyup.enter="addHighRiskPattern"
              @update:model-value="highRiskPatternError = ''"
            />
            <el-button
              size="small"
              :disabled="!highRiskDraft.trim()"
              data-test="policy-high-risk-add-btn"
              @click="addHighRiskPattern"
            >
              添加高风险规则
            </el-button>
          </div>
          <div v-if="highRiskPatternError" class="field-error">
            {{ highRiskPatternError }}
          </div>
        </div>

        <div class="field-block">
          <span class="field-label">中风险路径匹配规则（命中即至少提级为 MEDIUM 风险）</span>
          <div class="pattern-tags" data-test="policy-medium-risk-tags">
            <el-tag
              v-for="pattern in form.mediumRiskPathPatterns"
              :key="pattern"
              type="warning"
              :closable="!readonly"
              :disable-transitions="true"
              data-test="policy-medium-risk-tag"
              @close="removeMediumRiskPattern(pattern)"
            >
              {{ pattern }}
            </el-tag>
            <span v-if="form.mediumRiskPathPatterns.length === 0" class="field-hint">
              暂无自定义中风险路径规则
            </span>
          </div>
          <div v-if="!readonly" class="pattern-add">
            <el-input
              v-model="mediumRiskDraft"
              placeholder="输入路径 Glob，如 config/** 或 pom.xml"
              maxlength="200"
              data-test="policy-medium-risk-input"
              @keyup.enter="addMediumRiskPattern"
              @update:model-value="mediumRiskPatternError = ''"
            />
            <el-button
              size="small"
              :disabled="!mediumRiskDraft.trim()"
              data-test="policy-medium-risk-add-btn"
              @click="addMediumRiskPattern"
            >
              添加中风险规则
            </el-button>
          </div>
          <div v-if="mediumRiskPatternError" class="field-error">
            {{ mediumRiskPatternError }}
          </div>
        </div>
      </section>
    </div>
  </section>
</template>

<style scoped>
.release-policy-panel {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  box-shadow: var(--v3-sh-1);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 20px;
  border-bottom: 1px solid var(--v3-line);
  flex-wrap: wrap;
}

.panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
}

.panel__sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-3, #69635a);
}

.panel__actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.state-block {
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  align-items: flex-start;
}

.panel__body {
  padding: 20px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.mb-4 {
  margin-bottom: 4px;
}

.inline-alert {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.policy-meta {
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.policy-meta code {
  font-family: var(--font-mono, monospace);
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
}

.policy-section {
  border-top: 1px solid var(--v3-line);
  padding-top: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.policy-section__title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
}

.policy-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px 18px;
}

.field-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.field-block--narrow {
  max-width: 320px;
}

.field-label {
  font-size: 13px;
  font-weight: 500;
  color: var(--v3-ink, #1f1b16);
}

.field-hint {
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-3, #69635a);
}

.field-error {
  font-size: 12px;
  color: var(--v3-err, #b83521);
}

.switch-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 10px 14px;
  border-radius: var(--r-md, 10px);
  background: var(--v3-surface-2, #faf9f6);
  border: 1px solid var(--v3-line);
}

.pattern-tags {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.pattern-add {
  display: flex;
  align-items: center;
  gap: 8px;
  max-width: 560px;
}

.w-full {
  width: 100%;
}

@media (max-width: 900px) {
  .policy-grid-2 {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
