// SPDX-License-Identifier: MIT
/**
 * AI 定时触发表达式展示与基础校验（STEADTRACK-34）。
 *
 * 后端使用 6 段 Cron（秒 分 时 日 月 周，Asia/Shanghai），例如 `0 0 2 * * *`。
 * 这里只做前端常见形式的中文描述与简单校验；复杂表达式原样展示，最终以后端校验为准。
 */

export const AI_CRON_DEFAULT_EXPRESSION = '0 0 2 * * *'

export const AI_CRON_FIELD_HINT = '6 段格式：秒 分 时 日 月 周，时区 Asia/Shanghai'

export const AI_CRON_EXAMPLES: ReadonlyArray<{ expression: string; description: string }> = [
  { expression: '0 0 2 * * *', description: '每天 02:00' },
  { expression: '0 30 9 * * 1-5', description: '工作日 09:30' },
  { expression: '0 0 0 1 * *', description: '每月 1 日 00:00' },
]

const FIELD_BOUNDS: ReadonlyArray<[number, number]> = [
  [0, 59],
  [0, 59],
  [0, 23],
  [1, 31],
  [1, 12],
  [0, 7],
]

const WEEKDAY_FULL = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'] as const

function weekdayFull(day: number): string {
  return WEEKDAY_FULL[day % 7] ?? '周日'
}

function pad2(value: number): string {
  return String(value).padStart(2, '0')
}

function fixedNumber(text: string, min: number, max: number): number | null {
  if (!/^\d+$/.test(text)) {
    return null
  }
  const value = Number(text)
  return Number.isInteger(value) && value >= min && value <= max ? value : null
}

function stepOf(text: string): number | null {
  const match = /^\*\/(\d+)$/.exec(text)
  if (!match) {
    return null
  }
  const value = Number(match[1])
  return Number.isInteger(value) && value > 0 ? value : null
}

function weekdayPart(token: string): string | null {
  if (token === '1-5') {
    return '工作日'
  }
  const single = fixedNumber(token, 0, 7)
  if (single !== null) {
    return `每${weekdayFull(single)}`
  }
  const parts = token.split(',')
  if (parts.length > 1) {
    const labels: string[] = []
    for (const part of parts) {
      const day = fixedNumber(part, 0, 7)
      if (day === null) {
        return null
      }
      labels.push(weekdayFull(day))
    }
    return `每${labels.join('、')}`
  }
  return null
}

function formatClock(secText: string, minText: string, hourText: string): string | null {
  const sec = fixedNumber(secText, 0, 59)
  const min = fixedNumber(minText, 0, 59)
  const hour = fixedNumber(hourText, 0, 23)
  if (sec === null || min === null || hour === null) {
    return null
  }
  return sec === 0 ? `${pad2(hour)}:${pad2(min)}` : `${pad2(hour)}:${pad2(min)}:${pad2(sec)}`
}

function segmentValid(segment: string, min: number, max: number): boolean {
  if (segment === '*') {
    return true
  }
  for (const part of segment.split(',')) {
    const match = /^(\*|\d+|\d+-\d+)(?:\/(\d+))?$/.exec(part)
    if (!match) {
      return false
    }
    const base = match[1] ?? ''
    const step = match[2] === undefined ? 1 : Number(match[2])
    if (!Number.isInteger(step) || step <= 0) {
      return false
    }
    if (base === '*') {
      continue
    }
    if (base.includes('-')) {
      const [startText, endText] = base.split('-')
      const start = fixedNumber(startText ?? '', min, max)
      const end = fixedNumber(endText ?? '', min, max)
      if (start === null || end === null || start > end) {
        return false
      }
      continue
    }
    if (fixedNumber(base, min, max) === null) {
      return false
    }
  }
  return true
}

/** 简单校验：必须 6 段且各段为合法数字 / 范围 / 步长；最终以服务端校验为准。 */
export function isValidAiCronExpression(expression: string): boolean {
  const fields = expression.trim().split(/\s+/)
  if (fields.length !== 6 || fields.some((field) => field.length === 0)) {
    return false
  }
  return fields.every((field, index) => {
    const bounds = FIELD_BOUNDS[index]
    return bounds ? segmentValid(field, bounds[0], bounds[1]) : false
  })
}

/** 校验失败文案；通过返回空串。 */
export function aiCronValidationError(expression: string): string {
  const text = expression.trim()
  if (!text) {
    return '定时表达式不能为空'
  }
  if (!isValidAiCronExpression(text)) {
    return '定时表达式需为 6 段（秒 分 时 日 月 周），例如 0 0 2 * * *'
  }
  return ''
}

/**
 * 将常见 6 段 Cron 转成中文可读描述；无法识别的形式原样返回表达式。
 */
export function describeAiCron(expression: string | null | undefined): string {
  const trimmed = (expression ?? '').trim()
  if (!trimmed) {
    return '—'
  }
  const fields = trimmed.split(/\s+/)
  if (fields.length !== 6) {
    return trimmed
  }
  const [sec, min, hour, dom, mon, dow] = fields as [string, string, string, string, string, string]

  if (fields.every((field) => field === '*')) {
    return '每秒'
  }

  const secStep = stepOf(sec)
  if (
    secStep !== null &&
    min === '*' &&
    hour === '*' &&
    dom === '*' &&
    mon === '*' &&
    dow === '*'
  ) {
    return secStep === 1 ? '每秒' : `每 ${secStep} 秒`
  }

  if (
    sec === '0' &&
    min === '*' &&
    hour === '*' &&
    dom === '*' &&
    mon === '*' &&
    dow === '*'
  ) {
    return '每分钟'
  }

  const minStep = stepOf(min)
  if (
    sec === '0' &&
    minStep !== null &&
    hour === '*' &&
    dom === '*' &&
    mon === '*' &&
    dow === '*'
  ) {
    return minStep === 1 ? '每分钟' : `每 ${minStep} 分钟`
  }

  if (sec === '0' && hour === '*' && dom === '*' && mon === '*' && dow === '*') {
    const minute = fixedNumber(min, 0, 59)
    if (minute !== null) {
      return `每小时第 ${minute} 分`
    }
  }

  const hourStep = stepOf(hour)
  if (sec === '0' && hourStep !== null && dom === '*' && mon === '*' && dow === '*') {
    const minute = fixedNumber(min, 0, 59)
    if (minute !== null) {
      return hourStep === 1
        ? `每小时第 ${minute} 分`
        : `每 ${hourStep} 小时的第 ${minute} 分`
    }
    return trimmed
  }

  const clock = formatClock(sec, min, hour)
  if (!clock) {
    return trimmed
  }

  if (dow !== '*' && dom === '*' && mon === '*') {
    const weekday = weekdayPart(dow)
    if (!weekday) {
      return trimmed
    }
    return `${weekday} ${clock}`
  }

  if (dow === '*' && dom === '*' && mon === '*') {
    return `每天 ${clock}`
  }

  if (dow === '*' && mon === '*') {
    const day = fixedNumber(dom, 1, 31)
    if (day === null) {
      return trimmed
    }
    return `每月 ${day} 日 ${clock}`
  }

  if (dow === '*') {
    const day = fixedNumber(dom, 1, 31)
    const month = fixedNumber(mon, 1, 12)
    if (day === null || month === null) {
      return trimmed
    }
    return `每年 ${month} 月 ${day} 日 ${clock}`
  }

  return trimmed
}
