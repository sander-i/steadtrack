<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation } from '@tanstack/vue-query'
import { ElMessage } from 'element-plus'
import {
  AI_EXECUTOR_MODE_OPTIONS,
  updateGlobalAiConfig,
  updateProjectWorkspace,
  type AiExecutorRuntimeConfig,
  type AiGlobalConfig,
  type AiProjectWorkspace,
  type AiProjectWorkspaceUpdateRequest,
} from '@/api/ai'
import {
  configConflictMessage,
  formatAiDateTime,
  formatAiDuration,
  isAiErrorCode,
  resolveAiErrorMessage,
} from '@/features/ai/aiFormat'
import {
  AI_RUNTIME_CONFIG_LIMITS,
  emptyAiRuntimeConfigForm,
  formFromExecutorRuntimeConfig,
  runtimeConfigPayload,
  validateAiRuntimeConfigForm,
  type AiRuntimeConfigForm,
} from '@/features/ai/aiRuntimeConfigForm'
import {
  emptyProjectWorkspaceForm,
  formFromProjectWorkspace,
  projectWorkspacePayload,
  validateProjectWorkspaceForm,
  type ProjectWorkspaceForm,
} from '@/features/ai/projectWorkspaceForm'

/**
 * 调度与执行配置（STEADTRACK-35 / STEADTRACK-36 / STEADTRACK-38 / STEADTRACK-43 / STEADTRACK-59 v3.0）：
 * - 登录用户可查看全局配置接口返回的 executorConfig 与项目工作空间；
 *   仅系统管理员（editable=true）可修改执行模式、运行时调度 / 执行参数与项目工作空间配置。
 * - 左侧分组导航点击切换右侧视图面板（v-show 保留各分组表单与轮询状态）；
 * - 快速预设（保守 / 均衡 / 高吞吐）一键填充运行时参数；
 * - 改动检测：未保存修改时底部浮现保存栏，继续使用 If-Match 乐观锁；
 * - 执行器节点维护与接入码管理统一收口至「Agent 池」页签，本面板仅提供跳转入口；
 * - 不展示任何 Service Token / 节点 Token 内容，仅展示是否已配置；
 * - 7010 冲突时保留表单并提示刷新；7001 静默降级为未启用占位；保留既有 data-test 标识。
 */
const props = defineProps<{
  config: AiGlobalConfig | null
  loading: boolean
  loadError: string
  featureDisabled: boolean
}>()

const emit = defineEmits<{
  (e: 'retry'): void
  (e: 'saved', value: AiGlobalConfig): void
  (e: 'open-agents'): void
}>()

const form = reactive<AiRuntimeConfigForm>(emptyAiRuntimeConfigForm())
const formError = ref('')
const conflictMessage = ref('')
const featureDisabledBySave = ref(false)
const activeAnchor = ref('dispatch-preset')

const executorModeOptions = AI_EXECUTOR_MODE_OPTIONS

interface DispatchPreset {
  key: 'safe' | 'balanced' | 'fast'
  badge: string
  title: string
  desc: string
  values: {
    leaseSeconds: number
    heartbeatIntervalSeconds: number
    executorHeartbeatTimeoutSeconds: number
    pollIntervalMs: number
    maxGlobalConcurrency: number
    scheduleTickMs: number
    scheduleMaxSlotsPerProject: number
  }
}

const DISPATCH_PRESETS: ReadonlyArray<DispatchPreset> = [
  {
    key: 'safe',
    badge: '稳定优先',
    title: '保守',
    desc: '低并发、长租约，适合夜间无人值守',
    values: {
      leaseSeconds: 300,
      heartbeatIntervalSeconds: 30,
      executorHeartbeatTimeoutSeconds: 120,
      pollIntervalMs: 5000,
      maxGlobalConcurrency: 4,
      scheduleTickMs: 60000,
      scheduleMaxSlotsPerProject: 2,
    },
  },
  {
    key: 'balanced',
    badge: '推荐默认',
    title: '均衡',
    desc: '并发 8 · 心跳 15 秒，日常均衡吞吐',
    values: {
      leaseSeconds: 180,
      heartbeatIntervalSeconds: 15,
      executorHeartbeatTimeoutSeconds: 60,
      pollIntervalMs: 3000,
      maxGlobalConcurrency: 8,
      scheduleTickMs: 30000,
      scheduleMaxSlotsPerProject: 4,
    },
  },
  {
    key: 'fast',
    badge: '吞吐优先',
    title: '高吞吐',
    desc: '高并发、快心跳，适合多执行器集群',
    values: {
      leaseSeconds: 120,
      heartbeatIntervalSeconds: 10,
      executorHeartbeatTimeoutSeconds: 45,
      pollIntervalMs: 1500,
      maxGlobalConcurrency: 16,
      scheduleTickMs: 15000,
      scheduleMaxSlotsPerProject: 8,
    },
  },
]

const workspaceForm = reactive<ProjectWorkspaceForm>(emptyProjectWorkspaceForm())
const workspaceEditingKey = ref<string | null>(null)
const workspaceVersion = ref('')
const workspaceFormError = ref('')
const workspaceConflictMessage = ref('')
const workspaceSaveError = ref('')
const workspaceOverrides = reactive<Record<string, AiProjectWorkspace>>({})

const EXECUTOR_MODE_LABELS: Record<string, string> = {
  REMOTE_AGENT: '远程 Agent',
  LOCAL_MOCK: '本地模拟',
}

const executorConfig = computed<AiExecutorRuntimeConfig | null>(
  () => props.config?.executorConfig ?? null,
)
const projectWorkspaces = computed<AiProjectWorkspace[]>(() => {
  const list = props.config?.projectWorkspaces ?? []
  return list.map((workspace) => workspaceOverrides[workspace.projectKey] ?? workspace)
})

const featureDisabled = computed(
  () =>
    props.featureDisabled ||
    featureDisabledBySave.value ||
    props.config?.featureEnabled === false,
)

const editable = computed(
  () =>
    Boolean(props.config?.editable) &&
    executorConfig.value?.editable !== false &&
    !featureDisabled.value,
)

const anchorItems = computed(() => {
  const list: Array<{ id: string; label: string }> = []
  if (editable.value) {
    list.push(
      { id: 'dispatch-preset', label: '快速预设' },
      { id: 'dispatch-lease', label: '租约与心跳' },
      { id: 'dispatch-conc', label: '并发与限流' },
    )
  }
  list.push({ id: 'dispatch-summary', label: '当前生效值' })
  list.push({ id: 'dispatch-ws', label: '项目工作空间' })
  return list
})

watch(
  anchorItems,
  (items) => {
    if (items.length > 0 && !items.some((item) => item.id === activeAnchor.value)) {
      activeAnchor.value = items[0]!.id
    }
  },
  { immediate: true },
)

function selectSection(id: string): void {
  activeAnchor.value = id
}

function applyRuntimeToForm(value: AiExecutorRuntimeConfig): void {
  const next = formFromExecutorRuntimeConfig(value)
  Object.assign(form, next)
}

watch(
  () => props.config,
  (value) => {
    if (!value?.executorConfig) {
      return
    }
    applyRuntimeToForm(value.executorConfig)
    formError.value = ''
    conflictMessage.value = ''
  },
  { immediate: true },
)

const isDirty = computed(() => {
  if (!editable.value || !executorConfig.value) {
    return false
  }
  const base = formFromExecutorRuntimeConfig(executorConfig.value)
  return (
    form.executorMode !== base.executorMode ||
    form.leaseSeconds !== base.leaseSeconds ||
    form.heartbeatIntervalSeconds !== base.heartbeatIntervalSeconds ||
    form.executorHeartbeatTimeoutSeconds !== base.executorHeartbeatTimeoutSeconds ||
    form.pollIntervalMs !== base.pollIntervalMs ||
    form.maxGlobalConcurrency !== base.maxGlobalConcurrency ||
    form.scheduleEnabled !== base.scheduleEnabled ||
    form.scheduleTickMs !== base.scheduleTickMs ||
    form.scheduleMaxSlotsPerProject !== base.scheduleMaxSlotsPerProject
  )
})

const matchedPresetKey = computed<DispatchPreset['key'] | null>(() => {
  for (const preset of DISPATCH_PRESETS) {
    const v = preset.values
    if (
      form.leaseSeconds === v.leaseSeconds &&
      form.heartbeatIntervalSeconds === v.heartbeatIntervalSeconds &&
      form.executorHeartbeatTimeoutSeconds === v.executorHeartbeatTimeoutSeconds &&
      form.pollIntervalMs === v.pollIntervalMs &&
      form.maxGlobalConcurrency === v.maxGlobalConcurrency &&
      form.scheduleTickMs === v.scheduleTickMs &&
      form.scheduleMaxSlotsPerProject === v.scheduleMaxSlotsPerProject
    ) {
      return preset.key
    }
  }
  return null
})

function applyPreset(preset: DispatchPreset): void {
  if (!editable.value || isSaving.value) {
    return
  }
  Object.assign(form, preset.values)
  formError.value = ''
}

function clearWorkspaceOverrides(): void {
  for (const key of Object.keys(workspaceOverrides)) {
    delete workspaceOverrides[key]
  }
}

watch(
  () => props.config?.projectWorkspaces,
  (workspaces) => {
    clearWorkspaceOverrides()
    if (!workspaceEditingKey.value) {
      return
    }
    const latest = (workspaces ?? []).find(
      (workspace) => workspace.projectKey === workspaceEditingKey.value,
    )
    if (latest) {
      workspaceVersion.value = latest.version
    }
  },
)

const saveMutation = useMutation({
  mutationFn: (variables: {
    version: string
    payload: ReturnType<typeof runtimeConfigPayload>
  }) => updateGlobalAiConfig(variables.version, variables.payload),
  onSuccess: (saved) => {
    if (saved.executorConfig) {
      applyRuntimeToForm(saved.executorConfig)
    }
    featureDisabledBySave.value = false
    formError.value = ''
    conflictMessage.value = ''
    ElMessage.success('调度与执行配置已保存')
    emit('saved', saved)
  },
  onError: (error) => {
    if (isAiErrorCode(error, 7010)) {
      conflictMessage.value = configConflictMessage(error)
      return
    }
    if (isAiErrorCode(error, 7001)) {
      featureDisabledBySave.value = true
      return
    }
    formError.value = resolveAiErrorMessage(error, '保存调度与执行配置失败，请稍后重试')
  },
})

const isSaving = computed(() => saveMutation.isPending.value)
const saveDisabled = computed(() => !editable.value || isSaving.value || !props.config)

function saveConfig(): void {
  const current = props.config
  if (!current || !editable.value || isSaving.value) {
    return
  }
  const validation = validateAiRuntimeConfigForm(form)
  if (validation) {
    formError.value = validation
    return
  }
  formError.value = ''
  conflictMessage.value = ''
  saveMutation.mutate({ version: current.version, payload: runtimeConfigPayload(form) })
}

function resetForm(): void {
  if (!editable.value || isSaving.value || !executorConfig.value) {
    return
  }
  applyRuntimeToForm(executorConfig.value)
  formError.value = ''
  conflictMessage.value = ''
}

const workspaceMutation = useMutation({
  mutationFn: (variables: {
    projectKey: string
    version: string
    payload: AiProjectWorkspaceUpdateRequest
  }) =>
    updateProjectWorkspace(
      variables.projectKey,
      variables.version,
      variables.payload,
    ),
  onSuccess: (saved, variables) => {
    if (saved?.projectKey) {
      workspaceOverrides[saved.projectKey] = saved
    } else if (saved) {
      workspaceOverrides[variables.projectKey] = saved
    }
    workspaceEditingKey.value = null
    workspaceFormError.value = ''
    workspaceConflictMessage.value = ''
    workspaceSaveError.value = ''
    ElMessage.success('项目工作空间配置已保存')
    emit('retry')
  },
  onError: (error) => {
    if (isAiErrorCode(error, 7010)) {
      workspaceConflictMessage.value = configConflictMessage(error)
      return
    }
    if (isAiErrorCode(error, 7001)) {
      featureDisabledBySave.value = true
      return
    }
    workspaceSaveError.value = resolveAiErrorMessage(
      error,
      '保存项目工作空间配置失败，请稍后重试',
    )
  },
})

const isWorkspaceSaving = computed(() => workspaceMutation.isPending.value)

function startEditWorkspace(workspace: AiProjectWorkspace): void {
  if (!editable.value || isWorkspaceSaving.value) {
    return
  }
  workspaceEditingKey.value = workspace.projectKey
  workspaceVersion.value = workspace.version
  Object.assign(workspaceForm, formFromProjectWorkspace(workspace))
  workspaceFormError.value = ''
  workspaceConflictMessage.value = ''
  workspaceSaveError.value = ''
}

function cancelEditWorkspace(): void {
  if (isWorkspaceSaving.value) {
    return
  }
  workspaceEditingKey.value = null
  workspaceFormError.value = ''
  workspaceConflictMessage.value = ''
  workspaceSaveError.value = ''
}

function saveWorkspace(): void {
  if (!editable.value || isWorkspaceSaving.value) {
    return
  }
  const projectKey = workspaceEditingKey.value
  if (!projectKey) {
    return
  }
  const validation = validateProjectWorkspaceForm(workspaceForm)
  if (validation) {
    workspaceFormError.value = validation
    return
  }
  workspaceFormError.value = ''
  workspaceConflictMessage.value = ''
  workspaceSaveError.value = ''
  workspaceMutation.mutate({
    projectKey,
    version: workspaceVersion.value,
    payload: projectWorkspacePayload(workspaceForm),
  })
}

function refreshWorkspaceList(): void {
  workspaceConflictMessage.value = ''
  emit('retry')
}

function workspaceUpdatedText(workspace: AiProjectWorkspace): string {
  const time = formatAiDateTime(workspace.updatedAt)
  return workspace.updatedByName ? `${workspace.updatedByName} · ${time}` : time
}

function openAgentPool(): void {
  emit('open-agents')
}

function modeText(mode: string | null | undefined): string {
  const raw = (mode ?? '').trim()
  if (!raw) {
    return '—'
  }
  const label = EXECUTOR_MODE_LABELS[raw.toUpperCase()]
  return label ? `${label}（${raw}）` : raw
}

function formatSeconds(seconds: number | null | undefined): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds) || seconds < 0) {
    return '—'
  }
  const raw = `${seconds} 秒`
  const human = formatAiDuration(seconds)
  return human === raw ? raw : `${human}（${raw}）`
}

function formatMillis(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms < 0) {
    return '—'
  }
  if (ms < 1000) {
    return `${ms} ms`
  }
  const seconds = ms / 1000
  const human = Number.isInteger(seconds)
    ? formatAiDuration(seconds)
    : `${Number(seconds.toFixed(3))} 秒`
  return `${human}（${ms} ms）`
}

function configuredText(configured: boolean | null | undefined): string {
  return configured ? '已配置' : '未配置'
}

function enabledText(enabled: boolean | null | undefined): string {
  return enabled ? '已开启' : '未开启'
}

function refresh(): void {
  formError.value = ''
  conflictMessage.value = ''
  featureDisabledBySave.value = false
  emit('retry')
}
</script>

<template>
  <section class="ai-dispatch-panel" data-test="ai-dispatch-panel">
    <header class="panel__head">
      <div>
        <div class="panel__title" data-test="ai-dispatch-title">调度与执行配置</div>
        <div class="panel__sub">
          控制执行器租约、心跳探活、并发限流与项目工作空间；仅系统管理员可保存（If-Match 乐观锁）。
        </div>
      </div>
      <div class="panel__actions">
        <el-button
          size="small"
          :disabled="loading"
          data-test="ai-dispatch-reload"
          @click="refresh"
        >
          刷新
        </el-button>
        <el-button
          v-if="config && !featureDisabled"
          size="small"
          :disabled="!editable || isSaving"
          data-test="ai-dispatch-reset"
          @click="resetForm"
        >
          重置
        </el-button>
        <el-button
          v-if="config && !featureDisabled"
          size="small"
          type="primary"
          :disabled="saveDisabled"
          :loading="isSaving"
          :title="!editable ? '仅系统管理员可编辑调度与执行配置' : undefined"
          data-test="ai-dispatch-save"
          @click="saveConfig"
        >
          保存调度配置
        </el-button>
      </div>
    </header>

    <div v-if="loading" class="state-block" data-test="ai-dispatch-loading">
      <el-skeleton :rows="4" animated />
    </div>

    <div
      v-else-if="featureDisabled"
      class="state-block feature-disabled"
      data-test="ai-dispatch-feature-disabled"
    >
      <el-alert
        type="info"
        show-icon
        :closable="false"
        title="AI 自动化功能未启用"
        description="后端功能开关 STEADTRACK_AI_ENABLED 当前为关闭状态（默认关闭）。如需启用，请联系管理员配置环境变量并重启服务。"
      />
    </div>

    <div v-else-if="loadError" class="state-block" data-test="ai-dispatch-load-error">
      <el-alert type="error" show-icon :closable="false" :title="loadError" />
      <el-button size="small" data-test="ai-dispatch-retry" @click="refresh">重新加载</el-button>
    </div>

    <div v-else-if="executorConfig" class="panel__body" data-test="ai-dispatch-body">
      <div v-if="!editable" class="readonly-hint" data-test="ai-dispatch-readonly">
        当前账号仅可查看调度与执行配置；仅系统管理员可以修改并保存。
      </div>

      <div v-if="conflictMessage" class="inline-alert" data-test="ai-dispatch-conflict">
        <el-alert type="warning" show-icon :closable="false" :title="conflictMessage" />
        <el-button
          size="small"
          type="warning"
          plain
          data-test="ai-dispatch-refresh"
          @click="refresh"
        >
          刷新配置
        </el-button>
      </div>

      <el-alert
        v-if="formError"
        type="error"
        show-icon
        :closable="false"
        :title="formError"
        data-test="ai-dispatch-save-error"
      />

      <el-alert
        v-if="executorConfig.localMock"
        type="info"
        show-icon
        :closable="false"
        title="当前为本地模拟模式"
        description="执行器以 LOCAL_MOCK 本地模拟运行，不会连接远程 Agent 节点。"
        data-test="ai-dispatch-local-mock-hint"
      />

      <!-- 顶部 4 格汇总条 -->
      <div class="sumstrip">
        <div class="sumstrip__item">
          <small>执行器模式</small>
          <b data-test="ai-dispatch-mode" :data-mode="executorConfig.mode">
            {{ modeText(executorConfig.mode) }}
          </b>
        </div>
        <div class="sumstrip__item">
          <small>Service Token</small>
          <div>
            <el-tag
              size="small"
              :type="executorConfig.serviceTokenConfigured ? 'success' : 'warning'"
              :disable-transitions="true"
              data-test="ai-dispatch-service-token"
              :data-configured="executorConfig.serviceTokenConfigured ? 'true' : 'false'"
            >
              {{ configuredText(executorConfig.serviceTokenConfigured) }}
            </el-tag>
          </div>
        </div>
        <div class="sumstrip__item">
          <small>定时调度</small>
          <div>
            <el-tag
              size="small"
              :type="executorConfig.scheduleEnabled ? 'success' : 'info'"
              :disable-transitions="true"
              data-test="ai-dispatch-schedule-enabled"
              :data-enabled="executorConfig.scheduleEnabled ? 'true' : 'false'"
            >
              {{ enabledText(executorConfig.scheduleEnabled) }}
            </el-tag>
          </div>
        </div>
        <div class="sumstrip__item">
          <small>本地模拟</small>
          <div>
            <el-tag
              size="small"
              :type="executorConfig.localMock ? 'warning' : 'info'"
              :disable-transitions="true"
              data-test="ai-dispatch-local-mock"
              :data-local-mock="executorConfig.localMock ? 'true' : 'false'"
            >
              {{ executorConfig.localMock ? '是' : '否' }}
            </el-tag>
          </div>
        </div>
      </div>

      <!-- 左侧分组切换导航 + 右侧视图面板 -->
      <div class="set-layout">
        <nav class="set-nav" role="tablist" aria-label="调度与执行分组导航">
          <button
            v-for="item in anchorItems"
            :key="item.id"
            type="button"
            role="tab"
            :aria-selected="activeAnchor === item.id"
            :aria-controls="item.id"
            :data-test="`ai-dispatch-nav-${item.id}`"
            :class="{ 'is-active': activeAnchor === item.id }"
            @click="selectSection(item.id)"
          >
            {{ item.label }}
          </button>
        </nav>

        <div class="set-content">
          <template v-if="editable">
            <!-- 快速预设 -->
            <section
              v-show="activeAnchor === 'dispatch-preset'"
              id="dispatch-preset"
              class="set-sec"
              role="tabpanel"
              data-test="ai-dispatch-presets"
            >
              <h3>快速预设</h3>
              <p>一键套用常见场景的参数组合，之后仍可逐项微调。</p>
              <div class="preset-grid">
                <button
                  v-for="preset in DISPATCH_PRESETS"
                  :key="preset.key"
                  type="button"
                  class="preset-card"
                  :class="{ 'is-active': matchedPresetKey === preset.key }"
                  :data-test="`ai-dispatch-preset-${preset.key}`"
                  @click="applyPreset(preset)"
                >
                  <em>{{ preset.badge }}</em>
                  <b>{{ preset.title }}</b>
                  <span>{{ preset.desc }}</span>
                </button>
              </div>
            </section>

            <!-- 租约与心跳 + 并发与限流（包裹在原 ai-dispatch-edit-form 标识内） -->
            <div class="edit-form-group" data-test="ai-dispatch-edit-form">
              <section
                v-show="activeAnchor === 'dispatch-lease'"
                id="dispatch-lease"
                class="set-sec"
                role="tabpanel"
              >
                <h3>租约与心跳</h3>
                <p>控制执行器探活周期与失联判定，变更后热同步至在线节点。</p>
                <div class="set-card">
                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">执行模式</div>
                      <div class="set-row__de">
                        REMOTE_AGENT 使用远程 Agent 节点；LOCAL_MOCK 使用本地模拟，节点维护请前往「Agent 池」。
                      </div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-select
                        v-model="form.executorMode"
                        :disabled="isSaving"
                        style="width: 190px"
                        data-test="ai-dispatch-mode-select"
                      >
                        <el-option
                          v-for="option in executorModeOptions"
                          :key="option.value"
                          :label="option.label"
                          :value="option.value"
                        />
                      </el-select>
                    </div>
                  </div>

                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">租约时长（秒）</div>
                      <div class="set-row__de">执行器领取任务后的独占时长，范围 5–3600 秒。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-input-number
                        v-model="form.leaseSeconds"
                        :min="AI_RUNTIME_CONFIG_LIMITS.leaseSeconds.min"
                        :max="AI_RUNTIME_CONFIG_LIMITS.leaseSeconds.max"
                        :step="1"
                        :disabled="isSaving"
                        controls-position="right"
                        data-test="ai-dispatch-input-lease-seconds"
                      />
                    </div>
                  </div>

                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">心跳间隔（秒）</div>
                      <div class="set-row__de">执行器向调度中心上报存活状态的频率，范围 1–3600 秒。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-input-number
                        v-model="form.heartbeatIntervalSeconds"
                        :min="AI_RUNTIME_CONFIG_LIMITS.heartbeatIntervalSeconds.min"
                        :max="AI_RUNTIME_CONFIG_LIMITS.heartbeatIntervalSeconds.max"
                        :step="1"
                        :disabled="isSaving"
                        controls-position="right"
                        data-test="ai-dispatch-input-heartbeat-interval"
                      />
                    </div>
                  </div>

                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">执行器离线超时（秒）</div>
                      <div class="set-row__de">连续未收到心跳超过该时间判定离线并回收任务，范围 5–3600 秒。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-input-number
                        v-model="form.executorHeartbeatTimeoutSeconds"
                        :min="AI_RUNTIME_CONFIG_LIMITS.executorHeartbeatTimeoutSeconds.min"
                        :max="AI_RUNTIME_CONFIG_LIMITS.executorHeartbeatTimeoutSeconds.max"
                        :step="1"
                        :disabled="isSaving"
                        controls-position="right"
                        data-test="ai-dispatch-input-heartbeat-timeout"
                      />
                    </div>
                  </div>

                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">任务轮询间隔（毫秒）</div>
                      <div class="set-row__de">任务派发与执行器拉取待办的轮询周期，范围 500–3600000 毫秒。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-input-number
                        v-model="form.pollIntervalMs"
                        :min="AI_RUNTIME_CONFIG_LIMITS.pollIntervalMs.min"
                        :max="AI_RUNTIME_CONFIG_LIMITS.pollIntervalMs.max"
                        :step="100"
                        :disabled="isSaving"
                        controls-position="right"
                        data-test="ai-dispatch-input-poll-interval"
                      />
                    </div>
                  </div>
                </div>
              </section>

              <section
                v-show="activeAnchor === 'dispatch-conc'"
                id="dispatch-conc"
                class="set-sec"
                role="tabpanel"
              >
                <h3>并发与限流</h3>
                <p>保护仓库锁与集群资源，避免单个项目占满全局并发槽位。</p>
                <div class="set-card">
                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">全局最大并发数</div>
                      <div class="set-row__de">系统同时执行的 AI 任务上限，范围 1–100。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-input-number
                        v-model="form.maxGlobalConcurrency"
                        :min="AI_RUNTIME_CONFIG_LIMITS.maxGlobalConcurrency.min"
                        :max="AI_RUNTIME_CONFIG_LIMITS.maxGlobalConcurrency.max"
                        :step="1"
                        :disabled="isSaving"
                        controls-position="right"
                        data-test="ai-dispatch-input-max-global-concurrency"
                      />
                    </div>
                  </div>

                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">单项目单次最大槽位</div>
                      <div class="set-row__de">单项目一次调度最多创建的任务数，范围 1–1000。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-input-number
                        v-model="form.scheduleMaxSlotsPerProject"
                        :min="AI_RUNTIME_CONFIG_LIMITS.scheduleMaxSlotsPerProject.min"
                        :max="AI_RUNTIME_CONFIG_LIMITS.scheduleMaxSlotsPerProject.max"
                        :step="1"
                        :disabled="isSaving"
                        controls-position="right"
                        data-test="ai-dispatch-input-max-slots-per-project"
                      />
                    </div>
                  </div>

                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">Cron 调度轮询间隔（毫秒）</div>
                      <div class="set-row__de">调度器扫描各项目定时配置的频率，范围 500–3600000 毫秒。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-input-number
                        v-model="form.scheduleTickMs"
                        :min="AI_RUNTIME_CONFIG_LIMITS.scheduleTickMs.min"
                        :max="AI_RUNTIME_CONFIG_LIMITS.scheduleTickMs.max"
                        :step="100"
                        :disabled="isSaving"
                        controls-position="right"
                        data-test="ai-dispatch-input-schedule-tick"
                      />
                    </div>
                  </div>

                  <div class="set-row">
                    <div>
                      <div class="set-row__ti">启用定时调度</div>
                      <div class="set-row__de">关闭后 Cron 定时任务不会自动触发，手动触发不受影响。</div>
                    </div>
                    <div class="set-row__ctrl">
                      <el-switch
                        v-model="form.scheduleEnabled"
                        :disabled="isSaving"
                        data-test="ai-dispatch-input-schedule-enabled"
                      />
                    </div>
                  </div>
                </div>

                <div class="edit-actions">
                  <el-button
                    size="small"
                    :disabled="!editable || isSaving"
                    data-test="ai-dispatch-reset-form"
                    @click="resetForm"
                  >
                    重置修改
                  </el-button>
                  <el-button
                    size="small"
                    type="primary"
                    :disabled="saveDisabled"
                    :loading="isSaving"
                    data-test="ai-dispatch-save-form"
                    @click="saveConfig"
                  >
                    保存调度配置
                  </el-button>
                </div>
              </section>
            </div>
          </template>

          <!-- 当前生效值总览 -->
          <section
            v-show="activeAnchor === 'dispatch-summary'"
            id="dispatch-summary"
            class="set-sec"
            role="tabpanel"
          >
            <h3>当前生效运行时参数</h3>
            <p>后端当前已持久化生效的调度参数快照。</p>
            <dl class="dispatch-grid">
              <div class="dispatch-item">
                <dt>默认节点名</dt>
                <dd data-test="ai-dispatch-default-node">{{ executorConfig.defaultNodeName || '—' }}</dd>
              </div>
              <div class="dispatch-item">
                <dt>已配置节点数</dt>
                <dd data-test="ai-dispatch-configured-node-count">
                  {{ executorConfig.configuredNodeCount }}
                </dd>
              </div>
              <div class="dispatch-item">
                <dt>租约时长</dt>
                <dd data-test="ai-dispatch-lease-seconds">
                  {{ formatSeconds(executorConfig.leaseSeconds) }}
                </dd>
              </div>
              <div class="dispatch-item">
                <dt>心跳间隔</dt>
                <dd data-test="ai-dispatch-heartbeat-interval">
                  {{ formatSeconds(executorConfig.heartbeatIntervalSeconds) }}
                </dd>
              </div>
              <div class="dispatch-item">
                <dt>离线超时</dt>
                <dd data-test="ai-dispatch-heartbeat-timeout">
                  {{ formatSeconds(executorConfig.executorHeartbeatTimeoutSeconds) }}
                </dd>
              </div>
              <div class="dispatch-item">
                <dt>任务轮询间隔</dt>
                <dd data-test="ai-dispatch-poll-interval">
                  {{ formatMillis(executorConfig.pollIntervalMs) }}
                </dd>
              </div>
              <div class="dispatch-item">
                <dt>全局最大并发</dt>
                <dd data-test="ai-dispatch-max-global-concurrency">
                  {{ executorConfig.maxGlobalConcurrency }}
                </dd>
              </div>
              <div class="dispatch-item">
                <dt>调度扫描间隔</dt>
                <dd data-test="ai-dispatch-schedule-tick">
                  {{ formatMillis(executorConfig.scheduleTickMs) }}
                </dd>
              </div>
              <div class="dispatch-item">
                <dt>单项目调度槽位上限</dt>
                <dd data-test="ai-dispatch-max-slots-per-project">
                  {{ executorConfig.scheduleMaxSlotsPerProject }}
                </dd>
              </div>
            </dl>
          </section>

          <!-- Agent 池入口 -->
          <div class="agent-pool-callout" data-test="ai-dispatch-agent-pool-entry">
            <div class="agent-pool-callout__info">
              <div class="agent-pool-callout__title">执行器节点与接入码管理</div>
              <div class="agent-pool-callout__desc">
                当前已配置 {{ executorConfig.configuredNodeCount }} 个节点。请前往「Agent 池」查看节点状态、执行强制下线或取消手动覆盖，也可在该页管理接入码和节点。
              </div>
            </div>
            <el-button
              size="small"
              type="primary"
              plain
              data-test="ai-dispatch-goto-agents"
              @click="openAgentPool"
            >
              前往 Agent 池管理节点 →
            </el-button>
          </div>

          <!-- 项目工作空间 -->
          <section
            v-show="activeAnchor === 'dispatch-ws'"
            id="dispatch-ws"
            class="set-sec"
            role="tabpanel"
            data-test="ai-dispatch-workspace-section"
          >
            <h3>项目工作空间</h3>
            <p>每个项目独立管理仓库路径、默认分支与预览域名模板；仅系统管理员可编辑。</p>

            <el-alert
              type="info"
              show-icon
              :closable="false"
              title="项目工作空间仓库配置优先"
              description="项目工作空间中已配置的非空代码仓库地址、GitLab 项目标识与预览模板将覆盖项目 AI 预检配置里的旧仓库映射；代码仓库地址与 GitLab 项目标识必须成对填写。"
              data-test="ai-dispatch-workspace-hint"
            />

            <div
              v-if="workspaceConflictMessage"
              class="inline-alert"
              data-test="ai-workspace-conflict"
            >
              <el-alert
                type="warning"
                show-icon
                :closable="false"
                :title="workspaceConflictMessage"
              />
              <el-button
                size="small"
                type="warning"
                plain
                data-test="ai-workspace-refresh"
                @click="refreshWorkspaceList"
              >
                刷新配置
              </el-button>
            </div>

            <el-alert
              v-if="workspaceSaveError"
              type="error"
              show-icon
              :closable="false"
              :title="workspaceSaveError"
              data-test="ai-workspace-save-error"
            />

            <el-empty
              v-if="projectWorkspaces.length === 0"
              description="暂无项目工作空间配置"
              :image-size="56"
              data-test="ai-workspace-empty"
            />

            <div v-else class="workspace-list">
              <article
                v-for="workspace in projectWorkspaces"
                :key="workspace.projectKey"
                class="workspace-card"
                data-test="ai-workspace-row"
                :data-project-key="workspace.projectKey"
              >
                <div class="workspace-card__head">
                  <div>
                    <div class="workspace-card__title">
                      {{ workspace.projectName || workspace.projectKey }}
                      <span class="workspace-card__key">{{ workspace.projectKey }}</span>
                    </div>
                    <div class="workspace-card__sub">
                      工作空间：{{ workspace.name || '—' }}
                    </div>
                  </div>
                  <div class="workspace-card__actions">
                    <el-tag
                      size="small"
                      :type="workspace.hasRepositoryLink ? 'success' : 'info'"
                      effect="plain"
                      data-test="ai-workspace-repository-status"
                      :data-linked="workspace.hasRepositoryLink ? 'true' : 'false'"
                    >
                      {{ workspace.hasRepositoryLink ? '已关联' : '未关联' }}
                    </el-tag>
                    <el-tag
                      v-if="!workspace.repositoryMappingComplete"
                      size="small"
                      type="warning"
                      effect="plain"
                      data-test="ai-workspace-mapping-incomplete"
                    >
                      映射未完整
                    </el-tag>
                    <el-button
                      v-if="editable"
                      size="small"
                      text
                      type="primary"
                      :disabled="isWorkspaceSaving"
                      data-test="ai-workspace-edit"
                      @click="startEditWorkspace(workspace)"
                    >
                      编辑
                    </el-button>
                  </div>
                </div>
                <dl class="workspace-grid">
                  <div class="workspace-item">
                    <dt>工作空间路径</dt>
                    <dd data-test="ai-workspace-path">{{ workspace.workspacePath || '—' }}</dd>
                  </div>
                  <div class="workspace-item">
                    <dt>代码仓库地址</dt>
                    <dd data-test="ai-workspace-repository-url">{{ workspace.repositoryUrl || '—' }}</dd>
                  </div>
                  <div class="workspace-item">
                    <dt>GitLab 项目 ID</dt>
                    <dd data-test="ai-workspace-gitlab-project-id">{{ workspace.gitlabProjectId || '—' }}</dd>
                  </div>
                  <div class="workspace-item">
                    <dt>默认分支</dt>
                    <dd data-test="ai-workspace-default-branch">{{ workspace.defaultBranch || '—' }}</dd>
                  </div>
                  <div class="workspace-item">
                    <dt>预览地址模板</dt>
                    <dd data-test="ai-workspace-preview-template">
                      {{ workspace.previewUrlTemplate || '—' }}
                    </dd>
                  </div>
                  <div class="workspace-item">
                    <dt>更新时间</dt>
                    <dd data-test="ai-workspace-updated-at">{{ workspaceUpdatedText(workspace) }}</dd>
                  </div>
                </dl>
                <div
                  v-if="!workspace.repositoryMappingComplete"
                  class="workspace-card__warning"
                  data-test="ai-workspace-mapping-warning"
                >
                  仓库映射未完整配置：代码仓库地址与 GitLab 项目标识必须同时填写或同时留空，补齐后 AI 预检才会使用仓库信息。
                </div>
              </article>
            </div>

            <div
              v-if="editable && workspaceEditingKey"
              class="workspace-editor"
              data-test="ai-workspace-editor"
            >
              <div class="workspace-editor__title">
                编辑项目工作空间 · {{ workspaceEditingKey }}
              </div>
              <div class="field-grid">
                <label class="field-block">
                  <span class="field-label">工作空间名称</span>
                  <el-input
                    v-model="workspaceForm.name"
                    maxlength="200"
                    :disabled="isWorkspaceSaving"
                    data-test="ai-workspace-input-name"
                  />
                </label>
                <label class="field-block">
                  <span class="field-label">工作空间路径</span>
                  <el-input
                    v-model="workspaceForm.workspacePath"
                    maxlength="500"
                    placeholder="/opt/steadtrack/workspace/project"
                    :disabled="isWorkspaceSaving"
                    data-test="ai-workspace-input-workspace-path"
                  />
                </label>
                <label class="field-block">
                  <span class="field-label">代码仓库地址</span>
                  <el-input
                    v-model="workspaceForm.repositoryUrl"
                    maxlength="500"
                    placeholder="https://git.example.com/team/repo.git"
                    :disabled="isWorkspaceSaving"
                    data-test="ai-workspace-input-repository-url"
                  />
                  <span class="field-hint">非空时须以 http://、https:// 或 git@ 开头。</span>
                </label>
                <label class="field-block">
                  <span class="field-label">GitLab 项目 ID</span>
                  <el-input
                    v-model="workspaceForm.gitlabProjectId"
                    maxlength="500"
                    placeholder="纯数字，例如 12345"
                    :disabled="isWorkspaceSaving"
                    data-test="ai-workspace-input-gitlab-project-id"
                  />
                  <span class="field-hint">非空时必须为纯数字，且与代码仓库地址成对填写。</span>
                </label>
                <label class="field-block">
                  <span class="field-label">默认分支</span>
                  <el-input
                    v-model="workspaceForm.defaultBranch"
                    maxlength="200"
                    placeholder="main"
                    :disabled="isWorkspaceSaving"
                    data-test="ai-workspace-input-default-branch"
                  />
                </label>
                <label class="field-block">
                  <span class="field-label">预览地址模板</span>
                  <el-input
                    v-model="workspaceForm.previewUrlTemplate"
                    maxlength="500"
                    placeholder="https://preview.example.com/{itemKey}"
                    :disabled="isWorkspaceSaving"
                    data-test="ai-workspace-input-preview-template"
                  />
                </label>
              </div>
              <el-alert
                v-if="workspaceFormError"
                type="error"
                show-icon
                :closable="false"
                :title="workspaceFormError"
                data-test="ai-workspace-form-error"
              />
              <div class="edit-actions">
                <el-button
                  size="small"
                  :disabled="isWorkspaceSaving"
                  data-test="ai-workspace-cancel"
                  @click="cancelEditWorkspace"
                >
                  取消
                </el-button>
                <el-button
                  size="small"
                  type="primary"
                  :loading="isWorkspaceSaving"
                  :disabled="isWorkspaceSaving"
                  data-test="ai-workspace-save"
                  @click="saveWorkspace"
                >
                  保存工作空间
                </el-button>
              </div>
            </div>
          </section>
        </div>
      </div>

      <!-- 底部浮动保存栏 -->
      <div
        v-if="isDirty"
        class="savebar"
        role="status"
        data-test="ai-dispatch-savebar"
      >
        <span>调度与执行配置有未保存的更改</span>
        <div class="savebar__actions">
          <button type="button" class="savebar__ghost" :disabled="isSaving" @click="resetForm">
            放弃
          </button>
          <button type="button" class="savebar__pri" :disabled="saveDisabled" @click="saveConfig">
            {{ isSaving ? '保存中…' : '保存修改' }}
          </button>
        </div>
      </div>
    </div>

    <div v-else class="state-block" data-test="ai-dispatch-empty">
      <el-empty description="暂无调度与执行配置" :image-size="72" />
    </div>
  </section>
</template>

<style scoped>
.ai-dispatch-panel {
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
  padding: 18px 20px 28px;
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.readonly-hint {
  padding: 9px 12px;
  font-size: 12px;
  color: var(--v3-ink-2);
  background: var(--v3-surface-2);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-btn);
}

.inline-alert {
  display: flex;
  align-items: center;
  gap: 10px;
}

.inline-alert :deep(.el-alert) {
  flex: 1;
}

.state-block {
  padding: 28px 20px;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 12px;
}

/* ---------- 顶部汇总条 ---------- */
.sumstrip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}

.sumstrip__item {
  padding: 13px 16px;
  border-radius: 14px;
  background: var(--v3-surface-2);
  box-shadow: 0 0 0 1px var(--v3-line);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sumstrip__item small {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.sumstrip__item b {
  font-size: 14px;
  font-weight: 650;
  color: var(--v3-ink);
}

/* ---------- 左侧分组锚点 + 右侧设置行 ---------- */
.set-layout {
  display: grid;
  grid-template-columns: 176px minmax(0, 1fr);
  gap: 28px;
  align-items: start;
}

.set-nav {
  position: sticky;
  top: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.set-nav button {
  text-align: left;
  border: 0;
  background: transparent;
  padding: 9px 12px;
  border-radius: 10px;
  color: var(--v3-ink-2);
  font-size: 13px;
  font-weight: 560;
  cursor: pointer;
}

.set-nav button:hover {
  background: rgba(var(--v3-rgb), 0.05);
  color: var(--v3-ink);
}

.set-nav button.is-active {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.set-content {
  min-width: 0;
  min-height: 240px;
  display: flex;
  flex-direction: column;
  gap: 24px;
}

.edit-form-group {
  display: contents;
}

.set-sec {
  display: flex;
  flex-direction: column;
  gap: 10px;
  scroll-margin-top: 12px;
}

.set-sec > h3 {
  font-size: 15.5px;
  font-weight: 650;
  color: var(--v3-ink);
}

.set-sec > p {
  font-size: 12.5px;
  color: var(--v3-ink-3);
  margin-top: -6px;
}

.preset-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.preset-card {
  text-align: left;
  padding: 15px 16px;
  border-radius: 14px;
  border: 0;
  background: var(--v3-surface-2);
  box-shadow: 0 0 0 1px var(--v3-line);
  cursor: pointer;
  transition: box-shadow 0.15s ease, background 0.15s ease;
}

.preset-card:hover {
  box-shadow: 0 0 0 1px var(--v3-line-2);
}

.preset-card.is-active {
  background: var(--v3-brand-soft);
  box-shadow: 0 0 0 1.5px var(--v3-brand);
}

.preset-card em {
  font-style: normal;
  float: right;
  font-size: 11.5px;
  font-weight: 650;
  color: var(--v3-brand-ink);
}

.preset-card b {
  display: block;
  font-size: 14px;
  color: var(--v3-ink);
}

.preset-card span {
  display: block;
  margin-top: 4px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.set-card {
  padding: 2px 20px;
  border-radius: var(--v3-r-card);
  background: var(--v3-surface);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.set-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 24px;
  align-items: center;
  padding: 16px 0;
}

.set-row + .set-row {
  box-shadow: 0 -1px 0 var(--v3-line);
}

.set-row__ti {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--v3-ink);
}

.set-row__de {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
  max-width: 540px;
}

.set-row__ctrl {
  flex-shrink: 0;
}

.edit-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 4px;
}

.dispatch-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(195px, 1fr));
  gap: 10px;
  margin: 0;
}

.dispatch-item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 11px 14px;
  border-radius: 12px;
  background: var(--v3-surface-2);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.dispatch-item dt {
  font-size: 11.5px;
  color: var(--v3-ink-3);
}

.dispatch-item dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}

.agent-pool-callout {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.agent-pool-callout__info {
  min-width: 0;
}

.agent-pool-callout__title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--n-800);
}

.agent-pool-callout__desc {
  margin-top: 2px;
  font-size: 11.5px;
  line-height: 18px;
  color: var(--n-500);
}

.workspace-list {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.workspace-card {
  padding: 14px 16px;
  border-radius: 14px;
  background: var(--v3-surface);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.workspace-card__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}

.workspace-card__title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--v3-ink);
}

.workspace-card__key {
  margin-left: 6px;
  font-family: var(--font-mono);
  font-size: 11.5px;
  color: var(--v3-ink-3);
}

.workspace-card__sub {
  margin-top: 2px;
  font-size: 12px;
  color: var(--v3-ink-3);
}

.workspace-card__actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.workspace-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(185px, 1fr));
  gap: 10px 14px;
  margin: 0;
}

.workspace-item dt {
  font-size: 11px;
  color: var(--v3-ink-3);
  margin-bottom: 2px;
}

.workspace-item dd {
  margin: 0;
  font-size: 12.5px;
  color: var(--v3-ink);
  overflow-wrap: anywhere;
}

.workspace-card__warning {
  margin-top: 10px;
  padding: 8px 10px;
  border-radius: 9px;
  font-size: 11.5px;
  color: var(--v3-warn);
  background: var(--v3-warn-soft);
}

.workspace-editor {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 16px;
  border-radius: 14px;
  background: var(--v3-surface-2);
  box-shadow: 0 0 0 1px var(--v3-line);
}

.workspace-editor__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink);
}

.field-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 12px;
}

.field-block {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.field-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--v3-ink-2);
}

.field-hint {
  font-size: 11.5px;
  color: var(--v3-ink-3);
}

/* ---------- 浮动保存栏 ---------- */
.savebar {
  position: fixed;
  left: 50%;
  bottom: 22px;
  transform: translateX(-50%);
  background: var(--v3-ink);
  color: var(--v3-bg);
  padding: 9px 12px 9px 20px;
  border-radius: 99px;
  display: flex;
  align-items: center;
  gap: 16px;
  box-shadow: var(--v3-sh-3);
  z-index: 45;
  font-size: 13px;
  font-weight: 560;
}

.savebar__actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.savebar__ghost {
  height: 30px;
  padding: 0 12px;
  border: 0;
  border-radius: 99px;
  background: transparent;
  color: inherit;
  font-size: 12.5px;
  font-weight: 560;
  cursor: pointer;
}

.savebar__ghost:hover {
  background: rgba(128, 128, 128, 0.22);
}

.savebar__pri {
  height: 30px;
  padding: 0 14px;
  border: 0;
  border-radius: 99px;
  background: var(--v3-brand-btn);
  color: #ffffff;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.savebar__pri:hover {
  background: var(--v3-brand-btn-hover);
}

@media (max-width: 1100px) {
  .set-layout {
    grid-template-columns: 1fr;
    gap: 16px;
  }

  .set-nav {
    position: static;
    flex-direction: row;
    overflow-x: auto;
  }

  .set-nav button {
    white-space: nowrap;
  }
}

@media (max-width: 760px) {
  .panel__head,
  .agent-pool-callout {
    flex-direction: column;
    align-items: flex-start;
  }

  .sumstrip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .preset-grid {
    grid-template-columns: 1fr;
  }

  .set-row {
    grid-template-columns: 1fr;
    gap: 12px;
  }

  .set-card {
    padding: 2px 14px;
  }

  .savebar {
    left: 12px;
    right: 12px;
    transform: none;
    justify-content: space-between;
    border-radius: 16px;
  }
}
</style>
