<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { buildItemDetailBackQuery } from '@/composables/useItemFilter'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import { listStates } from '@/api/projects'
import { qk } from '@/api/queryKeys'
import { invalidateItemSurfaces } from '@/api/invalidation'
import { aiKeys } from '@/features/ai/aiQueryKeys'
import {
  fetchWorkItem,
  listComments,
  patchWorkItem,
  type WorkItemResponse,
} from '@/api/workitems'
import ItemPriorityTag from '@/features/workitem/components/ItemPriorityTag.vue'
import ItemLinkedIterations from '@/features/workitem/components/ItemLinkedIterations.vue'
import ItemSeverityTag from '@/features/workitem/components/ItemSeverityTag.vue'
import ItemStateTag from '@/features/workitem/components/ItemStateTag.vue'
import ItemTypeTag from '@/features/workitem/components/ItemTypeTag.vue'
import {
  formatDateOnly,
  formatEstimateHours,
  isItemOverdue,
  overdueDays,
  STATE_CATEGORY_META,
} from '@/features/workitem/itemFormat'
import { renderMarkdown } from '@/features/workitem/markdown'
import { formatRelativeTime } from '@/features/notification/notificationFormat'

/**
 * 右侧快速预览抽屉（M6 / 设计 §7.6）。
 *
 * <p>由全局布局挂载，URL `?peek=PAY-118` 是唯一开关。打开时保留列表 /
 * 看板的滚动位置；Esc 或遮罩关闭；可改状态、展开整页详情。</p>
 */
const route = useRoute()
const router = useRouter()
const queryClient = useQueryClient()

const itemKey = computed(() => {
  const value = route.query.peek
  return typeof value === 'string' ? value : ''
})
const open = computed(() => Boolean(itemKey.value))

const itemQuery = useQuery({
  queryKey: computed(() => qk.item(itemKey.value)),
  queryFn: () => fetchWorkItem(itemKey.value),
  enabled: open,
})

const item = computed<WorkItemResponse | null>(() => itemQuery.data.value ?? null)
const projectKey = computed(() => item.value?.projectKey ?? '')
const overdue = computed(() => isItemOverdue(item.value))
const lateDays = computed(() => overdueDays(item.value))
const descriptionHtml = computed(() => renderMarkdown(item.value?.description))

const statesQuery = useQuery({
  queryKey: computed(() => qk.states(projectKey.value)),
  queryFn: () => listStates(projectKey.value),
  enabled: computed(() => open.value && Boolean(projectKey.value)),
})
const states = computed(() => statesQuery.data.value ?? [])
const selectableStates = computed(() => states.value.filter((state) => state.active !== false))

const commentsQuery = useQuery({
  queryKey: computed(() => qk.comments(itemKey.value, { page: 1, size: 3 })),
  queryFn: () => listComments(itemKey.value, { page: 1, size: 3 }),
  enabled: open,
})
const recentComments = computed(() =>
  [...(commentsQuery.data.value?.list ?? [])].reverse(),
)

const patchMutation = useMutation({
  mutationFn: (stateId: string) =>
    patchWorkItem(itemKey.value, { stateId }, item.value?.version ?? '0'),
  onSuccess: (updated) => {
    queryClient.setQueryData(qk.item(itemKey.value), updated)
    invalidateItemSurfaces(queryClient, projectKey.value, {
      itemKey: itemKey.value,
      events: true,
    })
    if (updated.type === 'BUG') {
      void queryClient.invalidateQueries({ queryKey: ['ai', 'all-jobs'] })
      void queryClient.invalidateQueries({ queryKey: aiKeys.workItemLinkedAiJobs(itemKey.value) })
    }
    ElMessage.success('状态已更新')
  },
  onError: (error: unknown) => {
    const status = (error as { status?: number } | undefined)?.status
    if (status === 409) {
      ElMessage.error('该工作项已被他人修改，已刷新为最新版本')
      void itemQuery.refetch()
      return
    }
    ElMessage.error('状态更新失败，请稍后重试')
  },
})

function onStateChange(stateId: string): void {
  if (!item.value || stateId === item.value.stateId) {
    return
  }
  patchMutation.mutate(stateId)
}

function close(): void {
  if (!open.value) {
    return
  }
  const query = { ...route.query }
  delete query.peek
  void router.replace({ query })
}

function expand(): void {
  const key = item.value?.itemKey
  if (!key) {
    return
  }
  void router.push({
    name: 'project-item-detail',
    params: { projectKey: projectKey.value, itemKey: key },
    query: buildItemDetailBackQuery(route.fullPath),
  })
}

function onGlobalKeydown(event: KeyboardEvent): void {
  if (event.key === 'Escape' && open.value) {
    close()
  }
}

onMounted(() => {
  document.addEventListener('keydown', onGlobalKeydown)
})
onBeforeUnmount(() => {
  document.removeEventListener('keydown', onGlobalKeydown)
})
</script>

<template>
  <Teleport to="body">
    <div v-if="open" class="peek-root">
      <div class="peek-overlay" aria-hidden="true" @click="close" />
      <aside class="peek" role="dialog" aria-modal="true" aria-label="工作项快速预览">
        <div class="peek__head">
          <div class="peek__crumbs">
            <span class="peek__project">{{ item?.projectName ?? item?.projectKey ?? '工作项' }}</span>
            <span class="peek__sep">/</span>
            <span class="peek__key">{{ itemKey }}</span>
          </div>
          <button class="peek__close" type="button" aria-label="关闭预览" @click="close">
            <span class="i-carbon-close text-[15px]" />
          </button>
        </div>

        <div v-if="itemQuery.isPending.value" class="peek__body">
          <el-skeleton :rows="7" animated />
        </div>

        <div v-else-if="itemQuery.isError.value || !item" class="peek__body">
          <el-alert
            type="error"
            show-icon
            :closable="false"
            title="工作项加载失败"
            description="可能已被删除，或你没有访问权限。"
          />
        </div>

        <template v-else>
          <div class="peek__body">
            <div class="peek__meta">
              <ItemTypeTag :type="item.type" />
              <ItemStateTag :name="item.stateName" :category="item.stateCategory" />
              <ItemPriorityTag :value="item.priority" />
              <ItemSeverityTag v-if="item.type === 'BUG'" :value="item.severity" />
              <span v-if="overdue" class="peek__overdue">
                <span class="i-carbon-warning-filled text-[11px]" />
                逾期 {{ lateDays }} 天
              </span>
            </div>

            <h2 class="peek__title">{{ item.title }}</h2>

            <div class="peek__props">
              <div class="peek-prop">
                <span class="peek-prop__k">状态</span>
                <el-select
                  :model-value="item.stateId"
                  size="small"
                  filterable
                  no-match-text="无匹配项"
                  :loading="patchMutation.isPending.value"
                  :disabled="patchMutation.isPending.value || selectableStates.length === 0"
                  @change="onStateChange"
                >
                  <el-option
                    v-for="state in selectableStates"
                    :key="state.id"
                    :label="state.name"
                    :value="state.id"
                  >
                    <span class="peek-state">
                      <span class="peek-state__dot" :class="`is-${state.category}`" />
                      {{ state.name }}
                      <span class="peek-state__cat">
                        {{ STATE_CATEGORY_META[state.category].label }}
                      </span>
                    </span>
                  </el-option>
                </el-select>
              </div>
              <div class="peek-prop">
                <span class="peek-prop__k">负责人</span>
                <span class="peek-prop__v">{{ item.assigneeName ?? '未指派' }}</span>
              </div>
              <div class="peek-prop">
                <span class="peek-prop__k">截止</span>
                <span class="peek-prop__v" :class="{ 'is-overdue': overdue }">
                  {{ formatDateOnly(item.dueDate) }}
                </span>
              </div>
              <div class="peek-prop">
                <span class="peek-prop__k">迭代</span>
                <span class="peek-prop__v">{{ item.iterationName ?? '未归属迭代' }}</span>
              </div>
              <div class="peek-prop">
                <span class="peek-prop__k">预估</span>
                <span class="peek-prop__v">{{ formatEstimateHours(item.estimateHours) }}</span>
              </div>
              <div class="peek-prop">
                <span class="peek-prop__k">子项</span>
                <span class="peek-prop__v">
                  {{ item.childTotal > 0 ? `${item.childDone}/${item.childTotal} 已完成` : '无' }}
                </span>
              </div>
            </div>

            <section class="peek__section">
              <ItemLinkedIterations
                :item-key="item.itemKey"
                :project-key="projectKey"
                compact
              />
            </section>

            <section class="peek__section">
              <div class="peek__section-title">描述</div>
              <!-- eslint-disable-next-line vue/no-v-html -- renderMarkdown 已过 DOMPurify -->
              <div v-if="item.description" class="peek__desc md" v-html="descriptionHtml" />
              <div v-else class="peek__empty">暂无描述</div>
            </section>

            <section class="peek__section">
              <div class="peek__section-title">
                最近评论
                <span class="peek__section-hint">{{ item.commentCount }} 条</span>
              </div>
              <div v-if="recentComments.length === 0" class="peek__empty">还没有评论</div>
              <ul v-else class="peek-comments">
                <li v-for="comment in recentComments" :key="comment.id" class="peek-comment">
                  <el-avatar :size="22" :src="comment.authorAvatarUrl || undefined">
                    {{ comment.authorName.slice(0, 1) }}
                  </el-avatar>
                  <div class="peek-comment__main">
                    <div class="peek-comment__head">
                      <b>{{ comment.authorName }}</b>
                      <span>{{ formatRelativeTime(comment.createdAt) }}</span>
                    </div>
                    <p class="peek-comment__body">{{ comment.body }}</p>
                  </div>
                </li>
              </ul>
            </section>
          </div>

          <div class="peek__foot">
            <span class="peek__foot-hint">修改即保存 · Esc 关闭</span>
            <div class="peek__foot-actions">
              <el-button @click="close">关闭</el-button>
              <el-button type="primary" @click="expand">展开全页</el-button>
            </div>
          </div>
        </template>
      </aside>
    </div>
  </Teleport>
</template>

<style scoped>
.peek-root {
  position: fixed;
  inset: 0;
  z-index: 1200;
}

.peek-overlay {
  position: absolute;
  inset: 0;
  background: rgba(43, 37, 29, 0.22);
}

.peek {
  position: absolute;
  top: 14px;
  right: 14px;
  bottom: 14px;
  width: min(520px, calc(100vw - 28px));
  display: flex;
  flex-direction: column;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: 18px;
  box-shadow: var(--sh-pop);
  overflow: hidden;
}

.peek__head {
  flex: none;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 14px 10px 18px;
  border-bottom: 1px solid var(--n-100);
}

.peek__crumbs {
  min-width: 0;
  flex: 1;
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12px;
  color: var(--n-500);
}

.peek__project {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.peek__sep {
  color: var(--n-300);
}

.peek__key {
  font-family: var(--font-mono);
  color: var(--n-600);
  white-space: nowrap;
}

.peek__close {
  flex: none;
  display: grid;
  place-items: center;
  width: 28px;
  height: 28px;
  color: var(--n-500);
  background: transparent;
  border: 0;
  border-radius: var(--r-sm);
  cursor: pointer;
}

.peek__close:hover {
  color: var(--n-900);
  background: var(--n-100);
}

.peek__body {
  flex: 1;
  min-height: 0;
  padding: 16px 18px 22px;
  overflow-y: auto;
}

.peek__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
}

.peek__overdue {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 21px;
  padding: 0 7px;
  font-size: 11px;
  font-weight: 500;
  color: var(--danger-text);
  background: var(--danger-bg);
  border: 1px solid var(--danger-bd);
  border-radius: var(--r-full);
}

.peek__title {
  margin: 10px 0 12px;
  font-size: 20px;
  line-height: 1.35;
  font-weight: 600;
  letter-spacing: -0.01em;
  color: var(--n-900);
}

.peek__props {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 2px 16px;
  padding: 10px 12px;
  border: 1px solid var(--n-100);
  border-radius: var(--r-md);
  background: var(--n-25);
}

.peek-prop {
  display: grid;
  grid-template-columns: 52px minmax(0, 1fr);
  align-items: center;
  gap: 6px;
  min-height: 32px;
}

.peek-prop__k {
  font-size: 11.5px;
  color: var(--n-500);
}

.peek-prop__v {
  display: flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  overflow: hidden;
  font-size: 12.5px;
  color: var(--n-800);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.peek-prop__v.is-overdue {
  font-weight: 500;
  color: var(--danger-text);
}

.peek-prop :deep(.el-select) {
  width: 100%;
}

.peek-state {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.peek-state__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
}

.peek-state__dot.is-todo {
  background: var(--cat-todo-dot);
}

.peek-state__dot.is-doing {
  background: var(--cat-doing-dot);
}

.peek-state__dot.is-done {
  background: var(--cat-done-dot);
}

.peek-state__dot.is-canceled {
  background: transparent;
  border: 1px solid var(--n-400);
}

.peek-state__cat {
  margin-left: 4px;
  font-size: 11px;
  color: var(--n-400);
}

.peek__section {
  margin-top: 18px;
}

.peek__section-title {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--n-600);
}

.peek__section-hint {
  font-weight: 400;
  color: var(--n-400);
}

.peek__empty {
  padding: 12px 14px;
  font-size: 12px;
  color: var(--n-500);
  background: var(--n-25);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-md);
}

.peek__desc {
  font-size: 13px;
  line-height: 21px;
  color: var(--n-700);
}

.md :deep(p) {
  margin: 0 0 8px;
}

.md :deep(code) {
  padding: 0 4px;
  font-size: 12px;
  color: var(--danger-text);
  background: var(--n-100);
  border-radius: 4px;
}

.peek-comments {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.peek-comment {
  display: flex;
  gap: 8px;
}

.peek-comment__main {
  min-width: 0;
  flex: 1;
}

.peek-comment__head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  font-size: 11.5px;
  color: var(--n-400);
}

.peek-comment__head b {
  font-size: 12px;
  font-weight: 600;
  color: var(--n-700);
}

.peek-comment__body {
  display: -webkit-box;
  margin: 2px 0 0;
  overflow: hidden;
  font-size: 12.5px;
  line-height: 19px;
  color: var(--n-600);
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 3;
}

.peek__foot {
  flex: none;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 16px;
  border-top: 1px solid var(--n-100);
  background: var(--n-25);
}

.peek__foot-hint {
  font-size: 11px;
  color: var(--n-400);
}

.peek__foot-actions {
  margin-left: auto;
  display: flex;
  gap: 8px;
}
</style>
