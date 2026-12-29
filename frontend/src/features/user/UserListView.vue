<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { keepPreviousData, useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  createUser,
  listUsers,
  updateUser,
  type UserCreatePayload,
  type UserRecord,
  type UserUpdatePayload,
} from '@/api/users'
import { ApiError, type PageResult } from '@/api/types'
import SegmentedControl, { type SegmentOption } from '@/components/ui/SegmentedControl.vue'
import { formatDateTime } from '@/features/project/projectFormat'
import { useAuthStore } from '@/stores/auth'
import { useDebouncedKeyword } from './useDebouncedKeyword'

/**
 * 用户管理（v3.0 扁平化重构）。
 *
 * 账号类型列 = 系统管理员 / 普通用户；项目角色在项目设置中单独配置。
 */
const auth = useAuthStore()
const queryClient = useQueryClient()

const USER_PAGE_SIZES = [10, 20, 50] as const

const page = ref(1)
const size = ref<number>(10)
// 关键字 300ms 防抖：只有 appliedKeyword 进入查询；关键字变化时回到第 1 页。
const { keywordDraft, appliedKeyword, applyKeyword } = useDebouncedKeyword({
  onApply: () => {
    page.value = 1
  },
})

type UserStatusTab = 'ALL' | 'ACTIVE' | 'DISABLED'
const statusTab = ref<UserStatusTab>('ALL')

const statusParam = computed<'ACTIVE' | 'DISABLED' | undefined>(() =>
  statusTab.value === 'ALL' ? undefined : statusTab.value,
)

const queryKey = computed(() => [
  'users',
  { keyword: appliedKeyword.value, status: statusTab.value, page: page.value, size: size.value },
] as const)

const { data, isFetching } = useQuery({
  queryKey,
  queryFn: () =>
    listUsers({
      keyword: appliedKeyword.value || undefined,
      status: statusParam.value,
      page: page.value,
      size: size.value,
    }),
  placeholderData: keepPreviousData,
})

/** 轻量账号摘要查询：供 KPI 卡片统计总数、启用、停用、管理员分布。 */
const summaryQuery = useQuery({
  queryKey: ['users', 'summary'] as const,
  queryFn: () => listUsers({ page: 1, size: 100 }),
})

const rows = computed<UserRecord[]>(() => data.value?.list ?? [])
const total = computed(() => data.value?.total ?? 0)

const summaryList = computed<UserRecord[]>(() => summaryQuery.data.value?.list ?? rows.value)
const summaryTotal = computed(() => summaryQuery.data.value?.total ?? total.value)
const summaryActiveCount = computed(
  () => summaryList.value.filter((item) => item.status === 'ACTIVE').length,
)
const summaryDisabledCount = computed(
  () => summaryList.value.filter((item) => item.status === 'DISABLED').length,
)
const summaryAdminCount = computed(
  () => summaryList.value.filter((item) => item.systemAdmin).length,
)

const statusOptions = computed<ReadonlyArray<SegmentOption>>(() => [
  { value: 'ALL', label: '全部', badge: summaryTotal.value, dataTest: 'user-status-all' },
  {
    value: 'ACTIVE',
    label: '启用',
    badge: summaryActiveCount.value,
    badgeTone: 'ok',
    dataTest: 'user-status-active',
  },
  {
    value: 'DISABLED',
    label: '停用',
    badge: summaryDisabledCount.value > 0 ? summaryDisabledCount.value : null,
    badgeTone: 'err',
    dataTest: 'user-status-disabled',
  },
])

function setStatusTab(next: UserStatusTab): void {
  if (statusTab.value === next) {
    return
  }
  statusTab.value = next
  page.value = 1
}

function onSegmentChange(value: string): void {
  setStatusTab(value as UserStatusTab)
}

function onSizeChange(nextSize: number): void {
  size.value = nextSize
  page.value = 1
}

const rangeStart = computed(() => (rows.value.length === 0 ? 0 : (page.value - 1) * size.value + 1))
const rangeEnd = computed(() =>
  rows.value.length === 0 ? 0 : (page.value - 1) * size.value + rows.value.length,
)

// 筛选、停用或删除后页码越界时自动收敛到最后一页，避免停留在空页。
watch(data, (value) => {
  if (!value) {
    return
  }
  const maxPage = Math.max(1, Math.ceil(value.total / size.value))
  if (page.value > maxPage) {
    page.value = maxPage
  }
})

function invalidate(): void {
  void queryClient.invalidateQueries({ queryKey: ['users'] })
}

const DEFAULT_AVATAR_GRADIENT = 'linear-gradient(145deg, #7B6BF2, #5442C8)'

const AVATAR_GRADIENTS: ReadonlyArray<string> = [
  DEFAULT_AVATAR_GRADIENT,
  'linear-gradient(145deg, #4B8CF5, #2962C7)',
  'linear-gradient(145deg, #21A68D, #0D7A67)',
  'linear-gradient(145deg, #E38B37, #BE631B)',
  'linear-gradient(145deg, #D95E8B, #AC3A66)',
]

function avatarGradient(seed: string): string {
  let hash = 0
  for (let i = 0; i < seed.length; i += 1) {
    hash = (hash * 31 + seed.charCodeAt(i)) >>> 0
  }
  return AVATAR_GRADIENTS[hash % AVATAR_GRADIENTS.length] ?? DEFAULT_AVATAR_GRADIENT
}

// ---------- 新建 ----------
const createVisible = ref(false)
const createFormRef = ref<FormInstance>()
const createForm = reactive({
  username: '',
  displayName: '',
  email: '',
  password: '',
  systemAdmin: false,
})

const createRules: FormRules = {
  username: [
    { required: true, message: '请输入用户名', trigger: 'blur' },
    { min: 3, max: 64, message: '长度 3–64', trigger: 'blur' },
    {
      pattern: /^[A-Za-z0-9._-]+$/,
      message: '只允许字母、数字、点、下划线、连字符',
      trigger: 'blur',
    },
  ],
  displayName: [{ required: true, message: '请输入昵称', trigger: 'blur' }],
  email: [{ type: 'email', message: '邮箱格式非法', trigger: 'blur' }],
  password: [
    { required: true, message: '请输入初始密码', trigger: 'blur' },
    { min: 8, max: 128, message: '密码 8–128 位', trigger: 'blur' },
  ],
}

const createMutation = useMutation({
  mutationFn: (payload: UserCreatePayload) => createUser(payload),
  onSuccess: () => {
    ElMessage.success('用户已创建')
    createVisible.value = false
    invalidate()
  },
})

async function submitCreate(): Promise<void> {
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  createMutation.mutate({
    username: createForm.username.trim(),
    displayName: createForm.displayName.trim(),
    email: createForm.email.trim() || undefined,
    password: createForm.password,
    systemAdmin: createForm.systemAdmin,
  })
}

function openCreate(): void {
  createForm.username = ''
  createForm.displayName = ''
  createForm.email = ''
  createForm.password = ''
  createForm.systemAdmin = false
  createVisible.value = true
}

// ---------- 编辑 ----------
const editVisible = ref(false)
const editFormRef = ref<FormInstance>()
const editTarget = ref<UserRecord | null>(null)
const editForm = reactive({ displayName: '', email: '', systemAdmin: false })
/** 弹窗内业务错误（如最后一个管理员保护 2022），不能只靠全局 Toast。 */
const editError = ref('')

/** 与「停用自己」一致：不允许改自己的管理员标记，避免自我降权后失去入口。 */
const editIsSelf = computed(() => editTarget.value !== null && isSelf(editTarget.value))

/** 保存成功后把返回的最新记录合并进列表缓存，列表刷新前也先更新本地行。 */
function mergeUserIntoCaches(updated: UserRecord): void {
  queryClient.setQueriesData<PageResult<UserRecord>>({ queryKey: ['users'] }, (old) => {
    if (!old || !Array.isArray(old.list)) {
      return old
    }
    return {
      ...old,
      list: old.list.map((item) => (item.id === updated.id ? updated : item)),
    }
  })
}

interface EditVariables {
  id: string
  body: UserUpdatePayload
  /** 管理员标记是否变化：变化后 JWT 声明不会立即更新，提示下次登录生效。 */
  adminChanged: boolean
}

const editRules: FormRules = {
  displayName: [{ required: true, message: '请输入昵称', trigger: 'blur' }],
  email: [{ type: 'email', message: '邮箱格式非法', trigger: 'blur' }],
}

const editMutation = useMutation({
  mutationFn: (payload: EditVariables) => updateUser(payload.id, payload.body),
  onSuccess: (updated, variables) => {
    editTarget.value = updated
    mergeUserIntoCaches(updated)
    ElMessage.success(
      variables.adminChanged ? '已保存，管理员标记将在该用户下次登录后生效' : '已保存',
    )
    editVisible.value = false
    invalidate()
  },
  onError: (error) => {
    if (error instanceof ApiError && error.code === 2022) {
      editError.value = '至少保留一个系统管理员，该操作被拒绝'
    }
  },
})

function openEdit(row: UserRecord): void {
  editTarget.value = row
  editForm.displayName = row.displayName
  editForm.email = row.email ?? ''
  editForm.systemAdmin = row.systemAdmin
  editError.value = ''
  editVisible.value = true
}

async function submitEdit(): Promise<void> {
  const valid = await editFormRef.value?.validate().catch(() => false)
  if (!valid || !editTarget.value) {
    return
  }
  const adminChanged = editForm.systemAdmin !== editTarget.value.systemAdmin
  editError.value = ''
  editMutation.mutate({
    id: editTarget.value.id,
    body: {
      displayName: editForm.displayName.trim(),
      email: editForm.email.trim(),
      systemAdmin: editForm.systemAdmin,
    },
    adminChanged,
  })
}

// ---------- 重置密码 ----------
async function resetPassword(row: UserRecord): Promise<void> {
  try {
    const { value } = await ElMessageBox.prompt(
      `为「${row.displayName}」设置新密码（8–128 位）。重置后该用户所有会话立即失效。`,
      '重置密码',
      {
        inputType: 'password',
        inputPlaceholder: '新密码',
        inputValidator: (v) => (v && v.length >= 8 && v.length <= 128) || '密码需 8–128 位',
      },
    )
    await updateUser(row.id, { password: value })
    ElMessage.success('密码已重置，该用户需重新登录')
  } catch {
    // 用户取消
  }
}

// ---------- 停用 / 启用 ----------
async function toggleStatus(row: UserRecord): Promise<void> {
  const next = row.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE'
  const verb = next === 'DISABLED' ? '停用' : '启用'
  try {
    await ElMessageBox.confirm(
      next === 'DISABLED'
        ? `停用「${row.displayName}」？该用户将立即失去登录与全部会话，历史数据保留。`
        : `启用「${row.displayName}」？`,
      `${verb}账号`,
      { type: next === 'DISABLED' ? 'warning' : 'info' },
    )
  } catch {
    return
  }
  try {
    await updateUser(row.id, { status: next })
    ElMessage.success(`已${verb}`)
    invalidate()
  } catch {
    // 全局拦截器已提示
  }
}

function isSelf(row: UserRecord): boolean {
  return auth.user?.id === row.id
}

/** el-table 的 slot row 类型为 DefaultRow；此处收敛为业务类型。 */
function asUser(row: unknown): UserRecord {
  return row as UserRecord
}
</script>

<template>
  <section class="users-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">
          用户管理
          <span class="count-badge">{{ total }}</span>
        </h1>
        <p class="page-sub">
          管理系统账号、管理员权限与启停状态 · 停用用户无法登录，历史数据保留
        </p>
      </div>
      <div class="page-head__actions">
        <el-button type="primary" @click="openCreate">
          <span class="i-carbon-add mr-1" />新建用户
        </el-button>
      </div>
    </header>

    <div class="user-kpis" data-test="user-kpi-strip">
      <button
        type="button"
        class="user-kpi"
        :class="{ 'is-active': statusTab === 'ALL' }"
        data-test="kpi-total"
        @click="setStatusTab('ALL')"
      >
        <span class="user-kpi__label">账号总数</span>
        <strong class="user-kpi__value">{{ summaryTotal }}</strong>
        <span class="user-kpi__hint">全部注册账号</span>
      </button>

      <button
        type="button"
        class="user-kpi"
        :class="{ 'is-active': statusTab === 'ACTIVE' }"
        data-test="kpi-active"
        @click="setStatusTab('ACTIVE')"
      >
        <span class="user-kpi__label">启用中</span>
        <strong class="user-kpi__value is-ok">{{ summaryActiveCount }}</strong>
        <span class="user-kpi__hint">点击筛选启用账号</span>
      </button>

      <button
        type="button"
        class="user-kpi"
        :class="{ 'is-active': statusTab === 'DISABLED' }"
        data-test="kpi-disabled"
        @click="setStatusTab('DISABLED')"
      >
        <span class="user-kpi__label">已停用</span>
        <strong class="user-kpi__value is-err">{{ summaryDisabledCount }}</strong>
        <span class="user-kpi__hint">点击筛选停用账号</span>
      </button>

      <div class="user-kpi is-static" data-test="kpi-admin">
        <span class="user-kpi__label">系统管理员</span>
        <strong class="user-kpi__value is-brand">{{ summaryAdminCount }}</strong>
        <span class="user-kpi__hint">拥有全局系统权限</span>
      </div>
    </div>

    <div class="v3-surface-card users-surface">
      <div class="users-toolbar">
        <SegmentedControl
          :model-value="statusTab"
          :options="statusOptions"
          aria-label="账号状态筛选"
          list-data-test="user-status-tabs"
          @change="onSegmentChange"
        />

        <div class="users-toolbar__right">
          <el-input
            v-model="keywordDraft"
            placeholder="搜索用户名、昵称、邮箱"
            clearable
            class="users-search"
            @keyup.enter="applyKeyword"
            @clear="applyKeyword"
          >
            <template #prefix><span class="i-carbon-search text-[14px]" /></template>
          </el-input>
        </div>
      </div>

      <el-table
        v-loading="isFetching"
        :data="rows"
        row-key="id"
        height="100%"
        class="users-table"
      >
        <el-table-column label="用户" min-width="240">
          <template #default="{ row }">
            <div class="user-cell">
              <span
                class="v3-avatar"
                :style="{ background: avatarGradient(row.username || row.id) }"
              >
                <img
                  v-if="row.avatarUrl"
                  :src="row.avatarUrl"
                  :alt="`${row.displayName || row.username} 头像`"
                />
                <template v-else>{{ (row.displayName || row.username).slice(0, 1) }}</template>
              </span>
              <div class="user-cell__info">
                <div class="user-cell__name">
                  <span class="truncate">{{ row.displayName }}</span>
                  <span v-if="isSelf(asUser(row))" class="self-pill" title="当前登录账号">我</span>
                </div>
                <div class="user-cell__mail" :class="{ 'is-empty': !row.email }">
                  {{ row.email || '未填写' }}
                </div>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="用户名" width="150">
          <template #default="{ row }">
            <span class="mono user-username">{{ row.username }}</span>
          </template>
        </el-table-column>

        <el-table-column label="账号类型" width="136">
          <template #default="{ row }">
            <span class="role-pill" :class="row.systemAdmin ? 'is-admin' : 'is-member'">
              {{ row.systemAdmin ? '系统管理员' : '普通用户' }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="104">
          <template #default="{ row }">
            <span class="status-pill" :class="row.status === 'ACTIVE' ? 'is-active' : 'is-disabled'">
              <i class="status-pill__dot" aria-hidden="true" />
              {{ row.status === 'ACTIVE' ? '启用' : '停用' }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="最近登录" width="168">
          <template #default="{ row }">
            <span class="user-time">{{ formatDateTime(row.lastLoginAt) }}</span>
          </template>
        </el-table-column>

        <el-table-column label="" width="56" align="right">
          <template #default="{ row }">
            <el-dropdown trigger="click">
              <button class="icon-btn icon-btn--sm" type="button" aria-label="更多操作">
                <span class="i-carbon-overflow-menu-horizontal text-[15px]" />
              </button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item @click="openEdit(asUser(row))">编辑资料</el-dropdown-item>
                  <el-dropdown-item @click="resetPassword(asUser(row))">重置密码</el-dropdown-item>
                  <el-dropdown-item
                    v-if="!isSelf(asUser(row))"
                    divided
                    @click="toggleStatus(asUser(row))"
                  >
                    {{ row.status === 'ACTIVE' ? '停用账号' : '启用账号' }}
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
          </template>
        </el-table-column>
      </el-table>

      <div class="table-foot">
        <span class="table-foot__info">
          显示第 {{ rangeStart }}–{{ rangeEnd }} 条，共 {{ total }} 条
        </span>
        <el-pagination
          v-model:current-page="page"
          :page-size="size"
          :page-sizes="[...USER_PAGE_SIZES]"
          size="small"
          background
          layout="sizes, prev, pager, next"
          :total="total"
          @size-change="onSizeChange"
        />
      </div>
    </div>

    <!-- 新建用户 -->
    <el-dialog v-model="createVisible" title="新建用户" width="460px" align-center destroy-on-close>
      <el-form ref="createFormRef" :model="createForm" :rules="createRules" label-position="top">
        <el-form-item label="用户名" prop="username">
          <el-input v-model="createForm.username" placeholder="字母、数字、点、下划线、连字符" />
        </el-form-item>
        <el-form-item label="昵称" prop="displayName">
          <el-input v-model="createForm.displayName" placeholder="显示名" />
        </el-form-item>
        <el-form-item label="邮箱" prop="email">
          <el-input v-model="createForm.email" placeholder="可空" />
        </el-form-item>
        <el-form-item label="初始密码" prop="password">
          <el-input
            v-model="createForm.password"
            type="password"
            show-password
            placeholder="8–128 位"
          />
        </el-form-item>
        <el-form-item>
          <el-checkbox v-model="createForm.systemAdmin">设为系统管理员</el-checkbox>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="createMutation.isPending.value" @click="submitCreate">
          创建
        </el-button>
      </template>
    </el-dialog>

    <!-- 编辑资料 -->
    <el-dialog
      v-model="editVisible"
      title="编辑资料"
      width="460px"
      align-center
      destroy-on-close
      @closed="editError = ''"
    >
      <el-alert
        v-if="editError"
        class="edit-error"
        :title="editError"
        type="error"
        :closable="false"
        show-icon
      />
      <el-form ref="editFormRef" :model="editForm" :rules="editRules" label-position="top">
        <el-form-item label="昵称" prop="displayName">
          <el-input v-model="editForm.displayName" />
        </el-form-item>
        <el-form-item label="邮箱" prop="email">
          <el-input v-model="editForm.email" placeholder="可空" />
        </el-form-item>
        <el-form-item label="系统管理员">
          <div class="edit-admin">
            <el-switch
              v-model="editForm.systemAdmin"
              :disabled="editIsSelf"
              data-test="edit-system-admin"
            />
            <span v-if="editIsSelf" class="edit-admin__hint">不能修改自己的管理员标记</span>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editMutation.isPending.value" @click="submitEdit">
          保存
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.users-page {
  max-width: var(--page-max);
  margin-inline: auto;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.user-kpis {
  flex: none;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.user-kpi {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  padding: 13px 16px;
  text-align: left;
  background: var(--v3-surface);
  border: 1px solid var(--v3-line);
  border-radius: var(--v3-r-card);
  box-shadow: var(--v3-sh-1);
  cursor: pointer;
  transition:
    border-color 0.15s var(--ease),
    background 0.15s var(--ease);
}

.user-kpi:hover:not(.is-static) {
  border-color: var(--v3-line-2);
  background: var(--v3-surface-2);
}

.user-kpi.is-active {
  border-color: var(--brand-200);
}

.user-kpi.is-static {
  cursor: default;
}

.user-kpi__label {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.user-kpi__value {
  font-size: 22px;
  line-height: 28px;
  font-weight: 700;
  color: var(--v3-ink);
  font-variant-numeric: tabular-nums;
}

.user-kpi__value.is-ok {
  color: var(--v3-ok);
}

.user-kpi__value.is-err {
  color: var(--v3-err);
}

.user-kpi__value.is-brand {
  color: var(--v3-brand-ink);
}

.user-kpi__hint {
  font-size: 11px;
  color: var(--v3-ink-3);
}

.users-surface {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.users-toolbar {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--v3-line);
}

.users-toolbar__right {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-left: auto;
}

.users-search {
  width: 248px;
}

.users-table {
  flex: 1;
  min-height: 0;
  overflow: hidden;
  --el-table-border-color: var(--v3-line);
  --el-table-header-bg-color: var(--v3-surface-2);
  --el-table-row-hover-bg-color: var(--v3-surface-2);
  --el-table-text-color: var(--v3-ink-2);
  --el-table-header-text-color: var(--v3-ink-3);
  font-size: 13px;
}

.users-table :deep(th.el-table__cell) {
  height: 44px;
  padding: 0;
  font-size: 12px;
  font-weight: 600;
  background: var(--v3-surface-2) !important;
}

.users-table :deep(td.el-table__cell) {
  height: 56px;
  padding: 0;
}

.users-table :deep(.cell) {
  padding: 0 14px;
}

.edit-error {
  margin-bottom: 12px;
}

.edit-admin {
  display: flex;
  align-items: center;
  gap: 10px;
}

.edit-admin__hint {
  font-size: 12px;
  color: var(--v3-ink-3);
}

.user-cell {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.user-cell__info {
  min-width: 0;
  flex: 1;
}

.user-cell__name {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--v3-ink);
}

.self-pill {
  flex: none;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 18px;
  padding: 0 6px;
  font-size: 11px;
  font-weight: 600;
  color: var(--v3-brand-ink);
  background: var(--v3-brand-soft);
  border-radius: var(--r-full);
}

.user-cell__mail {
  margin-top: 2px;
  overflow: hidden;
  font-size: 12px;
  color: var(--v3-ink-3);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.user-cell__mail.is-empty {
  opacity: 0.7;
}

.user-username {
  font-size: 12px;
  color: var(--v3-ink-2);
}

.role-pill {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 9px;
  border-radius: var(--r-full);
  font-size: 12px;
  font-weight: 500;
}

.role-pill.is-admin {
  background: var(--v3-brand-soft);
  color: var(--v3-brand-ink);
}

.role-pill.is-member {
  background: rgba(var(--v3-rgb), 0.06);
  color: var(--v3-ink-2);
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 22px;
  padding: 0 9px;
  border-radius: var(--r-full);
  font-size: 12px;
  font-weight: 500;
}

.status-pill__dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.status-pill.is-active {
  background: var(--v3-ok-soft);
  color: var(--v3-ok);
}

.status-pill.is-disabled {
  background: var(--v3-err-soft);
  color: var(--v3-err);
}

.user-time {
  font-size: 12px;
  color: var(--v3-ink-3);
  font-variant-numeric: tabular-nums;
}

.table-foot {
  flex: none;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-top: auto;
  padding: 12px 16px;
  background: var(--v3-surface-2);
  border-top: 1px solid var(--v3-line);
}

.table-foot__info {
  font-size: 12px;
  color: var(--v3-ink-3);
  font-variant-numeric: tabular-nums;
}

@media (max-width: 1024px) {
  .user-kpis {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 760px) {
  .users-toolbar {
    padding: 12px 14px;
  }

  .users-toolbar__right {
    width: 100%;
    margin-left: 0;
  }

  .users-search {
    width: 100%;
  }
}

@media (max-height: 800px) {
  .page-head {
    margin-bottom: 12px;
  }

  .user-kpis {
    margin-bottom: 10px;
  }

  .user-kpi {
    padding: 10px 14px;
  }

  .users-table :deep(th.el-table__cell) {
    height: 38px;
  }

  .users-table :deep(td.el-table__cell) {
    height: 46px;
  }

  .table-foot {
    padding: 8px 14px;
  }
}
</style>
