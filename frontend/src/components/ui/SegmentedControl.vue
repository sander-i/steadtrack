<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'

export type SegmentBadgeTone = 'default' | 'warn' | 'ok' | 'err'

export interface SegmentOption {
  value: string
  label: string
  badge?: number | string | null
  badgeTone?: SegmentBadgeTone
  icon?: string
  dataTest?: string
}

const props = withDefaults(
  defineProps<{
    modelValue: string
    options: ReadonlyArray<SegmentOption>
    size?: 'md' | 'sm'
    ariaLabel?: string
    role?: 'tablist' | 'group'
    listDataTest?: string
  }>(),
  {
    size: 'md',
    ariaLabel: undefined,
    role: 'tablist',
    listDataTest: undefined,
  },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: string): void
  (e: 'change', value: string): void
}>()

const rootRef = ref<HTMLElement | null>(null)
const buttonRefs = ref<Array<HTMLButtonElement | null>>([])
const indicatorStyle = ref<{ width: string; transform: string; opacity: string }>({
  width: '0px',
  transform: 'translateX(0px)',
  opacity: '0',
})

let resizeObserver: ResizeObserver | null = null

function setButtonRef(el: unknown, index: number): void {
  buttonRefs.value[index] = el instanceof HTMLButtonElement ? el : null
}

function updateIndicator(): void {
  const activeIndex = props.options.findIndex((item) => item.value === props.modelValue)
  if (activeIndex < 0) {
    indicatorStyle.value = { width: '0px', transform: 'translateX(0px)', opacity: '0' }
    return
  }
  const activeButton = buttonRefs.value[activeIndex]
  if (!activeButton || activeButton.offsetWidth <= 0) {
    indicatorStyle.value = { width: '0px', transform: 'translateX(0px)', opacity: '0' }
    return
  }
  indicatorStyle.value = {
    width: `${activeButton.offsetWidth}px`,
    transform: `translateX(${activeButton.offsetLeft}px)`,
    opacity: '1',
  }
}

function selectOption(value: string): void {
  if (value === props.modelValue) {
    return
  }
  emit('update:modelValue', value)
  emit('change', value)
}

function showBadge(badge: number | string | null | undefined): boolean {
  if (badge === null || badge === undefined || badge === '') {
    return false
  }
  return true
}

watch(
  () =>
    [
      props.modelValue,
      props.options.map((item) => `${item.value}:${item.label}:${item.badge ?? ''}`).join('|'),
    ] as const,
  () => {
    void nextTick(updateIndicator)
  },
)

onMounted(() => {
  void nextTick(updateIndicator)
  if (typeof document !== 'undefined' && 'fonts' in document) {
    void document.fonts.ready.then(() => {
      updateIndicator()
    })
  }
  if (typeof ResizeObserver !== 'undefined' && rootRef.value) {
    resizeObserver = new ResizeObserver(() => {
      updateIndicator()
    })
    resizeObserver.observe(rootRef.value)
  }
})

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  resizeObserver = null
})
</script>

<template>
  <div
    ref="rootRef"
    class="v3-seg"
    :class="{ 'is-sm': size === 'sm' }"
    :role="role"
    :aria-label="ariaLabel"
    :data-test="listDataTest"
  >
    <span class="v3-seg__ind" :style="indicatorStyle" aria-hidden="true" />
    <button
      v-for="(option, index) in options"
      :key="option.value"
      :ref="(el) => setButtonRef(el, index)"
      type="button"
      class="v3-seg__btn"
      :class="{ 'is-active': modelValue === option.value }"
      :role="role === 'tablist' ? 'tab' : undefined"
      :aria-selected="role === 'tablist' ? modelValue === option.value : undefined"
      :aria-pressed="role === 'group' ? modelValue === option.value : undefined"
      :data-test="option.dataTest"
      @click="selectOption(option.value)"
    >
      <span v-if="option.icon" class="v3-seg__icon" :class="option.icon" aria-hidden="true" />
      <span>{{ option.label }}</span>
      <span
        v-if="showBadge(option.badge)"
        class="v3-seg__badge"
        :class="option.badgeTone ? `is-${option.badgeTone}` : undefined"
      >
        {{ option.badge }}
      </span>
    </button>
  </div>
</template>

<style scoped>
.v3-seg {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 4px;
  background: rgba(var(--v3-rgb), 0.055);
  border-radius: var(--v3-r-seg);
  max-width: 100%;
  overflow-x: auto;
  scrollbar-width: none;
}

.v3-seg::-webkit-scrollbar {
  display: none;
}

.v3-seg__ind {
  position: absolute;
  top: 4px;
  bottom: 4px;
  left: 0;
  background: var(--v3-surface);
  border-radius: 10px;
  box-shadow: var(--v3-sh-1), 0 0 0 1px var(--v3-line);
  transition:
    transform 0.28s cubic-bezier(0.3, 0.9, 0.3, 1),
    width 0.28s cubic-bezier(0.3, 0.9, 0.3, 1),
    opacity 0.15s ease;
  pointer-events: none;
}

.v3-seg__btn {
  position: relative;
  z-index: 1;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  height: 34px;
  padding: 0 14px;
  border: 0;
  border-radius: 10px;
  background: transparent;
  color: var(--v3-ink-2);
  font-size: 13px;
  font-weight: 560;
  white-space: nowrap;
  cursor: pointer;
  transition: color 0.15s ease;
}

.v3-seg__btn:hover {
  color: var(--v3-ink);
}

.v3-seg__btn.is-active {
  color: var(--v3-ink);
}

.v3-seg__btn.is-active .v3-seg__icon {
  color: var(--v3-brand);
}

.v3-seg.is-sm .v3-seg__btn {
  height: 28px;
  padding: 0 12px;
  font-size: 12px;
  border-radius: var(--r-sm);
}

.v3-seg__icon {
  font-size: 15px;
  flex-shrink: 0;
}

.v3-seg__badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 6px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.08);
  color: var(--v3-ink-2);
  font-size: 12px;
  font-weight: 650;
  line-height: 1;
  font-variant-numeric: tabular-nums;
}

.v3-seg__badge.is-warn {
  background: var(--v3-warn-soft);
  color: var(--v3-warn);
}

.v3-seg__badge.is-ok {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.v3-seg__badge.is-err {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

@media (max-width: 640px) {
  .v3-seg__btn {
    height: 32px;
    padding: 0 10px;
    gap: 5px;
    font-size: 12px;
  }

  .v3-seg__badge {
    min-width: 16px;
    height: 16px;
    padding: 0 5px;
  }
}
</style>
