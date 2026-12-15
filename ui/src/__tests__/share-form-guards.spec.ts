import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

describe('share form and page feedback guards', () => {
  const formPath = fileURLToPath(
    new URL('../components/ShareLinkFormModal.vue', import.meta.url),
  )
  const templatePath = fileURLToPath(
    new URL('../../../src/main/resources/templates/share.html', import.meta.url),
  )
  const form = readFileSync(formPath, 'utf8')
  const html = readFileSync(templatePath, 'utf8')

  it('refreshes parent list after file changes in edit modal', () => {
    expect(form).toContain('@refresh="onFilesChanged"')
    expect(form).toContain('async function onFilesChanged()')
    expect(form).toMatch(/onFilesChanged\(\)[\s\S]*emit\('saved'\)/)
  })

  it('uses edit-specific slug hint when editing', () => {
    expect(form).toContain('留空保持当前链接标识')
  })

  it('shows stored-token load errors in the visible unlock message', () => {
    expect(html).toContain("unlockMsg.textContent = error.message || '加载失败'")
    const storedBranch = html.slice(html.indexOf('var stored ='), html.indexOf('if (unlockForm)'))
    // 旧实现把错误写入锁定后已隐藏的 filesEl；确认该分支不再向 filesEl 追加节点
    expect(storedBranch).not.toContain('filesEl.appendChild(div)')
  })
})
