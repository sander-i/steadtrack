import { expect, test, type Page } from '@playwright/test'

/**
 * STEADTRACK-18：多级层级（需求 → 子需求 → 子任务）E2E。
 *
 * 覆盖：
 * - REQUIREMENT 挂 REQUIREMENT 形成 5 层；第 6 层返回 4007 且消息明确；
 * - 子任务可挂中间层级需求；
 * - 详情页区分子需求 / 子任务并显示层级；
 * - 列表与看板显示父链；
 * - 添加子项对话框展示深度错误。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

function letters(n: number): string {
  let suffix = ''
  while (suffix.length < n) {
    suffix += String.fromCharCode(65 + Math.floor(Math.random() * 26))
  }
  return suffix
}

async function login(page: Page): Promise<void> {
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
  await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
  await page.getByRole('button', { name: /登\s*录/ }).click()
  await expect(page).toHaveURL(/\/home$/)
}

function headers(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function apiToken(page: Page): Promise<string> {
  const response = await page.request.post('/api/v1/auth/login', { data: ADMIN })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.accessToken as string
}

async function createProject(page: Page, token: string, key: string): Promise<void> {
  const response = await page.request.post('/api/v1/projects', {
    headers: headers(token),
    data: { key, name: `层级测试 ${key}` },
  })
  expect((await response.json()).code).toBe(0)
}

async function createItem(
  page: Page,
  token: string,
  projectKey: string,
  type: string,
  title: string,
): Promise<string> {
  const response = await page.request.post(
    `/api/v1/projects/${projectKey}/work-items`,
    { headers: headers(token), data: { type, title, priority: 'P2' } },
  )
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.itemKey as string
}

async function attach(
  page: Page,
  token: string,
  parentKey: string,
  childKey: string,
): Promise<void> {
  const response = await page.request.post(
    `/api/v1/work-items/${parentKey}/children`,
    { headers: headers(token), data: { childKey } },
  )
  const payload = await response.json()
  expect(payload.code).toBe(0)
}

test.describe('STEADTRACK-18 多级层级', () => {
  test('需求多级挂载、深度限制、父链展示与子项分组', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = letters(8)
    await createProject(page, token, key)

    const l1 = await createItem(page, token, key, 'REQUIREMENT', '一级需求')
    const l2 = await createItem(page, token, key, 'REQUIREMENT', '二级子需求')
    const l3 = await createItem(page, token, key, 'REQUIREMENT', '三级子需求')
    const l4 = await createItem(page, token, key, 'REQUIREMENT', '四级子需求')
    const l5 = await createItem(page, token, key, 'REQUIREMENT', '五级子需求')
    const l6 = await createItem(page, token, key, 'REQUIREMENT', '超深需求')
    const taskMid = await createItem(page, token, key, 'TASK', '中间层任务')
    const taskTop = await createItem(page, token, key, 'TASK', '顶层任务')

    await attach(page, token, l1, l2)
    await attach(page, token, l2, l3)
    await attach(page, token, l3, l4)
    await attach(page, token, l4, l5)
    await attach(page, token, l3, taskMid)
    await attach(page, token, l1, taskTop)

    // 第 6 层：API 拒绝并给出明确消息
    const tooDeep = await page.request.post(
      `/api/v1/work-items/${l5}/children`,
      { headers: headers(token), data: { childKey: l6 } },
    )
    const tooDeepPayload = await tooDeep.json()
    expect(tooDeepPayload.code).toBe(4007)
    expect(tooDeepPayload.message).toContain('最多 5 层')

    // 父链：根 → 直接父
    const l5View = await (
      await page.request.get(`/api/v1/work-items/${l5}`, { headers: headers(token) })
    ).json()
    expect(l5View.data.parentChain.map((node: { itemKey: string }) => node.itemKey)).toEqual([
      l1,
      l2,
      l3,
      l4,
    ])

    // 详情：子需求分组与层级
    await page.goto(`/projects/${key}/items/${l1}`)
    await expect(page.getByText('子需求（1）')).toBeVisible()
    await expect(page.getByText('子任务（1）')).toBeVisible()
    await expect(page.getByText('层级 1 / 5')).toBeVisible()

    await page.goto(`/projects/${key}/items/${l3}`)
    await expect(page.getByText('层级 3 / 5')).toBeVisible()
    await expect(page.getByText('子需求（1）')).toBeVisible()

    // 列表：父链展示
    await page.goto(`/projects/${key}/items`)
    await expect(page.locator('.cell-title__chain').first()).toBeVisible()
    await expect(page.locator('.cell-title__chain', { hasText: l1 }).first()).toBeVisible()
    await expect(page.locator('.cell-title__chain', { hasText: l4 }).first()).toBeVisible()

    // 看板：父链展示
    await page.goto(`/projects/${key}/board`)
    await expect(page.locator('.bcard__chain').first()).toBeVisible()
    await expect(page.locator('.bcard__chain', { hasText: l1 }).first()).toBeVisible()

    // 详情添加子项：第 6 层被拒，对话框显示深度错误
    await page.goto(`/projects/${key}/items/${l5}`)
    await page.getByRole('button', { name: /添加子项/ }).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()
    await dialog.getByPlaceholder('按编号或标题搜索项目内工作项…').fill(l6)
    await expect(dialog.locator('.candidate-item').first()).toBeVisible({ timeout: 10_000 })
    await dialog.locator('.candidate-item').first().click()
    await expect(dialog.getByText(/父子层级超过最大深度/)).toBeVisible()
  })
})
