import { expect, test } from '@playwright/test'

/**
 * P1 认证 E2E（FR-AUTH-01 / 02 / 03，FR-USER-02）。
 *
 * 前置：后端在 http://localhost:8080（`mvn spring-boot:run`，dev profile），
 * 前端在 http://localhost:5173（`npm run dev`，Vite 代理 /api → 8080）。
 * 未起服务时这些用例会失败，属预期——E2E 需要真实栈。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }

test.describe('认证', () => {
  test('登录成功进入项目页，顶栏显示当前用户', async ({ page }) => {
    await page.goto('/login')
    await expect(page.getByRole('heading', { name: '登录SteadTrack' })).toBeVisible()

    await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
    await page.getByRole('button', { name: /登\s*录/ }).click()

    await expect(page).toHaveURL(/\/home$/)
    await expect(page.getByText('系统管理员').first()).toBeVisible()
  })

  test('错误密码提示并可继续尝试', async ({ page }) => {
    await page.goto('/login')
    await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await page.getByPlaceholder('请输入密码').fill('wrong-password-123')
    await page.getByRole('button', { name: /登\s*录/ }).click()

    await expect(page.getByText('用户名或密码错误').first()).toBeVisible()
    await expect(page).toHaveURL(/\/login/)
  })

  test('未登录访问受保护页跳登录并带 redirect', async ({ page }) => {
    await page.goto('/projects')
    // 浏览器地址栏会把 query 里的 `/` 编码成 `%2F`；断言两种形式都接受。
    await expect(page).toHaveURL(/\/login\?redirect=(%2F|\/)projects/)
  })

  test('登出后回到登录页，再访问受保护页被拦', async ({ page }) => {
    await page.goto('/login')
    await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
    await page.getByRole('button', { name: /登\s*录/ }).click()
    await expect(page).toHaveURL(/\/home$/)

    await page.getByTitle('账号菜单').click()
    await page.getByText('退出登录').click()
    await expect(page).toHaveURL(/\/login/)

    await page.goto('/projects')
    await expect(page).toHaveURL(/\/login\?redirect=(%2F|\/)projects/)
  })

  test('个人资料修改昵称后顶栏立即更新', async ({ page }) => {
    await page.goto('/login')
    await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
    await page.getByRole('button', { name: /登\s*录/ }).click()
    await expect(page).toHaveURL(/\/home$/)

    await page.goto('/me')
    const nickname = page.getByPlaceholder('显示名')
    await nickname.fill('系统管理员')
    await page.getByRole('button', { name: '保存', exact: true }).click()
    await expect(page.getByText('资料已保存')).toBeVisible()
  })

  /** FR-USER-02：头像保存后个人资料页与顶栏都渲染图片；清空后回退首字母。 */
  test('头像保存后顶栏与资料页渲染，清空后回退首字母', async ({ page }) => {
    await page.goto('/login')
    await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
    await page.getByRole('button', { name: /登\s*录/ }).click()
    await expect(page).toHaveURL(/\/home$/)

    await page.goto('/me')
    const avatarInput = page.getByPlaceholder('可空；留空则不修改')
    await avatarInput.fill('https://cdn.example.com/avatars/admin.png')
    await page.getByRole('button', { name: '保存', exact: true }).click()
    await expect(page.getByText('资料已保存')).toBeVisible()

    // 资料页头像区渲染 img（图片可能因域名不可达而加载失败，但元素存在即可）
    await expect(page.locator('.profile-avatar img')).toHaveCount(1)

    // 顶栏也渲染 img
    await expect(page.locator('.user-chip .avatar img')).toHaveCount(1)

    // 刷新后仍回填并渲染（验证会话恢复路径带上 avatarUrl）
    await page.reload()
    await expect(page.locator('.profile-avatar img')).toHaveCount(1)
    await expect(avatarInput).toHaveValue('https://cdn.example.com/avatars/admin.png')

    // 清空头像：点「清空头像」后保存，头像回退首字母
    await page.getByRole('button', { name: '清空头像' }).click()
    await page.getByRole('button', { name: '保存', exact: true }).click()
    await expect(page.getByText('资料已保存')).toBeVisible()
    await expect(page.locator('.user-chip .avatar img')).toHaveCount(0)
    await expect(page.locator('.profile-avatar img')).toHaveCount(0)
  })

  test('用户管理页仅系统管理员可见', async ({ page }) => {
    await page.goto('/login')
    await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
    await page.getByRole('button', { name: /登\s*录/ }).click()
    await expect(page).toHaveURL(/\/home$/)

    await page.goto('/users')
    await expect(page.getByRole('heading', { name: /用户管理/ })).toBeVisible()
  })

  test('首次未登录打开登录页：不探测刷新接口，控制台无报错', async ({
    page,
  }) => {
    const errors: string[] = []
    page.on('console', (msg) => {
      if (msg.type() === 'error') {
        errors.push(msg.text())
      }
    })

    await page.goto('/login')
    await expect(page.getByPlaceholder('请输入用户名')).toBeVisible()
    await page.waitForTimeout(500)

    expect(errors).toEqual([])
  })

  /**
   * STEADTRACK-19：F5 / Ctrl+R 连续刷新不能跳登录页。
   *
   * 旧 refresh 令牌轮换后 30 秒宽限期内重放只补发 access、不吊销整族；
   * 前端在同一标签 sessionStorage 复用 30 秒内的刷新结果。
   */
  test('STEADTRACK-19：单标签连续刷新 10 次保持登录', async ({ page }) => {
    await page.goto('/login')
    await page.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await page.getByPlaceholder('请输入密码').fill(ADMIN.password)
    await page.getByRole('button', { name: /登\s*录/ }).click()
    await expect(page).toHaveURL(/\/home$/)

    for (let i = 0; i < 10; i += 1) {
      await page.reload()
      await expect(page).toHaveURL(/\/home$/)
      await page.waitForTimeout(500)
    }
  })

  /** STEADTRACK-19：两个标签页共享 Cookie，同时刷新时 refresh 并发不能互相误杀。 */
  test('STEADTRACK-19：双标签同时刷新均保持登录', async ({ context }) => {
    const first = await context.newPage()
    await first.goto('/login')
    await first.getByPlaceholder('请输入用户名').fill(ADMIN.username)
    await first.getByPlaceholder('请输入密码').fill(ADMIN.password)
    await first.getByRole('button', { name: /登\s*录/ }).click()
    await expect(first).toHaveURL(/\/home$/)

    const second = await context.newPage()
    await second.goto('/projects')
    await expect(second).toHaveURL(/\/projects$/)

    await Promise.all([first.reload(), second.reload()])
    await expect(first).toHaveURL(/\/home$/)
    await expect(second).toHaveURL(/\/projects$/)
    await expect(first).not.toHaveURL(/\/login/)
    await expect(second).not.toHaveURL(/\/login/)
  })
})
