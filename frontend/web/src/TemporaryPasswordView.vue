<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import BrandLogo from './BrandLogo.vue'

const props = defineProps({
  busy: Boolean,
  updatePassword: { type: Function, required: true },
  resumeSession: { type: Function, required: true },
})
const emit = defineEmits(['logout', 'session-expired'])
const form = ref(null)
const heading = ref(null)
const current = ref('')
const next = ref('')
const confirm = ref('')
const saving = ref(false)
const saved = ref(false)
const errorMessage = ref('')

function clearFields() {
  form.value?.reset()
  current.value = ''
  next.value = ''
  confirm.value = ''
}

async function savePassword() {
  if (props.busy || saving.value) return
  errorMessage.value = ''
  if (!saved.value) {
    if (next.value !== confirm.value) {
      errorMessage.value = '两次输入的新密码不一致。'
      return
    }
    if (Array.from(next.value).length < 12 || new TextEncoder().encode(next.value).length > 72) {
      errorMessage.value = '新密码至少需要 12 个字符，最多 72 个 UTF-8 字节。'
      return
    }
    if (next.value === current.value) {
      errorMessage.value = '请设置与临时密码不同的新密码。'
      return
    }
  }

  saving.value = true
  try {
    if (!saved.value) {
      const body = { currentPassword: current.value, newPassword: next.value }
      clearFields()
      await props.updatePassword(body)
      saved.value = true
    }
    await props.resumeSession()
  } catch (error) {
    if (error.status === 401) emit('session-expired')
    else errorMessage.value = saved.value ? '密码已保存，暂时无法恢复登录。请重试。' : error.message
  } finally {
    saving.value = false
  }
}

function logout() {
  clearFields()
  emit('logout')
}

onMounted(() => {
  heading.value?.focus({ preventScroll: true })
  window.addEventListener('pagehide', clearFields)
})
onBeforeUnmount(() => {
  clearFields()
  window.removeEventListener('pagehide', clearFields)
})
</script>

<template>
  <main class="activation-screen">
    <section class="activation-card" aria-labelledby="activation-title">
      <BrandLogo />
      <h1 id="activation-title" ref="heading" tabindex="-1">设置新密码</h1>
      <p v-if="!saved" class="activation-copy">使用临时密码登录后，请先设置自己的密码，再进入创作空间。</p>
      <form ref="form" @submit.prevent="savePassword">
        <fieldset v-if="!saved" :disabled="busy || saving">
          <label class="field">临时密码
            <input v-model="current" type="password" maxlength="72" autocomplete="off" spellcheck="false" required>
          </label>
          <label class="field">新密码
            <input v-model="next" type="password" maxlength="72" autocomplete="new-password" spellcheck="false"
              aria-describedby="activation-password-rule" required>
          </label>
          <p id="activation-password-rule" class="activation-copy activation-rule">至少 12 个字符，最多 72 个 UTF-8 字节。</p>
          <label class="field">确认新密码
            <input v-model="confirm" type="password" maxlength="72" autocomplete="new-password" spellcheck="false" required>
          </label>
        </fieldset>
        <p v-if="errorMessage" class="form-error" role="alert">{{ errorMessage }}</p>
        <div class="activation-actions">
          <button class="primary-btn" type="submit" :disabled="busy || saving">
            {{ saving ? '正在处理…' : (saved ? '恢复登录' : '保存新密码') }}
          </button>
          <button class="secondary-btn" type="button" :disabled="busy || saving" @click="logout">退出登录</button>
        </div>
      </form>
    </section>
  </main>
</template>

<style scoped>
.activation-screen { min-height: 100dvh; display: grid; place-items: center; padding: 24px 16px; }
.activation-card { width: min(100%, 440px); padding: clamp(20px, 5vw, 32px); border: 1px solid #acc4de26; border-radius: 16px; background: var(--auth-surface); }
.activation-card h1 { margin: 24px 0 8px; font-size: 23px; }
.activation-copy { margin: 0 0 22px; color: var(--hint); line-height: 1.6; }
.activation-rule { margin: -4px 0 14px; font-size: 12px; }
.activation-card fieldset { min-width: 0; margin: 0; padding: 0; border: 0; }
.activation-actions { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }
</style>
