import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  buildShareUrl,
  expiryStatus,
  formatBytes,
  formatDate,
  formatShareCopyText,
  fromDateTimeLocal,
  toDateTimeLocal,
} from '../utils'

describe('formatBytes', () => {
  it('handles empty and small values', () => {
    expect(formatBytes(0)).toBe('0 B')
    expect(formatBytes(1023)).toBe('1023 B')
    expect(formatBytes(null)).toBe('-')
    expect(formatBytes(undefined)).toBe('-')
    expect(formatBytes(Number.NaN)).toBe('-')
  })

  it('formats larger units', () => {
    expect(formatBytes(1024)).toBe('1.0 KB')
    expect(formatBytes(1024 * 1024)).toBe('1.0 MB')
    expect(formatBytes(1.5 * 1024 * 1024)).toBe('1.5 MB')
    expect(formatBytes(100 * 1024 * 1024)).toBe('100 MB')
  })
})

describe('date helpers', () => {
  it('formats invalid dates as dash', () => {
    expect(formatDate(null)).toBe('-')
    expect(formatDate('not-a-date')).toBe('-')
    expect(toDateTimeLocal(null)).toBe('')
    expect(toDateTimeLocal('not-a-date')).toBe('')
    expect(fromDateTimeLocal('')).toBeNull()
    expect(fromDateTimeLocal('not-a-date')).toBeNull()
  })

  it('round-trips datetime-local values', () => {
    const local = '2026-01-02T03:04'
    expect(toDateTimeLocal(fromDateTimeLocal(local))).toBe(local)
  })
})

describe('expiryStatus', () => {
  it('treats missing and invalid values as permanent', () => {
    expect(expiryStatus(null)).toEqual({
      text: '永久有效',
      danger: false,
      permanent: true,
    })
    expect(expiryStatus('not-a-date').text).toBe('永久有效')
  })

  it('marks past dates as expired', () => {
    const status = expiryStatus('2000-01-01T00:00:00Z')
    expect(status.text).toBe('已过期')
    expect(status.danger).toBe(true)
    expect(status.permanent).toBe(false)
  })

  it('formats future dates', () => {
    const iso = new Date(Date.now() + 86_400_000).toISOString()
    const status = expiryStatus(iso)
    expect(status.danger).toBe(false)
    expect(status.permanent).toBe(false)
    expect(status.text).toBe(formatDate(iso))
  })
})

describe('buildShareUrl', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('strips slashes and encodes slug', () => {
    vi.stubGlobal('location', { origin: 'https://example.com' })
    expect(buildShareUrl('/public/share/', 'a b')).toBe(
      'https://example.com/public/share/a%20b',
    )
    expect(buildShareUrl('', 'slug')).toBe('https://example.com/share/slug')
  })
})

describe('formatShareCopyText', () => {
  it('builds four lines with password', () => {
    const text = formatShareCopyText(
      {
        title: 'T',
        passwordEnabled: true,
        password: 'Ab3k',
        expiresAt: null,
      },
      'https://example.com/share/x',
    )
    expect(text.split('\n')).toEqual([
      '链接：https://example.com/share/x',
      '分享标题：T',
      '有效期限：永久有效',
      '提取码：Ab3k',
    ])
  })

  it('falls back to **** when password missing', () => {
    const text = formatShareCopyText(
      { title: 'T', passwordEnabled: true },
      'https://example.com/share/x',
    )
    expect(text).toContain('提取码：****')
  })

  it('shows 无 when password disabled', () => {
    const text = formatShareCopyText(
      { title: 'T', passwordEnabled: false },
      'https://example.com/share/x',
    )
    expect(text).toContain('提取码：无')
  })
})

describe('share page copy guards', () => {
  const templatePath = fileURLToPath(
    new URL('../../../src/main/resources/templates/share.html', import.meta.url),
  )
  const html = readFileSync(templatePath, 'utf8')

  it('keeps the four-line copy labels aligned with utils.ts', () => {
    const text = formatShareCopyText(
      { title: 'T', passwordEnabled: true, password: 'Ab3k', expiresAt: null },
      'https://example.com/share/x',
    )
    for (const label of ['链接：', '分享标题：', '有效期限：', '提取码：']) {
      expect(text).toContain(label)
      expect(html).toContain(label)
    }
  })

  it('does not embed or receive the extraction code from the server', () => {
    expect(html).not.toContain('data-password')
  })

  it('groups directories with a null-prototype object', () => {
    // 目录名可能命中 Object.prototype 成员（constructor / toString / __proto__ 等），
    // 普通对象会让 if (!groups[dir]) 读到继承真值并跳过初始化，随后 push 抛 TypeError
    expect(html).not.toContain('var groups = {}')
    expect(html).toMatch(/var\s+groups\s*=\s*Object\.create\(null\)/)
  })

  it('probes downloads with HEAD so statistics are not double counted', () => {
    // HEAD 不计入下载统计；Range: bytes=0-0 探测会被计为一次下载，随后真实下载再加一次
    expect(html).toContain("method: 'HEAD'")
    expect(html).not.toContain("'Range': 'bytes=0-0'")
  })

  it('triggers zip download via hidden iframe and surfaces errors in page', () => {
    // ZIP 流式响应无 Content-Length；改用隐藏 iframe，同源读取错误 JSON，避免 429 替换当前页面
    expect(html).not.toContain('ZIP_PROGRESS_LIMIT')
    expect(html).not.toContain('zip-progress')
    expect(html).toContain("document.createElement('iframe')")
    expect(html).not.toContain('preflightUrl')
  })

  it('surfaces a generic error when the iframe body is not JSON', () => {
    // 非 JSON 响应体（反向代理 HTML 错误页）必须提示，不能静默恢复按钮
    expect(html).toContain('下载失败，请重试')
    expect(html).toContain('status: 0')
  })

  it('renders the zip button only when zip download is enabled', () => {
    expect(html).toMatch(/<button[^>]*id="zip-btn"[^>]*th:if="\$\{zipEnabled\}"/)
  })
})
