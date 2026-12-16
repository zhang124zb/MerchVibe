const uuid = /^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/i

export function projectAssetsPath(projectId) {
  return `/canvas/projects/${projectId}/assets`
}

export function projectAudioUploadPath(projectId) {
  return `/canvas/projects/${projectId}/audio/music`
}

export function canvasMediaKey(item) {
  if (!item?.sourceType || typeof item?.sourceId !== 'string' || !uuid.test(item.sourceId)) return ''
  return `${item.sourceType}:${item.sourceId.toLowerCase()}:${item.mediaIndex ?? 0}`
}

export function canvasImageUrl(item, projectId = '') {
  if (!item?.sourceType || typeof item?.sourceId !== 'string' || !uuid.test(item.sourceId)) return ''
  if (item.type === 'AUDIO') return canvasAudioUrl(item, projectId)
  if (item.sourceType === 'REFERENCE') return `/api/v1/assets/reference-images/${item.sourceId}`
  if (item.sourceType === 'UPLOAD') return `/api/v1/assets/canvas-media/${item.sourceId}`
  const index = item.mediaIndex ?? 0
  return item.sourceType === 'TASK' && Number.isInteger(index) && index >= 0 && index <= 49
    ? `/api/v1/generation/tasks/${item.sourceId}/media/${index}` : ''
}

export function canvasAudioUrl(item, projectId) {
  if (item?.type !== 'AUDIO' || item?.sourceType !== 'UPLOAD') return ''
  if (typeof item?.sourceId !== 'string' || !uuid.test(item.sourceId)) return ''
  if (typeof projectId !== 'string' || !uuid.test(projectId)) return ''
  return `/api/v1/canvas/projects/${projectId}/audio/assets/${item.sourceId}`
}

export function isCanvasMediaEmpty(item) {
  if (!item || item.type === 'TEXT' || item.type === 'GROUP') return false
  return !item.sourceType || !item.sourceId
}

const NON_TEXT_INPUT_TYPES = new Set([
  'range', 'checkbox', 'radio', 'file', 'button', 'submit', 'reset', 'color', 'image', 'hidden',
])

export function isCanvasTextEntryTarget(target) {
  if (!(target instanceof Element)) return false
  const field = target.closest('textarea, input, [contenteditable="true"]')
  if (!field) return false
  if (field.tagName === 'INPUT') {
    const type = (field.getAttribute('type') || field.type || 'text').toLowerCase()
    if (NON_TEXT_INPUT_TYPES.has(type)) return false
  }
  return !field.disabled && !field.readOnly
}

export function wouldCreateCanvasCycle(edges, sourceId, targetId) {
  if (!sourceId || !targetId || sourceId === targetId) return true
  const adjacency = new Map()
  for (const edge of edges || []) {
    if (!edge?.sourceId || !edge?.targetId) continue
    const list = adjacency.get(edge.sourceId) || []
    list.push(edge.targetId)
    adjacency.set(edge.sourceId, list)
  }
  const visited = new Set([targetId])
  const queue = [targetId]
  while (queue.length) {
    const current = queue.shift()
    if (current === sourceId) return true
    for (const next of adjacency.get(current) || []) {
      if (!visited.has(next)) {
        visited.add(next)
        queue.push(next)
      }
    }
  }
  return false
}
