<script setup>
import { formatBalance } from './balance.js'
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import Icon from './Icon.vue'
import { api } from './api.js'
import { generationModeLabel } from './generation-mode.js'

const emit = defineEmits(['unauthorized'])
const endpoint = '/support/tickets'
const pageSize = 100
const maxPage = 200
const statuses = {
  OPEN: { label: '待处理', color: 'queued' },
  IN_PROGRESS: { label: '处理中', color: 'running' },
  WAITING_USER: { label: '待用户补充', color: 'stopped' },
  RESOLVED: { label: '已解决', color: 'success' },
}
const categories = { GENERATION: '生成任务', POINTS: '余额', ACCOUNT: '账户', WORKS: '作品', OTHER: '其他' }
const taskStatuses = {
  QUEUED: '排队中', RUNNING: '生成中', SUCCEEDED: '已完成', FAILED: '失败', CANCELED: '已取消', CANCELLED: '已取消',
}
const taskStages = { UNDERSTANDING: '商品理解', GENERATING: '模型生成', DELIVERING: '结果取回' }
const settlements = { HELD: '已冻结', CAPTURED: '已扣除', RELEASED: '已释放' }
const time = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'short' })
const tickets = ref([])
const ticket = ref(null)
const selectedId = ref('')
const statusFilter = ref('')
const page = ref(0)
const query = ref('')
const loading = ref(false)
const detailLoading = ref(false)
const busy = ref(false)
const listError = ref('')
const detailError = ref('')
const result = ref('')
const reply = ref('')
const nextStatus = ref('')
let listRequest
let detailRequest
let mutationRequest

const visibleTickets = computed(() => {
  const term = query.value.trim().toLowerCase()
  return term ? tickets.value.filter((item) => item.subject.toLowerCase().includes(term)) : tickets.value
})
const canLoadNext = computed(() => !listError.value && tickets.value.length === pageSize && page.value < maxPage)
const statusChanged = computed(() => Boolean(ticket.value && nextStatus.value && nextStatus.value !== ticket.value.status))
const task = computed(() => ticket.value?.task)
const displayStatus = (value) => statuses[value]?.label || '—'
const ticketPath = (id) => endpoint + '/' + encodeURIComponent(id)

function formatTime(value) {
  if (!value) return '—'
  const timestamp = new Date(value)
  return Number.isFinite(timestamp.getTime()) ? time.format(timestamp) : '—'
}

function attachmentUrl(id) {
  return '/api/admin/v1' + ticketPath(ticket.value.id) + '/attachments/' + encodeURIComponent(id)
}

function showError(problem, target) {
  if (problem.status === 401) emit('unauthorized')
  target.value = problem.status ? problem.message : '暂时无法连接客服服务。'
}

async function loadList() {
  listRequest?.abort()
  const request = new AbortController()
  listRequest = request
  loading.value = true
  listError.value = ''
  const search = new URLSearchParams()
  if (statusFilter.value) search.set('status', statusFilter.value)
  if (page.value) search.set('page', page.value)
  try {
    const rows = await api(search.size ? endpoint + '?' + search : endpoint, { signal: request.signal })
    if (!request.signal.aborted) tickets.value = Array.isArray(rows) ? rows : []
  } catch (problem) {
    if (!request.signal.aborted) showError(problem, listError)
  } finally {
    if (listRequest === request) loading.value = false
  }
}

function changePage(value) {
  page.value = value
  void loadList()
}

async function openTicket(id, force = false) {
  if (busy.value || (!force && selectedId.value === id && ticket.value)) return
  detailRequest?.abort()
  const request = new AbortController()
  detailRequest = request
  if (selectedId.value !== id) {
    ticket.value = null
    reply.value = ''
  }
  selectedId.value = id
  detailLoading.value = true
  detailError.value = ''
  result.value = ''
  try {
    const detail = await api(ticketPath(id), { signal: request.signal })
    if (request.signal.aborted) return
    ticket.value = detail
    nextStatus.value = detail.status
  } catch (problem) {
    if (!request.signal.aborted) showError(problem, detailError)
  } finally {
    if (detailRequest === request) detailLoading.value = false
  }
}

async function submit(withMessage) {
  const active = ticket.value
  const message = reply.value.trim()
  if (busy.value || detailLoading.value || !active) return
  if (withMessage ? !message || active.status === 'RESOLVED' : !statusChanged.value) return
  const request = new AbortController()
  mutationRequest = request
  busy.value = true
  detailError.value = ''
  result.value = ''
  const payload = withMessage ? { message } : {}
  if (statusChanged.value) payload.status = nextStatus.value
  const action = withMessage ? '/messages' : '/status'
  try {
    const updated = await api(ticketPath(active.id) + action, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal: request.signal,
    })
    if (request.signal.aborted) return
    ticket.value = updated
    nextStatus.value = updated.status
    if (withMessage) reply.value = ''
    result.value = withMessage ? '回复已发送。' : '工单状态已更新。'
    void loadList()
  } catch (problem) {
    if (!request.signal.aborted) showError(problem, detailError)
  } finally {
    if (mutationRequest === request) busy.value = false
  }
}

onMounted(loadList)
onBeforeUnmount(() => {
  listRequest?.abort()
  detailRequest?.abort()
  mutationRequest?.abort()
})
</script>

<template>
  <div class="support-layout">
    <section class="panel support-list" aria-labelledby="support-list-heading">
      <header class="panel-heading">
        <h2 id="support-list-heading">工单队列</h2>
        <button type="button" class="button secondary compact" :disabled="loading || busy" @click="loadList">
          <Icon name="refresh" :size="15"/>刷新
        </button>
      </header>
      <label class="field"><span>处理状态</span>
        <select v-model="statusFilter" @change="changePage(0)">
          <option value="">全部状态</option>
          <option v-for="(status, value) in statuses" :key="value" :value="value">{{ status.label }}</option>
        </select>
      </label>
      <label class="field"><span>搜索本页</span>
        <input v-model="query" type="search" maxlength="80" placeholder="输入工单标题关键词">
      </label>
      <p v-if="listError" class="inline-error" role="alert">{{ listError }}</p>
      <p v-else-if="loading" class="empty" role="status">正在读取工单…</p>
      <p v-else-if="!visibleTickets.length" class="empty">暂无符合条件的工单。</p>
      <ul v-else class="ticket-list">
        <li v-for="item in visibleTickets" :key="item.id">
          <button type="button" class="ticket-button" :aria-current="selectedId === item.id ? 'true' : undefined"
            :disabled="busy" @click="openTicket(item.id)">
            <span class="ticket-category">{{ categories[item.category] || '其他' }}</span>
            <span class="pill" :class="statuses[item.status]?.color">{{ displayStatus(item.status) }}</span>
            <strong>{{ item.subject }}</strong>
            <time :datetime="item.updatedAt">{{ formatTime(item.updatedAt) }}</time>
          </button>
        </li>
      </ul>
      <nav v-if="page > 0 || canLoadNext" class="ticket-pagination" aria-label="工单分页">
        <button type="button" class="button secondary compact" :disabled="loading || busy || page === 0"
          @click="changePage(page - 1)">上一页</button>
        <span>第 {{ page + 1 }} 页</span>
        <button type="button" class="button secondary compact" :disabled="loading || busy || !canLoadNext"
          @click="changePage(page + 1)">下一页</button>
      </nav>
    </section>

    <section class="panel support-detail" aria-labelledby="support-detail-heading" :aria-busy="detailLoading">
      <header class="panel-heading">
        <div><h2 id="support-detail-heading">{{ ticket?.subject || '工单详情' }}</h2>
          <p v-if="ticket">{{ categories[ticket.category] || '其他' }} · {{ formatTime(ticket.createdAt) }}</p>
        </div>
        <button v-if="selectedId" type="button" class="button secondary compact"
          :disabled="busy || detailLoading" @click="openTicket(selectedId, true)"><Icon name="refresh" :size="15"/>刷新详情</button>
      </header>
      <p v-if="detailError" class="inline-error" role="alert">{{ detailError }}</p>
      <p v-if="detailLoading && !ticket" class="empty" role="status">正在读取详情…</p>
      <p v-else-if="!ticket && !detailError" class="empty">选择左侧工单查看详情。</p>
      <template v-if="ticket">
        <div v-if="task || ticket.taskId" class="diagnostics">
          <h3>关联生成任务</h3>
          <dl>
            <div><dt>任务编号</dt><dd>{{ task?.id || ticket.taskId }}</dd></div>
            <template v-if="task">
              <div><dt>模型</dt><dd>{{ task.modelName || '—' }}</dd></div>
              <div><dt>生成模式</dt><dd>{{ generationModeLabel(task.mode, task.type) }}</dd></div>
              <div><dt>任务状态</dt><dd>{{ taskStatuses[task.status] || '—' }}</dd></div>
              <div v-if="task.stage"><dt>阶段</dt><dd>{{ taskStages[task.stage] || task.stage }}</dd></div>
              <div v-if="task.errorCode"><dt>失败代码</dt><dd>{{ task.errorCode }}</dd></div>
              <div v-if="task.points != null"><dt>任务费用</dt><dd>{{ formatBalance(task.points) }} · {{ settlements[task.settlement] || '待核实' }}</dd></div>
              <div><dt>提交时间</dt><dd>{{ formatTime(task.createdAt) }}</dd></div>
            </template>
          </dl>
        </div>

        <h3>对话记录</h3>
        <ol class="message-list">
          <li v-for="message in ticket.messages" :key="message.id" :class="{ 'staff-message': message.author === 'SUPPORT' }">
            <div><strong>{{ message.author === 'SUPPORT' ? '客服' : '用户' }}</strong>
              <time :datetime="message.createdAt">{{ formatTime(message.createdAt) }}</time>
            </div>
            <p>{{ message.message }}</p>
          </li>
        </ol>

        <div v-if="ticket.attachments?.length" class="support-attachments">
          <h3>用户截图</h3>
          <ul>
            <li v-for="(attachment, index) in ticket.attachments" :key="attachment.id">
              <a :href="attachmentUrl(attachment.id)" target="_blank" rel="noopener noreferrer">
                <Icon name="image" :size="16"/>查看截图 {{ index + 1 }}
              </a>
            </li>
          </ul>
        </div>

        <form class="reply-form" @submit.prevent="submit(true)">
          <label v-if="ticket.status !== 'RESOLVED'" class="field"><span>回复用户</span>
            <textarea v-model="reply" rows="4" maxlength="2000" :disabled="busy || detailLoading" placeholder="说明处理结果或需要补充的信息"></textarea>
          </label>
          <p v-else class="empty-note">此工单已解决。更新状态后可继续回复。</p>
          <div class="reply-actions">
            <label class="field"><span>工单状态</span>
              <select v-model="nextStatus" :disabled="busy || detailLoading">
                <option v-for="(status, value) in statuses" :key="value" :value="value">{{ status.label }}</option>
              </select>
            </label>
            <button type="button" class="button secondary" :disabled="busy || detailLoading || !statusChanged" @click="submit(false)">更新状态</button>
            <button v-if="ticket.status !== 'RESOLVED'" type="submit" class="button primary"
              :disabled="busy || detailLoading || !reply.trim()">发送回复</button>
          </div>
          <p v-if="result" class="empty-note form-result" role="status">{{ result }}</p>
        </form>
      </template>
    </section>
  </div>
</template>

<style scoped>
.support-layout { display: grid; grid-template-columns: minmax(235px, 300px) minmax(0, 1fr); gap: 18px; align-items: start; }
.support-list .panel-heading { align-items: center; margin-bottom: 16px; }
.support-detail h2, .ticket-button strong { overflow-wrap: anywhere; }
.support-detail h3 { font-size: 14px; margin: 0 0 9px; }
.ticket-list, .message-list, .support-attachments ul { list-style: none; padding: 0; margin: 0; }
.ticket-list { display: grid; gap: 7px; max-height: min(65vh, 700px); overflow-y: auto; padding: 3px; }
.ticket-button { display: grid; grid-template-columns: 1fr auto; gap: 5px 8px; align-items: center; width: 100%; padding: 9px; border: 1px solid var(--line); border-radius: 9px; background: var(--paper); color: var(--ink); font-size: 13px; text-align: left; }
.ticket-button:hover, .ticket-button[aria-current="true"] { background: var(--accent-soft); border-color: var(--accent); }
.ticket-button strong, .ticket-button time { grid-column: 1 / -1; }
.ticket-category, time { color: var(--muted); font-size: 11px; font-weight: 500; }
.ticket-pagination { display: flex; justify-content: space-between; align-items: center; gap: 6px; margin-top: 12px; color: var(--muted); font-size: 12px; }
.diagnostics { margin-bottom: 20px; padding: 12px; background: var(--field); border-radius: 9px; }
.diagnostics dl { margin: 0; display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px 14px; }
.diagnostics dt { color: var(--muted); font-size: 11px; }
.diagnostics dd { margin: 2px 0 0; font-size: 12px; overflow-wrap: anywhere; }
.message-list { display: grid; gap: 8px; max-height: 480px; overflow-y: auto; }
.message-list li { padding: 10px 12px; border: 1px solid var(--line); border-radius: 9px; font-size: 13px; }
.message-list li.staff-message { background: var(--field); }
.message-list li div { display: flex; gap: 8px; justify-content: space-between; align-items: start; }
.message-list p { white-space: pre-wrap; overflow-wrap: anywhere; margin-top: 6px; line-height: 1.58; }
.support-attachments, .reply-form { margin-top: 16px; }
.support-attachments ul { display: flex; flex-wrap: wrap; gap: 8px; }
.support-attachments a { display: inline-flex; align-items: center; gap: 5px; color: var(--accent); border: 1px solid var(--line); border-radius: 8px; padding: 8px; font-size: 12px; }
.reply-actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: end; }
.reply-actions .field { min-width: 140px; margin: 0; }
.form-result { margin: 8px 0 0; }
@media (max-width: 850px) {
  .support-layout { grid-template-columns: minmax(0, 1fr); }
  .ticket-list { max-height: 240px; }
}
@media (max-width: 500px) {
  .diagnostics dl { grid-template-columns: 1fr; }
}
</style>
