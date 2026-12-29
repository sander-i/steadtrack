<script setup lang="ts">
import { computed, provide, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useQuery } from '@tanstack/vue-query'
import { fetchProject } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import { readRecent, rememberRecentProject } from '@/features/project/projectSwitch'
import {
  PROJECT_CONTEXT_KEY,
  type ProjectContext,
} from '@/features/project/useProjectContext'
import { useAuthStore } from '@/stores/auth'
import DefaultLayout from './DefaultLayout.vue'

/**
 * 项目作用域布局：只提供项目上下文。
 *
 * v3 起项目身份与二级导航移到全局布局的项目侧栏（DefaultLayout），
 * 页面本身不再渲染 hero / 页签导航，避免与侧栏重复表达同一个上下文。
 */
const route = useRoute()

const projectKey = computed(() => {
  const value = route.params.projectKey
  return typeof value === 'string' ? value : ''
})

const { data, isFetching, isError } = useQuery({
  queryKey: computed(() => qk.project(projectKey.value)),
  queryFn: () => fetchProject(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const project = computed(() => data.value ?? null)

const auth = useAuthStore()

/** localStorage 可能因隐私模式 / 策略不可访问，失败时静默降级。 */
function browserStorage(): Storage | undefined {
  try {
    return typeof window !== 'undefined' ? window.localStorage : undefined
  } catch {
    return undefined
  }
}

/**
 * 「最近访问」的唯一记录点：进入项目或切换 projectKey 时写入。
 *
 * 放在项目布局而不是切换器里，保证从项目列表卡片、侧栏、直接 URL 进入
 * 的项目同样会被记录；切换器只负责导航，避免同一次切换重复写入。
 * 项目详情尚未加载时用 key 兜底名称。
 */
watch(
  projectKey,
  (key) => {
    if (!key) {
      return
    }
    const storage = browserStorage()
    const userId = auth.user?.id ?? ''
    const name = project.value?.key === key ? project.value.name : undefined
    rememberRecentProject(storage, userId, readRecent(storage, userId), { key, name })
  },
  { immediate: true },
)

const context: ProjectContext = {
  projectKey,
  project,
  isFetching,
}
provide(PROJECT_CONTEXT_KEY, context)
</script>

<template>
  <DefaultLayout>
    <el-alert
      v-if="isError"
      class="project-load-alert"
      type="error"
      show-icon
      :closable="false"
      title="项目加载失败"
      description="请返回项目列表后重试；若持续失败，请联系系统管理员。"
    />
    <slot />
  </DefaultLayout>
</template>

<style scoped>
.project-load-alert {
  margin-bottom: 14px;
}
</style>
