// SPDX-License-Identifier: MIT
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { requestMock } = vi.hoisted(() => ({ requestMock: vi.fn() }))

vi.mock('@/api/client', () => ({
  request: requestMock,
}))

import { fetchPreferences, updatePreferences } from './preferences'

describe('用户偏好 API', () => {
  beforeEach(() => {
    requestMock.mockReset()
    requestMock.mockResolvedValue({ data: {} })
  })

  it('GET /me/preferences', async () => {
    await fetchPreferences()
    expect(requestMock).toHaveBeenCalledWith({
      url: '/me/preferences',
      method: 'GET',
    })
  })

  it('PUT /me/preferences 只携带传入键（整体覆盖语义）', async () => {
    await updatePreferences({ listColumns: { hidden: ['type'] } })
    expect(requestMock).toHaveBeenCalledWith({
      url: '/me/preferences',
      method: 'PUT',
      data: { listColumns: { hidden: ['type'] } },
    })
  })
})