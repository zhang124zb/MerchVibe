export const assetProjectsPath = '/assets/projects'

export function taskMediaReference(task, url) {
  const title = task.prompt?.trim().split(/\r?\n/, 1)[0] || task.modelName || (task.type === 'VIDEO' ? '生成视频' : '生成图片')
  return {
    type: task.type,
    sourceType: 'TASK',
    sourceId: task.id || task.taskId,
    mediaIndex: Number(url.slice(url.lastIndexOf('/') + 1)),
    label: Array.from(title).slice(0, 45).join(''),
  }
}

export function mediaReferenceKey(item) {
  return [item.sourceType, item.sourceId, item.mediaIndex ?? 0].join(':')
}

export function mediaReference(item) {
  const { type, sourceType, sourceId, mediaIndex, label } = item
  return { type, sourceType, sourceId, mediaIndex, label }
}
