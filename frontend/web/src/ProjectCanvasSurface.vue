<script setup>
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import Icon from './Icon.vue'
import {
  canvasAudioUrl,
  canvasImageUrl,
  canvasMediaKey as mediaNameKey,
  isCanvasMediaEmpty,
  isCanvasTextEntryTarget,
  wouldCreateCanvasCycle,
} from './canvas-images'

const props = defineProps({
  items: { type: Array, default: () => [] },
  edges: { type: Array, default: () => [] },
  imageVersions: { type: Object, default: () => ({}) },
  activeTasks: { type: Object, default: () => ({}) },
  selectedId: { type: String, default: '' },
  selectedEdgeId: { type: String, default: '' },
  initialViewport: { type: Object, default: null },
  disabled: Boolean,
  projectId: { type: String, default: '' },
  canUndo: Boolean,
  canRedo: Boolean,
  uploadAvailable: Boolean,
  archiveOpen: Boolean,
  archiveSelection: { type: Set, default: () => new Set() },
})

const emit = defineEmits([
  'select',
  'select-edge',
  'move',
  'resize',
  'create-node',
  'connect',
  'disconnect',
  'edit-text',
  'edit-label',
  'edit-dirty',
  'rename-media',
  'remove',
  'undo',
  'redo',
  'request-upload',
  'file-drop',
  'viewport-change',
  'anchor-change',
  'open-video',
  'toggle-archive-selection',
])

const NODE_DEFAULTS = {
  IMAGE: { width: 268, height: 192, label: '图片', emptyText: '空图片节点', icon: 'image' },
  VIDEO: { width: 268, height: 192, label: '视频', emptyText: '空视频节点', icon: 'video' },
  AUDIO: { width: 268, height: 148, label: '音频', emptyText: '空音频节点', icon: 'audio' },
  TEXT: { width: 268, height: 184, label: '文本', emptyText: '输入文案内容', icon: 'text' },
  GROUP: { width: 540, height: 380, label: '新建编组', emptyText: '', icon: 'group' },
}

const CREATE_OPTIONS = [
  { type: 'TEXT', title: '文本', subtitle: '脚本、广告词、品牌文案', icon: 'text' },
  { type: 'IMAGE', title: '图片', subtitle: '海报、插画、产品图', icon: 'image' },
  { type: 'VIDEO', title: '视频', subtitle: '短片、动态广告、动画', icon: 'video' },
  { type: 'AUDIO', title: '音频', subtitle: '配音、音乐、音效', icon: 'audio' },
  { type: 'GROUP', title: '组', subtitle: '把多个节点归为一组', icon: 'group' },
]

const MAX_POSITION = 100000
const MAX_TEXT_LENGTH = 2000
const MIN_ZOOM = 0.15
const MAX_ZOOM = 2.2
const SNAP_DISTANCE = 32
const directions = { ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1] }

const viewport = ref(null)
const camera = ref({ x: 80, y: 64, zoom: 0.85 })
const toolMode = ref('select') // 'select' | 'pan' | 'eraser'
const gesture = ref(null)
const dragOffsets = shallowRef(null) // Map<id, { x, y }>
const resizeDraft = shallowRef(null) // { id, width, height }
const wireDraft = shallowRef(null) // { fromId, direction: 'out'|'in', worldX, worldY, snapId, blockedId }
const clickLink = shallowRef(null) // { fromId, direction: 'out'|'in', worldX, worldY }
const createMenu = shallowRef(null) // { screenX, screenY, worldX, worldY }
const edgeContextMenu = shallowRef(null) // { edgeId, screenX, screenY }
const shortcutsOpen = ref(false)
const editingTextId = ref('')
const textDraft = ref('')
const editingLabelId = ref('')
const labelDraft = ref('')
const failedImages = ref(new Set())
const fileDragDepth = ref(0)
let originalText = ''
let originalLabel = ''
let viewportSize = null
let erasingActive = false

const stageStyle = computed(() => {
  const { x, y, zoom } = camera.value
  return { transform: `translate3d(${x}px, ${y}px, 0) scale(${zoom})` }
})

const gridStyle = computed(() => {
  const { x, y, zoom } = camera.value
  const minor = Math.max(14, 28 * zoom)
  const major = minor * 5
  return {
    backgroundSize: `${minor}px ${minor}px, ${minor}px ${minor}px, ${major}px ${major}px, ${major}px ${major}px`,
    backgroundPosition: `${x % minor}px ${y % minor}px, ${x % minor}px ${y % minor}px, ${x % major}px ${y % major}px, ${x % major}px ${y % major}px`,
  }
})

const zoomPercent = computed(() => Math.round(camera.value.zoom * 100))
const zoomLabel = computed(() => `${zoomPercent.value}%`)

const groupItems = computed(() => props.items.filter(item => item.type === 'GROUP'))
const nodeItems = computed(() => props.items.filter(item => item.type !== 'GROUP'))
const nodeById = computed(() => {
  const map = new Map()
  for (const item of props.items) map.set(item.id, item)
  return map
})

function nodeDimensions(item) {
  const defaults = NODE_DEFAULTS[item.type] || NODE_DEFAULTS.IMAGE
  if (resizeDraft.value?.id === item.id) {
    return { width: resizeDraft.value.width, height: resizeDraft.value.height }
  }
  return {
    width: item.width || defaults.width,
    height: item.height || defaults.height,
  }
}

function nodeBounds(item) {
  const moved = dragOffsets.value?.get(item.id)
  const { width, height } = nodeDimensions(item)
  return {
    x: moved ? moved.x : item.x,
    y: moved ? moved.y : item.y,
    width,
    height,
  }
}

function positionStyle(bounds) {
  return {
    transform: `translate3d(${bounds.x}px, ${bounds.y}px, 0)`,
    width: `${bounds.width}px`,
    height: `${bounds.height}px`,
  }
}

function portCoordinates(item, side) {
  const bounds = nodeBounds(item)
  return {
    x: side === 'out' ? bounds.x + bounds.width : bounds.x,
    y: bounds.y + bounds.height / 2,
  }
}

function bezierPath(sx, sy, tx, ty) {
  const span = Math.abs(tx - sx)
  const backLoop = tx < sx - 12
  const offset = backLoop
    ? Math.max(96, Math.min(260, span * 0.45 + 90))
    : Math.max(56, Math.min(220, span * 0.48))
  return `M ${sx} ${sy} C ${sx + offset} ${sy}, ${tx - offset} ${ty}, ${tx} ${ty}`
}

const renderedEdges = computed(() => {
  const result = []
  for (const edge of props.edges) {
    const source = nodeById.value.get(edge.sourceId)
    const target = nodeById.value.get(edge.targetId)
    if (!source || !target || source.type === 'GROUP' || target.type === 'GROUP') continue
    const start = portCoordinates(source, 'out')
    const end = portCoordinates(target, 'in')
    const active = props.selectedEdgeId === edge.id
      || props.selectedId === edge.sourceId
      || props.selectedId === edge.targetId
    result.push({
      ...edge,
      sx: start.x,
      sy: start.y,
      tx: end.x,
      ty: end.y,
      path: bezierPath(start.x, start.y, end.x, end.y),
      active,
    })
  }
  return result
})

const activePreviewWire = computed(() => {
  const active = wireDraft.value || clickLink.value
  if (!active) return null
  const originNode = nodeById.value.get(active.fromId)
  if (!originNode) return null
  const originPort = portCoordinates(originNode, active.direction)
  let targetX = active.worldX
  let targetY = active.worldY
  if (active.snapId) {
    const snapNode = nodeById.value.get(active.snapId)
    if (snapNode) {
      const snapPort = portCoordinates(snapNode, active.direction === 'out' ? 'in' : 'out')
      targetX = snapPort.x
      targetY = snapPort.y
    }
  }
  const sx = active.direction === 'out' ? originPort.x : targetX
  const sy = active.direction === 'out' ? originPort.y : targetY
  const tx = active.direction === 'out' ? targetX : originPort.x
  const ty = active.direction === 'out' ? targetY : originPort.y
  return {
    sx,
    sy,
    tx,
    ty,
    path: bezierPath(sx, sy, tx, ty),
    snapped: Boolean(active.snapId),
    blocked: Boolean(active.blockedId),
  }
})

function screenToWorld(clientX, clientY) {
  const rect = viewport.value?.getBoundingClientRect()
  if (!rect) return { x: 0, y: 0, screenX: 0, screenY: 0 }
  const screenX = clientX - rect.left
  const screenY = clientY - rect.top
  return {
    screenX,
    screenY,
    x: (screenX - camera.value.x) / camera.value.zoom,
    y: (screenY - camera.value.y) / camera.value.zoom,
  }
}

function viewportCenterWorld() {
  const width = viewport.value?.clientWidth || 960
  const height = viewport.value?.clientHeight || 640
  return {
    x: boundedPosition((width / 2 - camera.value.x) / camera.value.zoom - 134),
    y: boundedPosition((height / 2 - camera.value.y) / camera.value.zoom - 96),
  }
}

function emitAnchor() {
  if (!props.selectedId || !viewport.value) {
    emit('anchor-change', null)
    return
  }
  const item = nodeById.value.get(props.selectedId)
  if (!item) {
    emit('anchor-change', null)
    return
  }
  const bounds = nodeBounds(item)
  const { x, y, zoom } = camera.value
  const left = x + bounds.x * zoom
  const top = y + bounds.y * zoom
  const width = bounds.width * zoom
  const height = bounds.height * zoom
  emit('anchor-change', {
    id: item.id,
    type: item.type,
    left,
    top,
    right: left + width,
    bottom: top + height,
    width,
    height,
    zoom,
    viewportWidth: viewport.value.clientWidth,
    viewportHeight: viewport.value.clientHeight,
  })
}

function emitViewport() {
  const { x, y, zoom } = camera.value
  emit('viewport-change', {
    x: Math.round(x * 100) / 100,
    y: Math.round(y * 100) / 100,
    zoom: Math.round(zoom * 1000) / 1000,
  })
}

function nodeCategoryLabel(item) {
  const defaults = NODE_DEFAULTS[item.type] || NODE_DEFAULTS.IMAGE
  if (item.type === 'GROUP') return item.label || defaults.label
  return item.label || defaults.label
}

function mediaUrl(item) {
  return canvasImageUrl(item, props.projectId)
}

function audioUrl(item) {
  return canvasAudioUrl(item, props.projectId)
}

function videoPoster(item) {
  if (item.sourceType !== 'TASK') return ''
  return mediaUrl(item).replace(/\/media\/\d+$/, '/poster')
}

function formatDurationMs(ms) {
  if (!Number.isFinite(ms) || ms <= 0) return ''
  const totalSeconds = Math.max(1, Math.round(ms / 1000))
  const mins = Math.floor(totalSeconds / 60)
  const secs = totalSeconds % 60
  return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`
}

function taskStageText(task) {
  if (!task) return ''
  if (task.status === 'QUEUED') return task.mode === 'HIGH_SPEED' ? '等待高速派发…' : '排队生成中…'
  if (task.stage === 'UNDERSTANDING') return '理解参考内容中…'
  if (task.stage === 'OPTIMIZING_PROMPT') return '优化提示词中…'
  if (task.stage === 'DELIVERING' || task.stage === 'FINALIZING') return '结果入库中…'
  return '正在生成作品…'
}

function boundedPosition(value) {
  return Math.max(-MAX_POSITION, Math.min(MAX_POSITION, Math.round(value)))
}

function zoomAt(target, x, y) {
  if (!viewport.value) return
  const previous = camera.value
  const zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, target))
  if (previous.zoom === zoom) return
  const ratio = zoom / previous.zoom
  const anchorX = x ?? viewport.value.clientWidth / 2
  const anchorY = y ?? viewport.value.clientHeight / 2
  camera.value = {
    x: anchorX - (anchorX - previous.x) * ratio,
    y: anchorY - (anchorY - previous.y) * ratio,
    zoom,
  }
  emitViewport()
  emitAnchor()
}

function zoomBy(factor) {
  zoomAt(camera.value.zoom * factor)
}

function onZoomSlider(event) {
  const pct = Number(event.target.value)
  if (Number.isFinite(pct)) zoomAt(pct / 100)
}

function zoomOnWheel(event) {
  if (gesture.value || (!event.ctrlKey && event.target.closest('.node-text-editor, .node-text-body'))) return
  event.preventDefault()
  createMenu.value = null
  edgeContextMenu.value = null
  const rect = viewport.value.getBoundingClientRect()
  const step = event.deltaMode === 1 ? event.deltaY * 16 : event.deltaY
  const factor = Math.exp(Math.max(-1.1, Math.min(1.1, -step * 0.0018)))
  zoomAt(camera.value.zoom * factor, event.clientX - rect.left, event.clientY - rect.top)
}

function fitView() {
  const bounds = props.items.map(nodeBounds)
  const width = viewport.value?.clientWidth
  const height = viewport.value?.clientHeight
  if (!width || !height) return
  viewportSize = { width, height }
  if (!bounds.length) {
    camera.value = { x: 80, y: 64, zoom: 0.9 }
    emitViewport()
    emitAnchor()
    return
  }
  const left = Math.min(...bounds.map(item => item.x))
  const top = Math.min(...bounds.map(item => item.y))
  const spanX = Math.max(...bounds.map(item => item.x + item.width)) - left
  const spanY = Math.max(...bounds.map(item => item.y + item.height)) - top
  const zoom = Math.max(MIN_ZOOM, Math.min(1.05, (width - 140) / Math.max(1, spanX), (height - 180) / Math.max(1, spanY)))
  camera.value = {
    x: (width - spanX * zoom) / 2 - left * zoom,
    y: (height - spanY * zoom) / 2 - top * zoom - 24,
    zoom,
  }
  emitViewport()
  emitAnchor()
}

function applySavedViewport(saved) {
  if (saved && Number.isFinite(saved.x) && Number.isFinite(saved.y) && Number.isFinite(saved.zoom)) {
    camera.value = {
      x: saved.x,
      y: saved.y,
      zoom: Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, saved.zoom)),
    }
    emitAnchor()
    return true
  }
  return false
}

function openCreateMenuOnDblClick(event) {
  if (props.disabled) return
  if (event.target.closest('.canvas-node, .canvas-group, .canvas-dock, .canvas-zoom-bar, .node-create-popover, .edge-context-menu')) return
  commitActiveEdit()
  clickLink.value = null
  edgeContextMenu.value = null
  const coords = screenToWorld(event.clientX, event.clientY)
  const vw = viewport.value?.clientWidth || 800
  const vh = viewport.value?.clientHeight || 600
  createMenu.value = {
    screenX: Math.max(16, Math.min(vw - 236, coords.screenX)),
    screenY: Math.max(16, Math.min(vh - 310, coords.screenY)),
    worldX: boundedPosition(coords.x - 120),
    worldY: boundedPosition(coords.y - 72),
  }
}

function chooseCreateNode(type, atCenter = false) {
  if (props.disabled) return
  commitActiveEdit()
  const position = !atCenter && createMenu.value
    ? { x: createMenu.value.worldX, y: createMenu.value.worldY }
    : viewportCenterWorld()
  createMenu.value = null
  emit('create-node', { type, x: position.x, y: position.y })
}

function canLinkNodes(fromId, direction, candidateId) {
  if (!fromId || !candidateId || fromId === candidateId) return { ok: false, cycle: false }
  const candidate = nodeById.value.get(candidateId)
  if (!candidate || candidate.type === 'GROUP') return { ok: false, cycle: false }
  const sourceId = direction === 'out' ? fromId : candidateId
  const targetId = direction === 'out' ? candidateId : fromId
  const duplicate = props.edges.some(edge => edge.sourceId === sourceId && edge.targetId === targetId)
  if (duplicate) return { ok: false, cycle: false }
  const cycle = wouldCreateCanvasCycle(props.edges, sourceId, targetId)
  return { ok: !cycle, cycle }
}

function findSnapCandidate(fromId, direction, worldX, worldY) {
  const targetSide = direction === 'out' ? 'in' : 'out'
  let best = null
  let blocked = null
  let bestDist = SNAP_DISTANCE / Math.max(0.45, camera.value.zoom)
  for (const item of nodeItems.value) {
    if (item.id === fromId) continue
    const port = portCoordinates(item, targetSide)
    const dist = Math.hypot(port.x - worldX, port.y - worldY)
    const bounds = nodeBounds(item)
    const insideBody = worldX >= bounds.x && worldX <= bounds.x + bounds.width
      && worldY >= bounds.y && worldY <= bounds.y + bounds.height
    if (dist <= bestDist || insideBody) {
      const check = canLinkNodes(fromId, direction, item.id)
      const score = insideBody ? Math.min(dist, bestDist - 1) : dist
      if (check.ok && score <= bestDist) {
        bestDist = score
        best = item.id
      } else if (check.cycle) {
        blocked = item.id
      }
    }
  }
  return { snapId: best, blockedId: best ? null : blocked }
}

function startPortPointerDown(event, item, direction) {
  if (props.disabled || event.button !== 0 || !event.isPrimary || item.type === 'GROUP') return
  event.stopPropagation()
  event.preventDefault()
  commitActiveEdit()
  createMenu.value = null
  edgeContextMenu.value = null

  if (clickLink.value) {
    if (clickLink.value.fromId !== item.id && clickLink.value.direction !== direction) {
      const sourceId = clickLink.value.direction === 'out' ? clickLink.value.fromId : item.id
      const targetId = clickLink.value.direction === 'out' ? item.id : clickLink.value.fromId
      if (!wouldCreateCanvasCycle(props.edges, sourceId, targetId)) {
        emit('connect', { sourceId, targetId })
      }
    }
    clickLink.value = null
    return
  }

  const coords = screenToWorld(event.clientX, event.clientY)
  viewport.value?.setPointerCapture(event.pointerId)
  gesture.value = {
    type: 'wire',
    pointerId: event.pointerId,
    startX: event.clientX,
    startY: event.clientY,
    moved: false,
    fromId: item.id,
    direction,
  }
  wireDraft.value = {
    fromId: item.id,
    direction,
    worldX: coords.x,
    worldY: coords.y,
    snapId: null,
    blockedId: null,
  }
}

function handleViewportPointerMove(event) {
  if (clickLink.value && !gesture.value) {
    const coords = screenToWorld(event.clientX, event.clientY)
    const snap = findSnapCandidate(clickLink.value.fromId, clickLink.value.direction, coords.x, coords.y)
    clickLink.value = {
      ...clickLink.value,
      worldX: coords.x,
      worldY: coords.y,
      ...snap,
    }
    return
  }
  const active = gesture.value
  if (!active || event.pointerId !== active.pointerId) return
  const dx = event.clientX - active.startX
  const dy = event.clientY - active.startY

  if (active.type === 'pan') {
    if (!active.captured) {
      if (Math.hypot(dx, dy) <= 4) return
      active.captured = true
      viewport.value?.setPointerCapture(event.pointerId)
    }
    camera.value = { ...camera.value, x: active.x + dx, y: active.y + dy }
    emitAnchor()
    return
  }

  if (active.type === 'drag') {
    if (!active.captured) {
      if (Math.hypot(dx, dy) <= 4) return
      active.captured = true
      viewport.value?.setPointerCapture(event.pointerId)
    }
    const worldDx = dx / active.zoom
    const worldDy = dy / active.zoom
    const nextMap = new Map()
    for (const entry of active.entries) {
      nextMap.set(entry.id, {
        x: boundedPosition(entry.x + worldDx),
        y: boundedPosition(entry.y + worldDy),
      })
    }
    dragOffsets.value = nextMap
    emitAnchor()
    return
  }

  if (active.type === 'resize') {
    const nextWidth = Math.max(220, Math.min(3600, Math.round(active.width + dx / active.zoom)))
    const nextHeight = Math.max(160, Math.min(3600, Math.round(active.height + dy / active.zoom)))
    resizeDraft.value = { id: active.id, width: nextWidth, height: nextHeight }
    emitAnchor()
    return
  }

  if (active.type === 'wire') {
    if (Math.hypot(dx, dy) > 5) active.moved = true
    const coords = screenToWorld(event.clientX, event.clientY)
    const snap = findSnapCandidate(active.fromId, active.direction, coords.x, coords.y)
    wireDraft.value = {
      fromId: active.fromId,
      direction: active.direction,
      worldX: coords.x,
      worldY: coords.y,
      ...snap,
    }
  }
}

function finishPointer(event, commit = false) {
  erasingActive = false
  const active = gesture.value
  if (!active || event.pointerId !== active.pointerId) return
  if (commit && (active.captured || active.type === 'resize' || active.type === 'wire')) {
    handleViewportPointerMove(event)
  }

  if (active.type === 'pan') {
    const wasCaptured = active.captured
    gesture.value = null
    if (commit && wasCaptured) emitViewport()
    emitAnchor()
    return
  }

  if (active.type === 'drag') {
    const wasCaptured = active.captured
    const map = dragOffsets.value
    gesture.value = null
    dragOffsets.value = null
    if (commit && wasCaptured && map && !props.disabled) {
      const moves = []
      for (const entry of active.entries) {
        const next = map.get(entry.id)
        if (next && (next.x !== entry.x || next.y !== entry.y)) {
          moves.push({ id: entry.id, x: next.x, y: next.y })
        }
      }
      if (moves.length) emit('move', moves)
    }
    emitAnchor()
    return
  }

  if (active.type === 'resize') {
    const next = resizeDraft.value
    gesture.value = null
    resizeDraft.value = null
    if (commit && next && !props.disabled && (next.width !== active.width || next.height !== active.height)) {
      emit('resize', next)
    }
    emitAnchor()
    return
  }

  if (active.type === 'wire') {
    const draft = wireDraft.value
    gesture.value = null
    wireDraft.value = null
    if (!commit || props.disabled) return
    if (!active.moved) {
      const coords = screenToWorld(event.clientX, event.clientY)
      clickLink.value = {
        fromId: active.fromId,
        direction: active.direction,
        worldX: coords.x,
        worldY: coords.y,
        snapId: null,
        blockedId: null,
      }
      return
    }
    if (draft?.snapId) {
      const sourceId = draft.direction === 'out' ? draft.fromId : draft.snapId
      const targetId = draft.direction === 'out' ? draft.snapId : draft.fromId
      emit('connect', { sourceId, targetId })
    }
  }
}

function startPan(event) {
  if (event.button !== 0 || !event.isPrimary || gesture.value || !commitActiveEdit()) return
  createMenu.value = null
  edgeContextMenu.value = null
  shortcutsOpen.value = false
  if (clickLink.value) {
    clickLink.value = null
    return
  }
  if (toolMode.value === 'eraser') {
    erasingActive = true
    return
  }
  emit('select', '')
  emit('select-edge', '')
  viewport.value?.focus({ preventScroll: true })
  gesture.value = {
    type: 'pan',
    pointerId: event.pointerId,
    captured: false,
    startX: event.clientX,
    startY: event.clientY,
    x: camera.value.x,
    y: camera.value.y,
  }
}

function startNodeDrag(event, item) {
  if (event.button !== 0 || !event.isPrimary || gesture.value || !commitActiveEdit()) return
  createMenu.value = null
  edgeContextMenu.value = null
  shortcutsOpen.value = false

  if (toolMode.value === 'pan') {
    startPan(event)
    return
  }

  if (clickLink.value) {
    if (item.type !== 'GROUP' && clickLink.value.fromId !== item.id) {
      const sourceId = clickLink.value.direction === 'out' ? clickLink.value.fromId : item.id
      const targetId = clickLink.value.direction === 'out' ? item.id : clickLink.value.fromId
      if (!wouldCreateCanvasCycle(props.edges, sourceId, targetId)) {
        emit('connect', { sourceId, targetId })
      }
    }
    clickLink.value = null
    return
  }

  emit('select-edge', '')
  emit('select', item.id)
  if (props.disabled) return

  const entries = [{ id: item.id, x: item.x, y: item.y }]
  if (item.type === 'GROUP') {
    const groupBox = nodeBounds(item)
    for (const child of nodeItems.value) {
      const childBox = nodeBounds(child)
      const cx = childBox.x + childBox.width / 2
      const cy = childBox.y + childBox.height / 2
      if (cx >= groupBox.x && cx <= groupBox.x + groupBox.width
          && cy >= groupBox.y && cy <= groupBox.y + groupBox.height) {
        entries.push({ id: child.id, x: child.x, y: child.y })
      }
    }
  }

  gesture.value = {
    type: 'drag',
    pointerId: event.pointerId,
    captured: false,
    startX: event.clientX,
    startY: event.clientY,
    zoom: camera.value.zoom,
    entries,
  }
}

function startGroupResize(event, group) {
  if (props.disabled || event.button !== 0 || !event.isPrimary || gesture.value || !commitActiveEdit()) return
  event.stopPropagation()
  event.preventDefault()
  emit('select', group.id)
  const dims = nodeDimensions(group)
  viewport.value?.setPointerCapture(event.pointerId)
  gesture.value = {
    type: 'resize',
    pointerId: event.pointerId,
    startX: event.clientX,
    startY: event.clientY,
    zoom: camera.value.zoom,
    id: group.id,
    width: dims.width,
    height: dims.height,
  }
}

function openEdgeContextMenu(clientX, clientY, edgeId) {
  if (props.disabled || !edgeId) return
  createMenu.value = null
  shortcutsOpen.value = false
  clickLink.value = null
  emit('select', '')
  emit('select-edge', edgeId)
  const rect = viewport.value?.getBoundingClientRect()
  const vw = viewport.value?.clientWidth || 800
  const vh = viewport.value?.clientHeight || 600
  const rawX = rect ? clientX - rect.left : 40
  const rawY = rect ? clientY - rect.top : 40
  edgeContextMenu.value = {
    edgeId,
    screenX: Math.max(12, Math.min(vw - 136, Math.round(rawX + 4))),
    screenY: Math.max(12, Math.min(vh - 56, Math.round(rawY + 4))),
  }
}

function confirmDeleteEdgeMenu() {
  const targetId = edgeContextMenu.value?.edgeId
  edgeContextMenu.value = null
  if (!props.disabled && targetId) {
    emit('disconnect', targetId)
  }
}

function onEdgePointerDown(event, edge) {
  event.stopPropagation()
  createMenu.value = null
  if (event.button === 2) {
    emit('select', '')
    emit('select-edge', edge.id)
    return
  }
  if (event.button !== 0) return
  edgeContextMenu.value = null
  if (toolMode.value === 'eraser' && !props.disabled) {
    erasingActive = true
    emit('disconnect', edge.id)
    return
  }
  emit('select', '')
  emit('select-edge', edge.id)
}

function onEdgeContextMenu(event, edge) {
  openEdgeContextMenu(event.clientX, event.clientY, edge.id)
}

function onViewportContextMenu(event) {
  if (isCanvasTextEntryTarget(event.target)) {
    edgeContextMenu.value = null
    return
  }
  event.preventDefault()
  const overUi = event.target.closest(
    '.canvas-node, .canvas-group, .canvas-dock, .canvas-zoom-bar, .node-create-popover, .edge-context-menu, .node-quick-bar, .node-anchored-composer',
  )
  if (!overUi && props.selectedEdgeId && props.edges.some(edge => edge.id === props.selectedEdgeId)) {
    openEdgeContextMenu(event.clientX, event.clientY, props.selectedEdgeId)
    return
  }
  createMenu.value = null
  shortcutsOpen.value = false
  if (!event.target.closest('.edge-context-menu')) {
    edgeContextMenu.value = null
  }
}

function onEdgePointerEnter(event, edge) {
  if (toolMode.value === 'eraser' && (erasingActive || event.buttons === 1) && !props.disabled) {
    emit('disconnect', edge.id)
  }
}

async function startTextEdit(item) {
  if (props.disabled || item.type !== 'TEXT' || !commitActiveEdit()) return
  emit('select', item.id)
  originalText = item.text || ''
  editingTextId.value = item.id
  textDraft.value = originalText
  await nextTick()
  viewport.value?.querySelector(`[data-canvas-card="${CSS.escape(item.id)}"] textarea`)?.focus({ preventScroll: true })
}

async function startLabelEdit(item) {
  if (props.disabled || !commitActiveEdit()) return
  emit('select', item.id)
  originalLabel = nodeCategoryLabel(item)
  editingLabelId.value = item.id
  labelDraft.value = originalLabel
  await nextTick()
  viewport.value?.querySelector('.node-label-input')?.focus({ preventScroll: true })
  viewport.value?.querySelector('.node-label-input')?.select()
}

function discardTextEdit() {
  editingTextId.value = ''
  textDraft.value = ''
  originalText = ''
  emit('edit-dirty', false)
}

function finishLabelEdit(cancel = false) {
  if (!editingLabelId.value) return
  const id = editingLabelId.value
  const next = labelDraft.value.trim().slice(0, 40)
  editingLabelId.value = ''
  labelDraft.value = ''
  if (!cancel && next && next !== originalLabel) {
    emit('edit-label', { id, label: next })
  }
  originalLabel = ''
}

function commitActiveEdit() {
  finishLabelEdit(false)
  if (!editingTextId.value) return true
  const id = editingTextId.value
  const next = textDraft.value
  const item = nodeById.value.get(id)
  if (item && (item.text || '') !== next) {
    emit('edit-text', { id, text: next })
  }
  discardTextEdit()
  return true
}

function onViewportKeydown(event) {
  if (event.target.matches('input, textarea, select')) return
  if (event.key === 'Escape') {
    createMenu.value = null
    edgeContextMenu.value = null
    clickLink.value = null
    shortcutsOpen.value = false
    if (toolMode.value === 'eraser') toolMode.value = 'select'
    return
  }
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'z') {
    event.preventDefault()
    if (event.shiftKey) emit('redo')
    else emit('undo')
    return
  }
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 'y') {
    event.preventDefault()
    emit('redo')
    return
  }
  if ((event.key === 'Delete' || event.key === 'Backspace') && !props.disabled) {
    if (props.selectedEdgeId) {
      event.preventDefault()
      emit('disconnect', props.selectedEdgeId)
      return
    }
    if (props.selectedId) {
      event.preventDefault()
      emit('remove', props.selectedId)
      return
    }
  }
  const dir = directions[event.key]
  if (dir) {
    event.preventDefault()
    if (props.selectedId && !props.disabled) {
      const item = nodeById.value.get(props.selectedId)
      if (item) {
        const step = event.shiftKey ? 32 : 8
        emit('move', [{ id: item.id, x: boundedPosition(item.x + dir[0] * step), y: boundedPosition(item.y + dir[1] * step) }])
        return
      }
    }
    camera.value = { ...camera.value, x: camera.value.x - dir[0] * 36, y: camera.value.y - dir[1] * 36 }
    emitViewport()
    emitAnchor()
  } else if (['+', '=', '-', '0'].includes(event.key)) {
    event.preventDefault()
    if (event.key === '0') fitView()
    else zoomBy(event.key === '-' ? 1 / 1.2 : 1.2)
  }
}

function removeSelection() {
  if (props.disabled) return
  if (props.selectedEdgeId) emit('disconnect', props.selectedEdgeId)
  else if (props.selectedId) emit('remove', props.selectedId)
}

function isFileDrag(event) {
  return event.dataTransfer?.types.includes('Files')
}

function enterFileDrag(event) {
  if (!isFileDrag(event)) return
  event.preventDefault()
  fileDragDepth.value += 1
}

function moveFileDrag(event) {
  if (!isFileDrag(event)) return
  event.preventDefault()
  event.dataTransfer.dropEffect = props.uploadAvailable ? 'copy' : 'none'
}

function leaveFileDrag(event) {
  if (isFileDrag(event)) fileDragDepth.value = Math.max(0, fileDragDepth.value - 1)
}

function dropFiles(event) {
  fileDragDepth.value = 0
  if (!isFileDrag(event)) return
  event.preventDefault()
  if (props.uploadAvailable) {
    const coords = screenToWorld(event.clientX, event.clientY)
    emit('file-drop', Array.from(event.dataTransfer.files), { x: boundedPosition(coords.x - 120), y: boundedPosition(coords.y - 80) })
  }
}

async function focusItem(id) {
  await nextTick()
  const item = nodeById.value.get(id)
  if (!item || !viewport.value) return
  const bounds = nodeBounds(item)
  const { clientWidth: width, clientHeight: height } = viewport.value
  const { x, y, zoom } = camera.value
  const left = x + bounds.x * zoom
  const top = y + bounds.y * zoom
  if (left < 24 || top < 40 || left + bounds.width * zoom > width - 24 || top + bounds.height * zoom > height - 180) {
    camera.value = {
      x: width / 2 - (bounds.x + bounds.width / 2) * zoom,
      y: Math.max(80, height * 0.36) - (bounds.y + bounds.height / 2) * zoom,
      zoom,
    }
    emitViewport()
  }
  emit('select', id)
  emitAnchor()
}

function revealImageVersions(id) {
  void focusItem(id)
}

watch(viewport, (element, _, onCleanup) => {
  if (!element) return
  let frame = 0
  const observer = new ResizeObserver(() => {
    if (frame) return
    frame = requestAnimationFrame(() => {
      frame = 0
      const width = element.clientWidth
      const height = element.clientHeight
      if (!width || !height) return
      const previous = viewportSize
      viewportSize = { width, height }
      if (previous && (width !== previous.width || height !== previous.height)) {
        const dx = (width - previous.width) / 2
        const dy = (height - previous.height) / 2
        camera.value = { ...camera.value, x: camera.value.x + dx, y: camera.value.y + dy }
      }
      emitAnchor()
    })
  })
  observer.observe(element)
  onCleanup(() => {
    observer.disconnect()
    if (frame) cancelAnimationFrame(frame)
  })
})

watch(() => props.projectId, async () => {
  gesture.value = null
  dragOffsets.value = null
  resizeDraft.value = null
  wireDraft.value = null
  clickLink.value = null
  createMenu.value = null
  edgeContextMenu.value = null
  fileDragDepth.value = 0
  failedImages.value.clear()
  discardTextEdit()
  finishLabelEdit(true)
  await nextTick()
  if (!applySavedViewport(props.initialViewport)) fitView()
}, { immediate: true })

watch([() => props.selectedId, () => props.items], () => {
  if (editingTextId.value && !props.items.some(item => item.id === editingTextId.value)) discardTextEdit()
  void nextTick(emitAnchor)
}, { deep: false })

watch(() => props.edges, list => {
  if (edgeContextMenu.value && !list.some(edge => edge.id === edgeContextMenu.value.edgeId)) {
    edgeContextMenu.value = null
  }
})

onBeforeUnmount(() => {
  emit('anchor-change', null)
})

defineExpose({
  focusItem,
  fitView,
  commitActiveEdit,
  revealImageVersions,
  zoomBy,
  zoomAt,
  zoomLabel,
  viewportCenterWorld,
})
</script>

<template>
  <section class="canvas-surface" aria-label="无限画布操作区">
    <div
      ref="viewport"
      class="canvas-viewport"
      :class="{
        'is-panning': gesture?.type === 'pan' || toolMode === 'pan',
        'is-eraser': toolMode === 'eraser',
        'is-linking': Boolean(wireDraft || clickLink),
      }"
      :style="gridStyle"
      tabindex="0"
      aria-label="无限画布，双击空白处创建节点，拖拽端口连线组合创作"
      @pointerdown.self="startPan"
      @pointermove="handleViewportPointerMove"
      @pointerup="finishPointer($event, true)"
      @pointercancel="finishPointer($event, false)"
      @lostpointercapture="finishPointer($event, false)"
      @contextmenu="onViewportContextMenu"
      @dblclick="openCreateMenuOnDblClick"
      @wheel="zoomOnWheel"
      @keydown="onViewportKeydown"
      @dragenter="enterFileDrag"
      @dragover="moveFileDrag"
      @dragleave="leaveFileDrag"
      @drop="dropFiles"
    >
      <div v-if="!items.length && !createMenu" class="canvas-empty-hint">
        <span class="canvas-empty-badge"><Icon name="layers" /></span>
        <p>双击空白处添加节点，或使用底部工具栏开始创作</p>
        <span>支持文本、图片、视频、音频节点自由连线与组合生成</span>
      </div>

      <div class="canvas-stage" :style="stageStyle">
        <!-- Layer 1: GROUP containers -->
        <section
          v-for="group in groupItems"
          :key="group.id"
          :data-canvas-card="group.id"
          class="canvas-group"
          :class="{ 'is-selected': group.id === selectedId }"
          :style="positionStyle(nodeBounds(group))"
          :aria-label="nodeCategoryLabel(group)"
          @pointerdown.stop="startNodeDrag($event, group)"
        >
          <header class="group-header" @dblclick.stop="startLabelEdit(group)">
            <Icon name="group" />
            <input
              v-if="editingLabelId === group.id"
              v-model="labelDraft"
              type="text"
              maxlength="40"
              class="node-label-input"
              aria-label="编组名称"
              @pointerdown.stop
              @blur="finishLabelEdit(false)"
              @keydown.enter.prevent="finishLabelEdit(false)"
              @keydown.esc.prevent="finishLabelEdit(true)"
            >
            <span v-else class="group-title">{{ nodeCategoryLabel(group) }}</span>
          </header>
          <button
            v-if="!disabled"
            type="button"
            class="group-resize-handle"
            aria-label="调整编组尺寸"
            @pointerdown="startGroupResize($event, group)"
          />
        </section>

        <!-- Layer 2: SVG Bezier Edges & Live Wire Preview -->
        <svg class="canvas-edges-layer" aria-label="节点连线拓扑">
          <g
            v-for="edge in renderedEdges"
            :key="edge.id"
            class="canvas-edge-group"
            :class="{
              'is-active': edge.active,
              'is-selected': selectedEdgeId === edge.id,
            }"
          >
            <path
              class="canvas-edge-hit"
              :d="edge.path"
              @pointerdown="onEdgePointerDown($event, edge)"
              @pointerenter="onEdgePointerEnter($event, edge)"
              @contextmenu.prevent.stop="onEdgeContextMenu($event, edge)"
            />
            <path
              class="canvas-edge-path"
              :d="edge.path"
            />
          </g>
          <path
            v-if="activePreviewWire"
            class="canvas-wire-preview"
            :class="{
              'is-snapped': activePreviewWire.snapped,
              'is-blocked': activePreviewWire.blocked,
            }"
            :d="activePreviewWire.path"
          />
        </svg>

        <!-- Layer 3: Interactive Nodes (TEXT, IMAGE, VIDEO, AUDIO) -->
        <article
          v-for="item in nodeItems"
          :key="item.id"
          :data-canvas-card="item.id"
          class="canvas-node"
          :class="[
            `is-${item.type.toLowerCase()}`,
            {
              'is-selected': item.id === selectedId,
              'is-empty': isCanvasMediaEmpty(item),
              'is-running': Boolean(activeTasks[item.id]),
              'is-snap-target': (wireDraft?.snapId || clickLink?.snapId) === item.id,
              'is-blocked-target': (wireDraft?.blockedId || clickLink?.blockedId) === item.id,
              'is-asset-selected': archiveOpen && mediaNameKey(item) && archiveSelection.has(mediaNameKey(item)),
            },
          ]"
          :style="positionStyle(nodeBounds(item))"
          :aria-label="nodeCategoryLabel(item)"
          @pointerdown.stop="startNodeDrag($event, item)"
        >
          <!-- Top-Left External Node Category Caption (Reference Screenshots 2 & 4) -->
          <div class="node-caption" @dblclick.stop="startLabelEdit(item)">
            <input
              v-if="editingLabelId === item.id"
              v-model="labelDraft"
              type="text"
              maxlength="40"
              class="node-label-input"
              aria-label="节点名称"
              @pointerdown.stop
              @blur="finishLabelEdit(false)"
              @keydown.enter.prevent="finishLabelEdit(false)"
              @keydown.esc.prevent="finishLabelEdit(true)"
            >
            <span v-else class="node-caption-text">{{ nodeCategoryLabel(item) }}</span>
            <span v-if="imageVersions[item.id]?.length" class="node-version-pill">
              修改{{ imageVersions[item.id].length }}
            </span>
            <input
              v-if="archiveOpen && mediaNameKey(item)"
              class="archive-checkbox"
              type="checkbox"
              :disabled="disabled"
              :checked="archiveSelection.has(mediaNameKey(item))"
              :aria-label="`选择素材 ${nodeCategoryLabel(item)}`"
              @pointerdown.stop
              @change="emit('toggle-archive-selection', mediaNameKey(item))"
            >
          </div>

          <!-- Left Input Port -->
          <button
            type="button"
            class="node-port node-port-in"
            :aria-label="`连接输入到 ${nodeCategoryLabel(item)}`"
            title="输入端口（拖入或单击上游输出端口连接）"
            :disabled="disabled"
            @pointerdown="startPortPointerDown($event, item, 'in')"
          />

          <!-- Node Content Surface -->
          <div class="node-body" @dblclick.stop="item.type === 'TEXT' && startTextEdit(item)">
            <!-- Active In-Place Generation State -->
            <div v-if="activeTasks[item.id]" class="node-generating" role="status">
              <span class="node-spinner" aria-hidden="true" />
              <strong>{{ taskStageText(activeTasks[item.id]) }}</strong>
              <small>{{ activeTasks[item.id].modelName || '正在处理并原地回填到此节点' }}</small>
            </div>

            <!-- IMAGE Node -->
            <template v-else-if="item.type === 'IMAGE'">
              <div v-if="isCanvasMediaEmpty(item)" class="node-empty-state">
                <span class="node-empty-icon"><Icon name="image" /></span>
                <span>空图片节点</span>
              </div>
              <img
                v-else-if="mediaUrl(item) && !failedImages.has(mediaUrl(item))"
                class="node-image-media"
                :src="mediaUrl(item)"
                :alt="nodeCategoryLabel(item)"
                draggable="false"
                decoding="async"
                @error="failedImages.add(mediaUrl(item))"
              >
              <div v-else class="node-empty-state">
                <span class="node-empty-icon"><Icon name="image" /></span>
                <span>原图暂不可用</span>
              </div>
            </template>

            <!-- VIDEO Node -->
            <template v-else-if="item.type === 'VIDEO'">
              <div v-if="isCanvasMediaEmpty(item)" class="node-empty-state">
                <span class="node-empty-icon"><Icon name="video" /></span>
                <span>空视频节点</span>
              </div>
              <video
                v-else-if="mediaUrl(item)"
                class="node-video-media"
                :src="mediaUrl(item)"
                :poster="videoPoster(item) || undefined"
                preload="metadata"
                controls
                playsinline
                @pointerdown.stop
              />
              <div v-else class="node-empty-state">
                <span class="node-empty-icon"><Icon name="video" /></span>
                <span>视频暂不可用</span>
              </div>
            </template>

            <!-- AUDIO Node -->
            <template v-else-if="item.type === 'AUDIO'">
              <div v-if="isCanvasMediaEmpty(item)" class="node-empty-state">
                <span class="node-empty-icon"><Icon name="audio" /></span>
                <span>空音频节点</span>
              </div>
              <div v-else class="node-audio-card">
                <div class="node-audio-meta">
                  <span class="node-audio-badge"><Icon name="audio" /></span>
                  <div class="node-audio-titles">
                    <strong>{{ item.label || '已上传音频' }}</strong>
                    <small v-if="formatDurationMs(item.durationMs)">{{ formatDurationMs(item.durationMs) }}</small>
                  </div>
                </div>
                <audio
                  v-if="audioUrl(item)"
                  class="node-audio-player"
                  :src="audioUrl(item)"
                  controls
                  preload="metadata"
                  @pointerdown.stop
                />
              </div>
            </template>

            <!-- TEXT Node -->
            <template v-else-if="item.type === 'TEXT'">
              <form
                v-if="editingTextId === item.id"
                class="node-text-editor"
                @pointerdown.stop
                @submit.prevent="commitActiveEdit"
                @keydown.esc.stop.prevent="discardTextEdit"
              >
                <textarea
                  v-model="textDraft"
                  :maxlength="MAX_TEXT_LENGTH"
                  placeholder="输入脚本、广告词或生图提示词…"
                  aria-label="编辑文本节点内容"
                  @input="emit('edit-dirty', textDraft !== originalText)"
                  @blur="commitActiveEdit"
                />
              </form>
              <div
                v-else
                class="node-text-body"
                :class="{ 'is-placeholder': !item.text }"
                @click="item.id === selectedId && startTextEdit(item)"
              >
                {{ item.text || '双击输入脚本、广告词或提示词，连线给下游节点即可作为创作文案输入' }}
              </div>
            </template>
          </div>

          <!-- Right Output Port -->
          <button
            type="button"
            class="node-port node-port-out"
            :class="{ 'is-linking-origin': (wireDraft?.fromId || clickLink?.fromId) === item.id }"
            :aria-label="`从 ${nodeCategoryLabel(item)} 拖出连线`"
            title="输出端口（拖拽或单击连接到下游节点）"
            :disabled="disabled"
            @pointerdown="startPortPointerDown($event, item, 'out')"
          />
        </article>
      </div>

      <!-- Double-Click Context Popover: 选择节点 (Reference Screenshot 1) -->
      <div
        v-if="createMenu"
        class="node-create-popover"
        role="menu"
        aria-label="选择节点"
        :style="{ left: `${createMenu.screenX}px`, top: `${createMenu.screenY}px` }"
        @pointerdown.stop
      >
        <header class="node-create-header">
          <span>选择节点</span>
          <button type="button" class="popover-close" aria-label="关闭节点菜单" @click="createMenu = null">
            <Icon name="close" />
          </button>
        </header>
        <button
          v-for="opt in CREATE_OPTIONS"
          :key="opt.type"
          type="button"
          role="menuitem"
          class="node-create-item"
          @click="chooseCreateNode(opt.type, false)"
        >
          <span class="node-create-icon"><Icon :name="opt.icon" /></span>
          <span class="node-create-copy">
            <strong>{{ opt.title }}</strong>
            <small>{{ opt.subtitle }}</small>
          </span>
        </button>
      </div>

      <!-- Right-Click Edge Context Menu: 删除 -->
      <div
        v-if="edgeContextMenu"
        class="edge-context-menu"
        role="menu"
        aria-label="连线操作菜单"
        :style="{ left: `${edgeContextMenu.screenX}px`, top: `${edgeContextMenu.screenY}px` }"
        @pointerdown.stop
        @contextmenu.prevent.stop
      >
        <button
          type="button"
          role="menuitem"
          class="edge-context-delete"
          :disabled="disabled"
          @click="confirmDeleteEdgeMenu"
        >
          <Icon name="trash" />
          <span>删除</span>
        </button>
      </div>

      <!-- Slot for Anchored Top Action Bar & Bottom Node Composer -->
      <slot name="overlay" />

      <!-- Bottom-Left Zoom Slider Capsule (Reference Screenshots 1-4) -->
      <div class="canvas-zoom-bar" role="group" aria-label="画布缩放控制" @pointerdown.stop>
        <button type="button" class="dock-icon-btn" title="适应窗口 (0)" aria-label="适应窗口" @click="fitView">
          <Icon name="fit" />
        </button>
        <input
          type="range"
          class="zoom-slider"
          min="15"
          max="200"
          step="1"
          :value="Math.min(200, Math.max(15, zoomPercent))"
          aria-label="缩放比例"
          @input="onZoomSlider"
        >
        <button type="button" class="zoom-readout" title="重置为 100%" @click="zoomAt(1)">
          {{ zoomLabel }}
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :aria-expanded="shortcutsOpen"
          title="画布操作说明"
          aria-label="画布操作说明"
          @click="shortcutsOpen = !shortcutsOpen"
        >
          ?
        </button>
        <div v-if="shortcutsOpen" class="shortcuts-popover" role="note">
          <strong>无限画布快捷操作</strong>
          <ul>
            <li>双击空白处：打开「选择节点」菜单</li>
            <li>拖拽或单击节点左右圆点：创建输入输出连线</li>
            <li>滚轮缩放 · 拖拽空白处平移 · 0 键居中适应</li>
            <li>Ctrl + Z / Y：撤销与重做 · Delete：删除选中节点或连线</li>
          </ul>
        </div>
      </div>

      <!-- Bottom-Center Floating Tool Dock (Reference Screenshots 1-4) -->
      <div class="canvas-dock" role="toolbar" aria-label="无限画布工具栏" @pointerdown.stop>
        <button
          type="button"
          class="dock-icon-btn"
          :class="{ 'is-active': toolMode === 'pan' }"
          :aria-pressed="toolMode === 'pan'"
          title="抓手平移模式"
          aria-label="抓手平移模式"
          @click="toolMode = toolMode === 'pan' ? 'select' : 'pan'"
        >
          <Icon name="hand" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled || !canUndo"
          title="撤销 (Ctrl+Z)"
          aria-label="撤销"
          @click="emit('undo')"
        >
          <Icon name="undo" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled || !canRedo"
          title="重做 (Ctrl+Y)"
          aria-label="重做"
          @click="emit('redo')"
        >
          <Icon name="redo" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          title="适应窗口"
          aria-label="适应窗口"
          @click="fitView"
        >
          <Icon name="fit" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled || !uploadAvailable"
          title="上传本地素材（图片 / 视频 / 音频）"
          aria-label="上传本地素材"
          @click="emit('request-upload')"
        >
          <Icon name="upload" />
        </button>

        <span class="dock-divider" aria-hidden="true" />

        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled"
          title="新建文本节点"
          aria-label="新建文本节点"
          @click="chooseCreateNode('TEXT', true)"
        >
          <Icon name="type" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled"
          title="新建空图片节点"
          aria-label="新建图片节点"
          @click="chooseCreateNode('IMAGE', true)"
        >
          <Icon name="image" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled"
          title="新建空视频节点"
          aria-label="新建视频节点"
          @click="chooseCreateNode('VIDEO', true)"
        >
          <Icon name="video" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled"
          title="新建空音频节点"
          aria-label="新建音频节点"
          @click="chooseCreateNode('AUDIO', true)"
        >
          <Icon name="audio" />
        </button>
        <button
          type="button"
          class="dock-icon-btn"
          :disabled="disabled"
          title="新建编组框"
          aria-label="新建编组"
          @click="chooseCreateNode('GROUP', true)"
        >
          <Icon name="group" />
        </button>

        <span class="dock-divider" aria-hidden="true" />

        <button
          type="button"
          class="dock-icon-btn is-eraser-btn"
          :class="{ 'is-active': toolMode === 'eraser' }"
          :aria-pressed="toolMode === 'eraser'"
          :disabled="disabled"
          title="断线橡皮擦（单击或划过连线即可断开）"
          aria-label="断线橡皮擦"
          @click="toolMode = toolMode === 'eraser' ? 'select' : 'eraser'"
        >
          <Icon name="eraser" />
        </button>
        <button
          v-if="selectedId || selectedEdgeId"
          type="button"
          class="dock-icon-btn is-danger-btn"
          :disabled="disabled"
          title="删除选中项 (Delete)"
          aria-label="删除选中项"
          @click="removeSelection"
        >
          <Icon name="trash" />
        </button>
      </div>

      <div v-if="fileDragDepth && uploadAvailable" class="canvas-file-drop" aria-hidden="true">
        <Icon name="upload" /> 松开以上传图片、MP4 视频或 MP3/WAV 音频到画布
      </div>
    </div>
  </section>
</template>

<style scoped>
.canvas-surface {
  position: relative;
  width: 100%;
  height: 100%;
  min-height: 560px;
  background: #111114;
  overflow: hidden;
}

.canvas-viewport {
  position: absolute;
  inset: 0;
  overflow: hidden;
  background-color: #111114;
  background-image:
    linear-gradient(to right, rgba(255, 255, 255, 0.032) 1px, transparent 1px),
    linear-gradient(to bottom, rgba(255, 255, 255, 0.032) 1px, transparent 1px),
    linear-gradient(to right, rgba(255, 255, 255, 0.064) 1px, transparent 1px),
    linear-gradient(to bottom, rgba(255, 255, 255, 0.064) 1px, transparent 1px);
  touch-action: none;
  cursor: default;
  outline: none;
}

.canvas-viewport.is-panning {
  cursor: grab;
}

.canvas-viewport.is-panning:active {
  cursor: grabbing;
}

.canvas-viewport.is-eraser {
  cursor: crosshair;
}

.canvas-viewport.is-linking {
  cursor: crosshair;
}

.canvas-empty-hint {
  position: absolute;
  inset: 0;
  display: grid;
  place-content: center;
  justify-items: center;
  gap: 8px;
  padding: 24px;
  pointer-events: none;
  text-align: center;
  color: #8f95a3;
}

.canvas-empty-badge {
  display: grid;
  place-items: center;
  width: 48px;
  height: 48px;
  border-radius: 14px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  background: #1b1b20;
  color: #d7dce8;
}

.canvas-empty-hint p {
  margin: 4px 0 0;
  color: #e6e9f2;
  font-size: 14px;
  font-weight: 600;
}

.canvas-empty-hint > span:last-child {
  font-size: 12px;
  color: #8f95a3;
}

.canvas-stage {
  position: absolute;
  inset: 0;
  transform-origin: 0 0;
  pointer-events: none;
}

/* Layer 1: GROUP container */
.canvas-group {
  position: absolute;
  top: 0;
  left: 0;
  z-index: 0;
  border: 1.5px dashed rgba(255, 255, 255, 0.16);
  border-radius: 16px;
  background: rgba(28, 29, 36, 0.36);
  pointer-events: auto;
  cursor: grab;
  transition: border-color 0.16s ease, background-color 0.16s ease;
}

.canvas-group.is-selected {
  border-style: solid;
  border-color: #3b82f6;
  background: rgba(59, 130, 246, 0.06);
}

.group-header {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin: 10px 12px;
  padding: 4px 10px;
  border-radius: 8px;
  background: rgba(20, 21, 26, 0.85);
  color: #d5dae6;
  font-size: 12px;
  font-weight: 600;
}

.group-header .icon {
  width: 14px;
  height: 14px;
  color: #9aa3b8;
}

.group-resize-handle {
  position: absolute;
  right: 4px;
  bottom: 4px;
  width: 18px;
  height: 18px;
  border: 0;
  border-right: 2px solid rgba(255, 255, 255, 0.32);
  border-bottom: 2px solid rgba(255, 255, 255, 0.32);
  border-radius: 0 0 6px 0;
  background: transparent;
  cursor: nwse-resize;
}

/* Layer 2: SVG Bezier Edges */
.canvas-edges-layer {
  position: absolute;
  top: 0;
  left: 0;
  width: 1px;
  height: 1px;
  overflow: visible;
  z-index: 1;
  pointer-events: none;
}

.canvas-edge-group {
  pointer-events: stroke;
}

.canvas-edge-hit {
  fill: none;
  stroke: transparent;
  stroke-width: 24;
  cursor: pointer;
  pointer-events: stroke;
}

.canvas-edge-path {
  fill: none;
  stroke: rgba(226, 232, 244, 0.46);
  stroke-width: 2;
  stroke-linecap: round;
  pointer-events: none;
  transition: stroke 0.16s ease, stroke-width 0.16s ease;
}

.canvas-edge-group:hover .canvas-edge-path,
.canvas-edge-group.is-active .canvas-edge-path {
  stroke: rgba(255, 255, 255, 0.92);
  stroke-width: 2.3;
  filter: drop-shadow(0 0 4px rgba(255, 255, 255, 0.35));
}

.canvas-edge-group.is-selected .canvas-edge-path {
  stroke: #60a5fa;
  stroke-width: 2.8;
  filter: drop-shadow(0 0 6px rgba(96, 165, 250, 0.65));
}

.is-eraser .canvas-edge-group:hover .canvas-edge-path {
  stroke: #f87171;
  stroke-width: 2.8;
  stroke-dasharray: 5 5;
}

.canvas-wire-preview {
  fill: none;
  stroke: rgba(244, 247, 255, 0.78);
  stroke-width: 2;
  stroke-dasharray: 6 6;
  stroke-linecap: round;
  pointer-events: none;
}

.canvas-wire-preview.is-snapped {
  stroke: #60a5fa;
  stroke-width: 2.5;
  stroke-dasharray: none;
}

.canvas-wire-preview.is-blocked {
  stroke: #f87171;
}

/* Layer 3: Nodes */
.canvas-node {
  position: absolute;
  top: 0;
  left: 0;
  z-index: 2;
  display: flex;
  flex-direction: column;
  border-radius: 16px;
  border: 1.5px solid rgba(255, 255, 255, 0.16);
  background: #222226;
  color: #eef1f8;
  box-shadow: 0 12px 30px rgba(0, 0, 0, 0.42);
  pointer-events: auto;
  cursor: grab;
  user-select: none;
  transition: border-color 0.15s ease, box-shadow 0.15s ease;
}

.canvas-node:active {
  cursor: grabbing;
}

.canvas-node:hover {
  border-color: rgba(255, 255, 255, 0.32);
}

.canvas-node.is-selected {
  z-index: 4;
  border-color: #3b82f6;
  box-shadow: 0 0 0 1px rgba(59, 130, 246, 0.45), 0 16px 38px rgba(0, 0, 0, 0.55);
}

.canvas-node.is-snap-target {
  border-color: #60a5fa;
  box-shadow: 0 0 0 2px rgba(96, 165, 250, 0.4), 0 14px 32px rgba(0, 0, 0, 0.5);
}

.canvas-node.is-blocked-target {
  border-color: #f87171;
}

.node-caption {
  position: absolute;
  top: -24px;
  left: 2px;
  right: 2px;
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: #aeb5c4;
  pointer-events: auto;
}

.node-caption-text {
  max-width: 190px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 500;
}

.node-version-pill {
  padding: 1px 6px;
  border-radius: 999px;
  background: rgba(96, 165, 250, 0.18);
  color: #93c5fd;
  font-size: 10px;
  font-weight: 600;
}

.node-label-input {
  width: 150px;
  padding: 2px 6px;
  border: 1px solid #3b82f6;
  border-radius: 6px;
  background: #16171c;
  color: #f3f5fb;
  font-size: 11px;
  outline: none;
}

.archive-checkbox {
  margin-left: auto;
  width: 15px;
  height: 15px;
  accent-color: #3b82f6;
}

/* Left & Right Connection Ports */
.node-port {
  position: absolute;
  top: 50%;
  z-index: 5;
  width: 13px;
  height: 13px;
  padding: 0;
  border-radius: 999px;
  border: 2px solid #9ca3b5;
  background: #18181c;
  transform: translateY(-50%);
  cursor: crosshair;
  opacity: 0.72;
  transition: transform 0.14s ease, border-color 0.14s ease, background-color 0.14s ease, opacity 0.14s ease;
}

.node-port::after {
  content: '';
  position: absolute;
  inset: -8px;
}

.canvas-node:hover .node-port,
.canvas-node.is-selected .node-port,
.is-linking .node-port {
  opacity: 1;
}

.node-port:hover,
.node-port.is-linking-origin,
.is-snap-target .node-port {
  border-color: #60a5fa;
  background: #3b82f6;
  transform: translateY(-50%) scale(1.22);
}

.node-port-in {
  left: -7px;
}

.node-port-out {
  right: -7px;
}

/* Node Inner Surface */
.node-body {
  flex: 1;
  width: 100%;
  height: 100%;
  min-height: 0;
  border-radius: 14.5px;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}

.node-empty-state {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  color: #8b91a0;
  font-size: 12px;
}

.node-empty-icon {
  display: grid;
  place-items: center;
  width: 42px;
  height: 42px;
  border-radius: 12px;
  background: rgba(255, 255, 255, 0.055);
  color: #9ba2b2;
}

.node-empty-icon .icon {
  width: 20px;
  height: 20px;
}

.node-image-media {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
}

.node-video-media {
  width: 100%;
  height: 100%;
  background: #0a0a0d;
  object-fit: contain;
}

.node-audio-card {
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 10px;
  padding: 14px;
  background: linear-gradient(180deg, #24252c, #1c1d23);
}

.node-audio-meta {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.node-audio-badge {
  display: grid;
  place-items: center;
  flex: none;
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: rgba(96, 165, 250, 0.16);
  color: #93c5fd;
}

.node-audio-titles {
  min-width: 0;
  display: grid;
  gap: 2px;
}

.node-audio-titles strong {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
}

.node-audio-titles small {
  color: #9ba2b2;
  font-size: 11px;
  font-variant-numeric: tabular-nums;
}

.node-audio-player {
  width: 100%;
  height: 34px;
}

.node-text-body {
  flex: 1;
  padding: 14px 16px;
  overflow-y: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.6;
  font-size: 13px;
  color: #eef1f8;
  cursor: text;
}

.node-text-body.is-placeholder {
  color: #8990a0;
  font-size: 12.5px;
}

.node-text-editor {
  flex: 1;
  display: flex;
  padding: 10px;
}

.node-text-editor textarea {
  flex: 1;
  width: 100%;
  resize: none;
  border: 1px solid rgba(96, 165, 250, 0.5);
  border-radius: 10px;
  padding: 10px 12px;
  background: #17181d;
  color: #f3f5fb;
  line-height: 1.55;
  font-size: 13px;
  outline: none;
}

.node-generating {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  padding: 16px;
  text-align: center;
  background: rgba(23, 25, 34, 0.92);
}

.node-generating strong {
  font-size: 13px;
  color: #f2f5fc;
}

.node-generating small {
  font-size: 11px;
  color: #9ba3b8;
}

.node-spinner {
  width: 24px;
  height: 24px;
  border-radius: 999px;
  border: 2.5px solid rgba(96, 165, 250, 0.25);
  border-top-color: #60a5fa;
  animation: canvas-spin 0.85s linear infinite;
}

@keyframes canvas-spin {
  to { transform: rotate(360deg); }
}

/* Double-Click Node Creation Popover (Reference Screenshot 1) */
.edge-context-menu {
  position: absolute;
  z-index: 26;
  min-width: 112px;
  padding: 5px;
  border-radius: 12px;
  border: 1px solid rgba(255, 255, 255, 0.12);
  background: rgba(29, 29, 34, 0.96);
  backdrop-filter: blur(12px);
  box-shadow: 0 14px 32px rgba(0, 0, 0, 0.58);
}

.edge-context-delete {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 11px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #f87171;
  font-size: 12.5px;
  font-weight: 500;
  text-align: left;
  white-space: nowrap;
}

.edge-context-delete .icon {
  width: 15px;
  height: 15px;
}

.edge-context-delete:hover:not(:disabled),
.edge-context-delete:focus-visible {
  background: rgba(248, 113, 113, 0.16);
  color: #fca5a5;
}

.node-create-popover {
  position: absolute;
  z-index: 24;
  width: 224px;
  padding: 10px;
  border-radius: 16px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  background: #1d1d21;
  box-shadow: 0 18px 42px rgba(0, 0, 0, 0.6);
  display: grid;
  gap: 3px;
}

.node-create-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 8px 8px;
  font-size: 12px;
  font-weight: 600;
  color: #cfd4e0;
}

.popover-close {
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: #9ca3b5;
}

.popover-close:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #fff;
}

.popover-close .icon {
  width: 14px;
  height: 14px;
}

.node-create-item {
  display: flex;
  align-items: center;
  gap: 11px;
  width: 100%;
  padding: 9px 10px;
  border: 0;
  border-radius: 11px;
  background: transparent;
  color: #eef1f8;
  text-align: left;
}

.node-create-item:hover,
.node-create-item:focus-visible {
  background: rgba(255, 255, 255, 0.08);
}

.node-create-icon {
  display: grid;
  place-items: center;
  width: 30px;
  height: 30px;
  border-radius: 8px;
  color: #c9d0df;
}

.node-create-icon .icon {
  width: 17px;
  height: 17px;
}

.node-create-copy {
  display: grid;
  gap: 2px;
  min-width: 0;
}

.node-create-copy strong {
  font-size: 13px;
  font-weight: 600;
}

.node-create-copy small {
  font-size: 11px;
  color: #8f96a6;
}

/* Bottom-Left Zoom Capsule */
.canvas-zoom-bar {
  position: absolute;
  left: 16px;
  bottom: 16px;
  z-index: 16;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 10px;
  border-radius: 14px;
  border: 1px solid rgba(255, 255, 255, 0.09);
  background: rgba(28, 28, 32, 0.92);
  backdrop-filter: blur(12px);
  box-shadow: 0 10px 26px rgba(0, 0, 0, 0.45);
}

.zoom-slider {
  width: 84px;
  accent-color: #f3f5fb;
  cursor: pointer;
}

.zoom-readout {
  min-width: 42px;
  padding: 4px 6px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: #cfd5e2;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}

.zoom-readout:hover {
  background: rgba(255, 255, 255, 0.08);
  color: #fff;
}

.shortcuts-popover {
  position: absolute;
  left: 0;
  bottom: calc(100% + 10px);
  width: 288px;
  padding: 12px 14px;
  border-radius: 14px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  background: #1d1d22;
  box-shadow: 0 16px 36px rgba(0, 0, 0, 0.55);
  color: #d8dde8;
  font-size: 12px;
}

.shortcuts-popover ul {
  margin: 8px 0 0;
  padding-left: 16px;
  display: grid;
  gap: 5px;
  color: #9ea6b7;
}

/* Bottom-Center Floating Tool Dock */
.canvas-dock {
  position: absolute;
  left: 50%;
  bottom: 16px;
  transform: translateX(-50%);
  z-index: 16;
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 6px 10px;
  border-radius: 15px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  background: rgba(28, 28, 32, 0.94);
  backdrop-filter: blur(12px);
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.5);
  max-width: calc(100% - 24px);
  overflow-x: auto;
}

.dock-icon-btn {
  display: inline-grid;
  place-items: center;
  width: 32px;
  height: 32px;
  flex: none;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: #cfd5e2;
  font-size: 12.5px;
  font-weight: 600;
}

.dock-icon-btn .icon {
  width: 16.5px;
  height: 16.5px;
}

.dock-icon-btn:hover:not(:disabled) {
  background: rgba(255, 255, 255, 0.1);
  color: #fff;
}

.dock-icon-btn.is-active {
  background: rgba(255, 255, 255, 0.14);
  color: #fff;
}

.dock-icon-btn:disabled {
  opacity: 0.36;
}

.dock-icon-btn.is-eraser-btn {
  color: #f87171;
}

.dock-icon-btn.is-eraser-btn.is-active {
  background: rgba(248, 113, 113, 0.2);
  color: #fca5a5;
}

.dock-icon-btn.is-danger-btn {
  color: #f87171;
}

.dock-icon-btn.is-danger-btn:hover:not(:disabled) {
  background: rgba(248, 113, 113, 0.18);
  color: #fecaca;
}

.dock-divider {
  width: 1px;
  height: 18px;
  margin-inline: 3px;
  background: rgba(255, 255, 255, 0.11);
  flex: none;
}

.canvas-file-drop {
  position: absolute;
  inset: 14px;
  z-index: 25;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  border: 2px dashed #60a5fa;
  border-radius: 16px;
  color: #f3f5fb;
  background: rgba(20, 28, 44, 0.84);
  pointer-events: none;
  font-weight: 600;
}

@media (max-width: 820px) {
  .canvas-zoom-bar {
    bottom: 70px;
    left: 12px;
  }
  .canvas-dock {
    bottom: 12px;
  }
}
</style>
