import { expect, type APIRequestContext, type Playwright } from '@playwright/test'
import * as crypto from 'node:crypto'

export const BASE_URL = process.env.BASE_URL ?? 'http://127.0.0.1:8090'
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD ?? 'SmokeTest2026!'
export const CONSOLE_API = '/apis/console.api.sharemanager.foliagepeer.cn/v1alpha1'

export interface E2eShare {
  name: string
  slug: string
}

/** 登录 Halo 并返回携带会话 Cookie 的 API 上下文（与冒烟脚本相同的 RSA+CSRF 流程）。 */
export async function loginApi(playwright: Playwright): Promise<APIRequestContext> {
  const api = await playwright.request.newContext({ baseURL: BASE_URL })
  const html = await (await api.get('/login')).text()
  const csrf = /name="_csrf" value="([^"]+)"/.exec(html)?.[1]
  const publicKeyB64 = /const publicKey = "([^"]+)"/.exec(html)?.[1]?.replace(/\\\//g, '/')
  if (!csrf || !publicKeyB64) {
    throw new Error('登录页缺少 CSRF 或 RSA 公钥')
  }
  const key = crypto.createPublicKey({
    key: Buffer.from(publicKeyB64, 'base64'),
    format: 'der',
    type: 'spki',
  })
  const password = crypto
    .publicEncrypt(
      { key, padding: crypto.constants.RSA_PKCS1_PADDING },
      Buffer.from(ADMIN_PASSWORD),
    )
    .toString('base64')
  const login = await api.post('/login', {
    form: { username: 'admin', password, _csrf: csrf },
    maxRedirects: 0,
  })
  console.log('[e2e] login status=%d location=%s',
    login.status(), login.headers()['location'] ?? '(none)')
  // 禁止跟随重定向：未认证时 /config 会 302 到登录页（跟随会得到 200 HTML，掩盖登录失败）
  const check = await api.get(`${CONSOLE_API}/config`, { maxRedirects: 0 })
  if (check.status() !== 200) {
    const state = await api.storageState()
    console.log('[e2e] config status=%d cookies=%j',
      check.status(), state.cookies.map((cookie) => `${cookie.name}@${cookie.domain}`))
  }
  expect(check.status(), `登录后访问插件配置失败: HTTP ${check.status()}`).toBe(200)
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

export async function uploadFile(
  api: APIRequestContext,
  shareName: string,
  path: string,
  content: string,
  mimeType = 'text/plain',
): Promise<void> {
  const fileName = path.split('/').pop() ?? path
  const resp = await api.post(`${CONSOLE_API}/sharelinks/${shareName}/upload`, {
    multipart: {
      files: { name: fileName, mimeType, buffer: Buffer.from(content) },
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
