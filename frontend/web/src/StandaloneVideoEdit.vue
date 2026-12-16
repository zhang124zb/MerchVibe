<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { exceedsBalance, formatBalance } from './balance'
import VideoSegmentTimeline from './VideoSegmentTimeline.vue'

const props = defineProps({
  task: { type: Object, required: true },
  retryTask: { type: Object, default: null },
  availableCredits: { type: [Number, String], default: null },
})
const emit = defineEmits(['submitted', 'session-expired', 'busy-change', 'cancel'])
const taskId = task => task?.id || task?.taskId
const sourceId = computed(() => taskId(props.task))
const source = computed(() => {
  if (props.task.type !== 'VIDEO' || props.task.status !== 'SUCCEEDED'
    || ['DELETED', 'EXPIRED'].includes(props.task.storageState)) return ''
  const path = '/api/v1/generation/tasks/' + encodeURIComponent(sourceId.value) + '/media/0'
  const urls = props.task.resultUrls?.length ? props.task.resultUrls : [props.task.resultUrl]
  return urls.includes(path) ? path : ''
})
const endpoint = computed(() => '/generation/tasks/' + encodeURIComponent(sourceId.value) + '/video-edit')
const interval = ref({ startMs: 0, endMs: 0 })
const instruction = ref('')
const models = shallowRef([])
const modelId = ref('')
const metadata = shallowRef(null)
const playerReady = ref(false)
const loading = ref(false)
const modelError = ref('')
const mediaError = ref('')
const error = ref('')
const action = ref('')
const quote = shallowRef(null)
const scope = new AbortController()
const modeNames = { ECONOMY: '特价模式', HIGH_SPEED: '高速模式' }
let modelRequest = 0
let draftRevision = 0

const model = computed(() => models.value.find(item => item.id === modelId.value))
const resolvedMode = computed(() => model.value?.mode || metadata.value?.mode || '')
const clipMs = computed(() => interval.value.endMs - interval.value.startMs)
const rangeValid = computed(() => metadata.value && Number.isInteger(interval.value.startMs)
  && Number.isInteger(interval.value.endMs) && interval.value.startMs >= 0
  && interval.value.endMs <= metadata.value.durationMs
  && clipMs.value >= metadata.value.minClipMs - 1 && clipMs.value <= metadata.value.maxClipMs + 1)
const canQuote = computed(() => source.value && playerReady.value && !mediaError.value && rangeValid.value
  && instruction.value.trim() && model.value && modeNames[resolvedMode.value] && !loading.value && !action.value)
const insufficient = computed(() => exceedsBalance(quote.value?.points, props.availableCredits))
const seconds = ms => (ms / 1000).toFixed(2)

watch([interval, instruction, modelId, resolvedMode], () => {
  draftRevision += 1
  quote.value = null
  error.value = ''
}, { flush: 'sync' })
watch(() => action.value === 'submit', value => emit('busy-change', value), { flush: 'sync' })

function handleFailure(problem, target = error) {
  if (scope.signal.aborted || problem.name === 'AbortError') return
  if (problem.status === 401) emit('session-expired')
  else target.value = problem.message || '暂时无法完成本次操作，请稍后重试。'
}

async function loadModels() {
  const request = ++modelRequest
  const original = sourceId.value
  models.value = []
  modelId.value = ''
  metadata.value = null
  playerReady.value = false
  mediaError.value = ''
  modelError.value = ''
  quote.value = null
  if (!source.value) {
    modelError.value = '这条视频已不可用，请从生成记录选择其他作品。'
    return
  }
  loading.value = true
  try {
    const data = await call(endpoint.value + '/models', { signal: scope.signal })
    if (scope.signal.aborted || request !== modelRequest || original !== sourceId.value) return
    const durationMs = Number(data?.durationMs)
    const frameRate = Number(data?.frameRate ?? data?.fps)
    const minClipMs = Number(data?.minClipMs)
    const maxClipMs = Number(data?.maxClipMs)
    if (!(durationMs > 0 && frameRate > 0 && minClipMs > 0 && maxClipMs >= minClipMs)) {
      throw new Error('暂时无法读取原视频信息，请稍后重试。')
    }
    if (durationMs < minClipMs) throw new Error('这条视频短于当前模型支持的最小修改时长。')
    metadata.value = { mode: data.mode, durationMs, frameRate, minClipMs, maxClipMs: Math.min(maxClipMs, durationMs) }
    models.value = (data.items || []).filter(item => item?.id && modeNames[item.mode || data.mode])
    if (!models.value.length) throw new Error('当前没有可用的片段编辑模型，请稍后重试。')
    modelId.value = models.value.find(item => item.id === props.retryTask?.modelId)?.id
      || models.value.find(item => item.id === props.task.modelId)?.id || models.value[0].id
  } catch (problem) {
    if (request === modelRequest) handleFailure(problem, modelError)
  } finally {
    if (request === modelRequest) loading.value = false
  }
}

watch(sourceId, () => {
  const previous = props.retryTask?.videoEdit
  interval.value = previous ? { startMs: previous.startMs, endMs: previous.endMs } : { startMs: 0, endMs: 0 }
  instruction.value = props.retryTask?.prompt || ''
  error.value = ''
  void loadModels()
}, { immediate: true })

function sourceUnavailable() {
  playerReady.value = false
  mediaError.value = '原视频无法播放，请重试或从生成记录选择其他作品。'
  quote.value = null
}

async function requestQuote() {
  if (!canQuote.value) return
  action.value = 'quote'
  error.value = ''
  quote.value = null
  const revision = draftRevision
  const original = sourceId.value
  try {
    const result = await call(endpoint.value + '/quotes', {
      method: 'POST', signal: scope.signal,
      body: { ...interval.value, instruction: instruction.value.trim(), modelId: modelId.value, mode: resolvedMode.value },
    })
    if (scope.signal.aborted || revision !== draftRevision || original !== sourceId.value || !playerReady.value) return
    if (!result?.quoteId && !result?.id) throw new Error('暂时无法获取报价，请重试。')
    if (Number.isInteger(result.startMs) && Number.isInteger(result.endMs)) {
      interval.value = { startMs: result.startMs, endMs: result.endMs }
    }
    quote.value = { ...result, revision: draftRevision, idempotencyKey: randomUuid() }
  } catch (problem) {
    if (revision === draftRevision) handleFailure(problem)
  } finally {
    action.value = ''
  }
}

async function submitEdit() {
  const current = quote.value
  if (!current || action.value || insufficient.value || !playerReady.value || !rangeValid.value) return
  if (current.revision !== draftRevision || (current.expiresAt && Date.parse(current.expiresAt) <= Date.now())) {
    quote.value = null
    error.value = '报价已到期，请重新获取。'
    return
  }
  action.value = 'submit'
  error.value = ''
  let submitted
  try {
    submitted = await call('/generation/tasks', {
      method: 'POST', signal: scope.signal,
      headers: { 'Idempotency-Key': current.idempotencyKey },
      body: { quoteId: current.quoteId || current.id, sessionId: props.task.sessionId || sourceId.value },
    })
    if (!taskId(submitted)) throw new Error('暂时无法确认任务状态，请重试或查看生成记录。')
    quote.value = null
  } catch (problem) {
    handleFailure(problem)
    if (['QUOTE_EXPIRED', 'MODEL_UNAVAILABLE', 'VIDEO_EDIT_SOURCE_UNAVAILABLE', 'CANVAS_VIDEO_MEDIA_UNAVAILABLE',
      'VIDEO_EDIT_INPUT_INVALID', 'VIDEO_EDIT_MODEL_UNAVAILABLE'].includes(problem.code)) quote.value = null
  } finally {
    action.value = ''
  }
  if (taskId(submitted) && !scope.signal.aborted) emit('submitted', submitted)
}

onBeforeUnmount(() => {
  scope.abort()
  emit('busy-change', false)
})
</script>

<template>
  <section class="standalone-video-edit" aria-label="视频局部修改设置">
    <div class="video-edit-layout">
      <div class="video-edit-source">
        <p class="video-edit-source-label">基于：{{ task.prompt || task.modelName || '原视频' }}</p>
        <VideoSegmentTimeline v-if="source && metadata && !modelError" :key="sourceId + ':' + modelRequest"
          v-model="interval" :src="source" :duration-ms="metadata.durationMs" :frame-rate="metadata.frameRate"
          :min-clip-ms="metadata.minClipMs" :max-clip-ms="metadata.maxClipMs" :disabled="loading || !!action"
          @ready="playerReady = true; mediaError = ''" @unavailable="sourceUnavailable" />
        <div v-else class="video-edit-loading" role="status">{{ loading ? '正在读取原视频…' : '原视频暂不可预览' }}</div>
        <p v-if="mediaError" class="form-error" role="alert">{{ mediaError }}
          <button type="button" class="text-btn" :disabled="!!action" @click="loadModels">重试</button>
        </p>
        <p class="video-edit-hint">重做选定时间段的画面，保留原音轨与总时长。原视频和每次修改都会保留在同一会话。</p>
      </div>
      <form class="video-edit-form" @submit.prevent="requestQuote">
        <div class="video-edit-model">
          <label for="video-edit-model">片段编辑模型</label>
          <p v-if="loading" role="status">正在读取模型…</p>
          <p v-else-if="modelError" class="form-error" role="alert">{{ modelError }}
            <button v-if="source" type="button" class="text-btn" :disabled="!!action" @click="loadModels">重试</button>
          </p>
          <template v-else-if="model">
            <select id="video-edit-model" v-model="modelId" :disabled="!!action">
              <option v-for="item in models" :key="item.id" :value="item.id">{{ item.name }}</option>
            </select>
            <small>{{ modeNames[resolvedMode] }} · 支持 {{ seconds(metadata.minClipMs) }}～{{ seconds(metadata.maxClipMs) }} 秒片段</small>
          </template>
        </div>
        <label class="video-edit-instruction">
          <span>修改要求</span>
          <textarea v-model="instruction" rows="5" maxlength="1000" :disabled="loading || !!action"
            placeholder="描述选定片段的镜头、动作或背景变化，以及需要保留的商品细节"></textarea>
        </label>
        <p class="video-edit-range-summary">修改第 {{ seconds(interval.startMs) }}～{{ seconds(interval.endMs) }} 秒，共 {{ seconds(clipMs) }} 秒<template v-if="rangeValid && clipMs < 1999">（不足 2 秒按模型最低 2 秒规格计费）</template>。</p>
        <div v-if="quote" class="video-edit-quote">
          <span>本次费用</span><strong>{{ formatBalance(quote.points) }}</strong>
          <small v-if="quote.referenceAnalysisPoints > 0">
            片段生成 {{ formatBalance(quote.generationPoints) }} · 提示词优化 {{ formatBalance(quote.referenceAnalysisPoints) }}
          </small>
          <small v-if="quote.generatedSeconds">{{ clipMs < 1999 ? `模型最低生成 2 秒，本次按 ${quote.generatedSeconds} 秒计费，成片仅替换所选片段。` : `按 ${quote.generatedSeconds} 秒片段生成计费。` }}</small>
          <small>确认后生成完整的新版本，工作台仅显示修改后的成片。</small>
          <p v-if="insufficient" class="form-error" role="alert">当前余额不足。</p>
          <button class="primary-btn" type="button" :disabled="!!action || insufficient || !playerReady" @click="submitEdit">
            {{ action === 'submit' ? '正在提交…' : '确认生成' }}
          </button>
        </div>
        <button v-else class="primary-btn" type="submit" :disabled="!canQuote">
          {{ action === 'quote' ? '正在报价…' : '获取报价' }}
        </button>
        <button type="button" class="secondary-btn" :disabled="action === 'submit'" @click="emit('cancel')">取消</button>
        <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      </form>
    </div>
  </section>
</template>

<style scoped>
.standalone-video-edit { --theme-surface:#140e22; --theme-surface-raised:#21182f; --theme-accent:#b69cff; --theme-line:var(--button-line); --workspace-bg:#100b1b; min-width:0; }
.video-edit-layout { display:grid; grid-template-columns:minmax(0,1fr) minmax(220px,280px); gap:16px; align-items:start; }
.video-edit-source { display:grid; gap:12px; min-width:0; }
.video-edit-source-label { margin:0; color:var(--hint); font-size:12px; overflow-wrap:anywhere; }
.video-edit-loading { display:grid; place-items:center; min-height:260px; padding:16px; border:1px solid var(--theme-line); border-radius:10px; color:var(--hint); background:var(--workspace-bg); }
.video-edit-hint, .video-edit-range-summary { margin:0; color:var(--hint); font-size:12px; line-height:1.7; }
.video-edit-form { min-width:0; display:grid; gap:12px; padding:12px; border:1px solid var(--theme-line); border-radius:10px; background:var(--theme-surface-raised); }
.video-edit-model { display:grid; gap:6px; min-width:0; }
.video-edit-model label, .video-edit-model small { color:var(--hint); font-size:12px; }
.video-edit-model select { width:100%; min-width:0; padding:9px; border:1px solid var(--theme-line); border-radius:8px; background:var(--workspace-bg); color:var(--ink); font:inherit; }
.video-edit-form .form-error, .video-edit-model p { margin:0; line-height:1.6; }
.video-edit-instruction { display:grid; gap:8px; font-weight:650; }
.video-edit-instruction textarea { width:100%; min-width:0; min-height:130px; padding:9px; resize:vertical; border:1px solid var(--theme-line); border-radius:8px; background:var(--workspace-bg); color:var(--ink); font:inherit; font-weight:400; line-height:1.6; }
.video-edit-quote { display:grid; grid-template-columns:1fr auto; gap:9px; align-items:center; border:1px solid var(--theme-line); border-radius:8px; padding:10px; background:var(--theme-surface); }
.video-edit-quote > small, .video-edit-quote > p, .video-edit-quote > button { grid-column:1 / -1; }
.video-edit-quote > small { color:var(--hint); font-size:12px; line-height:1.6; }
.video-edit-form button { min-width:0; }
@media (max-width:690px) { .video-edit-layout { grid-template-columns:minmax(0,1fr); } .video-edit-loading { min-height:180px; } }
</style>
