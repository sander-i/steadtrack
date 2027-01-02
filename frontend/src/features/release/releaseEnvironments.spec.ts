// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { IterationStageSetting } from '@/api/iterations'
import {
  RELEASE_ENVIRONMENTS,
  UNGROUPED_RELEASE_KEY,
  groupReleasesByEnvironment,
  releaseEnvironmentText,
  releaseStageBadge,
  resolveReleaseEnvironment,
} from './releaseEnvironments'

function stage(
  stageCode: string,
  enabled: boolean,
  label = stageCode,
): IterationStageSetting {
  return { stageCode, label, order: 0, enabled } as IterationStageSetting
}

describe('releaseEnvironments', () => {
  it('四个阶段固定映射到 sit/uat/pre/pro 环境', () => {
    expect(RELEASE_ENVIRONMENTS.map((env) => [env.stageCode, env.code, env.label])).toEqual([
      ['INTEGRATION_TEST', 'sit', '集成测试'],
      ['PRODUCT_ACCEPTANCE', 'uat', '用户验收'],
      ['PRE_RELEASE_VERIFY', 'pre', '预发部署'],
      ['RELEASED', 'pro', '线上部署'],
    ])
    expect(resolveReleaseEnvironment('INTEGRATION_TEST')?.code).toBe('sit')
    expect(resolveReleaseEnvironment('PRODUCT_ACCEPTANCE')?.code).toBe('uat')
    expect(resolveReleaseEnvironment('PRE_RELEASE_VERIFY')?.code).toBe('pre')
    expect(resolveReleaseEnvironment('RELEASED')?.code).toBe('pro')
    expect(resolveReleaseEnvironment('DEV')).toBeNull()
    expect(resolveReleaseEnvironment('SELF_TEST')).toBeNull()
    expect(resolveReleaseEnvironment('GRAY')).toBeNull()
    expect(resolveReleaseEnvironment(null)).toBeNull()
    expect(releaseEnvironmentText(RELEASE_ENVIRONMENTS[0]!)).toBe('集成测试 sit')
  })

  it('阶段徽标：启用映射显示环境，禁用映射显示已禁用，其他阶段显示阶段名', () => {
    const stages = [stage('INTEGRATION_TEST', true, '集成测试')]
    expect(releaseStageBadge('INTEGRATION_TEST', stages)).toEqual({
      text: '集成测试 sit',
      env: RELEASE_ENVIRONMENTS[0],
      tone: 'warning',
      disabled: false,
    })
    expect(releaseStageBadge('INTEGRATION_TEST', [stage('INTEGRATION_TEST', false)])).toEqual({
      text: '集成测试（已禁用）',
      env: null,
      tone: 'info',
      disabled: true,
    })
    expect(releaseStageBadge('DEV', stages)).toEqual({
      text: '阶段：开发',
      env: null,
      tone: 'info',
      disabled: false,
    })
    expect(releaseStageBadge(null, stages)).toBeNull()
    // 未传设置时默认全部启用
    expect(releaseStageBadge('PRODUCT_ACCEPTANCE')?.text).toBe('用户验收 uat')
  })

  it('按环境分组：只输出启用且非空的环境，未关联/非映射/禁用阶段进未关联环境', () => {
    const stages = [
      stage('INTEGRATION_TEST', true),
      stage('PRODUCT_ACCEPTANCE', false),
      stage('PRE_RELEASE_VERIFY', true),
      stage('RELEASED', true),
    ]
    const items = [
      { id: 'sit-1', iterationStage: 'INTEGRATION_TEST' },
      { id: 'uat-disabled', iterationStage: 'PRODUCT_ACCEPTANCE' },
      { id: 'dev-1', iterationStage: 'DEV' },
      { id: 'none', iterationStage: null },
      { id: 'pre-1', iterationStage: 'PRE_RELEASE_VERIFY' },
      { id: 'pro-1', iterationStage: 'RELEASED' },
    ]
    const groups = groupReleasesByEnvironment(items, stages)
    expect(groups.map((g) => g.key)).toEqual(['sit', 'pre', 'pro', UNGROUPED_RELEASE_KEY])
    expect(groups[0]).toMatchObject({ label: '集成测试 sit', items: [{ id: 'sit-1' }] })
    const ungrouped = groups[3]!
    expect(ungrouped.label).toBe('未关联环境')
    expect(ungrouped.items.map((item) => item.id)).toEqual(['uat-disabled', 'dev-1', 'none'])
  })

  it('全部阶段禁用时环境分组不产生，全部记录落未关联环境', () => {
    const stages = RELEASE_ENVIRONMENTS.map((env) => stage(env.stageCode, false))
    const items = [{ iterationStage: 'RELEASED' }, { iterationStage: 'INTEGRATION_TEST' }]
    const groups = groupReleasesByEnvironment(items, stages)
    expect(groups).toHaveLength(1)
    expect(groups[0]!.key).toBe(UNGROUPED_RELEASE_KEY)
    expect(groups[0]!.items).toHaveLength(2)
  })
})
