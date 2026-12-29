// SPDX-License-Identifier: MIT
import '@unocss/reset/tailwind.css'
import 'element-plus/dist/index.css'
import '@/styles/tokens.css'
import '@/styles/main.css'
import '@/styles/element-overrides.scss'
import 'virtual:uno.css'

import { QueryClient, VueQueryPlugin } from '@tanstack/vue-query'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import { createPinia } from 'pinia'
import { createApp } from 'vue'
import type { ApiError } from '@/api/types'
import { applyDocumentTheme, readStoredTheme } from '@/stores/ui'
import App from './App.vue'
import router from './router'

// 在挂载前应用已保存主题，避免首屏闪烁
applyDocumentTheme(readStoredTheme())

// TanStack Query 默认参数与重试策略（架构 §7.4.2）。
const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 30_000,
      gcTime: 5 * 60_000,
      retry: (failureCount, error) => {
        const code = (error as ApiError | undefined)?.code
        if (code === 401 || code === 403 || code === 404 || code === 409) {
          return false
        }
        return failureCount < 2
      },
      refetchOnWindowFocus: false,
    },
    mutations: { retry: 0 },
  },
})

const app = createApp(App)

const steadTrackZhCn = {
  ...zhCn,
  el: {
    ...zhCn.el,
    select: {
      ...zhCn.el.select,
      noMatch: '无匹配项',
    },
  },
}

app.use(createPinia())
app.use(router)
app.use(VueQueryPlugin, { queryClient })
app.use(ElementPlus, { locale: steadTrackZhCn })

// 等首次路由解析完成再挂载：否则硬加载 http://host/projects/KEY/items 时会先用
// 默认布局渲染（App.vue 按 route.meta.layout 选布局，初始 meta 为空），再切换为
// ProjectLayout——布局被整体重新挂载，期间打开的弹层（如项目切换面板）会随旧实例
// 一起卸载，表现为"面板自己关了"。也在 SSR/首屏语义上避免双重渲染。
void router.isReady().then(() => {
  app.mount('#app')
})
