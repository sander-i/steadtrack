// SPDX-License-Identifier: MIT
/**
 * 项目作用域上下文：由 ProjectLayout 提供，设置页各面板消费。
 *
 * 项目 key 仍以路由参数为唯一事实来源（架构 §7.4.3），这里只做透传。
 */
import { inject, type ComputedRef, type InjectionKey, type Ref } from 'vue'
import type { ProjectResponse } from '@/api/projects'

export interface ProjectContext {
  projectKey: ComputedRef<string>
  project: ComputedRef<ProjectResponse | null>
  isFetching: Ref<boolean>
}

export const PROJECT_CONTEXT_KEY: InjectionKey<ProjectContext> = Symbol('steadtrack-project-context')

export function useProjectContext(): ProjectContext {
  const context = inject(PROJECT_CONTEXT_KEY)
  if (!context) {
    throw new Error('useProjectContext 必须在 ProjectLayout 内使用')
  }
  return context
}
