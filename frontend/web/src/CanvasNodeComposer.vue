<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { exceedsBalance, formatBalance } from './balance'
import { canvasImageUrl, isCanvasMediaEmpty } from './canvas-images'
import ComposerSelect from './ComposerSelect.vue'
import Icon from './Icon.vue'
import { imagePoints, imageQualities } from './image-specs'
import OutputSpecSelect from './OutputSpecSelect.vue'
import { videoDurations, videoPoints, videoQualities } from './video-specs'

const props = defineProps({
  projectId: { type: String, required: true },
  node: { type: Object, default: null },
  items: { type: Array, default: () => [] },
  edges: { type: Array, default: () => [] },
  versions: { type: Array, default: () => [] },
  anchor: { type: Object, default: null },
  generationMode: { type: String, default: 'ECONOMY' },
  availableCredits: { type: [Number, String], default: null },
  runningTask: { type: Object, default: null },
  disabled: Boolean,
  ensureSaved: { type: Function, required: true },
})

const emit = defineEmits([
  'remove',
  'upload-into-node',
  'add-reference-upload',
  'add-reference-library',
  'disconnect-edge',
  'update-draft',
  'edit-image',
  'edit-video',
  'open-audio-workbench',
  'open-commerce-workbench',
  'undo-version',
  'task-submitted',
  'session-expired',
])

const infoOpen = ref(false)
const refMenuOpen = ref(false)
const activeDropdown = ref('')
const models = shallowRef([])
const modelsLoading = ref(false)
const modelError = ref('')
const modelId = ref('')
const prompt = ref('')
const ratio = ref('')
const quality = ref('')
const duration = ref(null)
const primaryRefNodeId = ref('')
const estimate = shallowRef(null)
const submitting = ref(false)
const submitError = ref('')

let modelController = null
let pricingController = null
let pricingTimer = 0
const modelCache = new Map()

const isMediaComposable = computed(() => props.node && ['IMAGE', 'VIDEO'].includes(props.node.type))
const isEmptyMedia = computed(() => isCanvasMediaEmpty(props.node))

const nodeById = computed(() => {
  const map = new Map()
  for (const item of props.items) map.set(item.id, item)
  return map
})

const incomingConnections = computed(() => {
  if (!props.node) return []
  return props.edges
    .filter(edge => edge.targetId === props.node.id)
    .map(edge => {
      const source = nodeById.value.get(edge.sourceId)
      if (!source) return null
      const empty = isCanvasMediaEmpty(source) || (source.type === 'TEXT' && !source.text?.trim())
      const url = source.type === 'IMAGE' && !empty
        ? canvasImageUrl(source, props.projectId)
        : source.type === 'VIDEO' && !empty && source.sourceType === 'TASK'
          ? canvasImageUrl(source, props.projectId).replace(/\/media\/\d+$/, '/poster')
          : ''
      return {
        edgeId: edge.id,
        nodeId: source.id,
        type: source.type,
        empty,
        url,
        text: source.text || '',
        label: source.label || defaultTypeLabel(source.type),
        source,
      }
    })
    .filter(Boolean)
})

const imageConnections = computed(() =>
  incomingConnections.value.filter(conn => conn.type === 'IMAGE' && !conn.empty && conn.url),
)

const textConnections = computed(() =>
  incomingConnections.value.filter(conn => conn.type === 'TEXT' && conn.text.trim()),
)

const activeImageReference = computed(() => {
  if (!imageConnections.value.length) return null
  return imageConnections.value.find(item => item.nodeId === primaryRefNodeId.value) || imageConnections.value[0]
})

const fusedPrompt = computed(() => {
  const parts = [
    ...textConnections.value.map(conn => conn.text.trim()),
    prompt.value.trim(),
  ].filter(Boolean)
  return parts.join('\n').slice(0, 4000)
})

const selectedModel = computed(() => models.value.find(item => item.id === modelId.value) || null)

const modelOptions = computed(() => {
  const tierLabels = { BASIC: '基础', PRO: '专业', FLAGSHIP: '旗舰' }
  const needsRef = Boolean(activeImageReference.value)
  return models.value.map(item => ({
    value: item.id,
    label: [
      item.name,
      tierLabels[item.tier],
      needsRef && !item.referenceImageSupported ? '不支持参考图' : '',
    ].filter(Boolean).join(' · '),
    disabled: needsRef && !item.referenceImageSupported,
  }))
})

const qualities = computed(() => {
  if (!selectedModel.value) return []
  return props.node?.type === 'VIDEO'
    ? videoQualities(selectedModel.value.specs)
    : imageQualities(selectedModel.value.specs)
})

const durations = computed(() => {
  if (props.node?.type !== 'VIDEO' || !selectedModel.value) return []
  return videoDurations(selectedModel.value.specs, quality.value)
})

const referenceQueryParams = computed(() => {
  const ref = activeImageReference.value?.source
  if (!ref) return {}
  if (ref.sourceType === 'REFERENCE') return { referenceImageId: ref.sourceId }
  if (ref.sourceType === 'UPLOAD') {
    return { referenceAssetProjectId: props.projectId, referenceAssetId: ref.sourceId }
  }
  if (ref.sourceType === 'TASK') {
    return {
      referenceAssetProjectId: props.projectId,
      referenceTaskId: ref.sourceId,
      referenceTaskMediaIndex: ref.mediaIndex ?? 0,
    }
  }
  return {}
})

const estimatedPoints = computed(() => {
  if (!selectedModel.value) return null
  if (estimate.value?.points != null) return estimate.value.points
  return props.node?.type === 'VIDEO'
    ? videoPoints(selectedModel.value, quality.value, duration.value)
    : imagePoints(selectedModel.value, quality.value)
})

const insufficientCredits = computed(() =>
  estimatedPoints.value != null && exceedsBalance(estimatedPoints.value, props.availableCredits),
)

const canSubmit = computed(() => {
  if (!isMediaComposable.value || props.disabled || submitting.value || props.runningTask) return false
  if (!selectedModel.value || !fusedPrompt.value || !ratio.value || !quality.value) return false
  if (props.node.type === 'VIDEO' && !durations.value.includes(duration.value)) return false
  if (activeImageReference.value && !selectedModel.value.referenceImageSupported) return false
  if (insufficientCredits.value) return false
  return true
})

const quickBarEl = ref(null)

const quickBarStyle = computed(() => {
  const a = props.anchor
  if (!a) return { display: 'none' }
  const barWidth = quickBarEl.value?.offsetWidth || 240
  const centerX = a.left + a.width / 2
  const left = Math.max(12, Math.min(a.viewportWidth - barWidth - 12, centerX - barWidth / 2))
  const top = Math.max(12, Math.min(a.viewportHeight - 120, a.top - 68))
  return {
    left: `${Math.round(left)}px`,
    top: `${Math.round(top)}px`,
  }
})

const composerStyle = computed(() => {
  const a = props.anchor
  if (!a) return { display: 'none' }
  const boxWidth = Math.min(456, Math.max(300, a.viewportWidth - 24))
  const boxHeight = props.node?.type === 'AUDIO' ? 92 : 216
  const centerX = a.left + a.width / 2
  const left = Math.max(12, Math.min(a.viewportWidth - boxWidth - 12, centerX - boxWidth / 2))
  const preferredTop = a.bottom + 14
  const maxTop = Math.max(60, a.viewportHeight - boxHeight - 70)
  const top = preferredTop <= maxTop
    ? Math.max(56, preferredTop)
    : Math.max(56, Math.min(maxTop, a.top - boxHeight - 14))
  return {
    left: `${Math.round(left)}px`,
    top: `${Math.round(top)}px`,
    width: `${Math.round(boxWidth)}px`,
  }
})

function defaultTypeLabel(type) {
  return ({ TEXT: '文本', IMAGE: '图片', VIDEO: '视频', AUDIO: '音频', GROUP: '编组' })[type] || '节点'
}

function uploadActionLabel(type) {
  return ({ IMAGE: '上传图片', VIDEO: '上传视频', AUDIO: '上传音频' })[type] || '上传素材'
}

function syncDraftToParent() {
  if (!props.node || !isMediaComposable.value) return
  emit('update-draft', {
    id: props.node.id,
    draft: {
      ...(props.node.draft || {}),
      prompt: prompt.value || undefined,
      modelId: modelId.value || undefined,
      ratio: ratio.value || undefined,
      quality: quality.value || undefined,
      duration: props.node.type === 'VIDEO' && duration.value != null ? duration.value : undefined,
    },
  })
}

async function loadModelsForNode() {
  modelController?.abort()
  if (!isMediaComposable.value) {
    models.value = []
    return
  }
  const mediaType = props.node.type
  const mode = props.generationMode
  const cacheKey = `${mediaType}:${mode}`
  modelError.value = ''
  if (modelCache.has(cacheKey)) {
    models.value = modelCache.get(cacheKey)
    ensureValidModelAndSpecs()
    return
  }
  const controller = new AbortController()
  modelController = controller
  modelsLoading.value = true
  try {
    const rows = await call(`/generation/models?${new URLSearchParams({ type: mediaType, mode })}`, {
      signal: controller.signal,
    })
    if (controller.signal.aborted) return
    const available = Array.isArray(rows) ? rows.filter(row => row.enabled !== false && row.type === mediaType) : []
    modelCache.set(cacheKey, available)
    models.value = available
    ensureValidModelAndSpecs()
  } catch (err) {
    if (controller.signal.aborted) return
    if (err.status === 401) emit('session-expired')
    else modelError.value = err.message || '无法读取模型列表'
  } finally {
    if (!controller.signal.aborted) modelsLoading.value = false
  }
}

function ensureValidModelAndSpecs() {
  const list = models.value
  if (!list.length) {
    modelId.value = ''
    return
  }
  const needsRef = Boolean(activeImageReference.value)
  let chosen = list.find(item => item.id === modelId.value)
  if (!chosen || (needsRef && !chosen.referenceImageSupported)) {
    chosen = (needsRef && list.find(item => item.referenceImageSupported)) || list[0]
    modelId.value = chosen?.id || ''
  }
  if (!chosen) return
  const ratios = chosen.specs?.ratios || []
  if (!ratios.includes(ratio.value)) {
    ratio.value = chosen.specs?.defaults?.ratio && ratios.includes(chosen.specs.defaults.ratio)
      ? chosen.specs.defaults.ratio
      : (ratios[0] || '')
  }
  const validQualities = props.node?.type === 'VIDEO' ? videoQualities(chosen.specs) : imageQualities(chosen.specs)
  if (!validQualities.includes(quality.value)) {
    quality.value = validQualities[0] || ''
  }
  if (props.node?.type === 'VIDEO') {
    const validDurations = videoDurations(chosen.specs, quality.value)
    if (!validDurations.includes(duration.value)) {
      duration.value = validDurations[0] ?? null
    }
  }
}

function schedulePricingEstimate() {
  clearTimeout(pricingTimer)
  pricingController?.abort()
  estimate.value = null
  if (!isMediaComposable.value || !selectedModel.value || !quality.value) return
  if (activeImageReference.value && !selectedModel.value.referenceImageSupported) return
  if (props.node.type === 'VIDEO' && !durations.value.includes(duration.value)) return

  pricingTimer = window.setTimeout(async () => {
    const refParams = referenceQueryParams.value
    // Skip server pricing probe until unsaved reference assets exist on server; local points still show immediately.
    const controller = new AbortController()
    pricingController = controller
    try {
      const params = new URLSearchParams({
        type: props.node.type,
        mode: props.generationMode,
        modelId: selectedModel.value.id,
        quality: quality.value,
      })
      if (props.node.type === 'VIDEO' && duration.value != null) {
        params.set('duration', String(duration.value))
      }
      for (const [k, v] of Object.entries(refParams)) {
        if (v != null) params.set(k, String(v))
      }
      const res = await call(`/generation/pricing?${params}`, { signal: controller.signal })
      if (!controller.signal.aborted) estimate.value = res
    } catch {
      // Fallback to local spec points until canvas is saved
    }
  }, 180)
}

async function submitGeneration() {
  if (!canSubmit.value || !props.node) return
  submitting.value = true
  submitError.value = ''
  const targetNodeId = props.node.id
  const mediaType = props.node.type
  try {
    // 1. Ensure current nodes & upstream reference nodes are saved to studio_canvas_project
    const savedOk = await props.ensureSaved()
    if (!savedOk) {
      submitting.value = false
      return
    }
    // 2. Request authoritative quote
    const quoteBody = {
      type: mediaType,
      mode: props.generationMode,
      modelId: selectedModel.value.id,
      prompt: fusedPrompt.value,
      params: mediaType === 'VIDEO'
        ? { ratio: ratio.value, quality: quality.value, duration: duration.value, quantity: 1 }
        : { ratio: ratio.value, quality: quality.value, quantity: 1 },
      ...referenceQueryParams.value,
    }
    const quoted = await call('/generation/quotes', { method: 'POST', body: quoteBody })
    if (exceedsBalance(quoted.points, props.availableCredits)) {
      throw new Error(`可用积分不足（需 ${formatBalance(quoted.points)}）`)
    }
    // 3. Submit task bound directly to canvasTargetItemId for in-place delivery
    const task = await call('/generation/tasks', {
      method: 'POST',
      headers: { 'Idempotency-Key': randomUuid() },
      body: {
        quoteId: quoted.quoteId || quoted.id,
        canvasProjectId: props.projectId,
        canvasTargetItemId: targetNodeId,
      },
    })
    emit('task-submitted', { nodeId: targetNodeId, task })
  } catch (err) {
    if (err.status === 401) emit('session-expired')
    else submitError.value = err.message || '提交生成任务失败，请重试'
  } finally {
    submitting.value = false
  }
}

watch(() => props.node?.id, () => {
  infoOpen.value = false
  refMenuOpen.value = false
  activeDropdown.value = ''
  submitError.value = ''
  const draft = props.node?.draft || {}
  prompt.value = draft.prompt || ''
  modelId.value = draft.modelId || ''
  ratio.value = draft.ratio || ''
  quality.value = draft.quality || ''
  duration.value = draft.duration ?? null
  primaryRefNodeId.value = imageConnections.value[0]?.nodeId || ''
  void loadModelsForNode()
}, { immediate: true })

watch(() => props.generationMode, () => {
  void loadModelsForNode()
})

watch(imageConnections, list => {
  if (!list.some(item => item.nodeId === primaryRefNodeId.value)) {
    primaryRefNodeId.value = list[0]?.nodeId || ''
  }
  ensureValidModelAndSpecs()
})

watch([modelId, quality], () => {
  ensureValidModelAndSpecs()
})

watch([prompt, modelId, ratio, quality, duration], () => {
  syncDraftToParent()
  schedulePricingEstimate()
})

watch(referenceQueryParams, () => {
  schedulePricingEstimate()
})

onBeforeUnmount(() => {
  clearTimeout(pricingTimer)
  modelController?.abort()
  pricingController?.abort()
})
</script>

<template>
  <template v-if="node && anchor">
    <!-- Top Floating Quick Action Capsule (Reference Screenshots 2 & 4) -->
    <div ref="quickBarEl" class="node-quick-bar" role="toolbar" aria-label="选中节点快捷操作" :style="quickBarStyle" @pointerdown.stop>
      <button
        type="button"
        class="quick-pill-btn"
        :class="{ 'is-active': infoOpen }"
        @click="infoOpen = !infoOpen"
      >
        <Icon name="info" /> 信息
      </button>

      <button
        v-if="['IMAGE', 'VIDEO', 'AUDIO'].includes(node.type)"
        type="button"
        class="quick-pill-btn"
        :disabled="disabled || Boolean(runningTask)"
        @click="emit('upload-into-node', node)"
      >
        <Icon :name="node.type === 'VIDEO' ? 'video' : node.type === 'AUDIO' ? 'audio' : 'upload'" />
        {{ uploadActionLabel(node.type) }}
      </button>

      <!-- Modal Fine-Edit Triggers (User Answer A2) -->
      <button
        v-if="node.type === 'IMAGE' && !isEmptyMedia"
        type="button"
        class="quick-pill-btn"
        :disabled="disabled || Boolean(runningTask)"
        @click="emit('edit-image', node.id)"
      >
        <Icon name="edit" /> 局部修改
      </button>
      <button
        v-if="node.type === 'IMAGE' && node.sourceType === 'TASK'"
        type="button"
        class="quick-pill-btn"
        :disabled="disabled || Boolean(runningTask)"
        @click="emit('open-commerce-workbench', node)"
      >
        <Icon name="spark" /> 电商增强
      </button>
      <button
        v-if="node.type === 'VIDEO' && node.sourceType === 'TASK'"
        type="button"
        class="quick-pill-btn"
        :disabled="disabled || Boolean(runningTask)"
        @click="emit('edit-video', node)"
      >
        <Icon name="edit" /> 片段修改
      </button>
      <button
        v-if="node.type === 'VIDEO' && node.sourceType === 'TASK'"
        type="button"
        class="quick-pill-btn"
        :disabled="disabled || Boolean(runningTask)"
        @click="emit('open-audio-workbench', node)"
      >
        <Icon name="audio" /> 配音配乐
      </button>

      <button
        type="button"
        class="quick-pill-btn is-danger"
        :disabled="disabled"
        @click="emit('remove', node.id)"
      >
        <Icon name="trash" /> 删除
      </button>

      <!-- Info & Version History Popover -->
      <div v-if="infoOpen" class="node-info-card" role="dialog" aria-label="节点信息">
        <div class="node-info-row">
          <span>节点类型</span>
          <strong>{{ defaultTypeLabel(node.type) }}</strong>
        </div>
        <div class="node-info-row">
          <span>当前状态</span>
          <strong>{{ runningTask ? '生成中' : isEmptyMedia ? '空节点占位' : (node.sourceType === 'UPLOAD' ? '本地上传素材' : node.sourceType === 'TASK' ? 'AI 生成作品' : '就绪') }}</strong>
        </div>
        <div class="node-info-row">
          <span>上游输入连线</span>
          <strong>{{ incomingConnections.length }} 项</strong>
        </div>
        <div v-if="versions.length" class="node-info-versions">
          <span>历史版本（共 {{ versions.length }} 版旧稿可恢复）</span>
          <button
            type="button"
            class="secondary-btn"
            :disabled="disabled || Boolean(runningTask) || node.sourceType !== 'TASK'"
            @click="emit('undo-version', node); infoOpen = false"
          >
            恢复上一版本
          </button>
        </div>
      </div>
    </div>

    <!-- Bottom Anchored Creation Composer (Reference Screenshots 2 & 4) -->
    <section
      v-if="isMediaComposable"
      class="node-anchored-composer"
      :aria-label="`${defaultTypeLabel(node.type)}节点创作控制台`"
      :style="composerStyle"
      @pointerdown.stop
    >
      <!-- 参考内容 Row -->
      <div class="composer-ref-section">
        <div class="composer-ref-header">
          <span class="composer-ref-title">参考内容</span>
          <span v-if="textConnections.length" class="composer-fusion-badge">
            已融合 {{ textConnections.length }} 段上游文案
          </span>
          <span v-if="imageConnections.length > 1" class="composer-fusion-badge">
            点选图片可切换{{ node.type === 'VIDEO' ? '首帧' : '主参考图' }}
          </span>
        </div>

        <div class="composer-ref-chips">
          <div
            v-for="conn in incomingConnections"
            :key="conn.edgeId"
            class="ref-chip"
            :class="{
              'is-primary-ref': activeImageReference?.nodeId === conn.nodeId,
              'is-empty-ref': conn.empty,
            }"
            :title="conn.empty
              ? `${conn.label}（空节点，生成时自动忽略）`
              : conn.type === 'TEXT'
                ? `上游文案：${conn.text.slice(0, 80)}`
                : conn.label"
            @click="conn.type === 'IMAGE' && !conn.empty && (primaryRefNodeId = conn.nodeId)"
          >
            <img v-if="conn.url" :src="conn.url" :alt="conn.label" draggable="false">
            <span v-else class="ref-chip-icon">
              <Icon :name="conn.type === 'VIDEO' ? 'video' : conn.type === 'AUDIO' ? 'audio' : conn.type === 'TEXT' ? 'text' : 'image'" />
            </span>
            <span
              v-if="activeImageReference?.nodeId === conn.nodeId"
              class="ref-chip-role"
            >
              {{ node.type === 'VIDEO' ? '首帧' : '主图' }}
            </span>
            <button
              type="button"
              class="ref-chip-remove"
              :aria-label="`断开参考节点 ${conn.label}`"
              title="断开此连线"
              :disabled="disabled"
              @click.stop="emit('disconnect-edge', conn.edgeId)"
            >
              <Icon name="close" />
            </button>
          </div>

          <!-- + Add Reference Button -->
          <div class="ref-add-wrap">
            <button
              type="button"
              class="ref-add-btn"
              title="添加上游参考节点"
              aria-label="添加参考内容"
              :disabled="disabled || Boolean(runningTask)"
              @click="refMenuOpen = !refMenuOpen"
            >
              <Icon name="plus" />
            </button>
            <div v-if="refMenuOpen" class="ref-add-menu" role="menu">
              <button
                type="button"
                role="menuitem"
                @click="refMenuOpen = false; emit('add-reference-upload', node)"
              >
                <Icon name="upload" /> 上传本地参考图
              </button>
              <button
                type="button"
                role="menuitem"
                @click="refMenuOpen = false; emit('add-reference-library', node)"
              >
                <Icon name="folder" /> 从作品/资产库选择
              </button>
            </div>
          </div>
        </div>
      </div>

      <!-- Prompt Input -->
      <textarea
        v-model="prompt"
        class="composer-prompt"
        rows="2"
        maxlength="4000"
        :disabled="disabled || submitting || Boolean(runningTask)"
        :placeholder="node.type === 'VIDEO'
          ? (textConnections.length ? '补充运镜与动态描述（将与上游文本节点自动合并）…' : '描述要生成的视频内容')
          : (textConnections.length ? '补充画面细节描述（将与上游文本节点自动合并）…' : '描述要生成的图片内容')"
        @keydown.ctrl.enter.prevent="submitGeneration"
        @keydown.meta.enter.prevent="submitGeneration"
      />

      <p v-if="submitError || modelError" class="composer-error" role="alert">
        {{ submitError || modelError }}
      </p>
      <p v-else-if="insufficientCredits" class="composer-error" role="status">
        可用余额不足（预计消耗 {{ formatBalance(estimatedPoints) }}）
      </p>

      <!-- Bottom Spec & Send Controls -->
      <footer class="composer-footer">
        <div class="composer-selectors">
          <ComposerSelect
            v-model="modelId"
            v-model:active-field="activeDropdown"
            field="canvas-node-model"
            label="选择模型"
            icon="cube"
            :options="modelOptions"
            :placeholder="modelsLoading ? '读取模型…' : '选择模型'"
            :disabled="modelsLoading || submitting || Boolean(runningTask)"
          />
          <OutputSpecSelect
            v-model:ratio="ratio"
            v-model:quality="quality"
            v-model:duration="duration"
            v-model:active-field="activeDropdown"
            field="canvas-node-spec"
            :media-type="node.type"
            :ratios="selectedModel?.specs?.ratios || []"
            :native-ratios="selectedModel?.specs?.nativeRatios"
            :first-frame="Boolean(activeImageReference)"
            :qualities="qualities"
            :durations="durations"
            :disabled="modelsLoading || !selectedModel || submitting || Boolean(runningTask)"
          />
        </div>

        <div class="composer-send-group">
          <span v-if="estimatedPoints != null" class="composer-points" title="预计消耗积分">
            {{ formatBalance(estimatedPoints) }}
          </span>
          <button
            type="button"
            class="composer-send-btn"
            :disabled="!canSubmit"
            :aria-label="runningTask ? '节点生成中' : '开始组合生成'"
            :title="runningTask ? '该节点正在生成中' : '生成并回填到当前节点 (Ctrl+Enter)'"
            @click="submitGeneration"
          >
            <Icon name="up" />
          </button>
        </div>
      </footer>
    </section>

    <!-- Audio Node Status Strip (User Answer A3) -->
    <section
      v-else-if="node.type === 'AUDIO'"
      class="node-anchored-composer is-audio-strip"
      aria-label="音频节点说明"
      :style="composerStyle"
      @pointerdown.stop
    >
      <div class="audio-strip-row">
        <div>
          <strong>音频节点（支持 MP3 / WAV 本地上传与连线拓扑）</strong>
          <p>上传音频后可直接在画布内试听并保存工作流连线；AI 配音与音乐生成将在下一阶段接入。</p>
        </div>
        <button
          type="button"
          class="secondary-btn"
          :disabled="disabled"
          @click="emit('upload-into-node', node)"
        >
          <Icon name="upload" /> 上传音频
        </button>
      </div>
    </section>
  </template>
</template>

<style scoped>
.node-quick-bar {
  position: absolute;
  z-index: 20;
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 5px 8px;
  border-radius: 13px;
  border: 1px solid rgba(255, 255, 255, 0.11);
  background: rgba(29, 29, 34, 0.96);
  backdrop-filter: blur(12px);
  box-shadow: 0 12px 30px rgba(0, 0, 0, 0.52);
}

.quick-pill-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 10px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: #e4e8f3;
  font-size: 12px;
  font-weight: 500;
  white-space: nowrap;
}

.quick-pill-btn .icon {
  width: 14.5px;
  height: 14.5px;
}

.quick-pill-btn:hover:not(:disabled),
.quick-pill-btn.is-active {
  background: rgba(255, 255, 255, 0.1);
  color: #fff;
}

.quick-pill-btn.is-danger {
  color: #f87171;
}

.quick-pill-btn.is-danger:hover:not(:disabled) {
  background: rgba(248, 113, 113, 0.16);
  color: #fca5a5;
}

.node-info-card {
  position: absolute;
  top: calc(100% + 8px);
  left: 0;
  min-width: 248px;
  padding: 12px 14px;
  border-radius: 14px;
  border: 1px solid rgba(255, 255, 255, 0.11);
  background: #1d1e24;
  box-shadow: 0 16px 36px rgba(0, 0, 0, 0.58);
  display: grid;
  gap: 8px;
  font-size: 12px;
}

.node-info-row {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  color: #9ba3b5;
}

.node-info-row strong {
  color: #eef1f8;
}

.node-info-versions {
  display: grid;
  gap: 7px;
  padding-top: 8px;
  border-top: 1px solid rgba(255, 255, 255, 0.08);
  color: #9ba3b5;
}

/* Bottom Anchored Composer */
.node-anchored-composer {
  position: absolute;
  z-index: 19;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 14px 16px;
  border-radius: 18px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  background: rgba(27, 27, 31, 0.96);
  backdrop-filter: blur(14px);
  box-shadow: 0 20px 48px rgba(0, 0, 0, 0.62);
}

.composer-ref-section {
  display: grid;
  gap: 7px;
}

.composer-ref-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.composer-ref-title {
  font-size: 11.5px;
  color: #9ba2b2;
  font-weight: 500;
}

.composer-fusion-badge {
  padding: 1px 7px;
  border-radius: 999px;
  background: rgba(96, 165, 250, 0.15);
  color: #93c5fd;
  font-size: 10.5px;
}

.composer-ref-chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.ref-chip {
  position: relative;
  width: 44px;
  height: 44px;
  border-radius: 11px;
  border: 1.5px solid rgba(255, 255, 255, 0.14);
  background: #282930;
  display: grid;
  place-items: center;
  overflow: visible;
  cursor: pointer;
}

.ref-chip.is-primary-ref {
  border-color: #60a5fa;
}

.ref-chip.is-empty-ref {
  border-style: dashed;
  opacity: 0.68;
}

.ref-chip img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  border-radius: 9.5px;
}

.ref-chip-icon {
  color: #b4bccd;
  display: grid;
  place-items: center;
}

.ref-chip-icon .icon {
  width: 18px;
  height: 18px;
}

.ref-chip-role {
  position: absolute;
  left: 3px;
  bottom: 3px;
  padding: 0 4px;
  border-radius: 5px;
  background: rgba(15, 23, 42, 0.86);
  color: #93c5fd;
  font-size: 9.5px;
  line-height: 1.4;
  font-weight: 600;
}

.ref-chip-remove {
  position: absolute;
  top: -5px;
  right: -5px;
  width: 17px;
  height: 17px;
  padding: 0;
  border: 1px solid rgba(255, 255, 255, 0.18);
  border-radius: 999px;
  background: #17181c;
  color: #d6dce8;
  display: grid;
  place-items: center;
  opacity: 0;
  transition: opacity 0.14s ease;
}

.ref-chip:hover .ref-chip-remove,
.ref-chip:focus-within .ref-chip-remove {
  opacity: 1;
}

.ref-chip-remove .icon {
  width: 10px;
  height: 10px;
}

.ref-add-wrap {
  position: relative;
}

.ref-add-btn {
  width: 44px;
  height: 44px;
  border-radius: 11px;
  border: 1px solid rgba(255, 255, 255, 0.12);
  background: #25262c;
  color: #cfd5e2;
  display: grid;
  place-items: center;
}

.ref-add-btn:hover:not(:disabled) {
  background: #2f3038;
  border-color: rgba(255, 255, 255, 0.25);
  color: #fff;
}

.ref-add-btn .icon {
  width: 16px;
  height: 16px;
}

.ref-add-menu {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  z-index: 25;
  min-width: 176px;
  padding: 6px;
  border-radius: 12px;
  border: 1px solid rgba(255, 255, 255, 0.12);
  background: #1d1e24;
  box-shadow: 0 14px 32px rgba(0, 0, 0, 0.55);
  display: grid;
  gap: 3px;
}

.ref-add-menu button {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #e6eaf4;
  font-size: 12px;
  text-align: left;
  white-space: nowrap;
}

.ref-add-menu button:hover {
  background: rgba(255, 255, 255, 0.09);
}

.ref-add-menu .icon {
  width: 15px;
  height: 15px;
}

.composer-prompt {
  width: 100%;
  min-height: 54px;
  max-height: 110px;
  padding: 4px 2px;
  border: 0;
  background: transparent;
  color: #f2f5fc;
  font-size: 13px;
  line-height: 1.55;
  resize: none;
  outline: none;
}

.composer-prompt::placeholder {
  color: #777e8e;
}

.composer-error {
  margin: 0;
  color: #fca5a5;
  font-size: 11.5px;
}

.composer-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 4px;
}

.composer-selectors {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.composer-send-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex: none;
}

.composer-points {
  color: #aeb6c8;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.composer-send-btn {
  width: 36px;
  height: 36px;
  border-radius: 999px;
  border: 0;
  background: #f3f5fb;
  color: #121318;
  display: grid;
  place-items: center;
}

.composer-send-btn .icon {
  width: 17px;
  height: 17px;
  stroke-width: 2.2;
}

.composer-send-btn:disabled {
  background: rgba(255, 255, 255, 0.14);
  color: rgba(255, 255, 255, 0.38);
}

.is-audio-strip {
  padding: 12px 14px;
}

.audio-strip-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.audio-strip-row strong {
  display: block;
  font-size: 12.5px;
  color: #eef1f8;
}

.audio-strip-row p {
  margin: 4px 0 0;
  font-size: 11.5px;
  color: #97a0b3;
  line-height: 1.45;
}
</style>
