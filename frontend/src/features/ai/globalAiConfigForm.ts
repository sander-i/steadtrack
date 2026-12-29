// SPDX-License-Identifier: MIT
/**
 * 全局 AI 自动化配置表单模型（STEADTRACK-34）。
 *
 * 复用项目配置表单字段与校验；全局配置不含 enabled / configMode 与仓库映射，
 * precheckRules 的仓库三字段固定提交空串。
 */
import {
  AI_CHANGE_CATEGORIES,
  AI_STAGE_ORDER,
  isAiStage,
  isKnownChangeCategory,
  type AiGlobalConfig,
  type AiGlobalConfigUpdateRequest,
} from '@/api/ai'
import { AI_CRON_DEFAULT_EXPRESSION } from '@/features/ai/aiCron'
import {
  cleanStringList,
  emptyProjectAiConfigForm,
  projectConfigPayload,
  uniqueKnownStages,
  validateProjectAiConfigForm,
  type ProjectAiConfigForm,
} from '@/features/ai/projectAiConfigForm'

export type GlobalAiConfigForm = ProjectAiConfigForm

function finiteOr(value: unknown, fallback: number): number {
  const num = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(num) ? num : fallback
}

export function emptyGlobalAiConfigForm(): GlobalAiConfigForm {
  return {
    ...emptyProjectAiConfigForm(),
    enabled: false,
    configMode: 'GLOBAL',
    precheckRules: {
      ...emptyProjectAiConfigForm().precheckRules,
      repositoryUrl: '',
      gitlabProjectId: '',
      previewUrlTemplate: '',
    },
  }
}

export function formFromGlobalConfig(config: AiGlobalConfig): GlobalAiConfigForm {
  const rules = config.precheckRules
  return {
    enabled: false,
    configMode: 'GLOBAL',
    stages: uniqueKnownStages(config.stages),
    autoAdvance: Boolean(config.autoAdvance),
    releaseRequireApproval: Boolean(config.releaseRequireApproval),
    maxConcurrency: finiteOr(config.maxConcurrency, 1),
    stageTimeoutSeconds: finiteOr(config.stageTimeoutSeconds, 7200),
    maxRetries: finiteOr(config.maxRetries, 2),
    precheckRules: {
      allowedTypes:
        rules?.allowedTypes && rules.allowedTypes.length > 0
          ? cleanStringList(rules.allowedTypes, true)
          : ['REQUIREMENT', 'BUG'],
      estimateThresholdHours: finiteOr(rules?.estimateThresholdHours, 16),
      childThreshold: finiteOr(rules?.childThreshold, 5),
      highRiskKeywords: [...(rules?.highRiskKeywords ?? [])],
      allowedChangeCategories: cleanStringList(
        rules?.allowedChangeCategories && rules.allowedChangeCategories.length > 0
          ? rules.allowedChangeCategories
          : AI_CHANGE_CATEGORIES.map((item) => item.value),
        true,
      ),
      repositoryUrl: '',
      gitlabProjectId: '',
      previewUrlTemplate: '',
    },
    cronEnabled: Boolean(config.cronEnabled),
    cronExpression: config.cronExpression ?? AI_CRON_DEFAULT_EXPRESSION,
    defaultStage: isAiStage(config.defaultStage) ? config.defaultStage : '',
    defaultChangeCategory: isKnownChangeCategory(config.defaultChangeCategory)
      ? config.defaultChangeCategory
      : '',
  }
}

export function globalConfigPayload(form: GlobalAiConfigForm): AiGlobalConfigUpdateRequest {
  const payload = projectConfigPayload(form)
  return {
    stages: payload.stages,
    autoAdvance: payload.autoAdvance,
    releaseRequireApproval: payload.releaseRequireApproval,
    maxConcurrency: payload.maxConcurrency,
    stageTimeoutSeconds: payload.stageTimeoutSeconds,
    maxRetries: payload.maxRetries,
    precheckRules: {
      ...payload.precheckRules,
      repositoryUrl: '',
      gitlabProjectId: '',
      previewUrlTemplate: '',
    },
    cronEnabled: payload.cronEnabled,
    cronExpression: payload.cronExpression,
    defaultStage: payload.defaultStage,
    defaultChangeCategory: payload.defaultChangeCategory,
  }
}

export function validateGlobalAiConfigForm(form: GlobalAiConfigForm): string {
  return validateProjectAiConfigForm(form)
}

/** 只取全局配置的只读展示字段（项目 GLOBAL 模式复用）。 */
export function globalPolicySummary(form: GlobalAiConfigForm): string[] {
  const stages = uniqueKnownStages(form.stages)
  const stageText =
    stages.length > 0
      ? AI_STAGE_ORDER.filter((stage) => stages.includes(stage))
          .map((stage) => ({ CODING: 'AI 开发', TESTING: 'AI 测试', ACCEPTANCE: 'AI 验收', RELEASE: 'AI 发布' })[stage])
          .join('、')
      : '未启用任何阶段'
  return [
    `已启用阶段：${stageText}`,
    `自动推进：${form.autoAdvance ? '开启' : '关闭'}`,
    `发布人工确认：${form.releaseRequireApproval ? '开启' : '关闭'}`,
    `最大并发：${form.maxConcurrency}`,
    `单阶段超时：${form.stageTimeoutSeconds} 秒`,
    `最大重试：${form.maxRetries} 次`,
  ]
}
