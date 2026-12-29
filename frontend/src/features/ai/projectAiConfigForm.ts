// SPDX-License-Identifier: MIT
/**
 * 项目 AI 自动化配置表单模型（STEADTRACK-31 §6.1）。
 *
 * 负责后端 DTO ↔ 表单状态转换、默认值、校验与提交载荷裁剪；
 * 校验边界与后端 `AiConfigService` 保持一致。
 */
import {
  AI_CHANGE_CATEGORIES,
  AI_STAGE_ORDER,
  isAiStage,
  isKnownChangeCategory,
  type AiChangeCategory,
  type AiConfigMode,
  type AiCustomProjectConfig,
  type AiProjectConfig,
  type AiProjectConfigUpdateRequest,
  type AiStage,
} from '@/api/ai'
import { AI_CRON_DEFAULT_EXPRESSION, aiCronValidationError } from '@/features/ai/aiCron'

export interface ProjectPrecheckRulesForm {
  allowedTypes: string[]
  estimateThresholdHours: number
  childThreshold: number
  highRiskKeywords: string[]
  allowedChangeCategories: string[]
  repositoryUrl: string
  gitlabProjectId: string
  previewUrlTemplate: string
}

export interface ProjectAiConfigForm {
  enabled: boolean
  configMode: AiConfigMode
  stages: AiStage[]
  autoAdvance: boolean
  releaseRequireApproval: boolean
  maxConcurrency: number
  stageTimeoutSeconds: number
  maxRetries: number
  precheckRules: ProjectPrecheckRulesForm
  cronEnabled: boolean
  cronExpression: string
  defaultStage: AiStage | ''
  defaultChangeCategory: AiChangeCategory | ''
}

/** 与后端 `PrecheckRules.DEFAULT_RISK_KEYWORDS` 一致，仅作为空表单初始值。 */
export const DEFAULT_HIGH_RISK_KEYWORDS: readonly string[] = [
  '认证',
  '鉴权',
  '权限',
  '登录',
  '密码',
  '支付',
  '计费',
  '扣费',
  '退款',
  '数据库迁移',
  '数据迁移',
  'schema 迁移',
  '核心架构',
  '架构调整',
  '安全漏洞',
  '数据删除',
  '删除数据',
  '不可逆',
  '跨项目接口',
  '跨项目调用',
]

export const PROJECT_AI_ALLOWED_TYPES: ReadonlyArray<{ value: string; label: string }> = [
  { value: 'REQUIREMENT', label: '需求' },
  { value: 'BUG', label: 'Bug' },
]

export function uniqueKnownStages(stages: readonly string[] | null | undefined): AiStage[] {
  const present = new Set((stages ?? []).filter(isAiStage))
  return AI_STAGE_ORDER.filter((stage) => present.has(stage))
}

function finiteOr(value: unknown, fallback: number): number {
  const num = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(num) ? num : fallback
}

export function cleanStringList(values: readonly string[] | null | undefined, upper = false): string[] {
  const result: string[] = []
  const seen = new Set<string>()
  for (const raw of values ?? []) {
    if (typeof raw !== 'string') {
      continue
    }
    const trimmed = raw.trim()
    if (!trimmed) {
      continue
    }
    const normalized = upper ? trimmed.toUpperCase() : trimmed
    if (!seen.has(normalized)) {
      seen.add(normalized)
      result.push(normalized)
    }
  }
  return result
}

export function emptyProjectAiConfigForm(): ProjectAiConfigForm {
  return {
    enabled: false,
    configMode: 'GLOBAL',
    stages: [...AI_STAGE_ORDER],
    autoAdvance: true,
    releaseRequireApproval: true,
    maxConcurrency: 1,
    stageTimeoutSeconds: 7200,
    maxRetries: 2,
    precheckRules: {
      allowedTypes: ['REQUIREMENT', 'BUG'],
      estimateThresholdHours: 16,
      childThreshold: 5,
      highRiskKeywords: [...DEFAULT_HIGH_RISK_KEYWORDS],
      allowedChangeCategories: AI_CHANGE_CATEGORIES.map((item) => item.value),
      repositoryUrl: '',
      gitlabProjectId: '',
      previewUrlTemplate: '',
    },
    cronEnabled: false,
    cronExpression: AI_CRON_DEFAULT_EXPRESSION,
    defaultStage: '',
    defaultChangeCategory: '',
  }
}

export function formFromProjectConfig(config: AiProjectConfig): ProjectAiConfigForm {
  const rules = config.precheckRules
  return {
    enabled: Boolean(config.enabled),
    configMode: config.configMode === 'GLOBAL' ? 'GLOBAL' : 'CUSTOM',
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
      repositoryUrl: rules?.repositoryUrl ?? '',
      gitlabProjectId: rules?.gitlabProjectId ?? '',
      previewUrlTemplate: rules?.previewUrlTemplate ?? '',
    },
    cronEnabled: Boolean(config.cronEnabled),
    cronExpression: config.cronExpression ?? AI_CRON_DEFAULT_EXPRESSION,
    defaultStage: isAiStage(config.defaultStage) ? config.defaultStage : '',
    defaultChangeCategory: isKnownChangeCategory(config.defaultChangeCategory)
      ? config.defaultChangeCategory
      : '',
  }
}

export interface CustomConfigRestoreOptions {
  enabled: boolean
  repositoryUrl?: string
  gitlabProjectId?: string
  previewUrlTemplate?: string
}

/**
 * GLOBAL → CUSTOM 时从 config.customConfig 回填项目自己的配置；仓库映射始终是项目级配置，
 * 传入当前映射时予以保留，避免丢失在 GLOBAL 模式下刚编辑的内容。
 */
export function formFromCustomConfig(
  custom: AiCustomProjectConfig,
  options: CustomConfigRestoreOptions,
): ProjectAiConfigForm {
  const rules = custom.precheckRules
  return {
    enabled: options.enabled,
    configMode: 'CUSTOM',
    stages: uniqueKnownStages(custom.stages),
    autoAdvance: Boolean(custom.autoAdvance),
    releaseRequireApproval: Boolean(custom.releaseRequireApproval),
    maxConcurrency: finiteOr(custom.maxConcurrency, 1),
    stageTimeoutSeconds: finiteOr(custom.stageTimeoutSeconds, 7200),
    maxRetries: finiteOr(custom.maxRetries, 2),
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
      repositoryUrl: options.repositoryUrl ?? rules?.repositoryUrl ?? '',
      gitlabProjectId: options.gitlabProjectId ?? rules?.gitlabProjectId ?? '',
      previewUrlTemplate: options.previewUrlTemplate ?? rules?.previewUrlTemplate ?? '',
    },
    cronEnabled: Boolean(custom.cronEnabled),
    cronExpression: custom.cronExpression ?? AI_CRON_DEFAULT_EXPRESSION,
    defaultStage: isAiStage(custom.defaultStage) ? custom.defaultStage : '',
    defaultChangeCategory: isKnownChangeCategory(custom.defaultChangeCategory)
      ? custom.defaultChangeCategory
      : '',
  }
}

export function projectConfigPayload(form: ProjectAiConfigForm): AiProjectConfigUpdateRequest {
  const rules = form.precheckRules
  return {
    enabled: Boolean(form.enabled),
    configMode: form.configMode === 'CUSTOM' ? 'CUSTOM' : 'GLOBAL',
    stages: uniqueKnownStages(form.stages),
    autoAdvance: Boolean(form.autoAdvance),
    releaseRequireApproval: Boolean(form.releaseRequireApproval),
    maxConcurrency: finiteOr(form.maxConcurrency, 1),
    stageTimeoutSeconds: finiteOr(form.stageTimeoutSeconds, 7200),
    maxRetries: finiteOr(form.maxRetries, 2),
    precheckRules: {
      allowedTypes: cleanStringList(rules.allowedTypes, true),
      estimateThresholdHours: finiteOr(rules.estimateThresholdHours, 0),
      childThreshold: finiteOr(rules.childThreshold, 0),
      highRiskKeywords: cleanStringList(rules.highRiskKeywords),
      allowedChangeCategories: cleanStringList(rules.allowedChangeCategories, true),
      repositoryUrl: (rules.repositoryUrl ?? '').trim(),
      gitlabProjectId: (rules.gitlabProjectId ?? '').trim(),
      previewUrlTemplate: (rules.previewUrlTemplate ?? '').trim(),
    },
    cronEnabled: Boolean(form.cronEnabled),
    cronExpression: (form.cronExpression ?? '').trim(),
    defaultStage: isAiStage(form.defaultStage) ? form.defaultStage : null,
    defaultChangeCategory: isKnownChangeCategory(form.defaultChangeCategory)
      ? form.defaultChangeCategory
      : null,
  }
}

/** 表单校验：返回空串表示通过，否则返回首条中文错误。 */
export function validateProjectAiConfigForm(form: ProjectAiConfigForm): string {
  const maxConcurrency = finiteOr(form.maxConcurrency, NaN)
  if (!Number.isInteger(maxConcurrency) || maxConcurrency < 1 || maxConcurrency > 50) {
    return '最大并发数需为 1–50 的整数'
  }
  const timeout = finiteOr(form.stageTimeoutSeconds, NaN)
  if (!Number.isInteger(timeout) || timeout < 60 || timeout > 86400) {
    return '单阶段超时需为 60–86400 秒的整数'
  }
  const retries = finiteOr(form.maxRetries, NaN)
  if (!Number.isInteger(retries) || retries < 0 || retries > 10) {
    return '最大重试次数需为 0–10 的整数'
  }
  const rules = form.precheckRules
  const threshold = finiteOr(rules.estimateThresholdHours, NaN)
  if (!Number.isFinite(threshold) || threshold < 0 || threshold > 10000) {
    return '预估工时阈值需在 0–10000 小时之间'
  }
  const children = finiteOr(rules.childThreshold, NaN)
  if (!Number.isInteger(children) || children < 0 || children > 1000) {
    return '子项数阈值需为 0–1000 的整数'
  }
  const allowedTypes = cleanStringList(rules.allowedTypes, true)
  if (allowedTypes.length === 0) {
    return '至少允许一种工作项类型（需求 / BUG）'
  }
  if (allowedTypes.some((value) => value !== 'REQUIREMENT' && value !== 'BUG')) {
    return '允许类型仅支持需求 / BUG'
  }
  const categories = cleanStringList(rules.allowedChangeCategories, true)
  const known = new Set<string>(AI_CHANGE_CATEGORIES.map((item) => item.value))
  if (categories.some((value) => !known.has(value))) {
    return '允许的改动类别包含不支持的值'
  }
  const stages = uniqueKnownStages(form.stages)
  if (form.defaultStage && !stages.includes(form.defaultStage)) {
    return '默认阶段必须是已启用的阶段'
  }
  if (form.defaultChangeCategory && !categories.includes(form.defaultChangeCategory)) {
    return '默认改动类别必须是允许的改动类别'
  }
  if (form.cronEnabled || (form.cronExpression ?? '').trim()) {
    const cronError = aiCronValidationError(form.cronExpression ?? '')
    if (cronError) {
      return cronError
    }
  }
  const keywords = rules.highRiskKeywords ?? []
  if (keywords.length > 200) {
    return '高风险关键词最多 200 个'
  }
  if (keywords.some((keyword) => keyword.trim().length > 100)) {
    return '单个高风险关键词不能超过 100 字'
  }
  if ((rules.repositoryUrl ?? '').trim().length > 500) {
    return '代码仓库地址不能超过 500 字符'
  }
  if ((rules.gitlabProjectId ?? '').trim().length > 500) {
    return 'GitLab 项目标识不能超过 500 字符'
  }
  if ((rules.previewUrlTemplate ?? '').trim().length > 500) {
    return '预览地址模板不能超过 500 字符'
  }
  return ''
}

/** 新增高风险关键词：返回错误文案；成功返回空串并原地修改表单。 */
export function addHighRiskKeyword(
  form: { precheckRules: { highRiskKeywords: string[] } },
  raw: string,
): string {
  const keyword = raw.trim()
  if (!keyword) {
    return ''
  }
  if (keyword.length > 100) {
    return '单个高风险关键词不能超过 100 字'
  }
  if (form.precheckRules.highRiskKeywords.includes(keyword)) {
    return '关键词已存在'
  }
  if (form.precheckRules.highRiskKeywords.length >= 200) {
    return '高风险关键词最多 200 个'
  }
  form.precheckRules.highRiskKeywords.push(keyword)
  return ''
}
