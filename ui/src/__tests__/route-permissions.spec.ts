import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

describe('share manager route permissions', () => {
  const indexPath = fileURLToPath(new URL('../index.ts', import.meta.url))
  const index = readFileSync(indexPath, 'utf8')

  it('declares view and manage UI permissions on the route meta', () => {
    // 无权限用户不应看到菜单入口；拥有 view 或 manage 任一权限可见
    const meta = index.slice(index.indexOf('meta:'), index.indexOf('menu:'))
    expect(meta).toContain('permissions:')
    expect(meta).toContain('plugin:sharemanager:share:view')
    expect(meta).toContain('plugin:sharemanager:share:manage')
  })
})
