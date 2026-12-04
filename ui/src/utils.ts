export function formatBytes(bytes?: number | null): string {
  if (bytes === null || bytes === undefined || Number.isNaN(bytes)) {
    return '-'
  }
  if (bytes < 1024) {
    return `${bytes} B`
  }
  const units = ['KB', 'MB', 'GB', 'TB']
  let value = bytes
  let unit = ''
  for (const candidate of units) {
    value = value / 1024
    unit = candidate
    if (value < 1024) {
      break
    }
  }
  return `${value.toFixed(value >= 100 ? 0 : 1)} ${unit}`
}

export function formatDate(iso?: string | null): string {
  if (!iso) {
    return '-'
  }
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) {
    return '-'
  }
  return date.toLocaleString('zh-CN', { hour12: false })
}

export function toDateTimeLocal(iso?: string | null): string {
  if (!iso) {
    return ''
  }
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) {
    return ''
  }
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(
    date.getHours(),
  )}:${pad(date.getMinutes())}`
}

export function fromDateTimeLocal(value: string): string | null {
  if (!value) {
    return null
  }
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) {
    return null
  }
  return date.toISOString()
}

export function buildShareUrl(prefix: string, slug: string): string {
  const cleanPrefix = (prefix || 'share').replace(/^\/+|\/+$/g, '')
  return `${location.origin}/${cleanPrefix}/${encodeURIComponent(slug)}`
}

export async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text)
      return true
    }
  } catch {
    // fall through
  }
  try {
    const textarea = document.createElement('textarea')
    textarea.value = text
    textarea.style.position = 'fixed'
    textarea.style.opacity = '0'
    document.body.appendChild(textarea)
    textarea.select()
    const ok = document.execCommand('copy')
    document.body.removeChild(textarea)
    return ok
  } catch {
    return false
  }
}

export function randomPassword(): string {
  const charset = '23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz'
  const values = new Uint32Array(4)
  crypto.getRandomValues(values)
  return Array.from(values, (value) => charset[value % charset.length]).join('')
}

export function expiryStatus(expiresAt?: string | null): {
  text: string
  danger: boolean
  permanent: boolean
} {
  if (!expiresAt) {
    return { text: '永久有效', danger: false, permanent: true }
  }
  const date = new Date(expiresAt)
  if (Number.isNaN(date.getTime())) {
    return { text: '永久有效', danger: false, permanent: true }
  }
  if (date.getTime() <= Date.now()) {
    return { text: '已过期', danger: true, permanent: false }
  }
  return { text: formatDate(expiresAt), danger: false, permanent: false }
}

export interface ShareCopyInfo {
  title: string
  passwordEnabled: boolean
  password?: string | null
  expiresAt?: string | null
}

/**
 * 列表页「复制链接」与编辑弹窗「复制」共用的文本格式，保证两处输出一致。
 */
export function formatShareCopyText(share: ShareCopyInfo, url: string): string {
  return [
    `链接：${url}`,
    `分享标题：${share.title}`,
    `有效期限：${expiryStatus(share.expiresAt).text}`,
    `提取码：${share.passwordEnabled ? share.password || '****' : '无'}`,
  ].join('\n')
}
