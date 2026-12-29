<script setup lang="ts">
import { computed, ref } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createApiToken,
  deleteApiToken,
  isApiTokenEndpointNotReady,
  listApiTokenScopes,
  listApiTokens,
  revealApiToken,
  revokeApiToken,
  type ApiTokenRecord,
} from '@/api/apiTokens'
import {
  DELETE_ENDPOINT_UNAVAILABLE_TIP,
  NON_COPYABLE_TOKEN_TIP,
  REVEAL_ENDPOINT_UNAVAILABLE_TIP,
  getApiTokenStatusMeta,
  isApiTokenActive,
  isApiTokenCopyable,
  partitionApiTokens,
  type ApiTokenStatusMeta,
} from './apiTokenState'

/**
 * API 令牌（Agent 集成）。
 *
 * 勾选权限范围 → 生成一次性明文令牌；Agent 以
 * `Authorization: Bearer steadtrack_pat_...` 调用 /api/v1 下的 REST 接口。
 * 令牌继承当前用户的项目角色，scope 只做进一步收紧。
 */
const queryClient = useQueryClient()

const tokensQuery = useQuery({
  queryKey: ['api-tokens'],
  queryFn: listApiTokens,
})

const scopesQuery = useQuery({
  queryKey: ['api-token-scopes'],
  queryFn: listApiTokenScopes,
})

const name = ref('')
const selectedScopes = ref<string[]>([])
const expiresInDays = ref(90)

const EXPIRY_OPTIONS = [7, 30, 90, 180, 365]

const canCreate = computed(
  () => name.value.trim().length > 0 && selectedScopes.value.length > 0,
)

const createdToken = ref<string | null>(null)
const createdDialog = ref(false)
const inactiveExpanded = ref(false)
const revokingTokenIds = ref<Record<string, boolean>>({})
const deletingTokenIds = ref<Record<string, boolean>>({})
const copyingTokenId = ref<string | null>(null)

const createMutation = useMutation({
  mutationFn: createApiToken,
  onSuccess: (created) => {
    createdToken.value = created.token
    createdDialog.value = true
    name.value = ''
    selectedScopes.value = []
    void queryClient.invalidateQueries({ queryKey: ['api-tokens'] })
  },
})

const revokeMutation = useMutation({
  mutationFn: (id: string) => revokeApiToken(id),
  onMutate: (id) => {
    revokingTokenIds.value = { ...revokingTokenIds.value, [id]: true }
  },
  onSuccess: () => {
    ElMessage.success('令牌已吊销')
    void queryClient.invalidateQueries({ queryKey: ['api-tokens'] })
  },
  onSettled: (_data, _error, id) => {
    const next = { ...revokingTokenIds.value }
    delete next[id]
    revokingTokenIds.value = next
  },
})

const deleteMutation = useMutation({
  mutationFn: (id: string) => deleteApiToken(id),
  onMutate: (id) => {
    deletingTokenIds.value = { ...deletingTokenIds.value, [id]: true }
  },
  onSuccess: (result) => {
    if (result.status === 'unavailable') {
      ElMessage.info(DELETE_ENDPOINT_UNAVAILABLE_TIP)
      return
    }
    ElMessage.success('令牌记录已删除')
    void queryClient.invalidateQueries({ queryKey: ['api-tokens'] })
  },
  onError: (error: unknown) => {
    if (isApiTokenEndpointNotReady(error)) {
      ElMessage.info(DELETE_ENDPOINT_UNAVAILABLE_TIP)
      return
    }
    const message = error instanceof Error && error.message ? error.message : '删除失败，请稍后重试'
    ElMessage.error(message)
  },
  onSettled: (_data, _error, id) => {
    const next = { ...deletingTokenIds.value }
    delete next[id]
    deletingTokenIds.value = next
  },
})

function submit(): void {
  if (!canCreate.value || createMutation.isPending.value) {
    return
  }
  createMutation.mutate({
    name: name.value.trim(),
    scopes: selectedScopes.value,
    expiresInDays: expiresInDays.value,
  })
}

async function copyText(text: string, errorTip: string): Promise<void> {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('令牌已复制')
  } catch {
    ElMessage.error(errorTip)
  }
}

async function copyToken(): Promise<void> {
  if (!createdToken.value) {
    return
  }
  await copyText(createdToken.value, '复制失败，请手动选择文本')
}

async function handleCopyExisting(raw: unknown): Promise<void> {
  const token = raw as ApiTokenRecord
  if (!isApiTokenCopyable(token) || copyingTokenId.value !== null) {
    return
  }
  copyingTokenId.value = token.id
  try {
    const result = await revealApiToken(token.id)
    if (result.status === 'unavailable') {
      ElMessage.info(REVEAL_ENDPOINT_UNAVAILABLE_TIP)
      return
    }
    await copyText(result.token, '复制失败，请稍后重试')
  } catch (error: unknown) {
    if (isApiTokenEndpointNotReady(error)) {
      ElMessage.info(REVEAL_ENDPOINT_UNAVAILABLE_TIP)
      return
    }
    const message = error instanceof Error && error.message ? error.message : '复制失败，请稍后重试'
    ElMessage.error(message)
  } finally {
    copyingTokenId.value = null
  }
}

async function confirmRevoke(raw: unknown): Promise<void> {
  const token = raw as ApiTokenRecord
  if (revokingTokenIds.value[token.id]) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `吊销后使用该令牌的 Agent 将立即无法访问 API，操作不可恢复。确定吊销「${token.name}」？`,
      '吊销 API 令牌？',
      { type: 'warning', confirmButtonText: '吊销', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  revokeMutation.mutate(token.id)
}

async function confirmDelete(raw: unknown): Promise<void> {
  const token = raw as ApiTokenRecord
  // 防御性校验：仅允许删除不可用记录，禁止误删在用令牌
  if (isApiTokenActive(token) || deletingTokenIds.value[token.id]) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `删除后将清除历史令牌「${token.name}」的记录且无法恢复。确定删除？`,
      '删除历史令牌？',
      { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  deleteMutation.mutate(token.id)
}

function toggleInactiveSection(): void {
  inactiveExpanded.value = !inactiveExpanded.value
}

function formatTime(value: string | null): string {
  if (!value) {
    return '—'
  }
  return new Date(value).toLocaleString('zh-CN', { hour12: false })
}

function statusMeta(raw: unknown): ApiTokenStatusMeta {
  return getApiTokenStatusMeta(raw as ApiTokenRecord, partitionedTokens.value.evaluatedAt)
}

function canCopyRow(raw: unknown): boolean {
  return isApiTokenCopyable(raw as ApiTokenRecord)
}

const tokens = computed(() => tokensQuery.data.value ?? [])
const partitionedTokens = computed(() => {
  const evaluatedAt = Date.now()
  return {
    ...partitionApiTokens(tokens.value, evaluatedAt),
    evaluatedAt,
  }
})
const activeTokens = computed(() => partitionedTokens.value.active)
const inactiveTokens = computed(() => partitionedTokens.value.inactive)

const USAGE_EXAMPLE = `curl -H "Authorization: Bearer steadtrack_pat_xxx" \\
  https://steadtrack.example.com/api/v1/projects/PAY/work-items`
</script>

<template>
  <section class="token-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">API 令牌</h1>
        <p class="page-sub">
          为 Agent / 脚本签发个人访问令牌：勾选可用接口范围，令牌以你的身份调用 REST API，
          项目内权限仍按你的项目角色判定
        </p>
      </div>
    </header>

    <div class="token-grid">
      <el-card shadow="never" class="token-card">
        <template #header>
          <div class="card-title">新建令牌</div>
        </template>

        <el-form label-position="top" @submit.prevent>
          <el-form-item label="名称">
            <el-input
              v-model="name"
              maxlength="64"
              placeholder="如：CI Agent、需求同步机器人"
            />
          </el-form-item>

          <el-form-item label="API 权限">
            <el-skeleton v-if="scopesQuery.isPending.value" :rows="4" animated />
            <el-checkbox-group v-else v-model="selectedScopes" class="scope-grid">
              <el-checkbox
                v-for="scope in scopesQuery.data.value ?? []"
                :key="scope.code"
                :value="scope.code"
                class="scope-item"
              >
                <span class="scope-code">{{ scope.code }}</span>
                <span class="scope-label">{{ scope.label }}</span>
              </el-checkbox>
            </el-checkbox-group>
            <div class="scope-hint">
              未勾选的接口一律返回 403（2013）；令牌无法访问认证、令牌管理与通知接口。
            </div>
          </el-form-item>

          <el-form-item label="有效期">
            <el-select v-model="expiresInDays" class="expiry-select">
              <el-option
                v-for="days in EXPIRY_OPTIONS"
                :key="days"
                :label="`${days} 天`"
                :value="days"
              />
            </el-select>
          </el-form-item>

          <el-button
            type="primary"
            :disabled="!canCreate"
            :loading="createMutation.isPending.value"
            @click="submit"
          >
            生成令牌
          </el-button>
        </el-form>
      </el-card>

      <el-card shadow="never" class="token-card token-list-card">
        <template #header>
          <div class="card-header-row">
            <div class="card-title">已签发令牌</div>
            <span class="card-summary tabular">共 {{ tokens.length }} 条</span>
          </div>
        </template>

        <el-skeleton v-if="tokensQuery.isPending.value" :rows="5" animated />

        <div v-else class="token-partitions">
          <section class="token-section" data-test="active-tokens-section">
            <div class="section-head">
              <div class="section-title-group">
                <h2 class="section-title">当前可用</h2>
                <span
                  class="section-badge section-badge--active tabular"
                  data-test="active-tokens-count"
                >
                  {{ activeTokens.length }}
                </span>
              </div>
              <span class="section-desc">未吊销且在有效期内的令牌</span>
            </div>

            <div
              v-if="activeTokens.length === 0"
              class="section-empty"
              data-test="active-tokens-empty"
            >
              暂无可用令牌，可在左侧新建令牌
            </div>

            <el-table
              v-else
              :data="activeTokens"
              size="small"
              data-test="active-tokens-table"
            >
              <el-table-column prop="name" label="名称" min-width="120" />
              <el-table-column label="前缀" min-width="170">
                <template #default="{ row }">
                  <code class="mono">{{ row.tokenPrefix }}…</code>
                </template>
              </el-table-column>
              <el-table-column label="权限" min-width="200">
                <template #default="{ row }">
                  <el-tag
                    v-for="code in row.scopes"
                    :key="code"
                    size="small"
                    effect="plain"
                    class="scope-tag"
                  >
                    {{ code }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="创建时间" min-width="150">
                <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
              </el-table-column>
              <el-table-column label="过期时间" min-width="150">
                <template #default="{ row }">{{ formatTime(row.expiresAt) }}</template>
              </el-table-column>
              <el-table-column label="最近使用" min-width="150">
                <template #default="{ row }">{{ formatTime(row.lastUsedAt) }}</template>
              </el-table-column>
              <el-table-column label="状态" width="90">
                <template #default="{ row }">
                  <el-tag
                    size="small"
                    :type="statusMeta(row).tagType"
                    :effect="statusMeta(row).tagEffect"
                    :data-status="statusMeta(row).status"
                  >
                    {{ statusMeta(row).label }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="136" fixed="right">
                <template #default="{ row }">
                  <div class="row-actions">
                    <el-tooltip
                      :disabled="canCopyRow(row)"
                      :content="NON_COPYABLE_TOKEN_TIP"
                      placement="top"
                    >
                      <span
                        class="action-tooltip-wrap"
                        :title="canCopyRow(row) ? undefined : NON_COPYABLE_TOKEN_TIP"
                      >
                        <el-button
                          text
                          type="primary"
                          size="small"
                          :disabled="!canCopyRow(row)"
                          :loading="copyingTokenId === row.id"
                          data-test="copy-token-btn"
                          @click="handleCopyExisting(row)"
                        >
                          复制
                        </el-button>
                      </span>
                    </el-tooltip>
                    <el-button
                      text
                      type="danger"
                      size="small"
                      :loading="Boolean(revokingTokenIds[row.id])"
                      data-test="revoke-token-btn"
                      @click="confirmRevoke(row)"
                    >
                      吊销
                    </el-button>
                  </div>
                </template>
              </el-table-column>
            </el-table>
          </section>

          <section class="token-section token-section--inactive" data-test="inactive-tokens-section">
            <button
              type="button"
              class="section-toggle"
              :aria-expanded="inactiveExpanded"
              data-test="inactive-tokens-toggle"
              @click="toggleInactiveSection"
            >
              <span class="section-title-group">
                <span class="section-title">不可用（历史废弃）</span>
                <span
                  class="section-badge section-badge--inactive tabular"
                  data-test="inactive-tokens-count"
                >
                  {{ inactiveTokens.length }}
                </span>
                <span class="section-desc">包含已过期与已吊销记录</span>
              </span>
              <span class="section-toggle__state">
                <span>{{ inactiveExpanded ? '收起' : '展开' }}</span>
                <span
                  class="section-toggle__chevron"
                  :class="{ 'is-expanded': inactiveExpanded }"
                  aria-hidden="true"
                >
                  ▸
                </span>
              </span>
            </button>

            <div
              v-if="inactiveExpanded"
              class="section-body"
              data-test="inactive-tokens-body"
            >
              <div
                v-if="inactiveTokens.length === 0"
                class="section-empty"
                data-test="inactive-tokens-empty"
              >
                暂无已过期或已吊销的历史令牌
              </div>

              <el-table
                v-else
                :data="inactiveTokens"
                size="small"
                data-test="inactive-tokens-table"
              >
                <el-table-column prop="name" label="名称" min-width="120" />
                <el-table-column label="前缀" min-width="170">
                  <template #default="{ row }">
                    <code class="mono">{{ row.tokenPrefix }}…</code>
                  </template>
                </el-table-column>
                <el-table-column label="权限" min-width="200">
                  <template #default="{ row }">
                    <el-tag
                      v-for="code in row.scopes"
                      :key="code"
                      size="small"
                      effect="plain"
                      class="scope-tag"
                    >
                      {{ code }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="创建时间" min-width="150">
                  <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
                </el-table-column>
                <el-table-column label="过期时间" min-width="150">
                  <template #default="{ row }">{{ formatTime(row.expiresAt) }}</template>
                </el-table-column>
                <el-table-column label="最近使用" min-width="150">
                  <template #default="{ row }">{{ formatTime(row.lastUsedAt) }}</template>
                </el-table-column>
                <el-table-column label="状态" width="90">
                  <template #default="{ row }">
                    <el-tag
                      size="small"
                      :type="statusMeta(row).tagType"
                      :effect="statusMeta(row).tagEffect"
                      :data-status="statusMeta(row).status"
                    >
                      {{ statusMeta(row).label }}
                    </el-tag>
                  </template>
                </el-table-column>
                <el-table-column label="操作" width="90" fixed="right">
                  <template #default="{ row }">
                    <div class="row-actions">
                      <el-button
                        text
                        type="danger"
                        size="small"
                        :loading="Boolean(deletingTokenIds[row.id])"
                        data-test="delete-token-btn"
                        @click="confirmDelete(row)"
                      >
                        删除
                      </el-button>
                    </div>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </section>
        </div>
      </el-card>

      <el-card shadow="never" class="token-card usage-card">
        <template #header>
          <div class="card-title">Agent 调用方式</div>
        </template>
        <p class="usage-desc">
          令牌放在 <code class="mono">Authorization: Bearer</code> 请求头中，调用与浏览器相同的
          REST 接口；权限范围与示例：
        </p>
        <ul class="usage-list">
          <li><code class="mono">workitem:read</code> 查询项目工作项、看板、活动与评论</li>
          <li><code class="mono">workitem:write</code> 新建 / 修改 / 删除 / 恢复工作项（含状态流转）</li>
          <li><code class="mono">comment:write</code> 发表与维护评论</li>
          <li><code class="mono">project:read</code> / <code class="mono">project:write</code> 项目查询与维护</li>
        </ul>
        <pre class="usage-code">{{ USAGE_EXAMPLE }}</pre>
        <p class="usage-desc">
          令牌仅在创建时显示一次，请立即保存到 Agent 的密钥管理中；泄露后在此吊销即可立即失效。
        </p>
      </el-card>
    </div>

    <el-dialog
      v-model="createdDialog"
      title="令牌已生成"
      width="620px"
      :close-on-click-modal="false"
      @closed="createdToken = null"
    >
      <p class="dialog-tip">
        这是唯一一次显示完整令牌。关闭后无法再次查看，请立即复制保存。
      </p>
      <div class="token-box">
        <code class="mono">{{ createdToken }}</code>
      </div>
      <template #footer>
        <el-button @click="createdDialog = false">关闭</el-button>
        <el-button type="primary" @click="copyToken">复制令牌</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.token-page {
  max-width: var(--page-max);
  margin-inline: auto;
}

.token-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.4fr);
  gap: 14px;
  align-items: start;
}

.usage-card {
  grid-column: 1 / -1;
}

.card-header-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.card-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-900);
}

.card-summary {
  font-size: 12px;
  color: var(--n-500);
}

.token-partitions {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.token-section {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.token-section--inactive {
  padding-top: 14px;
  border-top: 1px solid var(--n-200);
}

.section-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.section-title-group {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.section-title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--n-800);
}

.section-desc {
  font-size: 12px;
  color: var(--n-500);
}

.section-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 22px;
  height: 20px;
  padding: 0 7px;
  font-size: 11px;
  font-weight: 600;
  border-radius: var(--r-full);
}

.section-badge--active {
  color: var(--success-text);
  background: var(--success-bg);
  border: 1px solid var(--success-bd);
}

.section-badge--inactive {
  color: var(--n-600);
  background: var(--n-100);
  border: 1px solid var(--n-200);
}

.section-toggle {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  padding: 8px 10px;
  color: var(--n-800);
  text-align: left;
  cursor: pointer;
  background: var(--n-25);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
  transition: background-color 140ms var(--ease), border-color 140ms var(--ease);
}

.section-toggle:hover {
  background: var(--n-100);
  border-color: var(--n-300);
}

.section-toggle__state {
  display: inline-flex;
  flex-shrink: 0;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  color: var(--n-600);
}

.section-toggle__chevron {
  display: inline-block;
  font-size: 12px;
  transition: transform 140ms var(--ease);
}

.section-toggle__chevron.is-expanded {
  transform: rotate(90deg);
}

.section-body {
  display: flex;
  flex-direction: column;
}

.section-empty {
  padding: 18px 14px;
  font-size: 12.5px;
  color: var(--n-500);
  text-align: center;
  background: var(--n-25);
  border: 1px dashed var(--n-200);
  border-radius: var(--r-md);
}

.row-actions {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
}

.action-tooltip-wrap {
  display: inline-flex;
}

.scope-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 4px 12px;
  width: 100%;
}

.scope-item {
  height: 30px;
}

.scope-code {
  margin-right: 6px;
  font-family: var(--font-mono);
  font-size: 12px;
}

.scope-label {
  font-size: 12px;
  color: var(--n-500);
}

.scope-hint {
  margin-top: 6px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-500);
}

.expiry-select {
  width: 160px;
}

.scope-tag {
  margin: 1px 4px 1px 0;
}

.mono {
  font-family: var(--font-mono);
}

.usage-desc {
  margin: 0 0 8px;
  font-size: 13px;
  line-height: 20px;
  color: var(--v3-ink-2);
}

.usage-list {
  margin: 0 0 10px;
  padding-left: 18px;
  font-size: 13px;
  line-height: 22px;
  color: var(--v3-ink-2);
}

.usage-code {
  margin: 0 0 10px;
  padding: 10px 12px;
  overflow-x: auto;
  font-family: var(--font-mono);
  font-size: 12px;
  line-height: 18px;
  color: var(--n-800);
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

.dialog-tip {
  margin: 0 0 10px;
  font-size: 13px;
  color: var(--warning-text);
}

.token-box {
  padding: 12px 14px;
  overflow-x: auto;
  font-size: 13px;
  line-height: 20px;
  word-break: break-all;
  background: var(--n-50);
  border: 1px solid var(--n-200);
  border-radius: var(--r-md);
}

@media (max-width: 1100px) {
  .token-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
