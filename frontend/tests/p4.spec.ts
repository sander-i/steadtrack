import { expect, test, type Page } from '@playwright/test'

/**
 * P4 协作与双视图 E2E（FR-ITEM-05/06/08/09/10、FR-BOARD-01~03、FR-LIST-01）。
 *
 * 前置：后端 8080 + Vite dev 5173（代理 /api）。
 * 数据准备尽量走 API，UI 只验证交互本身。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

function uniqueKey(prefix: string): string {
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

function authHeaders(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function apiCreateProject(
  page: Page,
  token: string,
  key: string,
  name: string,
): Promise<void> {
  const response = await page.request.post('/api/v1/projects', {
    headers: authHeaders(token),
    data: { key, name },
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
}

async function apiCreateItem(
  page: Page,
  token: string,
  projectKey: string,
  data: Record<string, unknown>,
): Promise<string> {
  const response = await page.request.post(`/api/v1/projects/${projectKey}/work-items`, {
    headers: authHeaders(token),
    data,
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.itemKey as string
}

async function apiStates(
  page: Page,
  token: string,
  projectKey: string,
): Promise<Array<{ id: string; name: string; category: string }>> {
  const response = await page.request.get(`/api/v1/projects/${projectKey}/states`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data
}

test.describe('P4 协作与双视图', () => {
  test('组合筛选 URL 往返、排序与列配置持久化', async ({ page }) => {
    const key = uniqueKey('PQ')
    await login(page)
    const token = await apiLogin(page)
    // 偏好按用户持久化，跨测试运行保留；先清空列配置保证初始列可见。
    await page.request.put('/api/v1/me/preferences', {
      headers: authHeaders(token),
      data: { listColumns: { hidden: [] }, boardSettings: {} },
    })
    await apiCreateProject(page, token, key, `P4 筛选 ${key}`)
    await apiCreateItem(page, token, key, {
      type: 'BUG',
      title: '筛选 Bug',
      priority: 'P1',
      severity: 'major',
      dueDate: '2026-12-01',
      labels: ['筛选'],
    })
    await apiCreateItem(page, token, key, { type: 'TASK', title: '筛选 任务', priority: 'P2' })
    await apiCreateItem(page, token, key, {
      type: 'REQUIREMENT',
      title: '筛选 需求',
      priority: 'P3',
    })

    await page.goto(
      `/projects/${key}/items?type=BUG&priority=P1&overdue=true&sort=priority,asc&size=50`,
    )
    await expect(page.getByText('筛选 Bug').first()).toBeVisible()
    await expect(page.getByText('筛选 任务')).toHaveCount(0)
    await expect(page.getByText('筛选 需求')).toHaveCount(0)
    await expect(page).toHaveURL(/type=BUG/)
    await expect(page).toHaveURL(/overdue=true/)

    // 移除一个筛选条件后 URL 立即更新（P3 起不再显示「已同步至地址栏」提示）
    await page.getByRole('button', { name: '移除 逾期' }).click()
    await expect(page).not.toHaveURL(/overdue=true/)

    await page.reload()
    await expect(page.getByText('筛选 Bug').first()).toBeVisible()
    await expect(page.getByText('筛选 任务')).toHaveCount(0)

    // 列配置：隐藏「更新时间」并刷新后保持
    await page.getByRole('button', { name: /列配置/ }).click()
    const columnPanel = page.locator('.col-config:visible')
    await expect(columnPanel.getByText('更新时间').first()).toBeVisible()
    const saved = page.waitForResponse(
      (response) =>
        response.url().includes('/api/v1/me/preferences') &&
        response.request().method() === 'PUT',
    )
    await columnPanel.getByText('更新时间', { exact: true }).click()
    await saved
    await page.keyboard.press('Escape')
    await expect(page.locator('.el-table__header').getByText('更新时间')).toHaveCount(0)
    await page.reload()
    await expect(page.locator('.el-table__header').getByText('更新时间')).toHaveCount(0)

    // 重置筛选
    await page.getByRole('button', { name: '重置' }).click()
    await expect(page.getByText('筛选 任务').first()).toBeVisible()
    await expect(page).not.toHaveURL(/type=BUG/)
  })

  test('批量操作部分失败返回明细', async ({ page }) => {
    const key = uniqueKey('PQ')
    await login(page)
    const token = await apiLogin(page)
    await apiCreateProject(page, token, key, `P4 批量 ${key}`)
    const first = await apiCreateItem(page, token, key, { type: 'TASK', title: '批量 A' })
    const second = await apiCreateItem(page, token, key, { type: 'TASK', title: '批量 B' })
    const third = await apiCreateItem(page, token, key, { type: 'TASK', title: '批量 C' })

    await page.goto(`/projects/${key}/items?size=50`)
    await expect(page.getByText('批量 A').first()).toBeVisible()

    // 全选，然后通过 API 删除其中一项，制造部分失败
    await page.locator('.el-table__header .el-checkbox').click()
    await expect(page.locator('.batch-bar')).toContainText('已选择')
    await expect(page.locator('.batch-bar')).toContainText('3')
    const deleteResponse = await page.request.delete(`/api/v1/work-items/${third}`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    expect(deleteResponse.status()).toBe(204)

    await page.getByRole('button', { name: '改优先级' }).click()
    const dialog = page.getByRole('dialog', { name: /批量修改优先级/ })
    await expect(dialog).toBeVisible()
    await dialog.locator('.el-form-item').filter({ hasText: '目标优先级' }).locator('.el-select').click()
    await page.locator('.el-select-dropdown__item:visible').filter({ hasText: 'P0' }).first().click()
    await dialog.getByRole('button', { name: '确认执行' }).click()

    const resultDialog = page.getByRole('dialog', { name: '批量操作结果' })
    await expect(resultDialog).toBeVisible()
    await expect(resultDialog).toContainText('成功')
    await expect(resultDialog).toContainText('失败')
    await expect(resultDialog).toContainText(third)
    await expect(resultDialog).toContainText('工作项已删除')

    // 成功项确实是 P0
    const after = await page.request.get(`/api/v1/work-items/${first}`, {
      headers: { Authorization: `Bearer ${token}` },
    })
    expect((await after.json()).data.priority).toBe('P0')
    expect(second).toBeTruthy()
  })

  test('看板拖拽成功；第二窗口旧版本拖拽 409 回弹', async ({ page, context }) => {
    const key = uniqueKey('PQ')
    await login(page)
    const token = await apiLogin(page)
    await apiCreateProject(page, token, key, `P4 看板 ${key}`)
    const itemKey = await apiCreateItem(page, token, key, {
      type: 'TASK',
      title: '看板拖拽项',
      priority: 'P2',
    })
    const states = await apiStates(page, token, key)
    const todo = states.find((state) => state.category === 'todo')
    const doing = states.find((state) => state.category === 'doing')
    const done = states.find((state) => state.category === 'done')
    expect(todo).toBeTruthy()
    expect(doing).toBeTruthy()
    expect(done).toBeTruthy()

    const boardUrl = `/projects/${key}/board`
    await page.goto(boardUrl)
    const card = page.locator(`.bcard[data-item-key="${itemKey}"]`)
    await expect(card).toBeVisible()

    // 窗口 B 先加载旧版本看板
    const pageB = await context.newPage()
    await pageB.goto(boardUrl)
    const cardB = pageB.locator(`.bcard[data-item-key="${itemKey}"]`)
    await expect(cardB).toBeVisible()

    // 窗口 A 拖到「进行中」→ 成功
    const targetA = page.locator(`.board-col[data-state-id="${doing!.id}"] .board-col__body`)
    await card.dragTo(targetA)
    await expect(page.locator('.el-message').filter({ hasText: '已移至' })).toBeVisible({
      timeout: 10_000,
    })
    await expect(
      page.locator(`.board-col[data-state-id="${doing!.id}"] .bcard[data-item-key="${itemKey}"]`),
    ).toBeVisible()

    // 窗口 B 用旧 version 拖到「已完成」→ 409，卡片回弹到待办
    const targetB = pageB.locator(`.board-col[data-state-id="${done!.id}"] .board-col__body`)
    await cardB.dragTo(targetB)
    await expect(pageB.getByText('状态未变更：数据已被他人修改')).toBeVisible({
      timeout: 10_000,
    })
    // 本次拖拽未生效：目标「已完成」列不应出现该卡片
    await expect(
      pageB.locator(`.board-col[data-state-id="${done!.id}"] .bcard[data-item-key="${itemKey}"]`),
    ).toHaveCount(0)
    // 刷新后卡片应显示服务端最新状态（进行中）
    await pageB
      .getByRole('dialog', { name: '状态未变更：数据已被他人修改' })
      .getByRole('button', { name: '刷新看板' })
      .click()
    await expect(
      pageB.locator(`.board-col[data-state-id="${doing!.id}"] .bcard[data-item-key="${itemKey}"]`),
    ).toBeVisible({ timeout: 10_000 })
    await pageB.close()
  })

  test('父子项进度、评论 Markdown、编辑与软删占位', async ({ page }) => {
    const key = uniqueKey('PQ')
    await login(page)
    const token = await apiLogin(page)
    await apiCreateProject(page, token, key, `P4 协作 ${key}`)
    const parentKey = await apiCreateItem(page, token, key, {
      type: 'REQUIREMENT',
      title: '父需求',
      priority: 'P1',
    })
    const childKey = await apiCreateItem(page, token, key, {
      type: 'TASK',
      title: '子任务',
      priority: 'P2',
    })

    await page.goto(`/projects/${key}/items/${parentKey}`)
    await expect(page.getByRole('heading', { name: '父需求' })).toBeVisible()

    // 添加子项
    await page.getByRole('button', { name: '添加子项' }).click()
    const addDialog = page.getByRole('dialog', { name: '添加子项' })
    await expect(addDialog).toBeVisible()
    await addDialog.getByPlaceholder('按编号或标题搜索项目内工作项…').fill(childKey)
    await addDialog.locator('.candidate-item').filter({ hasText: childKey }).click()
    await expect(addDialog).toBeHidden({ timeout: 10_000 })
    await expect(page.getByText(childKey).first()).toBeVisible()
    await expect(page.getByText('0 / 1')).toBeVisible()

    // 评论：Markdown 渲染、编辑、删除占位
    const composer = page.getByPlaceholder('写下你的想法… 支持 Markdown')
    await composer.fill('这是 **加粗** 评论')
    await page.getByRole('button', { name: '发表评论' }).click()
    await expect(page.locator('.comment__content strong').filter({ hasText: '加粗' })).toBeVisible()

    const comment = page.locator('.comment').filter({ hasText: '加粗' }).first()
    await comment.getByRole('button', { name: '编辑', exact: true }).click()
    const editBox = page.locator('.comment-edit textarea')
    await editBox.fill('编辑后的评论')
    await page.locator('.comment-edit').getByRole('button', { name: '保存' }).click()
    await expect(page.getByText('已编辑').first()).toBeVisible()
    await expect(page.getByText('编辑后的评论')).toBeVisible()

    const editedComment = page.locator('.comment').filter({ hasText: '编辑后的评论' }).first()
    await editedComment.getByRole('button', { name: '删除', exact: true }).click()
    const confirm = page.locator('.el-message-box')
    await expect(confirm).toBeVisible()
    await confirm.getByRole('button', { name: '删除', exact: true }).click()
    await expect(page.getByText('该评论已被作者删除（软删，内容不展示）')).toBeVisible()
  })

  test('看板状态筛选只显示选中列，并与列表 URL 互通', async ({ page }) => {
    const key = uniqueKey('PQ')
    await login(page)
    const token = await apiLogin(page)
    await apiCreateProject(page, token, key, `P4 看板筛选 ${key}`)
    const todoItem = await apiCreateItem(page, token, key, {
      type: 'TASK',
      title: '状态筛选-待办',
    })
    const doingItem = await apiCreateItem(page, token, key, {
      type: 'TASK',
      title: '状态筛选-进行中',
    })
    const states = await apiStates(page, token, key)
    const doing = states.find((state) => state.category === 'doing')!
    const moved = await page.request.patch(`/api/v1/work-items/${doingItem}`, {
      headers: {
        Authorization: `Bearer ${token}`,
        'If-Match': '"0"',
        'Content-Type': 'application/json',
      },
      data: { stateId: doing.id },
    })
    expect(moved.status()).toBe(200)

    await page.goto(`/projects/${key}/board?state=${doing.id}`)
    await expect(page.locator('.board-col')).toHaveCount(1)
    await expect(page.locator(`.board-col[data-state-id="${doing.id}"]`)).toBeVisible()
    await expect(page.locator(`.bcard[data-item-key="${doingItem}"]`)).toBeVisible()
    await expect(page.locator(`.bcard[data-item-key="${todoItem}"]`)).toHaveCount(0)
    await expect(page.locator('.filter-chips').getByText(doing.name).first()).toBeVisible()

    // 切回列表时保留 state 筛选
    await page.locator('.view-switch').getByRole('link', { name: '列表' }).click()
    await expect(page).toHaveURL(new RegExp(`state=${doing.id}`))
    await expect(page.getByText('状态筛选-进行中').first()).toBeVisible()
    await expect(page.getByText('状态筛选-待办')).toHaveCount(0)
  })
})