// SPDX-License-Identifier: MIT
/**
 * 工作项快速预览（peek）URL 助手（M6 / 设计 §7.6）。
 *
 * <p>peek 作为 query 存在，关闭 / 刷新 / 分享都不会丢失当前列表上下文。</p>
 */
import { useRoute, useRouter } from 'vue-router'

export function usePeek(): { openPeek: (itemKey: string) => void } {
  const route = useRoute()
  const router = useRouter()

  function openPeek(itemKey: string): void {
    if (!itemKey) {
      return
    }
    void router.replace({
      query: { ...route.query, peek: itemKey },
    })
  }

  return { openPeek }
}
