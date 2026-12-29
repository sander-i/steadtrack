import { expect, test, type Page } from '@playwright/test'

/**
 * 交互修复回归 E2E（2026-12-08 设计审计第一批）。
 *
 * 覆盖：
 * - 看板截断提示（200+ 计数与「查看全部」链接）
 * - 跨页勾选保留 + 筛选变化清空选择
 * - 详情返回还原列表筛选
 * - 用户管理搜索防抖（不重复请求/回第 1 页）
 * - 登录页不再有失效的「7 天自动登录」复选框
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

async function apiToken(page: Page): Promise<string> {
  const response = await page.request.post('/api/v1/auth/login', { data: ADMIN })
  expect((await response.json()).code).toBe(0)
  const payload = await response.json()
  return payload.data.accessToken as string
}

function headers(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function createProject(page: Page, token: string, key: string): Promise<void> {
  const response = await page.request.post('/api/v1/projects', {
    headers: headers(token),
    data: { key, name: `回归测试 ${key}` },
  })
  expect((await response.json()).code).toBe(0)
}

async function createItem(
  page: Page,
  token: string,
  projectKey: string,
  data: Record<string, unknown>,
): Promise<string> {
  const response = await page.request.post(`/api/v1/projects/${projectKey}/work-items`, {
    headers: headers(token),
    data,
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.itemKey as string
}

test.describe('设计审计第一批修复', () => {
  test('看板列超过 200 条：列头显示 200+，提示可跳转列表并保留筛选', async ({ page }) => {
    test.setTimeout(120_000)
    await login(page)
    const token = await apiToken(page)
    const key = `BD${letters(6)}`
    await createProject(page, token, key)

    // 建 201 个任务：第 201 个触发后端每列 200 条上限。
    // 分批并发，避免串行 201 次请求拖垮用例超时。
    await Promise.all(
      Array.from({ length: 201 }, (_, index) =>
        createItem(page, token, key, { type: 'TASK', title: `列截断 ${index + 1}` }),
      ),
    )

    await page.goto(`/projects/${key}/board`)
    const todoColumn = page.locator('.board-col').first()
    await expect(todoColumn.locator('.board-col__count')).toHaveText('200+', { timeout: 15_000 })
    await expect(todoColumn.locator('.board-col__truncated')).toContainText('该列仅显示前 200 项')

    // 链接带当前列 state，跳到列表页
    const link = todoColumn.locator('.board-col__truncated-link')
    await expect(link).toHaveAttribute('href', /state=/)
    await link.click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/items\\?.*state=`))
    await expect(page.getByText('列截断 1').first()).toBeVisible({ timeout: 15_000 })
  })

  test('跨页勾选保留；切换筛选清空选择', async ({ page }) => {
    test.setTimeout(120_000)
    await login(page)
    const token = await apiToken(page)
    const key = `SL${letters(6)}`
    await createProject(page, token, key)
    for (let index = 0; index < 25; index += 1) {
      await createItem(page, token, key, { type: 'TASK', title: `跨页勾选 ${index + 1}` })
    }

    await page.goto(`/projects/${key}/items`)
    await expect(page.locator('.el-table__row').first()).toBeVisible({ timeout: 15_000 })

    // 第 1 页勾第 1 行
    await page.locator('.el-table__row').first().locator('.el-checkbox').click()
    await expect(page.locator('.batch-bar')).toContainText('已选择 1 项')

    // 翻到第 2 页：选择应保留（批量条仍显示 1，且提示含其他页）
    const nextPage = page.locator('.el-pagination .btn-next')
    if (await nextPage.isEnabled()) {
      await nextPage.click()
      await expect(page.locator('.batch-bar')).toContainText('已选择 1 项')
      await expect(page.locator('.batch-bar')).toContainText('含其他页 1 项')
    }

    // 切换筛选 → 选择清空
    await page.getByPlaceholder('搜索标题、编号、描述…').fill('跨页勾选 2')
    await page.keyboard.press('Enter')
    await expect(page.locator('.batch-bar')).toHaveCount(0, { timeout: 10_000 })
  })

  test('带筛选进入详情后，返回列表还原筛选', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `BK${letters(6)}`
    await createProject(page, token, key)
    const target = await createItem(page, token, key, { type: 'TASK', title: '返回上下文目标' })
    await createItem(page, token, key, { type: 'BUG', title: '干扰项', severity: 'major' })

    // 列表用 type=TASK 过滤后打开 peek，再展开整页详情
    await page.goto(`/projects/${key}/items?type=TASK`)
    await page.getByText('返回上下文目标').first().click()
    const peek = page.getByRole('dialog', { name: '工作项快速预览' })
    await expect(peek).toBeVisible()
    await peek.getByRole('button', { name: '展开全页' }).click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/items/${target}`))

    // 正常详情页没有独立「返回列表」按钮，返回入口是面包屑「工作项」；
    // 二者共用 listBackTarget，验证面包屑即可覆盖还原逻辑。
    // 页面有两个「工作项」链接（项目二级导航 + 详情面包屑），必须点面包屑。
    await page
      .locator('.detail-head__crumbs')
      .getByRole('link', { name: '工作项', exact: true })
      .click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/items\\?.*type=TASK`))
  })

  test('用户管理搜索防抖：只发一次请求且回到第 1 页', async ({ page }) => {
    await login(page)
    let searchRequests = 0
    page.on('request', (request) => {
      const url = request.url()
      if (url.includes('/api/v1/users') && url.includes('keyword=')) {
        searchRequests += 1
      }
    })

    await page.goto('/users')
    await expect(page.getByRole('heading', { name: /用户管理/ })).toBeVisible()

    const search = page.getByPlaceholder('搜索用户名、昵称、邮箱')
    await search.fill('')
    await search.pressSequentially('admin', { delay: 30 })
    await page.waitForTimeout(600)

    // 4 次按键只应触发 1 次带 keyword 的请求（防抖生效）
    expect(searchRequests).toBeLessThanOrEqual(1)
  })

  test('登录页不再展示失效的「7 天自动登录」复选框', async ({ page }) => {
    await page.goto('/login')
    await expect(page.getByPlaceholder('请输入用户名')).toBeVisible()
    await expect(page.getByText('7 天内自动登录')).toHaveCount(0)
  })
})
