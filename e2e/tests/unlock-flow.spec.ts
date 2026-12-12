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

test.describe('share page: extraction code flow', () => {
  let api: APIRequestContext
  let share: E2eShare
  let prefix: string

  test.beforeAll(async ({ playwright }) => {
    api = await openApi(playwright)
    prefix = await readPrefix(api)
    share = await createShare(api, { title: 'E2E 提取码', password: 'Ab3k' })
    await uploadPng(api, share.name, 'secret.png')
  })

  test.afterAll(async () => {
    await deleteShare(api, share?.name)
    await api?.dispose()
  })

  test('locks, rejects wrong code and unlocks with correct code', async ({ page }) => {
    await page.goto(shareUrl(prefix, share.slug))
    await expect(page.locator('body')).toHaveClass(/locked/)

    await page.locator('#password').fill('wrong')
    await page.locator('#unlock-btn').click()
    await expect(page.locator('#unlock-msg')).toContainText('提取码错误')

    await page.locator('#password').fill('Ab3k')
    await page.locator('#unlock-btn').click()
    await expect(page.locator('body')).toHaveClass(/unlocked/)
    await expect(page.locator('.file')).toHaveCount(1)

    const downloadPromise = page.waitForEvent('download')
    await page.locator('.file').getByText('下载', { exact: true }).first().click()
    const download = await downloadPromise
    expect(download.suggestedFilename()).toBe('secret.png')
    expect(await download.path()).toBeTruthy()
  })
})
