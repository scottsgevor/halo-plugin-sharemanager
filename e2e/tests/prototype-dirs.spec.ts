import { expect, test, type APIRequestContext } from '@playwright/test'
import {
  createShare,
  deleteShare,
  loginApi,
  readPrefix,
  shareUrl,
  uploadFile,
  type E2eShare,
} from './utils'

test.describe('share page: prototype directory names', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await loginApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E 原型目录' })
    for (const path of [
      'constructor/a.txt',
      'toString/b.txt',
      '__proto__/c.txt',
      'root.txt',
    ]) {
      await uploadFile(api, share.name, path, `content of ${path}`)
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
    await expect(page.getByText('root.txt')).toBeVisible()

    const downloadPromise = page.waitForEvent('download')
    await page.getByText('下载').first().click()
    const download = await downloadPromise
    expect(download.suggestedFilename()).toBeTruthy()
    expect(await download.path()).toBeTruthy()
  })
})
