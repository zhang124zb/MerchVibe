const taskKey = task => task?.id || task?.taskId

export function videoEditSequence(task, knownTasks = []) {
  if (task?.type !== 'VIDEO' || !task.videoEdit) return 0
  if (Number.isInteger(task.editSequence) && task.editSequence > 0) return task.editSequence
  const id = taskKey(task)
  const sessionId = task.sessionId || id
  const siblings = knownTasks
    .filter(item => item?.type === 'VIDEO' && item.videoEdit && (item.sessionId || taskKey(item)) === sessionId)
    .sort((left, right) => (Date.parse(left.createdAt) - Date.parse(right.createdAt))
      || String(taskKey(left)).localeCompare(String(taskKey(right))))
  const index = siblings.findIndex(item => taskKey(item) === id)
  return index >= 0 ? index + 1 : siblings.length + 1
}

export function videoVersionTag(task, knownTasks = []) {
  if (task?.type !== 'VIDEO') return ''
  if (!task.videoEdit) return '原视频'
  return '修改' + videoEditSequence(task, knownTasks)
}

export function videoVersionDetail(task, knownTasks = []) {
  if (task?.type !== 'VIDEO') return ''
  if (!task.videoEdit) return '原始生成'
  const edit = task.videoEdit
  const source = knownTasks.find(item => taskKey(item) === edit.sourceId)
  const sourceTag = source ? videoVersionTag(source, knownTasks) : ''
  const title = source?.prompt || source?.modelName
  const label = title ? Array.from(title).slice(0, 36).join('') : '视频版本 ' + String(edit.sourceId || '').slice(0, 8)
  const seconds = value => (Number(value) / 1000).toFixed(2)
  return '片段修改 ' + seconds(edit.startMs) + '～' + seconds(edit.endMs) + ' 秒 · 基于' + sourceTag + '「' + label + '」'
}

export function videoVersionLabel(task, knownTasks = []) {
  const tag = videoVersionTag(task, knownTasks)
  const detail = videoVersionDetail(task, knownTasks)
  return tag && detail ? tag + ' · ' + detail : detail
}

const failures = {
  VIDEO_EDIT_SOURCE_UNAVAILABLE: '原视频已失效，请选择其他版本。',
  VIDEO_EDIT_SOURCE_INVALID: '原视频或选定时间段无法使用，请重新选择。',
  VIDEO_EDIT_MODEL_UNAVAILABLE: '片段修改模型当前不可用，请重新选择。',
  VIDEO_EDIT_UNAVAILABLE: '当前暂无可用的片段修改模型。',
  VIDEO_EDIT_TRANSCODER_UNAVAILABLE: '视频处理暂时不可用，请稍后重试。',
  VIDEO_EDIT_SPLICE_FAILED: '修改片段未能通过拼接检查，原视频已保留。',
  PROMPT_OPTIMIZATION_FAILED: '修改要求暂时无法优化，请稍后重试。',
  PROVIDER_RATE_LIMITED: '模型当前繁忙，请稍后重试。',
  PROVIDER_REQUEST_REJECTED: '模型未接受这次修改，请调整要求后重试。',
}

export const videoFailureMessage = task => failures[task?.errorCode] || '本次视频未生成成功，请查看详情或重试。'
