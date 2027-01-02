// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, expectTypeOf, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import {
  AI_ERROR_CODES,
  aiChangeCategoryLabel,
  aiIfMatch,
  aiJobStatusLabel,
  aiStageLabel,
  approveAiRelease,
  assignAiJobNode,
  cancelAiJob,
  clearAiExecutorNodeManualOverride,
  createAiExecutorNode,
  createAiIdempotencyKey,
  deleteAiExecutorNode,
  fetchAiJob,
  fetchAiJobSummary,
  fetchGlobalAiConfig,
  fetchItemAiConfig,
  fetchProjectAiConfig,
  fetchProjectWorkspace,
  isActiveJobStatus,
  isAiStage,
  isAssignableJobStatus,
  isKnownChangeCategory,
  isTerminalJobStatus,
  listAiJobs,
  listAllAiJobs,
  precheckBlockingChecks,
  retryAiJob,
  rotateAiExecutorNodeToken,
  runAiPrecheck,
  setAiExecutorNodeManualOverride,
  takeoverAiJob,
  transferAiJobNode,
  triggerAiJob,
  unassignAiJobNode,
  updateAiExecutorNode,
  updateGlobalAiConfig,
  updateItemAiConfig,
  updateProjectAiConfig,
  updateProjectWorkspace,
  type AiExecutorNodeCreateRequest,
  type AiExecutorNodeUpdateRequest,
  type AiGlobalConfigUpdateRequest,
  type AiItemConfigUpdateRequest,
  type AiProjectConfigUpdateRequest,
  type AiProjectWorkspaceUpdateRequest,
} from './ai'

const SILENT = { silentBusinessCodes: AI_ERROR_CODES }

describe('AI 自动化 API 契约', () => {
  beforeEach(() => {
    requestMock.mockReset()
    requestMock.mockResolvedValue({ data: {} })
  })

  it('项目配置读取 / 保存：路径、If-Match 与静默错误码', async () => {
    const config = { projectKey: 'PAY', version: '3' }
    requestMock.mockResolvedValue({ data: config })

    await expect(fetchProjectAiConfig('PAY')).resolves.toBe(config)
    expect(requestMock).toHaveBeenCalledWith({
      url: '/projects/PAY/ai-config',
      method: 'GET',
      ...SILENT,
    })

    const payload: AiProjectConfigUpdateRequest = {
      enabled: false,
      configMode: 'CUSTOM',
      stages: ['CODING'],
      autoAdvance: true,
      releaseRequireApproval: true,
      maxConcurrency: 1,
      stageTimeoutSeconds: 7200,
      maxRetries: 2,
      precheckRules: {
        allowedTypes: ['REQUIREMENT'],
        estimateThresholdHours: 16,
        childThreshold: 5,
        highRiskKeywords: [],
        allowedChangeCategories: ['ADD_FIELD'],
        repositoryUrl: '',
        gitlabProjectId: '',
        previewUrlTemplate: '',
      },
      cronEnabled: false,
      cronExpression: '0 0 2 * * *',
      defaultStage: 'CODING',
      defaultChangeCategory: 'ADD_FIELD',
    }
    requestMock.mockResolvedValue({ data: config })
    await expect(updateProjectAiConfig('PAY', '3', payload)).resolves.toBe(config)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/ai-config',
      method: 'PUT',
      headers: { 'If-Match': '"3"' },
      data: payload,
      ...SILENT,
    })
  })

  it('项目工作空间读取 / 保存：路径、If-Match 与静默错误码', async () => {
    const workspace = { projectKey: 'PAY', version: '2' }
    requestMock.mockResolvedValue({ data: workspace })

    await expect(fetchProjectWorkspace('PAY')).resolves.toBe(workspace)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/workspace',
      method: 'GET',
      ...SILENT,
    })

    const payload: AiProjectWorkspaceUpdateRequest = {
      name: '支付网关主工作空间',
      workspacePath: '/opt/steadtrack/workspace/pay',
      repositoryUrl: 'https://git.example.com/team/repo.git',
      gitlabProjectId: '12345',
      defaultBranch: 'main',
      previewUrlTemplate: 'https://preview.example.com/{itemKey}',
    }
    requestMock.mockResolvedValue({ data: workspace })
    await expect(updateProjectWorkspace('PAY', '2', payload)).resolves.toBe(workspace)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/projects/PAY/workspace',
      method: 'PUT',
      headers: { 'If-Match': '"2"' },
      data: payload,
      ...SILENT,
    })
  })

  it('节点覆盖仅可写入 OFFLINE，取消覆盖使用 DELETE', async () => {
    expectTypeOf(setAiExecutorNodeManualOverride).parameter(1).toEqualTypeOf<'OFFLINE'>()
    const url = '/ai-config/executor-nodes/node%2F1/manual-override'
    await setAiExecutorNodeManualOverride('node/1', 'OFFLINE', '  维护  ')
    expect(requestMock).toHaveBeenLastCalledWith({
      url,
      method: 'PUT',
      data: { status: 'OFFLINE', reason: '维护' },
      ...SILENT,
    })

    await clearAiExecutorNodeManualOverride('node/1')
    expect(requestMock).toHaveBeenLastCalledWith({ url, method: 'DELETE', ...SILENT })
  })

  it('执行器节点创建 / 更新 / 删除：路径编码、请求体与静默错误码', async () => {
    const node = { id: 'node-1', name: 'runner-1' }
    requestMock.mockResolvedValue({ data: node })

    const createPayload: AiExecutorNodeCreateRequest = {
      name: 'runner-1',
      token: '0123456789abcdef',
      capabilities: { stages: ['CODING'] },
    }
    await expect(createAiExecutorNode(createPayload)).resolves.toBe(node)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-config/executor-nodes',
      method: 'POST',
      data: createPayload,
      ...SILENT,
    })

    const updatePayload: AiExecutorNodeUpdateRequest = {
      name: 'runner-1b',
      token: 'fedcba9876543210',
      capabilities: {},
      enabled: false,
    }
    await expect(updateAiExecutorNode('node/1', updatePayload)).resolves.toBe(node)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-config/executor-nodes/node%2F1',
      method: 'PUT',
      data: updatePayload,
      ...SILENT,
    })

    const deletion = { code: 0, message: 'ok', data: null, traceId: 't-1' }
    requestMock.mockResolvedValue({ data: deletion })
    await expect(deleteAiExecutorNode('node/1')).resolves.toBe(deletion)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-config/executor-nodes/node%2F1',
      method: 'DELETE',
      ...SILENT,
    })
  })

  it('节点 Token 轮换：POST rotate-token 并返回一次性新 Token 响应', async () => {
    const rotated = {
      nodeId: 12,
      nodeName: 'regent-01',
      token: 'new-token-0123456789',
      issuedAt: '2026-12-18T02:00:00Z',
      previousTokenExpiresAt: '2026-12-18T02:05:00Z',
    }
    requestMock.mockResolvedValue({ data: rotated })

    await expect(rotateAiExecutorNodeToken('node/1')).resolves.toBe(rotated)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-config/executor-nodes/node%2F1/rotate-token',
      method: 'POST',
      ...SILENT,
    })
  })

  it('需求配置读取 / 保存：If-Match 使用需求覆盖版本', async () => {
    const config = { itemKey: 'PAY-12', version: '7' }
    requestMock.mockResolvedValue({ data: config })

    await expect(fetchItemAiConfig('PAY-12')).resolves.toBe(config)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-config',
      method: 'GET',
      ...SILENT,
    })

    const payload: AiItemConfigUpdateRequest = {
      enabled: null,
      stages: { CODING: 'ENABLED' },
      reason: '试点',
      bugSafeConfirmed: true,
    }
    requestMock.mockResolvedValue({ data: config })
    await expect(updateItemAiConfig('PAY-12', '7', payload)).resolves.toBe(config)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-config',
      method: 'PUT',
      headers: { 'If-Match': '"7"' },
      data: payload,
      ...SILENT,
    })

    await updateItemAiConfig('PAY-12', '7', { bugSafeConfirmed: false })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-config',
      method: 'PUT',
      headers: { 'If-Match': '"7"' },
      data: { bugSafeConfirmed: false },
      ...SILENT,
    })
  })

  it('全局配置读取 / 保存：路径、If-Match 与静默错误码', async () => {
    const config = { version: '3', editable: true }
    requestMock.mockResolvedValue({ data: config })

    await expect(fetchGlobalAiConfig()).resolves.toBe(config)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-config/global',
      method: 'GET',
      ...SILENT,
    })

    const payload: AiGlobalConfigUpdateRequest = {
      executorMode: 'REMOTE_AGENT',
      stages: ['CODING', 'TESTING'],
      autoAdvance: false,
      releaseRequireApproval: true,
      maxConcurrency: 2,
      stageTimeoutSeconds: 3600,
      maxRetries: 1,
      precheckRules: {
        allowedTypes: ['REQUIREMENT', 'BUG'],
        estimateThresholdHours: 12,
        childThreshold: 3,
        highRiskKeywords: ['支付'],
        allowedChangeCategories: ['ADD_FIELD'],
        repositoryUrl: '',
        gitlabProjectId: '',
        previewUrlTemplate: '',
      },
      cronEnabled: true,
      cronExpression: '0 0 2 * * *',
      defaultStage: 'CODING',
      defaultChangeCategory: null,
    }
    requestMock.mockResolvedValue({ data: config })
    await expect(updateGlobalAiConfig('3', payload)).resolves.toBe(config)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-config/global',
      method: 'PUT',
      headers: { 'If-Match': '"3"' },
      data: payload,
      ...SILENT,
    })
  })

  it('全局任务池列表与汇总：查询参数与空值裁剪', async () => {
    const page = { list: [], total: 0, page: 1, size: 20 }
    requestMock.mockResolvedValue({ data: page })
    await expect(
      listAllAiJobs({
        view: 'PENDING',
        projectKey: 'PAY',
        itemType: 'BUG',
        stage: 'CODING',
        status: 'QUEUED',
        q: '  回调 ',
        page: 2,
        size: 20,
      }),
    ).resolves.toBe(page)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs',
      method: 'GET',
      params: {
        view: 'PENDING',
        projectKey: 'PAY',
        itemType: 'BUG',
        stage: 'CODING',
        status: 'QUEUED',
        q: '回调',
        page: 2,
        size: 20,
      },
      ...SILENT,
    })

    await listAllAiJobs({ view: 'ALL', projectKey: '', q: '   ' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs',
      method: 'GET',
      params: { view: 'ALL' },
      ...SILENT,
    })

    const summary = { pending: '2', processing: '1', completed: '3', exception: '0', total: '6' }
    requestMock.mockResolvedValue({ data: summary })
    await expect(
      fetchAiJobSummary({ projectKey: 'PAY', itemType: 'BUG', stage: 'TESTING', q: ' 支付 ' }),
    ).resolves.toBe(summary)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/summary',
      method: 'GET',
      params: { projectKey: 'PAY', itemType: 'BUG', stage: 'TESTING', q: '支付' },
      ...SILENT,
    })

    await fetchAiJobSummary()
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/summary',
      method: 'GET',
      params: {},
      ...SILENT,
    })
  })

  it('预检：POST /work-items/{itemKey}/ai-precheck', async () => {
    const result = { result: 'PASS', checks: [] }
    requestMock.mockResolvedValue({ data: result })

    const payload = { stage: 'CODING' as const, changeCategory: 'ADD_FIELD' as const }
    await expect(runAiPrecheck('PAY-12', payload)).resolves.toBe(result)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-precheck',
      method: 'POST',
      data: payload,
      ...SILENT,
    })
  })

  it('任务列表：GET /work-items/{itemKey}/ai-jobs 带分页参数', async () => {
    const page = { list: [], total: 0, page: 1, size: 50 }
    requestMock.mockResolvedValue({ data: page })

    await expect(listAiJobs('PAY-12', { page: 1, size: 50 })).resolves.toBe(page)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-jobs',
      method: 'GET',
      params: { page: 1, size: 50 },
      ...SILENT,
    })

    await listAiJobs('PAY-12')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-jobs',
      method: 'GET',
      params: {},
      ...SILENT,
    })
  })

  it('触发：POST 带 Idempotency-Key 请求头', async () => {
    const job = { id: '11', status: 'QUEUED' }
    requestMock.mockResolvedValue({ data: job })

    const payload = {
      stage: 'CODING' as const,
      changeCategory: 'ADD_FIELD' as const,
      idempotencyKey: 'start-abc',
      skipPrerequisites: false,
    }
    await expect(triggerAiJob('PAY-12', payload)).resolves.toBe(job)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-jobs',
      method: 'POST',
      headers: { 'Idempotency-Key': 'start-abc' },
      data: payload,
      ...SILENT,
    })

    await triggerAiJob('PAY-12', { stage: 'TESTING' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/work-items/PAY-12/ai-jobs',
      method: 'POST',
      headers: {},
      data: { stage: 'TESTING' },
      ...SILENT,
    })
  })

  it('任务详情 / 取消 / 重试 / 接管 / 确认合并', async () => {
    const job = { id: '11' }
    requestMock.mockResolvedValue({ data: job })

    await expect(fetchAiJob('11')).resolves.toBe(job)
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11',
      method: 'GET',
      ...SILENT,
    })

    await cancelAiJob('11', '停止')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/cancel',
      method: 'POST',
      data: { reason: '停止' },
      ...SILENT,
    })

    await cancelAiJob('11')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/cancel',
      method: 'POST',
      data: { reason: null },
      ...SILENT,
    })

    await retryAiJob('11', { feedback: '继续', idempotencyKey: 'retry-1' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/retry',
      method: 'POST',
      headers: { 'Idempotency-Key': 'retry-1' },
      data: { feedback: '继续', idempotencyKey: 'retry-1' },
      ...SILENT,
    })

    await retryAiJob('11')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/retry',
      method: 'POST',
      headers: {},
      data: {},
      ...SILENT,
    })

    await takeoverAiJob('11', '人工处理')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/takeover',
      method: 'POST',
      data: { reason: '人工处理' },
      ...SILENT,
    })

    await approveAiRelease('11', '核对通过')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/approve-release',
      method: 'POST',
      data: { note: '核对通过' },
      ...SILENT,
    })

    await assignAiJobNode('11', {
      targetNode: 'win-gemini',
      reason: '手动指派',
      idempotencyKey: 'assign-k1',
    })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/assign',
      method: 'POST',
      headers: { 'Idempotency-Key': 'assign-k1' },
      data: { targetNode: 'win-gemini', reason: '手动指派', idempotencyKey: 'assign-k1' },
      ...SILENT,
    })

    await unassignAiJobNode('11', '恢复自动调度')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/assign',
      method: 'DELETE',
      params: { reason: '恢复自动调度' },
      ...SILENT,
    })

    await unassignAiJobNode('11')
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/assign',
      method: 'DELETE',
      params: undefined,
      ...SILENT,
    })

    await transferAiJobNode('11', {
      targetNode: 'exec-02',
      reason: '额度耗尽',
      idempotencyKey: 'transfer-k1',
    })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/transfer',
      method: 'POST',
      headers: { 'Idempotency-Key': 'transfer-k1' },
      data: { targetNode: 'exec-02', reason: '额度耗尽', idempotencyKey: 'transfer-k1' },
      ...SILENT,
    })

    await assignAiJobNode('11', { targetNode: 'win-gemini' })
    expect(requestMock).toHaveBeenLastCalledWith({
      url: '/ai-jobs/11/assign',
      method: 'POST',
      headers: {},
      data: { targetNode: 'win-gemini' },
      ...SILENT,
    })
  })

  it('路径参数做 URL 编码', async () => {
    await fetchProjectAiConfig('A B')
    expect(requestMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ url: '/projects/A%20B/ai-config' }),
    )
    await fetchProjectWorkspace('A B')
    expect(requestMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ url: '/projects/A%20B/workspace' }),
    )
    await fetchItemAiConfig('x/y')
    expect(requestMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ url: '/work-items/x%2Fy/ai-config' }),
    )
    await fetchAiJob('j/1')
    expect(requestMock).toHaveBeenLastCalledWith(
      expect.objectContaining({ url: '/ai-jobs/j%2F1' }),
    )
  })

  it('ETag / 幂等键 / 枚举辅助函数', () => {
    expect(aiIfMatch('5')).toBe('"5"')
    expect(aiIfMatch(5)).toBe('"5"')

    const keyA = createAiIdempotencyKey('start')
    const keyB = createAiIdempotencyKey('start')
    expect(keyA.startsWith('start-')).toBe(true)
    expect(keyA).not.toBe(keyB)
    expect(keyA.length).toBeLessThanOrEqual(128)

    expect(isAiStage('CODING')).toBe(true)
    expect(isAiStage('UNKNOWN')).toBe(false)
    expect(aiStageLabel('RELEASE')).toBe('AI 发布')
    expect(aiStageLabel('OTHER')).toBe('OTHER')
    expect(aiJobStatusLabel('WAITING_APPROVAL')).toBe('等待发布确认')
    expect(aiJobStatusLabel('WEIRD')).toBe('WEIRD')
    expect(aiChangeCategoryLabel('ADD_FIELD')).toBe('新增字段')
    expect(aiChangeCategoryLabel('X')).toBe('X')
    expect(isKnownChangeCategory('PAGE_ADJUST')).toBe(true)
    expect(isKnownChangeCategory('X')).toBe(false)

    expect(isActiveJobStatus('QUEUED')).toBe(true)
    expect(isActiveJobStatus('WAITING_APPROVAL')).toBe(true)
    expect(isActiveJobStatus('WAITING_HUMAN')).toBe(false)
    expect(isTerminalJobStatus('WAITING_HUMAN')).toBe(true)
    expect(isTerminalJobStatus('FAILED')).toBe(true)
    expect(isTerminalJobStatus('RUNNING')).toBe(false)
    expect(isAssignableJobStatus('QUEUED')).toBe(true)
    expect(isAssignableJobStatus('FAILED')).toBe(true)
    expect(isAssignableJobStatus('RUNNING')).toBe(false)
    expect(isAssignableJobStatus('SUCCEEDED')).toBe(false)

    expect(isAssignableJobStatus('QUEUED')).toBe(true)
    expect(isAssignableJobStatus('PRECHECKING')).toBe(true)
    expect(isAssignableJobStatus('WAITING_HUMAN')).toBe(true)
    expect(isAssignableJobStatus('FAILED')).toBe(true)
    expect(isAssignableJobStatus('CANCELED')).toBe(true)
    expect(isAssignableJobStatus('RUNNING')).toBe(false)
    expect(isAssignableJobStatus('WAITING_APPROVAL')).toBe(false)
    expect(isAssignableJobStatus('SUCCEEDED')).toBe(false)
    expect(isAssignableJobStatus(null)).toBe(false)

    expect(
      precheckBlockingChecks({
        checks: [
          { ruleKey: 'a', status: 'PASS', message: '', evidence: {} },
          { ruleKey: 'b', status: 'BLOCK', message: '高风险', evidence: {} },
        ],
      }).map((item) => item.ruleKey),
    ).toEqual(['b'])
    expect(precheckBlockingChecks(null)).toEqual([])
  })
})
