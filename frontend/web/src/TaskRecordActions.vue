<script setup>
import { computed } from 'vue'

const props = defineProps({
  task: { type: Object, required: true },
  urls: { type: Array, required: true },
  canvasAvailable: Boolean,
})
const emit = defineEmits(['record-action'])
const finished = computed(() => props.task.status === 'SUCCEEDED' && props.urls.length > 0)
const failed = computed(() => props.task.status === 'FAILED')

function useResult(action) {
  emit('record-action', action, props.task, props.urls.length === 1 ? props.urls[0] : undefined)
}
</script>

<template>
  <div class="task-record-actions" role="group" aria-label="记录操作">
    <template v-if="finished">
      <a v-if="urls.length === 1" class="secondary-btn" :href="urls[0] + '?download=true'" download>下载</a>
      <button v-else type="button" class="secondary-btn" @click="useResult('download')">下载</button>
      <button type="button" class="secondary-btn" @click="useResult('assets')">加入资产库</button>
      <button type="button" class="secondary-btn" :disabled="!canvasAvailable" @click="useResult('canvas')">
        导入无限画布<small v-if="!canvasAvailable">未开放</small>
      </button>
      <button v-if="task.type === 'IMAGE'" type="button" class="secondary-btn" @click="useResult('first-frame')">用作视频首帧</button>
      <button v-if="task.type === 'IMAGE'" type="button" class="secondary-btn" @click="useResult('edit-image')">继续修改</button>
      <button v-if="task.type === 'VIDEO'" type="button" class="secondary-btn" @click="useResult('edit-video')">继续修改</button>
      <button type="button" class="secondary-btn task-record-delete" @click="emit('record-action', 'delete', task)">删除</button>
    </template>
    <template v-else-if="failed">
      <button type="button" class="secondary-btn" @click="emit('record-action', 'retry', task)">重新生成</button>
      <button type="button" class="secondary-btn" @click="emit('record-action', 'feedback', task)">反馈此问题</button>
    </template>
    <button type="button" class="secondary-btn" @click="emit('record-action', 'return-workbench', task)">返回工作台</button>
  </div>
</template>

<style scoped>
.task-record-actions { display: flex; justify-content: flex-end; align-items: center; flex-wrap: wrap; gap: 6px; }
.task-record-actions .secondary-btn { min-height: 32px; padding: 5px 9px; font-size: 12px; white-space: nowrap; }
.task-record-actions small { display: inline; margin: 0 0 0 4px; font-size: 10px; }
.task-record-actions .task-record-delete { color: #f0a9b6; }

@media (max-width: 820px) {
  .task-record-actions { justify-content: flex-start; }
}
</style>
