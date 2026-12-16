<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import Icon from './Icon.vue'
import VideoSpecMatrix from './VideoSpecMatrix.vue'
import ImageSpecPrices from './ImageSpecPrices.vue'
import { api, post } from './api.js'
import { generationModeLabel, modelModes } from './generation-mode.js'
import { emptyVideoPrices, modelPriceLabel, modelSpecPayload, providerVideoCombinations, videoQualities, videoSpecMatrix } from './video-specs.js'
import { vBalanceInput } from './balance.js'
import { emptyImagePrices, imageSpecRows, providerImageQualities } from './image-specs.js'
import { findProviderModel, presetConnection, providerMode, providerModels, providerModelTypes, providerModes } from './provider-modes.js'

const props = defineProps({ models: { type: Array, default: () => [] }, query: { type: String, default: '' }, providerOptions: Object })
const emit = defineEmits(['changed', 'model-action', 'unauthorized'])
const tiers = [['BASIC', '基础'], ['PRO', '专业'], ['FLAGSHIP', '旗舰']]
const types = [['IMAGE', '图片'], ['VIDEO', '视频'], ['PROMPT', '提示词优化']]
const states = { DRAFT: '草稿', PUBLISHED: '已发布', SUSPENDED: '已停用' }
const tokenPlanModelDefaults = type => type === 'VIDEO'
  ? { name: '测试生成视频ai', providerModel: 'wan3.0-video', quality: '480P', duration: 4 }
  : { name: '测试生成图片ai', providerModel: 'qwen-image-3.0-pro', quality: '1K', duration: 4 }
const providers = ref([])
const selectedAlias = ref('')
const creating = ref(false)
const loading = ref(true)
const busy = ref('')
const error = ref('')
const notice = ref('')
const apiKey = ref('')
const revealKey = ref(false)
const keyReason = ref('')
const testResult = ref(null)
const modelFilter = ref('')
const modelDialog = ref(null)
const modelError = ref('')
const editingModelName = ref('')
const editingVideoModelId = ref('')
const legacyVideoMode = ref('')
const keepLegacyVideo = ref(false)
let loadSequence = 0
let disposed = false

const defaults = () => ({ name: '', apiMode: 'OPENAI_COMPATIBLE', baseUrl: 'https://api.deepseek.com', chatPath: '/chat/completions', modelsPath: '/models', enabled: false, reason: '' })
const form = reactive(defaults())
const defaultModel = () => ({
  name: '', tier: 'BASIC', type: 'PROMPT', mode: 'HIGH_SPEED', providerModel: '', cost: 0,
  ratio: undefined, quality: 'TEXT', duration: 4, priority: 100, imageInput: false, reason: '',
  videoPrices: emptyVideoPrices(), videoDefaultsByMode: {}, imagePrices: emptyImagePrices(),
})
const modelForm = reactive(defaultModel())
const canKeepLegacyVideo = computed(() => modelForm.type === 'VIDEO' && legacyVideoMode.value === modelForm.mode)
const legacyVideo = computed(() => canKeepLegacyVideo.value && keepLegacyVideo.value)
const videoMatrix = computed(() => modelForm.type === 'VIDEO' && !legacyVideo.value
  ? videoSpecMatrix(modelForm.videoPrices[modelForm.mode], videoCombinations.value) : null)
const modelModeOptions = computed(() => modelModes(modelForm.type, modelForm.tier))
const selected = computed(() => providers.value.find(item => item.alias === selectedAlias.value))
const visibleProviders = computed(() => {
  const term = props.query.trim().toLowerCase()
  return providers.value.filter(item => !term || [item.name, item.alias, item.baseUrl].some(value => String(value || '').toLowerCase().includes(term)))
})
const linkedModels = computed(() => props.models.filter(item => item.providerAlias === selected.value?.alias)
  .filter(item => !modelFilter.value || item.type === modelFilter.value))
const endpoint = computed(() => form.baseUrl.replace(/\/+$/, '') + '/' + form.chatPath.replace(/^\/+/, ''))
const apiModes = computed(() => providerModes(props.providerOptions))
const configuredMode = computed(() => providerMode(props.providerOptions, form.apiMode))
const selectedMode = computed(() => providerMode(props.providerOptions, selected.value?.apiMode))
const destinationChanged = computed(() => selected.value && (form.apiMode !== selected.value.apiMode || form.baseUrl !== selected.value.baseUrl))
const supportsPromptPath = computed(() => configuredMode.value?.supportedTypes?.includes('PROMPT') === true)
const fixedBaseUrl = computed(() => configuredMode.value?.baseUrlFixed ?? !['ARK', 'OPENAI_COMPATIBLE'].includes(form.apiMode))
const qwenMedia = computed(() => ['TOKEN_PLAN', 'QWEN_METERED'].includes(form.apiMode))
const testsConnection = computed(() => selected.value?.connectionTestSupported ?? selectedMode.value?.connectionTestSupported ?? true)
const modelListAvailable = computed(() => configuredMode.value?.connectionTestSupported !== false)
const tokenPlanModel = computed(() => selected.value?.apiMode === 'TOKEN_PLAN')
const supportedTypes = computed(() => providerModelTypes(props.providerOptions, selected.value))
const modelSuggestions = computed(() => providerModels(props.providerOptions, selected.value?.apiMode, modelForm.type))
const detectedModel = computed(() => findProviderModel(props.providerOptions, selected.value?.apiMode, modelForm.type, modelForm.providerModel))
const videoCombinations = computed(() => providerVideoCombinations(selected.value?.apiMode, detectedModel.value, modelForm.providerModel))
const usable = item => item.enabled && item.keyConfigured
const tierName = code => tiers.find(([id]) => id === code)?.[1] || code
const typeName = code => types.find(([id]) => id === code)?.[1] || code
const canCreateModel = computed(() => selected.value && selected.value.keyConfigured && selected.value.enabled)
const typeUnsupported = computed(() => !supportedTypes.value.includes(modelForm.type))
const canConfigureImageInput = computed(() => modelForm.type === 'PROMPT' && selected.value?.apiMode === 'OPENAI_COMPATIBLE')
const imageQualities = computed(() => providerImageQualities(selected.value?.apiMode, detectedModel.value))
const imageSpecs = computed(() => modelForm.type === 'IMAGE'
  ? imageSpecRows(modelForm.imagePrices[modelForm.mode], imageQualities.value) : null)
const apiModeName = code => providerMode(props.providerOptions, code)?.label || code

function problem(errorValue) {
  if (errorValue?.status === 401) emit('unauthorized')
  return errorValue?.status ? errorValue.message : '暂时无法连接管理服务，请稍后重试。'
}

function clearCredential() {
  apiKey.value = ''
  revealKey.value = false
  keyReason.value = ''
}

watch(destinationChanged, changed => {
  if (changed) clearCredential()
})

function selectProvider(item) {
  if (busy.value) return
  creating.value = false
  selectedAlias.value = item.alias
  Object.assign(form, defaults(), item, { reason: '' })
  clearCredential()
  error.value = ''
  notice.value = ''
  testResult.value = null
  modelFilter.value = ''
}

function startCreate() {
  if (busy.value) return
  creating.value = true
  selectedAlias.value = ''
  Object.assign(form, defaults())
  clearCredential()
  error.value = ''
  notice.value = ''
  testResult.value = null
}

function preset(kind) {
  if (busy.value) return
  if (kind === 'deepseek' || kind === 'openai') {
    const openai = kind === 'openai'
    Object.assign(form, defaults(), { name: openai ? 'OpenAI' : 'DeepSeek',
      baseUrl: openai ? 'https://api.openai.com/v1' : 'https://api.deepseek.com' })
    return
  }
  const definition = providerMode(props.providerOptions, kind)
  if (definition) Object.assign(form, defaults(), presetConnection(definition), { name: definition.label })
}

function changeApiMode() {
  if (configuredMode.value) Object.assign(form, presetConnection(configuredMode.value))
}

function addDiscoveredModel(modelId) {
  const known = providerModels(props.providerOptions, selected.value?.apiMode).find(model => model.id === modelId)
  const type = known?.type ?? (tokenPlanModel.value ? (modelId.startsWith('wan3.0-video') ? 'VIDEO' : 'IMAGE')
    : modelId.startsWith('gpt-image-') || /seedream/i.test(modelId) ? 'IMAGE'
    : /seedance/i.test(modelId) ? 'VIDEO' : supportedTypes.value.includes('PROMPT') ? 'PROMPT' : supportedTypes.value[0])
  if (!supportedTypes.value.includes(type)) return
  openModel({ name: modelId, type, tier: 'BASIC', providerModel: modelId, cost: type === 'PROMPT' ? 0 : 1,
    specs: { qualities: [type === 'PROMPT' ? 'TEXT' : known?.videoCombinations?.[0]?.quality ?? known?.imageQualities?.[0]],
      durations: [known?.videoCombinations?.[0]?.duration] } })
}

async function load(keepSelection = true) {
  const sequence = ++loadSequence
  loading.value = true
  try {
    const result = await api('/ai/providers')
    if (disposed || sequence !== loadSequence) return
    providers.value = Array.isArray(result) ? result : []
    if (creating.value) return
    const active = keepSelection && providers.value.find(item => item.alias === selectedAlias.value)
    if (active || providers.value[0]) selectProvider(active || providers.value[0])
    else startCreate()
  } catch (issue) {
    if (!disposed && sequence === loadSequence) error.value = problem(issue)
  } finally {
    if (!disposed && sequence === loadSequence) loading.value = false
  }
}

function acceptProvider(item) {
  const index = providers.value.findIndex(entry => entry.alias === item.alias)
  if (index < 0) providers.value.unshift(item)
  else providers.value.splice(index, 1, item)
  creating.value = false
  selectedAlias.value = item.alias
  Object.assign(form, defaults(), item, { reason: '' })
}

async function saveProvider() {
  if (busy.value || !form.name.trim() || !form.reason.trim()) return
  const current = selected.value
  const create = creating.value
  busy.value = 'settings'
  error.value = ''
  notice.value = ''
  testResult.value = null
  try {
    const payload = {
      name: form.name.trim(), apiMode: form.apiMode, baseUrl: form.baseUrl.trim(),
      chatPath: form.chatPath.trim(), modelsPath: form.modelsPath.trim(), enabled: form.enabled,
      version: current?.version, reason: form.reason.trim(),
    }
    const result = await post('/ai/providers' + (create ? '' : '/' + encodeURIComponent(current.id) + '/update'), payload)
    acceptProvider(result)
    notice.value = create ? '供应商已添加，下一步配置 API 密钥。'
      : current.keyConfigured && !result.keyConfigured ? '接口配置已更新，请配置该通道的 API 密钥并重新审核发布关联模型。'
      : '供应商设置已保存。修改接口配置后，关联模型需要重新审核发布。'
    emit('changed')
  } catch (issue) {
    error.value = problem(issue)
  } finally {
    busy.value = ''
  }
}

async function deleteProvider() {
  const current = selected.value
  const reason = form.reason.trim()
  if (!current || !reason || busy.value) return
  if (!window.confirm('确定删除供应商「' + current.name + '」？连接和已保存的密钥将被删除。')) return
  busy.value = 'delete'
  error.value = ''
  notice.value = ''
  try {
    await api('/ai/providers/' + encodeURIComponent(current.id), {
      method: 'DELETE', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ version: current.version, reason }),
    })
    providers.value = providers.value.filter(item => item.alias !== current.alias)
    busy.value = ''
    if (providers.value.length) selectProvider(providers.value[0])
    else startCreate()
    notice.value = '供应商连接已删除。'
    emit('changed')
  } catch (issue) {
    error.value = problem(issue)
  } finally {
    busy.value = ''
  }
}

async function saveCredential() {
  const current = selected.value
  if (!current || destinationChanged.value || busy.value || !apiKey.value.trim() || !keyReason.value.trim()) return
  const nextKey = apiKey.value.trim()
  const note = keyReason.value.trim()
  clearCredential()
  busy.value = 'credential'
  error.value = ''
  notice.value = ''
  testResult.value = null
  try {
    const result = await post('/ai/providers/' + encodeURIComponent(current.id) + '/credential', {
      apiKey: nextKey, version: current.version, reason: note,
    })
    acceptProvider(result)
    notice.value = 'API 密钥已更新。可以检查连接，或配置该供应商的模型。'
    emit('changed')
  } catch (issue) {
    error.value = problem(issue)
  } finally {
    clearCredential()
    busy.value = ''
  }
}

async function testConnection() {
  const current = selected.value
  if (!current?.keyConfigured || destinationChanged.value || !testsConnection.value || busy.value) return
  busy.value = 'test'
  error.value = ''
  notice.value = ''
  testResult.value = null
  try {
    const result = await post('/ai/providers/' + encodeURIComponent(current.id) + '/test', { version: current.version })
    testResult.value = { ok: result.ok === true, models: Array.isArray(result.models) ? result.models : [] }
    notice.value = result.ok ? '连接检查通过。已读取供应商可用模型列表。' : '连接检查未通过，请核对接口与密钥。'
  } catch (issue) {
    error.value = problem(issue)
  } finally {
    busy.value = ''
  }
}

watch(() => modelForm.type, value => {
  modelForm.imageInput = false
  modelForm.ratio = undefined
  if (tokenPlanModel.value && value !== 'PROMPT') Object.assign(modelForm, tokenPlanModelDefaults(value))
  else modelForm.quality = value === 'PROMPT' ? 'TEXT' : value === 'IMAGE' ? imageQualities.value[0] : '480P'
  if (value === 'PROMPT') modelForm.cost = 0
  else if (modelForm.cost < 0.01) modelForm.cost = 1
}, { flush: 'sync' })
watch(modelModeOptions, (modes) => {
  if (!modes.includes(modelForm.mode)) modelForm.mode = modes[0]
})

async function openModel(record) {
  if (!selected.value || busy.value) return
  modelError.value = ''
  editingModelName.value = record?.name || ''
  editingVideoModelId.value = record?.type === 'VIDEO' ? record.id : ''
  legacyVideoMode.value = ''
  keepLegacyVideo.value = false
  Object.assign(modelForm, defaultModel())
  if (tokenPlanModel.value) Object.assign(modelForm, { type: 'IMAGE', cost: 1, ...tokenPlanModelDefaults('IMAGE') })
  else if (!supportedTypes.value.includes(modelForm.type)) modelForm.type = supportedTypes.value[0]
  if (record) {
    Object.assign(modelForm, {
      type: record.type, name: record.name, tier: record.tier, mode: record.mode || modelModes(record.type, record.tier)[0],
      providerModel: record.providerModel, cost: record.cost, priority: record.priority ?? 100,
      imageInput: record.imageInput === true,
      ratio: record.id && record.type !== 'PROMPT' ? (record.ratio ?? record.specs?.ratios?.[0]) : undefined,
      quality: record.type === 'PROMPT' ? 'TEXT' : record.specs?.defaults?.quality ?? record.specs?.qualities?.[0],
      duration: record.specs?.defaults?.duration ?? record.specs?.durations?.[0] ?? 4, reason: '',
    })
    if (record.id && record.type === 'VIDEO') {
      const saved = record.videoSpecs ?? [{
        quality: modelForm.quality, duration: modelForm.duration, supported: true, enabled: true, points: record.cost,
      }]
      modelForm.videoPrices[modelForm.mode] = saved
      modelForm.videoDefaultsByMode[modelForm.mode] = record.specs?.defaults
      if (!Array.isArray(record.videoSpecs)) {
        legacyVideoMode.value = modelForm.mode
        keepLegacyVideo.value = true
      }
    } else if (record.id && record.type === 'IMAGE') {
      modelForm.imagePrices[modelForm.mode] = record.imageSpecs ?? [{
        quality: modelForm.quality, supported: true, enabled: true, points: record.cost,
      }]
    }
  }
  await nextTick()
  modelDialog.value.showModal()
}

function closeModel() {
  if (busy.value !== 'model') modelDialog.value?.close()
}

async function saveModel() {
  if (!selected.value || busy.value || typeUnsupported.value) return
  if (videoMatrix.value && !videoMatrix.value.some(row => row.enabled)) {
    modelError.value = '请至少勾选一个要开放的视频规格并填写费用。'
    return
  }
  if (imageSpecs.value && !imageSpecs.value.some(row => row.supported)) {
    modelError.value = '请至少标记一个供应商支持的图片清晰度。'
    return
  }
  busy.value = 'model'
  modelError.value = ''
  try {
    const payload = {
      ...modelSpecPayload(modelForm, { legacyVideo: legacyVideo.value, imageSpecs: imageSpecs.value, videoSpecs: videoMatrix.value }),
      name: modelForm.name.trim(), providerModel: modelForm.providerModel.trim(),
      providerConnectionId: selected.value.id, priority: Number(modelForm.priority), reason: modelForm.reason.trim(),
    }
    if (!canConfigureImageInput.value) delete payload.imageInput
    if (payload.type === 'PROMPT') payload.quality = 'TEXT'
    if (payload.type === 'VIDEO' && editingVideoModelId.value) payload.replacesModelId = editingVideoModelId.value
    await post('/model-revisions', payload)
    modelDialog.value.close()
    notice.value = '模型草稿已创建，请交由发布员复核。'
    emit('changed')
  } catch (issue) {
    modelError.value = problem(issue)
  } finally {
    busy.value = ''
  }
}

onMounted(() => { void load() })
onBeforeUnmount(() => { disposed = true; loadSequence++; clearCredential() })
</script>

<template>
  <section class="ai-settings" aria-label="AI 供应商配置">
    <aside class="provider-picker">
      <div class="provider-picker-heading"><span>AI 供应商</span><button class="icon-button small" type="button" aria-label="刷新供应商" :disabled="!!busy || loading" @click="load()"><Icon name="refresh" :size="16"/></button></div>
      <p class="provider-picker-note">集中管理接口、密钥与模型</p>
      <div v-if="loading && !providers.length" class="empty">正在读取配置…</div>
      <div class="provider-options" aria-label="供应商列表">
        <button v-for="item in visibleProviders" :key="item.alias" type="button" class="provider-option"
          :class="{ selected: !creating && selectedAlias === item.alias }" :aria-pressed="!creating && selectedAlias === item.alias" :disabled="!!busy" @click="selectProvider(item)">
          <span class="provider-monogram" :class="item.apiMode === 'ARK' ? 'ark' : 'compatible'">{{ item.name?.[0] || 'AI' }}</span>
          <span class="provider-option-copy"><strong>{{ item.name }}</strong><small>{{ apiModeName(item.apiMode) }}</small></span>
          <i class="provider-status-dot" :class="{ ready: usable(item) }" :title="usable(item) ? '已启用且已配置密钥' : '未启用或待配置密钥'"></i>
        </button>
        <p v-if="!loading && !visibleProviders.length" class="provider-picker-note">{{ query ? '没有匹配的供应商。' : '添加第一个供应商开始配置。' }}</p>
      </div>
      <button class="button secondary add-provider" type="button" :disabled="!!busy" @click="startCreate"><Icon name="plus" :size="17"/>添加供应商</button>
    </aside>

    <div class="provider-detail">
      <header class="provider-detail-heading">
        <div><h2>{{ creating ? '添加 AI 供应商' : (selected?.name || '供应商配置') }}</h2><p>设置接口与模型，按用户档位开放使用。</p></div>
        <span v-if="selected && !creating" class="pill" :class="usable(selected) ? 'success' : 'stopped'">{{ !selected.keyConfigured ? '待配置密钥' : selected.enabled ? '已启用' : '已停用' }}</span>
      </header>
      <div v-if="error" class="error-banner" role="alert"><span>{{ error }}</span><button class="text-action" type="button" :disabled="!!busy" @click="load()">刷新配置</button></div>
      <p v-if="notice" class="provider-notice" role="status"><Icon name="check" :size="16"/>{{ notice }}</p>

      <template v-if="creating || selected">
        <div v-if="creating" class="provider-presets" aria-label="供应商快速填写">
          <span>快速填写</span><button type="button" @click="preset('deepseek')" :disabled="!!busy">DeepSeek</button><button type="button" @click="preset('openai')" :disabled="!!busy">OpenAI</button><button type="button" @click="preset('ARK')" :disabled="!!busy">火山方舟</button><button v-if="apiModes.some(item => item.apiMode === 'QWEN_METERED')" type="button" @click="preset('QWEN_METERED')" :disabled="!!busy">千问按量</button><button type="button" @click="preset('TOKEN_PLAN')" :disabled="!!busy">千问 Token Plan</button>
        </div>
        <form class="provider-settings-form" autocomplete="off" @submit.prevent="saveProvider">
          <label class="field"><span>名称</span><input v-model="form.name" required maxlength="100" placeholder="例如 DeepSeek 官方" :disabled="!!busy"></label>
          <label class="field"><span>API 模式</span><select v-model="form.apiMode" :disabled="!!busy" @change="changeApiMode"><option v-for="entry in apiModes" :key="entry.apiMode" :value="entry.apiMode">{{ entry.label }}</option></select></label>
          <p v-if="selected?.keyConfigured && destinationChanged" class="provider-section-copy">保存新的接口通道或地址后，请重新配置 API 密钥。</p>

          <div v-if="!creating && selected" class="provider-credential-block">
            <div class="provider-credential-heading"><span>API 密钥</span><span class="pill" :class="selected.keyConfigured ? 'success' : 'stopped'">{{ selected.keyConfigured ? '已配置' : '未配置' }}</span></div>
            <p v-if="selected.apiMode === 'KLING'" class="provider-section-copy">按 <code>Access Key:Secret Key</code> 填写，由服务端生成请求签名。</p>
            <p v-else-if="selected.apiMode === 'TOKEN_PLAN'" class="provider-section-copy">填写以 <code>sk-sp-</code> 开头的千问 Token Plan 专用密钥。</p>
            <p v-else-if="selected.apiMode === 'QWEN_METERED'" class="provider-section-copy">填写千问按量付费密钥，新密钥通常以 <code>sk-ws-</code> 开头。</p>
            <p v-else class="provider-section-copy">填写该通道对应的 API Key，留空时保留现有密钥。</p>
            <p v-if="providerOptions?.secretStorageAvailable === false" class="inline-error">服务端尚未准备好密钥存储，请联系维护人员完成配置后再更新。</p>
            <div class="credential-line">
              <span class="credential-input"><input v-model="apiKey" :type="revealKey ? 'text' : 'password'" autocomplete="new-password" aria-label="新 API 密钥" maxlength="8192" :disabled="!!busy" :placeholder="selected.keyConfigured ? '输入新密钥进行更换' : '输入供应商 API Key'" spellcheck="false" @keydown.enter.prevent><button type="button" class="credential-reveal" :aria-label="revealKey ? '隐藏新密钥' : '显示新密钥'" :aria-pressed="revealKey" :disabled="!!busy || !apiKey" @click="revealKey = !revealKey"><Icon :name="revealKey ? 'eye-off' : 'eye'" :size="18"/></button></span>
              <button v-if="testsConnection" type="button" class="button secondary credential-test" :disabled="!!busy || destinationChanged || !selected.keyConfigured" @click="testConnection"><Icon name="pulse" :size="16"/>{{ busy === 'test' ? '检查中…' : '检查' }}</button>
            </div>
            <label class="field"><span>密钥更新原因</span><input v-model="keyReason" maxlength="200" :disabled="!!busy" placeholder="例如 更新厂商授权凭据" @keydown.enter.prevent></label>
            <div class="form-actions credential-actions"><button type="button" class="button primary" :disabled="!!busy || destinationChanged || !apiKey.trim() || !keyReason.trim() || providerOptions?.secretStorageAvailable === false" @click="saveCredential">{{ busy === 'credential' ? '保存中…' : '更新密钥' }}</button></div>
            <p v-if="testResult?.ok" class="provider-test-result" role="status">已读取 {{ testResult.models.length }} 个模型，可在下方添加到平台目录。</p>
            <div v-if="testResult?.models.length" class="discovered-models"><button v-for="modelId in testResult.models.slice(0, 30)" :key="modelId" type="button" @click="addDiscoveredModel(modelId)" :disabled="!!busy || !canCreateModel" :title="'添加模型 ' + modelId">{{ modelId }}<Icon name="plus" :size="13"/></button></div>
          </div>

          <div class="field-row provider-endpoints">
            <label class="field"><span>API 主机</span><input v-model="form.baseUrl" type="url" required maxlength="240" placeholder="https://api.deepseek.com" :disabled="!!busy" :readonly="fixedBaseUrl" spellcheck="false"></label>
            <label v-if="supportsPromptPath" class="field"><span>提示词 API 路径</span><input v-model="form.chatPath" required maxlength="160" placeholder="/chat/completions" :disabled="!!busy" spellcheck="false"></label>
          </div>
          <template v-if="qwenMedia"><p class="provider-section-copy">{{ form.apiMode === 'TOKEN_PLAN' ? '此连接使用千问 Token Plan 专用密钥，使用范围以千问套餐规范为准。' : '此连接使用千问按量付费密钥。' }}</p><p class="endpoint-preview">图片接口：{{ form.baseUrl }}/api/v1/services/aigc/multimodal-generation/generation</p><p class="endpoint-preview">视频接口：{{ form.baseUrl }}/api/v1/services/aigc/video-generation/video-synthesis</p></template>
          <p v-else-if="supportsPromptPath" class="endpoint-preview">预览：{{ endpoint }}</p>
          <p v-else class="provider-section-copy">媒体请求路径由当前 API 模式配置。</p>
          <p v-if="providerOptions?.allowedHosts?.length && !fixedBaseUrl" class="provider-host-guide">允许的 API 域名：{{ providerOptions.allowedHosts.join('、') }}。使用其他域名请先联系维护人员添加。</p>
          <label v-if="modelListAvailable" class="field"><span>模型列表路径{{ fixedBaseUrl ? '（固定，仅 GET 检查）' : '' }}</span><input v-model="form.modelsPath" required maxlength="160" placeholder="/models" :disabled="!!busy" :readonly="fixedBaseUrl" spellcheck="false"></label>
          <label class="provider-enabled"><input v-model="form.enabled" type="checkbox" :disabled="!!busy"><span><strong>启用供应商</strong><small>已发布模型使用该连接；停用后停止接受新的调用。</small></span></label>
          <label class="field"><span>配置操作原因</span><input v-model="form.reason" required maxlength="200" placeholder="例如 添加提示词优化渠道" :disabled="!!busy"></label>
          <div class="form-actions"><button type="submit" class="button primary" :disabled="!!busy || loading">{{ busy === 'settings' ? '保存中…' : creating ? '添加供应商' : '保存配置' }}</button><button v-if="!creating && selected" type="button" class="text-action danger" :disabled="!!busy || loading || !form.reason.trim()" @click="deleteProvider">删除连接</button><span class="provider-footnote">接口变更会停用关联模型，需重新审核发布。</span></div>
        </form>

        <section v-if="!creating && selected" class="provider-subsection" aria-labelledby="provider-model-title">
          <header class="provider-subsection-heading"><div><h3 id="provider-model-title">模型</h3><p class="provider-section-copy">图片与视频展示给用户；提示词优化模型由服务端自动选择。已发布的模型需先停用才能删除。</p></div><button class="button secondary compact" type="button" :disabled="!!busy || !canCreateModel" @click="openModel()"><Icon name="plus" :size="16"/>新建模型</button></header>
          <p v-if="!canCreateModel" class="empty-note">先保存 API 密钥并启用供应商，再创建模型草稿。</p>
          <div class="provider-model-filters" aria-label="模型分类"><button type="button" :class="{ active: !modelFilter }" :aria-pressed="!modelFilter" @click="modelFilter = ''">全部</button><button v-for="[id, label] in types" :key="id" type="button" :class="{ active: modelFilter === id }" :aria-pressed="modelFilter === id" @click="modelFilter = id">{{ label }}</button></div>
          <div class="provider-model-list">
            <article v-for="model in linkedModels" :key="model.id" class="provider-model-row">
              <span class="provider-model-icon"><Icon :name="model.type === 'VIDEO' ? 'film' : model.type === 'IMAGE' ? 'image' : 'text'" :size="19"/></span>
              <div class="provider-model-copy">
                <strong>{{ model.name }}</strong><small>{{ model.providerModel }}</small>
                <div class="model-meta">
                  <span>{{ typeName(model.type) }}</span><span>{{ tierName(model.tier) }}档</span><span>{{ generationModeLabel(model.mode, model.type) }}</span><span>费用 {{ modelPriceLabel(model) }}</span>
                  <span v-if="model.type === 'PROMPT'">优先级 {{ model.priority ?? 100 }}</span>
                  <span v-if="model.imageInput">支持图片理解</span>
                  <span v-if="model.referenceImageSupported">支持参考图生成</span>
                </div>
              </div>
              <span class="pill" :class="model.status === 'PUBLISHED' ? 'success' : model.status === 'DRAFT' ? 'running' : 'stopped'">{{ states[model.status] || model.status }}</span>
              <div class="provider-model-actions">
                <button type="button" class="text-action" :disabled="!!busy || !canCreateModel" @click="openModel(model)">编辑</button>
                <button v-if="model.status === 'PUBLISHED'" type="button" class="text-action danger" :disabled="!!busy" @click="emit('model-action', '停用模型', model)">停用</button>
                <button type="button" class="text-action danger" :disabled="!!busy || !['DRAFT', 'SUSPENDED'].includes(model.status)"
                  :title="model.status === 'PUBLISHED' ? '请先停用模型' : undefined" @click="emit('model-action', '删除模型', model)">删除</button>
              </div>
            </article>
            <div v-if="!linkedModels.length" class="empty">{{ modelFilter ? '该分类还没有模型。' : '尚未配置模型，点击「新建模型」添加。' }}</div>
          </div>
        </section>
      </template>

      <section class="provider-tier-guide" aria-label="用户档位权限">
        <strong><Icon name="shield" :size="16"/>用户档位与访问范围</strong>
        <div><span>免费、基础用户</span><span>特价基础、专业档</span></div>
        <div><span>专业用户</span><span>特价基础、专业档 · 高速专业档</span></div>
        <div><span>旗舰用户</span><span>特价基础、专业档 · 高速专业、旗舰档</span></div>
        <p>每次生成从余额扣除的费用由所选模型配置决定。提示词优化优先选择用户可用的最高档位，同档位按优先级数值从小到大选择。</p>
      </section>
    </div>

    <dialog ref="modelDialog" class="modal provider-model-modal" :class="{ 'video-matrix-modal': videoMatrix }"
      aria-labelledby="provider-model-dialog-title" @cancel="busy === 'model' && $event.preventDefault()">
      <header class="panel-heading"><div><h2 id="provider-model-dialog-title">{{ editingModelName ? '编辑为新模型草稿' : '新建模型草稿' }}</h2><p>{{ selected?.name }} · {{ editingModelName ? '保存新修订后，由发布员复核发布。' : '填写供应商模型 ID，并设置用户访问档位。' }}</p></div><button type="button" class="icon-button" aria-label="关闭模型配置" :disabled="busy === 'model'" @click="closeModel"><Icon name="close"/></button></header>
      <form @submit.prevent="saveModel">
        <fieldset :disabled="busy === 'model'" class="provider-form-fieldset">
          <label class="field"><span>模型名称</span><input v-model="modelForm.name" required maxlength="100" placeholder="例如 MerchVibe 提示词助手"></label>
          <div class="field-row"><label class="field"><span>模型分类</span><select v-model="modelForm.type"><option v-for="[id, label] in types" :key="id" :value="id" :disabled="!supportedTypes.includes(id)">{{ label }}</option></select></label><label class="field"><span>模型档位</span><select v-model="modelForm.tier"><option v-for="[id, label] in tiers" :key="id" :value="id">{{ label }}</option></select></label></div>
          <label v-if="modelForm.type !== 'PROMPT'" class="field"><span>生成模式</span><select v-model="modelForm.mode"><option v-for="mode in modelModeOptions" :key="mode" :value="mode">{{ generationModeLabel(mode) }}</option></select></label>
          <label class="field"><span>供应商模型 ID</span><input v-model.trim="modelForm.providerModel" required maxlength="120" :list="modelSuggestions.length ? 'provider-model-suggestions' : undefined"
            placeholder="例如 deepseek-flash 或供应商接入点 ID" spellcheck="false"></label>
          <datalist id="provider-model-suggestions" v-if="modelSuggestions.length"><option v-for="item in modelSuggestions" :key="item.id" :value="item.id"/></datalist>
          <label v-if="canKeepLegacyVideo" class="provider-enabled">
            <input v-model="keepLegacyVideo" type="checkbox">
            <span><strong>使用现有单档规格</strong><small>保留当前修订的清晰度、时长与费用。取消勾选即可设置多档价格。</small></span>
          </label>
          <div class="field-row">
            <label v-if="modelForm.type === 'PROMPT' || legacyVideo" class="field"><span>{{ modelForm.type === 'PROMPT' ? '每次优化费用' : '每次生成费用' }}</span><input :value="modelForm.cost" v-balance-input required type="number" :min="modelForm.type === 'PROMPT' ? 0 : 0.01" max="10000" step="0.01" @input="modelForm.cost = $event.target.value"></label>
            <label class="field"><span>优先级（数值越小越优先）</span><input v-model.number="modelForm.priority" required type="number" min="0" max="10000" step="1"></label>
          </div>
          <template v-if="modelForm.type === 'PROMPT'">
            <p class="empty-note">用于生成任务的后台提示词处理。</p>
            <label v-if="canConfigureImageInput" class="provider-enabled">
              <input v-model="modelForm.imageInput" type="checkbox">
              <span><strong>支持图片输入</strong><small>确认供应商模型支持聊天接口接收图片后启用。带商品图的任务会按档位和优先级选择此类模型。</small></span>
            </label>
          </template>
          <template v-else>
            <p class="empty-note">画面比例由平台统一开放，按需自动适配。</p>
            <label v-if="legacyVideo" class="field"><span>清晰度</span><select v-model="modelForm.quality"><option v-for="quality in videoQualities" :key="quality">{{ quality }}</option></select></label>
            <label v-if="legacyVideo" class="field"><span>视频时长（秒）</span><input v-model.number="modelForm.duration" required type="number" min="4" max="12" step="1"></label>
            <VideoSpecMatrix v-else-if="videoMatrix" v-model="modelForm.videoPrices[modelForm.mode]"
              v-model:default-spec="modelForm.videoDefaultsByMode[modelForm.mode]" :combinations="videoCombinations"/>
            <ImageSpecPrices v-else-if="imageSpecs" v-model="modelForm.imagePrices[modelForm.mode]" :qualities="imageQualities"/>
          </template>
          <label class="field"><span>模型操作原因</span><input v-model.trim="modelForm.reason" required maxlength="200" placeholder="例如 为专业用户增加提示词优化能力"></label>
        </fieldset>
        <p v-if="modelError" class="inline-error" role="alert">{{ modelError }}</p>
        <p v-if="typeUnsupported" class="inline-error">此连接未开放当前模型分类。</p>
        <div class="form-actions"><button type="button" class="button secondary" :disabled="busy === 'model'" @click="closeModel">返回</button><button type="submit" class="button primary" :disabled="!!busy || typeUnsupported">{{ busy === 'model' ? '保存中…' : '保存模型草稿' }}</button></div>
      </form>
    </dialog>
  </section>
</template>
