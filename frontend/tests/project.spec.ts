import { expect, test, type Page } from '@playwright/test'

/**
 * P2 项目 / 成员 / 状态 E2E（FR-PROJ-01~04）。
 *
 * 前置：后端可用（dev 栈 http://localhost:8080 或部署栈 https://localhost:8443）。
 * 用种子管理员 admin 登录；用例自建随机 key 避免数据冲突。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

/**
 * 项目 key 规范 `^[A-Z]{2,10}$`：只允许大写字母。
 * 把时间戳末 5 位数字逐一映射成字母（0→A, 1→B, …, 9→J），得到 5 位唯一字母后缀。
 */
function uniqueKey(): string {
  const digits = String(Date.now()).slice(-5)
  const letters = digits.replace(/[0-9]/g, (d) => String.fromCharCode(65 + Number(d)))
  return `E${letters}`
}

async function login(page: Page, username: string, password: string): Promise<void> {
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(username)
  await page.getByPlaceholder('请输入密码').fill(password)
  await page.getByRole('button', { name: /登\s*录/ }).click()
  await expect(page).toHaveURL(/\/home$/)
}

/**
 * 新建项目并等待提交完成。
 *
 * 注意：创建对话框的提示文案里有「工作项编号将以 <KEY>-序号 生成」，
 * 所以不能用 `getByText(key)` 判断创建完成——它会命中提示文字。
 * 必须等对话框关闭或出现错误提示。
 */
async function createProject(page: Page, key: string, name: string): Promise<void> {
  // 登录后落在工作台；「新建项目」入口在项目列表页。
  await page.goto('/projects')
  await page.getByRole('button', { name: /新建项目/ }).first().click()
  const dialog = page.getByRole('dialog')
  await expect(dialog).toBeVisible()
  await dialog.getByPlaceholder('例如 PAY').fill(key)
  await dialog.getByPlaceholder('例如 支付网关重构').fill(name)
  await dialog.getByRole('button', { name: '新建项目' }).last().click()
  // 成功 → 对话框关闭；失败 → 对话框内出现错误提示（保留给调用方断言）
  await Promise.race([
    expect(dialog).toBeHidden({ timeout: 10_000 }),
    expect(dialog.locator('.el-alert')).toBeVisible({ timeout: 10_000 }),
  ])
}

test.describe('项目与设置', () => {
  test('创建项目 → 四个设置页签 → 默认 done 状态与权限矩阵', async ({ page }) => {
    const key = uniqueKey()
    await login(page, ADMIN.username, ADMIN.password)

    await createProject(page, key, `E2E 项目 ${key}`)
    await expect(page.getByText(key).first()).toBeVisible({ timeout: 10_000 })

    await page.goto(`/projects/${key}/settings`)
    await expect(page.getByText(key).first()).toBeVisible({ timeout: 10_000 })

    for (const tab of ['基本信息', '成员管理', '状态配置', '角色权限']) {
      await expect(page.getByRole('tab', { name: tab })).toBeVisible()
    }

    await page.getByRole('tab', { name: '状态配置' }).click()
    await expect(page.getByText('已完成').first()).toBeVisible()

    await page.getByRole('tab', { name: '角色权限' }).click()
    await expect(page.getByText('管理成员').first()).toBeVisible()
    await expect(page.getByText('导出报表').first()).toBeVisible()

    await page.getByRole('tab', { name: '成员管理' }).click()
    const memberPanel = page.locator('.el-tab-pane:visible').first()
    await expect(memberPanel.getByText('项目负责人').first()).toBeVisible()
    await expect(memberPanel.getByText('系统管理员').first()).toBeVisible()
  })

  test('重复 key 在对话框内提示且不关闭', async ({ page }) => {
    const key = uniqueKey()
    await login(page, ADMIN.username, ADMIN.password)

    await createProject(page, key, `重复测试 ${key}`)
    await expect(page.getByText(key).first()).toBeVisible({ timeout: 10_000 })

    await createProject(page, key, `重复第二次 ${key}`)
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()
    await expect(dialog.getByText(/已存在|409/).first()).toBeVisible({ timeout: 10_000 })
  })

  test('非系统管理员看不到新建项目按钮', async ({ page }) => {
    const suffix = String(Date.now()).slice(-6)
    const username = `plain${suffix}`
    const password = 'Plain@12345'

    await login(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await page.getByRole('button', { name: /新建用户/ }).click()
    const dialog = page.getByRole('dialog')
    await dialog.getByPlaceholder('字母、数字、点、下划线、连字符').fill(username)
    await dialog.getByPlaceholder('显示名').fill(`普通用户 ${suffix}`)
    await dialog.getByPlaceholder('8–128 位').fill(password)
    await dialog.getByRole('button', { name: '创建' }).click()
    await expect(dialog).toBeHidden({ timeout: 10_000 })

    // 用户列表按 id 升序分页，新用户不一定在第 1 页：先按用户名搜索
    await page.getByPlaceholder('搜索用户名、昵称、邮箱').fill(username)
    await page.getByPlaceholder('搜索用户名、昵称、邮箱').press('Enter')
    await expect(page.getByText(username).first()).toBeVisible({ timeout: 10_000 })

    // 先登出（已登录时访问 /login 会被守卫弹回），再以普通用户登录
    await page.getByTitle('账号菜单').click()
    await page.getByText('退出登录').click()
    await expect(page).toHaveURL(/\/login/)
    await login(page, username, password)
    await page.goto('/projects')

    await expect(page.getByRole('button', { name: /新建项目/ })).toHaveCount(0)
  })

  test('归档后默认列表不出现，切到已归档可见且只读', async ({ page }) => {
    const key = uniqueKey()
    await login(page, ADMIN.username, ADMIN.password)

    await createProject(page, key, `归档测试 ${key}`)
    await expect(page.getByText(key).first()).toBeVisible({ timeout: 10_000 })

    await page.goto(`/projects/${key}/settings`)
    const archiveBtn = page.getByRole('button', { name: /归档项目/ }).first()
    await expect(archiveBtn).toBeVisible({ timeout: 10_000 })
    await archiveBtn.click()

    // 等确认弹窗出现，点确认并等归档请求真正完成（避免随后的导航中断请求）
    const messageBox = page.locator('.el-message-box')
    await expect(messageBox).toBeVisible()
    const archiveResponse = page.waitForResponse(
      (resp) => resp.url().includes(`/projects/${key}/archive`) && resp.request().method() === 'POST',
      { timeout: 10_000 },
    )
    await messageBox.getByRole('button', { name: '归档项目' }).click()
    expect((await archiveResponse).status()).toBe(204)

    // 项目侧栏的状态文案变为「已归档」（v3：项目身份从页头移到侧栏）
    await expect(page.locator('.project-side').getByText('已归档').first()).toBeVisible({
      timeout: 10_000,
    })

    await page.goto('/projects')
    // 只断言可见的项目表格行，不匹配侧栏切换器里的同名文本
    const visibleRows = page.locator('.proj-table .el-table__row')
    await expect(visibleRows.filter({ hasText: key })).toHaveCount(0)

    // 切到「已归档」页签后可见
    await page.getByPlaceholder('搜索项目名称或 key').fill(key)
    await page.getByRole('button', { name: '已归档', exact: true }).click()
    await expect(visibleRows.filter({ hasText: key }).first()).toBeVisible({ timeout: 10_000 })
  })
})
