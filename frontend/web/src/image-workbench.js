import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, onUnmounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { isBalanceAmount } from './balance'
import { imageQualities } from './image-specs'
import { commerceFailureMessage } from './video-commerce'

const taskId = task => task?.id || task?.taskId
const terminalStatuses = new Set(['SUCCEEDED', 'COMPLETED', 'SUCCESS', 'FAILED', 'CANCELED', 'CANCELLED'])
const pending = task => Boolean(task?.status && !terminalStatuses.has(task.status))
const emptyFilter = () => ({ query: '', status: '', model: '' })
const imageFailureMessages = {
  REFERENCE_IMAGE_UNAVAILABLE: '参考图已失效，请重新选图。',
  REFERENCE_MODEL_UNSUPPORTED: '此模型暂不支持所选参考图，请更换模型。',
  PRODUCT_UNDERSTANDING_FAILED: '暂时无法分析参考图，请更换一张清晰的商品图。',
  PROMPT_OPTIMIZATION_FAILED: '暂时无法优化提示词，请稍后重试。',
  REGION_EDIT_SOURCE_INVALID: '原图或选区已不可用，请选择有效版本重新框选。',
  REGION_EDIT_MODEL_UNAVAILABLE: '原生图模型当前无法完成这次修改，请稍后重试。',
  REGION_EDIT_OUTPUT_INVALID: '修改结果与选区不匹配，请重试。原图已保留。',
  MODEL_UNAVAILABLE: '该模型暂不可用，请更换模型。',
  UNSUPPORTED_PARAMETERS: '模型不支持本次规格，请重新选择参数。',
  PROVIDER_RATE_LIMITED: '模型当前繁忙，请稍后重试。',
  PROVIDER_REQUEST_REJECTED: '模型未接受本次请求，请调整提示词或参数。',
  IMAGE_OUTPUT_INVALID: '模型返回的图片暂时无法使用，请稍后重试。',
}

export const imageFailureMessage = task => commerceFailureMessage(task) || imageFailureMessages[task?.errorCode]
  || '本次未生成图片，请调整参数后重试。'

export function imageReferenceInput(reference) {
  if (!reference?.id) return {}
  if (reference.taskId) return { referenceTaskId: reference.taskId, referenceTaskMediaIndex: reference.mediaIndex }
  return reference.projectId
    ? { referenceAssetId: reference.id, referenceAssetProjectId: reference.projectId }
    : { referenceImageId: reference.id }
}

export function useImageWorkbench({ active, projectId, owner, mode, model, quality, reference, prompt, tasks, optimizationEnabled,
  refreshWallet, sessionExpired }) {
  const tab = ref('preview')
  const selectedTask = shallowRef(null)
  const mediaSelection = shallowRef(null)
  const history = shallowRef([])
  const historyModels = shallowRef([])
  const recentPrompts = shallowRef([])
  const historyCursor = ref('')
  const historyLoading = ref(false)
  const historyError = ref('')
  const estimate = shallowRef(null)
  const estimatePending = ref(false)
  const estimateError = ref('')
  const optimizationPrice = ref(null)
  const optimizationBusy = ref(false)
  const optimizationError = ref('')
  const optimizedPrompt = ref('')
  let historyFilter = emptyFilter()
  let historyRequest
  let pricingRequest
  let optimizerRequest

  const projectTasks = computed(() => projectId.value
    ? tasks.value.filter(item => item.type === 'IMAGE' && item.canvasProjectId === projectId.value) : [])
  const task = computed(() => {
    if (selectedTask.value) return tasks.value.find(item => taskId(item) === taskId(selectedTask.value)) || selectedTask.value
    return projectTasks.value.find(pending) || null
  })
  const promptHistory = computed(() => [...new Set([
    ...projectTasks.value.filter(item => item.prompt?.trim()).map(item => item.prompt),
    ...recentPrompts.value,
  ])].slice(0, 12))
  const eta = computed(() => {
    const current = task.value
    if (!pending(current)) return ''
    const now = Date.now()
    const durations = tasks.value.filter(item => item.type === 'IMAGE' && item.status === 'SUCCEEDED'
      && item.modelId === current.modelId && item.mode === current.mode
      && item.params?.ratio === current.params?.ratio && item.params?.quality === current.params?.quality
      && Boolean(item.referenceAssetId || item.referenceImageId) === Boolean(current.referenceAssetId || current.referenceImageId)
      && now - Date.parse(item.completedAt) <= 30 * 86400000)
      .slice(0, 12).map(item => (Date.parse(item.completedAt) - Date.parse(item.createdAt)) / 1000)
      .filter(seconds => seconds > 0).sort((a, b) => a - b)
    if (durations.length < 3) return ''
    const min = Math.max(1, Math.floor(durations[Math.floor((durations.length - 1) * .2)]))
    const max = Math.ceil(durations[Math.ceil((durations.length - 1) * .8)])
    if ((Date.now() - Date.parse(current.createdAt)) / 1000 > max) return ''
    return `相近任务总耗时约 ${min === max ? max : `${min}–${max}`} 秒`
  })

  function showTask(item, mediaIndex = null) {
    selectedTask.value = item
    mediaSelection.value = { index: mediaIndex }
    tab.value = 'preview'
  }

  function updateTask(item) {
    if (taskId(item) === taskId(selectedTask.value)) selectedTask.value = item
    history.value = history.value.map(row => taskId(row) === taskId(item) ? item : row)
  }

  async function loadHistory(append = false) {
    if (!active.value || !owner.value || !projectId.value || (append && (!historyCursor.value || historyLoading.value))) return
    historyRequest?.abort()
    const request = new AbortController()
    historyRequest = request
    historyLoading.value = true
    historyError.value = ''
    const params = new URLSearchParams({ projectId: projectId.value })
    if (historyFilter.query) params.set('q', historyFilter.query)
    if (historyFilter.status) params.set('status', historyFilter.status.toUpperCase())
    if (historyFilter.model) params.set('model', historyFilter.model)
    if (append) params.set('before', historyCursor.value)
    try {
      const result = await call('/generation/image-history?' + params, { signal: request.signal })
      if (request.signal.aborted) return
      const items = result.items || []
      if (append) {
        const ids = new Set(history.value.map(taskId))
        history.value = [...history.value, ...items.filter(item => !ids.has(taskId(item)))]
      } else history.value = items
      if (!append && params.size === 1) recentPrompts.value = items.map(item => item.prompt).filter(value => value?.trim())
      historyModels.value = result.models || []
      historyCursor.value = result.nextCursor || ''
    } catch (error) {
      if (request.signal.aborted) return
      if (error.status === 401) sessionExpired()
      else historyError.value = error.message
    } finally {
      if (!request.signal.aborted) historyLoading.value = false
    }
  }

  function filterHistory(filter) {
    historyFilter = filter
    history.value = []
    historyCursor.value = ''
    return loadHistory()
  }

  async function loadOptimizationPrice() {
    if (!active.value || !owner.value || !optimizationEnabled.value) return
    pricingRequest?.abort()
    const request = new AbortController()
    pricingRequest = request
    optimizationError.value = ''
    try {
      const response = await call('/generation/prompt-pricing', { signal: request.signal })
      if (request.signal.aborted) return
      if (!isBalanceAmount(response?.points)) throw new Error('无法读取提示词优化价格。')
      optimizationPrice.value = response.points
    } catch (error) {
      if (request.signal.aborted) return
      if (error.status === 401) sessionExpired()
      else optimizationError.value = error.message
    }
  }

  async function optimize({ prompt: original, expectedPoints }) {
    if (!active.value || !owner.value || !optimizationEnabled.value || !original.trim()
      || optimizationBusy.value || expectedPoints == null || expectedPoints !== optimizationPrice.value) return
    const account = owner.value
    const project = projectId.value
    const body = { prompt: original.trim(), type: 'IMAGE', expectedPoints }
    const fingerprint = JSON.stringify(body)
    if (optimizerRequest?.fingerprint !== fingerprint) optimizerRequest = { fingerprint, key: randomUuid() }
    const request = optimizerRequest
    optimizationBusy.value = true
    optimizationError.value = ''
    try {
      const result = await call('/generation/prompt-optimize', { method: 'POST', body,
        headers: { 'Idempotency-Key': request.key } })
      if (account !== owner.value || project !== projectId.value || request !== optimizerRequest) return
      if (typeof result?.prompt !== 'string' || !result.prompt.trim()) throw new Error('暂时无法读取优化建议。')
      if (prompt.value.trim() === body.prompt) optimizedPrompt.value = result.prompt
      optimizerRequest = undefined
      void refreshWallet()
    } catch (error) {
      if (account !== owner.value || project !== projectId.value || request !== optimizerRequest) return
      if (error.status === 401) sessionExpired()
      else {
        if (error.code === 'PROMPT_REQUEST_FAILED'
          || (error.status >= 400 && error.status < 500 && error.code !== 'PROMPT_REQUEST_IN_PROGRESS')) optimizerRequest = undefined
        if (error.code === 'PROMPT_PRICE_CHANGED') await loadOptimizationPrice()
        optimizationError.value = error.message
      }
    } finally {
      if (account === owner.value && project === projectId.value && (!optimizerRequest || request === optimizerRequest)) {
        optimizationBusy.value = false
      }
    }
  }

  watch([active, owner, projectId, mode, model, quality, reference],
    ([visible, account, , generationMode, selectedModel, selectedQuality, selectedReference], _, onCleanup) => {
      estimate.value = null
      estimateError.value = ''
      estimatePending.value = Boolean(visible && account && selectedModel?.id && selectedReference?.id
        && imageQualities(selectedModel.specs).includes(selectedQuality))
      if (!estimatePending.value) return
      const request = new AbortController()
      const timer = setTimeout(async () => {
        try {
          const params = new URLSearchParams({ type: 'IMAGE', mode: generationMode,
            modelId: selectedModel.id, quality: selectedQuality, ...imageReferenceInput(selectedReference) })
          const result = await call('/generation/pricing?' + params, { signal: request.signal })
          if (!request.signal.aborted) estimate.value = result
        } catch (error) {
          if (request.signal.aborted) return
          if (error.status === 401) sessionExpired()
          else estimateError.value = error.message
        } finally {
          if (!request.signal.aborted) estimatePending.value = false
        }
      }, 170)
      onCleanup(() => { clearTimeout(timer); request.abort() })
    }, { immediate: true })

  watch([owner, projectId], () => {
    historyRequest?.abort()
    pricingRequest?.abort()
    optimizationPrice.value = null
    optimizationBusy.value = false
    optimizationError.value = ''
    optimizerRequest = undefined
    selectedTask.value = null
    mediaSelection.value = null
    history.value = []
    historyModels.value = []
    recentPrompts.value = []
    historyCursor.value = ''
    historyLoading.value = false
    historyError.value = ''
    historyFilter = emptyFilter()
    tab.value = 'preview'
    optimizedPrompt.value = ''
  }, { flush: 'sync' })
  watch([active, owner, optimizationEnabled, projectId], ([visible, account, enabled]) => {
    if (visible && account && enabled) void loadOptimizationPrice()
    else pricingRequest?.abort()
  }, { immediate: true })
  watch([active, owner, tab, projectId], ([visible, account, selectedTab, project], [wasVisible, previousOwner, , previousProject]) => {
    if (visible && account && (selectedTab === 'history' || !wasVisible || account !== previousOwner
      || project !== previousProject)) void loadHistory()
    else if (!visible) {
      historyRequest?.abort()
      historyFilter = emptyFilter()
      historyLoading.value = false
      history.value = []
      historyCursor.value = ''
    }
  })
  watch(prompt, () => { optimizedPrompt.value = '' })
  watch([active, projectTasks], ([visible, rows]) => {
    if (visible && !selectedTask.value) selectedTask.value = rows.find(pending) || null
  }, { immediate: true })
  watch(projectTasks, (next, previous) => {
    if (active.value && tab.value === 'history' && previous.some(old => pending(old)
      && next.some(row => taskId(row) === taskId(old) && !pending(row)))) void loadHistory()
  })
  onUnmounted(() => {
    historyRequest?.abort()
    pricingRequest?.abort()
    optimizerRequest = undefined
  })

  return { tab, task, mediaSelection, history, historyModels, historyCursor, historyLoading, historyError, estimate, estimatePending,
    estimateError, optimizationPrice, optimizationBusy, optimizationError, optimizedPrompt, promptHistory, eta,
    showTask, updateTask, loadHistory, filterHistory, loadOptimizationPrice, optimize }
}
