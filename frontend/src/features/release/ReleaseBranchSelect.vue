<script setup lang="ts">
import { computed } from 'vue'
import type { ReleaseBranchesResponse } from '@/api/releases'
import { normalizeBranchName } from './releaseFormat'

defineOptions({ inheritAttrs: false })
const props = defineProps<{
  modelValue: string
  remote?: ReleaseBranchesResponse
  extraBranches?: readonly string[]
  failed?: boolean
}>()
const emit = defineEmits<{ 'update:modelValue': [value: string] }>()

const options = computed(() => {
  const branches = new Set([
    normalizeBranchName(props.remote?.defaultBranch),
    ...(props.remote?.branches.map(normalizeBranchName).sort() ?? []),
    ...(props.extraBranches?.map(normalizeBranchName) ?? []),
    normalizeBranchName(props.modelValue),
    'main',
  ])
  branches.delete('')
  return Array.from(branches, (value) => ({ label: value, value }))
})

function selectBranch(value: string) {
  const name = normalizeBranchName(value)
  if (name) emit('update:modelValue', name)
}
</script>

<template>
  <el-select-v2
    v-bind="$attrs"
    :model-value="normalizeBranchName(modelValue)"
    :options="options"
    filterable
    allow-create
    default-first-option
    placeholder="选择或输入分支名"
    @update:model-value="selectBranch"
  />
  <span v-if="failed" class="branch-warning" role="alert" data-test="release-branches-error">
    远程分支获取失败，请检查 GitLab 配置或网络。仍可手动输入分支名并回车确认。
  </span>
</template>

<style scoped>
.branch-warning {
  color: var(--el-color-warning-dark-2);
  font-size: 12px;
  line-height: 1.5;
}
</style>
