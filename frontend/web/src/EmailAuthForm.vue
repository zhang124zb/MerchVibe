<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { call } from './api'
import RegistrationPolicy from './RegistrationPolicy.vue'

const props = defineProps({ register: Boolean, initialEmail: String })
const emit = defineEmits(['back', 'complete'])
const address = ref(props.initialEmail ?? '')
const canonicalAddress = computed(() => address.value.trim().toLowerCase())
const emailField = ref(null)
const codeField = ref(null)
const code = ref('')
const password = ref('')
const confirmation = ref('')
const pending = ref('')
const notice = ref('')
const problem = ref('')
const agreementAccepted = ref(false)
const agreementField = ref(null)
const activePolicy = ref(null)
const lastSent = ref(null)
const now = ref(Date.now())
const remaining = computed(() => lastSent.value?.address === canonicalAddress.value
  ? Math.max(0, Math.ceil((lastSent.value.until - now.value) / 1000)) : 0)
const endpoint = props.register ? '/auth/register' : '/auth/password/reset'
let request
let ticker
let policyTrigger

function openPolicy(kind, event) {
  policyTrigger = event.currentTarget
  activePolicy.value = kind
}

async function closePolicy() {
  activePolicy.value = null
  await nextTick()
  policyTrigger?.focus()
}

function back() {
  emit('back', canonicalAddress.value)
}

defineExpose({ back })

function clearSecrets() {
  code.value = ''
  password.value = ''
  confirmation.value = ''
}

function begin(action) {
  pending.value = action
  problem.value = ''
  request = new AbortController()
  return request
}

function finish() {
  pending.value = ''
  request = undefined
}

function trackResend(target) {
  now.value = Date.now()
  lastSent.value = { address: target, until: now.value + 60_000 }
  clearInterval(ticker)
  ticker = setInterval(() => {
    now.value = Date.now()
    if (now.value >= lastSent.value.until) clearInterval(ticker)
  }, 500)
}

async function sendCode() {
  if (pending.value || remaining.value || !emailField.value?.reportValidity()) return
  const target = canonicalAddress.value
  const currentRequest = begin('send')
  notice.value = ''
  try {
    const result = await call(endpoint + '/code', { method: 'POST', body: { email: target }, signal: currentRequest.signal })
    if (currentRequest.signal.aborted) return
    if (result?.ok !== true) throw new Error('Unexpected code response')
    trackResend(target)
    code.value = ''
    notice.value = '如果该邮箱符合条件，我们会发送验证码。请留意收件箱及垃圾邮件。'
  } catch (error) {
    if (currentRequest.signal.aborted) return
    if (error.status === 429) trackResend(target)
    problem.value = error.status === 429 ? '请求过于频繁，请稍后重试。' : '暂时无法请求验证码，请核对邮箱后重试。'
  } finally {
    if (request === currentRequest) finish()
  }
  await nextTick()
  if (notice.value) codeField.value?.focus({ preventScroll: true })
}

async function submit() {
  if (pending.value) return
  problem.value = ''
  if (props.register && !agreementAccepted.value) {
    problem.value = '请先阅读并同意用户服务协议和隐私政策。'
    agreementField.value?.focus()
    return
  }
  if (!/^\d{6}$/.test(code.value)) {
    problem.value = '请输入邮件中的 6 位数字验证码。'
    return
  }
  if (Array.from(password.value).length < 12 || new TextEncoder().encode(password.value).length > 72
      || /[\u0000-\u001f\u007f-\u009f]/u.test(password.value)) {
    problem.value = '密码至少需要 12 个字符，最多 72 个 UTF-8 字节，且不能包含控制字符。'
    return
  }
  if (password.value !== confirmation.value) {
    problem.value = '两次输入的密码不一致。'
    return
  }

  const target = canonicalAddress.value
  const currentRequest = begin('submit')
  try {
    const result = await call(endpoint, {
      method: 'POST', body: { email: target, code: code.value, password: password.value }, signal: currentRequest.signal,
    })
    if (currentRequest.signal.aborted) return
    if (result?.ok !== true) throw new Error('Unexpected email authentication response')
    clearSecrets()
    emit('complete', target)
  } catch (error) {
    if (currentRequest.signal.aborted) return
    if (error.status === 429) problem.value = '请求过于频繁，请稍后重试。'
    else if ([400, 401, 409, 410].includes(error.status)) problem.value = '无法完成操作。请检查邮箱、验证码和密码后重试。'
    else problem.value = '暂时无法确认操作结果，请稍后重试。'
  } finally {
    if (request === currentRequest) finish()
  }
}

watch(canonicalAddress, () => {
  clearSecrets()
  notice.value = ''
  problem.value = ''
})

onMounted(() => {
  emailField.value?.focus({ preventScroll: true })
  window.addEventListener('pagehide', clearSecrets)
})
onBeforeUnmount(() => {
  request?.abort()
  clearInterval(ticker)
  clearSecrets()
  window.removeEventListener('pagehide', clearSecrets)
})
</script>

<template>
  <RegistrationPolicy v-if="activePolicy" :key="activePolicy" :kind="activePolicy" @close="closePolicy" />
  <form v-show="!activePolicy" :aria-busy="!!pending" @submit.prevent="submit">
    <p class="modal-copy email-auth-intro">{{ register ? '验证邮箱后开通免费档，首次注册获赠 1.00 余额。' : '验证邮箱后设置新密码。' }}</p>
    <fieldset class="email-auth-fields" :disabled="!!pending">
      <label class="field">邮箱
        <input ref="emailField" v-model.trim="address" type="email" maxlength="254" autocomplete="email" required placeholder="name@example.com">
      </label>
      <div class="code-row">
        <label class="field">邮箱验证码
          <input ref="codeField" v-model.trim="code" inputmode="numeric" autocomplete="one-time-code" maxlength="6" pattern="[0-9]{6}"
            aria-describedby="verification-code-hint" required placeholder="输入 6 位数字">
        </label>
        <button type="button" class="secondary-btn" :disabled="remaining > 0" @click="sendCode">
          {{ pending === 'send' ? '请求中…' : remaining > 0 ? `${remaining} 秒后重发` : '获取验证码' }}
        </button>
      </div>
      <p id="verification-code-hint" class="modal-note email-auth-note">验证码在 10 分钟内有效。</p>
      <p v-if="notice" class="modal-note email-auth-note" role="status">{{ notice }}</p>
      <label class="field">{{ register ? '设置密码' : '新密码' }}
        <input v-model="password" type="password" autocomplete="new-password" maxlength="72" aria-describedby="email-auth-password-hint" required>
      </label>
      <label class="field">确认密码
        <input v-model="confirmation" type="password" autocomplete="new-password" maxlength="72" required>
      </label>
      <p id="email-auth-password-hint" class="modal-note email-auth-note">至少 12 个字符，最多 72 个 UTF-8 字节。</p>
      <div v-if="register" class="registration-consent">
        <input id="registration-agreement" ref="agreementField" v-model="agreementAccepted" type="checkbox" required
          aria-label="我已阅读并同意用户服务协议和隐私政策">
        <div class="registration-consent-copy">
          <label for="registration-agreement">我已阅读并同意</label>
          <button type="button" class="agreement-link" @click="openPolicy('terms', $event)">《用户服务协议》</button>
          <span>和</span>
          <button type="button" class="agreement-link" @click="openPolicy('privacy', $event)">《隐私政策》</button>
        </div>
      </div>
    </fieldset>
    <p v-if="problem" class="form-error" role="alert">{{ problem }}</p>
    <div class="account-actions">
      <button class="primary-btn" type="submit" :disabled="!!pending || (register && !agreementAccepted)">{{ pending === 'submit' ? '提交中…' : register ? '完成注册' : '重置密码' }}</button>
      <button v-if="!register" class="secondary-btn" type="button" @click="back">返回登录</button>
    </div>
  </form>
</template>

<style scoped>
.email-auth-intro { margin: 0 0 14px; }
.email-auth-fields { min-inline-size: 0; margin: 0; padding: 0; border: 0; }
.code-row { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: 8px; }
.code-row .field { margin: 0; }
.code-row button { min-width: 104px; min-height: 39px; }
.email-auth-note { margin: 6px 0 12px; }
.registration-consent { display: flex; align-items: flex-start; gap: 9px; margin-top: 16px; }
.registration-consent > input { flex: 0 0 auto; width: 18px; height: 18px; margin: 3px 0 0; accent-color: var(--cyan); cursor: pointer; }
.registration-consent-copy { min-width: 0; color: var(--auth-text, var(--hint)); font-size: 12px; line-height: 2; }
.registration-consent-copy label { cursor: pointer; }
.agreement-link { padding: 0; border: 0; background: transparent; color: var(--cyan); font-size: inherit; line-height: inherit; text-align: start; text-decoration: underline; text-underline-offset: 3px; }
</style>
