export interface ShareItem {
  id: string
  path: string
  size?: number
  mediaType?: string
  sourceType?: string
  sourceName?: string
  attachmentName?: string
  policyName?: string
}

export interface ShareLinkVo {
  name: string
  title: string
  description?: string
  slug: string
  passwordEnabled: boolean
  password?: string
  expiresAt?: string
  enabled: boolean
  itemCount: number
  totalSize: number
  createdAt?: string
  accessCount: number
  downloadCount: number
  lastAccessAt?: string
}

export interface ShareLinkDetail extends ShareLinkVo {
  items: ShareItem[]
}

export interface ListResult {
  items: ShareLinkVo[]
  total: number
  page: number
  size: number
}

export interface FileStatVo {
  itemId: string
  downloadCount: number
  lastDownloadAt?: string
}

export interface ShareStatsVo {
  name: string
  accessCount: number
  downloadCount: number
  lastAccessAt?: string
  files: FileStatVo[]
}

export interface AttachmentSimpleLike {
  url: string
  mediaType?: string
  alt?: string
  caption?: string
}

export interface AttachmentObjectLike {
  name?: string
  metadata?: { name?: string }
  spec?: { displayName?: string; size?: number; mediaType?: string }
}

/**
 * 与 Halo @halo-dev/ui-shared 的 AttachmentLike 对齐：
 * 完整 Attachment 对象（metadata.name）/ 简易对象 / URL 字符串。
 */
export type AttachmentLike = string | AttachmentSimpleLike | AttachmentObjectLike
