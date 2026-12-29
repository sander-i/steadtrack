// SPDX-License-Identifier: MIT
/**
 * 按视口高度自适应每页条数（M7）。
 *
 * 固定 10 条时，大屏表格下方会留出大片空白；按可用高度计算能让列表
 * 大致填满一屏，同时避免上下滚动。窗口尺寸变化时重新计算。
 */
import { computed, onBeforeUnmount, onMounted, ref, type Ref } from 'vue'

export interface AutoPageSizeOptions {
  /** 表格单行高度（px）。 */
  rowHeight: number
  /** 除表格行以外占用的高度：页头 + 工具条 + 表头 + 分页 + 上下留白。 */
  chromeHeight: number
  min?: number
  max?: number
  /** 备用高度：非浏览器环境或 SSR 时使用。 */
  fallbackViewport?: number
}

const DEFAULT_MIN = 6
const DEFAULT_MAX = 30

export function computePageSize(
  viewportHeight: number,
  options: AutoPageSizeOptions,
): number {
  const min = options.min ?? DEFAULT_MIN
  const max = options.max ?? DEFAULT_MAX
  const available = viewportHeight - options.chromeHeight
  const rows = Math.floor(available / Math.max(options.rowHeight, 1))
  if (!Number.isFinite(rows)) {
    return min
  }
  return Math.min(max, Math.max(min, rows))
}

export function useAutoPageSize(options: AutoPageSizeOptions): Ref<number> {
  const viewport = ref(
    typeof window === 'undefined'
      ? (options.fallbackViewport ?? 900)
      : window.innerHeight,
  )

  function onResize(): void {
    viewport.value = window.innerHeight
  }

  onMounted(() => {
    onResize()
    window.addEventListener('resize', onResize)
  })

  onBeforeUnmount(() => {
    window.removeEventListener('resize', onResize)
  })

  return computed(() => computePageSize(viewport.value, options))
}
