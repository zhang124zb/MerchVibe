<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import Icon from './Icon.vue'
import { api, post } from './api.js'

const props = defineProps({ query: { type: String, default: '' } })
const emit = defineEmits(['changed', 'unauthorized'])

const kinds = { ACTIVITY: '活动公告', MAINTENANCE: '系统维护' }
const states = { SCHEDULED: '待发布', PUBLISHED: '已发布', EXPIRED: '已过期', WITHDRAWN: '已撤回' }
const statusStyle = { SCHEDULED: 'queued', PUBLISHED: 'success', EXPIRED: 'stopped', WITHDRAWN: 'stopped' }
const time = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
const emptyDraft = () => ({
  kind: 'ACTIVITY', title: '', body: '', publishAt: '', expiresAt: '',
  maintenanceStartsAt: '', maintenanceEndsAt: '', affectedFeatures: '',
})

const records = ref([])
const draft = reactive(emptyDraft())
const selectedStatus = ref('')
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const dialogError = ref('')
const notice = ref('')
const dialog = ref(null)
const dialogHeading = ref(null)
const step = ref('draft')
const confirmation = ref(null)
let pendingPublish
let mounted = true
let listRequest

const visibleRecords = computed(() => {
  const query = props.query.trim().toLowerCase()
  return records.value.filter(item => (!selectedStatus.value || item.status === selectedStatus.value)
    && (!query || [item.title, item.body, item.affectedFeatures, kinds[item.kind], states[item.status]]
      .some(value => value?.toLowerCase().includes(query))))
})

function formatTime(value) {
  const timestamp = Date.parse(value)
  return Number.isFinite(timestamp) ? time.format(timestamp) : '—'
}

function reportFailure(problem, target, fallback) {
  if (!mounted) return
  if (problem.status === 401 || problem.status === 403) {
    records.value = []
    emit('unauthorized')
  }
  target.value = problem.status ? problem.message : fallback
}

async function load() {
  if (loading.value || !mounted) return
  loading.value = true
  error.value = ''
  const request = new AbortController()
  listRequest = request
  try {
    const result = await api('/announcements', { cache: 'no-store', signal: request.signal })
    if (!Array.isArray(result)) throw new Error('公告列表格式无效')
    if (mounted) records.value = result
  } catch (problem) {
    if (!request.signal.aborted) reportFailure(problem, error, '暂时无法读取公告，请重试。')
  } finally {
    loading.value = false
    listRequest = undefined
  }
}

onMounted(load)
onBeforeUnmount(() => {
  mounted = false
  listRequest?.abort()
})

function openDialog(nextStep, item = null) {
  step.value = nextStep
  confirmation.value = item
  dialogError.value = ''
  notice.value = ''
  dialog.value.showModal()
  void nextTick(() => dialogHeading.value?.focus())
}

function closeDialog() {
  if (!busy.value) dialog.value.close()
}

function backToDraft() {
  step.value = 'draft'
  dialogError.value = ''
  void nextTick(() => dialogHeading.value?.focus())
}

function requestedTime(value, label) {
  if (!value) return null
  const date = new Date(value)
  if (!Number.isFinite(date.getTime()) || date.getUTCFullYear() < 1970 || date.getUTCFullYear() > 9999) {
    throw new Error(`${label}格式无效`)
  }
  return date.toISOString()
}

function previewPublication() {
  dialogError.value = ''
  try {
    const payload = { kind: draft.kind, title: draft.title.trim(), body: draft.body.trim(),
      publishAt: requestedTime(draft.publishAt, '发布时间'), expiresAt: requestedTime(draft.expiresAt, '展示截止时间') }
    if (!payload.title || !payload.body) throw new Error('请输入公告标题和内容')

    const now = Date.now()
    const publishAt = payload.publishAt ? Date.parse(payload.publishAt) : now
    if (payload.expiresAt && Date.parse(payload.expiresAt) <= Math.max(now, publishAt)) {
      throw new Error('展示截止时间须晚于当前时间和发布时间')
    }
    if (payload.kind === 'MAINTENANCE') {
      payload.maintenanceStartsAt = requestedTime(draft.maintenanceStartsAt, '维护开始时间')
      payload.maintenanceEndsAt = requestedTime(draft.maintenanceEndsAt, '维护结束时间')
      payload.affectedFeatures = draft.affectedFeatures.trim()
      if (!payload.maintenanceStartsAt || !payload.maintenanceEndsAt
          || Date.parse(payload.maintenanceEndsAt) <= Date.parse(payload.maintenanceStartsAt)) {
        throw new Error('维护结束时间须晚于维护开始时间')
      }
      if (Date.parse(payload.maintenanceEndsAt) <= Math.max(now, publishAt)) {
        throw new Error('维护结束时间须晚于当前时间和发布时间')
      }
      if (!payload.affectedFeatures) throw new Error('请填写维护期间受影响的功能')
    }

    confirmation.value = payload
    step.value = 'publish'
    void nextTick(() => dialogHeading.value?.focus())
  } catch (problem) {
    dialogError.value = problem.message
  }
}

async function confirm() {
  if (busy.value || loading.value || !confirmation.value) return
  busy.value = true
  dialogError.value = ''
  const creating = step.value === 'publish'
  const item = confirmation.value
  try {
    if (creating) {
      const serialized = JSON.stringify(item)
      if (pendingPublish?.serialized !== serialized) {
        pendingPublish = { serialized, key: randomUuid() }
      }
      const published = await post('/announcements', item, { 'Idempotency-Key': pendingPublish.key })
      if (!mounted) return
      notice.value = published.status === 'SCHEDULED' ? '已设置定时发布' : '公告已发布'
      pendingPublish = undefined
      Object.assign(draft, emptyDraft())
    } else {
      await post('/announcements/' + encodeURIComponent(item.id) + '/withdraw')
      if (!mounted) return
      notice.value = '公告已撤回'
    }
    dialog.value.close()
    emit('changed')
    await load()
  } catch (problem) {
    reportFailure(problem, dialogError, creating ? '发布结果暂未确认，请重试。' : '撤回结果暂未确认，请重试。')
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="panel list-panel announcement-panel" aria-labelledby="announcement-list-title">
    <header class="panel-heading">
      <div>
        <h2 id="announcement-list-title">站内公告</h2>
        <p>公告在用户通知中心展示。时间按本机时区显示。</p>
      </div>
      <div class="list-actions announcement-actions">
        <select v-model="selectedStatus" aria-label="公告状态">
          <option value="">全部状态</option>
          <option v-for="(label, id) in states" :key="id" :value="id">{{ label }}</option>
        </select>
        <button class="button secondary compact" type="button" :disabled="loading || busy" @click="load">
          <Icon name="refresh" :size="16"/>刷新
        </button>
        <button class="button primary compact" type="button" :disabled="loading || busy" @click="openDialog('draft')">
          <Icon name="plus" :size="16"/>新建公告
        </button>
      </div>
    </header>
    <p v-if="notice" class="notice announcement-note" role="status">{{ notice }}</p>
    <div v-if="error" class="error-banner" role="alert">{{ error }}</div>
    <div class="table-scroll" :aria-busy="loading">
      <table>
        <thead><tr><th scope="col">公告标题</th><th scope="col">分类</th><th scope="col">状态</th><th scope="col">发布时间</th><th scope="col">展示截止</th><th scope="col">操作</th></tr></thead>
        <tbody>
          <tr v-for="item in visibleRecords" :key="item.id">
            <td class="announcement-title">
              <details>
                <summary>{{ item.title }}</summary>
                <p class="announcement-body">{{ item.body }}</p>
                <dl v-if="item.kind === 'MAINTENANCE'" class="announcement-meta">
                  <dt>维护时间</dt><dd>{{ formatTime(item.maintenanceStartsAt) }} – {{ formatTime(item.maintenanceEndsAt) }}</dd>
                  <dt>受影响功能</dt><dd>{{ item.affectedFeatures }}</dd>
                </dl>
              </details>
            </td>
            <td>{{ kinds[item.kind] }}</td>
            <td><span class="pill" :class="statusStyle[item.status]">{{ states[item.status] }}</span></td>
            <td><time :datetime="item.publishAt">{{ formatTime(item.publishAt) }}</time></td>
            <td><time v-if="item.expiresAt" :datetime="item.expiresAt">{{ formatTime(item.expiresAt) }}</time><span v-else>—</span></td>
            <td>
              <button v-if="item.status === 'PUBLISHED' || item.status === 'SCHEDULED'" type="button" class="text-action danger"
                :aria-label="'撤回 ' + item.title" :disabled="loading || busy" @click="openDialog('withdraw', item)">撤回</button>
              <span v-else>—</span>
            </td>
          </tr>
          <tr v-if="!visibleRecords.length">
            <td class="empty" colspan="6">{{ loading ? '正在读取公告…' : error ? '公告暂不可用。' : query.trim() || selectedStatus ? '没有符合筛选条件的公告。' : '暂无公告。' }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <dialog ref="dialog" class="modal announcement-dialog" aria-labelledby="announcement-dialog-title" @cancel="busy && $event.preventDefault()">
      <header class="panel-heading">
        <h2 id="announcement-dialog-title" ref="dialogHeading" tabindex="-1">{{ step === 'draft' ? '新建公告' : step === 'publish' ? '确认发布公告' : '撤回公告' }}</h2>
        <button type="button" class="icon-button" aria-label="关闭公告窗口" :disabled="busy" @click="closeDialog"><Icon name="close"/></button>
      </header>
      <form v-if="step === 'draft'" @submit.prevent="previewPublication">
        <label class="field"><span>公告分类</span><select v-model="draft.kind"><option v-for="(label, id) in kinds" :key="id" :value="id">{{ label }}</option></select></label>
        <label class="field"><span>公告标题</span><input v-model="draft.title" maxlength="100" required></label>
        <label class="field"><span>公告内容</span><textarea v-model="draft.body" rows="4" maxlength="2000" required/></label>
        <div class="field-row">
          <label class="field"><span>发布时间</span><input v-model="draft.publishAt" type="datetime-local"><small>留空则立即发布</small></label>
          <label class="field"><span>展示截止时间</span><input v-model="draft.expiresAt" type="datetime-local"><small>留空则持续展示</small></label>
        </div>
        <template v-if="draft.kind === 'MAINTENANCE'">
          <div class="field-row">
            <label class="field"><span>维护开始时间</span><input v-model="draft.maintenanceStartsAt" type="datetime-local" required></label>
            <label class="field"><span>维护结束时间</span><input v-model="draft.maintenanceEndsAt" type="datetime-local" required></label>
          </div>
          <label class="field"><span>受影响功能</span><input v-model="draft.affectedFeatures" maxlength="200" required placeholder="例如 视频生成和作品下载"></label>
        </template>
        <p v-if="dialogError" class="inline-error" role="alert">{{ dialogError }}</p>
        <div class="form-actions">
          <button type="button" class="button secondary" @click="closeDialog">取消</button>
          <button type="submit" class="button primary">预览公告</button>
        </div>
      </form>
      <form v-else-if="confirmation" @submit.prevent="confirm">
        <strong class="announcement-preview-title">{{ confirmation.title }}</strong>
        <template v-if="step === 'publish'">
          <p class="announcement-body announcement-preview-body">{{ confirmation.body }}</p>
          <dl class="announcement-meta">
            <dt>分类</dt><dd>{{ kinds[confirmation.kind] }}</dd>
            <dt>发布时间</dt><dd>{{ confirmation.publishAt ? formatTime(confirmation.publishAt) : '立即发布' }}</dd>
            <dt>展示截止</dt><dd>{{ confirmation.expiresAt ? formatTime(confirmation.expiresAt) : '持续展示' }}</dd>
            <template v-if="confirmation.kind === 'MAINTENANCE'">
              <dt>维护时间</dt><dd>{{ formatTime(confirmation.maintenanceStartsAt) }} – {{ formatTime(confirmation.maintenanceEndsAt) }}</dd>
              <dt>受影响功能</dt><dd>{{ confirmation.affectedFeatures }}</dd>
            </template>
          </dl>
        </template>
        <p v-else class="announcement-preview-body">撤回后，用户通知中心将不再展示该公告。</p>
        <p v-if="dialogError" class="inline-error" role="alert">{{ dialogError }}</p>
        <div class="form-actions">
          <button v-if="step === 'publish'" type="button" class="button secondary" :disabled="busy" @click="backToDraft">返回编辑</button>
          <button v-else type="button" class="button secondary" :disabled="busy" @click="closeDialog">取消</button>
          <button type="submit" class="button primary" :disabled="busy || loading">{{ busy ? '提交中…' : step === 'publish' ? '确认发布' : '确认撤回' }}</button>
        </div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.announcement-actions { flex-wrap: wrap; }
.announcement-note { margin: 0 0 12px; color: var(--accent); font-size: 13px; }
.announcement-title { min-width: 170px; width: 42%; vertical-align: top; white-space: normal; }
.announcement-title summary { cursor: pointer; font-weight: 650; overflow-wrap: anywhere; }
.announcement-title summary:hover { color: var(--accent); }
.announcement-body { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.6; }
.announcement-title .announcement-body { color: var(--muted); margin: 9px 0 0; }
.announcement-meta { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 6px 11px; margin: 12px 0; font-size: 12px; }
.announcement-meta dt { color: var(--muted); }
.announcement-meta dd { margin: 0; overflow-wrap: anywhere; }
.announcement-dialog { width: min(580px, calc(100% - 28px)); max-height: calc(100dvh - 28px); overflow: auto; }
.announcement-preview-title { display: block; overflow-wrap: anywhere; }
.announcement-preview-body { margin: 10px 0 14px; }
@media (max-width: 530px) {
  .announcement-dialog .field-row { grid-template-columns: minmax(0, 1fr); gap: 0; }
}
</style>
