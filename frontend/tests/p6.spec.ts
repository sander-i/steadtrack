import { readFile } from 'node:fs/promises'
import { expect, test, type Page } from '@playwright/test'

/**
 * P6 CSV 导出 E2E（FR-EXPORT-01）。
 *
 * 前置：后端 8080 + Vite dev 5173。统计导出需先手动重建。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

function uniqueKey(prefix = 'SQ'): string {
  let suffix = ''
  while (suffix.length < 6) {
    suffix += String.fromCharCode(65 + Math.floor(Math.random() * 26))
  }
  return `${prefix}${suffix}`.slice(0, 10)
}

async function login(page: Page): Promise<void> {
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
  await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
  await page.getByRole('button', { name: /登\s*录/ }).click()
  await expect(page).toHaveURL(/\/home$/)
}

async function apiLogin(page: Page): Promise<string> {
  const response = await page.request.post('/api/v1/auth/login', { data: ADMIN })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.accessToken as string
}

function headers(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function createProject(page: Page, token: string, key: string, name: string): Promise<void> {
  const response = await page.request.post('/api/v1/projects', {
    headers: headers(token),
    data: { key, name },
  })
  expect((await response.json()).code).toBe(0)
}

async function createItem(
  page: Page,
  token: string,
  key: string,
  data: Record<string, unknown>,
): Promise<string> {
  const response = await page.request.post(`/api/v1/projects/${key}/work-items`, {
    headers: headers(token),
    data,
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.itemKey as string
}

async function rebuild(page: Page, token: string, projectKey: string): Promise<void> {
  let response = await page.request.post('/api/v1/admin/stats/rebuild', {
    headers: headers(token),
    data: { projectKey },
  })
  for (let attempt = 0; attempt < 20 && response.status() === 409; attempt += 1) {
    await page.waitForTimeout(250)
    response = await page.request.post('/api/v1/admin/stats/rebuild', {
      headers: headers(token),
      data: { projectKey },
    })
  }
  expect(response.status()).toBe(202)
}

async function seed(page: Page): Promise<{ key: string; token: string }> {
  const key = uniqueKey()
  await login(page)
  const token = await apiLogin(page)
  await createProject(page, token, key, `P6 导出 ${key}`)
  const doneItem = await createItem(page, token, key, {
    type: 'TASK',
    title: '导出,带"引号"和换行\n标题',
    priority: 'P1',
  })
  await createItem(page, token, key, {
    type: 'BUG',
    title: '导出 Bug',
    severity: 'major',
    dueDate: '2026-12-01',
  })
  const statesResponse = await page.request.get(`/api/v1/projects/${key}/states`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  const states = (await statesResponse.json()).data as Array<{ id: string; category: string }>
  const done = states.find((state) => state.category === 'done')!
  const moved = await page.request.patch(`/api/v1/work-items/${doneItem}`, {
    headers: { ...headers(token), 'If-Match': '"0"' },
    data: { stateId: done.id },
  })
  expect(moved.status()).toBe(200)
  await rebuild(page, token, key)
  return { key, token }
}

async function downloadText(downloadPath: string | null): Promise<string> {
  expect(downloadPath).not.toBeNull()
  return readFile(downloadPath as string, 'utf8')
}

test.describe('P6 CSV 导出', () => {
  // 统计重建使用全局 advisory lock，用例串行避免 409。
  test.describe.configure({ mode: 'serial' })

  test('统计页导出月报/年报：BOM、口径行、中文表头', async ({ page }) => {
    const { key } = await seed(page)
    await page.goto(`/projects/${key}/stats?year=2026`)
    await expect(page.getByRole('heading', { name: '统计报表' })).toBeVisible({ timeout: 15_000 })

    // 月报
    await page.getByRole('button', { name: /导出 CSV/ }).click()
    const monthlyPromise = page.waitForEvent('download')
    await page.getByText('月报 CSV', { exact: true }).click()
    const monthly = await monthlyPromise
    expect(monthly.suggestedFilename()).toMatch(new RegExp(`^steadtrack-monthly-${key}-\\d{8}\\.csv$`))
    const monthlyText = await downloadText(await monthly.path())
    expect(monthlyText.startsWith('﻿')).toBe(true)
    expect(monthlyText).toContain('# calcVersion: 1')
    expect(monthlyText).toContain('月份,新增数,完成-需求,完成-Bug,完成-任务')
    expect(monthlyText).toContain('2026-12')

    // 年报
    await page.getByRole('button', { name: /导出 CSV/ }).click()
    const annualPromise = page.waitForEvent('download')
    await page.getByText('年报 CSV', { exact: true }).click()
    const annual = await annualPromise
    expect(annual.suggestedFilename()).toMatch(new RegExp(`^steadtrack-annual-${key}-\\d{8}\\.csv$`))
    const annualText = await downloadText(await annual.path())
    expect(annualText).toContain('年份,新增数,完成-需求,完成-Bug,完成-任务')
    expect(annualText).toContain('2026')
  })

  test('列表导出 items：下载当前筛选、RFC4180、空数据提示', async ({ page }) => {
    const { key, token } = await seed(page)
    await page.goto(`/projects/${key}/items?size=50`)
    await expect(page.getByText('导出 Bug').first()).toBeVisible()

    const downloadPromise = page.waitForEvent('download')
    await page.getByRole('button', { name: /导出 CSV/ }).click()
    const download = await downloadPromise
    expect(download.suggestedFilename()).toMatch(new RegExp(`^steadtrack-items-${key}-\\d{8}\\.csv$`))
    const text = await downloadText(await download.path())
    expect(text.startsWith('﻿')).toBe(true)
    expect(text).toContain('编号,标题,类型,状态,优先级')
    // 含逗号/引号/换行的标题按 RFC 4180 转义
    expect(text).toContain('"导出,带""引号""和换行')
    expect(text).toContain('导出 Bug')

    // 空项目 → 5010 前端提示
    const emptyKey = uniqueKey()
    await createProject(page, token, emptyKey, `P6 空项目 ${emptyKey}`)
    await page.goto(`/projects/${emptyKey}/items`)
    await expect(page.getByText('还没有工作项')).toBeVisible()
    await page.getByRole('button', { name: /导出 CSV/ }).click()
    await expect(
      page.locator('.el-message').filter({ hasText: '当前筛选无数据，无法导出' }),
    ).toBeVisible({ timeout: 10_000 })
  })
})