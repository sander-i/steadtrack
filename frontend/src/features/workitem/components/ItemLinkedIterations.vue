<script setup lang="ts">
import { computed } from 'vue'
import { useRouter } from 'vue-router'
import { useQuery } from '@tanstack/vue-query'
import { listWorkItemIterations } from '@/api/workitems'
import type { IterationRefRecord } from '@/api/iterations'
import { qk } from '@/api/queryKeys'
import { iterationStageLabel, iterationStageTagType } from '@/features/project/iterationStage'

/**
 * 工作项「关联迭代」区域：展示自身及全部后代挂载的去重迭代（名称 / 阶段 / 基线分支），
 * 点击跳转到项目迭代页。
 */
const props = withDefaults(
  defineProps<{
    itemKey: string
    projectKey: string
    showEmpty?: boolean
    compact?: boolean
  }>(),
  { showEmpty: false, compact: false },
)

const router = useRouter()

const linkedQuery = useQuery({
  queryKey: computed(() => qk.itemIterations(props.itemKey)),
  queryFn: () => listWorkItemIterations(props.itemKey),
  enabled: computed(() => Boolean(props.itemKey)),
})

const linkedIterations = computed<IterationRefRecord[]>(() => {
  const seen = new Set<string>()
  const result: IterationRefRecord[] = []
  for (const item of linkedQuery.data.value ?? []) {
    if (!item || seen.has(String(item.id))) {
      continue
    }
    seen.add(String(item.id))
    result.push({ ...item, id: String(item.id) })
  }
  return result
})

const visible = computed(
  () =>
    linkedIterations.value.length > 0 ||
    props.showEmpty ||
    linkedQuery.isError.value,
)

function openIteration(iteration: IterationRefRecord): void {
  void router.push({
    name: 'project-iterations',
    params: { projectKey: props.projectKey },
    query: { iterationId: iteration.id },
  })
}
</script>

<template>
  <div
    v-if="visible"
    class="linked-iterations"
    :class="{ 'linked-iterations--compact': compact }"
    data-test="item-linked-iterations"
  >
    <div class="linked-iterations__head">
      <div class="linked-iterations__title">关联迭代</div>
      <span class="linked-iterations__count" data-test="linked-iteration-count">
        {{ linkedIterations.length }} 个
      </span>
    </div>
    <div v-if="linkedQuery.isPending.value" class="linked-iterations__empty">加载中…</div>
    <div
      v-else-if="linkedQuery.isError.value"
      class="linked-iterations__empty"
      data-test="linked-iterations-error"
    >
      关联迭代加载失败
    </div>
    <div
      v-else-if="linkedIterations.length === 0"
      class="linked-iterations__empty"
      data-test="linked-iterations-empty"
    >
      暂未关联迭代
    </div>
    <div v-else class="linked-iterations__list">
      <button
        v-for="iteration in linkedIterations"
        :key="iteration.id"
        type="button"
        class="linked-iteration"
        data-test="linked-iteration"
        :data-iteration-id="iteration.id"
        @click="openIteration(iteration)"
      >
        <span class="linked-iteration__name">{{ iteration.name }}</span>
        <el-tag size="small" :type="iterationStageTagType(iteration.status)">
          {{ iterationStageLabel(iteration.status) }}
        </el-tag>
        <code class="linked-iteration__branch" data-test="linked-iteration-branch">
          {{ iteration.baseBranch || '未设置基线分支' }}
        </code>
        <span class="linked-iteration__status" data-test="linked-iteration-status">
          {{ iteration.status }}
        </span>
      </button>
    </div>
  </div>
</template>

<style scoped>
.linked-iterations {
  display: grid;
  gap: 8px;
}

.linked-iterations--compact {
  gap: 6px;
}

.linked-iterations__head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.linked-iterations__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.linked-iterations__count {
  font-size: 12px;
  color: var(--n-500);
}

.linked-iterations__empty {
  font-size: 12px;
  color: var(--n-500);
}

.linked-iterations__list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.linked-iteration {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  background: var(--n-0);
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}

.linked-iteration:hover {
  border-color: var(--brand-400, #6366f1);
  background: var(--brand-50, #eef2ff);
}

.linked-iteration__name {
  font-size: 13px;
  font-weight: 500;
  color: var(--n-800);
}

.linked-iteration__branch {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--n-600);
}

.linked-iteration__status {
  font-family: var(--font-mono, monospace);
  font-size: 11px;
  color: var(--n-400);
}
</style>
