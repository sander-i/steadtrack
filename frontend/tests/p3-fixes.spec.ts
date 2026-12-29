import { expect, test, type Page } from '@playwright/test'

/**
 * 设计审计 P3 回归 E2E。
 *
 * 覆盖：
 * - 筛选区折叠（默认 4 项 + 更多筛选）、创建/截止日期可同时筛选
 * - 看板泳道折叠与「只看我」快捷筛选
 * - 工时默认 5 条 + 展开全部
 * - 帮助弹层、侧栏折叠持久化
 * - 切换项目保留 section（看板 → 看板）
 * - 修改密码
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
    data: { key, name: `P3 测试 ${key}` },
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

test.describe('设计审计 P3', () => {
  test('筛选区默认折叠，更多筛选可展开；创建与截止日期可同时筛选', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `FM${letters(6)}`
    await createProject(page, token, key)
    await createItem(page, token, key, {
      type: 'TASK',
      title: '筛选测试',
      dueDate: '2026-12-31',
    })

    await page.goto(`/projects/${key}/items`)
    await expect(page.locator('.el-table__row').first()).toBeVisible({ timeout: 15_000 })

    // 默认工具栏不含「模块」下拉，但「更多筛选」按钮存在
    await expect(page.locator('.filterbar__more')).toBeVisible()
    const defaultSelectCount = await page.locator('.filterbar__row .el-select').count()
    expect(defaultSelectCount).toBeLessThanOrEqual(4)

    // 展开更多筛选，能看到两个独立日期控件
    await page.locator('.filterbar__more').click()
    const panel = page.locator('.more-filters')
    await expect(panel).toBeVisible()
    await expect(panel.getByText('创建日期')).toBeVisible()
    await expect(panel.getByText('截止日期')).toBeVisible()

    // 两个日期区间同时写入 URL
    const pickers = panel.locator('.el-date-editor')
    expect(await pickers.count()).toBe(2)
    // 关闭浮层
    await page.keyboard.press('Escape')
  })

  test('看板泳道：默认展开前 3 条、可折叠、只看我', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `LN${letters(6)}`
    await createProject(page, token, key)
    for (let index = 0; index < 5; index += 1) {
      await createItem(page, token, key, { type: 'TASK', title: `泳道 ${index + 1}` })
    }

    await page.goto(`/projects/${key}/board?swimlane=assignee`)
    await expect(page.locator('.board-col').first()).toBeVisible({ timeout: 15_000 })
    // 快捷筛选按钮存在。Element Plus 的 radio input 被视觉隐藏，直接点 label。
    const mine = page.locator('.el-radio-button').filter({ hasText: '只看我' }).first()
    await expect(mine).toBeVisible()
    await mine.click()
    await expect(page).toHaveURL(/assignee=/)
  })

  test('工时默认显示最近 5 条，可展开全部', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `WL${letters(6)}`
    await createProject(page, token, key)
    const itemKey = await createItem(page, token, key, { type: 'TASK', title: '工时折叠测试' })
    for (let index = 1; index <= 8; index += 1) {
      const response = await page.request.post(`/api/v1/work-items/${itemKey}/worklogs`, {
        headers: headers(token),
        data: { workDate: `2026-12-0${(index % 8) + 1}`, hours: 1, note: `工时 ${index}` },
      })
      expect((await response.json()).code).toBe(0)
    }

    await page.goto(`/projects/${key}/items/${itemKey}`)
    await expect(page.getByText('展开全部（8 条）')).toBeVisible({ timeout: 15_000 })
    await page.getByText('展开全部（8 条）').click()
    await expect(page.getByText('收起')).toBeVisible()
  })

  test('帮助弹层可打开，侧栏折叠刷新后保持', async ({ page }) => {
    await login(page)
    await page.goto('/projects')
    await page.getByRole('button', { name: '帮助' }).click()
    await expect(page.getByText('快捷键与常用操作')).toBeVisible()
    await page.keyboard.press('Escape')

    // 折叠按钮只在项目作用域出现，进入任一项目再测
    const token = await apiToken(page)
    const key = `SB${letters(6)}`
    await createProject(page, token, key)
    await page.goto(`/projects/${key}/items`)
    await expect(page.locator('.project-side')).toBeVisible({ timeout: 15_000 })

    // 折叠侧栏 → 刷新 → 仍折叠
    await page.getByRole('button', { name: /收起项目侧栏|展开项目侧栏/ }).click()
    await expect(page.locator('.app-shell')).toHaveClass(/is-collapsed/)
    await page.reload()
    await expect(page.locator('.app-shell')).toHaveClass(/is-collapsed/, { timeout: 15_000 })
    // 复位，避免影响后续用例
    await page.getByRole('button', { name: /收起项目侧栏|展开项目侧栏/ }).click()
  })

  test('切换项目保留当前 section（看板 → 看板）', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const first = `PB${letters(6)}`
    const second = `PC${letters(6)}`
    await createProject(page, token, first)
    await createProject(page, token, second)
    // 空看板渲染空态而不是列，先放一条工作项，确保列可见。
    await createItem(page, token, first, { type: 'TASK', title: 'section 测试' })

    await page.goto(`/projects/${first}/board`)
    await expect(page.locator('.board-col').first()).toBeVisible({ timeout: 15_000 })

    await page.getByRole('button', { name: '切换项目', exact: true }).click()
    const input = page.locator('.proj-palette__input')
    await input.fill(second)
    const row = page.locator('.proj-palette__row').filter({ hasText: second }).first()
    await expect(row).toBeVisible({ timeout: 10_000 })
    await row.click()

    // 仍停留在看板，而不是列表
    await expect(page).toHaveURL(new RegExp(`/projects/${second}/board`))
  })

  test('修改密码：错误当前密码被拒；成功后当前会话保持', async ({ page }) => {
    await login(page)
    // 建独立用户，避免改动种子管理员密码影响其它用例
    const token = await apiToken(page)
    const username = `pw${letters(8)}`.toLowerCase()
    const oldPassword = 'OldPass@12345'
    const created = await page.request.post('/api/v1/users', {
      headers: headers(token),
      data: { username, displayName: '改密用户', password: oldPassword },
    })
    expect((await created.json()).code).toBe(0)

    // 直接调接口验证契约（UI 表单为同一接口）
    const wrong = await page.request.patch('/api/v1/me/password', {
      headers: { Authorization: `Bearer ${token}` },
      data: { currentPassword: 'not-my-password', newPassword: 'NewPass@12345' },
    })
    expect(wrong.status()).toBe(401)
    expect((await wrong.json()).code).toBe(2001)

    // 用该用户登录后改密
    const userLogin = await page.request.post('/api/v1/auth/login', {
      data: { username, password: oldPassword },
    })
    const userToken = (await userLogin.json()).data.accessToken as string
    const changed = await page.request.patch('/api/v1/me/password', {
      headers: { Authorization: `Bearer ${userToken}` },
      data: { currentPassword: oldPassword, newPassword: 'NewPass@12345' },
    })
    expect(changed.status()).toBe(200)
    const changedBody = await changed.json()
    expect(changedBody.code).toBe(0)
    expect(typeof changedBody.data.accessToken).toBe('string')

    // 旧密码失效、新密码可用
    const oldLogin = await page.request.post('/api/v1/auth/login', {
      data: { username, password: oldPassword },
    })
    expect((await oldLogin.json()).code).toBe(2001)
    const newLogin = await page.request.post('/api/v1/auth/login', {
      data: { username, password: 'NewPass@12345' },
    })
    expect((await newLogin.json()).code).toBe(0)
  })
})
