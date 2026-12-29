import { expect, test, type Page } from '@playwright/test'

/**
 * 项目切换命令面板 E2E。
 *
 * 回归背景：侧栏下拉平铺项目，项目一多既撑高页面又无法搜索。
 * 现改为居中命令面板：服务端搜索 + 最近访问 + 键盘导航。
 *
 * 前置：后端 8080 + Vite dev 5173，或部署栈（E2E_BASE_URL）。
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

/**
 * 造项目。注意：`page.request` 与浏览器共享 Cookie，必须先完成 UI 登录，
 * 否则路由守卫会把 /login 直接重定向到 /projects。
 */
async function seedProjects(page: Page, count: number, prefix = 'SW'): Promise<string[]> {
  const loginResponse = await page.request.post('/api/v1/auth/login', { data: ADMIN })
  const token = (await loginResponse.json()).data.accessToken as string
  const keys: string[] = []
  for (let index = 0; index < count; index += 1) {
    const key = `${prefix}${letters(6)}`.slice(0, 10)
    const response = await page.request.post('/api/v1/projects', {
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      data: { key, name: `${prefix} 测试项目 ${index + 1}` },
    })
    expect((await response.json()).code).toBe(0)
    keys.push(key)
  }
  return keys
}

const palette = (page: Page) => page.locator('.proj-palette')
const searchInput = (page: Page) => page.locator('.proj-palette__input')
/** 全局页面没有项目侧栏，入口是顶栏搜索按钮（命令面板）。 */
const topbarSwitch = (page: Page) => page.getByRole('button', { name: /搜索工作项、项目或操作/ })

test.describe('项目切换面板', () => {
  test('顶栏项目切换按钮打开面板，服务端搜索能命中未预加载的项目', async ({ page }) => {
    await login(page)
    // 40 个项目远超任何本地预加载上限，命中说明搜索走的是服务端。
    const keys = await seedProjects(page, 40)
    const target = keys[keys.length - 1] ?? ''
    await page.goto('/projects')

    await topbarSwitch(page).click()
    await expect(palette(page)).toBeVisible()

    await searchInput(page).fill(target)
    const row = page.locator('.proj-palette__row').filter({ hasText: target }).first()
    await expect(row).toBeVisible({ timeout: 10_000 })
    await row.click()

    await expect(page).toHaveURL(new RegExp(`/projects/${target}/items`))
    await expect(palette(page)).toHaveCount(0)
  })

  test('Ctrl K 打开、Esc 关闭', async ({ page }) => {
    await login(page)
    await page.goto('/projects')
    // 等应用挂载完成（main.ts 在 router.isReady 后才 mount），否则 Ctrl K
    // 可能早于全局监听器注册。
    await expect(topbarSwitch(page)).toBeVisible()
    await page.keyboard.press('Control+k')
    await expect(palette(page)).toBeVisible()
    await expect(searchInput(page)).toBeFocused()
    await page.keyboard.press('Escape')
    await expect(palette(page)).toHaveCount(0)
  })

  test('顶栏搜索框同样打开面板', async ({ page }) => {
    await login(page)
    await page.goto('/projects')
    const topSearch = page.getByRole('button', { name: /搜索工作项、项目或操作/ })
    await expect(topSearch).toBeVisible()
    await topSearch.click()
    await expect(palette(page)).toBeVisible()
  })

  test('最近访问：切换后出现在列表并置顶', async ({ page }) => {
    await login(page)
    const [first, second] = await seedProjects(page, 2)
    await page.goto(`/projects/${first}/items`)

    await page.getByRole('button', { name: '切换项目', exact: true }).click()
    await searchInput(page).fill(second ?? '')
    const row = page.locator('.proj-palette__row').filter({ hasText: second ?? '' }).first()
    await expect(row).toBeVisible({ timeout: 10_000 })
    await row.click()
    await expect(page).toHaveURL(new RegExp(`/projects/${second}/items`))

    // 回到全局视图：此时没有「当前项目」，最近访问段才会显示刚访问的项目
    // （有当前项目时，同一个 key 会被「当前项目」段优先占用并去重）。
    await page.goto('/projects')
    await topbarSwitch(page).click()
    await expect(palette(page)).toContainText('最近访问')
    await expect(
      page.locator('.proj-palette__row').filter({ hasText: second ?? '' }).first(),
    ).toBeVisible()
  })

  test('当前项目固定显示且标记「当前」', async ({ page }) => {
    await login(page)
    const [key] = await seedProjects(page, 1)
    await page.goto(`/projects/${key}/items`)
    await expect(page.getByRole('button', { name: '切换项目', exact: true })).not.toContainText('全部项目')

    await page.getByRole('button', { name: '切换项目', exact: true }).click()
    const currentRow = page.locator('.proj-palette__row.is-current')
    await expect(currentRow).toHaveCount(1)
    await expect(currentRow).toContainText(key ?? '')
    await expect(page.locator('.proj-palette__group').first()).toHaveText('当前项目')
  })

  test('键盘：↓ 移动、Enter 打开', async ({ page }) => {
    await login(page)
    const [first, second] = await seedProjects(page, 2)
    await page.goto(`/projects/${first}/items`)
    await page.getByRole('button', { name: '切换项目', exact: true }).click()

    // 搜索把列表缩到「当前项目 + 目标项目」，↓ 落到第二行。
    await searchInput(page).fill(second ?? '')
    await expect(page.locator('.proj-palette__row')).toHaveCount(2, { timeout: 10_000 })
    await page.keyboard.press('ArrowDown')
    await expect(page.locator('.proj-palette__row.is-active')).toContainText(second ?? '')
    await page.keyboard.press('Enter')
    await expect(page).toHaveURL(new RegExp(`/projects/${second}/items`))
  })

  test('搜索无命中时显示空态', async ({ page }) => {
    await login(page)
    await page.goto('/projects')
    await topbarSwitch(page).click()
    await searchInput(page).fill('ZZZ-NO-SUCH-PROJECT')
    await expect(page.locator('.proj-palette__empty')).toContainText('没有匹配', {
      timeout: 10_000,
    })
  })

  test('点击遮罩关闭', async ({ page }) => {
    await login(page)
    await page.goto('/projects')
    await topbarSwitch(page).click()
    await expect(palette(page)).toBeVisible()
    await page.mouse.click(8, 8)
    await expect(palette(page)).toHaveCount(0)
  })
})
