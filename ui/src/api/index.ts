import { axiosInstance } from '@halo-dev/api-client'
import type {
  ListResult,
  ShareLinkDetail,
  ShareLinkVo,
  ShareStatsVo,
} from '@/types'

export const CONSOLE_API = '/apis/console.api.sharemanager.foliagepeer.cn/v1alpha1'

export interface ShareAttributes {
  title: string
  description?: string
  slug?: string
  passwordEnabled: boolean
  password?: string
  expiresAt?: string | null
  enabled: boolean
}

export interface PolicyOption {
  name: string
  displayName: string
}

export interface SharePrefixConfig {
  sharePrefix: string
  configuredPrefix: string
  valid: boolean
  attachmentPolicy: string
  availablePolicies: PolicyOption[]
}

export async function getConfig(): Promise<SharePrefixConfig> {
  const { data } = await axiosInstance.get(`${CONSOLE_API}/config`)
  return data
}

export async function saveAttachmentPolicy(
  attachmentPolicyName: string,
): Promise<void> {
  // json-config 为全量替换语义：先读取当前配置，仅覆盖 attachmentPolicyName，
  // 避免用本地缓存的 sharePrefix 静默回滚设置页刚修改的前缀
  const url = '/apis/api.console.halo.run/v1alpha1/plugins/sharemanager/json-config'
  const { data } = await axiosInstance.get(url)
  const current = data || {}
  const basic = { ...(current.basic || {}), attachmentPolicyName }
  await axiosInstance.put(url, { ...current, basic })
}

export async function getMyUiPermissions(): Promise<string[]> {
  const { data } = await axiosInstance.get(
    '/apis/uc.api.halo.run/v1alpha1/users/-/permissions',
  )
  return data.uiPermissions || []
}

export async function listShareLinks(params: {
  page: number
  size: number
  keyword?: string
}): Promise<ListResult> {
  const { data } = await axiosInstance.get(`${CONSOLE_API}/sharelinks`, { params })
  return data
}

export async function getShareLink(name: string): Promise<ShareLinkDetail> {
  const { data } = await axiosInstance.get(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}`,
  )
  return data
}

export async function createShareLink(payload: ShareAttributes): Promise<ShareLinkVo> {
  const { data } = await axiosInstance.post(`${CONSOLE_API}/sharelinks`, payload)
  return data
}

export async function updateShareLink(
  name: string,
  payload: ShareAttributes,
): Promise<ShareLinkVo> {
  const { data } = await axiosInstance.put(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}`,
    payload,
  )
  return data
}

export async function deleteShareLink(name: string): Promise<void> {
  await axiosInstance.delete(`${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}`)
}

export async function uploadFiles(
  name: string,
  files: File[],
  paths: string[],
  onProgress?: (percent: number) => void,
): Promise<ShareLinkVo> {
  const form = new FormData()
  files.forEach((file) => form.append('files', file))
  paths.forEach((path) => form.append('paths', path))
  const { data } = await axiosInstance.post(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}/upload`,
    form,
    {
      onUploadProgress: (event) => {
        if (onProgress && event.total) {
          onProgress(Math.round((event.loaded / event.total) * 100))
        }
      },
    },
  )
  return data
}

export async function uploadZip(
  name: string,
  file: File,
  onProgress?: (percent: number) => void,
): Promise<ShareLinkVo> {
  const form = new FormData()
  form.append('file', file)
  const { data } = await axiosInstance.post(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}/unzip`,
    form,
    {
      onUploadProgress: (event) => {
        if (onProgress && event.total) {
          onProgress(Math.round((event.loaded / event.total) * 100))
        }
      },
    },
  )
  return data
}

export async function importAttachments(
  name: string,
  attachmentNames: string[],
): Promise<ShareLinkVo> {
  const { data } = await axiosInstance.post(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}/import`,
    { attachmentNames },
  )
  return data
}

export async function removeItem(name: string, itemId: string): Promise<ShareLinkVo> {
  const { data } = await axiosInstance.delete(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}/items/${encodeURIComponent(itemId)}`,
  )
  return data
}

export async function getStats(name: string): Promise<ShareStatsVo> {
  const { data } = await axiosInstance.get(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}/stats`,
  )
  return data
}
