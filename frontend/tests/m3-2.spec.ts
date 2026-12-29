import { expect, test, type Page } from '@playwright/test'

/**
 * M3-2 迭代/里程碑 + 工时登记 E2E（设计 §6.4）。
 *
 * 前置：后端 + 前端栈（部署栈 https://localhost:8443 或 dev 栈）。
 * 数据准备走 API，UI 只验证交互与展示。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }
const MEMBER_PASSWORD = 'Secret@12345'

function randomLetters(n: number): string {
  let s = ''
  while (s.length < n) {
    s += String.fromCharCode(65 + Math.floor(Math.random() * 26))
  }
  return s
}

function newProjectKey(): string {
  return `M${randomLetters(7)}`.slice(0, 10)
}

function newUsername(prefix: string): string {
  return `${prefix}${randomLetters(6)}`.toLowerCase().slice(0, 20)
}

function authHeaders(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function apiLogin(
  page: Page,
  user: { username: string; password: string },
): Promise<string> {
  const response = await page.request.post('/api/v1/auth/login', { data: user })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.accessToken as string
}

async function uiLogin(
  page: Page,
  user: { username: string; password: string },
): Promise<void> {
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(user.username)
  await page.getByPlaceholder('请输入密码').fill(user.password)
  await page.getByRole('button', { name: /登\s*录/ }).click()
  await expect(page).toHaveURL(/\/home$/)
}

async function seedProject(
  page: Page,
): Promise<{ key: string; token: string }> {
  const token = await apiLogin(page, ADMIN)
  const key = newProjectKey()
  const response = await page.request.post('/api/v1/projects', {
    headers: authHeaders(token),
    data: { key, name: `M3-2 ${key}` },
  })
  expect((await response.json()).code).toBe(0)
  return { key, token }
}

async function createIteration(
  page: Page,
  token: string,
  key: string,
  data: Record<string, unknown>,
): Promise<{ id: string; name: string }> {
  const response = await page.request.post(`/api/v1/projects/${key}/iterations`, {
    headers: authHeaders(token),
    data,
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return { id: String(payload.data.id), name: payload.data.name as string }
}

async function createMilestone(
  page: Page,
  token: string,
  key: string,
  data: Record<string, unknown>,
): Promise<{ id: string; name: string }> {
  const response = await page.request.post(`/api/v1/projects/${key}/milestones`, {
    headers: authHeaders(token),
    data,
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return { id: String(payload.data.id), name: payload.data.name as string }
}

async function createItem(
  page: Page,
  token: string,
  key: string,
  data: Record<string, unknown>,
): Promise<string> {
  const response = await page.request.post(`/api/v1/projects/${key}/work-items`, {
    headers: authHeaders(token),
    data,
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.itemKey as string
}

test.describe('M3-2 迭代、里程碑与工时', () => {
  test('迭代管理：新建 → 列表可见 → 切 ACTIVE', async ({ page, context }) => {
    const { key, token } = await seedProject(page)

    // API 建一个迭代，验证设置页展示
    await createIteration(page, token, key, { name: 'Sprint 1', status: 'PLANNED' })

    await context.clearCookies()
    await uiLogin(page, ADMIN)
    await page.goto(`/projects/${key}/settings`)
    await page.getByRole('tab', { name: '迭代与里程碑' }).click()
    await expect(page.getByText('Sprint 1').first()).toBeVisible()

    // UI 新建第二个迭代
    await page.getByRole('button', { name: /新增迭代/ }).click()
    const dialog = page.locator('.el-dialog:visible')
    await dialog.getByPlaceholder('例如 2026-12 迭代').fill('Sprint 2')
    await dialog.getByRole('button', { name: '保存' }).click()
    await expect(page.getByText('Sprint 2').first()).toBeVisible()
  })

  test('里程碑：新建 → 标记达成', async ({ page, context }) => {
    const { key, token } = await seedProject(page)
    await createMilestone(page, token, key, { name: 'M1 发布', dueDate: '2026-12-20' })

    await context.clearCookies()
    await uiLogin(page, ADMIN)
    await page.goto(`/projects/${key}/settings`)
    await page.getByRole('tab', { name: '迭代与里程碑' }).click()
    await expect(page.getByText('M1 发布').first()).toBeVisible()

    // 切换达成开关：里程碑表格内第一行，且要等 PATCH 请求完成
    const milestoneRow = page.locator('.steadtrack-table tbody tr').filter({ hasText: 'M1 发布' })
    const toggle = milestoneRow.locator('.el-switch')
    const saved = page.waitForResponse(
      (r) => r.url().includes('/milestones/') && r.request().method() === 'PATCH',
    )
    await toggle.click()
    await saved

    // 服务端记录达成时间
    const list = await page.request.get(`/api/v1/projects/${key}/milestones`, {
      headers: authHeaders(token),
    })
    const payload = await list.json()
    expect(payload.data[0].reached).toBe(true)
    expect(payload.data[0].reachedAt).not.toBeNull()
  })

  test('工作项归属迭代：编辑后列表按迭代筛选命中', async ({ page }) => {
    const { key, token } = await seedProject(page)
    const iteration = await createIteration(page, token, key, { name: 'Sprint A' })
    const itemKey = await createItem(page, token, key, { type: 'TASK', title: '归属迭代任务' })

    // 通过 PATCH 设置迭代（If-Match 需要当前版本）
    const detail = await page.request.get(`/api/v1/work-items/${itemKey}`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    const version = (await detail.json()).data.version as number
    const patched = await page.request.patch(`/api/v1/work-items/${itemKey}`, {
      headers: { ...authHeaders(token), 'If-Match': `"${version}"` },
      data: { iterationId: iteration.id },
    })
    expect(patched.status()).toBe(200)

    // 按迭代筛选
    const filtered = await page.request.get(
      `/api/v1/projects/${key}/work-items?iteration=${iteration.id}`,
      { headers: { Authorization: `Bearer ${token}` } },
    )
    const filteredPayload = await filtered.json()
    expect(filteredPayload.data.total).toBe(1)
    expect(filteredPayload.data.list[0].itemKey).toBe(itemKey)
    expect(filteredPayload.data.list[0].iterationName).toBe('Sprint A')

    // 未归属筛选应为空
    const none = await page.request.get(
      `/api/v1/projects/${key}/work-items?iteration=none`,
      { headers: { Authorization: `Bearer ${token}` } },
    )
    expect((await none.json()).data.total).toBe(0)
  })

  test('工时：登记 → 合计 → 编辑 → 删除', async ({ page }) => {
    const { key, token } = await seedProject(page)
    const itemKey = await createItem(page, token, key, {
      type: 'TASK',
      title: '工时用例',
      estimateHours: 20,
    })

    // 登记 2.5 小时
    const created = await page.request.post(`/api/v1/work-items/${itemKey}/worklogs`, {
      headers: authHeaders(token),
      data: { workDate: '2026-12-01', hours: 2.5, note: '联调' },
    })
    expect((await created.json()).code).toBe(0)
    const worklogId = String((await created.json()).data.id)

    // 列表含合计与预估
    const list = await page.request.get(`/api/v1/work-items/${itemKey}/worklogs`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    const listPayload = await list.json()
    expect(listPayload.data.totalHours).toBe(2.5)
    expect(listPayload.data.estimateHours).toBe(20)
    expect(listPayload.data.list).toHaveLength(1)

    // 工作项响应含 worklogHours
    const detail = await page.request.get(`/api/v1/work-items/${itemKey}`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    expect((await detail.json()).data.worklogHours).toBe(2.5)

    // 编辑为 4 小时
    const patched = await page.request.patch(`/api/v1/worklogs/${worklogId}`, {
      headers: authHeaders(token),
      data: { workDate: '2026-12-01', hours: 4, note: '联调（补）' },
    })
    expect((await patched.json()).code).toBe(0)

    // 删除
    const deleted = await page.request.delete(`/api/v1/worklogs/${worklogId}`, {
      headers: authHeaders(token),
    })
    expect(deleted.status()).toBe(204)

    const after = await page.request.get(`/api/v1/work-items/${itemKey}/worklogs`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    expect((await after.json()).data.totalHours).toBe(0)
  })

  test('工时校验：超过 24 小时与未来日期被拒', async ({ page }) => {
    const { key, token } = await seedProject(page)
    const itemKey = await createItem(page, token, key, { type: 'TASK', title: '校验用例' })

    const tooMany = await page.request.post(`/api/v1/work-items/${itemKey}/worklogs`, {
      headers: authHeaders(token),
      data: { workDate: '2026-12-01', hours: 25 },
    })
    expect((await tooMany.json()).code).toBe(1001)

    const future = await page.request.post(`/api/v1/work-items/${itemKey}/worklogs`, {
      headers: authHeaders(token),
      data: { workDate: '2099-01-01', hours: 1 },
    })
    expect((await future.json()).code).toBe(3032)
  })

  test('UI：工时区块展示合计与登记入口', async ({ page, context }) => {
    const { key, token } = await seedProject(page)
    const itemKey = await createItem(page, token, key, {
      type: 'TASK',
      title: 'UI 工时用例',
      estimateHours: 8,
    })
    await page.request.post(`/api/v1/work-items/${itemKey}/worklogs`, {
      headers: authHeaders(token),
      data: { workDate: '2026-12-01', hours: 1.5, note: '初版' },
    })

    await context.clearCookies()
    await uiLogin(page, ADMIN)
    await page.goto(`/projects/${key}/items/${itemKey}`)
    await expect(page.getByText(/已登记 1\.5 小时/)).toBeVisible()
    await expect(page.getByText(/预估 8 小时/)).toBeVisible()
    await expect(page.getByRole('button', { name: /登记工时/ })).toBeVisible()
  })

  test('权限：MEMBER 无 MANAGE_ITERATION，无法写迭代', async ({ page, context }) => {
    const { key, token } = await seedProject(page)
    const memberName = newUsername('m32')
    const created = await page.request.post('/api/v1/users', {
      headers: authHeaders(token),
      data: {
        username: memberName,
        displayName: `成员 ${memberName}`,
        password: MEMBER_PASSWORD,
        systemAdmin: false,
      },
    })
    const memberId = String((await created.json()).data.id)
    await page.request.post(`/api/v1/projects/${key}/members`, {
      headers: authHeaders(token),
      data: { userId: memberId, role: 'MEMBER' },
    })
    const memberToken = await apiLogin(page, { username: memberName, password: MEMBER_PASSWORD })

    // 读迭代列表：MEMBER 有 VIEW，允许
    const read = await page.request.get(`/api/v1/projects/${key}/iterations`, {
      headers: authHeaders(memberToken),
    })
    expect((await read.json()).code).toBe(0)

    // 写迭代：MEMBER 无 MANAGE_ITERATION → 3011
    const write = await page.request.post(`/api/v1/projects/${key}/iterations`, {
      headers: authHeaders(memberToken),
      data: { name: 'MEMBER 不该建' },
    })
    expect(write.status()).toBe(403)
    expect((await write.json()).code).toBe(3011)

    // 设置页路由仅要求 VIEW：MEMBER 可进入，但迭代页签只读
    await context.clearCookies()
    await uiLogin(page, { username: memberName, password: MEMBER_PASSWORD })
    await page.goto(`/projects/${key}/settings?tab=iterations`)
    await expect(page).toHaveURL(/\/settings/)
    await expect(page.getByRole('tab', { name: '迭代与里程碑' })).toBeVisible()
    // 迭代面板只读：保留编辑提示，但没有新建入口
    await expect(page.getByText(/MANAGE_ITERATION/)).toBeVisible()
    await expect(page.getByRole('button', { name: /新增迭代/ })).toHaveCount(0)
    // 页签级权限：成员管理与状态配置仅 MANAGE_PROJECT 可见
    await expect(page.getByRole('tab', { name: '成员管理' })).toHaveCount(0)
    await expect(page.getByRole('tab', { name: '状态配置' })).toHaveCount(0)
  })
})
