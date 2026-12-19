import { axiosInstance } from '@halo-dev/api-client'
import type {
  ListResult,
  ShareLinkDetail,
  ShareLinkVo,
  ShareStatsVo,
} from '@/types'
import type { ShareSortValue } from '../share-list-query'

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
  deleteShareAttachments: boolean
  protectImportedAttachments?: boolean
  autoCleanOrphanAttachments?: boolean
  zipDownloadEnabled?: boolean
  preferCustomDomain?: boolean
  trustedProxyCidrs?: string
}

export async function getConfig(): Promise<SharePrefixConfig> {
  const { data } = await axiosInstance.get(`${CONSOLE_API}/config`)
  return data
}

export interface ConfigUpdate {
  sharePrefix?: string
  attachmentPolicyName?: string
  deleteShareAttachments?: boolean
  trustedProxyCidrs?: string
  protectImportedAttachments?: boolean
  autoCleanOrphanAttachments?: boolean
  zipDownloadEnabled?: boolean
  preferCustomDomain?: boolean
}

export async function saveConfig(payload: ConfigUpdate): Promise<void> {
  // 走插件自身 Console API：服务端只合并 basic 组内对应字段，
  // 授权依据 sharemanager-role-manage，无需 Halo 插件管理权限
  await axiosInstance.put(`${CONSOLE_API}/config`, payload)
}

export async function listShareLinks(params: {
  page: number
  size: number
  keyword?: string
  enabled?: boolean
  expired?: boolean
  passwordEnabled?: boolean
  sort?: ShareSortValue
}): Promise<ListResult> {
  const query: Record<string, string | number | boolean> = {
    page: params.page,
    size: params.size,
  }
  const keyword = params.keyword?.trim()
  if (keyword) {
    query.keyword = keyword
  }
  if (params.enabled !== undefined) {
    query.enabled = params.enabled
  }
  if (params.expired !== undefined) {
    query.expired = params.expired
  }
  if (params.passwordEnabled !== undefined) {
    query.passwordEnabled = params.passwordEnabled
  }
  if (params.sort) {
    query.sort = params.sort
  }
  const { data } = await axiosInstance.get(`${CONSOLE_API}/sharelinks`, {
    params: query,
  })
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
  signal?: AbortSignal,
): Promise<ShareLinkVo> {
  const form = new FormData()
  files.forEach((file) => form.append('files', file))
  paths.forEach((path) => form.append('paths', path))
  const { data } = await axiosInstance.post(
    `${CONSOLE_API}/sharelinks/${encodeURIComponent(name)}/upload`,
    form,
    {
      signal,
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
