<script setup lang="ts">
import { useRouter } from 'vue-router'

const router = useRouter()

function backToProjects(): void {
  void router.push({ name: 'project-list' })
}
</script>

<template>
  <section class="not-found">
    <div class="not-found__code">404</div>
    <h1 class="not-found__title">页面不存在</h1>
    <p class="not-found__desc">地址可能已变更，或页面已被移除。</p>
    <el-button type="primary" @click="backToProjects">返回项目列表</el-button>
  </section>
</template>

<style scoped>
.not-found {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: calc(100vh - var(--header-h) - var(--content-pad-y) * 2 - 40px);
  text-align: center;
}

.not-found__code {
  font-family: var(--font-mono);
  font-size: 72px;
  line-height: 1;
  font-weight: 700;
  letter-spacing: -0.04em;
  color: var(--brand-200);
}

.not-found__title {
  margin-top: 12px;
  font-size: 20px;
  font-weight: 600;
  color: var(--n-900);
}

.not-found__desc {
  margin: 6px 0 20px;
  font-size: 13px;
  color: var(--n-500);
}
</style>
