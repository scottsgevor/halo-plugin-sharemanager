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

test.describe('share page: zip busy response', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await openApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E ZIP 繁忙' })
    await uploadPng(api, share.name, 'busy.png')
  })

  test.afterAll(async () => {
    await deleteShare(api, share?.name)
    await api?.dispose()
  })

  test('shows in-page message instead of replacing the page', async ({ page }) => {
    await page.route('**/sharelinks/*/download**', (route) =>
      route.fulfill({
        status: 429,
        contentType: 'application/json',
        body: JSON.stringify({ message: '打包任务繁忙，请稍后重试' }),
      }),
    )
    const target = shareUrl(prefix, share.slug)
    await page.goto(target)
    await expect(page.locator('.file')).toHaveCount(1)

    await page.locator('#zip-btn').click()

    await expect(page.locator('#files-msg')).toContainText('打包任务繁忙')
    expect(new URL(page.url()).pathname).toBe(new URL(target, 'http://localhost').pathname)
    await expect(page.locator('#zip-btn')).toBeEnabled()
  })
})
