<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { assetProjectsPath } from './asset-library'
import AssetProjectForm from './AssetProjectForm.vue'
import {
  canvasAudioUrl,
  canvasImageUrl,
  canvasMediaKey,
  isCanvasMediaEmpty,
  isCanvasTextEntryTarget,
  projectAssetsPath,
  projectAudioUploadPath,
  wouldCreateCanvasCycle,
} from './canvas-images'
import CanvasNodeComposer from './CanvasNodeComposer.vue'
import CommerceRecomposeWorkbench from './CommerceRecomposeWorkbench.vue'
import Icon from './Icon.vue'
import ProjectCanvasSurface from './ProjectCanvasSurface.vue'
import ProjectImageEdits from './ProjectImageEdits.vue'
import ProjectVideoWorkbench from './ProjectVideoWorkbench.vue'
import VideoAudioWorkbench from './VideoAudioWorkbench.vue'
import WorkThumbnail from './WorkThumbnail.vue'

const props = defineProps({
  owner: { type: String, default: '' },
  referenceAvailable: Boolean,
  incoming: { type: Object, default: null },
  targetProjectId: { type: String, default: '' },
  targetTaskId: { type: String, default: '' },
  projectUpdate: { type: Object, default: null },
  generationMode: { type: String, default: 'ECONOMY' },
  imageModelId: { type: String, default: '' },
  availableCredits: { type: [Number, String], default: null },
  skillRequest: { type: Object, default: null },
})

const emit = defineEmits([
  'login',
  'session-expired',
  'open-task',
  'incoming-done',
  'dirty-change',
  'target-opened',
  'target-canceled',
  'workspace-change',
  'image-edit-submitted',
  'image-edit-settled',
  'use-project-reference',
  'project-asset-removed',
  'feedback',
  'open-skills',
  'skill-consumed',
  'open-asset-project',
  'back',
])

const projectEndpoint = '/canvas/projects'
const referenceEndpoint = '/assets/reference-images'
const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const maxProjects = 30
const maxItems = 200
const maxEdges = 400
const maxImageBytes = 5 * 1024 * 1024
const maxVideoBytes = 25 * 1024 * 1024
const maxAudioBytes = 20 * 1024 * 1024
const maxLayoutBytes = 240 * 1024
const maxRequestBytes = 256 * 1024
const maxUndoSteps = 40
const layoutKey = 'merchvibe.canvas.layout.v2'

function readLayoutPreference() {
  try { return JSON.parse(localStorage.getItem(layoutKey)) || {} } catch { return {} }
}

const savedLayout = readLayoutPreference()
const projectsOpen = ref(savedLayout.projectsOpen === true)
const projects = shallowRef([])
const projectQuery = ref('')
const active = shallowRef(null)
const title = ref('')
const items = shallowRef([])
const edges = shallowRef([])
const viewportState = shallowRef(null)
const inlineEditDirty = ref(false)
const selectedId = ref('')
const selectedEdgeId = ref('')
const selectedAnchor = shallowRef(null)

const undoStack = shallowRef([])
const redoStack = shallowRef([])

const imageEditDialog = shallowRef(null)
const toolModal = shallowRef(null) // { kind: 'video-edit' | 'audio' | 'commerce', itemId, taskId, type, skill, source, token }
const surface = ref(null)

const loadingList = ref(false)
const operation = ref('')
const listError = ref('')
const pageError = ref('')
const saveConflict = ref(false)
const saveNotice = ref('')
const creationOpen = ref(false)
const newTitle = ref('')
const newTitleInput = ref(null)
const pending = shallowRef(null)

const picker = ref('')
const pickerTarget = shallowRef(null) // null | { mode: 'fill-node' | 'upstream-ref', nodeId: string }
const sourceItems = shallowRef([])
const sourceCursor = ref('')
const sourceLoading = ref(false)
const sourceError = ref('')
const sourceQuery = ref('')
const libraryProjects = shallowRef([])
const libraryProjectId = ref('')
const librarySelection = ref(new Set())

const fileInput = ref(null)
const projectFileInput = ref(null)
const nodeUploadInput = ref(null)
const nodeUploadAccept = ref('image/jpeg,image/png,.jpg,.jpeg,.png')
const nodeUploadContext = shallowRef(null) // { mode: 'into-node' | 'upstream-ref', nodeId, expectedType }
const uploadProgress = ref('')
const uploadReport = shallowRef(null)

const archiveOpen = ref(false)
const archiveSelection = ref(new Set())
const createdAssetProject = shallowRef(null)

const activeNodeTasks = ref({}) // { [nodeId]: task }
let pollTimer = 0
let session = null
let sourceRequest = null
let appliedSourceQuery = ''
let attemptedTarget = ''
let attemptedSkill = null
let refreshingProject = false
const generatedUpdates = new Map()

const selectedNode = computed(() => items.value.find(item => item.id === selectedId.value) || null)
const selectedVersions = computed(() => (selectedId.value && active.value?.imageVersions?.[selectedId.value]) || [])
const canUndo = computed(() => undoStack.value.length > 0)
const canRedo = computed(() => redoStack.value.length > 0)

const dirty = computed(() => Boolean(active.value && (
  cleanTitle() !== active.value.title
  || items.value !== active.value.items
  || edges.value !== (active.value.edges || [])
  || inlineEditDirty.value
)))
const locked = computed(() => Boolean(operation.value || pending.value))
const atCapacity = computed(() => items.value.length >= maxItems)
const canSave = computed(() => dirty.value && !locked.value && Boolean(cleanTitle()))
const canUpload = computed(() => Boolean(active.value && !locked.value && !atCapacity.value))

const visibleProjects = computed(() => {
  const query = projectQuery.value.trim().toLocaleLowerCase()
  return query ? projects.value.filter(project => project.title.toLocaleLowerCase().includes(query)) : projects.value
})

const incomingMedia = computed(() => {
  if (!props.incoming) return []
  const sources = props.incoming.items ?? [props.incoming]
  return Array.isArray(sources)
    ? uniqueMedia(sources.map(source => mediaReference({ sourceType: 'TASK', ...source })))
    : []
})

const archiveMedia = computed(() => uniqueMedia(items.value.flatMap(item => {
  const versions = active.value?.imageVersions?.[item.id] || []
  return [mediaReference(item), ...versions.map((source, index) => mediaReference({
    ...source,
    type: item.type,
    label: item.imageNames?.[canvasMediaKey(source)] || `历史版本 ${index + 1}`,
  }))]
})))

const selectedArchiveMedia = computed(() => archiveMedia.value.filter(item => archiveSelection.value.has(canvasMediaKey(item))))
const selectedLibraryMedia = computed(() => sourceItems.value.filter(item => librarySelection.value.has(canvasMediaKey(item))))
const retryFiles = computed(() => (uploadReport.value?.errors || []).filter(error => error.retryable).map(error => error.file))
const imageEditItem = computed(() => items.value.find(item => item.id === imageEditDialog.value?.itemId))

const projectStatus = computed(() => {
  if (operation.value === 'save') return '保存中…'
  if (dirty.value) return '未保存'
  if (saveNotice.value) return saveNotice.value
  if (active.value) return '已保存'
  return ''
})

function saveLayoutPreference() {
  try { localStorage.setItem(layoutKey, JSON.stringify({ projectsOpen: projectsOpen.value })) } catch { }
}

function toggleProjects() {
  projectsOpen.value = !projectsOpen.value
  saveLayoutPreference()
}

function cleanTitle() {
  return title.value.trim()
}

function cloneGraphSnapshot() {
  return {
    items: items.value.map(item => ({
      ...item,
      ...(item.draft ? { draft: { ...item.draft } } : {}),
      ...(item.imageNames ? { imageNames: { ...item.imageNames } } : {}),
    })),
    edges: edges.value.map(edge => ({ ...edge })),
  }
}

function pushUndoSnapshot() {
  const snap = cloneGraphSnapshot()
  const next = [...undoStack.value, snap]
  if (next.length > maxUndoSteps) next.shift()
  undoStack.value = next
  redoStack.value = []
}

function undoGraph() {
  if (locked.value || !undoStack.value.length) return
  surface.value?.commitActiveEdit?.()
  const previous = undoStack.value.at(-1)
  redoStack.value = [...redoStack.value, cloneGraphSnapshot()]
  undoStack.value = undoStack.value.slice(0, -1)
  items.value = previous.items
  edges.value = previous.edges
  if (selectedId.value && !items.value.some(item => item.id === selectedId.value)) selectedId.value = ''
  if (selectedEdgeId.value && !edges.value.some(edge => edge.id === selectedEdgeId.value)) selectedEdgeId.value = ''
}

function redoGraph() {
  if (locked.value || !redoStack.value.length) return
  surface.value?.commitActiveEdit?.()
  const next = redoStack.value.at(-1)
  undoStack.value = [...undoStack.value, cloneGraphSnapshot()]
  redoStack.value = redoStack.value.slice(0, -1)
  items.value = next.items
  edges.value = next.edges
}

function showFailure(error, signal, field) {
  if (signal?.aborted) return
  if (error.status === 401) emit('session-expired')
  else field.value = error.message
}

function formatDate(value) {
  const date = new Date(value)
  return value && Number.isFinite(date.valueOf())
    ? date.toLocaleDateString('zh-CN', { month: 'short', day: 'numeric' })
    : ''
}

function closePicker() {
  sourceRequest?.abort()
  picker.value = ''
  pickerTarget.value = null
  sourceItems.value = []
  sourceCursor.value = ''
  sourceError.value = ''
  sourceQuery.value = ''
  libraryProjects.value = []
  libraryProjectId.value = ''
  librarySelection.value.clear()
  appliedSourceQuery = ''
  sourceLoading.value = false
}

function recordProject(project) {
  const normalized = {
    ...project,
    edges: Array.isArray(project.edges) ? project.edges : [],
  }
  active.value = normalized
  const summary = { id: normalized.id, title: normalized.title, version: normalized.version, updatedAt: normalized.updatedAt }
  projects.value = [summary, ...projects.value.filter(item => item.id !== normalized.id)]
}

function validateProject(project, expectedId) {
  if (!uuid.test(project?.id || '') || (expectedId && project.id !== expectedId) || !Array.isArray(project.items)) {
    throw new Error('无法读取该项目。')
  }
}

function applyProject(project, resetHistory = true) {
  validateProject(project)
  const changedProject = active.value?.id !== project.id
  recordProject(project)
  title.value = project.title
  items.value = project.items
  edges.value = Array.isArray(project.edges) ? project.edges : []
  viewportState.value = project.viewport || null
  inlineEditDirty.value = false
  saveConflict.value = false
  if (changedProject || resetHistory) {
    undoStack.value = []
    redoStack.value = []
  }
  if (changedProject) {
    selectedId.value = ''
    selectedEdgeId.value = ''
    selectedAnchor.value = null
    toolModal.value = null
    uploadReport.value = null
    closeArchive()
    createdAssetProject.value = null
    activeNodeTasks.value = {}
    void restoreRunningTasks(project.id)
  } else if (selectedId.value && !items.value.some(item => item.id === selectedId.value)) {
    selectedId.value = ''
  }
  closePicker()
  try { sessionStorage.setItem('merchvibe.canvas.' + props.owner, project.id) } catch { }
}

async function restoreRunningTasks(projectId) {
  const signal = session?.signal
  if (!signal || signal.aborted || !uuid.test(projectId)) return
  try {
    const rows = await call('/generation/tasks', { signal })
    if (signal.aborted || active.value?.id !== projectId || !Array.isArray(rows)) return
    const next = { ...activeNodeTasks.value }
    for (const task of rows) {
      if (task.canvasProjectId === projectId && task.canvasTargetItemId
          && ['QUEUED', 'RUNNING'].includes(task.status)) {
        next[task.canvasTargetItemId] = task
      }
    }
    activeNodeTasks.value = next
    scheduleNodeTaskPoll()
  } catch { }
}

function onNodeTaskSubmitted({ nodeId, task }) {
  activeNodeTasks.value = { ...activeNodeTasks.value, [nodeId]: task }
  emit('image-edit-submitted', task)
  scheduleNodeTaskPoll()
}

function scheduleNodeTaskPoll() {
  clearTimeout(pollTimer)
  if (!Object.keys(activeNodeTasks.value).length || !session || session.signal.aborted) return
  pollTimer = window.setTimeout(pollNodeTasks, 2200)
}

async function pollNodeTasks() {
  const signal = session?.signal
  const projectId = active.value?.id
  const entries = Object.entries(activeNodeTasks.value)
  if (!entries.length || !signal || signal.aborted || !projectId) return

  const next = { ...activeNodeTasks.value }
  const settledIds = []
  for (const [nodeId, currentTask] of entries) {
    const id = currentTask.id || currentTask.taskId
    if (!uuid.test(id || '')) {
      delete next[nodeId]
      continue
    }
    try {
      const latest = await call(`/generation/tasks/${id}`, { signal })
      if (signal.aborted || active.value?.id !== projectId) return
      if (['SUCCEEDED', 'COMPLETED', 'SUCCESS'].includes(latest.status)) {
        delete next[nodeId]
        settledIds.push(id)
      } else if (['FAILED', 'CANCELED', 'CANCELLED'].includes(latest.status)) {
        delete next[nodeId]
        pageError.value = latest.errorHint || '节点生成未完成，冻结积分已自动退回。'
        emit('image-edit-settled')
      } else {
        next[nodeId] = latest
      }
    } catch (err) {
      if (err.status === 404) delete next[nodeId]
    }
  }
  activeNodeTasks.value = next
  if (settledIds.length) {
    queueGeneratedUpdates(projectId, settledIds)
    await refreshGeneratedProject()
    emit('image-edit-settled')
  }
  scheduleNodeTaskPoll()
}

async function loadProjects() {
  const signal = session?.signal
  if (!signal || signal.aborted || loadingList.value) return
  loadingList.value = true
  listError.value = ''
  try {
    const rows = await call(projectEndpoint, { signal })
    if (signal.aborted) return
    if (!Array.isArray(rows)) throw new Error('无法读取项目列表。')
    projects.value = rows
    if (!active.value && !operation.value && !uuid.test(props.targetProjectId)
        && !uuid.test(props.skillRequest?.projectId || '')) {
      if (rows.length) {
        let remembered
        try { remembered = sessionStorage.getItem('merchvibe.canvas.' + props.owner) } catch { }
        await loadProject(rows.find(row => row.id === remembered)?.id || rows[0].id)
      } else {
        // First time entering Infinite Canvas: automatically initialize "无限画布 1"
        await createProject('无限画布 1')
      }
    }
  } catch (error) {
    showFailure(error, signal, listError)
  } finally {
    if (!signal.aborted) loadingList.value = false
  }
}

async function loadProject(id, targetTaskId = null, skill = null) {
  const signal = session?.signal
  if (!uuid.test(id || '') || !signal || signal.aborted || operation.value) return
  operation.value = 'open'
  pageError.value = ''
  saveNotice.value = ''
  try {
    const result = await call(`${projectEndpoint}/${id}`, { signal })
    if (signal.aborted) return
    validateProject(result, id)
    applyProject(result, true)
    if (skill && props.skillRequest?.token === skill.token) showSkillModal(skill)
    if (targetTaskId !== null) {
      focusTaskNode(targetTaskId, true)
      emit('target-opened', id)
    }
  } catch (error) {
    showFailure(error, signal, pageError)
    if (!signal.aborted && targetTaskId !== null) emit('target-canceled', id)
  } finally {
    if (!signal.aborted) operation.value = ''
    if (!signal.aborted && skill) emit('skill-consumed', skill.token)
  }
}

function focusTaskNode(taskId, fit = false) {
  const card = items.value.find(item => item.sourceType === 'TASK' && item.sourceId === taskId)
  if (card) {
    selectedId.value = card.id
    void nextTick(() => surface.value?.focusItem?.(card.id))
  } else if (fit) {
    void nextTick(() => surface.value?.fitView?.())
  }
}

function requestChange(action, value) {
  if (locked.value) return
  surface.value?.commitActiveEdit?.()
  if (dirty.value) pending.value = { action, value }
  else performChange(action, value)
}

function performChange(action, value) {
  pending.value = null
  if (action === 'create') void createProject(value)
  else if (action === 'target') void loadProject(value.id, value.taskId)
  else if (action === 'skill') void loadProject(value.projectId, null, value)
  else void loadProject(value)
}

function continueEditing() {
  if (pending.value?.action === 'target') emit('target-canceled', pending.value.value.id)
  if (pending.value?.action === 'skill') emit('skill-consumed', pending.value.value.token)
  pending.value = null
}

function openRequestedProject() {
  const id = props.targetProjectId
  const taskId = props.targetTaskId
  const target = `${id}:${taskId}`
  if (!uuid.test(id)) {
    attemptedTarget = ''
    return
  }
  if (!props.owner || loadingList.value || locked.value || target === attemptedTarget) return
  attemptedTarget = target
  if (id === active.value?.id) {
    focusTaskNode(taskId)
    emit('target-opened', id)
  } else requestChange('target', { id, taskId })
}

function showSkillModal(request) {
  if (['MUSIC', 'VOICE'].includes(request.skill)) {
    toolModal.value = {
      kind: 'audio',
      skill: request.skill,
      itemId: request.itemId || selectedId.value,
      token: request.token || randomUuid(),
    }
  } else if (request.source === 'EXISTING') {
    toolModal.value = {
      kind: 'commerce',
      type: request.type === 'VIDEO' ? 'VIDEO' : 'IMAGE',
      itemId: request.itemId || selectedId.value,
      token: request.token || randomUuid(),
    }
  } else if (request.type === 'VIDEO') {
    toolModal.value = {
      kind: 'video-edit',
      commerceOpen: true,
      selection: { commerceToken: request.token || randomUuid() },
    }
  }
}

function openRequestedSkill() {
  const request = props.skillRequest
  if (!request || !uuid.test(request.projectId || '') || !request.token || !['IMAGE', 'VIDEO'].includes(request.type)
      || !['NEW', 'EXISTING'].includes(request.source)) return
  if (!props.owner || loadingList.value || locked.value || attemptedSkill === request.token) return
  attemptedSkill = request.token
  if (request.projectId !== active.value?.id) {
    requestChange('skill', request)
    return
  }
  showSkillModal(request)
  emit('skill-consumed', request.token)
}

function openSkills(itemId = selectedId.value) {
  if (!active.value) return
  const selected = items.value.find(item => item.id === itemId)
  const type = selected?.type === 'VIDEO' ? 'VIDEO' : 'IMAGE'
  emit('open-skills', { projectId: active.value.id, type, itemId: selected?.id })
}

async function openCreation() {
  if (locked.value) return
  if (!projectsOpen.value) {
    projectsOpen.value = true
    saveLayoutPreference()
  }
  creationOpen.value = true
  newTitle.value = `无限画布 ${projects.value.length + 1}`
  await nextTick()
  newTitleInput.value?.focus()
  newTitleInput.value?.select()
}

async function createProject(name) {
  const signal = session?.signal
  if (!signal || signal.aborted || operation.value || !name) return
  operation.value = 'create'
  pageError.value = ''
  saveNotice.value = ''
  try {
    const result = await call(projectEndpoint, { method: 'POST', body: { title: name }, signal })
    if (signal.aborted) return
    applyProject(result, true)
    creationOpen.value = false
    newTitle.value = ''
    projectQuery.value = ''
  } catch (error) {
    showFailure(error, signal, pageError)
  } finally {
    if (!signal.aborted) operation.value = ''
  }
}

async function saveProject({ silent = false } = {}) {
  if (surface.value?.commitActiveEdit?.() === false) return false
  const signal = session?.signal
  if (!signal || signal.aborted || !active.value) return false
  if (!dirty.value) return true
  if (locked.value || !cleanTitle()) return false
  const project = active.value
  const body = {
    title: cleanTitle(),
    version: project.version,
    items: items.value,
    edges: edges.value,
    ...(viewportState.value ? { viewport: viewportState.value } : {}),
  }
  const encoder = new TextEncoder()
  if (encoder.encode(JSON.stringify(body.items)).byteLength + encoder.encode(JSON.stringify(body.edges)).byteLength > maxLayoutBytes
      || encoder.encode(JSON.stringify(body)).byteLength > maxRequestBytes) {
    pageError.value = '当前画布节点或文案超出单项目容量上限，请精简后再保存。'
    return false
  }
  operation.value = 'save'
  pageError.value = ''
  saveConflict.value = false
  try {
    const result = await call(`${projectEndpoint}/${project.id}`, { method: 'PUT', body, signal })
    if (signal.aborted) return false
    const selection = selectedId.value
    applyProject(result, false)
    if (items.value.some(item => item.id === selection)) selectedId.value = selection
    if (!silent) saveNotice.value = '已保存'
    return true
  } catch (error) {
    if (!signal.aborted && error.code === 'CANVAS_VERSION_CONFLICT') saveConflict.value = true
    showFailure(error, signal, pageError)
    return false
  } finally {
    if (!signal.aborted) operation.value = ''
  }
}

async function ensureSaved() {
  if (!dirty.value) return true
  return await saveProject({ silent: true })
}

function findPlacement(cards = items.value, startX = 120, startY = 120) {
  const columns = 3
  const stepX = 330
  const stepY = 250
  for (let slot = 0; slot < maxItems; slot += 1) {
    const x = startX + (slot % columns) * stepX
    const y = startY + Math.floor(slot / columns) * stepY
    const occupied = cards.some(card => card.type !== 'GROUP' && Math.abs(card.x - x) < 280 && Math.abs(card.y - y) < 210)
    if (!occupied) return { x, y }
  }
  return { x: startX, y: startY + cards.length * 48 }
}

function createCanvasNode({ type, x, y }) {
  if (!active.value || locked.value || atCapacity.value) return
  pushUndoSnapshot()
  const id = randomUuid()
  const defaults = {
    TEXT: { label: '文本', text: '' },
    IMAGE: { label: '图片' },
    VIDEO: { label: '视频' },
    AUDIO: { label: '音频' },
    GROUP: { label: `编组 ${items.value.filter(i => i.type === 'GROUP').length + 1}`, width: 560, height: 390 },
  }[type] || { label: '图片' }

  let finalX = x
  let finalY = y
  let extra = {}
  if (type === 'GROUP' && selectedNode.value && selectedNode.value.type !== 'GROUP') {
    finalX = selectedNode.value.x - 44
    finalY = selectedNode.value.y - 56
    extra = { width: 580, height: 340 }
  }

  const node = { id, type, x: finalX, y: finalY, ...defaults, ...extra }
  items.value = [...items.value, node]
  selectedEdgeId.value = ''
  selectedId.value = id
}

function connectNodes({ sourceId, targetId }) {
  if (!active.value || locked.value || edges.value.length >= maxEdges) return
  if (sourceId === targetId) return
  if (edges.value.some(edge => edge.sourceId === sourceId && edge.targetId === targetId)) return
  if (wouldCreateCanvasCycle(edges.value, sourceId, targetId)) {
    pageError.value = '节点连线不能形成循环引用。'
    return
  }
  pageError.value = ''
  pushUndoSnapshot()
  edges.value = [...edges.value, { id: randomUuid(), sourceId, targetId }]
}

function disconnectEdge(edgeId) {
  if (!active.value || locked.value) return
  if (!edges.value.some(edge => edge.id === edgeId)) return
  pushUndoSnapshot()
  edges.value = edges.value.filter(edge => edge.id !== edgeId)
  if (selectedEdgeId.value === edgeId) selectedEdgeId.value = ''
}

function moveNodes(moves) {
  if (locked.value) return
  const list = Array.isArray(moves) ? moves : [moves]
  if (!list.length) return
  const map = new Map(list.map(m => [m.id, m]))
  pushUndoSnapshot()
  items.value = items.value.map(item => {
    const moved = map.get(item.id)
    return moved ? { ...item, x: moved.x, y: moved.y } : item
  })
}

function resizeNode({ id, width, height }) {
  if (locked.value) return
  pushUndoSnapshot()
  items.value = items.value.map(item => (item.id === id ? { ...item, width, height } : item))
}

function updateNodeText({ id, text }) {
  if (locked.value) return
  pushUndoSnapshot()
  items.value = items.value.map(item => (item.id === id ? { ...item, text } : item))
}

function updateNodeLabel({ id, label }) {
  if (locked.value) return
  pushUndoSnapshot()
  items.value = items.value.map(item => (item.id === id ? { ...item, label } : item))
}

function updateNodeDraft({ id, draft }) {
  const current = items.value.find(item => item.id === id)
  if (!current) return
  const cleaned = Object.fromEntries(Object.entries(draft || {}).filter(([, v]) => v !== undefined && v !== ''))
  const nextDraft = Object.keys(cleaned).length ? cleaned : undefined
  if (JSON.stringify(current.draft || null) === JSON.stringify(nextDraft || null)) return
  items.value = items.value.map(item => {
    if (item.id !== id) return item
    const copy = { ...item }
    if (nextDraft) copy.draft = nextDraft
    else delete copy.draft
    return copy
  })
}

function removeItem(id) {
  if (locked.value || !items.value.some(item => item.id === id)) return
  pushUndoSnapshot()
  items.value = items.value.filter(item => item.id !== id)
  edges.value = edges.value.filter(edge => edge.sourceId !== id && edge.targetId !== id)
  if (selectedId.value === id) {
    selectedId.value = ''
    selectedAnchor.value = null
  }
}

async function openImageEditModal(itemId) {
  if (!active.value || locked.value) return
  const item = items.value.find(card => card.id === itemId)
  if (!item || !canvasImageUrl(item, active.value.id)) return
  const ok = await ensureSaved()
  if (!ok) return
  imageEditDialog.value = {
    projectId: active.value.id,
    itemId,
    openingMode: props.generationMode,
    openingModelId: props.imageModelId,
  }
}

async function openVideoEditModal(node) {
  if (!active.value || locked.value || node?.sourceType !== 'TASK') return
  const ok = await ensureSaved()
  if (!ok) return
  toolModal.value = {
    kind: 'video-edit',
    selection: { itemId: node.id, taskId: node.sourceId },
  }
}

async function openAudioSkillModal(node) {
  if (!active.value || locked.value || node?.sourceType !== 'TASK') return
  const ok = await ensureSaved()
  if (!ok) return
  toolModal.value = {
    kind: 'audio',
    skill: 'VOICE',
    itemId: node.id,
    token: randomUuid(),
  }
}

async function openCommerceSkillModal(node) {
  if (!active.value || locked.value || node?.sourceType !== 'TASK') return
  const ok = await ensureSaved()
  if (!ok) return
  toolModal.value = {
    kind: 'commerce',
    type: node.type,
    itemId: node.id,
    token: randomUuid(),
  }
}

async function undoNodeVersion(node) {
  if (!active.value || locked.value || !node || node.sourceType !== 'TASK') return
  const ok = await ensureSaved()
  if (!ok) return
  try {
    if (node.type === 'VIDEO') {
      await mutateVideoVersion({ taskId: node.sourceId, itemId: node.id, undo: true })
    } else if (node.type === 'IMAGE') {
      const result = await call(`${projectEndpoint}/${active.value.id}/image-edits/undo`, {
        method: 'POST',
        body: { version: active.value.version, itemId: node.id, expectedTaskId: node.sourceId },
        signal: session?.signal,
      })
      applyProject(result, false)
      selectedId.value = node.id
      saveNotice.value = '已恢复上一版本'
    }
  } catch (err) {
    pageError.value = err.message || '无法恢复上一版本'
  }
}

async function mutateImageEdit({ taskId, action, itemId, expectedTaskId }) {
  const project = active.value
  const signal = session?.signal
  if (!signal || signal.aborted || !project || locked.value || imageEditDialog.value?.projectId !== project.id) {
    throw new Error('当前项目正在处理其他操作，请稍后重试。')
  }
  if (dirty.value) {
    const ok = await ensureSaved()
    if (!ok) throw new Error('请先保存当前画布后再应用修改。')
  }
  operation.value = 'image-edit'
  pageError.value = ''
  const prefix = `${projectEndpoint}/${active.value.id}/image-edits`
  const path = taskId ? `${prefix}/${encodeURIComponent(taskId)}/apply` : `${prefix}/undo`
  const body = taskId
    ? { version: active.value.version, action }
    : { version: active.value.version, itemId, expectedTaskId }
  try {
    const result = await call(path, { method: 'POST', body, signal })
    if (signal.aborted) return
    const selection = selectedId.value
    validateProject(result, active.value.id)
    applyProject(result, false)
    if (items.value.some(item => item.id === selection)) selectedId.value = selection
    saveNotice.value = action === 'ADD' ? '已另存为新节点' : action === 'REPLACE' ? '已应用局部修改' : '已恢复上一版本'
  } finally {
    if (!signal.aborted) operation.value = ''
  }
}

async function mutateVideoVersion({ taskId, itemId, undo }) {
  const project = active.value
  const signal = session?.signal
  if (!project || !signal || signal.aborted || locked.value || !uuid.test(taskId || '')) {
    throw new Error('当前项目正在处理其他操作，请稍后重试。')
  }
  if (dirty.value) {
    const ok = await ensureSaved()
    if (!ok) throw new Error('请先保存当前画布布局。')
  }
  operation.value = 'video-edit'
  try {
    const prefix = `${projectEndpoint}/${active.value.id}/video-edits`
    const path = undo ? `${prefix}/undo` : `${prefix}/${taskId}/apply`
    const result = await call(path, {
      method: 'POST',
      signal,
      body: { version: active.value.version, ...(undo ? { itemId, expectedTaskId: taskId } : {}) },
    })
    if (signal.aborted || active.value?.id !== project.id) return
    validateProject(result, project.id)
    const selection = selectedId.value
    applyProject(result, false)
    if (items.value.some(item => item.id === selection)) selectedId.value = selection
    saveNotice.value = undo ? '已恢复上一版本' : '视频已更新，原片已保留'
  } finally {
    if (!signal.aborted) operation.value = ''
  }
}

function finishModalTask(task) {
  const id = task.id || task.taskId
  if (task.status === 'SUCCEEDED' && !task.videoEdit && active.value?.id === task.canvasProjectId && uuid.test(id || '')) {
    queueGeneratedUpdates(task.canvasProjectId, [id])
    void refreshGeneratedProject()
  }
  emit('image-edit-settled')
}

function finishImageEdits(tasks) {
  const taskIds = tasks.filter(task => task.status === 'SUCCEEDED' && task.imageEdit?.autoReplace)
    .map(task => task.id || task.taskId)
  if (taskIds.length && active.value) {
    queueGeneratedUpdates(active.value.id, taskIds)
    void refreshGeneratedProject()
  }
  emit('image-edit-settled')
}

function queueGeneratedUpdates(projectId, taskIds) {
  const updates = generatedUpdates.get(projectId) || new Set()
  taskIds.forEach(id => updates.add(id))
  generatedUpdates.set(projectId, updates)
}

function mergeGeneratedProject(project) {
  const previous = active.value
  if (!previous || project.version < previous.version) return
  const selection = selectedId.value
  if (!dirty.value) {
    applyProject(project, false)
  } else {
    // Merge newly delivered task media into existing node IDs and append any newly spawned nodes while preserving local coordinates/drafts
    const serverById = new Map(project.items.map(item => [item.id, item]))
    const localIds = new Set(items.value.map(item => item.id))
    const mergedItems = items.value.map(local => {
      const server = serverById.get(local.id)
      if (server && server.sourceType === 'TASK' && (local.sourceId !== server.sourceId || local.sourceType !== server.sourceType)) {
        return {
          ...local,
          sourceType: server.sourceType,
          sourceId: server.sourceId,
          mediaIndex: server.mediaIndex,
          label: local.label || server.label,
        }
      }
      return local
    })
    for (const serverItem of project.items) {
      if (!localIds.has(serverItem.id)) mergedItems.push(serverItem)
    }
    recordProject(project)
    items.value = mergedItems
  }
  if (items.value.some(item => item.id === selection)) selectedId.value = selection
  saveNotice.value = '生成结果已回填到节点'
}

async function refreshGeneratedProject() {
  const projectId = active.value?.id
  const taskIds = generatedUpdates.get(projectId)
  const signal = session?.signal
  if (!taskIds?.size || !signal || signal.aborted || refreshingProject || locked.value) return
  generatedUpdates.delete(projectId)
  refreshingProject = true
  try {
    const project = await call(`${projectEndpoint}/${projectId}`, { signal })
    if (signal.aborted || active.value?.id !== projectId) return
    validateProject(project, projectId)
    mergeGeneratedProject(project)
  } catch (error) {
    if (active.value?.id === projectId) showFailure(error, signal, pageError)
  } finally {
    refreshingProject = false
    if (generatedUpdates.has(active.value?.id) && !locked.value) void refreshGeneratedProject()
  }
}

/* File Upload & Library Asset Picker */
function requestUploadIntoNode(node) {
  if (!active.value || locked.value) return
  nodeUploadContext.value = { mode: 'into-node', nodeId: node.id, expectedType: node.type }
  nodeUploadAccept.value = node.type === 'VIDEO'
    ? 'video/mp4,.mp4'
    : node.type === 'AUDIO'
      ? 'audio/mpeg,audio/wav,.mp3,.wav'
      : 'image/jpeg,image/png,.jpg,.jpeg,.png'
  void nextTick(() => nodeUploadInput.value?.click())
}

function requestAddReferenceUpload(node) {
  if (!active.value || locked.value || atCapacity.value) return
  nodeUploadContext.value = { mode: 'upstream-ref', nodeId: node.id, expectedType: 'IMAGE' }
  nodeUploadAccept.value = 'image/jpeg,image/png,.jpg,.jpeg,.png'
  void nextTick(() => nodeUploadInput.value?.click())
}

function requestAddReferenceLibrary(node) {
  if (!active.value || locked.value || atCapacity.value) return
  pickerTarget.value = { mode: 'upstream-ref', nodeId: node.id }
  picker.value = 'work'
  void loadSources()
}

function chooseTargetedNodeFile(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  const ctx = nodeUploadContext.value
  nodeUploadContext.value = null
  if (!file || !ctx) return
  void uploadTargetedFile(file, ctx)
}

function classifyUploadFile(file) {
  const name = file.name || ''
  if (file.type === 'video/mp4' || /\.mp4$/i.test(name)) {
    if (!file.size || file.size > maxVideoBytes) return { error: 'MP4 视频须大于 0 字节且不超过 25 MiB。' }
    return { kind: 'VIDEO', contentType: 'video/mp4' }
  }
  if (['audio/mpeg', 'audio/mp3', 'audio/wav', 'audio/x-wav'].includes(file.type) || /\.(mp3|wav)$/i.test(name)) {
    if (!file.size || file.size > maxAudioBytes) return { error: '音频须为不超过 20 MiB 的 MP3 或 WAV 文件。' }
    const wav = file.type.includes('wav') || /\.wav$/i.test(name)
    return { kind: 'AUDIO', contentType: wav ? 'audio/wav' : 'audio/mpeg' }
  }
  if (['image/jpeg', 'image/png'].includes(file.type) || /\.(jpe?g|png)$/i.test(name)) {
    if (!file.size || file.size > maxImageBytes) return { error: '图片须大于 0 字节且不超过 5 MiB。' }
    return { kind: 'IMAGE', contentType: file.type || (/\.png$/i.test(name) ? 'image/png' : 'image/jpeg') }
  }
  return { error: '仅支持 JPG/PNG 图片、MP4 视频或 MP3/WAV 音频。' }
}

async function uploadSingleAssetToProject(projectId, file, classification, signal) {
  if (classification.kind === 'AUDIO') {
    const audio = await call(projectAudioUploadPath(projectId), {
      method: 'POST',
      body: file,
      signal,
      headers: { 'Content-Type': classification.contentType },
    })
    return {
      type: 'AUDIO',
      sourceType: 'UPLOAD',
      sourceId: audio.id,
      durationMs: audio.durationMs,
      label: file.name.slice(0, 80),
    }
  }
  const asset = await call(projectAssetsPath(projectId), {
    method: 'POST',
    body: file,
    signal,
    headers: { 'Content-Type': classification.contentType },
  })
  return {
    type: classification.kind,
    sourceType: 'UPLOAD',
    sourceId: asset.id,
    label: file.name.slice(0, 80),
  }
}

async function uploadTargetedFile(file, ctx) {
  const projectId = active.value?.id
  const signal = session?.signal
  if (!projectId || !signal || signal.aborted || locked.value) return
  const classification = classifyUploadFile(file)
  if (classification.error) {
    pageError.value = classification.error
    return
  }
  if (ctx.expectedType && classification.kind !== ctx.expectedType) {
    pageError.value = `请选择与节点类型匹配的文件（当前需要${ctx.expectedType === 'VIDEO' ? ' MP4 视频' : ctx.expectedType === 'AUDIO' ? ' MP3/WAV 音频' : ' JPG/PNG 图片'}）。`
    return
  }
  operation.value = 'upload-assets'
  uploadProgress.value = `正在上传 ${file.name}…`
  pageError.value = ''
  try {
    const uploaded = await uploadSingleAssetToProject(projectId, file, classification, signal)
    if (signal.aborted || active.value?.id !== projectId) return
    pushUndoSnapshot()
    if (ctx.mode === 'into-node') {
      items.value = items.value.map(item => (item.id === ctx.nodeId ? {
        ...item,
        sourceType: uploaded.sourceType,
        sourceId: uploaded.sourceId,
        mediaIndex: undefined,
        ...(uploaded.durationMs ? { durationMs: uploaded.durationMs } : {}),
        label: uploaded.label || item.label,
      } : item))
      selectedId.value = ctx.nodeId
    } else if (ctx.mode === 'upstream-ref') {
      attachUpstreamReferenceNode(ctx.nodeId, uploaded)
    }
  } catch (err) {
    showFailure(err, signal, pageError)
  } finally {
    uploadProgress.value = ''
    if (!signal.aborted) operation.value = ''
  }
}

function attachUpstreamReferenceNode(targetNodeId, mediaItem) {
  const target = items.value.find(item => item.id === targetNodeId)
  if (!target || items.value.length >= maxItems) return false
  const incomingCount = edges.value.filter(e => e.targetId === targetNodeId).length
  const newId = randomUuid()
  const newNode = {
    id: newId,
    x: Math.max(-100000, target.x - 330),
    y: Math.max(-100000, target.y + incomingCount * 110 - 30),
    ...mediaItem,
  }
  items.value = [...items.value, newNode]
  if (edges.value.length < maxEdges && !wouldCreateCanvasCycle(edges.value, newId, targetNodeId)) {
    edges.value = [...edges.value, { id: randomUuid(), sourceId: newId, targetId: targetNodeId }]
  }
  return true
}

function chooseProjectFiles(event) {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  void uploadProjectFiles(files)
}

async function uploadProjectFiles(files, dropOrigin = null) {
  const projectId = active.value?.id
  const signal = session?.signal
  if (!files.length || !canUpload.value || !signal || signal.aborted) return
  const isCurrent = () => !signal.aborted && active.value?.id === projectId
  const errors = []
  let added = 0
  let remaining = 0
  uploadReport.value = null
  operation.value = 'upload-assets'
  try {
    const createdNodes = []
    for (const [index, file] of files.entries()) {
      if (!isCurrent()) return
      if (items.value.length + createdNodes.length >= maxItems) {
        remaining = files.length - index
        break
      }
      uploadProgress.value = `正在上传 ${index + 1} / ${files.length}`
      const classification = classifyUploadFile(file)
      if (classification.error) {
        errors.push({ file, message: classification.error })
        continue
      }
      try {
        const uploaded = await uploadSingleAssetToProject(projectId, file, classification, signal)
        if (!isCurrent()) return
        const basePos = dropOrigin
          ? { x: dropOrigin.x + (added % 3) * 300, y: dropOrigin.y + Math.floor(added / 3) * 230 }
          : findPlacement([...items.value, ...createdNodes], surface.value?.viewportCenterWorld?.().x ?? 120, surface.value?.viewportCenterWorld?.().y ?? 120)
        createdNodes.push({ id: randomUuid(), ...basePos, ...uploaded })
        added += 1
      } catch (error) {
        if (!isCurrent()) return
        if (error.status === 401) {
          emit('session-expired')
          return
        }
        errors.push({ file, message: error.message, retryable: !error.status || error.status === 429 || error.status >= 500 })
      }
    }
    if (isCurrent() && createdNodes.length) {
      pushUndoSnapshot()
      items.value = [...items.value, ...createdNodes]
      selectedId.value = createdNodes.at(-1).id
    }
    if (isCurrent()) uploadReport.value = { added, remaining, errors }
  } finally {
    if (isCurrent()) {
      uploadProgress.value = ''
      operation.value = ''
    }
  }
}

function mediaReference(source) {
  if (!source) return null
  const { type = 'IMAGE', sourceType, sourceId, mediaIndex = 0 } = source
  if (type === 'AUDIO' && sourceType === 'UPLOAD' && canvasAudioUrl(source, active.value?.id || '')) {
    return { type, sourceType, sourceId, durationMs: source.durationMs, label: (source.label || '项目音频').slice(0, 90) }
  }
  if (!['IMAGE', 'VIDEO'].includes(type) || !['TASK', 'REFERENCE', 'UPLOAD'].includes(sourceType)
      || !canvasImageUrl(source) || (type === 'VIDEO' && (sourceType === 'REFERENCE' || mediaIndex !== 0))) return null
  const label = (source.imageNames?.[canvasMediaKey(source)] || source.label || '').slice(0, 90).replace(/[\uD800-\uDBFF]$/, '')
  return { type, sourceType, sourceId, label, ...(sourceType === 'TASK' ? { mediaIndex } : {}) }
}

function uniqueMedia(sources) {
  const seen = new Map()
  for (const item of sources) {
    if (!item || !['IMAGE', 'VIDEO'].includes(item.type)) continue
    const key = canvasMediaKey(item)
    if (key && !seen.has(key)) seen.set(key, item)
  }
  return [...seen.values()]
}

function placeItems(additions) {
  if (!active.value || locked.value || !additions.length || items.value.length + additions.length > maxItems) return false
  pushUndoSnapshot()
  const center = surface.value?.viewportCenterWorld?.() || { x: 120, y: 120 }
  const placed = [...items.value]
  for (const item of additions) {
    placed.push({ id: randomUuid(), ...findPlacement(placed, center.x, center.y), ...item })
  }
  const id = placed.at(-1).id
  items.value = placed
  selectedId.value = id
  void nextTick(() => surface.value?.focusItem?.(id))
  return true
}

function addMediaFromPicker(source) {
  const item = mediaReference(source)
  if (!item) return false
  if (pickerTarget.value?.mode === 'upstream-ref' && pickerTarget.value.nodeId) {
    pushUndoSnapshot()
    const ok = attachUpstreamReferenceNode(pickerTarget.value.nodeId, item)
    if (ok) closePicker()
    return ok
  }
  const added = placeItems([item])
  if (added) closePicker()
  return added
}

function addIncoming() {
  if (placeItems(incomingMedia.value)) {
    closePicker()
    emit('incoming-done')
  }
}

function addSelectedLibraryMedia() {
  const additions = uniqueMedia(selectedLibraryMedia.value.map(mediaReference))
  if (!additions.length) return
  if (pickerTarget.value?.mode === 'upstream-ref' && pickerTarget.value.nodeId) {
    pushUndoSnapshot()
    for (const item of additions) attachUpstreamReferenceNode(pickerTarget.value.nodeId, item)
    closePicker()
    return
  }
  if (placeItems(additions)) closePicker()
}

function openArchive() {
  if (locked.value || !archiveMedia.value.length) return
  closePicker()
  closeArchive()
  createdAssetProject.value = null
  archiveOpen.value = true
}

function closeArchive() {
  archiveOpen.value = false
  archiveSelection.value.clear()
}

function toggleMediaSelection(selection, key) {
  if (selection.has(key)) selection.delete(key)
  else selection.add(key)
}

function finishArchive(project) {
  closeArchive()
  createdAssetProject.value = project
}

function imageWorks(task) {
  const id = task?.id || task?.taskId
  if (!uuid.test(id || '') || task.type !== 'IMAGE' || task.status !== 'SUCCEEDED'
      || ['DELETED', 'EXPIRED'].includes(task.storageState)
      || (task.mediaExpiresAt && Date.parse(task.mediaExpiresAt) <= Date.now())) return []
  const path = `/api/v1/generation/tasks/${id}/media/`
  const urls = task.resultUrls?.length ? task.resultUrls : [task.resultUrl]
  const titleText = task.prompt || task.modelName || '图片作品'
  return [...new Set(urls)].flatMap(url => {
    const index = typeof url === 'string' && url.startsWith(path) ? url.slice(path.length) : ''
    if (!/^(0|[1-9]\d*)$/.test(index) || Number(index) > 2147483647) return []
    const mediaIndex = Number(index)
    const label = urls.length > 1 ? `${titleText} · 第 ${mediaIndex + 1} 张` : titleText
    return [{ type: 'IMAGE', sourceType: 'TASK', sourceId: id, mediaIndex, url, label }]
  })
}

async function loadSources(append = false) {
  if (!picker.value || !session || (append && !sourceCursor.value)) return
  sourceRequest?.abort()
  const controller = new AbortController()
  sourceRequest = controller
  const { signal } = controller
  sourceLoading.value = true
  sourceError.value = ''
  try {
    if (picker.value === 'library') {
      sourceItems.value = []
      if (!libraryProjectId.value) {
        const rows = await call(assetProjectsPath, { signal })
        if (signal.aborted) return
        libraryProjects.value = Array.isArray(rows) ? rows : []
        libraryProjectId.value = libraryProjects.value[0]?.id || ''
      }
      if (libraryProjectId.value) {
        const project = await call(`${assetProjectsPath}/${libraryProjectId.value}`, { signal })
        if (signal.aborted) return
        sourceItems.value = uniqueMedia((project?.items || []).map(mediaReference))
          .filter(item => !pickerTarget.value || item.type === 'IMAGE')
          .map(item => ({ ...item, url: canvasImageUrl(item) }))
      }
    } else if (picker.value === 'reference' || picker.value === 'assets') {
      const projectId = active.value.id
      const projectAssets = picker.value === 'assets'
      const result = await call(projectAssets ? projectAssetsPath(projectId) : referenceEndpoint, { signal })
      if (signal.aborted) return
      sourceItems.value = (Array.isArray(result) ? result : [])
        .filter(item => uuid.test(item?.id || ''))
        .map((item, index) => {
          const type = item.contentType === 'video/mp4' ? 'VIDEO' : 'IMAGE'
          const source = { type, sourceType: projectAssets ? 'UPLOAD' : 'REFERENCE', sourceId: item.id }
          const label = projectAssets
            ? items.value.find(card => card.sourceType === 'UPLOAD' && card.sourceId === item.id)?.label || `项目素材 ${index + 1}`
            : `参考图 ${index + 1}`
          return { ...source, url: canvasImageUrl(source), label }
        })
        .filter(item => !pickerTarget.value || item.type === 'IMAGE')
      sourceCursor.value = ''
    } else {
      const query = append ? appliedSourceQuery : sourceQuery.value.trim()
      const params = new URLSearchParams({ status: 'SUCCEEDED' })
      if (query) params.set('q', query)
      if (append) params.set('before', sourceCursor.value)
      const result = await call('/generation/image-history?' + params, { signal })
      if (signal.aborted) return
      const next = (result?.items || []).flatMap(imageWorks)
      sourceItems.value = append ? [...sourceItems.value, ...next] : next
      sourceCursor.value = result?.nextCursor || ''
      appliedSourceQuery = query
    }
  } catch (error) {
    showFailure(error, signal, sourceError)
  } finally {
    if (!signal.aborted) sourceLoading.value = false
  }
}

function openPicker(kind) {
  if (!active.value || locked.value) return
  if (picker.value === kind && !pickerTarget.value) {
    closePicker()
    return
  }
  const target = pickerTarget.value
  closePicker()
  pickerTarget.value = target
  picker.value = kind
  void loadSources()
}

function selectLibraryProject() {
  librarySelection.value.clear()
  void loadSources()
}

function assetOnCanvas(assetId) {
  return items.value.some(item => item.sourceType === 'UPLOAD' && item.sourceId === assetId)
}

async function deleteProjectAsset(asset) {
  const projectId = active.value?.id
  const signal = session?.signal
  if (!projectId || !signal || signal.aborted || locked.value || assetOnCanvas(asset.sourceId)) return
  if (!window.confirm(`删除“${asset.label}”？`)) return
  operation.value = 'delete-asset'
  sourceError.value = ''
  try {
    await call(`${projectAssetsPath(projectId)}/${asset.sourceId}`, { method: 'DELETE', signal })
    if (signal.aborted || active.value?.id !== projectId) return
    sourceItems.value = sourceItems.value.filter(item => item.sourceId !== asset.sourceId)
    emit('project-asset-removed', { id: asset.sourceId, projectId })
  } catch (error) {
    showFailure(error, signal, sourceError)
  } finally {
    if (!signal.aborted) operation.value = ''
  }
}

async function uploadReference(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  const signal = session?.signal
  if (!file || !signal || signal.aborted || !active.value || atCapacity.value || locked.value) return
  const check = classifyUploadFile(file)
  if (check.error || check.kind !== 'IMAGE') {
    sourceError.value = check.error || '请选择 JPG 或 PNG 图片。'
    return
  }
  operation.value = 'upload'
  try {
    const image = await call(referenceEndpoint, { method: 'POST', body: file, signal })
    if (!signal.aborted) addMediaFromPicker({ type: 'IMAGE', sourceType: 'REFERENCE', sourceId: image.id, label: file.name })
  } catch (error) {
    showFailure(error, signal, sourceError)
  } finally {
    if (!signal.aborted) operation.value = ''
  }
}

function onPageKeydown(event) {
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's') {
    event.preventDefault()
    if (canSave.value) void saveProject()
  }
}

function onPageContextMenu(event) {
  if (isCanvasTextEntryTarget(event.target)) return
  event.preventDefault()
}

watch(() => props.owner, (owner, _, onCleanup) => {
  clearTimeout(pollTimer)
  closePicker()
  closeArchive()
  createdAssetProject.value = null
  projects.value = []
  projectQuery.value = ''
  active.value = null
  title.value = ''
  items.value = []
  edges.value = []
  viewportState.value = null
  undoStack.value = []
  redoStack.value = []
  inlineEditDirty.value = false
  selectedId.value = ''
  selectedEdgeId.value = ''
  selectedAnchor.value = null
  imageEditDialog.value = null
  toolModal.value = null
  activeNodeTasks.value = {}
  loadingList.value = false
  operation.value = ''
  listError.value = ''
  pageError.value = ''
  saveConflict.value = false
  saveNotice.value = ''
  uploadProgress.value = ''
  uploadReport.value = null
  creationOpen.value = false
  newTitle.value = ''
  pending.value = null
  attemptedTarget = ''
  attemptedSkill = null
  generatedUpdates.clear()
  session = null
  if (!owner) return
  const controller = new AbortController()
  session = controller
  onCleanup(() => controller.abort())
  void loadProjects()
}, { immediate: true, flush: 'sync' })

watch([() => props.targetProjectId, () => props.targetTaskId, () => props.owner, loadingList, locked], openRequestedProject, { immediate: true })
watch([() => props.skillRequest, () => props.owner, loadingList, locked], openRequestedSkill, { immediate: true })
watch(() => props.projectUpdate, update => {
  if (!props.owner || !uuid.test(update?.projectId || '')) return
  const taskIds = (Array.isArray(update.taskIds) ? update.taskIds : [update.taskId]).filter(id => uuid.test(id || ''))
  if (!taskIds.length) return
  queueGeneratedUpdates(update.projectId, taskIds)
  void refreshGeneratedProject()
}, { immediate: true })
watch([() => active.value?.id, locked], refreshGeneratedProject)
watch(() => active.value?.id, projectId => {
  imageEditDialog.value = null
  toolModal.value = null
  emit('workspace-change', { projectId: projectId || '', section: 'compose', selectedImage: null, visible: false })
})
watch(dirty, value => emit('dirty-change', value), { immediate: true })

onMounted(() => {
  window.addEventListener('contextmenu', onPageContextMenu)
})

onUnmounted(() => {
  window.removeEventListener('contextmenu', onPageContextMenu)
  clearTimeout(pollTimer)
  sourceRequest?.abort()
  emit('dirty-change', false)
  emit('workspace-change', { projectId: '', section: 'compose', selectedImage: null, visible: false })
})
</script>

<template>
  <section class="infinite-canvas-page" aria-labelledby="canvas-page-title" @keydown="onPageKeydown" @contextmenu="onPageContextMenu">
    <!-- Immersive Full-Width Top Header Bar (Reference Screenshots 1-4) -->
    <header class="canvas-topbar">
      <div class="topbar-left">
        <button type="button" class="topbar-icon-btn" title="返回首页" aria-label="返回首页" @click="emit('back')">
          ←
        </button>
        <button
          v-if="owner"
          type="button"
          class="topbar-icon-btn"
          :class="{ 'is-active': projectsOpen }"
          :aria-expanded="projectsOpen"
          aria-controls="canvas-project-drawer"
          title="切换或新建画布项目"
          @click="toggleProjects"
        >
          <Icon name="panel" />
        </button>

        <template v-if="active">
          <label class="sr-only" for="canvas-title">画布名称</label>
          <input
            id="canvas-title"
            v-model="title"
            class="canvas-title-input"
            maxlength="80"
            autocomplete="off"
            :disabled="locked"
            placeholder="无限画布"
          >
          <span class="canvas-save-badge" :class="{ 'is-dirty': dirty }" role="status">
            {{ projectStatus }}
          </span>
        </template>
        <h1 v-else id="canvas-page-title" class="canvas-fallback-title">无限画布</h1>
      </div>

      <div v-if="owner && active" class="topbar-right">
        <slot name="mode-control" />
        <button
          type="button"
          class="topbar-pill-btn"
          :disabled="locked"
          @click="pickerTarget = null; openPicker('work')"
        >
          <Icon name="folder" /> 素材库
        </button>
        <button
          type="button"
          class="topbar-pill-btn"
          :disabled="locked || !archiveMedia.length"
          :aria-expanded="archiveOpen"
          @click="archiveOpen ? closeArchive() : openArchive()"
        >
          存为资产项目
        </button>
        <button type="button" class="topbar-pill-btn" :disabled="locked" @click="openSkills()">
          <Icon name="spark" /> 技能广场
        </button>
        <button
          type="button"
          class="topbar-save-btn"
          :disabled="!canSave"
          title="保存画布 (Ctrl+S)"
          @click="saveProject()"
        >
          {{ operation === 'save' ? '保存中…' : '保存' }}
        </button>
      </div>
    </header>

    <!-- Hidden File Inputs -->
    <input
      ref="projectFileInput"
      type="file"
      accept="image/jpeg,image/png,video/mp4,audio/mpeg,audio/wav,.jpeg,.jpg,.png,.mp4,.mp3,.wav"
      multiple
      hidden
      @change="chooseProjectFiles"
    >
    <input
      ref="nodeUploadInput"
      type="file"
      :accept="nodeUploadAccept"
      hidden
      @change="chooseTargetedNodeFile"
    >

    <!-- Unauthenticated Gate -->
    <div v-if="!owner" class="canvas-gate">
      <Icon name="layers" />
      <h2>登录后进入无限画布</h2>
      <p>自由排布文本、图片、视频与音频节点，连线开启多模态组合创作</p>
      <button class="primary-btn" type="button" @click="emit('login')">登录</button>
    </div>

    <!-- Main Full-Bleed Canvas Stage -->
    <div v-else class="canvas-body">
      <!-- Floating Left Project Drawer -->
      <aside
        v-if="projectsOpen"
        id="canvas-project-drawer"
        class="project-drawer"
        aria-label="我的画布项目"
      >
        <header class="drawer-header">
          <h2>我的画布</h2>
          <button
            class="secondary-btn"
            type="button"
            :disabled="locked || loadingList || projects.length >= maxProjects"
            @click="openCreation"
          >
            ＋ 新建
          </button>
        </header>

        <form v-if="creationOpen" class="drawer-create-form" @submit.prevent="requestChange('create', newTitle.trim())">
          <input
            ref="newTitleInput"
            v-model="newTitle"
            maxlength="80"
            required
            autocomplete="off"
            placeholder="例如：春季香水上新流"
            :disabled="locked"
          >
          <div class="drawer-form-actions">
            <button class="primary-btn" type="submit" :disabled="locked || !newTitle.trim()">创建</button>
            <button class="secondary-btn" type="button" :disabled="locked" @click="creationOpen = false; newTitle = ''">取消</button>
          </div>
        </form>

        <p v-if="loadingList" class="drawer-note" role="status">正在读取项目…</p>
        <div v-else-if="listError" class="drawer-note" role="alert">
          {{ listError }} <button type="button" class="text-btn" @click="loadProjects">重试</button>
        </div>
        <template v-else-if="projects.length">
          <input
            v-model="projectQuery"
            class="drawer-search"
            type="search"
            maxlength="80"
            placeholder="搜索画布项目"
            aria-label="搜索画布项目"
          >
          <ul v-if="visibleProjects.length" class="drawer-list">
            <li v-for="project in visibleProjects" :key="project.id">
              <button
                class="drawer-project-item"
                type="button"
                :disabled="locked"
                :aria-current="active?.id === project.id ? 'true' : undefined"
                @click="active?.id !== project.id && requestChange('open', project.id)"
              >
                <Icon name="folder" />
                <span>
                  <strong>{{ project.title }}</strong>
                  <small v-if="formatDate(project.updatedAt)">{{ formatDate(project.updatedAt) }}</small>
                </span>
              </button>
            </li>
          </ul>
          <p v-else class="drawer-note">没有匹配的画布项目。</p>
        </template>
      </aside>

      <!-- Floating Top Banner Notices (Incoming Works, Errors, Upload Progress, Archive) -->
      <div class="canvas-floating-banners">
        <div v-if="incomingMedia.length" class="floating-banner is-highlight">
          <Icon name="image" />
          <div class="banner-copy">
            <strong>待导入画布的作品（{{ incomingMedia.length }} 项）</strong>
            <span v-if="!active">选择或创建画布后即可导入为节点。</span>
            <span v-else>将作为独立节点放入「{{ active.title }}」，可直接连线继续创作。</span>
          </div>
          <div class="banner-actions">
            <button
              class="primary-btn"
              type="button"
              :disabled="locked || !active || items.length + incomingMedia.length > maxItems"
              @click="addIncoming"
            >
              导入到画布
            </button>
            <button class="secondary-btn" type="button" :disabled="locked" @click="emit('incoming-done')">取消</button>
          </div>
        </div>

        <div v-if="pending" class="floating-banner is-warning" role="alert">
          <div class="banner-copy">
            <strong>当前画布有未保存的修改</strong>
            <span>建议先保存当前节点与连线，或放弃修改后切换。</span>
          </div>
          <div class="banner-actions">
            <button class="secondary-btn" type="button" @click="continueEditing">返回保存</button>
            <button class="secondary-btn" type="button" @click="performChange(pending.action, pending.value)">放弃修改</button>
          </div>
        </div>

        <div v-if="pageError" class="floating-banner is-error" role="alert">
          <div class="banner-copy">{{ pageError }}</div>
          <div class="banner-actions">
            <button
              v-if="saveConflict && active"
              class="secondary-btn"
              type="button"
              :disabled="locked"
              @click="performChange('open', active.id)"
            >
              重新载入
            </button>
            <button class="icon-btn" type="button" aria-label="关闭提示" @click="pageError = ''">
              <Icon name="close" />
            </button>
          </div>
        </div>

        <div v-if="uploadProgress || uploadReport" class="floating-banner">
          <div class="banner-copy">
            <strong v-if="uploadProgress" role="status">{{ uploadProgress }}</strong>
            <template v-else>
              <strong role="status">
                {{ uploadReport.added ? `已添加 ${uploadReport.added} 个素材节点` : '未添加素材' }}
              </strong>
              <ul v-if="uploadReport.errors.length" class="banner-errors">
                <li v-for="(error, index) in uploadReport.errors" :key="index">
                  {{ error.file.name }} — {{ error.message }}
                </li>
              </ul>
            </template>
          </div>
          <div class="banner-actions">
            <button v-if="retryFiles.length" class="secondary-btn" type="button" :disabled="!canUpload" @click="uploadProjectFiles(retryFiles)">
              重试
            </button>
            <button v-if="uploadReport" class="icon-btn" type="button" aria-label="关闭上传结果" @click="uploadReport = null">
              <Icon name="close" />
            </button>
          </div>
        </div>

        <div v-if="createdAssetProject" class="floating-banner">
          <div class="banner-copy">
            <strong>已存为资产项目「{{ createdAssetProject.title }}」</strong>
          </div>
          <div class="banner-actions">
            <button class="secondary-btn" type="button" @click="emit('open-asset-project', createdAssetProject.id)">查看资产项目</button>
            <button class="icon-btn" type="button" aria-label="关闭" @click="createdAssetProject = null"><Icon name="close" /></button>
          </div>
        </div>
      </div>

      <!-- Floating Picker Popover (Works / Project Assets / Asset Library) -->
      <section v-if="picker && active" class="floating-picker" aria-label="选择素材加入画布">
        <header class="picker-heading">
          <div class="picker-tabs" role="group" aria-label="素材来源">
            <button class="secondary-btn" type="button" :aria-pressed="picker === 'work'" :disabled="locked"
              @click="picker !== 'work' && openPicker('work')">图片作品</button>
            <button class="secondary-btn" type="button" :aria-pressed="picker === 'assets'" :disabled="locked"
              @click="picker !== 'assets' && openPicker('assets')">项目素材</button>
            <button class="secondary-btn" type="button" :aria-pressed="picker === 'library'" :disabled="locked"
              @click="picker !== 'library' && openPicker('library')">资产库</button>
            <button v-if="referenceAvailable" class="secondary-btn" type="button" :aria-pressed="picker === 'reference'" :disabled="locked"
              @click="picker !== 'reference' && openPicker('reference')">参考图</button>
          </div>
          <button class="icon-btn" type="button" aria-label="关闭素材面板" :disabled="locked" @click="closePicker">
            <Icon name="close" />
          </button>
        </header>

        <p v-if="pickerTarget?.mode === 'upstream-ref'" class="drawer-note">
          点选任意图片，将自动在当前节点左侧生成上游参考节点并连线。
        </p>

        <form v-if="picker === 'work'" class="picker-search" @submit.prevent="loadSources()">
          <input v-model="sourceQuery" type="search" maxlength="160" placeholder="搜索作品提示词">
          <button class="secondary-btn" type="submit" :disabled="sourceLoading">搜索</button>
        </form>
        <div v-else-if="picker === 'reference'" class="picker-search">
          <input ref="fileInput" type="file" accept="image/jpeg,image/png,.jpeg,.jpg,.png" hidden @change="uploadReference">
          <button class="secondary-btn" type="button" :disabled="locked || atCapacity" @click="fileInput?.click()">
            {{ operation === 'upload' ? '正在上传…' : '上传参考图' }}
          </button>
          <span class="drawer-note">JPG / PNG，不超过 5 MiB</span>
        </div>
        <div v-else-if="picker === 'library' && libraryProjects.length" class="picker-search">
          <select v-model="libraryProjectId" :disabled="locked || sourceLoading" aria-label="资产项目" @change="selectLibraryProject">
            <option v-for="project in libraryProjects" :key="project.id" :value="project.id">{{ project.title }}</option>
          </select>
        </div>

        <p v-if="sourceError" class="form-error" role="alert">{{ sourceError }}</p>
        <p v-if="sourceLoading && !sourceItems.length" class="drawer-note" role="status">正在读取素材…</p>
        <p v-else-if="!sourceItems.length && !sourceError" class="drawer-note">暂无可添加的素材。</p>
        <div v-else class="source-grid">
          <div v-for="item in sourceItems" :key="item.url" class="source-option">
            <button
              class="source-item"
              type="button"
              :disabled="locked || sourceLoading || atCapacity"
              :title="item.label"
              :aria-pressed="picker === 'library' ? librarySelection.has(canvasMediaKey(item)) : undefined"
              @click="picker === 'library' ? toggleMediaSelection(librarySelection, canvasMediaKey(item)) : addMediaFromPicker(item)"
            >
              <WorkThumbnail
                v-if="item.type === 'VIDEO'"
                :src="item.sourceType === 'TASK' ? item.url.replace(/\/media\/\d+$/, '/poster') : ''"
                status="视频"
                video
              />
              <img v-else :src="item.url" alt="" loading="lazy" draggable="false">
              <span>{{ item.label || '素材' }}</span>
            </button>
            <button
              v-if="picker === 'assets'"
              class="text-btn source-delete"
              type="button"
              :disabled="locked || sourceLoading || assetOnCanvas(item.sourceId)"
              @click="deleteProjectAsset(item)"
            >
              删除
            </button>
          </div>
        </div>
        <div v-if="picker === 'library' && selectedLibraryMedia.length" class="drawer-form-actions">
          <button
            class="primary-btn"
            type="button"
            :disabled="locked || items.length + selectedLibraryMedia.length > maxItems"
            @click="addSelectedLibraryMedia"
          >
            添加 {{ selectedLibraryMedia.length }} 项
          </button>
        </div>
        <button v-if="sourceCursor" class="text-btn" type="button" :disabled="sourceLoading" @click="loadSources(true)">
          加载更多
        </button>
      </section>

      <!-- Floating Archive Panel -->
      <section v-if="archiveOpen && active" class="floating-picker" aria-label="新建资产项目">
        <AssetProjectForm
          :items="selectedArchiveMedia"
          :disabled="locked || selectedArchiveMedia.length > 100"
          create-only
          require-items
          @saved="finishArchive"
          @busy="operation = $event ? 'archive-media' : ''"
          @session-expired="emit('session-expired')"
        >
          <template #actions>
            <button class="secondary-btn" type="button" :disabled="locked" @click="closeArchive">取消</button>
          </template>
        </AssetProjectForm>
      </section>

      <!-- Active Node-Graph Surface + Anchored Overlay -->
      <ProjectCanvasSurface
        v-if="active"
        ref="surface"
        :project-id="active.id"
        :items="items"
        :edges="edges"
        :active-tasks="activeNodeTasks"
        :selected-id="selectedId"
        :selected-edge-id="selectedEdgeId"
        :initial-viewport="viewportState"
        :disabled="locked"
        :image-versions="active.imageVersions"
        :can-undo="canUndo"
        :can-redo="canRedo"
        :upload-available="canUpload"
        :archive-open="archiveOpen"
        :archive-selection="archiveSelection"
        @select="selectedId = $event; if ($event) selectedEdgeId = ''"
        @select-edge="selectedEdgeId = $event; if ($event) selectedId = ''"
        @create-node="createCanvasNode"
        @connect="connectNodes"
        @disconnect="disconnectEdge"
        @move="moveNodes"
        @resize="resizeNode"
        @edit-text="updateNodeText"
        @edit-label="updateNodeLabel"
        @edit-dirty="inlineEditDirty = $event"
        @remove="removeItem"
        @undo="undoGraph"
        @redo="redoGraph"
        @request-upload="projectFileInput?.click()"
        @file-drop="uploadProjectFiles"
        @viewport-change="viewportState = $event"
        @anchor-change="selectedAnchor = $event"
        @toggle-archive-selection="toggleMediaSelection(archiveSelection, $event)"
      >
        <template #overlay>
          <CanvasNodeComposer
            v-if="selectedNode && selectedAnchor"
            :project-id="active.id"
            :node="selectedNode"
            :items="items"
            :edges="edges"
            :versions="selectedVersions"
            :anchor="selectedAnchor"
            :generation-mode="generationMode"
            :available-credits="availableCredits"
            :running-task="activeNodeTasks[selectedNode.id] || null"
            :disabled="locked"
            :ensure-saved="ensureSaved"
            @remove="removeItem"
            @upload-into-node="requestUploadIntoNode"
            @add-reference-upload="requestAddReferenceUpload"
            @add-reference-library="requestAddReferenceLibrary"
            @disconnect-edge="disconnectEdge"
            @update-draft="updateNodeDraft"
            @edit-image="openImageEditModal"
            @edit-video="openVideoEditModal"
            @open-audio-workbench="openAudioSkillModal"
            @open-commerce-workbench="openCommerceSkillModal"
            @undo-version="undoNodeVersion"
            @task-submitted="onNodeTaskSubmitted"
            @session-expired="emit('session-expired')"
          />
        </template>
      </ProjectCanvasSurface>

      <div v-else class="canvas-gate">
        <Icon name="layers" />
        <h2>{{ loadingList || operation ? '正在进入无限画布…' : '创建你的第一个无限画布' }}</h2>
        <button
          v-if="!loadingList && !operation"
          class="primary-btn"
          type="button"
          @click="createProject('无限画布 1')"
        >
          新建无限画布
        </button>
      </div>
    </div>

    <!-- Modal 1: Image Regional Inpainting / Fine Edit (User Answer A2) -->
    <ProjectImageEdits
      v-if="imageEditDialog && active?.id === imageEditDialog.projectId"
      :project-id="imageEditDialog.projectId"
      :item="imageEditItem"
      :items="items"
      :image-versions="active.imageVersions"
      :opening-mode="imageEditDialog.openingMode"
      :opening-model-id="imageEditDialog.openingModelId"
      :available-credits="availableCredits"
      :can-add="!atCapacity"
      :mutate-project="mutateImageEdit"
      @close="imageEditDialog = null"
      @session-expired="emit('session-expired')"
      @submitted="emit('image-edit-submitted', $event)"
      @settled="finishImageEdits"
      @feedback="emit('feedback', $event)"
    />

    <!-- Modal 2: Video Temporal Edit / Audio Mux / Commerce Recompose Modal (User Answer A2) -->
    <div
      v-if="toolModal && active"
      class="canvas-tool-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="节点精细加工工作台"
      @click.self="toolModal = null"
      @keydown.esc="toolModal = null"
    >
      <div class="canvas-tool-modal">
        <header class="tool-modal-header">
          <strong>
            {{ toolModal.kind === 'audio' ? '视频配音与背景音乐' : toolModal.kind === 'commerce' ? '电商增强合成' : '视频片段精细修改' }}
          </strong>
          <button type="button" class="icon-btn" aria-label="关闭窗口" @click="toolModal = null">
            <Icon name="close" />
          </button>
        </header>
        <div class="tool-modal-body">
          <VideoAudioWorkbench
            v-if="toolModal.kind === 'audio'"
            :key="toolModal.token"
            :project-id="active.id"
            :operation="toolModal.skill || 'VOICE'"
            :items="items"
            :preferred-item-id="toolModal.itemId"
            :available-credits="availableCredits"
            :dirty="dirty"
            :at-capacity="atCapacity"
            :parent-busy="locked"
            @back="toolModal = null"
            @save-project="saveProject()"
            @submitted="emit('image-edit-submitted', $event)"
            @completed="finishModalTask"
            @session-expired="emit('session-expired')"
            @view-canvas="id => { toolModal = null; focusTaskNode(id) }"
          />
          <CommerceRecomposeWorkbench
            v-else-if="toolModal.kind === 'commerce'"
            :key="toolModal.token"
            :project-id="active.id"
            :owner="owner"
            :type="toolModal.type || 'IMAGE'"
            :items="items"
            :preferred-item-id="toolModal.itemId"
            :available-credits="availableCredits"
            :dirty="dirty"
            :at-capacity="atCapacity"
            :parent-busy="locked"
            @save-project="saveProject()"
            @submitted="emit('image-edit-submitted', $event)"
            @completed="finishModalTask"
            @session-expired="emit('session-expired')"
            @view-canvas="id => { toolModal = null; focusTaskNode(id) }"
          />
          <ProjectVideoWorkbench
            v-else
            :key="active.id"
            :project-id="active.id"
            :owner="owner"
            active
            :mode="generationMode"
            :available-credits="availableCredits"
            :commerce-open="Boolean(toolModal.commerceOpen)"
            :items="items"
            :versions="active.imageVersions"
            :selection="toolModal.selection"
            :dirty="dirty"
            :mutate-project="mutateVideoVersion"
            @submitted="emit('image-edit-submitted', $event)"
            @completed="finishModalTask"
            @session-expired="emit('session-expired')"
            @feedback="emit('feedback', $event)"
          />
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.infinite-canvas-page {
  display: flex;
  flex-direction: column;
  width: 100%;
  height: calc(100dvh - var(--banner, 0px));
  min-height: 600px;
  background: #111114;
  color: #eef1f8;
  overflow: hidden;
}

.canvas-topbar {
  flex: none;
  height: 50px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 14px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.08);
  background: #16161a;
  z-index: 25;
}

.topbar-left,
.topbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.topbar-icon-btn {
  display: inline-grid;
  place-items: center;
  width: 32px;
  height: 32px;
  border: 0;
  border-radius: 9px;
  background: transparent;
  color: #cfd5e2;
  font-size: 14px;
}

.topbar-icon-btn .icon {
  width: 16px;
  height: 16px;
}

.topbar-icon-btn:hover,
.topbar-icon-btn.is-active {
  background: rgba(255, 255, 255, 0.1);
  color: #fff;
}

.canvas-title-input {
  width: clamp(110px, 16vw, 220px);
  padding: 5px 8px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: #f3f5fb;
  font-size: 14.5px;
  font-weight: 650;
  outline: none;
}

.canvas-title-input:hover,
.canvas-title-input:focus {
  border-color: rgba(255, 255, 255, 0.14);
  background: #1e1f26;
}

.canvas-fallback-title {
  margin: 0;
  font-size: 15px;
  font-weight: 650;
}

.canvas-save-badge {
  font-size: 11.5px;
  color: #8a92a4;
  white-space: nowrap;
}

.canvas-save-badge.is-dirty {
  color: #fbbf24;
}

.topbar-pill-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-height: 31px;
  padding: 0 10px;
  border: 1px solid rgba(255, 255, 255, 0.11);
  border-radius: 9px;
  background: rgba(255, 255, 255, 0.04);
  color: #dce1ee;
  font-size: 12px;
  white-space: nowrap;
}

.topbar-pill-btn .icon {
  width: 14px;
  height: 14px;
}

.topbar-pill-btn:hover:not(:disabled) {
  background: rgba(255, 255, 255, 0.1);
  color: #fff;
}

.topbar-save-btn {
  min-height: 31px;
  padding: 0 13px;
  border: 0;
  border-radius: 9px;
  background: #f3f5fb;
  color: #121318;
  font-size: 12px;
  font-weight: 650;
  white-space: nowrap;
}

.topbar-save-btn:disabled {
  background: rgba(255, 255, 255, 0.1);
  color: rgba(255, 255, 255, 0.38);
}

.canvas-body {
  position: relative;
  flex: 1;
  min-height: 0;
  width: 100%;
}

/* Floating Left Project Drawer */
.project-drawer {
  position: absolute;
  top: 12px;
  left: 12px;
  bottom: 72px;
  width: 244px;
  z-index: 22;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 13px;
  border-radius: 16px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  background: rgba(25, 25, 30, 0.96);
  backdrop-filter: blur(14px);
  box-shadow: 0 18px 42px rgba(0, 0, 0, 0.56);
}

.drawer-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.drawer-header h2 {
  margin: 0;
  font-size: 13.5px;
}

.drawer-create-form {
  display: grid;
  gap: 8px;
}

.drawer-create-form input,
.drawer-search,
.picker-search input,
.picker-search select {
  width: 100%;
  padding: 7px 10px;
  border-radius: 9px;
  border: 1px solid rgba(255, 255, 255, 0.12);
  background: #14151a;
  color: #eef1f8;
  font-size: 12.5px;
  outline: none;
}

.drawer-form-actions {
  display: flex;
  gap: 6px;
}

.drawer-list {
  list-style: none;
  margin: 0;
  padding: 0;
  overflow-y: auto;
  display: grid;
  gap: 3px;
}

.drawer-project-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px 9px;
  border: 1px solid transparent;
  border-radius: 10px;
  background: transparent;
  color: #dce1ee;
  text-align: left;
}

.drawer-project-item .icon {
  width: 15px;
  height: 15px;
  flex: none;
  color: #8f97aa;
}

.drawer-project-item:hover,
.drawer-project-item[aria-current='true'] {
  background: rgba(255, 255, 255, 0.08);
  border-color: rgba(255, 255, 255, 0.1);
}

.drawer-project-item[aria-current='true'] .icon {
  color: #60a5fa;
}

.drawer-project-item > span {
  min-width: 0;
  display: grid;
  gap: 2px;
}

.drawer-project-item strong {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12.5px;
}

.drawer-project-item small,
.drawer-note {
  color: #8f97aa;
  font-size: 11.5px;
  margin: 0;
}

/* Floating Banners */
.canvas-floating-banners {
  position: absolute;
  top: 12px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 23;
  display: grid;
  gap: 8px;
  width: min(560px, calc(100% - 28px));
  pointer-events: none;
}

.floating-banner {
  pointer-events: auto;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 14px;
  border: 1px solid rgba(255, 255, 255, 0.11);
  background: rgba(26, 27, 33, 0.96);
  backdrop-filter: blur(12px);
  box-shadow: 0 14px 32px rgba(0, 0, 0, 0.5);
  font-size: 12.5px;
}

.floating-banner.is-highlight {
  border-color: rgba(96, 165, 250, 0.45);
}

.floating-banner.is-warning {
  border-color: rgba(251, 191, 36, 0.45);
  color: #fde68a;
}

.floating-banner.is-error {
  border-color: rgba(248, 113, 113, 0.45);
  color: #fecaca;
}

.banner-copy {
  display: grid;
  gap: 3px;
  min-width: 0;
}

.banner-copy span {
  font-size: 11.5px;
  color: #9ba3b5;
}

.banner-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex: none;
}

.banner-errors {
  margin: 4px 0 0;
  padding-left: 16px;
  font-size: 11.5px;
  color: #fca5a5;
}

/* Floating Picker */
.floating-picker {
  position: absolute;
  top: 12px;
  right: 12px;
  z-index: 23;
  width: min(440px, calc(100% - 24px));
  max-height: calc(100% - 90px);
  overflow-y: auto;
  display: grid;
  gap: 10px;
  padding: 14px;
  border-radius: 16px;
  border: 1px solid rgba(255, 255, 255, 0.11);
  background: rgba(25, 25, 30, 0.96);
  backdrop-filter: blur(14px);
  box-shadow: 0 18px 44px rgba(0, 0, 0, 0.58);
}

.picker-heading,
.picker-tabs,
.picker-search {
  display: flex;
  align-items: center;
  gap: 6px;
}

.picker-heading {
  justify-content: space-between;
}

.picker-tabs {
  flex-wrap: wrap;
}

.source-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(98px, 1fr));
  gap: 8px;
  max-height: 280px;
  overflow-y: auto;
}

.source-option {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.source-item {
  display: grid;
  gap: 4px;
  padding: 4px;
  border-radius: 10px;
  border: 1px solid rgba(255, 255, 255, 0.1);
  background: #22232a;
  color: #e6eaf4;
  text-align: left;
}

.source-item:hover,
.source-item[aria-pressed='true'] {
  border-color: #60a5fa;
}

.source-item img,
.source-item :deep(.task-thumb) {
  width: 100%;
  aspect-ratio: 3 / 2;
  object-fit: cover;
  border-radius: 7px;
}

.source-item span {
  font-size: 11px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.source-delete {
  align-self: flex-end;
  font-size: 11.5px;
  padding: 2px 4px;
}

/* Modal Backdrop for Fine-Edit Tools */
.canvas-tool-modal-backdrop {
  position: fixed;
  inset: 0;
  z-index: 60;
  display: grid;
  place-items: center;
  padding: 16px;
  background: rgba(5, 6, 10, 0.74);
  backdrop-filter: blur(6px);
}

.canvas-tool-modal {
  width: min(560px, 100%);
  max-height: min(86dvh, 840px);
  display: flex;
  flex-direction: column;
  border-radius: 18px;
  border: 1px solid rgba(255, 255, 255, 0.12);
  background: #171820;
  box-shadow: 0 24px 64px rgba(0, 0, 0, 0.7);
  overflow: hidden;
}

.tool-modal-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 16px;
  border-bottom: 1px solid rgba(255, 255, 255, 0.09);
}

.tool-modal-body {
  padding: 14px 16px;
  overflow-y: auto;
}

.canvas-gate {
  flex: 1;
  height: 100%;
  display: grid;
  place-content: center;
  justify-items: center;
  gap: 12px;
  padding: 24px;
  text-align: center;
}

.canvas-gate > .icon {
  width: 32px;
  height: 32px;
  color: #60a5fa;
}

.canvas-gate h2 {
  margin: 0;
  font-size: 18px;
}

.canvas-gate p {
  margin: 0;
  color: #9ba3b5;
  font-size: 13px;
}

@media (max-width: 720px) {
  .topbar-pill-btn span {
    display: none;
  }
}
</style>
