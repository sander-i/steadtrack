<script setup lang="ts">
import { computed, useId } from 'vue'

const props = withDefaults(
  defineProps<{
    values: readonly number[]
    color?: string
    height?: number
    emptyText?: string
  }>(),
  {
    color: 'var(--v3-brand)',
    height: 40,
    emptyText: '',
  },
)

const gradientId = useId()

const validPoints = computed<number[]>(() =>
  props.values.filter((value) => Number.isFinite(value)),
)

const hasLine = computed(() => validPoints.value.length >= 2)

const geometry = computed(() => {
  const pts = validPoints.value
  const w = 220
  const h = props.height
  if (pts.length < 2) {
    return { linePath: '', areaPath: '' }
  }
  const max = Math.max(...pts)
  const min = Math.min(...pts)
  const span = max - min || 1
  const coords = pts.map((value, index) => {
    const x = (index * w) / (pts.length - 1)
    const y = h - 5 - ((value - min) / span) * (h - 12)
    return [x, y] as const
  })
  const linePath = coords
    .map(([x, y], index) => `${index === 0 ? 'M' : 'L'}${x.toFixed(1)} ${y.toFixed(1)}`)
    .join(' ')
  const areaPath = `${linePath} L${w} ${h} L0 ${h}Z`
  return { linePath, areaPath }
})
</script>

<template>
  <svg
    v-if="hasLine"
    class="v3-spark"
    :viewBox="`0 0 220 ${height}`"
    :style="{ height: `${height}px` }"
    preserveAspectRatio="none"
    aria-hidden="true"
  >
    <defs>
      <linearGradient :id="gradientId" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0" :stop-color="color" stop-opacity="0.26" />
        <stop offset="1" :stop-color="color" stop-opacity="0" />
      </linearGradient>
    </defs>
    <path :d="geometry.areaPath" :fill="`url(#${gradientId})`" />
    <path
      :d="geometry.linePath"
      fill="none"
      :stroke="color"
      stroke-width="2"
      stroke-linecap="round"
      stroke-linejoin="round"
      vector-effect="non-scaling-stroke"
    />
  </svg>
  <div v-else class="v3-spark-empty" :style="{ minHeight: `${Math.min(height, 28)}px` }">
    <span v-if="emptyText">{{ emptyText }}</span>
  </div>
</template>

<style scoped>
.v3-spark {
  display: block;
  width: 100%;
  margin-top: 8px;
}

.v3-spark-empty {
  display: flex;
  align-items: flex-end;
  margin-top: 8px;
  font-size: 11.5px;
  color: var(--v3-ink-3);
}
</style>
