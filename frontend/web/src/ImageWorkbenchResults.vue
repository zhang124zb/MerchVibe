<script setup>
import { qualityLabel, ratioLabel } from './media-specs'
import { computed, nextTick, ref, useId, watch } from 'vue'
import ComposerSelect from './ComposerSelect.vue'
import Icon from './Icon.vue'
import WorkThumbnail from './WorkThumbnail.vue'
import { gallery } from './content'
import { imageFailureMessage } from './image-workbench'

const props = defineProps({
  task: { type: Object, default: null },
  mediaSelection: { type: Object, default: null },
  history: { type: Array, default: () => [] },
  historyLoading: Boolean,
  historyError: { type: String, default: '' },
  historyHasMore: Boolean,
  historyModels: { type: Array, default: () => [] },
  serverHistory: Boolean,
  busy: Boolean,
  sample: { type: Object, default: null },
  eta: { type: String, default: '' },
  signedIn: Boolean,
  describeTask: Function,
  getImageUrls: Function,
  describeRetention: Function,
})
const tab = defineModel('tab', { type: String, default: 'preview' })
const emit = defineEmits(['select', 'reuse', 'cancel', 'refresh', 'login', 'filter', 'loadMore', 'feedback'])
const id = useId()
const tabButtons = ref(null)
const tabs = [
  { value: 'preview', label: '预览', icon: 'image' },
  { value: 'history', label: '历史', icon: 'clock' },
]
const statuses = [
  { value: '', label: '全部状态' }, { value: 'active', label: '进行中' },
  { value: 'SUCCEEDED', label: '已完成' }, { value: 'FAILED', label: '生成失败' },
  { value: 'CANCELED', label: '已取消' },
]
const cropPresets = [
  { value: '800x800', width: 800, height: 800 },
  { value: '750x1000', width: 750, height: 1000 },
  { value: '1080x1920', width: 1080, height: 1920 },
]
const cropOptions = [{ value: '', label: '原始图片' }, ...cropPresets.map(item => ({
  value: item.value, label: `${item.width} × ${item.height}`,
}))]
const query = ref('')
const statusFilter = ref('')
const modelFilter = ref('')
const confirmingCancel = ref(false)
const viewport = ref(null)
const media = ref(null)
const zoom = ref(1)
const pan = ref({ x: 0, y: 0 })
const dimensions = ref(null)
const mediaError = ref(false)
const selectedImage = ref('')
const cropValue = ref('')
const exporting = ref(false)
const exportError = ref('')
let drag = null

const sample = computed(() => props.sample || {
  src: gallery[0].image, title: gallery[0].title, copy: gallery[0].note,
})
const resultUrls = computed(() => imageUrls(props.task))
const resultUrl = computed(() => resultUrls.value.includes(selectedImage.value)
  ? selectedImage.value : resultUrls.value[0] || '')
const crop = computed(() => cropPresets.find(preset => preset.value === cropValue.value))
const active = computed(() => props.task && !terminal(props.task.status))
const status = computed(() => statusFor(props.task))
const retention = computed(() => props.task ? props.describeRetention?.(props.task) || '' : '')
const modelNames = computed(() => [...new Set([
  ...props.historyModels, ...props.history.map(task => task.modelName), modelFilter.value,
].filter(Boolean))].sort((left, right) => left.localeCompare(right, 'zh-CN')))
const modelOptions = computed(() => [{ value: '', label: '全部模型' },
  ...modelNames.value.map(name => ({ value: name, label: name }))])
const historyRows = computed(() => {
  if (props.serverHistory) return props.history
  const text = query.value.trim().toLocaleLowerCase()
  return props.history.filter(task => (!statusFilter.value || statusFilter.value === statusGroup(task.status))
    && (!modelFilter.value || modelFilter.value === task.modelName)
    && (!text || [task.prompt, task.modelName].some(value => value?.toLocaleLowerCase().includes(text))))
})
const phases = ['排队', '生成', '结果处理']
const phaseIndex = computed(() => {
  if (props.task?.status === 'FINALIZING' || props.task?.stage === 'DELIVERING') return 2
  return ['RUNNING', 'RECONCILING', 'SUBMITTED', 'DISPATCHING'].includes(props.task?.status) ? 1 : 0
})

watch([query, statusFilter, modelFilter], ([search, selectedStatus, selectedModel], [previous, oldStatus, oldModel], onCleanup) => {
  if (!props.serverHistory) return
  const filters = { query: search.trim(), status: selectedStatus, model: selectedModel }
  if (search !== previous && selectedStatus === oldStatus && selectedModel === oldModel) {
    const timer = setTimeout(() => emit('filter', filters), 250)
    onCleanup(() => clearTimeout(timer))
  } else emit('filter', filters)
})
watch(() => props.signedIn, signedIn => {
  if (signedIn) return
  query.value = ''
  statusFilter.value = ''
  modelFilter.value = ''
})
watch([() => taskId(props.task), () => props.mediaSelection], () => {
  const index = props.mediaSelection?.index
  selectedImage.value = Number.isSafeInteger(index) ? resultUrls.value.find(url => url.endsWith(`/${index}`)) || '' : ''
}, { immediate: true })
watch([resultUrl, () => taskId(props.task)], () => {
  cropValue.value = ''
  mediaError.value = false
  exportError.value = ''
  dimensions.value = null
  resetZoom()
})
watch(() => props.task?.cancellable, canCancel => {
  if (!canCancel) confirmingCancel.value = false
})
watch(() => taskId(props.task), () => { confirmingCancel.value = false })

function taskId(task) {
  return task?.id || task?.taskId
}

function statusGroup(value) {
  if (['SUCCEEDED', 'SUCCESS', 'COMPLETED'].includes(value)) return 'SUCCEEDED'
  if (['CANCELED', 'CANCELLED'].includes(value)) return 'CANCELED'
  return value === 'FAILED' ? 'FAILED' : 'active'
}

function terminal(value) {
  return statusGroup(value) !== 'active'
}

function statusFor(task) {
  if (!task) return ''
  if (task.status === 'RUNNING' && task.stage === 'DELIVERING') return '结果处理中'
  return props.describeTask?.(task) || statuses.find(item => item.value === statusGroup(task.status))?.label
}

function imageUrls(task) {
  const key = taskId(task)
  if (!key || statusGroup(task.status) !== 'SUCCEEDED') return []
  if (['DELETED', 'EXPIRED'].includes(task.storageState)
      || (task.mediaExpiresAt && Date.parse(task.mediaExpiresAt) <= Date.now())) return []
  const urls = props.getImageUrls?.(task) || (task.resultUrls?.length ? task.resultUrls : [task.resultUrl])
  const prefix = `/api/v1/generation/tasks/${encodeURIComponent(key)}/media/`
  return urls.filter(source => typeof source === 'string' && source.startsWith(prefix) && /^\d+$/.test(source.slice(prefix.length)))
}

function dateLabel(value) {
  const date = new Date(value)
  return value && Number.isFinite(date.valueOf())
    ? date.toLocaleString('zh-CN', { dateStyle: 'short', timeStyle: 'short', hour12: false }) : ''
}

async function switchTab(event, current) {
  const keys = { ArrowLeft: 1 - current, ArrowRight: 1 - current, Home: 0, End: 1 }
  const index = keys[event.key]
  if (index === undefined) return
  event.preventDefault()
  tab.value = tabs[index].value
  await nextTick()
  tabButtons.value?.children[index]?.focus()
}

function selectTask(task) {
  tab.value = 'preview'
  emit('select', task)
}

function cancelTask() {
  if (!props.task?.cancellable || props.busy) return
  emit('cancel', props.task)
  confirmingCancel.value = false
}

function setDimensions(event) {
  const { naturalWidth, naturalHeight } = event.currentTarget
  if (naturalWidth && naturalHeight) dimensions.value = { width: naturalWidth, height: naturalHeight }
}

function clampPan(x, y) {
  if (!viewport.value || !dimensions.value || zoom.value === 1) return { x: 0, y: 0 }
  const { clientWidth: width, clientHeight: height } = viewport.value
  const { width: imageWidth, height: imageHeight } = dimensions.value
  const scale = Math.min(width / imageWidth, height / imageHeight) * zoom.value
  const maxX = Math.max(0, (imageWidth * scale - width) / 2)
  const maxY = Math.max(0, (imageHeight * scale - height) / 2)
  return { x: Math.max(-maxX, Math.min(x, maxX)), y: Math.max(-maxY, Math.min(y, maxY)) }
}

function changeZoom(value) {
  zoom.value = Math.max(1, Math.min(4, value))
  pan.value = clampPan(pan.value.x, pan.value.y)
}

function resetZoom() {
  zoom.value = 1
  pan.value = { x: 0, y: 0 }
  drag = null
}

function startDrag(event) {
  if (zoom.value === 1 || event.button !== 0) return
  drag = { id: event.pointerId, x: event.clientX, y: event.clientY, offset: pan.value }
  event.currentTarget.setPointerCapture(event.pointerId)
}

function moveDrag(event) {
  if (drag?.id !== event.pointerId) return
  pan.value = clampPan(drag.offset.x + event.clientX - drag.x, drag.offset.y + event.clientY - drag.y)
}

function endDrag(event) {
  if (drag?.id === event.pointerId) drag = null
}

function moveWithKeys(event) {
  const direction = { ArrowLeft: [-36, 0], ArrowRight: [36, 0], ArrowUp: [0, -36], ArrowDown: [0, 36] }[event.key]
  if (zoom.value === 1 || !direction) return
  event.preventDefault()
  pan.value = clampPan(pan.value.x + direction[0], pan.value.y + direction[1])
}

async function downloadCrop() {
  const target = crop.value
  const original = media.value
  const source = resultUrl.value
  if (!target || !original || !source || exporting.value) return
  exporting.value = true
  exportError.value = ''
  const key = taskId(props.task)
  try {
    await original.decode()
    const { naturalWidth, naturalHeight } = original
    const scale = Math.max(target.width / naturalWidth, target.height / naturalHeight)
    const cropWidth = target.width / scale
    const cropHeight = target.height / scale
    const canvas = document.createElement('canvas')
    canvas.width = target.width
    canvas.height = target.height
    const context = canvas.getContext('2d')
    context.drawImage(original, (naturalWidth - cropWidth) / 2, (naturalHeight - cropHeight) / 2,
      cropWidth, cropHeight, 0, 0, target.width, target.height)
    const file = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'))
    if (!file) throw new Error('Image export failed')
    if (source !== resultUrl.value) return
    const link = document.createElement('a')
    const url = URL.createObjectURL(file)
    link.href = url
    link.download = `Xingshu-${key}-${target.value}.png`
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  } catch {
    exportError.value = '无法导出所选尺寸，请重试或下载原图。'
  } finally {
    exporting.value = false
  }
}
</script>

<template>
  <section class="workbench-results" aria-label="图片预览与历史">
    <header class="results-header">
      <div ref="tabButtons" class="results-tabs" role="tablist" aria-label="图片输出">
        <button v-for="(item, index) in tabs" :id="`${id}-${item.value}`" :key="item.value" type="button" role="tab"
          :aria-selected="tab === item.value" :aria-controls="`${id}-${item.value}-panel`" :tabindex="tab === item.value ? 0 : -1"
          @click="tab = item.value" @keydown="switchTab($event, index)">
          <Icon :name="item.icon" />{{ item.label }}
        </button>
      </div>
    </header>

    <div v-show="tab === 'preview'" :id="`${id}-preview-panel`" class="preview-panel" role="tabpanel" :aria-labelledby="`${id}-preview`">
      <figure v-if="!task" class="sample-preview">
        <div class="sample-frame">
          <img :src="sample.src" :alt="sample.title" decoding="async">
        </div>
        <figcaption><span>效果示例</span><strong>{{ sample.title }}</strong><p v-if="sample.copy">{{ sample.copy }}</p></figcaption>
      </figure>

      <template v-else>
        <header class="result-heading">
          <div><h2>{{ active ? '当前任务' : '生成结果' }}</h2><p>{{ task.modelName }}<template v-if="task.createdAt"> · {{ dateLabel(task.createdAt) }}</template></p></div>
          <span class="result-status" :data-state="statusGroup(task.status)">{{ status }}</span>
        </header>

        <div v-if="active" class="task-phase" role="status" aria-live="polite">
          <div class="task-phase-icon" aria-hidden="true"><Icon :name="phaseIndex === 0 ? 'clock' : 'spark'" /></div>
          <strong>{{ status }}</strong>
          <span v-if="eta" class="muted">{{ eta }}</span>
          <ol class="phase-steps" aria-label="任务阶段">
            <li v-for="(label, index) in phases" :key="label" :class="{ reached: index <= phaseIndex }"
              :aria-current="index === phaseIndex ? 'step' : undefined"><i></i>{{ label }}</li>
          </ol>
        </div>

        <div v-else-if="resultUrl" class="result-body">
          <div v-if="resultUrls.length > 1" class="image-tools" role="group" aria-label="选择图片结果">
            <button v-for="(url, index) in resultUrls" :key="url" class="category-tab" type="button"
              :class="{ active: resultUrl === url }" :aria-pressed="resultUrl === url" :disabled="exporting"
              @click="selectedImage = url">结果 {{ index + 1 }}</button>
          </div>
          <div class="image-tools">
            <div class="export-label">
              <span>导出尺寸</span>
              <ComposerSelect v-model="cropValue" class="export-select" variant="field" label="导出尺寸" :options="cropOptions"
                :disabled="!dimensions || mediaError || exporting" @change="resetZoom(); exportError = ''" />
            </div>
            <div v-if="!crop" class="zoom-tools" role="group" aria-label="预览缩放">
              <button type="button" aria-label="缩小" :disabled="zoom === 1 || mediaError" @click="changeZoom(zoom - .25)">−</button>
              <button type="button" aria-label="重置缩放" :disabled="mediaError" @click="resetZoom">{{ zoom * 100 }}%</button>
              <button type="button" aria-label="放大" :disabled="zoom === 4 || mediaError" @click="changeZoom(zoom + .25)">+</button>
            </div>
            <span v-else class="muted">居中裁切预览</span>
          </div>

          <div v-if="mediaError" class="result-empty" role="status">图片暂时无法预览，可尝试下载原图。</div>
          <div v-else-if="crop" class="crop-frame" :style="{ '--crop-ratio': `${crop.width} / ${crop.height}`, '--crop-width': `${460 * crop.width / crop.height}px` }">
            <img ref="media" :src="resultUrl" alt="居中裁切预览" @error="mediaError = true">
          </div>
          <div v-else ref="viewport" class="image-viewport" :class="{ enlarged: zoom > 1 }" :tabindex="zoom > 1 ? 0 : undefined"
            :aria-label="zoom > 1 ? '放大的生成图片，可用方向键平移' : undefined" @pointerdown="startDrag" @pointermove="moveDrag"
            @pointerup="endDrag" @pointercancel="endDrag" @lostpointercapture="endDrag" @keydown="moveWithKeys">
            <img ref="media" :key="resultUrl" :src="resultUrl" alt="生成的图片" draggable="false" decoding="async"
              :style="{ transform: `translate(${pan.x}px, ${pan.y}px) scale(${zoom})` }" @load="setDimensions" @error="mediaError = true">
          </div>

          <div class="result-actions">
            <a class="primary-btn" :href="`${resultUrl}?download=true`" download>下载原图</a>
            <button v-if="crop" type="button" class="secondary-btn" :disabled="exporting || mediaError" @click="downloadCrop">
              {{ exporting ? '正在导出…' : '下载此尺寸' }}
            </button>
            <button type="button" class="secondary-btn" :disabled="busy" @click="emit('reuse', task)">复用参数</button>
            <span v-if="dimensions" class="muted">原图 {{ dimensions.width }} × {{ dimensions.height }}</span>
          </div>
          <p v-if="exportError" class="form-error" role="alert">{{ exportError }}</p>
        </div>

        <div v-else class="result-empty" role="status">
          <Icon name="image" />
          <span>{{ statusGroup(task.status) === 'FAILED' ? imageFailureMessage(task)
            : statusGroup(task.status) === 'CANCELED' ? '本次生成已取消。' : retention || '此记录的图片暂时不可预览。' }}</span>
          <button v-if="task.status === 'FAILED'" type="button" class="secondary-btn" :disabled="busy"
            @click="emit('feedback', task)">反馈此问题</button>
          <button type="button" class="secondary-btn" :disabled="busy" @click="emit('reuse', task)">复用参数</button>
        </div>

        <div v-if="task.cancellable" class="cancel-actions">
          <button v-if="!confirmingCancel" type="button" class="secondary-btn" :disabled="busy" @click="confirmingCancel = true">取消任务</button>
          <template v-else>
            <span>取消后释放本次冻结余额。</span>
            <button type="button" class="secondary-btn" :disabled="busy" @click="confirmingCancel = false">继续等待</button>
            <button type="button" class="secondary-btn" :disabled="busy" @click="cancelTask">确认取消</button>
          </template>
        </div>
        <details v-if="task.prompt" class="result-details">
          <summary>查看创作参数</summary>
          <p>{{ task.prompt }}</p>
          <p v-if="task.params?.ratio || task.params?.quality" class="muted">{{ [ratioLabel(task.params.ratio), qualityLabel(task.params.quality)].filter(Boolean).join(' · ') }}</p>
          <p v-if="retention" class="muted">{{ retention }}</p>
        </details>
      </template>
    </div>

    <div v-show="tab === 'history'" :id="`${id}-history-panel`" class="history-panel" role="tabpanel" :aria-labelledby="`${id}-history`">
      <div v-if="!signedIn" class="result-empty">
        <Icon name="folder" /><span>登录后查看生成记录。</span>
        <button type="button" class="secondary-btn" @click="emit('login')">登录</button>
      </div>
      <template v-else>
        <div class="history-filters">
          <label class="history-query"><Icon name="search" /><span class="sr-only">搜索图片记录</span>
            <input v-model="query" type="search" maxlength="160" placeholder="搜索提示词">
          </label>
          <ComposerSelect v-model="statusFilter" variant="field" label="按状态筛选" :options="statuses" />
          <ComposerSelect v-model="modelFilter" variant="field" label="按模型筛选" :options="modelOptions" />
          <button type="button" class="secondary-btn" :disabled="historyLoading || busy" @click="emit('refresh')">刷新</button>
        </div>
        <p v-if="historyError" class="form-error" role="alert">{{ historyError }}</p>
        <p v-if="historyLoading && !historyRows.length" class="result-empty" role="status">正在读取历史…</p>
        <p v-else-if="!historyRows.length && !historyError" class="result-empty">{{ query || statusFilter || modelFilter ? '没有符合条件的图片记录。' : '还没有生成记录。' }}</p>
        <div v-else class="history-cards" :aria-busy="historyLoading">
          <button v-for="entry in historyRows" :key="taskId(entry)" type="button" class="media-card" @click="selectTask(entry)">
            <WorkThumbnail :src="imageUrls(entry)[0]" :status="statusFor(entry)" />
            <span class="media-caption"><strong>{{ entry.prompt || entry.modelName }}</strong>
              <span>{{ entry.modelName }} · {{ dateLabel(entry.createdAt) }}</span></span>
          </button>
        </div>
        <button v-if="historyHasMore" type="button" class="secondary-btn load-more" :disabled="historyLoading" @click="emit('loadMore')">
          {{ historyLoading ? '加载中…' : '加载更多' }}
        </button>
      </template>
    </div>
  </section>
</template>

<style scoped>
.workbench-results { container-type: inline-size; min-width: 0; border: 1px solid var(--theme-line); border-radius: 16px; background: var(--theme-surface); }
.results-header { border-bottom: 1px solid var(--theme-line); padding: 0 18px; }
.results-tabs { display: flex; gap: 18px; }
.results-tabs button { display: flex; gap: 7px; align-items: center; min-height: 54px; padding: 0 4px; border: 0; border-bottom: 2px solid transparent; color: var(--hint); background: none; font-weight: 650; }
.results-tabs button[aria-selected='true'] { border-color: var(--theme-accent); color: var(--ink); }
.results-tabs .icon, .history-query .icon { width: 17px; height: 17px; }
.results-tabs button[aria-selected='true'] .icon { color: var(--theme-accent); }
.preview-panel, .history-panel { padding: clamp(12px, 1.65vw, 22px); }
.sample-preview { margin: 0; }
.sample-frame { display: grid; place-items: center; height: clamp(180px, 29vh, 320px); overflow: hidden; border-radius: 11px; background: #0c141e; }
.sample-frame img { width: 100%; height: 100%; object-fit: cover; }
.sample-preview figcaption { display: grid; grid-template-columns: auto 1fr; align-items: center; gap: 5px 9px; padding: 15px 2px 3px; }
.sample-preview figcaption > span { border-radius: 5px; padding: 3px 6px; background: var(--theme-tint); color: var(--theme-accent); font-size: 11px; }
.sample-preview strong { font-size: 14px; }
.sample-preview p { grid-column: 2; margin: 0; color: var(--hint); }
.result-heading { display: flex; justify-content: space-between; gap: 14px; align-items: flex-start; margin-bottom: 15px; }
.result-heading h2 { margin: 0 0 5px; font-size: 16px; }
.result-heading p { margin: 0; color: var(--hint); overflow-wrap: anywhere; }
.result-status { border-radius: 999px; padding: 4px 8px; background: var(--theme-surface-raised); color: var(--hint); white-space: nowrap; }
.result-status[data-state='active'], .result-status[data-state='SUCCEEDED'] { color: var(--theme-accent); }
.result-status[data-state='FAILED'] { color: #ffb7ba; }
.task-phase, .result-empty { display: grid; place-items: center; align-content: center; gap: 11px; margin: 0; border: 1px solid var(--theme-line); border-radius: 11px; background: var(--workspace-bg); text-align: center; min-height: 210px; padding: 28px 15px; color: var(--hint); }
.task-phase { min-height: clamp(220px, 27vh, 320px); }
.task-phase strong { font-size: 17px; color: var(--ink); }
.task-phase-icon { display: grid; place-items: center; width: 48px; height: 48px; border-radius: 14px; background: var(--theme-tint); color: var(--theme-accent); }
.task-phase-icon .icon { width: 22px; height: 22px; }
.phase-steps { display: flex; justify-content: center; gap: 12px; padding: 0; margin: 12px 0 0; list-style: none; font-size: 12px; }
.phase-steps li { display: flex; align-items: center; gap: 6px; }
.phase-steps i { width: 6px; height: 6px; border-radius: 50%; background: var(--hint); }
.phase-steps .reached { color: var(--theme-accent); }
.phase-steps .reached i { background: var(--theme-accent); }
.cancel-actions, .result-actions { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 12px; }
.muted { color: var(--hint); font-size: 12px; }
.image-tools { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 7px; margin-bottom: 9px; }
.export-label { display: flex; flex-wrap: wrap; align-items: center; gap: 7px; color: var(--hint); }
.export-label .export-select { width: min(144px, 50vw); }
.history-query { min-width: 0; min-height: 33px; padding: 0 8px; border: 1px solid var(--theme-line); border-radius: 7px; color: var(--ink); background: var(--theme-surface-raised); }
.zoom-tools { display: inline-flex; align-items: center; border: 1px solid var(--theme-line); border-radius: 7px; overflow: hidden; }
.zoom-tools button { min-width: 33px; min-height: 32px; border: 0; padding: 0 7px; background: var(--theme-surface-raised); }
.zoom-tools button + button { border-left: 1px solid var(--theme-line); }
.zoom-tools button:hover:not(:disabled) { color: var(--theme-accent); }
.zoom-tools button:disabled { color: var(--hint); opacity: .6; }
.zoom-tools button:focus-visible { outline-offset: -2px; }
.image-viewport, .crop-frame { overflow: hidden; border: 1px solid var(--theme-line); border-radius: 11px; background: #0a1019; }
.image-viewport { height: clamp(220px, 30vh, 340px); }
.image-viewport.enlarged { cursor: grab; touch-action: none; }
.image-viewport.enlarged:active { cursor: grabbing; }
.image-viewport img, .crop-frame img { width: 100%; height: 100%; object-fit: contain; pointer-events: none; user-select: none; }
.crop-frame { width: min(100%, var(--crop-width)); margin-inline: auto; aspect-ratio: var(--crop-ratio); }
.crop-frame img { object-fit: cover; }
.result-details { margin-top: 15px; padding: 10px 0 0; border-top: 1px solid var(--theme-line); }
.result-details summary { color: var(--hint); cursor: pointer; }
.result-details p { margin: 9px 0 0; line-height: 1.55; white-space: pre-wrap; overflow-wrap: anywhere; }
.history-filters { display: grid; grid-template-columns: minmax(135px, 1.25fr) minmax(105px, .55fr) minmax(105px, .7fr) auto; gap: 7px; margin-bottom: 13px; }
.history-query { display: flex; gap: 6px; align-items: center; }
.history-query input { width: 100%; min-width: 0; padding: 0; border: 0; background: none; outline: none; }
.history-query:focus-within { border-color: var(--theme-accent); }
.history-query .icon { color: var(--hint); }
.history-cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(100%, 172px), 1fr)); gap: 10px; }
.history-cards .media-card { width: 100%; }
.load-more { display: flex; margin: 14px auto 0; }
@container (max-width: 485px) {
  .history-filters { grid-template-columns: 1fr 1fr; }
  .history-query { grid-column: 1 / -1; }
}
@media (max-width: 540px) {
  .phase-steps { gap: 8px; }
}
</style>
