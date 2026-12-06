import { beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn() }))

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: mocks.get, put: mocks.put },
}))

import { saveConfig } from '../api'

const CONFIG_URL = '/apis/console.api.sharemanager.foliagepeer.cn/v1alpha1/config'

describe('saveConfig', () => {
  beforeEach(() => {
    mocks.get.mockReset()
    mocks.put.mockReset()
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
