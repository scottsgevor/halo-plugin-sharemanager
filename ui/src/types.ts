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
  totalAll?: number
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
