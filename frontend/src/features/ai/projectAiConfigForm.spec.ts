// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { AI_STAGE_ORDER, type AiChangeCategory, type AiProjectConfig, type AiStage } from '@/api/ai'
import {
  addHighRiskKeyword,
  DEFAULT_HIGH_RISK_KEYWORDS,
  emptyProjectAiConfigForm,
  formFromCustomConfig,
  formFromProjectConfig,
  projectConfigPayload,
  validateProjectAiConfigForm,
} from './projectAiConfigForm'
import { makeCustomConfig, makeProjectConfig } from './aiTestFixtures'

describe('projectAiConfigForm 转换', () => {
  it('空表单默认值：关闭、四阶段、自动推进、发布需确认、2 次重试', () => {
    const form = emptyProjectAiConfigForm()
    expect(form.enabled).toBe(false)
    expect(form.stages).toEqual([...AI_STAGE_ORDER])
    expect(form.autoAdvance).toBe(true)
    expect(form.releaseRequireApproval).toBe(true)
    expect(form.maxConcurrency).toBe(1)
    expect(form.stageTimeoutSeconds).toBe(7200)
    expect(form.maxRetries).toBe(2)
    expect(form.precheckRules.allowedTypes).toEqual(['REQUIREMENT', 'BUG'])
    expect(form.precheckRules.highRiskKeywords).toEqual([...DEFAULT_HIGH_RISK_KEYWORDS])
    expect(form.precheckRules.allowedChangeCategories).toEqual([
      'ADD_FIELD',
      'PAGE_ADJUST',
      'NEW_FEATURE_LOW_RISK',
    ])
    expect(form.configMode).toBe('GLOBAL')
    expect(form.cronEnabled).toBe(false)
    expect(form.cronExpression).toBe('0 0 2 * * *')
    expect(form.defaultStage).toBe('')
    expect(form.defaultChangeCategory).toBe('')
  })

  it('formFromProjectConfig：映射 configMode、cron 与默认阶段 / 类别，非法值回退', () => {
    const form = formFromProjectConfig(
      makeProjectConfig({
        configMode: 'GLOBAL',
        cronEnabled: true,
        cronExpression: '0 30 9 * * 1-5',
        defaultStage: 'RELEASE',
        defaultChangeCategory: 'PAGE_ADJUST',
      }),
    )
    expect(form.configMode).toBe('GLOBAL')
    expect(form.cronEnabled).toBe(true)
    expect(form.cronExpression).toBe('0 30 9 * * 1-5')
    expect(form.defaultStage).toBe('RELEASE')
    expect(form.defaultChangeCategory).toBe('PAGE_ADJUST')

    const invalid = formFromProjectConfig(
      makeProjectConfig({
        configMode: 'UNKNOWN' as unknown as 'CUSTOM',
        cronExpression: null as unknown as string,
        defaultStage: 'UNKNOWN' as unknown as AiStage,
        defaultChangeCategory: null,
      }),
    )
    expect(invalid.configMode).toBe('CUSTOM')
    expect(invalid.cronExpression).toBe('0 0 2 * * *')
    expect(invalid.defaultStage).toBe('')
    expect(invalid.defaultChangeCategory).toBe('')
  })

  it('formFromCustomConfig：回填项目自定义值并保留当前仓库映射与 enabled', () => {
    const custom = makeCustomConfig({
      maxConcurrency: 5,
      cronEnabled: true,
      cronExpression: '0 0 3 * * *',
      defaultStage: 'TESTING',
      defaultChangeCategory: 'NEW_FEATURE_LOW_RISK',
      precheckRules: {
        ...makeCustomConfig().precheckRules,
        repositoryUrl: 'https://old.git.example.com/repo.git',
        gitlabProjectId: 'old/repo',
        previewUrlTemplate: 'https://old.pre.example.com/{itemKey}',
      },
    })
    const form = formFromCustomConfig(custom, {
      enabled: true,
      repositoryUrl: 'https://new.git.example.com/repo.git',
      gitlabProjectId: 'new/repo',
      previewUrlTemplate: 'https://new.pre.example.com/{itemKey}',
    })
    expect(form.enabled).toBe(true)
    expect(form.configMode).toBe('CUSTOM')
    expect(form.maxConcurrency).toBe(5)
    expect(form.cronEnabled).toBe(true)
    expect(form.cronExpression).toBe('0 0 3 * * *')
    expect(form.defaultStage).toBe('TESTING')
    expect(form.defaultChangeCategory).toBe('NEW_FEATURE_LOW_RISK')
    expect(form.precheckRules.repositoryUrl).toBe('https://new.git.example.com/repo.git')
    expect(form.precheckRules.gitlabProjectId).toBe('new/repo')
    expect(form.precheckRules.previewUrlTemplate).toBe('https://new.pre.example.com/{itemKey}')

    const fallback = formFromCustomConfig(custom, { enabled: false })
    expect(fallback.enabled).toBe(false)
    expect(fallback.precheckRules.repositoryUrl).toBe('https://old.git.example.com/repo.git')
  })

  it('formFromProjectConfig：阶段去重排序、规则大写去重、缺失规则回退默认', () => {
    const config: AiProjectConfig = makeProjectConfig({
      stages: ['RELEASE', 'CODING', 'CODING', 'UNKNOWN' as unknown as AiStage],
      precheckRules: {
        allowedTypes: [' bug ', 'REQUIREMENT', 'BUG'],
        estimateThresholdHours: 8,
        childThreshold: 3,
        highRiskKeywords: ['支付'],
        allowedChangeCategories: ['add_field', 'PAGE_ADJUST'],
        repositoryUrl: 'https://repo.example.com',
        gitlabProjectId: 'g/p',
        previewUrlTemplate: 'https://pre.example.com/{itemKey}',
      },
      maxConcurrency: Number.NaN,
      maxRetries: 0,
    })
    const form = formFromProjectConfig(config)
    expect(form.stages).toEqual(['CODING', 'RELEASE'])
    expect(form.precheckRules.allowedTypes).toEqual(['BUG', 'REQUIREMENT'])
    expect(form.precheckRules.allowedChangeCategories).toEqual(['ADD_FIELD', 'PAGE_ADJUST'])
    expect(form.precheckRules.estimateThresholdHours).toBe(8)
    expect(form.precheckRules.childThreshold).toBe(3)
    expect(form.maxConcurrency).toBe(1)
    expect(form.maxRetries).toBe(0)
    expect(form.precheckRules.repositoryUrl).toBe('https://repo.example.com')

    const emptyRules = formFromProjectConfig(
      makeProjectConfig({
        precheckRules: {
          allowedTypes: [],
          estimateThresholdHours: Number.NaN,
          childThreshold: Number.NaN,
          highRiskKeywords: [],
          allowedChangeCategories: [],
          repositoryUrl: '',
          gitlabProjectId: '',
          previewUrlTemplate: '',
        },
      }),
    )
    expect(emptyRules.precheckRules.allowedTypes).toEqual(['REQUIREMENT', 'BUG'])
    expect(emptyRules.precheckRules.allowedChangeCategories).toHaveLength(3)
    expect(emptyRules.precheckRules.estimateThresholdHours).toBe(16)
    expect(emptyRules.precheckRules.childThreshold).toBe(5)
  })

  it('projectConfigPayload 裁剪空白、去重并排序阶段', () => {
    const form = emptyProjectAiConfigForm()
    form.enabled = true
    form.stages = ['RELEASE', 'CODING', 'CODING']
    form.maxConcurrency = 3
    form.precheckRules.allowedTypes = ['bug', 'BUG', ' requirement ']
    form.precheckRules.highRiskKeywords = [' 支付 ', '支付', '', '认证']
    form.precheckRules.allowedChangeCategories = ['add_field', 'ADD_FIELD', 'PAGE_ADJUST']
    form.precheckRules.repositoryUrl = '  https://repo.example.com  '
    form.precheckRules.gitlabProjectId = '  g/p '
    form.precheckRules.previewUrlTemplate = '  https://pre.example.com  '

    const payload = projectConfigPayload(form)
    expect(payload.enabled).toBe(true)
    expect(payload.stages).toEqual(['CODING', 'RELEASE'])
    expect(payload.maxConcurrency).toBe(3)
    expect(payload.precheckRules.allowedTypes).toEqual(['BUG', 'REQUIREMENT'])
    expect(payload.precheckRules.highRiskKeywords).toEqual(['支付', '认证'])
    expect(payload.precheckRules.allowedChangeCategories).toEqual(['ADD_FIELD', 'PAGE_ADJUST'])
    expect(payload.precheckRules.repositoryUrl).toBe('https://repo.example.com')
    expect(payload.precheckRules.gitlabProjectId).toBe('g/p')
    expect(payload.precheckRules.previewUrlTemplate).toBe('https://pre.example.com')
  })

  it('projectConfigPayload 包含 configMode、裁剪后的 cron 与默认值（非法默认值置 null）', () => {
    const form = emptyProjectAiConfigForm()
    form.configMode = 'CUSTOM'
    form.cronEnabled = true
    form.cronExpression = ' 0 30 9 * * 1-5 '
    form.defaultStage = 'TESTING'
    form.defaultChangeCategory = 'ADD_FIELD'
    const payload = projectConfigPayload(form)
    expect(payload.configMode).toBe('CUSTOM')
    expect(payload.cronEnabled).toBe(true)
    expect(payload.cronExpression).toBe('0 30 9 * * 1-5')
    expect(payload.defaultStage).toBe('TESTING')
    expect(payload.defaultChangeCategory).toBe('ADD_FIELD')

    form.configMode = 'GLOBAL'
    form.defaultStage = 'BAD' as unknown as AiStage
    form.defaultChangeCategory = null as unknown as AiChangeCategory
    const fallback = projectConfigPayload(form)
    expect(fallback.configMode).toBe('GLOBAL')
    expect(fallback.defaultStage).toBeNull()
    expect(fallback.defaultChangeCategory).toBeNull()
  })
})

describe('validateProjectAiConfigForm 校验边界', () => {
  it('默认表单通过', () => {
    expect(validateProjectAiConfigForm(emptyProjectAiConfigForm())).toBe('')
  })

  it('并发 / 超时 / 重试边界', () => {
    const form = emptyProjectAiConfigForm()
    form.maxConcurrency = 0
    expect(validateProjectAiConfigForm(form)).toBe('最大并发数需为 1–50 的整数')
    form.maxConcurrency = 51
    expect(validateProjectAiConfigForm(form)).toBe('最大并发数需为 1–50 的整数')
    form.maxConcurrency = 1.5
    expect(validateProjectAiConfigForm(form)).toBe('最大并发数需为 1–50 的整数')
    form.maxConcurrency = 50

    form.stageTimeoutSeconds = 59
    expect(validateProjectAiConfigForm(form)).toBe('单阶段超时需为 60–86400 秒的整数')
    form.stageTimeoutSeconds = 86401
    expect(validateProjectAiConfigForm(form)).toBe('单阶段超时需为 60–86400 秒的整数')
    form.stageTimeoutSeconds = 86400

    form.maxRetries = -1
    expect(validateProjectAiConfigForm(form)).toBe('最大重试次数需为 0–10 的整数')
    form.maxRetries = 11
    expect(validateProjectAiConfigForm(form)).toBe('最大重试次数需为 0–10 的整数')
    form.maxRetries = 10
    expect(validateProjectAiConfigForm(form)).toBe('')
  })

  it('预检规则边界', () => {
    const form = emptyProjectAiConfigForm()
    form.precheckRules.estimateThresholdHours = -1
    expect(validateProjectAiConfigForm(form)).toBe('预估工时阈值需在 0–10000 小时之间')
    form.precheckRules.estimateThresholdHours = 10001
    expect(validateProjectAiConfigForm(form)).toBe('预估工时阈值需在 0–10000 小时之间')
    form.precheckRules.estimateThresholdHours = 16

    form.precheckRules.childThreshold = 1.2
    expect(validateProjectAiConfigForm(form)).toBe('子项数阈值需为 0–1000 的整数')
    form.precheckRules.childThreshold = 1001
    expect(validateProjectAiConfigForm(form)).toBe('子项数阈值需为 0–1000 的整数')
    form.precheckRules.childThreshold = 5

    form.precheckRules.allowedTypes = []
    expect(validateProjectAiConfigForm(form)).toBe('至少允许一种工作项类型（需求 / BUG）')
    form.precheckRules.allowedTypes = ['REQUIREMENT', 'TASK']
    expect(validateProjectAiConfigForm(form)).toBe('允许类型仅支持需求 / BUG')
    form.precheckRules.allowedTypes = ['REQUIREMENT']

    form.precheckRules.allowedChangeCategories = ['ADD_FIELD', 'BAD']
    expect(validateProjectAiConfigForm(form)).toBe('允许的改动类别包含不支持的值')
    form.precheckRules.allowedChangeCategories = []

    form.precheckRules.highRiskKeywords = Array.from({ length: 201 }, (_, i) => `k${i}`)
    expect(validateProjectAiConfigForm(form)).toBe('高风险关键词最多 200 个')
    form.precheckRules.highRiskKeywords = ['x'.repeat(101)]
    expect(validateProjectAiConfigForm(form)).toBe('单个高风险关键词不能超过 100 字')
    form.precheckRules.highRiskKeywords = []

    form.precheckRules.repositoryUrl = 'x'.repeat(501)
    expect(validateProjectAiConfigForm(form)).toBe('代码仓库地址不能超过 500 字符')
    form.precheckRules.repositoryUrl = ''
    form.precheckRules.gitlabProjectId = 'x'.repeat(501)
    expect(validateProjectAiConfigForm(form)).toBe('GitLab 项目标识不能超过 500 字符')
    form.precheckRules.gitlabProjectId = ''
    form.precheckRules.previewUrlTemplate = 'x'.repeat(501)
    expect(validateProjectAiConfigForm(form)).toBe('预览地址模板不能超过 500 字符')
    form.precheckRules.previewUrlTemplate = ''
    expect(validateProjectAiConfigForm(form)).toBe('')
  })

  it('默认阶段 / 默认改动类别必须属于已启用范围，cron 按启用或非空校验', () => {
    const form = emptyProjectAiConfigForm()
    form.stages = ['CODING']
    form.defaultStage = 'RELEASE'
    expect(validateProjectAiConfigForm(form)).toBe('默认阶段必须是已启用的阶段')
    form.defaultStage = ''

    form.precheckRules.allowedChangeCategories = ['ADD_FIELD']
    form.defaultChangeCategory = 'PAGE_ADJUST'
    expect(validateProjectAiConfigForm(form)).toBe('默认改动类别必须是允许的改动类别')
    form.defaultChangeCategory = 'ADD_FIELD'
    form.precheckRules.allowedChangeCategories = []
    expect(validateProjectAiConfigForm(form)).toBe('默认改动类别必须是允许的改动类别')
    form.defaultChangeCategory = ''

    form.cronEnabled = false
    form.cronExpression = ''
    expect(validateProjectAiConfigForm(form)).toBe('')
    form.cronExpression = 'bad'
    expect(validateProjectAiConfigForm(form)).toContain('定时表达式需为 6 段')
    form.cronExpression = ''
    form.cronEnabled = true
    expect(validateProjectAiConfigForm(form)).toBe('定时表达式不能为空')
    form.cronExpression = '0 0 2 * * *'
    expect(validateProjectAiConfigForm(form)).toBe('')
  })
})

describe('addHighRiskKeyword', () => {
  it('裁剪、忽略空串、拒绝重复与超限', () => {
    const form = emptyProjectAiConfigForm()
    form.precheckRules.highRiskKeywords = ['支付']

    expect(addHighRiskKeyword(form, '   ')).toBe('')
    expect(form.precheckRules.highRiskKeywords).toEqual(['支付'])

    expect(addHighRiskKeyword(form, ' 认证 ')).toBe('')
    expect(form.precheckRules.highRiskKeywords).toEqual(['支付', '认证'])

    expect(addHighRiskKeyword(form, '支付')).toBe('关键词已存在')
    expect(addHighRiskKeyword(form, 'x'.repeat(101))).toBe('单个高风险关键词不能超过 100 字')

    form.precheckRules.highRiskKeywords = Array.from({ length: 200 }, (_, i) => `k${i}`)
    expect(addHighRiskKeyword(form, 'new')).toBe('高风险关键词最多 200 个')
    expect(form.precheckRules.highRiskKeywords).toHaveLength(200)
  })
})
