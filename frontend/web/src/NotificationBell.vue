<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { call } from './api'
import Icon from './Icon.vue'
import NotificationFeed from './NotificationFeed.vue'

const props = defineProps({
  unreadCount: Number,
  readChange: Object,
  activityPush: Boolean,
})
const emit = defineEmits(['summary', 'read-change', 'show-all', 'task', 'support-ticket', 'activity', 'session-expired'])
const root = ref(null)
const trigger = ref(null)
const panel = ref(null)
const open = ref(false)
const mobile = window.matchMedia('(max-width: 740px)')
let summaryRequest
let timer
let activityReady = false
let activityTime = -Infinity

function trackLatestActivity(activity) {
  const timestamp = Date.parse(activity?.createdAt)
  if (timestamp > activityTime) {
    if (activityReady && props.activityPush) emit('activity', activity.title)
    activityTime = timestamp
  }
  activityReady = true
}

async function refresh(force = false) {
  if (summaryRequest && !force) return
  summaryRequest?.abort()
  const request = new AbortController()
  summaryRequest = request
  try {
    const result = await call('/notifications/unread', { signal: request.signal })
    if (request.signal.aborted) return
    emit('summary', result.unreadCount)
    trackLatestActivity(result.latestActivity)
  } catch (error) {
    if (!request.signal.aborted && error.status === 401) emit('session-expired')
  } finally {
    if (summaryRequest === request) summaryRequest = null
  }
}

function refreshVisible() {
  if (!document.hidden) void refresh()
}

watch(() => props.activityPush, () => {
  activityReady = false
  void refresh(true)
})

watch(() => props.readChange, () => void refresh(true))

function closePanel(restoreFocus = false) {
  if (!open.value) return
  open.value = false
  panel.value.close()
  if (restoreFocus) trigger.value?.focus()
}

function togglePanel() {
  if (open.value) {
    closePanel(true)
    return
  }
  open.value = true
  if (mobile.matches) panel.value.showModal()
  else panel.value.show()
  void refresh()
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

function closeOnResize() {
  closePanel(true)
}

function showAll() {
  closePanel(true)
  emit('show-all')
}

function openTask(id) {
  closePanel(true)
  emit('task', id)
}

function openTicket(id) {
  closePanel(true)
  emit('support-ticket', id)
}

onMounted(() => {
  refreshVisible()
  timer = window.setInterval(refreshVisible, 20000)
  document.addEventListener('visibilitychange', refreshVisible)
  document.addEventListener('pointerdown', closeOutside)
  document.addEventListener('keydown', closeOnEscape)
  window.addEventListener('focus', refreshVisible)
  mobile.addEventListener('change', closeOnResize)
})

onBeforeUnmount(() => {
  summaryRequest?.abort()
  window.clearInterval(timer)
  document.removeEventListener('visibilitychange', refreshVisible)
  document.removeEventListener('pointerdown', closeOutside)
  document.removeEventListener('keydown', closeOnEscape)
  window.removeEventListener('focus', refreshVisible)
  mobile.removeEventListener('change', closeOnResize)
})
</script>

<template>
  <div ref="root" class="notification-bell" @focusout="closeOnFocusExit">
    <button ref="trigger" type="button" class="topbar-btn notification-trigger" aria-haspopup="dialog"
      :aria-expanded="open" aria-controls="notification-panel" title="消息通知"
      :aria-label="unreadCount > 0 ? `消息通知，${unreadCount} 条未读` : '消息通知'" @click="togglePanel">
      <Icon name="bell" />
      <span v-if="unreadCount > 0" class="notification-dot" aria-hidden="true"></span>
    </button>
    <dialog ref="panel" id="notification-panel" class="notification-panel" aria-labelledby="notification-panel-title"
      @cancel.prevent="closePanel(true)" @click.self="closePanel(true)">
      <section class="notification-panel-content">
        <header class="notification-heading">
          <h2 id="notification-panel-title">最近通知</h2>
          <button type="button" class="topbar-btn" aria-label="关闭通知" @click="closePanel(true)"><Icon name="close" /></button>
        </header>
        <NotificationFeed v-if="open" compact :unread-count="unreadCount" :read-change="readChange"
          @read-change="emit('read-change', $event)" @task="openTask" @support-ticket="openTicket"
          @session-expired="emit('session-expired')" />
        <button type="button" class="notification-all" @click="showAll">查看全部通知 <Icon name="chevron" /></button>
      </section>
    </dialog>
  </div>
</template>

<style scoped>
.notification-bell { position: relative; }
.notification-trigger { position: relative; min-width: 35px; padding-inline: 8px; }
.notification-trigger[aria-expanded="true"] { background: var(--theme-surface-raised); border-color: var(--theme-line); }
.notification-dot { position: absolute; top: 6px; right: 6px; width: 8px; height: 8px; border: 1px solid var(--topbar-surface); border-radius: 50%; background: #ff596b; }
.notification-panel { position: absolute; inset: calc(100% + 10px) -8px auto auto; margin: 0; width: min(420px, calc(100vw - 32px)); max-width: none; max-height: min(680px, calc(100dvh - 116px)); padding: 0; border: 1px solid var(--theme-line); border-radius: 13px; background: var(--theme-surface); color: var(--ink); box-shadow: 0 14px 30px #0006; overscroll-behavior: contain; }
.notification-panel-content { padding: 12px 14px; }
.notification-heading { display: flex; align-items: center; justify-content: space-between; }
.notification-heading h2 { margin: 0; font-size: 15px; }
.notification-heading button { min-height: 30px; padding: 0 7px; }
.notification-all { display: flex; align-items: center; justify-content: center; gap: 5px; width: 100%; margin-top: 8px; padding: 9px; border: 1px solid var(--theme-line); border-radius: 8px; background: var(--theme-surface-raised); color: var(--theme-accent); }
.notification-all:hover { border-color: var(--theme-accent); }
.notification-all .icon { width: 13px; height: 13px; }
@media (max-width: 740px) {
  .notification-panel { position: fixed; inset: auto 0 0; width: 100%; max-height: 85dvh; border-radius: 16px 16px 0 0; }
  .notification-panel-content { padding-bottom: max(14px, env(safe-area-inset-bottom)); }
  .notification-panel::backdrop { background: #0008; }
}
</style>
