import { expect, test, type Page } from '@playwright/test'

/**
 * M3 站内通知 + @提醒 E2E（设计 §6.4）。
 *
 * 前置：后端 + 前端栈（部署栈 https://localhost:8443 或 dev 栈）。
 * 多用户场景：管理员建 2 个普通用户并邀请进项目，用各自 token 断言收件人。
 * 通知生成为 AFTER_COMMIT 同步执行，HTTP 返回时已落库。
 */
const ADMIN = { username: 'admin', password: 'Admin@12345' }
const MEMBER_PASSWORD = 'Secret@12345'

function randomLetters(n: number): string {
  let s = ''
  while (s.length < n) {
    s += String.fromCharCode(65 + Math.floor(Math.random() * 26))
  }
  return s
}

function newProjectKey(): string {
  return `N${randomLetters(7)}`.slice(0, 10)
}

function newUsername(prefix: string): string {
  return `${prefix}${randomLetters(6)}`.toLowerCase().slice(0, 20)
}

function authHeaders(token: string): Record<string, string> {
  return { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
}

async function apiLogin(
  page: Page,
  user: { username: string; password: string },
): Promise<string> {
  const response = await page.request.post('/api/v1/auth/login', { data: user })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.accessToken as string
}

async function createUser(
  page: Page,
  adminToken: string,
  name: string,
): Promise<string> {
  const response = await page.request.post('/api/v1/users', {
    headers: authHeaders(adminToken),
    data: {
      username: name,
      displayName: `通知测试 ${name}`,
      password: MEMBER_PASSWORD,
      systemAdmin: false,
    },
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return String(payload.data.id)
}

async function inviteMember(
  page: Page,
  adminToken: string,
  key: string,
  userId: string,
): Promise<void> {
  const response = await page.request.post(`/api/v1/projects/${key}/members`, {
    headers: authHeaders(adminToken),
    data: { userId, role: 'MEMBER' },
  })
  expect((await response.json()).code).toBe(0)
}

async function createProject(
  page: Page,
  adminToken: string,
  key: string,
): Promise<void> {
  const response = await page.request.post('/api/v1/projects', {
    headers: authHeaders(adminToken),
    data: { key, name: `M3 通知 ${key}` },
  })
  expect((await response.json()).code).toBe(0)
}

async function createItem(
  page: Page,
  token: string,
  key: string,
  data: Record<string, unknown>,
): Promise<string> {
  const response = await page.request.post(`/api/v1/projects/${key}/work-items`, {
    headers: authHeaders(token),
    data,
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.itemKey as string
}

async function itemVersion(page: Page, token: string, itemKey: string): Promise<number> {
  const response = await page.request.get(`/api/v1/work-items/${itemKey}`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.version as number
}

async function listNotifications(
  page: Page,
  token: string,
  params = '',
): Promise<Array<{ id: string; type: string; title: string; itemKey?: string | null; read: boolean }>> {
  const response = await page.request.get(`/api/v1/notifications${params}`, {
    headers: { Authorization: `Bearer ${token}` },
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.list
}

async function unreadCount(page: Page, token: string): Promise<number> {
  const response = await page.request.get('/api/v1/notifications/unread-count', {
    headers: { Authorization: `Bearer ${token}` },
  })
  const payload = await response.json()
  expect(payload.code).toBe(0)
  return payload.data.unread as number
}

/** 管理员建项目 + 两个成员 A/B，返回上下文。 */
async function seed(page: Page): Promise<{
  key: string
  adminToken: string
  tokenA: string
  tokenB: string
  userA: { username: string; password: string }
  userB: { username: string; password: string }
}> {
  const adminToken = await apiLogin(page, ADMIN)
  const key = newProjectKey()
  await createProject(page, adminToken, key)

  const userA = { username: newUsername('nta'), password: MEMBER_PASSWORD }
  const userB = { username: newUsername('ntb'), password: MEMBER_PASSWORD }
  const idA = await createUser(page, adminToken, userA.username)
  const idB = await createUser(page, adminToken, userB.username)
  await inviteMember(page, adminToken, key, idA)
  await inviteMember(page, adminToken, key, idB)

  const tokenA = await apiLogin(page, userA)
  const tokenB = await apiLogin(page, userB)
  return { key, adminToken, tokenA, tokenB, userA, userB }
}

async function uiLogin(
  page: Page,
  user: { username: string; password: string },
): Promise<void> {
  await page.goto('/login')
  await page.getByPlaceholder('请输入用户名').fill(user.username)
  await page.getByPlaceholder('请输入密码').fill(user.password)
  await page.getByRole('button', { name: /登\s*录/ }).click()
  await expect(page).toHaveURL(/\/home$/)
}

test.describe('M3 站内通知与 @提醒', () => {
  // 通知偏好按用户持久化，跨用例共享同一批用户会互相影响；每个用例建独立用户。
  test('指派工作项：被指派人收到通知，操作人不收', async ({ page }) => {
    const { key, tokenA, tokenB } = await seed(page)

    // A 创建任务，然后通过 API 指派给 B
    const itemKey = await createItem(page, tokenA, key, { type: 'TASK', title: '指派通知用例' })
    const version = await itemVersion(page, tokenA, itemKey)

    const members = await page.request.get(`/api/v1/projects/${key}/members`, {
      headers: authHeaders(tokenA),
    })
    const memberList = (await members.json()).data as Array<{ userId: string; username: string }>
    const userBId = memberList.find((m) => m.username.startsWith('ntb'))!.userId

    const patched = await page.request.patch(`/api/v1/work-items/${itemKey}`, {
      headers: { ...authHeaders(tokenA), 'If-Match': `"${version}"` },
      data: { assigneeId: userBId },
    })
    expect(patched.status()).toBe(200)

    const listB = await listNotifications(page, tokenB)
    const assigned = listB.filter((n) => n.type === 'ASSIGNED')
    expect(assigned.length).toBe(1)
    expect(assigned[0].itemKey).toBe(itemKey)

    // 操作人 A 自己不收
    const listA = await listNotifications(page, tokenA)
    expect(listA.filter((n) => n.type === 'ASSIGNED').length).toBe(0)
  })

  test('@提醒：被提及者收到 MENTIONED，评论作者不收', async ({ page }) => {
    const { key, tokenA, tokenB, userB } = await seed(page)
    const itemKey = await createItem(page, tokenA, key, { type: 'TASK', title: '@提醒用例' })

    // A 评论并 @B（用登录名）
    const commented = await page.request.post(`/api/v1/work-items/${itemKey}/comments`, {
      headers: authHeaders(tokenA),
      data: { body: `请确认 @${userB.username} 这个接口` },
    })
    expect((await commented.json()).code).toBe(0)

    const listB = await listNotifications(page, tokenB)
    const mentioned = listB.filter((n) => n.type === 'MENTIONED')
    expect(mentioned.length).toBe(1)
    // @ 不重复产生 COMMENTED
    expect(listB.filter((n) => n.type === 'COMMENTED').length).toBe(0)

    // A 自己不收
    const listA = await listNotifications(page, tokenA)
    expect(listA.filter((n) => n.type === 'MENTIONED').length).toBe(0)
  })

  test('未读数、标记已读、全部已读', async ({ page }) => {
    const { key, tokenA, tokenB } = await seed(page)
    const itemKey = await createItem(page, tokenA, key, { type: 'TASK', title: '已读用例' })
    const version = await itemVersion(page, tokenA, itemKey)
    const members = await page.request.get(`/api/v1/projects/${key}/members`, {
      headers: authHeaders(tokenA),
    })
    const memberList = (await members.json()).data as Array<{ userId: string; username: string }>
    const userBId = memberList.find((m) => m.username.startsWith('ntb'))!.userId

    await page.request.patch(`/api/v1/work-items/${itemKey}`, {
      headers: { ...authHeaders(tokenA), 'If-Match': `"${version}"` },
      data: { assigneeId: userBId },
    })

    expect(await unreadCount(page, tokenB)).toBe(1)

    const listB = await listNotifications(page, tokenB)
    const target = listB[0]

    // 单条已读幂等
    for (let i = 0; i < 2; i += 1) {
      const read = await page.request.post(`/api/v1/notifications/${target.id}/read`, {
        headers: authHeaders(tokenB),
      })
      expect(read.status()).toBe(200)
      expect((await read.json()).data.read).toBe(true)
    }
    expect(await unreadCount(page, tokenB)).toBe(0)

    // 再产生一条，然后全部已读
    const itemKey2 = await createItem(page, tokenA, key, { type: 'TASK', title: '已读用例2' })
    const v2 = await itemVersion(page, tokenA, itemKey2)
    await page.request.patch(`/api/v1/work-items/${itemKey2}`, {
      headers: { ...authHeaders(tokenA), 'If-Match': `"${v2}"` },
      data: { assigneeId: userBId },
    })
    expect(await unreadCount(page, tokenB)).toBe(1)

    const all = await page.request.post('/api/v1/notifications/read-all', {
      headers: authHeaders(tokenB),
    })
    expect((await all.json()).data.updated).toBeGreaterThanOrEqual(1)
    expect(await unreadCount(page, tokenB)).toBe(0)
  })

  test('非本人通知返回 403，不存在返回 404', async ({ page }) => {
    const { key, tokenA, tokenB } = await seed(page)
    const itemKey = await createItem(page, tokenA, key, { type: 'TASK', title: '权限用例' })
    const version = await itemVersion(page, tokenA, itemKey)
    const members = await page.request.get(`/api/v1/projects/${key}/members`, {
      headers: authHeaders(tokenA),
    })
    const memberList = (await members.json()).data as Array<{ userId: string; username: string }>
    const userBId = memberList.find((m) => m.username.startsWith('ntb'))!.userId
    await page.request.patch(`/api/v1/work-items/${itemKey}`, {
      headers: { ...authHeaders(tokenA), 'If-Match': `"${version}"` },
      data: { assigneeId: userBId },
    })

    const listB = await listNotifications(page, tokenB)
    const target = listB[0]

    // A 操作 B 的通知 → 403 / 6002
    const forbidden = await page.request.post(`/api/v1/notifications/${target.id}/read`, {
      headers: authHeaders(tokenA),
    })
    expect(forbidden.status()).toBe(403)
    expect((await forbidden.json()).code).toBe(6002)

    // 不存在的通知 → 404 / 6001
    const missing = await page.request.post('/api/v1/notifications/999999999/read', {
      headers: authHeaders(tokenB),
    })
    expect(missing.status()).toBe(404)
    expect((await missing.json()).code).toBe(6001)
  })

  test('关闭「被指派」偏好后不再收到通知', async ({ page }) => {
    const { key, tokenA, tokenB } = await seed(page)

    // B 关闭 ASSIGNED 偏好（只提交 extra）
    const saved = await page.request.put('/api/v1/me/preferences', {
      headers: authHeaders(tokenB),
      data: { extra: { notifications: { ASSIGNED: false } } },
    })
    expect((await saved.json()).code).toBe(0)

    const itemKey = await createItem(page, tokenA, key, { type: 'TASK', title: '偏好关闭用例' })
    const version = await itemVersion(page, tokenA, itemKey)
    const members = await page.request.get(`/api/v1/projects/${key}/members`, {
      headers: authHeaders(tokenA),
    })
    const memberList = (await members.json()).data as Array<{ userId: string; username: string }>
    const userBId = memberList.find((m) => m.username.startsWith('ntb'))!.userId
    await page.request.patch(`/api/v1/work-items/${itemKey}`, {
      headers: { ...authHeaders(tokenA), 'If-Match': `"${version}"` },
      data: { assigneeId: userBId },
    })

    const listB = await listNotifications(page, tokenB)
    expect(listB.filter((n) => n.type === 'ASSIGNED').length).toBe(0)
  })

  test('批量指派合并为一条汇总通知', async ({ page }) => {
    const { key, adminToken, tokenA, tokenB } = await seed(page)
    const itemKeys: string[] = []
    for (let i = 0; i < 3; i += 1) {
      itemKeys.push(await createItem(page, tokenA, key, { type: 'TASK', title: `批量通知 ${i}` }))
    }
    const members = await page.request.get(`/api/v1/projects/${key}/members`, {
      headers: authHeaders(tokenA),
    })
    const memberList = (await members.json()).data as Array<{ userId: string; username: string }>
    const userBId = memberList.find((m) => m.username.startsWith('ntb'))!.userId

    // 批量要求 EDIT_ANY：MEMBER 无此权限，必须用管理员执行（错误码 3011）。
    const batched = await page.request.post('/api/v1/work-items/batch', {
      headers: authHeaders(adminToken),
      data: { projectKey: key, itemKeys, changes: { assigneeId: userBId } },
    })
    expect((await batched.json()).code).toBe(0)

    const listB = await listNotifications(page, tokenB)
    const assigned = listB.filter((n) => n.type === 'ASSIGNED')
    expect(assigned.length).toBe(1)
    expect(assigned[0].title).toContain('3 个工作项')
  })

  test('UI：铃铛未读数、列表页、全部已读', async ({ page, context }) => {
    const { key, tokenA, userB } = await seed(page)
    const itemKey = await createItem(page, tokenA, key, { type: 'TASK', title: 'UI 通知用例' })
    const version = await itemVersion(page, tokenA, itemKey)
    const members = await page.request.get(`/api/v1/projects/${key}/members`, {
      headers: authHeaders(tokenA),
    })
    const memberList = (await members.json()).data as Array<{ userId: string; username: string }>
    const userBId = memberList.find((m) => m.username.startsWith('ntb'))!.userId
    await page.request.patch(`/api/v1/work-items/${itemKey}`, {
      headers: { ...authHeaders(tokenA), 'If-Match': `"${version}"` },
      data: { assigneeId: userBId },
    })

    // seed() 用 page.request 多次登录会轮换 refresh cookie，触发复用检测吊销 token family；
    // UI 用例需要干净的会话，先清空浏览器 cookie 再走 UI 登录。
    await context.clearCookies()
    await uiLogin(page, userB)
    const badge = page.locator('.bell-btn .notification-badge')
    await expect(badge).toHaveText('1')

    // 进入收件箱：用 SPA 内导航（图标栏链接），避免整页重载丢失内存中的 access token。
    await page.locator('.rail').getByRole('link', { name: '收件箱', exact: true }).click()
    await expect(page).toHaveURL(/\/inbox$/)
    await expect(page.getByRole('heading', { name: '收件箱' }).first()).toBeVisible()
    // 通知标题为「<操作人> 将 <itemKey> 指派给你」，用 itemKey 断言。
    await expect(page.getByText(itemKey, { exact: false }).first()).toBeVisible()

    // 全部已读
    await page.getByRole('button', { name: /全部已读/ }).click()
    await expect(badge).toHaveCount(0)
  })
})
