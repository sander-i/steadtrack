<script setup lang="ts">
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useQuery } from '@tanstack/vue-query'
import { fetchProjectRole } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import ProjectAiConfigPanel from '@/features/ai/ProjectAiConfigPanel.vue'
import ProjectWorkspacePanel from '@/features/ai/ProjectWorkspacePanel.vue'
import IterationPanel from '@/features/project/IterationPanel.vue'
import IterationStageSettingsPanel from '@/features/project/IterationStageSettingsPanel.vue'
import ProjectBasicPanel from '@/features/project/ProjectBasicPanel.vue'
import ProjectMemberPanel from '@/features/project/ProjectMemberPanel.vue'
import ProjectRoleMatrix from '@/features/project/ProjectRoleMatrix.vue'
import ProjectStatePanel from '@/features/project/ProjectStatePanel.vue'
import ProjectReleasePolicyPanel from '@/features/release/ProjectReleasePolicyPanel.vue'
import { roleAllows } from '@/features/project/projectPermissions'
import { useProjectContext } from '@/features/project/useProjectContext'

/**
 * 项目设置（FR-PROJ-02 / 03 / 04 + M3-2 + STEADTRACK-31 / STEADTRACK-38 / 联合迭代发布）。
 *
 * URL 契约：页签由 `?tab=` 驱动，取值 basic | members | states | iterations | iteration-stages | release | roles | ai | workspace。
 * 省略 tab（或显式 basic）表示默认「基本信息」，不写入 URL；非法值回退 basic。
 * 切换页签使用 router.replace，刷新、浏览器前进后退与分享链接均可还原。
 *
 * 权限（页面内判定；路由只要求 VIEW，项目成员均可进入）：
 * - 基本信息：所有成员可见；无 MANAGE_PROJECT 时只读展示；
 * - 成员管理 / 状态配置 / AI 自动化 / 项目工作空间：仅 MANAGE_PROJECT 可见（无只读形态）；
 * - 迭代与里程碑：所有成员可见，仅 MANAGE_ITERATION 可编辑（IterationPanel 内部判定只读）；
 * - 发布策略：所有成员可见，仅 MANAGE_PROJECT 可编辑（ProjectReleasePolicyPanel 内部判定只读）；
 * - 角色权限：所有成员可见（说明页）。
 */
const SETTINGS_TABS = [
  'basic',
  'members',
  'states',
  'iterations',
  'iteration-stages',
  'release',
  'roles',
  'ai',
  'workspace',
] as const
type SettingsTab = (typeof SETTINGS_TABS)[number]
const DEFAULT_TAB: SettingsTab = 'basic'

function isSettingsTab(value: unknown): value is SettingsTab {
  return typeof value === 'string' && (SETTINGS_TABS as readonly string[]).includes(value)
}

const route = useRoute()
const router = useRouter()

const { projectKey, project } = useProjectContext()
const roleQuery = useQuery({
  queryKey: computed(() => qk.projectRole(projectKey.value)),
  queryFn: () => fetchProjectRole(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const role = computed(() => roleQuery.data.value?.role)
/** 角色查询结束（成功或失败）后才能判定页签是否可访问。 */
const roleResolved = computed(() => !roleQuery.isPending.value)
const canManageProject = computed(() => roleAllows(role.value, 'MANAGE_PROJECT'))
const canViewIterations = computed(
  () => roleAllows(role.value, 'MANAGE_ITERATION') || roleAllows(role.value, 'VIEW'),
)

const tabAccess = computed<Record<SettingsTab, boolean>>(() => ({
  basic: true,
  members: canManageProject.value,
  states: canManageProject.value,
  iterations: canViewIterations.value,
  'iteration-stages': canViewIterations.value,
  release: true,
  roles: true,
  ai: canManageProject.value,
  workspace: canManageProject.value,
}))

const requestedTab = computed<SettingsTab>(() => {
  const value = route.query.tab
  return isSettingsTab(value) ? value : DEFAULT_TAB
})

function replaceTab(tab: SettingsTab): void {
  const canonical = tab === DEFAULT_TAB ? undefined : tab
  if (route.query.tab === canonical) {
    return
  }
  const query = { ...route.query }
  if (canonical) {
    query.tab = canonical
  } else {
    delete query.tab
  }
  void router.replace({ query })
}

const activeTab = computed<SettingsTab, string | number>({
  // 角色未就绪时不可访问的页签先按 basic 渲染，但 URL 保持不变，等角色返回后再判定。
  get: () => (tabAccess.value[requestedTab.value] ? requestedTab.value : DEFAULT_TAB),
  set: (value: string | number) => {
    const next: SettingsTab =
      typeof value === 'string' && isSettingsTab(value) && tabAccess.value[value]
        ? value
        : DEFAULT_TAB
    replaceTab(next)
  },
})

// 规范化 URL：非法 tab、显式 basic、以及当前角色不可访问的 tab 都回退到默认页签。
watch(
  [() => route.query.tab, roleResolved, tabAccess],
  () => {
    const raw = route.query.tab
    if (raw === undefined) {
      return
    }
    if (typeof raw !== 'string' || !isSettingsTab(raw) || raw === DEFAULT_TAB) {
      replaceTab(DEFAULT_TAB)
      return
    }
    if (roleResolved.value && !tabAccess.value[raw]) {
      replaceTab(DEFAULT_TAB)
    }
  },
  { immediate: true },
)
</script>

<template>
  <section class="settings-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">项目设置</h1>
        <p class="page-sub">
          管理项目基本信息、成员、状态配置、迭代 / 里程碑、发布策略、AI 自动化与项目工作空间 · 归档项目只读，仍可查询与导出
        </p>
      </div>
    </header>

    <el-tabs v-model="activeTab" class="settings-tabs">
      <el-tab-pane label="基本信息" name="basic">
        <ProjectBasicPanel v-if="canManageProject" />
        <section v-else-if="roleResolved" class="panel readonly-panel">
          <div class="panel__head">
            <div>
              <div class="panel__title">项目信息</div>
              <div class="panel__sub">当前角色只读 · 修改项目信息需要 MANAGE_PROJECT</div>
            </div>
          </div>
          <div class="panel__body">
            <el-alert
              class="mb-4"
              type="info"
              show-icon
              :closable="false"
              title="当前角色只读：项目基本信息仅可查看"
              description="如需修改名称、描述或负责人，请联系项目负责人或系统管理员。"
            />
            <dl class="readonly-grid">
              <div class="readonly-item">
                <dt>项目 key</dt>
                <dd class="readonly-item__mono">{{ project?.key ?? '—' }}</dd>
              </div>
              <div class="readonly-item">
                <dt>项目状态</dt>
                <dd>{{ project?.status === 'ARCHIVED' ? '已归档（只读）' : '进行中' }}</dd>
              </div>
              <div class="readonly-item">
                <dt>项目名称</dt>
                <dd>{{ project?.name ?? '—' }}</dd>
              </div>
              <div class="readonly-item">
                <dt>项目负责人</dt>
                <dd>{{ project?.ownerName ?? '—' }}</dd>
              </div>
              <div class="readonly-item readonly-item--wide">
                <dt>描述</dt>
                <dd>{{ project?.description || '—' }}</dd>
              </div>
            </dl>
          </div>
        </section>
        <div v-else class="readonly-skeleton">
          <el-skeleton :rows="4" animated />
        </div>
      </el-tab-pane>

      <el-tab-pane v-if="canManageProject" label="成员管理" name="members">
        <ProjectMemberPanel />
      </el-tab-pane>
      <el-tab-pane v-if="canManageProject" label="状态配置" name="states">
        <ProjectStatePanel />
      </el-tab-pane>
      <el-tab-pane v-if="canViewIterations" label="迭代与里程碑" name="iterations">
        <IterationPanel />
      </el-tab-pane>
      <el-tab-pane v-if="canViewIterations" label="迭代阶段" name="iteration-stages">
        <IterationStageSettingsPanel :can-manage="canManageProject" />
      </el-tab-pane>
      <el-tab-pane label="发布策略" name="release">
        <ProjectReleasePolicyPanel :project-key="projectKey" :can-manage="canManageProject" />
      </el-tab-pane>
      <el-tab-pane label="角色权限" name="roles">
        <ProjectRoleMatrix />
      </el-tab-pane>
      <el-tab-pane v-if="canManageProject" label="AI 自动化" name="ai">
        <ProjectAiConfigPanel />
      </el-tab-pane>
      <el-tab-pane v-if="canManageProject" label="项目工作空间" name="workspace">
        <ProjectWorkspacePanel />
      </el-tab-pane>
    </el-tabs>
  </section>
</template>

<style scoped>
.settings-page {
  max-width: var(--page-max);
  margin-inline: auto;
}

.settings-tabs {
  --el-tabs-header-height: 42px;
}

.settings-tabs :deep(.el-tabs__header) {
  margin-bottom: 14px;
}

.settings-tabs :deep(.el-tabs__item) {
  font-size: 13px;
}

.settings-tabs :deep(.el-tabs__nav-wrap::after) {
  height: 1px;
  background: var(--n-200);
}

.panel {
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  box-shadow: var(--v3-sh-1);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 20px;
  border-bottom: 1px solid var(--v3-line);
}

.panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink);
}

.panel__sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-3);
}

.panel__body {
  padding: 20px;
}

.readonly-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 14px 18px;
  margin: 0;
}

.readonly-item {
  min-width: 0;
}

.readonly-item--wide {
  grid-column: 1 / -1;
}

.readonly-item dt {
  margin-bottom: 4px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.readonly-item dd {
  margin: 0;
  font-size: 13px;
  line-height: 20px;
  color: var(--n-800);
  word-break: break-word;
}

.readonly-item__mono {
  font-family: var(--font-mono, ui-monospace, monospace);
}

.readonly-skeleton {
  padding: 18px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
}

@media (max-width: 1100px) {
  .readonly-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
