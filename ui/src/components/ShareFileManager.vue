<script lang="ts" setup>
import { ref } from 'vue'
import { Dialog, Toast, VButton, VSpace } from '@halo-dev/components'
import type { AttachmentLike } from '@halo-dev/ui-shared'
import { importAttachments, removeItem, uploadFiles, uploadZip } from '@/api'
import type { ShareItem } from '@/types'
import { planBatches } from '@/upload-batches'
import { formatBytes } from '@/utils'

const props = defineProps<{
  shareName: string
  items: ShareItem[]
  deleteAttachments: boolean
}>()

const emit = defineEmits<{
  (e: 'refresh'): void
}>()

const uploading = ref(false)
const progress = ref(0)
const progressLabel = ref('')
const attachmentVisible = ref(false)
const totalFiles = ref(0)
const doneFiles = ref(0)
const abortController = ref<AbortController | null>(null)

function cancelUpload() {
  abortController.value?.abort()
}

const fileInput = ref<HTMLInputElement>()
const folderInput = ref<HTMLInputElement>()
const zipInput = ref<HTMLInputElement>()

function pickFiles() {
  fileInput.value?.click()
}

function pickFolder() {
  folderInput.value?.click()
}

function pickZip() {
  zipInput.value?.click()
}

async function onFilesSelected(event: Event) {
  const input = event.target as HTMLInputElement
  const files = Array.from(input.files || [])
  input.value = ''
  if (!files.length) {
    return
  }
  await doUpload(files, files.map((file) => file.name))
}

async function onFolderSelected(event: Event) {
  const input = event.target as HTMLInputElement
  const files = Array.from(input.files || [])
  input.value = ''
  if (!files.length) {
    return
  }
  const paths = files.map((file) => (file as any).webkitRelativePath || file.name)
  await doUpload(files, paths)
}

async function doUpload(files: File[], paths: string[]) {
  const batches = planBatches(files, paths)
  uploading.value = true
  totalFiles.value = files.length
  doneFiles.value = 0
  progress.value = 0
  const controller = new AbortController()
  abortController.value = controller
  try {
    for (const batch of batches) {
      if (controller.signal.aborted) {
        break
      }
      const start = doneFiles.value + 1
      const end = doneFiles.value + batch.files.length
      const range = start === end ? `第 ${start} 个` : `第 ${start}-${end} 个`
      progressLabel.value = `已完成 ${doneFiles.value}/${totalFiles.value}，正在上传${range}…`
      await uploadFiles(
        props.shareName,
        batch.files,
        batch.paths,
        (pct) => {
          // 批内按字节占比平滑折算总进度，避免大文件或首批未完成时停在 0%
          progress.value = Math.round(
            ((doneFiles.value + batch.files.length * (pct / 100)) / totalFiles.value) * 100,
          )
        },
        controller.signal,
      )
      doneFiles.value += batch.files.length
      progress.value = Math.round((doneFiles.value / totalFiles.value) * 100)
    }
    if (controller.signal.aborted) {
      Toast.warning(
        `已取消：成功上传 ${doneFiles.value} 个，剩余 ${totalFiles.value - doneFiles.value} 个未上传`,
      )
    } else {
      Toast.success(`已上传 ${files.length} 个文件`)
    }
  } catch (e: any) {
    if (controller.signal.aborted) {
      Toast.warning(
        `已取消：成功上传 ${doneFiles.value} 个，剩余 ${totalFiles.value - doneFiles.value} 个未上传`,
      )
    } else {
      const reason = e?.response?.data?.detail || e?.message || '未知错误'
      Toast.error(
        `上传中断：已成功 ${doneFiles.value} 个，剩余 ${totalFiles.value - doneFiles.value} 个未上传。失败原因：${reason}`,
      )
    }
  } finally {
    uploading.value = false
    abortController.value = null
    totalFiles.value = 0
    doneFiles.value = 0
    progress.value = 0
    progressLabel.value = ''
    // 队列结束或中止后统一刷新一次，父组件会重取完整 detail
    emit('refresh')
  }
}

async function onZipSelected(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) {
    return
  }
  uploading.value = true
  progress.value = 0
  progressLabel.value = `正在上传并解压 ${file.name}…`
  try {
    await uploadZip(props.shareName, file, (percent) => {
      progress.value = percent
    })
    Toast.success('ZIP 已解压导入')
    emit('refresh')
  } catch (e: any) {
    Toast.error(e?.response?.data?.detail || e?.message || 'ZIP 导入失败')
  } finally {
    uploading.value = false
    progress.value = 0
    progressLabel.value = ''
  }
}

/**
 * AttachmentLike = Attachment | AttachmentSimple | string；只有完整 Attachment
 * 携带 metadata.name。AttachmentSimple 与 URL 字符串无法作为引用导入。
 */
function attachmentName(like: AttachmentLike): string | undefined {
  if (typeof like === 'string' || !('metadata' in like)) {
    return undefined
  }
  return like.metadata?.name
}

async function onAttachmentSelect(attachments: AttachmentLike[]) {
  const names = Array.from(
    new Set(
      (attachments || [])
        .map((attachment) => attachmentName(attachment))
        .filter((name): name is string => !!name),
    ),
  )
  if (!names.length) {
    Toast.warning('所选内容无法作为附件导入，请从附件库中选择已有附件')
    return
  }
  uploading.value = true
  progressLabel.value = `正在关联 ${names.length} 个附件…`
  try {
    await importAttachments(props.shareName, names)
    Toast.success('附件已导入')
    emit('refresh')
  } catch (e: any) {
    Toast.error(e?.response?.data?.detail || e?.message || '附件导入失败')
  } finally {
    uploading.value = false
    progressLabel.value = ''
  }
}

function confirmRemove(item: ShareItem) {
  const isReference = item.sourceType === 'ATTACHMENT'
  // 引用始终只移除引用；本插件上传的文件按全局开关决定删或留
  const keepsFile = isReference || !props.deleteAttachments
  Dialog.warning({
    title: keepsFile ? '移除条目' : '删除文件',
    description: isReference
      ? `确定从分享中移除「${item.path}」的引用吗？原附件仍会保留在附件库。`
      : keepsFile
        ? `确定从分享中移除「${item.path}」吗？附件会保留在附件库中（变为未分组）。`
        : `确定从分享中移除「${item.path}」吗？该文件将从附件库删除。`,
    confirmType: 'danger',
    confirmText: keepsFile ? '移除' : '删除',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await removeItem(props.shareName, item.id)
        Toast.success(keepsFile ? '已移除条目，附件已保留' : '已删除')
        emit('refresh')
      } catch (e: any) {
        Toast.error(e?.response?.data?.detail || e?.message || '操作失败')
      }
    },
  })
}
</script>

<template>
  <div class="space-y-3">
    <div class="flex items-center justify-between gap-3">
      <VSpace>
        <VButton size="sm" :disabled="uploading" @click="pickFiles">
          上传文件
        </VButton>
        <VButton size="sm" :disabled="uploading" @click="pickFolder">
          上传文件夹
        </VButton>
        <VButton size="sm" :disabled="uploading" @click="pickZip">
          上传 ZIP（解压）
        </VButton>
        <VButton size="sm" :disabled="uploading" @click="attachmentVisible = true">
          从附件库导入
        </VButton>
      </VSpace>
      <span class="shrink-0 text-xs text-gray-400">
        共 {{ items.length }} 个文件
      </span>
    </div>

    <input
      ref="fileInput"
      type="file"
      multiple
      style="display: none"
      @change="onFilesSelected"
    />
    <input
      ref="folderInput"
      type="file"
      multiple
      webkitdirectory
      style="display: none"
      @change="onFolderSelected"
    />
    <input
      ref="zipInput"
      type="file"
      accept=".zip"
      style="display: none"
      @change="onZipSelected"
    />

    <div v-if="uploading" class="flex items-center gap-3 text-xs text-gray-500">
      <div class="h-1.5 flex-1 overflow-hidden rounded-full bg-gray-100">
        <div
          class="h-full rounded-full bg-blue-500 transition-all"
          :style="{ width: progress + '%' }"
        ></div>
      </div>
      <span class="shrink-0">{{ progressLabel }}</span>
      <button
        v-if="abortController"
        type="button"
        class="shrink-0 text-xs text-red-600 hover:text-red-700"
        @click="cancelUpload"
      >
        取消
      </button>
    </div>

    <div
      v-if="items.length === 0"
      class="rounded-lg border border-dashed border-gray-200 py-6 text-center text-sm text-gray-400"
    >
      还没有文件，使用上方按钮添加
    </div>
    <div v-else class="max-h-64 overflow-y-auto rounded-lg border">
      <div
        v-for="item in items"
        :key="item.id"
        class="flex items-center gap-3 border-b px-3 py-2 text-sm last:border-b-0 hover:bg-gray-50"
      >
        <span class="min-w-0 flex-1 break-all" :title="item.path">
          {{ item.path }}
        </span>
        <span class="shrink-0 text-xs text-gray-400">
          {{ formatBytes(item.size) }}
        </span>
        <button
          type="button"
          class="shrink-0 text-xs text-red-600 hover:text-red-700"
          @click="confirmRemove(item)"
        >
          移除
        </button>
      </div>
    </div>

    <!-- 官方组件无 visible prop：使用 v-if + @close（与 AttachmentInput 用法一致），
         否则关闭后 attachmentVisible 仍为 true，二次打开失效 -->
    <AttachmentSelectorModal
      v-if="attachmentVisible"
      :max="100"
      @select="onAttachmentSelect"
      @close="attachmentVisible = false"
    />
  </div>
</template>
