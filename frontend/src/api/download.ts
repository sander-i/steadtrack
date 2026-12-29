// SPDX-License-Identifier: MIT
/**
 * CSV 导出下载（P6 / FR-EXPORT-01）。
 *
 * - 不能 `window.open`：导出接口要求 Bearer token，统一走 axios 实例 + Blob。
 * - 成功响应为 `text/csv; charset=UTF-8`（含 BOM、`#` 口径行、RFC 4180 转义），
 *   文件名从 `Content-Disposition` 解析，缺失时使用前端默认名。
 * - 失败响应为 HTTP 4xx + `application/json` 统一信封；由于 `responseType: 'blob'`，
 *   错误体也是 Blob，需要读文本后还原 `{ code, message, traceId }` 再提示。
 * - 导出是命令式下载，不进入 TanStack Query 缓存，也不写 Pinia。
 */
import type { AxiosResponse } from 'axios'
import { ElMessage } from 'element-plus'
import http from '@/api/client'
import { ApiError } from '@/api/types'
import { buildItemFilterParams, type ItemFilter } from '@/api/workitems'
import { errorMessage } from '@/utils/error'

export const STATS_EXPORT_URL = '/stats/export'

/** 导出可能流式写 10 万行，放宽 axios 实例默认的 15s 超时。 */
const EXPORT_TIMEOUT_MS = 120_000

export type StatsExportType = 'monthly' | 'annual' | 'items'

/**
 * items 导出时工作项类型筛选的参数名。
 *
 * 导出类型固定使用 `type=monthly|annual|items`，与列表筛选的 `type`
 * （REQUIREMENT/BUG/TASK）同名；后端 `StatsExportParams` 明确支持
 * `itemType` 别名（也兼容把额外类型值作为重复 `type` 传入），
 * 这里使用 `itemType` 以避免与导出类型冲突。
 */
export const ITEM_TYPE_EXPORT_PARAM = 'itemType'

export interface StatsExportRequest {
  type: StatsExportType
  /** null / undefined 表示全局（全部进行中项目），请求中不发送 project。 */
  projectKey?: string | null
  year?: number
  month?: number
  /** 仅 type=items 使用；来自列表 URL，分页参数会被剔除。 */
  filter?: ItemFilter
}

export interface CsvDownloadOptions {
  /** 服务端未提供 Content-Disposition 时使用的文件名。 */
  fallbackFilename?: string
}

export interface ParsedContentDisposition {
  /** 普通 `filename=` 值（已去引号）。 */
  filename: string | null
  /** RFC 5987 `filename*=` 值（已按 UTF-8 解码）。 */
  filenameStar: string | null
}

export interface JsonErrorPayload {
  code: number
  message: string
  traceId?: string
}

// ---------------------------------------------------------------------------
// 导出参数
// ---------------------------------------------------------------------------

function isMonth(value: number | undefined): value is number {
  return value !== undefined && Number.isInteger(value) && value >= 1 && value <= 12
}

/** 列表导出只带筛选与排序，不带 page / size（导出全部匹配行）。 */
function buildItemExportFilter(filter: ItemFilter): Record<string, unknown> {
  const params = buildItemFilterParams({
    state: filter.state,
    assignee: filter.assignee,
    module: filter.module,
    priority: filter.priority,
    label: filter.label,
    q: filter.q,
    createdFrom: filter.createdFrom,
    createdTo: filter.createdTo,
    dueFrom: filter.dueFrom,
    dueTo: filter.dueTo,
    overdue: filter.overdue,
    iteration: filter.iteration,
    milestone: filter.milestone,
    sort: filter.sort,
  })
  if (filter.type && filter.type.length > 0) {
    params[ITEM_TYPE_EXPORT_PARAM] = [...filter.type]
  }
  return params
}

/** 构造 `GET /stats/export` 的查询参数；全局页不发送 project。 */
export function buildStatsExportParams(request: StatsExportRequest): Record<string, unknown> {
  const params: Record<string, unknown> = { type: request.type }
  if (request.projectKey) {
    params.project = request.projectKey
  }

  if (request.type === 'monthly' || request.type === 'annual') {
    if (request.year !== undefined) {
      params.year = request.year
    }
    if (request.type === 'monthly' && isMonth(request.month)) {
      params.month = request.month
    }
    return params
  }

  if (request.filter) {
    Object.assign(params, buildItemExportFilter(request.filter))
  }
  return params
}

function shanghaiDateStamp(now: Date): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).formatToParts(now)
  const value = (type: Intl.DateTimeFormatPartTypes): string =>
    parts.find((part) => part.type === type)?.value ?? ''
  return `${value('year')}${value('month')}${value('day')}`
}

/** 默认文件名：`steadtrack-{type}-{KEY|ALL}-{yyyyMMdd}.csv`（与后端契约一致）。 */
export function defaultExportFilename(
  type: StatsExportType,
  projectKey?: string | null,
  now: Date = new Date(),
): string {
  const key = projectKey?.replace(/[^0-9A-Za-z_-]/g, '') || 'ALL'
  return `steadtrack-${type}-${key}-${shanghaiDateStamp(now)}.csv`
}

function fallbackCsvFilename(now: Date = new Date()): string {
  return `steadtrack-export-${shanghaiDateStamp(now)}.csv`
}

// ---------------------------------------------------------------------------
// Content-Disposition 解析
// ---------------------------------------------------------------------------

function unquote(value: string): string {
  const text = value.trim()
  if (text.length >= 2 && text.startsWith('"') && text.endsWith('"')) {
    return text.slice(1, -1).replace(/\\(["\\])/g, '$1')
  }
  return text
}

/** RFC 5987：`UTF-8''%E6%9C%88%E6%8A%A5.csv` → `月报.csv`。 */
function decodeExtendedFilename(value: string): string {
  const text = unquote(value)
  const firstQuote = text.indexOf("'")
  const secondQuote = firstQuote >= 0 ? text.indexOf("'", firstQuote + 1) : -1
  const encoded = secondQuote > firstQuote ? text.slice(secondQuote + 1) : text
  try {
    return decodeURIComponent(encoded)
  } catch {
    return encoded
  }
}

/** 解析 `filename` 与 `filename*`；同时存在时由 resolveFilename 优先取后者。 */
export function parseContentDisposition(
  header: string | null | undefined,
): ParsedContentDisposition {
  const result: ParsedContentDisposition = { filename: null, filenameStar: null }
  if (!header) {
    return result
  }

  const starMatch = /filename\*\s*=\s*(?:"([^"]*)"|([^;]*))/i.exec(header)
  const starValue = starMatch?.[1] ?? starMatch?.[2]
  if (starValue?.trim()) {
    result.filenameStar = decodeExtendedFilename(starValue)
  }

  const plainMatch = /filename\s*=\s*(?:"([^"]*)"|([^;]*))/i.exec(header)
  const plainValue = plainMatch?.[1] ?? plainMatch?.[2]
  if (plainValue?.trim()) {
    result.filename = unquote(plainValue)
  }

  return result
}

/** 去掉路径与不可见字符，避免文件名穿越或响应头注入。 */
export function sanitizeFilename(value: string): string {
  const base = value.split(/[\\/]/).pop() ?? ''
  const visible = Array.from(base)
    .filter((char) => {
      const code = char.charCodeAt(0)
      return code >= 0x20 && code !== 0x7f
    })
    .join('')
  const cleaned = visible.replace(/["']/g, '').trim()
  return cleaned || fallbackCsvFilename()
}

/** 优先 filename*，其次 filename，最后使用调用方默认名。 */
export function resolveFilename(
  header: string | null | undefined,
  fallback: string,
): string {
  const parsed = parseContentDisposition(header)
  return sanitizeFilename(parsed.filenameStar ?? parsed.filename ?? fallback)
}

// ---------------------------------------------------------------------------
// 错误解析与提示
// ---------------------------------------------------------------------------

/** `responseType: 'blob'` 下判断响应体是否为 JSON 错误信封。 */
export function isJsonBlob(value: unknown): value is Blob {
  if (typeof Blob === 'undefined' || !(value instanceof Blob)) {
    return false
  }
  const type = value.type.toLowerCase()
  return type.includes('application/json') || type.includes('+json')
}

/** 读取 Blob 中的统一响应信封；非 JSON 或结构不符时返回 null。 */
export async function parseJsonBlobError(blob: Blob): Promise<JsonErrorPayload | null> {
  try {
    const text = await blob.text()
    const parsed: unknown = JSON.parse(text)
    if (typeof parsed !== 'object' || parsed === null) {
      return null
    }
    const record = parsed as Record<string, unknown>
    if (typeof record.code !== 'number') {
      return null
    }
    const payload: JsonErrorPayload = {
      code: record.code,
      message: typeof record.message === 'string' ? record.message : '',
    }
    if (typeof record.traceId === 'string') {
      payload.traceId = record.traceId
    }
    return payload
  } catch {
    return null
  }
}

/** 导出相关错误码的明确文案；其余回退到服务端 message 或全局码表。 */
export const EXPORT_ERROR_MESSAGES: Readonly<Record<number, string>> = {
  5003: '请先指定项目后再导出',
  5010: '当前筛选无数据，无法导出',
  5011: '导出数据超过 10 万行上限，请缩小范围后重试',
  5012: '导出类型不支持，请刷新页面后重试',
  3010: '你不是该项目的成员，无法导出',
}

export function exportErrorMessage(code: number | undefined, fallback: string): string {
  if (code === undefined) {
    return fallback
  }
  return EXPORT_ERROR_MESSAGES[code] ?? errorMessage(code, fallback)
}

function showExportError(error: unknown): void {
  if (error instanceof ApiError) {
    const text = exportErrorMessage(error.code, error.message || '导出失败')
    ElMessage.error(error.traceId ? `${text}（traceId：${error.traceId}）` : text)
    return
  }
  ElMessage.error('导出失败，请检查网络连接后重试')
}

// ---------------------------------------------------------------------------
// 下载
// ---------------------------------------------------------------------------

function triggerBlobDownload(blob: Blob, filename: string): void {
  const objectUrl = URL.createObjectURL(blob)
  try {
    const anchor = document.createElement('a')
    anchor.href = objectUrl
    anchor.download = filename
    anchor.rel = 'noopener'
    anchor.style.display = 'none'
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
  } finally {
    // 部分浏览器在 click 后立刻 revoke 会取消下载，延迟一拍释放。
    setTimeout(() => URL.revokeObjectURL(objectUrl), 0)
  }
}

/**
 * 请求导出并触发浏览器下载。
 *
 * 失败时由本函数统一展示提示（不依赖全局拦截器的 Blob 处理），并继续抛出
 * ApiError 供调用方结束 loading。
 */
export async function downloadCsv(
  url: string,
  params: Record<string, unknown>,
  options: CsvDownloadOptions = {},
): Promise<void> {
  let response: AxiosResponse<Blob>
  try {
    response = await http.request<Blob, AxiosResponse<Blob>>({
      url,
      method: 'GET',
      params,
      responseType: 'blob',
      timeout: EXPORT_TIMEOUT_MS,
      // 保留响应头给 Content-Disposition；错误由本函数展示，避免重复 Toast。
      rawResponse: true,
      silentError: true,
    })
  } catch (error) {
    showExportError(error)
    throw error
  }

  const blob = response.data
  const headerType = String(response.headers?.['content-type'] ?? '').toLowerCase()
  if (isJsonBlob(blob) || headerType.includes('json')) {
    const payload = await parseJsonBlobError(blob)
    const message = payload
      ? exportErrorMessage(payload.code, payload.message || '导出失败')
      : '导出失败：服务端返回了无法识别的错误'
    ElMessage.error(message)
    throw new ApiError({
      code: payload?.code ?? 5012,
      message,
      traceId: payload?.traceId,
      status: response.status,
    })
  }

  const disposition = response.headers?.['content-disposition']
  const filename = resolveFilename(
    typeof disposition === 'string' ? disposition : null,
    options.fallbackFilename ?? fallbackCsvFilename(),
  )
  triggerBlobDownload(blob, filename)
}

/** 统计页 / 列表页共用入口：构造参数、下载并在失败时给出明确提示。 */
export async function exportStatsCsv(request: StatsExportRequest): Promise<void> {
  await downloadCsv(STATS_EXPORT_URL, buildStatsExportParams(request), {
    fallbackFilename: defaultExportFilename(request.type, request.projectKey),
  })
}