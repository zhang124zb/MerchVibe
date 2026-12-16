<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { exceedsBalance, formatBalance, isBalanceAmount, sumBalances } from './balance'
import { computed, onUnmounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { canvasImageUrl } from './canvas-images'
import ComposerSelect from './ComposerSelect.vue'
import Icon from './Icon.vue'
import { commerceFailureMessage } from './video-commerce'

const props = defineProps({
  projectId: { type: String, required: true },
  operation: { type: String, required: true },
  items: { type: Array, required: true },
  preferredItemId: { type: String, default: '' },
  availableCredits: [Number, String],
  dirty: Boolean,
  atCapacity: Boolean,
  parentBusy: Boolean,
})
const emit = defineEmits(['back', 'generate-video', 'save-project', 'submitted', 'completed', 'session-expired', 'view-canvas'])
const maxMusicBytes = 20 * 1024 * 1024
const uuid = /^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/i
const finalStates = ['SUCCEEDED', 'FAILED', 'CANCELED']
const endpoint = '/canvas/projects/' + props.projectId + '/audio'
const lifetime = new AbortController()

const selectedId = ref('')
const sourceTask = shallowRef(null)
const sourceLoading = ref(false)
const sourceDuration = ref(0)
const sourceError = ref('')
const sourceVideo = ref(null)
const muteOriginal = ref(false)
const work = ref('')
const error = ref('')
const optionError = ref('')
const commerce = shallowRef(null)
const audioOptions = shallowRef(null)
const addMusic = ref(false)
const musicMode = ref('library')
const musicTrack = ref('')
const musicUpload = shallowRef(null)
const musicInput = ref(null)
const productInfo = ref('')
const script = ref('')
const draftAnalysis = shallowRef(null)
const voice = ref('')
const rate = ref(1)
const voicePreview = shallowRef(null)
const voicePlayer = ref(null)
const auditioning = ref(false)
const auditionTime = ref(-1)
const quote = shallowRef(null)
const task = shallowRef(null)
let pollTimer

const videoUrl = id => canvasImageUrl({ sourceType: 'TASK', sourceId: id, mediaIndex: 0 }, props.projectId)
function audioUrl(id) {
  return uuid.test(id || '') ? '/api/v1' + endpoint + '/assets/' + id : ''
}
const title = computed(() => props.operation === 'MUSIC' ? '背景音乐' : '商品口播')
const videos = computed(() => props.items.filter(item => item.type === 'VIDEO' && item.sourceType === 'TASK'
  && (item.mediaIndex ?? 0) === 0 && videoUrl(item.sourceId)))
const source = computed(() => videos.value.find(item => item.id === selectedId.value))
const choices = computed(() => videos.value.map((item, index) => ({
  value: item.id,
  label: item.imageNames?.['TASK:' + item.sourceId.toLowerCase() + ':0'] || item.label || '视频 ' + (index + 1),
  icon: 'video',
})))
const sourceUrl = computed(() => videoUrl(source.value?.sourceId))
const sourceAvailable = computed(() => sourceTask.value?.status === 'SUCCEEDED'
  && !['DELETED', 'EXPIRED'].includes(sourceTask.value.storageState)
  && (!sourceTask.value.mediaExpiresAt || Date.parse(sourceTask.value.mediaExpiresAt) > Date.now()))
const taskPending = computed(() => ['QUEUED', 'RUNNING'].includes(task.value?.status))
const busy = computed(() => Boolean(work.value || taskPending.value || props.parentBusy))
const editing = computed(() => sourceAvailable.value && !sourceLoading.value && !busy.value)
const tracks = computed(() => (commerce.value?.musicTracks || []).filter(item => /^[a-z0-9_-]+$/i.test(item.id)))
const trackChoices = computed(() => tracks.value.map(item => ({ value: item.id, label: item.label })))
const musicUrl = computed(() => musicMode.value === 'upload' ? audioUrl(musicUpload.value?.id)
  : tracks.value.some(track => track.id === musicTrack.value)
    ? '/api/v1/generation/commerce/music/' + musicTrack.value.toLowerCase() : '')
const hasVoiceCatalog = computed(() => Array.isArray(audioOptions.value?.models))
const voiceModel = computed(() => {
  const models = audioOptions.value?.models
  if (!hasVoiceCatalog.value) return undefined
  return models.find(model => model.id === audioOptions.value.defaultModelId) || models[0]
})
const voiceModelId = computed(() => voiceModel.value?.id || '')
const voiceSettings = computed(() => hasVoiceCatalog.value ? voiceModel.value : audioOptions.value)
const voiceEnabled = computed(() => Boolean(hasVoiceCatalog.value ? voiceModel.value : audioOptions.value?.voiceEnabled))
const voiceChoices = computed(() => {
  const choices = new Map()
  for (const item of voiceSettings.value?.voices || []) {
    const label = /[男女]声/.exec(item.label)?.[0]
    if (label && !choices.has(label)) choices.set(label, { value: item.id, label })
  }
  return [...choices.values()]
})
const rateChoices = computed(() => (voiceSettings.value?.rates || []).map(value => ({ value, label: value + '×' })))
const voiceInput = computed(() => ({
  text: script.value.trim(), voice: voice.value, rate: rate.value,
  ...(voiceModelId.value ? { modelId: voiceModelId.value } : {}),
}))
const draftInput = computed(() => source.value && ({
  itemId: source.value.id,
  sourceId: source.value.sourceId,
  productInfo: productInfo.value.trim(),
  rate: Number(rate.value) || 1,
}))
const videoDuration = computed(() => draftAnalysis.value?.durationMs ?? sourceDuration.value)
const voiceTooLong = computed(() => voicePreview.value && videoDuration.value > 0
  && voicePreview.value.durationMs > videoDuration.value)
const currentCue = computed(() => voicePreview.value?.cues.find(cue =>
  cue.startMs <= auditionTime.value && auditionTime.value < cue.endMs)?.text || '')
const voiceMusicAvailable = computed(() => props.operation === 'VOICE' && hasVoiceCatalog.value && voiceEnabled.value)
const withMusic = computed(() => props.operation === 'MUSIC' || (voiceMusicAvailable.value && addMusic.value))
const musicPoints = computed(() => commerce.value?.prices?.music)
const estimated = computed(() => {
  const music = withMusic.value ? musicPoints.value : 0
  const speech = props.operation === 'VOICE'
    ? (hasVoiceCatalog.value ? voiceModel.value?.points : commerce.value?.prices?.voiceover)
    : 0
  return sumBalances(music, speech)
})
const canPreview = computed(() => Boolean(editing.value && voiceEnabled.value && voiceInput.value.text
  && voice.value && videoDuration.value))
const input = computed(() => {
  if (!source.value || !sourceAvailable.value) return null
  if (withMusic.value && !musicUrl.value) return null
  const base = { itemId: source.value.id, sourceId: source.value.sourceId, operation: props.operation, muteOriginal: muteOriginal.value }
  const music = !withMusic.value ? {} : musicMode.value === 'upload'
    ? { musicAssetId: musicUpload.value.id } : { musicTrack: musicTrack.value }
  if (props.operation === 'VOICE') {
    return voicePreview.value && videoDuration.value > 0 && !voiceTooLong.value
      ? { ...base, ...music, voiceAssetId: voicePreview.value.id } : null
  }
  return { ...base, ...music }
})
const canQuote = computed(() => Boolean(input.value && editing.value && !props.dirty && !props.atCapacity))
const insufficient = computed(() => exceedsBalance(quote.value?.points, props.availableCredits))
const resultUrl = computed(() => task.value?.status === 'SUCCEEDED' ? videoUrl(task.value.id || task.value.taskId) : '')
const taskStatus = computed(() => ({
  QUEUED: '等待合成', RUNNING: '正在合成', SUCCEEDED: '新版本已加入画布', FAILED: '合成失败', CANCELED: '已取消',
})[task.value?.status] || '')

async function loadOptions() {
  optionError.value = ''
  try {
    const signal = lifetime.signal
    const [prices, voiceData] = await Promise.all([
      call('/generation/commerce/options', { signal }),
      props.operation === 'VOICE' ? call(endpoint + '/options', { signal }) : null,
    ])
    if (signal.aborted) return
    commerce.value = prices
    audioOptions.value = voiceData
    if (!musicTrack.value) musicTrack.value = tracks.value[0]?.id || ''
  } catch (reason) {
    showFailure(reason, optionError)
  }
}

function showFailure(reason, target = error) {
  if (lifetime.signal.aborted || reason.name === 'AbortError') return
  if (reason.status === 401) emit('session-expired')
  else target.value = reason.message
}

async function perform(action, execute) {
  if (busy.value) return
  error.value = ''
  work.value = action
  try {
    await execute(lifetime.signal)
  } catch (reason) {
    showFailure(reason)
  } finally {
    if (!lifetime.signal.aborted) work.value = ''
  }
}

function measureSource(event) {
  const seconds = event.currentTarget.duration
  sourceDuration.value = Number.isFinite(seconds) && seconds > 0 ? Math.round(seconds * 1000) : 0
}

function syncVoice(event) {
  const audio = event.currentTarget
  const video = sourceVideo.value
  auditionTime.value = Math.round(audio.currentTime * 1000)
  auditioning.value = !audio.paused && !audio.ended
  if (!video || !Number.isFinite(video.duration)) return
  const position = Math.min(audio.currentTime, Math.max(0, video.duration - 0.001))
  if (Math.abs(video.currentTime - position) > 0.12) video.currentTime = position
  if (audio.paused || audio.ended || audio.currentTime >= video.duration) {
    video.pause()
  } else if (video.paused) {
    video.muted = true
    void video.play().catch(() => {})
  }
}

function clearVoicePreview() {
  voicePlayer.value?.pause()
  if (auditioning.value) sourceVideo.value?.pause()
  auditioning.value = false
  auditionTime.value = -1
  voicePreview.value = null
}

function playSource() {
  if (!auditioning.value) auditionTime.value = -1
}

async function uploadMusic(event) {
  const file = event.target.files[0]
  event.target.value = ''
  if (!file || !editing.value) return
  if (!/\.(mp3|wav)$/i.test(file.name) || !file.size || file.size > maxMusicBytes) {
    error.value = '请选择不超过 20 MiB 的 MP3 或 WAV 文件。'
    return
  }
  await perform('upload', async signal => {
    const asset = await call(endpoint + '/music', { method: 'POST', body: file, signal })
    if (signal.aborted) return
    if (!audioUrl(asset?.id)) throw new Error('无法读取上传的音乐。')
    musicUpload.value = { ...asset, name: file.name }
    musicMode.value = 'upload'
  })
}

async function prepareScript() {
  const settings = draftInput.value
  if (!editing.value || !settings) return
  const currentScript = script.value
  await perform('draft', async signal => {
    let result
    try {
      result = await call(endpoint + '/voice/draft', { method: 'POST', body: settings, signal })
    } catch (reason) {
      if (settings !== draftInput.value && reason.status !== 401) return
      throw reason
    }
    if (signal.aborted || settings !== draftInput.value || currentScript !== script.value) return
    if (typeof result?.text !== 'string' || !result.text.trim() || !Number.isSafeInteger(result.durationMs)
      || result.durationMs <= 0 || !['VIDEO_FRAMES', 'COVER'].includes(result.source)) {
      throw new Error('无法读取口播稿，请重试。')
    }
    draftAnalysis.value = { source: result.source, durationMs: result.durationMs }
    script.value = result.text
  })
}

async function preparePreview() {
  if (!canPreview.value) return
  if (voicePreview.value) {
    await voicePlayer.value?.play().catch(() => {})
    return
  }
  await perform('preview', async signal => {
    const settings = voiceInput.value
    const result = await call(endpoint + '/voice/previews', { method: 'POST', body: settings, signal })
    if (signal.aborted || settings !== voiceInput.value) return
    if (!audioUrl(result?.id) || !Number.isInteger(result.durationMs) || !Array.isArray(result.cues) || !result.cues.length) {
      throw new Error('无法读取口播试听或字幕，请重试。')
    }
    voicePreview.value = result
  })
}

function updateTask(result) {
  task.value = result
  if (finalStates.includes(result.status)) emit('completed', result)
}

async function pollTask() {
  const id = task.value?.id || task.value?.taskId
  const signal = lifetime.signal
  if (!uuid.test(id || '') || signal.aborted || !taskPending.value) return
  try {
    const result = await call('/generation/tasks/' + id, { signal })
    if (signal.aborted) return
    error.value = ''
    updateTask(result)
  } catch (reason) {
    showFailure(reason)
    if ([401, 404].includes(reason.status)) {
      task.value = null
      return
    }
  }
  if (!signal.aborted && taskPending.value) pollTimer = setTimeout(pollTask, 2500)
}

async function requestQuote() {
  if (!canQuote.value) return
  const settings = input.value
  await perform('quote', async signal => {
    const result = await call(endpoint + '/quotes', { method: 'POST', body: settings, signal })
    if (signal.aborted || settings !== input.value) return
    if (!uuid.test(result?.quoteId || '') || !isBalanceAmount(result.points) || !Array.isArray(result.commerceBreakdown)) {
      throw new Error('无法读取合成报价，请重试。')
    }
    quote.value = { ...result, input: settings, key: randomUuid() }
  })
}

async function confirmQuote() {
  const request = quote.value
  if (!request || request.input !== input.value || !canQuote.value || insufficient.value) return
  if (request.expiresAt && Date.parse(request.expiresAt) <= Date.now()) {
    quote.value = null
    error.value = '报价已过期，请重新获取。'
    return
  }
  await perform('submit', async signal => {
    let result
    try {
      result = await call('/generation/tasks', {
        method: 'POST', body: { quoteId: request.quoteId }, headers: { 'Idempotency-Key': request.key }, signal,
      })
    } catch (reason) {
      if (reason.status === 404 || reason.status === 409) quote.value = null
      throw reason
    }
    if (signal.aborted) return
    quote.value = null
    emit('submitted', result)
    updateTask(result)
    if (taskPending.value) pollTimer = setTimeout(pollTask, 1200)
  })
}

watch(videos, rows => {
  if (!rows.some(item => item.id === selectedId.value)) {
    selectedId.value = rows.find(item => item.id === props.preferredItemId)?.id || rows[0]?.id || ''
  }
}, { immediate: true })
watch(() => source.value?.sourceId, async (id, _, onCleanup) => {
  const request = new AbortController()
  onCleanup(() => request.abort())
  sourceTask.value = null
  sourceLoading.value = Boolean(id)
  sourceDuration.value = 0
  sourceError.value = ''
  error.value = ''
  muteOriginal.value = false
  addMusic.value = false
  musicMode.value = 'library'
  musicTrack.value = tracks.value[0]?.id || ''
  musicUpload.value = null
  productInfo.value = ''
  script.value = ''
  draftAnalysis.value = null
  clearVoicePreview()
  if (!taskPending.value) task.value = null
  if (!id) return
  try {
    const result = await call('/generation/tasks/' + id, { signal: request.signal })
    if (request.signal.aborted) return
    sourceTask.value = result
    muteOriginal.value = result.params?.videoAudio?.muteOriginal === true
    const priorTrack = result.params?.commerce?.musicTrack
    if (priorTrack) musicTrack.value = priorTrack
    const priorUpload = result.params?.videoAudio?.musicAssetId
    if (audioUrl(priorUpload)) {
      musicUpload.value = { id: priorUpload, name: '当前视频的上传音乐' }
      musicMode.value = 'upload'
    }
  } catch (reason) {
    if (!request.signal.aborted) showFailure(reason, sourceError)
  } finally {
    if (!request.signal.aborted) sourceLoading.value = false
  }
}, { immediate: true })
watch([voiceModelId, voiceChoices, rateChoices], ([modelId, voices, rates], [previousId]) => {
  if (modelId !== previousId || !voices.some(item => item.value === voice.value)) {
    voice.value = voices[0]?.value || ''
  }
  if (modelId !== previousId || !rates.some(item => item.value === rate.value)) {
    rate.value = rates.find(item => item.value === 1)?.value ?? rates[0]?.value ?? 1
  }
})
watch(voiceInput, clearVoicePreview)
watch(input, () => { quote.value = null })
void loadOptions()
onUnmounted(() => {
  lifetime.abort()
  clearTimeout(pollTimer)
})
</script>

<template>
  <section class="audio-workbench" :aria-label="title + '工作台'">
    <div class="audio-toolbar">
      <h3><Icon name="wave" />{{ title }}</h3>
      <button class="text-btn" type="button" :disabled="Boolean(work)" @click="emit('back', selectedId)">返回技能广场</button>
    </div>

    <div v-if="!videos.length" class="audio-box">
      <p class="audio-note">当前画布还没有可用视频。</p>
      <button class="secondary-btn" type="button" @click="emit('generate-video')">去生成视频</button>
    </div>
    <template v-else>
      <ComposerSelect v-model="selectedId" :options="choices" label="选择已有视频" variant="field" :disabled="busy" />
      <div class="audio-previews">
        <figure v-if="sourceUrl">
          <figcaption>{{ auditioning ? '口播与字幕预览' : '原视频' }}</figcaption>
          <div class="audio-video">
            <video :key="sourceUrl" ref="sourceVideo" :src="sourceUrl" :controls="!auditioning" :muted="auditioning"
              aria-label="原视频" playsinline preload="metadata" @loadedmetadata="measureSource" @play="playSource" />
            <span v-if="currentCue" class="voice-caption">{{ currentCue }}</span>
          </div>
        </figure>
        <figure v-if="resultUrl">
          <figcaption>合成结果</figcaption>
          <video :src="resultUrl" controls playsinline preload="metadata" aria-label="合成结果" />
        </figure>
      </div>
      <p v-if="sourceLoading" class="audio-note" role="status">正在读取视频…</p>
      <p v-else-if="sourceError" class="form-error" role="alert">{{ sourceError }}</p>
      <p v-else-if="!sourceAvailable" class="form-error" role="status">这个视频已不可用，请选择其他作品。</p>

      <div v-if="optionError" class="audio-box">
        <p class="form-error" role="alert">{{ optionError }}</p>
        <button type="button" class="text-btn" @click="loadOptions">重新读取配置</button>
      </div>

      <fieldset v-if="operation === 'VOICE'" class="audio-box" :disabled="!editing">
        <legend>口播设置</legend>
        <p v-if="audioOptions && !voiceEnabled" class="audio-note" role="status">语音合成暂未启用。</p>
        <label class="audio-field">商品信息（选填）
          <textarea v-model="productInfo" rows="2" maxlength="500" placeholder="补充产品名称、卖点和使用场景"></textarea>
        </label>
        <button type="button" class="secondary-btn" :disabled="!editing || !draftInput"
          @click="prepareScript">{{ work === 'draft' ? '拟稿中…' : '根据视频拟稿' }}</button>
        <p v-if="draftAnalysis" class="audio-note" role="status">
          已根据{{ draftAnalysis.source === 'COVER' ? '视频封面' : '视频画面' }}和实际时长拟稿，可继续编辑。
        </p>
        <label class="audio-field">口播稿
          <textarea v-model="script" rows="3" maxlength="180" placeholder="确认商品信息与发音，可直接编辑"></textarea>
        </label>
        <div class="audio-settings">
          <ComposerSelect v-model="voice" :options="voiceChoices" label="口播音色" variant="field" :disabled="!editing" />
          <ComposerSelect v-model="rate" :options="rateChoices" label="口播语速" variant="field" :disabled="!editing" />
        </div>
        <div class="audio-actions">
          <button type="button" class="secondary-btn" :disabled="!canPreview"
            @click="preparePreview">{{ work === 'preview' ? '合成试听中…' : voicePreview ? '试听口播' : '生成口播试听' }}</button>
          <span v-if="voiceEnabled && audioOptions.previewDailyLimit" class="audio-note">
            每天最多 {{ audioOptions.previewDailyLimit }} 次新试听
          </span>
        </div>
        <div v-if="voicePreview" class="audio-voice-preview">
          <audio ref="voicePlayer" :src="audioUrl(voicePreview.id)" controls preload="metadata" aria-label="试听口播"
            @play="syncVoice" @pause="syncVoice" @seeked="syncVoice" @timeupdate="syncVoice" @ended="syncVoice" />
          <p class="audio-note">口播 {{ (voicePreview.durationMs / 1000).toFixed(1) }} 秒 · 含同步字幕</p>
          <p v-if="voiceTooLong" class="form-error" role="alert">口播超过视频时长，请缩短文稿或调整语速后重新试听。</p>
        </div>
      </fieldset>

      <label v-if="voiceMusicAvailable" class="audio-original">
        <input v-model="addMusic" type="checkbox" :disabled="!editing"> 同时添加或更换背景音乐
        <span v-if="isBalanceAmount(musicPoints)" class="audio-note">+{{ formatBalance(musicPoints) }}</span>
      </label>
      <fieldset v-if="withMusic" class="audio-box" :disabled="!editing">
        <legend>配乐设置</legend>
        <div class="audio-choices">
          <label><input v-model="musicMode" type="radio" value="library"> 曲库选曲</label>
          <label><input v-model="musicMode" type="radio" value="upload"> 上传音乐</label>
        </div>
        <ComposerSelect v-if="musicMode === 'library'" v-model="musicTrack" :options="trackChoices"
          label="音乐风格" variant="field" :disabled="!editing" />
        <div v-else class="audio-upload">
          <input ref="musicInput" type="file" hidden accept=".mp3,.wav,audio/mpeg,audio/wav" @change="uploadMusic">
          <button class="secondary-btn" type="button" @click="musicInput?.click()">{{ work === 'upload' ? '上传中…' : '选择 MP3 或 WAV' }}</button>
          <span class="audio-note">{{ musicUpload?.name || '单个文件最多 20 MiB' }}</span>
        </div>
        <audio v-if="musicUrl" :key="musicUrl" :src="musicUrl" controls preload="metadata" aria-label="试听背景音乐" />
      </fieldset>

      <label class="audio-original">
        <input v-model="muteOriginal" type="checkbox" :disabled="!editing"> 静音原始视频声音
      </label>
      <p v-if="dirty" class="audio-note">
        请先保存画布布局。<button type="button" class="text-btn" :disabled="parentBusy" @click="emit('save-project')">保存布局</button>
      </p>
      <p v-else-if="atCapacity" class="audio-note">画布已满，请移除卡片并保存后再合成。</p>
      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      <p v-if="task?.status === 'FAILED'" class="form-error" role="alert">
        {{ commerceFailureMessage(task) || '无法完成音频合成，请核对素材后重试。' }}
      </p>
      <div v-if="taskStatus" class="audio-actions">
        <strong role="status">{{ taskStatus }}</strong>
        <button v-if="resultUrl" type="button" class="text-btn" @click="emit('view-canvas', task.id || task.taskId)">查看画布</button>
      </div>

      <div v-if="quote" class="audio-box audio-quote" :aria-label="'确认' + title + '报价'">
        <dl>
          <template v-for="charge in quote.commerceBreakdown" :key="charge.code">
            <dt>{{ charge.label }}</dt><dd>{{ formatBalance(charge.points) }}</dd>
          </template>
          <dt>本次合成</dt><dd><strong>{{ formatBalance(quote.points) }}</strong></dd>
        </dl>
        <p v-if="insufficient" class="form-error" role="status">余额不足。</p>
        <div class="audio-actions">
          <button class="secondary-btn" type="button" :disabled="busy" @click="quote = null">返回</button>
          <button class="primary-btn" type="button" :disabled="!canQuote || insufficient" @click="confirmQuote">确认合成</button>
        </div>
      </div>
      <div v-else class="audio-actions">
        <span v-if="estimated !== null" class="audio-note">预计扣除 {{ formatBalance(estimated) }}</span>
        <button type="button" class="primary-btn" :disabled="!canQuote" @click="requestQuote">{{ work === 'quote' ? '正在报价…' : '获取合成报价' }}</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.audio-workbench, .audio-box, .audio-field, .audio-voice-preview { display: grid; min-width: 0; gap: 10px; }
.audio-workbench { gap: 13px; }
.audio-toolbar, .audio-actions, .audio-choices, .audio-upload, .audio-original { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.audio-toolbar h3 { display: flex; align-items: center; gap: 7px; margin: 0 auto 0 0; font-size: 15px; }
.audio-toolbar .icon { color: var(--theme-accent); }
.audio-box { margin: 0; padding: 10px; border: 1px solid var(--theme-line); border-radius: 9px; }
.audio-box legend { padding: 0 4px; font-size: 13px; font-weight: 600; }
.audio-box > button { width: fit-content; }
.audio-note, .audio-previews figcaption { font-size: 12px; color: var(--hint); }
.audio-workbench p { margin: 0; }
.audio-field { font-size: 13px; }
.audio-field textarea {
  min-width: 0;
  width: 100%;
  padding: 7px 9px;
  border: 1px solid var(--theme-line);
  border-radius: 8px;
  background: var(--theme-surface-raised);
  color: var(--ink);
  font: inherit;
  resize: vertical;
}
.audio-settings, .audio-previews { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 140px), 1fr)); gap: 8px; }
.audio-previews { grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr)); }
.audio-previews figure { min-width: 0; margin: 0; }
.audio-previews figcaption { margin-bottom: 4px; }
.audio-video { position: relative; }
.audio-workbench video { display: block; width: 100%; aspect-ratio: 16 / 9; max-height: 240px; border-radius: 8px; background: #141923; object-fit: contain; }
.audio-workbench audio { display: block; width: 100%; height: 36px; }
.voice-caption {
  position: absolute;
  inset: auto 6% 10%;
  padding: 3px 6px;
  border-radius: 4px;
  color: white;
  background: #111d;
  font-size: 12px;
  text-align: center;
  overflow-wrap: anywhere;
  pointer-events: none;
}
.audio-quote dl { display: grid; grid-template-columns: 1fr auto; gap: 6px; margin: 0; font-size: 13px; }
.audio-quote dd { margin: 0; }
.audio-actions { justify-content: flex-end; }
.audio-upload .audio-note { overflow-wrap: anywhere; }
</style>

