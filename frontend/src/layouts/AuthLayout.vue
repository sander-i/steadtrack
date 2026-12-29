<script setup lang="ts">
// 登录页外壳（P1 LoginView）。
</script>

<template>
  <div class="auth-page">
    <section class="auth-brand">
      <div class="auth-brand__logo">
        <span class="brand-mark">笃</span>
        <span class="brand-lockup">
          <span class="brand-name">SteadTrack</span>
          <span class="brand-sub">SteadTrack</span>
        </span>
      </div>

      <div class="auth-brand__body">
        <span class="auth-brand__eyebrow">项目 · 需求 · Bug · 任务，一处推进</span>
        <h1 class="auth-brand__title">
          博学之，审问之，<br />
          慎思之，明辨之，<em>SteadTrack之</em>。
        </h1>
        <p class="auth-brand__desc">
          统一管理多项目的需求、Bug 与任务，状态流转全程留痕；看板与列表两种进度视图，
          月度、年度完成情况按固定口径自动汇总。
        </p>
      </div>

      <div class="auth-brand__foot">© 2026 SteadTrack SteadTrack · 单机部署 v1 · 时间统一 Asia/Shanghai</div>
    </section>

    <section class="auth-panel">
      <div class="auth-panel__top">简体中文</div>
      <div class="auth-panel__content">
        <slot />
      </div>
      <div class="auth-panel__foot">SteadTrack SteadTrack · 登录以继续</div>
    </section>
  </div>
</template>

<style scoped>
.auth-page {
  min-height: 100vh;
  display: grid;
  grid-template-columns: minmax(0, 1fr) 480px;
  background:
    radial-gradient(1200px 600px at 78% -10%, var(--v3-glow) 0%, transparent 62%),
    var(--v3-bg);
}

.auth-brand {
  position: relative;
  overflow: hidden;
  display: flex;
  flex-direction: column;
  margin: 14px 0 14px 14px;
  padding: 40px 48px;
  border-radius: var(--r-xl);
  color: #fff;
  background:
    radial-gradient(1100px 560px at 12% 8%, rgba(139, 120, 240, 0.55), transparent 60%),
    radial-gradient(800px 480px at 88% 92%, rgba(232, 114, 44, 0.24), transparent 58%),
    linear-gradient(150deg, #34288a 0%, #4b3cc0 46%, #6d5ae4 100%);
  box-shadow: var(--sh-lg);
}

.auth-brand::before {
  content: '';
  position: absolute;
  inset: 0;
  background-image:
    linear-gradient(rgba(255, 255, 255, 0.055) 1px, transparent 1px),
    linear-gradient(90deg, rgba(255, 255, 255, 0.055) 1px, transparent 1px);
  background-size: 40px 40px;
  mask-image: linear-gradient(180deg, rgba(0, 0, 0, 0.85), transparent 88%);
  pointer-events: none;
}

.auth-brand__logo {
  position: relative;
  display: flex;
  align-items: center;
  gap: 12px;
}

.brand-mark {
  width: 36px;
  height: 36px;
  display: grid;
  place-items: center;
  border-radius: 11px;
  background: #fff;
  color: #4536b8;
  font-size: 19px;
  font-weight: 700;
  box-shadow: 0 6px 14px -6px rgba(30, 20, 80, 0.5);
}

.brand-lockup {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
}

.brand-name {
  font-size: 18px;
  font-weight: 700;
  letter-spacing: 0.02em;
}

.brand-sub {
  font-size: 12px;
  color: rgba(255, 255, 255, 0.62);
  letter-spacing: 0.12em;
  text-transform: uppercase;
}

.auth-brand__body {
  position: relative;
  margin: auto 0;
  max-width: 520px;
}

.auth-brand__eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 5px 12px;
  font-size: 12px;
  letter-spacing: 0.08em;
  color: rgba(255, 255, 255, 0.82);
  background: rgba(255, 255, 255, 0.1);
  border: 1px solid rgba(255, 255, 255, 0.16);
  border-radius: var(--r-full);
}

.auth-brand__title {
  margin: 22px 0 14px;
  font-size: 40px;
  line-height: 1.25;
  font-weight: 700;
  letter-spacing: -0.01em;
}

.auth-brand__title em {
  font-style: normal;
  color: #d9cfff;
}

.auth-brand__desc {
  max-width: 430px;
  font-size: 14px;
  line-height: 24px;
  color: rgba(255, 255, 255, 0.74);
}

.auth-brand__foot {
  position: relative;
  font-size: 12px;
  color: rgba(255, 255, 255, 0.48);
}

.auth-panel {
  display: flex;
  flex-direction: column;
  margin: 14px;
  padding: 40px 48px;
  border: 1px solid var(--n-200);
  border-radius: var(--r-xl);
  background: var(--n-0);
  box-shadow: var(--sh-sm);
}

.auth-panel__top {
  display: flex;
  justify-content: flex-end;
  font-size: 12px;
  color: var(--n-500);
}

.auth-panel__content {
  width: 100%;
  max-width: 360px;
  margin: auto;
  align-self: center;
}

.auth-panel__foot {
  font-size: 12px;
  color: var(--n-400);
  text-align: center;
}

@media (max-width: 1100px) {
  .auth-page {
    grid-template-columns: 1fr;
  }

  .auth-brand {
    display: none;
  }

  .auth-panel {
    margin: 14px;
    min-height: calc(100vh - 28px);
  }
}
</style>
