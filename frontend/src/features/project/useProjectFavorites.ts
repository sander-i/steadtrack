// SPDX-License-Identifier: MIT
/**
 * 项目收藏（M6 / 设计 §7.2）：存于 `user_preference.extra.starredProjects`。
 *
 * 写入前读取当前 extra 再合并，避免覆盖通知偏好 / 保存视图等其它扩展键。
 */
import { computed, type ComputedRef } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import { fetchPreferences, updatePreferences } from '@/api/preferences'
import { qk } from '@/api/queryKeys'

const MAX_STARRED = 200

export function normalizeStarredProjects(value: unknown): string[] {
  if (!Array.isArray(value)) {
    return []
  }
  return value
    .filter((entry): entry is string => typeof entry === 'string' && entry.trim() !== '')
    .map((entry) => entry.trim())
    .slice(0, MAX_STARRED)
}

export function useProjectFavorites(): {
  starred: ComputedRef<string[]>
  isStarred: (key: string) => boolean
  toggle: (key: string) => void
  pending: ComputedRef<boolean>
} {
  const queryClient = useQueryClient()
  const prefsQuery = useQuery({
    queryKey: qk.preferences(),
    queryFn: fetchPreferences,
  })

  const starred = computed(() =>
    normalizeStarredProjects(prefsQuery.data.value?.extra?.starredProjects),
  )

  const mutation = useMutation({
    mutationFn: async (key: string) => {
      const current = await fetchPreferences()
      const list = normalizeStarredProjects(current.extra?.starredProjects)
      const exists = list.includes(key)
      const next = exists
        ? list.filter((entry) => entry !== key)
        : [key, ...list].slice(0, MAX_STARRED)
      await updatePreferences({ extra: { ...(current.extra ?? {}), starredProjects: next } })
      return { next, exists }
    },
    onSuccess: ({ exists }) => {
      void queryClient.invalidateQueries({ queryKey: qk.preferences() })
      ElMessage.success(exists ? '已取消收藏' : '已收藏项目')
    },
    onError: () => {
      ElMessage.error('收藏失败，请稍后重试')
    },
  })

  function isStarred(key: string): boolean {
    return starred.value.includes(key)
  }

  function toggle(key: string): void {
    if (!key || mutation.isPending.value) {
      return
    }
    mutation.mutate(key)
  }

  return {
    starred,
    isStarred,
    toggle,
    pending: computed(() => mutation.isPending.value),
  }
}
