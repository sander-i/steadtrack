// SPDX-License-Identifier: MIT
import { createRouter, createWebHistory } from 'vue-router'
import type { ProjectPermission } from '@/api/types'
import { installGuards } from './guards'
import { routes } from './routes'

declare module 'vue-router' {
  interface RouteMeta {
    /** 是否需要登录（P0 仅保留元数据，守卫 P1 启用） */
    requiresAuth?: boolean
    /** 是否项目作用域路由 */
    projectScoped?: boolean
    /** 项目级权限要求（架构 §5.2） */
    perm?: ProjectPermission
    /** 系统管理员专属页 */
    systemAdmin?: boolean
    /** 布局选择：App.vue 按此渲染对应 layout */
    layout?: 'default' | 'auth' | 'project'
    /** 侧栏菜单派生字段（架构 §7.3） */
    menu?: boolean
    menuTitle?: string
    menuIcon?: string
    menuOrder?: number
  }
}

export const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
  scrollBehavior: () => ({ top: 0 }),
})

installGuards(router)

export default router
