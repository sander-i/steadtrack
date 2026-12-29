<script setup lang="ts">
import { computed, type Component } from 'vue'
import { useRoute } from 'vue-router'
import AuthLayout from '@/layouts/AuthLayout.vue'
import DefaultLayout from '@/layouts/DefaultLayout.vue'
import ProjectLayout from '@/layouts/ProjectLayout.vue'

const route = useRoute()

const layout = computed<Component>(() => {
  switch (route.meta.layout) {
    case 'auth':
      return AuthLayout
    case 'project':
      return ProjectLayout
    default:
      return DefaultLayout
  }
})
</script>

<template>
  <component :is="layout">
    <router-view v-slot="{ Component: viewComponent }">
      <transition name="page" mode="out-in">
        <component :is="viewComponent" />
      </transition>
    </router-view>
  </component>
</template>
