import { describe, expect, it } from 'vitest'
import {
  buildRouteQuery,
  parseRouteQuery,
  sameShareListState,
  serializeQuery,
  toListParams,
  toSharePasswordFilter,
  toShareSortValue,
  toShareStateFilter,
} from '../share-list-query'

describe('share list query helpers', () => {
  it('parses defaults from an empty query', () => {
    expect(parseRouteQuery()).toEqual({
      keyword: '',
      page: 1,
      size: 20,
      state: undefined,
      passwordEnabled: undefined,
      sort: undefined,
    })
  })

  it('normalizes whitespace, invalid values, and defaults', () => {
    const parsed = parseRouteQuery({
      keyword: '  标题  ',
      page: '0',
      size: '1000',
      state: '  ',
      passwordEnabled: '',
      sort: ' ',
    })
    expect(parsed).toEqual({
      keyword: '标题',
      page: 1,
      size: 100,
      state: undefined,
      passwordEnabled: undefined,
      sort: undefined,
    })

    const invalid = parseRouteQuery({
      page: 'abc',
      size: '-1',
      state: 'pending',
      passwordEnabled: 'yes',
      sort: 'unknown,asc',
    })
    expect(invalid.page).toBe(1)
    expect(invalid.size).toBe(20)
    expect(invalid.state).toBeUndefined()
    expect(invalid.passwordEnabled).toBeUndefined()
    expect(invalid.sort).toBeUndefined()
  })

  it('accepts whitelisted filters and normalizes default sort away', () => {
    expect(
      parseRouteQuery({
        page: '3',
        size: '50',
        state: 'expired',
        passwordEnabled: 'false',
        sort: 'expiresAt,desc',
      }),
    ).toEqual({
      keyword: '',
      page: 3,
      size: 50,
      state: 'expired',
      passwordEnabled: 'false',
      sort: 'expiresAt,desc',
    })

    expect(parseRouteQuery({ sort: 'createdAt,desc' }).sort).toBeUndefined()
    expect(
      parseRouteQuery({ passwordEnabled: 'true' }).passwordEnabled,
    ).toBe('true')
    expect(parseRouteQuery({ state: 'active' }).state).toBe('active')

    expect(parseRouteQuery({ keyword: ['first', 'second'] }).keyword).toBe(
      'first',
    )
  })

  it('converts FilterDropdown values without relying on boolean false', () => {
    expect(toSharePasswordFilter('true')).toBe('true')
    expect(toSharePasswordFilter('false')).toBe('false')
    expect(toSharePasswordFilter(false)).toBeUndefined()
    expect(toSharePasswordFilter('maybe')).toBeUndefined()
    expect(toShareStateFilter('disabled')).toBe('disabled')
    expect(toShareStateFilter('bad')).toBeUndefined()
    expect(toShareSortValue('expiresAt,asc')).toBe('expiresAt,asc')
    expect(toShareSortValue('createdAt,desc')).toBeUndefined()
    expect(toShareSortValue('bad')).toBeUndefined()
  })

  it('builds route queries omitting defaults and preserving unrelated keys', () => {
    expect(
      buildRouteQuery(
        {
          keyword: '  ',
          page: 1,
          size: 20,
          state: undefined,
          passwordEnabled: undefined,
          sort: undefined,
        },
        { tab: 'files', state: 'stale', pagination: '1' },
      ),
    ).toEqual({ tab: 'files', pagination: '1' })

    expect(
      buildRouteQuery({
        keyword: ' 标题 ',
        page: 2,
        size: 50,
        state: 'disabled',
        passwordEnabled: 'false',
        sort: 'title,desc',
      }),
    ).toEqual({
      keyword: '标题',
      page: '2',
      size: '50',
      state: 'disabled',
      passwordEnabled: 'false',
      sort: 'title,desc',
    })
  })

  it('maps UI state to API params with boolean password filter', () => {
    expect(
      toListParams({
        keyword: '  ',
        page: 1,
        size: 20,
      }),
    ).toEqual({ page: 1, size: 20 })

    expect(
      toListParams({
        keyword: ' 标题 ',
        page: 2,
        size: 50,
        state: 'active',
        passwordEnabled: 'false',
        sort: 'title,asc',
      }),
    ).toEqual({
      page: 2,
      size: 50,
      keyword: '标题',
      state: 'active',
      passwordEnabled: false,
      sort: 'title,asc',
    })

    expect(
      toListParams({
        keyword: '',
        page: 1,
        size: 20,
        passwordEnabled: 'true',
        sort: 'createdAt,desc',
      }),
    ).toEqual({
      page: 1,
      size: 20,
      passwordEnabled: true,
    })
  })

  it('compares states while ignoring keyword whitespace and default sort', () => {
    expect(
      sameShareListState(
        { keyword: ' a ', page: 1, size: 20 },
        { keyword: 'a', page: 1, size: 20, sort: 'createdAt,desc' },
      ),
    ).toBe(true)
    expect(
      sameShareListState(
        { keyword: '', page: 1, size: 20, state: 'active' },
        { keyword: '', page: 1, size: 20, state: 'disabled' },
      ),
    ).toBe(false)
  })

  it('serializes query objects deterministically', () => {
    expect(
      serializeQuery({ size: '20', page: '1', ignore: undefined, tab: 'a' }),
    ).toBe('page=1&size=20&tab=a')
    expect(serializeQuery({ a: ['2', '1'] })).toBe('a=2&a=1')
    expect(serializeQuery({ keyword: 'a&b=1' })).toBe('keyword=a%26b%3D1')
    expect(serializeQuery({ keyword: 'a&b=1' })).not.toBe(
      serializeQuery({ keyword: 'a', b: '1' }),
    )
  })
})
