import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  createShare,
  deleteShare,
  downloadCount,
  loginApi,
  readPrefix,
  shareUrl,
  uploadFile,
  type E2eShare,
} from './utils'

test.describe('share page: download statistics', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await loginApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E 统计' })
    await uploadFile(api, share.name, 'count.txt', 'count me once')
  })

  test.afterAll(async () => {
    await deleteShare(api, share?.name)
    await api?.dispose()
  })

  test('single file and zip downloads each count once', async ({ page }) => {
    const before = await downloadCount(api, share.name)

    await page.goto(shareUrl(prefix, share.slug))
    await expect(page.locator('.file')).toHaveCount(1)

    const singleDownload = page.waitForEvent('download')
    await page.getByText('下载').first().click()
    expect(await (await singleDownload).path()).toBeTruthy()
    await expect
      .poll(() => downloadCount(api, share.name), { timeout: 10_000 })
      .toBe(before + 1)

    const zipDownload = page.waitForEvent('download', { timeout: 30_000 })
    await page.locator('#zip-btn').click()
    expect(await (await zipDownload).path()).toBeTruthy()
    await expect
      .poll(() => downloadCount(api, share.name), { timeout: 10_000 })
      .toBe(before + 2)
  })
})
