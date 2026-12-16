<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId } from 'vue'
import Icon from './Icon.vue'
import { qualityLabel, ratioAdaptationNotice, ratioLabel } from './media-specs'

const props = defineProps({
  type: { type: String, required: true },
  ratios: { type: Array, required: true },
  qualities: { type: Array, required: true },
  durations: { type: Array, default: () => [] },
  nativeRatios: { type: Array, default: undefined },
  firstFrame: Boolean,
  disabled: Boolean,
})
const ratio = defineModel('ratio', { type: String, required: true })
const quality = defineModel('quality', { type: String, required: true })
const duration = defineModel('duration', { type: Number, required: true })
const root = ref(null)
const trigger = ref(null)
const settings = ref(null)
const expanded = ref(false)
const panelId = useId()
const isVideo = computed(() => props.type === 'VIDEO')
const notice = computed(() => ratioAdaptationNotice(props.nativeRatios, ratio.value, props.firstFrame))
const summary = computed(() => {
  if (!props.ratios.length || !props.qualities.length) return '选择模型后显示'
  const options = [ratioLabel(ratio.value), qualityLabel(quality.value)]
  if (isVideo.value && props.durations.includes(duration.value)) options.unshift(duration.value + ' 秒')
  options.push(isVideo.value ? '1 条' : '1 张')
  return options.join(' · ')
})

function closePanel(restoreFocus = false) {
  expanded.value = false
  if (restoreFocus) trigger.value?.focus()
}

async function togglePanel() {
  if (expanded.value) return closePanel()
  expanded.value = true
  await nextTick()
  if (!expanded.value || !settings.value) return
  const { top, bottom } = settings.value.getBoundingClientRect()
  const headerBottom = root.value.closest('.main')?.querySelector('.workspace-header')?.getBoundingClientRect().bottom || 0
  if (top < headerBottom || bottom > window.innerHeight) {
    window.scrollBy({ top: top - headerBottom - 12, behavior: 'instant' })
  }
  settings.value.focus({ preventScroll: true })
}

function closeOnOutside(event) {
  if (!expanded.value) return
  if (root.value?.contains(event.target) || settings.value?.contains(event.target)) return
  closePanel()
}

function closeOnEscape(event) {
  if (!expanded.value || event.key !== 'Escape' || event.defaultPrevented || document.querySelector('dialog[open]')) return
  event.preventDefault()
  closePanel(true)
}

onMounted(() => {
  document.addEventListener('click', closeOnOutside)
  document.addEventListener('keydown', closeOnEscape)
})
onBeforeUnmount(() => {
  document.removeEventListener('click', closeOnOutside)
  document.removeEventListener('keydown', closeOnEscape)
})
</script>

<template>
  <div ref="root" class="standalone-specs">
    <button ref="trigger" type="button" class="standalone-specs-trigger" :aria-expanded="expanded"
      :aria-controls="panelId" @click="togglePanel">
      <strong>参数设置</strong>
      <span>{{ summary }}</span>
      <Icon name="down" />
    </button>
    <Teleport defer to="#standalone-specs-target">
      <div v-show="expanded" ref="settings" :id="panelId" class="standalone-specs-popover" tabindex="-1"
        role="group" :aria-labelledby="panelId + '-title'">
        <header class="standalone-specs-popover-heading">
          <h3 :id="panelId + '-title'">参数设置</h3>
          <button type="button" class="icon-btn" aria-label="关闭参数设置" @click="closePanel(true)"><Icon name="close" /></button>
        </header>
        <div class="standalone-specs-fields">
          <fieldset v-if="isVideo && durations.length" :disabled="disabled">
            <legend>时长</legend>
            <div class="standalone-options">
              <button v-for="value in durations" :key="value" type="button" :aria-pressed="duration === value"
                @click="duration = value">{{ value }} 秒</button>
            </div>
          </fieldset>
          <fieldset v-if="qualities.length" :disabled="disabled">
            <legend>分辨率</legend>
            <div class="standalone-options">
              <button v-for="value in qualities" :key="value" type="button" :aria-pressed="quality === value"
                @click="quality = value">{{ qualityLabel(value) }}</button>
            </div>
          </fieldset>
          <fieldset v-if="ratios.length" :disabled="disabled">
            <legend>画面尺寸</legend>
            <div class="standalone-options">
              <button v-for="value in ratios" :key="value" type="button" :aria-pressed="ratio === value"
                @click="ratio = value">{{ ratioLabel(value) }}</button>
            </div>
            <small v-if="notice" class="standalone-muted">{{ notice }}</small>
          </fieldset>
          <div class="standalone-static-field">
            <span>生成数量</span>
            <span>{{ isVideo ? '1 条' : '1 张' }} <small class="standalone-muted">批量生成 · 未开放</small></span>
          </div>
          <div v-if="!isVideo" class="standalone-static-field">
            <span>资产库参考</span>
            <span class="standalone-muted">未开放</span>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
