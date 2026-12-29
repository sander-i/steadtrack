// SPDX-License-Identifier: MIT
/**
 * 调度与执行运行时配置表单模型（STEADTRACK-36 / STEADTRACK-38）。
 *
 * 管理员可保存 8 个运行时字段与全局执行模式（REMOTE_AGENT / LOCAL_MOCK）；
 * Token / 本地模拟状态等仍由服务端环境变量决定。
 * 校验范围与后端 AiConfigService 保持一致。
 */
import type {
  AiExecutorMode,
  AiExecutorRuntimeConfig,
  AiRuntimeConfigUpdateRequest,
} from '@/api/ai'

export interface AiRuntimeConfigForm {
  executorMode: AiExecutorMode
  leaseSeconds: number
  heartbeatIntervalSeconds: number
  executorHeartbeatTimeoutSeconds: number
  pollIntervalMs: number
  maxGlobalConcurrency: number
  scheduleEnabled: boolean
  scheduleTickMs: number
  scheduleMaxSlotsPerProject: number
}

export interface AiRuntimeConfigLimits {
  min: number
  max: number
  label: string
  unit: string
}

export const AI_RUNTIME_CONFIG_LIMITS: Record<
  Exclude<keyof AiRuntimeConfigForm, 'scheduleEnabled' | 'executorMode'>,
  AiRuntimeConfigLimits
> = {
  leaseSeconds: { min: 5, max: 3600, label: '租约时长', unit: '秒' },
  heartbeatIntervalSeconds: { min: 1, max: 3600, label: '心跳间隔', unit: '秒' },
  executorHeartbeatTimeoutSeconds: {
    min: 5,
    max: 3600,
    label: '执行器心跳超时',
    unit: '秒',
  },
  pollIntervalMs: { min: 500, max: 3600000, label: '调度轮询间隔', unit: '毫秒' },
  maxGlobalConcurrency: { min: 1, max: 100, label: '全局最大并发数', unit: '' },
  scheduleTickMs: { min: 500, max: 3600000, label: 'Cron 调度轮询间隔', unit: '毫秒' },
  scheduleMaxSlotsPerProject: {
    min: 1,
    max: 1000,
    label: '单项目单次最大槽位数',
    unit: '',
  },
}

function finiteOr(value: unknown, fallback: number): number {
  const num = typeof value === 'number' ? value : Number(value)
  return Number.isFinite(num) ? num : fallback
}

export function isAiExecutorMode(value: unknown): value is AiExecutorMode {
  return value === 'REMOTE_AGENT' || value === 'LOCAL_MOCK'
}

/** 未知模式回退 REMOTE_AGENT；已知模式优先于 localMock 标记。 */
function resolveExecutorMode(
  config: Pick<AiExecutorRuntimeConfig, 'mode' | 'localMock'>,
): AiExecutorMode {
  const mode = String(config.mode ?? '')
    .trim()
    .toUpperCase()
  if (isAiExecutorMode(mode)) {
    return mode
  }
  return config.localMock ? 'LOCAL_MOCK' : 'REMOTE_AGENT'
}

export function emptyAiRuntimeConfigForm(): AiRuntimeConfigForm {
  return {
    executorMode: 'REMOTE_AGENT',
    leaseSeconds: 60,
    heartbeatIntervalSeconds: 15,
    executorHeartbeatTimeoutSeconds: 45,
    pollIntervalMs: 2000,
    maxGlobalConcurrency: 10,
    scheduleEnabled: true,
    scheduleTickMs: 1000,
    scheduleMaxSlotsPerProject: 10,
  }
}

export function formFromExecutorRuntimeConfig(
  config: Pick<
    AiExecutorRuntimeConfig,
    | 'mode'
    | 'localMock'
    | 'leaseSeconds'
    | 'heartbeatIntervalSeconds'
    | 'executorHeartbeatTimeoutSeconds'
    | 'pollIntervalMs'
    | 'maxGlobalConcurrency'
    | 'scheduleEnabled'
    | 'scheduleTickMs'
    | 'scheduleMaxSlotsPerProject'
  >,
): AiRuntimeConfigForm {
  const defaults = emptyAiRuntimeConfigForm()
  return {
    executorMode: resolveExecutorMode(config),
    leaseSeconds: finiteOr(config.leaseSeconds, defaults.leaseSeconds),
    heartbeatIntervalSeconds: finiteOr(
      config.heartbeatIntervalSeconds,
      defaults.heartbeatIntervalSeconds,
    ),
    executorHeartbeatTimeoutSeconds: finiteOr(
      config.executorHeartbeatTimeoutSeconds,
      defaults.executorHeartbeatTimeoutSeconds,
    ),
    pollIntervalMs: finiteOr(config.pollIntervalMs, defaults.pollIntervalMs),
    maxGlobalConcurrency: finiteOr(config.maxGlobalConcurrency, defaults.maxGlobalConcurrency),
    scheduleEnabled: Boolean(config.scheduleEnabled),
    scheduleTickMs: finiteOr(config.scheduleTickMs, defaults.scheduleTickMs),
    scheduleMaxSlotsPerProject: finiteOr(
      config.scheduleMaxSlotsPerProject,
      defaults.scheduleMaxSlotsPerProject,
    ),
  }
}

/** 返回空串表示校验通过；否则返回首个错误提示。 */
export function validateAiRuntimeConfigForm(form: AiRuntimeConfigForm): string {
  if (!isAiExecutorMode(form.executorMode)) {
    return '执行模式必须为远程 Agent 或本地模拟'
  }
  for (const [key, limits] of Object.entries(AI_RUNTIME_CONFIG_LIMITS)) {
    const value = form[key as keyof typeof AI_RUNTIME_CONFIG_LIMITS]
    if (typeof value !== 'number' || !Number.isFinite(value) || !Number.isInteger(value)) {
      return `${limits.label}必须为整数（${limits.min}–${limits.max}${limits.unit ? ` ${limits.unit}` : ''}）`
    }
    if (value < limits.min || value > limits.max) {
      return `${limits.label}需在 ${limits.min}–${limits.max}${limits.unit ? ` ${limits.unit}` : ''}之间`
    }
  }
  return ''
}

export function runtimeConfigPayload(
  form: AiRuntimeConfigForm,
): AiRuntimeConfigUpdateRequest {
  return {
    executorMode: form.executorMode,
    leaseSeconds: form.leaseSeconds,
    heartbeatIntervalSeconds: form.heartbeatIntervalSeconds,
    executorHeartbeatTimeoutSeconds: form.executorHeartbeatTimeoutSeconds,
    pollIntervalMs: form.pollIntervalMs,
    maxGlobalConcurrency: form.maxGlobalConcurrency,
    scheduleEnabled: form.scheduleEnabled,
    scheduleTickMs: form.scheduleTickMs,
    scheduleMaxSlotsPerProject: form.scheduleMaxSlotsPerProject,
  }
}
