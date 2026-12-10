import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

const templatePath = fileURLToPath(
  new URL('../../../src/main/resources/templates/share.html', import.meta.url),
)

describe('share page dark mode tokens', () => {
  it('style block uses variables instead of hard-coded colors', () => {
    const html = readFileSync(templatePath, 'utf8')
    const start = html.indexOf('<style>')
    const end = html.indexOf('</style>')
    expect(start).toBeGreaterThan(-1)
    expect(end).toBeGreaterThan(start)
    const style = html.slice(start, end)
    // 剔除 :root 变量定义（含深色覆盖块内的 :root），其余使用处不得出现硬编码颜色
    const stripped = style.replace(/:root\s*\{[^}]*\}/g, '')
    expect(stripped).not.toMatch(/#[0-9a-fA-F]{3,8}|rgba?\(/)
  })

  it('declares color-scheme for native controls', () => {
    const html = readFileSync(templatePath, 'utf8')
    expect(html).toMatch(/color-scheme:\s*light dark;/)
  })
})
