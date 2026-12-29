<script setup lang="ts">
import { computed, inject, reactive, ref, watch } from 'vue'
import { routeLocationKey, routerKey } from 'vue-router'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import {
  AI_CHANGE_CATEGORIES,
  AI_CONFIG_MODE_LABELS,
  AI_DEV_STAGE_ORDER,
  AI_STAGE_DESCRIPTIONS,
  AI_STAGE_LABELS,
  AI_STAGE_ORDER,
  fetchGlobalAiConfig,
  fetchProjectAiConfig,
  updateProjectAiConfig,
  type AiConfigMode,
  type AiExecutorNode,
  type AiGlobalConfig,
  type AiJobEvent,
  type AiProjectConfig,
  type AiProjectConfigUpdateRequest,
  type AiStage,
} from '@/api/ai'
import { isArchivedProject } from '@/features/project/projectPermissions'
import { useProjectContext } from '@/features/project/useProjectContext'
import {
  configConflictMessage,
  formatAiDateTime,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import { aiKeys } from '@/features/ai/aiQueryKeys'
import {
  AI_CRON_EXAMPLES,
  AI_CRON_FIELD_HINT,
  aiCronValidationError,
  describeAiCron,
} from '@/features/ai/aiCron'
import {
  addHighRiskKeyword,
  emptyProjectAiConfigForm,
  formFromCustomConfig,
  formFromProjectConfig,
  projectConfigPayload,
  PROJECT_AI_ALLOWED_TYPES,
  validateProjectAiConfigForm,
  type ProjectAiConfigForm,
} from '@/features/ai/projectAiConfigForm'
import { formFromGlobalConfig } from '@/features/ai/globalAiConfigForm'

/**
 * 项目设置 · AI 自动化配置（STEADTRACK-31 §6.1）。
 *
 * - 仅 MANAGE_PROJECT 页面入口可见（由 ProjectSettingsView 控制）；
 * - 保存使用 If-Match 乐观锁；7010 冲突时保留表单并提示刷新；
 * - 归档项目只读；功能开关关闭（7001）时展示占位说明，不弹全局错误。
 */
const { projectKey, project } = useProjectContext()
const queryClient = useQueryClient()
const route = inject(routeLocationKey, null)
const router = inject(routerKey, null)

function goToReleasePolicyTab(): void {
  if (!router) {
    return
  }
  void router.replace({ query: { ...(route?.query ?? {}), tab: 'release' } })
}

const isArchived = computed(() => isArchivedProject(project.value))

const form = reactive<ProjectAiConfigForm>(emptyProjectAiConfigForm())
const formError = ref('')
const conflictMessage = ref('')
const keywordDraft = ref('')
const keywordError = ref('')
const featureDisabledBySave = ref(false)

const configQuery = useQuery({
  queryKey: computed(() => aiKeys.projectConfig(projectKey.value)),
  queryFn: () => fetchProjectAiConfig(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})

const config = computed<AiProjectConfig | null>(() => configQuery.data.value ?? null)
const isPending = computed(() => configQuery.isPending.value)
const featureDisabled = computed(
  () => featureDisabledBySave.value || isAiErrorCode(configQuery.error.value, 7001),
)
const loadError = computed(() => {
  if (featureDisabled.value || !configQuery.isError.value) {
    return ''
  }
  return resolveAiErrorMessage(configQuery.error.value, 'AI 自动化配置加载失败，请稍后重试')
})

const isGlobalMode = computed(() => form.configMode === 'GLOBAL')
/** GLOBAL 模式下仅项目总开关、配置模式与仓库映射可编辑。 */
const policyReadonly = computed(() => isArchived.value || isGlobalMode.value)

const globalConfigQuery = useQuery({
  queryKey: computed(() => aiKeys.globalConfig()),
  queryFn: () => fetchGlobalAiConfig(),
  enabled: computed(
    () => Boolean(config.value) && isGlobalMode.value && !featureDisabled.value,
  ),
  retry: false,
})

const globalConfig = computed<AiGlobalConfig | null>(() => globalConfigQuery.data.value ?? null)
const globalConfigLoading = computed(
  () => isGlobalMode.value && globalConfigQuery.isPending.value && !globalConfig.value,
)
const globalConfigError = computed(() => {
  if (
    !isGlobalMode.value ||
    globalConfig.value ||
    !globalConfigQuery.isError.value ||
    isAiErrorCode(globalConfigQuery.error.value, 7001)
  ) {
    return ''
  }
  return resolveAiErrorMessage(globalConfigQuery.error.value, '全局配置加载失败，请稍后重试')
})

const executorNodes = computed<AiExecutorNode[]>(() => config.value?.executorNodes ?? [])
const recentChanges = computed<AiJobEvent[]>(() => config.value?.recentChanges ?? [])

const effectiveSourceLabel = computed(() => {
  if (config.value?.effectiveSource === 'GLOBAL') {
    return AI_CONFIG_MODE_LABELS.GLOBAL
  }
  if (config.value?.effectiveSource === 'CUSTOM') {
    return AI_CONFIG_MODE_LABELS.CUSTOM
  }
  return AI_CONFIG_MODE_LABELS[form.configMode]
})

const enabledStageOptions = computed(() =>
  AI_STAGE_ORDER.filter((stage) => form.stages.includes(stage)).map((stage) => ({
    value: stage,
    label: AI_STAGE_LABELS[stage],
  })),
)

const allowedCategoryOptions = computed(() =>
  AI_CHANGE_CATEGORIES.filter((category) =>
    form.precheckRules.allowedChangeCategories.includes(category.value),
  ),
)

const cronPreviewText = computed(() => {
  const error = aiCronValidationError(form.cronExpression)
  if (error) {
    if (!form.cronEnabled && !(form.cronExpression ?? '').trim()) {
      return ''
    }
    return error
  }
  return `当前描述：${describeAiCron(form.cronExpression)}`
})

function applyNextForm(next: ProjectAiConfigForm): void {
  form.enabled = next.enabled
  form.configMode = next.configMode
  form.stages = [...next.stages]
  form.autoAdvance = next.autoAdvance
  form.releaseRequireApproval = next.releaseRequireApproval
  form.maxConcurrency = next.maxConcurrency
  form.stageTimeoutSeconds = next.stageTimeoutSeconds
  form.maxRetries = next.maxRetries
  form.precheckRules = {
    ...next.precheckRules,
    allowedTypes: [...next.precheckRules.allowedTypes],
    highRiskKeywords: [...next.precheckRules.highRiskKeywords],
    allowedChangeCategories: [...next.precheckRules.allowedChangeCategories],
  }
  form.cronEnabled = next.cronEnabled
  form.cronExpression = next.cronExpression
  form.defaultStage = next.defaultStage
  form.defaultChangeCategory = next.defaultChangeCategory
}

function applyConfigToForm(value: AiProjectConfig): void {
  applyNextForm(formFromProjectConfig(value))
}

/** GLOBAL 模式回填全局策略，同时保留项目级开关与仓库映射。 */
function applyGlobalPolicyToForm(global: AiGlobalConfig): void {
  const next = formFromGlobalConfig(global)
  form.stages = [...next.stages]
  form.autoAdvance = next.autoAdvance
  form.releaseRequireApproval = next.releaseRequireApproval
  form.maxConcurrency = next.maxConcurrency
  form.stageTimeoutSeconds = next.stageTimeoutSeconds
  form.maxRetries = next.maxRetries
  form.precheckRules = {
    ...next.precheckRules,
    allowedTypes: [...next.precheckRules.allowedTypes],
    highRiskKeywords: [...next.precheckRules.highRiskKeywords],
    allowedChangeCategories: [...next.precheckRules.allowedChangeCategories],
    repositoryUrl: form.precheckRules.repositoryUrl,
    gitlabProjectId: form.precheckRules.gitlabProjectId,
    previewUrlTemplate: form.precheckRules.previewUrlTemplate,
  }
  form.cronEnabled = next.cronEnabled
  form.cronExpression = next.cronExpression
  form.defaultStage = next.defaultStage
  form.defaultChangeCategory = next.defaultChangeCategory
  form.configMode = 'GLOBAL'
}

watch(
  config,
  (value) => {
    if (!value) {
      return
    }
    applyConfigToForm(value)
    formError.value = ''
    conflictMessage.value = ''
    keywordDraft.value = ''
    keywordError.value = ''
  },
  { immediate: true },
)

watch(
  globalConfig,
  (value) => {
    if (!value || !isGlobalMode.value) {
      return
    }
    applyGlobalPolicyToForm(value)
    form.configMode = 'GLOBAL'
  },
  { immediate: true },
)

watch(
  () => form.stages,
  (stages) => {
    if (form.defaultStage && !stages.includes(form.defaultStage)) {
      form.defaultStage = ''
    }
  },
  { deep: true },
)

watch(
  () => form.precheckRules.allowedChangeCategories,
  (categories) => {
    if (form.defaultChangeCategory && !categories.includes(form.defaultChangeCategory)) {
      form.defaultChangeCategory = ''
    }
  },
  { deep: true },
)

function onModeChange(raw: string): void {
  const nextMode: AiConfigMode = raw === 'GLOBAL' ? 'GLOBAL' : 'CUSTOM'
  if (nextMode === form.configMode) {
    return
  }
  const current = config.value
  const enabled = form.enabled
  const repo = {
    repositoryUrl: form.precheckRules.repositoryUrl,
    gitlabProjectId: form.precheckRules.gitlabProjectId,
    previewUrlTemplate: form.precheckRules.previewUrlTemplate,
  }
  formError.value = ''
  conflictMessage.value = ''
  keywordDraft.value = ''
  keywordError.value = ''
  if (nextMode === 'CUSTOM' && current) {
    const custom = current.customConfig
    if (custom) {
      applyNextForm(formFromCustomConfig(custom, { enabled, ...repo }))
      return
    }
    form.configMode = 'CUSTOM'
    return
  }
  if (nextMode === 'GLOBAL') {
    const cachedGlobal = globalConfig.value
    if (cachedGlobal) {
      applyGlobalPolicyToForm(cachedGlobal)
      form.enabled = enabled
      form.precheckRules.repositoryUrl = repo.repositoryUrl
      form.precheckRules.gitlabProjectId = repo.gitlabProjectId
      form.precheckRules.previewUrlTemplate = repo.previewUrlTemplate
      return
    }
    // 全局配置尚未加载：保留仓库映射与开关，加载完成后回填只读全局策略。
    form.configMode = 'GLOBAL'
    form.enabled = enabled
    form.precheckRules.repositoryUrl = repo.repositoryUrl
    form.precheckRules.gitlabProjectId = repo.gitlabProjectId
    form.precheckRules.previewUrlTemplate = repo.previewUrlTemplate
  }
}

function retryGlobalConfig(): void {
  void globalConfigQuery.refetch()
}

const saveMutation = useMutation({
  mutationFn: (variables: { version: string; payload: AiProjectConfigUpdateRequest }) =>
    updateProjectAiConfig(projectKey.value, variables.version, variables.payload),
  onSuccess: (saved) => {
    queryClient.setQueryData(aiKeys.projectConfig(projectKey.value), saved)
    applyConfigToForm(saved)
    featureDisabledBySave.value = false
    formError.value = ''
    conflictMessage.value = ''
    ElMessage.success('AI 自动化配置已保存')
  },
  onError: (error) => {
    if (isAiErrorCode(error, 7010)) {
      conflictMessage.value = configConflictMessage(error)
      return
    }
    if (isAiErrorCode(error, 7001)) {
      featureDisabledBySave.value = true
      return
    }
    formError.value = resolveAiErrorMessage(error, '保存 AI 自动化配置失败，请稍后重试')
  },
})

const isSaving = computed(() => saveMutation.isPending.value)
const saveDisabled = computed(
  () => isArchived.value || isSaving.value || featureDisabled.value || !config.value,
)

function refreshConfig(): void {
  formError.value = ''
  conflictMessage.value = ''
  featureDisabledBySave.value = false
  void configQuery.refetch()
}

function saveConfig(): void {
  const current = config.value
  if (isArchived.value || isSaving.value || !current || featureDisabled.value) {
    return
  }
  const validation = validateProjectAiConfigForm(form)
  if (validation) {
    formError.value = validation
    return
  }
  formError.value = ''
  conflictMessage.value = ''
  saveMutation.mutate({ version: current.version, payload: projectConfigPayload(form) })
}

function addKeyword(): void {
  keywordError.value = ''
  const error = addHighRiskKeyword(form, keywordDraft.value)
  if (error) {
    keywordError.value = error
    return
  }
  keywordDraft.value = ''
}

function removeKeyword(keyword: string): void {
  if (policyReadonly.value) {
    return
  }
  const index = form.precheckRules.highRiskKeywords.indexOf(keyword)
  if (index >= 0) {
    form.precheckRules.highRiskKeywords.splice(index, 1)
  }
}

function onKeywordInput(): void {
  keywordError.value = ''
}

function executorStatusLabel(node: AiExecutorNode): string {
  return node.online ? '在线' : '离线'
}

function executorCapabilities(node: AiExecutorNode): string {
  const keys = Object.keys(node.capabilities ?? {})
  return keys.length > 0 ? keys.join('、') : '—'
}

function stageSummary(stages: readonly AiStage[]): string {
  if (stages.length === 0) {
    return '未启用任何阶段'
  }
  return AI_STAGE_ORDER.filter((stage) => stages.includes(stage))
    .map((stage) => AI_STAGE_LABELS[stage])
    .join('、')
}

function changeMessage(event: AiJobEvent): string {
  return event.message || event.eventType || '配置已更新'
}
</script>

<template>
  <section class="ai-config-panel" data-test="ai-config-panel">
    <header class="panel__head">
      <div>
        <div class="panel__title">AI 自动化</div>
        <div class="panel__sub">
          项目默认配置 · 支持继承全局配置或项目自定义 · 修改后立即生效并记录配置变更事件
        </div>
      </div>
      <div class="panel__actions">
        <el-button
          size="small"
          :disabled="isPending || isSaving"
          data-test="ai-config-reload"
          @click="refreshConfig"
        >
          刷新
        </el-button>
        <el-button
          size="small"
          type="primary"
          :disabled="saveDisabled"
          :loading="isSaving"
          data-test="ai-config-save"
          @click="saveConfig"
        >
          保存配置
        </el-button>
      </div>
    </header>

    <div v-if="isPending" class="state-block" data-test="ai-config-loading">
      <el-skeleton :rows="5" animated />
    </div>

    <div
      v-else-if="featureDisabled"
      class="state-block feature-disabled"
      data-test="ai-config-feature-disabled"
    >
      <el-alert
        type="info"
        show-icon
        :closable="false"
        title="AI 自动化功能未启用"
        description="后端功能开关 STEADTRACK_AI_ENABLED 当前为关闭状态（默认关闭）。如需启用，请联系管理员配置环境变量并重启服务。"
      />
    </div>

    <div v-else-if="loadError" class="state-block" data-test="ai-config-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="ai-config-retry" @click="refreshConfig">
        重新加载
      </el-button>
    </div>

    <div v-else-if="config" class="panel__body">
      <el-alert
        v-if="isArchived"
        class="mb-4"
        type="info"
        show-icon
        :closable="false"
        title="项目已归档，AI 自动化配置只读"
        description="归档项目不能修改配置或触发 AI 任务，解除归档后方可编辑。"
      />

      <div v-if="conflictMessage" class="inline-alert" data-test="ai-config-conflict">
        <el-alert
          type="warning"
          show-icon
          :closable="false"
          :title="conflictMessage"
        />
        <el-button
          size="small"
          type="warning"
          plain
          data-test="ai-config-refresh"
          @click="refreshConfig"
        >
          刷新配置
        </el-button>
      </div>

      <el-alert
        v-if="formError"
        class="mb-4"
        type="error"
        show-icon
        :closable="false"
        :title="formError"
        data-test="ai-config-error"
      />

      <div class="config-meta">
        <span>当前版本：{{ config.version }}</span>
        <span>
          最近保存：{{ config.updatedByName || '—' }} · {{ formatAiDateTime(config.updatedAt) }}
        </span>
        <span>已启用阶段：{{ stageSummary(form.stages) }}</span>
        <span data-test="ai-config-effective-source">生效来源：{{ effectiveSourceLabel }}</span>
      </div>

      <div class="mode-bar" data-test="ai-config-mode-bar">
        <div class="mode-field">
          <span class="field-label">配置模式</span>
          <el-select
            class="mode-select"
            :model-value="form.configMode"
            :disabled="isArchived || isSaving"
            data-test="ai-config-mode"
            @change="onModeChange(String($event ?? ''))"
          >
            <el-option :label="AI_CONFIG_MODE_LABELS.GLOBAL" value="GLOBAL" />
            <el-option :label="AI_CONFIG_MODE_LABELS.CUSTOM" value="CUSTOM" />
          </el-select>
        </div>
        <div class="mode-hint" data-test="ai-config-mode-hint">
          <template v-if="isGlobalMode">
            继承全局配置：阶段、预检规则、定时与默认值均只读并跟随全局配置；仅项目总开关与代码仓库映射（地址 / GitLab 标识 / 预览模板）可编辑保存。
          </template>
          <template v-else>
            项目自定义：项目单独维护阶段、预检规则、定时与默认值；切换回继承全局配置时会保留代码仓库映射。
          </template>
        </div>
      </div>

      <div v-if="isGlobalMode" class="global-inherited" data-test="ai-global-inherited-hint">
        <span class="global-inherited__badge">{{ AI_CONFIG_MODE_LABELS.GLOBAL }}</span>
        <span>
          当前展示全局配置（只读）；项目总开关与代码仓库映射仍由本项目保存。切换为项目自定义时将从项目自定义配置恢复，而非复制当前全局值。
        </span>
      </div>
      <div v-if="isGlobalMode && globalConfigLoading" class="global-state" data-test="ai-global-config-loading">
        正在加载全局配置…
      </div>
      <div v-if="isGlobalMode && globalConfigError" class="inline-alert" data-test="ai-global-config-error">
        <el-alert type="warning" show-icon :closable="false" :title="globalConfigError" />
        <el-button size="small" data-test="ai-global-config-retry" @click="retryGlobalConfig">
          重试加载全局配置
        </el-button>
      </div>

      <!-- 基础策略 -->
      <section class="config-section" data-test="ai-config-basic-section">
        <h3 class="config-section__title">基础策略</h3>
        <div class="switch-row">
          <div>
            <div class="field-label">启用 AI 自动化</div>
            <div class="field-hint">
              项目总开关，默认关闭；关闭后所有需求与项目配置均不可触发 AI 任务。
            </div>
          </div>
          <el-switch
            v-model="form.enabled"
            :disabled="isArchived"
            data-test="ai-enabled-switch"
          />
        </div>

        <div class="field-block">
          <div class="field-label">默认开启阶段</div>
          <div class="field-hint">
            未启用的阶段在流程中会停在当前阶段并等待人工处理；AI 开发流程固定为开发 → 测试 → 验收，发布统一交由项目「发布」台编排。
          </div>
          <el-checkbox-group
            v-model="form.stages"
            class="choice-grid"
            :disabled="policyReadonly"
            data-test="ai-stages-group"
          >
            <el-checkbox
              v-for="stage in AI_DEV_STAGE_ORDER"
              :key="stage"
              :value="stage"
              :disabled="policyReadonly"
              data-test="ai-stage-checkbox"
            >
              <span class="choice-title">{{ AI_STAGE_LABELS[stage] }}</span>
              <span class="choice-desc">{{ AI_STAGE_DESCRIPTIONS[stage] }}</span>
            </el-checkbox>
          </el-checkbox-group>
        </div>

        <div class="switch-row">
          <div>
            <div class="field-label">自动推进阶段</div>
            <div class="field-hint">
              阶段成功后自动创建下一阶段任务；关闭后每个阶段都需要人工分阶段触发。
            </div>
          </div>
          <el-switch
            v-model="form.autoAdvance"
            :disabled="policyReadonly"
            data-test="ai-auto-advance-switch"
          />
        </div>

        <div class="switch-row" data-test="ai-release-policy-migration">
          <div>
            <div class="field-label">发布审批与门禁已迁移</div>
            <div class="field-hint">
              联合迭代发布的审批冻结、风险路径与串行队列漂移策略已统一收口至「发布策略」页签配置。
            </div>
          </div>
          <el-button
            size="small"
            plain
            data-test="ai-go-release-policy"
            @click="goToReleasePolicyTab"
          >
            前往发布策略
          </el-button>
        </div>

        <div class="number-grid">
          <label class="field-block">
            <span class="field-label">最大并发数</span>
            <el-input-number
              v-model="form.maxConcurrency"
              :min="1"
              :max="50"
              :step="1"
              :disabled="policyReadonly"
              controls-position="right"
              data-test="ai-max-concurrency"
            />
            <span class="field-hint" data-test="ai-max-concurrency-hint">
              本项目同时运行的 AI 任务上限（1–50），默认 1；单节点并发上限请在「Agent 池」各节点配置中调整（1–10），全平台总并发上限由「全局最大并发数」控制。
            </span>
          </label>
          <label class="field-block">
            <span class="field-label">单阶段超时（秒）</span>
            <el-input-number
              v-model="form.stageTimeoutSeconds"
              :min="60"
              :max="86400"
              :step="60"
              :disabled="policyReadonly"
              controls-position="right"
              data-test="ai-stage-timeout"
            />
            <span class="field-hint">默认 7200 秒（2 小时），范围 60–86400。</span>
          </label>
          <label class="field-block">
            <span class="field-label">最大重试次数</span>
            <el-input-number
              v-model="form.maxRetries"
              :min="0"
              :max="10"
              :step="1"
              :disabled="policyReadonly"
              controls-position="right"
              data-test="ai-max-retries"
            />
            <span class="field-hint">阶段失败后的自动重试次数（0–10），默认 2。</span>
          </label>
        </div>
      </section>

      <!-- 预检规则 -->
      <section class="config-section" data-test="ai-precheck-rules-section">
        <h3 class="config-section__title">安全预检规则</h3>

        <div class="field-block">
          <div class="field-label">允许的工作项类型</div>
          <div class="field-hint">仅需求与 BUG 支持 AI 自动化，任务（TASK）始终不支持。</div>
          <el-checkbox-group
            v-model="form.precheckRules.allowedTypes"
            class="choice-grid choice-grid--compact"
            :disabled="policyReadonly"
            data-test="ai-allowed-types-group"
          >
            <el-checkbox
              v-for="item in PROJECT_AI_ALLOWED_TYPES"
              :key="item.value"
              :value="item.value"
              :disabled="policyReadonly"
            >
              {{ item.label }}
            </el-checkbox>
          </el-checkbox-group>
        </div>

        <div class="number-grid">
          <label class="field-block">
            <span class="field-label">预估工时阈值（小时）</span>
            <el-input-number
              v-model="form.precheckRules.estimateThresholdHours"
              :min="0"
              :max="10000"
              :step="1"
              :disabled="policyReadonly"
              controls-position="right"
              data-test="ai-estimate-threshold"
            />
            <span class="field-hint">超过阈值的大需求会被预检阻断（0–10000），默认 16。</span>
          </label>
          <label class="field-block">
            <span class="field-label">子项数阈值</span>
            <el-input-number
              v-model="form.precheckRules.childThreshold"
              :min="0"
              :max="1000"
              :step="1"
              :disabled="policyReadonly"
              controls-position="right"
              data-test="ai-child-threshold"
            />
            <span class="field-hint">子项数超过阈值的需求会被预检阻断（0–1000），默认 5。</span>
          </label>
        </div>

        <div class="field-block">
          <div class="field-label">高风险关键词</div>
          <div class="field-hint">
            需求标题 / 描述命中任意关键词时预检阻断；最多 200 个，单个不超过 100 字。
          </div>
          <div class="keyword-tags" data-test="ai-keyword-tags">
            <el-tag
              v-for="keyword in form.precheckRules.highRiskKeywords"
              :key="keyword"
              :closable="!policyReadonly"
              :disable-transitions="true"
              data-test="ai-keyword-tag"
              @close="removeKeyword(keyword)"
            >
              {{ keyword }}
            </el-tag>
            <span v-if="form.precheckRules.highRiskKeywords.length === 0" class="field-hint">
              暂无高风险关键词
            </span>
          </div>
          <div class="keyword-add">
            <el-input
              v-model="keywordDraft"
              placeholder="输入高风险关键词，回车或点击添加"
              maxlength="100"
              :disabled="policyReadonly"
              data-test="ai-keyword-input"
              @keyup.enter="addKeyword"
              @update:model-value="onKeywordInput"
            />
            <el-button
              size="small"
              :disabled="policyReadonly || !keywordDraft.trim()"
              data-test="ai-keyword-add"
              @click="addKeyword"
            >
              添加关键词
            </el-button>
          </div>
          <div v-if="keywordError" class="field-error" data-test="ai-keyword-error">
            {{ keywordError }}
          </div>
        </div>

        <div class="field-block">
          <div class="field-label">允许的改动类别</div>
          <div class="field-hint">
            触发 AI 流程时必须选择改动类别；仅允许列表中的低风险类别。
          </div>
          <el-checkbox-group
            v-model="form.precheckRules.allowedChangeCategories"
            class="choice-grid"
            :disabled="policyReadonly"
            data-test="ai-categories-group"
          >
            <el-checkbox
              v-for="category in AI_CHANGE_CATEGORIES"
              :key="category.value"
              :value="category.value"
              :disabled="policyReadonly"
            >
              <span class="choice-title">{{ category.label }}</span>
              <span class="choice-desc">{{ category.description }}</span>
            </el-checkbox>
          </el-checkbox-group>
        </div>

        <div class="field-hint" data-test="ai-workspace-priority-hint">
          仓库映射优先级：在「项目设置 → 项目工作空间」中配置的非空代码仓库地址、GitLab 项目标识与预览地址模板会覆盖此处的旧仓库映射；两处请保持仓库信息一致，代码仓库地址与 GitLab 项目标识仍需成对填写。
        </div>

        <div class="repo-grid">
          <label class="field-block">
            <span class="field-label">代码仓库地址</span>
            <el-input
              v-model="form.precheckRules.repositoryUrl"
              placeholder="https://git.example.com/team/repo.git"
              maxlength="500"
              :disabled="isArchived"
              data-test="ai-repository-url"
            />
            <span class="field-hint">预检要求仓库地址、GitLab 项目标识与预览模板均已配置。</span>
          </label>
          <label class="field-block">
            <span class="field-label">GitLab 项目标识</span>
            <el-input
              v-model="form.precheckRules.gitlabProjectId"
              placeholder="group/project"
              maxlength="500"
              :disabled="isArchived"
              data-test="ai-gitlab-project-id"
            />
          </label>
          <label class="field-block">
            <span class="field-label">预览地址模板</span>
            <el-input
              v-model="form.precheckRules.previewUrlTemplate"
              placeholder="https://preview.example.com/{itemKey}"
              maxlength="500"
              :disabled="isArchived"
              data-test="ai-preview-url-template"
            />
          </label>
        </div>
      </section>

      <!-- 定时触发与默认值 -->
      <section class="config-section" data-test="ai-config-schedule-section">
        <h3 class="config-section__title">定时触发与默认值</h3>
        <div class="switch-row">
          <div>
            <div class="field-label">启用项目定时触发</div>
            <div class="field-hint">
              默认关闭；开启后按 6 段 Cron 表达式（时区 Asia/Shanghai）自动触发已启用阶段。
              <template v-if="isGlobalMode">当前继承全局配置，改为项目自定义后可单独调整。</template>
            </div>
          </div>
          <el-switch
            v-model="form.cronEnabled"
            :disabled="policyReadonly"
            data-test="ai-cron-enabled-switch"
          />
        </div>

        <label class="field-block">
          <span class="field-label">定时表达式</span>
          <el-input
            v-model="form.cronExpression"
            placeholder="0 0 2 * * *"
            maxlength="100"
            :disabled="policyReadonly"
            data-test="ai-cron-expression"
          />
          <span class="field-hint">{{ AI_CRON_FIELD_HINT }}；默认 0 0 2 * * *（每天 02:00）。</span>
          <span
            v-if="cronPreviewText"
            class="field-hint"
            :class="{ 'field-error': Boolean(aiCronValidationError(form.cronExpression)) }"
            data-test="ai-cron-preview"
          >
            {{ cronPreviewText }}
          </span>
          <span class="field-hint">
            示例：
            <template v-for="(example, index) in AI_CRON_EXAMPLES" :key="example.expression">
              <code>{{ example.expression }}</code>（{{ example.description }}）<template v-if="index < AI_CRON_EXAMPLES.length - 1">；</template>
            </template>
          </span>
        </label>

        <div class="number-grid">
          <div class="field-block">
            <span class="field-label">默认启动阶段</span>
            <el-select
              v-model="form.defaultStage"
              class="full-width"
              filterable
              clearable
              value-on-clear=""
              placeholder="不指定（使用首个启用阶段）"
              no-match-text="无匹配项"
              :disabled="policyReadonly"
              data-test="ai-default-stage"
            >
              <el-option
                v-for="option in enabledStageOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
            <span class="field-hint">仅可选择已启用的阶段；默认启动阶段必须属于已启用阶段。</span>
          </div>
          <div class="field-block">
            <span class="field-label">默认改动类别</span>
            <el-select
              v-model="form.defaultChangeCategory"
              class="full-width"
              filterable
              clearable
              value-on-clear=""
              placeholder="不指定（触发时手动选择）"
              no-match-text="无匹配项"
              :disabled="policyReadonly"
              data-test="ai-default-change-category"
            >
              <el-option
                v-for="option in allowedCategoryOptions"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
            <span class="field-hint">仅可选择允许的改动类别；默认改动类别必须属于允许列表。</span>
          </div>
        </div>
      </section>

      <!-- 执行器状态 -->
      <section class="config-section" data-test="ai-executor-section">
        <h3 class="config-section__title">执行器状态（只读）</h3>
        <div v-if="executorNodes.length === 0" class="empty-text" data-test="ai-executor-empty">
          暂无执行器节点：请确认执行器已启动并上报心跳。
        </div>
        <div v-else class="executor-list">
          <div
            v-for="node in executorNodes"
            :key="node.id"
            class="executor-row"
            data-test="ai-executor-node"
          >
            <div class="executor-row__main">
              <span class="executor-row__name">{{ node.name || node.id }}</span>
              <el-tag :type="node.online ? 'success' : 'info'" size="small">
                {{ executorStatusLabel(node) }}
              </el-tag>
              <span class="executor-row__status">{{ node.status || '—' }}</span>
            </div>
            <div class="executor-row__meta">
              <span>最近心跳：{{ formatAiDateTime(node.lastHeartbeatAt) }}</span>
              <span>当前任务数：{{ node.activeJobs }}</span>
              <span>能力：{{ executorCapabilities(node) }}</span>
            </div>
          </div>
        </div>
      </section>

      <!-- 最近配置变更 -->
      <section class="config-section" data-test="ai-config-changes-section">
        <h3 class="config-section__title">最近配置变更</h3>
        <div v-if="recentChanges.length === 0" class="empty-text" data-test="ai-config-changes-empty">
          暂无配置变更记录。
        </div>
        <ul v-else class="change-list">
          <li
            v-for="change in recentChanges"
            :key="change.id"
            class="change-row"
            data-test="ai-config-change"
          >
            <span class="change-row__message">{{ changeMessage(change) }}</span>
            <span class="change-row__time">{{ formatAiDateTime(change.createdAt) }}</span>
          </li>
        </ul>
      </section>
    </div>
  </section>
</template>

<style scoped>
.ai-config-panel {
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
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.panel__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.panel__body {
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.state-block {
  padding: 24px 18px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 12px;
}

.inline-alert {
  display: flex;
  align-items: center;
  gap: 10px;
}

.inline-alert :deep(.el-alert) {
  flex: 1;
}

.config-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 18px;
  padding: 9px 12px;
  border-radius: var(--r-md);
  background: var(--n-50);
  color: var(--n-500);
  font-size: 11.5px;
}

.mode-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: 10px 18px;
  padding: 12px 14px;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  background: var(--n-0);
}

.mode-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
  flex: none;
}

.mode-select {
  width: 190px;
}

.full-width {
  width: 100%;
}

.mode-hint {
  flex: 1;
  min-width: 220px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.global-inherited {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 12px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--brand-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-200);
  border-radius: var(--r-md);
}

.global-inherited__badge {
  flex: none;
  padding: 1px 7px;
  font-size: 11px;
  font-weight: 600;
  color: var(--n-0);
  background: var(--brand-500);
  border-radius: 999px;
}

.global-state {
  padding: 8px 10px;
  font-size: 11.5px;
  color: var(--n-500);
  background: var(--n-50);
  border: 1px dashed var(--n-200);
  border-radius: var(--r-sm);
}

.config-section {
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.config-section__title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.switch-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 18px;
  padding: 10px 0;
  border-bottom: 1px dashed var(--n-100);
}

.switch-row:last-child {
  border-bottom: none;
}

.field-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.field-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--n-700);
}

.field-hint {
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.field-error {
  font-size: 11.5px;
  color: var(--el-color-danger);
}

.choice-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 8px;
}

.choice-grid--compact {
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
}

.choice-title {
  display: block;
  font-size: 12px;
  color: var(--n-700);
}

.choice-desc {
  display: block;
  margin-top: 2px;
  font-size: 11px;
  line-height: 16px;
  color: var(--n-500);
}

.number-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(190px, 1fr));
  gap: 14px;
}

.repo-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(230px, 1fr));
  gap: 14px;
}

.keyword-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.keyword-add {
  display: flex;
  align-items: center;
  gap: 8px;
}

.keyword-add :deep(.el-input) {
  max-width: 360px;
}

.executor-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.executor-row {
  border: 1px solid var(--n-100);
  border-radius: var(--r-sm);
  padding: 10px 12px;
}

.executor-row__main {
  display: flex;
  align-items: center;
  gap: 8px;
}

.executor-row__name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.executor-row__status {
  font-size: 11px;
  color: var(--n-500);
}

.executor-row__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
  margin-top: 5px;
  font-size: 11.5px;
  color: var(--n-500);
}

.change-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.change-row {
  display: flex;
  justify-content: space-between;
  gap: 14px;
  font-size: 12px;
  color: var(--n-700);
}

.change-row__time {
  flex-shrink: 0;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.empty-text {
  font-size: 12px;
  color: var(--n-500);
}

.mb-4 {
  margin-bottom: 4px;
}

@media (max-width: 720px) {
  .panel__head {
    flex-direction: column;
  }

  .change-row {
    flex-direction: column;
    gap: 2px;
  }
}
</style>
