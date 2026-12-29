<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useMutation, useQueryClient } from '@tanstack/vue-query'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { updateCachedRefreshUser } from '@/api/client'
import { changePassword, updateMe, type ProfileUpdatePayload, type UserRecord } from '@/api/users'
import NotificationPrefs from '@/features/user/NotificationPrefs.vue'
import { useAuthStore } from '@/stores/auth'

/**
 * 个人资料（FR-USER-02）：昵称、头像、邮箱。
 * 修改后写回 auth store，顶栏与列表页立即生效。
 */
const auth = useAuthStore()
const queryClient = useQueryClient()

const formRef = ref<FormInstance>()
const form = reactive({
  displayName: auth.user?.displayName ?? '',
  avatarUrl: auth.user?.avatarUrl ?? '',
  email: auth.user?.email ?? '',
})
/**
 * 用户点击「清空头像」后置 true。
 *
 * 头像输入框留空表示「不修改」（后端 `null` 语义），因此「清空」必须与「未填」
 * 区分开，否则用户无法删除已有头像（FR-USER-02）。
 */
const avatarCleared = ref(false)

function clearAvatar(): void {
  form.avatarUrl = ''
  avatarCleared.value = true
}

const rules: FormRules = {
  displayName: [{ required: true, message: '请输入昵称', trigger: 'blur' }],
  email: [{ type: 'email', message: '邮箱格式非法', trigger: 'blur' }],
}

// 会话恢复晚于组件创建时同步一次
watch(
  () => auth.user,
  (user) => {
    if (user) {
      form.displayName = user.displayName
      form.avatarUrl = user.avatarUrl ?? ''
      form.email = user.email ?? ''
      avatarCleared.value = false
    }
  },
  { immediate: true },
)

const initials = computed(() => (auth.user?.displayName ?? '?').slice(0, 1))

const mutation = useMutation({
  mutationFn: (payload: ProfileUpdatePayload) => updateMe(payload),
  onSuccess: (record: UserRecord) => {
    const user = {
      id: record.id,
      username: record.username,
      displayName: record.displayName,
      email: record.email ?? undefined,
      avatarUrl: record.avatarUrl ?? null,
      systemAdmin: record.systemAdmin,
    }
    auth.setUser(user)
    // 30 秒内的刷新结果缓存会被 reload 复用；资料变更须同步，
    // 否则保存后立即刷新会回退到旧昵称 / 头像（STEADTRACK-19 回归用例）。
    updateCachedRefreshUser(user)
    ElMessage.success('资料已保存')
    void queryClient.invalidateQueries({ queryKey: ['users'] })
  },
})

// ---------- 修改密码 ----------
const passwordFormRef = ref<FormInstance>()
const passwordForm = reactive({
  currentPassword: '',
  newPassword: '',
  confirmPassword: '',
})

const passwordRules: FormRules = {
  currentPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    { min: 8, max: 128, message: '密码长度需在 8–128 之间', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (value && value === passwordForm.currentPassword) {
          callback(new Error('新密码不能与当前密码相同'))
          return
        }
        callback()
      },
      trigger: 'blur',
    },
  ],
  confirmPassword: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value, callback) => {
        if (value !== passwordForm.newPassword) {
          callback(new Error('两次输入的新密码不一致'))
          return
        }
        callback()
      },
      trigger: 'blur',
    },
  ],
}

const passwordMutation = useMutation({
  mutationFn: changePassword,
  onSuccess: (result) => {
    // 旧 access token 已因 token_epoch 递增失效，立即换用新 token，当前会话不掉线。
    auth.setAccessToken(result.accessToken)
    ElMessage.success('密码已修改，其它设备的登录已失效')
    passwordForm.currentPassword = ''
    passwordForm.newPassword = ''
    passwordForm.confirmPassword = ''
    passwordFormRef.value?.clearValidate()
  },
})

async function submitPasswordChange(): Promise<void> {
  const valid = await passwordFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  passwordMutation.mutate({
    currentPassword: passwordForm.currentPassword,
    newPassword: passwordForm.newPassword,
  })
}

async function submit(): Promise<void> {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  const payload: ProfileUpdatePayload = {
    displayName: form.displayName.trim(),
    email: form.email.trim(),
  }
  // 头像：未改动则不提交；显式清空或填了新值才提交（FR-USER-02）。
  const avatarUrl = form.avatarUrl.trim()
  if (avatarCleared.value) {
    payload.avatarUrl = ''
  } else if (avatarUrl) {
    payload.avatarUrl = avatarUrl
  }
  mutation.mutate(payload)
}
</script>

<template>
  <section class="profile-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">个人资料</h1>
        <p class="page-sub">修改昵称、头像与邮箱，或修改登录密码；保存后列表页与顶栏实时生效</p>
      </div>
    </header>

    <div class="profile-grid">
      <el-card shadow="never" class="profile-card">
        <div class="profile-head">
        <span class="profile-avatar">
          <img
            v-if="auth.user?.avatarUrl"
            :src="auth.user.avatarUrl"
            :alt="`${auth.user.displayName} 头像`"
            class="profile-avatar__img"
          />
          <template v-else>{{ initials }}</template>
        </span>
        <div>
          <div class="profile-name">{{ auth.user?.displayName ?? '—' }}</div>
          <div class="profile-meta">
            用户名 <span class="mono">{{ auth.user?.username ?? '—' }}</span>
            <el-tag v-if="auth.isSystemAdmin" size="small" type="warning" effect="plain" class="ml-2">
              系统管理员
            </el-tag>
          </div>
        </div>
      </div>

      <el-form ref="formRef" :model="form" :rules="rules" label-width="96px" class="profile-form">
        <el-form-item label="昵称" prop="displayName">
          <el-input v-model="form.displayName" placeholder="显示名" />
        </el-form-item>
        <el-form-item label="邮箱" prop="email">
          <el-input v-model="form.email" placeholder="可空，非空时全局唯一" />
        </el-form-item>
        <el-form-item label="头像 URL">
          <div class="avatar-row">
            <el-input v-model="form.avatarUrl" placeholder="可空；留空则不修改" />
            <el-button
              v-if="auth.user?.avatarUrl"
              text
              type="danger"
              @click="clearAvatar"
            >
              清空头像
            </el-button>
          </div>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="mutation.isPending.value" @click="submit">
            保存
          </el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <el-card shadow="never" class="profile-card password-card">
      <template #header>
        <div class="card-title">修改密码</div>
      </template>
      <el-form
        ref="passwordFormRef"
        :model="passwordForm"
        :rules="passwordRules"
        label-width="96px"
        class="profile-form"
      >
        <el-form-item label="当前密码" prop="currentPassword">
          <el-input
            v-model="passwordForm.currentPassword"
            type="password"
            show-password
            autocomplete="current-password"
          />
        </el-form-item>
        <el-form-item label="新密码" prop="newPassword">
          <el-input
            v-model="passwordForm.newPassword"
            type="password"
            show-password
            autocomplete="new-password"
            placeholder="8–128 位"
          />
        </el-form-item>
        <el-form-item label="确认新密码" prop="confirmPassword">
          <el-input
            v-model="passwordForm.confirmPassword"
            type="password"
            show-password
            autocomplete="new-password"
            placeholder="再次输入新密码"
          />
        </el-form-item>
        <el-form-item>
          <el-button
            type="primary"
            :loading="passwordMutation.isPending.value"
            @click="submitPasswordChange"
          >
            修改密码
          </el-button>
        </el-form-item>
      </el-form>
    </el-card>

    <NotificationPrefs />
    </div>
  </section>
</template>

<style scoped>
.profile-page {
  max-width: var(--page-max);
  margin-inline: auto;
}

.profile-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) minmax(0, 1.05fr);
  gap: 14px;
  align-items: start;
}

.profile-grid > .el-card {
  margin: 0;
}

.profile-card {
  max-width: none;
}

.profile-grid :deep(.notif-prefs) {
  max-width: none;
  margin-top: 0;
}

.profile-grid :deep(.notif-prefs .el-card__header) {
  padding: 16px 18px;
}

.password-card {
  margin-top: 0;
}

.card-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--n-900);
}

.profile-head {
  display: flex;
  align-items: center;
  gap: 14px;
  padding-bottom: 20px;
  margin-bottom: 20px;
  border-bottom: 1px solid var(--n-200);
}

.profile-avatar {
  display: grid;
  place-items: center;
  width: 52px;
  height: 52px;
  font-size: 20px;
  font-weight: 600;
  color: #fff;
  background: linear-gradient(150deg, #7c68ef, #5240c9);
  border-radius: 50%;
  overflow: hidden;
}

.profile-avatar__img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.avatar-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
}

.profile-name {
  font-size: 16px;
  font-weight: 600;
  color: var(--n-900);
}

.profile-meta {
  margin-top: 2px;
  font-size: 12px;
  color: var(--n-500);
}

.mono {
  font-family: var(--font-mono);
}

.profile-form {
  max-width: 520px;
}

@media (max-width: 1100px) {
  .profile-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
