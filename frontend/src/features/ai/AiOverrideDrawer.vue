<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  AI_STAGE_LABELS,
  AI_STAGE_ORDER,
  AI_STAGE_OVERRIDE_OPTIONS,
  updateItemAiConfig,
  type AiItemConfig,
  type AiItemConfigUpdateRequest,
  type AiStage,
  type AiStageOverride,
} from '@/api/ai'
import {
  configConflictMessage,
  configSourceText,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'

/**
 * 需求级 AI 自动化覆盖抽屉（STEADTRACK-31 §6.2）。
 *
 * - 可覆盖总开关三态（继承项目默认 / 启用 / 禁用）与四阶段（继承 / 启用 / 禁用），并填写原因；
 * - 保存使用需求覆盖版本 `ItemAiConfigResponse.version` 作为 If-Match（不是项目配置版本）；
 * - 7010 冲突时保留当前输入并提示刷新最新配置。
 */
const props = defineProps<{
  modelValue: boolean
  itemKey: string
  config: AiItemConfig
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'updated', config: AiItemConfig): void
  (e: 'reload'): void
}>()

type EnabledChoice = 'INHERIT' | 'ENABLED' | 'DISABLED'

const enabledChoice = ref<EnabledChoice>('INHERIT')
const stageChoices = reactive<Record<AiStage, AiStageOverride>>({
  CODING: 'INHERIT',
  TESTING: 'INHERIT',
  ACCEPTANCE: 'INHERIT',
  RELEASE: 'INHERIT',
})
const reason = ref('')
const errorMessage = ref('')
const conflictMessage = ref('')
const reloadPending = ref(false)
const saving = ref(false)

const projectDefaultStages = computed<AiStage[]>(
  () => props.config.projectConfig?.stages ?? [],
)
const projectDefaultEnabled = computed(
  () => props.config.effective.projectEnabled,
)
const effectiveSource = computed(() => configSourceText(props.config))

const payload = computed<AiItemConfigUpdateRequest>(() => {
  const stages: Partial<Record<AiStage, AiStageOverride>> = {}
  for (const stage of AI_STAGE_ORDER) {
    const value = stageChoices[stage]
    if (value === 'ENABLED' || value === 'DISABLED') {
      stages[stage] = value
    }
  }
  return {
    enabled:
      enabledChoice.value === 'INHERIT' ? null : enabledChoice.value === 'ENABLED',
    stages,
    reason: reason.value.trim() || null,
  }
})

function initFromConfig(): void {
  const override = props.config.itemOverride
  enabledChoice.value =
    override?.enabled === true
      ? 'ENABLED'
      : override?.enabled === false
        ? 'DISABLED'
        : 'INHERIT'
  for (const stage of AI_STAGE_ORDER) {
    const raw = override?.stages?.[stage]
    stageChoices[stage] =
      raw === 'ENABLED' || raw === 'DISABLED' ? raw : 'INHERIT'
  }
  reason.value = override?.reason ?? ''
  errorMessage.value = ''
  conflictMessage.value = ''
  reloadPending.value = false
}

watch(
  () => props.modelValue,
  (visible) => {
    if (visible) {
      initFromConfig()
    }
  },
  { immediate: true },
)

// 7010 冲突后点击「刷新最新配置」：父组件重新拉取并更新 config，版本变化后重置为服务端值。
watch(
  () => props.config.version,
  () => {
    if (props.modelValue && (conflictMessage.value || reloadPending.value)) {
      initFromConfig()
    }
  },
)

function close(): void {
  if (saving.value) {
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

function reload(): void {
  errorMessage.value = ''
  conflictMessage.value = ''
  reloadPending.value = true
  emit('reload')
}

async function save(): Promise<void> {
  if (saving.value) {
    return
  }
  const trimmedReason = reason.value.trim()
  if (trimmedReason.length > 500) {
    errorMessage.value = '覆盖原因不能超过 500 字'
    return
  }
  saving.value = true
  errorMessage.value = ''
  conflictMessage.value = ''
  try {
    const saved = await updateItemAiConfig(
      props.itemKey,
      props.config.version,
      payload.value,
    )
    ElMessage.success('需求级 AI 自动化覆盖已保存')
    emit('updated', saved)
    emit('update:modelValue', false)
  } catch (error) {
    if (isAiErrorCode(error, 7010)) {
      conflictMessage.value = configConflictMessage(error)
    } else {
      errorMessage.value = resolveAiErrorMessage(error, '保存需求级覆盖失败，请稍后重试')
    }
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    title="需求级 AI 自动化覆盖"
    size="480px"
    :close-on-click-modal="false"
    @update:model-value="onVisibleChange"
  >
    <div class="override" data-test="ai-override-drawer">
      <p class="override__intro">
        当前生效来源：{{ effectiveSource }}。需求级覆盖仅影响当前工作项，不影响项目默认配置。
      </p>

      <div class="override__meta">
        <span>需求覆盖版本：{{ config.version }}</span>
        <span>项目默认总开关：{{ projectDefaultEnabled ? '启用' : '未启用' }}</span>
      </div>

      <div v-if="conflictMessage" class="override__conflict" data-test="ai-override-conflict">
        <el-alert type="warning" show-icon :closable="false" :title="conflictMessage" />
        <el-button
          size="small"
          type="warning"
          plain
          data-test="ai-override-reload"
          @click="reload"
        >
          刷新最新配置
        </el-button>
      </div>

      <el-alert
        v-if="errorMessage"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        :title="errorMessage"
        data-test="ai-override-error"
      />

      <div class="override__field">
        <span class="override__label">总开关</span>
        <el-select
          v-model="enabledChoice"
          class="override__select"
          :disabled="saving"
          data-test="ai-override-enabled"
        >
          <el-option
            v-for="option in AI_STAGE_OVERRIDE_OPTIONS"
            :key="option.value"
            :label="option.label"
            :value="option.value"
          />
        </el-select>
        <span class="override__hint">
          选择「继承项目默认」时不覆盖总开关；选择「启用 / 禁用」则仅对当前工作项生效。
        </span>
      </div>

      <div class="override__field">
        <span class="override__label">阶段覆盖</span>
        <span class="override__hint">
          每个阶段可单独覆盖为启用或禁用；未显式覆盖时继承项目默认。
        </span>
        <div class="stage-list">
          <div
            v-for="stage in AI_STAGE_ORDER"
            :key="stage"
            class="stage-row"
            data-test="ai-override-stage-row"
          >
            <div class="stage-row__info">
              <span class="stage-row__name">{{ AI_STAGE_LABELS[stage] }}</span>
              <span class="stage-row__default">
                项目默认：{{ projectDefaultStages.includes(stage) ? '启用' : '未启用' }}
              </span>
            </div>
            <el-select
              v-model="stageChoices[stage]"
              class="override__select override__select--stage"
              size="small"
              :disabled="saving"
              :data-test="`ai-override-stage-${stage}`"
            >
              <el-option
                v-for="option in AI_STAGE_OVERRIDE_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </div>
        </div>
      </div>

      <label class="override__field">
        <span class="override__label">覆盖原因</span>
        <textarea
          v-model="reason"
          class="override__textarea"
          rows="3"
          maxlength="500"
          placeholder="填写覆盖原因（可选，最多 500 字），将记录到配置变更事件与评论"
          :disabled="saving"
          data-test="ai-override-reason"
        />
        <span class="override__hint">{{ reason.trim().length }} / 500</span>
      </label>

      <div class="override__result" data-test="ai-override-preview">
        保存后生效：总开关
        {{
          payload.enabled === null
            ? '继承项目默认'
            : payload.enabled
              ? '启用'
              : '禁用'
        }}；
        <template v-if="Object.keys(payload.stages ?? {}).length === 0">
          阶段全部继承项目默认
        </template>
        <template v-else>
          {{
            AI_STAGE_ORDER.filter((stage) => payload.stages?.[stage])
              .map(
                (stage) =>
                  `${AI_STAGE_LABELS[stage]}${payload.stages?.[stage] === 'ENABLED' ? '启用' : '禁用'}`,
              )
              .join('、')
          }}
        </template>
      </div>
    </div>

    <template #footer>
      <div class="override__footer">
        <el-button :disabled="saving" data-test="ai-override-cancel" @click="close">
          取消
        </el-button>
        <el-button
          type="primary"
          :loading="saving"
          :disabled="saving"
          data-test="ai-override-save"
          @click="save"
        >
          保存覆盖
        </el-button>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped>
.override {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.override__intro {
  margin: 0;
  font-size: 12px;
  line-height: 19px;
  color: var(--n-600);
}

.override__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 14px;
  font-size: 11.5px;
  color: var(--n-500);
}

.override__conflict {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}

.override__field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.override__label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.override__hint {
  font-size: 11.5px;
  line-height: 17px;
  color: var(--n-500);
}

.override__select {
  width: 100%;
}

.override__select--stage {
  width: 140px;
  flex: none;
}

.stage-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 2px;
}

.stage-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
}

.stage-row__info {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.stage-row__name {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.stage-row__default {
  font-size: 11px;
  color: var(--n-500);
}

.override__textarea {
  width: 100%;
  box-sizing: border-box;
  padding: 8px 10px;
  font-family: inherit;
  font-size: 12.5px;
  line-height: 19px;
  color: var(--n-800);
  background: var(--n-0);
  border: 1px solid var(--n-300);
  border-radius: var(--r-sm);
  resize: vertical;
}

.override__result {
  padding: 9px 10px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-700);
  background: var(--brand-50);
  border: 1px solid var(--brand-200);
  border-radius: var(--r-sm);
  word-break: break-word;
}

.override__footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
