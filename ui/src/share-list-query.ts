export type ShareBooleanFilter = 'true' | 'false'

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
  enabled?: ShareBooleanFilter
  expired?: ShareBooleanFilter
  passwordEnabled?: ShareBooleanFilter
  sort?: ShareSortValue
}

export interface ShareListApiParams {
  page: number
  size: number
  keyword?: string
  enabled?: boolean
  expired?: boolean
  passwordEnabled?: boolean
  sort?: ShareSortValue
}

const MANAGED_QUERY_KEYS = [
  'keyword',
  'page',
  'size',
  'enabled',
  'expired',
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

export function toShareBooleanFilter(value: unknown): ShareBooleanFilter | undefined {
  if (typeof value !== 'string') {
    return undefined
  }
  const normalized = value.trim()
  return normalized === 'true' || normalized === 'false' ? normalized : undefined
}

function toBooleanParam(value: ShareBooleanFilter | undefined): boolean | undefined {
  if (value === 'true') {
    return true
  }
  if (value === 'false') {
    return false
  }
  return undefined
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
    enabled: toShareBooleanFilter(firstQueryValue(query.enabled)),
    expired: toShareBooleanFilter(firstQueryValue(query.expired)),
    passwordEnabled: toShareBooleanFilter(firstQueryValue(query.passwordEnabled)),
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
  if (state.enabled) {
    next.enabled = state.enabled
  }
  if (state.expired) {
    next.expired = state.expired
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
  const enabled = toBooleanParam(state.enabled)
  if (enabled !== undefined) {
    params.enabled = enabled
  }
  const expired = toBooleanParam(state.expired)
  if (expired !== undefined) {
    params.expired = expired
  }
  const passwordEnabled = toBooleanParam(state.passwordEnabled)
  if (passwordEnabled !== undefined) {
    params.passwordEnabled = passwordEnabled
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
    a.enabled === b.enabled &&
    a.expired === b.expired &&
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
