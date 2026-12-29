<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import {
  AI_CHANGE_CATEGORIES,
  AI_DEV_STAGE_ORDER,
  AI_STAGE_LABELS,
  AI_STAGE_ORDER,
  updateGlobalAiConfig,
  type AiGlobalConfig,
} from '@/api/ai'
import {
  AI_CRON_EXAMPLES,
  AI_CRON_FIELD_HINT,
  aiCronValidationError,
  describeAiCron,
} from '@/features/ai/aiCron'
import {
  configConflictMessage,
  formatAiDateTime,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import {
  emptyGlobalAiConfigForm,
  formFromGlobalConfig,
  globalConfigPayload,
  validateGlobalAiConfigForm,
  type GlobalAiConfigForm,
} from '@/features/ai/globalAiConfigForm'
import {
  addHighRiskKeyword,
  PROJECT_AI_ALLOWED_TYPES,
} from '@/features/ai/projectAiConfigForm'

/**
 * 全局 AI 自动化配置（STEADTRACK-34 / STEADTRACK-59 v3.0）：
 * - 顶部 4 格汇总条 + 左侧分组切换导航（基础策略 / 安全预检 / 定时与默认值）+ 右侧视图面板；
 * - 改动检测：未保存变更时底部浮现保存栏，保留 If-Match 乐观锁与全部既有 data-test；
 * - 7010 冲突保留表单并提示刷新；7001 静默降级为未启用占位。
 */
const props = defineProps<{
  config: AiGlobalConfig | null
  loading: boolean
  loadError: string
  featureDisabled: boolean
}>()

const emit = defineEmits<{
  (e: 'retry'): void
  (e: 'saved', value: AiGlobalConfig): void
}>()

const form = reactive<GlobalAiConfigForm>(emptyGlobalAiConfigForm())
const formError = ref('')
const conflictMessage = ref('')
const keywordDraft = ref('')
const keywordError = ref('')
const featureDisabledBySave = ref(false)
const activeAnchor = ref('global-base')

const GLOBAL_ANCHORS = [
  { id: 'global-base', label: '基础策略' },
  { id: 'global-safe', label: '安全预检' },
  { id: 'global-cron', label: '定时与默认值' },
] as const

const featureDisabled = computed(
  () =>
    props.featureDisabled ||
    featureDisabledBySave.value ||
    props.config?.featureEnabled === false,
)
const editable = computed(() => Boolean(props.config?.editable) && !featureDisabled.value)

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

const inheritCount = computed(
  () => (props.config?.projectCronSettings ?? []).filter((item) => item.configMode === 'GLOBAL').length,
)
const customCount = computed(
  () => (props.config?.projectCronSettings ?? []).filter((item) => item.configMode === 'CUSTOM').length,
)

function applyConfigToForm(value: AiGlobalConfig): void {
  const next = formFromGlobalConfig(value)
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

watch(
  () => props.config,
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

const isDirty = computed(() => {
  if (!editable.value || !props.config) {
    return false
  }
  const currentPayload = globalConfigPayload(form)
  const basePayload = globalConfigPayload(formFromGlobalConfig(props.config))
  return JSON.stringify(currentPayload) !== JSON.stringify(basePayload)
})

const saveMutation = useMutation({
  mutationFn: (variables: { version: string; payload: ReturnType<typeof globalConfigPayload> }) =>
    updateGlobalAiConfig(variables.version, variables.payload),
  onSuccess: (saved) => {
    applyConfigToForm(saved)
    featureDisabledBySave.value = false
    formError.value = ''
    conflictMessage.value = ''
    ElMessage.success('全局 AI 自动化配置已保存')
    emit('saved', saved)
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
    formError.value = resolveAiErrorMessage(error, '保存全局 AI 自动化配置失败，请稍后重试')
  },
})

const isSaving = computed(() => saveMutation.isPending.value)
const saveDisabled = computed(() => !editable.value || isSaving.value || !props.config)

function saveConfig(): void {
  const current = props.config
  if (!current || !editable.value || isSaving.value) {
    return
  }
  const validation = validateGlobalAiConfigForm(form)
  if (validation) {
    formError.value = validation
    return
  }
  formError.value = ''
  conflictMessage.value = ''
  saveMutation.mutate({ version: current.version, payload: globalConfigPayload(form) })
}

function discardChanges(): void {
  if (!props.config || isSaving.value) {
    return
  }
  applyConfigToForm(props.config)
  formError.value = ''
  conflictMessage.value = ''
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
  if (!editable.value) {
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

function refresh(): void {
  formError.value = ''
  conflictMessage.value = ''
  featureDisabledBySave.value = false
  emit('retry')
}

function cronErrorText(): string {
  return aiCronValidationError(form.cronExpression)
}

function selectSection(id: string): void {
  activeAnchor.value = id
}
</script>

<template>
  <section class="ai-global-panel" data-test="ai-global-panel">
    <header class="panel__head">
      <div>
        <div class="panel__title">全局 AI 配置</div>
        <div class="panel__sub">
          所有项目默认继承此配置；登录用户可查看，仅系统管理员可编辑保存（If-Match 乐观锁）。
        </div>
      </div>
      <div class="panel__actions">
        <el-button
          size="small"
          :disabled="loading || isSaving"
          data-test="ai-global-reload"
          @click="refresh"
        >
          刷新
        </el-button>
        <el-button
          size="small"
          type="primary"
          :disabled="saveDisabled"
          :loading="isSaving"
          :title="!editable ? '仅系统管理员可编辑全局配置' : undefined"
          data-test="ai-global-save"
          @click="saveConfig"
        >
          保存全局配置
        </el-button>
      </div>
    </header>

    <div v-if="loading" class="state-block" data-test="ai-global-loading">
      <el-skeleton :rows="5" animated />
    </div>

    <div
      v-else-if="featureDisabled"
      class="state-block feature-disabled"
      data-test="ai-global-feature-disabled"
    >
      <el-alert
        type="info"
        show-icon
        :closable="false"
        title="AI 自动化功能未启用"
        description="后端功能开关 STEADTRACK_AI_ENABLED 当前为关闭状态（默认关闭）。如需启用，请联系管理员配置环境变量并重启服务。"
      />
    </div>

    <div v-else-if="loadError" class="state-block" data-test="ai-global-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="ai-global-retry" @click="refresh">重新加载</el-button>
    </div>

    <div v-else-if="config" class="panel__body">
      <div v-if="!config.editable" class="readonly-hint" data-test="ai-global-readonly">
        当前账号仅可查看全局配置；仅系统管理员可以修改并保存。
      </div>

      <div v-if="conflictMessage" class="inline-alert" data-test="ai-global-conflict">
        <el-alert type="warning" show-icon :closable="false" :title="conflictMessage" />
        <el-button
          size="small"
          type="warning"
          plain
          data-test="ai-global-refresh"
          @click="refresh"
        >
          刷新配置
        </el-button>
      </div>

      <el-alert
        v-if="formError"
        type="error"
        show-icon
        :closable="false"
        :title="formError"
        data-test="ai-global-error"
      />

      <!-- 顶部 4 格汇总条 -->
      <div class="sumstrip">
        <div class="sumstrip__item">
          <small>继承全局的项目</small>
          <b>{{ inheritCount }} 个</b>
        </div>
        <div class="sumstrip__item">
          <small>自定义覆盖的项目</small>
          <b>{{ customCount }} 个</b>
        </div>
        <div class="sumstrip__item">
          <small>高风险拦截词</small>
          <b>{{ form.precheckRules.highRiskKeywords.length }} 个</b>
        </div>
        <div class="sumstrip__item">
          <small>发布编排模式</small>
          <b class="is-ok">联合迭代发布</b>
        </div>
      </div>

      <div class="config-meta">
        <span>当前版本：{{ config.version }}</span>
        <span>最近保存：{{ config.updatedByName || '—' }} · {{ formatAiDateTime(config.updatedAt) }}</span>
        <span>已启用阶段：{{ enabledStageOptions.map((item) => item.label).join('、') || '未启用任何阶段' }}</span>
      </div>

      <!-- 左侧分组切换导航 + 右侧视图面板 -->
      <div class="set-layout">
        <nav class="set-nav" role="tablist" aria-label="全局配置分组导航">
          <button
            v-for="item in GLOBAL_ANCHORS"
            :key="item.id"
            type="button"
            role="tab"
            :aria-selected="activeAnchor === item.id"
            :aria-controls="item.id"
            :data-test="`ai-global-nav-${item.id}`"
            :class="{ 'is-active': activeAnchor === item.id }"
            @click="selectSection(item.id)"
          >
            {{ item.label }}
          </button>
        </nav>

        <div class="set-content">
          <!-- 基础策略 -->
          <section
            v-show="activeAnchor === 'global-base'"
            id="global-base"
            class="set-sec"
            role="tabpanel"
            data-test="ai-global-basic-section"
          >
            <h3>基础策略</h3>
            <p>未自定义项目配置时的默认继承基线。</p>
            <div class="set-card">
              <div class="set-row set-row--stack">
                <div>
                  <div class="set-row__ti">默认开启阶段</div>
                  <div class="set-row__de">
                    继承全局配置的项目默认启用这些阶段；AI 开发流程固定为开发 → 测试 → 验收，发布统一交由项目「发布」台编排。
                  </div>
                </div>
                <el-checkbox-group
                  v-model="form.stages"
                  class="choice-grid"
                  :disabled="!editable"
                  data-test="ai-global-stages-group"
                >
                  <el-checkbox
                    v-for="stage in AI_DEV_STAGE_ORDER"
                    :key="stage"
                    :value="stage"
                    :disabled="!editable"
                    data-test="ai-global-stage-checkbox"
                  >
                    <span class="choice-title">{{ AI_STAGE_LABELS[stage] }}</span>
                  </el-checkbox>
                </el-checkbox-group>
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">自动推进阶段</div>
                  <div class="set-row__de">
                    阶段成功后自动创建下一阶段任务；关闭后每个阶段都需要人工分阶段触发。
                  </div>
                </div>
                <el-switch
                  v-model="form.autoAdvance"
                  :disabled="!editable"
                  data-test="ai-global-auto-advance"
                />
              </div>

              <div class="set-row" data-test="ai-global-release-policy-migration">
                <div>
                  <div class="set-row__ti">发布审批与门禁</div>
                  <div class="set-row__de">
                    原单任务「发布前人工确认」开关已停用；请在各项目「项目设置 → 发布策略」中统一配置联合迭代发布审批、风险路径与队列漂移策略。
                  </div>
                </div>
                <el-tag size="small" type="info" effect="plain">按项目发布策略管理</el-tag>
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">最大并发数</div>
                  <div class="set-row__de" data-test="ai-global-max-concurrency-hint">
                    默认项目级最大并发任务数（1–50），供继承全局配置的项目使用；单节点并发上限请在「Agent 池」各节点配置中调整（1–10），全平台总并发上限由「全局最大并发数」控制。
                  </div>
                </div>
                <el-input-number
                  v-model="form.maxConcurrency"
                  :min="1"
                  :max="50"
                  :step="1"
                  :disabled="!editable"
                  controls-position="right"
                  data-test="ai-global-max-concurrency"
                />
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">单阶段超时（秒）</div>
                  <div class="set-row__de">范围 60–86400，默认 7200 秒（2 小时）。</div>
                </div>
                <el-input-number
                  v-model="form.stageTimeoutSeconds"
                  :min="60"
                  :max="86400"
                  :step="60"
                  :disabled="!editable"
                  controls-position="right"
                  data-test="ai-global-stage-timeout"
                />
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">最大重试次数</div>
                  <div class="set-row__de">阶段失败后的自动重试次数（0–10）。</div>
                </div>
                <el-input-number
                  v-model="form.maxRetries"
                  :min="0"
                  :max="10"
                  :step="1"
                  :disabled="!editable"
                  controls-position="right"
                  data-test="ai-global-max-retries"
                />
              </div>
            </div>
          </section>

          <!-- 安全预检 -->
          <section
            v-show="activeAnchor === 'global-safe'"
            id="global-safe"
            class="set-sec"
            role="tabpanel"
            data-test="ai-global-precheck-section"
          >
            <h3>安全预检规则</h3>
            <p>命中阻断规则的工作项将拦截自动执行，保障变更边界可控。</p>
            <div class="set-card">
              <div class="set-row set-row--stack">
                <div>
                  <div class="set-row__ti">允许的工作项类型</div>
                  <div class="set-row__de">仅需求与 BUG 支持 AI 自动化，任务（TASK）始终不支持。</div>
                </div>
                <el-checkbox-group
                  v-model="form.precheckRules.allowedTypes"
                  class="choice-grid choice-grid--compact"
                  :disabled="!editable"
                  data-test="ai-global-allowed-types-group"
                >
                  <el-checkbox
                    v-for="item in PROJECT_AI_ALLOWED_TYPES"
                    :key="item.value"
                    :value="item.value"
                    :disabled="!editable"
                  >
                    {{ item.label }}
                  </el-checkbox>
                </el-checkbox-group>
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">预估工时阈值（小时）</div>
                  <div class="set-row__de">超过阈值的大需求会被预检阻断（0–10000）。</div>
                </div>
                <el-input-number
                  v-model="form.precheckRules.estimateThresholdHours"
                  :min="0"
                  :max="10000"
                  :step="1"
                  :disabled="!editable"
                  controls-position="right"
                  data-test="ai-global-estimate-threshold"
                />
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">子项数阈值</div>
                  <div class="set-row__de">子项数超过阈值的需求会被预检阻断（0–1000）。</div>
                </div>
                <el-input-number
                  v-model="form.precheckRules.childThreshold"
                  :min="0"
                  :max="1000"
                  :step="1"
                  :disabled="!editable"
                  controls-position="right"
                  data-test="ai-global-child-threshold"
                />
              </div>

              <div class="set-row set-row--stack">
                <div>
                  <div class="set-row__ti">高风险关键词</div>
                  <div class="set-row__de">命中任意关键词时预检阻断；最多 200 个，单个不超过 100 字。</div>
                </div>
                <div class="kw-box">
                  <div class="keyword-tags" data-test="ai-global-keyword-tags">
                    <el-tag
                      v-for="keyword in form.precheckRules.highRiskKeywords"
                      :key="keyword"
                      :closable="editable"
                      :disable-transitions="true"
                      data-test="ai-global-keyword-tag"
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
                      :disabled="!editable"
                      data-test="ai-global-keyword-input"
                      @keyup.enter="addKeyword"
                      @update:model-value="onKeywordInput"
                    />
                    <el-button
                      size="small"
                      :disabled="!editable || !keywordDraft.trim()"
                      data-test="ai-global-keyword-add"
                      @click="addKeyword"
                    >
                      添加关键词
                    </el-button>
                  </div>
                  <div v-if="keywordError" class="field-error" data-test="ai-global-keyword-error">
                    {{ keywordError }}
                  </div>
                </div>
              </div>

              <div class="set-row set-row--stack">
                <div>
                  <div class="set-row__ti">允许的改动类别</div>
                  <div class="set-row__de">触发 AI 流程时必须选择改动类别；仅允许列表中的低风险类别。</div>
                </div>
                <el-checkbox-group
                  v-model="form.precheckRules.allowedChangeCategories"
                  class="choice-grid"
                  :disabled="!editable"
                  data-test="ai-global-categories-group"
                >
                  <el-checkbox
                    v-for="category in AI_CHANGE_CATEGORIES"
                    :key="category.value"
                    :value="category.value"
                    :disabled="!editable"
                  >
                    <span class="choice-title">{{ category.label }}</span>
                    <span class="choice-desc">{{ category.description }}</span>
                  </el-checkbox>
                </el-checkbox-group>
              </div>
            </div>
          </section>

          <!-- 定时与默认值 -->
          <section
            v-show="activeAnchor === 'global-cron'"
            id="global-cron"
            class="set-sec"
            role="tabpanel"
            data-test="ai-global-schedule-section"
          >
            <h3>定时触发与默认值</h3>
            <p>仅在项目开启定时且配置模式为「继承全局」时生效。</p>
            <div class="set-card">
              <div class="set-row">
                <div>
                  <div class="set-row__ti">启用全局定时触发</div>
                  <div class="set-row__de">
                    默认关闭。开启后，继承全局配置且启用定时触发的项目按表达式自动触发。
                  </div>
                </div>
                <el-switch
                  v-model="form.cronEnabled"
                  :disabled="!editable"
                  data-test="ai-global-cron-enabled"
                />
              </div>

              <div class="set-row set-row--stack">
                <div>
                  <div class="set-row__ti">定时表达式</div>
                  <div class="set-row__de">{{ AI_CRON_FIELD_HINT }}；默认 0 0 2 * * *（每天 02:00）。</div>
                </div>
                <div class="cron-edit-box">
                  <el-input
                    v-model="form.cronExpression"
                    placeholder="0 0 2 * * *"
                    maxlength="100"
                    :disabled="!editable"
                    data-test="ai-global-cron-expression"
                  />
                  <span class="field-hint" data-test="ai-global-cron-preview">
                    {{ cronErrorText() || `当前描述：${describeAiCron(form.cronExpression)}` }}
                  </span>
                  <span class="field-hint">
                    示例：
                    <template v-for="(example, index) in AI_CRON_EXAMPLES" :key="example.expression">
                      <code>{{ example.expression }}</code>（{{ example.description }}）<template
                        v-if="index < AI_CRON_EXAMPLES.length - 1"
                      >；</template>
                    </template>
                  </span>
                </div>
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">默认启动阶段</div>
                  <div class="set-row__de">仅可选择已启用的阶段；未指定时使用首个启用阶段。</div>
                </div>
                <el-select
                  v-model="form.defaultStage"
                  style="width: 210px"
                  filterable
                  clearable
                  value-on-clear=""
                  placeholder="不指定"
                  no-match-text="无匹配项"
                  :disabled="!editable"
                  data-test="ai-global-default-stage"
                >
                  <el-option
                    v-for="option in enabledStageOptions"
                    :key="option.value"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-select>
              </div>

              <div class="set-row">
                <div>
                  <div class="set-row__ti">默认改动类别</div>
                  <div class="set-row__de">仅可选择允许的改动类别；未指定时触发时手动选择。</div>
                </div>
                <el-select
                  v-model="form.defaultChangeCategory"
                  style="width: 210px"
                  filterable
                  clearable
                  value-on-clear=""
                  placeholder="不指定"
                  no-match-text="无匹配项"
                  :disabled="!editable"
                  data-test="ai-global-default-change-category"
                >
                  <el-option
                    v-for="option in allowedCategoryOptions"
                    :key="option.value"
                    :label="option.label"
                    :value="option.value"
                  />
                </el-select>
              </div>
            </div>
          </section>
        </div>
      </div>

      <!-- 浮动保存栏 -->
      <div v-if="isDirty" class="savebar" role="status" data-test="ai-global-savebar">
        <span>全局配置有未保存的更改</span>
        <div class="savebar__actions">
          <button
            type="button"
            class="savebar__ghost"
            :disabled="isSaving"
            @click="discardChanges"
          >
            放弃
          </button>
          <button type="button" class="savebar__pri" :disabled="saveDisabled" @click="saveConfig">
            {{ isSaving ? '保存中…' : '保存修改' }}
          </button>
        </div>
      </div>
    </div>

    <div v-else class="state-block" data-test="ai-global-empty">
      <div class="empty-text">暂无全局配置数据</div>
    </div>
  </section>
</template>

<style scoped>
.ai-global-panel {
  background: var(--v3-surface);
  border-radius: var(--v3-r-card);
  box-shadow: 0 0 0 1px var(--v3-line);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 18px 20px;
  border-bottom: 1px solid var(--v3-line);
}

.panel__title {
  font-size: 15px;
  font-weight: 650;
  color: var(--v3-ink);
}

.panel__sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-3);
}

.panel__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.panel__body {
  padding: 18px 20px 28px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.state-block {
  padding: 28px 20px;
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

.readonly-hint {
  padding: 9px 12px;
  font-size: 12px;
  color: var(--v3-ink-2);
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-btn);
}

.sumstrip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

.sumstrip__item {
  padding: 13px 16px;
  border-radius: 14px;
  background: var(--v3-surface-2);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.sumstrip__item small {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.sumstrip__item b {
  display: block;
  margin-top: 4px;
  font-size: 19px;
  letter-spacing: -0.02em;
  color: var(--v3-ink);
}

.sumstrip__item b.is-ok {
  color: var(--v3-ok);
}

.sumstrip__item b.is-warn {
  color: var(--v3-warn);
}

.config-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 18px;
  padding: 9px 14px;
  border-radius: 12px;
  background: var(--v3-surface-2);
  color: var(--v3-ink-3);
  font-size: 12px;
}

.set-layout {
  display: grid;
  grid-template-columns: 176px minmax(0, 1fr);
  gap: 28px;
  align-items: start;
}

.set-nav {
  position: sticky;
  top: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.set-nav button {
  text-align: left;
  border: 0;
  background: transparent;
  padding: 9px 12px;
  border-radius: 10px;
  color: var(--v3-ink-2);
  font-size: 13px;
  font-weight: 560;
  cursor: pointer;
}

.set-nav button:hover {
  background: rgba(var(--v3-rgb), 0.05);
  color: var(--v3-ink);
}

.set-nav button.is-active {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.set-content {
  min-width: 0;
  min-height: 240px;
  display: flex;
  flex-direction: column;
  gap: 24px;
}

.set-sec {
  display: flex;
  flex-direction: column;
  gap: 10px;
  scroll-margin-top: 12px;
}

.set-sec > h3 {
  font-size: 15.5px;
  font-weight: 650;
  color: var(--v3-ink);
}

.set-sec > p {
  font-size: 12.5px;
  color: var(--v3-ink-3);
  margin-top: -6px;
}

.set-card {
  padding: 2px 20px;
  border-radius: var(--v3-r-card);
  background: var(--v3-surface);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.set-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 24px;
  align-items: center;
  padding: 16px 0;
}

.set-row--stack {
  grid-template-columns: 1fr;
  gap: 10px;
}

.set-row + .set-row {
  box-shadow: 0 -1px 0 var(--v3-line);
}

.set-row__ti {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--v3-ink);
}

.set-row__de {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
  max-width: 560px;
}

.choice-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
  gap: 8px;
}

.choice-grid--compact {
  grid-template-columns: repeat(auto-fit, minmax(120px, 1fr));
}

.choice-title {
  display: block;
  font-size: 12.5px;
  color: var(--v3-ink);
}

.choice-desc {
  display: block;
  margin-top: 2px;
  font-size: 11px;
  line-height: 16px;
  color: var(--v3-ink-3);
}

.kw-box,
.cron-edit-box {
  display: flex;
  flex-direction: column;
  gap: 8px;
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

.field-hint {
  font-size: 11.5px;
  line-height: 18px;
  color: var(--v3-ink-3);
}

.field-hint code {
  padding: 1px 5px;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--v3-ink-2);
  background: rgba(var(--v3-rgb), 0.07);
  border-radius: 4px;
}

.field-error {
  font-size: 12px;
  color: var(--v3-err);
}

.empty-text {
  font-size: 12.5px;
  color: var(--v3-ink-3);
}

.savebar {
  position: fixed;
  left: 50%;
  bottom: 22px;
  transform: translateX(-50%);
  background: var(--v3-ink);
  color: var(--v3-bg);
  padding: 9px 12px 9px 20px;
  border-radius: 99px;
  display: flex;
  align-items: center;
  gap: 16px;
  box-shadow: var(--v3-sh-3);
  z-index: 45;
  font-size: 13px;
  font-weight: 560;
}

.savebar__actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.savebar__ghost {
  height: 30px;
  padding: 0 12px;
  border: 0;
  border-radius: 99px;
  background: transparent;
  color: inherit;
  font-size: 12.5px;
  font-weight: 560;
  cursor: pointer;
}

.savebar__ghost:hover {
  background: rgba(128, 128, 128, 0.22);
}

.savebar__pri {
  height: 30px;
  padding: 0 14px;
  border: 0;
  border-radius: 99px;
  background: var(--v3-brand-btn);
  color: #ffffff;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.savebar__pri:hover {
  background: var(--v3-brand-btn-hover);
}

@media (max-width: 1100px) {
  .set-layout {
    grid-template-columns: 1fr;
    gap: 16px;
  }

  .set-nav {
    position: static;
    flex-direction: row;
    overflow-x: auto;
  }

  .set-nav button {
    white-space: nowrap;
  }
}

@media (max-width: 760px) {
  .panel__head {
    flex-direction: column;
  }

  .sumstrip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .set-row {
    grid-template-columns: 1fr;
    gap: 12px;
  }

  .set-card {
    padding: 2px 14px;
  }

  .savebar {
    left: 12px;
    right: 12px;
    transform: none;
    justify-content: space-between;
    border-radius: 16px;
  }
}
</style>
