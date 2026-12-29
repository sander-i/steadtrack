<script setup lang="ts">
import { computed } from 'vue'
import { initialOf } from '@/features/workitem/itemFormat'

/** 负责人 / 报告人：头像 + 昵称；空值显示「—」。 */
const props = withDefaults(
  defineProps<{
    name: string | null | undefined
    avatarUrl?: string | null
    size?: number
  }>(),
  { avatarUrl: null, size: 22 },
)

const initial = computed(() => initialOf(props.name))
</script>

<template>
  <span v-if="name" class="item-person" :title="name">
    <el-avatar :size="size" :src="avatarUrl || undefined" class="item-person__avatar">
      {{ initial }}
    </el-avatar>
    <span class="item-person__name">{{ name }}</span>
  </span>
  <span v-else class="item-person item-person--empty">—</span>
</template>

<style scoped>
.item-person {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  max-width: 100%;
  font-size: 12px;
  color: var(--n-700);
  white-space: nowrap;
}

.item-person--empty {
  color: var(--n-400);
}

.item-person__avatar {
  flex: none;
  font-size: 11px;
  background: var(--brand-500);
}

.item-person__name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}
</style>
