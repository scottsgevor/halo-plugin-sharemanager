import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

describe('share link list layout guards', () => {
  const path = fileURLToPath(
    new URL('../views/ShareLinkList.vue', import.meta.url),
  )
  const source = readFileSync(path, 'utf8')
  const startSlot = source.slice(
    source.indexOf('<template #start>'),
    source.indexOf('<template #end>'),
  )
  const endSlot = source.slice(
    source.indexOf('<template #end>'),
    source.indexOf('<template #dropdownItems>'),
  )
  const styleBlock = source.slice(source.indexOf('<style scoped>'))

  it('keeps metadata columns out of the start slot', () => {
    expect(startSlot).toContain(':title="item.title"')
    expect(startSlot).toContain('max-width="min(28rem, 100%)"')
    expect(startSlot).toContain('class="min-w-0"')
    expect(startSlot).toContain('truncate')
    for (const label of ['提取码', '有效期', '内容', '访问 / 下载']) {
      expect(startSlot).not.toContain(`title="${label}"`)
    }
  })

  it('places fixed-width metadata columns in the end slot', () => {
    expect(source).toContain('class="share-list-table"')
    expect(endSlot).toContain('class="share-meta-group"')
    expect(endSlot).toContain('title="提取码" :width="96"')
    expect(endSlot).toContain('class="share-expiry-col"')
    expect(endSlot).toContain('title="有效期" :width="150"')
    expect(endSlot).toContain('class="share-content-col"')
    expect(endSlot).toContain('title="内容" :width="168"')
    expect(endSlot).toContain('class="share-stats-col"')
    expect(endSlot).toContain('title="访问 / 下载" :width="100"')
    expect(endSlot).toContain('class="share-actions"')
  })

  it('truncates long extraction codes inside their fixed column', () => {
    expect(endSlot).toContain('inline-block max-w-full truncate align-bottom')
    expect(endSlot).toContain(':title="item.password || \'****\'"')
  })

  it('keeps the Issue #120 table layout while adding the scoped toolbar', () => {
    expect(source).toContain('class="share-list-toolbar"')
    expect(source).toContain('.share-list-toolbar')
    expect(source).toContain('.share-list-toolbar-row')
    expect(source).toContain('.share-list-filters')
    expect(styleBlock).toContain('table-layout: fixed')
    expect(styleBlock).toContain('width: 224px')
    expect(styleBlock).toContain('width: 344px')
    expect(styleBlock).toContain('width: 508px')
    expect(styleBlock).toContain('width: 808px')
  })

  it('uses scoped fixed table layout and responsive column visibility', () => {
    expect(source).toContain('class="share-header-actions"')
    expect(styleBlock).toContain('.share-header-actions')
    expect(styleBlock).toContain('flex-wrap: wrap')
    expect(styleBlock).toContain('table-layout: fixed')
    expect(styleBlock).toContain('width: 224px')
    expect(styleBlock).toContain('@media (min-width: 48rem)')
    expect(styleBlock).toContain('width: 344px')
    expect(styleBlock).toContain('@media (min-width: 64rem)')
    expect(styleBlock).toContain('width: 508px')
    expect(styleBlock).toContain('@media (min-width: 80rem)')
    expect(styleBlock).toContain('width: 808px')
    expect(styleBlock).toContain('.share-meta-group')
    expect(styleBlock).toContain('.share-expiry-col')
    expect(styleBlock).toContain('.share-content-col')
    expect(styleBlock).toContain('.share-stats-col')
  })
})
