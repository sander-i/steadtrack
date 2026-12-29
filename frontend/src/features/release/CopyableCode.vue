<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { ElMessage } from 'element-plus'

const props = withDefaults(
  defineProps<{
    text: string
    copyValue?: string
    title?: string
    truncate?: boolean
    codeClass?: string
    codeDataTest?: string
  }>(),
  {
    copyValue: undefined,
    title: undefined,
    truncate: false,
    codeClass: '',
    codeDataTest: undefined,
  },
)

const copied = ref(false)
let resetTimer: ReturnType<typeof setTimeout> | null = null

async function handleCopy(): Promise<void> {
  const value = (props.copyValue ?? props.text).trim()
  if (!value) {
    return
  }
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(value)
    } else if (typeof document !== 'undefined') {
      const textarea = document.createElement('textarea')
      textarea.value = value
      textarea.setAttribute('readonly', 'true')
      textarea.style.position = 'fixed'
      textarea.style.opacity = '0'
      document.body.appendChild(textarea)
      textarea.select()
      document.execCommand('copy')
      document.body.removeChild(textarea)
    }
    copied.value = true
    ElMessage.success('已复制到剪贴板')
    if (resetTimer !== null) {
      clearTimeout(resetTimer)
    }
    resetTimer = setTimeout(() => {
      copied.value = false
    }, 1500)
  } catch {
    ElMessage.error('复制失败，请手动选择复制')
  }
}

onBeforeUnmount(() => {
  if (resetTimer !== null) {
    clearTimeout(resetTimer)
    resetTimer = null
  }
})
</script>

<template>
  <span class="copyable-code" :class="{ 'is-truncate': truncate }">
    <code
      class="copyable-code__value"
      :class="[codeClass, { 'is-truncate': truncate }]"
      :title="title || copyValue || text"
      :data-test="codeDataTest"
    >
      {{ text }}
    </code>
    <button
      type="button"
      class="copyable-code__btn"
      :class="{ 'is-copied': copied }"
      :aria-label="`复制 ${copyValue || text}`"
      :title="copied ? '已复制' : '复制'"
      data-test="copy-code-btn"
      @click.stop="handleCopy"
    >
      <span :class="copied ? 'i-carbon-checkmark' : 'i-carbon-copy'" aria-hidden="true" />
    </button>
  </span>
</template>

<style scoped>
.copyable-code {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  min-width: 0;
  vertical-align: middle;
}

.copyable-code.is-truncate {
  display: flex;
}

.copyable-code__value {
  font-family: var(--font-mono, monospace);
  font-size: 12px;
  background: var(--n-100, #efece6);
  padding: 1px 6px;
  border-radius: 4px;
  white-space: nowrap;
}

.copyable-code__value.is-truncate {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.copyable-code__btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: 0 0 auto;
  width: 20px;
  height: 20px;
  padding: 0;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--v3-ink-3, #69635a);
  cursor: pointer;
  opacity: 0.65;
  transition: opacity 0.15s ease, color 0.15s ease, background 0.15s ease;
}

.copyable-code:hover .copyable-code__btn,
.copyable-code__btn:focus-visible,
.copyable-code__btn.is-copied {
  opacity: 1;
}

.copyable-code__btn:hover {
  background: var(--n-100, #efece6);
  color: var(--v3-brand-ink, #4536b8);
}

.copyable-code__btn.is-copied {
  color: var(--v3-ok, #07704f);
}
</style>
