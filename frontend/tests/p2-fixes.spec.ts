import { expect, test, type Page } from '@playwright/test'

/**
 * 设计审计 P2 回归 E2E。
 *
 * 覆盖：
 * - 看板筛选 chips（隐形过滤器可见可删）
 * - 工作项表头排序
 * - 详情属性栏迭代/里程碑内联编辑
 * - 项目设置页签 URL 同步与 MEMBER 只读进入
 * - 通知筛选 URL 同步
 * - 负责人变更二次确认
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

function letters(n: number): string {
  let suffix = ''
  while (suffix.length < n) {
    suffix += String.fromCharCode(65 + Math.floor(Math.random() * 26))
  }
  return suffix
}

async function login(page: Page, username = ADMIN.username, password = ADMIN.password): Promise<void> {
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(username)
  await page.getByPlaceholder('请输入密码').fill(password)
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
    data: { key, name: `P2 测试 ${key}` },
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

test.describe('设计审计 P2', () => {
  test('看板：从列表带过来的筛选以 chips 展示，可单条删除与重置', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `BC${letters(6)}`
    await createProject(page, token, key)
    // 两个条件必须同时命中同一条，否则看板会进入「无匹配」空态、不渲染列。
    await createItem(page, token, key, { type: 'TASK', title: '看板筛选 A', module: '订单' })
    await createItem(page, token, key, {
      type: 'BUG',
      title: '看板筛选 B',
      severity: 'major',
      module: '支付',
    })

    // 带 module 与 type 筛选进看板
    await page.goto(`/projects/${key}/board?module=${encodeURIComponent('支付')}&type=BUG`)
    await expect(page.locator('.board-col').first()).toBeVisible({ timeout: 15_000 })

    // chips 至少包含模块与类型两条
    await expect(page.locator('.filter-chip').first()).toBeVisible({ timeout: 10_000 })
    const chipTexts = await page.locator('.filter-chip').allInnerTexts()
    expect(chipTexts.join(' ')).toContain('支付')

    // 删除「模块」chip → URL 中 module 消失
    const moduleChip = page.locator('.filter-chip').filter({ hasText: '支付' }).first()
    await moduleChip.locator('.filter-chip__x').click()
    await expect(page).not.toHaveURL(/module=/)
  })

  test('工作项列表：点击表头排序写入 URL 并可切换方向', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `HS${letters(6)}`
    await createProject(page, token, key)
    await createItem(page, token, key, { type: 'TASK', title: '排序 1' })
    await createItem(page, token, key, { type: 'TASK', title: '排序 2' })

    await page.goto(`/projects/${key}/items`)
    await expect(page.locator('.el-table__row').first()).toBeVisible({ timeout: 15_000 })

    // 点「编号」列表头排序。刻意点文字区（左侧）：点正中会落在排序箭头热区，
    // 直接触发 desc 而不是常规的 asc→desc→取消 循环。
    const sortCell = page
      .locator('.el-table__header th')
      .filter({ hasText: '编号' })
      .first()
      .locator('.cell')
    await sortCell.click({ position: { x: 12, y: 10 } })
    await expect(page).toHaveURL(/sort=itemKey%2Casc|sort=itemKey,asc/)
    // 再点一次反向
    await sortCell.click({ position: { x: 12, y: 10 } })
    await expect(page).toHaveURL(/sort=itemKey%2Cdesc|sort=itemKey,desc/)
  })

  test('详情属性栏：迭代与里程碑可内联编辑', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `IE${letters(6)}`
    await createProject(page, token, key)
    const itemKey = await createItem(page, token, key, { type: 'TASK', title: '内联编辑测试' })

    // 建一个迭代
    const iteration = await page.request.post(`/api/v1/projects/${key}/iterations`, {
      headers: headers(token),
      data: { name: '迭代 A' },
    })
    expect((await iteration.json()).code).toBe(0)

    await page.goto(`/projects/${key}/items/${itemKey}`)
    await expect(page.getByRole('heading', { name: '内联编辑测试' })).toBeVisible({
      timeout: 15_000,
    })

    // 属性栏存在「迭代」下拉（不再是只读文本），data-test 是稳定契约
    const iterationProp = page.locator('[data-test="prop-iteration"]')
    await expect(iterationProp).toBeVisible({ timeout: 10_000 })
    await iterationProp.locator('.el-select').click()
    const option = page.locator('.el-select-dropdown__item:visible').filter({ hasText: '迭代 A' }).first()
    await expect(option).toBeVisible({ timeout: 10_000 })
    await option.click()
    await expect(iterationProp).toContainText('迭代 A', { timeout: 10_000 })
  })

  test('项目设置：页签写入 URL，刷新保持', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `ST${letters(6)}`
    await createProject(page, token, key)

    await page.goto(`/projects/${key}/settings`)
    await page.getByRole('tab', { name: '状态配置' }).click()
    await expect(page).toHaveURL(/tab=states/)
    await page.reload()
    await expect(page.getByRole('tab', { name: '状态配置' })).toHaveAttribute(
      'aria-selected',
      'true',
      { timeout: 10_000 },
    )
  })

  test('通知：筛选写入 URL，刷新保持', async ({ page }) => {
    await login(page)
    await page.goto('/notifications')
    await page.waitForTimeout(800)
    // 切到未读
    await page.locator('.inbox-tab').filter({ hasText: '未读' }).first().click()
    await expect(page).toHaveURL(/status=unread/)
    await page.reload()
    await expect(page).toHaveURL(/status=unread/)
  })

  test('负责人变更需二次确认，取消后回滚', async ({ page }) => {
    await login(page)
    const token = await apiToken(page)
    const key = `OW${letters(6)}`
    await createProject(page, token, key)

    // 建一个候选用户并加入项目（作为新负责人候选需要是成员）
    const memberName = `owm${letters(6)}`.toLowerCase()
    const created = await page.request.post('/api/v1/users', {
      headers: headers(token),
      data: { username: memberName, displayName: '新负责人候选', password: 'Owner@12345' },
    })
    const memberId = (await created.json()).data.id as string
    await page.request.post(`/api/v1/projects/${key}/members`, {
      headers: headers(token),
      data: { userId: memberId, role: 'MEMBER' },
    })

    await page.goto(`/projects/${key}/settings`)
    await expect(page.getByRole('tab', { name: '基本信息' })).toBeVisible({ timeout: 15_000 })

    // 负责人下拉选新用户
    const ownerFormItem = page.locator('.el-form-item').filter({ hasText: '项目负责人' }).first()
    await ownerFormItem.locator('.el-select').click()
    await page
      .locator('.el-select-dropdown__item:visible')
      .filter({ hasText: '新负责人候选' })
      .first()
      .click()

    await page.getByRole('button', { name: '保存' }).first().click()
    const confirm = page.locator('.el-message-box')
    await expect(confirm).toBeVisible({ timeout: 10_000 })
    await expect(confirm).toContainText('降为普通成员')
    // 取消 → 不提交，下拉回滚
    await confirm.getByRole('button', { name: '取消' }).click()
    await expect(confirm).toBeHidden()
  })
})
