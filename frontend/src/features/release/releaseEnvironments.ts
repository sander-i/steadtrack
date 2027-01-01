// SPDX-License-Identifier: MIT
/**
 * 联合迭代发布环境映射与分组（纯函数，无副作用）。
 *
 * 环境复用项目「迭代阶段」设置（GET /projects/{key}/settings/iteration-stages），
 * 不新建独立环境模型。固定映射：
 *   INTEGRATION_TEST -> sit（集成测试）
 *   PRODUCT_ACCEPTANCE -> uat（用户验收）
 *   PRE_RELEASE_VERIFY -> pre（预发部署）
 *   RELEASED -> pro（线上部署）
 *
 * 预留说明（用户外部账号绑定）：后续如需按 GitLab 等外部平台展示「我的 MR / 我的流水线」，
 * 计划通过 OAuth 绑定用户外部账号并保存映射关系；第一版不实现 OAuth，不引入任何 OAuth
 * 配置或密钥，本模块只做基于现有迭代阶段与数据字段的只读展示。
 */
import type { IterationStageSetting } from '@/api/iterations'
import { iterationStageLabel, normalizeStageSettings } from '@/features/project/iterationStage'

export type ReleaseEnvironmentCode = 'sit' | 'uat' | 'pre' | 'pro'

export type ReleaseEnvironmentStageCode =
  | 'INTEGRATION_TEST'
  | 'PRODUCT_ACCEPTANCE'
  | 'PRE_RELEASE_VERIFY'
  | 'RELEASED'

export interface ReleaseEnvironmentMeta {
  stageCode: ReleaseEnvironmentStageCode
  code: ReleaseEnvironmentCode
  label: string
  tagTone: 'warning' | 'primary' | 'success'
}

/** 固定环境映射（顺序即展示顺序）。 */
export const RELEASE_ENVIRONMENTS: readonly ReleaseEnvironmentMeta[] = [
  { stageCode: 'INTEGRATION_TEST', code: 'sit', label: '集成测试', tagTone: 'warning' },
  { stageCode: 'PRODUCT_ACCEPTANCE', code: 'uat', label: '用户验收', tagTone: 'warning' },
  { stageCode: 'PRE_RELEASE_VERIFY', code: 'pre', label: '预发部署', tagTone: 'primary' },
  { stageCode: 'RELEASED', code: 'pro', label: '线上部署', tagTone: 'success' },
]

const ENV_BY_STAGE: Record<string, ReleaseEnvironmentMeta> = Object.fromEntries(
  RELEASE_ENVIRONMENTS.map((env) => [env.stageCode, env]),
)

export const UNGROUPED_RELEASE_KEY = 'unassigned'

/** 阶段代码对应环境元信息；不在四个环境映射内（含 DEV/SELF_TEST/GRAY/null）返回 null。 */
export function resolveReleaseEnvironment(
  stage: string | null | undefined,
): ReleaseEnvironmentMeta | null {
  const key = stage?.trim()
  if (!key) {
    return null
  }
  return ENV_BY_STAGE[key] ?? null
}

/** 环境展示文本，如「集成测试 sit」。 */
export function releaseEnvironmentText(env: ReleaseEnvironmentMeta): string {
  return `${env.label} ${env.code}`
}

export interface ReleaseStageBadge {
  text: string
  env: ReleaseEnvironmentMeta | null
  tone: 'warning' | 'primary' | 'success' | 'info'
  disabled: boolean
}

/**
 * 卡片/详情用阶段徽标：
 * - 映射内且阶段启用：环境中文标签 + 编码（如「集成测试 sit」）；
 * - 映射内但阶段已禁用：仅显示阶段名（已禁用），不冒充环境；
 * - 其他阶段（DEV/SELF_TEST/GRAY 或未知）：显示阶段名，不归入环境；
 * - 无阶段返回 null。
 */
export function releaseStageBadge(
  stage: string | null | undefined,
  stages?: IterationStageSetting[] | null,
): ReleaseStageBadge | null {
  const raw = stage?.trim()
  if (!raw) {
    return null
  }
  const settings = normalizeStageSettings(stages ?? undefined)
  const isEnabled = settings.find((s) => s.stageCode === raw)?.enabled ?? false
  const env = resolveReleaseEnvironment(raw)
  if (env && isEnabled) {
    return {
      text: releaseEnvironmentText(env),
      env,
      tone: env.tagTone,
      disabled: false,
    }
  }
  if (env) {
    return {
      text: `${iterationStageLabel(raw)}（已禁用）`,
      env: null,
      tone: 'info',
      disabled: true,
    }
  }
  return {
    text: `阶段：${iterationStageLabel(raw)}`,
    env: null,
    tone: 'info',
    disabled: false,
  }
}

export interface ReleaseEnvironmentGroup<T> {
  key: string
  label: string
  env: ReleaseEnvironmentMeta | null
  items: T[]
}

export interface ReleaseEnvironmentSource {
  iterationStage: string | null
}

/**
 * 按环境分组展示：仅渲染项目启用的环境分组；禁用环境不单独成组。
 * 未关联迭代、阶段不在四个环境映射内、或所属阶段已禁用的记录统一落入「未关联环境」分组，不丢失。
 */
export function groupReleasesByEnvironment<T extends ReleaseEnvironmentSource>(
  items: T[],
  stages?: IterationStageSetting[] | null,
): ReleaseEnvironmentGroup<T>[] {
  const settings = normalizeStageSettings(stages ?? undefined)
  const enabledStages = new Set(settings.filter((s) => s.enabled).map((s) => s.stageCode))

  const buckets = new Map<string, T[]>()
  for (const env of RELEASE_ENVIRONMENTS) {
    buckets.set(env.code, [])
  }
  const ungrouped: T[] = []

  for (const item of items) {
    const env = resolveReleaseEnvironment(item.iterationStage)
    if (env && enabledStages.has(env.stageCode)) {
      buckets.get(env.code)?.push(item)
    } else {
      ungrouped.push(item)
    }
  }

  const groups: ReleaseEnvironmentGroup<T>[] = []
  for (const env of RELEASE_ENVIRONMENTS) {
    if (!enabledStages.has(env.stageCode)) {
      continue
    }
    const bucket = buckets.get(env.code) ?? []
    if (bucket.length === 0) {
      continue
    }
    groups.push({
      key: env.code,
      label: releaseEnvironmentText(env),
      env,
      items: bucket,
    })
  }
  if (ungrouped.length > 0) {
    groups.push({
      key: UNGROUPED_RELEASE_KEY,
      label: '未关联环境',
      env: null,
      items: ungrouped,
    })
  }
  return groups
}
