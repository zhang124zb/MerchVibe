<script setup>
import { formatBalance } from './balance.js'
import { nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import Icon from './Icon.vue'
import { api } from './api.js'

const props = defineProps({ query: { type: String, default: '' } })
const emit = defineEmits(['wallet', 'changed', 'unauthorized'])

const path = '/user-accounts'
const plans = { FREE: '免费', BASIC: '基础', PRO: '专业', FLAGSHIP: '旗舰' }
const time = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
const actionDetails = {
  create: { title: '开通用户账号', submit: '确认开通', done: '账号已开通' },
  enable: { title: '启用用户账号', submit: '确认启用', done: '账号已启用' },
  disable: { title: '停用用户账号', submit: '确认停用', done: '账号已停用' },
  reset: { title: '重置用户密码', submit: '确认重置', done: '密码已重置' },
}

const plan = ref('')
const status = ref('')
const items = ref([])
const cursorHistory = ref([null])
const nextCursor = ref(null)
const loading = ref(false)
const listError = ref('')
const notice = ref('')
const dialog = ref(null)
const dialogHeading = ref(null)
const passwordText = ref(null)
const action = ref(null)
const busy = ref(false)
const operationError = ref('')
const unconfirmed = ref(false)
const credential = ref(null)
const form = reactive({ name: '', email: '', reason: '' })
let listRequest
let operationRequest
let searchTimer

function displayTime(value) {
  const date = Date.parse(value)
  return Number.isFinite(date) ? time.format(date) : '—'
}

function clearDialog() {
  cancelOperation()
  clearCredential()
  action.value = null
  Object.assign(form, { name: '', email: '', reason: '' })
  operationError.value = ''
  unconfirmed.value = false
}

function clearCredential() {
  if (passwordText.value) passwordText.value.textContent = ''
  credential.value = null
}

function cancelOperation() {
  operationRequest?.abort()
  operationRequest = undefined
  busy.value = false
}

function clearOnPageHide() {
  clearDialog()
  if (dialog.value?.open) dialog.value.close()
}

function revokeView() {
  items.value = []
  cursorHistory.value = [null]
  nextCursor.value = null
  clearOnPageHide()
  emit('unauthorized')
}

async function load(cursors = [null]) {
  clearTimeout(searchTimer)
  listRequest?.abort()
  const request = new AbortController()
  listRequest = request
  loading.value = true
  listError.value = ''
  const params = new URLSearchParams({ limit: '20' })
  if (props.query.trim()) params.set('q', props.query.trim())
  if (plan.value) params.set('plan', plan.value)
  if (status.value) params.set('status', status.value)
  const before = cursors.at(-1)
  if (before) params.set('before', before)
  try {
    const result = await api(path + '?' + params, { cache: 'no-store', signal: request.signal })
    if (request.signal.aborted) return
    items.value = result.items
    cursorHistory.value = cursors
    nextCursor.value = result.nextCursor
  } catch (problem) {
    if (request.signal.aborted) return
    if (problem.status === 401 || problem.status === 403) revokeView()
    listError.value = problem.status ? problem.message : '暂时无法读取用户账号，请重试。'
  } finally {
    if (listRequest === request) {
      listRequest = undefined
      loading.value = false
    }
  }
}

function resetList() {
  items.value = []
  cursorHistory.value = [null]
  nextCursor.value = null
  listError.value = ''
}

watch(() => props.query, () => {
  listRequest?.abort()
  clearTimeout(searchTimer)
  resetList()
  loading.value = true
  searchTimer = window.setTimeout(() => void load(), 250)
})
watch([status, plan], () => {
  resetList()
  void load()
})
onMounted(() => {
  window.addEventListener('pagehide', clearOnPageHide)
  void load()
})
onBeforeUnmount(() => {
  window.removeEventListener('pagehide', clearOnPageHide)
  clearTimeout(searchTimer)
  listRequest?.abort()
  clearOnPageHide()
})

function openAction(type, account = null) {
  if (busy.value || dialog.value.open) return
  clearDialog()
  notice.value = ''
  action.value = { type, account }
  dialog.value.showModal()
  void nextTick(() => dialogHeading.value?.focus())
}

function dismiss() {
  if (busy.value) return
  clearDialog()
  dialog.value.close()
}

async function submit() {
  if (busy.value || !action.value || unconfirmed.value || !form.reason.trim()) return
  const { type, account } = action.value
  const reason = form.reason.trim()
  const secretOperation = type === 'create' || type === 'reset'
  const payload = { reason }
  let endpoint = path
  if (type === 'create') {
    payload.email = form.email.trim()
    payload.name = form.name.trim()
    if (!payload.email || !payload.name) return
  } else {
    endpoint += '/' + encodeURIComponent(account.id)
    if (type === 'reset') endpoint += '/reset-password'
    else {
      endpoint += '/status'
      payload.enabled = type === 'enable'
    }
  }
  busy.value = true
  operationError.value = ''
  const request = new AbortController()
  operationRequest = request
  try {
    const result = await api(endpoint, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      cache: 'no-store',
      signal: request.signal,
    })
    if (request.signal.aborted) return
    if (secretOperation && !result?.temporaryPassword) {
      throw new Error('未收到临时密码')
    }
    notice.value = actionDetails[type].done
    if (secretOperation) {
      credential.value = {
        email: result.account.email,
        password: result.temporaryPassword,
        expiresAt: result.temporaryPasswordExpiresAt,
      }
      void nextTick(() => dialogHeading.value?.focus())
    } else {
      dialog.value.close()
    }
    emit('changed')
    await load()
  } catch (problem) {
    if (request.signal.aborted) return
    if (problem.status === 401 || problem.status === 403) {
      revokeView()
      listError.value = problem.message
      return
    }
    if (!problem.status || problem.status >= 500) {
      unconfirmed.value = true
      operationError.value = secretOperation
        ? '操作结果暂未确认。请先关闭窗口并核对账号，再决定是否重置密码。'
        : '操作结果暂未确认。请先关闭窗口并刷新账号列表。'
    } else {
      operationError.value = problem.message
    }
  } finally {
    if (operationRequest === request) {
      operationRequest = undefined
      busy.value = false
    }
  }
}
</script>

<template>
  <section class="panel list-panel accounts-panel" aria-labelledby="user-accounts-title">
    <header class="panel-heading">
      <div><h2 id="user-accounts-title">用户账号列表</h2></div>
      <div class="list-actions account-filters">
        <select v-model="plan" aria-label="会员等级">
          <option value="">全部等级</option>
          <option v-for="(name, key) in plans" :key="key" :value="key">{{ name }}</option>
        </select>
        <select v-model="status" aria-label="账户状态">
          <option value="">全部状态</option>
          <option value="ACTIVE">已启用</option>
          <option value="DISABLED">已停用</option>
        </select>
        <button class="button secondary compact" type="button" :disabled="loading" @click="load(cursorHistory)"><Icon name="refresh" :size="16"/>刷新</button>
        <button class="button primary compact" type="button" @click="openAction('create')"><Icon name="plus" :size="16"/>开通账号</button>
      </div>
    </header>
    <p v-if="notice" class="account-message" role="status">{{ notice }}</p>
    <p v-if="listError" class="error-banner" role="alert">{{ listError }}</p>
    <div class="table-scroll" :aria-busy="loading">
      <table>
        <thead><tr><th scope="col">用户</th><th scope="col">会员等级</th><th scope="col">可用余额</th><th scope="col">账号状态</th><th scope="col">创建时间</th><th scope="col">操作</th></tr></thead>
        <tbody>
          <tr v-for="account in items" :key="account.id">
            <td class="account-descriptor">
              <strong>{{ account.name }}</strong>
              <small>{{ account.email }}</small>
              <small>{{ account.registrationSource === 'EMAIL' ? '邮箱注册' : '内部开通' }} · {{ account.emailVerifiedAt ? '邮箱已验证' : '邮箱未验证' }}</small>
            </td>
            <td>{{ plans[account.plan] || account.plan }}</td>
            <td>{{ formatBalance(account.available) }}</td>
            <td>
              <span class="pill" :class="account.enabled ? 'success' : 'stopped'">{{ account.enabled ? '已启用' : '已停用' }}</span>
              <small v-if="account.mustChangePassword" class="account-password-pending">待修改密码</small>
            </td>
            <td><time :datetime="account.createdAt">{{ displayTime(account.createdAt) }}</time></td>
            <td>
              <div class="account-actions">
                <button v-if="account.enabled" type="button" class="text-action" @click="emit('wallet', account.email)">调整额度</button>
                <button type="button" class="text-action" @click="openAction('reset', account)">重置密码</button>
                <button type="button" class="text-action" :class="{ danger: account.enabled }"
                  @click="openAction(account.enabled ? 'disable' : 'enable', account)">{{ account.enabled ? '停用' : '启用' }}</button>
              </div>
            </td>
          </tr>
          <tr v-if="!items.length">
            <td class="empty" colspan="6">{{ loading ? '正在读取账号…' : listError ? '账号列表暂不可用。' : '没有符合条件的用户账号。' }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <nav v-if="cursorHistory.length > 1 || nextCursor" class="account-pagination" aria-label="用户账号分页">
      <button type="button" class="button secondary compact" :disabled="loading || cursorHistory.length === 1"
        @click="load(cursorHistory.slice(0, -1))">上一页</button>
      <span>第 {{ cursorHistory.length }} 页</span>
      <button type="button" class="button secondary compact" :disabled="loading || !nextCursor"
        @click="load([...cursorHistory, nextCursor])">下一页</button>
    </nav>

    <dialog ref="dialog" class="modal account-dialog" aria-labelledby="user-account-dialog-title"
      @cancel.prevent="dismiss" @close="clearDialog">
      <header class="panel-heading">
        <h2 id="user-account-dialog-title" ref="dialogHeading" tabindex="-1">{{ credential ? '临时密码' : actionDetails[action?.type]?.title }}</h2>
        <button type="button" class="icon-button" aria-label="关闭账号窗口" :disabled="busy" @click="dismiss"><Icon name="close"/></button>
      </header>
      <template v-if="credential">
        <div class="account-target">{{ credential.email }}</div>
        <code ref="passwordText" class="account-secret">{{ credential.password }}</code>
        <p class="muted">有效期至 {{ displayTime(credential.expiresAt) }}。关闭窗口后即从此页面清除，请通过安全渠道单独交给该用户。用户登录后须立即修改密码。</p>
        <div class="form-actions"><button type="button" class="button primary" :disabled="busy" @click="dismiss">关闭</button></div>
      </template>
      <form v-else-if="action" @submit.prevent="submit">
        <fieldset :disabled="busy || unconfirmed" class="account-fields">
          <template v-if="action.type === 'create'">
            <label class="field"><span>用户邮箱</span><input v-model.trim="form.email" type="email" maxlength="254" autocomplete="off" required></label>
            <label class="field"><span>昵称</span><input v-model.trim="form.name" maxlength="80" autocomplete="off" required></label>
          </template>
          <template v-else>
            <div class="account-target"><strong>{{ action.account.name }}</strong> · {{ action.account.email }}</div>
            <p v-if="action.type === 'disable'" class="muted">停用将结束此用户的所有登录会话，作品和余额记录会保留。</p>
            <p v-else-if="action.type === 'reset'" class="muted">重置将结束此用户的所有登录会话并发放临时密码。<template v-if="!action.account.enabled">该账号需要另外启用后才能登录。</template></p>
            <p v-else class="muted">启用后，用户可使用有效的密码重新登录。</p>
          </template>
          <label class="field"><span>操作原因</span><textarea v-model.trim="form.reason" maxlength="200" rows="3" required autocomplete="off" placeholder="填写可供审计的操作原因"></textarea></label>
        </fieldset>
        <p v-if="operationError" class="inline-error" role="alert">{{ operationError }}</p>
        <div class="form-actions">
          <button type="button" class="button secondary" :disabled="busy" @click="dismiss">取消</button>
          <button type="submit" class="button primary" :disabled="busy || unconfirmed || !form.reason.trim()">{{ busy ? '提交中…' : actionDetails[action.type].submit }}</button>
        </div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.account-filters { justify-content: end; }
.account-descriptor { max-width: 290px; white-space: normal; overflow-wrap: anywhere; }
.account-descriptor strong, .account-descriptor small, .account-password-pending { display: block; }
.account-descriptor small, .account-password-pending { margin-top: 4px; color: var(--muted); }
.account-actions { display: flex; gap: 12px; align-items: center; }
.account-message { color: var(--accent); margin: 0 0 12px; font-size: 13px; }
.account-pagination { display: flex; justify-content: end; align-items: center; gap: 12px; margin-top: 14px; color: var(--muted); font-size: 12px; }
.account-dialog { width: min(480px, calc(100% - 28px)); }
.account-dialog p { line-height: 1.6; }
.account-fields { margin: 0; padding: 0; border: 0; min-width: 0; }
.account-target { color: var(--ink); font-size: 13px; overflow-wrap: anywhere; }
.account-secret { display: block; margin: 10px 0; border: 1px solid var(--line); border-radius: 8px; padding: 10px; background: var(--field); color: var(--ink); font-size: 16px; overflow-wrap: anywhere; }
@media (max-width: 530px) { .account-filters { justify-content: start; } }
</style>

