<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  aiStageLabel,
  assignAiJobNode,
  createAiIdempotencyKey,
  type AiExecutorNode,
  type AiJob,
} from '@/api/ai'
import {
  aiJobStatusText,
  aiJobStatusTone,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'

/**
 * 任务池人工指派 Agent 节点弹窗（STEADTRACK-44）。
 *
 * - 结合任务阶段（stage）与项目标识（projectKey）校验节点运行策略（allowedStages / projectTags / executionMode）
 *   以及节点状态（status / manualOverride / drainMode）；
 * - 兼容节点按「在线优先 + 节点名升序」排在前，不兼容节点展示明确原因标签并禁止选中/提交；
 * - QUEUED / PRECHECKING 原地更新指定节点；FAILED / CANCELED / WAITING_HUMAN 重新入队；
 * - 每次打开弹窗生成会话级幂等键，避免误双击重复入队。
 */
interface NodeCandidate {
  node: AiExecutorNode
  compatible: boolean
  reasons: string[]
}

const props = withDefaults(
  defineProps<{
    modelValue: boolean
    job: AiJob | null
    nodes: AiExecutorNode[]
    loadingNodes?: boolean
  }>(),
  { loadingNodes: false },
)

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'assigned', job: AiJob): void
  (e: 'feature-disabled'): void
}>()

const MAX_REASON_LENGTH = 500
const MAX_IDEMPOTENCY_KEY_LENGTH = 128

const selectedNode = ref('')
const reason = ref('')
const submitting = ref(false)
const submitError = ref('')
const sessionNonce = ref('')

function evaluateNodeCompatibility(node: AiExecutorNode, job: AiJob | null): NodeCandidate {
  const reasons: string[] = []
  const statusUpper = (node.status ?? '').trim().toUpperCase()
  const overrideUpper = (node.manualOverride ?? '').trim().toUpperCase()
  const runtimeConfig = node.runtimeConfig

  if (statusUpper === 'DISABLED') {
    reasons.push('节点已禁用')
  }
  if (overrideUpper === 'OFFLINE') {
    reasons.push('已手动强制下线')
  }
  if (node.drainMode === true) {
    reasons.push('排空中（暂停领单）')
  }
  if ((runtimeConfig?.executionMode ?? '').trim().toLowerCase() === 'inbox-queue') {
    reasons.push('仅人工收件箱模式')
  }

  const allowedStages = (runtimeConfig?.allowedStages ?? [])
    .map((stage) => String(stage).trim().toUpperCase())
    .filter(Boolean)
  const jobStage = (job?.stage ?? '').trim().toUpperCase()
  if (allowedStages.length > 0 && jobStage && !allowedStages.includes(jobStage)) {
    const allowedText = allowedStages.map((stage) => aiStageLabel(stage)).join('、')
    reasons.push(`阶段不匹配（仅支持：${allowedText}）`)
  }

  const projectTags = (runtimeConfig?.projectTags ?? [])
    .map((tag) => String(tag).trim().toUpperCase())
    .filter(Boolean)
  const jobProjectKey = (job?.projectKey ?? '').trim().toUpperCase()
  if (projectTags.length > 0 && jobProjectKey && !projectTags.includes(jobProjectKey)) {
    reasons.push(`项目不匹配（仅支持：${projectTags.join('、')}）`)
  }

  return {
    node,
    compatible: reasons.length === 0,
    reasons,
  }
}

const nodeCandidates = computed<NodeCandidate[]>(() => {
  return props.nodes
    .map((node) => evaluateNodeCompatibility(node, props.job))
    .sort((left, right) => {
      if (left.compatible !== right.compatible) {
        return left.compatible ? -1 : 1
      }
      if (left.node.online !== right.node.online) {
        return left.node.online ? -1 : 1
      }
      return left.node.name.localeCompare(right.node.name)
    })
})

const compatibleNodes = computed<AiExecutorNode[]>(() =>
  nodeCandidates.value.filter((item) => item.compatible).map((item) => item.node),
)

const selectedCandidate = computed<NodeCandidate | null>(
  () => nodeCandidates.value.find((item) => item.node.name === selectedNode.value) ?? null,
)

const selectedNodeEntity = computed<AiExecutorNode | null>(
  () => selectedCandidate.value?.node ?? null,
)

const isInPlaceUpdate = computed(() => {
  const status = props.job?.status
  return status === 'QUEUED' || status === 'PRECHECKING'
})

const modeHint = computed(() => {
  if (isInPlaceUpdate.value) {
    return '当前任务尚未开始执行，确认后将直接更新指定节点，仅目标节点可领取。'
  }
  return '当前任务处于已停止或等待人工状态，确认后将以指定节点重新入队创建新的任务尝试。'
})

const reasonTooLong = computed(() => reason.value.trim().length > MAX_REASON_LENGTH)

const confirmDisabled = computed(
  () =>
    submitting.value ||
    !props.job ||
    !selectedNode.value.trim() ||
    !selectedCandidate.value ||
    !selectedCandidate.value.compatible ||
    compatibleNodes.value.length === 0 ||
    reasonTooLong.value,
)

const idempotencyKey = computed(() => {
  const jobId = props.job?.id ?? 'none'
  const node = selectedNode.value.trim() || 'none'
  const raw = `${sessionNonce.value}-${jobId}-${node}`
  return raw.length <= MAX_IDEMPOTENCY_KEY_LENGTH
    ? raw
    : raw.slice(0, MAX_IDEMPOTENCY_KEY_LENGTH)
})

function pickDefaultNode(): string {
  const list = compatibleNodes.value
  if (list.length === 0) {
    return ''
  }
  const currentTarget = props.job?.targetNode?.trim() ?? ''
  if (currentTarget && list.some((node) => node.name === currentTarget)) {
    return currentTarget
  }
  const firstOnline = list.find((node) => node.online)
  return firstOnline?.name ?? list[0]?.name ?? ''
}

watch(
  [() => props.modelValue, () => props.job?.id],
  ([visible]) => {
    if (!visible) {
      return
    }
    selectedNode.value = pickDefaultNode()
    reason.value = ''
    submitError.value = ''
    sessionNonce.value = createAiIdempotencyKey('assign')
  },
  { immediate: true },
)

watch(compatibleNodes, () => {
  if (!props.modelValue) {
    return
  }
  if (!selectedNode.value || !compatibleNodes.value.some((n) => n.name === selectedNode.value)) {
    selectedNode.value = pickDefaultNode()
  }
})

function readCapabilityText(node: AiExecutorNode, keys: readonly string[]): string {
  const capabilities = node.capabilities
  if (!capabilities || typeof capabilities !== 'object') {
    return ''
  }
  for (const key of keys) {
    const value = capabilities[key]
    if (typeof value === 'string' && value.trim()) {
      return value.trim()
    }
    if (typeof value === 'number' && Number.isFinite(value)) {
      return String(value)
    }
  }
  return ''
}

function nodeMetaSummary(node: AiExecutorNode): string {
  const parts: string[] = []
  const client = readCapabilityText(node, ['client', 'agent', 'tool'])
  const platform = readCapabilityText(node, ['platform', 'os', 'arch'])
  const hostname = readCapabilityText(node, ['hostname', 'host'])
  const version = readCapabilityText(node, ['version'])
  if (client) {
    parts.push(`客户端：${client}`)
  }
  if (platform) {
    parts.push(`平台：${platform}`)
  }
  if (hostname) {
    parts.push(`主机：${hostname}`)
  }
  if (version) {
    parts.push(`版本：${version}`)
  }
  const allowedStages = node.runtimeConfig?.allowedStages
  if (Array.isArray(allowedStages) && allowedStages.length > 0) {
    parts.push(`允许阶段：${allowedStages.map((item) => aiStageLabel(item)).join('、')}`)
  } else {
    const stages = node.capabilities?.stages
    if (Array.isArray(stages) && stages.length > 0) {
      parts.push(`阶段：${stages.map((item) => String(item)).join('、')}`)
    }
  }
  const projectTags = node.runtimeConfig?.projectTags
  if (Array.isArray(projectTags) && projectTags.length > 0) {
    parts.push(`项目标签：${projectTags.map((item) => String(item)).join('、')}`)
  }
  const active = Number(node.activeJobs)
  parts.push(`活跃任务：${Number.isFinite(active) && active >= 0 ? active : 0}`)
  return parts.join(' · ')
}

function close(): void {
  if (submitting.value) {
    return
  }
  emit('update:modelValue', false)
}

function onVisibleChange(value: boolean): void {
  if (value) {
    emit('update:modelValue', true)
  } else {
    close()
  }
}

async function confirmAssign(): Promise<void> {
  const job = props.job
  if (confirmDisabled.value || !job || !selectedCandidate.value?.compatible) {
    return
  }
  submitting.value = true
  submitError.value = ''
  try {
    const trimmedReason = reason.value.trim()
    const result = await assignAiJobNode(job.id, {
      targetNode: selectedNode.value.trim(),
      reason: trimmedReason || null,
      idempotencyKey: idempotencyKey.value,
    })
    emit('assigned', result)
    emit('update:modelValue', false)
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      emit('feature-disabled')
      emit('update:modelValue', false)
      return
    }
    submitError.value = resolveAiErrorMessage(error, '指派执行节点失败，请稍后重试')
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    title="指派 Agent 节点"
    width="560px"
    :close-on-click-modal="false"
    :close-on-press-escape="!submitting"
    append-to-body
    @update:model-value="onVisibleChange"
  >
    <div v-if="job" class="assign" data-test="ai-assign-dialog">
      <div class="assign__summary" data-test="ai-assign-job-summary">
        <div class="assign__job-line">
          <span class="assign__item-key">{{ job.itemKey }}</span>
          <span class="assign__job-title">{{ job.itemTitle || '（未命名）' }}</span>
          <span class="assign__job-id">任务 #{{ job.id }}</span>
        </div>
        <div class="assign__badges">
          <el-tag
            size="small"
            :type="aiJobStatusTone(job.status)"
            :disable-transitions="true"
          >
            {{ aiJobStatusText(job.status) }}
          </el-tag>
          <span class="assign__pill">{{ job.stageLabel || aiStageLabel(job.stage) }}</span>
          <span v-if="job.projectKey" class="assign__pill" data-test="ai-assign-project-key">
            项目：{{ job.projectKey }}
          </span>
          <span v-if="job.targetNode" class="assign__pill" data-test="ai-assign-current-target">
            当前指定：{{ job.targetNode }}
          </span>
        </div>
      </div>

      <p class="assign__hint" data-test="ai-assign-mode-hint">{{ modeHint }}</p>

      <div class="assign__field">
        <span class="assign__label">选择目标 Agent 节点</span>

        <div v-if="loadingNodes && nodeCandidates.length === 0" class="assign__state" data-test="ai-assign-nodes-loading">
          正在加载 Agent 节点列表…
        </div>

        <div
          v-else-if="nodeCandidates.length === 0"
          class="assign__empty"
          data-test="ai-assign-nodes-empty"
        >
          暂无 Agent 节点；请先在「Agent 池」中接入并启用节点。
        </div>

        <template v-else>
          <div
            v-if="compatibleNodes.length === 0"
            class="assign__empty"
            data-test="ai-assign-no-compatible"
          >
            当前任务阶段 / 项目暂无兼容的可用节点；请先在「Agent 池」中调整节点策略或启用节点后再指派。
          </div>

          <div class="node-options" data-test="ai-assign-node-list">
            <label
              v-for="item in nodeCandidates"
              :key="item.node.id"
              class="node-option"
              :class="{
                'node-option--active': item.compatible && selectedNode === item.node.name,
                'node-option--incompatible': !item.compatible,
              }"
              data-test="ai-assign-node-option"
              :data-node-name="item.node.name"
              :data-compatible="item.compatible ? 'true' : 'false'"
            >
              <input
                v-model="selectedNode"
                type="radio"
                name="ai-assign-target-node"
                :value="item.node.name"
                :disabled="submitting || !item.compatible"
                :data-test="`ai-assign-node-radio-${item.node.name}`"
              />
              <div class="node-option__body">
                <div class="node-option__head">
                  <span class="node-option__name" data-test="ai-assign-node-name">{{ item.node.name }}</span>
                  <el-tag
                    size="small"
                    :type="item.node.online ? 'success' : 'info'"
                    :disable-transitions="true"
                    data-test="ai-assign-node-online"
                    :data-online="item.node.online ? 'true' : 'false'"
                  >
                    {{ item.node.online ? '在线' : '离线' }}
                  </el-tag>
                  <span
                    v-if="job.targetNode === item.node.name"
                    class="node-option__current"
                    data-test="ai-assign-node-current"
                  >
                    当前指定
                  </span>
                </div>
                <div
                  v-if="!item.compatible"
                  class="node-option__reasons"
                  data-test="ai-assign-node-incompatible-reasons"
                >
                  <el-tag
                    v-for="reasonText in item.reasons"
                    :key="reasonText"
                    size="small"
                    type="danger"
                    :disable-transitions="true"
                    data-test="ai-assign-node-incompatible-tag"
                  >
                    {{ reasonText }}
                  </el-tag>
                </div>
                <div class="node-option__meta" data-test="ai-assign-node-meta">
                  {{ nodeMetaSummary(item.node) }}
                </div>
              </div>
            </label>
          </div>
        </template>

        <div
          v-if="selectedCandidate && selectedCandidate.compatible && selectedNodeEntity && !selectedNodeEntity.online"
          class="assign__offline-notice"
          data-test="ai-assign-offline-notice"
        >
          所选节点当前处于离线状态；指派成功后任务会等待该节点重新上线并自动领取。
        </div>
      </div>

      <label class="assign__field">
        <span class="assign__label">指派备注（可选）</span>
        <textarea
          v-model="reason"
          class="assign__textarea"
          rows="2"
          placeholder="填写指派原因或给执行节点的说明（可选，最多 500 字）"
          :disabled="submitting"
          data-test="ai-assign-reason"
        />
        <span v-if="reasonTooLong" class="assign__error-text" data-test="ai-assign-reason-error">
          备注不能超过 {{ MAX_REASON_LENGTH }} 字
        </span>
      </label>

      <el-alert
        v-if="submitError"
        type="error"
        show-icon
        :closable="false"
        :title="submitError"
        data-test="ai-assign-error"
      />
    </div>

    <template #footer>
      <div class="assign__footer">
        <el-button :disabled="submitting" data-test="ai-assign-cancel" @click="close">
          取消
        </el-button>
        <el-button
          type="primary"
          :disabled="confirmDisabled"
          :loading="submitting"
          data-test="ai-assign-confirm"
          @click="confirmAssign"
        >
          确认指派
        </el-button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.assign {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.assign__summary {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.assign__job-line {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 6px;
}

.assign__item-key {
  font-size: 12px;
  font-weight: 600;
  color: var(--brand-700);
}

.assign__job-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--n-900);
}

.assign__job-id {
  font-size: 11px;
  color: var(--n-400);
}

.assign__badges {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.assign__pill {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  font-size: 11px;
  color: var(--n-600);
  background: var(--n-100);
  border-radius: var(--r-full);
}

.assign__hint {
  margin: 0;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-600);
}

.assign__field {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.assign__label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.assign__state,
.assign__empty {
  padding: 10px 12px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-600);
  background: var(--n-50);
  border: 1px dashed var(--n-300);
  border-radius: var(--r-sm);
}

.node-options {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 260px;
  overflow-y: auto;
}

.node-option {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 10px;
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-sm);
  cursor: pointer;
  transition: border-color 0.15s ease, background 0.15s ease;
}

.node-option:hover {
  border-color: var(--brand-300);
}

.node-option--active {
  border-color: var(--brand-400);
  background: var(--brand-50);
}

.node-option--incompatible {
  cursor: not-allowed;
  opacity: 0.72;
  background: var(--n-50);
  border-color: var(--n-200);
}

.node-option--incompatible:hover {
  border-color: var(--n-200);
}

.node-option__reasons {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

.node-option input {
  margin-top: 3px;
}

.node-option__body {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
  flex: 1;
}

.node-option__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.node-option__name {
  font-size: 13px;
  font-weight: 600;
  color: var(--n-900);
}

.node-option__current {
  padding: 0 6px;
  font-size: 11px;
  color: var(--brand-700);
  background: var(--brand-100, var(--n-100));
  border-radius: var(--r-full);
}

.node-option__meta {
  font-size: 11.5px;
  line-height: 17px;
  color: var(--n-500);
  overflow-wrap: anywhere;
}

.assign__offline-notice {
  padding: 7px 10px;
  font-size: 11.5px;
  line-height: 17px;
  color: var(--warning-text);
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-sm);
}

.assign__textarea {
  width: 100%;
  box-sizing: border-box;
  padding: 7px 9px;
  font-size: 12.5px;
  line-height: 18px;
  color: var(--n-800);
  background: var(--n-0);
  border: 1px solid var(--n-300);
  border-radius: var(--r-sm);
  resize: vertical;
}

.assign__error-text {
  font-size: 11.5px;
  color: var(--el-color-danger);
}

.assign__footer {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}
</style>
