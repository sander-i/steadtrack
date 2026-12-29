// SPDX-License-Identifier: MIT
/**
 * 搜索关键字防抖（FR-USER-01）。
 *
 * 与 `ProjectListView.vue` 的 300ms 防抖保持同一模式：
 * - `keywordDraft` 跟随输入框实时变化，供 `v-model` 使用；
 * - `appliedKeyword` 延迟落地，只有它进入 queryKey / 请求参数；
 * - 清空输入（含纯空白）立即落地，不等待防抖；
 * - `applyKeyword()` 供回车 / 清空按钮调用，跳过剩余防抖立即搜索。
 */
import { getCurrentScope, onScopeDispose, ref, watch, type Ref } from 'vue'

export const KEYWORD_DEBOUNCE_MS = 300

export interface UseDebouncedKeywordOptions {
  /** 防抖窗口，默认 300ms。 */
  delay?: number
  /** `appliedKeyword` 落地前调用（如关键字变化时重置页码）。 */
  onApply?: () => void
}

export interface DebouncedKeyword {
  /** 输入框绑定值，每次按键即时变化。 */
  keywordDraft: Ref<string>
  /** 防抖后的关键字，用于查询。 */
  appliedKeyword: Ref<string>
  /** 跳过防抖，立即应用当前输入。 */
  applyKeyword: () => void
}

export function useDebouncedKeyword(
  options: UseDebouncedKeywordOptions = {},
): DebouncedKeyword {
  const delay = options.delay ?? KEYWORD_DEBOUNCE_MS
  const keywordDraft = ref('')
  const appliedKeyword = ref('')
  let timer: ReturnType<typeof setTimeout> | undefined

  function clearTimer(): void {
    if (timer !== undefined) {
      clearTimeout(timer)
      timer = undefined
    }
  }

  function apply(next: string): void {
    clearTimer()
    options.onApply?.()
    appliedKeyword.value = next.trim()
  }

  function applyKeyword(): void {
    apply(keywordDraft.value)
  }

  watch(keywordDraft, (value) => {
    clearTimer()
    // 清空输入立即生效：等待 300ms 只会让列表停在旧结果上。
    if (value.trim() === '') {
      apply('')
      return
    }
    timer = setTimeout(() => {
      timer = undefined
      apply(value)
    }, delay)
  })

  // 纯函数式调用（单测）没有 scope，此时无需注册清理。
  if (getCurrentScope()) {
    onScopeDispose(clearTimer)
  }

  return { keywordDraft, appliedKeyword, applyKeyword }
}
