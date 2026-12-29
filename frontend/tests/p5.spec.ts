import { expect, test, type Page } from '@playwright/test'

/**
 * P5 统计报表 E2E（FR-STAT-01~08）。
 *
 * 前置：后端 8080 + Vite dev 5173。数据用 API 造，统计用管理员手动重建接口刷新。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

function uniqueKey(): string {
  let suffix = ''
  while (suffix.length < 6) {
    suffix += String.fromCharCode(65 + Math.floor(Math.random() * 26))
  }
  return `SQ${suffix}`.slice(0, 10)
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

async function createProject(page: Page, token: string, key: string): Promise<void> {
  const response = await page.request.post('/api/v1/projects', {
    headers: headers(token),
    data: { key, name: `P5 统计 ${key}` },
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
  // 重建使用全局 advisory lock；并行用例可能短暂 409，退避重试。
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
  const payload = await response.json()
  expect(payload.code).toBe(0)
  expect(payload.data.projects[0].status).toBe('OK')
}

async function seedStatsProject(page: Page): Promise<{ key: string; token: string }> {
  const key = uniqueKey()
  await login(page)
  const token = await apiLogin(page)
  await createProject(page, token, key)
  const doneItem = await createItem(page, token, key, {
    type: 'TASK',
    title: '统计-已完成',
    priority: 'P1',
  })
  await createItem(page, token, key, {
    type: 'BUG',
    title: '统计-逾期',
    severity: 'major',
    dueDate: '2026-12-01',
  })
  await createItem(page, token, key, { type: 'REQUIREMENT', title: '统计-需求' })

  const statesResponse = await page.request.get(`/api/v1/projects/${key}/states`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  const states = (await statesResponse.json()).data as Array<{
    id: string
    category: string
  }>
  const doneState = states.find((state) => state.category === 'done')!
  const moved = await page.request.patch(`/api/v1/work-items/${doneItem}`, {
    headers: { ...headers(token), 'If-Match': '"0"' },
    data: { stateId: doneState.id },
  })
  expect(moved.status()).toBe(200)
  await rebuild(page, token, key)
  return { key, token }
}

test.describe('P5 统计报表', () => {
  // 手动重建使用全局 advisory lock，用例串行避免相互 409。
  test.describe.configure({ mode: 'serial' })

  test('项目报表：KPI、图表、口径说明、年份切换', async ({ page }) => {
    const { key } = await seedStatsProject(page)
    await page.goto(`/projects/${key}/stats?year=2026`)
    await expect(page.getByRole('heading', { name: '统计报表' })).toBeVisible({
      timeout: 15_000,
    })

    const kpi = (label: string) => page.locator('.kpi').filter({ hasText: label }).first()
    await expect(kpi('年度完成').locator('.kpi__value')).toContainText('1')
    await expect(kpi('年度新增').locator('.kpi__value')).toContainText('3')
    await expect(kpi('年度完成率').locator('.kpi__value')).toContainText('%')
    await expect(kpi('平均周期（中位数）')).toBeVisible()
    await expect(kpi('逾期工作项').locator('.kpi__value')).toContainText('1')

    await expect(page.getByText('月度完成与新增')).toBeVisible()
    await expect(page.getByText('项目完成率')).toBeVisible()

    await page.getByRole('tab', { name: '趋势与周期' }).click()
    await expect(page.getByText('年度趋势')).toBeVisible()
    await expect(page.getByText('类型平均周期')).toBeVisible()

    await page.getByRole('tab', { name: '月度明细' }).click()
    await expect(page.getByText('月度口径明细')).toBeVisible()
    await expect(page.locator('.stat-table').getByText('12月', { exact: true })).toBeVisible()

    await page.getByRole('tab', { name: '口径说明' }).click()
    await expect(page.getByRole('region', { name: '统计口径说明' })).toContainText(
      '口径版本 v1',
    )

    // 切到无数据年份：年度指标归零（逾期是当前时点快照，仍可见）
    await page.getByRole('tab', { name: '概览' }).click()
    await page.locator('.stats-head__year .el-select__wrapper').click()
    await page.getByText('2025 年', { exact: true }).click()
    await expect(page).toHaveURL(/year=2025/)
    await expect(kpi('年度完成').locator('.kpi__value')).toContainText('0')
    await expect(kpi('年度新增').locator('.kpi__value')).toContainText('0')

    // 切回 2026：数据恢复
    await page.locator('.stats-head__year .el-select__wrapper').click()
    await page.getByText('2026 年', { exact: true }).click()
    await expect(kpi('年度完成').locator('.kpi__value')).toContainText('1')
  })

  test('全局报表、项目切换与管理员重建', async ({ page }) => {
    const { key } = await seedStatsProject(page)
    await page.goto('/stats')
    await expect(page.getByRole('heading', { name: '统计报表' })).toBeVisible({
      timeout: 15_000,
    })
    await expect(page.locator('.stats-head__filters')).toContainText('全部项目')

    // 切到具体项目 → 落到项目统计路由
    await page.getByRole('combobox', { name: '切换项目' }).click()
    const option = page
      .locator('.el-select-dropdown__item:visible')
      .filter({ hasText: key })
      .first()
    await option.click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/stats`))
    await expect(page.getByRole('heading', { name: '统计报表' })).toBeVisible()

    // 管理员重建按钮（二次确认）
    await page.getByRole('button', { name: /重建统计/ }).click()
    const confirm = page.locator('.el-message-box')
    await expect(confirm).toBeVisible()
    await confirm.getByRole('button', { name: '确认重建' }).click()
    await expect(page.locator('.el-message').filter({ hasText: '统计已重建' })).toBeVisible({
      timeout: 15_000,
    })
  })
})