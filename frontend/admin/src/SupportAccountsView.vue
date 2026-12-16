<script setup>
import { onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import Icon from './Icon.vue'
import { api } from './api.js'

const emit = defineEmits(['changed', 'unauthorized'])
const endpoint = '/support-accounts'
const time = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
const search = ref('')
const query = ref('')
const items = ref([])
const pages = ref([null])
const nextCursor = ref(null)
const loading = ref(false)
const listError = ref('')
const dialog = ref(null)
const form = reactive({ email: '', name: '', reason: '' })
const receipt = ref(null)
const passwordText = ref(null)
const busy = ref(false)
const operationError = ref('')
const unconfirmed = ref(false)
const copyMessage = ref('')
let listRequest
let createRequest

function displayTime(value) {
  const date = Date.parse(value)
  return Number.isFinite(date) ? time.format(date) : '—'
}

function accountStatus(account) {
  if (!account.enabled) return '已停用'
  if (!account.mustChangePassword) return '已启用'
  return Date.parse(account.temporaryPasswordExpiresAt) <= Date.now() ? '临时密码已过期' : '待首次改密'
}

async function load(cursors = [null]) {
  listRequest?.abort()
  const request = new AbortController()
  listRequest = request
  loading.value = true
  listError.value = ''
  const params = new URLSearchParams({ q: query.value })
  if (cursors.at(-1)) params.set('cursor', cursors.at(-1))
  try {
    const result = await api(endpoint + '?' + params, { cache: 'no-store', signal: request.signal })
    if (request.signal.aborted) return
    items.value = result.items
    nextCursor.value = result.nextCursor
    pages.value = cursors
  } catch (problem) {
    if (request.signal.aborted) return
    if (problem.status === 401 || problem.status === 403) emit('unauthorized')
    listError.value = problem.status ? problem.message : '暂时无法读取客服账号，请重试。'
  } finally {
    if (listRequest === request) loading.value = false
  }
}

function searchAccounts() {
  query.value = search.value.trim()
  items.value = []
  pages.value = [null]
  nextCursor.value = null
  void load()
}

function resetDialog() {
  createRequest?.abort()
  if (passwordText.value) passwordText.value.textContent = ''
  receipt.value = null
  Object.assign(form, { email: '', name: '', reason: '' })
  copyMessage.value = ''
  operationError.value = ''
  unconfirmed.value = false
  busy.value = false
}

function clearOnPageHide() {
  resetDialog()
  if (dialog.value?.open) dialog.value.close()
}

function dismiss() {
  if (!busy.value) clearOnPageHide()
}

async function create() {
  if (busy.value || unconfirmed.value || !form.email || !form.name || !form.reason) return
  busy.value = true
  operationError.value = ''
  const request = new AbortController()
  createRequest = request
  try {
    const result = await api(endpoint, {
      method: 'POST', cache: 'no-store', signal: request.signal,
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(form),
    })
    if (request.signal.aborted) return
    receipt.value = result
    emit('changed')
    void load()
  } catch (problem) {
    if (request.signal.aborted) return
    if (problem.status === 401 || problem.status === 403) emit('unauthorized')
    unconfirmed.value = !problem.status || problem.status >= 500
    operationError.value = unconfirmed.value ? '开通结果暂未确认。请关闭窗口并刷新列表核对账号。' : problem.message
  } finally {
    if (createRequest === request) busy.value = false
  }
}

async function copyPassword() {
  if (!receipt.value) return
  try {
    await navigator.clipboard.writeText(receipt.value.temporaryPassword)
    if (receipt.value) copyMessage.value = '已复制临时密码。'
  } catch {
    if (receipt.value) copyMessage.value = '剪贴板暂不可用，可手动选中密码复制。'
  }
}

onMounted(() => {
  window.addEventListener('pagehide', clearOnPageHide)
  void load()
})
onBeforeUnmount(() => {
  window.removeEventListener('pagehide', clearOnPageHide)
  listRequest?.abort()
  resetDialog()
})
</script>

<template>
  <section class="panel list-panel" aria-labelledby="support-accounts-title">
    <header class="panel-heading">
      <div><h2 id="support-accounts-title">客服账号列表</h2><p>客服可查看生产队列和处理客服工单。</p></div>
      <div class="list-actions">
        <button class="button secondary compact" type="button" :disabled="loading" @click="load(pages)"><Icon name="refresh" :size="16"/>刷新</button>
        <button class="button primary compact" type="button" @click="dialog.showModal()"><Icon name="plus" :size="16"/>开通客服账号</button>
      </div>
    </header>
    <form class="support-search list-actions" role="search" @submit.prevent="searchAccounts">
      <label class="field"><span>搜索客服账号</span><input v-model="search" type="search" maxlength="254" placeholder="邮箱或姓名"></label>
      <button type="submit" class="button secondary compact">搜索</button>
    </form>
    <p v-if="listError" class="error-banner" role="alert">{{ listError }}</p>
    <div class="table-scroll" :aria-busy="loading">
      <table>
        <thead><tr><th scope="col">姓名</th><th scope="col">邮箱</th><th scope="col">状态</th><th scope="col">开通时间</th></tr></thead>
        <tbody>
          <tr v-for="account in items" :key="account.id">
            <td>{{ account.name }}</td><td>{{ account.email }}</td>
            <td><span class="pill" :class="account.enabled && !account.mustChangePassword ? 'success' : 'stopped'">{{ accountStatus(account) }}</span></td>
            <td><time :datetime="account.createdAt">{{ displayTime(account.createdAt) }}</time></td>
          </tr>
          <tr v-if="!items.length"><td colspan="4" class="empty">{{ loading ? '正在读取客服账号…' : listError ? '列表暂不可用。' : '没有符合条件的客服账号。' }}</td></tr>
        </tbody>
      </table>
    </div>
    <nav v-if="pages.length > 1 || nextCursor" class="support-pages list-actions" aria-label="客服账号分页">
      <button type="button" class="button secondary compact" :disabled="loading || pages.length < 2" @click="load(pages.slice(0, -1))">上一页</button>
      <span>第 {{ pages.length }} 页</span>
      <button type="button" class="button secondary compact" :disabled="loading || !nextCursor" @click="load([...pages, nextCursor])">下一页</button>
    </nav>

    <dialog ref="dialog" class="modal" aria-labelledby="support-account-dialog-title" @cancel.prevent="dismiss" @close="resetDialog">
      <header class="panel-heading">
        <div><h2 id="support-account-dialog-title">{{ receipt ? '客服账号已开通' : '开通客服账号' }}</h2><p v-if="receipt">{{ receipt.account.email }}</p></div>
        <button type="button" class="icon-button" aria-label="关闭客服账号窗口" :disabled="busy" @click="dismiss"><Icon name="close"/></button>
      </header>
      <template v-if="receipt">
        <p>临时密码仅显示一次，有效期至 {{ displayTime(receipt.temporaryPasswordExpiresAt) }}。客服首次登录须设置新密码。</p>
        <code ref="passwordText" class="support-password">{{ receipt.temporaryPassword }}</code>
        <p v-if="copyMessage" role="status">{{ copyMessage }}</p>
        <div class="form-actions">
          <button type="button" class="button secondary" @click="copyPassword">复制临时密码</button>
          <button type="button" class="button primary" @click="dismiss">关闭</button>
        </div>
      </template>
      <form v-else @submit.prevent="create">
        <fieldset class="support-fields" :disabled="busy || unconfirmed">
          <label class="field"><span>客服姓名</span><input v-model.trim="form.name" maxlength="80" autocomplete="off" required></label>
          <label class="field"><span>登录邮箱</span><input v-model.trim="form.email" type="email" maxlength="254" autocomplete="off" required></label>
          <label class="field"><span>开通原因</span><textarea v-model.trim="form.reason" maxlength="200" rows="3" required></textarea></label>
        </fieldset>
        <p v-if="operationError" class="inline-error" role="alert">{{ operationError }}</p>
        <div class="form-actions">
          <button type="button" class="button secondary" :disabled="busy" @click="dismiss">取消</button>
          <button type="submit" class="button primary" :disabled="busy || unconfirmed">{{ busy ? '正在开通…' : '确认开通' }}</button>
        </div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.support-search { align-items: end; margin-bottom: 14px; }
.support-search .field { margin: 0; min-width: min(235px, 100%); }
.support-pages { justify-content: end; padding-top: 14px; }
.support-fields { margin: 0; padding: 0; border: 0; min-width: 0; }
.support-password { display: block; margin: 12px 0; padding: 12px; border: 1px solid var(--line); border-radius: 8px; background: var(--field); overflow-wrap: anywhere; user-select: all; }
</style>
