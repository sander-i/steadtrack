// SPDX-License-Identifier: MIT
import { readonly, ref } from 'vue'

/**
 * 最近一次 API 错误的 traceId，用于错误提示 / 问题反馈（P1 接入业务后使用）。
 * P0 只提供最小可编译能力，不绑定任何业务。
 */
const currentTraceId = ref<string | null>(null)

export function useTraceId() {
  function setTraceId(traceId: string | null): void {
    currentTraceId.value = traceId
  }

  function resetTraceId(): void {
    currentTraceId.value = null
  }

  return {
    traceId: readonly(currentTraceId),
    setTraceId,
    resetTraceId,
  }
}
