<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import Icon from './Icon.vue'

const props = defineProps({
  src: { type: String, required: true },
  poster: String,
  readonly: Boolean,
  disabled: Boolean,
  durationMs: { type: Number, default: 0 },
  frameRate: { type: Number, default: 0 },
  minClipMs: { type: Number, default: 4000 },
  maxClipMs: { type: Number, default: 12000 },
})
const emit = defineEmits(['ready', 'unavailable'])
const interval = defineModel({ type: Object, required: true })
const player = ref(null)
const duration = ref(0)
const playhead = ref(0)
const unavailable = ref(false)
const playError = ref('')
const playing = ref(false)
const loopSelection = ref(false)
const speed = ref(1)
const speeds = [0.5, 1, 1.5, 2]
let stopAt = null
let frameRequest = 0
const time = ms => (ms / 1000).toFixed(2) + ' 秒'
const low = computed(() => duration.value ? 100 * interval.value.startMs / duration.value : 0)
const high = computed(() => duration.value ? 100 * interval.value.endMs / duration.value : 0)
const length = computed(() => interval.value.endMs - interval.value.startMs)
const frameMs = computed(() => props.frameRate > 0 ? 1000 / props.frameRate : 1)
const validRange = computed(() => interval.value.startMs >= 0 && interval.value.endMs <= duration.value
  && length.value >= props.minClipMs - 1 && length.value <= props.maxClipMs + 1)

function snap(ms) {
  const frame = frameMs.value
  return Math.min(duration.value, Math.max(0, Math.round(Math.round(ms / frame) * frame)))
}

function metadata() {
  if (!Number.isFinite(player.value?.duration) || player.value.duration <= 0) return
  const actual = Math.round(player.value.duration * 1000)
  if (props.durationMs > 0 && Math.abs(actual - props.durationMs) > 1000) return markUnavailable()
  duration.value = props.durationMs > 0 ? props.durationMs : actual
  player.value.playbackRate = speed.value
  if (!props.readonly) {
    const current = interval.value
    if (Number.isFinite(current?.startMs) && Number.isFinite(current?.endMs)
      && current.startMs >= 0 && current.endMs > current.startMs && current.endMs <= duration.value) {
      interval.value = { startMs: snap(current.startMs), endMs: snap(current.endMs) }
    } else {
      const targetMs = Math.min(duration.value, props.minClipMs)
      const initialEnd = props.frameRate > 0
        ? Math.min(duration.value, Math.round(Math.ceil((targetMs * props.frameRate) / 1000) * frameMs.value))
        : snap(targetMs)
      interval.value = { startMs: 0, endMs: initialEnd }
    }
  }
  emit('ready', { durationMs: duration.value, frameRate: props.frameRate })
}

function seek(ms) {
  if (!player.value || !duration.value) return
  const next = Math.min(duration.value, Math.max(0, ms))
  player.value.currentTime = next / 1000
  playhead.value = next
}

function moveHandle(field, event) {
  if (props.disabled) return
  const current = interval.value
  const value = Number(event.target.value)
  if (!Number.isFinite(value)) return
  const next = snap(field === 'startMs' ? Math.min(value, current.endMs - frameMs.value)
    : Math.max(value, current.startMs + frameMs.value))
  event.target.value = next
  interval.value = { ...current, [field]: next }
  stopAt = null
  player.value?.pause()
  seek(next)
}

function tick() {
  if (!player.value) return
  playhead.value = Math.floor(player.value.currentTime * 1000)
  if (stopAt !== null && playhead.value >= stopAt) {
    if (loopSelection.value && !props.readonly && validRange.value) seek(interval.value.startMs)
    else {
      player.value.pause()
      seek(stopAt)
      stopAt = null
    }
  }
}

function monitorPlayback() {
  cancelAnimationFrame(frameRequest)
  tick()
  if (playing.value) frameRequest = requestAnimationFrame(monitorPlayback)
}

function onPlay() {
  playing.value = true
  if (loopSelection.value && !props.readonly) {
    stopAt = interval.value.endMs
    if (playhead.value < interval.value.startMs || playhead.value >= interval.value.endMs) seek(interval.value.startMs)
  }
  monitorPlayback()
}

function onPause() {
  playing.value = false
  cancelAnimationFrame(frameRequest)
}

function onEnded() {
  if (loopSelection.value && !props.readonly && validRange.value) void playRange(interval.value.startMs, interval.value.endMs)
  else onPause()
}

async function playRange(start, end) {
  if (!player.value || !duration.value || props.disabled) return
  playError.value = ''
  stopAt = Math.min(duration.value, end)
  seek(start)
  try { await player.value.play() } catch (problem) {
    stopAt = null
    if (problem.name !== 'AbortError') playError.value = '暂时无法播放，请重试。'
  }
}

function scrub(event) {
  stopAt = null
  seek(Number(event.target.value))
}

function numericBoundary(field, event) {
  const seconds = event.target.valueAsNumber
  if (!Number.isFinite(seconds)) return
  moveHandle(field, { target: { value: seconds * 1000 } })
  event.target.value = (interval.value[field] / 1000).toFixed(3)
}

function changeSpeed(event) {
  speed.value = Number(event.target.value)
  if (player.value) player.value.playbackRate = speed.value
}

function markUnavailable() {
  unavailable.value = true
  onPause()
  emit('unavailable')
}

watch(() => props.src, () => {
  stopAt = null
  duration.value = 0
  playhead.value = 0
  unavailable.value = false
  playError.value = ''
  speed.value = 1
  loopSelection.value = false
  onPause()
})

watch(() => props.disabled, disabled => {
  if (disabled) player.value?.pause()
})

watch(loopSelection, loop => {
  stopAt = loop && !props.readonly && playing.value ? interval.value.endMs : null
})

onBeforeUnmount(() => {
  cancelAnimationFrame(frameRequest)
  player.value?.pause()
})
</script>

<template>
  <section class="segment-timeline" aria-label="视频时间轴">
    <video :key="src" ref="player" :src="src" :poster="poster" controls playsinline preload="metadata"
      @loadedmetadata="metadata" @timeupdate="tick" @play="onPlay" @pause="onPause" @ended="onEnded" @error="markUnavailable" />
    <p v-if="unavailable" class="form-error" role="alert">视频无法播放，作品可能已删除或过期。</p>
    <template v-else-if="duration > 0">
      <div class="segment-labels">
        <span>开始 <strong>{{ time(interval.startMs) }}</strong></span>
        <span>选中 <strong>{{ time(length) }}</strong></span>
        <span>结束 <strong>{{ time(interval.endMs) }}</strong></span>
      </div>
      <div class="segment-selection" :style="{ '--range-start': low + '%', '--range-end': high + '%' }">
        <div class="segment-track" aria-hidden="true"></div>
        <template v-if="!readonly">
          <input class="boundary start" type="range" min="0" :max="duration" :step="Math.max(1, Math.round(frameMs))" :value="interval.startMs"
            :disabled="disabled" aria-label="修改开始" :aria-valuetext="time(interval.startMs)" @input="moveHandle('startMs', $event)">
          <input class="boundary end" type="range" min="0" :max="duration" :step="Math.max(1, Math.round(frameMs))" :value="interval.endMs"
            :disabled="disabled" aria-label="修改结束" :aria-valuetext="time(interval.endMs)" @input="moveHandle('endMs', $event)">
        </template>
      </div>
      <div v-if="!readonly" class="segment-numeric">
        <label>开始时间（秒）<input type="number" min="0" :max="duration / 1000" :step="Number((frameMs / 1000).toFixed(6))"
          :value="(interval.startMs / 1000).toFixed(3)" :disabled="disabled" @change="numericBoundary('startMs', $event)"></label>
        <label>结束时间（秒）<input type="number" min="0" :max="duration / 1000" :step="Number((frameMs / 1000).toFixed(6))"
          :value="(interval.endMs / 1000).toFixed(3)" :disabled="disabled" @change="numericBoundary('endMs', $event)"></label>
      </div>
      <p v-if="!readonly && !validRange" class="form-error" role="alert">{{ length > maxClipMs + 1 ? `视频间隔最大为${Math.round(Math.min(maxClipMs, duration) / 1000)}s` : `视频间隔最小为${minClipMs / 1000}s` }}</p>
      <label class="playhead">
        <span>播放位置 {{ time(playhead) }}</span>
        <input type="range" min="0" :max="duration" step="1" :value="playhead" aria-label="播放位置" @input="scrub">
      </label>
      <div class="playback-actions">
        <button v-if="!readonly" type="button" class="secondary-btn" :disabled="disabled || !validRange" @click="playRange(interval.startMs, interval.endMs)">
          <Icon name="play" /> 播放选中片段
        </button>
        <template v-else>
          <button type="button" class="secondary-btn" @click="playRange(interval.startMs - 1300, interval.startMs + 1300)">预览起点衔接</button>
          <button type="button" class="secondary-btn" @click="playRange(interval.endMs - 1300, interval.endMs + 1300)">预览终点衔接</button>
        </template>
        <label v-if="!readonly" class="segment-loop"><input v-model="loopSelection" type="checkbox" :disabled="disabled">循环选中片段</label>
        <label class="segment-speed">倍速<select :value="speed" :disabled="disabled" aria-label="片段播放倍速" @change="changeSpeed">
          <option v-for="rate in speeds" :key="rate" :value="rate">{{ rate }}×</option>
        </select></label>
      </div>
      <p v-if="playError" role="status" class="panel-note">{{ playError }}</p>
    </template>
    <p v-else role="status" class="panel-note">正在读取视频时长…</p>
  </section>
</template>

<style scoped>
.segment-timeline { display:grid; gap:10px; }
video { display:block; width:100%; max-height:320px; aspect-ratio:16 / 9; background:#080b13; border-radius:10px; }
.segment-labels { display:flex; justify-content:space-between; gap:6px; font-size:12px; color:var(--hint); }
.segment-labels strong { color:var(--ink); font-variant-numeric:tabular-nums; }
.segment-selection { position:relative; height:30px; margin-inline:8px; }
.segment-track { position:absolute; inset:10px 0; border-radius:4px; background:linear-gradient(90deg,var(--theme-line) 0 var(--range-start),var(--theme-accent) var(--range-start) var(--range-end),var(--theme-line) var(--range-end) 100%); }
.boundary { appearance:none; position:absolute; inset:0 -7px; width:calc(100% + 14px); height:30px; margin:0; background:transparent; pointer-events:none; }
.boundary::-webkit-slider-thumb { appearance:none; width:14px; height:25px; border:2px solid var(--theme-accent); border-radius:5px; background:var(--theme-surface-raised); pointer-events:auto; cursor:ew-resize; }
.boundary::-moz-range-thumb { width:12px; height:23px; border:2px solid var(--theme-accent); border-radius:5px; background:var(--theme-surface-raised); pointer-events:auto; cursor:ew-resize; }
.boundary:focus-visible { outline:2px solid var(--theme-accent); border-radius:5px; }
.playhead { display:grid; gap:3px; font-size:12px; color:var(--hint); }
.playhead input { width:100%; accent-color:var(--theme-accent); }
.playback-actions { display:flex; gap:7px; flex-wrap:wrap; }
.playback-actions .secondary-btn { min-height:32px; }
.segment-numeric { display:grid; grid-template-columns:repeat(2, minmax(0,1fr)); gap:10px; }
.segment-numeric label { display:grid; gap:5px; color:var(--hint); font-size:12px; }
.segment-numeric input { min-width:0; width:100%; padding:7px 9px; border:1px solid var(--theme-line); border-radius:7px; color:var(--ink); background:var(--theme-surface-raised); font:inherit; font-variant-numeric:tabular-nums; }
.segment-loop, .segment-speed { display:flex; align-items:center; gap:6px; color:var(--hint); font-size:12px; }
.segment-loop input { accent-color:var(--theme-accent); }
.segment-speed { margin-left:auto; }
.segment-speed select { padding:6px; border:1px solid var(--theme-line); border-radius:7px; color:var(--ink); background:var(--theme-surface-raised); }
.segment-timeline .form-error, .segment-timeline .panel-note { margin:0; line-height:1.6; }
</style>
