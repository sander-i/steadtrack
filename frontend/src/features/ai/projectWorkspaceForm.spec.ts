// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { makeProjectWorkspace } from '@/features/ai/aiTestFixtures'
import {
  PROJECT_WORKSPACE_LIMITS,
  emptyProjectWorkspaceForm,
  formFromProjectWorkspace,
  projectWorkspacePayload,
  validateProjectWorkspaceForm,
} from './projectWorkspaceForm'

function validForm() {
  return {
    name: '支付网关主工作空间',
    workspacePath: '/opt/steadtrack/workspace/pay',
    repositoryUrl: 'https://git.example.com/team/repo.git',
    gitlabProjectId: '12345',
    defaultBranch: 'main',
    previewUrlTemplate: 'https://preview.example.com/{itemKey}',
  }
}

describe('projectWorkspaceForm', () => {
  it('空表单全为空字符串', () => {
    expect(emptyProjectWorkspaceForm()).toEqual({
      name: '',
      workspacePath: '',
      repositoryUrl: '',
      gitlabProjectId: '',
      defaultBranch: '',
      previewUrlTemplate: '',
    })
  })

  it('从项目工作空间回填表单', () => {
    const workspace = makeProjectWorkspace({
      name: '支付网关主工作空间',
      workspacePath: '/opt/steadtrack/workspace/pay',
      repositoryUrl: 'https://git.example.com/team/repo.git',
      gitlabProjectId: '12345',
      defaultBranch: 'main',
      previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    })
    expect(formFromProjectWorkspace(workspace)).toEqual(validForm())
  })

  it('合法表单校验通过', () => {
    expect(validateProjectWorkspaceForm(validForm())).toBe('')
  })

  it('name 必填且上限 200', () => {
    expect(validateProjectWorkspaceForm({ ...validForm(), name: '   ' })).toBe(
      '请输入工作空间名称',
    )
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        name: 'a'.repeat(PROJECT_WORKSPACE_LIMITS.name + 1),
      }),
    ).toBe('工作空间名称最多 200 个字符')
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        name: 'a'.repeat(PROJECT_WORKSPACE_LIMITS.name),
      }),
    ).toBe('')
  })

  it('workspacePath 上限 500', () => {
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        workspacePath: 'a'.repeat(PROJECT_WORKSPACE_LIMITS.workspacePath + 1),
      }),
    ).toBe('工作空间路径最多 500 个字符')
  })

  it('repositoryUrl 允许 http / https / git@ 前缀并校验上限', () => {
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        repositoryUrl: 'http://git.example.com/team/repo.git',
      }),
    ).toBe('')
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        repositoryUrl: 'git@example.com:team/repo.git',
      }),
    ).toBe('')
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        repositoryUrl: 'ssh://git.example.com/team/repo.git',
      }),
    ).toBe('代码仓库地址必须以 http://、https:// 或 git@ 开头')
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        repositoryUrl: `https://${'a'.repeat(PROJECT_WORKSPACE_LIMITS.repositoryUrl)}`,
      }),
    ).toBe('代码仓库地址最多 500 个字符')
  })

  it('gitlabProjectId 非空必须是纯数字且上限 500', () => {
    expect(
      validateProjectWorkspaceForm({ ...validForm(), gitlabProjectId: 'team/repo' }),
    ).toBe('GitLab 项目标识必须为纯数字')
    expect(
      validateProjectWorkspaceForm({ ...validForm(), gitlabProjectId: '12a34' }),
    ).toBe('GitLab 项目标识必须为纯数字')
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        gitlabProjectId: '1'.repeat(PROJECT_WORKSPACE_LIMITS.gitlabProjectId + 1),
      }),
    ).toBe('GitLab 项目标识最多 500 个字符')
  })

  it('repositoryUrl 与 gitlabProjectId 必须同时填写或同时为空', () => {
    expect(
      validateProjectWorkspaceForm({ ...validForm(), gitlabProjectId: '' }),
    ).toBe('代码仓库地址与 GitLab 项目标识必须同时填写或同时留空')
    expect(
      validateProjectWorkspaceForm({ ...validForm(), repositoryUrl: '' }),
    ).toBe('代码仓库地址与 GitLab 项目标识必须同时填写或同时留空')
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        repositoryUrl: '',
        gitlabProjectId: '',
      }),
    ).toBe('')
  })

  it('defaultBranch 与 previewUrlTemplate 长度上限', () => {
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        defaultBranch: 'b'.repeat(PROJECT_WORKSPACE_LIMITS.defaultBranch + 1),
      }),
    ).toBe('默认分支最多 200 个字符')
    expect(
      validateProjectWorkspaceForm({
        ...validForm(),
        previewUrlTemplate: 'c'.repeat(PROJECT_WORKSPACE_LIMITS.previewUrlTemplate + 1),
      }),
    ).toBe('预览地址模板最多 500 个字符')
  })

  it('payload 会 trim 各字段', () => {
    expect(
      projectWorkspacePayload({
        name: '  支付网关主工作空间  ',
        workspacePath: '  /opt/steadtrack/workspace/pay  ',
        repositoryUrl: '  https://git.example.com/team/repo.git  ',
        gitlabProjectId: '  12345  ',
        defaultBranch: '  main  ',
        previewUrlTemplate: '  https://preview.example.com/{itemKey}  ',
      }),
    ).toEqual(validForm())
  })
})
