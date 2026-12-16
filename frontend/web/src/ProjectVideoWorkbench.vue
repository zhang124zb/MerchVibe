<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { exceedsBalance, formatBalance, sumBalances } from './balance'
import { computed, onUnmounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import ComposerSelect from './ComposerSelect.vue'
import OutputSpecSelect from './OutputSpecSelect.vue'
import CommerceEnhancements from './CommerceEnhancements.vue'
import VideoSegmentTimeline from './VideoSegmentTimeline.vue'
import WorkThumbnail from './WorkThumbnail.vue'
import { canvasImageUrl } from './canvas-images'
import { ratioAdaptationNotice } from './media-specs'
import { videoDurations, videoOutputInvalidMessage, videoPoints, videoQualities } from './video-specs'
import { commerceFailureMessage, useCommerce } from './video-commerce'

const props = defineProps({
  projectId: { type: String, required: true },
  owner: { type: String, required: true },
  mode: { type: String, required: true },
  availableCredits: [Number, String],
  active: Boolean,
  items: { type: Array, required: true },
  versions: { type: Object, default: () => ({}) },
  selection: Object,
  dirty: Boolean,
  mutateProject: { type: Function, required: true },
  commerceOpen: Boolean,
})
const emit = defineEmits(['submitted', 'completed', 'session-expired', 'feedback'])
const section = ref('compose')
const historyStatuses = [
  { value: '', label: '全部状态' }, { value: 'QUEUED', label: '排队' },
  { value: 'RUNNING', label: '生成中' }, { value: 'SUCCEEDED', label: '已完成' },
  { value: 'FAILED', label: '失败' }, { value: 'CANCELED', label: '已取消' },
]
const modelId = ref('')
const models = shallowRef([])
const modelsLoading = ref(false)
const prompt = ref('')
const commerce = useCommerce(computed(() => props.owner), () => emit('session-expired'))
const firstFrame = ref('')
const ratio = ref('')
const quality = ref('')
const duration = ref(null)
const list = shallowRef([])
const cursor = ref('')
const historyLoading = ref(false)
const statusFilter = ref('')
const search = ref('')
const selected = shallowRef(null)
const editItemId = ref('')
const interval = ref({ startMs: 0, endMs: 0 })
const instruction = ref('')
const quote = shallowRef(null)
const estimate = shallowRef(null)
const estimateLoading = ref(false)
const quoteKind = ref('')
const work = ref('')
const error = ref('')
const modelError = ref('')
const historyError = ref('')
const estimateError = ref('')
const previewError = ref(false)
const showOriginal = ref(false)
const workspace = ref(null)
const session = new AbortController()
let modelRequest
let historyRequest
let taskRequest
let estimateRequest
let pollTimer
let notifiedTask

const validId = id => typeof id === 'string' && /^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i.test(id)
const taskId = task => task?.id || task?.taskId
const activeTask = task => ['QUEUED', 'RUNNING'].includes(task?.status)
const freshMedia = task => task?.status === 'SUCCEEDED' && !['DELETED', 'EXPIRED'].includes(task.storageState)
  && (!task.mediaExpiresAt || Date.parse(task.mediaExpiresAt) > Date.now())
const media = task => validId(taskId(task)) && freshMedia(task)
  ? `/api/v1/generation/tasks/${taskId(task)}/media/0` : ''
const poster = task => {
  const path = `/api/v1/generation/tasks/${taskId(task)}/poster`
  return media(task) && task.posterUrl === path ? path : undefined
}
const stageLabel = task => {
  if (task.status === 'QUEUED') return task.mode === 'HIGH_SPEED' ? '等待高速派发' : '排队中'
  if (task.status === 'RUNNING' && ['DELIVERING', 'FINALIZING'].includes(task.stage) && task.params?.commerce) return '合成电商成片'
  if (task.status === 'RUNNING') return ({
    UNDERSTANDING: '理解素材和修改要求', GENERATING: '生成视频片段', DELIVERING: '处理视频结果',
    FINALIZING: '处理视频结果',
  })[task.stage] || '生成中'
  return ({ SUCCEEDED: '已完成', FAILED: '生成失败', CANCELED: '已取消' })[task.status] || '状态更新中'
}
const model = computed(() => models.value.find(item => item.id === modelId.value))
const modelOptions = computed(() => models.value.map(item => ({ value: item.id, label: modelTitle(item) })))
const qualities = computed(() => videoQualities(model.value?.specs))
const videoLengths = computed(() => videoDurations(model.value?.specs, quality.value))
const videoSpecAvailable = computed(() => qualities.value.includes(quality.value) && videoLengths.value.includes(duration.value))
const commerceBlocked = computed(() => props.commerceOpen && commerce.blocked.value)
const estimatedPoints = computed(() => {
  if (modelsLoading.value || !videoSpecAvailable.value) return null
  const base = estimate.value?.points ?? videoPoints(model.value, quality.value, duration.value)
  const extra = props.commerceOpen ? commerce.surcharge.value : 0
  return sumBalances(base, extra)
})
const frameOptions = computed(() => props.items.filter(item => item.type === 'IMAGE'
  && ['UPLOAD', 'TASK'].includes(item.sourceType) && canvasImageUrl(item, props.projectId)))
const generationOptions = computed(() => [
  { value: '', label: '文生视频', icon: 'video' },
  ...frameOptions.value.map(item => ({
    value: item.id,
    label: item.label || '画布图片',
    icon: 'image',
    group: '使用画布图片作为首帧',
  })),
])
const frame = computed(() => frameOptions.value.find(item => item.id === firstFrame.value))
const frameUrl = computed(() => canvasImageUrl(frame.value, props.projectId))
const frameParams = computed(() => frame.value?.sourceType === 'UPLOAD'
  ? { referenceAssetId: frame.value.sourceId, referenceAssetProjectId: props.projectId }
  : frame.value?.sourceType === 'TASK'
    ? { referenceTaskId: frame.value.sourceId, referenceTaskMediaIndex: frame.value.mediaIndex ?? 0,
      referenceAssetProjectId: props.projectId } : {})
const composeInput = computed(() => {
  const enhancements = props.commerceOpen ? commerce.settings.value : null
  return {
    type: 'VIDEO', mode: props.mode, modelId: modelId.value, prompt: prompt.value.trim(),
    params: { ratio: ratio.value, quality: quality.value, duration: duration.value, quantity: 1,
      ...(enhancements ? { commerce: enhancements } : {}) },
    ...frameParams.value,
  }
})
const editCard = computed(() => props.items.find(item => item.id === editItemId.value && item.type === 'VIDEO'))
const isEditing = computed(() => Boolean(editCard.value && taskId(selected.value) === editCard.value.sourceId
  && selected.value?.videoEditSupported && media(selected.value)))
const validRange = computed(() => {
  const span = interval.value.endMs - interval.value.startMs
  return span >= 4000 && span <= 12000
})
const editInput = computed(() => ({ itemId: editCard.value?.id, sourceId: editCard.value?.sourceId,
  ...interval.value, instruction: instruction.value.trim() }))
const candidateCard = computed(() => {
  const edit = selected.value?.videoEdit
  if (!edit) return null
  return props.items.find(item => item.id === edit.itemId && item.type === 'VIDEO')
})
const undoCard = computed(() => props.items.find(item => item.type === 'VIDEO'
  && item.sourceId === taskId(selected.value) && props.versions[item.id]?.length))
const canApply = computed(() => candidateCard.value?.sourceId === selected.value?.videoEdit?.sourceId
  && Boolean(candidateCard.value && media(selected.value)))
const candidateApplied = computed(() => candidateCard.value?.sourceId === taskId(selected.value) && Boolean(candidateCard.value))
const candidateOriginal = computed(() => {
  const source = selected.value?.videoEdit?.sourceId
  return validId(source) ? `/api/v1/generation/tasks/${source}/media/0` : ''
})
const activeInput = computed(() => quoteKind.value === 'edit' ? editInput.value : composeInput.value)
const insufficient = computed(() => exceedsBalance(quote.value?.points, props.availableCredits))
const errorText = task => commerceFailureMessage(task) || ({
  PROVIDER_SUBMISSION_UNCONFIRMED: '厂商未确认是否接受了任务。本次请求已停止，避免重复提交。',
  VIDEO_EDIT_SOURCE_CHANGED: '源视频已变更，请从画布重新选择。',
  VIDEO_EDIT_SOURCE_UNAVAILABLE: '源视频已过期或无法读取。',
  VIDEO_EDIT_SOURCE_INVALID: '源视频格式或选区无效，请重新选择。',
  VIDEO_EDIT_MODEL_UNAVAILABLE: '当前视频的模型暂不支持片段修改。',
  VIDEO_EDIT_TRANSCODER_UNAVAILABLE: '服务器视频处理组件暂不可用。',
  VIDEO_EDIT_SPLICE_FAILED: '无法将生成的片段拼回原视频。',
  VIDEO_EDIT_PROCESSING_FAILED: '无法裁切或合成这段视频。',
  VIDEO_OUTPUT_INVALID: videoOutputInvalidMessage,
  VIDEO_EDIT_INPUT_INVALID: '选中的片段超出源视频可用范围。',
  INSUFFICIENT_POINTS: '余额不足。',
})[task?.errorCode] || '请核对源视频和模型设置后再试。'
const editEndpoint = computed(() => `/canvas/projects/${props.projectId}/video-edits`)

function onError(reason, target = error) {
  if (reason.name === 'AbortError' || session.signal.aborted) return
  if (reason.status === 401) emit('session-expired')
  else target.value = reason.message
}

function run(path, options) {
  return call(path, { signal: session.signal, ...options })
}

function modelTitle(item) {
  const tier = { BASIC: '基础档', PRO: '专业档', FLAGSHIP: '旗舰档' }
  return [item.name, tier[item.tier], item.referenceImageSupported ? '支持首帧' : ''].filter(Boolean).join(' · ')
}

async function loadModels() {
  modelRequest?.abort()
  modelRequest = new AbortController()
  const { signal } = modelRequest
  const expectedMode = props.mode
  modelsLoading.value = true
  modelError.value = ''
  try {
    const rows = await run('/generation/models?' + new URLSearchParams({ type: 'VIDEO', mode: expectedMode }), { signal })
    if (signal.aborted) return
    models.value = Array.isArray(rows) ? rows.filter(row => row.enabled !== false && row.type === 'VIDEO') : []
    if (!model.value) modelId.value = models.value.find(row => frame.value && row.referenceImageSupported)?.id
      || models.value[0]?.id || ''
  } catch (reason) {
    onError(reason, modelError)
  } finally {
    if (!signal.aborted) modelsLoading.value = false
  }
}

async function loadEstimate() {
  estimateRequest?.abort()
  estimate.value = null
  estimateLoading.value = false
  estimateError.value = ''
  if (!props.active || section.value !== 'compose' || !model.value || modelsLoading.value || !videoSpecAvailable.value
      || (frame.value && !model.value.referenceImageSupported)) return
  estimateRequest = new AbortController()
  const { signal } = estimateRequest
  estimateLoading.value = true
  try {
    const query = new URLSearchParams({ type: 'VIDEO', mode: props.mode, modelId: modelId.value, ...frameParams.value })
    if (Array.isArray(model.value.specs?.videoOptions)) {
      query.set('quality', quality.value)
      query.set('duration', String(duration.value))
    }
    const result = await run('/generation/pricing?' + query, { signal })
    if (!signal.aborted) estimate.value = result
  } catch (reason) {
    onError(reason, estimateError)
  } finally {
    if (!signal.aborted) estimateLoading.value = false
  }
}

async function loadHistory(append = false) {
  if (append && (!cursor.value || historyLoading.value)) return
  historyRequest?.abort()
  historyRequest = new AbortController()
  const { signal } = historyRequest
  const query = new URLSearchParams({ projectId: props.projectId })
  if (statusFilter.value) query.set('status', statusFilter.value)
  if (search.value.trim()) query.set('q', search.value.trim())
  if (append) query.set('before', cursor.value)
  historyLoading.value = true
  historyError.value = ''
  try {
    const result = await run('/generation/video-history?' + query, { signal })
    if (signal.aborted) return
    const rows = Array.isArray(result.items) ? result.items : []
    list.value = append ? [...list.value, ...rows.filter(row => !list.value.some(item => taskId(item) === taskId(row)))] : rows
    cursor.value = result.nextCursor || ''
  } catch (reason) {
    onError(reason, historyError)
  } finally {
    if (!signal.aborted) historyLoading.value = false
  }
}

function showTask(task, itemId = '') {
  taskRequest?.abort()
  clearTimeout(pollTimer)
  editItemId.value = itemId
  interval.value = { startMs: 0, endMs: 0 }
  instruction.value = ''
  quote.value = null
  selected.value = task
  showOriginal.value = false
  notifiedTask = task?.status === 'SUCCEEDED' ? taskId(task) : undefined
  error.value = ''
  section.value = 'preview'
  schedulePoll()
}

async function openTask(id, itemId = '') {
  if (!validId(id)) return
  showTask(null, itemId)
  taskRequest = new AbortController()
  const { signal } = taskRequest
  try {
    const task = await run('/generation/tasks/' + id, { signal })
    if (!signal.aborted && task.type === 'VIDEO') showTask(task, itemId)
  } catch (reason) {
    onError(reason)
  }
}

function schedulePoll() {
  clearTimeout(pollTimer)
  if (!props.active || session.signal.aborted || !taskId(selected.value)
      || (!activeTask(selected.value) && !selected.value.posterPending)) return
  pollTimer = setTimeout(poll, 2400)
}

async function poll() {
  const id = taskId(selected.value)
  try {
    const task = await run('/generation/tasks/' + id)
    if (taskId(selected.value) !== id || session.signal.aborted) return
    const previous = selected.value
    selected.value = task
    if (['SUCCEEDED', 'FAILED', 'CANCELED'].includes(task.status) && notifiedTask !== id) {
      notifiedTask = id
      emit('completed', task)
    }
    if (task.status !== previous.status && section.value === 'history') void loadHistory()
  } catch (reason) {
    onError(reason)
    if (reason.status === 404 || reason.status === 401) return
  }
  schedulePoll()
}

async function requestQuote(kind) {
  if (work.value || (kind === 'edit' && (props.dirty || !isEditing.value || !validRange.value || !instruction.value.trim()))
      || (kind === 'create' && !canGenerate.value)) return
  quote.value = null
  error.value = ''
  quoteKind.value = kind
  const input = activeInput.value
  work.value = 'quote'
  try {
    const path = kind === 'edit' ? editEndpoint.value + '/quotes' : '/generation/quotes'
    const result = await run(path, { method: 'POST', body: input })
    if (!session.signal.aborted && input === activeInput.value) {
      const adaptationNotice = kind === 'create'
        ? ratioAdaptationNotice(model.value?.specs?.nativeRatios, input.params.ratio, Boolean(frame.value)) : ''
      quote.value = { ...result, input, adaptationNotice, key: randomUuid() }
    }
  } catch (reason) {
    onError(reason)
  } finally {
    work.value = ''
  }
}

async function confirmQuote() {
  const current = quote.value
  if (work.value || !current || current.input !== activeInput.value || insufficient.value
      || (quoteKind.value === 'create' && commerceBlocked.value)) return
  if (current.expiresAt && Date.parse(current.expiresAt) <= Date.now()) {
    quote.value = null
    error.value = '报价已过期，请重新确认。'
    return
  }
  work.value = 'submit'
  error.value = ''
  try {
    const task = await run('/generation/tasks', { method: 'POST',
      body: { quoteId: current.quoteId || current.id, ...(quoteKind.value === 'create' ? { canvasProjectId: props.projectId } : {}) },
      headers: { 'Idempotency-Key': current.key } })
    if (session.signal.aborted) return
    showTask(task)
    emit('submitted', task)
    if (task.status === 'SUCCEEDED') emit('completed', task)
  } catch (reason) {
    onError(reason)
  } finally {
    work.value = ''
  }
}

async function cancel() {
  const task = selected.value
  const id = taskId(task)
  if (work.value || task?.status !== 'QUEUED' || !id) return
  work.value = 'cancel'
  error.value = ''
  try {
    const result = await run('/generation/tasks/' + id + '/cancel', { method: 'POST', body: {} })
    if (session.signal.aborted) return
    selected.value = result
    emit('completed', result)
  } catch (reason) {
    onError(reason)
  } finally {
    work.value = ''
  }
}

async function changeVersion(undo = false) {
  if (work.value || props.dirty || (undo ? !undoCard.value : !canApply.value)) return
  const id = taskId(selected.value)
  const previous = undo ? props.versions[undoCard.value.id].at(-1) : null
  work.value = undo ? 'undo' : 'apply'
  error.value = ''
  try {
    await props.mutateProject({ taskId: id, itemId: undoCard.value?.id, undo })
    if (undo && previous?.sourceId) await openTask(previous.sourceId)
  } catch (reason) {
    onError(reason)
  } finally {
    work.value = ''
  }
}

async function reuse(task) {
  error.value = ''
  section.value = 'compose'
  quote.value = null
  prompt.value = task.prompt || ''
  if (props.commerceOpen) commerce.restore(task.params?.commerce)
  const existing = models.value.find(item => item.id === task.modelId)
  modelId.value = existing?.id || models.value[0]?.id || ''
  firstFrame.value = (task.referenceAssetId || task.referenceTaskId) && frameOptions.value.find(item =>
    item.sourceId === (task.referenceAssetId || task.referenceTaskId)
    && (task.referenceTaskMediaIndex == null || task.referenceTaskMediaIndex === (item.mediaIndex ?? 0)))?.id || ''
  if ((task.referenceAssetId || task.referenceTaskId) && !firstFrame.value) {
    error.value = '原首帧已不在画布上，请重新选图。'
  }
  if (!existing) {
    error.value = '原模型在当前模式下不可用，请重新确认模型与规格。'
    return
  }
  const specs = existing.specs || {}
  if (specs.ratios?.includes(task.params?.ratio)) ratio.value = task.params.ratio
  if (qualities.value.includes(task.params?.quality)) quality.value = task.params.quality
  if (videoLengths.value.includes(task.params?.duration)) duration.value = task.params.duration
  if ((task.params?.quality && task.params.quality !== quality.value)
      || (task.params?.duration && task.params.duration !== duration.value)) {
    if (!error.value) error.value = '原视频规格当前不可用，请核对已选时长与清晰度。'
  }
}

const canGenerate = computed(() => Boolean(model.value && !modelsLoading.value && prompt.value.trim()
  && ratio.value && videoSpecAvailable.value && (!frame.value || model.value.referenceImageSupported) && !commerceBlocked.value))

watch(model, (item, previous) => {
  if (!item) return
  const ratios = item.specs?.ratios || []
  if (!ratios.includes(ratio.value)) ratio.value = ratios[0] || ''
  if (item.id !== previous?.id || !qualities.value.includes(quality.value)) quality.value = qualities.value[0] || ''
  if (item.id !== previous?.id && item.specs?.defaults?.quality === quality.value) {
    duration.value = item.specs.defaults.duration
  }
}, { flush: 'sync' })
watch(videoLengths, next => {
  if (next.length && !next.includes(duration.value)) duration.value = next[0]
}, { flush: 'sync' })
watch(() => props.mode, () => {
  if (props.active) void loadModels()
})
watch(() => props.active, active => {
  if (active) {
    void loadModels()
    if (section.value === 'history') void loadHistory()
    schedulePoll()
  } else {
    clearTimeout(pollTimer)
    workspace.value?.querySelectorAll('video').forEach(player => player.pause())
  }
}, { immediate: true })
watch([() => props.active, section, model, quality, duration, frameParams, modelsLoading], () => { void loadEstimate() }, { immediate: true })
watch(section, next => {
  quote.value = null
  if (next === 'history') void loadHistory()
})
watch(() => props.commerceOpen, open => {
  if (!open) commerce.reset()
})
watch(activeInput, () => { quote.value = null })
watch(() => media(selected.value), () => { previewError.value = false })
watch(() => props.selection, next => {
  if (!next) return
  if (next.commerceToken || next.compose) section.value = 'compose'
  else if (next.firstFrameItemId) {
    firstFrame.value = next.firstFrameItemId
    section.value = 'compose'
    if (!model.value?.referenceImageSupported) modelId.value = models.value.find(item => item.referenceImageSupported)?.id || modelId.value
  } else void openTask(next.taskId, next.itemId)
}, { immediate: true })
onUnmounted(() => {
  session.abort()
  modelRequest?.abort()
  historyRequest?.abort()
  taskRequest?.abort()
  estimateRequest?.abort()
  clearTimeout(pollTimer)
})
</script>

<template>
  <section ref="workspace" class="video-workbench" aria-label="视频工作台">
    <div class="video-tabs" role="group" aria-label="视频工作台视图">
      <button v-for="[key, label] in [['compose','继续生成'],['preview','预览'],['history','生成历史']]" :key="key"
        type="button" class="secondary-btn" :aria-pressed="section === key" :disabled="Boolean(work)" @click="section = key">{{ label }}</button>
    </div>
    <p v-if="error" class="form-error" role="alert">{{ error }}</p>

    <form v-if="section === 'compose'" class="video-panel" @submit.prevent="requestQuote('create')">
      <div class="video-select-field">
        <span>模型</span>
        <ComposerSelect v-model="modelId" variant="field" label="模型" icon="cube" :options="modelOptions"
          :placeholder="modelsLoading ? '正在读取模型…' : '暂无可用视频模型'" :disabled="modelsLoading || Boolean(work)" />
      </div>
      <p v-if="modelError" class="form-error" role="alert">{{ modelError }}
        <button type="button" class="text-btn" @click="loadModels">重试</button></p>
      <p v-else-if="!modelsLoading && !models.length" class="panel-note" role="status">
        当前{{ mode === 'HIGH_SPEED' ? '高速模式' : '特价模式' }}暂无本账户可用的视频模型，可在顶部查看其他生成模式。
      </p>
      <div class="video-select-field">
        <span>生成方式</span>
        <ComposerSelect v-model="firstFrame" variant="field" label="生成方式" :options="generationOptions"
          :disabled="Boolean(work)" />
      </div>
      <img v-if="frameUrl" class="first-frame" :src="frameUrl" alt="选中的视频首帧">
      <p v-if="frame && model && !model.referenceImageSupported" role="status" class="panel-note">请选择支持图生视频的模型。</p>
      <label>画面与运镜
        <textarea v-model="prompt" rows="4" maxlength="4000"
          placeholder="例如，镜头从瓶身特写缓慢拉远，最后定格品牌名。" :disabled="Boolean(work)" />
      </label>
      <div class="video-select-field">
        <span>输出规格</span>
        <OutputSpecSelect v-model:ratio="ratio" v-model:quality="quality" v-model:duration="duration"
          variant="field" media-type="VIDEO" :ratios="model?.specs?.ratios || []" :qualities="qualities" :durations="videoLengths"
          :native-ratios="model?.specs?.nativeRatios" :first-frame="Boolean(frame)"
          :disabled="modelsLoading || Boolean(work)" />
      </div>
      <CommerceEnhancements v-if="commerceOpen" :commerce="commerce" :owner="owner" :prompt="prompt" :active="active"
        :disabled="Boolean(work)" open-on-mount />
      <p v-if="!modelsLoading && model && !videoSpecAvailable" class="panel-note" role="status">当前规格暂无可用时长，请切换清晰度或模型。</p>
      <p v-if="estimateError" class="form-error" role="status">{{ estimateError }}</p>
      <footer class="video-actions">
        <span v-if="estimatedPoints != null" class="points">预计扣除 {{ formatBalance(estimatedPoints) }}
          <small v-if="estimate?.referenceAnalysisPoints">含图片理解 {{ formatBalance(estimate.referenceAnalysisPoints) }}</small>
          <small v-else-if="estimateLoading && frame" role="status">正在计算图片理解费用…</small>
        </span>
        <span v-else-if="estimateLoading" role="status">正在计算费用…</span>
        <button class="primary-btn" type="submit" :disabled="!canGenerate || Boolean(work)">生成视频</button>
      </footer>
    </form>

    <section v-else-if="section === 'preview'" class="video-panel" aria-label="视频预览">
      <template v-if="selected">
        <header class="preview-heading"><strong>{{ selected.modelName || '视频' }}</strong><span>{{ stageLabel(selected) }}</span></header>
        <p v-if="selected.status === 'FAILED'" class="form-error" role="alert">{{ errorText(selected) }}</p>
        <button v-if="selected.status === 'FAILED'" class="secondary-btn" type="button" :disabled="Boolean(work)"
          @click="emit('feedback', selected)">反馈此问题</button>
        <p v-if="editCard && media(selected) && !selected.videoEditSupported" class="panel-note" role="status">当前视频的模型暂不支持片段修改。</p>
        <template v-if="isEditing">
          <h3>局部修改</h3>
          <VideoSegmentTimeline :key="taskId(selected)" v-model="interval" :src="media(selected)" :poster="poster(selected)" />
          <label>修改要求
            <textarea v-model="instruction" rows="3" maxlength="1000"
              placeholder="说明圈选片段需要改什么，例如把背景换成冰川，保留商品和原运镜。" :disabled="Boolean(work)" />
          </label>
          <p class="panel-note">选择 4 到 12 秒。合成后原视频总时长和音轨保持一致。</p>
          <p v-if="dirty" class="panel-note">请先保存布局，再提交当前视频的修改。</p>
          <button class="primary-btn" type="button" :disabled="dirty || !validRange || !instruction.trim() || Boolean(work)"
            @click="requestQuote('edit')">生成替换片段</button>
        </template>
        <template v-else-if="media(selected)">
          <template v-if="selected.videoEdit">
            <div v-if="candidateOriginal" class="video-tabs" role="group" aria-label="对比原视频和修改结果">
              <button class="secondary-btn" type="button" :aria-pressed="!showOriginal" @click="showOriginal = false">修改结果</button>
              <button class="secondary-btn" type="button" :aria-pressed="showOriginal" @click="showOriginal = true">原视频</button>
            </div>
            <VideoSegmentTimeline :key="showOriginal ? candidateOriginal : media(selected)" :model-value="selected.videoEdit"
              :src="showOriginal ? candidateOriginal : media(selected)" :poster="showOriginal ? undefined : poster(selected)" readonly />
          </template>
          <video v-else :key="media(selected)" :src="media(selected)" :poster="poster(selected)"
            controls playsinline preload="metadata" @error="previewError = true" />
          <p v-if="previewError" class="form-error" role="alert">视频无法播放，作品可能已删除或过期。</p>
          <p v-if="selected.mediaExpiresAt" class="panel-note">保留至 {{ new Date(selected.mediaExpiresAt).toLocaleString('zh-CN') }}</p>
          <p v-if="canApply" class="panel-note">请预览片段两端的衔接。应用后，原视频会留在画布版本记录里。</p>
          <p v-else-if="candidateApplied" class="panel-note">这个版本已应用到画布。</p>
          <p v-else-if="selected.videoEdit && !undoCard" class="panel-note">当前卡片已变更，可单独查看本次生成的视频。</p>
          <p v-if="dirty && (canApply || undoCard)" class="panel-note">请先保存布局，再更换画布里的版本。</p>
          <footer class="video-actions">
            <a class="secondary-btn" :href="media(selected) + '?download=true'" download>下载视频</a>
            <button v-if="canApply" type="button" class="primary-btn" :disabled="dirty || Boolean(work)" @click="changeVersion()">应用修改</button>
            <button v-if="undoCard" type="button" class="secondary-btn" :disabled="dirty || Boolean(work)" @click="changeVersion(true)">恢复上一版本</button>
          </footer>
        </template>
        <p v-else-if="selected.status === 'SUCCEEDED'" role="status" class="panel-note">视频已删除或超过存储时间。</p>
        <footer class="video-actions">
          <button v-if="selected.status === 'QUEUED'" type="button" class="secondary-btn" :disabled="Boolean(work)" @click="cancel">取消排队</button>
          <button v-if="selected.params && !selected.videoEdit && !isEditing" type="button" class="secondary-btn" :disabled="Boolean(work)" @click="reuse(selected)">复用参数</button>
        </footer>
      </template>
      <p v-else class="panel-note">生成后在这里预览视频，也可以从画布或历史记录中选择。</p>
    </section>

    <section v-else class="video-panel" aria-label="项目视频历史">
      <form class="history-filters" @submit.prevent="loadHistory()">
        <ComposerSelect v-model="statusFilter" class="history-status" variant="field" label="按任务状态筛选"
          :options="historyStatuses" @change="loadHistory()" />
        <input v-model="search" type="search" maxlength="160" placeholder="搜索提示词" aria-label="搜索提示词">
        <button type="submit" class="secondary-btn">搜索</button>
      </form>
      <p v-if="historyError" class="form-error" role="alert">{{ historyError }}
        <button type="button" class="text-btn" @click="loadHistory()">重试</button></p>
      <p v-else-if="historyLoading && !list.length" role="status" class="panel-note">正在读取视频任务…</p>
      <p v-else-if="!list.length" class="panel-note">当前项目暂无匹配的视频。</p>
      <ul v-if="list.length" class="video-history">
        <li v-for="item in list" :key="taskId(item)">
          <button type="button" @click="showTask(item)">
            <WorkThumbnail :src="poster(item)" :status="stageLabel(item)" video />
            <span><strong>{{ item.prompt || item.modelName || '视频' }}</strong><small>{{ item.videoEdit ? '局部修改' : item.modelName }}</small></span>
          </button>
        </li>
      </ul>
      <button v-if="cursor" type="button" class="secondary-btn" :disabled="historyLoading" @click="loadHistory(true)">加载更多</button>
    </section>

    <section v-if="quote" class="video-panel quote-card" aria-label="确认视频报价">
      <h3>{{ quoteKind === 'edit' ? '确认片段更改' : '确认生成视频' }}</h3>
      <dl v-if="quote.commerceBreakdown?.length" class="quote-breakdown">
        <dt>视频生成</dt><dd>{{ formatBalance(quote.generationPoints) }}</dd>
        <template v-if="quote.referenceAnalysisPoints">
          <dt>素材分析</dt><dd>{{ formatBalance(quote.referenceAnalysisPoints) }}</dd>
        </template>
        <template v-for="item in quote.commerceBreakdown" :key="item.code">
          <dt>{{ item.label }}</dt><dd>{{ formatBalance(item.points) }}</dd>
        </template>
        <dt><strong>本次总价</strong></dt><dd><strong>{{ formatBalance(quote.points) }}</strong></dd>
      </dl>
      <p v-else>{{ formatBalance(quote.points) }}<template v-if="quote.referenceAnalysisPoints">，含素材分析 {{ formatBalance(quote.referenceAnalysisPoints) }}</template></p>
      <p v-if="quote.adaptationNotice" class="panel-note">{{ quote.adaptationNotice }}</p>
      <p v-if="insufficient" class="form-error" role="status">余额不足。</p>
      <footer class="video-actions">
        <button type="button" class="secondary-btn" :disabled="Boolean(work)" @click="quote = null">返回</button>
        <button type="button" class="primary-btn" :disabled="Boolean(work) || insufficient || (quoteKind === 'create' && commerceBlocked)" @click="confirmQuote">确认提交</button>
      </footer>
    </section>
  </section>
</template>

<style scoped>
.video-workbench,.video-panel { display:grid; gap:12px; min-width:0; }
.video-panel { padding:14px; border:1px solid var(--theme-line); border-radius:14px; background:var(--theme-surface); }
.video-panel h3,.video-panel p { margin:0; }
.video-panel h3 { font-size:15px; }
.video-tabs,.video-actions,.history-filters { display:flex; flex-wrap:wrap; align-items:center; gap:7px; }
.video-tabs button[aria-pressed=true] { background:var(--theme-tint); border-color:var(--theme-accent); }
.video-actions .primary-btn { margin-inline-start:auto; }
.video-panel label, .video-select-field { display:grid; min-width:0; gap:5px; font-size:13px; color:var(--hint); }
.video-panel :is(textarea,input[type=search]) { min-width:0; width:100%; min-height:34px; padding:7px 9px; border:1px solid var(--theme-line); border-radius:7px; background:var(--theme-surface-raised); color:var(--ink); font:inherit; }
.video-panel textarea { resize:vertical; }
.first-frame { width:90px; height:58px; object-fit:cover; border-radius:8px; }
.points small { display:block; font-size:11px; color:var(--hint); }
.preview-heading { display:flex; justify-content:space-between; flex-wrap:wrap; gap:6px; font-size:13px; }
.preview-heading span { color:var(--theme-accent); }
.video-panel > video { width:100%; aspect-ratio:16 / 9; max-height:340px; border-radius:9px; background:#090b12; }
.history-filters .history-status { flex:1 0 95px; }
.history-filters input { flex:2 0 120px; }
.video-history { display:grid; gap:7px; margin:0; padding:0; list-style:none; }
.video-history button { width:100%; display:grid; grid-template-columns:90px minmax(0,1fr); align-items:center; gap:9px; text-align:left; padding:5px; border:1px solid var(--theme-line); border-radius:8px; background:var(--theme-surface-raised); color:var(--ink); cursor:pointer; }
.video-history :deep(.task-thumb) { height:51px; aspect-ratio:16 / 9; border-radius:6px; }
.video-history strong,.video-history small { display:block; overflow:hidden; white-space:nowrap; text-overflow:ellipsis; font-size:12px; }
.video-history small { color:var(--hint); margin-top:4px; }
.quote-card { border-color:var(--theme-accent); }
.quote-breakdown { display:grid; grid-template-columns:minmax(0, 1fr) auto; gap:5px 8px; margin:0; }
.quote-breakdown dd { margin:0; text-align:right; }
</style>
