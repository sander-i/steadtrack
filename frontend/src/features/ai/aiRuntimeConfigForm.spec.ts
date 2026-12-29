// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  AI_RUNTIME_CONFIG_LIMITS,
  emptyAiRuntimeConfigForm,
  formFromExecutorRuntimeConfig,
  runtimeConfigPayload,
  validateAiRuntimeConfigForm,
  type AiRuntimeConfigForm,
} from './aiRuntimeConfigForm'
import { makeExecutorRuntimeConfig } from './aiTestFixtures'

describe('aiRuntimeConfigForm', () => {
  it('默认值与后端 AiProperties 默认值一致', () => {
    expect(emptyAiRuntimeConfigForm()).toEqual({
      executorMode: 'REMOTE_AGENT',
      leaseSeconds: 60,
      heartbeatIntervalSeconds: 15,
      executorHeartbeatTimeoutSeconds: 45,
      pollIntervalMs: 2000,
      maxGlobalConcurrency: 10,
      scheduleEnabled: true,
      scheduleTickMs: 1000,
      scheduleMaxSlotsPerProject: 10,
    })
  })

  it('从 executorConfig 映射执行模式与 8 个运行时字段；非法数字回退默认值', () => {
    const config = makeExecutorRuntimeConfig({
      mode: 'LOCAL_MOCK',
      localMock: true,
      leaseSeconds: 90,
      heartbeatIntervalSeconds: 20,
      executorHeartbeatTimeoutSeconds: 50,
      pollIntervalMs: 3000,
      maxGlobalConcurrency: 4,
      scheduleEnabled: false,
      scheduleTickMs: 5000,
      scheduleMaxSlotsPerProject: 3,
    })
    expect(formFromExecutorRuntimeConfig(config)).toEqual({
      executorMode: 'LOCAL_MOCK',
      leaseSeconds: 90,
      heartbeatIntervalSeconds: 20,
      executorHeartbeatTimeoutSeconds: 50,
      pollIntervalMs: 3000,
      maxGlobalConcurrency: 4,
      scheduleEnabled: false,
      scheduleTickMs: 5000,
      scheduleMaxSlotsPerProject: 3,
    })

    const broken = formFromExecutorRuntimeConfig(
      makeExecutorRuntimeConfig({
        mode: 'REMOTE_AGENT',
        leaseSeconds: Number.NaN,
        pollIntervalMs: Number.POSITIVE_INFINITY,
        scheduleEnabled: false,
      }),
    )
    expect(broken.executorMode).toBe('REMOTE_AGENT')
    expect(broken.leaseSeconds).toBe(60)
    expect(broken.pollIntervalMs).toBe(2000)
    expect(broken.scheduleEnabled).toBe(false)
  })

  it('执行模式未知时回退：localMock 为真取 LOCAL_MOCK，否则 REMOTE_AGENT', () => {
    expect(
      formFromExecutorRuntimeConfig(
        makeExecutorRuntimeConfig({ mode: 'CUSTOM_RUNNER', localMock: true }),
      ).executorMode,
    ).toBe('LOCAL_MOCK')
    expect(
      formFromExecutorRuntimeConfig(
        makeExecutorRuntimeConfig({ mode: 'CUSTOM_RUNNER', localMock: false }),
      ).executorMode,
    ).toBe('REMOTE_AGENT')
  })

  it('校验：边界值通过，越界与非整数返回对应错误', () => {
    for (const [key, limits] of Object.entries(AI_RUNTIME_CONFIG_LIMITS)) {
      const form: AiRuntimeConfigForm = { ...emptyAiRuntimeConfigForm() }
      const field = key as keyof typeof AI_RUNTIME_CONFIG_LIMITS
      form[field] = limits.min
      expect(validateAiRuntimeConfigForm(form)).toBe('')
      form[field] = limits.max
      expect(validateAiRuntimeConfigForm(form)).toBe('')

      form[field] = limits.min - 1
      expect(validateAiRuntimeConfigForm(form)).toContain(limits.label)
      expect(validateAiRuntimeConfigForm(form)).toContain('需在')

      form[field] = limits.max + 1
      expect(validateAiRuntimeConfigForm(form)).toContain('需在')

      form[field] = limits.min + 0.5
      expect(validateAiRuntimeConfigForm(form)).toContain('必须为整数')

      form[field] = Number.NaN
      expect(validateAiRuntimeConfigForm(form)).toContain('必须为整数')
    }
  })

  it('校验：非法执行模式返回错误', () => {
    const form = {
      ...emptyAiRuntimeConfigForm(),
      executorMode: 'CUSTOM_RUNNER',
    } as unknown as AiRuntimeConfigForm
    expect(validateAiRuntimeConfigForm(form)).toBe('执行模式必须为远程 Agent 或本地模拟')
  })

  it('payload 仅包含执行模式与 8 个运行时字段，不携带全局其他字段', () => {
    const payload = runtimeConfigPayload({
      executorMode: 'LOCAL_MOCK',
      leaseSeconds: 30,
      heartbeatIntervalSeconds: 10,
      executorHeartbeatTimeoutSeconds: 25,
      pollIntervalMs: 1500,
      maxGlobalConcurrency: 6,
      scheduleEnabled: false,
      scheduleTickMs: 2000,
      scheduleMaxSlotsPerProject: 5,
    })
    expect(payload).toEqual({
      executorMode: 'LOCAL_MOCK',
      leaseSeconds: 30,
      heartbeatIntervalSeconds: 10,
      executorHeartbeatTimeoutSeconds: 25,
      pollIntervalMs: 1500,
      maxGlobalConcurrency: 6,
      scheduleEnabled: false,
      scheduleTickMs: 2000,
      scheduleMaxSlotsPerProject: 5,
    })
    expect(Object.keys(payload)).toHaveLength(9)
  })
})
