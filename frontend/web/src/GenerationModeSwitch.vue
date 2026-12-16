<script setup>
import { onMounted, onUnmounted, ref } from 'vue'
import Icon from './Icon.vue'

const props = defineProps({
  mode: { type: String, required: true },
  allowed: { type: Array, required: true },
  available: { type: Array, required: true },
  busy: Boolean,
})
const emit = defineEmits(['select', 'upgrade'])
const root = ref(null)
const infoButton = ref(null)
const details = ref(false)
const modes = [
  { key: 'ECONOMY', label: '特价模式', icon: 'stack', description: '登录后仅显示账户获准使用的模型。繁忙时按会员等级优先派发。' },
  { key: 'HIGH_SPEED', label: '高速模式', icon: 'spark', description: '专业及旗舰会员可用。开放符合会员权限的专业或旗舰模型，根据对应通道的可用额度派发，繁忙时会等待。' },
]

function choose(mode) {
  details.value = false
  if (props.available.includes(mode)) emit('select', mode)
}

function onOutside(event) {
  if (details.value && !root.value?.contains(event.target)) details.value = false
}

function closeDetails() {
  if (!details.value) return
  details.value = false
  infoButton.value?.focus()
}

onMounted(() => document.addEventListener('pointerdown', onOutside))
onUnmounted(() => document.removeEventListener('pointerdown', onOutside))
</script>

<template>
  <div ref="root" class="generation-modes" @keydown.esc="closeDetails">
    <div class="mode-track" role="group" aria-label="生成模式">
      <button v-for="item in modes" :key="item.key" type="button" class="mode-option"
        :aria-pressed="mode === item.key" :aria-disabled="!available.includes(item.key) || undefined"
        :aria-describedby="details ? 'generation-mode-description-' + item.key : undefined"
        :disabled="busy" @click="choose(item.key)">
        <Icon :name="item.icon" /><span>{{ item.label }}</span>
      </button>
    </div>
    <button ref="infoButton" type="button" class="mode-info" aria-label="查看模式区别"
      aria-controls="generation-mode-details" :aria-expanded="details" @click="details = !details">?</button>
    <section v-if="details" id="generation-mode-details" class="mode-details" aria-labelledby="generation-mode-title">
      <h2 id="generation-mode-title">生成模式区别</h2>
      <dl>
        <div v-for="item in modes" :key="item.key" class="mode-detail-item">
          <dt><Icon :name="item.icon" />{{ item.label }}</dt>
          <dd :id="'generation-mode-description-' + item.key">{{ item.description }}</dd>
        </div>
      </dl>
      <footer>
        <p>本次费用以生成前的报价为准。</p>
        <button v-if="!allowed.includes('HIGH_SPEED')" class="text-btn" type="button"
          @click="details = false; emit('upgrade')">查看会员方案</button>
      </footer>
    </section>
  </div>
</template>

<style scoped>
.generation-modes { display: flex; position: relative; align-items: center; gap: 7px; }
.mode-track { display: inline-flex; gap: 2px; padding: 4px; }
.mode-option, .mode-info {
  border: 1px solid transparent; color: #c4cedb; background: transparent; white-space: nowrap;
  min-height: 32px; display: inline-flex; align-items: center; justify-content: center; gap: 5px;
  padding: 0 10px; border-radius: 7px; font-size: 12px; font-weight: 600;
}
.mode-option .icon { width: 14px; height: 14px; }
.mode-option:not([aria-pressed='true']):hover:not([aria-disabled='true'], :disabled),
.mode-info:hover { color: var(--ink); background: var(--theme-surface-raised); border-color: var(--theme-line); }
.mode-option[aria-pressed='true'] {
  color: var(--mode-active-color);
  background: var(--mode-active-background);
  border-color: color-mix(in srgb, var(--theme-accent) 58%, transparent);
  box-shadow: var(--mode-active-shadow);
}
.mode-option[aria-disabled='true']:not([aria-pressed='true']) { color: #919dad; cursor: default; }
.mode-option:disabled { opacity: .65; }
.mode-info {
  width: 30px; min-height: 30px; background: var(--theme-surface);
  border-color: var(--theme-line); border-radius: 50%; font-size: 14px;
}
.mode-info[aria-expanded='true'] {
  color: var(--theme-accent); background: var(--theme-tint);
  border-color: color-mix(in srgb, var(--theme-accent) 58%, transparent);
}
.mode-details {
  position: absolute; inset: calc(100% + 9px) auto auto 0; z-index: 1; width: min(360px,calc(100vw - 24px));
  padding: 15px; border: 1px solid color-mix(in srgb, var(--theme-accent) 35%, var(--theme-surface));
  border-radius: 13px; background: var(--theme-surface); box-shadow: 0 14px 32px #030510b3;
}
.mode-details h2 { margin: 0 0 9px; font-size: 14px; }
.mode-details dl { display: grid; gap: 8px; margin: 0; }
.mode-detail-item {
  padding: 8px 10px; border: 1px solid var(--theme-line); border-radius: 8px; background: var(--theme-surface-raised);
}
.mode-detail-item dt { display: flex; align-items: center; gap: 6px; font-weight: 650; }
.mode-detail-item dt .icon { width: 13px; height: 13px; color: var(--theme-accent); }
.mode-details .text-btn { color: var(--theme-accent); }
.mode-detail-item dd, .mode-details footer { margin: 4px 0 0; color: #b5c6d5; font-size: 12px; line-height: 1.55; }
.mode-details footer p { margin: 9px 0 4px; }
</style>
