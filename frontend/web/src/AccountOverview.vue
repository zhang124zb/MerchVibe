<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { call } from './api'
import { formatBalance } from './balance'
import { imageVersionLabel } from './image-records'
import { videoVersionLabel } from './video-records'
import WorkThumbnail from './WorkThumbnail.vue'
import TaskRecordActions from './TaskRecordActions.vue'

const props = defineProps({
  tasks: { type: Array, required: true },
  balance: { type: [String, Number], default: null },
  thumbnail: { type: Function, required: true },
  status: { type: Function, required: true },
  results: { type: Function, required: true },
  date: { type: Function, required: true },
  canvasAvailable: Boolean,
})
const emit = defineEmits(['navigate', 'wallet', 'select', 'record-action'])

const dayOptions = [[7, '日'], [28, '周'], [180, '月']]
const period = ref(7)
const chart = ref(null)
const orders = ref(null)
const request = new AbortController()
let chartSize

const finished = computed(() => props.tasks.filter(task => ['SUCCEEDED', 'COMPLETED', 'SUCCESS'].includes(task.status)))
const counts = computed(() => ({
  video: finished.value.filter(task => task.type === 'VIDEO').length,
  image: finished.value.filter(task => task.type === 'IMAGE').length,
}))
const paid = computed(() => orders.value?.reduce((sum, order) => order.status === 'PAID' ? sum + Number(order.amountFen || 0) : sum, 0))
const data = computed(() => {
  const group = period.value === 7 ? 1 : period.value === 28 ? 7 : 30
  const days = new Date()
  days.setHours(23, 59, 59, 999)
  const end = days.getTime()
  const unit = group * 86400000
  const buckets = Array.from({ length: period.value / group }, () => [0, 0])
  for (const task of finished.value) {
    const distance = end - Date.parse(task.createdAt)
    if (!Number.isFinite(distance) || distance < 0 || distance >= period.value * 86400000 || !['VIDEO','IMAGE'].includes(task.type)) continue
    buckets[buckets.length - 1 - Math.floor(distance / unit)][task.type === 'VIDEO' ? 0 : 1]++
  }
  return buckets
})

function draw() {
  const canvas = chart.value
  if (!canvas) return
  const { width, height } = canvas.getBoundingClientRect()
  if (!width || !height) return
  const density = Math.min(2, window.devicePixelRatio || 1)
  canvas.width = width * density
  canvas.height = height * density
  const ctx = canvas.getContext('2d')
  if (!ctx) return
  ctx.scale(density, density)
  const left = 27
  const right = width - 15
  const bottom = height - 25
  const top = 13
  const maximum = Math.max(1, ...data.value.flat())
  ctx.font = '11px sans-serif'
  ctx.fillStyle = '#a79fc4'
  ctx.strokeStyle = '#a855f72b'
  for (let row = 0; row <= 4; row++) {
    const y = bottom - (bottom - top) * row / 4
    ctx.beginPath()
    ctx.moveTo(left, y)
    ctx.lineTo(right, y)
    ctx.stroke()
    if (row === 0 || row === 4) ctx.fillText(String(row === 0 ? 0 : maximum), 2, y + 4)
  }
  ctx.fillText('期初', left, height - 4)
  ctx.fillText('今天', right - 24, height - 4)
  for (const [series, color] of ['#a855f7', '#42d7ed'].entries()) {
    ctx.beginPath()
    ctx.strokeStyle = color
    ctx.lineWidth = 2
    data.value.forEach((entry, index) => {
      const x = left + (right - left) * index / (data.value.length - 1)
      const y = bottom - (bottom - top) * entry[series] / maximum
      if (index === 0) ctx.moveTo(x, y)
      else ctx.lineTo(x, y)
    })
    ctx.stroke()
  }
}

onMounted(() => {
  chartSize = new ResizeObserver(draw)
  chartSize.observe(chart.value)
  void call('/billing', { signal: request.signal }).then(result => { orders.value = result?.orders ?? null }).catch(() => {})
})
onBeforeUnmount(() => { chartSize?.disconnect(); request.abort() })
watch(data, draw)
</script>

<template>
  <section class="reference-wrap reference-overview" aria-label="账户总览">
    <div class="reference-metrics">
      <div class="reference-panel"><span>近期生成数量</span><strong>{{ finished.length }}</strong><details><summary class="secondary-btn">展开明细</summary><p>视频 {{ counts.video }} · 图片 {{ counts.image }}</p></details></div>
      <div class="reference-panel"><span>可用余额</span><strong>{{ balance == null ? '—' : formatBalance(balance) }}</strong><button type="button" class="secondary-btn" @click="$emit('wallet')">查看明细</button></div>
      <div class="reference-panel"><span>充值金额</span><strong>{{ paid == null ? '—' : '¥' + formatBalance(paid / 100) }}</strong><button type="button" class="secondary-btn" @click="$emit('navigate', 'billing')">查看账单</button></div>
      <div class="reference-panel"><span>其他账户</span><strong>—</strong><span class="availability-label">未开放</span></div>
    </div>
    <div class="reference-panel reference-usage">
      <header class="reference-page-heading"><h1>使用情况</h1><nav class="reference-tabs" aria-label="使用情况时间范围">
        <button v-for="[days, text] in dayOptions" :key="days" type="button" :aria-pressed="period === days" @click="period = days">{{ text }}</button>
      </nav></header>
      <p class="reference-chart-key"><span>视频</span><span>图片</span></p>
      <canvas ref="chart" aria-label="按时间查看已完成的视频和图片数量" role="img"></canvas>
    </div>
    <div class="reference-panel reference-recent">
      <header class="reference-page-heading"><h2>历史生成记录</h2><button type="button" class="text-btn" @click="$emit('navigate', 'history')">查看记录 →</button></header>
      <p v-if="!tasks.length" class="reference-table-empty">暂无生成记录。</p>
      <article v-for="task in tasks.slice(0, 10)" :key="task.id || task.taskId" class="reference-overview-row">
        <button type="button" class="overview-record-open" @click="emit('select', task)">
          <WorkThumbnail :src="thumbnail(task)" :status="status(task)" :video="task.type === 'VIDEO'" />
          <span><strong>{{ task.prompt || task.modelName || '生成记录' }}</strong><small>{{ task.modelName || (task.type === 'VIDEO' ? '视频' : '图片') }}</small>
            <small v-if="task.type === 'IMAGE'">{{ imageVersionLabel(task, tasks) }}</small>
            <small v-if="task.type === 'VIDEO'">{{ videoVersionLabel(task, tasks) }}</small>
          </span>
        </button>
        <TaskRecordActions class="overview-record-actions" :task="task" :urls="results(task)" :canvas-available="canvasAvailable"
          @record-action="(...args) => emit('record-action', ...args)" />
        <div class="overview-record-state"><strong>{{ status(task) }}</strong><small>{{ date(task.createdAt) }}</small></div>
      </article>
    </div>
  </section>
</template>

<style scoped>
.reference-overview-row {
  grid-template-columns: minmax(0, 1fr) fit-content(56%) max-content;
  grid-template-areas: 'details actions state';
}
.overview-record-open {
  grid-area: details;
  display: grid;
  grid-template-columns: 80px minmax(0, 1fr);
  align-items: center;
  gap: 13px;
  padding: 0;
  border: 0;
  border-radius: 6px;
  color: inherit;
  background: transparent;
  text-align: left;
  overflow-wrap: anywhere;
}
.overview-record-open > span:last-child { text-align: left; }
.overview-record-actions { grid-area: actions; }
.overview-record-state { grid-area: state; text-align: right; }

@media (max-width: 820px) {
  .reference-overview-row {
    grid-template-columns: minmax(0, 1fr) minmax(0, max-content);
    grid-template-areas: 'details state' 'actions actions';
    gap: 8px;
  }
  .overview-record-open { grid-template-columns: clamp(52px, 15vw, 80px) minmax(0, 1fr); gap: 8px; }
}
</style>
