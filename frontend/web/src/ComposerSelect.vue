<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, useId, watch } from 'vue'
import Icon from './Icon.vue'

defineOptions({ inheritAttrs: false })

const props = defineProps({
  field: { type: String, default: '' },
  label: { type: String, required: true },
  options: { type: Array, required: true },
  icon: { type: String, default: '' },
  placeholder: { type: String, default: '请选择' },
  variant: { type: String, default: 'composer' },
  disabled: Boolean,
})
const emit = defineEmits(['change'])
const value = defineModel({ type: [String, Number, null], required: true })
const activeField = defineModel('activeField', { type: String, default: '' })
const id = useId()
const listId = `${id}-list`
const valueId = `${id}-value`
const optionId = index => `${id}-option-${index}`
const trigger = ref(null)
const popup = ref(null)
const portalTarget = shallowRef('body')
const portalIsDialog = computed(() => portalTarget.value?.tagName === 'DIALOG')
const activeIndex = ref(-1)
const placement = shallowRef(null)
const fieldKey = computed(() => props.field || id)
const selectedIndex = computed(() => props.options.findIndex(option => option.value === value.value))
const selected = computed(() => props.options[selectedIndex.value])
const disabled = computed(() => props.disabled || props.options.every(option => option.disabled))
const open = computed(() => activeField.value === fieldKey.value && !disabled.value)

function close() {
  if (activeField.value === fieldKey.value) activeField.value = ''
}

function availableIndex(start, step) {
  for (let index = start; index >= 0 && index < props.options.length; index += step) {
    if (!props.options[index].disabled) return index
  }
  return -1
}

function initialIndex(step = 1) {
  if (selectedIndex.value >= 0 && !selected.value.disabled) return selectedIndex.value
  return availableIndex(step > 0 ? 0 : props.options.length - 1, step)
}

function show(step = 1) {
  if (disabled.value) return
  portalTarget.value = trigger.value.closest('dialog') || trigger.value.closest('.shell') || 'body'
  activeIndex.value = initialIndex(step)
  trigger.value.focus({ preventScroll: true })
  activeField.value = fieldKey.value
}

function choose(index) {
  const option = props.options[index]
  if (!option || option.disabled) return
  if (option.value !== value.value) {
    value.value = option.value
    emit('change', option.value)
  }
  close()
}

function moveActive(step) {
  const index = availableIndex(activeIndex.value + step, step)
  if (index >= 0) activeIndex.value = index
}

function onKeydown(event) {
  if (!open.value) {
    if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
      event.preventDefault()
      show(event.key === 'ArrowUp' ? -1 : 1)
    }
    return
  }

  switch (event.key) {
    case 'ArrowDown': moveActive(1); break
    case 'ArrowUp': moveActive(-1); break
    case 'Home': activeIndex.value = availableIndex(0, 1); break
    case 'End': activeIndex.value = availableIndex(props.options.length - 1, -1); break
    case 'Enter':
    case ' ': choose(activeIndex.value); break
    case 'Escape': close(); event.stopPropagation(); break
    case 'Tab': close(); return
    default: return
  }
  event.preventDefault()
}

function positionPopup() {
  if (!trigger.value || !popup.value) return
  const anchor = trigger.value.getBoundingClientRect()
  const viewportWidth = document.documentElement.clientWidth
  const viewportHeight = document.documentElement.clientHeight
  if (!anchor.width || !anchor.height || anchor.bottom <= 0 || anchor.top >= viewportHeight) {
    close()
    return
  }

  const edge = 10
  const gap = 6
  const width = Math.min(viewportWidth - 2 * edge, Math.max(180, anchor.width, popup.value.offsetWidth))
  const desiredHeight = Math.min(280, popup.value.scrollHeight + 2)
  const below = viewportHeight - anchor.bottom - gap - edge
  const above = anchor.top - gap - edge
  const showAbove = below < desiredHeight && above > below
  const maxHeight = Math.max(0, Math.min(280, showAbove ? above : below))
  placement.value = {
    left: `${Math.min(Math.max(edge, anchor.left), viewportWidth - edge - width)}px`,
    width: `${width}px`,
    maxHeight: `${maxHeight}px`,
    ...(showAbove ? { bottom: `${viewportHeight - anchor.top + gap}px` } : { top: `${anchor.bottom + gap}px` }),
  }
}

function outside(event) {
  if (!trigger.value?.contains(event.target) && !popup.value?.contains(event.target)) close()
}

function onScroll(event) {
  if (event.target !== popup.value) positionPopup()
}

async function revealActive() {
  await nextTick()
  const list = popup.value
  const option = document.getElementById(optionId(activeIndex.value))
  if (!list || !option) return
  const listBounds = list.getBoundingClientRect()
  const optionBounds = option.getBoundingClientRect()
  if (optionBounds.bottom > listBounds.bottom) list.scrollTop += optionBounds.bottom - listBounds.bottom + 6
  else if (optionBounds.top < listBounds.top) list.scrollTop -= listBounds.top - optionBounds.top + 6
}

watch(open, (visible, _, onCleanup) => {
  if (!visible) {
    placement.value = null
    if (disabled.value) close()
    return
  }
  // A popup inside a modal dialog must remain in the dialog tree to stay interactive.
  // Native popover places it above the dialog's scrolling content.
  if (portalIsDialog.value) popup.value?.showPopover?.()
  positionPopup()
  void revealActive()
  document.addEventListener('pointerdown', outside, true)
  window.addEventListener('resize', positionPopup)
  window.addEventListener('scroll', onScroll, true)
  const resize = new ResizeObserver(positionPopup)
  resize.observe(trigger.value)
  const intersection = new IntersectionObserver(([entry]) => {
    if (!entry.isIntersecting) close()
  })
  intersection.observe(trigger.value)
  onCleanup(() => {
    document.removeEventListener('pointerdown', outside, true)
    window.removeEventListener('resize', positionPopup)
    window.removeEventListener('scroll', onScroll, true)
    resize.disconnect()
    intersection.disconnect()
  })
}, { flush: 'post' })

watch(activeIndex, revealActive)
watch(() => props.options, () => {
  if (!open.value) return
  activeIndex.value = initialIndex()
  positionPopup()
}, { flush: 'post' })
onBeforeUnmount(close)
</script>

<template>
  <button v-bind="$attrs" ref="trigger" type="button" class="composer-select" role="combobox" :aria-label="label"
    :class="{ 'composer-select-field': variant === 'field' }"
    :aria-describedby="valueId" aria-haspopup="listbox" :aria-expanded="open"
    :aria-controls="open ? listId : undefined"
    :aria-activedescendant="open && activeIndex >= 0 ? optionId(activeIndex) : undefined"
    :disabled="disabled" @click="open ? close() : show()" @keydown="onKeydown" @blur="close">
    <Icon v-if="selected?.icon || icon" :name="selected?.icon || icon" class="composer-select-icon" />
    <span :id="valueId" class="composer-select-value">{{ selected?.label ?? placeholder }}</span>
    <span v-if="selected?.detail" class="composer-select-value-detail">{{ selected.detail }}</span>
    <Icon name="down" class="composer-select-caret" />
  </button>

  <Teleport :to="portalTarget">
    <div v-if="open" :id="listId" ref="popup" class="composer-select-list" role="listbox" :aria-label="label"
      :popover="portalIsDialog ? 'manual' : undefined" :style="placement"
      :class="{ 'is-positioning': !placement }" @mousedown.prevent>
      <template v-for="(option, index) in options" :key="option.value ?? listId">
        <div v-if="option.group && option.group !== options[index - 1]?.group" class="composer-select-group" aria-hidden="true">
          {{ option.group }}
        </div>
        <div :id="optionId(index)" class="composer-select-option" :class="{ 'is-active': index === activeIndex }"
          role="option" :aria-selected="index === selectedIndex" :aria-disabled="option.disabled || undefined"
          @pointerenter="!option.disabled && (activeIndex = index)" @click="choose(index)">
          <Icon v-if="option.icon" :name="option.icon" class="composer-select-icon" />
          <span class="composer-select-option-label">{{ option.label }}</span>
          <span v-if="option.detail" class="composer-select-option-detail">{{ option.detail }}</span>
          <Icon v-if="index === selectedIndex" name="check" class="composer-select-check" />
        </div>
      </template>
    </div>
  </Teleport>
</template>

<style scoped>
.composer-select {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  max-width: 100%;
  min-height: 34px;
  padding: 0 10px;
  border: 1px solid var(--theme-line, #344659);
  border-radius: 9px;
  color: var(--ink, #eaf2fa);
  background: var(--theme-surface-raised, #182432);
  font-size: clamp(12px, .72vw, 15px);
  text-align: left;
  white-space: nowrap;
  transition: background .15s, border-color .15s, box-shadow .15s;
}
.composer-select:hover:not(:disabled) { background: color-mix(in srgb, var(--theme-surface-raised, #182432) 94%, var(--theme-accent, #7debf1)); border-color: color-mix(in srgb, var(--theme-accent, #7debf1) 42%, transparent); }
.composer-select[aria-expanded='true'] { background: var(--theme-tint, #153338); border-color: var(--theme-accent, #7debf1); box-shadow: 0 0 0 2px color-mix(in srgb, var(--theme-accent, #7debf1) 20%, transparent); }
.composer-select:focus-visible { outline: 2px solid var(--theme-accent, #7debf1); outline-offset: 2px; }
.composer-select:disabled { opacity: .6; }
.composer-select-field { width: 100%; min-height: 38px; font-size: inherit; }
.composer-select.composer-model-select { max-width: clamp(154px, 17vw, 240px); }
.composer-select-value { overflow: hidden; text-overflow: ellipsis; }
.composer-select-value-detail, .composer-select-option-detail { flex: none; margin-inline-start: auto; color: var(--theme-accent, #7debf1); white-space: nowrap; font-size: 11px; }
.composer-select-value-detail + .composer-select-caret { margin-left: 0; }
.composer-select-icon, .composer-select-check { width: 15px; height: 15px; }
.composer-select-icon, .composer-select-caret { color: var(--hint, #afc6d8); }
.composer-select-caret { width: 13px; height: 13px; margin-left: auto; transition: transform .15s; }
.composer-select[aria-expanded='true'] .composer-select-caret { transform: rotate(180deg); color: var(--theme-accent, #7debf1); }

.composer-select-list {
  position: fixed;
  z-index: 30;
  inset: auto;
  margin: 0;
  width: max-content;
  max-width: min(350px, calc(100vw - 20px));
  min-width: min(180px, calc(100vw - 20px));
  max-height: 280px;
  padding: 6px;
  overflow: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  color: var(--ink, #eaf2fa);
  background: var(--theme-surface, #151c27);
  border: 1px solid color-mix(in srgb, var(--theme-accent, #7debf1) 25%, var(--theme-line, #344659));
  border-radius: 11px;
  box-shadow: 0 12px 30px #030510c4;
}
.composer-select-list:not(.is-positioning) { animation: reveal-dropdown .13s ease-out; }
.composer-select-list.is-positioning { visibility: hidden; inset: 0 auto auto 0; }
.composer-select-group {
  padding: 8px 9px 5px;
  border-top: 1px solid var(--theme-line, #344659);
  color: var(--hint, #afc6d8);
  font-size: 11px;
}
.composer-select-option {
  display: flex;
  align-items: center;
  gap: 9px;
  min-height: 40px;
  padding: 7px 9px;
  border-radius: 7px;
  font-size: clamp(13px, .74vw, 15px);
  cursor: pointer;
}
.composer-select-option-label { flex: 1; min-width: 0; overflow-wrap: anywhere; }
.composer-select-option[aria-selected='true'] { background: var(--theme-tint, #153338); }
.composer-select-option[aria-selected='true'] .composer-select-icon, .composer-select-check { color: var(--theme-accent, #7debf1); }
.composer-select-option.is-active { box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--theme-accent, #7debf1) 52%, transparent); }
.composer-select-option.is-active:not([aria-selected='true']) { background: var(--theme-surface-raised, #1c2430); }
.composer-select-option[aria-disabled='true'] { opacity: .5; cursor: default; }

@keyframes reveal-dropdown {
  from { opacity: .5; }
  to { opacity: 1; }
}

@media (prefers-reduced-motion: reduce) {
  .composer-select, .composer-select-caret { transition: none; }
  .composer-select-list:not(.is-positioning) { animation: none; }
}

@media (max-width: 630px) {
  .composer-select { min-height: 36px; padding-inline: 7px; }
  .composer-select-field { min-height: 40px; padding-inline: 10px; }
  .composer-select.composer-model-select { max-width: min(180px, 100%); }
  .composer-select-option { min-height: 44px; }
}
</style>
