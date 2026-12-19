import { readdirSync, readFileSync } from 'node:fs'
import { join, relative } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

function collectVueFiles(dir: string): string[] {
  const files: string[] = []
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const fullPath = join(dir, entry.name)
    if (entry.isDirectory()) {
      files.push(...collectVueFiles(fullPath))
    } else if (entry.name.endsWith('.vue')) {
      files.push(fullPath)
    }
  }
  return files
}

describe('VModal visibility bindings', () => {
  const srcRoot = fileURLToPath(new URL('..', import.meta.url))

  it('requires every VModal to use v-model:visible or listen to @update:visible', () => {
    const modalTags: { file: string; tag: string }[] = []
    for (const file of collectVueFiles(srcRoot)) {
      const source = readFileSync(file, 'utf8')
      const tags = source.match(/<VModal\b[^>]*>/g) || []
      for (const tag of tags) {
        modalTags.push({ file: relative(srcRoot, file), tag })
      }
    }

    expect(modalTags.length).toBeGreaterThanOrEqual(4)
    const incompatible = modalTags.filter(
      ({ tag }) =>
        !tag.includes('v-model:visible') && !tag.includes('@update:visible'),
    )
    expect(incompatible.map(({ file, tag }) => `${file}: ${tag}`)).toEqual([])
  })

  it('keeps storage modal controlled and wrapper modals close-only on update:visible', () => {
    const list = readFileSync(
      join(srcRoot, 'views', 'ShareLinkList.vue'),
      'utf8',
    )
    expect(list).toMatch(
      /<VModal\b[^>]*v-model:visible="policyVisible"[^>]*>/,
    )

    for (const name of [
      'ShareLinkFormModal.vue',
      'ShareSettingsModal.vue',
      'ShareStatsModal.vue',
    ]) {
      const source = readFileSync(join(srcRoot, 'components', name), 'utf8')
      expect(source).toContain('@update:visible="onModalVisibleChange"')
      expect(source).toMatch(
        /function onModalVisibleChange\(value: boolean\)\s*\{\s*if \(!value\)\s*\{\s*close\(\)/,
      )
    }
  })
})
