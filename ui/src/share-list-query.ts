export type ShareStateFilter = 'active' | 'disabled' | 'expired'

export type SharePasswordFilter = 'true' | 'false'

export const SHARE_SORT_VALUES = [
  'createdAt,desc',
  'createdAt,asc',
  'expiresAt,asc',
  'expiresAt,desc',
  'title,asc',
  'title,desc',
] as const

export type ShareSortValue = (typeof SHARE_SORT_VALUES)[number]

export const DEFAULT_SHARE_PAGE = 1

export const DEFAULT_SHARE_SIZE = 20

export const DEFAULT_SHARE_SORT: ShareSortValue = 'createdAt,desc'

export interface ShareListQueryState {
  keyword: string
  page: number
  size: number
  state?: ShareStateFilter
  passwordEnabled?: SharePasswordFilter
  sort?: ShareSortValue
}

export interface ShareListApiParams {
  page: number
  size: number
  keyword?: string
  state?: ShareStateFilter
  passwordEnabled?: boolean
  sort?: ShareSortValue
}

const MANAGED_QUERY_KEYS = [
  'keyword',
  'page',
  'size',
  'state',
  'passwordEnabled',
  'sort',
] as const

function firstQueryValue(value: unknown): string {
  if (typeof value === 'string') {
    return value
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value)
  }
  if (Array.isArray(value)) {
    for (const item of value) {
      if (typeof item === 'string') {
        return item
      }
      if (typeof item === 'number' || typeof item === 'boolean') {
        return String(item)
      }
    }
  }
  return ''
}

function parsePositiveInt(value: unknown, fallback: number): number {
  const raw = firstQueryValue(value).trim()
  if (!/^\d+$/.test(raw)) {
    return fallback
  }
  const parsed = Number(raw)
  return Number.isSafeInteger(parsed) && parsed > 0 ? parsed : fallback
}

export function toShareStateFilter(value: unknown): ShareStateFilter | undefined {
  if (typeof value !== 'string') {
    return undefined
  }
  const normalized = value.trim()
  return normalized === 'active' || normalized === 'disabled' || normalized === 'expired'
    ? normalized
    : undefined
}

export function toSharePasswordFilter(value: unknown): SharePasswordFilter | undefined {
  if (typeof value !== 'string') {
    return undefined
  }
  const normalized = value.trim()
  return normalized === 'true' || normalized === 'false' ? normalized : undefined
}

export function toShareSortValue(value: unknown): ShareSortValue | undefined {
  if (typeof value !== 'string') {
    return undefined
  }
  const normalized = value.trim()
  if (!normalized || normalized === DEFAULT_SHARE_SORT) {
    return undefined
  }
  return (SHARE_SORT_VALUES as readonly string[]).includes(normalized)
    ? (normalized as ShareSortValue)
    : undefined
}

export function parseRouteQuery(
  query: Record<string, unknown> = {},
): ShareListQueryState {
  const page = parsePositiveInt(query.page, DEFAULT_SHARE_PAGE)
  const parsedSize = parsePositiveInt(query.size, DEFAULT_SHARE_SIZE)
  const size = Math.min(parsedSize, 100)
  return {
    keyword: firstQueryValue(query.keyword).trim(),
    page,
    size,
    state: toShareStateFilter(firstQueryValue(query.state)),
    passwordEnabled: toSharePasswordFilter(firstQueryValue(query.passwordEnabled)),
    sort: toShareSortValue(firstQueryValue(query.sort)),
  }
}

export function buildRouteQuery(
  state: ShareListQueryState,
  existingQuery: Record<string, unknown> = {},
): Record<string, unknown> {
  const next: Record<string, unknown> = { ...existingQuery }
  for (const key of MANAGED_QUERY_KEYS) {
    delete next[key]
  }
  const keyword = state.keyword.trim()
  if (keyword) {
    next.keyword = keyword
  }
  if (state.page !== DEFAULT_SHARE_PAGE) {
    next.page = String(state.page)
  }
  if (state.size !== DEFAULT_SHARE_SIZE) {
    next.size = String(state.size)
  }
  if (state.state) {
    next.state = state.state
  }
  if (state.passwordEnabled) {
    next.passwordEnabled = state.passwordEnabled
  }
  if (state.sort && state.sort !== DEFAULT_SHARE_SORT) {
    next.sort = state.sort
  }
  return next
}

export function toListParams(state: ShareListQueryState): ShareListApiParams {
  const params: ShareListApiParams = {
    page: state.page,
    size: state.size,
  }
  const keyword = state.keyword.trim()
  if (keyword) {
    params.keyword = keyword
  }
  if (state.state) {
    params.state = state.state
  }
  if (state.passwordEnabled === 'true') {
    params.passwordEnabled = true
  } else if (state.passwordEnabled === 'false') {
    params.passwordEnabled = false
  }
  if (state.sort && state.sort !== DEFAULT_SHARE_SORT) {
    params.sort = state.sort
  }
  return params
}

export function sameShareListState(
  a: ShareListQueryState,
  b: ShareListQueryState,
): boolean {
  return (
    a.keyword.trim() === b.keyword.trim() &&
    a.page === b.page &&
    a.size === b.size &&
    a.state === b.state &&
    a.passwordEnabled === b.passwordEnabled &&
    (a.sort ?? DEFAULT_SHARE_SORT) === (b.sort ?? DEFAULT_SHARE_SORT)
  )
}

export function serializeQuery(query: Record<string, unknown>): string {
  return Object.entries(query)
    .filter(([, value]) => value !== undefined && value !== null)
    .flatMap(([key, value]) => {
      const values = Array.isArray(value) ? value.map(String) : [String(value)]
      return values.map((item) => [key, item] as const)
    })
    .sort(([leftKey], [rightKey]) => {
      if (leftKey === rightKey) {
        return 0
      }
      return leftKey < rightKey ? -1 : 1
    })
    .map(
      ([key, value]) =>
        `${encodeURIComponent(key)}=${encodeURIComponent(value)}`,
    )
    .join('&')
}
