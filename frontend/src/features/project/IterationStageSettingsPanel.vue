<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import {
  listIterationStageSettings,
  updateIterationStageSettings,
  type IterationStageTogglePayload,
} from '@/api/iterations'
import { iterationStageKeys } from '@/api/queryKeys'
import { invalidateIterationStageSettings } from '@/api/invalidation'
import { ApiError } from '@/api/types'
import { normalizeStageSettings } from '@/features/project/iterationStage'
import { useProjectContext } from '@/features/project/useProjectContext'

/**
 * 项目设置 · 迭代阶段：按固定顺序启停七个迭代阶段，保存前至少启用一个阶段。
 * 读取 VIEW，保存 MANAGE_PROJECT（由父级传入 canManage）。
 */
const props = defineProps<{
  canManage: boolean
}>()

const { projectKey } = useProjectContext()
const queryClient = useQueryClient()

const errorText = ref('')
const draftEnabled = reactive<Record<string, boolean>>({})
let initializedVersion: string | null = null

const settingsQuery = useQuery({
  queryKey: computed(() => iterationStageKeys.settings(projectKey.value)),
  queryFn: () => listIterationStageSettings(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const stages = computed(() => normalizeStageSettings(settingsQuery.data.value?.stages))
const version = computed(() => String(settingsQuery.data.value?.version ?? '0'))
const enabledCount = computed(() => stages.value.filter((stage) => draftEnabled[stage.stageCode]).length)

watch(
  () => settingsQuery.data.value,
  (data) => {
    if (!data) {
      return
    }
    const nextVersion = String(data.version)
    // 首次加载或服务端版本变化时同步草稿；同一版本不覆盖用户正在编辑的开关。
    if (initializedVersion !== nextVersion) {
      for (const stage of normalizeStageSettings(data.stages)) {
        draftEnabled[stage.stageCode] = stage.enabled
      }
      initializedVersion = nextVersion
    }
  },
  { immediate: true },
)

function toggleStage(stageCode: string): void {
  if (!props.canManage) {
    return
  }
  draftEnabled[stageCode] = !draftEnabled[stageCode]
  errorText.value = ''
}

const saveMutation = useMutation({
  mutationFn: (payload: IterationStageTogglePayload[]) =>
    updateIterationStageSettings(projectKey.value, version.value, payload),
  onSuccess: (saved) => {
    queryClient.setQueryData(iterationStageKeys.settings(projectKey.value), saved)
    initializedVersion = String(saved.version)
    for (const stage of normalizeStageSettings(saved.stages)) {
      draftEnabled[stage.stageCode] = stage.enabled
    }
    ElMessage.success('迭代阶段设置已保存')
    errorText.value = ''
    invalidateIterationStageSettings(queryClient, projectKey.value)
  },
  onError: (error) => {
    if (error instanceof ApiError) {
      errorText.value =
        error.code === 4003
          ? '迭代阶段设置已被他人修改，请刷新后重试'
          : error.message || '保存迭代阶段设置失败'
    } else {
      errorText.value = '保存迭代阶段设置失败，请稍后重试'
    }
  },
})

function save(): void {
  if (!props.canManage) {
    return
  }
  errorText.value = ''
  if (enabledCount.value < 1) {
    errorText.value = '至少启用一个迭代阶段'
    return
  }
  saveMutation.mutate(
    stages.value.map((stage) => ({
      stageCode: stage.stageCode,
      enabled: Boolean(draftEnabled[stage.stageCode]),
    })),
  )
}
</script>

<template>
  <section class="stage-panel" data-test="iteration-stage-panel">
    <div class="stage-panel__head">
      <div>
        <div class="stage-panel__title">迭代阶段</div>
        <div class="stage-panel__sub">
          按固定顺序启停迭代阶段；已启用的阶段可在迭代中选用，至少保留一个阶段
        </div>
      </div>
      <el-button
        v-if="canManage"
        type="primary"
        :loading="saveMutation.isPending.value"
        data-test="stage-save"
        @click="save"
      >
        保存
      </el-button>
    </div>

    <div class="stage-panel__body">
      <el-alert
        v-if="!canManage"
        class="mb-3"
        type="info"
        show-icon
        :closable="false"
        title="当前角色只读：仅管理员 / 负责人可修改迭代阶段（MANAGE_PROJECT）"
      />
      <el-alert
        v-if="errorText"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        data-test="stage-error"
        :title="errorText"
      />

      <div v-if="settingsQuery.isPending.value" class="stage-panel__loading">加载中…</div>
      <ul v-else class="stage-list">
        <li
          v-for="stage in stages"
          :key="stage.stageCode"
          class="stage-list__row"
          :data-test="`stage-row-${stage.stageCode}`"
        >
          <span class="stage-list__order">{{ stage.order }}</span>
          <span class="stage-list__label">{{ stage.label }}</span>
          <code class="stage-list__code">{{ stage.stageCode }}</code>
          <el-switch
            :model-value="Boolean(draftEnabled[stage.stageCode])"
            :disabled="!canManage"
            :data-test="`stage-toggle-${stage.stageCode}`"
            @change="toggleStage(stage.stageCode)"
          />
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.stage-panel {
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
  overflow: hidden;
}

.stage-panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 18px;
  border-bottom: 1px solid var(--n-100);
}

.stage-panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.stage-panel__sub {
  margin-top: 3px;
  font-size: 12px;
  color: var(--n-500);
}

.stage-panel__body {
  padding: 14px 18px 18px;
}

.stage-panel__loading {
  font-size: 12px;
  color: var(--n-500);
}

.stage-list {
  display: grid;
  gap: 2px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.stage-list__row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 8px 4px;
  border-bottom: 1px solid var(--n-100);
}

.stage-list__order {
  width: 20px;
  font-size: 12px;
  color: var(--n-400);
  font-variant-numeric: tabular-nums;
}

.stage-list__label {
  flex: 1;
  font-size: 13px;
  color: var(--n-800);
}

.stage-list__code {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  color: var(--n-500);
}
</style>
