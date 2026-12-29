import { expect, test, type Page } from '@playwright/test'

/**
 * M6 新信息架构 E2E：工作台 / 我的工作项 / 项目概览 / 命令面板 / 收件箱 /
 * 保存视图 / 收藏 / peek。
 *
 * 数据通过 API 造，避免依赖种子项目；每个用例使用唯一 key。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

function letters(count: number): string {
  let suffix = ''
  while (suffix.length < count) {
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
  return (await response.json()).data.accessToken as string
}

function headers(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function createProject(page: Page, token: string, key: string): Promise<void> {
  const response = await page.request.post('/api/v1/projects', {
    headers: headers(token),
    data: { key, name: `M6 E2E ${key}`, description: '工作台 / 概览 / 迭代验证' },
  })
  expect((await response.json()).code).toBe(0)
}

async function adminId(page: Page, token: string): Promise<string> {
  const response = await page.request.get('/api/v1/me', { headers: headers(token) })
  return (await response.json()).data.id as string
}

async function createUser(page: Page, token: string, username: string): Promise<string> {
  const response = await page.request.post('/api/v1/users', {
    headers: headers(token),
    data: {
      username,
      displayName: `M6 用户 ${username}`,
      password: 'User@12345',
      systemAdmin: false,
    },
  })
  expect((await response.json()).code).toBe(0)
  return (await response.json()).data.id as string
}

async function invite(
  page: Page,
  token: string,
  key: string,
  userId: string,
): Promise<void> {
  const response = await page.request.post(`/api/v1/projects/${key}/members`, {
    headers: headers(token),
    data: { userId, role: 'MEMBER' },
  })
  expect((await response.json()).code).toBe(0)
}

async function loginAs(page: Page, username: string, password: string): Promise<void> {
  // API 造数时 page.request 会写入 refresh cookie；先清掉，避免 /login 被守卫弹回。
  await page.context().clearCookies()
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(username)
  await page.getByPlaceholder('请输入密码').fill(password)
  await page.getByRole('button', { name: /登\s*录/ }).click()
  await expect(page).toHaveURL(/\/home$/)
}

function dateOnly(offset: number): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(
    new Date(Date.now() + offset * 86_400_000),
  )
}

async function createItem(
  page: Page,
  token: string,
  key: string,
  payload: Record<string, unknown>,
): Promise<string> {
  const response = await page.request.post(`/api/v1/projects/${key}/work-items`, {
    headers: headers(token),
    data: payload,
  })
  expect((await response.json()).code).toBe(0)
  return (await response.json()).data.itemKey as string
}

test.describe('M6 信息架构', () => {
  test('工作台：待办分页、完成与撤销、peek', async ({ page }) => {
    const token = await apiToken(page)
    const key = `HM${letters(6)}`
    const username = `m6h${letters(6)}`.toLowerCase()
    const password = 'User@12345'
    await createProject(page, token, key)
    const userId = await createUser(page, token, username)
    await invite(page, token, key, userId)
    await loginAs(page, username, password)

    const overdueKey = await createItem(page, token, key, {
      type: 'TASK',
      title: `逾期待办 ${key}`,
      assigneeId: userId,
      dueDate: dateOnly(-1),
      priority: 'P0',
    })
    await createItem(page, token, key, {
      type: 'TASK',
      title: `今日待办 ${key}`,
      assigneeId: userId,
      dueDate: dateOnly(0),
    })
    // 追加 8 条，凑满 10 条验证分页。
    for (let index = 0; index < 8; index += 1) {
      await createItem(page, token, key, {
        type: 'TASK',
        title: `分页待办 ${index + 1} ${key}`,
        assigneeId: userId,
        dueDate: dateOnly(index + 1),
      })
    }

    await page.goto('/home')
    await expect(page.getByText('我的待办')).toBeVisible({ timeout: 15_000 })
    await expect(page.getByText(`逾期待办 ${key}`).first()).toBeVisible()
    await expect(page.locator('.home-todo-foot')).toContainText('第 1–10 条，共 10 条')

    // 行内完成 → 撤销 toast → 恢复
    await page
      .getByRole('button', { name: `完成 ${overdueKey}`, exact: true })
      .click()
    await expect(page.getByText(`已完成 ${overdueKey}`)).toBeVisible({ timeout: 10_000 })
    await page.getByRole('button', { name: '撤销' }).click()
    await expect(page.getByText(`逾期待办 ${key}`).first()).toBeVisible({ timeout: 15_000 })

    // 点击行打开 peek
    await page.getByText(`逾期待办 ${key}`).first().click()
    await expect(page.getByRole('dialog', { name: '工作项快速预览' })).toBeVisible()
  })

  test('我的工作项：视图写入 URL 且行可预览', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `MW${letters(6)}`
    await createProject(page, token, key)
    const userId = await adminId(page, token)
    const itemKey = await createItem(page, token, key, {
      type: 'TASK',
      title: `我的工作项 ${key}`,
      assigneeId: userId,
      dueDate: dateOnly(-1),
    })

    await page.goto('/my-work')
    await expect(page.getByText(`我的工作项 ${key}`).first()).toBeVisible({ timeout: 15_000 })

    await page.locator('.view-tab').filter({ hasText: '逾期' }).click()
    await expect(page).toHaveURL(/view=overdue/)
    await expect(page.getByText(itemKey).first()).toBeVisible()

    await page.locator('.view-tab').filter({ hasText: '未完成' }).click()
    await expect(page).toHaveURL(/view=pending/)

    await expect(page.getByText(`我的工作项 ${key}`).first()).toBeVisible({ timeout: 15_000 })
    await page.getByText(`我的工作项 ${key}`).first().click()
    await expect(page.getByRole('dialog', { name: '工作项快速预览' })).toBeVisible()
  })

  test('项目概览：KPI 与快速创建 → peek → 整页', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `OV${letters(6)}`
    await createProject(page, token, key)
    const userId = await adminId(page, token)
    await createItem(page, token, key, {
      type: 'TASK',
      title: `概览待办 ${key}`,
      assigneeId: userId,
      dueDate: dateOnly(-2),
    })

    await page.goto(`/projects/${key}/overview`)
    await expect(page.getByText(`M6 E2E ${key}`).first()).toBeVisible({ timeout: 15_000 })
    await expect(page.getByText('完成率')).toBeVisible()
    await expect(page.getByText('未完成', { exact: true })).toBeVisible()
    await expect(page.getByText('逾期', { exact: true })).toBeVisible()

    await page.getByRole('button', { name: /新建工作项/ }).first().click()
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()
    await dialog
      .getByPlaceholder('一句话说明要做什么，例如：支付回调幂等处理')
      .fill(`概览新建 ${key}`)
    await dialog.getByRole('button', { name: '创建', exact: true }).click()

    const peek = page.getByRole('dialog', { name: '工作项快速预览' })
    await expect(peek).toBeVisible({ timeout: 15_000 })
    await expect(peek.getByText(`概览新建 ${key}`)).toBeVisible()
    await peek.getByRole('button', { name: '展开全页' }).click()
    await expect(page).toHaveURL(/\/items\/[A-Z0-9]+-\d+$/)
  })

  test('命令面板：搜索工作项并打开 peek', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `CM${letters(6)}`
    await createProject(page, token, key)
    const itemKey = await createItem(page, token, key, {
      type: 'TASK',
      title: `命令面板目标 ${key}`,
    })

    await page.goto('/home')
    await expect(page.getByText('我的待办')).toBeVisible({ timeout: 15_000 })
    await page.keyboard.press('Control+k')
    await expect(page.locator('.proj-palette__input')).toBeVisible()
    await page.locator('.proj-palette__input').fill(itemKey)
    await expect(
      page.locator('.proj-palette__row').filter({ hasText: `命令面板目标 ${key}` }).first(),
    ).toBeVisible({ timeout: 10_000 })
    await page
      .locator('.proj-palette__row')
      .filter({ hasText: `命令面板目标 ${key}` })
      .first()
      .click()
    await expect(page).toHaveURL(new RegExp(`peek=${itemKey}`))
    await expect(page.getByRole('dialog', { name: '工作项快速预览' })).toBeVisible()
  })

  test('项目收藏：星标后出现在「已收藏」页签', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `ST${letters(6)}`
    await createProject(page, token, key)
    await createItem(page, token, key, { type: 'TASK', title: `收藏项目项 ${key}` })

    await page.goto('/projects')
    await page.getByPlaceholder('搜索项目名称或 key').fill(key)
    const row = page.locator('.proj-table .el-table__row').filter({ hasText: key })
    await expect(row).toBeVisible({ timeout: 15_000 })

    await row.getByRole('button', { name: new RegExp(`收藏 M6 E2E ${key}`) }).click()
    await page.locator('.project-tab').filter({ hasText: '已收藏' }).click()
    await expect(page.locator('.proj-table .el-table__row').filter({ hasText: key })).toBeVisible({
      timeout: 15_000,
    })

    await page
      .locator('.proj-table .el-table__row')
      .filter({ hasText: key })
      .getByRole('button', { name: new RegExp(`取消收藏 M6 E2E ${key}`) })
      .click()
    await expect(page.locator('.proj-table .el-table__row').filter({ hasText: key })).toHaveCount(0, {
      timeout: 15_000,
    })
  })

  test('保存视图：命名、应用与删除', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `SV${letters(6)}`
    await createProject(page, token, key)
    const userId = await adminId(page, token)
    await createItem(page, token, key, {
      type: 'TASK',
      title: `保存视图项 ${key}`,
      assigneeId: userId,
    })
    const viewName = `我的视图 ${key}`

    await page.goto(`/projects/${key}/items?assignee=${userId}`)
    await page.getByRole('button', { name: '保存当前视图' }).click()
    const box = page.locator('.el-message-box')
    await expect(box).toBeVisible()
    await box.locator('input').fill(viewName)
    await box.getByRole('button', { name: '保存' }).click()
    await expect(page.getByText(viewName)).toBeVisible({ timeout: 10_000 })

    await page.locator('.saved-view').filter({ hasText: '全部' }).first().click()
    await expect(page).not.toHaveURL(/assignee=/)
    await page.locator('.saved-view').filter({ hasText: viewName }).first().click()
    await expect(page).toHaveURL(/assignee=/)

    await page.getByRole('button', { name: `删除视图 ${viewName}` }).click()
    const confirm = page.locator('.el-message-box')
    await confirm.getByRole('button', { name: '删除' }).click()
    await expect(page.getByText(viewName)).toHaveCount(0, { timeout: 10_000 })
  })
})
