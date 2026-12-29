<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import type { InfiniteData } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useRoute } from 'vue-router'
import type { PageResult, ProjectRole } from '@/api/types'
import { ApiError } from '@/api/types'
import { listMembers, type MemberResponse } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import {
  createComment,
  deleteComment,
  listComments,
  updateComment,
  type CommentResponse,
} from '@/api/workitems'
import { invalidateComments } from '@/api/invalidation'
import {
  COMMENT_ANCHOR_MAX_PAGES,
  canDeleteComment,
  canEditComment,
  commentsInChronologicalOrder,
  parseCommentHash,
  resolveCommentAnchorAction,
} from '@/features/workitem/commentUtils'
import { formatDateTime, initialOf } from '@/features/workitem/itemFormat'
import {
  canModerateComments,
  canWriteComments,
} from '@/features/workitem/itemPermissions'
import { renderMarkdown } from '@/features/workitem/markdown'
import { applyMention, detectMentionTrigger, type MentionTrigger } from '@/features/workitem/mentionInput'

/**
 * 评论流（FR-ITEM-06 / UI 说明 §5.7、§6.5）。
 *
 * - 服务端按 created_at 倒序分页（第 1 页最新），渲染前重排为时间正序；
 * - 「加载更早的评论」向更旧的分页翻页；
 * - 5 分钟编辑窗口由客户端计时 + 服务端 4021 双重约束；
 * - 软删评论显示占位，不渲染内容；
 * - 输入 `@` 弹出项目成员下拉，选中后插入 `@username `（M3）。
 */
const props = defineProps<{
  itemKey: string
  role: ProjectRole | null
  userId: string | null
  projectArchived: boolean
  /** 项目 key：@ 提及成员数据源（`GET /projects/{key}/members`）。 */
  projectKey?: string
}>()

const PAGE_SIZE = 20

const queryClient = useQueryClient()

const commentsQueryKey = computed(() => qk.comments(props.itemKey, { page: 1, size: PAGE_SIZE }))

const commentsQuery = useInfiniteQuery({
  queryKey: commentsQueryKey,
  queryFn: ({ pageParam }) =>
    listComments(props.itemKey, { page: pageParam, size: PAGE_SIZE }),
  initialPageParam: 1,
  getNextPageParam: (lastPage) => {
    const loaded = lastPage.page * lastPage.size
    return loaded < lastPage.total ? lastPage.page + 1 : undefined
  },
  enabled: computed(() => Boolean(props.itemKey)),
})

const comments = computed<CommentResponse[]>(() => {
  const pages = commentsQuery.data.value?.pages
  // 接口按时间倒序分页；评论区按正序渲染（旧在上、新在下）。
  return pages ? commentsInChronologicalOrder(pages) : []
})
const commentTotal = computed(() => commentsQuery.data.value?.pages[0]?.total ?? 0)
const commentsPending = computed(() => commentsQuery.isPending.value)
const loadingMore = computed(() => commentsQuery.isFetchingNextPage.value)
const hasMore = computed(() => commentsQuery.hasNextPage.value)

const canWrite = computed(() => canWriteComments(props.role, props.projectArchived))
const canModerate = computed(() => canModerateComments(props.role, props.projectArchived))

// 编辑窗口需要随时间自动过期；30 秒刷新一次即可。
const now = ref(Date.now())
let clock: ReturnType<typeof setInterval> | null = null
onMounted(() => {
  clock = setInterval(() => {
    now.value = Date.now()
  }, 30_000)
})
onUnmounted(() => {
  if (clock) {
    clearInterval(clock)
    clock = null
  }
  if (highlightTimer) {
    clearTimeout(highlightTimer)
    highlightTimer = null
  }
})

function isEditable(comment: CommentResponse): boolean {
  return canEditComment(comment, {
    userId: props.userId,
    projectArchived: props.projectArchived,
    now: now.value,
  })
}

function isDeletable(comment: CommentResponse): boolean {
  return canDeleteComment(comment, {
    userId: props.userId,
    canModerate: canModerate.value,
    projectArchived: props.projectArchived,
  })
}

function loadMore(): void {
  if (hasMore.value) {
    void commentsQuery.fetchNextPage()
  }
}

function refreshComments(): void {
  invalidateComments(queryClient, props.itemKey)
}

// ---------------------------------------------------------------------------
// 定位与高亮（发送成功 / 评论锚点）
// ---------------------------------------------------------------------------
const highlightedId = ref<string | null>(null)
let highlightTimer: ReturnType<typeof setTimeout> | null = null

/** 滚动到指定评论并高亮 2 秒。 */
async function scrollToComment(commentId: string): Promise<void> {
  await nextTick()
  const element = document.getElementById(`comment-${commentId}`)
  if (!element) {
    return
  }
  element.scrollIntoView({ behavior: 'smooth', block: 'center' })
  highlightedId.value = commentId
  if (highlightTimer) {
    clearTimeout(highlightTimer)
  }
  highlightTimer = setTimeout(() => {
    highlightedId.value = null
    highlightTimer = null
  }, 2000)
}

const route = useRoute()
let pendingAnchorId: string | null = null
let anchorAttempts = 0
let anchorFetching = false
let anchorGaveUp = false

/** 只提示一次，避免手动加载后每次 comments 变化都重复刷控制台。 */
function giveUpAnchor(reason: string): void {
  if (anchorGaveUp) {
    return
  }
  anchorGaveUp = true
  console.info(`[评论锚点] ${reason}，停止自动翻页；可点「加载更早的评论」继续。`)
}

/**
 * `#comment-<id>` 锚点：目标已加载时定位并高亮；目标在尚未加载的更早分页里时，
 * 自动逐页 `fetchNextPage()`（接口倒序，「加载更早」= 下一页），最多
 * `COMMENT_ANCHOR_MAX_PAGES` 页后放弃。不阻塞页面其它部分。
 */
function scrollToAnchorIfLoaded(): void {
  const target = pendingAnchorId
  if (!target) {
    return
  }

  if (comments.value.some((comment) => comment.id === target)) {
    pendingAnchorId = null
    anchorAttempts = 0
    anchorGaveUp = false
    void scrollToComment(target)
    return
  }

  // 首屏加载中交给 comments 监听；自动翻页进行中避免重复请求。
  if (commentsQuery.isPending.value || anchorFetching || anchorGaveUp) {
    return
  }

  const action = resolveCommentAnchorAction({
    found: false,
    hasNextPage: commentsQuery.hasNextPage.value,
    loadedPages: anchorAttempts,
    maxPages: COMMENT_ANCHOR_MAX_PAGES,
  })
  if (action === 'give-up') {
    const reason = commentsQuery.hasNextPage.value
      ? `已自动加载 ${anchorAttempts} 页（约 ${anchorAttempts * PAGE_SIZE} 条）仍未找到评论 ${target}`
      : `评论 ${target} 不在已加载的评论中，且没有更早的分页`
    giveUpAnchor(reason)
    return
  }

  const pagesBefore = commentsQuery.data.value?.pages.length ?? 0
  anchorAttempts += 1
  anchorFetching = true
  void commentsQuery.fetchNextPage().then(
    () => {
      anchorFetching = false
      const pagesAfter = commentsQuery.data.value?.pages.length ?? 0
      if (pagesAfter <= pagesBefore) {
        // 请求失败时 InfiniteQuery 也可能正常 resolve（isError），用页数是否增长兜底。
        giveUpAnchor(`加载更早的评论失败，未能继续定位评论 ${target}`)
        return
      }
      scrollToAnchorIfLoaded()
    },
    (error: unknown) => {
      anchorFetching = false
      giveUpAnchor(`加载更早的评论失败，未能继续定位评论 ${target}`)
      console.info('[评论锚点] 失败原因：', error)
    },
  )
}

onMounted(() => {
  const id = parseCommentHash(route.hash)
  if (!id) {
    return
  }
  pendingAnchorId = id
  scrollToAnchorIfLoaded()
})

watch(comments, () => {
  scrollToAnchorIfLoaded()
})

// ---------------------------------------------------------------------------
// 发表
// ---------------------------------------------------------------------------
const draft = ref('')
const composerRef = ref<HTMLTextAreaElement>()

/**
 * 刚创建的评论插到缓存第 1 页最前（接口为倒序分页），并同步各页 total。
 * 不整体重取评论列表，避免已加载的多页闪烁；commentCount 由工作项详情单独失效。
 */
function insertCreatedComment(created: CommentResponse): boolean {
  const data = queryClient.getQueryData<InfiniteData<PageResult<CommentResponse>, number>>(
    commentsQueryKey.value,
  )
  if (!data || data.pages.length === 0) {
    return false
  }
  if (data.pages.some((page) => page.list.some((item) => item.id === created.id))) {
    return true
  }
  queryClient.setQueryData<InfiniteData<PageResult<CommentResponse>, number>>(
    commentsQueryKey.value,
    {
      ...data,
      pages: data.pages.map((page, index) => ({
        ...page,
        list: index === 0 ? [created, ...page.list] : page.list,
        total: page.total + 1,
      })),
    },
  )
  return true
}

const createMutation = useMutation({
  mutationFn: (body: string) => createComment(props.itemKey, body),
  onSuccess: async (created) => {
    draft.value = ''
    if (!insertCreatedComment(created)) {
      // 评论列表尚未加载：重取第 1 页（倒序下新评论必在第 1 页）。
      await queryClient.invalidateQueries({ queryKey: commentsQueryKey.value })
    }
    void queryClient.invalidateQueries({ queryKey: qk.item(props.itemKey), exact: true })
    ElMessage.success('评论已发表')
    // 不依赖用户点「加载更早」：插入后立刻滚动到自己的新评论。
    await scrollToComment(created.id)
  },
})

function submitComment(): void {
  const body = draft.value.trim()
  if (!body || createMutation.isPending.value) {
    return
  }
  createMutation.mutate(body)
}

function insertMarkdown(prefix: string, suffix = prefix, block = false): void {
  const textarea = composerRef.value
  if (!textarea) {
    draft.value += `${block ? '\n' : ''}${prefix}${suffix}`
    return
  }
  const start = textarea.selectionStart ?? draft.value.length
  const end = textarea.selectionEnd ?? start
  const selected = draft.value.slice(start, end)
  const leading = block && start > 0 && draft.value[start - 1] !== '\n' ? '\n' : ''
  const inserted = `${leading}${prefix}${selected || ''}${suffix}`
  draft.value = `${draft.value.slice(0, start)}${inserted}${draft.value.slice(end)}`
}

// ---------------------------------------------------------------------------
// @ 提及辅助（M3 / 设计 §5.7）
// ---------------------------------------------------------------------------
const mentionTrigger = ref<MentionTrigger | null>(null)
const mentionActiveIndex = ref(0)

const membersQuery = useQuery({
  queryKey: computed(() => qk.members(props.projectKey ?? '')),
  queryFn: () => listMembers(props.projectKey ?? ''),
  enabled: computed(() => Boolean(props.projectKey) && canWrite.value),
})

const mentionMembers = computed<MemberResponse[]>(() => {
  const trigger = mentionTrigger.value
  if (!trigger) {
    return []
  }
  const prefix = trigger.query.toLowerCase()
  return (membersQuery.data.value ?? []).filter((member) => {
    // 不给自己发 @（与后端「排除评论作者」一致）。
    if (props.userId && member.userId === props.userId) {
      return false
    }
    if (!prefix) {
      return true
    }
    return (
      member.username.toLowerCase().startsWith(prefix) ||
      member.displayName.toLowerCase().includes(prefix)
    )
  })
})

const mentionOpen = computed(() => mentionTrigger.value !== null && mentionMembers.value.length > 0)

/** 光标位置变化时重新判断是否处于 `@` 触发态。 */
function syncMentionState(): void {
  const textarea = composerRef.value
  if (!textarea || !props.projectKey) {
    mentionTrigger.value = null
    return
  }
  const cursor = textarea.selectionStart ?? textarea.value.length
  const trigger = detectMentionTrigger(textarea.value, cursor)
  mentionTrigger.value = trigger
  mentionActiveIndex.value = 0
}

function closeMention(): void {
  mentionTrigger.value = null
}

function chooseMention(member: MemberResponse): void {
  const trigger = mentionTrigger.value
  const textarea = composerRef.value
  if (!trigger || !textarea) {
    return
  }
  const cursor = textarea.selectionStart ?? draft.value.length
  const next = applyMention(draft.value, cursor, trigger, member.username)
  draft.value = next.text
  mentionTrigger.value = null
  void nextTick(() => {
    textarea.focus()
    textarea.setSelectionRange(next.cursor, next.cursor)
  })
}

function onComposerKeydown(event: KeyboardEvent): void {
  if (mentionOpen.value) {
    if (event.key === 'ArrowDown') {
      event.preventDefault()
      mentionActiveIndex.value = (mentionActiveIndex.value + 1) % mentionMembers.value.length
      return
    }
    if (event.key === 'ArrowUp') {
      event.preventDefault()
      mentionActiveIndex.value =
        (mentionActiveIndex.value - 1 + mentionMembers.value.length) % mentionMembers.value.length
      return
    }
    if (event.key === 'Enter') {
      event.preventDefault()
      const member = mentionMembers.value[mentionActiveIndex.value]
      if (member) {
        chooseMention(member)
      }
      return
    }
    if (event.key === 'Escape') {
      event.preventDefault()
      closeMention()
      return
    }
  }
  if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) {
    event.preventDefault()
    submitComment()
  }
}

/** 工具栏「@」按钮：插入 `@` 并聚焦，触发成员下拉。 */
function insertMentionTrigger(): void {
  const textarea = composerRef.value
  if (!textarea) {
    draft.value += '@'
    return
  }
  const start = textarea.selectionStart ?? draft.value.length
  const end = textarea.selectionEnd ?? start
  draft.value = `${draft.value.slice(0, start)}@${draft.value.slice(end)}`
  void nextTick(() => {
    textarea.focus()
    textarea.setSelectionRange(start + 1, start + 1)
    syncMentionState()
  })
}

// ---------------------------------------------------------------------------
// 编辑 / 删除
// ---------------------------------------------------------------------------
const editingId = ref<string | null>(null)
const editDraft = ref('')

function startEdit(comment: CommentResponse): void {
  if (!isEditable(comment)) {
    return
  }
  editingId.value = comment.id
  editDraft.value = comment.body
}

function cancelEdit(): void {
  editingId.value = null
  editDraft.value = ''
}

const editMutation = useMutation({
  mutationFn: (variables: { id: string; body: string }) =>
    updateComment(variables.id, variables.body),
  onSuccess: () => {
    cancelEdit()
    refreshComments()
    ElMessage.success('评论已更新')
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 4021) {
      ElMessage.warning('超过 5 分钟，评论已不可编辑')
      refreshComments()
    }
  },
})

function saveEdit(): void {
  const id = editingId.value
  const body = editDraft.value.trim()
  if (!id || !body || editMutation.isPending.value) {
    return
  }
  editMutation.mutate({ id, body })
}

const deleteMutation = useMutation({
  mutationFn: (id: string) => deleteComment(id),
  onSuccess: () => {
    refreshComments()
    ElMessage.success('评论已删除（软删）')
  },
})

async function confirmDelete(comment: CommentResponse): Promise<void> {
  if (!isDeletable(comment)) {
    return
  }
  try {
    await ElMessageBox.confirm(
      '删除后内容不再展示，但会保留「已删除」占位。确定删除该评论？',
      '删除评论？',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  deleteMutation.mutate(comment.id)
}
</script>

<template>
  <section class="comment-section">
    <div class="comment-section__title">
      评论
      <span class="count-badge">{{ commentTotal }}</span>
      <span class="section-hint">支持 Markdown · 发布后 5 分钟内可编辑</span>
    </div>

    <el-skeleton v-if="commentsPending" :rows="3" animated />

    <div v-else-if="comments.length === 0" class="comment-empty">还没有评论，来写下第一条吧。</div>

    <div v-else class="comment-list">
      <article
        v-for="comment in comments"
        :id="`comment-${comment.id}`"
        :key="comment.id"
        class="comment"
        :class="{ 'comment--highlight': highlightedId === comment.id }"
      >
        <el-avatar :size="36" :src="comment.authorAvatarUrl || undefined" class="comment__avatar">
          {{ initialOf(comment.authorName) }}
        </el-avatar>
        <div class="comment__body">
          <div class="comment__head">
            <span class="comment__author">{{ comment.authorName }}</span>
            <span class="comment__time">{{ formatDateTime(comment.createdAt) }}</span>
            <span
              v-if="comment.edited"
              class="comment__edited"
              :title="comment.editedAt ? `编辑时间：${formatDateTime(comment.editedAt)}` : '已编辑'"
            >
              已编辑
            </span>
            <span v-if="isEditable(comment)" class="comment__editable">5 分钟内可编辑</span>
            <div v-if="!comment.deleted" class="comment__actions">
              <el-button
                v-if="isEditable(comment)"
                text
                size="small"
                title="编辑评论"
                @click="startEdit(comment)"
              >
                编辑
              </el-button>
              <el-button
                v-if="isDeletable(comment)"
                text
                size="small"
                type="danger"
                title="删除评论"
                @click="confirmDelete(comment)"
              >
                删除
              </el-button>
            </div>
          </div>

          <div v-if="comment.deleted" class="comment__deleted">
            <span class="i-carbon-trash-can text-[13px]" />
            该评论已被作者删除（软删，内容不展示）
          </div>

          <div v-else-if="editingId === comment.id" class="comment-edit">
            <el-input
              v-model="editDraft"
              type="textarea"
              :rows="4"
              maxlength="4000"
              show-word-limit
              @keydown.ctrl.enter.prevent="saveEdit"
            />
            <div class="comment-edit__foot">
              <span class="comment-edit__hint">Ctrl + Enter 保存</span>
              <el-button size="small" @click="cancelEdit">取消</el-button>
              <el-button size="small" type="primary" :loading="editMutation.isPending.value" @click="saveEdit">
                保存
              </el-button>
            </div>
          </div>

          <!-- eslint-disable-next-line vue/no-v-html -- 已经 markdown-it + DOMPurify 清洗 -->
          <div v-else class="comment__content md" v-html="renderMarkdown(comment.body)" />
        </div>
      </article>
    </div>

    <div v-if="comments.length > 0" class="comment-more">
      <el-button v-if="hasMore" size="small" :loading="loadingMore" @click="loadMore">
        加载更早的评论
      </el-button>
      <span class="comment-more__hint">已显示 {{ comments.length }} / {{ commentTotal }} 条</span>
    </div>

    <div v-if="canWrite" class="comment-composer">
      <el-avatar :size="36" class="comment__avatar">{{ initialOf('我') }}</el-avatar>
      <div class="comment-composer__box">
        <div class="comment-composer__toolbar">
          <button type="button" title="加粗" @click="insertMarkdown('**')"><b>B</b></button>
          <button type="button" title="斜体" @click="insertMarkdown('_')"><i>I</i></button>
          <button type="button" title="行内代码" @click="insertMarkdown('`')">
            <span class="i-carbon-code text-[12px]" />
          </button>
          <button type="button" title="链接" @click="insertMarkdown('[', '](https://)')">
            <span class="i-carbon-link text-[12px]" />
          </button>
          <button type="button" title="列表" @click="insertMarkdown('- ', '', true)">
            <span class="i-carbon-list text-[12px]" />
          </button>
          <button type="button" title="引用" @click="insertMarkdown('> ', '', true)">
            <span class="i-carbon-chat text-[12px]" />
          </button>
          <button type="button" title="提及成员" data-test="mention-trigger" @click="insertMentionTrigger">
            <span class="i-carbon-at text-[12px]" />
          </button>
          <span class="comment-composer__mark">Markdown</span>
        </div>
        <div class="comment-composer__field">
          <textarea
            ref="composerRef"
            v-model="draft"
            class="comment-composer__input"
            rows="3"
            maxlength="4000"
            placeholder="写下你的想法… 支持 Markdown，输入 @ 提及成员"
            @input="syncMentionState"
            @click="syncMentionState"
            @keydown="onComposerKeydown"
            @blur="closeMention"
          />
          <ul v-if="mentionOpen" class="mention-menu" data-test="mention-menu">
            <li
              v-for="(member, index) in mentionMembers"
              :key="member.userId"
              class="mention-menu__item"
              :class="{ 'is-active': index === mentionActiveIndex }"
              @mousedown.prevent="chooseMention(member)"
            >
              <el-avatar :size="20" :src="member.avatarUrl || undefined">
                {{ initialOf(member.displayName) }}
              </el-avatar>
              <span class="mention-menu__name">{{ member.displayName }}</span>
              <span class="mention-menu__username">@{{ member.username }}</span>
            </li>
          </ul>
        </div>
        <div class="comment-composer__foot">
          <span class="comment-composer__hint">Ctrl + Enter 发送</span>
          <el-button
            size="small"
            type="primary"
            :loading="createMutation.isPending.value"
            :disabled="!draft.trim()"
            @click="submitComment"
          >
            发表评论
          </el-button>
        </div>
      </div>
    </div>
    <div v-else-if="!projectArchived" class="comment-empty comment-empty--readonly">
      只读成员不能发表评论；如需参与讨论，请联系项目负责人调整角色。
    </div>
  </section>
</template>

<style scoped>
.comment-section {
  margin-bottom: 24px;
}

.comment-section__title {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 8px;
  margin-bottom: 10px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.03em;
  color: var(--n-500);
  border-bottom: 1px solid var(--n-200);
}

.section-hint {
  font-size: 11.5px;
  font-weight: 400;
  color: var(--n-400);
}

.count-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  font-size: 11px;
  font-weight: 500;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: var(--r-full);
}

.comment-empty {
  padding: 14px 16px;
  font-size: 12px;
  color: var(--n-500);
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.comment-empty--readonly {
  margin-top: 12px;
}

.comment {
  display: flex;
  gap: 10px;
  padding: 14px 0;
  border-bottom: 1px solid var(--n-100);
  border-radius: var(--r-sm);
  transition: background-color 0.3s ease;
}

.comment:last-of-type {
  border-bottom: 0;
}

.comment--highlight {
  background-color: var(--brand-50);
}

.comment__avatar {
  flex: none;
  font-size: 12px;
  background: var(--brand-500);
}

.comment__body {
  flex: 1;
  min-width: 0;
}

.comment__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 5px;
}

.comment__author {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.comment__time {
  font-size: 11.5px;
  color: var(--n-400);
}

.comment__edited {
  padding: 0 4px;
  font-size: 11px;
  color: var(--n-400);
  background: var(--n-100);
  border-radius: 3px;
}

.comment__editable {
  height: 19px;
  padding: 0 6px;
  font-size: 11px;
  line-height: 19px;
  color: var(--success-text);
  background: var(--success-bg);
  border: 1px solid var(--success-bd);
  border-radius: var(--r-full);
}

.comment__actions {
  display: flex;
  gap: 2px;
  margin-left: auto;
  opacity: 0;
  transition: opacity 0.12s ease;
}

.comment:hover .comment__actions,
.comment:focus-within .comment__actions {
  opacity: 1;
}

.comment__deleted {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12.5px;
  font-style: italic;
  color: var(--n-400);
}

.comment__content {
  font-size: 13px;
  line-height: 21px;
  color: var(--n-700);
}

.md :deep(*:first-child) {
  margin-top: 0;
}

.md :deep(p) {
  margin: 0 0 6px;
}

.md :deep(p:last-child) {
  margin-bottom: 0;
}

.md :deep(ul),
.md :deep(ol) {
  margin: 0 0 8px;
  padding-left: 20px;
}

.md :deep(ul) {
  list-style: disc;
}

.md :deep(ol) {
  list-style: decimal;
}

.md :deep(code) {
  padding: 0 4px;
  font-size: 12px;
  color: var(--danger-text);
  background: var(--n-100);
  border: 1px solid var(--n-200);
  border-radius: 4px;
}

.md :deep(pre) {
  padding: 10px 12px;
  margin: 0 0 8px;
  overflow-x: auto;
  font-size: 12px;
  line-height: 20px;
  color: #f3ecdd;
  background: #2b251d;
  border-radius: var(--r-md);
}

.md :deep(pre code) {
  padding: 0;
  color: inherit;
  background: none;
  border: 0;
}

.md :deep(blockquote) {
  padding: 6px 12px;
  margin: 0 0 8px;
  color: var(--n-600);
  background: var(--brand-50);
  border-left: 3px solid var(--brand-200);
}

.md :deep(a) {
  text-decoration: underline;
  text-underline-offset: 2px;
}

.comment-edit__foot {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
}

.comment-edit__hint {
  margin-right: auto;
  font-size: 11px;
  color: var(--n-400);
}

.comment-more {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-top: 12px;
}

.comment-more__hint {
  font-size: 11.5px;
  color: var(--n-400);
}

.comment-composer {
  display: flex;
  gap: 10px;
  padding-top: 14px;
}

.comment-composer__box {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  background: var(--n-0);
  border: 1px solid var(--n-300);
  border-radius: var(--r-md);
}

.comment-composer__box:focus-within {
  border-color: var(--focus-border);
  box-shadow: var(--focus-ring);
}

.comment-composer__toolbar {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 4px 6px;
  border-bottom: 1px solid var(--n-100);
}

.comment-composer__toolbar button {
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  font-size: 12px;
  color: var(--n-500);
  background: transparent;
  border: 0;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.comment-composer__toolbar button:hover {
  color: var(--n-800);
  background: var(--n-100);
}

.comment-composer__mark {
  margin-left: auto;
  font-size: 11px;
  color: var(--n-400);
}

.comment-composer__field {
  position: relative;
}

.comment-composer__input {
  display: block;
  width: 100%;
  min-height: 62px;
  padding: 9px 12px;
  font-family: inherit;
  font-size: 13px;
  line-height: 21px;
  color: var(--n-700);
  resize: vertical;
  background: transparent;
  border: 0;
  outline: none;
}

.comment-composer__input:focus,
.comment-composer__input:focus-visible {
  outline: none;
  box-shadow: none;
}

.mention-menu {
  position: absolute;
  left: 8px;
  bottom: 8px;
  z-index: 20;
  width: 260px;
  max-height: 220px;
  overflow-y: auto;
  margin: 0;
  padding: 4px;
  list-style: none;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  box-shadow: var(--sh-lg);
}

.mention-menu__item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.mention-menu__item:hover,
.mention-menu__item.is-active {
  background: var(--brand-50);
}

.mention-menu__name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-size: 12.5px;
  color: var(--n-800);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mention-menu__username {
  flex: none;
  font-family: var(--font-mono);
  font-size: 11px;
  color: var(--n-400);
}

.comment-composer__foot {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 8px;
  background: var(--n-25);
  border-top: 1px solid var(--n-100);
}

.comment-composer__hint {
  margin-left: auto;
  font-size: 11px;
  color: var(--n-400);
}
</style>