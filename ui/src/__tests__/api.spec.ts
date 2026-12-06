import { beforeEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({ get: vi.fn(), put: vi.fn() }))

vi.mock('@halo-dev/api-client', () => ({
  axiosInstance: { get: mocks.get, put: mocks.put },
}))

import { saveAttachmentPolicy } from '../api'

describe('saveAttachmentPolicy', () => {
  beforeEach(() => {
    mocks.get.mockReset()
    mocks.put.mockReset()
  })

  it('preserves current basic config and only overwrites policy', async () => {
    mocks.get.mockResolvedValue({
      data: { basic: { sharePrefix: 'public/share' }, other: { kept: true } },
    })
    mocks.put.mockResolvedValue({})

    await saveAttachmentPolicy('s3-policy')

    expect(mocks.put).toHaveBeenCalledWith(
      '/apis/api.console.halo.run/v1alpha1/plugins/sharemanager/json-config',
      {
        basic: { sharePrefix: 'public/share', attachmentPolicyName: 's3-policy' },
        other: { kept: true },
      },
    )
  })

  it('handles empty current config', async () => {
    mocks.get.mockResolvedValue({ data: null })
    mocks.put.mockResolvedValue({})

    await saveAttachmentPolicy('default-policy')

    expect(mocks.put).toHaveBeenCalledWith(
      '/apis/api.console.halo.run/v1alpha1/plugins/sharemanager/json-config',
      { basic: { attachmentPolicyName: 'default-policy' } },
    )
  })
})
