// SPDX-License-Identifier: MIT
import type { RouteRecordRaw } from 'vue-router'

/**
 * 路由表：P0 骨架 + P1 认证与用户。
 * 其余业务路由按阶段计划在 P2+ 启用（见文件末尾注释）。
 */
export const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/features/auth/LoginView.vue'),
    meta: {
      requiresAuth: false,
      projectScoped: false,
      layout: 'auth',
    },
  },
  {
    path: '/',
    name: 'root',
    redirect: { name: 'home' },
  },
  {
    path: '/home',
    name: 'home',
    component: () => import('@/features/home/HomeView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      menu: true,
      menuTitle: '工作台',
      menuIcon: 'i-carbon-home',
      menuOrder: 0,
    },
  },
  {
    path: '/my-work',
    name: 'my-work',
    component: () => import('@/features/workitem/MyWorkView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      menu: true,
      menuTitle: '我的工作项',
      menuIcon: 'i-carbon-task',
      menuOrder: 1,
    },
  },
  {
    path: '/projects',
    name: 'project-list',
    component: () => import('@/features/project/ProjectListView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      menu: true,
      menuTitle: '项目',
      menuIcon: 'i-carbon-folder',
      menuOrder: 10,
    },
  },
  {
    // 项目默认落到概览；未实现详情时降级到工作项列表。
    path: '/projects/:projectKey',
    name: 'project-home-redirect',
    redirect: (to) => ({
      name: 'project-overview',
      params: { projectKey: String(to.params.projectKey ?? '') },
    }),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
    },
  },
  {
    path: '/projects/:projectKey/overview',
    name: 'project-overview',
    component: () => import('@/features/project/ProjectOverviewView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menu: true,
      menuTitle: '概览',
      menuIcon: 'i-carbon-home',
      menuOrder: 5,
    },
  },
  {
    path: '/projects/:projectKey/board',
    name: 'project-board',
    component: () => import('@/features/board/BoardView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menu: true,
      menuTitle: '看板',
      menuIcon: 'i-carbon-dashboard',
      menuOrder: 20,
    },
  },
  {
    path: '/projects/:projectKey/items',
    name: 'project-items',
    component: () => import('@/features/workitem/ItemListView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menu: true,
      menuTitle: '工作项',
      menuIcon: 'i-carbon-list',
      menuOrder: 10,
    },
  },
  {
    path: '/projects/:projectKey/items/:itemKey',
    name: 'project-item-detail',
    component: () => import('@/features/workitem/ItemDetailView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menuTitle: '工作项',
    },
  },
  {
    path: '/projects/:projectKey/settings',
    name: 'project-settings',
    component: () => import('@/features/project/ProjectSettingsView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      // 项目成员均可进入；页签级权限（MANAGE_PROJECT / MANAGE_ITERATION）在页面内判定。
      perm: 'VIEW',
      layout: 'project',
      menu: true,
      menuTitle: '项目设置',
      menuIcon: 'i-carbon-settings',
      menuOrder: 40,
    },
  },
  {
    path: '/ai-automation',
    name: 'ai-automation',
    component: () => import('@/features/ai/AiAutomationPoolView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      menu: true,
      menuTitle: 'AI 自动化',
      menuIcon: 'i-carbon-ai-status',
      menuOrder: 15,
    },
  },
  {
    path: '/stats',
    name: 'stats',
    component: () => import('@/features/stats/StatsView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      menu: true,
      menuTitle: '统计',
      menuIcon: 'i-carbon-chart-line',
      menuOrder: 30,
    },
  },
  {
    path: '/projects/:projectKey/iterations',
    name: 'project-iterations',
    component: () => import('@/features/project/ProjectIterationsView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menu: true,
      menuTitle: '迭代',
      menuIcon: 'i-carbon-calendar',
      menuOrder: 25,
    },
  },
  {
    path: '/projects/:projectKey/releases',
    name: 'project-releases',
    component: () => import('@/features/release/ProjectReleasesView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menu: true,
      menuTitle: '发布',
      menuIcon: 'i-carbon-rocket',
      menuOrder: 28,
    },
  },
  {
    path: '/projects/:projectKey/releases/:releaseId',
    name: 'project-release-detail',
    component: () => import('@/features/release/ReleaseDetailView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menuTitle: '发布',
    },
  },
  {
    path: '/projects/:projectKey/stats',
    name: 'project-stats',
    component: () => import('@/features/stats/StatsView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: true,
      perm: 'VIEW',
      layout: 'project',
      menu: true,
      menuTitle: '统计',
      menuIcon: 'i-carbon-chart-line',
      menuOrder: 30,
    },
  },
  {
    path: '/users',
    name: 'user-list',
    component: () => import('@/features/user/UserListView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      systemAdmin: true,
      menu: true,
      menuTitle: '用户',
      menuIcon: 'i-carbon-user',
      menuOrder: 90,
    },
  },
  {
    path: '/me',
    name: 'profile',
    component: () => import('@/features/user/ProfileView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
    },
  },
  {
    path: '/api-tokens',
    name: 'api-tokens',
    component: () => import('@/features/user/ApiTokenView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
    },
  },
  {
    path: '/notifications',
    name: 'notifications',
    component: () => import('@/features/notification/NotificationListView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      menu: false,
      menuTitle: '收件箱',
      menuIcon: 'i-carbon-notification',
      menuOrder: 80,
    },
  },
  {
    // 兼容旧链接；收件箱与通知是同一页面。
    path: '/inbox',
    name: 'inbox',
    component: () => import('@/features/notification/NotificationListView.vue'),
    meta: {
      requiresAuth: true,
      projectScoped: false,
      layout: 'default',
      menu: true,
      menuTitle: '收件箱',
      menuIcon: 'i-carbon-notification',
      menuOrder: 80,
    },
  },

  // ---------------------------------------------------------------------------
  // 后续阶段按架构 §7.2 启用（当前不注册）：
  // /projects/:projectKey               P4 项目首页 ProjectHomeView（当前重定向到工作项列表）
  // /projects/:projectKey/members       P2 已合并进 ProjectSettingsView 页签，不单独注册
  // /projects/:projectKey/states        P2 已合并进 ProjectSettingsView 页签，不单独注册
  // ---------------------------------------------------------------------------

  {
    path: '/:pathMatch(.*)*',
    name: 'not-found',
    component: () => import('@/components/NotFoundView.vue'),
    meta: {
      requiresAuth: false,
      projectScoped: false,
      layout: 'default',
    },
  },
]
