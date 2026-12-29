<script setup lang="ts">
import { computed, onScopeDispose, watch } from 'vue'
import { useQuery } from '@tanstack/vue-query'
import { qk } from '@/api/queryKeys'
import { getExternalLinks, type ExternalLinkResponse } from '@/api/workitems'

/**
 * 工作项外部链接区（STEADTRACK-33）。
 *
 * 展示描述中自动识别的 Docmost 文档外链：标题、站点副文案与可点击链接。
 * 保存后后台解析标题，初次加载 / 刷新后最多轮询两次以获取真实标题；
 * 解析中或失败时仍显示后端回退标题并可点击。纯文本插值，不渲染 HTML。
 */
const DEFAULT_POLL_INTERVAL_MS = 1500
const DEFAULT_MAX_POLLS = 2
const DEFAULT_TITLE = 'Docmost 文档'

function configuredDocmostHost(): string {
  const raw = String(import.meta.env.VITE_DOCMOST_BASE_URL ?? '').trim()
  if (!raw) {
    return ''
  }
  try {
    return new URL(raw).hostname
  } catch {
    return ''
  }
}

const props = withDefaults(
  defineProps<{
    itemKey: string
    /** 标题解析轮询间隔（毫秒）；默认 1.5s。 */
    pollIntervalMs?: number
    /** 初次加载 / 刷新后最多轮询次数（默认 2，范围 1–2）。 */
    maxPolls?: number
  }>(),
  {
    pollIntervalMs: DEFAULT_POLL_INTERVAL_MS,
    maxPolls: DEFAULT_MAX_POLLS,
  },
)

const linksQuery = useQuery({
  queryKey: computed(() => qk.itemExternalLinks(props.itemKey)),
  queryFn: () => getExternalLinks(props.itemKey),
  enabled: computed(() => Boolean(props.itemKey)),
  retry: false,
})

interface DisplayLink {
  id: string
  title: string
  host: string
  href: string | null
}

function safeHttpUrl(raw: string): string | null {
  if (!raw) {
    return null
  }
  try {
    const parsed = new URL(raw)
    if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
      return null
    }
    return raw
  } catch {
    return null
  }
}

function titleFromUrl(raw: string): string {
  const safe = safeHttpUrl(raw)
  if (!safe) {
    return ''
  }
  try {
    const segments = new URL(safe).pathname.split('/').filter(Boolean)
    if (segments.length === 0) {
      return ''
    }
    const segment = segments.at(-1) ?? ''
    try {
      return decodeURIComponent(segment)
    } catch {
      return segment
    }
  } catch {
    return ''
  }
}

function hostFromLink(link: ExternalLinkResponse): string {
  if (link.system !== 'docmost') {
    const safe = safeHttpUrl(link.url)
    if (safe) {
      try {
        return new URL(safe).hostname || link.system || 'external'
      } catch {
        // 回退到 system 名称
      }
    }
    return link.system || 'external'
  }
  const safe = safeHttpUrl(link.url)
  if (safe) {
    try {
      const host = new URL(safe).hostname
      if (host) {
        return host
      }
    } catch {
      // 回退到默认站点
    }
  }
  return configuredDocmostHost() || link.system || 'external'
}

const links = computed<ExternalLinkResponse[]>(() => linksQuery.data.value ?? [])
const linksPending = computed(() => linksQuery.isPending.value)
const linksFetching = computed(() => linksQuery.isFetching.value)
const linksError = computed(() => linksQuery.isError.value)

const displayLinks = computed<DisplayLink[]>(() =>
  links.value.map((link) => {
    const title = typeof link.title === 'string' ? link.title.trim() : ''
    const href = safeHttpUrl(link.url)
    return {
      id: link.id,
      title: title || titleFromUrl(link.url) || DEFAULT_TITLE,
      host: hostFromLink(link),
      href,
    }
  }),
)

function retry(): void {
  if (linksFetching.value) {
    return
  }
  void linksQuery.refetch()
}

// ---------------------------------------------------------------------------
// 标题解析轮询：初次加载 / 刷新后最多两次
// ---------------------------------------------------------------------------
let pollTimer: ReturnType<typeof setTimeout> | null = null
let pollsRemaining = 0
let polling = false
let pollToken = 0

function unresolved(): boolean {
  return (linksQuery.data.value ?? []).some((link) => link.resolveStatus !== 'RESOLVED')
}

function clearPolling(): void {
  pollToken += 1
  polling = false
  pollsRemaining = 0
  if (pollTimer) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

function scheduleNextPoll(): void {
  if (pollTimer || pollsRemaining <= 0) {
    if (pollsRemaining <= 0) {
      polling = false
    }
    return
  }
  const token = pollToken
  pollTimer = setTimeout(async () => {
    pollTimer = null
    if (token !== pollToken) {
      return
    }
    pollsRemaining -= 1
    try {
      await linksQuery.refetch()
    } catch {
      // 查询错误状态已由 useQuery 维护，不阻塞页面其它区域。
    }
    if (token !== pollToken) {
      return
    }
    if (pollsRemaining <= 0 || !unresolved()) {
      polling = false
      return
    }
    scheduleNextPoll()
  }, Math.max(0, props.pollIntervalMs))
}

function startPollingIfNeeded(): void {
  if (polling || linksPending.value) {
    return
  }
  const list = linksQuery.data.value ?? []
  if (list.length === 0 || !unresolved()) {
    return
  }
  const maxPolls = Math.min(DEFAULT_MAX_POLLS, Math.max(0, Math.floor(props.maxPolls)))
  if (maxPolls <= 0) {
    return
  }
  polling = true
  pollsRemaining = maxPolls
  pollToken += 1
  scheduleNextPoll()
}

watch(
  [() => linksQuery.data.value, () => linksQuery.dataUpdatedAt.value],
  () => {
    startPollingIfNeeded()
  },
  { immediate: true },
)

watch(
  () => props.itemKey,
  () => {
    clearPolling()
  },
)

onScopeDispose(clearPolling)
</script>

<template>
  <section class="external-links-section" data-test="external-links-section">
    <div class="external-links-section__title">
      外部链接
      <span v-if="displayLinks.length > 0" class="external-links-section__count">
        {{ displayLinks.length }}
      </span>
    </div>

    <div v-if="linksPending" class="external-links-section__loading" data-test="external-links-loading">
      <span class="i-carbon-link text-[12px]" />
      加载中…
    </div>
    <template v-else>
      <div v-if="linksError" class="external-links-section__error" role="status">
        <span>外部链接加载失败</span>
        <el-button
          text
          size="small"
          data-test="external-links-retry"
          :disabled="linksFetching"
          @click="retry"
        >
          重试
        </el-button>
      </div>

      <ul v-if="displayLinks.length > 0" class="external-links-list">
        <li
          v-for="link in displayLinks"
          :key="link.id"
          class="external-link"
          data-test="external-link"
        >
          <a
            v-if="link.href"
            class="external-link__title"
            data-test="external-link-title"
            :href="link.href"
            target="_blank"
            rel="noopener noreferrer"
          >
            <span class="i-carbon-document external-link__icon" />
            <span class="external-link__name">{{ link.title }}</span>
          </a>
          <span v-else class="external-link__title" data-test="external-link-title">
            <span class="i-carbon-document external-link__icon" />
            <span class="external-link__name">{{ link.title }}</span>
          </span>
          <span class="external-link__host" data-test="external-link-host">{{ link.host }}</span>
        </li>
      </ul>

      <div
        v-else-if="!linksError"
        class="external-links-section__empty"
        data-test="external-links-empty"
      >
        暂无外部链接
      </div>
    </template>
  </section>
</template>

<style scoped>
.external-links-section {
  margin-bottom: 24px;
}

.external-links-section__title {
  display: flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 8px;
  margin-bottom: 10px;
  font-size: 12px;
  font-weight: 600;
  letter-spacing: 0.03em;
  color: var(--n-500);
  border-bottom: 1px solid var(--n-200);
}

.external-links-section__count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 5px;
  font-size: 11px;
  font-weight: 500;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: var(--r-full);
}

.external-links-section__loading,
.external-links-section__error,
.external-links-section__empty {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--n-500);
}

.external-links-section__loading {
  padding: 4px 0;
}

.external-links-section__empty {
  padding: 10px 12px;
  color: var(--n-400);
  background: var(--n-25);
  border: 1px dashed var(--n-200);
  border-radius: var(--r-md);
}

.external-links-section__error {
  padding: 4px 0;
  color: var(--n-500);
}

.external-links-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 0;
  margin: 0;
  list-style: none;
}

.external-link {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 8px 12px;
  background: var(--n-25);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.external-link__title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
  font-size: 13px;
  font-weight: 500;
  color: var(--n-800);
  text-decoration: none;
}

a.external-link__title:hover {
  color: var(--brand-600);
  text-decoration: underline;
}

.external-link__icon {
  flex: none;
  color: var(--n-400);
}

.external-link__name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.external-link__host {
  flex: none;
  margin-left: auto;
  font-size: 11.5px;
  color: var(--n-400);
}
</style>
