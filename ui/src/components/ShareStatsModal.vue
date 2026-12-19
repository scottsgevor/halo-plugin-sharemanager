<script lang="ts" setup>
import { ref, watch } from 'vue'
import { Toast, VButton, VEmpty, VLoading, VModal, VSpace } from '@halo-dev/components'
import { getShareLink, getStats } from '@/api'
import type { ShareLinkVo, ShareStatsVo } from '@/types'
import { formatBytes, formatDate } from '@/utils'

const props = defineProps<{
  visible: boolean
  share?: ShareLinkVo | null
}>()

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
}>()

const loading = ref(false)
const stats = ref<ShareStatsVo | null>(null)
const itemPaths = ref<Record<string, string>>({})

watch(
  () => props.visible,
  async (visible) => {
    if (!visible || !props.share) {
      return
    }
    loading.value = true
    stats.value = null
    itemPaths.value = {}
    try {
      const [statsData, detail] = await Promise.all([
        getStats(props.share.name),
        getShareLink(props.share.name).catch(() => null),
      ])
      stats.value = statsData
      if (detail) {
        const map: Record<string, string> = {}
        for (const item of detail.items || []) {
          map[item.id] = item.path
        }
        itemPaths.value = map
      }
    } catch (e: any) {
      Toast.error(e?.response?.data?.detail || e?.message || '加载统计失败')
    } finally {
      loading.value = false
    }
  },
)

function close() {
  emit('update:visible', false)
}

function onModalVisibleChange(value: boolean) {
  if (!value) {
    close()
  }
}

function pathOf(itemId: string): string {
  return itemPaths.value[itemId] || itemId
}

function sizeText(size?: number | null): string {
  return formatBytes(size ?? null)
}
</script>

<template>
  <VModal
    :visible="visible"
    title="分享统计"
    :width="640"
    @update:visible="onModalVisibleChange"
  >
    <div v-if="loading" class="flex justify-center py-10">
      <VLoading />
    </div>
    <div v-else-if="stats" class="space-y-4">
      <div class="share-stats-grid grid rounded-xl bg-gray-50">
        <div class="flex min-w-0 flex-col items-center text-center">
          <div class="flex h-8 items-center justify-center text-2xl font-bold tabular-nums text-gray-900">
            {{ stats.accessCount }}
          </div>
          <div class="mt-1 text-xs text-gray-500">访问次数</div>
        </div>
        <div class="flex min-w-0 flex-col items-center text-center">
          <div class="flex h-8 items-center justify-center text-2xl font-bold tabular-nums text-gray-900">
            {{ stats.downloadCount }}
          </div>
          <div class="mt-1 text-xs text-gray-500">下载次数</div>
        </div>
        <div class="flex min-w-0 flex-col items-center text-center">
          <div class="share-stats-time flex h-8 items-center justify-center whitespace-nowrap tabular-nums font-medium text-gray-900">
            {{ formatDate(stats.lastAccessAt) }}
          </div>
          <div class="mt-1 text-xs text-gray-500">最近访问</div>
        </div>
        <div class="flex min-w-0 flex-col items-center text-center">
          <div class="flex h-8 items-center justify-center whitespace-nowrap tabular-nums text-sm font-medium text-gray-900">
            {{ sizeText(share?.totalSize) }}
          </div>
          <div class="mt-1 text-xs text-gray-500">分享大小</div>
        </div>
      </div>

      <div class="text-sm font-medium text-gray-700">文件下载统计</div>
      <VEmpty v-if="stats.files.length === 0" message="暂无下载记录" />
      <table v-else class="w-full text-sm">
        <thead>
          <tr class="border-b text-left text-gray-500">
            <th class="py-2 pr-3 font-medium">文件</th>
            <th class="w-24 py-2 pr-3 font-medium">下载次数</th>
            <th class="w-40 whitespace-nowrap py-2 font-medium">最近下载</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="file in stats.files"
            :key="file.itemId"
            class="border-b last:border-b-0"
          >
            <td class="break-all py-2 pr-3">{{ pathOf(file.itemId) }}</td>
            <td class="py-2 pr-3">{{ file.downloadCount }}</td>
            <td class="whitespace-nowrap tabular-nums py-2">{{ formatDate(file.lastDownloadAt) }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <template #footer>
      <div class="flex justify-end">
        <VSpace>
          <VButton @click="close">关闭</VButton>
        </VSpace>
      </div>
    </template>
  </VModal>
</template>

<style scoped>
@layer halo-plugins.sharemanager {
.share-stats-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 8px;
  padding: 12px;
}

.share-stats-time {
  font-size: 0.75rem;
  line-height: 1rem;
}

@media (min-width: 40rem) {
  .share-stats-grid {
    grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto minmax(0, 1fr);
    gap: 12px;
    padding: 16px;
  }

  .share-stats-time {
    font-size: 0.875rem;
    line-height: 1.25rem;
  }
}
}
</style>
