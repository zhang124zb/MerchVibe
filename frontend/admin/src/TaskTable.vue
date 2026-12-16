<script setup>
import Icon from './Icon.vue'
import { generationModeLabel } from './generation-mode.js'

defineProps({ tasks: Array, empty: String, controls: Boolean })
defineEmits(['cancel'])

const states = {
  QUEUED: ['排队中', 1, 'queued'],
  RUNNING: ['生成中', 2, 'running'],
  SUCCEEDED: ['已完成', 3, 'success'],
  CANCELED: ['已取消', 0, 'stopped'],
  CANCELLED: ['已取消', 0, 'stopped'],
  FAILED: ['失败', 0, 'failed'],
}
const state = (status) => states[status] || [status || '未知', 0, 'stopped']
const timingPhases = [
  ['queueMs', '排队'],
  ['productPreparationMs', '商品理解'],
  ['providerGenerationMs', '厂商生成'],
  ['deliveryMs', '作品取回'],
]
const durationFormat = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 1 })
function durationText(milliseconds) {
  if (milliseconds < 1000) return milliseconds + ' 毫秒'
  return durationFormat.format(milliseconds / 1000) + ' 秒'
}
const dateFormat = new Intl.DateTimeFormat('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false })
function dateText(value) {
  const date = new Date(value)
  return value && Number.isFinite(date.getTime()) ? dateFormat.format(date) : '—'
}
</script>

<template>
  <div class="table-scroll">
    <table>
      <thead><tr><th>任务</th><th>类型</th><th>生成模式</th><th>创建时间</th><th>进度</th><th>状态</th><th v-if="controls">阶段耗时</th><th v-if="controls">操作</th></tr></thead>
      <tbody>
        <tr v-for="task in tasks" :key="task.id || task.taskId">
          <td class="task-descriptor"><strong :title="task.modelName">{{ task.modelName || '生成任务' }}</strong><small>{{ task.taskId || task.id }}</small></td>
          <td><span class="inline"><Icon :name="task.type === 'VIDEO' ? 'film' : 'image'" :size="15"/>{{ task.type === 'VIDEO' ? '视频' : '图片' }}</span></td>
          <td>{{ generationModeLabel(task.mode, task.type) }}</td>
          <td>{{ dateText(task.createdAt) }}</td>
          <td><span class="stages" :aria-label="'当前进度：' + state(task.status)[0]"><i v-for="stage in 3" :key="stage" :class="{ filled: stage <= state(task.status)[1] }"/></span></td>
          <td><span class="pill" :class="state(task.status)[2]">{{ state(task.status)[0] }}</span>
            <small v-if="task.errorHint" class="task-error-hint">{{ task.errorHint }}</small></td>
          <td v-if="controls">
            <dl v-if="task.timings && Object.keys(task.timings).length" class="task-timings">
              <template v-for="[key, label] in timingPhases" :key="key">
                <div v-if="Number.isFinite(task.timings[key])"><dt>{{ label }}</dt><dd>{{ durationText(task.timings[key]) }}</dd></div>
              </template>
            </dl>
            <span v-else class="muted">—</span>
          </td>
          <td v-if="controls"><button v-if="task.cancellable" class="text-action danger" @click="$emit('cancel', task)">取消</button><span v-else class="muted">—</span></td>
        </tr>
      </tbody>
    </table>
    <div v-if="!tasks.length" class="empty"><Icon name="folder" :size="25"/><span>{{ empty }}</span></div>
  </div>
</template>

<style scoped>
.task-error-hint { display: block; white-space: normal; min-width: 12rem; margin-top: 4px; }
.task-timings { display: grid; gap: 3px; margin: 0; font-size: .75rem; }
.task-timings div { display: flex; justify-content: space-between; gap: 10px; white-space: nowrap; }
.task-timings dd { margin: 0; font-variant-numeric: tabular-nums; }
</style>
