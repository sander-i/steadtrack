// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { AI_STAGE_ORDER } from '@/api/ai'
import { AI_CRON_DEFAULT_EXPRESSION } from '@/features/ai/aiCron'
import {
  emptyGlobalAiConfigForm,
  formFromGlobalConfig,
  globalConfigPayload,
  validateGlobalAiConfigForm,
} from './globalAiConfigForm'
import { makeGlobalConfig } from './aiTestFixtures'

describe('globalAiConfigForm', () => {
  it('空表单默认值：四阶段、默认 2 并发上限回退值、默认 cron、仓库字段为空', () => {
    const form = emptyGlobalAiConfigForm()
    expect(form.enabled).toBe(false)
    expect(form.configMode).toBe('GLOBAL')
    expect(form.stages).toEqual([...AI_STAGE_ORDER])
    expect(form.maxConcurrency).toBe(1)
    expect(form.stageTimeoutSeconds).toBe(7200)
    expect(form.maxRetries).toBe(2)
    expect(form.cronEnabled).toBe(false)
    expect(form.cronExpression).toBe(AI_CRON_DEFAULT_EXPRESSION)
    expect(form.defaultStage).toBe('')
    expect(form.defaultChangeCategory).toBe('')
    expect(form.precheckRules.repositoryUrl).toBe('')
    expect(form.precheckRules.gitlabProjectId).toBe('')
    expect(form.precheckRules.previewUrlTemplate).toBe('')
    expect(validateGlobalAiConfigForm(form)).toBe('')
  })

  it('formFromGlobalConfig：回填策略与定时字段，仓库字段固定为空并回退非法值', () => {
    const form = formFromGlobalConfig(
      makeGlobalConfig({
        stages: ['RELEASE', 'CODING'],
        maxConcurrency: Number.NaN,
        stageTimeoutSeconds: Number.NaN,
        maxRetries: Number.NaN,
        cronEnabled: true,
        cronExpression: '0 30 9 * * 1-5',
        defaultStage: 'TESTING',
        defaultChangeCategory: 'PAGE_ADJUST',
        precheckRules: {
          ...makeGlobalConfig().precheckRules,
          repositoryUrl: 'https://ignored.example.com/repo.git',
          gitlabProjectId: 'ignored/project',
          previewUrlTemplate: 'https://ignored.example.com/{itemKey}',
        },
      }),
    )
    expect(form.configMode).toBe('GLOBAL')
    expect(form.enabled).toBe(false)
    expect(form.stages).toEqual(['CODING', 'RELEASE'])
    expect(form.maxConcurrency).toBe(1)
    expect(form.stageTimeoutSeconds).toBe(7200)
    expect(form.maxRetries).toBe(2)
    expect(form.cronEnabled).toBe(true)
    expect(form.cronExpression).toBe('0 30 9 * * 1-5')
    expect(form.defaultStage).toBe('TESTING')
    expect(form.defaultChangeCategory).toBe('PAGE_ADJUST')
    expect(form.precheckRules.repositoryUrl).toBe('')
    expect(form.precheckRules.gitlabProjectId).toBe('')
    expect(form.precheckRules.previewUrlTemplate).toBe('')
  })

  it('globalConfigPayload 不包含 enabled / configMode，仓库三字段始终为空串', () => {
    const form = formFromGlobalConfig(makeGlobalConfig({ maxConcurrency: 4 }))
    form.enabled = true
    form.precheckRules.repositoryUrl = ' https://repo.git.example.com '
    form.precheckRules.gitlabProjectId = 'g/p'
    form.precheckRules.previewUrlTemplate = 'https://pre.example.com/{itemKey}'
    form.cronEnabled = true
    form.cronExpression = ' 0 0 2 * * * '
    form.defaultStage = 'TESTING'
    form.defaultChangeCategory = 'ADD_FIELD'

    const payload = globalConfigPayload(form)
    expect(payload).not.toHaveProperty('enabled')
    expect(payload).not.toHaveProperty('configMode')
    expect(payload).toMatchObject({
      stages: ['CODING', 'TESTING', 'ACCEPTANCE', 'RELEASE'],
      maxConcurrency: 4,
      cronEnabled: true,
      cronExpression: '0 0 2 * * *',
      defaultStage: 'TESTING',
      defaultChangeCategory: 'ADD_FIELD',
      precheckRules: {
        repositoryUrl: '',
        gitlabProjectId: '',
        previewUrlTemplate: '',
      },
    })
  })

  it('校验：全局 cron 非法、默认阶段不属于启用阶段、默认类别不在允许列表', () => {
    const form = emptyGlobalAiConfigForm()
    form.cronEnabled = true
    form.cronExpression = '0 0 2 * *'
    expect(validateGlobalAiConfigForm(form)).toContain('定时表达式需为 6 段')
    form.cronEnabled = false
    form.cronExpression = ''
    expect(validateGlobalAiConfigForm(form)).toBe('')

    form.stages = ['CODING']
    form.defaultStage = 'RELEASE'
    expect(validateGlobalAiConfigForm(form)).toBe('默认阶段必须是已启用的阶段')
    form.defaultStage = ''

    form.precheckRules.allowedChangeCategories = ['ADD_FIELD']
    form.defaultChangeCategory = 'PAGE_ADJUST'
    expect(validateGlobalAiConfigForm(form)).toBe('默认改动类别必须是允许的改动类别')
  })
})
