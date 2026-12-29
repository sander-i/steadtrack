<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useMutation, useQuery, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, ElMessageBox, type FormInstance, type FormRules } from 'element-plus'
import {
  addMember,
  listInviteCandidates,
  listMembers,
  removeMember,
  updateMember,
  type InviteCandidate,
  type MemberResponse,
} from '@/api/projects'
import { qk } from '@/api/queryKeys'
import { ApiError, type ProjectRole } from '@/api/types'
import {
  isArchivedProject,
  PROJECT_ROLE_LABELS,
  PROJECT_ROLE_OPTIONS,
} from '@/features/project/projectPermissions'
import { formatDate, initialOf } from '@/features/project/projectFormat'
import { useProjectContext } from '@/features/project/useProjectContext'
import { errorMessage } from '@/utils/error'

/**
 * 项目设置 · 成员管理（FR-PROJ-02）。
 *
 * 负责人行角色锁定且不可移除；移除/改角色后立即失效相关查询，
 * 后端同时使该成员的写权限立即失效。
 */
const { projectKey, project } = useProjectContext()
const queryClient = useQueryClient()

const isReadOnly = computed(() => isArchivedProject(project.value))

const { data, isFetching } = useQuery({
  queryKey: computed(() => qk.members(projectKey.value)),
  queryFn: () => listMembers(projectKey.value),
  enabled: computed(() => Boolean(projectKey.value)),
})

const members = computed<MemberResponse[]>(() => data.value ?? [])

/** 成员分页：前端分页，避免几十人时整页向下滚动。 */
const MEMBER_PAGE_SIZE = 10
const memberPage = ref(1)
const pagedMembers = computed(() =>
  members.value.slice((memberPage.value - 1) * MEMBER_PAGE_SIZE, memberPage.value * MEMBER_PAGE_SIZE),
)
watch(members, (rows) => {
  const maxPage = Math.max(1, Math.ceil(rows.length / MEMBER_PAGE_SIZE))
  if (memberPage.value > maxPage) {
    memberPage.value = maxPage
  }
})

function invalidateMemberSurfaces(): void {
  const key = projectKey.value
  if (!key) {
    return
  }
  void queryClient.invalidateQueries({ queryKey: qk.members(key) })
  void queryClient.invalidateQueries({ queryKey: qk.projectRole(key) })
  void queryClient.invalidateQueries({ queryKey: qk.projects() })
  void queryClient.invalidateQueries({ queryKey: qk.project(key) })
}

/** el-table 的 slot row 类型为 DefaultRow；调用业务函数前收窄。 */
function asMember(row: unknown): MemberResponse {
  return row as MemberResponse
}

function isOwnerRow(row: MemberResponse): boolean {
  return row.role === 'OWNER' || row.userId === project.value?.ownerId
}

function isAdminRole(row: MemberResponse): boolean {
  return row.role === 'ADMIN'
}

// ---------------------------------------------------------------------------
// 邀请成员
// ---------------------------------------------------------------------------
const inviteVisible = ref(false)
const inviteFormRef = ref<FormInstance>()
const inviteError = ref('')
const inviteForm = reactive<{ userId: string; role: ProjectRole }>({
  userId: '',
  role: 'MEMBER',
})

const inviteRules: FormRules = {
  userId: [{ required: true, message: '请选择或输入用户 ID', trigger: 'change' }],
  role: [{ required: true, message: '请选择项目角色', trigger: 'change' }],
}

// ---------------------------------------------------------------------------
// 邀请候选用户（远程搜索；项目负责人无需系统管理员权限）
// ---------------------------------------------------------------------------
const CANDIDATE_DEBOUNCE_MS = 300
const CANDIDATE_LIMIT = 20

const inviteCandidates = ref<InviteCandidate[]>([])
/** 缓存已见过的候选，远程搜索替换选项后仍能展示已选用户的头像/昵称。 */
const candidateDirectory = ref<Record<string, InviteCandidate>>({})
const candidatesLoading = ref(false)
const manualUserId = ref(false)
let candidateTimer: ReturnType<typeof setTimeout> | undefined
let candidateRequestSeq = 0

const selectedCandidate = computed<InviteCandidate | undefined>(() => {
  const userId = inviteForm.userId.trim()
  return userId ? candidateDirectory.value[userId] : undefined
})

function clearCandidateTimer(): void {
  if (candidateTimer !== undefined) {
    clearTimeout(candidateTimer)
    candidateTimer = undefined
  }
}

async function loadCandidates(keyword: string): Promise<void> {
  const key = projectKey.value
  if (!key) {
    return
  }
  const seq = ++candidateRequestSeq
  candidatesLoading.value = true
  try {
    const rows = await listInviteCandidates(key, {
      keyword: keyword.trim() || undefined,
      limit: CANDIDATE_LIMIT,
    })
    if (seq !== candidateRequestSeq) {
      // 后发请求已返回，丢弃过期结果。
      return
    }
    inviteCandidates.value = rows
    const directory = { ...candidateDirectory.value }
    for (const row of rows) {
      directory[row.userId] = row
    }
    candidateDirectory.value = directory
  } catch {
    if (seq === candidateRequestSeq) {
      inviteCandidates.value = []
    }
  } finally {
    if (seq === candidateRequestSeq) {
      candidatesLoading.value = false
    }
  }
}

/** el-select remote-method：300ms 防抖；清空立即回到默认候选。 */
function searchCandidates(keyword: string): void {
  clearCandidateTimer()
  if (keyword.trim() === '') {
    void loadCandidates('')
    return
  }
  candidateTimer = setTimeout(() => {
    candidateTimer = undefined
    void loadCandidates(keyword)
  }, CANDIDATE_DEBOUNCE_MS)
}

/** 高级兜底：切回手动输入用户 ID，避免远程搜索堵死老路径。 */
function toggleManualInput(): void {
  manualUserId.value = !manualUserId.value
  inviteForm.userId = ''
  inviteCandidates.value = []
  clearCandidateTimer()
  inviteFormRef.value?.clearValidate('userId')
  if (!manualUserId.value) {
    void loadCandidates('')
  }
}

onBeforeUnmount(clearCandidateTimer)

function openInvite(): void {
  inviteForm.userId = ''
  inviteForm.role = 'MEMBER'
  inviteError.value = ''
  manualUserId.value = false
  inviteCandidates.value = []
  candidateDirectory.value = {}
  clearCandidateTimer()
  inviteVisible.value = true
  // 打开弹窗先拉一次默认候选（keyword 为空）。
  void loadCandidates('')
}

const inviteMutation = useMutation({
  mutationFn: () =>
    addMember(projectKey.value, {
      userId: inviteForm.userId.trim(),
      role: inviteForm.role,
    }),
  onSuccess: (member) => {
    ElMessage.success(`已邀请「${member.displayName}」加入项目`)
    inviteVisible.value = false
    invalidateMemberSurfaces()
  },
  onError: (error) => {
    inviteError.value =
      error instanceof ApiError ? errorMessage(error.code, error.message) : '邀请失败，请稍后重试'
  },
})

async function submitInvite(): Promise<void> {
  inviteError.value = ''
  const valid = await inviteFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  inviteMutation.mutate()
}

// ---------------------------------------------------------------------------
// 改角色
// ---------------------------------------------------------------------------
const roleMutation = useMutation({
  mutationFn: (variables: { member: MemberResponse; role: ProjectRole }) =>
    updateMember(projectKey.value, variables.member.userId, { role: variables.role }),
  onSuccess: (_updated, variables) => {
    ElMessage.success(
      `已将「${variables.member.displayName}」的角色改为「${PROJECT_ROLE_LABELS[variables.role]}」`,
    )
    invalidateMemberSurfaces()
  },
})

function onRoleChange(member: MemberResponse, value: unknown): void {
  if (isReadOnly.value || isOwnerRow(member) || typeof value !== 'string') {
    return
  }
  const role = value as ProjectRole
  if (role === member.role) {
    return
  }
  roleMutation.mutate({ member, role })
}

// ---------------------------------------------------------------------------
// 移除成员
// ---------------------------------------------------------------------------
const removeMutation = useMutation({
  mutationFn: (member: MemberResponse) => removeMember(projectKey.value, member.userId),
  onSuccess: (_result, member) => {
    ElMessage.success(`已移除「${member.displayName}」`)
    invalidateMemberSurfaces()
  },
})

async function confirmRemove(member: MemberResponse): Promise<void> {
  if (isReadOnly.value || isOwnerRow(member)) {
    return
  }
  try {
    await ElMessageBox.confirm(
      `移除后「${member.displayName}」将立即失去该项目的访问与写入权限；其已创建的工作项与评论保留。`,
      '移除成员？',
      {
        type: 'warning',
        confirmButtonText: '移除',
        cancelButtonText: '取消',
      },
    )
  } catch {
    return
  }
  removeMutation.mutate(member)
}
</script>

<template>
  <section class="panel">
    <div class="panel__head">
      <div>
        <div class="panel__title">项目成员</div>
        <div class="panel__sub">
          角色决定项目内权限 · 移除后该成员立即失去项目权限
        </div>
      </div>
      <el-button
        type="primary"
        :disabled="isReadOnly"
        @click="openInvite"
      >
        <span class="i-carbon-add mr-1" />邀请成员
      </el-button>
    </div>

    <div class="panel__body">
      <el-alert
        v-if="isReadOnly"
        class="mb-3"
        type="info"
        show-icon
        :closable="false"
        title="项目已归档，成员配置只读"
      />

      <el-table
        v-loading="isFetching"
        :data="pagedMembers"
        row-key="userId"
        class="steadtrack-table"
      >
        <el-table-column label="成员" min-width="230">
          <template #default="{ row }">
            <div class="member-cell">
              <el-avatar
                :size="26"
                :src="asMember(row).avatarUrl || undefined"
                class="member-cell__avatar"
              >
                {{ initialOf(asMember(row).displayName) }}
              </el-avatar>
              <div class="member-cell__meta">
                <div class="member-cell__name">
                  {{ asMember(row).displayName }}
                  <el-tag
                    v-if="isOwnerRow(asMember(row))"
                    size="small"
                    type="warning"
                    effect="plain"
                  >
                    负责人
                  </el-tag>
                </div>
                <div class="member-cell__sub">加入于 {{ formatDate(asMember(row).joinedAt) }}</div>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="用户名" width="160">
          <template #default="{ row }">
            <span class="mono text-[11.5px] text-[var(--n-600)]">
              {{ asMember(row).username }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="项目角色" width="180">
          <template #default="{ row }">
            <el-tag v-if="isAdminRole(asMember(row))" size="small" type="warning" effect="plain">
              {{ PROJECT_ROLE_LABELS.ADMIN }}
            </el-tag>
            <el-select
              v-else
              :model-value="asMember(row).role"
              size="small"
              style="width: 132px"
              :disabled="isReadOnly || isOwnerRow(asMember(row))"
              @change="onRoleChange(asMember(row), $event)"
            >
              <el-option
                v-for="option in PROJECT_ROLE_OPTIONS"
                :key="option.value"
                :label="option.label"
                :value="option.value"
              />
            </el-select>
          </template>
        </el-table-column>

        <el-table-column label="加入时间" width="150">
          <template #default="{ row }">
            <span class="tabular text-[11.5px] text-[var(--n-500)]">
              {{ formatDate(asMember(row).joinedAt) }}
            </span>
          </template>
        </el-table-column>

        <el-table-column label="" width="96" align="right">
          <template #default="{ row }">
            <span v-if="isOwnerRow(asMember(row))" class="owner-lock">
              <span class="i-carbon-locked text-[11px]" /> 锁定
            </span>
            <el-button
              v-else
              text
              size="small"
              type="danger"
              :disabled="isReadOnly"
              @click="confirmRemove(asMember(row))"
            >
              移除
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div v-if="members.length > MEMBER_PAGE_SIZE" class="panel-pagination">
        <span class="panel-pagination__info">
          第 {{ (memberPage - 1) * MEMBER_PAGE_SIZE + 1 }}–{{
            Math.min(memberPage * MEMBER_PAGE_SIZE, members.length)
          }}
          条，共 {{ members.length }} 条
        </span>
        <el-pagination
          :current-page="memberPage"
          :page-size="MEMBER_PAGE_SIZE"
          :total="members.length"
          layout="prev, pager, next"
          background
          size="small"
          @current-change="(value: number) => (memberPage = value)"
        />
      </div>

      <p class="member-note">
        角色权限：负责人可管成员与状态配置；成员可建/改自己创建或负责的任务；只读仅查看与导出。
        变更项目负责人请到「基本信息」页。
      </p>
    </div>

    <el-dialog
      v-model="inviteVisible"
      title="邀请成员"
      width="480px"
      destroy-on-close
      :close-on-click-modal="false"
    >
      <el-alert
        v-if="inviteError"
        class="mb-3"
        type="error"
        show-icon
        :closable="false"
        :title="inviteError"
      />
      <el-form
        ref="inviteFormRef"
        :model="inviteForm"
        :rules="inviteRules"
        label-position="top"
        @submit.prevent
      >
        <el-form-item label="用户" prop="userId">
          <el-select
            v-if="!manualUserId"
            v-model="inviteForm.userId"
            data-test="invite-user-select"
            class="invite-user-select"
            filterable
            clearable
            remote
            reserve-keyword
            :remote-method="searchCandidates"
            :loading="candidatesLoading"
            placeholder="搜索用户名 / 昵称 / 邮箱"
            no-match-text="无匹配项"
            style="width: 100%"
          >
            <el-option
              v-for="candidate in inviteCandidates"
              :key="candidate.userId"
              :label="`${candidate.displayName}（${candidate.username}）`"
              :value="candidate.userId"
              data-test="invite-candidate-option"
            >
              <div class="candidate-option">
                <el-avatar
                  :size="22"
                  :src="candidate.avatarUrl || undefined"
                  class="candidate-option__avatar"
                >
                  {{ initialOf(candidate.displayName) }}
                </el-avatar>
                <span class="candidate-option__name">{{ candidate.displayName }}</span>
                <span class="candidate-option__username">{{ candidate.username }}</span>
              </div>
            </el-option>
          </el-select>
          <el-input
            v-else
            v-model="inviteForm.userId"
            data-test="invite-manual-input"
            placeholder="输入用户 ID（后端 Long 字符串）"
          />
          <div
            v-if="!manualUserId && selectedCandidate"
            class="invite-selected"
            data-test="invite-selected"
          >
            <el-avatar
              :size="20"
              :src="selectedCandidate.avatarUrl || undefined"
              class="invite-selected__avatar"
            >
              {{ initialOf(selectedCandidate.displayName) }}
            </el-avatar>
            <span class="invite-selected__name">{{ selectedCandidate.displayName }}</span>
            <span class="invite-selected__username">{{ selectedCandidate.username }}</span>
          </div>
          <div class="form-hint">
            <template v-if="manualUserId">
              手动输入模式：用户 ID 可在系统管理 → 用户管理中查看。
              <el-button
                link
                type="primary"
                size="small"
                data-test="invite-mode-search"
                @click="toggleManualInput"
              >
                返回搜索
              </el-button>
            </template>
            <template v-else>
              搜索不到目标用户？
              <el-button
                link
                type="primary"
                size="small"
                data-test="invite-mode-manual"
                @click="toggleManualInput"
              >
                手动输入 ID
              </el-button>
            </template>
          </div>
        </el-form-item>
        <el-form-item label="项目角色" prop="role">
          <el-select v-model="inviteForm.role" style="width: 100%">
            <el-option
              v-for="option in PROJECT_ROLE_OPTIONS"
              :key="option.value"
              :label="option.label"
              :value="option.value"
            />
          </el-select>
          <div class="form-hint">负责人可管理成员与状态配置；成员可创建/编辑自己的任务；只读仅查看与导出。</div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="inviteVisible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="inviteMutation.isPending.value"
          @click="submitInvite"
        >
          邀请
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.panel {
  background: var(--n-0);
  border: 1px solid var(--n-200);
  border-radius: var(--r-lg);
  box-shadow: var(--sh-xs);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  padding: 16px 18px;
  border-bottom: 1px solid var(--n-100);
}

.panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-800);
}

.panel__sub {
  margin-top: 3px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-500);
}

.panel__body {
  padding: 16px 18px 18px;
}

.member-cell {
  display: flex;
  align-items: center;
  gap: 10px;
}

.member-cell__avatar {
  flex: none;
  font-size: 11px;
  background: var(--brand-500);
}

.member-cell__meta {
  min-width: 0;
}

.member-cell__name {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 500;
  color: var(--n-800);
}

.member-cell__sub {
  margin-top: 1px;
  font-size: 11px;
  color: var(--n-500);
}

.owner-lock {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 11px;
  color: var(--n-400);
}

.member-note {
  margin-top: 12px;
  font-size: 12px;
  line-height: 18px;
  color: var(--n-500);
}

.form-hint {
  margin-top: 5px;
  font-size: 12px;
  line-height: 17px;
  color: var(--n-500);
}

.candidate-option {
  display: flex;
  align-items: center;
  gap: 8px;
}

.candidate-option__avatar {
  flex: none;
  font-size: 11px;
  background: var(--brand-500);
}

.candidate-option__name {
  color: var(--n-800);
}

.candidate-option__username {
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 12px;
  color: var(--n-500);
}

.invite-selected {
  display: flex;
  align-items: center;
  gap: 7px;
  margin-top: 7px;
  font-size: 12px;
  color: var(--n-700);
}

.invite-selected__avatar {
  flex: none;
  font-size: 11px;
  background: var(--brand-500);
}

.invite-selected__username {
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11px;
  color: var(--n-500);
}

.panel-pagination {
  display: flex;
  align-items: center;
  gap: 12px;
  padding-top: 10px;
}

.panel-pagination__info {
  font-size: 12px;
  color: var(--n-500);
  font-variant-numeric: tabular-nums;
}

.panel-pagination :deep(.el-pagination) {
  margin-left: auto;
}
</style>
