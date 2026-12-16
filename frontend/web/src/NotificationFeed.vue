<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import Icon from './Icon.vue'

const props = defineProps({
  compact: Boolean,
  unreadCount: Number,
  readChange: Object,
})
const emit = defineEmits(['read-change', 'task', 'support-ticket', 'session-expired'])
const categories = [
  ['GENERATION', '生成结果', 'spark'],
  ['QUEUE', '排队进度', 'clock'],
  ['POINTS', '余额到账', 'layers'],
  ['MEMBERSHIP', '会员变更', 'user'],
  ['ACTIVITY', '活动公告', 'bell'],
  ['MAINTENANCE', '系统维护', 'tools'],
  ['SUPPORT', '客服工单', 'help'],
]
const category = ref('')
const items = shallowRef([])
const nextCursor = ref(null)
const openedId = ref(null)
const loading = ref(false)
const error = ref('')
const readError = ref('')
const readRequest = shallowRef(null)
const dateFormat = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
const categoryById = Object.fromEntries(categories.map(([id, label, icon]) => [id, { label, icon }]))
const canMarkAll = computed(() => props.unreadCount > 0 || items.value.some(item => !item.read))
let listRequest

function dateLabel(value) {
  return dateFormat.format(new Date(value))
}

function applyRead(id) {
  items.value = items.value.map(item => !item.read && id === item.id
    ? { ...item, read: true }
    : item)
}

watch(() => props.readChange, change => {
  if (change?.all) void load()
  else if (change) applyRead(change.id)
})

async function load(more = false) {
  const before = more && nextCursor.value
  if (more && (!before || loading.value)) return
  listRequest?.abort()
  const request = new AbortController()
  listRequest = request
  loading.value = true
  error.value = ''
  if (!more) {
    nextCursor.value = null
    items.value = []
    openedId.value = null
  }
  const params = new URLSearchParams({ limit: props.compact ? '5' : '20' })
  if (category.value) params.set('category', category.value)
  if (before) params.set('before', before)
  const readChange = props.readChange
  try {
    const result = await call('/notifications?' + params, { signal: request.signal })
    if (request.signal.aborted) return
    items.value = more ? [...items.value, ...result.items] : result.items
    nextCursor.value = result.nextCursor
    if (props.readChange?.id && props.readChange !== readChange) applyRead(props.readChange.id)
  } catch (errorResponse) {
    if (request.signal.aborted) return
    if (errorResponse.status === 401) emit('session-expired')
    error.value = more ? '暂时无法加载更多通知。' : '暂时无法加载通知。'
  } finally {
    if (listRequest === request) {
      listRequest = null
      loading.value = false
    }
  }
}

function selectCategory(next) {
  if (category.value === next) return
  category.value = next
  readError.value = ''
  void load()
}

async function markRead(id) {
  if (readRequest.value) return false
  const request = new AbortController()
  readRequest.value = request
  readError.value = ''
  const path = id ? `/notifications/${encodeURIComponent(id)}/read` : '/notifications/read-all'
  try {
    await call(path, { method: 'POST', signal: request.signal })
    if (request.signal.aborted) return false
    const change = id ? { id } : { all: true }
    if (id) applyRead(id)
    emit('read-change', change)
    return true
  } catch (errorResponse) {
    if (!request.signal.aborted) {
      if (errorResponse.status === 401) emit('session-expired')
      else readError.value = '暂时无法更新已读状态，请重试。'
    }
    return false
  } finally {
    if (readRequest.value === request) readRequest.value = null
  }
}

async function openItem(item) {
  if (item.taskId) {
    if (item.read || await markRead(item.id)) emit('task', item.taskId)
  } else if (item.category === 'SUPPORT' && item.resourceId) {
    if (item.read || await markRead(item.id)) emit('support-ticket', item.resourceId)
  } else {
    openedId.value = openedId.value === item.id ? null : item.id
    if (!item.read && openedId.value === item.id) void markRead(item.id)
  }
}

onMounted(() => void load())
onBeforeUnmount(() => {
  listRequest?.abort()
  readRequest.value?.abort()
})
</script>

<template>
  <div :class="['notification-feed', { compact }]">
    <div class="notification-controls">
      <div v-if="!compact" class="notification-categories" aria-label="通知分类" role="group">
        <button type="button" :aria-pressed="!category" @click="selectCategory('')">全部</button>
        <button v-for="[id, label] in categories" :key="id" type="button"
          :aria-pressed="category === id" @click="selectCategory(id)">{{ label }}</button>
      </div>
      <button type="button" class="notification-action" :disabled="!canMarkAll || !!readRequest" @click="markRead()">
        全部标记已读
      </button>
    </div>
    <p v-if="readError" class="notification-status" role="status">{{ readError }}</p>
    <p v-if="loading && !items.length" class="notification-status" role="status">正在加载通知…</p>
    <div v-else-if="error && !items.length" class="notification-status" role="status">
      {{ error }} <button type="button" class="notification-action" @click="load()">重试</button>
    </div>
    <p v-else-if="!items.length" class="notification-status" role="status">暂无通知</p>
    <ul v-if="items.length" class="notification-items" :aria-busy="loading">
      <li v-for="item in items" :key="item.id">
        <button class="notification-item" type="button" :class="{ unread: !item.read }"
          :aria-expanded="item.taskId || (item.category === 'SUPPORT' && item.resourceId) ? undefined : openedId === item.id" @click="openItem(item)">
          <span class="notification-icon"><Icon :name="categoryById[item.category]?.icon || 'bell'" /></span>
          <span class="notification-content">
            <span class="notification-meta">
              <span>{{ categoryById[item.category]?.label || '通知' }}</span>
              <time :datetime="item.createdAt">{{ dateLabel(item.createdAt) }}</time>
              <span v-if="!item.read" class="notification-unread" aria-label="未读"></span>
            </span>
            <strong>{{ item.title }}</strong>
            <span v-if="openedId !== item.id" class="notification-preview">{{ item.body }}</span>
            <span v-if="item.taskId" class="notification-task-link">查看任务 <Icon name="chevron" /></span>
            <span v-else-if="item.category === 'SUPPORT' && item.resourceId" class="notification-task-link">查看工单 <Icon name="chevron" /></span>
          </span>
        </button>
        <div v-if="openedId === item.id" class="notification-details">
          <p>{{ item.body }}</p>
          <dl v-if="item.category === 'MAINTENANCE'">
            <div v-if="item.maintenanceStartsAt"><dt>开始时间</dt><dd>{{ dateLabel(item.maintenanceStartsAt) }}</dd></div>
            <div v-if="item.maintenanceEndsAt"><dt>预计结束</dt><dd>{{ dateLabel(item.maintenanceEndsAt) }}</dd></div>
            <div v-if="item.affectedFeatures?.length">
              <dt>影响范围</dt><dd>{{ Array.isArray(item.affectedFeatures) ? item.affectedFeatures.join('、') : item.affectedFeatures }}</dd>
            </div>
          </dl>
        </div>
      </li>
    </ul>
    <div v-if="!compact && nextCursor" class="notification-more">
      <p v-if="error" class="notification-status" role="status">{{ error }}</p>
      <button type="button" class="topbar-btn" :aria-disabled="loading" @click="load(true)">
        {{ loading ? '加载中…' : (error ? '重试加载更多' : '加载更多通知') }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.notification-controls { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 8px 16px; padding-bottom: 12px; }
.compact .notification-controls { justify-content: flex-end; padding-bottom: 5px; }
.notification-categories { display: flex; flex-wrap: wrap; gap: 6px; }
.notification-categories button { padding: 6px 11px; border: 1px solid transparent; border-radius: 8px; background: transparent; color: var(--hint); }
.notification-categories button:hover, .notification-categories button[aria-pressed="true"] { background: var(--theme-surface-raised); border-color: var(--theme-line); color: var(--ink); }
.notification-action { padding: 4px 2px; border: 0; background: none; color: var(--theme-accent); white-space: nowrap; }
.notification-action:disabled { opacity: .45; cursor: default; }
.notification-status { margin: 0; padding: 16px 12px; color: var(--hint); }
.notification-items { margin: 0; padding: 0; list-style: none; }
.notification-items li + li { border-top: 1px solid var(--theme-line); }
.notification-item { width: 100%; display: grid; grid-template-columns: auto minmax(0, 1fr); text-align: left; align-items: start; gap: 11px; padding: 14px 12px; border: 0; border-radius: 8px; color: var(--ink); background: transparent; }
.notification-item:hover, .notification-item:focus-visible { background: var(--theme-surface-raised); }
.notification-icon { display: grid; place-items: center; flex: none; width: 32px; height: 32px; border: 1px solid var(--theme-line); border-radius: 9px; color: var(--hint); }
.notification-icon .icon { width: 15px; height: 15px; }
.notification-content { display: grid; gap: 5px; min-width: 0; }
.notification-content strong { overflow-wrap: anywhere; }
.notification-item.unread .notification-icon { color: var(--theme-accent); background: var(--theme-surface-raised); }
.notification-meta { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 9px; font-size: 12px; color: var(--hint); }
.notification-meta time { margin-left: auto; }
.notification-unread { width: 7px; height: 7px; flex: none; border-radius: 50%; background: #ff596b; }
.notification-preview { color: var(--hint); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.notification-task-link { display: inline-flex; align-items: center; gap: 4px; color: var(--theme-accent); font-size: 12px; }
.notification-task-link .icon { width: 12px; height: 12px; }
.notification-details { margin: 0 12px 14px 55px; color: var(--hint); overflow-wrap: anywhere; }
.notification-details p { margin: 0; white-space: pre-wrap; }
.notification-details dl { display: grid; gap: 5px; margin: 12px 0 0; }
.notification-details dl div { display: flex; flex-wrap: wrap; gap: 3px 10px; }
.notification-details dd { margin: 0; color: var(--ink); }
.notification-more { display: grid; justify-items: center; padding: 14px 0 0; }
.notification-more button { border-color: var(--theme-line); }
.compact .notification-item { padding: 10px 6px; }
.compact .notification-details { margin-left: 49px; }
</style>
