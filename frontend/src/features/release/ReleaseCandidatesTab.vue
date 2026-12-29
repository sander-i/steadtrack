<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import type { DeliveryCandidateResponse, ProducerType } from '@/api/releases'
import {
  candidateStatusText,
  formatBranchShortName,
  formatReleaseDateTime,
  producerTypeText,
  producerTypeTone,
  shortSha,
} from './releaseFormat'

const props = withDefaults(
  defineProps<{
    projectKey: string
    candidates: ReadonlyArray<DeliveryCandidateResponse>
    initialKeyword?: string
    loading?: boolean
    errorMessage?: string
    canManage?: boolean
    hasJoinableRelease?: boolean
  }>(),
  {
    initialKeyword: '',
    loading: false,
    errorMessage: '',
    canManage: false,
    hasJoinableRelease: false,
  },
)

const emit = defineEmits<{
  (e: 'create-release', selected: DeliveryCandidateResponse[]): void
  (e: 'join-release', selected: DeliveryCandidateResponse[]): void
  (e: 'open-manual-register'): void
  (e: 'open-release', releaseId: string): void
  (e: 'refresh'): void
}>()

const producerFilter = ref<ProducerType | ''>('')
const statusFilter = ref<'AVAILABLE' | 'ALL'>('AVAILABLE')
const keyword = ref(props.initialKeyword)
const selectedIds = ref<string[]>([])

watch(
  () => props.initialKeyword,
  (next) => {
    if (next && next.trim()) {
      keyword.value = next.trim()
    }
  },
)

const filteredCandidates = computed<DeliveryCandidateResponse[]>(() => {
  const q = keyword.value.trim().toLowerCase()
  return props.candidates.filter((item) => {
    if (statusFilter.value === 'AVAILABLE' && item.status !== 'AVAILABLE') {
      return false
    }
    if (producerFilter.value && item.producerType !== producerFilter.value) {
      return false
    }
    if (!q) {
      return true
    }
    const haystack = [
      item.itemKey,
      item.itemTitle ?? '',
      item.sourceBranch,
      item.sourceSha,
    ]
      .join(' ')
      .toLowerCase()
    return haystack.includes(q)
  })
})

const selectableCandidates = computed<DeliveryCandidateResponse[]>(() =>
  filteredCandidates.value.filter(
    (item) => item.status === 'AVAILABLE' && !item.activeJointIterationId,
  ),
)

const selectedCandidates = computed<DeliveryCandidateResponse[]>(() => {
  const idSet = new Set(selectedIds.value)
  return props.candidates.filter(
    (item) => idSet.has(item.id) && item.status === 'AVAILABLE' && !item.activeJointIterationId,
  )
})

const allSelectableChecked = computed(() => {
  if (selectableCandidates.value.length === 0) {
    return false
  }
  const selectedSet = new Set(selectedIds.value)
  return selectableCandidates.value.every((item) => selectedSet.has(item.id))
})

const someSelectableChecked = computed(() => {
  if (selectableCandidates.value.length === 0) {
    return false
  }
  const selectedSet = new Set(selectedIds.value)
  return selectableCandidates.value.some((item) => selectedSet.has(item.id))
})

watch(
  () => props.candidates,
  (list) => {
    const validIds = new Set(
      list
        .filter((item) => item.status === 'AVAILABLE' && !item.activeJointIterationId)
        .map((item) => item.id),
    )
    selectedIds.value = selectedIds.value.filter((id) => validIds.has(id))
  },
)

function isSelectable(item: DeliveryCandidateResponse): boolean {
  return item.status === 'AVAILABLE' && !item.activeJointIterationId
}

function toggleOne(item: DeliveryCandidateResponse, checked: boolean): void {
  if (!isSelectable(item)) {
    return
  }
  if (checked) {
    if (!selectedIds.value.includes(item.id)) {
      selectedIds.value = [...selectedIds.value, item.id]
    }
  } else {
    selectedIds.value = selectedIds.value.filter((id) => id !== item.id)
  }
}

function toggleAll(checked: boolean): void {
  if (!checked) {
    selectedIds.value = []
    return
  }
  selectedIds.value = selectableCandidates.value.map((item) => item.id)
}

function acceptanceSummary(item: DeliveryCandidateResponse): string {
  const count = item.acceptanceTestCommands?.length ?? 0
  if (count > 0) {
    return `${count} 条验收命令`
  }
  if (item.acceptanceTestsRef) {
    return '已关联验收用例'
  }
  return '已验收就绪'
}

function candidateRowStatusTone(status: string): 'success' | 'primary' | 'info' {
  if (status === 'AVAILABLE') return 'success'
  if (status === 'IN_RELEASE') return 'primary'
  return 'info'
}
</script>

<template>
  <section class="candidates-tab" data-test="release-candidates-tab">
    <div class="candidates-toolbar">
      <div class="candidates-toolbar__filters">
        <div class="filter-field">
          <span class="filter-field__label">交付来源</span>
          <el-select
            v-model="producerFilter"
            class="filter-select"
            size="small"
            clearable
            value-on-clear=""
            placeholder="全部来源"
            data-test="candidates-producer-filter"
          >
            <el-option label="AI 交付" value="AI" />
            <el-option label="人工分支" value="HUMAN" />
          </el-select>
        </div>

        <div class="filter-field">
          <span class="filter-field__label">候选状态</span>
          <el-select
            v-model="statusFilter"
            class="filter-select"
            size="small"
            placeholder="候选状态"
            data-test="candidates-status-filter"
          >
            <el-option label="仅待集成" value="AVAILABLE" />
            <el-option label="全部记录" value="ALL" />
          </el-select>
        </div>

        <el-input
          v-model="keyword"
          class="filter-search"
          size="small"
          clearable
          placeholder="搜索工作项编号、标题、分支或 SHA"
          data-test="candidates-keyword-input"
        />
      </div>

      <div class="candidates-toolbar__actions">
        <el-button
          size="small"
          data-test="candidates-manual-register-btn"
          @click="emit('open-manual-register')"
        >
          登记人工分支
        </el-button>
        <el-button
          v-if="canManage"
          size="small"
          :disabled="selectedCandidates.length === 0 || !hasJoinableRelease"
          data-test="candidates-join-release-btn"
          @click="emit('join-release', selectedCandidates)"
        >
          加入已有草稿集（{{ selectedCandidates.length }}）
        </el-button>
        <el-button
          v-if="canManage"
          size="small"
          type="primary"
          :disabled="selectedCandidates.length === 0"
          data-test="candidates-create-release-btn"
          @click="emit('create-release', selectedCandidates)"
        >
          创建联合迭代集（{{ selectedCandidates.length }}）
        </el-button>
      </div>
    </div>

    <el-alert
      v-if="errorMessage"
      type="error"
      show-icon
      :closable="false"
      :title="errorMessage"
      data-test="candidates-error"
    >
      <template #default>
        <el-button size="small" @click="emit('refresh')">重新加载</el-button>
      </template>
    </el-alert>

    <div v-else-if="loading && candidates.length === 0" class="candidates-skeleton" data-test="candidates-loading">
      <el-skeleton :rows="4" animated />
    </div>

    <el-empty
      v-else-if="filteredCandidates.length === 0"
      description="暂无待集成的交付单元（AI 验收通过或登记人工分支后将自动进入候选池）"
      data-test="candidates-empty"
    >
      <el-button type="primary" plain @click="emit('open-manual-register')">
        登记人工分支交付单元
      </el-button>
    </el-empty>

    <div v-else class="candidates-table-wrap">
      <div class="table-scroll-hint">表格较宽，支持左右滑动查看</div>
      <table class="candidates-table" data-test="candidates-table">
        <colgroup>
          <col v-if="canManage" style="width: 44px" />
          <col style="width: 220px" />
          <col style="width: 88px" />
          <col style="width: 240px" />
          <col style="width: 140px" />
          <col style="width: 132px" />
          <col style="width: 148px" />
          <col v-if="canManage" style="width: 96px" />
        </colgroup>
        <thead>
          <tr>
            <th v-if="canManage" class="col-check">
              <el-checkbox
                :model-value="allSelectableChecked"
                :indeterminate="someSelectableChecked && !allSelectableChecked"
                :disabled="selectableCandidates.length === 0"
                aria-label="全选待集成交付单元"
                data-test="candidates-select-all"
                @update:model-value="toggleAll(Boolean($event))"
              />
            </th>
            <th>工作项</th>
            <th>生产者</th>
            <th>源分支与锚点 SHA</th>
            <th>验收与变更规模</th>
            <th>状态 / 所属集</th>
            <th>更新时间</th>
            <th v-if="canManage">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="item in filteredCandidates"
            :key="item.id"
            class="candidate-row"
            :class="{ 'is-selected': selectedIds.includes(item.id) }"
            data-test="candidate-row"
            :data-item-key="item.itemKey"
            :data-producer="item.producerType"
          >
            <td v-if="canManage" class="col-check">
              <el-checkbox
                :model-value="selectedIds.includes(item.id)"
                :disabled="!isSelectable(item)"
                :aria-label="`选择 ${item.itemKey}`"
                data-test="candidate-checkbox"
                :data-item-key="item.itemKey"
                @update:model-value="toggleOne(item, Boolean($event))"
              />
            </td>
            <td>
              <div class="candidate-item">
                <RouterLink
                  class="candidate-item__link"
                  :to="{
                    name: 'project-item-detail',
                    params: { projectKey, itemKey: item.itemKey },
                  }"
                  data-test="candidate-item-link"
                >
                  {{ item.itemKey }}
                </RouterLink>
                <span class="candidate-item__title" :title="item.itemTitle || ''">
                  {{ item.itemTitle || '—' }}
                </span>
              </div>
            </td>
            <td class="cell-nowrap">
              <el-tag size="small" :type="producerTypeTone(item.producerType)">
                {{ producerTypeText(item.producerType) }}
              </el-tag>
            </td>
            <td>
              <div class="candidate-branch">
                <code
                  class="candidate-branch__name"
                  :title="formatBranchShortName(item.sourceBranch)"
                >
                  {{ formatBranchShortName(item.sourceBranch) }}
                </code>
                <span class="candidate-branch__sha" :title="item.sourceSha">
                  {{ shortSha(item.sourceSha) }}
                </span>
                <el-tag v-if="item.sourceUpdated" size="small" type="warning">源分支有新提交</el-tag>
              </div>
            </td>
            <td>
              <div class="candidate-verify">
                <span class="cell-nowrap">{{ acceptanceSummary(item) }}</span>
                <span class="candidate-verify__files cell-nowrap" data-test="candidate-files-count">
                  变更 {{ item.changedFiles?.length ?? 0 }} 个文件
                </span>
              </div>
            </td>
            <td class="cell-nowrap">
              <div class="candidate-status">
                <el-tag size="small" :type="candidateRowStatusTone(item.status)">
                  {{ candidateStatusText(item.status) }}
                </el-tag>
                <el-button
                  v-if="item.activeJointIterationId"
                  link
                  type="primary"
                  size="small"
                  data-test="candidate-active-ji-link"
                  @click="emit('open-release', item.activeJointIterationId)"
                >
                  查看所属发布集
                </el-button>
              </div>
            </td>
            <td class="candidate-time">{{ formatReleaseDateTime(item.updatedAt) }}</td>
            <td v-if="canManage" class="cell-nowrap">
              <el-button
                v-if="isSelectable(item)"
                size="small"
                type="primary"
                link
                data-test="candidate-quick-create-btn"
                @click="emit('create-release', [item])"
              >
                单独发布
              </el-button>
              <span v-else class="muted">—</span>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.candidates-tab {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.candidates-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.candidates-toolbar__filters,
.candidates-toolbar__actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.filter-field {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.filter-field__label {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
}

.filter-select {
  width: 126px;
}

.filter-search {
  width: 240px;
}

.candidates-skeleton {
  padding: 16px;
  border-radius: var(--v3-r-card, 16px);
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line);
}

.candidates-table-wrap {
  background: var(--v3-surface, #ffffff);
  border: 1px solid var(--v3-line, rgba(40, 32, 20, 0.08));
  border-radius: var(--v3-r-card, 16px);
  overflow-x: auto;
}

.candidates-table {
  width: 100%;
  min-width: 980px;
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

.candidates-table th {
  text-align: left;
  padding: 10px 14px;
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink-3, #69635a);
  background: var(--v3-surface-2, #faf9f6);
  border-bottom: 1px solid var(--v3-line);
  white-space: nowrap;
}

.candidates-table td {
  padding: 12px 14px;
  border-bottom: 1px solid var(--v3-line);
  vertical-align: middle;
}

.candidate-row:last-child td {
  border-bottom: none;
}

.candidate-row.is-selected {
  background: var(--v3-brand-soft, #efecff);
}

.col-check {
  width: 40px;
  text-align: center;
}

.candidate-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 180px;
}

.candidate-item__link {
  font-weight: 600;
  color: var(--v3-brand-ink, #4536b8);
  text-decoration: none;
}

.candidate-item__link:hover {
  text-decoration: underline;
}

.candidate-item__title {
  color: var(--v3-ink, #1f1b16);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.candidate-branch {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  min-width: 0;
}

.candidate-branch__name {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.candidate-branch code,
.candidate-branch__sha {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
  white-space: nowrap;
}

.candidate-verify {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 12px;
  color: var(--v3-ink-2, #544e44);
}

.candidate-verify__files {
  color: var(--v3-ink-3, #69635a);
}

.candidate-status {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}

.candidate-time {
  font-size: 12px;
  color: var(--v3-ink-3, #69635a);
  white-space: nowrap;
}

.muted {
  color: var(--v3-ink-3, #69635a);
}

@media (max-width: 768px) {
  .table-scroll-hint {
    display: block;
  }
}
</style>
