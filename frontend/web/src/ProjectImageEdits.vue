<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { exceedsBalance, formatBalance } from './balance'
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { canvasImageUrl } from './canvas-images'
import { imageFailureMessage } from './image-workbench'
import ComposerSelect from './ComposerSelect.vue'
import Icon from './Icon.vue'
import ImageRegionSelection from './ImageRegionSelection.vue'

const props = defineProps({
  projectId: { type: String, required: true },
  item: { type: Object, default: null },
  items: { type: Array, default: () => [] },
  imageVersions: { type: Object, default: () => ({}) },
  openingMode: { type: String, required: true },
  openingModelId: { type: String, default: '' },
  availableCredits: { type: [Number, String], default: null },
  canAdd: Boolean,
  mutateProject: { type: Function, required: true },
})
const emit = defineEmits(['close', 'session-expired', 'submitted', 'settled', 'feedback'])
const dialog = ref(null)
const rect = ref(null)
const instruction = ref('')
const models = shallowRef([])
const modelId = ref('')
const modelLocked = ref(false)
const resolvedMode = ref('')
const loadingModels = ref(Boolean(props.item))
const modelsError = ref('')
const records = shallowRef([])
const activeTaskId = ref('')
const previousSource = shallowRef(null)
const historyLoading = ref(false)
const historyError = ref('')
const error = ref('')
const status = ref('')
const action = ref('')
const quote = shallowRef(null)
const compareView = ref('both')
const compareZoom = ref(false)
const comparison = ref(null)
const activePane = ref(props.item ? 'draft' : 'history')
const missingOriginal = ref(false)
const missingCandidate = ref(false)
const controller = new AbortController()
const endpoint = '/canvas/projects/' + encodeURIComponent(props.projectId) + '/image-edits'
const pendingStatuses = new Set(['QUEUED', 'RUNNING'])
const taskLabels = { QUEUED: '排队中', RUNNING: '正在修改', SUCCEEDED: '可查看', FAILED: '生成失败', CANCELED: '已取消' }
const modeNames = { ECONOMY: '特价模式', HIGH_SPEED: '高速模式' }
const imageLimits = { side: 4096, pixels: 16_777_216 }
let pollingTimer
let submittedTask = null
let modelRequest = 0

const taskId = row => row?.id || row?.taskId
const source = computed(() => canvasImageUrl(props.item, props.projectId))
const model = computed(() => models.value.find(option => option.id === modelId.value))
const modelOptions = computed(() => models.value.map(option => ({ value: option.id, label: option.name })))
const originalModelLocked = computed(() => loadingModels.value ? props.item?.sourceType === 'TASK' : modelLocked.value)
const modelLabel = computed(() => originalModelLocked.value ? '原生图模型' : '生图模型')
const resolvedModeLabel = computed(() => modeNames[resolvedMode.value] || '')
const selectedTask = computed(() => records.value.find(row => taskId(row) === activeTaskId.value))
const candidateUrl = computed(() => selectedTask.value?.status === 'SUCCEEDED'
  && !['DELETED', 'EXPIRED'].includes(selectedTask.value.storageState)
  ? canvasImageUrl({ sourceType: 'TASK', sourceId: taskId(selectedTask.value), mediaIndex: 0 }) : '')
const originalUrl = computed(() => canvasImageUrl(selectedTask.value?.imageEdit || props.item, props.projectId))
const comparedArea = computed(() => selectedTask.value?.imageEdit?.rect)
const comparedWidth = computed(() => comparedArea.value?.imageWidth ? comparedArea.value.imageWidth + 'px' : undefined)
const tooLarge = computed(() => {
  const image = rect.value
  return image && (image.imageWidth > imageLimits.side || image.imageHeight > imageLimits.side
    || image.imageWidth * image.imageHeight > imageLimits.pixels)
})
const canQuote = computed(() => !!props.item && !!rect.value && !tooLarge.value
  && instruction.value.trim() && !!resolvedModeLabel.value && !!model.value && !action.value)
const insufficient = computed(() => exceedsBalance(quote.value?.points, props.availableCredits))
const resultTargetItem = computed(() => props.items.find(card => card.id === selectedTask.value?.imageEdit?.itemId))
const alreadyApplied = computed(() => Boolean(selectedTask.value && resultTargetItem.value
  && resultTargetItem.value.sourceId === taskId(selectedTask.value)))
const appliedEarlier = computed(() => (props.imageVersions[resultTargetItem.value?.id] || [])
  .some(version => version.sourceType === 'TASK' && version.sourceId === taskId(selectedTask.value)))
const canReplace = computed(() => Boolean(resultTargetItem.value && originalUrl.value
  && canvasImageUrl(resultTargetItem.value, props.projectId) === originalUrl.value))
const autoReplace = computed(() => selectedTask.value?.imageEdit?.autoReplace === true)
const canUndo = computed(() => props.item?.sourceType === 'TASK' && !!canvasImageUrl(previousSource.value, props.projectId))
const dateLabel = value => value && Number.isFinite(Date.parse(value))
  ? new Date(value).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' }) : ''
const formattedExpiry = computed(() => dateLabel(selectedTask.value?.mediaExpiresAt))

watch([instruction, rect, modelId, source], () => {
  quote.value = null
  error.value = ''
}, { flush: 'sync' })
watch([originalUrl, candidateUrl], () => {
  missingOriginal.value = false
  missingCandidate.value = false
})
watch([() => props.item?.id, source], loadModels)

function handleFailure(problem, target = error) {
  if (controller.signal.aborted) return
  if (problem.status === 401) {
    dialog.value?.close()
    emit('session-expired')
  }
  else target.value = problem.message
}

async function loadModels() {
  const request = ++modelRequest
  quote.value = null
  models.value = []
  modelLocked.value = false
  modelId.value = ''
  resolvedMode.value = ''
  modelsError.value = ''
  loadingModels.value = Boolean(props.item)
  if (!props.item) return
  const query = new URLSearchParams({ itemId: props.item.id, mode: props.openingMode })
  try {
    const data = await call(endpoint + '/models?' + query, { signal: controller.signal })
    if (request !== modelRequest || controller.signal.aborted) return
    if (!Object.hasOwn(modeNames, data?.mode)) throw new Error('暂时无法确认原图的修改模式。')
    resolvedMode.value = data.mode
    models.value = Array.isArray(data?.items) ? data.items : []
    modelLocked.value = data.modelLocked ?? props.item.sourceType === 'TASK'
    const preferred = !modelLocked.value && models.value.find(option => option.id === props.openingModelId)
    modelId.value = preferred?.id || models.value[0]?.id || ''
  } catch (problem) {
    if (request === modelRequest) handleFailure(problem, modelsError)
  } finally {
    if (request === modelRequest) loadingModels.value = false
  }
}

function scheduleRefresh() {
  clearTimeout(pollingTimer)
  if (!controller.signal.aborted && records.value.some(row => pendingStatuses.has(row.status))) {
    pollingTimer = window.setTimeout(() => void loadHistory(true), 2000)
  }
}

async function loadHistory(background = false) {
  if (historyLoading.value || controller.signal.aborted) return
  historyLoading.value = true
  if (!background) historyError.value = ''
  try {
    const query = props.item ? '?itemId=' + encodeURIComponent(props.item.id) : ''
    const data = await call(endpoint + query, { signal: controller.signal })
    const current = Array.isArray(data?.items) ? data.items : []
    const pending = new Set(records.value.filter(row => pendingStatuses.has(row.status)).map(taskId))
    if (current.some(row => taskId(row) === taskId(submittedTask))) submittedTask = null
    records.value = submittedTask ? [submittedTask, ...current] : current
    previousSource.value = data?.previousSource || null
    historyError.value = ''
    const settled = current.filter(row => pending.has(taskId(row)) && !pendingStatuses.has(row.status))
    if (settled.length) emit('settled', settled)
  } catch (problem) {
    handleFailure(problem, historyError)
  } finally {
    historyLoading.value = false
    scheduleRefresh()
  }
}

function showHistory() {
  activePane.value = 'history'
  error.value = ''
  void loadHistory()
}

function showDraft() {
  activePane.value = 'draft'
  error.value = ''
  status.value = ''
}

function showTask(row) {
  activeTaskId.value = taskId(row)
  compareView.value = 'both'
  compareZoom.value = false
  activePane.value = 'result'
  status.value = ''
  error.value = ''
}

async function requestQuote() {
  if (!canQuote.value) return
  action.value = 'quote'
  error.value = ''
  quote.value = null
  const { id: itemId, sourceType, sourceId, mediaIndex } = props.item
  const request = modelRequest
  try {
    const result = await call(endpoint + '/quotes', {
      method: 'POST', signal: controller.signal,
      body: { itemId, sourceType, sourceId, mediaIndex: sourceType === 'TASK' ? mediaIndex ?? 0 : null,
        rect: rect.value, instruction: instruction.value.trim(), modelId: modelId.value, mode: resolvedMode.value },
    })
    if (request !== modelRequest || controller.signal.aborted) return
    if (!result?.quoteId && !result?.id) throw new Error('报价没有返回任务标识，请重新获取。')
    quote.value = { ...result, idempotencyKey: randomUuid() }
  } catch (problem) {
    if (request === modelRequest) handleFailure(problem)
  } finally {
    action.value = ''
  }
}

async function submitEdit() {
  const quoted = quote.value
  if (!quoted || action.value || insufficient.value) return
  if (quoted.expiresAt && Date.parse(quoted.expiresAt) <= Date.now()) {
    quote.value = null
    error.value = '报价已到期，请重新获取。'
    return
  }
  action.value = 'submit'
  error.value = ''
  try {
    const task = await call('/generation/tasks', {
      method: 'POST', body: { quoteId: quoted.quoteId || quoted.id }, signal: controller.signal,
      headers: { 'Idempotency-Key': quoted.idempotencyKey },
    })
    if (!taskId(task)) throw new Error('暂时无法确认任务状态，请重试或查看局部修改记录。')
    submittedTask = task
    quote.value = null
    records.value = [task, ...records.value.filter(row => taskId(row) !== taskId(task))]
    showTask(task)
    emit('submitted', task)
    if (pendingStatuses.has(task.status)) scheduleRefresh()
    else emit('settled', [task])
  } catch (problem) {
    handleFailure(problem)
  } finally {
    action.value = ''
  }
}

async function applyCandidate(choice) {
  if (action.value || !candidateUrl.value || missingCandidate.value || (choice === 'ADD' && !props.canAdd)) return
  if (choice === 'REPLACE' && !canReplace.value) return
  action.value = choice
  error.value = ''
  status.value = ''
  try {
    await props.mutateProject({ taskId: taskId(selectedTask.value), action: choice })
    status.value = choice === 'REPLACE' ? '已应用到当前卡片。' : '已另存为画布上的新卡片。'
    void loadHistory()
  } catch (problem) {
    handleFailure(problem)
  } finally {
    action.value = ''
  }
}

async function inspectEditedArea() {
  compareZoom.value = true
  await nextTick()
  const rect = comparedArea.value
  if (!rect || !comparison.value) return
  for (const frame of comparison.value.querySelectorAll('.comparison-media')) {
    const image = frame.querySelector('img')
    if (!image?.clientWidth || !image.clientHeight) continue
    frame.scrollLeft = (rect.x + rect.width / 2) * image.clientWidth / rect.imageWidth - frame.clientWidth / 2
    frame.scrollTop = (rect.y + rect.height / 2) * image.clientHeight / rect.imageHeight - frame.clientHeight / 2
  }
}

function formatTaskError(task) {
  const errors = {
    REGION_EDIT_SOURCE_INVALID: '原图已失效，或选区与当前原图不匹配。请重新选图。',
    REGION_EDIT_MODEL_UNAVAILABLE: '生图模型已不可用，或当前模型不支持参考图。',
    REGION_EDIT_OUTPUT_INVALID: '模型返回的图片无法与原图合成。',
    REGION_EDIT_OPTIMIZATION_FAILED: '提示词优化未能完成，请稍后重试。',
    PROVIDER_AUTH_FAILED: '生图模型的访问凭据未通过验证。',
    PROVIDER_BALANCE_UNAVAILABLE: '生图模型的服务额度不足。',
    PROVIDER_SUBMISSION_UNCONFIRMED: '暂时无法确认生图模型的响应。',
  }
  return errors[task?.errorCode] || imageFailureMessage(task)
}

async function undo() {
  if (action.value || !canUndo.value) return
  action.value = 'undo'
  error.value = ''
  status.value = ''
  try {
    await props.mutateProject({ itemId: props.item.id, expectedTaskId: props.item.sourceId })
    status.value = '已恢复上一版本。'
    void loadHistory()
  } catch (problem) {
    handleFailure(problem)
  } finally {
    action.value = ''
  }
}

function close() {
  if (!action.value) dialog.value?.close()
}

onMounted(() => {
  dialog.value?.showModal()
  void loadModels()
  void loadHistory()
})
onUnmounted(() => {
  controller.abort()
  clearTimeout(pollingTimer)
})
</script>

<template>
  <dialog ref="dialog" class="modal edit-dialog" aria-labelledby="image-edit-title" @close="emit('close')" @cancel.prevent="close">
    <header class="modal-head edit-heading">
      <div>
        <h2 id="image-edit-title" class="modal-title">图片局部修改</h2>
        <p v-if="item?.label" class="edit-image-name">{{ item.label }}</p>
      </div>
      <button class="modal-close" type="button" aria-label="关闭局部修改" :disabled="!!action" @click="close">
        <Icon name="close" />
      </button>
    </header>
    <div class="modal-body edit-body">
      <div class="edit-nav">
        <div class="edit-actions" role="group" aria-label="局部修改视图">
          <button v-if="item" type="button" class="secondary-btn" :disabled="!!action"
            :aria-pressed="activePane === 'draft'" @click="showDraft">圈选修改</button>
          <button type="button" class="secondary-btn" :disabled="!!action"
            :aria-pressed="activePane === 'history'" @click="showHistory">修改记录</button>
        </div>
        <button v-if="canUndo" type="button" class="text-btn" :disabled="!!action" @click="undo">
          {{ action === 'undo' ? '正在恢复…' : '恢复上一版本' }}
        </button>
      </div>

      <div v-if="activePane === 'draft' && item" class="edit-layout">
        <ImageRegionSelection v-model="rect" :src="source" :disabled="!!action" />
        <form class="edit-controls" @submit.prevent="requestQuote">
          <label class="edit-field">
            <span>要怎么改</span>
            <textarea v-model="instruction" rows="4" maxlength="1000" :disabled="!!action"
              placeholder="例如，把框中的瓶盖换成哑光金色，保留形状和高光方向。"></textarea>
          </label>
          <div class="edit-field">
            <span>{{ modelLabel }}<template v-if="resolvedModeLabel"> · {{ resolvedModeLabel }}</template></span>
            <ComposerSelect v-model="modelId" variant="field" :label="modelLabel" icon="cube" :options="modelOptions"
              :placeholder="loadingModels ? '正在读取模型…' : '暂无可用模型'" :disabled="originalModelLocked || loadingModels || !!action" />
          </div>
          <p v-if="modelsError" class="edit-message" role="alert">{{ modelsError }} <button class="text-btn" type="button" @click="loadModels">重试</button></p>
          <p v-else-if="!loadingModels && !models.length" class="edit-message" role="status">{{ originalModelLocked
            ? '原生图模型暂不可用，或不支持参考图。' : `${resolvedModeLabel}暂无支持参考图的生图模型。` }}</p>
          <p v-if="tooLarge" class="edit-error" role="alert">原图尺寸过大，最长边支持 {{ imageLimits.side }} px，总像素上限为 {{ imageLimits.pixels.toLocaleString('en-US') }}。</p>
          <div v-if="quote" class="quote-card">
            <strong>{{ formatBalance(quote.points) }}</strong><span>重新生成 1 张图片</span>
            <span v-if="quote.referenceAnalysisPoints > 0">生图 {{ formatBalance(quote.generationPoints) }} · 提示词优化 {{ formatBalance(quote.referenceAnalysisPoints) }}</span>
            <p v-if="insufficient" class="edit-error" role="alert">当前余额不足。</p>
            <button class="primary-btn" type="button" :disabled="!!action || insufficient" @click="submitEdit">
              {{ action === 'submit' ? '正在提交…' : '确认生成' }}
            </button>
          </div>
          <div v-else class="edit-actions quote-action">
            <span v-if="model">生图 {{ formatBalance(model.points) }}</span>
            <button class="primary-btn" type="submit" :disabled="!canQuote">{{ action === 'quote' ? '正在报价…' : '获取报价' }}</button>
          </div>
        </form>
      </div>

      <section v-else-if="activePane === 'history'" class="edit-history" aria-label="局部修改记录">
        <p v-if="historyError" class="edit-error" role="alert">{{ historyError }} <button class="text-btn" type="button" @click="loadHistory()">重试</button></p>
        <p v-if="historyLoading && !records.length" class="edit-message" role="status">正在读取修改记录…</p>
        <p v-else-if="!records.length && !historyError" class="edit-message">暂无局部修改记录。</p>
        <button v-for="row in records" :key="taskId(row)" type="button" class="edit-history-row" @click="showTask(row)">
          <span><strong>{{ row.prompt || row.modelName || '图片局部修改' }}</strong><small>{{ dateLabel(row.createdAt) }}</small></span>
          <span>{{ taskLabels[row.status] || row.status }}</span><Icon name="chevron" />
        </button>
      </section>

      <section v-else-if="selectedTask" class="edit-result" aria-label="局部修改结果">
        <div class="result-caption">
          <strong>{{ taskLabels[selectedTask.status] || selectedTask.status }}</strong>
          <span>{{ selectedTask.prompt }}</span>
        </div>
        <template v-if="selectedTask.status === 'SUCCEEDED'">
          <div class="edit-actions" role="group" aria-label="对比方式">
            <button v-for="([value, label]) in [['both', '并排对比'], ['original', '原图'], ['candidate', '修改后']]" :key="value"
              type="button" class="secondary-btn" :aria-pressed="compareView === value" @click="compareView = value">{{ label }}</button>
            <button v-if="comparedArea" class="secondary-btn" type="button" @click="inspectEditedArea">放大查看选区</button>
            <button v-if="compareZoom" class="text-btn" type="button" @click="compareZoom = false">适应窗口</button>
          </div>
          <div ref="comparison" class="edit-comparison" :class="{ paired: compareView === 'both' }">
            <figure v-if="compareView !== 'candidate'">
              <figcaption>原图</figcaption>
              <div class="comparison-media" :class="{ enlarged: compareZoom }" :tabindex="compareZoom ? 0 : undefined">
                <img v-if="originalUrl && !missingOriginal" :src="originalUrl" alt="修改前的图片"
                  :style="{ width: compareZoom ? comparedWidth : undefined }" @error="missingOriginal = true">
                <p v-else class="edit-message">原图已失效或暂时无法读取。</p>
              </div>
            </figure>
            <figure v-if="compareView !== 'original'">
              <figcaption>修改后</figcaption>
              <div class="comparison-media" :class="{ enlarged: compareZoom }" :tabindex="compareZoom ? 0 : undefined">
                <img v-if="candidateUrl && !missingCandidate" :src="candidateUrl" alt="修改后的图片"
                  :style="{ width: compareZoom ? comparedWidth : undefined }" @error="missingCandidate = true">
                <p v-else class="edit-message">修改后的图片已失效或暂时无法读取。</p>
              </div>
            </figure>
          </div>
          <p v-if="formattedExpiry" class="edit-message">保留至 {{ formattedExpiry }}</p>
          <div class="edit-actions result-actions">
            <span v-if="alreadyApplied" class="edit-message">画布已更新，旁边保留了上一版本。</span>
            <span v-else-if="appliedEarlier" class="edit-message">这张图已保留在画布的历史版本中。</span>
            <button v-else-if="!autoReplace && canReplace" class="primary-btn" type="button"
              :disabled="!!action || !candidateUrl || missingCandidate" @click="applyCandidate('REPLACE')">
              {{ action === 'REPLACE' ? '正在应用…' : '应用到当前卡片' }}
            </button>
            <span v-else-if="canReplace" class="edit-message">正在同步画布。</span>
            <span v-else class="edit-message">原卡片已换图或删除，可另存为新卡片。</span>
            <button v-if="!autoReplace || (!alreadyApplied && !appliedEarlier && !canReplace)" class="secondary-btn" type="button" :disabled="!!action || !candidateUrl || missingCandidate || !canAdd"
              @click="applyCandidate('ADD')">{{ action === 'ADD' ? '正在保存…' : '另存为新卡片' }}</button>
          </div>
        </template>
        <template v-else-if="selectedTask.status === 'FAILED'">
          <p class="edit-error" role="alert">{{ formatTaskError(selectedTask) }} 预留余额已释放。</p>
          <button class="secondary-btn" type="button" :disabled="!!action" @click="emit('feedback', selectedTask)">反馈此问题</button>
        </template>
        <p v-else-if="selectedTask.status === 'CANCELED'" class="edit-message">任务已取消，预留余额已释放。</p>
        <p v-else class="edit-message" role="status">{{ autoReplace
          ? '生成后会更新画布并保留上一版本。你可以先关闭窗口。'
          : '结果会留在此项目的修改记录中。你可以先关闭窗口。' }}</p>
      </section>
      <p v-if="error" class="edit-error" role="alert">{{ error }}</p>
      <p v-if="status" class="edit-message" role="status">{{ status }}</p>
    </div>
  </dialog>
</template>

<style scoped>
.edit-dialog { width: min(1080px, calc(100vw - 28px)); max-height: calc(100dvh - 28px); color: var(--ink);
  border-color: var(--theme-line); background: var(--theme-surface); }
.edit-heading { align-items: center; }
.edit-image-name { margin: 5px 0 0; max-width: 65vw; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--hint); }
.edit-body { display: grid; gap: 15px; }
.edit-nav, .edit-actions, .quote-card { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.edit-nav { justify-content: space-between; padding-bottom: 12px; border-bottom: 1px solid var(--theme-line); }
.edit-actions > [aria-pressed='true'] { color: var(--ink); background: var(--theme-tint); border-color: var(--theme-accent); }
.edit-layout { display: grid; grid-template-columns: minmax(0, 1fr) minmax(224px, 296px); gap: 16px; align-items: start; }
.edit-controls { display: grid; min-width: 0; gap: 12px; padding: 12px; border: 1px solid var(--theme-line);
  border-radius: 10px; background: var(--theme-surface-raised); }
.edit-field { display: grid; gap: 6px; font-weight: 650; }
.edit-field textarea { min-width: 0; width: 100%; padding: 7px; border: 1px solid var(--theme-line); border-radius: 7px;
  background: var(--workspace-bg); color: inherit; font: inherit; }
.edit-field textarea { resize: vertical; min-height: 80px; }
.quote-action, .quote-card { justify-content: space-between; color: var(--hint); }
.quote-card { border-radius: 8px; border: 1px solid var(--theme-line); padding: 8px; background: var(--theme-tint); }
.quote-card .primary-btn, .quote-card .edit-error { width: 100%; }
.quote-card strong { color: var(--ink); }
.edit-history, .edit-result { display: grid; gap: 10px; }
.edit-history-row { display: flex; align-items: center; gap: 8px; width: 100%; min-width: 0; text-align: start; padding: 10px;
  border-radius: 8px; border: 1px solid var(--theme-line); background: var(--theme-surface-raised); color: var(--hint); }
.edit-history-row:hover { border-color: var(--theme-accent); }
.edit-history-row > :first-child { flex: 1; min-width: 0; display: grid; gap: 4px; }
.edit-history-row strong { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--ink); }
.edit-history-row .icon { width: 14px; height: 14px; }
.result-caption { display: grid; gap: 4px; overflow-wrap: anywhere; }
.result-caption span, .edit-message { color: var(--hint); }
.edit-error { color: #ffd79a; }
.edit-message, .edit-error { margin: 0; line-height: 1.5; overflow-wrap: anywhere; }
.edit-comparison { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; }
.edit-comparison.paired { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.edit-comparison figure { min-width: 0; margin: 0; padding: 8px; border: 1px solid var(--theme-line);
  border-radius: 10px; background: var(--workspace-bg); }
.edit-comparison figcaption { margin-bottom: 6px; color: var(--hint); }
.edit-comparison img { display: block; width: 100%; max-height: 54dvh; object-fit: contain; border-radius: 6px; }
.comparison-media.enlarged { max-height: 54dvh; overflow: auto; }
.comparison-media.enlarged img { max-width: none; max-height: none; }
@media (max-width: 690px) {
  .edit-layout { grid-template-columns: minmax(0, 1fr); }
  .edit-heading, .edit-body { padding-inline: 12px; }
}
</style>
