import { expect, test, type Page } from '@playwright/test'

/**
 * 设计审计第二批（剩余 P1）回归 E2E。
 *
 * 覆盖：
 * - 项目列表分页 + URL 同步 + status=ALL
 * - 统计页项目下拉远程搜索
 * - 评论倒序分页后仍按时间正序展示、新评论立即可见
 * - 邀请成员候选远程搜索
 * - 模块/标签 facets 筛选项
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
    data: { key, name: `P1 测试 ${key}` },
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

test.describe('设计审计第二批（剩余 P1）', () => {
  test('项目列表分页：URL 同步、翻页、已归档页签', async ({ page }) => {
    await login(page)
    await page.goto('/projects')

    // 默认第 1 页 size=20，分页器存在
    await expect(page.locator('.el-pagination')).toBeVisible({ timeout: 15_000 })
    const rows = page.locator('.proj-table .el-table__row')
    await expect(rows.first()).toBeVisible()
    expect(await rows.count()).toBeLessThanOrEqual(20)

    // 切到 50/页 → URL 带 size
    await page.locator('.el-pagination .el-select').click()
    await page.locator('.el-select-dropdown__item:visible').filter({ hasText: '50' }).first().click()
    await expect(page).toHaveURL(/size=50/)

    // 翻到第 2 页 → URL 带 page=2
    const next = page.locator('.el-pagination .btn-next')
    if (await next.isEnabled()) {
      await next.click()
      await expect(page).toHaveURL(/page=2/)
    }

    // 切到「已归档」页签 → URL tab=archived
    await page.getByRole('button', { name: '已归档', exact: true }).click()
    await expect(page).toHaveURL(/tab=archived/)
    await expect(page.locator('.proj-table')).toBeVisible({ timeout: 15_000 })
  })

  test('统计页项目下拉可搜到默认候选之外的项目', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    // 造一个名字独特的项目，确保它不在默认前 20（默认按 updated_at 倒序，
    // 这里用关键字搜索验证服务端查询路径）。
    const key = `ST${letters(6)}`
    await createProject(page, token, key)

    await page.goto('/stats')
    await expect(page.getByRole('heading', { name: '统计报表' })).toBeVisible({ timeout: 15_000 })

    const select = page.getByRole('combobox', { name: '切换项目' })
    await select.click()
    await select.fill(key)
    const option = page.locator('.el-select-dropdown__item:visible').filter({ hasText: key }).first()
    await expect(option).toBeVisible({ timeout: 10_000 })
    await option.click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/stats`))
  })

  test('评论：倒序分页仍按时间正序展示，新评论立即可见', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `CM${letters(6)}`
    await createProject(page, token, key)
    const itemKey = await createItem(page, token, key, { type: 'TASK', title: '评论排序测试' })

    // 造 25 条评论，超过一页（20）
    for (let index = 1; index <= 25; index += 1) {
      const response = await page.request.post(`/api/v1/work-items/${itemKey}/comments`, {
        headers: headers(token),
        data: { body: `历史评论 ${index}` },
      })
      expect((await response.json()).code).toBe(0)
    }

    await page.goto(`/projects/${key}/items/${itemKey}`)
    const comments = page.locator('.comment')
    await expect(comments.first()).toBeVisible({ timeout: 15_000 })

    // 首屏应包含最新的 25（倒序第 1 页），可见区按时间正序：第 25 条在最后
    await expect(page.getByText('历史评论 25')).toBeVisible()
    await expect(page.getByText('已显示 20 / 25 条')).toBeVisible()
    // 「加载更早的评论」存在
    await expect(page.getByRole('button', { name: '加载更早的评论' })).toBeVisible()

    // 新评论发送后立即可见
    const composer = page.getByPlaceholder('写下你的想法… 支持 Markdown')
    await composer.fill('刚刚发布的新评论')
    await page.getByRole('button', { name: '发表评论' }).click()
    await expect(page.getByText('刚刚发布的新评论')).toBeVisible({ timeout: 10_000 })
    await expect(page.getByText('已显示 21 / 26 条')).toBeVisible({ timeout: 10_000 })
  })

  test('邀请成员：候选远程搜索，无需知道用户 ID', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `IV${letters(6)}`
    await createProject(page, token, key)

    // 候选会排除项目现有成员（创建者 admin 是 OWNER），因此先建一个非成员用户。
    const candidateName = `ivc${letters(6)}`.toLowerCase()
    const created = await page.request.post('/api/v1/users', {
      headers: headers(token),
      data: { username: candidateName, displayName: '候选用户', password: 'Candidate@123' },
    })
    expect((await created.json()).code).toBe(0)

    await page.goto(`/projects/${key}/settings`)
    await page.getByRole('tab', { name: '成员管理' }).click()
    await page.getByRole('button', { name: '邀请成员' }).click()

    const dialog = page.getByRole('dialog', { name: '邀请成员' })
    // Element Plus 的 el-select 把 placeholder 渲染在 span 上，不是 input 属性，
    // 因此按角色 combobox 定位。
    const selector = dialog.getByRole('combobox', { name: /用户/ })
    await expect(selector).toBeVisible()
    // 打开即加载默认候选（至少 admin 自己）
    await selector.click()
    await expect(page.locator('.el-select-dropdown__item:visible').first()).toBeVisible({
      timeout: 10_000,
    })
    // 搜索刚建的非成员用户
    await selector.fill(candidateName)
    await expect(
      page.locator('.el-select-dropdown__item:visible').filter({ hasText: candidateName }).first(),
    ).toBeVisible({ timeout: 10_000 })
  })

  test('模块/标签 facets：筛选项来自全项目而非当前页', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `FX${letters(6)}`
    await createProject(page, token, key)

    // 造 25 个不同模块的工作项：当前页（20 条）看不到「模块 25」
    for (let index = 1; index <= 25; index += 1) {
      await createItem(page, token, key, {
        type: 'TASK',
        title: `facets ${index}`,
        module: `模块 ${index}`,
        labels: [index <= 5 ? '前五个' : '其余'],
      })
    }

    await page.goto(`/projects/${key}/items`)
    await expect(page.locator('.el-table__row').first()).toBeVisible({ timeout: 15_000 })

    // 模块筛选项在「更多筛选」浮层里（P3 起折叠）；展开后应包含第 25 个模块（不在当前页）
    await page.locator('.filterbar__more').click()
    const panel = page.locator('.more-filters')
    await expect(panel).toBeVisible()
    const moduleSelect = panel.locator('.more-field').filter({ hasText: '模块' }).locator('.el-select')
    await moduleSelect.first().click()
    await expect(
      page.locator('.el-select-dropdown__item:visible').filter({ hasText: '模块 25' }).first(),
    ).toBeVisible({ timeout: 10_000 })
  })
})
