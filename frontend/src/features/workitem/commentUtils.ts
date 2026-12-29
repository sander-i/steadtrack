// SPDX-License-Identifier: MIT
/**
 * 评论权限与编辑窗口（FR-ITEM-06 / UI 说明 §6.5）。
 *
 * 服务端在 5 分钟后返回 4021；前端用同一窗口隐藏编辑入口。
 * `now` 可注入，便于单测固定时间。
 */
import type { CommentResponse } from '@/api/workitems'

export const COMMENT_EDIT_WINDOW_MS = 5 * 60 * 1000

type CommentLike = Pick<
  CommentResponse,
  'authorId' | 'createdAt' | 'deleted' | 'editable' | 'editedAt'
>

function toMillis(value: string | null | undefined): number | null {
  if (!value) {
    return null
  }
  const time = new Date(value).getTime()
  return Number.isNaN(time) ? null : time
}

function nowMillis(now: Date | number = Date.now()): number {
  return now instanceof Date ? now.getTime() : now
}

/** 距离编辑窗口关闭还剩多少毫秒；已关闭返回 0。 */
export function commentEditRemainingMs(
  comment: Pick<CommentLike, 'createdAt'>,
  now: Date | number = Date.now(),
): number {
  const created = toMillis(comment.createdAt)
  if (created === null) {
    return 0
  }
  return Math.max(0, COMMENT_EDIT_WINDOW_MS - (nowMillis(now) - created))
}

export function isCommentWithinEditWindow(
  comment: Pick<CommentLike, 'createdAt'>,
  now: Date | number = Date.now(),
): boolean {
  return commentEditRemainingMs(comment, now) > 0
}

export interface CommentEditContext {
  userId: string | null | undefined
  projectArchived?: boolean
  now?: Date | number
}

/** 作者本人 + 未删除 + 未归档 + 5 分钟窗口内。 */
export function canEditComment(
  comment: CommentLike,
  context: CommentEditContext,
): boolean {
  if (comment.deleted || context.projectArchived || !context.userId) {
    return false
  }
  // 服务端明确判定不可编辑时不显示入口；客户端窗口用于随时间自动过期。
  if (comment.editable === false) {
    return false
  }
  if (comment.authorId !== context.userId) {
    return false
  }
  return isCommentWithinEditWindow(comment, context.now ?? Date.now())
}

export interface CommentDeleteContext {
  userId: string | null | undefined
  /** 管理员 / 负责人可删除他人评论。 */
  canModerate?: boolean
  projectArchived?: boolean
}

export function canDeleteComment(
  comment: Pick<CommentLike, 'authorId' | 'deleted'>,
  context: CommentDeleteContext,
): boolean {
  if (comment.deleted || context.projectArchived || !context.userId) {
    return false
  }
  return comment.authorId === context.userId || Boolean(context.canModerate)
}

/** 评论分页响应中渲染所需的最小结构。 */
export interface CommentPage {
  list: readonly CommentResponse[]
}

// ---------------------------------------------------------------------------
// @提及深链锚点（`#comment-<id>`）
// ---------------------------------------------------------------------------

export const COMMENT_HASH_PREFIX = '#comment-'

/** 自动向更早分页查找锚点评论的上限（5 页 × 20 条 = 100 条）。 */
export const COMMENT_ANCHOR_MAX_PAGES = 5

/** 从路由 hash 解析评论 id；非评论锚点、空 id、非法转义一律返回 null。 */
export function parseCommentHash(hash: string | null | undefined): string | null {
  if (!hash || !hash.startsWith(COMMENT_HASH_PREFIX)) {
    return null
  }
  const raw = hash.slice(COMMENT_HASH_PREFIX.length)
  if (!raw) {
    return null
  }
  let decoded: string
  try {
    decoded = decodeURIComponent(raw)
  } catch {
    return null
  }
  const id = decoded.trim()
  return id || null
}

export interface CommentAnchorPagingState {
  /** 已加载评论中是否已找到目标。 */
  found: boolean
  /** 是否还有更早的分页可加载（接口倒序，「加载更早」= 下一页）。 */
  hasNextPage: boolean
  /** 已自动加载的页数。 */
  loadedPages: number
  /** 自动翻页上限，默认 `COMMENT_ANCHOR_MAX_PAGES`。 */
  maxPages?: number
}

export type CommentAnchorPagingAction = 'scroll' | 'load-more' | 'give-up'

/**
 * 锚点定位的下一步动作：
 * - 已找到 → 滚动并高亮；
 * - 还有更早分页且未达上限 → 继续加载；
 * - 没有更多分页或已达上限 → 放弃自动翻页（保留锚点，用户手动加载后仍可定位）。
 */
export function resolveCommentAnchorAction(
  state: CommentAnchorPagingState,
): CommentAnchorPagingAction {
  if (state.found) {
    return 'scroll'
  }
  const maxPages = state.maxPages ?? COMMENT_ANCHOR_MAX_PAGES
  if (!state.hasNextPage || state.loadedPages >= maxPages) {
    return 'give-up'
  }
  return 'load-more'
}


/**
 * 评论接口按时间倒序分页（第 1 页最新），评论区需要按时间正序展示（旧在上、新在下）。
 *
 * 把已加载页从最后一页到第 1 页、页内从后到前依次展开，即得到跨页正确的正序列表；
 * 评论增删会让服务端分页边界漂移，同一评论可能同时出现在相邻两页，因此按 id 去重。
 */
export function commentsInChronologicalOrder(
  pages: ReadonlyArray<CommentPage>,
): CommentResponse[] {
  const seen = new Set<string>()
  const ordered: CommentResponse[] = []
  for (let pageIndex = pages.length - 1; pageIndex >= 0; pageIndex -= 1) {
    const page = pages[pageIndex]
    if (!page) {
      continue
    }
    for (let itemIndex = page.list.length - 1; itemIndex >= 0; itemIndex -= 1) {
      const comment = page.list[itemIndex]
      if (!comment || seen.has(comment.id)) {
        continue
      }
      seen.add(comment.id)
      ordered.push(comment)
    }
  }
  return ordered
}