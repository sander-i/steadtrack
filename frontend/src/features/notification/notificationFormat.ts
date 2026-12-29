// SPDX-License-Identifier: MIT
/**
 * 通知展示格式化（M3 / 设计 §5.5 + v3.0 视觉语义增强）。
 *
 * 纯函数 + 只读映射，便于 Vitest 覆盖；图标名与 tokens.css 语义变量保持一致。
 */
import type { NotificationType } from '@/api/notifications'

export type NotificationTone = 'ok' | 'warn' | 'err' | 'info' | 'brand' | 'neutral'

export interface NotificationTypeMeta {
  label: string
  icon: string
  tone: NotificationTone
}

export interface NotificationStatusBadge {
  label: string
  tone: NotificationTone
}

export interface NotificationVisual {
  tone: NotificationTone
  icon: string
  statusBadge?: NotificationStatusBadge
}

export interface ReadableSummary {
  text: string
  isErrorDetail: boolean
}

export interface NotificationMetaTag {
  kind: 'type' | 'project' | 'item' | 'actor'
  label: string
}

export const NOTIFICATION_TYPE_META: Record<NotificationType, NotificationTypeMeta> = {
  ASSIGNED: { label: '指派', icon: 'i-carbon-user-follow', tone: 'brand' },
  STATE_CHANGED: { label: '状态变更', icon: 'i-carbon-status-change', tone: 'info' },
  COMMENTED: { label: '评论', icon: 'i-carbon-chat', tone: 'info' },
  MENTIONED: { label: '提到我', icon: 'i-carbon-at', tone: 'brand' },
  RESTORED: { label: '恢复', icon: 'i-carbon-undo', tone: 'neutral' },
  VERIFICATION: { label: '验收结果', icon: 'i-carbon-rule', tone: 'ok' },
  AI_AUTOMATION: { label: 'AI 自动化', icon: 'i-carbon-bot', tone: 'brand' },
}

export const NOTIFICATION_TYPE_OPTIONS: ReadonlyArray<{
  value: NotificationType
  label: string
  icon: string
}> = (Object.keys(NOTIFICATION_TYPE_META) as NotificationType[]).map((value) => ({
  value,
  label: NOTIFICATION_TYPE_META[value].label,
  icon: NOTIFICATION_TYPE_META[value].icon,
}))

/** 类型图标；未知类型回退到通用铃铛，避免渲染空图标。 */
export function notificationIcon(type: NotificationType | string): string {
  return NOTIFICATION_TYPE_META[type as NotificationType]?.icon ?? 'i-carbon-notification'
}

export function notificationTypeLabel(type: NotificationType | string): string {
  return NOTIFICATION_TYPE_META[type as NotificationType]?.label ?? String(type)
}

const AI_ERR_RE = /失败|超时|异常|报错|错误|中止|终止|崩溃|failed|timeout|timed\s*out|error|exception/i
const AI_TIMEOUT_RE = /超时|timeout|timed\s*out/i
const AI_WARN_RE = /等待确认|待确认|待处理|待审批|等待人工|需要确认|阻塞|挂起|awaiting|waiting|pending/i
const AI_OK_RE = /成功|已完成|完成|通过|已合并|已提交|已生成|succeeded|completed|passed/i
const VERIFY_ERR_RE = /不通过|未通过|失败|驳回|打回|rejected|failed/i
const VERIFY_OK_RE = /通过|已完成|passed|approved/i

function resolveAiStatusVisual(text: string): NotificationVisual | null {
  if (AI_ERR_RE.test(text)) {
    return {
      tone: 'err',
      icon: 'i-carbon-warning-alt',
      statusBadge: {
        label: AI_TIMEOUT_RE.test(text) ? '执行超时' : '执行失败',
        tone: 'err',
      },
    }
  }
  if (AI_WARN_RE.test(text)) {
    return {
      tone: 'warn',
      icon: 'i-carbon-time',
      statusBadge: { label: '待确认', tone: 'warn' },
    }
  }
  if (AI_OK_RE.test(text)) {
    return {
      tone: 'ok',
      icon: 'i-carbon-checkmark-outline',
      statusBadge: { label: '已完成', tone: 'ok' },
    }
  }
  return null
}

function resolveVerificationVisual(text: string): NotificationVisual | null {
  if (VERIFY_ERR_RE.test(text)) {
    return {
      tone: 'err',
      icon: 'i-carbon-close-outline',
      statusBadge: { label: '未通过', tone: 'err' },
    }
  }
  if (VERIFY_OK_RE.test(text)) {
    return {
      tone: 'ok',
      icon: 'i-carbon-checkmark-outline',
      statusBadge: { label: '已通过', tone: 'ok' },
    }
  }
  return null
}

/**
 * 细粒度语义视觉解析：
 * - 对 AI_AUTOMATION 优先按标题判定状态，避免正文含「修复报错/超时」等业务词误判成功通知；
 *   标题未显式表达结果时再回退检查正文；
 * - 对 VERIFICATION 同样优先按标题区分「已通过」「未通过」；
 * - 其余类型按 NOTIFICATION_TYPE_META 映射语义色调与图标。
 */
export function resolveNotificationVisual(input: {
  type: NotificationType | string
  title?: string | null
  body?: string | null
}): NotificationVisual {
  const title = input.title ?? ''
  const body = input.body ?? ''

  if (input.type === 'AI_AUTOMATION') {
    const byTitle = resolveAiStatusVisual(title)
    if (byTitle) {
      return byTitle
    }
    const byBody = resolveAiStatusVisual(body)
    if (byBody) {
      return byBody
    }
    return {
      tone: 'brand',
      icon: 'i-carbon-bot',
    }
  }

  if (input.type === 'VERIFICATION') {
    const byTitle = resolveVerificationVisual(title)
    if (byTitle) {
      return byTitle
    }
    const byBody = resolveVerificationVisual(body)
    if (byBody) {
      return byBody
    }
    return { tone: 'info', icon: 'i-carbon-rule' }
  }

  const meta = NOTIFICATION_TYPE_META[input.type as NotificationType]
  if (meta) {
    return { tone: meta.tone, icon: meta.icon }
  }
  return { tone: 'neutral', icon: 'i-carbon-notification' }
}

/** 未读数角标：0 返回空串（不渲染）；> 99 显示 `99+`。 */
export function unreadBadgeText(count: number | null | undefined): string {
  const value = Number.isFinite(count) ? Math.max(0, Math.floor(count as number)) : 0
  if (value <= 0) {
    return ''
  }
  return value > 99 ? '99+' : String(value)
}

const MINUTE_MS = 60_000
const HOUR_MS = 60 * MINUTE_MS
const DAY_MS = 24 * HOUR_MS

/**
 * 相对时间（中文）：< 1 分钟「刚刚」，< 1 小时「N 分钟前」，< 1 天「N 小时前」，
 * < 30 天「N 天前」，其余回退到 `YYYY-MM-DD`。
 */
export function formatRelativeTime(value: string | null | undefined, now: number = Date.now()): string {
  if (!value) {
    return '—'
  }
  const time = new Date(value).getTime()
  if (Number.isNaN(time)) {
    return '—'
  }
  const diff = now - time
  if (diff < MINUTE_MS) {
    return '刚刚'
  }
  if (diff < HOUR_MS) {
    return `${Math.floor(diff / MINUTE_MS)} 分钟前`
  }
  if (diff < DAY_MS) {
    return `${Math.floor(diff / HOUR_MS)} 小时前`
  }
  if (diff < 30 * DAY_MS) {
    return `${Math.floor(diff / DAY_MS)} 天前`
  }
  const date = new Date(time)
  const year = date.getFullYear()
  const month = String(date.getMonth() + 1).padStart(2, '0')
  const day = String(date.getDate()).padStart(2, '0')
  return `${year}-${month}-${day}`
}

/** 完整时间 `YYYY-MM-DD HH:mm`（上海时区），用于悬停提示。 */
export function formatFullDateTime(value: string | null | undefined): string {
  if (!value) {
    return ''
  }
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) {
    return ''
  }
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).formatToParts(date)
  const pick = (t: string): string => parts.find((p) => p.type === t)?.value ?? ''
  return `${pick('year')}-${pick('month')}-${pick('day')} ${pick('hour')}:${pick('minute')}`
}

/** 正文摘要：折叠空白后截断到 `max` 字，超出补省略号。 */
export function notificationSummary(body: string | null | undefined, max = 120): string {
  const text = (body ?? '').replace(/\s+/g, ' ').trim()
  if (text.length <= max) {
    return text
  }
  return `${text.slice(0, max)}…`
}

const RAW_EXCEPTION_RE =
  /(?:Exception\s+calling\b|Traceback\s+\(most recent|Caused\s+by:|at\s+[a-z0-9_.]+\.[A-Za-z0-9_$]+\(|java\.[a-z.]*Exception|NullPointerException|IllegalStateException|HttpClientErrorException|HttpServerErrorException|SocketTimeoutException|Command\s+exited\s+with|ECONNREFUSED|ETIMEDOUT|ERR_[A-Z0-9_]+|status\s+code\s+5\d\d)/i

/**
 * 友好可读摘要：对包含原始英文堆栈或异常信息的失败通知提取核心中文提示，
 * 避免原始英文堆栈铺满列表，同时返回 `isErrorDetail` 标记供界面展示微标识。
 */
export function notificationReadableSummary(
  body: string | null | undefined,
  max = 140,
): ReadableSummary {
  const normalized = (body ?? '').replace(/\s+/g, ' ').trim()
  if (!normalized) {
    return { text: '', isErrorDetail: false }
  }
  const match = RAW_EXCEPTION_RE.exec(normalized)
  if (!match) {
    return { text: notificationSummary(normalized, max), isErrorDetail: false }
  }

  // 若异常片段前面有可读中文描述，保留中文前缀；否则根据异常类型生成简明中文提示。
  const prefix = normalized
    .slice(0, match.index)
    .replace(/[:：\-—|｜\s]+$/, '')
    .trim()

  if (prefix.length >= 6 && /[\u4e00-\u9fa5]/.test(prefix)) {
    return {
      text: notificationSummary(prefix, max),
      isErrorDetail: true,
    }
  }

  if (/timeout|timed\s*out|ETIMEDOUT|SocketTimeoutException/i.test(normalized)) {
    return {
      text: '执行超时，任务已中止，点击查看执行详情与日志',
      isErrorDetail: true,
    }
  }
  if (/ECONNREFUSED|ConnectException|network|connection/i.test(normalized)) {
    return {
      text: '执行节点连接异常，点击查看失败原因与重试选项',
      isErrorDetail: true,
    }
  }
  if (/Command\s+exited\s+with/i.test(normalized)) {
    return {
      text: '自动化命令执行返回非零退出码，点击查看执行日志',
      isErrorDetail: true,
    }
  }
  return {
    text: '自动化执行发生运行异常，点击查看详细报错与排查信息',
    isErrorDetail: true,
  }
}

/**
 * 通知动作文案（收件箱行标题）。
 *
 * 后端新文案形如「状态改为「已完成」 · PAY-1」；历史数据是
 * 「张三 将 PAY-1 状态改为 已完成」。这里统一归一化为新格式，
 * 并去掉重复的操作人前缀，操作人由界面按需展示。
 */
export function notificationActionLabel(
  title: string | null | undefined,
  actorName: string | null | undefined,
  type: NotificationType | string,
): string {
  const actor = actorName?.trim()
  let text = (title ?? '').trim()
  if (actor && text.startsWith(`${actor} `)) {
    text = text.slice(actor.length + 1).trim()
  }
  if (!text) {
    return notificationTypeLabel(type)
  }

  const legacy: Array<[RegExp, (match: RegExpMatchArray) => string]> = [
    [/^将 (\S+) 指派给你$/, (m) => `指派给你 · ${m[1]}`],
    [/^将 (\S+) 状态改为 (.+)$/, (m) => `状态改为「${m[2]}」 · ${m[1]}`],
    [/^更新了 (\S+) 的状态$/, (m) => `状态已更新 · ${m[1]}`],
    [/^在 (\S+) 中提到了你$/, (m) => `提到了你 · ${m[1]}`],
    [/^恢复了 (\S+)$/, (m) => `已恢复 · ${m[1]}`],
    [/^将 (\d+) 个工作项指派给你$/, (m) => `指派给你 ${m[1]} 个工作项`],
    [/^更新了 (\d+) 个工作项的状态$/, (m) => `状态已更新 ${m[1]} 个工作项`],
  ]
  for (const [pattern, format] of legacy) {
    const match = text.match(pattern)
    if (match) {
      return format(match)
    }
  }
  return text
}

/**
 * 生成去重后的底部 Meta 上下文标签：
 * - 标题已含工作项编号（如 STEADTRACK-51）或通知类型（如「AI 自动化」）时不再重复堆叠；
 * - 仅补充缺失的项目 key、工作项编号、非系统触发人姓名与未重复的类型标签。
 */
export function notificationDisplayMeta(
  item: {
    type: NotificationType | string
    actorName?: string | null
    projectKey?: string | null
    itemKey?: string | null
  },
  displayTitle: string,
  hasStatusBadge = false,
): NotificationMetaTag[] {
  const tags: NotificationMetaTag[] = []
  const upperTitle = displayTitle.toUpperCase()
  const typeLabel = notificationTypeLabel(item.type)

  if (!hasStatusBadge && !displayTitle.includes(typeLabel)) {
    tags.push({ kind: 'type', label: typeLabel })
  }

  const itemKey = item.itemKey?.trim() ?? ''
  const projectKey = item.projectKey?.trim() ?? ''
  const titleHasItemKey = Boolean(itemKey) && upperTitle.includes(itemKey.toUpperCase())

  if (itemKey && !titleHasItemKey) {
    tags.push({ kind: 'item', label: itemKey })
  }

  const projectCoveredByItemKey =
    Boolean(projectKey) &&
    Boolean(itemKey) &&
    itemKey.toUpperCase().startsWith(`${projectKey.toUpperCase()}-`)

  if (projectKey && !upperTitle.includes(projectKey.toUpperCase()) && !projectCoveredByItemKey) {
    tags.push({ kind: 'project', label: projectKey })
  }

  const actor = item.actorName?.trim() ?? ''
  if (actor && actor !== '系统' && !displayTitle.includes(actor)) {
    tags.push({ kind: 'actor', label: actor })
  }

  return tags
}
