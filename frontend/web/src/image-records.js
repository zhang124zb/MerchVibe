const taskKey = task => task?.id || task?.taskId

export function imageEditSequence(task, knownTasks = []) {
  if (task?.type !== 'IMAGE' || !task.imageEdit) return 0
  if (Number.isInteger(task.editSequence) && task.editSequence > 0) return task.editSequence
  const id = taskKey(task)
  const sessionId = task.sessionId || id
  const siblings = knownTasks
    .filter(item => item?.type === 'IMAGE' && item.imageEdit && (item.sessionId || taskKey(item)) === sessionId)
    .sort((left, right) => (Date.parse(left.createdAt) - Date.parse(right.createdAt))
      || String(taskKey(left)).localeCompare(String(taskKey(right))))
  const index = siblings.findIndex(item => taskKey(item) === id)
  return index >= 0 ? index + 1 : siblings.length + 1
}

export function imageVersionTag(task, knownTasks = []) {
  if (task?.type !== 'IMAGE') return ''
  if (!task.imageEdit) return '原图'
  return '修改' + imageEditSequence(task, knownTasks)
}

export function imageVersionDetail(task, knownTasks = []) {
  if (task?.type !== 'IMAGE') return ''
  if (!task.imageEdit) return '原始生成'
  const sourceId = task.imageEdit.sourceId
  const source = knownTasks.find(item => taskKey(item) === sourceId)
  const sourceTag = source ? imageVersionTag(source, knownTasks) : ''
  const title = source?.prompt || source?.modelName
  const label = title ? Array.from(title).slice(0, 36).join('') : '图片版本 ' + String(sourceId || '').slice(0, 8)
  const result = (task.imageEdit.mediaIndex ?? 0) > 0 ? ' · 结果 ' + (task.imageEdit.mediaIndex + 1) : ''
  return '局部修改 · 基于' + sourceTag + '「' + label + '」' + result
}

export function imageVersionLabel(task, knownTasks = []) {
  const tag = imageVersionTag(task, knownTasks)
  const detail = imageVersionDetail(task, knownTasks)
  return tag && detail ? tag + ' · ' + detail : detail
}
