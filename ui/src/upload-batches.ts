/** 单批最多文件数：降低 appendItems 次数，同时保留可接受的取消粒度。 */
export const MAX_FILES_PER_BATCH = 10
/** 单批体积上限：9MB，为 multipart 头/边界留余量（常见反代限制 10MB）。 */
export const MAX_BYTES_PER_BATCH = 9 * 1024 * 1024

export interface UploadBatch {
  files: File[]
  paths: string[]
}

/** 按「最多 10 个」与「累计不超过 9MB」双阈值切批；单文件 ≥ 9MB 独立成批。 */
export function planBatches(files: File[], paths: string[]): UploadBatch[] {
  const batches: UploadBatch[] = []
  let cur: File[] = []
  let curPaths: string[] = []
  let curBytes = 0
  const flush = () => {
    if (cur.length) {
      batches.push({ files: cur, paths: curPaths })
      cur = []
      curPaths = []
      curBytes = 0
    }
  }
  for (let i = 0; i < files.length; i++) {
    const file = files[i]!
    const path = paths[i] ?? file.name
    if (cur.length >= MAX_FILES_PER_BATCH || curBytes + file.size > MAX_BYTES_PER_BATCH) {
      flush()
    }
    cur.push(file)
    curPaths.push(path)
    curBytes += file.size
    if (file.size >= MAX_BYTES_PER_BATCH) {
      flush()
    }
  }
  flush()
  return batches
}
