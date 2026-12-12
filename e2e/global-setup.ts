import { expect, request, type FullConfig } from '@playwright/test'
import * as crypto from 'node:crypto'
import { mkdir } from 'node:fs/promises'

export const AUTH_FILE = '.auth/admin.json'
const ADMIN_PASSWORD = process.env.ADMIN_PASSWORD ?? 'SmokeTest2026!'
const CONSOLE_API = '/apis/console.api.sharemanager.foliagepeer.cn/v1alpha1'

/**
 * 全量运行只登录一次：Halo 对登录有频率限制，逐 spec 登录会触发 rate-limit-exceeded。
 * 登录产物（Cookie）保存为 storageState，后续 APIRequestContext 复用。
 */
export default async function globalSetup(config: FullConfig): Promise<void> {
  const baseURL = config.projects[0]?.use?.baseURL ?? 'http://127.0.0.1:8090'
  const api = await request.newContext({ baseURL })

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
  const location = login.headers()['location'] ?? ''
  console.log('[e2e] login status=%d location=%s', login.status(), location)
  if (location.includes('error=')) {
    throw new Error(`登录失败: ${location}`)
  }

  const check = await api.get(`${CONSOLE_API}/config`, { maxRedirects: 0 })
  expect(check.status(), `登录后访问插件配置失败: HTTP ${check.status()}`).toBe(200)

  await mkdir('.auth', { recursive: true })
  await api.storageState({ path: AUTH_FILE })
  await api.dispose()
}
