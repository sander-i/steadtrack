<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  clearAiExecutorNodeManualOverride,
  setAiExecutorNodeManualOverride,
  type AiAgentPoolSummary,
  type AiExecutorNode,
  type AiGlobalConfig,
} from '@/api/ai'
import { nodeSlotCapacity } from '@/features/ai/aiDashboardMetrics'
import {
  AI_NODE_KIND_META,
  AI_NODE_KIND_ORDER,
  aiNodeKind,
  formatAiDateTime,
  isAiErrorCode,
  resolveAiErrorMessage,
  type AiNodeKind,
} from '@/features/ai/aiFormat'
import AiExecutorNodeManager from '@/features/ai/AiExecutorNodeManager.vue'

/**
 * Agent 池（STEADTRACK-35 / STEADTRACK-37 / STEADTRACK-38 / STEADTRACK-59 v3.0）：
 * - 顶部汇总条展示节点总数 / 在线 / 离线 / 活跃任务与槽位占用；
 * - 节点卡片按 LEGACY / per-agent / aggregate 分组展示（2 列网格），用 SVG 环形槽位占用图 + 状态标签展示，保留全部既有 data-test；
 * - 管理员可手动强制节点下线（强制覆盖心跳自检），取消后恢复心跳自检；离线节点只能由真实心跳恢复在线；
 * - 能力信息对敏感 key 做隐藏，长内容截断并允许安全换行，不展示任何 token / 密钥。
 */
const props = defineProps<{
  config: AiGlobalConfig | null
  loading: boolean
  loadError: string
  featureDisabled: boolean
}>()

const emit = defineEmits<{
  (e: 'retry'): void
  (e: 'changed', node: AiExecutorNode): void
}>()

type OverrideAction = 'OFFLINE' | 'CLEAR'

const SENSITIVE_KEY_PATTERN =
  /(token|secret|password|passwd|credential|authorization|auth|api[_-]?key|private[_-]?key|access[_-]?key|service[_-]?key)/i
const MAX_CAPABILITY_ITEMS = 8
const MAX_CAPABILITY_TEXT = 120
const RING_RADIUS = 28
const RING_CIRCUMFERENCE = 2 * Math.PI * RING_RADIUS

const MANUAL_OVERRIDE_LABELS: Record<string, string> = {
  ONLINE: '强制上线',
  OFFLINE: '强制下线',
}

const HEARTBEAT_STATUS_LABELS: Record<string, string> = {
  ONLINE: '在线',
  OFFLINE: '离线',
  DISABLED: '已禁用',
}

const featureDisabledByAction = ref(false)
const pendingAction = ref<{ nodeId: string; action: OverrideAction } | null>(null)
const actionErrors = reactive<Record<string, string>>({})
const localNodeUpdates = reactive<Record<string, AiExecutorNode>>({})
const localDeletedIds = reactive<Record<string, true>>({})
const localCreatedNodes = ref<AiExecutorNode[]>([])

const featureDisabled = computed(
  () =>
    props.featureDisabled ||
    featureDisabledByAction.value ||
    props.config?.featureEnabled === false,
)

const editable = computed(
  () =>
    Boolean(props.config?.editable) &&
    props.config?.executorConfig?.editable !== false &&
    !featureDisabled.value,
)

const nodes = computed<AiExecutorNode[]>(() => {
  const list: AiExecutorNode[] = []
  const seen = new Set<string>()
  for (const node of props.config?.executorNodes ?? []) {
    if (localDeletedIds[node.id]) {
      continue
    }
    const current = localNodeUpdates[node.id] ?? node
    list.push(current)
    seen.add(current.id)
  }
  for (const node of localCreatedNodes.value) {
    if (localDeletedIds[node.id] || seen.has(node.id)) {
      continue
    }
    list.push(localNodeUpdates[node.id] ?? node)
    seen.add(node.id)
  }
  return list
})

function nodeKind(node: AiExecutorNode): AiNodeKind {
  return aiNodeKind(node)
}

function nodeKindMeta(node: AiExecutorNode) {
  return AI_NODE_KIND_META[nodeKind(node)]
}

const nodeGroups = computed(() =>
  AI_NODE_KIND_ORDER.map((kind) => ({
    kind,
    meta: AI_NODE_KIND_META[kind],
    nodes: nodes.value.filter((node) => aiNodeKind(node) === kind),
  })).filter((group) => group.nodes.length > 0),
)

watch(
  () => props.config,
  () => {
    clearRecord(localNodeUpdates)
    clearRecord(localDeletedIds)
    localCreatedNodes.value = []
    clearRecord(actionErrors)
  },
)

function clearRecord(record: Record<string, unknown>): void {
  for (const key of Object.keys(record)) {
    delete record[key]
  }
}

const summary = computed<AiAgentPoolSummary>(() => {
  const raw = props.config?.agentPoolSummary
  const list = nodes.value
  const baseLength = (props.config?.executorNodes ?? []).length
  const hasLocalMutation =
    Object.keys(localNodeUpdates).length > 0 ||
    Object.keys(localDeletedIds).length > 0 ||
    localCreatedNodes.value.length > 0
  if (raw && !hasLocalMutation) {
    return raw
  }
  const total = raw ? Math.max(0, raw.total + (list.length - baseLength)) : list.length
  const online = list.filter((node) => node.online).length
  const activeJobs =
    raw?.activeJobs ??
    list.reduce((sum, node) => {
      const value = Number(node.activeJobs)
      return sum + (Number.isFinite(value) && value > 0 ? value : 0)
    }, 0)
  return {
    total,
    online,
    offline: Math.max(0, total - online),
    activeJobs,
  }
})

const totalOnlineCapacity = computed(() =>
  nodes.value
    .filter((node) => node.online)
    .reduce((sum, node) => sum + nodeSlotCapacity(node, props.config), 0),
)

function slotCapOf(node: AiExecutorNode): number {
  return nodeSlotCapacity(node, props.config)
}

function slotPercentOf(node: AiExecutorNode): number {
  if (!node.online) {
    return 0
  }
  const cap = slotCapOf(node)
  const active = Math.max(0, Number(node.activeJobs) || 0)
  return cap > 0 ? Math.min(100, Math.round((active / cap) * 100)) : 0
}

function ringStrokeColor(node: AiExecutorNode): string {
  if (!node.online) {
    return 'rgba(var(--v3-rgb), 0.22)'
  }
  if (slotPercentOf(node) >= 75) {
    return 'var(--v3-warn)'
  }
  return nodeKind(node) === 'AGGREGATE' ? '#0f766e' : 'var(--v3-brand)'
}

function ringDashArray(node: AiExecutorNode): string {
  const filled = (slotPercentOf(node) / 100) * RING_CIRCUMFERENCE
  return `${filled.toFixed(1)} ${RING_CIRCUMFERENCE.toFixed(1)}`
}

function isSensitiveKey(key: string): boolean {
  return SENSITIVE_KEY_PATTERN.test(key)
}

function truncateText(value: string, max: number = MAX_CAPABILITY_TEXT): string {
  return value.length > max ? `${value.slice(0, max - 1)}…` : value
}

function sanitizeValue(value: unknown, depth = 0): unknown {
  if (depth > 3) {
    return '…'
  }
  if (Array.isArray(value)) {
    return value.map((item) => sanitizeValue(item, depth + 1))
  }
  if (value && typeof value === 'object') {
    const result: Record<string, unknown> = {}
    for (const [key, item] of Object.entries(value as Record<string, unknown>)) {
      if (isSensitiveKey(key)) {
        continue
      }
      result[key] = sanitizeValue(item, depth + 1)
    }
    return result
  }
  return value
}

function formatCapabilityValue(value: unknown): string {
  if (value === null || value === undefined || value === '') {
    return '—'
  }
  if (Array.isArray(value)) {
    if (value.length === 0) {
      return '—'
    }
    return value.map((item) => formatCapabilityValue(item)).join('、')
  }
  if (typeof value === 'object') {
    try {
      return JSON.stringify(sanitizeValue(value))
    } catch {
      return '…'
    }
  }
  return String(value)
}

function capabilitiesText(node: AiExecutorNode): string {
  const capabilities = node.capabilities
  if (!capabilities || typeof capabilities !== 'object') {
    return '—'
  }
  const entries = Object.entries(capabilities).filter(([key]) => !isSensitiveKey(key))
  if (entries.length === 0) {
    return '—'
  }
  const shown = entries
    .slice(0, MAX_CAPABILITY_ITEMS)
    .map(([key, value]) => truncateText(`${key}：${formatCapabilityValue(value)}`))
  const more = entries.length > MAX_CAPABILITY_ITEMS ? ` 等 ${entries.length} 项` : ''
  return `${shown.join('；')}${more}`
}

function heartbeatText(node: AiExecutorNode): string {
  return node.lastHeartbeatAt ? formatAiDateTime(node.lastHeartbeatAt) : '—'
}

function activeJobsText(node: AiExecutorNode): string {
  const value = Number(node.activeJobs)
  return Number.isFinite(value) && value >= 0 ? String(value) : '—'
}

function maxConcurrencyValue(node: AiExecutorNode): number {
  const value = Number(node.maxConcurrency)
  return Number.isFinite(value) && value >= 1 ? Math.trunc(value) : 1
}

function scheduleWindowLabel(node: AiExecutorNode): string {
  const window = (node.scheduleWindow ?? '').trim()
  return window ? window : '全天'
}

function configSyncText(node: AiExecutorNode): string {
  const desired = node.configVersion !== undefined && node.configVersion !== null
    ? String(node.configVersion)
    : '1'
  const applied = node.appliedConfigVersion !== undefined && node.appliedConfigVersion !== null
    ? String(node.appliedConfigVersion)
    : ''
  if (!applied) {
    return `期望 v${desired} · 待上报`
  }
  if (node.configSynced || applied === desired) {
    return `v${desired} 已同步`
  }
  return `期望 v${desired} / 生效 v${applied}`
}

function heartbeatStatusText(node: AiExecutorNode): string {
  const status = (node.heartbeatStatus ?? '').trim()
  if (!status) {
    return '心跳自检：—'
  }
  const label = HEARTBEAT_STATUS_LABELS[status.toUpperCase()]
  return `心跳自检：${label ?? status}`
}

function overrideText(node: AiExecutorNode): string {
  const override = (node.manualOverride ?? '').trim()
  if (!override) {
    return ''
  }
  return `手动覆盖：${MANUAL_OVERRIDE_LABELS[override.toUpperCase()] ?? override}`
}

function canForce(node: AiExecutorNode, status: 'OFFLINE'): boolean {
  if ((node.status ?? '').toUpperCase() === 'DISABLED') {
    return false
  }
  return (node.manualOverride ?? '').toUpperCase() !== status
}

function nodeDisplayName(node: AiExecutorNode): string {
  return node.name || node.id || '未命名节点'
}

function isPending(node: AiExecutorNode, action: OverrideAction): boolean {
  return pendingAction.value?.nodeId === node.id && pendingAction.value.action === action
}

async function changeManualOverride(
  node: AiExecutorNode,
  action: OverrideAction,
): Promise<void> {
  if (!editable.value || pendingAction.value) {
    return
  }
  actionErrors[node.id] = ''
  pendingAction.value = { nodeId: node.id, action }
  try {
    const updated =
      action === 'CLEAR'
        ? await clearAiExecutorNodeManualOverride(node.id)
        : await setAiExecutorNodeManualOverride(node.id, action)
    localNodeUpdates[node.id] = updated
    emit('changed', updated)
    if (action === 'OFFLINE') {
      ElMessage.success(`已将节点「${nodeDisplayName(updated)}」强制下线`)
    } else {
      ElMessage.success(`已取消节点「${nodeDisplayName(updated)}」手动覆盖，恢复心跳自检`)
    }
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      featureDisabledByAction.value = true
      return
    }
    const fallback =
      action === 'CLEAR'
        ? '取消手动覆盖失败，请稍后重试'
        : '强制下线失败，请稍后重试'
    actionErrors[node.id] = resolveAiErrorMessage(error, fallback)
  } finally {
    if (pendingAction.value?.nodeId === node.id && pendingAction.value.action === action) {
      pendingAction.value = null
    }
  }
}

function onNodeChanged(node: AiExecutorNode): void {
  localNodeUpdates[node.id] = node
  const baseIds = new Set((props.config?.executorNodes ?? []).map((item) => item.id))
  if (!baseIds.has(node.id) && !localCreatedNodes.value.some((item) => item.id === node.id)) {
    localCreatedNodes.value = [...localCreatedNodes.value, node]
  }
  emit('changed', node)
}

function onNodeDeleted(nodeId: string): void {
  localDeletedIds[nodeId] = true
  delete localNodeUpdates[nodeId]
  localCreatedNodes.value = localCreatedNodes.value.filter((item) => item.id !== nodeId)
  emit('retry')
}

function onNodesFeatureDisabled(): void {
  featureDisabledByAction.value = true
}

function refresh(): void {
  featureDisabledByAction.value = false
  clearRecord(actionErrors)
  emit('retry')
}
</script>

<template>
  <section class="ai-agent-pool-panel" data-test="ai-agent-pool-panel">
    <header class="panel__head">
      <div>
        <div class="panel__title" data-test="ai-agent-pool-title">Agent 池</div>
        <div class="panel__sub">
          展示当前已配置的执行器节点与槽位占用；管理员可手动强制上/下线覆盖心跳自检，也可生成接入码或增删节点。
        </div>
      </div>
      <div class="panel__actions">
        <el-button
          size="small"
          :disabled="loading"
          data-test="ai-agent-pool-reload"
          @click="refresh"
        >
          刷新
        </el-button>
      </div>
    </header>

    <div v-if="loading" class="state-block" data-test="ai-agent-pool-loading">
      <el-skeleton :rows="4" animated />
    </div>

    <div
      v-else-if="featureDisabled"
      class="state-block feature-disabled"
      data-test="ai-agent-pool-feature-disabled"
    >
      <el-alert
        type="info"
        show-icon
        :closable="false"
        title="AI 自动化功能未启用"
        description="后端功能开关 STEADTRACK_AI_ENABLED 当前为关闭状态（默认关闭）。如需启用，请联系管理员配置环境变量并重启服务。"
      />
    </div>

    <div v-else-if="loadError" class="state-block" data-test="ai-agent-pool-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="ai-agent-pool-retry" @click="refresh">重新加载</el-button>
    </div>

    <div v-else-if="config" class="panel__body" data-test="ai-agent-pool-body">
      <div v-if="!editable" class="readonly-hint" data-test="ai-agent-pool-readonly">
        当前账号仅可查看 Agent 池；仅系统管理员可手动强制节点上/下线或取消手动覆盖。
      </div>

      <!-- 顶部汇总条 -->
      <div class="sum-strip" data-test="ai-agent-pool-summary">
        <div class="sum-cell" data-test="ai-agent-pool-stat-total">
          <span class="sum-cell__label">节点总数</span>
          <span class="stat-card__value">{{ summary.total }}</span>
        </div>
        <div class="sum-cell is-ok" data-test="ai-agent-pool-stat-online">
          <span class="sum-cell__label">在线</span>
          <span class="stat-card__value">{{ summary.online }}</span>
        </div>
        <div class="sum-cell" data-test="ai-agent-pool-stat-offline">
          <span class="sum-cell__label">离线</span>
          <span class="stat-card__value">{{ summary.offline }}</span>
        </div>
        <div class="sum-cell is-brand" data-test="ai-agent-pool-stat-active-jobs">
          <span class="sum-cell__label">活跃任务 / 槽位</span>
          <span class="sum-cell__combo">
            <span class="stat-card__value">{{ summary.activeJobs }}</span>
            <small>/ {{ totalOnlineCapacity }}</small>
          </span>
        </div>
      </div>

      <div v-if="nodes.length === 0" class="state-block" data-test="ai-agent-pool-empty">
        <el-empty description="暂无 Agent 节点" :image-size="72" />
      </div>

      <!-- 节点卡片按 LEGACY / per-agent / aggregate 分组 -->
      <div v-else class="agent-groups" data-test="ai-agent-pool-list">
        <section
          v-for="group in nodeGroups"
          :key="group.kind"
          class="agent-group"
          :class="`agent-group--${group.meta.key}`"
          :data-test="`ai-agent-pool-group-${group.meta.key}`"
          :data-kind="group.kind"
        >
          <header class="agent-group__head">
            <span class="kind-chip" :class="group.meta.tagClass" data-test="ai-agent-pool-group-title">
              {{ group.meta.label }}
            </span>
            <span class="agent-group__count">{{ group.nodes.length }} 个节点</span>
            <span class="agent-group__desc">{{ group.meta.description }}</span>
          </header>
          <div class="agent-grid">
        <article
          v-for="node in group.nodes"
          :key="node.id"
          class="agent-card"
          :class="{ 'is-off': !node.online }"
          data-test="ai-agent-pool-row"
          :data-node-id="node.id"
          :data-kind="nodeKind(node)"
        >
          <!-- 左侧环形槽位占用图 -->
          <div class="slot-ring" :aria-label="`槽位占用 ${slotPercentOf(node)}%`">
            <svg width="70" height="70" viewBox="0 0 70 70">
              <circle
                cx="35"
                cy="35"
                :r="RING_RADIUS"
                fill="none"
                class="slot-ring__track"
                stroke-width="6.5"
              />
              <circle
                cx="35"
                cy="35"
                :r="RING_RADIUS"
                fill="none"
                :stroke="ringStrokeColor(node)"
                stroke-width="6.5"
                stroke-linecap="round"
                :stroke-dasharray="ringDashArray(node)"
              />
            </svg>
            <span class="slot-ring__pct">{{ slotPercentOf(node) }}%</span>
          </div>

          <!-- 中间节点详情 -->
          <div class="agent-card__info">
            <div class="agent-card__head">
              <span
                class="agent-dot"
                :class="node.online ? 'is-ok' : 'is-off'"
                aria-hidden="true"
              />
              <span class="node-name" data-test="ai-agent-pool-node-name">
                {{ node.name || node.id || '—' }}
              </span>
              <el-tag
                size="small"
                :type="node.online ? 'success' : 'info'"
                :disable-transitions="true"
                data-test="ai-agent-pool-node-status"
                :data-online="node.online ? 'true' : 'false'"
                :data-status="node.status ?? ''"
              >
                {{ node.online ? '在线' : '离线' }}
              </el-tag>
              <span
                v-if="node.status"
                class="raw-badge"
                data-test="ai-agent-pool-node-raw-status"
              >
                {{ node.status }}
              </span>
              <span
                class="kind-chip"
                :class="nodeKindMeta(node).tagClass"
                data-test="ai-agent-pool-node-kind"
                :data-kind="nodeKind(node)"
              >
                {{ nodeKindMeta(node).label }}
              </span>
            </div>

            <div class="agent-card__meta">
              <span>
                活跃任务
                <b class="node-active-jobs" data-test="ai-agent-pool-node-active-jobs">
                  {{ activeJobsText(node) }}
                </b>
                / {{ slotCapOf(node) }} 槽位
              </span>
              <span>·</span>
              <span>
                心跳
                <span
                  class="node-heartbeat"
                  data-test="ai-agent-pool-node-heartbeat"
                  :data-empty="node.lastHeartbeatAt ? 'false' : 'true'"
                >
                  {{ heartbeatText(node) }}
                </span>
              </span>
                <span>·</span>
                <span class="node-concurrency">
                  并发
                  <span class="node-concurrency__limit" data-test="ai-agent-pool-node-concurrency">
                    / {{ maxConcurrencyValue(node) }}
                  </span>
                </span>
                <span>·</span>
                <span
                  data-test="ai-agent-pool-node-heartbeat-status"
                  :data-status="node.heartbeatStatus ?? ''"
                >
                  {{ heartbeatStatusText(node) }}
                </span>
              </div>

              <div class="agent-card__policy">
                <div class="node-policy" data-test="ai-agent-pool-node-window">
                  <span>{{ scheduleWindowLabel(node) }}</span>
                  <el-tag
                    v-if="node.scheduleWindow"
                    size="small"
                    :type="node.withinScheduleWindow === false ? 'warning' : 'success'"
                    :disable-transitions="true"
                  >
                    {{ node.withinScheduleWindow === false ? '窗口外' : '窗口内' }}
                  </el-tag>
                </div>
                <div
                  v-if="node.nightAutoAdvance"
                  class="node-sub"
                  data-test="ai-agent-pool-node-night-auto"
                >
                  夜间自动推进：已开启
                </div>
                <div class="node-sub" data-test="ai-agent-pool-node-config-sync">
                  {{ configSyncText(node) }}
                </div>
              </div>

              <div
                v-if="node.drainMode"
                class="node-override"
                data-test="ai-agent-pool-node-drain"
              >
                排空中（暂停领单）
              </div>

            <div
              v-if="node.name && node.id && node.name !== node.id"
              class="node-sub"
              data-test="ai-agent-pool-node-id"
            >
              {{ node.id }}
            </div>

            <div
              v-if="node.manualOverride"
              class="node-override"
              data-test="ai-agent-pool-node-override"
              :data-override="node.manualOverride"
              :data-override-by="node.manualOverrideBy ?? ''"
            >
              {{ overrideText(node) }}
            </div>
            <div
              v-if="node.manualOverrideReason"
              class="node-sub"
              data-test="ai-agent-pool-node-override-reason"
            >
              原因：{{ node.manualOverrideReason }}
            </div>
            <div
              v-if="node.manualOverrideAt"
              class="node-sub"
              data-test="ai-agent-pool-node-override-at"
            >
              覆盖时间：{{ formatAiDateTime(node.manualOverrideAt) }}
            </div>

            <div
              class="node-capabilities"
              data-test="ai-agent-pool-node-capabilities"
              :title="capabilitiesText(node)"
            >
              {{ capabilitiesText(node) }}
            </div>

            <div
              v-if="actionErrors[node.id]"
              class="node-action-error"
              role="alert"
              data-test="ai-agent-pool-action-error"
            >
              {{ actionErrors[node.id] }}
            </div>
          </div>

          <!-- 右侧操作按钮 -->
          <div class="agent-card__actions">
            <div v-if="editable" class="node-actions">
              <el-button
                v-if="canForce(node, 'OFFLINE')"
                size="small"
                :disabled="pendingAction !== null"
                :loading="isPending(node, 'OFFLINE')"
                data-test="ai-agent-pool-force-offline"
                @click="changeManualOverride(node, 'OFFLINE')"
              >
                强制下线
              </el-button>
              <el-button
                v-if="node.manualOverride"
                size="small"
                type="warning"
                plain
                :disabled="pendingAction !== null"
                :loading="isPending(node, 'CLEAR')"
                data-test="ai-agent-pool-cancel-override"
                @click="changeManualOverride(node, 'CLEAR')"
              >
                取消手动覆盖
              </el-button>
              <span
                v-if="(node.status ?? '').toUpperCase() === 'DISABLED' && !node.manualOverride"
                class="node-sub"
                data-test="ai-agent-pool-node-disabled-hint"
              >
                节点已禁用，无法手动覆盖
              </span>
            </div>
            <span
              v-else
              class="node-sub"
              data-test="ai-agent-pool-node-actions-readonly"
            >
              —
            </span>
          </div>
        </article>
          </div>
        </section>
      </div>

      <!-- 节点与接入码管理 -->
      <AiExecutorNodeManager
        :nodes="nodes"
        :editable="editable"
        title="接入码与节点管理"
        data-test="ai-agent-pool-node-manager"
        @changed="onNodeChanged"
        @deleted="onNodeDeleted"
        @refresh-nodes="refresh"
        @feature-disabled="onNodesFeatureDisabled"
      />
    </div>

    <div v-else class="state-block" data-test="ai-agent-pool-empty-data">
      <el-empty description="暂无 Agent 池数据" :image-size="72" />
    </div>
  </section>
</template>

<style scoped>
.ai-agent-pool-panel {
  background: var(--v3-surface);
  border-radius: var(--v3-r-card);
  box-shadow: 0 0 0 1px var(--v3-line);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 18px 20px;
  border-bottom: 1px solid var(--v3-line);
}

.panel__title {
  font-size: 15px;
  font-weight: 650;
  color: var(--v3-ink);
}

.panel__sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-3);
}

.panel__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.panel__body {
  padding: 18px 20px 20px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.readonly-hint {
  padding: 9px 12px;
  font-size: 12px;
  line-height: 18px;
  color: var(--v3-ink-2);
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-btn);
}

.state-block {
  padding: 28px 20px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 12px;
}

/* ---------- 顶部汇总条 ---------- */
.sum-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

.sum-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 13px 16px;
  border-radius: 14px;
  background: var(--v3-surface-2);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.sum-cell__label {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.stat-card__value {
  font-size: 24px;
  font-weight: 700;
  line-height: 1.15;
  letter-spacing: -0.02em;
  color: var(--v3-ink);
  font-variant-numeric: tabular-nums;
}

.sum-cell.is-ok .stat-card__value {
  color: var(--v3-ok);
}

.sum-cell.is-brand .stat-card__value {
  color: var(--v3-brand);
}

.sum-cell__combo {
  display: inline-flex;
  align-items: baseline;
  gap: 4px;
}

.sum-cell__combo small {
  font-size: 13px;
  color: var(--v3-ink-3);
}

/* ---------- 节点分组与形态色标 ---------- */
.agent-groups {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.agent-group__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.agent-group__count {
  font-size: 12px;
  font-weight: 650;
  color: var(--v3-ink-2);
}

.agent-group__desc {
  font-size: 11.5px;
  color: var(--v3-ink-3);
}

.kind-chip {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 99px;
  font-family: var(--font-mono);
  font-size: 11px;
  font-weight: 650;
  line-height: 16px;
  white-space: nowrap;
}

.kind-chip--legacy {
  background: rgba(var(--v3-rgb), 0.07);
  color: var(--v3-ink-3);
}

.kind-chip--per-agent {
  background: rgba(var(--v3-rgb), 0.1);
  color: var(--v3-brand);
}

.kind-chip--aggregate {
  background: rgba(15, 118, 110, 0.13);
  color: #0f766e;
}

.agent-group--aggregate .agent-card {
  box-shadow: 0 0 0 1px rgba(15, 118, 110, 0.35);
}

/* ---------- 2 列节点卡片网格 ---------- */
.agent-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}

.agent-card {
  display: grid;
  grid-template-columns: 70px minmax(0, 1fr) auto;
  gap: 16px;
  align-items: start;
  padding: 16px 18px;
  border-radius: var(--v3-r-card);
  background: var(--v3-surface);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.agent-card.is-off {
  background: var(--v3-off);
}

.slot-ring {
  position: relative;
  width: 70px;
  height: 70px;
  flex-shrink: 0;
}

.slot-ring svg {
  transform: rotate(-90deg);
}

.slot-ring__track {
  stroke: rgba(var(--v3-rgb), 0.1);
}

.slot-ring__pct {
  position: absolute;
  inset: 0;
  display: grid;
  place-items: center;
  font-size: 14px;
  font-weight: 700;
  color: var(--v3-ink);
  font-variant-numeric: tabular-nums;
}

.agent-card__info {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.agent-card__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.agent-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex-shrink: 0;
}

.agent-dot.is-ok {
  background: var(--v3-ok);
}

.agent-dot.is-off {
  background: var(--v3-ink-3);
}

.node-name {
  font-family: var(--font-mono);
  font-size: 13.5px;
  font-weight: 650;
  color: var(--v3-ink);
  overflow-wrap: anywhere;
}

.raw-badge {
  font-family: var(--font-mono);
  font-size: 11px;
  padding: 1px 7px;
  border-radius: 99px;
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-3);
}

.agent-card__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 6px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.agent-card__meta b {
  color: var(--v3-ink);
}

.node-sub {
  font-size: 11.5px;
  color: var(--v3-ink-3);
  overflow-wrap: anywhere;
}

.node-override {
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-warn);
  overflow-wrap: anywhere;
}

.node-capabilities {
  margin-top: 4px;
  padding: 6px 10px;
  border-radius: 9px;
  background: var(--v3-surface-2);
  font-size: 11.5px;
  line-height: 17px;
  color: var(--v3-ink-2);
  overflow-wrap: anywhere;
  word-break: break-word;
}

.agent-card__actions {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 6px;
}

.node-actions {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: 6px;
}

.node-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.node-action-error {
  margin-top: 4px;
  font-size: 11.5px;
  line-height: 17px;
  color: var(--v3-err);
  overflow-wrap: anywhere;
}

@media (max-width: 1100px) {
  .agent-grid {
    grid-template-columns: 1fr;
  }
}

.agent-card__policy {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
}

.node-concurrency {
  display: inline-flex;
  align-items: baseline;
  gap: 3px;
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.node-concurrency__limit {
  font-size: 11.5px;
  color: var(--v3-ink-3);
}

.node-policy {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12px;
  color: var(--v3-ink-2);
  white-space: nowrap;
}

@media (max-width: 760px) {
  .panel__head {
    flex-direction: column;
  }

  .sum-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .agent-card {
    grid-template-columns: 64px minmax(0, 1fr);
    padding: 14px;
  }

  .agent-card__actions {
    grid-column: 1 / -1;
    align-items: flex-start;
  }

  .node-actions {
    flex-direction: row;
    flex-wrap: wrap;
    align-items: center;
  }
}
</style>
