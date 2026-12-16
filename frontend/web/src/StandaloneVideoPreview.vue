<script setup>
import { ref, watch } from 'vue'
import Icon from './Icon.vue'

const props = defineProps({
  src: String,
  poster: String,
  label: String,
  editDisabled: Boolean,
  editLabel: { type: String, default: '局部修改' },
})
const emit = defineEmits(['edit'])

const speeds = [0.5, 1, 1.5, 2]
const player = ref(null)
const duration = ref(0)
const currentTime = ref(0)
const speed = ref(1)
const playing = ref(false)
const loading = ref(false)
const unavailable = ref(false)
const playError = ref('')

function resetPlayback() {
  duration.value = 0
  currentTime.value = 0
  playing.value = false
  loading.value = Boolean(props.src)
  unavailable.value = false
  playError.value = ''
}

watch(() => props.src, () => {
  speed.value = 1
  resetPlayback()
}, { immediate: true })

function formatTime(seconds) {
  const total = Math.floor(seconds)
  return `${Math.floor(total / 60)}:${String(total % 60).padStart(2, '0')}`
}

function readDuration(event) {
  const video = event.currentTarget
  if (!Number.isFinite(video.duration) || video.duration <= 0) return
  duration.value = video.duration
  video.playbackRate = speed.value
  loading.value = false
}

function updateTime(event) {
  currentTime.value = event.currentTarget.currentTime
}

function seek(event) {
  if (!player.value || !duration.value) return
  const position = event.currentTarget.valueAsNumber
  player.value.currentTime = position
  currentTime.value = position
}

function changeSpeed(event) {
  speed.value = Number(event.currentTarget.value)
  if (player.value) player.value.playbackRate = speed.value
}

async function togglePlayback() {
  const video = player.value
  if (!video || unavailable.value) return
  playError.value = ''
  if (!video.paused) {
    video.pause()
    return
  }
  try {
    video.playbackRate = speed.value
    await video.play()
  } catch (error) {
    if (video === player.value && error.name !== 'AbortError' && !unavailable.value) {
      playError.value = '暂时无法播放，请重试。'
    }
  }
}

function markUnavailable() {
  unavailable.value = true
  loading.value = false
  playing.value = false
}

function reloadVideo() {
  resetPlayback()
  player.value?.load()
}
</script>

<template>
  <section class="standalone-video-preview" aria-label="成片播放器">
    <div class="video-preview-stage">
      <video v-if="src" :key="src" ref="player" :src="src" :poster="poster" :aria-label="label || '生成视频'"
        playsinline preload="metadata" @loadedmetadata="readDuration" @durationchange="readDuration"
        @timeupdate="updateTime" @seeked="updateTime" @play="playing = true" @pause="playing = false"
        @ended="playing = false" @error="markUnavailable" @click="togglePlayback" />
      <p v-if="!src" class="video-preview-message" role="status">
        <Icon name="video" /> 成片将在这里预览
      </p>
      <div v-else-if="unavailable" class="video-preview-message" role="alert">
        视频暂时无法播放。
        <button type="button" class="standalone-button" @click="reloadVideo">重试</button>
      </div>
    </div>

    <div class="video-preview-controls">
      <input class="video-preview-progress" type="range" min="0" :max="duration || 1" step="any"
        :value="currentTime" :disabled="!duration || unavailable" aria-label="播放进度"
        :aria-valuetext="`${currentTime.toFixed(1)} 秒，共 ${duration.toFixed(1)} 秒`" @input="seek">
      <div class="video-preview-toolbar">
        <button type="button" class="standalone-button video-preview-play"
          :aria-label="playing ? '暂停' : '播放'" :disabled="!src || unavailable" @click="togglePlayback">
          <span v-if="playing" class="video-preview-pause" aria-hidden="true"></span>
          <Icon v-else name="play" />
        </button>
        <span class="video-preview-time">{{ formatTime(currentTime) }} / {{ formatTime(duration) }}</span>
        <label class="video-preview-speed">
          <span>倍速</span>
          <select :value="speed" :disabled="!src || unavailable" aria-label="播放倍速" @change="changeSpeed">
            <option v-for="rate in speeds" :key="rate" :value="rate">{{ rate }}×</option>
          </select>
        </label>
        <button type="button" class="standalone-button video-preview-edit" :aria-label="editLabel"
          :disabled="!src || unavailable || editDisabled" @click="player?.pause(); emit('edit')">{{ editLabel }}</button>
      </div>
      <p v-if="playError || loading" class="video-preview-status" role="status">{{ playError || '正在读取视频…' }}</p>
    </div>
  </section>
</template>

<style scoped>
.standalone-video-preview {
  display: grid;
  min-width: 0;
  overflow: hidden;
  border: 1px solid var(--theme-line);
  border-radius: 11px;
  background: var(--theme-surface);
}
.video-preview-stage {
  position: relative;
  display: grid;
  place-items: center;
  height: var(--standalone-preview-height, clamp(165px, 38svh, 540px));
  background: #0b0813;
}
.video-preview-stage video {
  position: absolute;
  inset: 0;
  display: block;
  width: 100%;
  height: 100%;
  object-fit: contain;
  cursor: pointer;
}
.video-preview-message {
  z-index: 1;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 8px;
  margin: 0;
  padding: 8px 12px;
  border-radius: 8px;
  color: var(--hint);
  background: #0b0813e8;
  text-align: center;
}
.video-preview-controls { display: grid; gap: 5px; padding: 6px 12px 10px; }
.video-preview-progress { width: 100%; height: 26px; margin: 0; accent-color: var(--workbench-accent); cursor: pointer; }
.video-preview-progress:disabled { cursor: default; }
.video-preview-toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 7px 10px; }
.video-preview-toolbar .standalone-button { min-height: 32px; }
.video-preview-play { display: grid; width: 34px; padding-inline: 0; place-items: center; color: var(--workbench-accent); }
.video-preview-play .icon { width: 17px; height: 17px; }
.video-preview-pause { width: 10px; height: 12px; border-inline: 2px solid currentColor; }
.video-preview-time { margin-inline-end: auto; color: var(--hint); font-size: 12px; font-variant-numeric: tabular-nums; }
.video-preview-speed { display: flex; align-items: center; gap: 5px; color: var(--hint); font-size: 12px; }
.video-preview-speed select {
  min-width: 56px;
  min-height: 32px;
  padding-inline: 6px;
  border: 1px solid var(--theme-line);
  border-radius: 7px;
  background: var(--theme-surface-raised);
  color: var(--ink);
}
.video-preview-edit small { margin-inline-start: 2px; font-size: 10px; }
.video-preview-status { margin: 0; color: var(--hint); font-size: 12px; }
</style>
