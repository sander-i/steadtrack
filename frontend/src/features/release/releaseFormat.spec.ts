// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import { ApiError } from '@/api/types'
import {
  addPathPattern,
  buildReleasePipelineSteps,
  buildUpdateProjectReleasePolicyPayload,
  deriveGitLabBranchUrl,
  deriveGitLabCommitUrl,
  formatBranchShortName,
  parseGitLabPipeline,
  safeExternalUrl,
  resolveGitLabFailureLink,
  formFromProjectReleasePolicy,
  hasUnapprovedHighRiskResolution,
  isViewingHistoricalRevision,
  parseConflictTestResults,
  parsePrecheckReport,
  resolveDetailPrimaryAction,
  resolveReleaseErrorMessage,
  shortSha,
  validateProjectReleasePolicyForm,
} from './releaseFormat'
import {
  SHA_BASE,
  makeCapabilities,
  makeDetail,
  makePolicy,
  makeResolution,
  makeRevisionDetail,
} from './releaseFixtures'

describe('releaseFormat', () => {
  it('shortSha 与分支格式化处理边界值', () => {
    expect(shortSha(SHA_BASE)).toBe('1111111')
    expect(shortSha(SHA_BASE, 10)).toBe('1111111111')
    expect(shortSha(null)).toBe('—')
    expect(shortSha('   ')).toBe('—')

    expect(formatBranchShortName('refs/heads/main')).toBe('main')
    expect(formatBranchShortName('feat/STEADTRACK-44')).toBe('feat/STEADTRACK-44')
    expect(formatBranchShortName('')).toBe('—')

    expect(
      deriveGitLabBranchUrl(
        'https://gitlab.example.com/team/steadtrack/-/merge_requests/215',
        'integration/ji-12/r3',
      ),
    ).toBe('https://gitlab.example.com/team/steadtrack/-/tree/integration/ji-12/r3')
    expect(deriveGitLabBranchUrl(null, 'integration/ji-12/r3')).toBe('')
  })

  it('GitLab 链接派生与失败跳转：校验协议、优先级与无数据不伪造', () => {
    const mrUrl = 'https://gitlab.example.com/team/steadtrack/-/merge_requests/215'
    expect(safeExternalUrl('javascript:alert(1)')).toBe('')
    expect(safeExternalUrl(' https://gitlab.example.com/a/b ')).toBe('https://gitlab.example.com/a/b')
    expect(deriveGitLabCommitUrl(mrUrl, SHA_BASE)).toBe(
      `https://gitlab.example.com/team/steadtrack/-/commit/${SHA_BASE}`,
    )
    expect(deriveGitLabCommitUrl('not-a-url', SHA_BASE)).toBe('')

    expect(parseGitLabPipeline(null)).toBeNull()
    expect(parseGitLabPipeline({})).toBeNull()
    expect(
      parseGitLabPipeline({
        pipeline: { status: 'failed', web_url: 'https://gitlab.example.com/team/steadtrack/-/pipelines/9' },
      }),
    ).toEqual({ status: 'failed', url: 'https://gitlab.example.com/team/steadtrack/-/pipelines/9' })
    expect(
      parseGitLabPipeline({ ciJobUrl: 'javascript:alert(1)', pipelineStatus: 'failed' }),
    ).toEqual({ status: 'failed', url: '' })

    expect(resolveGitLabFailureLink({})).toBeNull()
    expect(
      resolveGitLabFailureLink({
        mrUrl,
        integrationBranch: 'integration/ji-12/r3',
        integrationHeadSha: SHA_BASE,
        pipelineUrl: 'https://gitlab.example.com/team/steadtrack/-/pipelines/9',
      })?.url,
    ).toBe(mrUrl)
    expect(
      resolveGitLabFailureLink({
        repoUrl: 'https://gitlab.example.com/team/steadtrack',
        integrationBranch: 'integration/ji-12/r3',
      }),
    ).toEqual({
      label: '前往 GitLab 查看集成分支',
      url: 'https://gitlab.example.com/team/steadtrack/-/tree/integration/ji-12/r3',
    })
    expect(
      resolveGitLabFailureLink({
        repoUrl: 'https://gitlab.example.com/team/steadtrack',
        integrationHeadSha: SHA_BASE,
      })?.url,
    ).toBe(`https://gitlab.example.com/team/steadtrack/-/commit/${SHA_BASE}`)
    expect(
      resolveGitLabFailureLink({ pipelineUrl: 'https://gitlab.example.com/team/steadtrack/-/pipelines/9' }),
    ).toEqual({
      label: '前往 GitLab 查看流水线',
      url: 'https://gitlab.example.com/team/steadtrack/-/pipelines/9',
    })
  })

  it('resolveReleaseErrorMessage 优先识别 9xxx 发布域业务错误码', () => {
    const err9010 = new ApiError({ code: 9010, message: 'raw' })
    expect(resolveReleaseErrorMessage(err9010, 'fallback')).toBe('存在未批准的高风险冲突解决记录')

    const err9016 = new ApiError({ code: 9016, message: 'raw' })
    expect(resolveReleaseErrorMessage(err9016, 'fallback')).toBe('项目发布策略版本冲突')

    expect(resolveReleaseErrorMessage(new Error('自定义网络错误'), 'fallback')).toBe('自定义网络错误')
    expect(resolveReleaseErrorMessage(null, '默认兜底')).toBe('默认兜底')
  })

  it('buildReleasePipelineSteps 准确映射 5 步发布流水线状态', () => {
    const conflictSteps = buildReleasePipelineSteps('ACTIVE', 'CONFLICT')
    expect(conflictSteps.map((s) => [s.key, s.state])).toEqual([
      ['precheck', 'done'],
      ['resolve', 'error'],
      ['verify', 'pending'],
      ['freeze', 'pending'],
      ['publish', 'pending'],
    ])

    const readySteps = buildReleasePipelineSteps('ACTIVE', 'READY')
    expect(readySteps.map((s) => s.state)).toEqual(['done', 'done', 'done', 'active', 'pending'])

    const publishedSteps = buildReleasePipelineSteps('PUBLISHED', 'PUBLISHED')
    expect(publishedSteps.map((s) => s.state)).toEqual(['done', 'done', 'done', 'done', 'done'])

    const supersededSteps = buildReleasePipelineSteps('ACTIVE', 'SUPERSEDED')
    expect(supersededSteps.map((s) => s.state)).toEqual([
      'skipped',
      'skipped',
      'skipped',
      'skipped',
      'skipped',
    ])

    const historicalSteps = buildReleasePipelineSteps('ACTIVE', 'READY', 0, {
      isHistorical: true,
    })
    expect(historicalSteps.map((s) => s.state)).toEqual([
      'skipped',
      'skipped',
      'skipped',
      'skipped',
      'skipped',
    ])
  })

  it('resolveDetailPrimaryAction 严格收敛唯一主按钮与门禁阻断条件', () => {
    // 1. 历史版本强制只读
    const historical = makeDetail({
      currentRevision: 3,
      selectedRevision: makeRevisionDetail({ revision: 2, status: 'SUPERSEDED' }),
    })
    expect(isViewingHistoricalRevision(historical)).toBe(true)
    expect(resolveDetailPrimaryAction(historical)).toMatchObject({
      key: 'none',
      disabled: true,
    })

    // 2. READY 且存在未批准高风险冲突解决 -> 禁止冻结入队
    const highPending = makeDetail({
      selectedRevision: makeRevisionDetail({
        status: 'READY',
        conflictResolutions: [
          makeResolution({ finalRiskLevel: 'HIGH', approvalStatus: 'PENDING' }),
        ],
      }),
    })
    expect(hasUnapprovedHighRiskResolution(highPending.selectedRevision?.conflictResolutions)).toBe(
      true,
    )
    const highAction = resolveDetailPrimaryAction(highPending)
    expect(highAction.key).toBe('freeze')
    expect(highAction.disabled).toBe(true)
    expect(highAction.disabledReason).toContain('高风险')

    // 3. READY 且基线已漂移 -> 禁止冻结入队
    const drifted = makeDetail({ baseDrifted: true })
    expect(resolveDetailPrimaryAction(drifted)).toMatchObject({
      key: 'freeze',
      disabled: true,
    })

    // 4. READY 且全部门禁通过 -> 允许冻结入队（统一使用 primary 色调）
    const ready = makeDetail()
    expect(resolveDetailPrimaryAction(ready)).toMatchObject({
      key: 'freeze',
      label: '审批并冻结入队',
      tone: 'primary',
      disabled: false,
    })

    // 5. PUBLISHED -> 整体回滚，受 canRollback 约束
    const publishedNoPerm = makeDetail({
      status: 'PUBLISHED',
      selectedRevision: makeRevisionDetail({ status: 'PUBLISHED' }),
      capabilities: makeCapabilities({ canRollback: false }),
    })
    expect(resolveDetailPrimaryAction(publishedNoPerm)).toMatchObject({
      key: 'rollback',
      disabled: true,
    })
  })

  it('parsePrecheckReport 与 parseConflictTestResults 强类型解析非完整载荷', () => {
    const precheck = parsePrecheckReport({
      passed: false,
      l1Conflicts: [
        {
          workItemId: 402,
          itemKey: 'STEADTRACK-44',
          mergeOrder: 2,
          conflictWithWorkItemIds: ['401'],
          conflictFiles: ['SecurityConfig.java'],
          reason: '同文件第 38 行冲突',
        },
      ],
      migrationCollisions: [
        {
          migrationVersion: 'V29',
          files: ['V29__a.sql', 'V29__b.sql'],
          workItemIds: ['STEADTRACK-43', 'STEADTRACK-44'],
        },
      ],
      unmergeableBinaryOrLockFiles: ['pnpm-lock.yaml'],
      l2Overlaps: [{ pathOrModule: 'order', workItemIds: ['STEADTRACK-43', 'STEADTRACK-44'] }],
      hitHighRiskPaths: ['db/migration/**'],
    })

    expect(precheck.passed).toBe(false)
    expect(precheck.l1Conflicts).toHaveLength(1)
    expect(precheck.l1Conflicts[0]?.conflictFiles).toEqual(['SecurityConfig.java'])
    expect(precheck.migrationCollisions[0]?.migrationVersion).toBe('V29')
    expect(precheck.unmergeableBinaryOrLockFiles).toEqual(['pnpm-lock.yaml'])
    expect(precheck.hitHighRiskPaths).toEqual(['db/migration/**'])

    const tests = parseConflictTestResults({
      results: [{ workItemId: 401, itemKey: 'STEADTRACK-43', passed: true, commands: ['mvn test'], durationMs: 500 }],
    })
    expect(tests).toEqual([
      {
        workItemId: '401',
        itemKey: 'STEADTRACK-43',
        passed: true,
        commands: ['mvn test'],
        durationMs: 500,
        logTail: null,
      },
    ])
  })

  it('项目发布策略表单转换、路径规则去重与校验', () => {
    const policy = makePolicy()
    const form = formFromProjectReleasePolicy(policy)
    expect(form.defaultBaseRef).toBe('main')
    expect(form.highRiskPathPatterns).toEqual(['db/migration/**', 'auth/**'])

    expect(addPathPattern(form.highRiskPathPatterns, '')).toContain('请输入')
    expect(addPathPattern(form.highRiskPathPatterns, 'auth/**')).toContain('已存在')
    expect(addPathPattern(form.highRiskPathPatterns, 'payment/**')).toBe('')
    expect(form.highRiskPathPatterns).toContain('payment/**')

    form.defaultBaseRef = '  '
    expect(validateProjectReleasePolicyForm(form)).toContain('默认目标分支')
    form.defaultBaseRef = 'release/prod'
    form.maxResolveAttempts = 12
    expect(validateProjectReleasePolicyForm(form)).toContain('0 至 10')

    form.maxResolveAttempts = 4
    expect(validateProjectReleasePolicyForm(form)).toBe('')
    const payload = buildUpdateProjectReleasePolicyPayload(form)
    expect(payload.defaultBaseRef).toBe('release/prod')
    expect(payload.highRiskPathPatterns).toContain('payment/**')
  })
})
