<script setup>
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { call } from './api'
import { formatBalance } from './balance'
import Icon from './Icon.vue'

const props = defineProps({
  accountId: { type: String, required: true },
  available: { type: [Number, String], required: true },
})
const emit = defineEmits(['balance-update', 'session-expired', 'billing'])
const root = ref(null)
const trigger = ref(null)
const panel = ref(null)
const ledgerTitle = ref(null)
const expandButton = ref(null)
const collapseButton = ref(null)
const moreButton = ref(null)
const open = ref(false)
const summary = shallowRef(null)
const history = shallowRef(null)
const refreshError = ref(false)
const historyError = ref(false)
const loadingMore = ref(false)
const entries = computed(() => history.value?.entries ?? summary.value?.entries ?? [])
const mobile = window.matchMedia('(max-width: 740px)')
const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'short', hour12: false })
const consumptionLabels = { IMAGE: '图片生成', VIDEO: '视频生成' }
let summaryRequest
let historyRequest
let refreshTimer

const availableBalance = computed(() => formatBalance(props.available))

async function refresh(force = false) {
  if (summaryRequest && !force) return
  summaryRequest?.abort()
  const request = new AbortController()
  const accountId = props.accountId
  summaryRequest = request
  refreshError.value = false
  try {
    const result = await call('/wallet?limit=3', { signal: request.signal })
    if (!request.signal.aborted) {
      summary.value = result
      emit('balance-update', accountId, result.available)
    }
  } catch (error) {
    if (request.signal.aborted) return
    if (error.status === 401) emit('session-expired')
    else refreshError.value = true
  } finally {
    if (summaryRequest === request) summaryRequest = null
  }
}

async function loadMore() {
  const cursor = history.value?.nextCursor
  if (!cursor || loadingMore.value) return
  const request = new AbortController()
  historyRequest = request
  historyError.value = false
  loadingMore.value = true
  try {
    const params = new URLSearchParams({ limit: '20', before: cursor })
    const result = await call('/wallet?' + params, { signal: request.signal })
    if (request.signal.aborted) return
    const moreHadFocus = document.activeElement === moreButton.value
    history.value = { entries: [...history.value.entries, ...result.entries], nextCursor: result.nextCursor }
    if (!result.nextCursor && moreHadFocus) {
      await nextTick()
      collapseButton.value?.focus({ preventScroll: true })
    }
  } catch (error) {
    if (request.signal.aborted) return
    if (error.status === 401) emit('session-expired')
    else historyError.value = true
  } finally {
    if (historyRequest === request) {
      historyRequest = null
      loadingMore.value = false
    }
  }
}

function resetHistory() {
  historyRequest?.abort()
  historyRequest = null
  loadingMore.value = false
  historyError.value = false
  history.value = null
}

async function expandHistory() {
  history.value = summary.value
  await nextTick()
  ledgerTitle.value?.focus({ preventScroll: true })
  void loadMore()
}

async function collapseHistory() {
  resetHistory()
  await nextTick()
  expandButton.value?.focus({ preventScroll: true })
}

function closePanel(restoreFocus = false) {
  if (!open.value) return
  open.value = false
  panel.value.close()
  resetHistory()
  if (restoreFocus) trigger.value?.focus()
}

function openPanel() {
  if (open.value) return
  if (mobile.matches) panel.value.showModal()
  else panel.value.show()
  open.value = true
  void refresh()
}

function togglePanel() {
  if (open.value) closePanel(true)
  else openPanel()
}

function closeOutside(event) {
  if (!mobile.matches && open.value && !root.value.contains(event.target)) closePanel()
}

function closeOnFocusExit(event) {
  if (!mobile.matches && event.relatedTarget && !root.value.contains(event.relatedTarget)) closePanel()
}

function closeOnEscape(event) {
  if (!open.value || event.key !== 'Escape' || event.defaultPrevented) return
  event.preventDefault()
  closePanel(true)
}

function resizePanel() {
  closePanel(true)
}

function refreshVisible() {
  if (!document.hidden) void refresh()
}

defineExpose({ openPanel, refresh })

onMounted(() => {
  void refresh()
  refreshTimer = window.setInterval(refreshVisible, 15000)
  document.addEventListener('visibilitychange', refreshVisible)
  document.addEventListener('pointerdown', closeOutside)
  document.addEventListener('keydown', closeOnEscape)
  window.addEventListener('focus', refreshVisible)
  mobile.addEventListener('change', resizePanel)
})

onUnmounted(() => {
  summaryRequest?.abort()
  historyRequest?.abort()
  window.clearInterval(refreshTimer)
  document.removeEventListener('visibilitychange', refreshVisible)
  document.removeEventListener('pointerdown', closeOutside)
  document.removeEventListener('keydown', closeOnEscape)
  window.removeEventListener('focus', refreshVisible)
  mobile.removeEventListener('change', resizePanel)
})
</script>

<template>
  <div ref="root" class="account-assets" @focusout="closeOnFocusExit">
    <button ref="trigger" class="topbar-btn credit-btn credit-trigger" type="button"
      :aria-label="`可用余额 ${availableBalance}，查看账户资产`" aria-haspopup="dialog"
      :aria-expanded="open" aria-controls="account-assets-panel"
      :title="`余额 ${availableBalance}`" @click="togglePanel">
      <Icon name="spark" /><span>余额 {{ availableBalance }}</span><Icon class="asset-arrow" name="down" />
    </button>

    <dialog ref="panel" id="account-assets-panel" class="asset-panel" aria-labelledby="account-assets-title"
      @cancel.prevent="closePanel(true)" @click.self="closePanel(true)">
      <div class="asset-content">
        <header class="asset-heading">
          <h2 id="account-assets-title">账户资产</h2>
          <button class="asset-link" type="button" @click="closePanel(false); emit('billing')">充值与账单</button>
          <button class="topbar-btn asset-close" type="button" aria-label="关闭账户资产" @click="closePanel(true)">
            <Icon name="close" />
          </button>
        </header>
        <dl class="asset-totals">
          <div class="asset-total">
            <dt>可用余额</dt>
            <dd class="asset-available">{{ availableBalance }}</dd>
          </div>
          <div class="asset-total">
            <dt>冻结余额</dt>
            <dd>{{ formatBalance(summary?.held) }}</dd>
          </div>
        </dl>
        <div class="asset-ledger">
          <h3 ref="ledgerTitle" tabindex="-1">{{ history ? '全部余额明细' : '最近 3 条余额明细' }}</h3>
          <p v-if="refreshError" class="asset-status" role="status">
            {{ summary ? '余额暂未更新' : '暂时无法加载余额明细' }}
            <button class="asset-link" type="button" @click="refresh(true)">重试</button>
          </p>
          <p v-else-if="!summary" class="asset-status" role="status">正在加载余额明细…</p>
          <p v-if="summary && !entries.length" class="asset-status">暂无余额明细</p>
          <ol v-if="entries.length" class="asset-entries">
            <li v-for="entry in entries" :key="entry.id" class="asset-entry">
              <div>
                <span>{{ entry.kind === 'CREDIT' ? '余额入账' : (consumptionLabels[entry.generationType] || '余额扣除') }}</span>
                <time :datetime="entry.createdAt">{{ dateFormat.format(new Date(entry.createdAt)) }}</time>
              </div>
              <b :class="{ 'asset-earned': entry.kind === 'CREDIT' }">{{ entry.kind === 'CREDIT' ? '+' : '−' }}{{ formatBalance(entry.points) }}</b>
            </li>
          </ol>
          <div v-if="entries.length" class="asset-ledger-actions">
            <button v-if="!history" ref="expandButton" class="asset-link" type="button" @click="expandHistory">查看全部明细 <Icon name="chevron" /></button>
            <template v-else>
              <button ref="collapseButton" class="asset-link" type="button" @click="collapseHistory">收起明细</button>
              <button v-if="history.nextCursor" ref="moreButton" class="asset-link" type="button"
                :aria-disabled="loadingMore" @click="loadMore">
                {{ loadingMore ? '加载中…' : (historyError ? '重试加载明细' : '加载更多明细') }}
              </button>
            </template>
          </div>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.account-assets { position: relative; }
.credit-trigger[aria-expanded="true"] { background: var(--theme-surface-raised); border-color: var(--theme-line); }
.credit-trigger .asset-arrow { width: 12px; height: 12px; flex: 0 0 auto; color: var(--hint); }
.asset-panel {
  position: absolute;
  inset: calc(100% + 8px) 0 auto auto;
  margin: 0;
  width: min(350px, calc(100vw - 24px));
  max-height: min(510px, calc(100dvh - 120px));
  padding: 0;
  overflow: auto;
  overscroll-behavior: contain;
  border: 1px solid var(--theme-line);
  border-radius: 16px;
  background: var(--theme-surface);
  color: var(--ink);
  box-shadow: 0 16px 42px #0008;
}
.asset-content { padding: 16px; }
.asset-heading { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 12px; }
.asset-heading h2, .asset-ledger h3 { margin: 0; }
.asset-heading h2 { font-size: 16px; }
.asset-close { min-height: 31px; width: 31px; padding: 0; color: var(--hint); }
.asset-totals { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin: 0 0 17px; }
.asset-total { padding: 10px; border: 1px solid var(--theme-line); border-radius: 10px; background: var(--theme-surface-raised); }
.asset-total dt, .asset-entry time, .asset-status { font-size: 12px; color: var(--hint); }
.asset-total dd { margin: 4px 0 0; font-size: 19px; font-weight: 650; overflow-wrap: anywhere; }
.asset-available, .asset-earned { color: var(--theme-accent); }
.asset-ledger h3 { font-size: 13px; }
.asset-status { margin: 14px 0 4px; }
.asset-entries { margin: 5px 0 0; padding: 0; list-style: none; }
.asset-entry { display: grid; grid-template-columns: minmax(86px, 1fr) minmax(0, auto); align-items: center; gap: 12px; padding: 8px 0; border-bottom: 1px solid var(--theme-line); font-size: 13px; }
.asset-entry time { display: block; margin-top: 3px; }
.asset-entry b { font-weight: 650; text-align: right; overflow-wrap: anywhere; }
.asset-ledger-actions { display: flex; justify-content: space-between; gap: 12px; margin-top: 10px; }
.asset-ledger-actions .asset-link:only-child { margin-left: auto; }
.asset-link { display: inline-flex; align-items: center; gap: 4px; min-height: 30px; padding: 0 3px; background: transparent; border: 0; color: var(--theme-accent); font-size: 13px; }
.asset-link:hover { text-decoration: underline; }
.asset-link[aria-disabled="true"] { cursor: wait; opacity: .7; text-decoration: none; }
.asset-link .icon { width: 13px; height: 13px; }

@media (max-width: 740px) {
  .credit-trigger .asset-arrow { display: none; }
  .asset-panel {
    position: fixed;
    inset: auto 0 0;
    width: 100%;
    max-width: none;
    max-height: min(75dvh, 560px);
    border-radius: 18px 18px 0 0;
  }
  .asset-panel::backdrop { background: #080b12a8; }
  .asset-content { padding-bottom: max(16px, env(safe-area-inset-bottom)); }
}
</style>
