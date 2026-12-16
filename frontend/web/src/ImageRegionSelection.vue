<script setup>
import { computed, ref, watch } from 'vue'

const props = defineProps({
  src: { type: String, required: true },
  disabled: Boolean,
})
const bounds = defineModel({ type: Object, default: null })
const dimensions = ref(null)
const failedImage = ref(false)
const zoom = ref(1)
const gesture = ref(null)
const corners = ['nw', 'ne', 'sw', 'se']
const limit = (value, end) => Math.min(Math.max(Math.round(value), 0), end)

const stageStyle = computed(() => {
  const image = dimensions.value
  if (!image) return {}
  const fit = Math.round(460 * image.width / image.height)
  return { width: 'min(' + zoom.value * 100 + '%, ' + Math.max(1, fit * zoom.value) + 'px)' }
})
const rectangleStyle = computed(() => {
  if (!bounds.value || !dimensions.value) return {}
  const { x, y, width, height } = bounds.value
  const image = dimensions.value
  return { left: x / image.width * 100 + '%', top: y / image.height * 100 + '%',
    width: width / image.width * 100 + '%', height: height / image.height * 100 + '%' }
})

watch(() => props.src, () => {
  dimensions.value = null
  failedImage.value = false
  gesture.value = null
  bounds.value = null
  zoom.value = 1
})

function measure(event) {
  const { naturalWidth: width, naturalHeight: height } = event.currentTarget
  dimensions.value = width && height ? { width, height } : null
}

function failImage() {
  failedImage.value = true
  dimensions.value = null
  bounds.value = null
}

function point(event) {
  const box = event.currentTarget.getBoundingClientRect()
  const image = dimensions.value
  return {
    x: limit((event.clientX - box.left) * image.width / box.width, image.width),
    y: limit((event.clientY - box.top) * image.height / box.height, image.height),
  }
}

function setBounds(x, y, width, height) {
  const image = dimensions.value
  bounds.value = { x, y, width, height, imageWidth: image.width, imageHeight: image.height }
}

function resizeFrom(a, b) {
  if (a.x === b.x || a.y === b.y) return
  setBounds(Math.min(a.x, b.x), Math.min(a.y, b.y), Math.abs(a.x - b.x), Math.abs(a.y - b.y))
}

function start(event) {
  if (props.disabled || !dimensions.value || event.button !== 0 || !event.isPrimary || gesture.value) return
  const handle = event.target.closest('[data-rect-handle]')?.dataset.rectHandle || 'draw'
  const from = point(event)
  const saved = bounds.value
  let anchor = from
  if (corners.includes(handle) && saved) {
    anchor = { x: handle.endsWith('w') ? saved.x + saved.width : saved.x,
      y: handle.startsWith('n') ? saved.y + saved.height : saved.y }
  }
  gesture.value = { pointerId: event.pointerId, handle, from, saved, anchor }
  event.currentTarget.setPointerCapture(event.pointerId)
  event.preventDefault()
}

function move(event) {
  const drag = gesture.value
  if (drag?.pointerId !== event.pointerId || !dimensions.value) return
  const cursor = point(event)
  if (drag.handle === 'move' && drag.saved) {
    const { x, y, width, height } = drag.saved
    setBounds(limit(x + cursor.x - drag.from.x, dimensions.value.width - width),
      limit(y + cursor.y - drag.from.y, dimensions.value.height - height), width, height)
  } else {
    resizeFrom(drag.anchor, cursor)
  }
}

function finish(event, canceled = false) {
  const drag = gesture.value
  if (drag?.pointerId !== event.pointerId) return
  if (canceled) bounds.value = drag.saved
  else move(event)
  gesture.value = null
}

function updateField(key, event) {
  const number = event.target.valueAsNumber
  if (!dimensions.value || !Number.isFinite(number)) return
  const { width: imageWidth, height: imageHeight } = dimensions.value
  const previous = bounds.value || { x: 0, y: 0, width: Math.ceil(imageWidth / 2), height: Math.ceil(imageHeight / 2) }
  const next = { ...previous, [key]: number }
  const x = limit(next.x, imageWidth - 1)
  const y = limit(next.y, imageHeight - 1)
  setBounds(x, y, Math.max(1, limit(next.width, imageWidth - x)), Math.max(1, limit(next.height, imageHeight - y)))
  event.target.value = bounds.value[key]
}
</script>

<template>
  <section class="region-selection" aria-label="图片选区">
    <div class="selection-tools">
      <span v-if="dimensions">{{ dimensions.width }} × {{ dimensions.height }} px</span>
      <div class="selection-zoom" role="group" aria-label="图片缩放">
        <button type="button" class="secondary-btn" aria-label="缩小原图" :disabled="zoom <= 1 || disabled" @click="zoom -= .5">−</button>
        <button type="button" class="secondary-btn" aria-label="重置原图缩放" :disabled="disabled" @click="zoom = 1">{{ zoom * 100 }}%</button>
        <button type="button" class="secondary-btn" aria-label="放大原图" :disabled="zoom >= 3 || disabled" @click="zoom += .5">+</button>
      </div>
    </div>
    <p v-if="!src || failedImage" class="selection-empty" role="status">原图已失效或暂时无法读取。</p>
    <div v-else class="selection-scroll" tabindex="0" aria-label="原图滚动区域">
      <div class="selection-stage" :class="{ editable: !disabled && dimensions }" :style="stageStyle"
        @pointerdown="start" @pointermove="move" @pointerup="finish($event)" @pointercancel="finish($event, true)"
        @lostpointercapture="finish($event, true)">
        <img :key="src" :src="src" alt="要修改的原图" draggable="false" @load="measure" @error="failImage">
        <div v-if="bounds" class="selection-rectangle" data-rect-handle="move" :style="rectangleStyle">
          <span v-for="corner in corners" :key="corner" class="selection-handle" :class="corner" :data-rect-handle="corner"></span>
        </div>
      </div>
    </div>
    <div v-if="dimensions" class="selection-fields">
      <label v-for="([key, caption]) in [['x', '横坐标'], ['y', '纵坐标'], ['width', '宽度'], ['height', '高度']]" :key="key">
        <span>{{ caption }}</span>
        <input type="number" :min="key === 'x' || key === 'y' ? 0 : 1" step="1"
          :value="bounds?.[key]" :disabled="disabled" @change="updateField(key, $event)">
      </label>
      <button type="button" class="text-btn" :disabled="!bounds || disabled" @click="bounds = null">清除选区</button>
    </div>
    <p v-if="dimensions" class="selection-hint">框选需要修改的区域，拖动选框或边角调整范围。修改结果将放回选区内。</p>
  </section>
</template>

<style scoped>
.region-selection { min-width: 0; display: grid; gap: 12px; }
.selection-tools, .selection-fields, .selection-zoom { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.selection-tools { justify-content: space-between; color: var(--hint); }
.selection-tools > span { font-variant-numeric: tabular-nums; }
.selection-zoom { margin-inline-start: auto; }
.selection-zoom .secondary-btn { min-height: 30px; min-width: 30px; padding: 4px 8px; }
.selection-scroll { min-height: 150px; max-height: min(62vh, 550px); overflow: auto; border-radius: 10px;
  border: 1px solid var(--theme-line); padding: 12px; background: var(--workspace-bg); }
.selection-stage { position: relative; margin-inline: auto; min-width: 1px; overflow: hidden; }
.selection-stage.editable { touch-action: none; cursor: crosshair; }
.selection-stage img { display: block; width: 100%; height: auto; image-orientation: from-image; user-select: none; pointer-events: none; }
.selection-rectangle { box-sizing: border-box; position: absolute; border: 2px solid var(--theme-accent);
  box-shadow: 0 0 0 200vmax #0008, inset 0 0 0 1px #0009; cursor: move; }
.selection-handle { position: absolute; width: 16px; height: 16px; border: 4px solid transparent; background: var(--theme-accent) padding-box; }
.selection-handle.nw { left: -7px; top: -7px; cursor: nwse-resize; }
.selection-handle.ne { right: -7px; top: -7px; cursor: nesw-resize; }
.selection-handle.sw { left: -7px; bottom: -7px; cursor: nesw-resize; }
.selection-handle.se { right: -7px; bottom: -7px; cursor: nwse-resize; }
.selection-fields label { flex: 1 1 65px; min-width: 0; color: var(--hint); }
.selection-fields label > span { display: block; margin-bottom: 4px; font-size: 12px; }
.selection-fields input { display: block; width: 100%; min-height: 32px; border: 1px solid var(--theme-line);
  border-radius: 7px; background: var(--workspace-bg); color: inherit; padding: 4px 7px; font: inherit; }
.selection-fields .text-btn { align-self: end; min-height: 32px; margin-inline-start: 4px; }
.selection-hint, .selection-empty { color: var(--hint); font-size: 12px; line-height: 1.55; margin: 0; }
.selection-empty { min-height: 150px; display: grid; place-items: center; background: var(--workspace-bg); border-radius: 10px; }
</style>
