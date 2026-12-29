<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useQuery, useQueryClient } from '@tanstack/vue-query'
import { storeToRefs } from 'pinia'
import { ElMessage } from 'element-plus'
import { RouterLink, useRoute, useRouter } from 'vue-router'
import { fetchUnreadCount } from '@/api/notifications'
import { listIterations, type IterationRecord } from '@/api/iterations'
import { fetchProject } from '@/api/projects'
import { listJointIterations } from '@/api/releases'
import { notificationKeys, iterationKeys, qk } from '@/api/queryKeys'
import { getRememberedReleaseKey, releaseKeys } from '@/features/release/releaseQueryKeys'
import { formatCount } from '@/features/project/projectFormat'
import NotificationBell from '@/features/notification/NotificationBell.vue'
import { unreadBadgeText } from '@/features/notification/notificationFormat'
import ProjectSwitcher from '@/features/project/ProjectSwitcher.vue'
import ItemPeek from '@/features/workitem/ItemPeek.vue'
import QuickCreateDialog from '@/features/workitem/QuickCreateDialog.vue'
import { usePeek } from '@/features/workitem/usePeek'
import { useAuthStore } from '@/stores/auth'
import { useSessionStore } from '@/stores/session'
import { useUiStore } from '@/stores/ui'

interface RailItem {
  label: string
  icon: string
  to: string
  systemAdmin?: boolean
}

interface SideItem {
  label: string
  icon: string
  to: string
  count?: string
}

interface Crumb {
  label: string
  to?: string
}

const ui = useUiStore()
const auth = useAuthStore()
const session = useSessionStore()
const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()
const { sidebarCollapsed, mobileNavOpen, theme } = storeToRefs(ui)
const isDarkTheme = computed(() => theme.value === 'dark')

// ---------------------------------------------------------------------------
// 项目上下文
// ---------------------------------------------------------------------------
const currentProjectKey = computed(() => {
  const value = route.params.projectKey
  return typeof value === 'string' ? value : ''
})

const { data: routeProject } = useQuery({
  queryKey: computed(() => qk.project(currentProjectKey.value)),
  queryFn: () => fetchProject(currentProjectKey.value),
  enabled: computed(() => auth.isAuthenticated && Boolean(currentProjectKey.value)),
})

const currentProject = computed(() => routeProject.value ?? null)
const isArchived = computed(() => currentProject.value?.status === 'ARCHIVED')

const switchKey = computed(() => {
  const key = currentProject.value?.key ?? currentProjectKey.value
  return key.slice(0, 3) || '全'
})
const switchName = computed(
  () => currentProject.value?.name ?? (currentProjectKey.value ? '加载中…' : '全部项目'),
)
const switchHint = computed(() =>
  currentProjectKey.value ? (isArchived.value ? '已归档 · 只读' : '切换项目') : '选择一个项目',
)

const completion = computed(() => {
  const project = currentProject.value
  const total = project?.itemCount ?? 0
  const done = project?.doneItemCount ?? 0
  if (total <= 0) {
    return { percent: 0, done: 0, total: 0 }
  }
  return {
    percent: Math.round((done / total) * 100),
    done,
    total,
  }
})

/** 当前迭代（侧栏底部卡）：项目内最多一个 ACTIVE。 */
const { data: iterationsData } = useQuery({
  queryKey: computed(() => iterationKeys.list(currentProjectKey.value)),
  queryFn: () => listIterations(currentProjectKey.value),
  enabled: computed(() => auth.isAuthenticated && Boolean(currentProjectKey.value)),
})
const activeIteration = computed<IterationRecord | null>(() => {
  const list = iterationsData.value ?? []
  return list.find((iteration) => iteration.status === 'ACTIVE') ?? null
})
const iterationPercent = computed(() => {
  const iteration = activeIteration.value
  if (!iteration || iteration.itemTotal <= 0) {
    return 0
  }
  return Math.round((iteration.itemDone / iteration.itemTotal) * 100)
})
const iterationRemainingDays = computed(() => {
  const end = activeIteration.value?.endDate
  if (!end) {
    return null
  }
  const today = new Date()
  const target = new Date(`${end}T00:00:00`)
  return Math.ceil((target.getTime() - today.getTime()) / 86_400_000)
})

async function copyKey(): Promise<void> {
  const key = currentProject.value?.key
  if (!key) {
    return
  }
  try {
    await navigator.clipboard.writeText(key)
    ElMessage.success(`已复制项目 key：${key}`)
  } catch {
    ElMessage.error('复制失败，请手动选择项目 key')
  }
}

// ---------------------------------------------------------------------------
// 导航：全局图标栏 + 项目二级侧栏（v3 布局）
// ---------------------------------------------------------------------------
const railItems = computed<RailItem[]>(() => {
  const items: RailItem[] = [
    { label: '工作台', icon: 'i-carbon-home', to: '/home' },
    { label: '收件箱', icon: 'i-carbon-notification', to: '/inbox' },
    { label: '项目', icon: 'i-carbon-folder', to: '/projects' },
    { label: 'AI 自动化', icon: 'i-carbon-ai-status', to: '/ai-automation' },
    { label: '团队报表', icon: 'i-carbon-chart-line', to: '/stats' },
    { label: '用户管理', icon: 'i-carbon-user-multiple', to: '/users', systemAdmin: true },
  ]
  return items.filter((item) => !item.systemAdmin || auth.isSystemAdmin)
})

const activeReleasesCountQuery = useQuery({
  queryKey: computed(() =>
    releaseKeys.list(currentProjectKey.value, {
      status: ['DRAFT', 'ACTIVE', 'FROZEN', 'QUEUED', 'PUBLISHING'],
      page: 1,
      size: 1,
    }),
  ),
  queryFn: () =>
    listJointIterations(
      currentProjectKey.value,
      { status: ['DRAFT', 'ACTIVE', 'FROZEN', 'QUEUED', 'PUBLISHING'], page: 1, size: 1 },
      { silentError: true },
    ),
  enabled: computed(() => auth.isAuthenticated && Boolean(currentProjectKey.value)),
  staleTime: 30_000,
  retry: false,
})
const activeReleaseCount = computed(() => activeReleasesCountQuery.data.value?.total ?? 0)

const sideItems = computed<SideItem[]>(() => {
  const key = currentProjectKey.value
  if (!key) {
    return []
  }
  return [
    { label: '概览', icon: 'i-carbon-home', to: `/projects/${key}/overview` },
    {
      label: '工作项',
      icon: 'i-carbon-list',
      to: `/projects/${key}/items`,
      count: currentProject.value ? formatCount(currentProject.value.itemCount) : '',
    },
    { label: '看板', icon: 'i-carbon-dashboard', to: `/projects/${key}/board` },
    { label: '迭代', icon: 'i-carbon-calendar', to: `/projects/${key}/iterations` },
    {
      label: '发布',
      icon: 'i-carbon-rocket',
      to: `/projects/${key}/releases`,
      count: activeReleaseCount.value > 0 ? formatCount(activeReleaseCount.value) : '',
    },
    { label: '报表', icon: 'i-carbon-chart-line', to: `/projects/${key}/stats` },
    { label: '项目设置', icon: 'i-carbon-settings', to: `/projects/${key}/settings` },
  ]
})

const crumbs = computed<Crumb[]>(() => {
  const menuTitle = typeof route.meta.menuTitle === 'string' ? route.meta.menuTitle : ''
  if (!currentProjectKey.value) {
    if (route.name === 'home') {
      return [{ label: '工作台' }]
    }
    if (route.name === 'my-work') {
      return [{ label: '我的工作项' }]
    }
    if (route.name === 'inbox' || route.name === 'notifications') {
      return [{ label: '收件箱' }]
    }
    if (route.name === 'stats') {
      return [{ label: '团队报表' }]
    }
    if (route.name === 'ai-automation') {
      return [{ label: 'AI 自动化' }]
    }
    const list: Crumb[] = [{ label: '项目', to: '/projects' }]
    if (menuTitle && menuTitle !== '项目') {
      list.push({ label: menuTitle })
    } else if (!menuTitle && route.name === 'profile') {
      list.push({ label: '个人资料' })
    }
    return list
  }
  const list: Crumb[] = [
    { label: '项目', to: '/projects' },
    {
      label: currentProject.value?.name ?? currentProjectKey.value,
      to: `/projects/${currentProjectKey.value}/overview`,
    },
  ]
  if (menuTitle) {
    if (route.name === 'project-release-detail') {
      list.push({
        label: menuTitle,
        to: `/projects/${currentProjectKey.value}/releases`,
      })
    } else {
      list.push({ label: menuTitle })
    }
  }
  if (route.name === 'project-item-detail' && typeof route.params.itemKey === 'string') {
    list.push({ label: route.params.itemKey })
  }
  if (route.name === 'project-release-detail' && typeof route.params.releaseId === 'string') {
    list.push({ label: getRememberedReleaseKey(route.params.releaseId) ?? '发布详情' })
  }
  return list
})

function isActive(to: string): boolean {
  if (to === '/inbox' && route.name === 'notifications') {
    return true
  }
  if (
    route.name === 'project-release-detail' &&
    currentProjectKey.value &&
    to === `/projects/${currentProjectKey.value}/releases`
  ) {
    return true
  }
  return route.path === to || route.path.startsWith(`${to}/`)
}

// ---------------------------------------------------------------------------
// 项目切换面板
// ---------------------------------------------------------------------------
const switchOpen = ref(false)
const quickCreateOpen = ref(false)
const { openPeek } = usePeek()

function openSwitcher(): void {
  switchOpen.value = true
}

function closeSwitcher(): void {
  switchOpen.value = false
}

/** Ctrl/⌘ + K 打开面板；Esc 关闭窄屏抽屉；C / G 序列 / 斜杠快捷键。 */
function isEditableTarget(target: EventTarget | null): boolean {
  const element = target as HTMLElement | null
  if (!element) {
    return false
  }
  const tag = element.tagName
  return (
    tag === 'INPUT' ||
    tag === 'TEXTAREA' ||
    tag === 'SELECT' ||
    element.isContentEditable
  )
}

let gPressedAt = 0

function onGlobalKeydown(event: KeyboardEvent): void {
  if (event.key === 'Escape' && mobileNavOpen.value) {
    ui.closeMobileNav()
    return
  }
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'k') {
    event.preventDefault()
    openSwitcher()
    return
  }
  if (isEditableTarget(event.target) || event.ctrlKey || event.metaKey || event.altKey) {
    return
  }
  if (event.key.toLowerCase() === 'c') {
    event.preventDefault()
    quickCreateOpen.value = true
    return
  }
  if (event.key.toLowerCase() === 'g') {
    gPressedAt = Date.now()
    return
  }
  if (Date.now() - gPressedAt < 1200) {
    const key = event.key.toLowerCase()
    const target =
      key === 'h'
        ? '/home'
        : key === 'm'
          ? '/my-work'
          : key === 'p'
            ? '/projects'
            : key === 'i'
              ? '/inbox'
              : ''
    if (target) {
      event.preventDefault()
      gPressedAt = 0
      void router.push(target)
    }
    return
  }
  if (event.key === '/') {
    const search = document.querySelector<HTMLInputElement>(
      '.filterbar__keyword input, .mywork-search input, .board-toolbar__keyword input, input[placeholder="搜索项目名称或 key"]',
    )
    if (search) {
      event.preventDefault()
      search.focus()
    }
  }
}

const mobileNavMedia =
  typeof window !== 'undefined' && typeof window.matchMedia === 'function'
    ? window.matchMedia('(max-width: 1023.98px)')
    : null

function onMobileNavMediaChange(event: MediaQueryListEvent): void {
  if (!event.matches) {
    ui.closeMobileNav()
  }
}

watch(
  () => route.fullPath,
  () => ui.closeMobileNav(),
)

onMounted(() => {
  document.addEventListener('keydown', onGlobalKeydown)
  mobileNavMedia?.addEventListener('change', onMobileNavMediaChange)
})

onBeforeUnmount(() => {
  document.removeEventListener('keydown', onGlobalKeydown)
  mobileNavMedia?.removeEventListener('change', onMobileNavMediaChange)
})

// ---------------------------------------------------------------------------
// 账号
// ---------------------------------------------------------------------------
const unreadQuery = useQuery({
  queryKey: notificationKeys.unreadCount(),
  queryFn: fetchUnreadCount,
  refetchInterval: 60_000,
})
const railUnread = computed(() => unreadBadgeText(unreadQuery.data.value?.unread ?? 0))

const userName = computed(() => auth.user?.displayName ?? '未登录')
const userInitial = computed(() => (auth.user?.displayName ?? '?').slice(0, 1))
const userAvatarUrl = computed(() => auth.user?.avatarUrl ?? null)
const userRole = computed(() => {
  if (!auth.user) {
    return '未登录'
  }
  return auth.user.systemAdmin ? '系统管理员' : '普通用户'
})

async function onLogout(): Promise<void> {
  await session.logout()
  queryClient.clear()
  await router.replace({ name: 'login' })
}

function onUserCommand(command: string): void {
  if (command === 'profile') {
    void router.push({ name: 'profile' })
    return
  }
  if (command === 'apiTokens') {
    void router.push({ name: 'api-tokens' })
    return
  }
  if (command === 'users') {
    void router.push({ name: 'user-list' })
    return
  }
  if (command === 'logout') {
    void onLogout()
  }
}
</script>

<template>
  <div
    class="app-shell"
    :class="{
      'is-collapsed': sidebarCollapsed,
      'mobile-nav-open': mobileNavOpen,
      'has-side': Boolean(currentProjectKey) && !sidebarCollapsed,
    }"
  >
    <!-- 全局图标栏 -->
    <aside class="rail" aria-label="全局导航">
      <RouterLink class="rail__logo" to="/projects" aria-label="SteadTrack SteadTrack 首页">笃</RouterLink>

      <nav class="rail__nav">
        <RouterLink
          v-for="item in railItems"
          :key="item.to"
          :to="item.to"
          class="rail__item"
          :class="{ 'is-active': isActive(item.to) }"
          :data-tip="item.label"
          :aria-label="item.label"
        >
          <span class="rail__icon" :class="item.icon" />
          <span
            v-if="item.to === '/notifications' && railUnread"
            class="rail__badge"
            aria-hidden="true"
          >
            {{ railUnread }}
          </span>
        </RouterLink>
      </nav>

      <div class="rail__spacer" />

      <!-- 折叠按钮常驻：全局页切换的是偏好，进入项目后立即生效 -->
      <button
        class="rail__item rail__toggle"
        type="button"
        :aria-label="sidebarCollapsed ? '展开项目侧栏' : '收起项目侧栏'"
        :data-tip="
          currentProjectKey
            ? sidebarCollapsed
              ? '展开项目侧栏'
              : '收起项目侧栏'
            : sidebarCollapsed
              ? '项目侧栏：已收起（进入项目后生效）'
              : '项目侧栏：展开（进入项目后生效）'
        "
        @click="ui.toggleSidebar()"
      >
        <span
          class="rail__icon"
          :class="sidebarCollapsed ? 'i-carbon-side-panel-open' : 'i-carbon-side-panel-close'"
        />
      </button>

      <el-popover trigger="click" placement="right-end" :width="340" popper-class="help-popover">
        <template #reference>
          <button class="rail__item" type="button" aria-label="帮助" data-tip="快捷键与帮助">
            <span class="rail__icon i-carbon-help" />
          </button>
        </template>
        <div class="help-panel">
          <p class="help-panel__title">快捷键与常用操作</p>
          <dl class="help-panel__list">
            <div class="help-panel__row">
              <dt><kbd>Ctrl</kbd><span>/</span><kbd>⌘</kbd><span>+</span><kbd>K</kbd></dt>
              <dd>打开命令面板：搜索工作项 / 项目，或执行操作</dd>
            </div>
            <div class="help-panel__row">
              <dt><kbd>C</kbd></dt>
              <dd>快速新建工作项（输入框内不触发）</dd>
            </div>
            <div class="help-panel__row">
              <dt><kbd>G</kbd> <kbd>H</kbd> / <kbd>M</kbd> / <kbd>P</kbd> / <kbd>I</kbd></dt>
              <dd>依次按键跳转：工作台 / 我的工作项 / 项目 / 收件箱</dd>
            </div>
            <div class="help-panel__row">
              <dt><kbd>/</kbd></dt>
              <dd>聚焦当前页搜索框</dd>
            </div>
            <div class="help-panel__row">
              <dt><kbd>↑</kbd><kbd>↓</kbd><kbd>Enter</kbd><kbd>Esc</kbd></dt>
              <dd>面板内移动、打开与关闭（输入框内不拦截）</dd>
            </div>
            <div class="help-panel__row">
              <dt>列表筛选</dt>
              <dd>筛选、排序与分页会同步到地址栏，可直接收藏或分享链接</dd>
            </div>
            <div class="help-panel__row">
              <dt>看板拖拽</dt>
              <dd>把卡片拖到其它列即可变更状态；拖拽期间其它写操作暂时禁用</dd>
            </div>
            <div class="help-panel__row">
              <dt>评论 @</dt>
              <dd>在评论输入框键入 @ 选择成员，被提及者会收到通知</dd>
            </div>
          </dl>
          <p class="help-panel__docs">
            <b>文档</b>：使用说明见仓库
            <code>docs/</code> 目录；各页面的字段提示与操作反馈会随版本更新。
          </p>
        </div>
      </el-popover>

      <span class="rail__divider" />

      <RouterLink
        to="/me"
        class="rail__avatar"
        :title="`${userName} · ${userRole}`"
        :aria-label="`${userName} 个人资料`"
      >
        <img v-if="userAvatarUrl" :src="userAvatarUrl" :alt="`${userName} 头像`" class="rail__avatar-img" />
        <template v-else>{{ userInitial }}</template>
      </RouterLink>
    </aside>

    <!-- 项目二级侧栏：仅在项目作用域出现 -->
    <aside v-if="currentProjectKey && !sidebarCollapsed" class="project-side" aria-label="项目导航">
      <div class="side-head">
        <button
          class="proj-switch"
          type="button"
          aria-label="切换项目"
          :title="`${switchName}（Ctrl/⌘ K）`"
          aria-haspopup="dialog"
          @click="openSwitcher"
        >
          <span class="proj-key proj-key--blue">{{ switchKey }}</span>
          <span class="proj-switch__meta">
            <b>{{ switchName }}</b>
            <span>{{ switchHint }}</span>
          </span>
          <span class="proj-switch__caret i-carbon-chevron-down" />
        </button>
      </div>

      <nav class="side-scroll" aria-label="项目导航">
        <div class="side-label">项目</div>
        <RouterLink
          v-for="item in sideItems"
          :key="item.to"
          :to="item.to"
          class="side-item"
          :class="{ 'is-active': isActive(item.to) }"
          @click="ui.closeMobileNav()"
        >
          <span class="side-item__icon" :class="item.icon" />
          <span class="side-item__label">{{ item.label }}</span>
          <span v-if="item.count" class="side-item__count">{{ item.count }}</span>
        </RouterLink>
      </nav>

      <div v-if="currentProject" class="side-foot">
        <RouterLink
          v-if="activeIteration"
          :to="`/projects/${currentProjectKey}/iterations`"
          class="side-health side-health--link"
        >
          <div class="side-health__top">
            <b>当前迭代</b>
            <span class="tabular">{{ activeIteration.itemDone }}/{{ activeIteration.itemTotal }}</span>
          </div>
          <div class="side-health__bar">
            <i :style="{ width: `${iterationPercent}%` }" />
          </div>
          <div class="side-health__foot">
            <span class="side-health__name">{{ activeIteration.name }}</span>
            <span v-if="iterationRemainingDays !== null" class="side-health__days">
              剩余 {{ Math.max(iterationRemainingDays, 0) }} 天
            </span>
          </div>
        </RouterLink>
        <div v-else class="side-health">
          <div class="side-health__top">
            <b>{{ currentProject.name }}</b>
            <span>{{ isArchived ? '已归档' : '进行中' }}</span>
          </div>
          <div class="side-health__bar">
            <i :style="{ width: `${completion.percent}%` }" />
          </div>
          <div class="side-health__foot">
            {{ completion.percent }}% 已完成 · {{ formatCount(completion.done) }} /
            {{ formatCount(completion.total) }}
          </div>
        </div>
        <div class="side-health__meta">
          <span>{{ currentProject.ownerName }} · {{ formatCount(currentProject.memberCount) }} 名成员</span>
          <button type="button" class="side-health__copy" @click="copyKey">复制 key</button>
        </div>
      </div>
    </aside>

    <!-- 工作区 -->
    <div class="workspace">
      <header class="topbar">
        <button
          class="icon-btn icon-btn--top topbar__menu"
          type="button"
          title="打开导航"
          aria-label="打开导航"
          aria-controls="app-nav-drawer"
          :aria-expanded="mobileNavOpen"
          @click="ui.toggleMobileNav()"
        >
          <span class="i-carbon-menu text-[18px]" />
        </button>

        <nav class="crumbs" aria-label="面包屑">
          <template v-for="(crumb, index) in crumbs" :key="`${crumb.label}-${index}`">
            <span v-if="index > 0" class="crumbs__sep">/</span>
            <RouterLink v-if="crumb.to && index < crumbs.length - 1" :to="crumb.to">
              {{ crumb.label }}
            </RouterLink>
            <span v-else class="crumbs__cur">{{ crumb.label }}</span>
          </template>
        </nav>

        <div class="topbar__right">
          <button
            class="search-trigger"
            type="button"
            title="切换项目（Ctrl/⌘ K）"
            @click="openSwitcher"
          >
            <span class="i-carbon-search text-[14px]" />
            <span>搜索工作项、项目或操作…</span>
            <kbd>Ctrl K</kbd>
          </button>
          <button
            class="theme-toggle"
            type="button"
            data-test="theme-toggle"
            :aria-label="isDarkTheme ? '切换到浅色主题' : '切换到深色主题'"
            :title="isDarkTheme ? '切换到浅色主题' : '切换到深色主题'"
            @click="ui.toggleTheme()"
          >
            <span
              class="theme-toggle__icon"
              :class="isDarkTheme ? 'i-carbon-sun' : 'i-carbon-moon'"
            />
            <span class="theme-toggle__label">{{ isDarkTheme ? '浅色' : '深色' }}</span>
          </button>
          <NotificationBell />
          <span class="topbar__divider" />
          <el-dropdown trigger="click" @command="onUserCommand">
            <div class="user-chip" title="账号菜单">
              <span class="avatar avatar--c1 avatar--sm">
                <img
                  v-if="userAvatarUrl"
                  :src="userAvatarUrl"
                  :alt="`${userName} 头像`"
                  class="avatar__img"
                />
                <template v-else>{{ userInitial }}</template>
              </span>
              <span class="user-chip__meta">
                <b>{{ userName }}</b>
                <span>{{ userRole }}</span>
              </span>
              <span class="i-carbon-chevron-down text-[11px] text-[var(--n-400)]" />
            </div>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item command="profile">个人资料</el-dropdown-item>
                <el-dropdown-item command="apiTokens">API 令牌</el-dropdown-item>
                <el-dropdown-item v-if="auth.isSystemAdmin" command="users">
                  用户管理
                </el-dropdown-item>
                <el-dropdown-item command="logout" divided>退出登录</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>

      <main class="content">
        <slot />
      </main>
    </div>

    <!-- 窄屏抽屉：全局 + 项目导航 -->
    <div
      v-if="mobileNavOpen"
      class="mobile-drawer-overlay"
      aria-hidden="true"
      @click="ui.closeMobileNav()"
    />
    <aside v-if="mobileNavOpen" id="app-nav-drawer" class="mobile-drawer" aria-label="导航">
      <div class="mobile-drawer__head">
        <span class="brand-mark">笃</span>
        <b>SteadTrack SteadTrack</b>
        <button
          class="icon-btn icon-btn--top"
          type="button"
          aria-label="关闭导航"
          @click="ui.closeMobileNav()"
        >
          <span class="i-carbon-close text-[16px]" />
        </button>
      </div>
      <div class="mobile-drawer__scroll">
        <div class="side-label">全局</div>
        <RouterLink
          v-for="item in railItems"
          :key="item.to"
          :to="item.to"
          class="side-item"
          :class="{ 'is-active': isActive(item.to) }"
          @click="ui.closeMobileNav()"
        >
          <span class="side-item__icon" :class="item.icon" />
          <span class="side-item__label">{{ item.label }}</span>
        </RouterLink>

        <template v-if="currentProjectKey">
          <div class="side-label side-label--mt">项目 · {{ switchName }}</div>
          <RouterLink
            v-for="item in sideItems"
            :key="item.to"
            :to="item.to"
            class="side-item"
            :class="{ 'is-active': isActive(item.to) }"
            @click="ui.closeMobileNav()"
          >
            <span class="side-item__icon" :class="item.icon" />
            <span class="side-item__label">{{ item.label }}</span>
          </RouterLink>
        </template>
      </div>
    </aside>

    <ProjectSwitcher v-if="switchOpen" :current-key="currentProjectKey" @close="closeSwitcher" />
    <ItemPeek />
    <QuickCreateDialog
      v-model="quickCreateOpen"
      :project-key="currentProjectKey"
      :project-locked="Boolean(currentProjectKey)"
      @created="(item) => openPeek(item.itemKey)"
    />
  </div>
</template>

<style scoped>
/* ==========================================================================
   v3 布局壳：全局图标栏（64px）+ 项目侧栏（252px）+ 顶栏 + 内容区
   ========================================================================== */
.app-shell {
  display: flex;
  min-height: 100vh;
}

/* ---------- 全局图标栏 ---------- */
.rail {
  position: fixed;
  inset: 0 auto 0 0;
  width: var(--rail-w);
  z-index: 50;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  padding: 14px 0 12px;
  background: var(--v3-surface);
  border-right: 1px solid var(--v3-line);
}

.rail__logo {
  width: 36px;
  height: 36px;
  margin-bottom: 14px;
  display: grid;
  place-items: center;
  border-radius: 11px;
  color: #fff;
  font-size: 16px;
  font-weight: 700;
  letter-spacing: 0.01em;
  background: var(--v3-brand-accent);
}

.rail__logo:hover {
  color: #fff;
  text-decoration: none;
}

.rail__nav {
  width: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
}

.rail__item {
  position: relative;
  width: 44px;
  height: 44px;
  display: grid;
  place-items: center;
  border: 0;
  border-radius: 13px;
  background: transparent;
  color: var(--n-600);
  cursor: pointer;
  transition:
    color 0.15s var(--ease),
    background 0.15s var(--ease);
}

.rail__item:hover {
  color: var(--n-900);
  background: var(--n-100);
  text-decoration: none;
}

/* 侧栏折叠按钮：加描边，避免在浅底上过淡 */
.rail__toggle {
  border: 1px solid var(--n-200);
  background: var(--n-0);
  color: var(--n-700);
  box-shadow: var(--sh-xs);
}

.rail__toggle:hover {
  border-color: var(--brand-200);
  color: var(--brand-700);
  background: var(--n-0);
}

.rail__item.is-active {
  color: var(--brand-500);
  background: var(--brand-100);
}

.rail__icon {
  font-size: 21px;
}

.rail__badge {
  position: absolute;
  top: 7px;
  right: 7px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  border-radius: var(--r-full);
  background: var(--brand-500);
  color: #fff;
  font-size: 11px;
  font-weight: 600;
  line-height: 16px;
  text-align: center;
  box-shadow: 0 0 0 2px var(--n-25);
}

.rail__spacer {
  flex: 1;
}

.rail__divider {
  width: 26px;
  height: 1px;
  margin: 8px 0;
  background: var(--n-200);
}

.rail__avatar {
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  overflow: hidden;
  border-radius: 50%;
  color: #fff;
  font-size: 12px;
  font-weight: 600;
  background: linear-gradient(150deg, #7c68ef, #5240c9);
  box-shadow:
    0 0 0 2px var(--n-25),
    0 0 0 3px var(--brand-200);
  user-select: none;
}

.rail__avatar:hover {
  color: #fff;
  text-decoration: none;
}

.rail__avatar-img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

/* 纯 CSS tooltip：右侧浮出 */
.rail__item[data-tip]:hover::after {
  content: attr(data-tip);
  position: absolute;
  left: calc(100% + 10px);
  top: 50%;
  transform: translateY(-50%);
  z-index: 80;
  padding: 5px 9px;
  border-radius: 9px;
  background: var(--v3-ink);
  color: var(--v3-bg);
  font-size: 12px;
  line-height: 1.4;
  white-space: nowrap;
  box-shadow: var(--sh-md);
  pointer-events: none;
}

/* ---------- 项目二级侧栏 ---------- */
.project-side {
  position: fixed;
  top: 0;
  bottom: 0;
  left: var(--rail-w);
  width: var(--side-w);
  z-index: 40;
  display: flex;
  flex-direction: column;
  background: var(--n-25);
  border-right: 1px solid var(--n-200);
}

.side-head {
  flex: none;
  padding: 14px 14px 12px;
  border-bottom: 1px solid var(--n-200);
}

.proj-switch {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 8px;
  border: 0;
  border-radius: var(--r-md);
  background: transparent;
  text-align: left;
  transition: background 0.15s var(--ease);
}

.proj-switch:hover {
  background: var(--n-100);
}

.proj-key {
  width: 34px;
  height: 34px;
  flex: none;
  display: grid;
  place-items: center;
  border-radius: 11px;
  background: #3a3128;
  color: #fff;
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.04em;
  box-shadow: inset 0 0 0 1px rgba(255, 255, 255, 0.1);
}

.proj-key--blue {
  background: linear-gradient(150deg, #7c68ef, #5240c9);
}

.proj-switch__meta {
  min-width: 0;
  flex: 1;
  display: flex;
  flex-direction: column;
  line-height: 1.3;
}

.proj-switch__meta b {
  overflow: hidden;
  font-size: 13px;
  font-weight: 600;
  color: var(--n-900);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.proj-switch__meta span {
  font-size: 12px;
  color: var(--n-500);
}

.proj-switch__caret {
  flex: none;
  font-size: 13px;
  color: var(--n-400);
}

.side-scroll {
  flex: 1;
  min-height: 0;
  padding: 12px 10px 20px;
  overflow-y: auto;
}

.side-label {
  padding: 0 10px 6px;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.09em;
  text-transform: uppercase;
  color: var(--n-400);
}

.side-label--mt {
  margin-top: 16px;
}

.side-item {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 9px;
  height: 36px;
  padding: 0 10px;
  border-radius: var(--r-md);
  color: var(--n-700);
  font-size: 13px;
  transition:
    background 0.12s var(--ease),
    color 0.12s var(--ease);
}

.side-item + .side-item {
  margin-top: 2px;
}

.side-item:hover {
  background: var(--n-100);
  color: var(--n-900);
  text-decoration: none;
}

.side-item.is-active {
  background: var(--brand-100);
  color: var(--brand-700);
  font-weight: 600;
}

.side-item__icon {
  flex: none;
  font-size: 16px;
  color: var(--n-400);
}

.side-item.is-active .side-item__icon {
  color: var(--brand-500);
}

.side-item__count {
  margin-left: auto;
  padding: 0 6px;
  border-radius: var(--r-full);
  background: var(--n-100);
  color: var(--n-500);
  font-size: 11px;
  line-height: 17px;
  font-variant-numeric: tabular-nums;
}

.side-item.is-active .side-item__count {
  background: var(--v3-surface);
  color: var(--v3-brand-ink);
}

.side-foot {
  flex: none;
  padding: 12px;
  border-top: 1px solid var(--n-200);
}

.side-health {
  display: block;
  padding: 12px;
  border-radius: var(--r-md);
  background: var(--n-0);
  border: 1px solid var(--n-200);
  box-shadow: var(--sh-xs);
}

.side-health--link {
  color: inherit;
  text-decoration: none;
}

.side-health--link:hover {
  border-color: var(--brand-200);
  box-shadow: var(--sh-sm);
  text-decoration: none;
}

.side-health__top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  color: var(--n-500);
}

.side-health__top b {
  overflow: hidden;
  font-size: 12px;
  font-weight: 600;
  color: var(--n-900);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.side-health__bar {
  height: 4px;
  margin-top: 8px;
  overflow: hidden;
  border-radius: var(--r-full);
  background: var(--n-100);
}

.side-health__bar i {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, #7c68ef, #5b4bd6);
}

.side-health__foot {
  display: flex;
  align-items: baseline;
  gap: 6px;
  margin-top: 7px;
  min-width: 0;
  font-size: 11px;
  color: var(--n-400);
  font-variant-numeric: tabular-nums;
}

.side-health__name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-size: 12px;
  color: var(--n-600);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.side-health__days {
  flex: none;
  white-space: nowrap;
}

.side-health__meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 8px;
  padding: 0 2px;
  font-size: 11px;
  color: var(--n-500);
}

.side-health__copy {
  padding: 0;
  border: 0;
  background: none;
  color: var(--brand-600);
  font-size: 11px;
  cursor: pointer;
}

.side-health__copy:hover {
  color: var(--brand-700);
  text-decoration: underline;
}

/* ---------- 工作区 ---------- */
.workspace {
  flex: 1;
  min-width: 0;
  height: 100vh;
  margin-left: var(--rail-w);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.app-shell.has-side .workspace {
  margin-left: calc(var(--rail-w) + var(--side-w));
}

.topbar {
  height: var(--header-h);
  flex: none;
  z-index: 30;
  display: flex;
  align-items: center;
  gap: 16px;
  padding: 0 var(--content-pad-x);
  background: var(--v3-topbar);
  backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--v3-line);
}

.crumbs {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
  font-size: 13px;
  color: var(--n-500);
}

.crumbs a {
  color: var(--n-500);
  white-space: nowrap;
}

.crumbs a:hover {
  color: var(--n-900);
  text-decoration: none;
}

.crumbs__sep {
  color: var(--n-300);
}

.crumbs__cur {
  overflow: hidden;
  color: var(--n-900);
  font-weight: 500;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.topbar__right {
  margin-left: auto;
  display: flex;
  align-items: center;
  gap: 8px;
}

.search-trigger {
  width: 280px;
  height: 34px;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 12px;
  border: 1px solid var(--n-200);
  border-radius: var(--r-full);
  background: var(--n-0);
  color: var(--n-400);
  font-size: 13px;
  box-shadow: var(--sh-xs);
  cursor: pointer;
  transition:
    border-color 0.15s var(--ease),
    box-shadow 0.15s var(--ease),
    transform 0.15s var(--ease);
}

.search-trigger:hover {
  border-color: var(--brand-200);
  background: var(--v3-surface-2);
}

.theme-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 34px;
  padding: 0 12px;
  border: 1px solid var(--v3-line-2);
  border-radius: var(--v3-r-btn);
  background: var(--v3-surface);
  color: var(--v3-ink);
  font-size: 12px;
  font-weight: 560;
  cursor: pointer;
  white-space: nowrap;
  transition: background 0.15s var(--ease), border-color 0.15s var(--ease);
}

.theme-toggle:hover {
  background: var(--v3-surface-2);
  border-color: var(--v3-brand);
}

.theme-toggle__icon {
  font-size: 15px;
  color: var(--v3-brand-ink);
}

.search-trigger > span:nth-child(2) {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.search-trigger kbd {
  margin-left: auto;
  flex: none;
  white-space: nowrap;
}

kbd {
  display: inline-flex;
  align-items: center;
  height: 19px;
  padding: 0 5px;
  border: 1px solid var(--n-200);
  border-radius: 6px;
  background: var(--n-0);
  color: var(--n-500);
  font-family: var(--font-sans);
  font-size: 11px;
  line-height: 1;
  box-shadow: 0 1px 0 var(--n-200);
}

/* 共享 .icon-btn / .icon-btn--top 已统一收口至 src/styles/main.css */

.topbar__menu {
  display: none;
  flex: none;
}

.topbar__divider {
  width: 1px;
  height: 22px;
  margin: 0 4px;
  background: var(--n-200);
}

.user-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 3px 8px 3px 3px;
  border-radius: var(--r-full);
  cursor: pointer;
  transition:
    background 0.15s var(--ease),
    box-shadow 0.15s var(--ease);
}

.user-chip:hover {
  background: var(--n-0);
  box-shadow: var(--sh-xs);
}

.user-chip__meta {
  line-height: 1.25;
}

.user-chip__meta b {
  display: block;
  font-size: 13px;
  font-weight: 500;
  color: var(--n-800);
}

.user-chip__meta span {
  font-size: 11px;
  color: var(--n-500);
}

/* 头像 */
.avatar {
  width: 28px;
  height: 28px;
  flex: none;
  display: grid;
  place-items: center;
  overflow: hidden;
  border-radius: 50%;
  color: #fff;
  font-size: 11px;
  font-weight: 600;
  background: var(--n-400);
  box-shadow: inset 0 0 0 1px rgba(0, 0, 0, 0.05);
  user-select: none;
}

.avatar--sm {
  width: 24px;
  height: 24px;
  font-size: 11px;
}

.avatar--c1 {
  background: linear-gradient(150deg, #7c68ef, #5240c9);
}

.avatar__img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

/* 内容区 */
.content {
  flex: 1;
  min-height: 0;
  padding: var(--content-pad-y) var(--content-pad-x) 24px;
  overflow-y: auto;
}

/* 帮助弹层：快捷键 + 常用操作 + 文档说明（内容随 el-popover teleport 到 body） */
.help-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-700);
}

.help-panel__title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--n-900);
}

.help-panel__list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 0;
}

.help-panel__row {
  display: grid;
  grid-template-columns: 96px minmax(0, 1fr);
  gap: 8px;
  align-items: start;
}

.help-panel__row dt {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 2px;
  margin: 0;
  color: var(--n-500);
}

.help-panel__row dd {
  margin: 0;
  color: var(--n-700);
}

.help-panel kbd {
  padding: 0 4px;
  font-family: var(--font-sans);
  font-size: 11px;
  line-height: 16px;
  color: var(--n-600);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: 4px;
}

.help-panel__docs {
  margin: 0;
  padding-top: 8px;
  font-size: 12px;
  color: var(--n-500);
  border-top: 1px solid var(--n-200);
}

.help-panel__docs b {
  color: var(--n-700);
}

.help-panel__docs code {
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--n-700);
}

/* ---------- 窄屏抽屉 ---------- */
.mobile-drawer-overlay {
  position: fixed;
  inset: 0;
  z-index: 55;
  background: var(--el-mask-color);
}

.mobile-drawer {
  position: fixed;
  inset: 0 auto 0 0;
  z-index: 60;
  width: min(300px, 86vw);
  display: flex;
  flex-direction: column;
  background: var(--n-25);
  border-right: 1px solid var(--n-200);
  box-shadow: var(--sh-pop);
}

.mobile-drawer__head {
  flex: none;
  display: flex;
  align-items: center;
  gap: 10px;
  height: var(--header-h);
  padding: 0 14px;
  border-bottom: 1px solid var(--n-200);
}

.mobile-drawer__head b {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-900);
}

.mobile-drawer__head .icon-btn {
  margin-left: auto;
}

.brand-mark {
  width: 28px;
  height: 28px;
  flex: none;
  display: grid;
  place-items: center;
  border-radius: 8px;
  background: linear-gradient(150deg, #7c68ef, #5240c9);
  color: #fff;
  font-size: 15px;
  font-weight: 700;
}

.mobile-drawer__scroll {
  flex: 1;
  min-height: 0;
  padding: 12px 10px 20px;
  overflow-y: auto;
}

@media (max-width: 1400px) {
  .search-trigger {
    width: 220px;
  }

  .app-shell {
    --content-pad-x: 20px;
  }
}

/* 窄屏：搜索按钮只保留图标与快捷键，避免文案被挤成两行 */
@media (max-width: 1180px) {
  .search-trigger {
    width: auto;
    padding: 0 8px;
  }

  .search-trigger > span:nth-child(2) {
    display: none;
  }
}

@media (max-width: 1023.98px) {
  .rail,
  .project-side {
    display: none;
  }

  .workspace,
  .app-shell.has-side .workspace {
    margin-left: 0;
  }

  .topbar__menu {
    display: grid;
  }
}

@media (max-width: 640px) {
  .search-trigger {
    display: none;
  }

  .theme-toggle {
    padding: 0 9px;
  }

  .theme-toggle__label {
    display: none;
  }

  .user-chip__meta {
    display: none;
  }
}
</style>
