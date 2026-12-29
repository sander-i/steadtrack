<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import type { ReleaseMemberResponse } from '@/api/releases'
import CopyableCode from './CopyableCode.vue'
import {
  formatBranchShortName,
  memberStatusText,
  memberStatusTone,
  producerTypeText,
  producerTypeTone,
  shortSha,
} from './releaseFormat'

const props = withDefaults(
  defineProps<{
    projectKey: string
    members: ReadonlyArray<ReleaseMemberResponse>
    canReorder?: boolean
    canEditMembers?: boolean
    canAddMembers?: boolean
    readonly?: boolean
    busy?: boolean
  }>(),
  {
    canReorder: false,
    canEditMembers: false,
    canAddMembers: false,
    readonly: false,
    busy: false,
  },
)

const emit = defineEmits<{
  (e: 'add-members'): void
  (e: 'save-order', workItemIds: string[]): void
  (e: 'sync-member', member: ReleaseMemberResponse): void
  (e: 'remove-member', member: ReleaseMemberResponse): void
}>()

const orderedMembers = computed<ReleaseMemberResponse[]>(() =>
  [...props.members]
    .filter((item) => item.active !== false)
    .sort((left, right) => left.mergeOrder - right.mergeOrder),
)

const reordering = ref(false)
const draftOrderIds = ref<string[]>([])

const displayMembers = computed<ReleaseMemberResponse[]>(() => {
  if (!reordering.value || draftOrderIds.value.length === 0) {
    return orderedMembers.value
  }
  const byWorkItem = new Map(orderedMembers.value.map((m) => [m.workItemId, m]))
  const result: ReleaseMemberResponse[] = []
  for (const id of draftOrderIds.value) {
    const found = byWorkItem.get(id)
    if (found) result.push(found)
  }
  return result
})

const allowReorder = computed(
  () => !props.readonly && props.canReorder && orderedMembers.value.length > 1,
)
const allowRemove = computed(
  () => !props.readonly && props.canEditMembers && orderedMembers.value.length > 1 && !reordering.value,
)
const allowSync = computed(() => !props.readonly && props.canEditMembers && !reordering.value)
const allowAdd = computed(() => !props.readonly && props.canAddMembers && !reordering.value)

function startReorder(): void {
  if (!allowReorder.value || props.busy) {
    return
  }
  draftOrderIds.value = orderedMembers.value.map((item) => item.workItemId)
  reordering.value = true
}

function cancelReorder(): void {
  reordering.value = false
  draftOrderIds.value = []
}

function moveDraft(index: number, direction: 'up' | 'down'): void {
  const targetIndex = direction === 'up' ? index - 1 : index + 1
  if (targetIndex < 0 || targetIndex >= draftOrderIds.value.length) {
    return
  }
  const next = [...draftOrderIds.value]
  const current = next[index]
  const target = next[targetIndex]
  if (!current || !target) return
  next[index] = target
  next[targetIndex] = current
  draftOrderIds.value = next
}

const isOrderChanged = computed(() => {
  if (!reordering.value) return false
  const original = orderedMembers.value.map((item) => item.workItemId)
  if (original.length !== draftOrderIds.value.length) return false
  return original.some((id, idx) => id !== draftOrderIds.value[idx])
})

function saveReorder(): void {
  if (!isOrderChanged.value || props.busy) {
    cancelReorder()
    return
  }
  const finalIds = [...draftOrderIds.value]
  reordering.value = false
  draftOrderIds.value = []
  emit('save-order', finalIds)
}

watch(
  () => [props.readonly, props.members.map((m) => `${m.workItemId}:${m.mergeOrder}`).join('|')] as const,
  () => {
    if (reordering.value) {
      cancelReorder()
    }
  },
)

function isUsingResolvedSha(member: ReleaseMemberResponse): boolean {
  return Boolean(
    member.effectiveSha &&
      member.sourceSha &&
      member.effectiveSha.toLowerCase() !== member.sourceSha.toLowerCase(),
  )
}
</script>

<template>
  <section class="members-card" data-test="release-members-section">
    <header class="members-card__head">
      <div>
        <h2 class="members-card__title">有序集成成员清单（{{ orderedMembers.length }}）</h2>
        <p class="members-card__sub">
          严格扁平工作项列表（严禁集合嵌套）；按 mergeOrder 顺序合并，冲突解决仅回填 effectiveSha，永不覆盖源分支。
        </p>
      </div>
      <div class="members-card__head-actions">
        <el-button
          v-if="allowAdd"
          size="small"
          type="primary"
          plain
          :disabled="busy"
          data-test="members-add-btn"
          @click="emit('add-members')"
        >
          + 添加候选成员
        </el-button>
        <el-button
          v-if="allowReorder && !reordering"
          size="small"
          :disabled="busy"
          data-test="members-reorder-toggle"
          @click="startReorder"
        >
          调整顺序
        </el-button>
        <template v-if="reordering">
          <el-button
            size="small"
            :disabled="busy"
            data-test="members-reorder-cancel"
            @click="cancelReorder"
          >
            取消
          </el-button>
          <el-button
            size="small"
            type="primary"
            :disabled="busy || !isOrderChanged"
            data-test="members-reorder-save"
            @click="saveReorder"
          >
            保存顺序并生成新版本
          </el-button>
        </template>
      </div>
    </header>

    <el-empty
      v-if="orderedMembers.length === 0"
      description="当前清单版本暂无活跃成员"
      data-test="release-members-empty"
    />

    <div v-else class="members-table-wrap">
      <div class="table-scroll-hint">表格较宽，支持左右滑动查看</div>
      <table class="members-table" data-test="release-members-table">
        <colgroup>
          <col :style="{ width: reordering ? '140px' : '84px' }" />
          <col style="width: 200px" />
          <col style="width: 88px" />
          <col style="width: 240px" />
          <col style="width: 170px" />
          <col style="width: 220px" />
          <col style="width: 132px" />
        </colgroup>
        <thead>
          <tr>
            <th class="sticky-col">合并顺序</th>
            <th>工作项</th>
            <th>生产者</th>
            <th>源分支 &amp; sourceSha</th>
            <th>当前采用 effectiveSha</th>
            <th>成员状态与依赖</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="(member, index) in displayMembers"
            :key="member.id"
            class="member-row"
            :class="{
              'is-source-updated': member.sourceUpdated || member.memberStatus === 'SOURCE_UPDATED',
              'is-invalidated': member.memberStatus === 'INVALIDATED',
              'is-conflict': member.memberStatus === 'CONFLICT',
            }"
            data-test="release-member-row"
            :data-item-key="member.itemKey"
            :data-member-status="member.memberStatus"
          >
            <td class="sticky-col">
              <div class="member-order">
                <span class="member-order__num" data-test="member-merge-order">
                  #{{ reordering ? index + 1 : member.mergeOrder }}
                </span>
                <div v-if="reordering" class="member-order__btns">
                  <el-button
                    size="small"
                    text
                    :disabled="busy || index === 0"
                    :aria-label="`上移 ${member.itemKey}`"
                    data-test="member-move-up"
                    @click="moveDraft(index, 'up')"
                  >
                    上移
                  </el-button>
                  <el-button
                    size="small"
                    text
                    :disabled="busy || index === displayMembers.length - 1"
                    :aria-label="`下移 ${member.itemKey}`"
                    data-test="member-move-down"
                    @click="moveDraft(index, 'down')"
                  >
                    下移
                  </el-button>
                </div>
              </div>
            </td>

            <td>
              <div class="member-item">
                <RouterLink
                  class="member-item__link"
                  :to="{
                    name: 'project-item-detail',
                    params: { projectKey, itemKey: member.itemKey },
                  }"
                  data-test="member-item-link"
                >
                  {{ member.itemKey }}
                </RouterLink>
                <span class="member-item__title" :title="member.itemTitle || ''">
                  {{ member.itemTitle || '—' }}
                </span>
              </div>
            </td>

            <td class="cell-nowrap">
              <el-tag size="small" :type="producerTypeTone(member.producerType)">
                {{ producerTypeText(member.producerType) }}
              </el-tag>
            </td>

            <td>
              <div class="member-sha-cell">
                <CopyableCode
                  :text="formatBranchShortName(member.sourceBranch)"
                  :copy-value="member.sourceBranch"
                  :title="member.sourceBranch"
                  truncate
                />
                <span class="sha-pair">
                  <CopyableCode
                    :text="shortSha(member.sourceSha)"
                    :copy-value="member.sourceSha"
                    :title="member.sourceSha"
                    code-data-test="member-source-sha"
                  />
                  <span
                    v-if="member.latestSourceSha && member.sourceUpdated"
                    class="sha-latest"
                    :title="member.latestSourceSha"
                  >
                    → 最新 {{ shortSha(member.latestSourceSha) }}
                  </span>
                </span>
              </div>
            </td>

            <td>
              <div class="member-sha-cell">
                <CopyableCode
                  :text="shortSha(member.effectiveSha)"
                  :copy-value="member.effectiveSha"
                  :title="member.effectiveSha"
                  :code-class="isUsingResolvedSha(member) ? 'is-resolved-sha' : ''"
                  code-data-test="member-effective-sha"
                />
                <span v-if="isUsingResolvedSha(member)" class="member-sha-hint cell-nowrap">
                  已采用 {{ member.resolutionKey || '解决提交' }}
                </span>
                <span v-else class="member-sha-hint cell-nowrap">与 sourceSha 一致</span>
              </div>
            </td>

            <td>
              <div class="member-status-cell">
                <el-tag
                  size="small"
                  :type="memberStatusTone(member.memberStatus)"
                  data-test="member-status-tag"
                >
                  {{ memberStatusText(member.memberStatus) }}
                </el-tag>
                <div
                  v-if="member.memberStatus === 'INVALIDATED'"
                  class="member-alert-text member-alert-text--danger"
                  data-test="member-invalidated-hint"
                >
                  前序成员变更或基线变化导致冲突解决依赖失效，已重置回干净 sourceSha，请重新预检
                </div>
                <div
                  v-else-if="member.sourceUpdated || member.memberStatus === 'SOURCE_UPDATED'"
                  class="member-alert-text member-alert-text--warn"
                  data-test="member-source-updated-hint"
                >
                  源分支检测到新提交，当前仍锁定旧提交，需显式同步后生成新版本
                </div>
                <div
                  v-if="member.conflictFiles && member.conflictFiles.length > 0"
                  class="member-conflict-files"
                  data-test="member-conflict-files"
                >
                  冲突文件：
                  <code v-for="file in member.conflictFiles" :key="file">{{ file }}</code>
                </div>
              </div>
            </td>

            <td>
              <div class="member-actions">
                <el-button
                  v-if="(member.sourceUpdated || member.memberStatus === 'SOURCE_UPDATED') && allowSync"
                  size="small"
                  type="warning"
                  plain
                  :disabled="busy"
                  data-test="member-sync-btn"
                  @click="emit('sync-member', member)"
                >
                  同步最新提交
                </el-button>
                <el-button
                  v-if="allowRemove"
                  size="small"
                  type="danger"
                  plain
                  :disabled="busy"
                  data-test="member-remove-btn"
                  @click="emit('remove-member', member)"
                >
                  剔除成员
                </el-button>
                <span
                  v-if="
                    !(
                      ((member.sourceUpdated || member.memberStatus === 'SOURCE_UPDATED') &&
                        allowSync) ||
                      allowRemove
                    )
                  "
                  class="member-actions__none"
                >
                  —
                </span>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.members-card {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  box-shadow: var(--v3-sh-1);
  overflow: hidden;
}

.members-card__head {
  padding: 14px 18px;
  border-bottom: 1px solid var(--v3-line);
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.members-card__head-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.members-card__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--v3-ink, #1f1b16);
}

.members-card__sub {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.members-table-wrap {
  overflow-x: auto;
}

.members-table {
  width: 100%;
  min-width: 1020px;
  table-layout: fixed;
  border-collapse: collapse;
  font-size: 13px;
}

.table-scroll-hint {
  display: none;
  padding: 6px 12px;
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
  background: var(--v3-surface-2, #faf9f6);
  border-bottom: 1px solid var(--v3-line);
}

.cell-nowrap {
  white-space: nowrap;
}

.members-table th {
  text-align: left;
  padding: 10px 14px;
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink-3, #69635a);
  background: var(--v3-surface-2, #faf9f6);
  border-bottom: 1px solid var(--v3-line);
  white-space: nowrap;
}

.members-table td {
  padding: 12px 14px;
  border-bottom: 1px solid var(--v3-line);
  vertical-align: top;
}

.member-row:last-child td {
  border-bottom: none;
}

.member-row.is-source-updated {
  background: var(--warning-bg);
}

.member-row.is-invalidated,
.member-row.is-conflict {
  background: var(--danger-bg);
}

.member-order {
  display: flex;
  align-items: center;
  gap: 6px;
}

.member-order__num {
  font-family: var(--font-mono, monospace);
  font-weight: 700;
  color: var(--v3-ink, #1f1b16);
}

.member-order__btns {
  display: inline-flex;
  gap: 2px;
}

.member-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 160px;
}

.member-item__link {
  font-weight: 600;
  color: var(--v3-brand-ink, #4536b8);
  text-decoration: none;
}

.member-item__link:hover {
  text-decoration: underline;
}

.member-item__title {
  color: var(--v3-ink, #1f1b16);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.member-sha-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.member-sha-cell code,
.member-conflict-files code {
  display: inline-block;
  width: fit-content;
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
}

.member-sha-cell code.is-resolved-sha {
  background: var(--v3-brand-soft, #efecff);
  color: var(--v3-brand-ink, #4536b8);
  font-weight: 600;
}

.sha-pair {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.sha-latest {
  font-size: 12px;
  color: var(--v3-warn, #955402);
  font-family: var(--font-mono, monospace);
}

.member-sha-hint {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.member-status-cell {
  display: flex;
  flex-direction: column;
  gap: 6px;
  align-items: flex-start;
  min-width: 200px;
}

.member-alert-text {
  font-size: 12px;
  line-height: 18px;
}

.member-alert-text--danger {
  color: var(--v3-err, #b83521);
}

.member-alert-text--warn {
  color: var(--v3-warn, #955402);
}

.member-conflict-files {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  font-size: 12px;
  color: var(--v3-ink-2, #544e44);
}

.member-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.member-actions__none {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

@media (max-width: 768px) {
  .table-scroll-hint {
    display: block;
  }

  .members-table .sticky-col {
    position: sticky;
    left: 0;
    z-index: 1;
    background: var(--v3-surface);
  }

  .members-table th.sticky-col {
    background: var(--v3-surface-2);
  }

  .member-row.is-source-updated .sticky-col {
    background: var(--warning-bg);
  }

  .member-row.is-invalidated .sticky-col,
  .member-row.is-conflict .sticky-col {
    background: var(--danger-bg);
  }
}
</style>
