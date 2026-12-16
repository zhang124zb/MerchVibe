<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { exceedsBalance, formatBalance, isBalanceAmount } from './balance'
import { computed, onUnmounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { canvasImageUrl } from './canvas-images'
import CommerceEnhancements from './CommerceEnhancements.vue'
import ComposerSelect from './ComposerSelect.vue'
import { commerceFailureMessage, useCommerce } from './video-commerce'

const props = defineProps({
  projectId: { type: String, required: true },
  owner: { type: String, required: true },
  type: { type: String, required: true },
  items: { type: Array, required: true },
  preferredItemId: { type: String, default: '' },
  availableCredits: [Number, String],
  dirty: Boolean,
  atCapacity: Boolean,
  parentBusy: Boolean,
})
const emit = defineEmits(['continue-generation', 'save-project', 'submitted', 'completed', 'session-expired', 'view-canvas'])

const selectedId = ref('')
const sourceTask = shallowRef(null)
const sourceError = ref('')
const sourceLoading = ref(false)
const previewError = ref(false)
const error = ref('')
const work = ref('')
const quote = shallowRef(null)
const task = shallowRef(null)
const preview = ref('source')
const aspect = ref(16 / 9)
const captionIndex = ref(0)
const lifetime = new AbortController()
const commerce = useCommerce(computed(() => props.owner), () => emit('session-expired'), props.type)
let pollTimer

const mediaName = computed(() => props.type === 'IMAGE' ? '图片' : '视频')
const sources = computed(() => props.items.filter(item => item.type === props.type && item.sourceType === 'TASK'
  && (item.mediaIndex ?? 0) === 0 && canvasImageUrl(item, props.projectId)))
const choices = computed(() => sources.value.map((item, index) => ({
  value: item.id,
  label: item.imageNames?.[`TASK:${item.sourceId.toLowerCase()}:${item.mediaIndex ?? 0}`] || item.label || (mediaName.value + ' ' + (index + 1)),
  icon: props.type === 'IMAGE' ? 'image' : 'video',
})))
const source = computed(() => sources.value.find(item => item.id === selectedId.value))
const sourceUrl = computed(() => canvasImageUrl(source.value, props.projectId))
const sourceComposed = computed(() => Boolean(sourceTask.value?.params?.commerce))
const sourceUnavailable = computed(() => sourceTask.value && (sourceTask.value.status !== 'SUCCEEDED'
  || ['DELETED', 'EXPIRED'].includes(sourceTask.value.storageState)
  || (sourceTask.value.mediaExpiresAt && Date.parse(sourceTask.value.mediaExpiresAt) <= Date.now())))
const input = computed(() => source.value && commerce.settings.value ? {
  itemId: source.value.id, sourceId: source.value.sourceId, mediaIndex: source.value.mediaIndex ?? 0,
  commerce: commerce.settings.value,
} : null)
const taskPending = computed(() => ['QUEUED', 'RUNNING'].includes(task.value?.status))
const canQuote = computed(() => Boolean(input.value && !commerce.blocked.value && !sourceLoading.value
  && !sourceUnavailable.value && !props.dirty && !props.atCapacity && !props.parentBusy
  && !taskPending.value && !work.value))
const insufficient = computed(() => exceedsBalance(quote.value?.points, props.availableCredits))
const resultUrl = computed(() => task.value?.status === 'SUCCEEDED'
  ? canvasImageUrl({ sourceType: 'TASK', sourceId: task.value.id ?? task.value.taskId, mediaIndex: 0 }, props.projectId) : '')
const status = computed(() => ({
  QUEUED: '等待合成', RUNNING: '正在合成', SUCCEEDED: '增强版已加入画布', FAILED: '合成失败', CANCELED: '已取消',
})[task.value?.status] || '')
const sample = computed(() => preview.value === 'source' && !sourceComposed.value && !previewError.value
  ? commerce.settings.value : null)
const sampleCaption = computed(() => {
  const captions = sample.value?.captions || []
  return captions[Math.min(captionIndex.value, captions.length - 1)] || ''
})

function measureMedia(event) {
  const element = event.currentTarget
  const width = element.videoWidth || element.naturalWidth
  const height = element.videoHeight || element.naturalHeight
  if (width > 0 && height > 0) aspect.value = width / height
}

function updateCaption(event) {
  const { currentTime, duration } = event.currentTarget
  const count = sample.value?.captions?.length || 1
  captionIndex.value = duration > 0 ? Math.min(count - 1, Math.floor(currentTime / duration * count)) : 0
}

function showError(reason) {
  if (lifetime.signal.aborted) return
  if (reason.status === 401) emit('session-expired')
  else if (reason.code === 'COMMERCE_ORIGINAL_UNAVAILABLE') error.value = '这份作品缺少未合成的原素材，请选择原作品卡片或继续生成。'
  else error.value = reason.message
}

function recordTask(result) {
  task.value = result
  if (!['SUCCEEDED', 'FAILED', 'CANCELED'].includes(result.status)) return
  if (result.status === 'SUCCEEDED') {
    preview.value = 'result'
    previewError.value = false
  }
  emit('completed', result)
}

async function pollTask() {
  const id = task.value?.id ?? task.value?.taskId
  if (!id || lifetime.signal.aborted || !taskPending.value) return
  let retry = true
  try {
    const result = await call('/generation/tasks/' + id, { signal: lifetime.signal })
    if (!lifetime.signal.aborted) {
      error.value = ''
      recordTask(result)
    }
  } catch (reason) {
    showError(reason)
    retry = ![401, 404].includes(reason.status)
    if (reason.status === 404 && !lifetime.signal.aborted) task.value = null
  }
  if (retry && taskPending.value && !lifetime.signal.aborted) pollTimer = setTimeout(pollTask, 2500)
}

async function requestQuote() {
  if (!canQuote.value) return
  const snapshot = input.value
  const signal = lifetime.signal
  work.value = 'quote'
  error.value = ''
  try {
    const result = await call('/canvas/projects/' + props.projectId + '/commerce/quotes', {
      method: 'POST', body: snapshot, signal,
    })
    if (!signal.aborted && input.value === snapshot) {
      if (!result?.quoteId || !Array.isArray(result.commerceBreakdown) || !isBalanceAmount(result.points)) {
        throw new Error('无法读取合成报价，请重试。')
      }
      quote.value = { ...result, input: snapshot, key: randomUuid() }
    }
  } catch (reason) {
    showError(reason)
  } finally {
    if (!signal.aborted) work.value = ''
  }
}

async function confirmQuote() {
  const current = quote.value
  if (!current || current.input !== input.value || !canQuote.value || insufficient.value) return
  if (current.expiresAt && Date.parse(current.expiresAt) <= Date.now()) {
    quote.value = null
    error.value = '报价已过期，请重新确认。'
    return
  }
  const signal = lifetime.signal
  work.value = 'submit'
  error.value = ''
  try {
    const result = await call('/generation/tasks', {
      method: 'POST', headers: { 'Idempotency-Key': current.key }, body: { quoteId: current.quoteId }, signal,
    })
    if (signal.aborted) return
    quote.value = null
    emit('submitted', result)
    recordTask(result)
    pollTimer = setTimeout(pollTask, 1200)
  } catch (reason) {
    if (['QUOTE_EXPIRED', 'MODEL_UNAVAILABLE', 'CANVAS_COMMERCE_SOURCE_CHANGED', 'COMMERCE_ORIGINAL_UNAVAILABLE',
      'COMMERCE_LOGO_UNAVAILABLE'].includes(reason.code)) quote.value = null
    showError(reason)
  } finally {
    if (!signal.aborted) work.value = ''
  }
}

watch(sources, rows => {
  if (!rows.some(item => item.id === selectedId.value)) {
    selectedId.value = rows.find(item => item.id === props.preferredItemId)?.id || rows[0]?.id || ''
  }
}, { immediate: true })
watch([selectedId, () => source.value?.sourceId], async ([, sourceId], [, previous], onCleanup) => {
  if (previous && !taskPending.value) {
    task.value = null
    commerce.reset()
  }
  error.value = ''
  sourceTask.value = null
  sourceError.value = ''
  sourceLoading.value = Boolean(sourceId)
  previewError.value = false
  preview.value = 'source'
  aspect.value = 16 / 9
  captionIndex.value = 0
  const request = new AbortController()
  onCleanup(() => request.abort())
  if (!sourceId) return
  try {
    const result = await call('/generation/tasks/' + sourceId, { signal: request.signal })
    if (request.signal.aborted) return
    sourceTask.value = result
    if (result.params?.commerce) commerce.restore(result.params.commerce)
  } catch (reason) {
    if (request.signal.aborted) return
    if (reason.status === 401) emit('session-expired')
    else sourceError.value = reason.message
  } finally {
    if (!request.signal.aborted) sourceLoading.value = false
  }
}, { immediate: true })
watch(input, () => { quote.value = null })
onUnmounted(() => {
  lifetime.abort()
  clearTimeout(pollTimer)
})
</script>

<template>
  <section class="commerce-recompose" :aria-label="mediaName + '电商增强工作台'">
    <div class="recompose-header">
      <h3>重新合成电商增强</h3>
      <button type="button" class="text-btn" :disabled="Boolean(work)" @click="emit('continue-generation')">继续生成{{ mediaName }}</button>
    </div>
    <p v-if="!sources.length" class="panel-note">画布暂无可合成的已生成{{ mediaName }}。生成后可在这里调整电商增强。</p>
    <template v-else>
      <ComposerSelect v-model="selectedId" variant="field" :label="'选择已有' + mediaName" :options="choices"
        :disabled="Boolean(work) || taskPending || commerce.operation.value || parentBusy" />
      <div v-if="resultUrl" class="recompose-switch" role="group" aria-label="对比原素材和增强版">
        <button type="button" class="secondary-btn" :aria-pressed="preview === 'source'"
          @click="preview = 'source'; previewError = false">原素材</button>
        <button type="button" class="secondary-btn" :aria-pressed="preview === 'result'"
          @click="preview = 'result'; previewError = false">增强版</button>
      </div>
      <figure v-if="sourceUrl && !sourceUnavailable" class="recompose-preview">
        <div class="recompose-preview-box" :style="{ '--preview-ratio': aspect }">
          <img v-if="type === 'IMAGE'" class="recompose-media" :key="preview + sourceUrl"
            :src="preview === 'result' && resultUrl ? resultUrl : sourceUrl" :alt="preview === 'result' ? '增强图片' : '原图片'"
            @load="measureMedia" @error="previewError = true">
          <video v-else class="recompose-media" :key="preview + sourceUrl"
            :src="preview === 'result' && resultUrl ? resultUrl : sourceUrl" controls playsinline preload="metadata"
            @loadedmetadata="measureMedia" @timeupdate="updateCaption" @error="previewError = true" />
          <div v-if="sample?.brandText || sample?.logoImageId" aria-hidden="true" class="recompose-brand-sample"
            :data-position="sample.logoPosition" :data-size="sample.logoSize" :data-brand-style="sample.brandStyle || 'BADGE'">
            <img v-if="sample.logoImageId" :src="commerce.draft.logo?.url" alt="">
            <span v-else>{{ sample.brandText }}</span>
          </div>
          <span v-if="sampleCaption" aria-hidden="true" class="recompose-caption-sample" :data-caption-style="sample.captionStyle">{{ sampleCaption }}</span>
        </div>
        <figcaption v-if="sample && (sample.brandText || sample.logoImageId || sampleCaption)">角标与字幕预览</figcaption>
        <figcaption v-else-if="sourceComposed && preview === 'source'">当前素材预览。提交后会根据原始素材重新合成。</figcaption>
      </figure>
      <p v-if="sourceUnavailable" class="form-error" role="status">素材已不可用，请在画布选择其他作品。</p>
      <p v-else-if="previewError" class="panel-note" role="status">浏览器暂时无法播放或显示此次预览。</p>
      <p v-else-if="sourceError" class="form-error" role="alert">{{ sourceError }}</p>

      <CommerceEnhancements :commerce="commerce" :owner="owner" :prompt="sourceTask?.prompt || ''" open-on-mount
        :disabled="Boolean(work) || taskPending || sourceLoading || parentBusy" />
      <p v-if="dirty" class="panel-note">
        请先保存画布布局。
        <button type="button" class="text-btn" :disabled="parentBusy" @click="emit('save-project')">保存布局</button>
      </p>
      <p v-else-if="atCapacity" class="panel-note">画布已满，请移除卡片并保存后再合成。</p>
      <p v-if="error" class="form-error" role="alert">{{ error }}</p>
      <p v-if="task?.status === 'FAILED'" class="form-error" role="alert">
        {{ commerceFailureMessage(task) || '无法合成这个素材，请选择可用的原作品后重试。' }}
      </p>

      <div v-if="status" class="recompose-status">
        <strong role="status">{{ status }}</strong>
        <button v-if="resultUrl" type="button" class="text-btn" @click="emit('view-canvas', task.id ?? task.taskId)">查看画布</button>
      </div>
      <div v-if="quote" class="recompose-quote" aria-label="确认电商增强报价">
        <dl>
          <template v-for="item in quote.commerceBreakdown" :key="item.code">
            <dt>{{ item.label }}</dt><dd>{{ formatBalance(item.points) }}</dd>
          </template>
          <dt><strong>本次合成</strong></dt><dd><strong>{{ formatBalance(quote.points) }}</strong></dd>
        </dl>
        <p v-if="insufficient" class="form-error" role="status">余额不足。</p>
        <div class="recompose-actions">
          <button class="secondary-btn" type="button" :disabled="Boolean(work)" @click="quote = null">返回</button>
          <button class="primary-btn" type="button" :disabled="!canQuote || Boolean(insufficient)" @click="confirmQuote">确认合成</button>
        </div>
      </div>
      <div v-else class="recompose-actions">
        <span v-if="commerce.enabled.value && commerce.surcharge.value !== null" class="recompose-points">预计扣除 {{ formatBalance(commerce.surcharge.value) }}</span>
        <button type="button" class="primary-btn" :disabled="!canQuote" @click="requestQuote">{{ work === 'quote' ? '正在报价…' : '获取合成报价' }}</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.commerce-recompose { display: grid; gap: 12px; min-width: 0; }
.recompose-header, .recompose-switch, .recompose-status, .recompose-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.recompose-header h3 { margin: 0 auto 0 0; font-size: 15px; }
.recompose-status, .recompose-points { color: var(--theme-accent); }
.recompose-switch button[aria-pressed='true'] { background: var(--theme-tint); border-color: var(--theme-accent); }
.recompose-preview { display: grid; justify-items: center; gap: 5px; margin: 0; }
.recompose-preview figcaption { color: var(--hint); font-size: 12px; }
.recompose-preview-box { position: relative; width: min(100%, calc(225px * var(--preview-ratio))); aspect-ratio: var(--preview-ratio); container-type: inline-size; }
.recompose-media { display: block; width: 100%; height: 100%; object-fit: contain; border-radius: 8px; background: var(--theme-surface); }
.recompose-brand-sample { position: absolute; display: grid; align-items: start; width: 24%; height: 13%; pointer-events: none; }
.recompose-brand-sample[data-position^='TOP'] { top: 5%; }
.recompose-brand-sample[data-position^='BOTTOM'] { bottom: 12%; align-items: end; }
.recompose-brand-sample[data-position$='LEFT'] { left: 5%; justify-items: start; }
.recompose-brand-sample[data-position$='RIGHT'] { right: 5%; justify-items: end; }
.recompose-brand-sample[data-size='SMALL'] { width: 16%; height: 8%; }
.recompose-brand-sample[data-size='LARGE'] { width: 34%; height: 18%; }
.recompose-brand-sample img { object-fit: contain; width: 100%; height: 100%; }
.recompose-brand-sample span, .recompose-caption-sample { padding: 2px 5px; border-radius: 4px; overflow-wrap: anywhere; color: white; background: #6637a6e6; font-size: clamp(7px, 4cqw, 14px); }
.recompose-brand-sample[data-brand-style='DARK'] span, .recompose-caption-sample[data-caption-style='CALLOUT'] { background: #141823e3; }
.recompose-brand-sample[data-brand-style='LIGHT'] span { background: #fbf9ffeb; color: #181428; }
.recompose-caption-sample { position: absolute; bottom: 27%; left: 50%; transform: translateX(-50%); width: max-content; max-width: 84%; pointer-events: none; }
.recompose-caption-sample[data-caption-style='OUTLINE'] { background: transparent; text-shadow: 0 0 3px #070911, 0 1px 3px #070911; }
.recompose-actions { justify-content: flex-end; }
.recompose-quote { display: grid; gap: 8px; padding: 10px; border: 1px solid var(--theme-line); border-radius: 8px; }
.recompose-quote dl { display: grid; grid-template-columns: 1fr auto; gap: 5px 8px; margin: 0; font-size: 13px; }
.recompose-quote dd, .commerce-recompose p { margin: 0; }
</style>
