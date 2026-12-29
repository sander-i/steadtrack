// SPDX-License-Identifier: MIT
/**
 * 项目表单校验（FR-PROJ-01）：key 2–10 位大写字母，全局唯一，创建后不可修改。
 */
export const PROJECT_KEY_PATTERN = /^[A-Z]{2,10}$/

export function isValidProjectKey(value: string): boolean {
  return PROJECT_KEY_PATTERN.test(value)
}

/** 输入时即时清洗：转大写、去掉非字母、截断到 10 位。 */
export function normalizeProjectKey(value: string): string {
  return value
    .toUpperCase()
    .replace(/[^A-Z]/g, '')
    .slice(0, 10)
}
