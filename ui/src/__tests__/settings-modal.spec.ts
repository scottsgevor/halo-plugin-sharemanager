import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

describe('share settings modal', () => {
  const listPath = fileURLToPath(
    new URL('../views/ShareLinkList.vue', import.meta.url),
  )
  const modalPath = fileURLToPath(
    new URL('../components/ShareSettingsModal.vue', import.meta.url),
  )
  const list = readFileSync(listPath, 'utf8')
  const modal = readFileSync(modalPath, 'utf8')

  it('uses the plugin-owned settings modal instead of PluginDetailModal', () => {
    // Halo 内置 PluginDetailModal 的保存按钮为内容区底部 sticky 元素，会遮挡最后一项说明
    expect(list).not.toContain('PluginDetailModal')
    expect(list).toContain('ShareSettingsModal')
  })

  it('renders cancel and save buttons together in the footer', () => {
    const footer = modal.slice(modal.indexOf('<template #footer>'))
    expect(footer).toContain('取消')
    expect(footer).toContain('保存')
    expect(footer.indexOf('取消')).toBeLessThan(footer.indexOf('保存'))
  })

  it('includes every basic setting field', () => {
    for (const field of [
      'sharePrefix',
      'attachmentPolicyName',
      'deleteShareAttachments',
      'protectImportedAttachments',
      'zipDownloadEnabled',
      'preferCustomDomain',
      'autoCleanOrphanAttachments',
      'trustedProxyCidrs',
    ]) {
      expect(modal).toContain(`name="${field}"`)
    }
  })
})
