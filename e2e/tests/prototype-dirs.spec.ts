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

test.describe('share page: prototype directory names', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await openApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E 原型目录' })
    for (const path of [
      'constructor/a.png',
      'toString/b.png',
      '__proto__/c.png',
      'root.png',
    ]) {
      await uploadPng(api, share.name, path)
    }
  })

  test.afterAll(async () => {
    await deleteShare(api, share?.name)
    await api?.dispose()
  })

  test('renders groups and downloads a file', async ({ page }) => {
    await page.goto(shareUrl(prefix, share.slug))

    await expect(page.locator('summary', { hasText: 'constructor/' })).toBeVisible()
    await expect(page.locator('summary', { hasText: 'toString/' })).toBeVisible()
    await expect(page.locator('summary', { hasText: '__proto__/' })).toBeVisible()
    await expect(page.getByText('root.png')).toBeVisible()

    const downloadPromise = page.waitForEvent('download')
    await page.locator('.file').getByText('下载', { exact: true }).first().click()
    const download = await downloadPromise
    expect(download.suggestedFilename()).toBe('root.png')
    expect(await download.path()).toBeTruthy()
  })
})
