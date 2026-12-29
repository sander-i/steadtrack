// SPDX-License-Identifier: MIT
/**
 * axios 实例与全局拦截器（架构 §7.5）。
 *
 * - baseURL `/api/v1`；开发期由 Vite 代理到 localhost:8080。
 * - 请求注入 Authorization 与 X-Request-Id。
 * - 响应返回 ApiResponse 信封（不是 data 层）；业务错误统一 ElMessage 提示。
 * - 401 / code 2005 的「单飞刷新」在 P0 只搭结构，真实刷新逻辑 P1 实现。
 */
import axios, {
  type AxiosError,
  type AxiosRequestConfig,
  type AxiosResponse,
  type InternalAxiosRequestConfig,
} from 'axios'
import { ElMessage } from 'element-plus'
import { h } from 'vue'
import { ApiError, type ApiResponse, type AuthUser } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { errorMessage } from '@/utils/error'
import { createRequestId, isValidRequestId } from '@/utils/requestId'

const REQUEST_TIMEOUT_MS = 15_000

declare module 'axios' {
  interface AxiosRequestConfig {
    /**
     * 允许按成功处理的业务码（HTTP 200 但 code != 0）。
     * 仅用于「结果本身即业务数据」的接口，例如批量操作部分失败 4031。
     */
    acceptBusinessCodes?: number[]
    /** 这些业务码不弹全局错误提示，由调用方给出更精确的交互（仍会 reject）。 */
    silentBusinessCodes?: number[]
    /**
     * 原始响应：成功时不把响应体替换为 ApiResponse 信封，保留 AxiosResponse
     * （用于 CSV 下载等需要读取 Content-Disposition 的 Blob 请求）。
     */
    rawResponse?: boolean
    /** 错误由调用方统一展示；拦截器只归一化并 reject，不弹全局提示。 */
    silentError?: boolean
  }
}

export const http = axios.create({
  baseURL: '/api/v1',
  timeout: REQUEST_TIMEOUT_MS,
  withCredentials: true,
  // 多值筛选参数按 `?type=BUG&type=TASK` 序列化（不加 `[]`），与后端契约一致。
  paramsSerializer: { indexes: null },
})

interface RetryableRequestConfig extends InternalAxiosRequestConfig {
  _retried?: boolean
}

function isApiResponse(value: unknown): value is ApiResponse<unknown> {
  if (typeof value !== 'object' || value === null) {
    return false
  }
  const record = value as Record<string, unknown>
  return (
    typeof record.code === 'number' &&
    typeof record.message === 'string' &&
    typeof record.traceId === 'string' &&
    'data' in record
  )
}

function isBlobPayload(value: unknown): value is Blob {
  return typeof Blob !== 'undefined' && value instanceof Blob
}

/**
 * `responseType: 'blob'` 时，错误信封同样以 Blob 返回（type 为 application/json）。
 * 读取文本后按统一信封解析，避免被当成 CSV / 普通二进制。
 */
async function readBlobApiResponse(blob: Blob): Promise<ApiResponse<unknown> | undefined> {
  const type = blob.type.toLowerCase()
  // 明确是 CSV 等非 JSON 内容时不尝试解析；空 type 仍尝试一次，兼容不设置头的服务端。
  if (type && !type.includes('json')) {
    return undefined
  }
  try {
    const text = await blob.text()
    const payload: unknown = JSON.parse(text)
    return isApiResponse(payload) ? payload : undefined
  } catch {
    return undefined
  }
}

function safeStringify(value: unknown): string {
  try {
    return JSON.stringify(value, null, 2) ?? String(value)
  } catch {
    return String(value)
  }
}

/** 业务错误提示：主文案 + 可展开的错误码 / traceId / data 详情。 */
function showApiError(error: ApiError): void {
  const metaLines = [`错误码：${error.code}`]
  if (error.status !== undefined) {
    metaLines.push(`HTTP 状态：${error.status}`)
  }
  if (error.traceId) {
    metaLines.push(`traceId：${error.traceId}`)
  }

  const detailChildren = [
    h(
      'div',
      { class: 'api-error-message__meta' },
      metaLines.map((line) => h('div', line)),
    ),
  ]
  if (error.details !== undefined && error.details !== null) {
    detailChildren.push(
      h('pre', { class: 'api-error-message__payload' }, safeStringify(error.details)),
    )
  }

  ElMessage.error({
    message: h('div', { class: 'api-error-message' }, [
      h('div', errorMessage(error.code, error.message)),
      h('details', { class: 'api-error-message__details' }, [
        h('summary', '详情'),
        ...detailChildren,
      ]),
    ]),
    duration: 6000,
    showClose: true,
  })
}

// ---------- 请求：注入 token + traceId ----------
http.interceptors.request.use((config) => {
  const auth = useAuthStore()
  if (auth.accessToken) {
    config.headers.Authorization = `Bearer ${auth.accessToken}`
  }

  const existing = config.headers['X-Request-Id']
  if (typeof existing === 'string' && isValidRequestId(existing)) {
    config.headers['X-Request-Id'] = existing
  } else {
    config.headers['X-Request-Id'] = createRequestId()
  }
  return config
})

// ---------- 401 静默刷新：单飞（架构 §7.5） ----------
let refreshing: Promise<string> | null = null

/**
 * 刷新结果跨上下文复用（STEADTRACK-19）。
 *
 * <p>整页重载会产生新的 JS 上下文，模块级单飞失效；同一标签页的 sessionStorage
 * 在 reload 后保留，可在 {@link REFRESH_RESULT_TTL_MS} 内复用最近一次刷新结果，
 * 避免路由守卫恢复与页面首批请求各自发起 {@code /auth/refresh}。</p>
 *
 * <p>access token 只写 sessionStorage（不落 localStorage），关闭标签即清除，
 * 维持「XSS 无法长期读取令牌」的设计。其它标签通过 BroadcastChannel 即时同步，
 * 不经过磁盘。后端另有轮换宽限期兜底并发刷新。</p>
 */
const REFRESH_RESULT_KEY = 'steadtrack.auth.refresh-result'
const REFRESH_RESULT_TTL_MS = 30_000
const REFRESH_CHANNEL_NAME = 'steadtrack.auth'

interface RefreshResult {
  accessToken: string
  user?: AuthUser
  at: number
}

let lastResultAt = 0

const refreshChannel: BroadcastChannel | null =
  typeof BroadcastChannel === 'undefined' ? null : new BroadcastChannel(REFRESH_CHANNEL_NAME)

/** 结果是否可复用：未过期且不早于已应用的结果。 */
function isReusableResult(result: RefreshResult | null): result is RefreshResult {
  return (
    result !== null &&
    result.accessToken.length > 0 &&
    Date.now() - result.at <= REFRESH_RESULT_TTL_MS &&
    result.at >= lastResultAt
  )
}

function readCachedRefreshResult(): RefreshResult | null {
  try {
    const raw = sessionStorage.getItem(REFRESH_RESULT_KEY)
    if (!raw) {
      return null
    }
    const parsed: unknown = JSON.parse(raw)
    if (typeof parsed !== 'object' || parsed === null) {
      return null
    }
    const record = parsed as Partial<RefreshResult>
    if (typeof record.accessToken !== 'string' || typeof record.at !== 'number') {
      return null
    }
    return { accessToken: record.accessToken, user: record.user, at: record.at }
  } catch {
    return null
  }
}

/** 应用刷新结果到 auth store；时间戳单调，避免旧结果覆盖新结果。 */
function applyRefreshResult(result: RefreshResult): void {
  if (result.at <= lastResultAt) {
    return
  }
  lastResultAt = result.at
  const auth = useAuthStore()
  auth.setAccessToken(result.accessToken)
  if (result.user) {
    auth.setUser(result.user)
  }
}

function cacheRefreshResult(result: RefreshResult): void {
  applyRefreshResult(result)
  try {
    sessionStorage.setItem(REFRESH_RESULT_KEY, JSON.stringify(result))
  } catch {
    // 隐私模式 / 配额受限时只依赖模块级单飞
  }
  refreshChannel?.postMessage(result)
}

/**
 * 清理刷新结果缓存：登出或刷新明确失败后调用，避免下一轮恢复复用旧令牌。
 */
export function invalidateRefreshCache(): void {
  lastResultAt = 0
  try {
    sessionStorage.removeItem(REFRESH_RESULT_KEY)
  } catch {
    // 存储不可用时无事可清
  }
}

/**
 * 本地修改用户资料后同步缓存中的 user 快照。
 *
 * <p>缓存结果会在 30 秒内被 reload 复用；若不同步，刷新页面会回退到修改前的
 * 昵称 / 头像（STEADTRACK-19 回归用例「头像保存后 reload」）。</p>
 */
export function updateCachedRefreshUser(user: AuthUser): void {
  const cached = readCachedRefreshResult()
  if (!cached || Date.now() - cached.at > REFRESH_RESULT_TTL_MS) {
    return
  }
  const next: RefreshResult = { ...cached, user }
  try {
    sessionStorage.setItem(REFRESH_RESULT_KEY, JSON.stringify(next))
  } catch {
    return
  }
  refreshChannel?.postMessage(next)
}

if (refreshChannel) {
  refreshChannel.addEventListener('message', (event: MessageEvent<unknown>) => {
    const data: unknown = event.data
    if (typeof data !== 'object' || data === null) {
      return
    }
    const record = data as Partial<RefreshResult>
    if (
      typeof record.accessToken !== 'string' ||
      typeof record.at !== 'number' ||
      Date.now() - record.at > REFRESH_RESULT_TTL_MS
    ) {
      return
    }
    applyRefreshResult({ accessToken: record.accessToken, user: record.user, at: record.at })
  })
}

async function performRefresh(): Promise<string> {
  // 直接走裸 axios，避免与拦截器互相递归；refresh 走 httpOnly Cookie。
  const response = await axios.post<ApiResponse<{ accessToken: string; expiresIn: number; user: unknown }>>(
    '/api/v1/auth/refresh',
    null,
    { withCredentials: true, timeout: REQUEST_TIMEOUT_MS },
  )
  const payload = response.data
  if (!isApiResponse(payload) || payload.code !== 0) {
    throw new ApiError({
      code: payload?.code ?? 2006,
      message: payload?.message ?? '登录状态已失效，请重新登录',
      traceId: payload?.traceId,
      status: response.status,
    })
  }
  const data = payload.data as { accessToken: string; user?: AuthUser }
  cacheRefreshResult({ accessToken: data.accessToken, user: data.user, at: Date.now() })
  return data.accessToken
}

/**
 * 单飞：并发 401 共享同一个刷新 Promise。
 *
 * <p>导出供 {@code session.restore()} 复用：整页重载时「恢复会话」与「首个 401 重试」
 * 会同时想刷新，若各自发请求，第二个会被后端 refresh 复用检测（2008）判为令牌窃取，
 * 整族令牌被吊销、用户被迫重新登录。</p>
 *
 * <p>reload 后模块级 Promise 已重置，此时优先复用 sessionStorage 中 30 秒内的结果
 * （见 {@link applyRefreshResult}）。</p>
 */
export function refreshAccessToken(): Promise<string> {
  const cached = readCachedRefreshResult()
  if (isReusableResult(cached)) {
    applyRefreshResult(cached)
    return Promise.resolve(cached.accessToken)
  }
  if (!refreshing) {
    refreshing = performRefresh().finally(() => {
      refreshing = null
    })
  }
  return refreshing
}

/** 跳登录并保留回跳地址。 */
function redirectToLogin(): void {
  const current = `${window.location.pathname}${window.location.search}`
  if (window.location.pathname === '/login') {
    return
  }
  window.location.assign(`/login?redirect=${encodeURIComponent(current)}`)
}

http.interceptors.response.use(
  (response: AxiosResponse) => {
    // Blob 下载需要保留响应头（Content-Disposition / Content-Type），由调用方处理。
    if (response.config.rawResponse) {
      return response
    }

    const payload: unknown = response.data
    if (isApiResponse(payload) && payload.code !== 0) {
      // 批量操作部分失败：HTTP 200 + code 4031，data 即成功/失败明细。
      if (response.config.acceptBusinessCodes?.includes(payload.code)) {
        return payload as unknown as AxiosResponse
      }
      const apiError = new ApiError({
        code: payload.code,
        message: payload.message || '请求失败',
        traceId: payload.traceId,
        status: response.status,
        details: payload.data,
      })
      // 与 HTTP 错误分支保持一致：调用方声明自行展示的错误码不弹全局提示。
      if (!response.config.silentError
          && !response.config.silentBusinessCodes?.includes(apiError.code)) {
        showApiError(apiError)
      }
      return Promise.reject(apiError)
    }
    // 返回信封本身，而不是 AxiosResponse；对外由 request<T>() 提供强类型。
    return payload as unknown as AxiosResponse
  },
  async (error: AxiosError<ApiResponse<unknown>>) => {
    const config = error.config as RetryableRequestConfig | undefined
    const response = error.response
    const status = response?.status
    const payload: unknown = response?.data
    let normalized = isApiResponse(payload) ? payload : undefined
    if (!normalized && isBlobPayload(payload)) {
      // 导出等 Blob 请求失败时，后端仍返回 application/json 信封。
      normalized = await readBlobApiResponse(payload)
    }
    const code = normalized?.code

    // 401 且非 refresh 接口本身 → 刷新一次并重放（防死循环：_retried 只允许一次）。
    // 2001 = 用户名或密码错误：属于业务失败（如改密时当前密码错误），不是令牌过期，
    // 不能触发静默刷新，否则会白白轮换一次 refresh。
    if (
      (status === 401 || code === 2005 || code === 2011 || code === 2004) &&
      code !== 2001 &&
      config &&
      !config.url?.includes('/auth/refresh') &&
      !config.url?.includes('/auth/login') &&
      !config._retried
    ) {
      config._retried = true
      try {
        const token = await refreshAccessToken()
        config.headers.Authorization = `Bearer ${token}`
        return http.request(config)
      } catch {
        invalidateRefreshCache()
        useAuthStore().logoutLocal()
        redirectToLogin()
        const refreshError = new ApiError({
          code: code ?? 2005,
          message: normalized?.message || '登录状态已失效，请重新登录',
          traceId: normalized?.traceId,
          status,
          cause: error,
        })
        // 静默请求（如导出）由调用方展示错误，避免重复 Toast。
        if (!config.silentError) {
          showApiError(refreshError)
        }
        return Promise.reject(refreshError)
      }
    }

    // 409 + 4003 乐观锁冲突：按架构 §7.5 只 reject，不在这里弹提示。
    // P1 由看板拖拽 / 列表 mutation 决定「回弹 / 刷新行」的交互。
    if (status === 409 && code === 4003) {
      return Promise.reject(
        new ApiError({
          code: 4003,
          message: normalized?.message || '数据已被他人修改，请刷新后重试',
          traceId: normalized?.traceId,
          status,
          details: normalized?.data,
          cause: error,
        }),
      )
    }

    if (!response) {
      const networkError = new ApiError({
        code: -1,
        message: '网络异常，请检查连接',
        cause: error,
      })
      if (!config?.silentError) {
        showApiError(networkError)
      }
      return Promise.reject(networkError)
    }

    const apiError = new ApiError({
      code: code ?? status ?? -1,
      message: normalized?.message || `请求失败（${status ?? '未知状态'}）`,
      traceId: normalized?.traceId,
      status,
      details: normalized?.data,
      cause: error,
    })
    if (!config?.silentError && !config?.silentBusinessCodes?.includes(apiError.code)) {
      showApiError(apiError)
    }
    return Promise.reject(apiError)
  },
)

/**
 * 强类型请求包装：响应拦截器返回 ApiResponse 信封，此处以 R = ApiResponse<T> 声明。
 * 用法：const res = await request<Project>({ url: '/projects/PAY', method: 'GET' })
 */
export function request<T>(config: AxiosRequestConfig): Promise<ApiResponse<T>> {
  return http.request<ApiResponse<T>, ApiResponse<T>>(config)
}

export default http
