<script setup>
import { onBeforeUnmount, ref, watch } from 'vue'
import { api, post } from './api.js'

const props = defineProps({ query: { type: String, default: '' } })
const emit = defineEmits(['unauthorized'])
const roles = { ADMIN: '管理员', PUBLISHER: '发布员', SUPPORT: '客服' }
const accounts = ref([])
const selected = ref(null)
const role = ref('')
const reason = ref('')
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const notice = ref('')
let request = 0
let timer

function problem(issue) {
  if (issue.status === 401) emit('unauthorized')
  return issue.message || '暂时无法读取后台账号，请重试。'
}

async function load() {
  const current = ++request
  loading.value = true
  error.value = ''
  try {
    const query = props.query.trim()
    accounts.value = await api('/admin-accounts' + (query ? '?q=' + encodeURIComponent(query) : ''))
  } catch (issue) {
    if (request === current) error.value = problem(issue)
  } finally {
    if (request === current) loading.value = false
  }
}

function edit(account) {
  selected.value = account
  role.value = account.role === 'ADMIN' ? 'PUBLISHER' : 'ADMIN'
  reason.value = ''
  error.value = ''
  notice.value = ''
}

async function save() {
  const account = selected.value
  if (!account || !reason.value.trim() || saving.value) return
  saving.value = true
  error.value = ''
  try {
    await post('/admin-accounts/' + encodeURIComponent(account.id) + '/role', {
      expectedRole: account.role, role: role.value, reason: reason.value.trim(),
    })
    selected.value = null
    notice.value = '角色已更新，该账号需要重新登录。'
    await load()
  } catch (issue) {
    error.value = problem(issue)
  } finally {
    saving.value = false
  }
}

watch(() => props.query, () => {
  clearTimeout(timer)
  timer = setTimeout(load, 200)
}, { immediate: true })
onBeforeUnmount(() => {
  clearTimeout(timer)
  request += 1
})
</script>

<template>
  <section class="panel list-panel">
    <header class="panel-heading">
      <div><h2>后台账号角色</h2><p>显示最近 100 条匹配记录。调整角色后，该账号须重新登录。</p></div>
      <button class="button secondary" type="button" :disabled="loading || saving" @click="load">刷新</button>
    </header>
    <p v-if="error" class="inline-error" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <div class="table-scroll">
      <table>
        <thead><tr><th>账号</th><th>邮箱</th><th>角色</th><th>状态</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="account in accounts" :key="account.id">
            <td>{{ account.name }}</td><td>{{ account.email }}</td><td>{{ roles[account.role] }}</td>
            <td>{{ account.enabled ? '已启用' : '已停用' }}</td>
            <td><button v-if="account.editable" class="text-action" type="button" :disabled="saving" @click="edit(account)">调整角色</button></td>
          </tr>
        </tbody>
      </table>
      <div v-if="!loading && !accounts.length" class="empty">没有匹配的后台账号。</div>
    </div>
    <form v-if="selected" class="standalone-form" @submit.prevent="save">
      <h3>调整 {{ selected.email }} 的角色</h3>
      <div class="field-row">
        <label class="field"><span>新角色</span><select v-model="role" :disabled="saving">
          <option value="ADMIN">管理员</option><option value="PUBLISHER">发布员</option>
        </select></label>
        <label class="field"><span>操作原因</span><input v-model.trim="reason" required maxlength="200" :disabled="saving"></label>
      </div>
      <div class="form-actions">
        <button class="button primary" type="submit" :disabled="saving || !reason.trim() || role === selected.role">保存角色</button>
        <button class="button secondary" type="button" :disabled="saving" @click="selected = null">取消</button>
      </div>
    </form>
  </section>
</template>
