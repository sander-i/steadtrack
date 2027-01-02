<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  AI_CHANGE_CATEGORIES,
  AI_DEV_STAGE_ORDER,
  AI_STAGE_LABELS,
  AI_THINKING_LEVEL_OPTIONS,
  createAiIdempotencyKey,
  runAiPrecheck,
  triggerAiJob,
  type AiChangeCategory,
  type AiExecutorNode,
  type AiItemConfig,
  type AiJob,
  type AiJobPayload,
  type AiPrecheckRequest,
  type AiPrecheckResultRecord,
  type AiStage,
  type AiThinkingLevel,
} from '@/api/ai'
import AiPrecheckDetails from '@/features/ai/AiPrecheckDetails.vue'
import {
  defaultStartStage,
  precheckFromTriggerError,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'

/**
 * 触发 AI 自动化确认弹窗（STEADTRACK-31 §6.2）。
 *
 * 规则：
 * - 弹窗内先调用预检接口并逐条展示 checks；仅「预检通过 + 输入满足规则 + 前置阶段已成功或明确确认跳过」时允许触发；
 * - 需求必须选择允许的改动类别；BUG 必须确认「修复不影响正常业务」，类别可选；
 * - 触发与预检均使用同一幂等键且随输入变化更新；后端 7002 可还原阻断 checks；
 * - 后端在触发事务内会重新预检，前端预检仅用于确认与展示，不作为安全边界。
 */
const props = withDefaults(
  defineProps<{
    modelValue: boolean
    itemKey: string
    itemType: string
    config: AiItemConfig
    initialStage?: AiStage | null
    executorNodes?: AiExecutorNode[]
  }>(),
  { initialStage: null, executorNodes: () => [] },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'triggered', job: AiJob): void
}>()

const selectedStage = ref<AiStage | ''>('')
const changeCategory = ref<AiChangeCategory | ''>('')
const bugSafeConfirmed = ref(false)
const skipPrerequisites = ref(false)
const targetAgent = ref('')
const thinkingLevel = ref<'' | AiThinkingLevel>('')

const precheck = ref<AiPrecheckResultRecord | null>(null)
const precheckError = ref('')
const triggerError = ref('')
const prechecking = ref(false)
const triggering = ref(false)
const sessionNonce = ref('')

const enabledStages = computed<AiStage[]>(() =>
  AI_DEV_STAGE_ORDER.filter((stage) => props.config.effective.stages.includes(stage)),
)

/** 节点池 executorNodes 聚合出的 active agentId 去重列表（REGENT 路由目标）。 */
const availableAgents = computed<string[]>(() => {
  const nodes =
    props.executorNodes && props.executorNodes.length > 0
      ? props.executorNodes
      : (props.config.projectConfig?.executorNodes ?? [])
  const ids = new Set<string>()
  for (const node of nodes) {
    const nodeStatus = String(node.status ?? '').trim().toUpperCase()
    if (nodeStatus === 'DISABLED') {
      continue
    }
    const agents = Array.isArray(node.agents) ? node.agents : []
    if (agents.length > 0) {
      for (const agent of agents) {
        const agentId = typeof agent.agentId === 'string' ? agent.agentId.trim() : ''
        if (!agentId) {
          continue
        }
        const status = String(agent.status ?? '').trim().toUpperCase()
        if (status === 'ACTIVE') {
          ids.add(agentId)
        }
      }
      continue
    }
    // 旧节点（仅心跳上报顶层 capabilities.agentId）回退取顶层 agentId。
    const capsAgentId = node.capabilities?.agentId
    if (
      typeof capsAgentId === 'string' &&
      capsAgentId.trim() &&
      node.online !== false
    ) {
      ids.add(capsAgentId.trim())
    }
  }
  return Array.from(ids).sort((left, right) => left.localeCompare(right))
})

const allowedCategories = computed(() => {
  const raw = props.config.effective.precheckRules?.allowedChangeCategories ?? []
  const allowed = new Set(raw.map((value) => value.trim().toUpperCase()))
  return AI_CHANGE_CATEGORIES.filter((category) => allowed.has(category.value))
})

const isBug = computed(() => props.itemType === 'BUG')
const isRequirement = computed(() => props.itemType === 'REQUIREMENT')

/** 前置启用阶段中尚未成功（SUCCEEDED）/ 等待人工（WAITING_HUMAN）的阶段。 */
const prerequisiteMissing = computed<AiStage[]>(() => {
  const target = selectedStage.value
  if (!target) {
    return []
  }
  const targetIndex = AI_DEV_STAGE_ORDER.indexOf(target)
  if (targetIndex <= 0) {
    return []
  }
  return AI_DEV_STAGE_ORDER.slice(0, targetIndex).filter((stage) => {
    if (!props.config.effective.stages.includes(stage)) {
      return false
    }
    const job = props.config.latestByStage?.[stage]
    return !(job && (job.status === 'SUCCEEDED' || job.status === 'WAITING_HUMAN'))
  })
})

const prerequisiteNames = computed(() =>
  prerequisiteMissing.value.map((stage) => AI_STAGE_LABELS[stage]).join('、'),
)

/** 输入满足规则（BUG 已确认安全 / 需求已选类别）；不替代后端校验。 */
const inputsSatisfied = computed(() => {
  if (isBug.value) {
    return bugSafeConfirmed.value
  }
  if (isRequirement.value) {
    return Boolean(changeCategory.value)
  }
  return true
})

const inputHint = computed(() => {
  if (isBug.value && !bugSafeConfirmed.value) {
    return '请先勾选确认「本次修复不影响正常业务」，再执行预检并触发。'
  }
  if (isRequirement.value && !changeCategory.value) {
    return '请先选择改动类别，再执行预检并触发。'
  }
  return ''
})

const skipRequired = computed(
  () => prerequisiteMissing.value.length > 0 && !skipPrerequisites.value,
)

const precheckPassed = computed(
  () => precheck.value?.result === 'PASS' && !precheck.value.stale,
)

const canRunPrecheck = computed(
  () => Boolean(selectedStage.value) && !prechecking.value && !triggering.value,
)

const confirmDisabled = computed(
  () =>
    !precheckPassed.value ||
    !inputsSatisfied.value ||
    skipRequired.value ||
    prechecking.value ||
    triggering.value ||
    !selectedStage.value,
)

const precheckButtonLabel = computed(() => (precheck.value ? '重新预检' : '执行预检'))

/** 幂等键：同一弹窗会话 + 同一组输入稳定复用；输入变化即生成新键。 */
const idempotencyKey = computed(() => {
  const stage = selectedStage.value || 'none'
  const category = changeCategory.value || 'none'
  const safe = isBug.value ? (bugSafeConfirmed.value ? 'safe' : 'unsafe') : 'na'
  const extras: string[] = []
  if (targetAgent.value) {
    extras.push(`agent-${targetAgent.value}`)
  }
  if (thinkingLevel.value) {
    extras.push(`think-${thinkingLevel.value}`)
  }
  const suffix = extras.length > 0 ? `-${extras.join('-')}` : ''
  return `${sessionNonce.value}-${stage}-${category}-${safe}${suffix}`
})

function resetPrecheckState(): void {
  precheck.value = null
  precheckError.value = ''
  triggerError.value = ''
}

watch(
  () => props.modelValue,
  (visible) => {
    if (!visible) {
      return
    }
    const stages = enabledStages.value
    const preferred =
      props.initialStage && stages.includes(props.initialStage)
        ? props.initialStage
        : defaultStartStage(props.config.effective)
    selectedStage.value = preferred ?? ''
    changeCategory.value = ''
    bugSafeConfirmed.value = Boolean(props.config.bugSafeConfirmed)
    skipPrerequisites.value = false
    targetAgent.value = ''
    thinkingLevel.value = ''
    sessionNonce.value = createAiIdempotencyKey('start')
    resetPrecheckState()
  },
  { immediate: true },
)

watch([selectedStage, changeCategory, bugSafeConfirmed, targetAgent, thinkingLevel], () => {
  if (!props.modelValue) {
    return
  }
  resetPrecheckState()
})

watch(selectedStage, () => {
  skipPrerequisites.value = false
})

function close(): void {
  if (triggering.value) {
    return
  }
  emit('update:modelValue', false)
}

function onVisibleChange(value: boolean): void {
  if (value) {
    emit('update:modelValue', true)
  } else {
    close()
  }
}

function buildPrecheckPayload(): AiPrecheckRequest {
  const payload: AiPrecheckRequest = {}
  if (selectedStage.value) {
    payload.stage = selectedStage.value
  }
  if (changeCategory.value) {
    payload.changeCategory = changeCategory.value
  }
  if (isBug.value) {
    payload.bugSafeConfirmed = bugSafeConfirmed.value
  }
  return payload
}

async function runPrecheck(): Promise<void> {
  if (!canRunPrecheck.value || !selectedStage.value) {
    return
  }
  prechecking.value = true
  precheckError.value = ''
  triggerError.value = ''
  try {
    precheck.value = await runAiPrecheck(props.itemKey, buildPrecheckPayload())
  } catch (error) {
    const restored = precheckFromTriggerError(error)
    if (restored) {
      precheck.value = restored
    } else {
      precheck.value = null
      precheckError.value = resolveAiErrorMessage(error, 'AI 预检失败，请稍后重试')
    }
  } finally {
    prechecking.value = false
  }
}

async function confirmTrigger(): Promise<void> {
  if (confirmDisabled.value || !selectedStage.value) {
    return
  }
  triggering.value = true
  triggerError.value = ''
  try {
    const payload: AiJobPayload = {
      stage: selectedStage.value,
      changeCategory: changeCategory.value || null,
      bugSafeConfirmed: isBug.value ? bugSafeConfirmed.value : undefined,
      idempotencyKey: idempotencyKey.value,
      skipPrerequisites: skipPrerequisites.value,
    }
    if (targetAgent.value) {
      payload.targetAgent = targetAgent.value
    }
    if (thinkingLevel.value) {
      payload.thinkingLevel = thinkingLevel.value
    }
    const job = await triggerAiJob(props.itemKey, payload)
    emit('triggered', job)
    emit('update:modelValue', false)
  } catch (error) {
    const restored = precheckFromTriggerError(error)
    if (restored) {
      precheck.value = restored
    }
    triggerError.value = resolveAiErrorMessage(error, '触发 AI 任务失败，请稍后重试')
  } finally {
    triggering.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="触发 AI 自动化"
    width="640px"
    :close-on-click-modal="false"
    :close-on-press-escape="!triggering"
    append-to-body
    @update:model-value="onVisibleChange"
  >
    <div class="trigger" data-test="ai-trigger-dialog">
      <p class="trigger__intro">
        触发前会先执行安全预检；正式创建任务时后端会在事务内重新预检，预检不通过不会创建任务。
      </p>

      <div class="trigger__field">
        <span class="trigger__label">执行阶段</span>
        <el-select
          v-model="selectedStage"
          class="trigger__select"
          filterable
          no-match-text="无匹配项"
          placeholder="选择执行阶段"
          :disabled="enabledStages.length === 0 || triggering"
          data-test="ai-trigger-stage"
        >
          <el-option
            v-for="stage in enabledStages"
            :key="stage"
            :label="AI_STAGE_LABELS[stage]"
            :value="stage"
          />
        </el-select>
        <span v-if="enabledStages.length === 0" class="trigger__hint" data-test="ai-trigger-no-stage">
          项目未启用任何 AI 阶段，无法触发；请先在项目设置中启用阶段。
        </span>
        <span v-else class="trigger__hint">
          未启用的阶段不会自动推进，流程将停在当前阶段等待人工处理。
        </span>
      </div>

      <div class="trigger__field">
        <span class="trigger__label">
          目标 Agent
          <span class="trigger__label-note">（可选；REGENT 节点按 agentId 路由，不选则按平台默认规则调度）</span>
        </span>
        <el-select
          v-model="targetAgent"
          class="trigger__select"
          filterable
          clearable
          no-match-text="无匹配项"
          :placeholder="availableAgents.length > 0 ? '不指定（平台自动选择）' : '节点池暂无 active Agent'"
          :disabled="availableAgents.length === 0 || triggering"
          data-test="ai-trigger-target-agent"
        >
          <el-option
            v-for="agentId in availableAgents"
            :key="agentId"
            :label="agentId"
            :value="agentId"
          />
        </el-select>
        <span v-if="availableAgents.length > 0" class="trigger__hint">
          候选来自节点池中状态为 ACTIVE 的 Agent（去重）。
        </span>
      </div>

      <div class="trigger__field">
        <span class="trigger__label">
          思考等级
          <span class="trigger__label-note">（可选；仅对支持该等级的 REGENT 节点生效）</span>
        </span>
        <el-select
          v-model="thinkingLevel"
          class="trigger__select"
          clearable
          placeholder="不指定（使用节点默认）"
          :disabled="triggering"
          data-test="ai-trigger-thinking-level"
        >
          <el-option
            v-for="option in AI_THINKING_LEVEL_OPTIONS"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
        </el-select>
      </div>

      <div class="trigger__field">
        <span class="trigger__label">
          改动类别
          <span class="trigger__label-note">
            {{ isBug ? '（可选；如选择须为项目允许的低风险类别）' : '（必选；仅允许低风险类别）' }}
          </span>
        </span>
        <div v-if="allowedCategories.length === 0" class="trigger__warning" data-test="ai-trigger-no-category">
          项目预检规则未允许任何改动类别，当前无法通过预检；请联系项目负责人调整配置。
        </div>
        <div v-else class="category-list">
          <label
            v-for="category in allowedCategories"
            :key="category.value"
            class="category-option"
            :class="{ 'category-option--active': changeCategory === category.value }"
          >
            <input
              v-model="changeCategory"
              type="radio"
              name="ai-trigger-category"
              :value="category.value"
              :disabled="triggering"
              :data-test="`ai-trigger-category-${category.value}`"
            />
            <span class="category-option__body">
              <span class="category-option__title">{{ category.label }}</span>
              <span class="category-option__desc">{{ category.description }}</span>
            </span>
          </label>
        </div>
      </div>

      <div v-if="isBug" class="trigger__field">
        <label class="safe-confirm">
          <input
            v-model="bugSafeConfirmed"
            type="checkbox"
            :disabled="triggering"
            data-test="ai-bug-safe-confirm"
          />
          <span>
            <span class="safe-confirm__title">我已确认：本次修复不影响正常业务</span>
            <span class="safe-confirm__desc">
              仅勾选确认后 BUG 才能通过预检并触发 AI 自动化；如无法确认，请先人工评估影响范围。
            </span>
          </span>
        </label>
      </div>

      <div v-if="prerequisiteMissing.length > 0" class="prereq" data-test="ai-prereq-warning">
        <div class="prereq__title">
          前置阶段尚未成功：{{ prerequisiteNames }}
        </div>
        <div class="prereq__desc">
          前置启用阶段须执行成功或进入等待人工处理后才可继续；如坚持触发，必须明确确认跳过校验。
        </div>
        <label class="prereq__confirm">
          <input
            v-model="skipPrerequisites"
            type="checkbox"
            :disabled="triggering"
            data-test="ai-skip-prerequisites"
          />
          <span>我已明确确认跳过前置阶段校验，并自行承担风险</span>
        </label>
      </div>

      <el-alert
        v-if="triggerError"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        :title="triggerError"
        data-test="ai-trigger-error"
      />
      <el-alert
        v-if="precheckError"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        :title="precheckError"
        data-test="ai-precheck-error"
      />

      <AiPrecheckDetails v-if="precheck" :precheck="precheck" compact />
      <div v-else class="trigger__precheck-placeholder" data-test="ai-trigger-precheck-placeholder">
        尚未执行预检。点击「执行预检」查看逐条规则结果，预检通过后才能确认触发。
      </div>

      <div v-if="inputHint" class="trigger__block-hint" data-test="ai-trigger-input-hint">
        {{ inputHint }}
      </div>
      <div
        v-else-if="skipRequired"
        class="trigger__block-hint"
        data-test="ai-trigger-prereq-hint"
      >
        请先勾选确认跳过前置阶段校验。
      </div>
      <div
        v-else-if="precheck && !precheckPassed"
        class="trigger__block-hint"
        data-test="ai-trigger-blocked-hint"
      >
        预检未通过，无法触发 AI 流程；请根据阻断原因处理后重新预检。
      </div>
    </div>

    <template #footer>
      <div class="trigger__footer">
        <el-button :disabled="triggering" data-test="ai-trigger-cancel" @click="close">
          取消
        </el-button>
        <el-button
          :disabled="!canRunPrecheck"
          :loading="prechecking"
          data-test="ai-trigger-precheck"
          @click="runPrecheck"
        >
          {{ precheckButtonLabel }}
        </el-button>
        <el-button
          type="primary"
          :disabled="confirmDisabled"
          :loading="triggering"
          data-test="ai-trigger-confirm"
          @click="confirmTrigger"
        >
          确认触发
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.trigger {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.trigger__intro {
  margin: 0;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-600);
}

.trigger__field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.trigger__label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.trigger__label-note {
  font-weight: 400;
  font-size: 11.5px;
  color: var(--n-500);
}

.trigger__select {
  width: 100%;
}

.trigger__hint {
  font-size: 11.5px;
  line-height: 17px;
  color: var(--n-500);
}

.trigger__warning {
  padding: 8px 10px;
  font-size: 12px;
  line-height: 18px;
  color: var(--warning-text);
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-sm);
}

.category-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.category-option {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 8px 10px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
  cursor: pointer;
}

.category-option--active {
  border-color: var(--brand-400);
  background: var(--brand-50);
}

.category-option input {
  margin-top: 3px;
}

.category-option__body {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.category-option__title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.category-option__desc {
  font-size: 11.5px;
  line-height: 17px;
  color: var(--n-500);
}

.safe-confirm {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 10px;
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-sm);
  cursor: pointer;
}

.safe-confirm input {
  margin-top: 2px;
}

.safe-confirm__title {
  display: block;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--warning-text);
}

.safe-confirm__desc {
  display: block;
  margin-top: 2px;
  font-size: 11.5px;
  line-height: 17px;
  color: var(--n-600);
}

.prereq {
  padding: 9px 10px;
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-sm);
}

.prereq__title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--warning-text);
}

.prereq__desc {
  margin-top: 3px;
  font-size: 11.5px;
  line-height: 17px;
  color: var(--n-600);
}

.prereq__confirm {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 7px;
  font-size: 12px;
  color: var(--n-800);
  cursor: pointer;
}

.trigger__precheck-placeholder {
  padding: 12px 14px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-500);
  background: var(--n-50);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.trigger__block-hint {
  font-size: 11.5px;
  line-height: 17px;
  color: var(--danger-text);
}

.trigger__footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
