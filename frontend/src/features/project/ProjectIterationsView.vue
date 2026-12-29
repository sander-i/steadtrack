<script setup lang="ts">
import IterationPanel from '@/features/project/IterationPanel.vue'
import { useProjectContext } from '@/features/project/useProjectContext'

/**
 * 项目迭代页（M6 / 设计 §7.8）：迭代从「项目设置」提升为一级页面。
 */
const { projectKey } = useProjectContext()
</script>

<template>
  <section class="iterations-page">
    <header class="page-head">
      <div class="page-head__main">
        <h1 class="page-title">迭代</h1>
        <p class="page-sub">
          规划交付节奏与里程碑；工作项可在详情页归属到迭代。项目内最多一个进行中迭代。
        </p>
      </div>
      <div class="page-head__actions">
        <el-button
          data-test="iterations-go-releases"
          @click="$router.push({ name: 'project-releases', params: { projectKey } })"
        >
          前往项目发布台
        </el-button>
        <el-button @click="$router.push({ name: 'project-items', params: { projectKey } })">
          去工作项列表
        </el-button>
      </div>
    </header>
    <IterationPanel />
  </section>
</template>

<style scoped>
.iterations-page {
  max-width: var(--page-max);
  margin-inline: auto;
}
</style>