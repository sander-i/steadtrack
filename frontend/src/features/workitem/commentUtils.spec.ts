// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import type { CommentResponse } from '@/api/workitems'
import {
  COMMENT_ANCHOR_MAX_PAGES,
  COMMENT_EDIT_WINDOW_MS,
  canDeleteComment,
  canEditComment,
  commentEditRemainingMs,
  commentsInChronologicalOrder,
  isCommentWithinEditWindow,
  parseCommentHash,
  resolveCommentAnchorAction,
} from './commentUtils'

function comment(overrides: Partial<CommentResponse> = {}): CommentResponse {
  return {
    id: 'c1',
    itemKey: 'PAY-1',
    authorId: 'u1',
    authorName: '林知远',
    authorAvatarUrl: null,
    body: '正文',
    edited: false,
    editedAt: null,
    createdAt: '2026-12-07T09:59:00.000Z',
    updatedAt: '2026-12-07T09:59:00.000Z',
    deleted: false,
    deletedAt: null,
    editable: true,
    ...overrides,
  }
}

const NOW = new Date('2026-12-07T10:00:00.000Z')

describe('评论 5 分钟编辑窗口（注入 now）', () => {
  it('发布 1 分钟后作者可编辑，剩余时间正确', () => {
    const target = comment()
    expect(isCommentWithinEditWindow(target, NOW)).toBe(true)
    expect(commentEditRemainingMs(target, NOW)).toBe(4 * 60 * 1000)
    expect(canEditComment(target, { userId: 'u1', now: NOW })).toBe(true)
  })

  it('第 4 分 59 秒仍可编辑，整 5 分钟关闭', () => {
    const almost = comment({ createdAt: '2026-12-07T09:55:01.000Z' })
    const expired = comment({ createdAt: '2026-12-07T09:55:00.000Z' })
    expect(commentEditRemainingMs(almost, NOW)).toBe(1000)
    expect(isCommentWithinEditWindow(almost, NOW)).toBe(true)
    expect(commentEditRemainingMs(expired, NOW)).toBe(0)
    expect(isCommentWithinEditWindow(expired, NOW)).toBe(false)
    expect(canEditComment(expired, { userId: 'u1', now: NOW })).toBe(false)
  })

  it('窗口常量与服务端一致（5 分钟）', () => {
    expect(COMMENT_EDIT_WINDOW_MS).toBe(300_000)
  })

  it('非作者、已删除、归档项目均不可编辑', () => {
    expect(canEditComment(comment(), { userId: 'u2', now: NOW })).toBe(false)
    expect(canEditComment(comment({ deleted: true }), { userId: 'u1', now: NOW })).toBe(false)
    expect(canEditComment(comment({ editable: false }), { userId: 'u1', now: NOW })).toBe(false)
    expect(
      canEditComment(comment(), { userId: 'u1', now: NOW, projectArchived: true }),
    ).toBe(false)
    expect(canEditComment(comment(), { userId: null, now: NOW })).toBe(false)
  })
})

describe('评论删除权限', () => {
  it('作者可删；管理员 / 负责人可删他人；其他人不可', () => {
    expect(canDeleteComment(comment(), { userId: 'u1' })).toBe(true)
    expect(canDeleteComment(comment(), { userId: 'u2', canModerate: true })).toBe(true)
    expect(canDeleteComment(comment(), { userId: 'u2' })).toBe(false)
  })

  it('已删除、归档、未登录不可删', () => {
    expect(canDeleteComment(comment({ deleted: true }), { userId: 'u1' })).toBe(false)
    expect(
      canDeleteComment(comment(), { userId: 'u1', projectArchived: true }),
    ).toBe(false)
    expect(canDeleteComment(comment(), { userId: null })).toBe(false)
  })
})

describe('评论分页合并（接口倒序 → 展示正序）', () => {
  it('单页倒序数据翻转为时间正序', () => {
    const pages = [
      { list: [comment({ id: '3' }), comment({ id: '2' }), comment({ id: '1' })] },
    ]
    expect(commentsInChronologicalOrder(pages).map((item) => item.id)).toEqual([
      '1',
      '2',
      '3',
    ])
  })

  it('多页合并：更旧的页在前，跨页仍为正序', () => {
    // 第 1 页最新（6→4），第 2 页更旧（3→1）
    const pages = [
      { list: [comment({ id: '6' }), comment({ id: '5' }), comment({ id: '4' })] },
      { list: [comment({ id: '3' }), comment({ id: '2' }), comment({ id: '1' })] },
    ]
    expect(commentsInChronologicalOrder(pages).map((item) => item.id)).toEqual([
      '1',
      '2',
      '3',
      '4',
      '5',
      '6',
    ])
  })

  it('没有分页、空列表、末尾空页都返回空或正序结果', () => {
    expect(commentsInChronologicalOrder([])).toEqual([])
    expect(commentsInChronologicalOrder([{ list: [] }])).toEqual([])
    expect(
      commentsInChronologicalOrder([
        { list: [comment({ id: '2' }), comment({ id: '1' })] },
        { list: [] },
      ]).map((item) => item.id),
    ).toEqual(['1', '2'])
  })

  it('分页边界漂移导致同一条评论出现在两页时按 id 去重', () => {
    const pages = [
      { list: [comment({ id: '4' }), comment({ id: '3' })] },
      { list: [comment({ id: '3' }), comment({ id: '2' }), comment({ id: '1' })] },
    ]
    expect(commentsInChronologicalOrder(pages).map((item) => item.id)).toEqual([
      '1',
      '2',
      '3',
      '4',
    ])
  })
})

describe('@提及深链锚点解析', () => {
  it('解析 #comment-<id>，支持 URI 编码', () => {
    expect(parseCommentHash('#comment-42')).toBe('42')
    expect(parseCommentHash('#comment-c%2B1')).toBe('c+1')
    expect(parseCommentHash('#comment-%E8%AF%84%E8%AE%BA')).toBe('评论')
  })

  it('非评论锚点、空 id、非法转义一律返回 null', () => {
    expect(parseCommentHash('')).toBeNull()
    expect(parseCommentHash(null)).toBeNull()
    expect(parseCommentHash(undefined)).toBeNull()
    expect(parseCommentHash('#other-42')).toBeNull()
    expect(parseCommentHash('#comment-')).toBeNull()
    expect(parseCommentHash('#comment-%20')).toBeNull()
    expect(parseCommentHash('#comment-%E0%A4%A')).toBeNull()
  })
})

describe('锚点自动翻页动作', () => {
  it('已找到时滚动并高亮，即使已无更多分页', () => {
    expect(
      resolveCommentAnchorAction({ found: true, hasNextPage: false, loadedPages: 0 }),
    ).toBe('scroll')
    expect(
      resolveCommentAnchorAction({ found: true, hasNextPage: true, loadedPages: 99 }),
    ).toBe('scroll')
  })

  it('未找到且还有更早分页时继续加载', () => {
    expect(
      resolveCommentAnchorAction({ found: false, hasNextPage: true, loadedPages: 0 }),
    ).toBe('load-more')
    expect(
      resolveCommentAnchorAction({ found: false, hasNextPage: true, loadedPages: 4 }),
    ).toBe('load-more')
    expect(
      resolveCommentAnchorAction({
        found: false,
        hasNextPage: true,
        loadedPages: 4,
        maxPages: 5,
      }),
    ).toBe('load-more')
  })

  it('没有更多分页或达到自动加载上限时放弃', () => {
    expect(
      resolveCommentAnchorAction({ found: false, hasNextPage: false, loadedPages: 0 }),
    ).toBe('give-up')
    expect(
      resolveCommentAnchorAction({
        found: false,
        hasNextPage: true,
        loadedPages: COMMENT_ANCHOR_MAX_PAGES,
      }),
    ).toBe('give-up')
    expect(
      resolveCommentAnchorAction({
        found: false,
        hasNextPage: true,
        loadedPages: 1,
        maxPages: 1,
      }),
    ).toBe('give-up')
  })
})