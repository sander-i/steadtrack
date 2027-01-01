// SPDX-License-Identifier: MIT
/**
 * 迭代七阶段展示常量（与后端 IterationStatus 固定顺序一致）。
 *
 * 阶段启停由项目设置 `GET /projects/{key}/settings/iteration-stages` 决定；
 * 本文件只提供固定顺序、中文标签兜底与标签色调。
 */
import type { IterationStageCode, IterationStageSetting } from '@/api/iterations'

export interface IterationStageMeta {
  code: IterationStageCode
  label: string
  order: number
}

export const ITERATION_STAGES: ReadonlyArray<IterationStageMeta> = [
  { code: 'DEV', label: '开发', order: 1 },
  { code: 'SELF_TEST', label: '自测', order: 2 },
  { code: 'INTEGRATION_TEST', label: '集成测试', order: 3 },
  { code: 'PRODUCT_ACCEPTANCE', label: '用户/产品验收', order: 4 },
  { code: 'PRE_RELEASE_VERIFY', label: '预发验证', order: 5 },
  { code: 'GRAY', label: '灰度', order: 6 },
  { code: 'RELEASED', label: '上线', order: 7 },
]

const STAGE_LABEL_BY_CODE: Record<string, string> = Object.fromEntries(
  ITERATION_STAGES.map((stage) => [stage.code, stage.label]),
)

const STAGE_ORDER_BY_CODE: Record<string, number> = Object.fromEntries(
  ITERATION_STAGES.map((stage) => [stage.code, stage.order]),
)

const STAGE_TAG_TYPE: Record<string, 'info' | 'success' | 'primary' | 'warning'> = {
  DEV: 'info',
  SELF_TEST: 'info',
  INTEGRATION_TEST: 'warning',
  PRODUCT_ACCEPTANCE: 'warning',
  PRE_RELEASE_VERIFY: 'primary',
  GRAY: 'primary',
  RELEASED: 'success',
}

/** 阶段中文标签：优先后端 label，其次固定映射，未知代码原样返回。 */
export function iterationStageLabel(code: string | null | undefined, label?: string | null): string {
  if (label && label.trim()) {
    return label
  }
  if (!code) {
    return '—'
  }
  return STAGE_LABEL_BY_CODE[code] ?? code
}

export function iterationStageOrder(code: string): number {
  return STAGE_ORDER_BY_CODE[code] ?? 999
}

export function iterationStageTagType(code: string): 'info' | 'success' | 'primary' | 'warning' {
  return STAGE_TAG_TYPE[code] ?? 'info'
}

/** 按固定顺序归一化阶段设置（缺项用固定七阶段默认启用补齐）。 */
export function normalizeStageSettings(stages: IterationStageSetting[] | undefined): IterationStageSetting[] {
  const byCode = new Map<string, IterationStageSetting>()
  for (const stage of stages ?? []) {
    if (stage?.stageCode) {
      byCode.set(stage.stageCode, stage)
    }
  }
  return ITERATION_STAGES.map((meta) => {
    const found = byCode.get(meta.code)
    return {
      stageCode: meta.code,
      label: found?.label?.trim() || meta.label,
      order: meta.order,
      enabled: found ? found.enabled : true,
    }
  })
}
