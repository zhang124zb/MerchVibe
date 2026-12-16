<script setup>
import { formatBalance, isBalanceAmount, parseBalanceInput, vBalanceInput } from './balance.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef } from 'vue'
import Icon from './Icon.vue'
import { api } from './api.js'

const emit = defineEmits(['unauthorized'])
const endpoint = '/skills/commerce'
const features = [
  { id: 'logo', label: '品牌角标', media: '图片、视频' },
  { id: 'captions', label: '卖点字幕', media: '视频' },
  { id: 'advancedStyle', label: '高级字幕样式', media: '视频' },
  { id: 'music', label: '背景音乐', media: '视频' },
  { id: 'voiceover', label: '商品口播（部署通道备用价）', media: '视频' },
]
const config = shallowRef(null)
const prices = reactive({ logo: '', captions: '', advancedStyle: '', music: '', voiceover: '' })
const operation = ref('')
const notice = ref('')
const error = ref('')
const dialogError = ref('')
const needsReload = ref(false)
const dialog = ref(null)
const reasonInput = ref(null)
const reason = ref('')
let activeRequest

const busy = computed(() => Boolean(operation.value))
const originalPrices = computed(() => config.value?.draft?.prices ?? config.value?.published.prices)
const enteredPrices = computed(() => Object.fromEntries(features.map(({ id }) => [id, parseBalanceInput(prices[id])])))
const dirty = computed(() => originalPrices.value && features.some(({ id }) => enteredPrices.value[id] !== originalPrices.value[id]))
const canSave = computed(() => dirty.value && validPrices(enteredPrices.value) && !busy.value && !needsReload.value)
const canPublish = computed(() => config.value?.draft && !dirty.value && !busy.value && !needsReload.value)

function validPrices(values) {
  return features.every(({ id }) => isBalanceAmount(values?.[id], 0.01, 1000))
}

function applyState(result) {
  if (!Number.isInteger(result?.published?.revision) || !validPrices(result.published.prices)
      || (result.draft && (!Number.isInteger(result.draft.revision) || !validPrices(result.draft.prices)))) {
    throw new Error('技能费用配置格式无效')
  }
  config.value = result
  Object.assign(prices, originalPrices.value)
  needsReload.value = false
}

function expectedRevisions() {
  return {
    expectedPublishedRevision: config.value.published.revision,
    expectedDraftRevision: config.value.draft?.revision ?? null,
  }
}

async function request(stage, path, method, body) {
  if (busy.value) return false
  const controller = new AbortController()
  activeRequest = controller
  operation.value = stage
  const failure = stage === 'publish' ? dialogError : error
  failure.value = ''
  notice.value = ''
  try {
    const result = await api(endpoint + path, {
      method, signal: controller.signal, cache: 'no-store',
      ...(body === undefined ? {} : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
    })
    if (controller.signal.aborted) return false
    applyState(result)
    return true
  } catch (problem) {
    if (controller.signal.aborted) return false
    if (problem.status === 401 || problem.status === 403) emit('unauthorized')
    if (problem.status === 409) {
      needsReload.value = true
      failure.value = problem.message || '费用配置已更新，请重新读取后再操作。'
    } else if (stage !== 'load' && (!problem.status || problem.status >= 500)) {
      needsReload.value = true
      failure.value = '操作结果暂未确认，请重新读取配置。'
    } else {
      failure.value = problem.status ? problem.message : '暂时无法读取费用配置，请重试。'
    }
    return false
  } finally {
    if (activeRequest === controller) {
      activeRequest = undefined
      operation.value = ''
    }
  }
}

async function load() {
  await request('load', '', 'GET')
}

async function saveDraft() {
  if (!canSave.value) return
  const saved = await request('save', '/draft', 'PUT', { ...expectedRevisions(), prices: enteredPrices.value })
  if (saved) notice.value = '费用草稿已保存。'
}

function openPublish() {
  if (!canPublish.value) return
  reason.value = ''
  dialogError.value = ''
  dialog.value.showModal()
  void nextTick(() => reasonInput.value?.focus())
}

function closePublish() {
  if (!busy.value) dialog.value.close()
}

async function publish() {
  if (!canPublish.value || !reason.value.trim()) return
  const published = await request('publish', '/publish', 'POST', { ...expectedRevisions(), reason: reason.value.trim() })
  if (published) {
    notice.value = '新版费用已发布，新报价已生效。'
    dialog.value?.close()
  }
}

async function reloadAfterPublish() {
  closePublish()
  await load()
}

onMounted(load)
onBeforeUnmount(() => activeRequest?.abort())
</script>

<template>
  <section class="panel list-panel" aria-labelledby="commerce-pricing-title">
    <header class="panel-heading">
      <div>
        <h2 id="commerce-pricing-title">电商增强费用</h2>
        <p>各功能按次计费。发布后，新报价按新版费用计算。</p>
      </div>
      <button type="button" class="button secondary compact" :disabled="busy" @click="load">
        <Icon name="refresh" :size="16"/>重新读取
      </button>
    </header>

    <p v-if="notice" class="pricing-notice" role="status">{{ notice }}</p>
    <p v-if="error" class="error-banner" role="alert">{{ error }}</p>
    <p v-if="!config && busy" class="empty" role="status">正在读取费用配置…</p>

    <form v-if="config" @submit.prevent="saveDraft">
      <div class="pricing-summary">
        <span class="pill success">{{ config.published.revision ? '已发布版本 ' + config.published.revision : '默认费用' }}</span>
        <span v-if="config.draft" class="pill queued">有待发布草稿</span>
        <span v-if="dirty" class="muted">有未保存的修改</span>
      </div>
      <div class="table-scroll">
        <table class="pricing-table">
          <thead>
            <tr><th scope="col">功能</th><th scope="col">适用素材</th><th scope="col">当前费用</th><th scope="col">草稿费用</th></tr>
          </thead>
          <tbody>
            <tr v-for="feature in features" :key="feature.id">
              <th scope="row">{{ feature.label }}</th>
              <td>{{ feature.media }}</td>
              <td>{{ formatBalance(config.published.prices[feature.id]) }}</td>
              <td class="pricing-input">
                <input :value="prices[feature.id]" v-balance-input type="number" min="0.01" max="1000" step="0.01" required
                  :aria-label="`${feature.label}草稿费用`" :disabled="busy || needsReload"
                  @input="prices[feature.id] = $event.target.value">
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="form-actions pricing-actions">
        <button type="submit" class="button secondary" :disabled="!canSave">
          {{ operation === 'save' ? '保存中…' : '保存草稿' }}
        </button>
        <button type="button" class="button primary" :disabled="!canPublish" @click="openPublish">发布草稿</button>
      </div>
    </form>

    <dialog ref="dialog" class="modal pricing-dialog" aria-labelledby="commerce-publish-title" @cancel="busy && $event.preventDefault()">
      <header class="panel-heading">
        <div>
          <h2 id="commerce-publish-title">发布电商增强费用</h2>
          <p>发布后即时生效，已提交的任务按原报价结算。</p>
        </div>
        <button type="button" class="icon-button" aria-label="关闭发布窗口" :disabled="busy" @click="closePublish"><Icon name="close"/></button>
      </header>
      <form v-if="config?.draft" @submit.prevent="publish">
        <dl class="price-comparison">
          <template v-for="feature in features" :key="feature.id">
            <dt>{{ feature.label }}</dt>
            <dd>{{ formatBalance(config.published.prices[feature.id]) }} → <strong>{{ formatBalance(config.draft.prices[feature.id]) }}</strong></dd>
          </template>
        </dl>
        <label class="field">
          <span>发布原因</span>
          <textarea ref="reasonInput" v-model="reason" maxlength="200" rows="3" required :disabled="busy || needsReload"/>
        </label>
        <p v-if="dialogError" class="inline-error" role="alert">{{ dialogError }}</p>
        <div class="form-actions">
          <button type="button" class="button secondary" :disabled="busy" @click="closePublish">返回</button>
          <button v-if="needsReload" type="button" class="button primary" :disabled="busy" @click="reloadAfterPublish">重新读取配置</button>
          <button v-else type="submit" class="button primary" :disabled="!canPublish || !reason.trim()">
            {{ operation === 'publish' ? '发布中…' : '确认发布' }}
          </button>
        </div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.pricing-summary { display: flex; align-items: center; flex-wrap: wrap; gap: 9px; margin-bottom: 7px; font-size: 12px; }
.pricing-table { min-width: 430px; }
.pricing-table th[scope='row'] { font-weight: 650; color: var(--ink); }
.pricing-input input { width: 100px; min-height: 35px; padding: 5px 9px; border: 1px solid var(--line); border-radius: 8px; background: var(--field); color: var(--ink); font: inherit; }
.pricing-actions { margin-top: 16px; }
.pricing-notice { margin-bottom: 12px; font-size: 13px; color: var(--accent); }
.pricing-dialog { width: min(480px, calc(100% - 28px)); }
.price-comparison { display: grid; grid-template-columns: minmax(0, 1fr) max-content; gap: 10px 14px; margin: 0 0 16px; padding: 12px; border-radius: 8px; background: var(--field); font-size: 13px; }
.price-comparison dd { margin: 0; }
</style>
