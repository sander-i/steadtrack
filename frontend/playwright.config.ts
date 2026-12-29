import { defineConfig, devices } from '@playwright/test'

// P0 仅保留骨架，tests/ 目录为空；P1 起补登录、CRUD、看板 409 回弹、统计用例。
// 部署栈复验：E2E_BASE_URL=https://localhost:8443 npx playwright test
const baseURL = process.env.E2E_BASE_URL ?? 'http://localhost:5173'

export default defineConfig({
  testDir: './tests',
  fullyParallel: true,
  forbidOnly: Boolean(process.env.CI),
  retries: process.env.CI ? 2 : 0,
  workers: process.env.CI ? 1 : undefined,
  reporter: 'list',
  use: {
    baseURL,
    // 部署栈使用自签证书。
    ignoreHTTPSErrors: true,
    trace: 'on-first-retry',
  },
  projects: [
    {
      name: 'chromium',
      use: { ...devices['Desktop Chrome'] },
    },
  ],
})
