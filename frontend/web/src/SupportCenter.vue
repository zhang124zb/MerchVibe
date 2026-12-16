<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import ComposerSelect from './ComposerSelect.vue'
import Icon from './Icon.vue'

const props = defineProps({
  signedIn: Boolean,
  initialTab: { type: String, default: 'help' },
  taskId: String,
  ticketId: String,
  pageLayout: Boolean,
})
const emit = defineEmits(['login', 'session-expired', 'busy-change'])
const root = '/support/tickets'
const categories = [
  { value: 'GENERATION', label: '生成与排队' },
  { value: 'POINTS', label: '余额与会员' },
  { value: 'ACCOUNT', label: '登录与账号' },
  { value: 'WORKS', label: '作品与项目画布' },
  { value: 'OTHER', label: '其他问题' },
]
const states = { OPEN: '待处理', IN_PROGRESS: '处理中', WAITING_USER: '待用户补充', RESOLVED: '已解决' }
const faqs = [
  ['如何生成图片或视频？', '选择图片生成或视频生成，填写商品信息和创作需求。确认模型及费用报价后提交，进度与成品可在「我的作品」中查看。'],
  ['生成失败后，如何核对余额？', '生成开始前会冻结本次所需的余额。任务失败后冻结余额会释放，可在顶部余额明细中核对。如果仍有疑问，从失败任务详情点击「反馈此问题」。'],
  ['验证码邮件没有收到怎么办？', '确认邮箱地址填写正确，检查垃圾邮件和拦截记录。等页面上的发送倒计时结束后，再尝试发送。'],
  ['高速模式与特价模式有什么区别？', '在顶部生成模式旁点击问号，可以查看当前模式的资格、模型范围和排队规则。每次生成的费用以确认报价为准。'],
  ['为什么旧作品无法播放或下载？', '作品可能已手动删除或到期。打开作品详情可查看存储状态，临时生成结果请在页面显示的保留时间内下载。'],
  ['如何上传商品参考图？', '在项目画布中可上传 JPG 或 PNG，单张最多 5 MiB。上传后可在画布中选作生成参考图，视频首帧还需符合所选模型的规格。'],
]
const MAX_FILES = 3
const MAX_FILE_SIZE = 5 * 1024 * 1024
const subject = ref(props.taskId ? '生成失败反馈' : '')
const message = ref('')
const reply = ref('')
const category = ref(props.taskId ? 'GENERATION' : 'OTHER')
const tab = ref(props.initialTab)
const files = shallowRef([])
const rows = shallowRef([])
const ticket = shallowRef(null)
const busy = ref(false)
const loading = ref(false)
const error = ref('')
const fileError = ref('')
const notice = ref('')
const title = ref(null)
const faqSearch = ref('')
const filteredFaqs = computed(() => faqs.filter(entry => entry.some(text => text.toLowerCase().includes(faqSearch.value.trim().toLowerCase()))))
const session = new AbortController()
let readRequest

const labels = Object.fromEntries(categories.map(option => [option.value, option.label]))
const attachmentCount = computed(() => ticket.value?.attachments?.length || 0)
const fileLimit = computed(() => Math.max(0, MAX_FILES - attachmentCount.value))
const resolved = computed(() => ticket.value?.status === 'RESOLVED')
const endpoint = id => root + '/' + encodeURIComponent(id)
const attachmentUrl = id => '/api/v1' + endpoint(ticket.value.id) + '/attachments/' + encodeURIComponent(id)
const dates = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })

function formatDate(value) {
  const time = Date.parse(value)
  return Number.isFinite(time) ? dates.format(time) : ''
}

function report(reason) {
  if (session.signal.aborted || reason.name === 'AbortError') return
  if (reason.status === 401) emit('session-expired')
  error.value = reason.message || '客服暂时无法连接，请稍后重试。'
}

async function load(id) {
  readRequest?.abort()
  const request = new AbortController()
  readRequest = request
  loading.value = true
  error.value = ''
  try {
    const result = await call(id ? endpoint(id) : root, { signal: request.signal })
    if (request.signal.aborted) return
    if (id) ticket.value = result
    else rows.value = Array.isArray(result) ? result : (result?.items || [])
  } catch (reason) {
    if (!request.signal.aborted) report(reason)
  } finally {
    if (readRequest === request) loading.value = false
  }
}

function selectTab(next) {
  if (busy.value || tab.value === next) return
  readRequest?.abort()
  loading.value = false
  ticket.value = null
  reply.value = ''
  error.value = ''
  notice.value = ''
  tab.value = next
  if (next === 'tickets' && props.signedIn) void load()
}

function openTicket(id) {
  if (busy.value) return
  selectTab('tickets')
  files.value = []
  fileError.value = ''
  ticket.value = null
  void load(id)
}

function selectFiles(event) {
  const selected = Array.from(event.target.files || [])
  event.target.value = ''
  if (!selected.length) return
  const next = [...files.value]
  const rejected = []
  for (const file of selected) {
    if (!['image/jpeg', 'image/png'].includes(file.type) && (file.type || !/\.(jpe?g|png)$/i.test(file.name))) {
      rejected.push(`${file.name} 仅支持 JPG 或 PNG`)
    } else if (!file.size || file.size > MAX_FILE_SIZE) {
      rejected.push(`${file.name} 须小于或等于 5 MiB`)
    } else if (next.length >= fileLimit.value) {
      rejected.push('此工单的截图已达到上限')
      break
    } else if (!next.some(item => item.name === file.name && item.size === file.size && item.lastModified === file.lastModified)) {
      next.push(file)
    }
  }
  files.value = next
  fileError.value = rejected.join('。')
}

function removeFile(index) {
  files.value = files.value.filter((_, position) => position !== index)
  fileError.value = ''
}

async function uploadFiles() {
  const id = ticket.value?.id
  if (!id || !files.value.length) return
  fileError.value = ''
  while (files.value.length) {
    const file = files.value[0]
    try {
      await call(endpoint(id) + '/attachments', { method: 'POST', body: file, signal: session.signal })
      if (session.signal.aborted) return
      files.value = files.value.slice(1)
    } catch (reason) {
      if (session.signal.aborted) return
      if (reason.status === 401) emit('session-expired')
      fileError.value = `工单已保存。${file.name} 上传失败。${reason.message || ''}`
      break
    }
  }
  if (!session.signal.aborted) await load(id)
}

async function createTicket() {
  if (busy.value || !props.signedIn || !subject.value.trim() || !message.value.trim()) return
  busy.value = true
  error.value = ''
  notice.value = ''
  try {
    const body = { category: category.value, subject: subject.value.trim(), message: message.value.trim() }
    if (props.taskId) body.taskId = props.taskId
    const result = await call(root, { method: 'POST', body, signal: session.signal })
    if (session.signal.aborted) return
    const originalMessage = result.messages?.find(entry => entry.author === 'USER')
    const existing = Boolean(props.taskId && originalMessage
      && (result.subject !== body.subject || originalMessage.message !== body.message))
    ticket.value = result
    reply.value = existing ? body.message : ''
    tab.value = 'tickets'
    subject.value = ''
    message.value = ''
    notice.value = existing ? '该任务已有工单。请在下方发送补充说明。' : '工单已受理，可在这里查看处理进度。'
    if (!existing) await uploadFiles()
    await nextTick()
    title.value?.focus()
  } catch (reason) {
    report(reason)
  } finally {
    busy.value = false
  }
}

async function retryFiles() {
  if (busy.value || resolved.value || !files.value.length) return
  busy.value = true
  try { await uploadFiles() } finally { busy.value = false }
}

async function sendReply() {
  const id = ticket.value?.id
  if (busy.value || resolved.value || !id || !reply.value.trim()) return
  error.value = ''
  notice.value = ''
  busy.value = true
  try {
    await call(endpoint(id) + '/messages', {
      method: 'POST', body: { message: reply.value.trim() }, signal: session.signal,
    })
    if (session.signal.aborted) return
    reply.value = ''
    await load(id)
  } catch (reason) {
    report(reason)
  } finally {
    busy.value = false
  }
}

watch(() => props.signedIn, signedIn => {
  if (signedIn && tab.value === 'tickets') void load(props.ticketId)
}, { immediate: true })
watch(busy, value => emit('busy-change', value), { flush: 'sync' })
onBeforeUnmount(() => {
  emit('busy-change', false)
  session.abort()
  readRequest?.abort()
})
</script>

<template>
  <div class="support-center" :class="{ 'support-full-page': pageLayout }">
    <label v-if="pageLayout && tab === 'help'" class="reference-panel reference-filter">
      <Icon name="search" /><input v-model="faqSearch" type="search" aria-label="搜索常见问题" placeholder="搜索问题关键词，例如 生成、退款">
    </label>
    <nav class="support-tabs" aria-label="帮助与客服">
      <button v-for="[name, label] in [['help', '常见问题'], ['submit', '提交问题'], ['tickets', '我的工单']]" :key="name"
        type="button" class="secondary-btn" :aria-pressed="tab === name" :disabled="busy" @click="selectTab(name)">{{ label }}</button>
    </nav>

    <div v-if="tab === 'help'" :class="{ 'support-page-columns': pageLayout }">
      <section class="support-faq" aria-label="常见问题">
        <h2 v-if="pageLayout">常见问题</h2>
        <p v-if="!filteredFaqs.length" class="support-hint">未找到匹配的问题。</p>
        <details v-for="[question, answer] in filteredFaqs" :key="question">
          <summary>{{ question }}</summary>
          <p>{{ answer }}</p>
        </details>
      </section>
      <aside v-if="pageLayout" class="reference-panel support-ticket-card">
        <h2>联系客服</h2>
        <p class="support-hint">通过工单描述问题并附上截图，客服回复后可在「我的工单」查看。</p>
        <button type="button" class="primary-btn" @click="selectTab('submit')">提交工单</button>
      </aside>
    </div>

    <section v-else-if="!signedIn" class="support-section" aria-label="登录后使用客服">
      <p class="support-hint">登录后可以提交问题、查看工单和客服回复。</p>
      <button type="button" class="primary-btn" @click="emit('login', tab)">登录账户</button>
    </section>

    <template v-else>
      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      <p v-if="notice" class="support-hint" role="status">{{ notice }}</p>
      <form v-if="tab === 'submit'" class="support-section" @submit.prevent="createTicket">
        <p v-if="taskId" class="support-hint support-task"><Icon name="layers" /> 已关联失败任务 <code>{{ taskId }}</code></p>
        <div>
          <span class="support-label">问题类型</span>
          <ComposerSelect v-model="category" label="问题类型" variant="field" :options="categories" :disabled="busy || Boolean(taskId)" />
        </div>
        <label>标题<input v-model="subject" required maxlength="80" placeholder="例如，生成失败后余额仍在冻结" :disabled="busy"></label>
        <label>问题说明<textarea v-model="message" required maxlength="2000" rows="4"
          placeholder="描述你遇到的问题和希望我们协助处理的事项" :disabled="busy"></textarea></label>
        <label class="support-upload">
          截图（可选）
          <input type="file" accept="image/jpeg,image/png,.jpg,.jpeg,.png" multiple :disabled="busy" @change="selectFiles">
        </label>
        <p class="support-hint">最多 {{ MAX_FILES }} 张 JPG／PNG，单张最大 5 MiB。请遮盖密码、验证码和 API Key。</p>
        <ul v-if="files.length" class="support-files">
          <li v-for="(file, index) in files" :key="file.name + file.lastModified">
            <span>{{ file.name }}</span><button type="button" class="text-btn" :aria-label="'移除 ' + file.name" :disabled="busy" @click="removeFile(index)">移除</button>
          </li>
        </ul>
        <p v-if="fileError" class="form-error" role="alert">{{ fileError }}</p>
        <footer class="support-actions">
          <button type="submit" class="primary-btn" :disabled="busy || !subject.trim() || !message.trim()">
            {{ busy ? '提交中…' : '提交工单' }}
          </button>
        </footer>
      </form>

      <section v-else-if="ticket" class="support-section" aria-label="工单详情" :aria-busy="loading || busy">
        <header class="support-detail-head">
          <button type="button" class="text-btn" :disabled="busy" @click="ticket = null; files = []; fileError = ''; notice = ''; reply = ''; load()">返回工单列表</button>
          <span class="support-status">{{ states[ticket.status] || '处理中' }}</span>
        </header>
        <h3 ref="title" tabindex="-1">{{ ticket.subject }}</h3>
        <small class="support-hint">{{ labels[ticket.category] || '其他问题' }} · {{ formatDate(ticket.createdAt) }}</small>
        <p v-if="ticket.taskId" class="support-hint support-task"><Icon name="layers" /> 关联任务 <code>{{ ticket.taskId }}</code></p>
        <ol class="support-thread" aria-label="客服对话">
          <li v-for="entry in ticket.messages || []" :key="entry.id" :data-author="entry.author">
            <div><strong>{{ entry.author === 'SUPPORT' ? '星枢 AI 客服' : '我' }}</strong><time :datetime="entry.createdAt">{{ formatDate(entry.createdAt) }}</time></div>
            <p>{{ entry.message }}</p>
          </li>
        </ol>
        <div v-if="ticket.attachments?.length" class="support-attachments" aria-label="截图附件">
          <div v-for="(attachment, index) in ticket.attachments" :key="attachment.id">
            <a :href="attachmentUrl(attachment.id)" target="_blank" rel="noopener noreferrer">
              <Icon name="image" />查看截图 {{ index + 1 }}
            </a>
            <a :href="attachmentUrl(attachment.id) + '?download=true'" :aria-label="'下载截图 ' + (index + 1)">下载</a>
          </div>
        </div>
        <template v-if="!resolved">
          <div v-if="fileLimit || files.length" class="support-upload-detail">
            <label v-if="fileLimit" class="support-upload">补充截图
              <input type="file" accept="image/jpeg,image/png,.jpg,.jpeg,.png" multiple :disabled="busy" @change="selectFiles">
            </label>
            <ul v-if="files.length" class="support-files">
              <li v-for="(file, index) in files" :key="file.name + file.lastModified">
                <span>{{ file.name }}</span><button type="button" class="text-btn" :aria-label="'移除 ' + file.name" :disabled="busy" @click="removeFile(index)">移除</button>
              </li>
            </ul>
            <p v-if="fileError" class="form-error" role="alert">{{ fileError }}</p>
            <button v-if="files.length" type="button" class="secondary-btn" :disabled="busy" @click="retryFiles">上传所选截图</button>
          </div>
          <form class="support-section" @submit.prevent="sendReply">
            <label>补充说明<textarea v-model="reply" required maxlength="2000" rows="3" :disabled="busy"></textarea></label>
            <footer class="support-actions"><button type="submit" class="primary-btn" :disabled="busy || !reply.trim()">发送回复</button></footer>
          </form>
        </template>
        <p v-else class="support-hint">工单已解决。如有新的问题，可再次提交。</p>
      </section>

      <section v-else class="support-section" aria-label="我的工单" :aria-busy="loading">
        <p v-if="loading" class="support-hint" role="status">正在加载工单…</p>
        <p v-else-if="!rows.length && !error" class="support-hint">暂时没有工单。</p>
        <button v-if="error && !loading" type="button" class="secondary-btn" @click="load(ticketId)">重试</button>
        <ul v-if="rows.length" class="support-list">
          <li v-for="item in rows" :key="item.id">
            <button type="button" @click="openTicket(item.id)">
              <span><strong>{{ item.subject }}</strong><small>{{ labels[item.category] }} · {{ formatDate(item.updatedAt) }}</small></span>
              <span class="support-status">{{ states[item.status] || '处理中' }}</span>
              <Icon name="chevron" />
            </button>
          </li>
        </ul>
      </section>
    </template>
  </div>
</template>

<style scoped>
.support-center, .support-section { display: grid; gap: 12px; min-width: 0; }
.support-center p { margin: 0; }
.support-tabs { display: flex; flex-wrap: wrap; gap: 6px; }
.support-tabs button[aria-pressed='true'] { background: var(--theme-tint); border-color: var(--theme-accent); }
.support-faq, .support-thread, .support-list, .support-files { display: grid; gap: 7px; padding: 0; margin: 0; list-style: none; }
.support-faq details, .support-list button, .support-thread li {
  background: var(--theme-surface-raised); border: 1px solid var(--theme-line); border-radius: 9px; min-width: 0; padding: 9px 11px;
}
.support-faq summary { cursor: pointer; }
.support-faq p { color: var(--hint); margin-top: 9px; line-height: 1.65; }
.support-section label, .support-label { display: grid; gap: 6px; }
.support-section input:not([type='file']), .support-section textarea {
  padding: 9px 10px; border: 1px solid var(--theme-line); border-radius: 8px; color: var(--ink); background: var(--workspace-bg);
}
.support-section textarea { resize: vertical; }
.support-section .support-label { margin-bottom: 6px; }
.support-task { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.support-task code { overflow-wrap: anywhere; }
.support-hint { color: var(--hint); font-size: 12px; line-height: 1.6; }
.support-actions { display: flex; justify-content: flex-end; }
.support-detail-head { display: flex; align-items: center; justify-content: space-between; gap: 7px; }
.support-section h3 { overflow-wrap: anywhere; margin: 0; }
.support-status { flex: none; color: var(--theme-accent); font-size: 12px; }
.support-thread div, .support-files li { display: flex; align-items: center; justify-content: space-between; gap: 6px; flex-wrap: wrap; }
.support-thread time, .support-list small { color: var(--hint); font-size: 12px; }
.support-thread li[data-author='SUPPORT'] { border-color: var(--theme-accent); }
.support-thread p { margin-top: 6px; white-space: pre-wrap; overflow-wrap: anywhere; }
.support-list button { width: 100%; display: grid; grid-template-columns: minmax(0,1fr) auto auto; gap: 9px; align-items: center; text-align: left; }
.support-list button:hover { border-color: var(--theme-accent); }
.support-list strong, .support-list small { display: block; overflow-wrap: anywhere; }
.support-files span { min-width: 0; overflow-wrap: anywhere; }
.support-upload-detail { display: grid; gap: 7px; }
.support-attachments { display: flex; gap: 6px 12px; flex-wrap: wrap; }
.support-attachments > div { display: flex; gap: 8px; align-items: center; }
.support-attachments a { color: var(--theme-accent); display: inline-flex; gap: 5px; align-items: center; }
.support-upload input { min-width: 0; font: inherit; }
</style>
