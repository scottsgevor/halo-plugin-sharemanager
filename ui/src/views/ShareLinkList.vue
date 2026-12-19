<script lang="ts" setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Dialog,
  IconAddCircle,
  IconDatabase2Line,
  IconLink,
  IconRefreshLine,
  IconSettings,
  Toast,
  VAlert,
  VButton,
  VCard,
  VDropdownDivider,
  VDropdownItem,
  VEmpty,
  VEntity,
  VEntityContainer,
  VEntityField,
  VLoading,
  VModal,
  VPageHeader,
  VPagination,
  VSpace,
  VStatusDot,
  VSwitch,
  VTag,
} from '@halo-dev/components'
import { ucApiClient } from '@halo-dev/api-client'
import { utils } from '@halo-dev/ui-shared'
import ShareLinkFormModal from '@/components/ShareLinkFormModal.vue'
import ShareSettingsModal from '@/components/ShareSettingsModal.vue'
import ShareStatsModal from '@/components/ShareStatsModal.vue'
import {
  deleteShareLink,
  getConfig,
  getShareLink,
  listShareLinks,
  saveConfig,
  updateShareLink,
} from '@/api'
import type { PolicyOption, SharePrefixConfig } from '@/api'
import type { ShareLinkVo } from '@/types'
import {
  buildRouteQuery,
  parseRouteQuery,
  sameShareListState,
  serializeQuery,
  toListParams,
  toShareBooleanFilter,
  toShareSortValue,
} from '@/share-list-query'
import type {
  ShareBooleanFilter,
  ShareListQueryState,
  ShareSortValue,
} from '@/share-list-query'
import {
  buildShareUrl,
  copyText,
  expiryStatus,
  formatBytes,
  formatShareCopyText,
} from '@/utils'

const route = useRoute()
const router = useRouter()
const initialQuery = parseRouteQuery(route.query as Record<string, unknown>)

const loading = ref(false)
const initialized = ref(false)
const items = ref<ShareLinkVo[]>([])
const total = ref(0)
const totalAll = ref(0)
const appliedHasFilter = ref(false)
const page = ref(initialQuery.page)
const size = ref(initialQuery.size)
const keyword = ref(initialQuery.keyword)
const enabledFilter = ref<ShareBooleanFilter | undefined>(initialQuery.enabled)
const expiredFilter = ref<ShareBooleanFilter | undefined>(initialQuery.expired)
const passwordFilter = ref<ShareBooleanFilter | undefined>(
  initialQuery.passwordEnabled,
)
const sort = ref<ShareSortValue | undefined>(initialQuery.sort)
const sharePrefix = ref('share')
const canManage = ref(false)

const hasFilter = computed(
  () =>
    keyword.value.trim() !== '' ||
    enabledFilter.value !== undefined ||
    expiredFilter.value !== undefined ||
    passwordFilter.value !== undefined,
)
const hasActiveConditions = computed(
  () => hasFilter.value || sort.value !== undefined,
)

const enabledOptions = [
  { label: '全部' },
  { label: '启用中', value: 'true' },
  { label: '已停用', value: 'false' },
]
const expiredOptions = [
  { label: '全部' },
  { label: '未过期', value: 'false' },
  { label: '已过期', value: 'true' },
]
const passwordOptions = [
  { label: '全部' },
  { label: '有提取码', value: 'true' },
  { label: '无提取码', value: 'false' },
]
const sortOptions = [
  { label: '最新创建（默认）' },
  { label: '最早创建', value: 'createdAt,asc' },
  { label: '到期时间：近→远（永久有效排最后）', value: 'expiresAt,asc' },
  { label: '到期时间：远→近（永久有效排最前）', value: 'expiresAt,desc' },
  { label: '标题：A→Z', value: 'title,asc' },
  { label: '标题：Z→A', value: 'title,desc' },
]

const MANAGE_PERMISSION = 'plugin:sharemanager:share:manage'

const formVisible = ref(false)
const editingName = ref<string | null>(null)
const statsVisible = ref(false)
const statsTarget = ref<ShareLinkVo | null>(null)
const settingVisible = ref(false)
const policyVisible = ref(false)
const policySaving = ref(false)
const policies = ref<PolicyOption[]>([])
const selectedPolicy = ref('')
const deleteAttachments = ref(true)
const draftPolicy = ref('')
const draftDeleteAttachments = ref(true)

const policyOptions = computed(() => [
  { label: '（未选择）', value: '' },
  ...policies.value.map((policy) => ({
    label: `${policy.displayName}（${policy.name}）`,
    value: policy.name,
  })),
])

const SEARCH_DEBOUNCE_MS = 300
let searchTimer: ReturnType<typeof setTimeout> | undefined
let requestSeq = 0

function cancelKeywordTimer() {
  if (searchTimer !== undefined) {
    clearTimeout(searchTimer)
    searchTimer = undefined
  }
}

function currentQueryState(): ShareListQueryState {
  return {
    keyword: keyword.value,
    page: page.value,
    size: size.value,
    enabled: enabledFilter.value,
    expired: expiredFilter.value,
    passwordEnabled: passwordFilter.value,
    sort: sort.value,
  }
}

function syncRouteQuery() {
  const nextQuery = buildRouteQuery(
    currentQueryState(),
    route.query as Record<string, unknown>,
  )
  if (
    serializeQuery(route.query as Record<string, unknown>) ===
    serializeQuery(nextQuery)
  ) {
    return
  }
  router.replace({ query: nextQuery as any }).catch(() => undefined)
}

function onKeywordInput(value: unknown) {
  keyword.value = typeof value === 'string' ? value : ''
  cancelKeywordTimer()
  searchTimer = setTimeout(() => {
    searchTimer = undefined
    page.value = 1
    syncRouteQuery()
    load()
  }, SEARCH_DEBOUNCE_MS)
}

function resetPageAndReload() {
  cancelKeywordTimer()
  page.value = 1
  syncRouteQuery()
  load()
}

function onEnabledChange(value: unknown) {
  enabledFilter.value = toShareBooleanFilter(value)
  resetPageAndReload()
}

function onExpiredChange(value: unknown) {
  expiredFilter.value = toShareBooleanFilter(value)
  resetPageAndReload()
}

function onPasswordChange(value: unknown) {
  passwordFilter.value = toShareBooleanFilter(value)
  resetPageAndReload()
}

function onSortChange(value: unknown) {
  sort.value = toShareSortValue(value)
  resetPageAndReload()
}

function resetFilters() {
  cancelKeywordTimer()
  keyword.value = ''
  enabledFilter.value = undefined
  expiredFilter.value = undefined
  passwordFilter.value = undefined
  sort.value = undefined
  page.value = 1
  syncRouteQuery()
  load()
}

function onPageChange() {
  cancelKeywordTimer()
  syncRouteQuery()
  load()
}

function applyRouteQuery(query: Record<string, unknown>) {
  const parsed = parseRouteQuery(query)
  if (sameShareListState(parsed, currentQueryState())) {
    return
  }
  cancelKeywordTimer()
  keyword.value = parsed.keyword
  enabledFilter.value = parsed.enabled
  expiredFilter.value = parsed.expired
  passwordFilter.value = parsed.passwordEnabled
  sort.value = parsed.sort
  page.value = parsed.page
  size.value = parsed.size
  load()
}

watch(
  () => route.query,
  (query) => {
    applyRouteQuery(query as Record<string, unknown>)
  },
)

onBeforeUnmount(cancelKeywordTimer)

function applyConfig(config: SharePrefixConfig) {
  sharePrefix.value = config.sharePrefix || 'share'
  policies.value = config.availablePolicies || []
  selectedPolicy.value = config.attachmentPolicy || ''
  deleteAttachments.value = config.deleteShareAttachments !== false
  if (config.valid === false) {
    Toast.warning(
      `设置的前缀「${config.configuredPrefix}」无效，实际使用 /${sharePrefix.value}/`,
    )
  }
}

async function ensureConfig() {
  if (initialized.value) {
    return
  }
  initialized.value = true
  // 配置与权限互不依赖，并行请求减少首屏一次串行往返
  const [config, manage] = await Promise.all([
    getConfig().catch(() => null),
    resolveCanManage(),
  ])
  if (config) {
    applyConfig(config)
  } else {
    sharePrefix.value = 'share'
  }
  canManage.value = manage
}

/**
 * 优先使用官方 utils.permission（支持超级管理员 `*` 通配）；
 * 插件加载早于 setupUserPermissions 时权限尚未注入，回退到官方 API 查询。
 */
async function resolveCanManage(): Promise<boolean> {
  try {
    return utils.permission.has([MANAGE_PERMISSION])
  } catch {
    // fall through
  }
  try {
    const { data } = await ucApiClient.user.currentUser.getMyPermissions()
    const permissions = data?.uiPermissions || []
    return permissions.includes('*') || permissions.includes(MANAGE_PERMISSION)
  } catch {
    return false
  }
}

async function load() {
  const seq = ++requestSeq
  loading.value = true
  try {
    await ensureConfig()
    if (seq !== requestSeq) {
      return
    }
    const params = toListParams(currentQueryState())
    const requestHasFilter =
      params.keyword !== undefined ||
      params.enabled !== undefined ||
      params.expired !== undefined ||
      params.passwordEnabled !== undefined
    const result = await listShareLinks(params)
    if (seq !== requestSeq) {
      return
    }
    items.value = result.items || []
    total.value = result.total || 0
    totalAll.value = result.totalAll ?? total.value
    appliedHasFilter.value = requestHasFilter
  } catch (e: any) {
    if (seq === requestSeq) {
      Toast.error(e?.response?.data?.detail || e?.message || '加载失败')
    }
  } finally {
    if (seq === requestSeq) {
      loading.value = false
    }
  }
}

function openCreate() {
  editingName.value = null
  formVisible.value = true
}

function openEdit(item: ShareLinkVo) {
  editingName.value = item.name
  formVisible.value = true
}

function openStats(item: ShareLinkVo) {
  statsTarget.value = item
  statsVisible.value = true
}

function openSettings() {
  settingVisible.value = true
}

function openPolicy() {
  draftPolicy.value = selectedPolicy.value
  draftDeleteAttachments.value = deleteAttachments.value
  policyVisible.value = true
}

async function savePolicy() {
  policySaving.value = true
  try {
    await saveConfig({
      attachmentPolicyName: draftPolicy.value,
      deleteShareAttachments: draftDeleteAttachments.value,
    })
    selectedPolicy.value = draftPolicy.value
    deleteAttachments.value = draftDeleteAttachments.value
    Toast.success('设置已保存')
    policyVisible.value = false
    applyConfig(await getConfig())
  } catch (e: any) {
    Toast.error(e?.response?.data?.detail || e?.message || '保存失败')
  } finally {
    policySaving.value = false
  }
}

async function onSettingsSaved() {
  try {
    applyConfig(await getConfig())
  } catch (e) {
    // 保持当前值
  }
}

async function copyLink(item: ShareLinkVo) {
  const url = buildShareUrl(sharePrefix.value, item.slug)
  if (await copyText(formatShareCopyText(item, url))) {
    Toast.success('链接与分享信息已复制')
  } else {
    Toast.error('复制失败，请手动复制：' + url)
  }
}

async function toggleEnabled(item: ShareLinkVo) {
  try {
    const detail = await getShareLink(item.name)
    await updateShareLink(item.name, {
      title: detail.title,
      description: detail.description,
      slug: detail.slug,
      passwordEnabled: detail.passwordEnabled,
      expiresAt: detail.expiresAt ?? null,
      enabled: !detail.enabled,
    })
    Toast.success(detail.enabled ? '已停用分享' : '已启用分享')
    load()
  } catch (e: any) {
    Toast.error(e?.response?.data?.detail || e?.message || '操作失败')
    // 失败时刷新列表，避免 VSwitch 视觉状态与服务端不一致
    load()
  }
}

function confirmDelete(item: ShareLinkVo) {
  const willDeleteFiles = deleteAttachments.value
  const retainedText = item.itemCount > 0
    ? `分享中的 ${item.itemCount} 个条目会移除；已上传的附件会保留在附件库中（变为未分组），导入的引用不受影响。`
    : '分享中没有文件。'
  Dialog.warning({
    title: '删除分享',
    description: willDeleteFiles
      ? `确定要删除「${item.title}」吗？分享中的文件与统计数据将一并删除，且无法恢复。`
      : `确定要删除「${item.title}」吗？分享记录与统计数据将被删除；${retainedText}`,
    confirmType: 'danger',
    confirmText: '删除',
    cancelText: '取消',
    onConfirm: async () => {
      try {
        await deleteShareLink(item.name)
        Toast.success('删除成功')
        load()
      } catch (e: any) {
        Toast.error(e?.response?.data?.detail || e?.message || '删除失败')
      }
    },
  })
}

function expiry(item: ShareLinkVo) {
  return expiryStatus(item.expiresAt)
}

load()
</script>

<template>
  <VPageHeader title="文件分享管理">
    <template #icon>
      <IconLink />
    </template>
    <template #actions>
      <VSpace class="share-header-actions">
        <span class="whitespace-nowrap text-sm text-gray-500">
          当前访问前缀：/{{ sharePrefix }}/
        </span>
        <VButton v-if="canManage" type="default" @click="openSettings">
          <template #icon>
            <IconSettings />
          </template>
          设置
        </VButton>
        <VButton v-if="canManage" type="default" @click="openPolicy">
          <template #icon>
            <IconDatabase2Line />
          </template>
          存储与删除
        </VButton>
        <VButton v-if="canManage" type="primary" @click="openCreate">
          <template #icon>
            <IconAddCircle />
          </template>
          新建分享
        </VButton>
      </VSpace>
    </template>
  </VPageHeader>

  <div class="share-list-page">
    <VCard :body-class="['!p-0']">
      <template #header>
        <div class="share-list-toolbar">
          <div class="share-list-toolbar-row">
            <div class="share-list-search">
              <SearchInput
                :model-value="keyword"
                placeholder="搜索分享标题…"
                @update:model-value="onKeywordInput"
              />
            </div>
            <span class="share-list-total">
              <template v-if="appliedHasFilter">
                筛选结果 {{ total }} / 共 {{ totalAll }} 个分享
              </template>
              <template v-else>
                共 {{ totalAll }} 个分享
              </template>
            </span>
          </div>
          <div class="share-list-toolbar-actions">
            <div class="share-list-filters">
              <FilterCleanButton
                v-if="hasActiveConditions"
                @click="resetFilters"
              />
              <FilterDropdown
                :model-value="enabledFilter"
                label="启停"
                :items="enabledOptions"
                @update:model-value="onEnabledChange"
              />
              <FilterDropdown
                :model-value="expiredFilter"
                label="有效期"
                :items="expiredOptions"
                @update:model-value="onExpiredChange"
              />
              <FilterDropdown
                :model-value="passwordFilter"
                label="提取码"
                :items="passwordOptions"
                @update:model-value="onPasswordChange"
              />
              <FilterDropdown
                :model-value="sort"
                label="排序"
                :items="sortOptions"
                @update:model-value="onSortChange"
              />
            </div>
            <button
              type="button"
              class="group ml-auto shrink-0 cursor-pointer rounded p-1 hover:bg-gray-200 disabled:cursor-default disabled:opacity-60"
              title="刷新"
              aria-label="刷新"
              :aria-busy="loading"
              :disabled="loading"
              @click="load"
            >
              <IconRefreshLine
                :class="{ 'animate-spin text-gray-900': loading }"
                class="h-4 w-4 text-gray-600 group-hover:text-gray-900"
              />
            </button>
          </div>
        </div>
      </template>

      <div v-if="loading" class="flex justify-center py-16">
        <VLoading />
      </div>
      <VEmpty
        v-else-if="items.length === 0"
        :title="totalAll === 0 ? '暂无分享' : '未找到匹配的分享'"
        :message="
          totalAll === 0
            ? '点击右上角「新建分享」创建第一个分享链接'
            : '调整关键词或筛选条件后重试'
        "
      >
        <template #actions>
          <VButton
            v-if="totalAll > 0"
            type="secondary"
            @click="resetFilters"
          >
            重置筛选
          </VButton>
          <VButton v-else-if="canManage" type="primary" @click="openCreate">
            新建分享
          </VButton>
        </template>
      </VEmpty>

      <VEntityContainer v-else class="share-list-table">
        <VEntity v-for="item in items" :key="item.name">
          <template #start>
            <VEntityField
              :title="item.title"
              max-width="min(28rem, 100%)"
              class="min-w-0"
            >
              <template #description>
                <span
                  class="block max-w-full truncate text-gray-400"
                  :title="`/${sharePrefix}/${item.slug}`"
                >
                  /{{ sharePrefix }}/{{ item.slug }}
                </span>
              </template>
            </VEntityField>
          </template>
          <template #end>
            <div class="share-meta-group">
              <VEntityField title="提取码" :width="96">
                <template #description>
                  <code
                    v-if="item.passwordEnabled"
                    class="inline-block max-w-full truncate align-bottom rounded bg-gray-100 px-1.5 py-0.5 text-xs tracking-wider text-gray-700"
                    :title="item.password || '****'"
                  >
                    {{ item.password || '****' }}
                  </code>
                  <span v-else class="text-gray-400">无</span>
                </template>
              </VEntityField>
              <div class="share-expiry-col">
                <VEntityField title="有效期" :width="150">
                  <template #description>
                    <VTag v-if="expiry(item).danger" theme="danger">已过期</VTag>
                    <span v-else>{{ expiry(item).text }}</span>
                  </template>
                </VEntityField>
              </div>
              <div class="share-content-col">
                <VEntityField title="内容" :width="168">
                  <template #description>
                    <span
                      class="block max-w-full truncate"
                      :title="`${item.itemCount} 个文件 · ${formatBytes(item.totalSize)}`"
                    >
                      {{ item.itemCount }} 个文件 ·
                      {{ formatBytes(item.totalSize) }}
                    </span>
                  </template>
                </VEntityField>
              </div>
              <div class="share-stats-col">
                <VEntityField title="访问 / 下载" :width="100">
                  <template #description>
                    <span
                      class="block max-w-full truncate"
                      :title="`${item.accessCount} / ${item.downloadCount}`"
                    >
                      {{ item.accessCount }} / {{ item.downloadCount }}
                    </span>
                  </template>
                </VEntityField>
              </div>
            </div>
            <div class="share-actions">
              <VStatusDot
                :state="item.enabled ? 'success' : 'default'"
                :text="item.enabled ? '启用中' : '已停用'"
              />
              <VSwitch
                v-if="canManage"
                :model-value="item.enabled"
                @update:model-value="toggleEnabled(item)"
              />
              <VButton v-if="canManage" size="sm" @click="openEdit(item)">
                编辑
              </VButton>
            </div>
          </template>
          <template #dropdownItems>
            <VDropdownItem @click="copyLink(item)">复制链接</VDropdownItem>
            <VDropdownItem @click="openStats(item)">统计</VDropdownItem>
            <VDropdownDivider v-if="canManage" />
            <VDropdownItem
              v-if="canManage"
              type="danger"
              @click="confirmDelete(item)"
            >
              删除
            </VDropdownItem>
          </template>
        </VEntity>
      </VEntityContainer>

      <template #footer>
        <div class="px-4 py-3">
          <VPagination
            v-model:page="page"
            v-model:size="size"
            :total="total"
            :size-options="[10, 20, 50]"
            @change="onPageChange"
          />
        </div>
      </template>
    </VCard>
  </div>

  <ShareLinkFormModal
    v-model:visible="formVisible"
    :share-name="editingName"
    :share-prefix="sharePrefix"
    :delete-attachments="deleteAttachments"
    @saved="load"
  />
  <ShareStatsModal v-model:visible="statsVisible" :share="statsTarget" />
  <ShareSettingsModal
    v-model:visible="settingVisible"
    @saved="onSettingsSaved"
  />
  <VModal
    v-model:visible="policyVisible"
    title="存储与删除设置"
    :width="520"
    :mount-to-body="true"
  >
    <div class="space-y-3">
      <p class="text-sm text-gray-500">
        分享文件将存储在所选 Halo 附件存储策略中（local / S3 / OSS 等）。未配置或策略不存在时上传会被拒绝。
      </p>
      <FormKit
        v-model="draftPolicy"
        type="select"
        name="attachmentPolicy"
        label="存储策略"
        :options="policyOptions"
      />
      <FormKit
        v-model="draftDeleteAttachments"
        type="checkbox"
        name="deleteShareAttachments"
        label="删除分享时同时删除上传的附件"
        help="关闭后，删除分享或移除条目时保留已上传的附件（附件变为未分组，可在附件库中管理）。从附件库导入的引用始终不受影响。"
      />
      <VAlert
        v-if="policies.length === 0"
        type="warning"
        title="没有可用的存储策略"
        description="请先在「附件 → 存储策略」中创建。"
        :closable="false"
      />
    </div>
    <template #footer>
      <div class="flex justify-end">
        <VSpace>
          <VButton @click="policyVisible = false">取消</VButton>
          <VButton type="primary" :loading="policySaving" @click="savePolicy">
            保存
          </VButton>
        </VSpace>
      </div>
    </template>
  </VModal>
</template>

<style scoped>
@layer halo-plugins.sharemanager {
.share-list-page {
  margin: 0;
}

@media (min-width: 48rem) {
  .share-list-page {
    margin: 1rem;
  }
}

.share-list-toolbar {
  display: flex;
  flex-direction: column;
  gap: 12px;
  width: 100%;
  padding: 12px 16px;
}

.share-list-toolbar-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  min-width: 0;
}

.share-list-search {
  flex: 1 1 12rem;
  min-width: 0;
  max-width: 16rem;
}

.share-list-search :deep(.formkit-outer) {
  width: 100% !important;
}

.share-list-total {
  flex-shrink: 0;
  white-space: nowrap;
  font-size: 0.875rem;
  color: #6b7280;
}

.share-list-toolbar-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  min-width: 0;
  max-width: 100%;
}

.share-list-filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 16px;
  min-width: 0;
}

@media (min-width: 48rem) {
  .share-list-toolbar {
    flex-direction: row;
    flex-wrap: wrap;
    align-items: center;
    justify-content: space-between;
  }

  .share-list-toolbar-row {
    flex: 1 1 16rem;
  }

  .share-list-toolbar-actions {
    flex-shrink: 0;
    justify-content: flex-end;
  }
}

.share-header-actions {
  flex-wrap: wrap;
  justify-content: flex-end;
  max-width: 100%;
}

.share-list-table :deep(table) {
  table-layout: fixed;
}

.share-list-table :deep(.entity-start-wrapper) {
  width: auto;
}

.share-list-table :deep(.entity-start) {
  min-width: 0;
}

.share-list-table :deep(.entity-end-wrapper) {
  width: 224px !important;
}

.share-meta-group {
  display: none;
  align-items: center;
  gap: 16px;
}

.share-expiry-col,
.share-content-col,
.share-stats-col {
  display: none;
}

.share-actions {
  display: flex;
  flex-shrink: 0;
  align-items: center;
  gap: 8px;
}

@media (min-width: 40rem) {
  .share-actions {
    gap: 12px;
  }
}

@media (min-width: 48rem) {
  .share-list-table :deep(.entity-end-wrapper) {
    width: 344px !important;
  }

  .share-meta-group {
    display: flex;
  }
}

@media (min-width: 64rem) {
  .share-list-table :deep(.entity-end-wrapper) {
    width: 508px !important;
  }

  .share-expiry-col {
    display: block;
  }
}

@media (min-width: 80rem) {
  .share-list-table :deep(.entity-end-wrapper) {
    width: 808px !important;
  }

  .share-content-col,
  .share-stats-col {
    display: block;
  }
}
}
</style>
