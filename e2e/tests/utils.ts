import { expect, type APIRequestContext, type Playwright } from '@playwright/test'

export const BASE_URL = process.env.BASE_URL ?? 'http://127.0.0.1:8090'
export const CONSOLE_API = '/apis/console.api.sharemanager.foliagepeer.cn/v1alpha1'
export const PUBLIC_API = '/apis/api.sharemanager.foliagepeer.cn/v1alpha1'
const HALO_CONSOLE_API = '/apis/api.console.halo.run/v1alpha1'
const AUTH_FILE = '.auth/admin.json'

/** CI 默认存储策略仅允许媒体类型，测试文件统一用 1x1 PNG。 */
export const TINY_PNG = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64',
)

export interface E2eShare {
  name: string
  slug: string
}

/** 用 globalSetup 保存的登录态创建 API 上下文（不再重复登录，避免触发限速）。 */
export async function openApi(playwright: Playwright): Promise<APIRequestContext> {
  const api = await playwright.request.newContext({
    baseURL: BASE_URL,
    storageState: AUTH_FILE,
  })
  const check = await api.get(`${CONSOLE_API}/config`, { maxRedirects: 0 })
  expect(check.status(), `API 会话不可用: HTTP ${check.status()}`).toBe(200)
  return api
}

export async function readPrefix(api: APIRequestContext): Promise<string> {
  const resp = await api.get(`${CONSOLE_API}/config`)
  expect(resp.ok()).toBeTruthy()
  const config = await resp.json()
  return config.configuredPrefix || 'share'
}

export async function createShare(
  api: APIRequestContext,
  options: { title: string; password?: string },
): Promise<E2eShare> {
  const resp = await api.post(`${CONSOLE_API}/sharelinks`, {
    data: {
      title: options.title,
      passwordEnabled: !!options.password,
      ...(options.password ? { password: options.password } : {}),
      expiresAt: null,
      enabled: true,
    },
  })
  expect(resp.ok(), `创建分享失败: HTTP ${resp.status()}`).toBeTruthy()
  const created = await resp.json()
  return { name: created.name, slug: created.slug }
}

export async function uploadPng(
  api: APIRequestContext,
  shareName: string,
  path: string,
): Promise<void> {
  const fileName = path.split('/').pop() ?? path
  const resp = await api.post(`${CONSOLE_API}/sharelinks/${shareName}/upload`, {
    multipart: {
      files: { name: fileName, mimeType: 'image/png', buffer: TINY_PNG },
      paths: path,
    },
  })
  expect(resp.ok(), `上传 ${path} 失败: HTTP ${resp.status()}`).toBeTruthy()
}

export async function deleteShare(api: APIRequestContext, name?: string): Promise<void> {
  if (!name) {
    return
  }
  await api.delete(`${CONSOLE_API}/sharelinks/${name}`).catch(() => undefined)
}

export async function downloadCount(
  api: APIRequestContext,
  name: string,
): Promise<number> {
  const resp = await api.get(`${CONSOLE_API}/sharelinks/${name}/stats`)
  expect(resp.ok()).toBeTruthy()
  return (await resp.json()).downloadCount as number
}

export function shareUrl(prefix: string, slug: string): string {
  return `/${prefix}/${encodeURIComponent(slug)}`
}

/** 合并更新插件设置 basic 分组（走 Halo 核心 json-config API），用于切换全局开关。 */
export async function updatePluginBasicConfig(
  api: APIRequestContext,
  patch: Record<string, unknown>,
): Promise<void> {
  const url = `${HALO_CONSOLE_API}/plugins/sharemanager/json-config`
  const current = await api.get(url)
  expect(current.ok(), `读取插件配置失败: HTTP ${current.status()}`).toBeTruthy()
  const config = await current.json()
  config.basic = { ...(config.basic ?? {}), ...patch }
  const put = await api.put(url, { data: config })
  expect(put.status(), `更新插件配置失败: HTTP ${put.status()}`).toBe(204)
}
