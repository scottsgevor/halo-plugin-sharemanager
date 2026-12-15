import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  PUBLIC_API,
  createShare,
  deleteShare,
  openApi,
  readPrefix,
  shareUrl,
  updatePluginBasicConfig,
  uploadPng,
  type E2eShare,
} from './utils'

test.describe('share page: zip download disabled', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await openApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E ZIP 关闭' })
    await uploadPng(api, share.name, 'zip-off.png')
  })

  test.afterAll(async () => {
    await updatePluginBasicConfig(api, { zipDownloadEnabled: true }).catch(() => undefined)
    await deleteShare(api, share?.name)
    await api?.dispose()
  })

  test('hides zip button and rejects direct zip download', async ({ page }) => {
    try {
      await updatePluginBasicConfig(api, { zipDownloadEnabled: false })
      await expect
        .poll(
          async () => {
            await page.goto(shareUrl(prefix, share.slug))
            return page.locator('#zip-btn').count()
          },
          { timeout: 10_000 },
        )
        .toBe(0)
      await expect(page.locator('.file')).toHaveCount(1)

      const resp = await api.get(`${PUBLIC_API}/sharelinks/${share.slug}/download`)
      expect(resp.status()).toBe(403)
      expect((await resp.json()).message).toBe('打包下载已关闭')
    } finally {
      await updatePluginBasicConfig(api, { zipDownloadEnabled: true })
      await expect
        .poll(
          async () => {
            await page.goto(shareUrl(prefix, share.slug))
            return page.locator('#zip-btn').count()
          },
          { timeout: 10_000 },
        )
        .toBe(1)
    }
  })
})
