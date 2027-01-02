<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  AI_STAGE_LABELS,
  AI_STAGE_ORDER,
  createAiExecutorEnrollCode,
  createAiExecutorNode,
  deleteAiExecutorNode,
  listAiExecutorEnrollCodes,
  revokeAiExecutorEnrollCode,
  rotateAiExecutorNodeToken,
  updateAiExecutorNode,
  type AiExecutorAgentClass,
  type AiExecutorApiProtocol,
  type AiExecutorEnrollCode,
  type AiExecutorEnrollCodeCreated,
  type AiExecutorNode,
  type AiExecutorNodeCreateRequest,
  type AiExecutorNodeTokenRotated,
  type AiExecutorNodeUpdateRequest,
  type AiNodeCliEngine,
  type AiNodeDeliveryStrategy,
  type AiNodeExecutionMode,
  type AiNodeReasoningEffort,
  type AiNodeRuntimeConfig,
  type AiNodeWorkRootPolicy,
  type AiStage,
  type ExecutorNodeAgentView,
} from '@/api/ai'
import {
  AI_NODE_KIND_META,
  aiNodeKind,
  isAiErrorCode,
  resolveAiErrorMessage,
  type AiNodeKind,
} from '@/features/ai/aiFormat'
import { formatDateTime } from '@/features/project/projectFormat'

/**
 * 远程 Agent 节点管理（管理员）。
 *
 * 架构说明：REMOTE_AGENT 采用「节点主动接入（Pull）模式」。
 * - 服务端不需要也不保存远程节点的 IP / 域名；
 * - 远程节点（如 win-runner-01、worker-02）运行 steadtrack-ai-executor，配置 STEADTRACK_BASE_URL 与节点 Token，
 *   主动访问 /api/v1/ai/executor/* 接口上报心跳（hostname/platform/version/stages）并拉取任务。
 * - 创建 / 编辑 / 启用禁用 / 删除均直接调用节点 CRUD 接口；
 * - 禁用与删除前必须二次确认并说明影响；
 * - Token 仅以密码框录入：创建必填 16–256，编辑留空表示不修改，永不回填已有 Token；
 * - 节点响应本身不含 token，列表与能力摘要也不展示 token；
 * - 7001 通过 feature-disabled 通知父面板降级为功能未启用状态。
 */
const props = withDefaults(
  defineProps<{
    nodes: AiExecutorNode[]
    editable?: boolean
    title?: string
  }>(),
  { editable: false, title: '执行器节点配置' },
)

const emit = defineEmits<{
  (e: 'changed', node: AiExecutorNode): void
  (e: 'deleted', nodeId: string): void
  (e: 'refresh-nodes'): void
  (e: 'feature-disabled'): void
}>()

const SENSITIVE_CAPABILITY_KEY = /token|secret|password|credential|authorization|api[-_]?key/i
const MAX_CAPABILITY_KEYS = 8
const ENROLL_ENDPOINT = '/api/v1/ai/executor/enroll'
const ENROLL_GUIDE_ENDPOINT = '/api/v1/ai/executor/enroll/guide'
const ENROLL_DAEMON_PS1_ENDPOINT = '/api/v1/ai/executor/enroll/daemon.ps1'
const ENROLL_DAEMON_SH_ENDPOINT = '/api/v1/ai/executor/enroll/daemon.sh'
const HEARTBEAT_ENDPOINT = '/api/v1/ai/executor/heartbeat'
const CLAIM_ENDPOINT = '/api/v1/ai/executor/claim'
const EVENTS_ENDPOINT = '/api/v1/ai/executor/jobs/{id}/events'
const COMPLETE_ENDPOINT = '/api/v1/ai/executor/jobs/{id}/complete'

const ENROLL_TTL_OPTIONS: ReadonlyArray<{ value: number; label: string }> = [
  { value: 10, label: '10 分钟' },
  { value: 30, label: '30 分钟' },
  { value: 120, label: '2 小时' },
  { value: 1440, label: '24 小时' },
]

const SCHEDULE_WINDOW_PRESETS: ReadonlyArray<{ value: string; label: string }> = [
  { value: '', label: '全天（24 小时允许）' },
  { value: '22:00-08:00', label: '夜间无人值守（22:00-08:00）' },
  { value: '09:00-18:00', label: '日间工作窗口（09:00-18:00）' },
  { value: '20:00-07:00', label: '晚间窗口（20:00-07:00）' },
]

const EXECUTION_MODE_OPTIONS: ReadonlyArray<{ value: '' | AiNodeExecutionMode; label: string }> = [
  { value: '', label: '默认（无人值守 auto-exec）' },
  { value: 'auto-exec', label: 'auto-exec（无人值守自动领单）' },
  { value: 'inbox-queue', label: 'inbox-queue（人工队列，暂停自动领单）' },
]

const CLI_ENGINE_OPTIONS: ReadonlyArray<{ value: '' | AiNodeCliEngine; label: string }> = [
  { value: '', label: '跟随节点本机默认' },
  { value: 'agy', label: 'agy（Antigravity CLI）' },
  { value: 'claude', label: 'claude（Claude Code CLI）' },
  { value: 'codex', label: 'codex（Codex CLI）' },
]

const REASONING_EFFORT_OPTIONS: ReadonlyArray<{ value: AiNodeReasoningEffort; label: string }> = [
  { value: 'auto', label: '/effort auto（默认）' },
  { value: 'low', label: 'low（轻量）' },
  { value: 'medium', label: 'medium（均衡）' },
  { value: 'high', label: 'high（深度）' },
  { value: 'xhigh', label: 'xhigh（极深）' },
]

const DELIVERY_STRATEGY_OPTIONS: ReadonlyArray<{ value: '' | AiNodeDeliveryStrategy; label: string }> = [
  { value: '', label: '跟随项目策略' },
  { value: 'PUSH_ONLY', label: '仅推送分支' },
  { value: 'CREATE_MR', label: '自动创建 MR 待审' },
  { value: 'AUTO_MERGE_PREVIEW', label: '门禁通过后自动合并到预览' },
]

const WORK_ROOT_POLICY_OPTIONS: ReadonlyArray<{ value: '' | AiNodeWorkRootPolicy; label: string }> = [
  { value: '', label: '默认（自动关联或克隆）' },
  { value: 'AUTO', label: 'AUTO（存在即关联、缺失自动拉取）' },
  { value: 'EXISTING_ONLY', label: 'EXISTING_ONLY（仅复用本地已有目录）' },
]

const API_PROTOCOL_OPTIONS: ReadonlyArray<{ value: AiExecutorApiProtocol; label: string }> = [
  { value: 'LEGACY', label: 'LEGACY（旧版协议）' },
  { value: 'REGENT', label: 'REGENT（regent 协议）' },
]

const AGENT_CLASS_OPTIONS: ReadonlyArray<{ value: '' | AiExecutorAgentClass; label: string }> = [
  { value: '', label: '不覆盖' },
  { value: 'main', label: 'main' },
  { value: 'assistant', label: 'assistant' },
  { value: 'subagent', label: 'subagent' },
  { value: 'subtask', label: 'subtask' },
]

const ENROLL_MAX_USES_LIMIT = 64
const ENROLL_MAX_USES_DEFAULT = 64

const MERGE_RUNS_OPTIONS: ReadonlyArray<{ value: '' | 'true' | 'false'; label: string }> = [
  { value: '', label: '默认（按阶段白名单自动判定）' },
  { value: 'true', label: '允许领取发布运行' },
  { value: 'false', label: '禁止领取发布运行（仅普通开发任务）' },
]

const SCHEDULE_WINDOW_REGEX = /^(\d{2}):(\d{2})\s*-\s*(\d{2}):(\d{2})$/
const CREDENTIAL_REF_REGEX = /^[A-Za-z_][A-Za-z0-9_.-]{0,63}$/
const SUSPECT_SECRET_PREFIX = /^(glpat-|ghp_|gho_|github_pat_|sk-|xox[baprs]-|bearer\s)/i

const steadtrackBaseUrl = computed<string>(() => {
  if (typeof window !== 'undefined' && window.location?.origin) {
    return window.location.origin
  }
  return String(import.meta.env.VITE_PUBLIC_BASE_URL ?? '').trim()
})

interface NodeFormState {
  name: string
  token: string
  capabilitiesText: string
  maxConcurrency: number
  scheduleWindow: string
  scheduleTimezone: string
  nightAutoAdvance: boolean
  drainMode: boolean
  executionMode: '' | AiNodeExecutionMode
  cliEngine: '' | AiNodeCliEngine
  defaultModel: string
  reasoningEffort: AiNodeReasoningEffort
  jobTimeoutMinutes: string
  maxRetries: string
  retryBackoffSeconds: string
  allowedStages: AiStage[]
  mergeRunsEnabled: '' | 'true' | 'false'
  projectTagsText: string
  qualityGatesText: string
  deliveryStrategy: '' | AiNodeDeliveryStrategy
  workRootPolicy: '' | AiNodeWorkRootPolicy
  credentialRef: string
  apiProtocol: AiExecutorApiProtocol
  agentClass: '' | AiExecutorAgentClass
}

interface PlatformSnapshot {
  maxConcurrency: number
  scheduleWindow: string
  scheduleTimezone: string
  nightAutoAdvance: boolean
  drainMode: boolean
  allowReleaseRuns: boolean
  runtimeConfigJson: string
  apiProtocol: AiExecutorApiProtocol
  agentClass: '' | AiExecutorAgentClass
}

function defaultFormState(): NodeFormState {
  return {
    name: '',
    token: '',
    capabilitiesText: '',
    maxConcurrency: 1,
    scheduleWindow: '',
    scheduleTimezone: 'Asia/Shanghai',
    nightAutoAdvance: false,
    drainMode: false,
    executionMode: '',
    cliEngine: '',
    defaultModel: '',
    reasoningEffort: 'auto',
    jobTimeoutMinutes: '',
    maxRetries: '',
    retryBackoffSeconds: '',
    allowedStages: [],
    mergeRunsEnabled: '',
    projectTagsText: '',
    qualityGatesText: '',
    deliveryStrategy: '',
    workRootPolicy: '',
    credentialRef: '',
    apiProtocol: 'LEGACY',
    agentClass: '',
  }
}

const localUpdates = reactive<Record<string, AiExecutorNode>>({})
const localDeletedIds = reactive<Record<string, true>>({})
const localCreatedNodes = ref<AiExecutorNode[]>([])

const formOpen = ref(false)
const editingId = ref<string | null>(null)
const form = reactive<NodeFormState>(defaultFormState())
const initialCapabilitiesText = ref('')
const initialPlatformSnapshot = ref<PlatformSnapshot | null>(null)
const formError = ref('')
const actionError = ref('')
const formSubmitting = ref(false)
const pendingActionId = ref<string | null>(null)
// 轮换后的新 Token 仅在此临时展示一次，不写入节点对象 / store，关闭即清空。
const rotatedToken = ref<AiExecutorNodeTokenRotated | null>(null)
const rotateTargetId = ref<string | null>(null)

// 一键接入码（STEADTRACK-40）状态
const enrollFormOpen = ref(false)
const enrollSubmitting = ref(false)
const enrollLoading = ref(false)
const enrollRevokingId = ref<string | null>(null)
const enrollError = ref('')
const enrollForm = reactive<{ nodeName: string; ttlMinutes: number; maxUses: number }>({
  nodeName: '',
  ttlMinutes: 30,
  maxUses: ENROLL_MAX_USES_DEFAULT,
})
const createdEnroll = ref<AiExecutorEnrollCodeCreated | null>(null)
const enrollCodes = ref<AiExecutorEnrollCode[]>([])
const enrollRecordsOpen = ref(false)
const showEnrollHistory = ref(false)
const enrollStatusFilter = ref<'ALL' | 'ACTIVE' | 'USED' | 'REVOKED' | 'EXPIRED'>('ALL')
const enrollPage = ref(1)
const ENROLL_PAGE_SIZE = 10
const ENROLL_POLL_INTERVAL_MS = 5000
let enrollPollTimer: ReturnType<typeof setInterval> | null = null

const activeEnrollCount = computed(
  () => enrollCodes.value.filter((item) => String(item.status ?? '').toUpperCase() === 'ACTIVE').length,
)

const historyEnrollCount = computed(() =>
  Math.max(0, enrollCodes.value.length - activeEnrollCount.value),
)

const visibleInlineEnrollCodes = computed<AiExecutorEnrollCode[]>(() =>
  showEnrollHistory.value
    ? enrollCodes.value
    : enrollCodes.value.filter((item) => String(item.status ?? '').toUpperCase() === 'ACTIVE'),
)

const filteredEnrollCodes = computed<AiExecutorEnrollCode[]>(() => {
  if (enrollStatusFilter.value === 'ALL') {
    return enrollCodes.value
  }
  return enrollCodes.value.filter(
    (item) => String(item.status ?? '').toUpperCase() === enrollStatusFilter.value,
  )
})

const pagedEnrollCodes = computed<AiExecutorEnrollCode[]>(() => {
  const start = (enrollPage.value - 1) * ENROLL_PAGE_SIZE
  return filteredEnrollCodes.value.slice(start, start + ENROLL_PAGE_SIZE)
})

watch(enrollStatusFilter, () => {
  enrollPage.value = 1
})

function stopEnrollPolling(): void {
  if (enrollPollTimer !== null) {
    clearInterval(enrollPollTimer)
    enrollPollTimer = null
  }
}

function startEnrollPolling(): void {
  if (enrollPollTimer !== null || !props.editable) {
    return
  }
  enrollPollTimer = setInterval(() => {
    void pollEnrollCodes()
  }, ENROLL_POLL_INTERVAL_MS)
}

async function pollEnrollCodes(): Promise<void> {
  if (!props.editable) {
    stopEnrollPolling()
    return
  }
  try {
    const previousById = new Map(enrollCodes.value.map((item) => [item.id, item]))
    const list = await listAiExecutorEnrollCodes()
    const nextList = Array.isArray(list) ? list : []
    enrollCodes.value = nextList

    let newlyJoinedNode = ''
    const currentCreated = createdEnroll.value
    if (currentCreated) {
      const matched = nextList.find((item) => item.id === currentCreated.id)
      if (
        matched &&
        (matched.usedCount > currentCreated.usedCount ||
          String(matched.status ?? '').toUpperCase() === 'USED')
      ) {
        newlyJoinedNode = matched.usedByNodeName || currentCreated.defaultNodeName || '新节点'
        createdEnroll.value = null
      }
    }

    if (!newlyJoinedNode) {
      for (const item of nextList) {
        const prev = previousById.get(item.id)
        if (prev && item.usedCount > prev.usedCount) {
          newlyJoinedNode = item.usedByNodeName || item.defaultNodeName || '新节点'
          break
        }
      }
    }

    if (newlyJoinedNode) {
      emit('refresh-nodes')
      ElMessage.success(`节点「${newlyJoinedNode}」已接入成功，已自动刷新节点列表`)
    }

    const stillWaiting =
      Boolean(createdEnroll.value) ||
      nextList.some((item) => String(item.status ?? '').toUpperCase() === 'ACTIVE')
    if (!stillWaiting) {
      stopEnrollPolling()
    }
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      stopEnrollPolling()
      emit('feature-disabled')
    }
  }
}

watch(
  () => [props.editable, createdEnroll.value?.id, activeEnrollCount.value] as const,
  ([editable, createdId, activeCount]) => {
    if (editable && (createdId || activeCount > 0)) {
      startEnrollPolling()
    } else {
      stopEnrollPolling()
    }
  },
)

onBeforeUnmount(() => {
  stopEnrollPolling()
})

const enrollUrl = computed<string>(() => `${steadtrackBaseUrl.value}${ENROLL_ENDPOINT}`)

const displayNodes = computed<AiExecutorNode[]>(() => {
  const list: AiExecutorNode[] = []
  const seen = new Set<string>()
  for (const node of props.nodes) {
    if (localDeletedIds[node.id]) {
      continue
    }
    const current = localUpdates[node.id] ?? node
    list.push(current)
    seen.add(current.id)
  }
  for (const node of localCreatedNodes.value) {
    if (localDeletedIds[node.id] || seen.has(node.id)) {
      continue
    }
    list.push(localUpdates[node.id] ?? node)
    seen.add(node.id)
  }
  for (const node of Object.values(localUpdates)) {
    if (localDeletedIds[node.id] || seen.has(node.id)) {
      continue
    }
    list.push(node)
    seen.add(node.id)
  }
  return list
})

function clearRecord(record: Record<string, unknown>): void {
  for (const key of Object.keys(record)) {
    delete record[key]
  }
}

// 父级刷新配置后以最新 props 为准，清空本地乐观覆盖。
watch(
  () => props.nodes,
  () => {
    clearRecord(localUpdates)
    clearRecord(localDeletedIds)
    localCreatedNodes.value = []
  },
)

watch(
  () => props.editable,
  (editable) => {
    if (!editable) {
      formOpen.value = false
      editingId.value = null
      formError.value = ''
      form.token = ''
      actionError.value = ''
      enrollFormOpen.value = false
      createdEnroll.value = null
      enrollError.value = ''
      enrollCodes.value = []
      rotatedToken.value = null
      rotateTargetId.value = null
      return
    }
    void loadEnrollCodes()
  },
  { immediate: true },
)

async function loadEnrollCodes(): Promise<void> {
  if (!props.editable) {
    return
  }
  enrollLoading.value = true
  try {
    const list = await listAiExecutorEnrollCodes()
    enrollCodes.value = Array.isArray(list) ? list : []
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      emit('feature-disabled')
      return
    }
    // 列表加载失败不阻塞节点管理主流程，仅记录轻量提示。
    enrollError.value = resolveAiErrorMessage(error, '加载接入码记录失败')
  } finally {
    enrollLoading.value = false
  }
}

function openEnrollForm(): void {
  if (!props.editable || enrollSubmitting.value) {
    return
  }
  enrollError.value = ''
  enrollForm.nodeName = ''
  enrollForm.ttlMinutes = 30
  enrollForm.maxUses = ENROLL_MAX_USES_DEFAULT
  enrollFormOpen.value = true
}

function closeEnrollForm(): void {
  if (enrollSubmitting.value) {
    return
  }
  enrollFormOpen.value = false
  enrollError.value = ''
}

function clearCreatedEnroll(): void {
  createdEnroll.value = null
}

function enrollStatusLabel(status: string): string {
  switch (String(status ?? '').toUpperCase()) {
    case 'ACTIVE':
      return '生效中'
    case 'USED':
      return '已使用'
    case 'REVOKED':
      return '已撤销'
    case 'EXPIRED':
      return '已过期'
    default:
      return status || '未知'
  }
}

function enrollStatusTagType(status: string): 'success' | 'info' | 'warning' | 'danger' {
  switch (String(status ?? '').toUpperCase()) {
    case 'ACTIVE':
      return 'success'
    case 'USED':
      return 'info'
    case 'REVOKED':
      return 'warning'
    case 'EXPIRED':
      return 'danger'
    default:
      return 'info'
  }
}

async function submitEnrollCode(): Promise<void> {
  if (!props.editable || enrollSubmitting.value) {
    return
  }
  enrollError.value = ''
  const trimmedName = enrollForm.nodeName.trim()
  if (trimmedName.length > 64) {
    enrollError.value = '预设节点名称不能超过 64 个字符'
    return
  }
  enrollSubmitting.value = true
  try {
    const created = await createAiExecutorEnrollCode({
      nodeName: trimmedName || null,
      ttlMinutes: enrollForm.ttlMinutes,
      maxUses: enrollForm.maxUses,
    })
    createdEnroll.value = created
    enrollFormOpen.value = false
    enrollCodes.value = [
      {
        id: created.id,
        codePrefix: created.codePrefix,
        defaultNodeName: created.defaultNodeName,
        status: created.status,
        maxUses: created.maxUses,
        usedCount: created.usedCount,
        usedByNodeId: null,
        usedByNodeName: null,
        usedAt: null,
        expiresAt: created.expiresAt,
        createdBy: null,
        createdAt: created.createdAt,
      },
      ...enrollCodes.value.filter((item) => item.id !== created.id),
    ]
    ElMessage.success('随机接入码已生成，请复制发给对应的 Agent 工具窗口')
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      enrollFormOpen.value = false
      emit('feature-disabled')
      return
    }
    enrollError.value = resolveAiErrorMessage(error, '生成接入码失败，请稍后重试')
  } finally {
    enrollSubmitting.value = false
  }
}

async function revokeEnroll(item: AiExecutorEnrollCode): Promise<void> {
  if (!props.editable || enrollRevokingId.value) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `撤销接入码「${item.codePrefix}」后，Agent 工具将无法再使用它完成接入。确定撤销？`,
      '撤销接入码？',
      {
        type: 'warning',
        confirmButtonText: '确认撤销',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  enrollRevokingId.value = item.id
  enrollError.value = ''
  try {
    const updated = await revokeAiExecutorEnrollCode(item.id)
    enrollCodes.value = enrollCodes.value.map((row) =>
      row.id === updated.id ? { ...row, ...updated } : row,
    )
    if (createdEnroll.value?.id === updated.id) {
      createdEnroll.value = null
    }
    ElMessage.success(`接入码「${item.codePrefix}」已撤销`)
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      emit('feature-disabled')
      return
    }
    enrollError.value = resolveAiErrorMessage(error, '撤销接入码失败，请稍后重试')
  } finally {
    enrollRevokingId.value = null
  }
}

function isNodeDisabled(node: AiExecutorNode): boolean {
  return String(node.status ?? '').toUpperCase() === 'DISABLED'
}

function nodeStatusLabel(node: AiExecutorNode): string {
  if (isNodeDisabled(node)) {
    return '已禁用'
  }
  return node.online ? '在线' : '离线'
}

function nodeStatusTagType(node: AiExecutorNode): 'success' | 'info' | 'danger' {
  if (isNodeDisabled(node)) {
    return 'info'
  }
  return node.online ? 'success' : 'danger'
}

function nodeName(node: AiExecutorNode): string {
  return node.name?.trim() || node.id
}

function readCapabilityString(node: AiExecutorNode, key: string): string {
  const value = node.capabilities?.[key]
  return typeof value === 'string' ? value.trim() : ''
}

function nodeHostSummary(node: AiExecutorNode): { primary: string; secondary: string } {
  const hostname = readCapabilityString(node, 'hostname')
  const platform = readCapabilityString(node, 'platform')
  const version = readCapabilityString(node, 'version')
  const client = readCapabilityString(node, 'client')
  const primaryParts = [hostname, platform].filter(Boolean)
  const secondaryParts = [client, version ? `v${version.replace(/^v/i, '')}` : ''].filter(Boolean)
  return {
    primary: primaryParts.length > 0 ? primaryParts.join(' · ') : '等待首次心跳',
    secondary: secondaryParts.join(' · '),
  }
}

function nodeHeartbeatText(node: AiExecutorNode): string {
  if (!node.lastHeartbeatAt) {
    return '从未心跳'
  }
  return formatDateTime(node.lastHeartbeatAt)
}

function nodeMaxConcurrency(node: AiExecutorNode): number {
  const value = Number(node.maxConcurrency)
  return Number.isFinite(value) && value >= 1 ? Math.trunc(value) : 1
}

function nodeProtocol(node: AiExecutorNode): AiExecutorApiProtocol {
  return String(node.apiProtocol ?? '').trim().toUpperCase() === 'REGENT' ? 'REGENT' : 'LEGACY'
}

function nodeProtocolTagType(node: AiExecutorNode): 'primary' | 'info' {
  return nodeProtocol(node) === 'REGENT' ? 'primary' : 'info'
}

function nodeKind(node: AiExecutorNode): AiNodeKind {
  return aiNodeKind(node)
}

function nodeRegentMode(node: AiExecutorNode): string | null {
  const kind = aiNodeKind(node)
  return kind === 'LEGACY' ? null : AI_NODE_KIND_META[kind].label
}

function nodeAgentClass(node: AiExecutorNode): string {
  return (node.agentClass ?? '').trim() || '—'
}

function nodeEffectiveConcurrency(node: AiExecutorNode): number {
  const value = Number(node.effectiveMaxConcurrency)
  return Number.isFinite(value) && value >= 1 ? Math.trunc(value) : nodeMaxConcurrency(node)
}

function nodeLastClaimText(node: AiExecutorNode): string {
  return node.lastClaimAt ? formatDateTime(node.lastClaimAt) : '—'
}

function capabilityText(value: unknown): string {
  return typeof value === 'string' ? value.trim() : ''
}

function capabilityNumber(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return Math.trunc(value)
  }
  if (typeof value === 'string' && value.trim() !== '') {
    const parsed = Number(value)
    if (Number.isFinite(parsed)) {
      return Math.trunc(parsed)
    }
  }
  return null
}

function capabilityStringList(value: unknown): string[] | null {
  if (!Array.isArray(value)) {
    return null
  }
  const list = value.map((item) => String(item ?? '').trim()).filter(Boolean)
  return list.length > 0 ? list : null
}

/** agent 能力视图：优先 agents[]，为空时回退节点顶层 capabilities 的 model/contextWindow/thinkingLevels。 */
function nodeAgentViews(node: AiExecutorNode): ExecutorNodeAgentView[] {
  if (Array.isArray(node.agents) && node.agents.length > 0) {
    return node.agents
  }
  const caps = node.capabilities ?? {}
  const agentId = capabilityText(caps.agentId)
  const model = capabilityText(caps.model)
  const contextWindow = capabilityNumber(caps.contextWindow)
  const thinkingLevels = capabilityStringList(caps.thinkingLevels)
  const defaultThinkingLevel = capabilityText(caps.defaultThinkingLevel) || null
  const agentClass = capabilityText(caps.agentClass) || capabilityText(caps.class) || null
  const maxConcurrency = capabilityNumber(caps.maxConcurrency)
  const stages = capabilityStringList(caps.stages)
  if (
    !agentId &&
    !model &&
    contextWindow === null &&
    !thinkingLevels &&
    !defaultThinkingLevel &&
    !agentClass &&
    maxConcurrency === null
  ) {
    return []
  }
  return [
    {
      agentId: agentId || '—',
      model: model || null,
      contextWindow,
      thinkingLevels,
      defaultThinkingLevel,
      agentClass,
      adapter: capabilityText(caps.adapter) || null,
      transport: capabilityText(caps.transport) || null,
      stages,
      maxConcurrency,
      version: capabilityText(caps.version) || null,
      status: capabilityText(caps.status) || '—',
    },
  ]
}

function agentThinkingText(agent: ExecutorNodeAgentView): string {
  const levels = agent.thinkingLevels ?? []
  if (levels.length === 0) {
    return agent.defaultThinkingLevel ? `默认 ${agent.defaultThinkingLevel}` : '—'
  }
  const base = levels.join('/')
  return agent.defaultThinkingLevel ? `${base}（默认 ${agent.defaultThinkingLevel}）` : base
}

function agentStatusTagType(status: string): 'success' | 'warning' | 'info' {
  switch (String(status ?? '').trim().toUpperCase()) {
    case 'ACTIVE':
      return 'success'
    case 'STALE':
      return 'warning'
    default:
      return 'info'
  }
}

function agentContextText(agent: ExecutorNodeAgentView): string {
  return agent.contextWindow !== null && agent.contextWindow !== undefined
    ? String(agent.contextWindow)
    : '—'
}

function nodeScheduleWindowLabel(node: AiExecutorNode): string {
  const windowText = (node.scheduleWindow ?? '').trim()
  return windowText || '全天'
}

function nodePolicySummary(node: AiExecutorNode): string {
  const rc = node.runtimeConfig
  if (!rc) {
    return ''
  }
  const parts: string[] = []
  if (rc.executionMode === 'inbox-queue') {
    parts.push('人工队列')
  }
  if (rc.cliEngine) {
    parts.push(`引擎 ${rc.cliEngine}`)
  }
  if (rc.defaultModel) {
    parts.push(rc.defaultModel)
  }
  if (rc.reasoningEffort) {
    parts.push(`effort:${rc.reasoningEffort}`)
  }
  if (rc.jobTimeoutMinutes) {
    parts.push(`超时 ${rc.jobTimeoutMinutes}m`)
  }
  if (rc.deliveryStrategy) {
    const labelMap: Record<AiNodeDeliveryStrategy, string> = {
      PUSH_ONLY: '仅推送分支',
      CREATE_MR: '自动建 MR',
      AUTO_MERGE_PREVIEW: '自动合并预览',
    }
    parts.push(labelMap[rc.deliveryStrategy] ?? rc.deliveryStrategy)
  }
  if (rc.projectTags && rc.projectTags.length > 0) {
    parts.push(`项目:${rc.projectTags.join('/')}`)
  }
  if (rc.qualityGates && rc.qualityGates.length > 0) {
    parts.push(`门禁:${rc.qualityGates.join('/')}`)
  }
  return parts.join(' · ')
}

function nodeConfigSyncBadge(node: AiExecutorNode): {
  label: string
  type: 'success' | 'warning' | 'info'
  detail: string
} {
  const desired = node.configVersion !== undefined && node.configVersion !== null
    ? String(node.configVersion)
    : '1'
  const applied = node.appliedConfigVersion !== undefined && node.appliedConfigVersion !== null
    ? String(node.appliedConfigVersion)
    : ''
  const appliedCfg = node.appliedConfig ?? {}
  const appliedParts: string[] = []
  if (typeof appliedCfg.maxConcurrency === 'number') {
    appliedParts.push(`并发 ${appliedCfg.maxConcurrency}`)
  }
  if (typeof appliedCfg.scheduleWindow === 'string' && appliedCfg.scheduleWindow.trim()) {
    appliedParts.push(`窗口 ${appliedCfg.scheduleWindow.trim()}`)
  } else if ('scheduleWindow' in appliedCfg && appliedCfg.scheduleWindow === null) {
    appliedParts.push('窗口 全天')
  }
  if (typeof appliedCfg.cliEngine === 'string' && appliedCfg.cliEngine.trim()) {
    appliedParts.push(`引擎 ${appliedCfg.cliEngine.trim()}`)
  }
  if (appliedCfg.drainMode === true) {
    appliedParts.push('排空中')
  }
  const detail = appliedParts.length > 0 ? `生效：${appliedParts.join(' · ')}` : ''
  if (!applied) {
    return { label: `期望 v${desired} · 待节点上报`, type: 'info', detail }
  }
  if (node.configSynced || applied === desired) {
    return { label: `v${desired} 已热生效`, type: 'success', detail }
  }
  return { label: `期望 v${desired} / 已生效 v${applied}`, type: 'warning', detail }
}

function applyWindowPreset(preset: string): void {
  form.scheduleWindow = preset
}

function toggleAllowedStage(stage: AiStage): void {
  if (form.allowedStages.includes(stage)) {
    form.allowedStages = form.allowedStages.filter((item) => item !== stage)
  } else {
    form.allowedStages = AI_STAGE_ORDER.filter(
      (item) => item === stage || form.allowedStages.includes(item),
    )
  }
}

function resetFormState(next: NodeFormState): void {
  Object.assign(form, next)
}

function parseTagList(raw: string, upper: boolean): string[] {
  const items = raw
    .split(/[,，\s]+/)
    .map((item) => item.trim())
    .filter(Boolean)
    .map((item) => (upper ? item.toUpperCase() : item))
  return Array.from(new Set(items))
}

function buildRuntimeConfigFromForm(): { value: AiNodeRuntimeConfig; error?: string } {
  const rc: AiNodeRuntimeConfig = {}
  if (form.executionMode) {
    rc.executionMode = form.executionMode
  }
  if (form.cliEngine) {
    rc.cliEngine = form.cliEngine
  }
  const model = form.defaultModel.trim()
  if (model) {
    if (model.length > 100) {
      return { value: {}, error: '默认模型名称不能超过 100 个字符' }
    }
    rc.defaultModel = model
  }
  rc.reasoningEffort = form.reasoningEffort
  const timeoutText = form.jobTimeoutMinutes.trim()
  if (timeoutText) {
    const parsed = Number(timeoutText)
    if (!Number.isInteger(parsed) || parsed < 1 || parsed > 1440) {
      return { value: {}, error: '单任务最大超时时间需为 1–1440 的整数（分钟）' }
    }
    rc.jobTimeoutMinutes = parsed
  }
  const retriesText = form.maxRetries.trim()
  if (retriesText) {
    const parsed = Number(retriesText)
    if (!Number.isInteger(parsed) || parsed < 0 || parsed > 10) {
      return { value: {}, error: '节点自动重试次数需为 0–10 的整数' }
    }
    rc.maxRetries = parsed
  }
  const backoffText = form.retryBackoffSeconds.trim()
  if (backoffText) {
    const parsed = Number(backoffText)
    if (!Number.isInteger(parsed) || parsed < 1 || parsed > 3600) {
      return { value: {}, error: '重试退避秒数需为 1–3600 的整数' }
    }
    rc.retryBackoffSeconds = parsed
  }
  if (form.allowedStages.length > 0 && form.allowedStages.length < AI_STAGE_ORDER.length) {
    rc.allowedStages = [...form.allowedStages]
  }
  if (form.mergeRunsEnabled === 'true') {
    rc.releaseRunsEnabled = true
  } else if (form.mergeRunsEnabled === 'false') {
    rc.releaseRunsEnabled = false
  }
  const projectTags = parseTagList(form.projectTagsText, true)
  if (projectTags.length > 0) {
    rc.projectTags = projectTags
  }
  const qualityGates = parseTagList(form.qualityGatesText, false)
  if (qualityGates.length > 0) {
    rc.qualityGates = qualityGates
  }
  if (form.deliveryStrategy) {
    rc.deliveryStrategy = form.deliveryStrategy
  }
  if (form.workRootPolicy) {
    rc.workRootPolicy = form.workRootPolicy
  }
  const credRef = form.credentialRef.trim()
  if (credRef) {
    if (SUSPECT_SECRET_PREFIX.test(credRef) || !CREDENTIAL_REF_REGEX.test(credRef)) {
      return {
        value: {},
        error: '凭据引用别名仅允许环境变量或 Secret 名称，严禁填写明文密钥',
      }
    }
    rc.credentialRef = credRef
  }
  return { value: rc }
}

function validateScheduleWindow(raw: string): string | null {
  const trimmed = raw.trim()
  if (!trimmed || /^(all|24x7|24h|00:00-24:00)$/i.test(trimmed)) {
    return null
  }
  const match = SCHEDULE_WINDOW_REGEX.exec(trimmed)
  if (!match) {
    return '执行时段格式需为 HH:mm-HH:mm（例如 22:00-08:00），全天请留空'
  }
  const sh = Number(match[1])
  const sm = Number(match[2])
  const eh = Number(match[3])
  const em = Number(match[4])
  const endIs24 = eh === 24 && em === 0
  if (sh > 23 || sm > 59 || (!endIs24 && (eh > 23 || em > 59))) {
    return '执行时段小时/分钟超出合法范围'
  }
  if (sh * 60 + sm === (endIs24 ? 24 * 60 : eh * 60 + em)) {
    return '执行时段开始与结束时间不能相同，全天请留空'
  }
  return null
}

function capabilitiesSummary(node: AiExecutorNode): string {
  const caps = node.capabilities ?? {}
  const keys = Object.keys(caps)
  if (keys.length === 0) {
    return '未配置'
  }
  const parts: string[] = []
  if (Array.isArray(caps.stages) && caps.stages.length > 0) {
    const stages = caps.stages.map((item) => String(item)).filter(Boolean)
    if (stages.length > 0) {
      parts.push(`阶段: ${stages.join(' / ')}`)
    }
  }
  if (caps.claude === true) {
    parts.push('Claude CLI')
  }
  if (caps.supportsCancel === true) {
    parts.push('支持取消')
  }
  const handled = new Set(['stages', 'claude', 'supportsCancel', 'hostname', 'platform', 'version', 'client'])
  const extraKeys = keys.filter((key) => !handled.has(key))
  if (extraKeys.length > 0) {
    const visible = extraKeys
      .slice(0, MAX_CAPABILITY_KEYS)
      .map((key) => (SENSITIVE_CAPABILITY_KEY.test(key) ? `${key}（已脱敏）` : key))
    const suffix = extraKeys.length > MAX_CAPABILITY_KEYS ? ` 等 ${extraKeys.length} 项` : ''
    parts.push(`${visible.join('、')}${suffix}`)
  }
  if (parts.length === 0) {
    return '已上报基础信息'
  }
  return parts.join(' · ')
}

function buildConfigTemplate(name?: string): string {
  const nodeNameValue = name?.trim() || '<你的节点名称，例如 win-runner-01 / worker-02>'
  return [
    `STEADTRACK_BASE_URL=${steadtrackBaseUrl.value}`,
    `STEADTRACK_EXECUTOR_NODE_NAME=${nodeNameValue}`,
    'STEADTRACK_EXECUTOR_TOKEN=<创建或重置节点时填写的 Token>',
    'GITLAB_BASE_URL=https://gitlab.example.com',
    'GITLAB_DEV_TOKEN=<GitLab 开发 Token>',
    'TLS_VERIFY=true',
    'GIT_SSL_VERIFY=true',
  ].join('\n')
}

async function copyText(text: string, label: string): Promise<void> {
  try {
    if (typeof navigator !== 'undefined' && navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text)
    } else {
      throw new Error('clipboard unavailable')
    }
    ElMessage.success(`${label}已复制`)
  } catch {
    ElMessage.warning(`当前浏览器不支持自动复制，请手动复制${label}`)
  }
}

function openCreate(): void {
  if (!props.editable || formSubmitting.value) {
    return
  }
  editingId.value = null
  resetFormState(defaultFormState())
  initialCapabilitiesText.value = ''
  initialPlatformSnapshot.value = {
    maxConcurrency: 1,
    scheduleWindow: '',
    scheduleTimezone: 'Asia/Shanghai',
    nightAutoAdvance: false,
    drainMode: false,
    allowReleaseRuns: true,
    runtimeConfigJson: '{}',
    apiProtocol: 'LEGACY',
    agentClass: '',
  }
  formError.value = ''
  actionError.value = ''
  formOpen.value = true
}

function openEdit(node: AiExecutorNode): void {
  if (!props.editable || formSubmitting.value) {
    return
  }
  const hasCapabilities = node.capabilities && Object.keys(node.capabilities).length > 0
  const capsText = hasCapabilities ? JSON.stringify(node.capabilities, null, 2) : ''
  const rc = node.runtimeConfig ?? {}
  const rcReleaseRuns = rc.releaseRunsEnabled ?? rc.mergeRunsEnabled
  const mergeRunsEnabledValue: '' | 'true' | 'false' =
    node.allowReleaseRuns === false || rcReleaseRuns === false
      ? 'false'
      : rcReleaseRuns === true
        ? 'true'
        : ''
  const nextState: NodeFormState = {
    name: node.name ?? '',
    // 已有 Token 绝不回填；用户仅需重置时填写新值。
    token: '',
    capabilitiesText: capsText,
    maxConcurrency: nodeMaxConcurrency(node),
    scheduleWindow: (node.scheduleWindow ?? '').trim(),
    scheduleTimezone: (node.scheduleTimezone ?? '').trim() || 'Asia/Shanghai',
    nightAutoAdvance: Boolean(node.nightAutoAdvance),
    drainMode: Boolean(node.drainMode),
    executionMode: rc.executionMode ?? '',
    cliEngine: rc.cliEngine ?? '',
    defaultModel: rc.defaultModel ?? '',
    reasoningEffort: rc.reasoningEffort || 'auto',
    jobTimeoutMinutes:
      rc.jobTimeoutMinutes !== undefined && rc.jobTimeoutMinutes !== null
        ? String(rc.jobTimeoutMinutes)
        : '',
    maxRetries:
      rc.maxRetries !== undefined && rc.maxRetries !== null ? String(rc.maxRetries) : '',
    retryBackoffSeconds:
      rc.retryBackoffSeconds !== undefined && rc.retryBackoffSeconds !== null
        ? String(rc.retryBackoffSeconds)
        : '',
    allowedStages: Array.isArray(rc.allowedStages) ? [...rc.allowedStages] : [],
    mergeRunsEnabled: mergeRunsEnabledValue,
    projectTagsText: Array.isArray(rc.projectTags) ? rc.projectTags.join(', ') : '',
    qualityGatesText: Array.isArray(rc.qualityGates) ? rc.qualityGates.join(', ') : '',
    deliveryStrategy: rc.deliveryStrategy ?? '',
    workRootPolicy: rc.workRootPolicy ?? '',
    credentialRef: rc.credentialRef ?? '',
    apiProtocol: nodeProtocol(node),
    agentClass: (node.agentClass ?? '') as '' | AiExecutorAgentClass,
  }
  editingId.value = node.id
  resetFormState(nextState)
  initialCapabilitiesText.value = capsText
  const builtInitial = buildRuntimeConfigFromForm()
  initialPlatformSnapshot.value = {
    maxConcurrency: nextState.maxConcurrency,
    scheduleWindow: nextState.scheduleWindow,
    scheduleTimezone: nextState.scheduleTimezone,
    nightAutoAdvance: nextState.nightAutoAdvance,
    drainMode: nextState.drainMode,
    allowReleaseRuns: nextState.mergeRunsEnabled !== 'false',
    runtimeConfigJson: JSON.stringify(builtInitial.value),
    apiProtocol: nextState.apiProtocol,
    agentClass: nextState.agentClass,
  }
  formError.value = ''
  actionError.value = ''
  formOpen.value = true
}

function closeForm(): void {
  if (formSubmitting.value) {
    return
  }
  formOpen.value = false
  editingId.value = null
  resetFormState(defaultFormState())
  initialCapabilitiesText.value = ''
  initialPlatformSnapshot.value = null
  formError.value = ''
}

function parseCapabilities(
  text: string,
): { value?: Record<string, unknown>; error?: string } {
  const trimmed = text.trim()
  if (!trimmed) {
    return {}
  }
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed)
  } catch {
    return { error: '能力配置不是合法 JSON，请检查格式' }
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { error: '能力配置必须是 JSON 对象（例如 {"stages":["CODING"]}）' }
  }
  return { value: parsed as Record<string, unknown> }
}

function validateForm(isEdit: boolean): { name: string; token: string } | null {
  const name = form.name.trim()
  if (!name) {
    formError.value = '请输入节点名称'
    return null
  }
  if (name.length > 64) {
    formError.value = '节点名称长度需在 1–64 个字符之间'
    return null
  }
  const token = form.token.trim()
  if (!isEdit && !token) {
    formError.value = '请输入接入 Token'
    return null
  }
  if (token && (token.length < 16 || token.length > 256)) {
    formError.value = '接入 Token 长度需在 16–256 个字符之间'
    return null
  }
  return { name, token }
}

async function submitForm(): Promise<void> {
  if (!props.editable || formSubmitting.value) {
    return
  }
  formError.value = ''
  actionError.value = ''
  const isEdit = Boolean(editingId.value)
  const fields = validateForm(isEdit)
  if (!fields) {
    return
  }
  const capsResult = parseCapabilities(form.capabilitiesText)
  if (capsResult.error) {
    formError.value = capsResult.error
    return
  }
  const maxConcurrency = Number(form.maxConcurrency)
  if (!Number.isInteger(maxConcurrency) || maxConcurrency < 1 || maxConcurrency > 10) {
    formError.value = '节点并发上限需在 1–10 之间'
    return
  }
  const windowError = validateScheduleWindow(form.scheduleWindow)
  if (windowError) {
    formError.value = windowError
    return
  }
  const runtimeResult = buildRuntimeConfigFromForm()
  if (runtimeResult.error) {
    formError.value = runtimeResult.error
    return
  }
  const trimmedWindow = form.scheduleWindow.trim()
  const trimmedTimezone = form.scheduleTimezone.trim() || 'Asia/Shanghai'
  const runtimeJson = JSON.stringify(runtimeResult.value)
  const allowReleaseRuns = form.mergeRunsEnabled !== 'false'
  const baseline = initialPlatformSnapshot.value ?? {
    maxConcurrency: 1,
    scheduleWindow: '',
    scheduleTimezone: 'Asia/Shanghai',
    nightAutoAdvance: false,
    drainMode: false,
    allowReleaseRuns: true,
    runtimeConfigJson: '{}',
    apiProtocol: 'LEGACY' as AiExecutorApiProtocol,
    agentClass: '' as '' | AiExecutorAgentClass,
  }
  const capsChanged =
    form.capabilitiesText.trim() !== initialCapabilitiesText.value.trim()
  formSubmitting.value = true
  try {
    if (isEdit && editingId.value) {
      const payload: AiExecutorNodeUpdateRequest = { name: fields.name }
      if (fields.token) {
        payload.token = fields.token
      }
      if (capsChanged) {
        payload.capabilities = capsResult.value ?? {}
      }
      if (maxConcurrency !== baseline.maxConcurrency) {
        payload.maxConcurrency = maxConcurrency
      }
      if (trimmedWindow !== baseline.scheduleWindow) {
        payload.scheduleWindow = trimmedWindow
      }
      if (trimmedTimezone !== baseline.scheduleTimezone) {
        payload.scheduleTimezone = trimmedTimezone
      }
      if (form.nightAutoAdvance !== baseline.nightAutoAdvance) {
        payload.nightAutoAdvance = form.nightAutoAdvance
      }
      if (form.drainMode !== baseline.drainMode) {
        payload.drainMode = form.drainMode
      }
      if (allowReleaseRuns !== baseline.allowReleaseRuns) {
        payload.allowReleaseRuns = allowReleaseRuns
      }
      if (runtimeJson !== baseline.runtimeConfigJson) {
        payload.runtimeConfig = runtimeResult.value
      }
      if (form.apiProtocol !== baseline.apiProtocol) {
        payload.apiProtocol = form.apiProtocol
      }
      if (form.agentClass !== baseline.agentClass) {
        payload.agentClass = form.agentClass || null
      }
      const updated = await updateAiExecutorNode(editingId.value, payload)
      localUpdates[updated.id] = updated
      emit('changed', updated)
      ElMessage.success(`节点「${nodeName(updated)}」已更新`)
    } else {
      const payload: AiExecutorNodeCreateRequest = {
        name: fields.name,
        token: fields.token,
      }
      if (capsResult.value !== undefined) {
        payload.capabilities = capsResult.value
      }
      if (maxConcurrency !== 1) {
        payload.maxConcurrency = maxConcurrency
      }
      if (trimmedWindow) {
        payload.scheduleWindow = trimmedWindow
      }
      if (trimmedTimezone !== 'Asia/Shanghai') {
        payload.scheduleTimezone = trimmedTimezone
      }
      if (form.nightAutoAdvance) {
        payload.nightAutoAdvance = true
      }
      if (form.drainMode) {
        payload.drainMode = true
      }
      if (!allowReleaseRuns) {
        payload.allowReleaseRuns = false
      }
      if (runtimeJson !== '{}') {
        payload.runtimeConfig = runtimeResult.value
      }
      if (form.apiProtocol !== 'LEGACY') {
        payload.apiProtocol = form.apiProtocol
      }
      if (form.agentClass) {
        payload.agentClass = form.agentClass
      }
      const created = await createAiExecutorNode(payload)
      localCreatedNodes.value = [...localCreatedNodes.value, created]
      localUpdates[created.id] = created
      emit('changed', created)
      ElMessage.success(`节点「${nodeName(created)}」已创建`)
    }
    formOpen.value = false
    editingId.value = null
    resetFormState(defaultFormState())
    initialCapabilitiesText.value = ''
    initialPlatformSnapshot.value = null
    formError.value = ''
  } catch (error) {
    if (isAiErrorCode(error, 7001)) {
      formOpen.value = false
      emit('feature-disabled')
      return
    }
    formError.value = resolveAiErrorMessage(
      error,
      isEdit ? '更新执行器节点失败，请稍后重试' : '创建执行器节点失败，请稍后重试',
    )
  } finally {
    formSubmitting.value = false
    if (!formOpen.value) {
      form.token = ''
    }
  }
}

function handleActionError(error: unknown, fallback: string): void {
  if (isAiErrorCode(error, 7001)) {
    emit('feature-disabled')
    return
  }
  actionError.value = resolveAiErrorMessage(error, fallback)
}

async function toggleDrain(node: AiExecutorNode): Promise<void> {
  if (!props.editable || pendingActionId.value || formSubmitting.value) {
    return
  }
  const nextDrain = !node.drainMode
  const name = nodeName(node)
  pendingActionId.value = node.id
  actionError.value = ''
  try {
    const updated = await updateAiExecutorNode(node.id, { drainMode: nextDrain })
    localUpdates[updated.id] = updated
    emit('changed', updated)
    ElMessage.success(
      nextDrain
        ? `节点「${name}」已开启排空模式，当前任务完成后不再领新单`
        : `节点「${name}」已恢复正常领单`,
    )
  } catch (error) {
    handleActionError(
      error,
      nextDrain ? '开启排空模式失败，请稍后重试' : '恢复领单失败，请稍后重试',
    )
  } finally {
    pendingActionId.value = null
  }
}

async function toggleNode(node: AiExecutorNode): Promise<void> {
  if (!props.editable || pendingActionId.value || formSubmitting.value) {
    return
  }
  const disabling = !isNodeDisabled(node)
  const name = nodeName(node)
  if (disabling) {
    try {
      await ElMessageBox.confirm(
        `禁用节点「${name}」后，调度器将不再向该节点派发新任务；如仍有远程执行需求，相关任务可能等待或失败。禁用后可随时重新启用。确定禁用？`,
        '禁用执行器节点？',
        {
          type: 'warning',
          confirmButtonText: '确认禁用',
          cancelButtonText: '取消',
        },
      )
    } catch {
      return
    }
  }
  pendingActionId.value = node.id
  actionError.value = ''
  try {
    const updated = await updateAiExecutorNode(node.id, { enabled: !disabling })
    localUpdates[updated.id] = updated
    emit('changed', updated)
    ElMessage.success(disabling ? `节点「${name}」已禁用` : `节点「${name}」已启用`)
  } catch (error) {
    handleActionError(
      error,
      disabling ? '禁用执行器节点失败，请稍后重试' : '启用执行器节点失败，请稍后重试',
    )
  } finally {
    pendingActionId.value = null
  }
}

async function rotateNodeToken(node: AiExecutorNode): Promise<void> {
  if (!props.editable || pendingActionId.value || formSubmitting.value) {
    return
  }
  const name = nodeName(node)
  try {
    await ElMessageBox.confirm(
      `轮换节点「${name}」的 Token 后，新 Token 仅展示一次，旧 Token 在 5 分钟宽限期内仍可使用；请立即保存新 Token 并更新该节点的 config.env。确定轮换？`,
      '轮换节点 Token？',
      {
        type: 'warning',
        confirmButtonText: '确认轮换',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  pendingActionId.value = node.id
  rotateTargetId.value = node.id
  actionError.value = ''
  try {
    const rotated = await rotateAiExecutorNodeToken(node.id)
    rotatedToken.value = rotated
    ElMessage.success(`节点「${name}」Token 已轮换，请立即复制保存新 Token（仅展示一次）`)
  } catch (error) {
    handleActionError(error, '轮换节点 Token 失败，请稍后重试')
  } finally {
    pendingActionId.value = null
    rotateTargetId.value = null
  }
}

function clearRotatedToken(): void {
  rotatedToken.value = null
}

/** 确认弹窗/关闭节点被删除时清理一次性 Token 展示。 */
function forgetRotatedTokenFor(nodeId: string): void {
  if (rotatedToken.value && String(rotatedToken.value.nodeId) === String(nodeId)) {
    rotatedToken.value = null
  }
}

async function removeNode(node: AiExecutorNode): Promise<void> {
  if (!props.editable || pendingActionId.value || formSubmitting.value) {
    return
  }
  const name = nodeName(node)
  try {
    await ElMessageBox.confirm(
      `删除节点「${name}」后不可恢复，该节点将无法再接入调度；历史任务记录保留但不再关联该节点。确定删除？`,
      '删除执行器节点？',
      {
        type: 'warning',
        confirmButtonText: '确认删除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  pendingActionId.value = node.id
  actionError.value = ''
  try {
    await deleteAiExecutorNode(node.id)
    localDeletedIds[node.id] = true
    delete localUpdates[node.id]
    localCreatedNodes.value = localCreatedNodes.value.filter((item) => item.id !== node.id)
    if (editingId.value === node.id) {
      formOpen.value = false
      editingId.value = null
    }
    emit('deleted', node.id)
    forgetRotatedTokenFor(node.id)
    ElMessage.success(`节点「${name}」已删除`)
  } catch (error) {
    handleActionError(error, '删除执行器节点失败，请稍后重试')
  } finally {
    pendingActionId.value = null
  }
}
</script>

<template>
  <section class="node-manager" data-test="ai-node-manager">
    <div class="node-manager__head">
      <div>
        <div class="node-manager__title">{{ title }}</div>
        <div class="node-manager__sub">
          采用<strong>节点主动接入（Pull）模式</strong>，无需在此填写远程节点 IP/域名；由节点上的
          <code>steadtrack-ai-executor</code> 主动连接 SteadTrack 服务端上报心跳并拉取任务。Token
          仅在创建或重置时填写，保存后不会回显。
        </div>
      </div>
      <div v-if="editable" class="node-manager__head-actions">
        <el-button
          size="small"
          data-test="ai-node-enroll-records-open"
          @click="enrollRecordsOpen = true"
        >
          接入码记录（{{ enrollCodes.length }}）
          <el-tag
            v-if="activeEnrollCount > 0"
            size="small"
            type="success"
            effect="plain"
            class="node-manager__active-badge"
          >
            生效中 {{ activeEnrollCount }}
          </el-tag>
        </el-button>
        <el-button
          size="small"
          type="primary"
          :disabled="enrollSubmitting || pendingActionId !== null"
          data-test="ai-node-enroll-open"
          @click="openEnrollForm"
        >
          生成接入码
        </el-button>
        <el-button
          size="small"
          :disabled="formSubmitting || pendingActionId !== null"
          data-test="ai-node-manager-create"
          @click="openCreate"
        >
          手动新增节点
        </el-button>
      </div>
    </div>

    <div class="node-manager__access" data-test="ai-node-manager-access">
      <div class="node-manager__access-row">
        <span class="node-manager__access-label">一键接入接口</span>
        <code class="node-manager__access-value" data-test="ai-node-manager-enroll-url">{{
          enrollUrl
        }}</code>
        <el-button
          size="small"
          text
          type="primary"
          data-test="ai-node-manager-copy-enroll-url"
          @click="copyText(enrollUrl, '接入接口地址')"
        >
          复制接口
        </el-button>
        <el-button
          size="small"
          text
          data-test="ai-node-manager-copy-url"
          @click="copyText(steadtrackBaseUrl, '服务地址')"
        >
          复制服务地址
        </el-button>
        <el-button
          size="small"
          text
          data-test="ai-node-manager-copy-template"
          @click="copyText(buildConfigTemplate(), 'config.env 模板')"
        >
          复制 config.env 模板
        </el-button>
      </div>
      <div class="node-manager__access-endpoints">
        <span>指南：<code>GET {{ ENROLL_GUIDE_ENDPOINT }}</code></span>
        <span>守护(Win)：<code>GET {{ ENROLL_DAEMON_PS1_ENDPOINT }}</code></span>
        <span>守护(Unix)：<code>GET {{ ENROLL_DAEMON_SH_ENDPOINT }}</code></span>
        <span>心跳：<code>POST {{ HEARTBEAT_ENDPOINT }}</code></span>
        <span>拉取：<code>POST {{ CLAIM_ENDPOINT }}</code></span>
        <span>事件：<code>POST {{ EVENTS_ENDPOINT }}</code></span>
        <span>回调：<code>POST {{ COMPLETE_ENDPOINT }}</code> / <code>fail</code></span>
      </div>
      <div class="node-manager__access-hint">
        推荐流程：点击<strong>「生成接入码」</strong>，将系统生成的<strong>接入接口 + 随机接入码</strong>直接发给
        Claude Code CLI、ZCode、DeepSeek Harness、Antigravity 等 Agent 工具窗口，工具会自动换取长期节点 Token、
        验证首次心跳并配置<strong>后台常驻心跳守护进程</strong>（防止节点超时自动下线）。手动配置
        <code>config.env</code>（<code>STEADTRACK_BASE_URL</code> / <code>STEADTRACK_EXECUTOR_NODE_NAME</code> /
        <code>STEADTRACK_EXECUTOR_TOKEN</code>）仍作为兜底方式保留。
      </div>
    </div>

    <div
      v-if="editable && enrollFormOpen"
      class="node-manager__form"
      data-test="ai-node-enroll-form"
    >
      <div class="node-manager__form-title">生成 Agent 工具随机接入码</div>
      <div class="node-manager__form-note">
        接入码仅以 SHA-256 哈希保存，明文与接入指令仅在生成后展示一次。一个接入码可注册多个节点（按不同节点计入使用次数），节点池默认上限
        {{ ENROLL_MAX_USES_LIMIT }}。
      </div>
      <div class="node-manager__grid node-manager__grid--three">
        <label class="node-field">
          <span class="node-field__label">预设节点名称（可选）</span>
          <el-input
            v-model="enrollForm.nodeName"
            maxlength="64"
            placeholder="留空则由 Agent 工具上报主机名"
            :disabled="enrollSubmitting"
            data-test="ai-node-enroll-name"
          />
        </label>
        <div class="node-field">
          <span class="node-field__label">有效期</span>
          <el-select
            v-model="enrollForm.ttlMinutes"
            :disabled="enrollSubmitting"
            data-test="ai-node-enroll-ttl"
          >
            <el-option
              v-for="option in ENROLL_TTL_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </div>
        <label class="node-field">
          <span class="node-field__label">最大使用次数</span>
          <el-input-number
            v-model="enrollForm.maxUses"
            :min="1"
            :max="ENROLL_MAX_USES_LIMIT"
            :disabled="enrollSubmitting"
            controls-position="right"
            data-test="ai-node-enroll-max-uses"
          />
          <span class="node-field__hint">
            默认 {{ ENROLL_MAX_USES_DEFAULT }}（节点池默认上限 {{ ENROLL_MAX_USES_LIMIT }}）；同一接入码可注册多个节点。
          </span>
        </label>
      </div>
      <el-alert
        v-if="enrollError"
        type="error"
        show-icon
        :closable="false"
        :title="enrollError"
        data-test="ai-node-enroll-error"
      />
      <div class="node-manager__form-actions">
        <el-button
          size="small"
          :disabled="enrollSubmitting"
          data-test="ai-node-enroll-cancel"
          @click="closeEnrollForm"
        >
          取消
        </el-button>
        <el-button
          size="small"
          type="primary"
          :loading="enrollSubmitting"
          data-test="ai-node-enroll-submit"
          @click="submitEnrollCode"
        >
          立即生成
        </el-button>
      </div>
    </div>

    <div
      v-if="editable && createdEnroll"
      class="node-manager__enroll-result"
      data-test="ai-node-enroll-result"
    >
      <div class="node-manager__enroll-result-head">
        <div>
          <div class="node-manager__form-title">接入码已生成（仅此次显示明文）</div>
          <div class="node-manager__meta">
            有效期至 {{ formatDateTime(createdEnroll.expiresAt) }} · 可用 {{ createdEnroll.maxUses }} 次
          </div>
        </div>
        <div class="node-manager__head-actions">
          <el-button
            size="small"
            type="primary"
            data-test="ai-node-enroll-copy-prompt"
            @click="copyText(createdEnroll.promptText, 'Agent 自动接入指令')"
          >
            复制 Agent 接入指令
          </el-button>
          <el-button size="small" text @click="clearCreatedEnroll">我已保存，收起</el-button>
        </div>
      </div>
      <div class="node-manager__access-row">
        <span class="node-manager__access-label">接入接口</span>
        <code class="node-manager__access-value">{{ createdEnroll.enrollUrl }}</code>
        <el-button
          size="small"
          text
          type="primary"
          @click="copyText(createdEnroll.enrollUrl, '接入接口')"
        >
          复制
        </el-button>
        <span class="node-manager__access-label">随机接入码</span>
        <code class="node-manager__access-value" data-test="ai-node-enroll-code">{{
          createdEnroll.code
        }}</code>
        <el-button
          size="small"
          text
          type="primary"
          data-test="ai-node-enroll-copy-code"
          @click="copyText(createdEnroll.code, '随机接入码')"
        >
          复制
        </el-button>
      </div>
      <el-input
        :model-value="createdEnroll.promptText"
        type="textarea"
        :rows="6"
        readonly
        class="node-manager__enroll-prompt"
        data-test="ai-node-enroll-prompt"
      />
    </div>

    <!-- 接入码精简区块：默认只展生效中凭证，历史凭证折叠展开 -->
    <div v-if="editable && enrollCodes.length > 0" class="enroll-inline" data-test="ai-node-enroll-inline">
      <div class="enroll-inline__head">
        <span class="enroll-inline__title">
          生效中接入码（{{ activeEnrollCount }}）
        </span>
        <button
          v-if="historyEnrollCount > 0"
          type="button"
          class="enroll-inline__toggle"
          data-test="ai-node-enroll-history-toggle"
          @click="showEnrollHistory = !showEnrollHistory"
        >
          {{ showEnrollHistory ? '收起历史凭证' : `显示历史凭证 (${historyEnrollCount})` }}
        </button>
      </div>
      <div v-if="visibleInlineEnrollCodes.length === 0" class="enroll-inline__empty">
        当前没有生效中的接入码，点击「生成接入码」创建新凭证。
      </div>
      <div v-else class="enroll-inline__list">
        <div
          v-for="item in visibleInlineEnrollCodes"
          :key="item.id"
          class="enroll-inline__row"
          data-test="ai-node-enroll-inline-row"
        >
          <code class="mono">{{ item.codePrefix }}</code>
          <span>{{ item.defaultNodeName || '自动命名' }}</span>
          <el-tag size="small" :type="enrollStatusTagType(item.status)" effect="plain">
            {{ enrollStatusLabel(item.status) }}
          </el-tag>
          <span class="node-manager__meta">{{ item.usedCount }}/{{ item.maxUses }} 次</span>
          <span class="node-manager__meta">过期 {{ formatDateTime(item.expiresAt) }}</span>
          <el-button
            v-if="String(item.status).toUpperCase() === 'ACTIVE'"
            size="small"
            text
            type="danger"
            :loading="enrollRevokingId === item.id"
            @click="revokeEnroll(item)"
          >
            撤销
          </el-button>
          <span v-else class="node-manager__meta">只读</span>
        </div>
      </div>
    </div>

    <el-dialog
      v-if="editable"
      v-model="enrollRecordsOpen"
      title="接入码记录"
      width="820px"
      append-to-body
      data-test="ai-node-enroll-dialog"
    >
      <div class="node-manager__enroll-toolbar">
        <el-radio-group v-model="enrollStatusFilter" size="small">
          <el-radio-button value="ALL">全部（{{ enrollCodes.length }}）</el-radio-button>
          <el-radio-button value="ACTIVE">生效中（{{ activeEnrollCount }}）</el-radio-button>
          <el-radio-button value="USED">已使用</el-radio-button>
          <el-radio-button value="REVOKED">已撤销</el-radio-button>
          <el-radio-button value="EXPIRED">已过期</el-radio-button>
        </el-radio-group>
        <el-button size="small" :loading="enrollLoading" @click="loadEnrollCodes">
          刷新记录
        </el-button>
      </div>
      <div
        v-if="filteredEnrollCodes.length > 0"
        class="node-manager__enroll-list node-manager__enroll-list--scroll"
        data-test="ai-node-enroll-list"
      >
        <table class="node-manager__table node-manager__table--compact">
          <thead>
            <tr>
              <th>前缀</th>
              <th>预设节点</th>
              <th>状态</th>
              <th>使用次数</th>
              <th>过期时间</th>
              <th>关联节点</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in pagedEnrollCodes" :key="item.id" data-test="ai-node-enroll-row">
              <td><code>{{ item.codePrefix }}</code></td>
              <td>{{ item.defaultNodeName || '自动' }}</td>
              <td>
                <el-tag size="small" :type="enrollStatusTagType(item.status)" effect="plain">
                  {{ enrollStatusLabel(item.status) }}
                </el-tag>
              </td>
              <td>{{ item.usedCount }} / {{ item.maxUses }}</td>
              <td>{{ formatDateTime(item.expiresAt) }}</td>
              <td>{{ item.usedByNodeName || '-' }}</td>
              <td>
                <el-button
                  v-if="String(item.status).toUpperCase() === 'ACTIVE'"
                  size="small"
                  text
                  type="danger"
                  :loading="enrollRevokingId === item.id"
                  data-test="ai-node-enroll-revoke"
                  @click="revokeEnroll(item)"
                >
                  撤销
                </el-button>
                <span v-else class="node-manager__meta">-</span>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <el-empty v-else description="暂无符合条件的接入码记录" :image-size="64" />
      <div v-if="filteredEnrollCodes.length > ENROLL_PAGE_SIZE" class="node-manager__enroll-pager">
        <el-pagination
          v-model:current-page="enrollPage"
          :page-size="ENROLL_PAGE_SIZE"
          :total="filteredEnrollCodes.length"
          layout="total, prev, pager, next"
          size="small"
          background
        />
      </div>
    </el-dialog>

    <div
      v-if="rotatedToken"
      class="node-manager__rotate-result"
      data-test="ai-node-rotated-token"
    >
      <div class="node-manager__enroll-result-head">
        <div>
          <div class="node-manager__form-title">
            节点「{{ rotatedToken.nodeName }}」的新 Token（仅此次显示）
          </div>
          <div class="node-manager__meta">
            签发时间 {{ formatDateTime(rotatedToken.issuedAt) }} · 旧 Token 宽限至
            {{ formatDateTime(rotatedToken.previousTokenExpiresAt) }}（5 分钟）
          </div>
        </div>
        <div class="node-manager__head-actions">
          <el-button
            size="small"
            type="primary"
            data-test="ai-node-rotated-token-copy"
            @click="copyText(rotatedToken.token, '新 Token')"
          >
            复制新 Token
          </el-button>
          <el-button
            size="small"
            text
            data-test="ai-node-rotated-token-close"
            @click="clearRotatedToken"
          >
            我已保存，收起
          </el-button>
        </div>
      </div>
      <div class="node-manager__access-row">
        <span class="node-manager__access-label">新 Token</span>
        <code class="node-manager__access-value" data-test="ai-node-rotated-token-value">{{
          rotatedToken.token
        }}</code>
      </div>
      <div class="node-manager__access-hint">
        新 Token 仅此一次展示，关闭后无法再次查看；旧 Token 在宽限期内（5 分钟）仍可用，请尽快更新节点
        config.env。
      </div>
    </div>

    <el-alert
      v-if="actionError"
      class="node-manager__alert"
      type="error"
      show-icon
      :closable="false"
      :title="actionError"
      data-test="ai-node-manager-error"
    />
    <el-alert
      v-else-if="!editable"
      class="node-manager__alert"
      type="info"
      show-icon
      :closable="false"
      title="当前角色只读，无法维护执行器节点"
      data-test="ai-node-manager-readonly"
    />

    <div v-if="editable && formOpen" class="node-manager__form" data-test="ai-node-manager-form">
      <div class="node-manager__form-title">
        {{ editingId ? '编辑执行器节点' : '新增执行器节点' }}
      </div>
      <div class="node-manager__form-note">
        无需配置节点 IP/域名：创建后请将节点名称、Token 与接入地址
        <code>{{ steadtrackBaseUrl }}</code> 配到远程节点的 <code>config.env</code>。
      </div>
      <div class="node-manager__grid">
        <label class="node-field">
          <span class="node-field__label">节点名称</span>
          <el-input
            v-model="form.name"
            maxlength="64"
            placeholder="例如 win-runner-01、worker-02"
            :disabled="formSubmitting"
            data-test="ai-node-manager-name"
          />
          <span class="node-field__hint">
            1–64 个字符，需与远程节点 <code>STEADTRACK_EXECUTOR_NODE_NAME</code> 保持一致。
          </span>
        </label>
        <label class="node-field">
          <span class="node-field__label">
            {{ editingId ? '重置接入 Token（留空不修改）' : '接入 Token' }}
          </span>
          <el-input
            v-model="form.token"
            type="password"
            autocomplete="new-password"
            :placeholder="editingId ? '留空表示不修改已有 Token' : '16–256 位接入 Token'"
            :disabled="formSubmitting"
            data-test="ai-node-manager-token"
          />
          <span class="node-field__hint">
            {{
              editingId
                ? '出于安全考虑不回显已有 Token；仅需重置时填写新 Token。'
                : 'Token 长度 16–256 位，需配到节点 config.env 的 STEADTRACK_EXECUTOR_TOKEN，创建后不会再次显示。'
            }}
          </span>
        </label>
      </div>
      <div class="node-manager__section-title">通信协议与 Agent 分类（REGENT / 节点池）</div>
      <div class="node-manager__grid">
        <div class="node-field">
          <span class="node-field__label">通信协议（apiProtocol）</span>
          <el-select
            v-model="form.apiProtocol"
            :disabled="formSubmitting"
            data-test="ai-node-manager-api-protocol"
          >
            <el-option
              v-for="option in API_PROTOCOL_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <span class="node-field__hint">
            REGENT 为 regent 执行器新协议（裸对象 + 批量事件）；LEGACY 为旧版执行器协议。
          </span>
        </div>
        <div class="node-field">
          <span class="node-field__label">Agent 分类覆盖（agentClass）</span>
          <el-select
            v-model="form.agentClass"
            :disabled="formSubmitting"
            data-test="ai-node-manager-agent-class"
          >
            <el-option
              v-for="option in AGENT_CLASS_OPTIONS"
              :key="option.value || 'none'"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <span class="node-field__hint">不覆盖表示沿用节点/agent 自身上报的分类。</span>
        </div>
      </div>
      <div class="node-manager__section-title">并发与夜间无人值守窗口（服务端热下发，无需改本机 config.env）</div>
      <div class="node-manager__grid node-manager__grid--three">
        <label class="node-field">
          <span class="node-field__label">节点并发上限（1–10）</span>
          <el-input-number
            v-model="form.maxConcurrency"
            :min="1"
            :max="10"
            :disabled="formSubmitting"
            controls-position="right"
            data-test="ai-node-manager-max-concurrency"
          />
          <span class="node-field__hint">
            调度层 <code>claim</code> 强制校验 <code>active_jobs &lt; max_concurrency</code>。
          </span>
        </label>
        <label class="node-field">
          <span class="node-field__label">允许自动领单时段</span>
          <el-input
            v-model="form.scheduleWindow"
            maxlength="64"
            placeholder="留空=全天，或如 22:00-08:00"
            :disabled="formSubmitting"
            data-test="ai-node-manager-schedule-window"
          />
          <div class="node-field__presets">
            <button
              v-for="preset in SCHEDULE_WINDOW_PRESETS"
              :key="preset.label"
              type="button"
              class="node-preset-btn"
              :disabled="formSubmitting"
              :data-test="`ai-node-window-preset-${preset.value || 'all'}`"
              @click="applyWindowPreset(preset.value)"
            >
              {{ preset.label }}
            </button>
          </div>
        </label>
        <label class="node-field">
          <span class="node-field__label">执行窗口时区</span>
          <el-input
            v-model="form.scheduleTimezone"
            maxlength="64"
            placeholder="Asia/Shanghai"
            :disabled="formSubmitting"
            data-test="ai-node-manager-schedule-timezone"
          />
          <span class="node-field__hint">IANA 时区，默认 Asia/Shanghai。</span>
        </label>
      </div>
      <div class="node-manager__toggles">
        <label class="node-toggle">
          <input
            v-model="form.nightAutoAdvance"
            type="checkbox"
            :disabled="formSubmitting"
            data-test="ai-node-manager-night-auto"
          />
          <span>开启「夜间自动推进」（窗口内自动开发 → 测试 → 验收准备 → 创建 MR）</span>
        </label>
        <label class="node-toggle">
          <input
            v-model="form.drainMode"
            type="checkbox"
            :disabled="formSubmitting"
            data-test="ai-node-manager-drain-mode"
          />
          <span>排空 / 暂停领单（不强杀运行中任务，完成后不再接新单）</span>
        </label>
      </div>

      <div class="node-manager__section-title">平台化执行引擎、门禁与交付策略（可选）</div>
      <div class="node-manager__grid node-manager__grid--three">
        <div class="node-field">
          <span class="node-field__label">执行模式</span>
          <el-select
            v-model="form.executionMode"
            :disabled="formSubmitting"
            data-test="ai-node-manager-exec-mode"
          >
            <el-option
              v-for="option in EXECUTION_MODE_OPTIONS"
              :key="option.value || 'default'"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </div>
        <div class="node-field">
          <span class="node-field__label">底层 CLI 引擎</span>
          <el-select
            v-model="form.cliEngine"
            :disabled="formSubmitting"
            data-test="ai-node-manager-cli-engine"
          >
            <el-option
              v-for="option in CLI_ENGINE_OPTIONS"
              :key="option.value || 'default'"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </div>
        <div class="node-field">
          <span class="node-field__label">推理强度（effort）</span>
          <el-select
            v-model="form.reasoningEffort"
            :disabled="formSubmitting"
            data-test="ai-node-manager-effort"
          >
            <el-option
              v-for="option in REASONING_EFFORT_OPTIONS"
              :key="option.value || 'default'"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </div>
      </div>
      <div class="node-manager__grid node-manager__grid--three">
        <label class="node-field">
          <span class="node-field__label">默认模型</span>
          <el-input
            v-model="form.defaultModel"
            maxlength="100"
            placeholder="例如 claude-sonnet / gemini-2.5-pro"
            :disabled="formSubmitting"
            data-test="ai-node-manager-model"
          />
        </label>
        <label class="node-field">
          <span class="node-field__label">单任务超时（分钟）</span>
          <el-input
            v-model="form.jobTimeoutMinutes"
            placeholder="例如 25（留空继承项目设置）"
            :disabled="formSubmitting"
            data-test="ai-node-manager-timeout"
          />
        </label>
        <label class="node-field">
          <span class="node-field__label">重试次数 / 退避秒数</span>
          <div class="node-field__pair">
            <el-input
              v-model="form.maxRetries"
              placeholder="重试 0-10"
              :disabled="formSubmitting"
              data-test="ai-node-manager-retries"
            />
            <el-input
              v-model="form.retryBackoffSeconds"
              placeholder="退避秒"
              :disabled="formSubmitting"
              data-test="ai-node-manager-backoff"
            />
          </div>
        </label>
      </div>
      <div class="node-manager__grid node-manager__grid--three">
        <div class="node-field">
          <span class="node-field__label">交付策略分级</span>
          <el-select
            v-model="form.deliveryStrategy"
            :disabled="formSubmitting"
            data-test="ai-node-manager-delivery"
          >
            <el-option
              v-for="option in DELIVERY_STRATEGY_OPTIONS"
              :key="option.value || 'default'"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </div>
        <div class="node-field">
          <span class="node-field__label">工作空间自治策略</span>
          <el-select
            v-model="form.workRootPolicy"
            :disabled="formSubmitting"
            data-test="ai-node-manager-workroot"
          >
            <el-option
              v-for="option in WORK_ROOT_POLICY_OPTIONS"
              :key="option.value || 'default'"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
        </div>
        <label class="node-field">
          <span class="node-field__label">凭据引用别名（仅变量名）</span>
          <el-input
            v-model="form.credentialRef"
            maxlength="64"
            placeholder="例如 GITLAB_DEV_TOKEN（严禁填明文）"
            :disabled="formSubmitting"
            data-test="ai-node-manager-credential-ref"
          />
        </label>
      </div>
      <div class="node-manager__grid">
        <label class="node-field">
          <span class="node-field__label">项目亲和性白名单（逗号分隔）</span>
          <el-input
            v-model="form.projectTagsText"
            placeholder="留空=所有项目，例如 STEADTRACK, PAY"
            :disabled="formSubmitting"
            data-test="ai-node-manager-project-tags"
          />
        </label>
        <label class="node-field">
          <span class="node-field__label">必过质量门禁（逗号分隔）</span>
          <el-input
            v-model="form.qualityGatesText"
            placeholder="例如 typecheck, unit-test, build"
            :disabled="formSubmitting"
            data-test="ai-node-manager-quality-gates"
          />
        </label>
      </div>
      <div class="node-field node-field--full">
        <span class="node-field__label">可执行阶段白名单（不勾选表示允许全部阶段）</span>
        <div class="node-stage-checks" data-test="ai-node-manager-allowed-stages">
          <label v-for="stage in AI_STAGE_ORDER" :key="stage" class="node-toggle">
            <input
              type="checkbox"
              :checked="form.allowedStages.includes(stage)"
              :disabled="formSubmitting"
              :data-test="`ai-node-stage-${stage}`"
              @change="toggleAllowedStage(stage)"
            />
            <span>{{ AI_STAGE_LABELS[stage] }}（{{ stage }}）</span>
          </label>
        </div>
      </div>

      <div class="node-field node-field--full">
        <span class="node-field__label">联合迭代发布运行领取策略</span>
        <el-select
          v-model="form.mergeRunsEnabled"
          :disabled="formSubmitting"
          data-test="ai-node-manager-merge-runs"
        >
          <el-option
            v-for="option in MERGE_RUNS_OPTIONS"
            :key="option.value || 'default'"
            :label="option.label"
            :value="option.value"
          />
        </el-select>
        <span class="node-field__hint">
          联合迭代发布运行（RELEASE_PRECHECK / RELEASE_RESOLVE / RELEASE_BUILD_VERIFY /
          RELEASE_PUBLISH / RELEASE_ROLLBACK）是独立的无状态发布执行通道。未配置时仅
          <code>allowedStages</code> 为空的节点允许领取；仅允许部分阶段的节点默认禁止，可在此显式覆盖。
          无发布仓库权限或接入外部模型的节点建议选「禁止领取发布运行（仅普通开发任务）」。
        </span>
      </div>

      <label class="node-field node-field--full">
        <span class="node-field__label">能力配置（JSON，可选）</span>
        <el-input
          v-model="form.capabilitiesText"
          type="textarea"
          :rows="3"
          placeholder='{"stages":["CODING","TESTING","ACCEPTANCE","RELEASE"],"claude":true,"supportsCancel":true}'
          :disabled="formSubmitting"
          data-test="ai-node-manager-capabilities"
        />
        <span class="node-field__hint">
          只能填写 JSON 对象；节点首次心跳时会自动上报 <code>hostname</code>、<code>platform</code>、<code>version</code>
          与 <code>stages</code>。编辑时留空表示清空能力配置，未修改则保持不变。
        </span>
      </label>
      <el-alert
        v-if="formError"
        type="error"
        show-icon
        :closable="false"
        :title="formError"
        data-test="ai-node-manager-form-error"
      />
      <div class="node-manager__form-actions">
        <el-button
          size="small"
          :disabled="formSubmitting"
          data-test="ai-node-manager-cancel"
          @click="closeForm"
        >
          取消
        </el-button>
        <el-button
          size="small"
          type="primary"
          :loading="formSubmitting"
          data-test="ai-node-manager-submit"
          @click="submitForm"
        >
          {{ editingId ? '保存修改' : '创建节点' }}
        </el-button>
      </div>
    </div>

    <el-empty
      v-if="displayNodes.length === 0"
      description="暂无可管理的执行器节点"
      data-test="ai-node-manager-empty"
    />
    <div v-else class="node-manager__table-wrap">
      <table class="node-manager__table">
        <thead>
          <tr>
            <th>节点</th>
            <th>状态</th>
            <th>协议 / Agent 能力</th>
            <th>主机 / 平台</th>
            <th>能力</th>
            <th>调度策略 / 配置同步</th>
            <th>最近心跳 / 并发</th>
            <th v-if="editable">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="node in displayNodes"
            :key="node.id"
            data-test="ai-node-manager-row"
            :data-node-id="node.id"
          >
            <td class="node-manager__node">
              <div class="node-manager__name">{{ nodeName(node) }}</div>
              <div class="node-manager__id">{{ node.id }}</div>
            </td>
            <td class="node-manager__status">
              <el-tag size="small" :type="nodeStatusTagType(node)" effect="plain">
                {{ nodeStatusLabel(node) }}
              </el-tag>
            </td>
            <td class="node-manager__protocol" data-test="ai-node-manager-protocol-cell">
              <div class="node-manager__protocol-row">
                <el-tag
                  size="small"
                  :type="nodeProtocolTagType(node)"
                  :effect="nodeProtocol(node) === 'REGENT' ? 'dark' : 'plain'"
                  :class="{ 'protocol-tag--aggregate': nodeKind(node) === 'AGGREGATE' }"
                  data-test="ai-node-manager-protocol"
                  :data-protocol="nodeProtocol(node)"
                  :data-kind="nodeKind(node)"
                >
                  {{ nodeProtocol(node) }}
                </el-tag>
                <span
                  v-if="nodeRegentMode(node)"
                  class="node-manager__regent-mode"
                  :class="nodeKind(node) === 'AGGREGATE' ? 'is-aggregate' : 'is-per-agent'"
                  data-test="ai-node-manager-regent-mode"
                  :data-kind="nodeKind(node)"
                >
                  {{ nodeRegentMode(node) }}
                </span>
                <span class="node-manager__agent-class" data-test="ai-node-manager-agent-class-value">
                  class: {{ nodeAgentClass(node) }}
                </span>
              </div>
              <template v-if="nodeAgentViews(node).length > 0">
                <div
                  v-for="(agent, agentIndex) in nodeAgentViews(node)"
                  :key="`${node.id}-${agent.agentId}-${agentIndex}`"
                  class="node-manager__agent"
                  data-test="ai-node-manager-agent"
                >
                  <div class="node-manager__agent-head">
                    <span class="node-manager__agent-id">{{ agent.agentId }}</span>
                    <span v-if="agent.agentClass" class="node-manager__meta">
                      {{ agent.agentClass }}
                    </span>
                    <el-tag
                      v-if="agent.status && agent.status !== '—'"
                      size="small"
                      :type="agentStatusTagType(agent.status)"
                      effect="plain"
                    >
                      {{ agent.status }}
                    </el-tag>
                  </div>
                  <div class="node-manager__meta" data-test="ai-node-manager-agent-caps">
                    模型 {{ agent.model || '—' }} · 上下文 {{ agentContextText(agent) }} · 思考等级
                    {{ agentThinkingText(agent) }}
                  </div>
                </div>
              </template>
              <div
                v-else
                class="node-manager__meta"
                data-test="ai-node-manager-agent-empty"
              >
                未上报模型能力
              </div>
            </td>
            <td class="node-manager__host" data-test="ai-node-manager-host">
              <div>{{ nodeHostSummary(node).primary }}</div>
              <div v-if="nodeHostSummary(node).secondary" class="node-manager__meta">
                {{ nodeHostSummary(node).secondary }}
              </div>
            </td>
            <td class="node-manager__caps" :title="capabilitiesSummary(node)">
              {{ capabilitiesSummary(node) }}
            </td>
            <td class="node-manager__policy" data-test="ai-node-manager-policy">
              <div class="node-manager__policy-row">
                <span>时段：{{ nodeScheduleWindowLabel(node) }}</span>
                <el-tag
                  v-if="node.scheduleWindow"
                  size="small"
                  :type="node.withinScheduleWindow === false ? 'warning' : 'success'"
                  effect="plain"
                >
                  {{ node.withinScheduleWindow === false ? '窗口外' : '窗口内' }}
                </el-tag>
                <el-tag v-if="node.nightAutoAdvance" size="small" type="primary" effect="plain">
                  夜间自动推进
                </el-tag>
                <el-tag v-if="node.drainMode" size="small" type="warning" effect="plain">
                  排空中
                </el-tag>
              </div>
              <div v-if="nodePolicySummary(node)" class="node-manager__meta">
                {{ nodePolicySummary(node) }}
              </div>
              <div class="node-manager__policy-sync" data-test="ai-node-manager-config-sync">
                <el-tag
                  size="small"
                  :type="nodeConfigSyncBadge(node).type"
                  effect="plain"
                >
                  {{ nodeConfigSyncBadge(node).label }}
                </el-tag>
                <span v-if="nodeConfigSyncBadge(node).detail" class="node-manager__meta">
                  {{ nodeConfigSyncBadge(node).detail }}
                </span>
              </div>
            </td>
            <td class="node-manager__heartbeat" data-test="ai-node-manager-heartbeat">
              <div>{{ nodeHeartbeatText(node) }}</div>
              <div class="node-manager__meta">
                运行中 {{ node.activeJobs ?? 0 }} / 上限 {{ nodeMaxConcurrency(node) }} · 有效并发
                <span data-test="ai-node-manager-effective-concurrency">{{
                  nodeEffectiveConcurrency(node)
                }}</span>
              </div>
              <div class="node-manager__meta" data-test="ai-node-manager-last-claim">
                最近领取：{{ nodeLastClaimText(node) }}
              </div>
            </td>
            <td v-if="editable" class="node-manager__actions">
              <el-button
                size="small"
                text
                type="warning"
                :disabled="formSubmitting || pendingActionId !== null"
                :loading="rotateTargetId === node.id"
                data-test="ai-node-manager-rotate-token"
                @click="rotateNodeToken(node)"
              >
                轮换 Token
              </el-button>
              <el-button
                size="small"
                text
                type="primary"
                :disabled="formSubmitting || pendingActionId !== null"
                data-test="ai-node-manager-copy-node-config"
                @click="copyText(buildConfigTemplate(node.name), `节点「${nodeName(node)}」配置模板`)"
              >
                复制配置
              </el-button>
              <el-button
                size="small"
                text
                :disabled="formSubmitting || pendingActionId !== null"
                data-test="ai-node-manager-edit"
                @click="openEdit(node)"
              >
                编辑
              </el-button>
              <el-button
                size="small"
                text
                :type="node.drainMode ? 'success' : 'warning'"
                :disabled="formSubmitting || pendingActionId !== null || isNodeDisabled(node)"
                :loading="pendingActionId === node.id"
                data-test="ai-node-manager-drain"
                @click="toggleDrain(node)"
              >
                {{ node.drainMode ? '恢复领单' : '排空' }}
              </el-button>
              <el-button
                v-if="isNodeDisabled(node)"
                size="small"
                text
                :disabled="formSubmitting || pendingActionId !== null"
                :loading="pendingActionId === node.id"
                data-test="ai-node-manager-enable"
                @click="toggleNode(node)"
              >
                启用
              </el-button>
              <el-button
                v-else
                size="small"
                text
                type="warning"
                :disabled="formSubmitting || pendingActionId !== null"
                :loading="pendingActionId === node.id"
                data-test="ai-node-manager-disable"
                @click="toggleNode(node)"
              >
                禁用
              </el-button>
              <el-button
                size="small"
                text
                type="danger"
                :disabled="formSubmitting || pendingActionId !== null"
                :loading="pendingActionId === node.id"
                data-test="ai-node-manager-delete"
                @click="removeNode(node)"
              >
                删除
              </el-button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.node-manager {
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  background: var(--v3-surface);
  overflow: hidden;
}

.enroll-inline {
  margin: 12px 16px 0;
  border: 1px solid var(--v3-line);
  border-radius: 12px;
  overflow: hidden;
  background: var(--v3-surface);
}

.enroll-inline__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 9px 14px;
  background: var(--v3-surface-2);
  border-bottom: 1px solid var(--v3-line);
}

.enroll-inline__title {
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink);
}

.enroll-inline__toggle {
  border: 0;
  background: none;
  color: var(--v3-brand-ink);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.enroll-inline__toggle:hover {
  text-decoration: underline;
}

.enroll-inline__empty {
  padding: 12px 14px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.enroll-inline__row {
  display: grid;
  grid-template-columns: 1.2fr 1fr auto auto 1.2fr auto;
  gap: 10px;
  align-items: center;
  padding: 9px 14px;
  font-size: 12px;
  color: var(--v3-ink);
}

.enroll-inline__row + .enroll-inline__row {
  border-top: 1px solid var(--v3-line);
}

@media (max-width: 760px) {
  .enroll-inline {
    margin: 12px 12px 0;
  }

  .enroll-inline__row {
    grid-template-columns: minmax(0, 1fr) auto;
    gap: 6px 10px;
  }

  .enroll-inline__row > :nth-child(2),
  .enroll-inline__row > :nth-child(4),
  .enroll-inline__row > :nth-child(5) {
    display: none;
  }
}

.node-manager__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 14px 16px;
  border-bottom: 1px solid var(--n-100);
}

.node-manager__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.node-manager__sub {
  margin-top: 3px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.node-manager__head-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.node-manager__grid--three {
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 0.9fr) minmax(0, 0.8fr);
}

.node-manager__enroll-result {
  display: grid;
  gap: 10px;
  margin: 12px 16px 0;
  padding: 14px;
  border: 1px solid var(--el-color-success-light-5, #b3e19d);
  border-radius: var(--r-md, 8px);
  background: var(--el-color-success-light-9, #f0f9eb);
}

.node-manager__rotate-result {
  display: grid;
  gap: 8px;
  margin: 12px 16px 0;
  padding: 14px;
  border: 1px solid var(--el-color-warning-light-5, #f3d19e);
  border-radius: var(--r-md, 8px);
  background: var(--el-color-warning-light-9, #fdf6ec);
}

.node-manager__protocol {
  min-width: 180px;
  max-width: 260px;
  line-height: 1.5;
}

.node-manager__protocol-row,
.node-manager__agent-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.node-manager__protocol .protocol-tag--aggregate.el-tag {
  --el-tag-bg-color: #0f766e;
  --el-tag-border-color: #0f766e;
  --el-tag-text-color: #fff;
}

.node-manager__regent-mode {
  display: inline-flex;
  align-items: center;
  padding: 1px 7px;
  border-radius: 99px;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  font-weight: 650;
  line-height: 16px;
  white-space: nowrap;
}

.node-manager__regent-mode.is-per-agent {
  background: var(--el-color-primary-light-9, #ecf5ff);
  color: var(--el-color-primary, #409eff);
}

.node-manager__regent-mode.is-aggregate {
  background: rgba(15, 118, 110, 0.12);
  color: #0f766e;
}

.node-manager__agent + .node-manager__agent {
  margin-top: 4px;
}

.node-manager__agent-id {
  font-size: 12px;
  font-weight: 500;
  color: var(--n-800);
  word-break: break-all;
}

.node-manager__agent-class {
  font-size: 11px;
  color: var(--n-500);
}

.node-manager__enroll-result-head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
}

.node-manager__enroll-prompt {
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11.5px;
}

.node-manager__enroll-list {
  margin: 12px 16px 0;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md, 8px);
  overflow-x: auto;
}

.node-manager__enroll-list-head {
  padding: 8px 14px;
  font-size: 12px;
  font-weight: 600;
  color: var(--n-700);
  background: var(--n-50, #fafafa);
  border-bottom: 1px solid var(--n-100);
}

.node-manager__table--compact th,
.node-manager__table--compact td {
  padding: 7px 12px;
  font-size: 12px;
}

.node-manager__alert {
  margin: 12px 16px 0;
}

.node-manager__access {
  display: grid;
  gap: 6px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--n-100);
  background: var(--n-50, #fafafa);
  font-size: 12px;
  color: var(--n-600);
}

.node-manager__access-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.node-manager__access-label {
  font-weight: 500;
  color: var(--n-700);
}

.node-manager__access-value {
  padding: 2px 6px;
  border: 1px solid var(--n-200);
  border-radius: 4px;
  background: var(--n-0);
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11.5px;
  color: var(--n-800);
}

.node-manager__access-endpoints {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 16px;
  font-size: 11.5px;
  color: var(--n-500);
}

.node-manager__access-hint {
  font-size: 11px;
  line-height: 17px;
  color: var(--n-500);
}

.node-manager__form-note {
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-600);
}

.node-manager__host,
.node-manager__heartbeat {
  color: var(--n-700);
  white-space: nowrap;
}

.node-manager__meta {
  margin-top: 2px;
  font-size: 11px;
  color: var(--n-400);
}

.node-manager__form {
  display: grid;
  gap: 12px;
  margin: 12px 16px 0;
  padding: 14px;
  border: 1px solid var(--n-200);
  border-radius: var(--r-md, 8px);
  background: var(--n-50, #fafafa);
}

.node-manager__form-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.node-manager__section-title {
  padding-top: 4px;
  border-top: 1px dashed var(--n-200);
  font-size: 12px;
  font-weight: 600;
  color: var(--n-700);
}

.node-manager__toggles,
.node-stage-checks {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 18px;
}

.node-toggle {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--n-700);
  cursor: pointer;
}

.node-field__presets {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
  margin-top: 2px;
}

.node-preset-btn {
  padding: 2px 6px;
  border: 1px solid var(--n-200);
  border-radius: 4px;
  background: var(--n-0);
  color: var(--n-600);
  font-size: 11px;
  cursor: pointer;
}

.node-preset-btn:hover:not(:disabled) {
  border-color: var(--el-color-primary);
  color: var(--el-color-primary);
}

.node-field__pair {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 6px;
}

.node-manager__policy {
  min-width: 220px;
}

.node-manager__policy-row,
.node-manager__policy-sync {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.node-manager__policy-sync {
  margin-top: 4px;
}

.node-manager__grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 12px;
}

.node-field {
  display: grid;
  gap: 4px;
  min-width: 0;
}

.node-field--full {
  width: 100%;
}

.node-field__label {
  font-size: 12px;
  font-weight: 500;
  color: var(--n-700);
}

.node-field__hint {
  font-size: 11px;
  line-height: 17px;
  color: var(--n-500);
}

.node-manager__form-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.node-manager__table-wrap {
  overflow-x: auto;
}

.node-manager__table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
}

.node-manager__table-wrap .node-manager__table {
  min-width: 780px;
}

.node-manager__table th,
.node-manager__table td {
  padding: 10px 12px;
  text-align: left;
  border-bottom: 1px solid var(--n-100);
  vertical-align: middle;
}

.node-manager__table th {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--n-500);
  background: var(--n-50, #fafafa);
  white-space: nowrap;
}

.node-manager__table tbody tr:last-child td {
  border-bottom: none;
}

.node-manager__node {
  min-width: 112px;
  white-space: nowrap;
}

.node-manager__status {
  white-space: nowrap;
}

.node-manager__name {
  font-weight: 500;
  color: var(--n-800);
}

.node-manager__id {
  margin-top: 2px;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  color: var(--n-400);
}

.node-manager__caps {
  min-width: 220px;
  max-width: 340px;
  line-height: 1.55;
  color: var(--n-600);
  word-break: normal;
  overflow-wrap: break-word;
}

.node-manager__actions {
  white-space: nowrap;
}

.node-manager__actions :deep(.el-button + .el-button) {
  margin-left: 2px;
}

.node-manager__actions :deep(.el-button.is-text) {
  padding: 4px 6px;
}

.node-manager__active-badge {
  margin-left: 6px;
}

.node-manager__enroll-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.node-manager__enroll-list--scroll {
  max-height: 360px;
  overflow-y: auto;
}

.node-manager__enroll-pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

@media (max-width: 900px) {
  .node-manager__grid,
  .node-manager__grid--three {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
