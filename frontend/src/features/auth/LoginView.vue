<script setup lang="ts">
import { computed, onUnmounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, type FormInstance, type FormRules } from 'element-plus'
import { useSessionStore } from '@/stores/session'

/**
 * 登录页（原型 `login.html` 还原，FR-AUTH-01 / 02 / 03）。
 *
 * 423 锁定态显示倒计时；倒计时结束前禁用表单。
 */
const route = useRoute()
const router = useRouter()
const session = useSessionStore()

/** 演示账号仅在开发构建展示；生产构建由 Vite 静态替换为 false。 */
const isDev = import.meta.env.DEV

const formRef = ref<FormInstance>()
const form = reactive({
  username: '',
  password: '',
})

const rules: FormRules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 8, message: '密码至少 8 位', trigger: 'blur' },
  ],
}

const countdown = ref(0)
let timer: number | undefined

const locked = computed(() => session.locked)
const isLocked = computed(() => session.isLocked || countdown.value > 0)

const countdownText = computed(() => {
  const minutes = Math.floor(countdown.value / 60)
  const seconds = countdown.value % 60
  return `${minutes} 分 ${String(seconds).padStart(2, '0')} 秒`
})

function startCountdown(seconds: number): void {
  countdown.value = seconds
  window.clearInterval(timer)
  timer = window.setInterval(() => {
    if (countdown.value > 0) {
      countdown.value -= 1
      return
    }
    window.clearInterval(timer)
    session.clearLock()
  }, 1000)
}

async function submit(): Promise<void> {
  if (isLocked.value || session.submitting) {
    return
  }
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }
  const ok = await session.login(form.username.trim(), form.password)
  if (!ok) {
    if (session.locked) {
      startCountdown(session.locked.retryAfterSeconds)
    }
    return
  }
  ElMessage.success('登录成功')
  const redirect = route.query.redirect
  if (typeof redirect === 'string' && redirect.startsWith('/')) {
    await router.replace(redirect)
    return
  }
  await router.replace({ name: 'home' })
}

onUnmounted(() => window.clearInterval(timer))
</script>

<template>
  <div class="auth-form-wrap">
    <h2 class="auth-form__title">登录SteadTrack</h2>
    <p class="auth-form__sub">使用你的账号进入工作台</p>

    <div v-if="locked" class="lock-banner" role="alert">
      <span class="i-carbon-warning-alt lock-banner__icon text-[18px]" />
      <div class="min-w-0">
        <div class="lock-banner__title">账号已临时锁定</div>
        <div class="lock-banner__desc">
          连续 <b>5</b> 次密码错误，账号 <b>{{ locked.username }}</b> 已被锁定 15 分钟。<br />
          请在 <b>{{ countdownText }}</b> 后重试，或联系系统管理员解锁。
        </div>
        <div class="lock-banner__foot">
          <el-button size="small" :disabled="countdown > 0" @click="session.clearLock()">
            {{ countdown > 0 ? '倒计时中…' : '重新尝试' }}
          </el-button>
          <span class="text-[11.5px] text-[var(--warning-text)]">HTTP 423 Locked</span>
        </div>
      </div>
    </div>

    <el-form
      ref="formRef"
      class="auth-form"
      :model="form"
      :rules="rules"
      label-position="top"
      @submit.prevent
    >
      <el-form-item label="用户名" prop="username">
        <el-input
          v-model="form.username"
          placeholder="请输入用户名"
          size="large"
          :disabled="isLocked"
          clearable
        >
          <template #prefix><span class="i-carbon-user text-[15px]" /></template>
        </el-input>
      </el-form-item>

      <el-form-item label="密码" prop="password">
        <el-input
          v-model="form.password"
          type="password"
          show-password
          placeholder="请输入密码"
          size="large"
          :disabled="isLocked"
          @keyup.enter="submit"
        >
          <template #prefix><span class="i-carbon-locked text-[15px]" /></template>
        </el-input>
      </el-form-item>

      <el-button
        type="primary"
        class="auth-submit"
        size="large"
        :loading="session.submitting"
        :disabled="isLocked"
        @click="submit"
      >
        {{ isLocked ? '账号已锁定' : '登 录' }}
      </el-button>
    </el-form>

    <template v-if="isDev">
      <div class="auth-divider">演示账号</div>
      <p class="auth-note">
        用户名 <code class="auth-code">admin</code> 密码
        <code class="auth-code">Admin@12345</code><br />
        首次部署由运维通过 <code class="auth-code">STEADTRACK_ADMIN_PASSWORD_HASH</code> 指定密码。
      </p>
    </template>
  </div>
</template>

<style scoped>
.auth-form-wrap {
  width: 100%;
  max-width: 360px;
  margin: auto;
  align-self: center;
}

.auth-form__title {
  font-size: 24px;
  line-height: 32px;
  font-weight: 700;
  letter-spacing: -0.01em;
}

.auth-form__sub {
  margin-top: 6px;
  font-size: 13px;
  color: var(--n-500);
}

.auth-form {
  margin-top: 28px;
}

.auth-form :deep(.el-form-item) {
  margin-bottom: 20px;
}

.auth-form :deep(.el-form-item__label) {
  padding-bottom: 6px !important;
  font-size: 13px;
  font-weight: 500;
  color: var(--n-700);
}

.auth-form :deep(.el-input__wrapper) {
  padding: 1px 12px;
}

.auth-form :deep(.el-input__inner) {
  height: 38px;
}

.auth-form :deep(.el-input__prefix) {
  color: var(--n-400);
}

.auth-submit.el-button {
  width: 100%;
  height: 40px;
  font-size: 14px;
  font-weight: 500;
}

.auth-divider {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 26px 0 18px;
  font-size: 12px;
  color: var(--n-400);
}

.auth-divider::before,
.auth-divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--n-200);
}

.auth-note {
  font-size: 12px;
  line-height: 20px;
  color: var(--n-500);
}

.auth-code {
  padding: 1px 5px;
  background: var(--n-100);
  border-radius: 3px;
}

.lock-banner {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  margin-bottom: 20px;
  padding: 12px 14px;
  background: var(--warning-bg);
  border: 1px solid var(--warning-bd);
  border-radius: var(--r-md);
}

.lock-banner__icon {
  flex: none;
  margin-top: 1px;
  color: var(--warning);
}

.lock-banner__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--warning-text);
}

.lock-banner__desc {
  margin-top: 3px;
  font-size: 12px;
  line-height: 19px;
  color: var(--warning-text);
}

.lock-banner__desc b {
  font-variant-numeric: tabular-nums;
}

.lock-banner__foot {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 8px;
}
</style>
