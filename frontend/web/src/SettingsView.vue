<script setup>
import { computed, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import ComposerSelect from './ComposerSelect.vue'
import { imageRatios, qualityLabel, ratioLabel, videoRatios } from './media-specs'

const props = defineProps({
  settings: Object,
  settingsError: String,
  usage: Object,
  usageError: String,
  mode: String,
  allowedModes: Array,
  modeBusy: Boolean,
  updatePassword: { type: Function, required: true },
})
const emit = defineEmits(['works', 'mode', 'updated', 'session-expired', 'retry-settings', 'retry-usage', 'preview-sound'])
const formatOptions = (values, labelFor = value => value) => [
  { value: null, label: '模型默认' },
  ...values.map(value => ({ value, label: labelFor(value) })),
]
const formats = [
  { label: '图片', ratio: 'imageRatio', ratios: formatOptions(imageRatios, ratioLabel),
    quality: 'imageQuality', qualities: formatOptions(['1K', '2K', '4K'], qualityLabel) },
  { label: '视频', ratio: 'videoRatio', ratios: formatOptions(videoRatios, ratioLabel),
    quality: 'videoQuality', qualities: formatOptions(['480P', '720P', '768P', '1080P']) },
]
const fields = ['imageRatio', 'imageQuality', 'videoRatio', 'videoQuality', 'autoSave', 'completionSound',
  'completionNotification', 'queueNotification', 'activityAnnouncement', 'autoCleanup']
const heading = ref(null)
const draft = ref({})
const saving = ref('')
const saveErrorMessage = ref('')
const settingsMessage = ref('')
const passwordForm = ref({ current: '', next: '', confirm: '' })
const passwordBusy = ref(false)
const passwordError = ref('')
const passwordMessage = ref('')
const devices = shallowRef(null)
const devicesBusy = ref(false)
const devicesError = ref('')
const devicesMessage = ref('')
const deviceConfirmation = ref(null)
const changedFields = computed(() => props.settings ? fields.filter(key => draft.value[key] !== props.settings[key]) : [])
const dirty = computed(() => changedFields.value.length > 0)
const hasOtherDevices = computed(() => devices.value?.some(device => !device.current))
const storageUse = computed(() => props.usage ? Math.min(props.usage.used, props.usage.limit) : 0)
const loginDate = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })

watch(() => props.settings, (value, previous) => {
  if (!value) return
  for (const key of fields) {
    if (!previous || draft.value[key] === previous[key]) draft.value[key] = value[key]
  }
}, { immediate: true })

defineExpose({ focusHeading: () => heading.value?.focus({ preventScroll: true }) })

function saveError(error, target) {
  if (error.status === 401) emit('session-expired')
  else target.value = error.message
}

async function saveSettings() {
  if (saving.value || !dirty.value) return
  const changed = changedFields.value
  const body = Object.fromEntries(changed.map(key => [key, draft.value[key]]))
  saving.value = true
  saveErrorMessage.value = ''
  settingsMessage.value = ''
  try {
    const updated = await call('/settings', { method: 'PATCH', body })
    for (const key of changed) draft.value[key] = updated[key]
    emit('updated', updated)
    settingsMessage.value = '设置已保存。'
  } catch (error) {
    saveError(error, saveErrorMessage)
  } finally {
    saving.value = ''
  }
}

async function changePassword() {
  if (passwordBusy.value || devicesBusy.value) return
  passwordError.value = ''
  passwordMessage.value = ''
  const { current, next, confirm } = passwordForm.value
  if (next !== confirm) {
    passwordError.value = '两次输入的新密码不一致。'
    return
  }
  if (Array.from(next).length < 12 || new TextEncoder().encode(next).length > 72) {
    passwordError.value = '新密码至少 12 个字符，且不能超过 72 个字节。'
    return
  }
  if (current === next) {
    passwordError.value = '请使用不同于当前密码的新密码。'
    return
  }
  passwordBusy.value = true
  try {
    await props.updatePassword({ currentPassword: current, newPassword: next })
    passwordForm.value = { current: '', next: '', confirm: '' }
    passwordMessage.value = '密码已更新，其他设备已退出。'
    deviceConfirmation.value = null
    await loadDevices()
  } catch (error) {
    saveError(error, passwordError)
  } finally {
    passwordBusy.value = false
  }
}

async function loadDevices() {
  if (devicesBusy.value) return
  devicesBusy.value = true
  devicesError.value = ''
  try {
    devices.value = (await call('/auth/devices')).devices
  } catch (error) {
    saveError(error, devicesError)
  } finally {
    devicesBusy.value = false
  }
}

async function revokeDevices() {
  if (!deviceConfirmation.value || devicesBusy.value || passwordBusy.value) return
  const target = deviceConfirmation.value
  devicesBusy.value = true
  devicesError.value = ''
  devicesMessage.value = ''
  try {
    if (target.id) await call(`/auth/devices/${encodeURIComponent(target.id)}`, { method: 'DELETE' })
    else await call('/auth/devices/revoke-others', { method: 'POST' })
    devices.value = devices.value.filter(device => device.current || (target.id && device.id !== target.id))
    deviceConfirmation.value = null
    devicesMessage.value = target.id ? '该设备已退出。' : '其他设备已退出。'
  } catch (error) {
    saveError(error, devicesError)
  } finally {
    devicesBusy.value = false
  }
}

function formatDate(value) {
  return value ? loginDate.format(new Date(value)) : '早期登录会话'
}

void loadDevices()
</script>

<template>
  <section class="reference-wrap settings-view" aria-labelledby="settings-heading">
    <header class="reference-page-heading settings-heading">
      <h1 id="settings-heading" ref="heading" tabindex="-1">系统设置</h1>
      <div class="settings-actions">
        <span v-if="settingsMessage" class="settings-success" role="status">{{ settingsMessage }}</span>
        <button type="submit" form="workspace-preferences" class="primary-btn" :disabled="!dirty || Boolean(saving)">{{ saving ? '正在保存…' : '保存设置' }}</button>
      </div>
    </header>
    <div class="settings-layout">
      <div class="settings-content settings-security">
        <h2 class="settings-section-title">账号安全</h2>
        <form class="settings-card password-form" @submit.prevent="changePassword">
          <h2>修改密码</h2>
          <p class="setting-copy">修改成功后将退出其他设备，保留当前登录。</p>
          <div class="settings-fields">
            <label class="field">当前密码<input v-model="passwordForm.current" type="password" autocomplete="current-password" :disabled="passwordBusy" required></label>
            <label class="field">新密码<input v-model="passwordForm.next" type="password" autocomplete="new-password" :disabled="passwordBusy" required></label>
            <label class="field">确认新密码<input v-model="passwordForm.confirm" type="password" autocomplete="new-password" :disabled="passwordBusy" required></label>
          </div>
          <p class="setting-copy">新密码至少 12 个字符，最多 72 个字节。</p>
          <div class="settings-actions">
            <button class="primary-btn" type="submit" :disabled="passwordBusy || devicesBusy">{{ passwordBusy ? '正在更新…' : '更新密码' }}</button>
            <span v-if="passwordMessage" class="settings-success" role="status">{{ passwordMessage }}</span>
          </div>
          <p v-if="passwordError" class="form-error" role="alert">{{ passwordError }}</p>
        </form>

        <section class="settings-card settings-heading-row">
          <div><h2>手机号</h2><p class="setting-copy">绑定或更换手机号</p></div>
          <button class="secondary-btn" type="button" disabled>未开放</button>
        </section>

        <section class="settings-card">
          <div class="settings-heading-row">
            <h2>登录设备</h2>
            <div class="settings-device-actions">
              <button class="secondary-btn" type="button" :disabled="devicesBusy || passwordBusy" @click="loadDevices">刷新列表</button>
              <button v-if="hasOtherDevices" class="secondary-btn" type="button" :disabled="devicesBusy || passwordBusy"
                @click="deviceConfirmation = { label: '所有其他设备' }; devicesMessage = ''; devicesError = ''">退出其他设备</button>
            </div>
          </div>
          <p v-if="!devices && !devicesError" class="setting-copy" role="status">正在读取登录设备…</p>
          <p v-else-if="devices?.length === 0" class="setting-copy">暂无登录设备记录。</p>
          <ul v-if="devices?.length" class="devices-list">
            <li v-for="device in devices" :key="device.id" class="settings-heading-row">
              <div><strong>{{ device.label }}</strong><p class="setting-copy">{{ formatDate(device.signedInAt) }}</p></div>
              <span v-if="device.current" class="settings-success">当前设备</span>
              <button v-else class="secondary-btn" type="button" :aria-label="`退出设备 ${device.label}`" :disabled="devicesBusy || passwordBusy"
                @click="deviceConfirmation = device; devicesMessage = ''; devicesError = ''">退出设备</button>
            </li>
          </ul>
          <div v-if="deviceConfirmation" class="settings-confirm">
            <p>确定退出{{ deviceConfirmation.id ? `设备「${deviceConfirmation.label}」` : '所有其他设备' }}？</p>
            <div class="settings-actions">
              <button type="button" class="secondary-btn" :disabled="devicesBusy" @click="deviceConfirmation = null">返回</button>
              <button type="button" class="primary-btn" :disabled="devicesBusy || passwordBusy" @click="revokeDevices">确认退出</button>
            </div>
          </div>
          <p v-if="devicesMessage" class="settings-success" role="status">{{ devicesMessage }}</p>
          <p v-if="devicesError" class="form-error" role="alert">{{ devicesError }} <button type="button" class="text-btn" @click="loadDevices">刷新设备列表</button></p>
        </section>
        <section class="settings-card settings-heading-row"><h2>二次验证</h2><span class="availability-label">未开放</span></section>
      </div>

      <form id="workspace-preferences" class="settings-content" @submit.prevent="saveSettings">
        <section class="settings-card">
          <h2>通用设置</h2>
          <div class="settings-fields format-fields">
            <p class="setting-copy">界面语言 · 简体中文</p>
            <p class="setting-copy">默认进入页面 · 首页</p>
            <p class="setting-copy">语言与默认页面自定义 · 未开放</p>
            <p class="setting-copy">工作台草稿自动保存 · 未开放</p>
          </div>
        </section>
        <section class="settings-card">
          <h2>生成默认值</h2>
          <div class="settings-mode" role="group" aria-label="默认生成模式">
            <button v-for="[id, label] in [['ECONOMY', '特价模式'], ['HIGH_SPEED', '高速模式']]" :key="id" type="button"
              :aria-pressed="mode === id" :disabled="modeBusy || !allowedModes?.includes(id)" @click="emit('mode', id)">{{ label }}</button>
          </div>
          <p v-if="allowedModes?.length && !allowedModes.includes('HIGH_SPEED')" class="setting-copy">高速模式仅对专业和旗舰账户开放。</p>
        </section>

        <section v-if="!settings" class="settings-card">
          <p v-if="props.settingsError" class="form-error" role="alert">{{ props.settingsError }} <button type="button" class="text-btn" @click="emit('retry-settings')">重试</button></p>
          <p v-else class="setting-copy" role="status">正在读取设置…</p>
        </section>
        <template v-else>
          <fieldset class="settings-card" :disabled="Boolean(saving)">
            <h2>默认规格</h2>
            <p class="setting-copy">图片和视频分别预填。模型不支持所选规格时，使用模型默认值。</p>
            <div v-for="format in formats" :key="format.label" class="settings-fields format-fields">
              <div class="field">
                <span>{{ format.label }}画面比例</span>
                <ComposerSelect v-model="draft[format.ratio]" variant="field" :label="`${format.label}画面比例`"
                  icon="ratio" :options="format.ratios" :disabled="Boolean(saving)" />
              </div>
              <div class="field">
                <span>{{ format.label }}分辨率</span>
                <ComposerSelect v-model="draft[format.quality]" variant="field" :label="`${format.label}分辨率`"
                  icon="hd" :options="format.qualities" :disabled="Boolean(saving)" />
              </div>
            </div>
            <label class="setting-toggle"><span><strong>自动保存生成结果</strong><small>关闭后，生成结果临时保留 24 小时。</small></span><input v-model="draft.autoSave" type="checkbox" role="switch"></label>
            <div class="settings-toggle-with-action">
              <label class="setting-toggle"><span><strong>生成完成音效</strong></span><input v-model="draft.completionSound" type="checkbox" role="switch"></label>
              <button type="button" class="secondary-btn" @click="emit('preview-sound')">试听</button>
            </div>
          </fieldset>
          <fieldset class="settings-card" :disabled="Boolean(saving)">
            <h2>通知设置</h2>
            <label class="setting-toggle"><span><strong>生成完成提醒</strong><small>任务完成或失败时在网页内提示。</small></span><input v-model="draft.completionNotification" type="checkbox" role="switch"></label>
            <label class="setting-toggle"><span><strong>排队进度提醒</strong><small>特价任务开始生成时在网页内提示。</small></span><input v-model="draft.queueNotification" type="checkbox" role="switch"></label>
            <label class="setting-toggle"><span><strong>活动公告推送</strong><small>浏览网站时提示新发布的活动公告。</small></span><input v-model="draft.activityAnnouncement" type="checkbox" role="switch"></label>
            <label class="setting-toggle disabled-toggle"><span><strong>营销短信</strong><small>暂未开放</small></span><input type="checkbox" role="switch" disabled></label>
          </fieldset>
          <fieldset class="settings-card" :disabled="Boolean(saving)">
            <div class="settings-heading-row"><h2>云端作品容量</h2><button type="button" class="secondary-btn" @click="emit('works')">管理作品</button></div>
            <template v-if="usage">
              <p class="settings-usage"><strong>{{ usage.used }} / {{ usage.limit }}</strong> 个作品</p>
              <progress :value="storageUse" :max="usage.limit" aria-label="云端作品容量使用进度"></progress>
              <p class="setting-copy">当前等级自动清理期限为 {{ usage.retentionDays }} 天。容量用满后，新结果仍可生成，临时保留 24 小时。</p>
            </template>
            <p v-else-if="usageError" class="form-error" role="alert">{{ usageError }} <button type="button" class="text-btn" @click="emit('retry-usage')">重试</button></p>
            <p v-else class="setting-copy" role="status">正在读取容量…</p>
            <label class="setting-toggle"><span><strong>自动清理过期作品</strong><small>关闭后可手动删除已保存作品。设置在新提交的生成任务中生效。</small></span><input v-model="draft.autoCleanup" type="checkbox" role="switch"></label>
          </fieldset>
        </template>
        <p v-if="saveErrorMessage" class="form-error" role="alert">{{ saveErrorMessage }}</p>
      </form>
    </div>
  </section>
</template>

<style scoped>
.settings-view { padding-bottom: 48px; }
.settings-layout { display: flex; flex-direction: column; gap: 20px; }
.settings-security { order: 1; }
.settings-section-title { font-size: 15px; margin: 0; }
.settings-content { display: grid; min-width: 0; gap: 12px; align-content: start; }
.settings-card { min-width: 0; padding: 17px; margin: 0; border: 1px solid var(--theme-line); border-radius: 12px; background: var(--theme-surface); }
.settings-card h2 { margin: 0 0 6px; font-size: 17px; }
.settings-card .setting-copy { margin: 4px 0 10px; font-size: 12px; }
.settings-heading-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.settings-heading-row h2, .settings-heading-row .setting-copy:last-child { margin-bottom: 0; }
.settings-heading-row button { flex: none; }
.settings-fields { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; margin-top: 12px; }
.settings-fields .field { min-width: 0; margin-bottom: 0; }
.format-fields { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.format-fields:last-of-type { margin-bottom: 12px; }
.settings-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; margin-top: 8px; }
.settings-success { color: var(--theme-accent); font-size: 12px; }
.settings-mode { display: inline-flex; flex-wrap: wrap; gap: 5px; margin-top: 5px; }
.settings-mode button { min-height: 34px; padding: 5px 12px; border-radius: 7px; border: 1px solid var(--theme-line); background: var(--theme-surface-raised); }
.settings-mode button[aria-pressed='true'] { background: var(--mode-active-background); color: var(--mode-active-color); }
.settings-mode button:disabled { opacity: .55; }
.setting-toggle { display: flex; align-items: center; justify-content: space-between; gap: 10px; min-height: 50px; padding: 9px 0; border-bottom: 1px solid var(--theme-line); }
.setting-toggle span { display: grid; gap: 4px; }
.setting-toggle small { color: var(--hint); font-size: 12px; }
.setting-toggle input { flex: none; width: 18px; height: 18px; margin: 0; accent-color: var(--theme-accent); }
.disabled-toggle { opacity: .65; }
.settings-toggle-with-action { display: flex; gap: 12px; align-items: center; border-bottom: 1px solid var(--theme-line); }
.settings-toggle-with-action .setting-toggle { flex: 1; border-bottom: 0; }
.settings-save { margin-top: 14px; }
.settings-usage { color: var(--hint); margin: 10px 0 4px; }
.settings-usage strong { font-size: 20px; color: var(--ink); }
.settings-card progress { width: min(100%, 440px); display: block; margin-bottom: 9px; height: 9px; accent-color: var(--theme-accent); }
.devices-list { margin: 5px 0 0; padding: 0; list-style: none; }
.devices-list li { border-bottom: 1px solid var(--theme-line); padding-block: 10px; }
.settings-device-actions { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 6px; }
.settings-confirm { margin-top: 12px; padding: 10px; border-radius: 8px; background: var(--theme-surface-raised); }
.settings-confirm p { margin: 0; }
@media (max-width: 740px) {
  .settings-layout { gap: 12px; }
  .settings-fields:not(.format-fields) { grid-template-columns: minmax(0, 1fr); }
  .settings-card { padding: 13px; }
}
</style>
