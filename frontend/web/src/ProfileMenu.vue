<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import Icon from './Icon.vue'

const props = defineProps({
  name: { type: String, required: true },
  tier: { type: String, required: true },
  busy: Boolean,
})
const emit = defineEmits(['overview', 'benefits', 'works', 'billing', 'invoices', 'team', 'support', 'settings', 'notifications', 'logout'])
const root = ref(null)
const trigger = ref(null)
const panel = ref(null)
const open = ref(false)
const mobile = window.matchMedia('(max-width: 740px)')
const initial = computed(() => Array.from((props.name || '').trim())[0]?.toUpperCase() || '')
const shortcuts = [
  { label: '账户总览', icon: 'user', action: 'overview' },
  { label: '会员体系', icon: 'spark', action: 'benefits' },
  { label: '订单账单', icon: 'bag', action: 'billing' },
  { label: '作品总库', icon: 'folder', action: 'works' },
  { label: '发票管理', icon: 'layers', action: 'invoices', unavailable: true },
  { label: '团队管理', icon: 'user', action: 'team', unavailable: true },
  { label: '帮助与客服', icon: 'help', action: 'support' },
  { label: '系统设置', icon: 'tools', action: 'settings' },
  { label: '消息通知', icon: 'bell', action: 'notifications' },
]

function closePanel(restoreFocus = false) {
  if (!open.value) return
  open.value = false
  panel.value.close()
  if (restoreFocus) trigger.value.focus({ preventScroll: true })
}

function togglePanel() {
  if (open.value) {
    closePanel(true)
    return
  }
  if (mobile.matches) panel.value.showModal()
  else panel.value.show()
  open.value = true
}

function choose(action) {
  if (!action || (action === 'logout' && props.busy)) return
  closePanel(true)
  emit(action)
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

function resizePanel() {
  closePanel(true)
}

onMounted(() => {
  document.addEventListener('pointerdown', closeOutside)
  document.addEventListener('keydown', closeOnEscape)
  mobile.addEventListener('change', resizePanel)
})

onUnmounted(() => {
  document.removeEventListener('pointerdown', closeOutside)
  document.removeEventListener('keydown', closeOnEscape)
  mobile.removeEventListener('change', resizePanel)
})
</script>

<template>
  <div ref="root" class="profile-menu" @focusout="closeOnFocusExit">
    <button ref="trigger" class="topbar-btn profile-trigger" type="button" :aria-label="`个人中心，${name}`"
      aria-haspopup="dialog" :aria-expanded="open" aria-controls="profile-menu-panel" @click="togglePanel">
      <span class="profile-avatar" aria-hidden="true"><template v-if="initial">{{ initial }}</template><Icon v-else name="user" /></span>
      <span id="user-label" class="profile-username">{{ name }}</span>
      <Icon class="profile-caret" name="down" />
    </button>

    <dialog ref="panel" id="profile-menu-panel" class="profile-panel" aria-label="个人中心"
      @cancel.prevent="closePanel(true)" @click.self="closePanel(true)">
      <div class="profile-content">
        <header class="profile-header">
          <span class="profile-avatar profile-avatar-large" aria-hidden="true"><template v-if="initial">{{ initial }}</template><Icon v-else name="user" /></span>
          <div class="profile-identity">
            <strong>{{ name }}</strong>
            <span>当前等级 <b>{{ tier }}</b></span>
          </div>
          <button class="topbar-btn profile-close" type="button" aria-label="关闭个人中心" @click="closePanel(true)">
            <Icon name="close" />
          </button>
        </header>

        <ul class="profile-shortcuts">
          <li v-for="shortcut in shortcuts" :key="shortcut.label">
            <button class="profile-item" type="button" :disabled="!shortcut.action" @click="choose(shortcut.action)">
              <Icon :name="shortcut.icon" />
              <span>{{ shortcut.label }}</span>
              <small v-if="shortcut.unavailable">未开放</small>
              <Icon v-else class="profile-arrow" name="chevron" />
            </button>
          </li>
        </ul>

        <footer class="profile-footer">
          <button class="profile-item" type="button" disabled><Icon name="user" /><span>切换账户</span><small>未开放</small></button>
          <button class="profile-item profile-logout" type="button" :disabled="busy" @click="choose('logout')">退出登录</button>
        </footer>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.profile-menu { position: relative; }
.profile-trigger {
  min-height: 37px;
  max-width: 168px;
  gap: 7px;
  padding-inline: 6px;
  border-color: var(--theme-line);
}
.profile-trigger[aria-expanded="true"] { background: var(--theme-surface-raised); }
.profile-username { min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.profile-avatar {
  flex: none;
  display: inline-grid;
  place-items: center;
  width: clamp(26px, 1.9vw, 48px);
  height: clamp(26px, 1.9vw, 48px);
  border: 1px solid #e8cfff32;
  border-radius: 50%;
  background: linear-gradient(135deg, #7c3aed, #d946ef);
  color: #fff;
  font-size: clamp(12px, .72vw, 18px);
  font-weight: 700;
}
.profile-caret { flex: none; color: var(--hint); }
.profile-trigger .profile-caret { width: 12px; height: 12px; }
.profile-panel {
  position: absolute;
  inset: calc(100% + 8px) 0 auto auto;
  width: min(276px, calc(100vw - 24px));
  max-height: calc(100dvh - 120px);
  margin: 0;
  padding: 0;
  overflow: auto;
  overscroll-behavior: contain;
  border: 1px solid var(--theme-line);
  border-radius: 16px;
  background: var(--theme-surface);
  color: var(--ink);
  box-shadow: 0 16px 42px #0008;
}
.profile-content { padding: 8px; }
.profile-header {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 10px;
  padding: 6px 6px 13px;
}
.profile-avatar-large { width: 38px; height: 38px; font-size: 16px; }
.profile-identity { display: grid; gap: 3px; overflow-wrap: anywhere; }
.profile-identity strong { font-size: 14px; }
.profile-identity span { font-size: 12px; color: var(--hint); }
.profile-identity b { margin-left: 3px; color: var(--theme-accent); font-weight: 650; }
.profile-close { align-self: start; width: 29px; min-height: 29px; padding: 0; color: var(--hint); }
.profile-shortcuts { list-style: none; margin: 0; padding: 0; }
.profile-item {
  width: 100%;
  min-height: 39px;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 9px;
  background: transparent;
  border: 1px solid transparent;
  border-radius: 8px;
  text-align: left;
  font-size: 13px;
}
.profile-item .icon { width: 15px; height: 15px; flex: none; color: var(--hint); }
.profile-item .profile-arrow, .profile-item small { margin-left: auto; }
.profile-item small { font-size: 11px; }
.profile-item:enabled:hover { background: var(--theme-surface-raised); border-color: var(--theme-line); }
.profile-item:disabled { color: var(--hint); opacity: .8; cursor: default; }
.profile-footer { margin-top: 6px; padding-top: 6px; border-top: 1px solid var(--theme-line); }
.profile-logout { padding-inline: 34px; color: #f6a7ac; }

@media (max-width: 900px) {
  .profile-trigger { min-width: 38px; }
  .profile-username, .profile-trigger .profile-caret { display: none; }
}

@media (max-width: 740px) {
  .profile-panel {
    position: fixed;
    inset: auto 0 0;
    width: 100%;
    max-width: none;
    max-height: min(85dvh, 540px);
    border-radius: 18px 18px 0 0;
  }
  .profile-panel::backdrop { background: #080b12a8; }
  .profile-content { padding: 12px 12px max(12px, env(safe-area-inset-bottom)); }
  .profile-item { min-height: 44px; }
}
</style>
