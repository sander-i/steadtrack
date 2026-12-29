// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  formatFullDateTime,
  notificationActionLabel,
  notificationDisplayMeta,
  notificationReadableSummary,
  resolveNotificationVisual,
} from './notificationFormat'

describe('notificationActionLabel', () => {
  it('新格式原样返回', () => {
    expect(notificationActionLabel('状态改为「已完成」 · PAY-1', '张三', 'STATE_CHANGED')).toBe(
      '状态改为「已完成」 · PAY-1',
    )
    expect(notificationActionLabel('指派给你 · PAY-1', '张三', 'ASSIGNED')).toBe(
      '指派给你 · PAY-1',
    )
  })

  it('兼容旧格式并去掉操作人前缀', () => {
    expect(notificationActionLabel('张三 将 PAY-1 指派给你', '张三', 'ASSIGNED')).toBe(
      '指派给你 · PAY-1',
    )
    expect(notificationActionLabel('张三 将 PAY-1 状态改为 已完成', '张三', 'STATE_CHANGED')).toBe(
      '状态改为「已完成」 · PAY-1',
    )
    expect(notificationActionLabel('张三 在 PAY-1 中提到了你', '张三', 'MENTIONED')).toBe(
      '提到了你 · PAY-1',
    )
    expect(notificationActionLabel('张三 恢复了 PAY-1', '张三', 'RESTORED')).toBe(
      '已恢复 · PAY-1',
    )
    expect(notificationActionLabel('张三 评论了 PAY-1', '张三', 'COMMENTED')).toBe('评论了 PAY-1')
  })

  it('批量旧格式归一化', () => {
    expect(notificationActionLabel('张三 将 3 个工作项指派给你', '张三', 'ASSIGNED')).toBe(
      '指派给你 3 个工作项',
    )
    expect(notificationActionLabel('张三 更新了 3 个工作项的状态', '张三', 'STATE_CHANGED')).toBe(
      '状态已更新 3 个工作项',
    )
  })

  it('空标题回退类型名', () => {
    expect(notificationActionLabel('', '张三', 'COMMENTED')).toBe('评论')
    expect(notificationActionLabel(null, null, 'ASSIGNED')).toBe('指派')
  })
})

describe('resolveNotificationVisual', () => {
  it('AI 自动化按执行状态细分为成功/待确认/失败/超时', () => {
    const ok = resolveNotificationVisual({
      type: 'AI_AUTOMATION',
      title: 'AI 自动化已完成 · STEADTRACK-51',
    })
    expect(ok.tone).toBe('ok')
    expect(ok.statusBadge?.label).toBe('已完成')

    const warn = resolveNotificationVisual({
      type: 'AI_AUTOMATION',
      title: 'AI 自动化等待确认 · STEADTRACK-52',
    })
    expect(warn.tone).toBe('warn')
    expect(warn.statusBadge?.label).toBe('待确认')

    const err = resolveNotificationVisual({
      type: 'AI_AUTOMATION',
      title: 'AI 自动化执行失败 · STEADTRACK-53',
    })
    expect(err.tone).toBe('err')
    expect(err.statusBadge?.label).toBe('执行失败')

    const timeout = resolveNotificationVisual({
      type: 'AI_AUTOMATION',
      title: 'AI 自动化执行超时 · STEADTRACK-54',
    })
    expect(timeout.tone).toBe('err')
    expect(timeout.statusBadge?.label).toBe('执行超时')
  })

  it('标题明确为已完成/待确认时不被正文中的「报错/超时」等业务词误判为失败', () => {
    const doneFixBug = resolveNotificationVisual({
      type: 'AI_AUTOMATION',
      title: 'AI 自动化已完成 · STEADTRACK-88',
      body: '已修复登录超时与接口报错问题并提交代码',
    })
    expect(doneFixBug.tone).toBe('ok')
    expect(doneFixBug.statusBadge?.label).toBe('已完成')

    const waitingConfirm = resolveNotificationVisual({
      type: 'AI_AUTOMATION',
      title: 'AI 自动化等待确认 · STEADTRACK-89',
      body: '异常处理方案待确认，请人工评审',
    })
    expect(waitingConfirm.tone).toBe('warn')
    expect(waitingConfirm.statusBadge?.label).toBe('待确认')

    // 标题未显式表达状态时回退到正文识别
    const byBodyErr = resolveNotificationVisual({
      type: 'AI_AUTOMATION',
      title: 'AI 自动化状态更新 · STEADTRACK-90',
      body: '任务执行异常：Command exited with code 1',
    })
    expect(byBodyErr.tone).toBe('err')
    expect(byBodyErr.statusBadge?.label).toBe('执行失败')
  })

  it('验收结果区分已通过与未通过', () => {
    expect(
      resolveNotificationVisual({ type: 'VERIFICATION', title: '验收通过 · PAY-2' }).tone,
    ).toBe('ok')
    expect(
      resolveNotificationVisual({ type: 'VERIFICATION', title: '验收不通过 · PAY-2' }).tone,
    ).toBe('err')
  })
})

describe('notificationReadableSummary', () => {
  it('普通正文正常折叠并返回非异常标记', () => {
    const result = notificationReadableSummary('  请帮忙确认接口字段  ')
    expect(result).toEqual({ text: '请帮忙确认接口字段', isErrorDetail: false })
  })

  it('原始英文异常文本转为可读中文提示并带异常标记', () => {
    const raw =
      'Exception calling executor endpoint: java.net.SocketTimeoutException: Read timed out at org.example.Client(Client.java:42)'
    const result = notificationReadableSummary(raw)
    expect(result.isErrorDetail).toBe(true)
    expect(result.text).toContain('执行超时')
    expect(result.text).not.toContain('SocketTimeoutException')
  })

  it('中文说明前缀 + 英文堆栈时保留中文说明并截去堆栈', () => {
    const mixed = '工作区初始化失败：Exception calling git clone status code 500'
    const result = notificationReadableSummary(mixed)
    expect(result.isErrorDetail).toBe(true)
    expect(result.text).toBe('工作区初始化失败')
  })

  it('节点连接异常与非零退出码返回对应可读提示', () => {
    const conn = notificationReadableSummary('ECONNREFUSED 127.0.0.1:9000')
    expect(conn.isErrorDetail).toBe(true)
    expect(conn.text).toContain('连接异常')

    const exit = notificationReadableSummary('Command exited with code 2')
    expect(exit.isErrorDetail).toBe(true)
    expect(exit.text).toContain('非零退出码')
  })
})

describe('notificationDisplayMeta', () => {
  it('标题已含工作项 key 与类型文案时不再重复堆叠', () => {
    const tags = notificationDisplayMeta(
      {
        type: 'AI_AUTOMATION',
        actorName: '系统',
        projectKey: 'STEADTRACK',
        itemKey: 'STEADTRACK-51',
      },
      'AI 自动化已完成 · STEADTRACK-51',
      true,
    )
    expect(tags).toEqual([])
  })

  it('标题缺失工作项编号与触发人时补充对应标签', () => {
    const tags = notificationDisplayMeta(
      {
        type: 'COMMENTED',
        actorName: '李四',
        projectKey: 'PAY',
        itemKey: 'PAY-9',
      },
      '回复了你的消息',
      false,
    )
    expect(tags).toEqual([
      { kind: 'type', label: '评论' },
      { kind: 'item', label: 'PAY-9' },
      { kind: 'actor', label: '李四' },
    ])
  })
})

describe('formatFullDateTime', () => {
  it('格式化为上海时区 YYYY-MM-DD HH:mm', () => {
    expect(formatFullDateTime('2026-12-07T10:05:00Z')).toBe('2026-12-07 18:05')
    expect(formatFullDateTime(null)).toBe('')
  })
})
