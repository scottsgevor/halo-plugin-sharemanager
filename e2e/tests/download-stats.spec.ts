import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  createShare,
  deleteShare,
  downloadCount,
  openApi,
  readPrefix,
  shareUrl,
  uploadPng,
  type E2eShare,
} from './utils'

test.describe('share page: download statistics', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await openApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E 统计' })
    await uploadPng(api, share.name, 'count.png')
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
    await page.locator('.file').getByText('下载', { exact: true }).first().click()
    const single = await singleDownload
    expect(single.suggestedFilename()).toBe('count.png')
    expect(await single.path()).toBeTruthy()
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
