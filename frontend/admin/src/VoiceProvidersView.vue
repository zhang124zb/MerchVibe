<script setup>
import { formatBalance, isBalanceAmount, parseBalanceInput, vBalanceInput } from './balance.js'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import Icon from './Icon.vue'
import { api } from './api.js'

const props = defineProps({ query: { type: String, default: '' } })
const emit = defineEmits(['changed', 'unauthorized'])
const endpoint = '/voice-providers'
const state = shallowRef(null)
const selection = ref('')
const requestKind = ref('')
const needsReload = ref(false)
const error = ref('')
const notice = ref('')
const apiKey = ref('')
const workspaceId = ref('')
const reason = ref('')
const points = ref('')
const publishDialog = ref(null)
const publishReasonInput = ref(null)
const publishReason = ref('')
const publishError = ref('')
let requestController

const busy = computed(() => Boolean(requestKind.value))
const providers = computed(() => state.value?.providers ?? [])
const activeProvider = computed(() => providers.value.find(({ id }) => id === state.value?.activeId))
const enabledModelCount = computed(() => providers.value.filter(({ enabled }) => enabled).length)
const visibleProviders = computed(() => {
  const term = props.query.trim().toLowerCase()
  return providers.value.filter(({ label, model }) => !term || [label, model].some(value => String(value ?? '').toLowerCase().includes(term)))
})
const selected = computed(() =>
  visibleProviders.value.find(({ id }) => id === selection.value) ??
  visibleProviders.value.find(({ id }) => id === activeProvider.value?.id) ??
  visibleProviders.value[0])
const dirty = computed(() => Boolean(apiKey.value.trim()) || (
  selected.value?.id === 'cosyvoice' && Boolean(workspaceId.value.trim()) && workspaceId.value.trim() !== selected.value.workspaceId
))
const ready = computed(() => selected.value?.implemented && !busy.value && !needsReload.value && Boolean(reason.value.trim()))
const canSave = computed(() => ready.value && dirty.value)
const canChangeAvailability = computed(() => ready.value && !dirty.value && selected.value.configured
  && (selected.value.enabled || selected.value.publishedPrice))
const canActivate = computed(() => canChangeAvailability.value && selected.value.publishedPrice
  && selected.value.id !== activeProvider.value?.id)
const originalPoints = computed(() => selected.value?.draftPrice?.points ?? selected.value?.publishedPrice?.points ?? '')
const enteredPoints = computed(() => parseBalanceInput(points.value))
const priceDirty = computed(() => (points.value === '' ? '' : enteredPoints.value) !== originalPoints.value)
const canSavePrice = computed(() => selected.value?.implemented && !busy.value && !needsReload.value && priceDirty.value
  && isBalanceAmount(enteredPoints.value, 0.01, 1000))
const canPublishPrice = computed(() => Boolean(selected.value?.draftPrice) && !busy.value && !needsReload.value && !priceDirty.value)

function resetForm() {
  apiKey.value = ''
  workspaceId.value = selected.value?.workspaceId ?? ''
  reason.value = ''
  points.value = originalPoints.value
}

watch(selected, resetForm)

async function request(kind, path, method, body) {
  if (busy.value) return false
  const controller = new AbortController()
  requestController = controller
  requestKind.value = kind
  const failure = kind === 'publish-price' ? publishError : error
  error.value = ''
  failure.value = ''
  notice.value = ''
  try {
    const result = await api(endpoint + path, {
      method, signal: controller.signal, cache: 'no-store',
      ...(body ? { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {}),
    })
    if (controller.signal.aborted) return false
    if (!Array.isArray(result?.providers)) throw new Error('Invalid voice provider catalog')
    state.value = result
    needsReload.value = false
    resetForm()
    return true
  } catch (problem) {
    if (controller.signal.aborted) return false
    if (problem.status === 401 || problem.status === 403) emit('unauthorized')
    if (problem.status === 409) {
      needsReload.value = true
      failure.value = '配置状态已变化，请重新读取后再操作。'
    } else if (kind !== 'load' && (!problem.status || problem.status >= 500)) {
      needsReload.value = true
      failure.value = '暂时无法确认配置是否生效，请重新读取。'
    } else {
      failure.value = problem.status ? problem.message : '暂时无法读取语音模型，请重试。'
    }
    return false
  } finally {
    if (requestController === controller) {
      requestController = undefined
      requestKind.value = ''
    }
  }
}

async function load() {
  apiKey.value = ''
  await request('load', '', 'GET')
}

function selectProvider(id) {
  selection.value = id
  notice.value = ''
  if (!needsReload.value) error.value = ''
}

async function save() {
  if (!canSave.value) return
  const provider = selected.value
  const key = apiKey.value.trim()
  const workspace = workspaceId.value.trim()
  const body = { version: provider.version, reason: reason.value.trim() }
  if (key) body.apiKey = key
  if (provider.id === 'cosyvoice' && workspace && workspace !== provider.workspaceId) body.workspaceId = workspace
  apiKey.value = ''
  if (await request('save', '/' + encodeURIComponent(provider.id), 'PUT', body)) {
    notice.value = '通道配置已保存。'
    emit('changed')
  }
}

async function activate() {
  if (!canActivate.value) return
  const provider = selected.value
  const body = { version: provider.version, reason: reason.value.trim() }
  apiKey.value = ''
  if (await request('activate', '/' + encodeURIComponent(provider.id) + '/activate', 'POST', body)) {
    notice.value = provider.label + ' 已设为默认口播模型。'
    emit('changed')
  }
}

async function changeAvailability() {
  if (!canChangeAvailability.value) return
  const provider = selected.value
  const body = { version: provider.version, enabled: !provider.enabled, reason: reason.value.trim() }
  if (await request('availability', '/' + encodeURIComponent(provider.id) + '/availability', 'PUT', body)) {
    notice.value = provider.label + (body.enabled ? ' 已对用户开放。' : ' 已停止开放。')
    emit('changed')
  }
}

function priceMutation(provider) {
  return {
    expectedPublishedRevision: provider.publishedPrice?.revision ?? null,
    expectedDraftRevision: provider.draftPrice?.revision ?? null,
  }
}

async function savePrice() {
  if (!canSavePrice.value) return
  const provider = selected.value
  const body = { ...priceMutation(provider), points: enteredPoints.value }
  if (await request('save-price', '/' + encodeURIComponent(provider.id) + '/price-draft', 'PUT', body)) {
    notice.value = '口播费用草稿已保存。'
    emit('changed')
  }
}

function openPublish() {
  if (!canPublishPrice.value) return
  publishReason.value = ''
  publishError.value = ''
  publishDialog.value.showModal()
  void nextTick(() => publishReasonInput.value?.focus())
}

async function publishPrice() {
  if (!canPublishPrice.value || !publishReason.value.trim()) return
  const provider = selected.value
  const body = { ...priceMutation(provider), reason: publishReason.value.trim() }
  if (await request('publish-price', '/' + encodeURIComponent(provider.id) + '/price-publish', 'POST', body)) {
    publishDialog.value.close()
    notice.value = '口播费用已发布，新报价已生效。'
    emit('changed')
  }
}

function closePublish() {
  if (!busy.value) publishDialog.value.close()
}

function status(provider) {
  if (provider.id === activeProvider.value?.id && provider.enabled) return { label: '默认模型', tone: 'success' }
  if (provider.enabled) return { label: '已开放', tone: 'success' }
  if (!provider.implemented) return { label: '仅供查阅', tone: 'stopped' }
  if (provider.configured) return { label: '已配置', tone: 'running' }
  return { label: '待配置', tone: 'queued' }
}

function providerNotes(provider) {
  return Array.isArray(provider.notes) ? provider.notes : provider.notes ? [provider.notes] : []
}

onMounted(load)
onBeforeUnmount(() => requestController?.abort())
</script>

<template>
  <section class="panel list-panel voice-panel" aria-labelledby="voice-title">
    <header class="panel-heading">
      <div>
        <h2 id="voice-title">语音合成通道</h2>
        <p v-if="state">{{ activeProvider ? '默认模型 ' + activeProvider.label + ' · 已开放 ' + enabledModelCount + ' 个模型'
          : enabledModelCount ? '已开放 ' + enabledModelCount + ' 个模型' : '暂无已开放的后台模型。' }}</p>
      </div>
      <button type="button" class="button secondary compact" :disabled="busy" @click="load">
        <Icon name="refresh" :size="16"/>重新读取
      </button>
    </header>
    <p v-if="notice" class="voice-notice" role="status">{{ notice }}</p>
    <p v-if="error" class="error-banner" role="alert">{{ error }}</p>
    <p v-if="!state && busy" class="empty" role="status">正在读取语音模型…</p>
    <p v-else-if="state && !selected" class="empty" role="status">{{ query.trim() ? '没有符合条件的语音模型。' : '暂无语音模型。' }}</p>
    <div v-if="selected" class="voice-layout" :aria-busy="busy">
      <nav class="voice-catalog" aria-label="语音模型">
        <button v-for="provider in visibleProviders" :key="provider.id" type="button"
          class="voice-option" :class="{ selected: selected.id === provider.id }"
          :aria-pressed="selected.id === provider.id" :disabled="busy" @click="selectProvider(provider.id)">
          <span>{{ provider.label }}</span>
          <span class="pill" :class="status(provider).tone">{{ status(provider).label }}</span>
        </button>
      </nav>

      <article class="voice-detail">
        <h3>{{ selected.label }}</h3>
        <dl class="voice-metadata">
          <div><dt>模型</dt><dd>{{ selected.model || '—' }}</dd></div>
          <div v-if="selected.endpoint"><dt>接口地址</dt><dd class="voice-address">{{ selected.endpoint }}</dd></div>
          <div v-if="selected.alignment"><dt>字幕对齐</dt><dd>{{ selected.alignment }}</dd></div>
          <div v-if="selected.voices?.length"><dt>音色</dt><dd>{{ selected.voices.map(({ label, id }) => label || id).join('、') }}</dd></div>
        </dl>
        <ul v-if="providerNotes(selected).length" class="voice-notes">
          <li v-for="(note, index) in providerNotes(selected)" :key="index">{{ note }}</li>
        </ul>

        <form v-if="selected.implemented" class="voice-form" autocomplete="off" @submit.prevent="save">
          <label class="field">
            <span>API 密钥</span>
            <input v-model.trim="apiKey" type="password" autocomplete="new-password" spellcheck="false" maxlength="500"
              pattern="[!-~]+" title="请输入不含空格的 API 密钥"
              :placeholder="selected.configured ? '已配置 · 留空保留现有密钥' : '输入当前厂商的 API 密钥'"
              :required="!selected.configured" :disabled="busy || needsReload">
          </label>
          <label v-if="selected.id === 'cosyvoice'" class="field">
            <span>百炼工作空间 ID</span>
            <input v-model.trim="workspaceId" type="text" spellcheck="false" maxlength="63"
              pattern="[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?" title="使用小写字母、数字和连字符，首尾为字母或数字"
              :placeholder="selected.workspaceId ? '留空保留已配置的工作空间' : '输入百炼工作空间 ID'"
              :required="!selected.workspaceId" :disabled="busy || needsReload">
          </label>
          <label class="field">
            <span>操作原因</span>
            <textarea v-model="reason" rows="2" maxlength="200" required
              placeholder="用于操作审计，请勿填入密钥" :disabled="busy || needsReload"/>
          </label>
          <div class="form-actions">
            <button type="submit" class="button primary" :disabled="!canSave">{{ requestKind === 'save' ? '正在保存…' : '保存配置' }}</button>
            <button type="button" class="button secondary" :disabled="!canChangeAvailability" @click="changeAvailability">
              {{ requestKind === 'availability' ? '正在更新…' : selected.enabled ? '停止开放' : '向用户开放' }}
            </button>
            <button v-if="selected.id !== activeProvider?.id" type="button" class="button secondary" :disabled="!canActivate" @click="activate">
              {{ requestKind === 'activate' ? '正在更新…' : selected.enabled ? '设为默认' : '开放并设为默认' }}
            </button>
          </div>
          <p v-if="selected.configured && !selected.publishedPrice" class="voice-catalog-note">发布口播费用后即可向用户开放。</p>
        </form>
        <p v-else class="voice-catalog-note">此条目仅供选型参考。</p>

        <form v-if="selected.implemented" class="voice-pricing" @submit.prevent="savePrice">
          <h4>口播费用（含同步字幕）</h4>
          <p class="voice-price-status">
            <span>当前价格 <strong>{{ selected.publishedPrice ? formatBalance(selected.publishedPrice.points) + '／次' : '尚未发布' }}</strong></span>
            <span v-if="selected.draftPrice" class="pill queued">有待发布草稿</span>
          </p>
          <label class="field">
            <span>草稿费用／次</span>
            <input :value="points" v-balance-input type="number" min="0.01" max="1000" step="0.01" required
              :disabled="busy || needsReload" placeholder="输入单次费用" @input="points = $event.target.value">
          </label>
          <div class="form-actions">
            <button type="submit" class="button secondary" :disabled="!canSavePrice">{{ requestKind === 'save-price' ? '正在保存…' : '保存草稿' }}</button>
            <button type="button" class="button primary" :disabled="!canPublishPrice" @click="openPublish">发布草稿</button>
          </div>
        </form>
      </article>
    </div>

    <dialog ref="publishDialog" class="modal" aria-labelledby="voice-publish-title" @cancel="busy && $event.preventDefault()">
      <header class="panel-heading">
        <div>
          <h2 id="voice-publish-title">发布口播费用</h2>
          <p>{{ selected?.label }}</p>
        </div>
        <button type="button" class="icon-button" aria-label="关闭发布窗口" :disabled="busy" @click="closePublish"><Icon name="close"/></button>
      </header>
      <form v-if="selected?.draftPrice" @submit.prevent="publishPrice">
        <p class="voice-price-preview">{{ formatBalance(selected.publishedPrice?.points, '未发布') }} → <strong>{{ formatBalance(selected.draftPrice.points) }}／次</strong></p>
        <p class="voice-catalog-note">发布后新报价按此价格计算，已确认的任务按原报价执行。</p>
        <label class="field">
          <span>发布原因</span>
          <textarea ref="publishReasonInput" v-model="publishReason" maxlength="200" rows="3" required :disabled="busy || needsReload"/>
        </label>
        <p v-if="publishError" class="inline-error" role="alert">{{ publishError }}</p>
        <div class="form-actions">
          <button type="button" class="button secondary" :disabled="busy" @click="closePublish">返回</button>
          <button v-if="needsReload" type="button" class="button primary" :disabled="busy" @click="closePublish(); load()">重新读取配置</button>
          <button v-else type="submit" class="button primary" :disabled="!canPublishPrice || !publishReason.trim()">
            {{ requestKind === 'publish-price' ? '正在发布…' : '确认发布' }}
          </button>
        </div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.voice-layout { display: grid; grid-template-columns: minmax(200px, 30%) minmax(0, 1fr); gap: clamp(16px, 3vw, 32px); margin-top: 20px; }
.voice-catalog { align-self: start; display: grid; gap: 6px; }
.voice-option { display: flex; align-items: center; justify-content: space-between; gap: 8px; width: 100%; min-height: 48px; padding: 8px 11px; border: 1px solid var(--line); border-radius: 9px; color: var(--ink); background: var(--paper); text-align: left; font-size: 13px; line-height: 1.35; overflow-wrap: anywhere; }
.voice-option:hover:enabled, .voice-option.selected { border-color: var(--accent); }
.voice-option.selected { background: var(--accent-soft); }
.voice-option .pill { white-space: nowrap; }
.voice-detail { min-width: 0; }
.voice-detail h3 { margin: 3px 0 14px; font-size: 17px; }
.voice-metadata { display: grid; gap: 9px; padding: 13px 15px; margin: 0 0 14px; border: 1px solid var(--line); border-radius: 9px; background: var(--field); font-size: 13px; }
.voice-metadata > div { display: grid; grid-template-columns: 7em minmax(0, 1fr); gap: 6px; align-items: baseline; }
.voice-metadata dt, .voice-notes, .voice-catalog-note { color: var(--muted); }
.voice-metadata dd { margin: 0; overflow-wrap: anywhere; }
.voice-address { font-family: ui-monospace, monospace; }
.voice-notes { padding-inline-start: 17px; font-size: 13px; line-height: 1.65; }
.voice-notice { padding: 8px 10px; border: 1px solid var(--line); border-radius: 9px; background: var(--accent-soft); font-size: 13px; }
.voice-form { margin-top: 18px; }
.voice-catalog-note { font-size: 13px; line-height: 1.6; }
.voice-pricing { border-top: 1px solid var(--line); margin-top: 22px; padding-top: 16px; }
.voice-pricing h4 { margin: 0 0 8px; font-size: 15px; }
.voice-price-status { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 0 0 12px; font-size: 13px; color: var(--muted); }
.voice-price-status strong, .voice-price-preview strong { color: var(--ink); }
.voice-pricing .field { max-width: 180px; }
.voice-price-preview { border-radius: 8px; background: var(--field); padding: 10px 13px; font-size: 14px; }
@media (max-width: 840px) {
  .voice-layout { grid-template-columns: minmax(0, 1fr); }
  .voice-catalog { grid-template-columns: repeat(auto-fit, minmax(min(190px, 100%), 1fr)); }
}
@media (max-width: 420px) {
  .voice-metadata > div { grid-template-columns: minmax(0, 1fr); gap: 3px; }
}
</style>
