import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  createShare,
  deleteShare,
  openApi,
  readPrefix,
  shareUrl,
  uploadPng,
  type E2eShare,
} from './utils'

test.describe('share page: zip download', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await openApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E ZIP' })
    await uploadPng(api, share.name, 'zip-a.png')
    await uploadPng(api, share.name, 'zip-b.png')
  })

  test.afterAll(async () => {
    await deleteShare(api, share?.name)
    await api?.dispose()
  })

  test('clicking zip button triggers a zip download', async ({ page }) => {
    await page.goto(shareUrl(prefix, share.slug))
    await expect(page.locator('.file')).toHaveCount(2)

    const downloadPromise = page.waitForEvent('download', { timeout: 30_000 })
    await page.locator('#zip-btn').click()
    const download = await downloadPromise

    expect(download.suggestedFilename()).toMatch(/\.zip$/)
    expect(await download.path()).toBeTruthy()
  })
})
