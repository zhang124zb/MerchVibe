<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, useId, watch } from 'vue'
import Icon from './Icon.vue'
import { imageRatios, qualityLabel, ratioAdaptationNotice, ratioLabel, videoRatios } from './media-specs'

const props = defineProps({
  field: { type: String, default: '' },
  mediaType: { type: String, default: 'IMAGE' },
  ratios: { type: Array, required: true },
  nativeRatios: Array,
  firstFrame: Boolean,
  qualities: { type: Array, required: true },
  durations: { type: Array, default: () => [] },
  variant: { type: String, default: 'composer' },
  disabled: Boolean,
})

const ratio = defineModel('ratio', { type: [String, null], required: true })
const quality = defineModel('quality', { type: [String, null], required: true })
const duration = defineModel('duration', { type: [Number, null], default: null })
const activeField = defineModel('activeField', { type: String, default: '' })
const id = useId()
const fieldKey = computed(() => props.field || id)
const panelId = id + '-specs'
const root = ref(null)
const trigger = ref(null)
const popup = ref(null)
const placement = shallowRef(null)
const ratioOptions = computed(() => (props.mediaType === 'VIDEO' ? videoRatios : imageRatios)
  .filter(value => props.ratios.includes(value)))
const adaptationNotice = computed(() => ratioAdaptationNotice(props.nativeRatios, ratio.value, props.firstFrame))
const disabled = computed(() => props.disabled || !ratioOptions.value.length || !props.qualities.length)
const open = computed(() => activeField.value === fieldKey.value && !disabled.value)
const summary = computed(() => [
  ratioOptions.value.includes(ratio.value) ? ratioLabel(ratio.value) : null,
  props.qualities.includes(quality.value) ? qualityLabel(quality.value) : null,
  props.durations.includes(duration.value) ? duration.value + ' 秒' : null,
].filter(Boolean).join(' · '))
const groups = computed(() => [
  { key: 'ratio', label: '画面比例', values: ratioOptions.value, selected: ratio.value, format: ratioLabel },
  { key: 'quality', label: '清晰度', values: props.qualities, selected: quality.value, format: qualityLabel },
  { key: 'duration', label: '视频时长', values: props.durations, selected: duration.value, format: value => value + ' 秒' },
].filter(group => group.values.length))

function select(key, value) {
  if (key === 'ratio') ratio.value = value
  if (key === 'quality') quality.value = value
  if (key === 'duration') duration.value = value
}

function close(restoreFocus = false) {
  if (activeField.value !== fieldKey.value) return
  activeField.value = ''
  if (restoreFocus) trigger.value?.focus({ preventScroll: true })
}

function onKeydown(event) {
  if (open.value && event.key === 'Escape') {
    event.preventDefault()
    event.stopPropagation()
    close(true)
  }
}

function onFocusout(event) {
  if (event.relatedTarget && !root.value?.contains(event.relatedTarget)) close()
}

function onPointerdown(event) {
  if (!root.value?.contains(event.target)) close()
}

function positionPopup() {
  if (!trigger.value || !popup.value || !open.value) return
  const { left, bottom, top, width } = trigger.value.getBoundingClientRect()
  const { clientWidth, clientHeight } = document.documentElement
  if (!width || bottom <= 0 || top >= clientHeight) {
    close()
    return
  }
  const edge = 10
  const gap = 6
  const popupWidth = popup.value.offsetWidth
  const below = clientHeight - bottom - gap - edge
  const above = top - gap - edge
  const useAbove = below < popup.value.scrollHeight && above > below
  placement.value = {
    left: Math.min(Math.max(edge, left), clientWidth - edge - popupWidth) + 'px',
    maxHeight: Math.max(0, useAbove ? above : below) + 'px',
    ...(useAbove ? { bottom: clientHeight - top + gap + 'px' } : { top: bottom + gap + 'px' }),
  }
}

function onScroll(event) {
  if (event.target !== popup.value) positionPopup()
}

function ratioShape(value) {
  if (value === 'adaptive') return null
  const [width, height] = value.split(':').map(Number)
  const largest = Math.max(width, height)
  return { width: 22 * width / largest + 'px', height: 22 * height / largest + 'px' }
}

watch(open, async (visible, _, onCleanup) => {
  if (!visible) {
    popup.value?.hidePopover?.()
    placement.value = null
    if (disabled.value) close()
    return
  }
  popup.value?.showPopover?.()
  positionPopup()
  document.addEventListener('pointerdown', onPointerdown, true)
  window.addEventListener('resize', positionPopup)
  window.addEventListener('scroll', onScroll, true)
  onCleanup(() => {
    document.removeEventListener('pointerdown', onPointerdown, true)
    window.removeEventListener('resize', positionPopup)
    window.removeEventListener('scroll', onScroll, true)
  })
  await nextTick()
  if (open.value) (popup.value?.querySelector('input:checked') || popup.value?.querySelector('input'))?.focus({ preventScroll: true })
}, { flush: 'post' })

watch([groups, adaptationNotice], positionPopup, { flush: 'post' })
onBeforeUnmount(() => close())
</script>

<template>
  <div ref="root" class="output-spec" :class="{ 'output-spec-field': variant === 'field' }"
    @keydown="onKeydown" @focusout="onFocusout">
    <button ref="trigger" type="button" class="output-spec-trigger" :aria-label="summary ? '输出规格 ' + summary : '输出规格'"
      :aria-expanded="open" :aria-controls="panelId" :disabled="disabled"
      @click="open ? close(true) : activeField = fieldKey">
      <Icon name="ratio" class="output-spec-icon" />
      <span>{{ summary || '输出规格' }}</span>
      <Icon name="down" class="output-spec-caret" />
    </button>
    <div v-show="open" :id="panelId" ref="popup" class="output-spec-panel" popover="manual"
      :style="placement" :class="{ 'output-spec-positioning': !placement }">
      <fieldset v-for="group in groups" :key="group.key" class="output-spec-group">
        <legend>{{ group.label }}</legend>
        <div class="output-spec-choices" :class="{ 'output-spec-ratios': group.key === 'ratio' }">
          <label v-for="option in group.values" :key="option" class="output-spec-choice">
            <input type="radio" :name="id + '-' + group.key" :checked="option === group.selected"
              @change="select(group.key, option)" />
            <span>
              <i v-if="group.key === 'ratio'" class="output-spec-shape"
                :class="{ 'output-spec-shape-adaptive': option === 'adaptive' }" :style="ratioShape(option)" aria-hidden="true"></i>
              {{ group.format(option) }}
            </span>
          </label>
        </div>
      </fieldset>
      <p v-if="adaptationNotice" class="output-spec-note" role="status">{{ adaptationNotice }}</p>
    </div>
  </div>
</template>

<style scoped>
.output-spec { min-width: 0; color: var(--ink, #eaf2fa); }
.output-spec-trigger {
  display: flex; align-items: center; gap: 8px; min-width: 0; max-width: 100%;
  min-height: 34px; padding: 0 10px; border: 1px solid var(--theme-line, #344659);
  border-radius: 9px; color: inherit; background: var(--theme-surface-raised, #182432);
  font-size: clamp(12px, .72vw, 15px); text-align: left; white-space: nowrap;
}
.output-spec-trigger span { overflow: hidden; text-overflow: ellipsis; }
.output-spec-trigger:hover:not(:disabled), .output-spec-trigger[aria-expanded='true'] {
  border-color: var(--theme-accent, #7debf1); background: var(--theme-tint, #153338);
}
.output-spec-trigger:focus-visible, .output-spec-choice input:focus-visible + span {
  outline: 2px solid var(--theme-accent, #7debf1); outline-offset: 2px;
}
.output-spec-trigger:disabled { opacity: .6; }
.output-spec-field .output-spec-trigger { width: 100%; min-height: 38px; font-size: inherit; }
.output-spec-icon, .output-spec-caret { width: 15px; height: 15px; flex: none; color: var(--hint, #afc6d8); }
.output-spec-caret { width: 13px; height: 13px; margin-left: auto; }
.output-spec-trigger[aria-expanded='true'] .output-spec-caret { transform: rotate(180deg); }
.output-spec-panel {
  position: fixed; inset: auto; z-index: 32; box-sizing: border-box; margin: 0;
  width: min(430px, calc(100vw - 20px)); overflow: auto; overscroll-behavior: contain; padding: 14px;
  border: 1px solid var(--theme-line, #344659); border-radius: 14px;
  color: inherit; background: var(--theme-surface-raised, #182432);
  box-shadow: 0 12px 28px #0006;
}
.output-spec-positioning { visibility: hidden; }
.output-spec-group { min-width: 0; margin: 0; padding: 0; border: 0; }
.output-spec-group + .output-spec-group { margin-top: 13px; }
.output-spec-group legend { margin-bottom: 6px; padding: 0; font-size: 12px; color: var(--hint, #afc6d8); }
.output-spec-note { margin: 10px 0 0; color: var(--hint, #afc6d8); font-size: 12px; line-height: 1.5; }
.output-spec-choices { display: grid; grid-template-columns: repeat(auto-fit, minmax(48px, 1fr)); gap: 6px; }
.output-spec-ratios { grid-template-columns: repeat(auto-fit, minmax(55px, 1fr)); }
.output-spec-choice { position: relative; min-width: 0; }
.output-spec-choice input { position: absolute; width: 1px; height: 1px; opacity: 0; }
.output-spec-choice span {
  display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 4px;
  min-height: 34px; padding: 4px; border: 1px solid var(--theme-line, #344659); border-radius: 8px;
  font-size: 13px; white-space: nowrap; cursor: pointer;
}
.output-spec-ratios .output-spec-choice span { min-height: 55px; }
.output-spec-choice input:checked + span, .output-spec-choice:hover span {
  border-color: var(--theme-accent, #7debf1); background: var(--theme-tint, #153338);
}
.output-spec-shape { box-sizing: border-box; border: 1.5px solid currentColor; border-radius: 3px; }
.output-spec-shape-adaptive { display: grid; place-items: center; width: 22px; height: 22px; border-style: dashed; }
.output-spec-shape-adaptive::after { content: ''; width: 7px; height: 7px; border: 1.5px solid currentColor; border-radius: 1px; }
</style>
