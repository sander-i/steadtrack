<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import {
  fetchProjectWorkspace,
  updateProjectWorkspace,
  type AiProjectWorkspace,
  type AiProjectWorkspaceUpdateRequest,
} from '@/api/ai'
import { fetchProjectRole } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import {
  configConflictMessage,
  formatAiDateTime,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import { aiKeys } from '@/features/ai/aiQueryKeys'
import {
  REPOSITORY_PROVIDER_OPTIONS,
  createEmptyRepositoryEntry,
  detectRepositoryProvider,
  emptyProjectWorkspaceForm,
  formFromProjectWorkspace,
  projectWorkspacePayload,
  validateProjectWorkspaceForm,
  workspaceRepositoriesStorageKey,
  type ProjectWorkspaceForm,
  type RepositoryProvider,
  type WorkspaceRepositoryEntry,
} from '@/features/ai/projectWorkspaceForm'
import { isArchivedProject, roleAllows } from '@/features/project/projectPermissions'
import { useProjectContext } from '@/features/project/useProjectContext'

/**
 * 项目设置 · 项目工作空间（STEADTRACK-38）。
 *
 * - 读取 / 保存项目工作空间配置（6 个业务字段），保存使用 If-Match 乐观锁；
 * - 7010 冲突时保留当前表单并提示刷新，7001 功能开关关闭时展示占位说明；
 * - 归档项目与无 MANAGE_PROJECT 角色只读；仓库地址与 GitLab 项目标识必须成对填写。
 */
const { projectKey, project } = useProjectContext()
const queryClient = useQueryClient()

const isArchived = computed(() => isArchivedProject(project.value))

const roleQuery = useQuery({
  queryKey: computed(() => qk.projectRole(projectKey.value)),
  queryFn: () => fetchProjectRole(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})
const roleResolved = computed(() => !roleQuery.isPending.value)
const canManageProject = computed(() => roleAllows(roleQuery.data.value?.role, 'MANAGE_PROJECT'))
const readonlyByRole = computed(() => roleResolved.value && !canManageProject.value)

const workspaceQuery = useQuery({
  queryKey: computed(() => aiKeys.projectWorkspace(projectKey.value)),
  queryFn: () => fetchProjectWorkspace(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
  retry: false,
})

const workspace = computed<AiProjectWorkspace | null>(() => workspaceQuery.data.value ?? null)
const isPending = computed(() => workspaceQuery.isPending.value)
const featureDisabledBySave = ref(false)
const featureDisabled = computed(
  () => featureDisabledBySave.value || isAiErrorCode(workspaceQuery.error.value, 7001),
)
const loadError = computed(() => {
  if (featureDisabled.value || !workspaceQuery.isError.value) {
    return ''
  }
  return resolveAiErrorMessage(workspaceQuery.error.value, '项目工作空间配置加载失败，请稍后重试')
})

const form = reactive<ProjectWorkspaceForm>(emptyProjectWorkspaceForm())
const repositories = ref<WorkspaceRepositoryEntry[]>([])
const pathPolicy = ref<'AGENT_MANAGED' | 'FIXED'>('AGENT_MANAGED')
const formError = ref('')
const conflictMessage = ref('')

function readStoredRepositories(key: string): WorkspaceRepositoryEntry[] {
  if (!key || typeof window === 'undefined' || !window.localStorage) {
    return []
  }
  try {
    const raw = window.localStorage.getItem(workspaceRepositoriesStorageKey(key))
    if (!raw) {
      return []
    }
    const parsed: unknown = JSON.parse(raw)
    if (!Array.isArray(parsed)) {
      return []
    }
    return parsed
      .filter((item): item is Record<string, unknown> => Boolean(item && typeof item === 'object'))
      .map((item, index) => ({
        provider: (['GITLAB', 'GITEE', 'GITHUB'].includes(String(item.provider))
          ? String(item.provider)
          : 'GITLAB') as RepositoryProvider,
        label: String(item.label ?? ''),
        repositoryUrl: String(item.repositoryUrl ?? ''),
        projectIdentifier: String(item.projectIdentifier ?? ''),
        defaultBranch: String(item.defaultBranch ?? 'main'),
        credentialRef: String(item.credentialRef ?? ''),
        primary: index === 0 ? true : Boolean(item.primary),
      }))
  } catch {
    return []
  }
}

function writeStoredRepositories(key: string, items: WorkspaceRepositoryEntry[]): void {
  if (!key || typeof window === 'undefined' || !window.localStorage) {
    return
  }
  try {
    window.localStorage.setItem(workspaceRepositoriesStorageKey(key), JSON.stringify(items))
  } catch {
    // 忽略浏览器存储配额或隐私模式异常。
  }
}

function providerMeta(provider: RepositoryProvider) {
  return (
    REPOSITORY_PROVIDER_OPTIONS.find((item) => item.value === provider) ??
    REPOSITORY_PROVIDER_OPTIONS[0]!
  )
}

function syncPrimaryToForm(items: WorkspaceRepositoryEntry[]): void {
  const primary = items.find((item) => item.primary) ?? items[0]
  if (!primary) {
    return
  }
  form.repositoryUrl = primary.repositoryUrl
  form.defaultBranch = primary.defaultBranch
  if (primary.provider === 'GITLAB') {
    form.gitlabProjectId = primary.projectIdentifier
  }
}

function addRepository(): void {
  if (!canEdit.value || isSaving.value) {
    return
  }
  const hasPrimary = repositories.value.some((item) => item.primary)
  repositories.value = [
    ...repositories.value,
    createEmptyRepositoryEntry('GITLAB', !hasPrimary),
  ]
}

function removeRepository(index: number): void {
  if (!canEdit.value || isSaving.value) {
    return
  }
  const next = repositories.value.filter((_, idx) => idx !== index)
  if (next.length > 0 && !next.some((item) => item.primary)) {
    next[0] = { ...next[0]!, primary: true }
  }
  repositories.value = next
  syncPrimaryToForm(next)
}

function setPrimaryRepository(index: number): void {
  if (!canEdit.value || isSaving.value) {
    return
  }
  const next = repositories.value.map((item, idx) => ({
    ...item,
    primary: idx === index,
  }))
  repositories.value = next
  syncPrimaryToForm(next)
}

function onRepoFieldChange(index: number): void {
  const item = repositories.value[index]
  if (item?.primary) {
    syncPrimaryToForm(repositories.value)
  }
}

function applyWorkspaceToForm(value: AiProjectWorkspace): void {
  const next = formFromProjectWorkspace(value)
  form.name = next.name
  form.workspacePath = next.workspacePath
  form.repositoryUrl = next.repositoryUrl
  form.gitlabProjectId = next.gitlabProjectId
  form.defaultBranch = next.defaultBranch
  form.previewUrlTemplate = next.previewUrlTemplate
  pathPolicy.value = next.workspacePath.trim() ? 'FIXED' : 'AGENT_MANAGED'

  const stored = readStoredRepositories(projectKey.value)
  if (stored.length > 0) {
    repositories.value = stored
  } else if (next.repositoryUrl.trim()) {
    repositories.value = [
      {
        provider: detectRepositoryProvider(next.repositoryUrl),
        label: '主仓库',
        repositoryUrl: next.repositoryUrl,
        projectIdentifier: next.gitlabProjectId,
        defaultBranch: next.defaultBranch || 'main',
        credentialRef: '',
        primary: true,
      },
    ]
  } else {
    repositories.value = []
  }
}

watch(
  workspace,
  (value) => {
    if (!value) {
      return
    }
    applyWorkspaceToForm(value)
    formError.value = ''
    conflictMessage.value = ''
  },
  { immediate: true },
)

const canEdit = computed(
  () => !isArchived.value && canManageProject.value && Boolean(workspace.value),
)

const saveMutation = useMutation({
  mutationFn: (variables: { version: string; payload: AiProjectWorkspaceUpdateRequest }) =>
    updateProjectWorkspace(projectKey.value, variables.version, variables.payload),
  onSuccess: (saved) => {
    queryClient.setQueryData(aiKeys.projectWorkspace(projectKey.value), saved)
    applyWorkspaceToForm(saved)
    featureDisabledBySave.value = false
    formError.value = ''
    conflictMessage.value = ''
    ElMessage.success('项目工作空间配置已保存')
  },
  onError: (error) => {
    if (isAiErrorCode(error, 7010)) {
      conflictMessage.value = configConflictMessage(error)
      return
    }
    if (isAiErrorCode(error, 7001)) {
      featureDisabledBySave.value = true
      return
    }
    formError.value = resolveAiErrorMessage(error, '保存项目工作空间配置失败，请稍后重试')
  },
})

const isSaving = computed(() => saveMutation.isPending.value)
const saveDisabled = computed(() => !canEdit.value || isSaving.value || featureDisabled.value)

function refreshWorkspace(): void {
  formError.value = ''
  conflictMessage.value = ''
  featureDisabledBySave.value = false
  void workspaceQuery.refetch()
}

function resetForm(): void {
  if (!canEdit.value || !workspace.value) {
    return
  }
  applyWorkspaceToForm(workspace.value)
  formError.value = ''
  conflictMessage.value = ''
}

function saveWorkspace(): void {
  const current = workspace.value
  if (!canEdit.value || isSaving.value || !current || featureDisabled.value) {
    return
  }
  if (pathPolicy.value === 'AGENT_MANAGED') {
    form.workspacePath = ''
  }
  const validation = validateProjectWorkspaceForm(form)
  if (validation) {
    formError.value = validation
    return
  }
  formError.value = ''
  conflictMessage.value = ''
  writeStoredRepositories(projectKey.value, repositories.value)
  saveMutation.mutate({
    version: current.version,
    payload: projectWorkspacePayload(form),
  })
}

const updatedText = computed(() => {
  const value = workspace.value
  if (!value) {
    return '—'
  }
  const name = value.updatedByName || '—'
  return `${name} · ${formatAiDateTime(value.updatedAt)}`
})
</script>

<template>
  <section class="workspace-panel" data-test="project-workspace-panel">
    <header class="panel__head">
      <div>
        <div class="panel__title">项目工作空间</div>
        <div class="panel__sub">
          配置项目代码仓库与工作空间路径 · 非空仓库映射优先于项目 AI 预检配置中的旧仓库映射
        </div>
      </div>
      <div class="panel__actions">
        <el-button
          size="small"
          :disabled="isPending || isSaving"
          data-test="project-workspace-reload"
          @click="refreshWorkspace"
        >
          刷新
        </el-button>
        <el-button
          size="small"
          :disabled="!canEdit || isSaving"
          data-test="project-workspace-reset"
          @click="resetForm"
        >
          重置
        </el-button>
        <el-button
          size="small"
          type="primary"
          :disabled="saveDisabled"
          :loading="isSaving"
          data-test="project-workspace-save"
          @click="saveWorkspace"
        >
          保存配置
        </el-button>
      </div>
    </header>

    <div v-if="isPending" class="state-block" data-test="project-workspace-loading">
      <el-skeleton :rows="5" animated />
    </div>

    <div
      v-else-if="featureDisabled"
      class="state-block feature-disabled"
      data-test="project-workspace-feature-disabled"
    >
      <el-alert
        type="info"
        show-icon
        :closable="false"
        title="AI 自动化功能未启用"
        description="后端功能开关 STEADTRACK_AI_ENABLED 当前为关闭状态（默认关闭），项目工作空间配置暂不可用。如需启用，请联系管理员配置环境变量并重启服务。"
      />
    </div>

    <div v-else-if="loadError" class="state-block" data-test="project-workspace-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="project-workspace-retry" @click="refreshWorkspace">
        重新加载
      </el-button>
    </div>

    <div v-else-if="workspace" class="panel__body" data-test="project-workspace-body">
      <el-alert
        v-if="isArchived"
        class="mb-4"
        type="info"
        show-icon
        :closable="false"
        title="项目已归档，项目工作空间配置只读"
        description="归档项目不能修改工作空间配置，解除归档后方可编辑。"
        data-test="project-workspace-archived"
      />

      <el-alert
        v-if="readonlyByRole"
        class="mb-4"
        type="info"
        show-icon
        :closable="false"
        title="当前角色只读：项目工作空间仅可查看"
        description="修改项目工作空间配置需要 MANAGE_PROJECT 权限，请联系项目负责人或系统管理员。"
        data-test="project-workspace-readonly"
      />

      <div v-if="conflictMessage" class="inline-alert" data-test="project-workspace-conflict">
        <el-alert type="warning" show-icon :closable="false" :title="conflictMessage" />
        <el-button
          size="small"
          type="warning"
          plain
          data-test="project-workspace-refresh"
          @click="refreshWorkspace"
        >
          刷新配置
        </el-button>
      </div>

      <el-alert
        v-if="formError"
        class="mb-4"
        type="error"
        show-icon
        :closable="false"
        :title="formError"
        data-test="project-workspace-save-error"
      />

      <div class="workspace-meta">
        <span>
          项目：{{ workspace.projectName }}（{{ workspace.projectKey }}）
        </span>
        <span>
          版本：{{ workspace.version }}
        </span>
        <span data-test="project-workspace-updated">
          最近保存：{{ updatedText }}
        </span>
        <span class="workspace-tags">
          <el-tag
            :type="workspace.hasRepositoryLink ? 'success' : 'info'"
            size="small"
            data-test="project-workspace-repository-status"
            :data-linked="String(workspace.hasRepositoryLink)"
          >
            {{ workspace.hasRepositoryLink ? '仓库已关联' : '仓库未关联' }}
          </el-tag>
          <el-tag
            :type="workspace.repositoryMappingComplete ? 'success' : 'warning'"
            size="small"
            data-test="project-workspace-mapping-status"
            :data-complete="String(workspace.repositoryMappingComplete)"
          >
            {{ workspace.repositoryMappingComplete ? '仓库映射已完整' : '仓库映射未完整' }}
          </el-tag>
          <el-tag
            :type="workspace.hasPreviewTemplate ? 'success' : 'info'"
            size="small"
            data-test="project-workspace-preview-status"
            :data-configured="String(workspace.hasPreviewTemplate)"
          >
            {{ workspace.hasPreviewTemplate ? '预览模板已配置' : '预览模板未配置' }}
          </el-tag>
        </span>
      </div>

      <el-alert
        v-if="!workspace.repositoryMappingComplete"
        class="mb-4"
        type="warning"
        show-icon
        :closable="false"
        title="仓库映射尚未完整"
        description="代码仓库地址与 GitLab 项目标识必须同时填写或同时留空；映射不完整时 AI 预检可能阻断，请补齐后保存。"
        data-test="project-workspace-mapping-hint"
      />

      <div class="field-hint workspace-priority-hint" data-test="project-workspace-repo-hint">
        此处填写的非空代码仓库地址、GitLab 项目标识与预览地址模板会覆盖「项目设置 → AI 自动化」中项目预检规则里的旧仓库映射；代码仓库地址与 GitLab 项目标识必须同时填写或同时留空。
      </div>

      <div class="workspace-grid">
        <label class="field-block">
          <span class="field-label">工作空间名称</span>
          <el-input
            v-model="form.name"
            placeholder="如：支付网关主工作空间"
            maxlength="200"
            :disabled="!canEdit || isSaving"
            data-test="project-workspace-name"
          />
          <span class="field-hint">必填，最多 200 个字符。</span>
        </label>
        <label class="field-block field-block--full">
          <span class="field-label">节点本地路径策略</span>
          <el-radio-group
            v-model="pathPolicy"
            size="small"
            :disabled="!canEdit || isSaving"
            data-test="project-workspace-path-policy"
          >
            <el-radio-button value="AGENT_MANAGED">Agent 节点自行管理（推荐）</el-radio-button>
            <el-radio-button value="FIXED">统一固定路径</el-radio-button>
          </el-radio-group>
          <span class="field-hint">
            各节点的实际本地仓库路径由对应机器上的 Agent 节点自行管理：本地已存在则直接关联复用，不存在则根据下方远程仓库地址与凭据自动拉取代码。
          </span>
        </label>
        <label v-if="pathPolicy === 'FIXED'" class="field-block">
          <span class="field-label">固定工作空间路径</span>
          <el-input
            v-model="form.workspacePath"
            placeholder="/opt/steadtrack/workspace/pay"
            maxlength="500"
            :disabled="!canEdit || isSaving"
            data-test="project-workspace-path"
          />
          <span class="field-hint">仅当所有执行器节点均使用同一路径时填写，最多 500 个字符。</span>
        </label>
        <label class="field-block">
          <span class="field-label">代码仓库地址</span>
          <el-input
            v-model="form.repositoryUrl"
            placeholder="https://git.example.com/team/repo.git"
            maxlength="500"
            :disabled="!canEdit || isSaving"
            data-test="project-workspace-repository-url"
          />
          <span class="field-hint">支持 http://、https:// 或 git@ 开头，最多 500 个字符。</span>
        </label>
        <label class="field-block">
          <span class="field-label">GitLab 项目标识</span>
          <el-input
            v-model="form.gitlabProjectId"
            placeholder="12345"
            maxlength="500"
            :disabled="!canEdit || isSaving"
            data-test="project-workspace-gitlab-project-id"
          />
          <span class="field-hint">纯数字项目 ID，最多 500 个字符；必须与代码仓库地址同时填写或同时留空。</span>
        </label>
        <label class="field-block">
          <span class="field-label">默认分支</span>
          <el-input
            v-model="form.defaultBranch"
            placeholder="main"
            maxlength="200"
            :disabled="!canEdit || isSaving"
            data-test="project-workspace-default-branch"
          />
          <span class="field-hint">最多 200 个字符。</span>
        </label>
        <label class="field-block">
          <span class="field-label">预览地址模板</span>
          <el-input
            v-model="form.previewUrlTemplate"
            placeholder="https://preview.example.com/{itemKey}"
            maxlength="500"
            :disabled="!canEdit || isSaving"
            data-test="project-workspace-preview-template"
          />
          <span class="field-hint">最多 500 个字符，可使用工作项占位符。</span>
        </label>
      </div>

      <section class="repo-section" data-test="project-workspace-repos">
        <div class="repo-section__head">
          <div>
            <div class="repo-section__title">多仓库关联（GitLab / Gitee / GitHub）</div>
            <div class="field-hint">
              可自由关联多个代码托管平台仓库及各自的主版本分支与凭据标识；主仓库自动同步至上方兼容字段提交后端。
            </div>
          </div>
          <el-button
            v-if="canEdit"
            size="small"
            type="primary"
            plain
            :disabled="isSaving"
            data-test="project-workspace-repo-add"
            @click="addRepository"
          >
            新增关联仓库
          </el-button>
        </div>

        <el-empty
          v-if="repositories.length === 0"
          description="尚未添加扩展关联仓库，可点击「新增关联仓库」自由配置 GitLab / Gitee / GitHub"
          :image-size="56"
        />

        <div v-else class="repo-list">
          <div
            v-for="(repo, idx) in repositories"
            :key="idx"
            class="repo-card"
            data-test="project-workspace-repo-card"
          >
            <div class="repo-card__head">
              <div class="repo-card__badges">
                <el-tag size="small" effect="plain">{{ providerMeta(repo.provider).label }}</el-tag>
                <el-tag v-if="repo.primary" size="small" type="success">主仓库</el-tag>
              </div>
              <div v-if="canEdit" class="repo-card__actions">
                <el-button
                  v-if="!repo.primary"
                  size="small"
                  text
                  type="primary"
                  @click="setPrimaryRepository(idx)"
                >
                  设为主仓库
                </el-button>
                <el-button
                  size="small"
                  text
                  type="danger"
                  @click="removeRepository(idx)"
                >
                  移除
                </el-button>
              </div>
            </div>
            <div class="repo-card__grid">
              <div class="field-block">
                <span class="field-label">代码托管平台</span>
                <el-select
                  v-model="repo.provider"
                  filterable
                  no-match-text="无匹配项"
                  :disabled="!canEdit || isSaving"
                  @change="onRepoFieldChange(idx)"
                >
                  <el-option
                    v-for="opt in REPOSITORY_PROVIDER_OPTIONS"
                    :key="opt.value"
                    :label="opt.label"
                    :value="opt.value"
                  />
                </el-select>
              </div>
              <label class="field-block">
                <span class="field-label">仓库别名 / 用途</span>
                <el-input
                  v-model="repo.label"
                  placeholder="如：后端主仓库 / 前端镜像仓"
                  :disabled="!canEdit || isSaving"
                />
              </label>
              <label class="field-block">
                <span class="field-label">远程仓库地址</span>
                <el-input
                  v-model="repo.repositoryUrl"
                  placeholder="https://gitlab.example.com/group/repo.git"
                  :disabled="!canEdit || isSaving"
                  @input="onRepoFieldChange(idx)"
                />
              </label>
              <label class="field-block">
                <span class="field-label">项目标识</span>
                <el-input
                  v-model="repo.projectIdentifier"
                  :placeholder="providerMeta(repo.provider).idPlaceholder"
                  :disabled="!canEdit || isSaving"
                  @input="onRepoFieldChange(idx)"
                />
              </label>
              <label class="field-block">
                <span class="field-label">主版本分支</span>
                <el-input
                  v-model="repo.defaultBranch"
                  placeholder="main"
                  :disabled="!canEdit || isSaving"
                  @input="onRepoFieldChange(idx)"
                />
              </label>
              <label class="field-block">
                <span class="field-label">凭据标识（环境变量名）</span>
                <el-input
                  v-model="repo.credentialRef"
                  placeholder="如：GITLAB_DEV_TOKEN / GITHUB_TOKEN"
                  :disabled="!canEdit || isSaving"
                />
              </label>
            </div>
          </div>
        </div>
      </section>
    </div>

    <div v-else class="state-block" data-test="project-workspace-empty">
      <el-empty description="暂无项目工作空间配置" />
    </div>
  </section>
</template>

<style scoped>
.workspace-panel {
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 18px;
  border-bottom: 1px solid var(--n-100);
}

.panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.panel__sub {
  margin-top: 3px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.panel__actions {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

.panel__body {
  padding: 18px;
}

.state-block {
  padding: 24px 18px;
}

.state-block .el-button {
  margin-top: 12px;
}

.mb-4 {
  margin-bottom: 14px;
}

.inline-alert {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 14px;
}

.inline-alert .el-alert {
  flex: 1;
}

.workspace-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;
  margin-bottom: 14px;
  font-size: 12px;
  color: var(--n-600);
}

.workspace-tags {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 6px;
}

.workspace-priority-hint {
  margin-bottom: 14px;
}

.workspace-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px 16px;
}

.field-block {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}

.field-label {
  font-size: 12px;
  font-weight: 500;
  color: var(--n-700);
}

.field-hint {
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.field-block--full {
  grid-column: 1 / -1;
}

.repo-section {
  margin-top: 20px;
  padding-top: 16px;
  border-top: 1px solid var(--n-100);
}

.repo-section__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.repo-section__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.repo-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.repo-card {
  padding: 12px 14px;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  background: var(--n-50);
}

.repo-card__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 10px;
}

.repo-card__badges,
.repo-card__actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.repo-card__grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px 12px;
}

@media (max-width: 900px) {
  .workspace-grid,
  .repo-card__grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
