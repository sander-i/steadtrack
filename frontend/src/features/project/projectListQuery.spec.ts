// SPDX-License-Identifier: MIT
import { describe, expect, it } from 'vitest'
import {
  DEFAULT_PROJECT_LIST_FILTER,
  parseProjectListQuery,
  serializeProjectListQuery,
} from './projectListQuery'

describe('parseProjectListQuery', () => {
  it('空 query 回退默认值', () => {
    expect(parseProjectListQuery({})).toEqual({
      status: 'ACTIVE',
      page: 1,
      size: 10,
    })
  })

  it('status 大小写不敏感并接受 ALL', () => {
    expect(parseProjectListQuery({ status: 'all' }).status).toBe('ALL')
    expect(parseProjectListQuery({ status: 'Archived' }).status).toBe('ARCHIVED')
    expect(parseProjectListQuery({ status: 'ACTIVE' }).status).toBe('ACTIVE')
  })

  it('非法 status 回退 ACTIVE', () => {
    expect(parseProjectListQuery({ status: 'DELETED' }).status).toBe('ACTIVE')
    expect(parseProjectListQuery({ status: ' ' }).status).toBe('ACTIVE')
    expect(parseProjectListQuery({ status: ['ALL', 'ARCHIVED'] }).status).toBe('ALL')
  })

  it('keyword 去空白；空关键字视为未筛选', () => {
    expect(parseProjectListQuery({ keyword: '  支付  ' }).keyword).toBe('支付')
    expect(parseProjectListQuery({ keyword: '   ' }).keyword).toBeUndefined()
  })

  it('page 只接受正整数', () => {
    expect(parseProjectListQuery({ page: '3' }).page).toBe(3)
    expect(parseProjectListQuery({ page: '0' }).page).toBe(1)
    expect(parseProjectListQuery({ page: '-2' }).page).toBe(1)
    expect(parseProjectListQuery({ page: '1.5' }).page).toBe(1)
    expect(parseProjectListQuery({ page: 'abc' }).page).toBe(1)
  })

  it('size 只接受 10 / 20 / 50 / 100', () => {
    expect(parseProjectListQuery({ size: '20' }).size).toBe(20)
    expect(parseProjectListQuery({ size: '50' }).size).toBe(50)
    expect(parseProjectListQuery({ size: '100' }).size).toBe(100)
    expect(parseProjectListQuery({ size: '25' }).size).toBe(10)
    expect(parseProjectListQuery({ size: '0' }).size).toBe(10)
  })
})

describe('serializeProjectListQuery', () => {
  it('默认值不写入 URL', () => {
    expect(serializeProjectListQuery({ ...DEFAULT_PROJECT_LIST_FILTER })).toEqual({})
    expect(serializeProjectListQuery({ status: 'ACTIVE', page: 1, size: 10 })).toEqual({})
  })

  it('非默认值全部写入并去掉关键字空白', () => {
    expect(
      serializeProjectListQuery({
        status: 'ALL',
        keyword: '  网关  ',
        page: 2,
        size: 50,
      }),
    ).toEqual({
      status: 'ALL',
      keyword: '网关',
      page: '2',
      size: '50',
    })
  })

  it('空关键字不写入 URL', () => {
    expect(
      serializeProjectListQuery({ status: 'ARCHIVED', keyword: '  ', page: 1, size: 10 }),
    ).toEqual({ status: 'ARCHIVED' })
  })

  it('解析与序列化可往返', () => {
    const query = { status: 'all', keyword: '支付', page: '4', size: '100' }
    const filter = parseProjectListQuery(query)
    expect(filter).toEqual({ status: 'ALL', keyword: '支付', page: 4, size: 100 })
    expect(serializeProjectListQuery(filter)).toEqual({
      status: 'ALL',
      keyword: '支付',
      page: '4',
      size: '100',
    })
  })
})
