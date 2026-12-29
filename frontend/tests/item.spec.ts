import { expect, test, type Page } from '@playwright/test'

/**
 * P3 工作项 E2E（FR-ITEM-01/02/03/04/07）。
 *
 * 前置：后端可用（dev 栈 http://localhost:8080）+ Vite dev（5173，代理 /api）。
 * 用种子管理员 admin 登录；用例自建随机 key 避免数据冲突。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

/** 项目 key 只允许大写字母：把时间戳末 5 位数字映射成字母。 */
function uniqueKey(): string {
  const digits = String(Date.now()).slice(-5)
  const letters = digits.replace(/[0-9]/g, (d) => String.fromCharCode(65 + Number(d)))
  return `I${letters}`
}

async function login(page: Page, username: string, password: string): Promise<void> {
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(username)
  await page.getByPlaceholder('请输入密码').fill(password)
  await page.getByRole('button', { name: /登\s*录/ }).click()
  await expect(page).toHaveURL(/\/home$/)
}

async function createProject(page: Page, key: string, name: string): Promise<void> {
  // 登录后落在工作台；「新建项目」入口在项目列表页。
  await page.goto('/projects')
  await page.getByRole('button', { name: /新建项目/ }).first().click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await dialog.getByPlaceholder('例如 PAY').fill(key)
  await dialog.getByPlaceholder('例如 支付网关重构').fill(name)
  await dialog.getByRole('button', { name: '新建项目' }).last().click()
  await expect(dialog).toBeHidden({ timeout: 10_000 })
}

async function apiLogin(page: Page): Promise<string> {
  const response = await page.request.post('/api/v1/auth/login', { data: ADMIN })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.accessToken as string
}

async function apiItem(
  page: Page,
  token: string,
  itemKey: string,
): Promise<{ version: string; title: string }> {
  const response = await page.request.get(`/api/v1/work-items/${itemKey}`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data
}

test.describe('工作项核心', () => {
  test('创建任务 → 列表 → 详情 → 编辑（版本 +1）', async ({ page }) => {
    const key = uniqueKey()
    await login(page, ADMIN.username, ADMIN.password)
    await createProject(page, key, `P3 任务项目 ${key}`)

    await page.goto(`/projects/${key}/items`)
    await expect(page.getByText('还没有工作项')).toBeVisible()

    await page.getByRole('button', { name: /新建工作项/ }).first().click()
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()
    await dialog.locator('.type-option').filter({ hasText: '任务' }).click()
    await dialog
      .getByPlaceholder('一句话说明要做什么，例如：支付回调幂等处理')
      .fill('E2E 任务标题')
    await dialog.getByRole('button', { name: '创建', exact: true }).click()

    // 创建成功后打开 peek，再从预览展开整页详情（首次懒加载 Vite 模块可能较慢）
    const peek = page.getByRole('dialog', { name: '工作项快速预览' })
    await expect(peek).toBeVisible({ timeout: 15_000 })
    await peek.getByRole('button', { name: '展开全页' }).click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/items/${key}-1$`), {
      timeout: 15_000,
    })
    await expect(page.getByRole('heading', { name: 'E2E 任务标题' })).toBeVisible()
    await expect(page.getByText('· 版本 v0')).toBeVisible()

    // 编辑标题，版本递增
    await page.getByRole('button', { name: /编辑/ }).first().click()
    const editDialog = page.getByRole('dialog')
    await expect(editDialog).toBeVisible()
    const titleInput = editDialog.getByPlaceholder(
      '一句话说明要做什么，例如：支付回调幂等处理',
    )
    await titleInput.fill('E2E 任务标题（已编辑）')
    await editDialog.getByRole('button', { name: '保存修改' }).click()
    await expect(page.getByRole('heading', { name: 'E2E 任务标题（已编辑）' })).toBeVisible()
    await expect(page.getByText('· 版本 v1')).toBeVisible()

    // 返回列表可见该行
    await page
      .getByRole('navigation', { name: '项目导航' })
      .getByRole('link', { name: '工作项' })
      .click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/items$`))
    await expect(page.getByText(`${key}-1`).first()).toBeVisible()
    await expect(page.getByText('E2E 任务标题（已编辑）').first()).toBeVisible()
  })

  test('Bug 字段校验、409 冲突提示、软删与恢复', async ({ page }) => {
    const key = uniqueKey()
    await login(page, ADMIN.username, ADMIN.password)
    await createProject(page, key, `P3 Bug 项目 ${key}`)
    await page.goto(`/projects/${key}/items`)

    // 新建 Bug：未选严重程度时前端拦截
    await page.getByRole('button', { name: /新建工作项/ }).first().click()
    const dialog = page.getByRole('dialog')
    await dialog.locator('.type-option').filter({ hasText: 'Bug' }).click()
    await dialog
      .getByPlaceholder('一句话说明要做什么，例如：支付回调幂等处理')
      .fill('E2E Bug 标题')
    await expect(dialog.getByText('BUG 专属字段')).toBeVisible()
    await dialog.getByRole('button', { name: '创建', exact: true }).click()
    await expect(dialog.getByText('Bug 必须选择严重程度')).toBeVisible()

    const severitySelect = dialog
      .locator('.el-form-item')
      .filter({ hasText: '严重程度' })
      .locator('.el-select')
    await severitySelect.click()
    await page
      .locator('.el-select-dropdown__item:visible')
      .filter({ hasText: '严重' })
      .first()
      .click()
    await dialog.getByRole('button', { name: '创建', exact: true }).click()

    const bugPeek = page.getByRole('dialog', { name: '工作项快速预览' })
    await expect(bugPeek).toBeVisible({ timeout: 15_000 })
    await bugPeek.getByRole('button', { name: '展开全页' }).click()
    await expect(page).toHaveURL(new RegExp(`/projects/${key}/items/${key}-1$`), {
      timeout: 15_000,
    })
    await expect(page.getByText('BUG 专属字段')).toBeVisible()
    await expect(page.getByText('严重').first()).toBeVisible()

    // 打开编辑弹窗后，用 API 抢先修改 → 提交旧版本触发 409
    const token = await apiLogin(page)
    const before = await apiItem(page, token, `${key}-1`)
    await page.getByRole('button', { name: /编辑/ }).first().click()
    const editDialog = page.getByRole('dialog')
    await expect(editDialog).toBeVisible()
    const patch = await page.request.patch(`/api/v1/work-items/${key}-1`, {
      headers: {
        Authorization: `Bearer ${token}`,
        'If-Match': `"${before.version}"`,
        'Content-Type': 'application/json',
      },
      data: { description: 'API 并发修改' },
    })
    expect(patch.status()).toBe(200)

    await editDialog.getByRole('button', { name: '保存修改' }).click()
    await expect(editDialog.getByText('该工作项已被他人修改')).toBeVisible()
    // 冲突后父级刷新最新版本；底部不再暴露 If-Match 等协议细节
    await expect(editDialog.locator('.dialog-footer__hint')).toContainText('保存时会校验版本')
    await expect(editDialog.locator('.dialog-footer__hint')).not.toContainText('If-Match')
    await editDialog.getByRole('button', { name: '保存修改' }).click()
    await expect(page.locator('.el-message').filter({ hasText: '已保存' })).toBeVisible()

    // 软删 → 恢复
    await page.getByRole('button', { name: '删除', exact: true }).click()
    const confirmBox = page.locator('.el-message-box')
    await expect(confirmBox).toBeVisible()
    await confirmBox.getByRole('button', { name: '删除', exact: true }).click()
    await expect(page.getByText('该工作项已被删除（软删）')).toBeVisible()

    await page.getByRole('button', { name: '恢复工作项' }).click()
    await expect(page.getByText('该工作项已被删除（软删）')).toBeHidden()
    await expect(page.locator('.el-message').filter({ hasText: '工作项已恢复' })).toBeVisible()

    // 恢复后列表可见
    await page
      .getByRole('navigation', { name: '项目导航' })
      .getByRole('link', { name: '工作项' })
      .click()
    await expect(page.getByText(`${key}-1`).first()).toBeVisible()
  })
})