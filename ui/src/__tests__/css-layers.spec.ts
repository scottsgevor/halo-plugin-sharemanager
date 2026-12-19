import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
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

describe('Halo 2.28 plugin CSS layer guards', () => {
  const srcRoot = fileURLToPath(new URL('..', import.meta.url))
  const tailwindCss = readFileSync(
    join(srcRoot, 'styles', 'tailwind.css'),
    'utf8',
  )
  const listSource = readFileSync(
    join(srcRoot, 'views', 'ShareLinkList.vue'),
    'utf8',
  )
  const statsSource = readFileSync(
    join(srcRoot, 'components', 'ShareStatsModal.vue'),
    'utf8',
  )

  it('outputs Tailwind utilities into the official plugin layer', () => {
    expect(tailwindCss).toContain('@reference "tailwindcss";')
    expect(tailwindCss).toContain(
      '@import "tailwindcss/utilities.css" layer(halo-plugins.sharemanager.utilities);',
    )
    expect(tailwindCss).not.toContain('tailwindcss/theme.css')
    expect(tailwindCss).not.toContain('@layer theme, base, components, utilities;')
  })

  it('wraps all scoped component styles in halo-plugins.sharemanager', () => {
    const styleBlocks: { file: string; block: string }[] = []
    for (const file of collectVueFiles(srcRoot)) {
      const source = readFileSync(file, 'utf8')
      const start = source.indexOf('<style')
      if (start === -1) {
        continue
      }
      const end = source.indexOf('</style>', start)
      expect(end, file).toBeGreaterThan(start)
      styleBlocks.push({ file, block: source.slice(start, end) })
    }
    expect(styleBlocks.length).toBeGreaterThanOrEqual(2)
    for (const { file, block } of styleBlocks) {
      expect(block, file).toContain('@layer halo-plugins.sharemanager')
    }
  })

  it('does not rely on responsive utility classes in templates', () => {
    const offenders: { file: string; matches: string[] }[] = []
    for (const file of collectVueFiles(srcRoot)) {
      const source = readFileSync(file, 'utf8')
      const matches =
        source.match(/\b(?:sm|md|lg|xl|2xl):[A-Za-z0-9_!\[]/g) || []
      if (matches.length) {
        offenders.push({ file, matches })
      }
    }
    expect(offenders).toEqual([])
  })

  it('keeps stats modal responsive layout and time typography in scoped CSS', () => {
    expect(statsSource).toContain('class="share-stats-grid grid rounded-xl bg-gray-50"')
    expect(statsSource).toContain('share-stats-time')
    expect(statsSource).toContain('whitespace-nowrap tabular-nums')
    expect(statsSource).toContain('.share-stats-grid')
    expect(statsSource).toContain('.share-stats-time')
    expect(statsSource).not.toContain('sm:grid-cols')
    expect(statsSource).not.toContain('sm:text-sm')
  })

  it('keeps page margin and table layout overrides scoped in plugin layer', () => {
    expect(listSource).toContain('class="share-list-page"')
    expect(listSource).toContain('.share-list-page')
    expect(listSource).toContain('margin: 1rem;')
    expect(listSource).toContain('width: 224px !important;')
    expect(listSource).toContain('width: 808px !important;')
  })
})
