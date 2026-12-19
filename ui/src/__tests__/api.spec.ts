import { beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn(), post: vi.fn() }))

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: mocks.get, put: mocks.put, post: mocks.post },
}))

import { listShareLinks, saveConfig, uploadFiles } from '../api'

const API_BASE = '/apis/console.api.sharemanager.foliagepeer.cn/v1alpha1'
const CONFIG_URL = `${API_BASE}/config`
const UPLOAD_URL = `${API_BASE}/sharelinks/share01/upload`

describe('saveConfig', () => {
  beforeEach(() => {
    mocks.get.mockReset()
    mocks.put.mockReset()
    mocks.post.mockReset()
  })

  it('writes the policy through the plugin config endpoint', async () => {
    mocks.put.mockResolvedValue({})

    await saveConfig({ attachmentPolicyName: 's3-policy' })

    expect(mocks.put).toHaveBeenCalledWith(CONFIG_URL, {
      attachmentPolicyName: 's3-policy',
    })
    expect(mocks.get).not.toHaveBeenCalled()
  })

  it('supports clearing the policy', async () => {
    mocks.put.mockResolvedValue({})

    await saveConfig({ attachmentPolicyName: '' })

    expect(mocks.put).toHaveBeenCalledWith(CONFIG_URL, {
      attachmentPolicyName: '',
    })
  })

  it('writes the delete-share-attachments option', async () => {
    mocks.put.mockResolvedValue({})

    await saveConfig({ deleteShareAttachments: false })

    expect(mocks.put).toHaveBeenCalledWith(CONFIG_URL, {
      deleteShareAttachments: false,
    })
  })
})

describe('listShareLinks', () => {
  beforeEach(() => {
    mocks.get.mockReset()
  })

  it('passes optional filter and sort params', async () => {
    mocks.get.mockResolvedValue({ data: { items: [], total: 0, page: 1, size: 20 } })

    await listShareLinks({
      page: 2,
      size: 50,
      keyword: ' 标题 ',
      enabled: false,
      expired: true,
      passwordEnabled: false,
      sort: 'expiresAt,asc',
    })

    expect(mocks.get).toHaveBeenCalledWith(`${API_BASE}/sharelinks`, {
      params: {
        page: 2,
        size: 50,
        keyword: '标题',
        enabled: false,
        expired: true,
        passwordEnabled: false,
        sort: 'expiresAt,asc',
      },
    })
  })

  it('omits undefined and blank optional params', async () => {
    mocks.get.mockResolvedValue({ data: { items: [], total: 0, page: 1, size: 20 } })

    await listShareLinks({ page: 1, size: 20, keyword: '   ' })

    expect(mocks.get).toHaveBeenCalledWith(`${API_BASE}/sharelinks`, {
      params: { page: 1, size: 20 },
    })
  })

  it('keeps boolean filter false values when present', async () => {
    mocks.get.mockResolvedValue({ data: { items: [], total: 0, page: 1, size: 20 } })

    await listShareLinks({
      page: 1,
      size: 20,
      enabled: true,
      expired: false,
      passwordEnabled: false,
    })

    expect(mocks.get).toHaveBeenCalledWith(`${API_BASE}/sharelinks`, {
      params: {
        page: 1,
        size: 20,
        enabled: true,
        expired: false,
        passwordEnabled: false,
      },
    })
  })
})

describe('uploadFiles', () => {
  beforeEach(() => {
    mocks.get.mockReset()
    mocks.put.mockReset()
    mocks.post.mockReset()
  })

  it('uploadFilesPostsAllFilesInOneForm', async () => {
    mocks.post.mockResolvedValue({ data: { name: 'share01' } })
    const files = [new File(['a'], 'a.txt'), new File(['b'], 'b.txt')]

    await uploadFiles('share01', files, ['dir/a.txt', 'dir/b.txt'])

    expect(mocks.post).toHaveBeenCalledTimes(1)
    const [url, form, options] = mocks.post.mock.calls[0]
    expect(url).toBe(UPLOAD_URL)
    expect(form).toBeInstanceOf(FormData)
    const data = form as FormData
    expect(data.getAll('files').map((file) => (file as File).name))
      .toEqual(['a.txt', 'b.txt'])
    expect(data.getAll('paths')).toEqual(['dir/a.txt', 'dir/b.txt'])
    expect(options.onUploadProgress).toBeTypeOf('function')
  })

  it('uploadFilesPassesAbortSignal', async () => {
    mocks.post.mockResolvedValue({ data: { name: 'share01' } })
    const controller = new AbortController()

    await uploadFiles('share01', [new File(['a'], 'a.txt')], ['a.txt'],
      undefined, controller.signal)

    expect(mocks.post.mock.calls[0][2].signal).toBe(controller.signal)
  })

  it('uploadFilesOmitsSignalWhenAbsent', async () => {
    mocks.post.mockResolvedValue({ data: { name: 'share01' } })

    await uploadFiles('share01', [new File(['a'], 'a.txt')], ['a.txt'])

    expect(mocks.post.mock.calls[0][2].signal).toBeUndefined()
  })
})
