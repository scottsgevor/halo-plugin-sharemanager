import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import { describe, expect, it, vi } from 'vitest'

const templatePath = fileURLToPath(
  new URL('../../../src/main/resources/templates/share.html', import.meta.url),
)

function extractProbeAndDownload(): string {
  const html = readFileSync(templatePath, 'utf8')
  const match = html.match(/async function probeAndDownload\(event, link\) \{[\s\S]*?\n  \}/)
  if (!match) {
    throw new Error('probeAndDownload not found in share.html')
  }
  return match[0]
}

function createHarness(fetchImpl: ReturnType<typeof vi.fn>) {
  const location = { href: '' }
  const handleAuthError = vi.fn((status: number) => status === 401 || status === 403)
  const setFilesMessage = vi.fn()
  const responseErrorMessage = vi.fn(async (_resp: unknown, fallback: string) => fallback)
  const sandbox = {
    window: { location, AbortController },
    AbortController,
    fetch: fetchImpl,
    handleAuthError,
    setFilesMessage,
    responseErrorMessage,
  }
  const fn = vm.runInNewContext(`(${extractProbeAndDownload()})`, sandbox) as (
    event: { preventDefault: () => void },
    link: { href: string },
  ) => Promise<void>
  return { fn, location, handleAuthError, setFilesMessage, responseErrorMessage }
}

describe('share page probeAndDownload', () => {
  it('uses redirect: manual and triggers download on opaqueredirect (S3/OSS 302)', async () => {
    const fetchMock = vi.fn().mockResolvedValue({
      type: 'opaqueredirect',
      status: 0,
      ok: false,
    })
    const { fn, location, handleAuthError, setFilesMessage } = createHarness(fetchMock)
    const preventDefault = vi.fn()

    await fn({ preventDefault }, { href: '/apis/api.sharemanager.foliagepeer.cn/v1alpha1/sharelinks/abc/files/1/download' })

    expect(preventDefault).toHaveBeenCalledOnce()
    expect(fetchMock).toHaveBeenCalledWith(
      '/apis/api.sharemanager.foliagepeer.cn/v1alpha1/sharelinks/abc/files/1/download',
      expect.objectContaining({ method: 'HEAD', redirect: 'manual' }),
    )
    expect(handleAuthError).not.toHaveBeenCalled()
    expect(setFilesMessage).not.toHaveBeenCalled()
    expect(location.href).toBe(
      '/apis/api.sharemanager.foliagepeer.cn/v1alpha1/sharelinks/abc/files/1/download',
    )
  })

  it('triggers download on explicit 302 response without showing error', async () => {
    const fetchMock = vi.fn().mockResolvedValue({
      type: 'basic',
      status: 302,
      ok: false,
    })
    const { fn, location, handleAuthError, setFilesMessage } = createHarness(fetchMock)

    await fn({ preventDefault: vi.fn() }, { href: '/download/remote' })

    expect(handleAuthError).not.toHaveBeenCalled()
    expect(setFilesMessage).not.toHaveBeenCalled()
    expect(location.href).toBe('/download/remote')
  })

  it('still handles 401/403 auth errors without starting download', async () => {
    const fetchMock = vi.fn().mockResolvedValue({
      type: 'basic',
      status: 403,
      ok: false,
    })
    const { fn, location, handleAuthError } = createHarness(fetchMock)

    await fn({ preventDefault: vi.fn() }, { href: '/download/locked' })

    expect(handleAuthError).toHaveBeenCalledWith(403)
    expect(location.href).toBe('')
  })

  it('shows error message on 404 without starting download', async () => {
    const fetchMock = vi.fn().mockResolvedValue({
      type: 'basic',
      status: 404,
      ok: false,
    })
    const { fn, location, setFilesMessage } = createHarness(fetchMock)

    await fn({ preventDefault: vi.fn() }, { href: '/download/missing' })

    expect(setFilesMessage).toHaveBeenCalledWith('下载失败（404）', true)
    expect(location.href).toBe('')
  })
})
