<script lang="ts" setup>
import { computed, reactive, ref, watch } from 'vue'
import { Toast, VButton, VLoading, VModal, VSpace } from '@halo-dev/components'
import ShareFileManager from '@/components/ShareFileManager.vue'
import { createShareLink, getShareLink, updateShareLink } from '@/api'
import type { ShareItem } from '@/types'
import {
  buildShareUrl,
  copyText,
  formatShareCopyText,
  fromDateTimeLocal,
  toDateTimeLocal,
} from '@/utils'

interface FormState {
  title: string
  description: string
  slug: string
  passwordEnabled: boolean
  password: string
  permanent: boolean
  expiresLocal: string
  enabled: boolean
}

function defaultForm(): FormState {
  return {
    title: '',
    description: '',
    slug: '',
    passwordEnabled: false,
    password: '',
    permanent: true,
    expiresLocal: '',
    enabled: true,
  }
}

const props = withDefaults(
  defineProps<{
    visible: boolean
    shareName?: string | null
    sharePrefix: string
    deleteAttachments?: boolean
  }>(),
  {
    deleteAttachments: true,
  },
)

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
  (e: 'saved'): void
}>()

const form = reactive<FormState>(defaultForm())
const internalName = ref<string | null>(null)
const items = ref<ShareItem[]>([])
const currentPassword = ref<string | null>(null)
const saving = ref(false)
const loadingDetail = ref(false)

const isEdit = computed(() => !!internalName.value)
const hasSlug = computed(() => !!form.slug.trim())
const previewUrl = computed(() =>
  buildShareUrl(props.sharePrefix, form.slug.trim() || '...'),
)

async function copyPreviewUrl() {
  if (!hasSlug.value) {
    return
  }
  const expiresAt = form.permanent ? null : fromDateTimeLocal(form.expiresLocal)
  const text = formatShareCopyText(
    {
      title: form.title.trim() || '未命名分享',
      passwordEnabled: form.passwordEnabled,
      password: form.password || currentPassword.value,
      expiresAt,
    },
    previewUrl.value,
  )
  if (await copyText(text)) {
    Toast.success('链接与分享信息已复制')
  } else {
    Toast.error('复制失败，请手动复制：' + previewUrl.value)
  }
}

watch(
  () => props.visible,
  async (visible) => {
    if (!visible) {
      return
    }
    Object.assign(form, defaultForm())
    internalName.value = props.shareName ?? null
    items.value = []
    currentPassword.value = null
    if (props.shareName) {
      await loadDetail(props.shareName)
    }
  },
)

async function loadDetail(name: string) {
  loadingDetail.value = true
  try {
    const detail = await getShareLink(name)
    internalName.value = detail.name
    form.title = detail.title
    form.description = detail.description || ''
    form.slug = detail.slug
    form.passwordEnabled = detail.passwordEnabled
    form.permanent = !detail.expiresAt
    form.expiresLocal = toDateTimeLocal(detail.expiresAt)
    form.enabled = detail.enabled
    form.password = ''
    items.value = detail.items || []
    currentPassword.value = detail.password || null
  } catch (e: any) {
    Toast.error(e?.response?.data?.detail || e?.message || '加载分享详情失败')
  } finally {
    loadingDetail.value = false
  }
}

function close() {
  emit('update:visible', false)
}

function onModalVisibleChange(value: boolean) {
  if (!value) {
    close()
  }
}

async function onFilesChanged() {
  if (internalName.value) {
    await loadDetail(internalName.value)
  }
  emit('saved')
}

async function save() {
  if (!form.title.trim()) {
    Toast.error('请输入分享标题')
    return
  }
  if (!form.permanent && !form.expiresLocal) {
    Toast.error('请选择到期时间，或勾选「永久有效」')
    return
  }
  const expiresAt = form.permanent ? null : fromDateTimeLocal(form.expiresLocal)
  const payload = {
    title: form.title.trim(),
    description: form.description.trim() || undefined,
    slug: form.slug.trim() || undefined,
    passwordEnabled: form.passwordEnabled,
    password: form.passwordEnabled && form.password ? form.password : undefined,
    expiresAt,
    enabled: form.enabled,
  }
  saving.value = true
  try {
    if (!internalName.value) {
      const created = await createShareLink(payload)
      internalName.value = created.name
      currentPassword.value = created.password || null
      Toast.success(
        created.password
          ? `创建成功，提取码：${created.password}（请妥善保存）`
          : '创建成功',
      )
      emit('saved')
      await loadDetail(created.name)
    } else {
      const updated = await updateShareLink(internalName.value, payload)
      currentPassword.value = updated.password || null
      Toast.success('保存成功')
      emit('saved')
      close()
    }
  } catch (e: any) {
    Toast.error(e?.response?.data?.detail || e?.message || '保存失败')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <VModal
    :visible="visible"
    :title="isEdit ? '编辑分享' : '新建分享'"
    :width="720"
    :mount-to-body="true"
    @update:visible="onModalVisibleChange"
  >
    <div v-if="loadingDetail" class="flex justify-center py-10">
      <VLoading />
    </div>
    <div v-else class="space-y-4">
      <FormKit
        v-model="form.title"
        type="text"
        name="title"
        label="标题"
        placeholder="分享标题"
        validation="required"
        validation-visibility="live"
      />
      <FormKit
        v-model="form.description"
        type="textarea"
        name="description"
        label="描述"
        rows="3"
        placeholder="可选，访客将在分享页看到"
      />
      <FormKit
        v-model="form.slug"
        type="text"
        name="slug"
        label="链接标识（Slug）"
        :placeholder="
          isEdit ? '留空保持当前链接标识' : '留空自动生成（8 位随机字符）'
        "
        :help="
          isEdit
            ? '留空保持当前链接标识；修改需 2-64 位字母、数字、- 和 _'
            : '留空自动生成，支持 2-64 位字母、数字、- 和 _'
        "
        validation="length:2,64|matches:/^[a-zA-Z0-9_-]+$/"
        validation-visibility="live"
      />
      <div
        class="flex items-center gap-2 rounded-lg bg-gray-50 px-3 py-2 text-sm"
      >
        <span class="min-w-0 flex-1 truncate text-gray-600">
          {{ hasSlug ? previewUrl : '保存后自动生成链接' }}
        </span>
        <VButton size="sm" :disabled="!hasSlug" @click="copyPreviewUrl">
          复制
        </VButton>
      </div>

      <FormKit
        v-model="form.passwordEnabled"
        type="checkbox"
        name="passwordEnabled"
        label="启用提取码"
      />
      <FormKit
        v-if="form.passwordEnabled"
        v-model="form.password"
        type="text"
        name="password"
        label="提取码"
        :placeholder="
          isEdit && currentPassword ? '留空则保持不变' : '留空自动生成'
        "
        help="4-8 位字母或数字，区分大小写；留空由服务端生成"
        validation="length:4,8|matches:/^[a-zA-Z0-9]+$/"
        validation-visibility="live"
      />
      <div
        v-if="form.passwordEnabled && currentPassword"
        class="text-sm text-gray-500"
      >
        当前提取码：<code class="rounded bg-gray-100 px-1.5 py-0.5">{{
          currentPassword
        }}</code>
      </div>

      <FormKit
        v-model="form.permanent"
        type="checkbox"
        name="permanent"
        label="永久有效"
      />
      <FormKit
        v-if="!form.permanent"
        v-model="form.expiresLocal"
        type="datetime-local"
        name="expiresAt"
        label="到期时间"
        validation="required"
      />
      <FormKit
        v-model="form.enabled"
        type="checkbox"
        name="enabled"
        label="启用分享"
      />

      <div class="space-y-2">
        <div class="text-sm font-medium text-gray-700">文件内容</div>
        <ShareFileManager
          v-if="internalName"
          :share-name="internalName"
          :items="items"
          :delete-attachments="deleteAttachments"
          @refresh="onFilesChanged"
        />
        <div v-else class="text-sm text-gray-400">
          保存创建后即可上传文件、文件夹、ZIP 或从附件库导入
        </div>
      </div>
    </div>

    <template #footer>
      <div class="flex justify-end">
        <VSpace>
          <VButton @click="close">取消</VButton>
          <VButton type="primary" :loading="saving" @click="save">
            {{ isEdit ? '保存' : '创建' }}
          </VButton>
        </VSpace>
      </div>
    </template>
  </VModal>
</template>
