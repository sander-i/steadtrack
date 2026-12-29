// SPDX-License-Identifier: MIT
import type { Router } from 'vue-router'
import { fetchProjectRole } from '@/api/projects'
import type { ProjectPermission, ProjectRole } from '@/api/types'
import { roleAllows } from '@/features/project/projectPermissions'
import { useAuthStore } from '@/stores/auth'
import { useSessionStore } from '@/stores/session'

/**
 * 路由守卫（架构 §7.2）。
 *
 * 1. 首次导航先尝试用 refresh Cookie 静默恢复会话；
 * 2. requiresAuth 且未登录 → `/login?redirect=`;
 * 3. 已登录访问 login → 回跳或 `/home`;
 * 4. systemAdmin 页校验 `auth.user.systemAdmin`;
 * 5. projectScoped 页调用 `/projects/{key}/my-role`（60s 内存缓存）并校验 meta.perm。
 *
 * 前端守卫只是 UX，不是安全边界；所有权限最终由后端 @PreAuthorize + service 判定。
 * 角色缓存按 userId + projectKey 隔离，避免同浏览器切换账号后串用。
 */
const ROLE_TTL_MS = 60_000

interface CachedRole {
  role: ProjectRole
  at: number
}

const roleCache = new Map<string, CachedRole>()

async function resolveProjectRole(
  projectKey: string,
  userId: string,
): Promise<ProjectRole | null> {
  const cacheKey = `${userId}:${projectKey}`
  const cached = roleCache.get(cacheKey)
  if (cached && Date.now() - cached.at < ROLE_TTL_MS) {
    return cached.role
  }
  try {
    const { role } = await fetchProjectRole(projectKey)
    roleCache.set(cacheKey, { role, at: Date.now() })
    return role
  } catch {
    // 非成员（3010/403）、项目不存在（3001/404）或网络失败都视为不可进入。
    return null
  }
}

export function installGuards(router: Router): void {
  router.beforeEach(async (to) => {
    const auth = useAuthStore()

    if (!auth.restored) {
      const session = useSessionStore()
      await session.restore()
    }

    if (to.meta.requiresAuth && !auth.isAuthenticated) {
      return { name: 'login', query: { redirect: to.fullPath } }
    }

    if (to.name === 'login' && auth.isAuthenticated) {
      const redirect = to.query.redirect
      if (typeof redirect === 'string' && redirect.startsWith('/')) {
        return redirect
      }
      return { name: 'home' }
    }

    if (to.meta.systemAdmin && !auth.isSystemAdmin) {
      return { name: 'project-list' }
    }

    if (to.meta.projectScoped) {
      const rawKey = to.params.projectKey
      const projectKey = typeof rawKey === 'string' ? rawKey : ''
      if (!projectKey) {
        return { name: 'project-list' }
      }
      const role = await resolveProjectRole(projectKey, auth.user?.id ?? 'anonymous')
      if (!role) {
        return { name: 'project-list' }
      }
      const required = to.meta.perm as ProjectPermission | undefined
      if (required && !roleAllows(role, required)) {
        return { name: 'project-list' }
      }
    }

    return true
  })
}
