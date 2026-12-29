// SPDX-License-Identifier: MIT
/**
 * 评论框 @ 提及辅助（M3 / 设计 §5.7）。
 *
 * 只负责「光标前的 @ 片段」检测与插入文本，纯函数便于单测；
 * 成员数据与下拉交互留在 CommentThread.vue。
 */

export interface MentionTrigger {
  /** `@` 字符在文本中的下标。 */
  at: number
  /** `@` 之后已输入的前缀（可能为空串）。 */
  query: string
}

/**
 * 检测光标前是否处于 `@` 触发状态。
 *
 * 规则：从光标向前找最近的 `@`，二者之间只能是字母 / 数字 / `_` / `-`，
 * 且 `@` 前是行首、空白或常见标点；否则视为普通文本（如邮箱 `a@b`）。
 */
export function detectMentionTrigger(text: string, cursor: number): MentionTrigger | null {
  const before = text.slice(0, Math.max(0, Math.min(cursor, text.length)))
  const at = before.lastIndexOf('@')
  if (at < 0) {
    return null
  }
  const query = before.slice(at + 1)
  if (!/^[A-Za-z0-9_-]*$/.test(query)) {
    return null
  }
  if (at > 0) {
    const prev = before[at - 1] ?? ''
    // 邮箱等场景：`@` 紧贴字母数字时不触发。
    if (/[A-Za-z0-9_-]/.test(prev)) {
      return null
    }
  }
  return { at, query }
}

/**
 * 用选中的用户名替换光标处的 `@query`，并在其后补一个空格。
 * 返回新文本与新光标位置。
 */
export function applyMention(
  text: string,
  cursor: number,
  trigger: MentionTrigger,
  username: string,
): { text: string; cursor: number } {
  const insert = `@${username} `
  const head = text.slice(0, trigger.at)
  const tail = text.slice(Math.max(trigger.at, cursor))
  return {
    text: `${head}${insert}${tail}`,
    cursor: head.length + insert.length,
  }
}
