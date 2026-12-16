<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { exceedsBalance, formatBalance } from './balance'
import ImageRegionSelection from './ImageRegionSelection.vue'

const props = defineProps({
  task: { type: Object, required: true },
  mediaIndex: { type: Number, default: 0 },
  retryTask: { type: Object, default: null },
  availableCredits: { type: [Number, String], default: null },
})
const emit = defineEmits(['submitted', 'session-expired', 'busy-change', 'cancel'])
const taskId = task => task?.id || task?.taskId
const sourceId = computed(() => taskId(props.task))
const source = computed(() => {
  if (props.task.type !== 'IMAGE' || props.task.status !== 'SUCCEEDED'
    || ['DELETED', 'EXPIRED'].includes(props.task.storageState)) return ''
  const path = '/api/v1/generation/tasks/' + encodeURIComponent(sourceId.value) + '/media/' + props.mediaIndex
  const urls = props.task.resultUrls?.length ? props.task.resultUrls : [props.task.resultUrl]
  return urls.includes(path) ? path : ''
})
const endpoint = computed(() => '/generation/tasks/' + encodeURIComponent(sourceId.value) + '/image-edit')
const rect = ref(null)
const instruction = ref('')
const model = shallowRef(null)
const resolvedMode = ref('')
const loading = ref(false)
const modelError = ref('')
const error = ref('')
const action = ref('')
const quote = shallowRef(null)
const scope = new AbortController()
const modeNames = { ECONOMY: '特价模式', HIGH_SPEED: '高速模式' }
let modelRequest = 0
let draftRevision = 0

const tooLarge = computed(() => rect.value && (rect.value.imageWidth > 4096 || rect.value.imageHeight > 4096
  || rect.value.imageWidth * rect.value.imageHeight > 16_777_216))
const canQuote = computed(() => source.value && rect.value?.width > 0 && rect.value?.height > 0
  && !tooLarge.value && instruction.value.trim() && model.value && !loading.value && !action.value)
const insufficient = computed(() => exceedsBalance(quote.value?.points, props.availableCredits))

watch([rect, instruction, model, resolvedMode], () => {
  draftRevision += 1
  quote.value = null
  error.value = ''
}, { flush: 'sync' })
watch(() => action.value === 'submit', value => emit('busy-change', value), { flush: 'sync' })

function handleFailure(problem, target = error) {
  if (scope.signal.aborted) return
  if (problem.status === 401) emit('session-expired')
  else target.value = problem.message || '暂时无法完成本次操作，请稍后重试。'
}

async function loadModel() {
  const request = ++modelRequest
  model.value = null
  resolvedMode.value = ''
  modelError.value = ''
  quote.value = null
  if (!source.value) {
    modelError.value = '这张图片已不可用，请从生成记录选择其他作品。'
    return
  }
  loading.value = true
  try {
    const data = await call(endpoint.value + '/models?mediaIndex=' + props.mediaIndex, { signal: scope.signal })
    if (scope.signal.aborted || request !== modelRequest) return
    const original = data?.items?.[0]
    if (!original?.id || !modeNames[data.mode]) throw new Error('原生图模型当前不可用，请稍后重试。')
    resolvedMode.value = data.mode
    model.value = original
  } catch (problem) {
    if (request === modelRequest) handleFailure(problem, modelError)
  } finally {
    if (request === modelRequest) loading.value = false
  }
}

watch([sourceId, () => props.mediaIndex], () => {
  rect.value = props.retryTask?.imageEdit?.rect ? { ...props.retryTask.imageEdit.rect } : null
  instruction.value = props.retryTask?.prompt || ''
  error.value = ''
  void loadModel()
}, { immediate: true })

async function requestQuote() {
  if (!canQuote.value) return
  action.value = 'quote'
  error.value = ''
  quote.value = null
  const revision = draftRevision
  const original = sourceId.value
  try {
    const result = await call(endpoint.value + '/quotes', {
      method: 'POST',
      signal: scope.signal,
      body: {
        mediaIndex: props.mediaIndex, rect: rect.value, instruction: instruction.value.trim(),
        modelId: model.value.id, mode: resolvedMode.value,
      },
    })
    if (scope.signal.aborted || revision !== draftRevision || original !== sourceId.value) return
    if (!result?.quoteId && !result?.id) throw new Error('暂时无法获取报价，请重试。')
    quote.value = { ...result, revision, idempotencyKey: randomUuid() }
  } catch (problem) {
    if (revision === draftRevision) handleFailure(problem)
  } finally {
    action.value = ''
  }
}

async function submitEdit() {
  const current = quote.value
  if (!current || action.value || insufficient.value) return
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
    if (['QUOTE_EXPIRED', 'MODEL_UNAVAILABLE', 'REGION_EDIT_SOURCE_INVALID', 'IMAGE_EDIT_SOURCE_UNAVAILABLE'].includes(problem.code)) quote.value = null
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
  <section class="standalone-image-edit" aria-label="图片局部修改设置">
    <div class="image-edit-layout">
      <ImageRegionSelection v-model="rect" :src="source" :disabled="loading || !!action" />
      <form class="image-edit-form" @submit.prevent="requestQuote">
        <div class="image-edit-model">
          <span>原生图模型</span>
          <p v-if="loading" role="status">正在读取模型…</p>
          <p v-else-if="modelError" class="form-error" role="alert">{{ modelError }}
            <button v-if="source" type="button" class="text-btn" :disabled="!!action" @click="loadModel">重试</button>
          </p>
          <template v-else-if="model">
            <strong>{{ model.name }}</strong>
            <small>{{ modeNames[resolvedMode] }}</small>
          </template>
        </div>
        <label class="image-edit-instruction">
          <span>修改要求</span>
          <textarea v-model="instruction" rows="5" maxlength="4000" :disabled="loading || !!action"
            placeholder="描述选区内希望调整的内容，并说明需要保留的细节"></textarea>
        </label>
        <p v-if="tooLarge" class="form-error" role="alert">当前图片超出编辑尺寸范围，请选择边长不超过 4096 像素的图片。</p>
        <p v-else class="image-edit-hint">在原图上框选需要修改的区域。</p>
        <div v-if="quote" class="image-edit-quote">
          <span>本次费用</span><strong>{{ formatBalance(quote.points) }}</strong>
          <small v-if="quote.referenceAnalysisPoints > 0">
            生图 {{ formatBalance(quote.generationPoints) }} · 提示词优化 {{ formatBalance(quote.referenceAnalysisPoints) }}
          </small>
          <p v-if="insufficient" class="form-error" role="alert">当前余额不足。</p>
          <button class="primary-btn" type="button" :disabled="!!action || insufficient" @click="submitEdit">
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
.standalone-image-edit {
  --theme-surface: #140e22;
  --theme-surface-raised: #21182f;
  --theme-accent: #b69cff;
  --theme-line: var(--button-line);
  --workspace-bg: #100b1b;
  min-width: 0;
}
.image-edit-layout { display: grid; grid-template-columns: minmax(0, 1fr) minmax(220px, 270px); gap: 16px; align-items: start; }
.image-edit-form { min-width: 0; display: grid; gap: 12px; padding: 12px; border: 1px solid var(--theme-line); border-radius: 10px; background: var(--theme-surface-raised); }
.image-edit-model { display: grid; gap: 5px; overflow-wrap: anywhere; }
.image-edit-model > span, .image-edit-model small, .image-edit-hint { color: var(--hint); font-size: 12px; }
.image-edit-model p, .image-edit-hint, .image-edit-form .form-error { margin: 0; line-height: 1.6; }
.image-edit-instruction { display: grid; gap: 8px; font-weight: 650; }
.image-edit-instruction textarea { width: 100%; min-width: 0; min-height: 120px; padding: 9px; resize: vertical; border: 1px solid var(--theme-line); border-radius: 8px; background: var(--workspace-bg); color: var(--ink); font: inherit; font-weight: 400; line-height: 1.6; }
.image-edit-quote { display: grid; grid-template-columns: 1fr auto; gap: 9px; align-items: center; border: 1px solid var(--theme-line); border-radius: 8px; padding: 10px; background: var(--theme-surface); }
.image-edit-quote > small, .image-edit-quote > p, .image-edit-quote > button { grid-column: 1 / -1; }
.image-edit-quote > small { color: var(--hint); font-size: 12px; line-height: 1.6; }
.image-edit-form button { min-width: 0; }
@media (max-width: 690px) {
  .image-edit-layout { grid-template-columns: minmax(0, 1fr); }
}
</style>
