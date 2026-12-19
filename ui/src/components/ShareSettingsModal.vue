<script lang="ts" setup>
import { computed, reactive, ref, watch } from 'vue'
import { Toast, VAlert, VButton, VLoading, VModal, VSpace } from '@halo-dev/components'
import { getConfig, saveConfig } from '@/api'
import type { PolicyOption } from '@/api'

const props = defineProps<{
  visible: boolean
}>()

const emit = defineEmits<{
  (e: 'update:visible', value: boolean): void
  (e: 'saved'): void
}>()

interface SettingsFormState {
  sharePrefix: string
  attachmentPolicy: string
  deleteShareAttachments: boolean
  protectImportedAttachments: boolean
  zipDownloadEnabled: boolean
  preferCustomDomain: boolean
  autoCleanOrphanAttachments: boolean
  trustedProxyCidrs: string
}

function defaultForm(): SettingsFormState {
  return {
    sharePrefix: 'share',
    attachmentPolicy: '',
    deleteShareAttachments: true,
    protectImportedAttachments: false,
    zipDownloadEnabled: true,
    preferCustomDomain: false,
    autoCleanOrphanAttachments: true,
    trustedProxyCidrs: '',
  }
}

const PREFIX_PATTERN = /^[a-zA-Z0-9_-]+(\/[a-zA-Z0-9_-]+)*$/

const form = reactive<SettingsFormState>(defaultForm())
const policies = ref<PolicyOption[]>([])
const loading = ref(false)
const saving = ref(false)

const policyOptions = computed(() => [
  { label: '（未选择）', value: '' },
  ...policies.value.map((policy) => ({
    label: `${policy.displayName}（${policy.name}）`,
    value: policy.name,
  })),
])

watch(
  () => props.visible,
  (visible) => {
    if (visible) {
      load()
    }
  },
)

async function load() {
  loading.value = true
  try {
    const config = await getConfig()
    Object.assign(form, defaultForm())
    form.sharePrefix = config.configuredPrefix || config.sharePrefix || 'share'
    form.attachmentPolicy = config.attachmentPolicy || ''
    form.deleteShareAttachments = config.deleteShareAttachments !== false
    form.protectImportedAttachments = config.protectImportedAttachments === true
    form.zipDownloadEnabled = config.zipDownloadEnabled !== false
    form.preferCustomDomain = config.preferCustomDomain === true
    form.autoCleanOrphanAttachments = config.autoCleanOrphanAttachments !== false
    form.trustedProxyCidrs = config.trustedProxyCidrs || ''
    policies.value = config.availablePolicies || []
  } catch (e: any) {
    Toast.error(e?.response?.data?.detail || e?.message || '加载设置失败')
    emit('update:visible', false)
  } finally {
    loading.value = false
  }
}

function validatePrefix(): string | null {
  const prefix = form.sharePrefix.trim()
  if (prefix.length < 1 || prefix.length > 100) {
    return '分享链接前缀长度需为 1-100 个字符'
  }
  if (!PREFIX_PATTERN.test(prefix)) {
    return '分享链接前缀仅允许字母、数字、-、_ 和 /，且不能以 / 开头或结尾'
  }
  return null
}

async function save() {
  const prefixError = validatePrefix()
  if (prefixError) {
    Toast.warning(prefixError)
    return
  }
  saving.value = true
  try {
    await saveConfig({
      sharePrefix: form.sharePrefix.trim(),
      attachmentPolicyName: form.attachmentPolicy,
      deleteShareAttachments: form.deleteShareAttachments,
      trustedProxyCidrs: form.trustedProxyCidrs.trim(),
      protectImportedAttachments: form.protectImportedAttachments,
      autoCleanOrphanAttachments: form.autoCleanOrphanAttachments,
      zipDownloadEnabled: form.zipDownloadEnabled,
      preferCustomDomain: form.preferCustomDomain,
    })
    Toast.success('设置已保存')
    emit('update:visible', false)
    emit('saved')
  } catch (e: any) {
    Toast.error(
      e?.response?.data?.detail || e?.response?.data?.message || e?.message || '保存失败',
    )
  } finally {
    saving.value = false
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
</script>

<template>
  <VModal
    :visible="visible"
    title="分享设置"
    :width="640"
    :mount-to-body="true"
    @update:visible="onModalVisibleChange"
  >
    <div v-if="loading" class="flex justify-center py-12">
      <VLoading />
    </div>
    <div v-else class="space-y-3 pb-1">
      <FormKit
        v-model="form.sharePrefix"
        type="text"
        name="sharePrefix"
        label="分享链接前缀"
        help="分享页访问路径前缀，如 share 或 public/share（仅允许字母、数字、-、_ 和 /）。修改后立即生效，旧前缀下的链接将失效。系统保留前缀（console、api、login 等）不可使用。"
      />
      <FormKit
        v-model="form.attachmentPolicy"
        type="select"
        name="attachmentPolicyName"
        label="附件存储策略"
        :options="policyOptions"
        help="分享文件将存储在所选 Halo 附件存储策略中（local / S3 / OSS 等）；未配置或策略不存在时上传会被拒绝。"
      />
      <VAlert
        v-if="!loading && policies.length === 0"
        type="warning"
        title="没有可用的存储策略"
        description="请先在「附件 → 存储策略」中创建。"
        :closable="false"
      />
      <FormKit
        v-model="form.deleteShareAttachments"
        type="checkbox"
        name="deleteShareAttachments"
        label="删除分享时同时删除上传的附件"
        help="关闭后，删除分享或移除条目时保留已上传的附件（附件变为未分组，可在附件库中管理）。从附件库导入的引用始终不受影响。"
      />
      <FormKit
        v-model="form.protectImportedAttachments"
        type="checkbox"
        name="protectImportedAttachments"
        label="同时保护从附件库导入的直链"
        help="开启后，从附件库导入到分享的本地附件同样禁止直链访问（默认关闭，避免影响公开文章中的插图）。仅对 local 存储策略生效。"
      />
      <FormKit
        v-model="form.zipDownloadEnabled"
        type="checkbox"
        name="zipDownloadEnabled"
        label="允许打包下载全部（ZIP）"
        help="关闭后隐藏分享页「打包下载全部」按钮并拒绝整包下载（403），单文件下载不受影响；整包下载由服务器打包，会消耗服务器带宽与 CPU。"
      />
      <FormKit
        v-model="form.preferCustomDomain"
        type="checkbox"
        name="preferCustomDomain"
        label="对象存储下载优先使用自定义域名"
        help="开启后对象存储附件优先使用自定义域名直链，不暴露 Endpoint 与桶名；需域名公开可读，直链不受提取码/有效期/停用控制。无自定义域名时仍用预签名链接。"
      />
      <FormKit
        v-model="form.autoCleanOrphanAttachments"
        type="checkbox"
        name="autoCleanOrphanAttachments"
        label="自动清理孤儿分享附件"
        help="开启后，插件每 24 小时扫描一次带分享归属标记但未被任何分享条目引用的附件，并自动删除。关闭后仅停止该后台定时扫描；上传失败回滚与客户端断开回滚始终生效，不受此开关影响。"
      />
      <FormKit
        v-model="form.trustedProxyCidrs"
        type="text"
        name="trustedProxyCidrs"
        label="可信代理网段"
        placeholder="172.17.0.0/16"
        help="逗号分隔的 CIDR 网段（最多 16 条）；回环地址始终可信，其他直连对端需在此列出才会信任其转发头。配置示例见 README「反向代理说明」。"
      />
    </div>
    <template #footer>
      <div class="flex justify-end">
        <VSpace>
          <VButton @click="close">取消</VButton>
          <VButton type="primary" :loading="saving" :disabled="loading" @click="save">
            保存
          </VButton>
        </VSpace>
      </div>
    </template>
  </VModal>
</template>
