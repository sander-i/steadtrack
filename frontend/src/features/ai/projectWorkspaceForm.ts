// SPDX-License-Identifier: MIT
import type {
  AiProjectWorkspace,
  AiProjectWorkspaceUpdateRequest,
} from '@/api/ai'

/**
 * 项目工作空间表单模型与校验（纯函数，供单测）。
 *
 * 校验规则与后端 PUT /projects/{key}/workspace 保持一致：
 * - name 必填且不超过 200；
 * - workspacePath 不超过 500；
 * - repositoryUrl 不超过 500，非空必须以 http://、https:// 或 git@ 开头；
 * - gitlabProjectId 不超过 500，非空必须为纯数字；
 * - repositoryUrl 与 gitlabProjectId 必须同时填写或同时留空；
 * - defaultBranch 不超过 200；
 * - previewUrlTemplate 不超过 500。
 */
export type RepositoryProvider = 'GITLAB' | 'GITEE' | 'GITHUB'

export const REPOSITORY_PROVIDER_OPTIONS: ReadonlyArray<{
  value: RepositoryProvider
  label: string
  idPlaceholder: string
  idHint: string
}> = [
  {
    value: 'GITLAB',
    label: 'GitLab',
    idPlaceholder: '12345',
    idHint: 'GitLab 项目数字 ID，与仓库地址成对填写',
  },
  {
    value: 'GITEE',
    label: 'Gitee',
    idPlaceholder: 'owner/repo',
    idHint: '可选，Gitee 仓库路径标识（如 org/repo）',
  },
  {
    value: 'GITHUB',
    label: 'GitHub',
    idPlaceholder: 'owner/repo',
    idHint: '可选，GitHub 仓库路径标识（如 org/repo）',
  },
]

export interface WorkspaceRepositoryEntry {
  provider: RepositoryProvider
  label: string
  repositoryUrl: string
  projectIdentifier: string
  defaultBranch: string
  credentialRef: string
  primary: boolean
}

export function detectRepositoryProvider(url: string): RepositoryProvider {
  const lower = url.trim().toLowerCase()
  if (lower.includes('gitee.com') || lower.includes('gitee.')) {
    return 'GITEE'
  }
  if (lower.includes('github.com') || lower.includes('github.')) {
    return 'GITHUB'
  }
  return 'GITLAB'
}

export function createEmptyRepositoryEntry(
  provider: RepositoryProvider = 'GITLAB',
  primary = false,
): WorkspaceRepositoryEntry {
  return {
    provider,
    label: '',
    repositoryUrl: '',
    projectIdentifier: '',
    defaultBranch: 'main',
    credentialRef: '',
    primary,
  }
}

export function workspaceRepositoriesStorageKey(projectKey: string): string {
  return `steadtrack.workspace.repos.${projectKey.trim().toUpperCase()}`
}

export interface ProjectWorkspaceForm {
  name: string
  workspacePath: string
  repositoryUrl: string
  gitlabProjectId: string
  defaultBranch: string
  previewUrlTemplate: string
}

export const PROJECT_WORKSPACE_LIMITS = {
  name: 200,
  workspacePath: 500,
  repositoryUrl: 500,
  gitlabProjectId: 500,
  defaultBranch: 200,
  previewUrlTemplate: 500,
} as const

export function emptyProjectWorkspaceForm(): ProjectWorkspaceForm {
  return {
    name: '',
    workspacePath: '',
    repositoryUrl: '',
    gitlabProjectId: '',
    defaultBranch: '',
    previewUrlTemplate: '',
  }
}

export function formFromProjectWorkspace(
  workspace: AiProjectWorkspace,
): ProjectWorkspaceForm {
  return {
    name: workspace.name ?? '',
    workspacePath: workspace.workspacePath ?? '',
    repositoryUrl: workspace.repositoryUrl ?? '',
    gitlabProjectId: workspace.gitlabProjectId ?? '',
    defaultBranch: workspace.defaultBranch ?? '',
    previewUrlTemplate: workspace.previewUrlTemplate ?? '',
  }
}

export function validateProjectWorkspaceForm(form: ProjectWorkspaceForm): string {
  const name = form.name.trim()
  if (!name) {
    return '请输入工作空间名称'
  }
  if (name.length > PROJECT_WORKSPACE_LIMITS.name) {
    return `工作空间名称最多 ${PROJECT_WORKSPACE_LIMITS.name} 个字符`
  }

  const workspacePath = form.workspacePath.trim()
  if (workspacePath.length > PROJECT_WORKSPACE_LIMITS.workspacePath) {
    return `工作空间路径最多 ${PROJECT_WORKSPACE_LIMITS.workspacePath} 个字符`
  }

  const repositoryUrl = form.repositoryUrl.trim()
  if (repositoryUrl.length > PROJECT_WORKSPACE_LIMITS.repositoryUrl) {
    return `代码仓库地址最多 ${PROJECT_WORKSPACE_LIMITS.repositoryUrl} 个字符`
  }
  if (repositoryUrl) {
    const lower = repositoryUrl.toLowerCase()
    if (
      !lower.startsWith('http://') &&
      !lower.startsWith('https://') &&
      !repositoryUrl.startsWith('git@')
    ) {
      return '代码仓库地址必须以 http://、https:// 或 git@ 开头'
    }
  }

  const gitlabProjectId = form.gitlabProjectId.trim()
  if (gitlabProjectId.length > PROJECT_WORKSPACE_LIMITS.gitlabProjectId) {
    return `GitLab 项目标识最多 ${PROJECT_WORKSPACE_LIMITS.gitlabProjectId} 个字符`
  }
  if (gitlabProjectId && !/^\d+$/.test(gitlabProjectId)) {
    return 'GitLab 项目标识必须为纯数字'
  }

  if (Boolean(repositoryUrl) !== Boolean(gitlabProjectId)) {
    return '代码仓库地址与 GitLab 项目标识必须同时填写或同时留空'
  }

  const defaultBranch = form.defaultBranch.trim()
  if (defaultBranch.length > PROJECT_WORKSPACE_LIMITS.defaultBranch) {
    return `默认分支最多 ${PROJECT_WORKSPACE_LIMITS.defaultBranch} 个字符`
  }

  const previewUrlTemplate = form.previewUrlTemplate.trim()
  if (previewUrlTemplate.length > PROJECT_WORKSPACE_LIMITS.previewUrlTemplate) {
    return `预览地址模板最多 ${PROJECT_WORKSPACE_LIMITS.previewUrlTemplate} 个字符`
  }

  return ''
}

export function projectWorkspacePayload(
  form: ProjectWorkspaceForm,
): AiProjectWorkspaceUpdateRequest {
  return {
    name: form.name.trim(),
    workspacePath: form.workspacePath.trim(),
    repositoryUrl: form.repositoryUrl.trim(),
    gitlabProjectId: form.gitlabProjectId.trim(),
    defaultBranch: form.defaultBranch.trim(),
    previewUrlTemplate: form.previewUrlTemplate.trim(),
  }
}
