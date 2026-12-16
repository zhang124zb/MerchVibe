<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { call } from './api'
import { caseGroups } from './case-catalog'
import CaseFilters from './CaseFilters.vue'
import CasesGrid from './CasesGrid.vue'

const props = defineProps({
  accountId: { type: String, default: '' },
  canvasAvailable: Boolean,
  tasks: { type: Array, default: () => [] },
})
const emit = defineEmits(['navigate', 'select-example'])

const actions = [
  { view: 'create', label: '立即创作' },
  { view: 'image', label: 'AI 生图' },
  { view: 'canvas', label: '进入画布' },
  { view: 'skills', label: '浏览技能广场' },
]
const features = [
  ['create', 'AI 视频生成', '支持文生视频和参考图生视频。时长、清晰度与费用随所选模型和规格更新。'],
  ['image', 'AI 图片生成', '生成商品主图、场景图或品牌视觉，支持多种比例与清晰度。生成后可在画布中继续调整。'],
  ['upscale', '视频 / 图片超分', '用于提升低清视频和图片的清晰度。', '未开放'],
  ['canvas', '无限画布', '在同一项目中编排图片和视频，记录修改版本，继续生成或应用技能。'],
]
const plans = [
  {
    id: 'personal', name: '普通会员', priceLabel: '未开放', description: '适合个人日常创作。',
    benefits: ['基础会员权益', '同时进行 1 个生成任务', '作品容量 7 个', '自动清理启用后保留 30 天'],
    action: '查看普通会员',
  },
  {
    id: 'advanced', name: '高级会员', badge: '专业 / 旗舰', priceLabel: '未开放', description: '适合同时处理多项创作任务。',
    benefits: ['专业与旗舰会员权益', '同时进行 3 或 5 个生成任务', '作品容量 30 或 60 个', '自动清理启用后保留 30 或 90 天'],
    action: '查看高级会员',
  },
  {
    id: 'enterprise', name: '企业会员', badge: '团队', priceLabel: '按方案开通', description: '面向企业的生成与余额方案。',
    benefits: ['企业会员专属生成定价', '支持企业加油包'],
    action: '查看企业方案',
  },
]
const numberFormat = new Intl.NumberFormat('zh-CN')
const filter = ref('全部')
const visibleExamples = computed(() => caseGroups
  .filter(group => filter.value === '全部' || group.title === filter.value)
  .flatMap(group => group.entries).slice(0, 12))
const completedTasks = computed(() => props.accountId
  ? props.tasks.filter(task => ['SUCCEEDED', 'COMPLETED', 'SUCCESS'].includes(task.status))
  : [])
const videoCount = computed(() => completedTasks.value.filter(task => task.type === 'VIDEO').length)
const imageCount = computed(() => completedTasks.value.filter(task => task.type === 'IMAGE').length)
const announcements = ref([])
const announcementsStatus = ref('')
const home = ref(null)
const hero = ref(null)
const scene = ref(null)

const fullTurn = 2 * Math.PI
const segments = 72
const sphereGrid = [
  ...Array.from({ length: 9 }, (_, index) => angle => {
    const longitude = index * Math.PI / 9
    return [Math.cos(longitude) * Math.cos(angle), Math.sin(angle), Math.sin(longitude) * Math.cos(angle)]
  }),
  ...Array.from({ length: 10 }, (_, index) => angle => {
    const latitude = (index < 5 ? index - 5 : index - 4) * Math.PI / 12
    return [Math.cos(latitude) * Math.cos(angle), Math.sin(latitude), Math.cos(latitude) * Math.sin(angle)]
  }),
].map(circle => Array.from({ length: segments + 1 }, (_, step) => circle(fullTurn * step / segments)))
const equator = Array.from({ length: segments + 1 }, (_, step) => {
  const angle = fullTurn * step / segments
  return [Math.cos(angle), 0, Math.sin(angle)]
})
const particles = Array.from({ length: 130 }, (_, index) => {
  const y = 1 - (index + 0.5) / 65
  const longitude = fullTurn * index * 0.61803398875
  const horizontal = Math.sqrt(1 - y * y)
  const distance = 1.06 + ((index * 0.41421356237) % 1) * 0.53
  return {
    point: [Math.cos(longitude) * horizontal * distance, y * distance, Math.sin(longitude) * horizontal * distance],
    phase: longitude,
    size: 0.65 + index % 5 * 0.3,
  }
})
let stopScene
let stopHomeScroll

async function loadAnnouncements(signal) {
  const results = await Promise.allSettled(['ACTIVITY', 'MAINTENANCE'].map(async category => {
    const result = await call(`/notifications?category=${category}&limit=2`, { signal })
    if (!Array.isArray(result?.items)) throw new Error('Invalid notification response')
    return result.items
  }))
  if (signal.aborted) return
  announcements.value = results.flatMap(result => result.status === 'fulfilled' ? result.value : [])
    .sort((first, second) => Date.parse(second.createdAt) - Date.parse(first.createdAt))
    .slice(0, 2)
  announcementsStatus.value = results.every(result => result.status === 'fulfilled')
    ? '暂无平台公告。'
    : '暂时无法加载公告，请到消息中心查看。'
}

watch(() => props.accountId, (accountId, _, onCleanup) => {
  announcements.value = []
  announcementsStatus.value = accountId ? '正在加载公告…' : '登录后可查看平台公告。'
  if (!accountId) return
  const request = new AbortController()
  onCleanup(() => request.abort())
  void loadAnnouncements(request.signal)
}, { immediate: true })

function animateGlobe(canvas, host) {
  const context = canvas.getContext('2d')
  if (!context) return
  const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)')
  const motionDisabled = () => reducedMotion.matches || document.documentElement.dataset.reducedMotion === 'true'
  let width = 0
  let height = 0
  let visible = true
  let frame = 0
  let lastPaint = 0
  let elapsed = 0
  let targetX = 0
  let targetY = 0
  let pointerX = 0
  let pointerY = 0

  function paint() {
    if (!width || !height) return
    context.clearRect(0, 0, width, height)
    const centerX = width * 0.5 + pointerX * 27
    const centerY = height * 0.46 + pointerY * 15
    const radius = Math.min(width * 0.38, height * 0.34)
    const turn = elapsed * 0.35 + pointerX * 0.5
    const tilt = 0.36 + pointerY * 0.21
    const turnCosine = Math.cos(turn)
    const turnSine = Math.sin(turn)
    const tiltCosine = Math.cos(tilt)
    const tiltSine = Math.sin(tilt)

    function project([x, y, z], wobble = 1) {
      const horizontal = x * turnCosine + z * turnSine
      const rotatedDepth = z * turnCosine - x * turnSine
      const vertical = y * tiltCosine - rotatedDepth * tiltSine
      const depth = y * tiltSine + rotatedDepth * tiltCosine
      const perspective = radius * wobble / (1 - depth * wobble * 0.24)
      return [centerX + horizontal * perspective, centerY - vertical * perspective, depth]
    }

    const farSide = new Path2D()
    const closeSide = new Path2D()
    for (const circle of sphereGrid) {
      let [prevX, prevY, prevDepth] = project(circle[0])
      for (let step = 1; step <= segments; step += 1) {
        const [x, y, depth] = project(circle[step])
        const path = depth + prevDepth > 0 ? closeSide : farSide
        path.moveTo(prevX, prevY)
        path.lineTo(x, y)
        prevX = x
        prevY = y
        prevDepth = depth
      }
    }
    context.lineWidth = 0.85
    context.strokeStyle = '#7d6bff24'
    context.stroke(farSide)
    context.strokeStyle = '#ad91ff56'
    context.stroke(closeSide)

    const orbit = context.createLinearGradient(centerX - radius, centerY, centerX + radius, centerY)
    orbit.addColorStop(0, '#8f74ff55')
    orbit.addColorStop(0.52, '#d3c4ffb8')
    orbit.addColorStop(1, '#6baaf970')
    context.strokeStyle = orbit
    context.lineWidth = 1.4
    context.beginPath()
    equator.forEach((point, index) => {
      const [x, y] = project(point)
      if (index === 0) context.moveTo(x, y)
      else context.lineTo(x, y)
    })
    context.stroke()

    context.fillStyle = '#d8bcff'
    for (const { point, phase, size } of particles) {
      const pulse = Math.sin(elapsed * 2.1 + phase)
      const [x, y, depth] = project(point, 1 + pulse * 0.028)
      context.globalAlpha = Math.max(0.11, Math.min(0.76, 0.34 + depth * 0.2 + pulse * 0.12))
      context.beginPath()
      context.arc(x, y, size * (1 + depth * 0.18), 0, fullTurn)
      context.fill()
    }
    context.globalAlpha = 1
  }

  function resize() {
    width = canvas.clientWidth
    height = canvas.clientHeight
    const scale = Math.min(1.5, window.devicePixelRatio || 1)
    canvas.width = Math.round(width * scale)
    canvas.height = Math.round(height * scale)
    context.setTransform(scale, 0, 0, scale, 0, 0)
    paint()
  }

  function draw(now) {
    frame = requestAnimationFrame(draw)
    const interval = lastPaint ? now - lastPaint : 34
    if (interval < 30) return
    lastPaint = now
    elapsed += Math.min(interval, 70) / 1000
    pointerX += (targetX - pointerX) * 0.12
    pointerY += (targetY - pointerY) * 0.12
    paint()
  }

  function syncMotion() {
    const reduced = motionDisabled()
    if (visible && !document.hidden && !reduced) {
      if (!frame) frame = requestAnimationFrame(draw)
      return
    }
    cancelAnimationFrame(frame)
    frame = 0
    lastPaint = 0
    if (reduced) {
      elapsed = 0
      pointerX = targetX = 0
      pointerY = targetY = 0
      paint()
    }
  }

  function movePointer(event) {
    if (event.pointerType !== 'mouse' || motionDisabled()) return
    const bounds = host.getBoundingClientRect()
    targetX = (event.clientX - bounds.left) / bounds.width - 0.5
    targetY = (event.clientY - bounds.top) / bounds.height - 0.5
  }

  function resetPointer() {
    targetX = 0
    targetY = 0
  }

  const resizeObserver = new ResizeObserver(resize)
  resizeObserver.observe(host)
  const visibilityObserver = new IntersectionObserver(([entry]) => {
    visible = entry.isIntersecting
    syncMotion()
  })
  visibilityObserver.observe(host)
  const preferenceObserver = new MutationObserver(syncMotion)
  preferenceObserver.observe(document.documentElement, { attributes: true, attributeFilter: ['data-reduced-motion'] })
  host.addEventListener('pointermove', movePointer, { passive: true })
  host.addEventListener('pointerleave', resetPointer)
  document.addEventListener('visibilitychange', syncMotion)
  reducedMotion.addEventListener('change', syncMotion)
  resize()
  syncMotion()

  return () => {
    cancelAnimationFrame(frame)
    resizeObserver.disconnect()
    visibilityObserver.disconnect()
    preferenceObserver.disconnect()
    host.removeEventListener('pointermove', movePointer)
    host.removeEventListener('pointerleave', resetPointer)
    document.removeEventListener('visibilitychange', syncMotion)
    reducedMotion.removeEventListener('change', syncMotion)
  }
}

function setupHomeScroll(root) {
  const header = root.closest('.main')?.querySelector('.workspace-header')
  const sections = Array.from(root.querySelectorAll(':scope > section'))
  let headerHeight = 0
  let frame = 0

  function updateSections() {
    frame = 0
    const viewportBottom = window.innerHeight
    const opacities = sections.map(section => {
      const { top, bottom, height } = section.getBoundingClientRect()
      const fadeDistance = Math.max(1, Math.min(120, height * 0.65))
      const distanceFromEdge = Math.min(viewportBottom - top, bottom - headerHeight)
      return Math.max(0, Math.min(1, distanceFromEdge / fadeDistance))
    })
    sections.forEach((section, index) => {
      section.style.setProperty('--section-opacity', opacities[index])
    })
  }

  function scheduleUpdate() {
    if (!frame) frame = requestAnimationFrame(updateSections)
  }

  function measureHeader() {
    const height = header?.getBoundingClientRect().height ?? 0
    if (height !== headerHeight) {
      headerHeight = height
      root.style.setProperty('--workspace-nav-height', `${height}px`)
    }
  }

  measureHeader()
  updateSections()
  const resizeObserver = new ResizeObserver(() => {
    measureHeader()
    scheduleUpdate()
  })
  if (header) resizeObserver.observe(header, { box: 'border-box' })
  sections.forEach(section => resizeObserver.observe(section, { box: 'border-box' }))
  window.addEventListener('resize', scheduleUpdate)
  window.addEventListener('scroll', scheduleUpdate, { passive: true })

  return () => {
    cancelAnimationFrame(frame)
    resizeObserver.disconnect()
    window.removeEventListener('resize', scheduleUpdate)
    window.removeEventListener('scroll', scheduleUpdate)
  }
}

onMounted(() => {
  stopHomeScroll = setupHomeScroll(home.value)
  stopScene = animateGlobe(scene.value, hero.value)
})
onBeforeUnmount(() => {
  stopScene?.()
  stopHomeScroll?.()
})
</script>

<template>
  <div ref="home" class="workspace-home">
    <div class="workspace-first-screen">
      <section ref="hero" class="workspace-hero" aria-labelledby="workspace-home-title">
        <canvas ref="scene" class="workspace-sky" aria-hidden="true"></canvas>
        <div class="workspace-floor" aria-hidden="true"></div>
        <div class="workspace-intro">
          <h1 id="workspace-home-title">用 AI 创作电商短视频</h1>
          <p>从商品卖点出发，创作视频、商品图与品牌视觉。</p>
          <nav class="workspace-actions" aria-label="创作入口">
            <button v-for="action in actions" :key="action.view" type="button" class="workspace-button"
              :class="{ primary: action.view === 'create' }" @click="emit('navigate', action.view)">
              {{ action.label }}<small v-if="action.view === 'canvas' && !canvasAvailable" class="availability-label">未开放</small>
            </button>
          </nav>
        </div>
      </section>
    </div>

    <section class="workspace-cases" aria-labelledby="workspace-cases-title">
      <div class="workspace-cases-heading">
        <h2 id="workspace-cases-title">案例</h2>
        <button type="button" class="workspace-view-all" @click="emit('navigate', 'explore')">查看全部</button>
      </div>
      <CaseFilters v-model="filter" />
      <CasesGrid v-if="visibleExamples.length" :entries="visibleExamples" @select="emit('select-example', $event)" />
      <p v-else class="reference-panel">{{ filter }}案例 · 未开放</p>
    </section>
    <section class="home-metrics home-card" aria-label="生成与平台统计">
      <div>
        <strong :class="{ 'home-metric-unavailable': !accountId }">{{ accountId ? numberFormat.format(videoCount) : '登录后查看' }}</strong>
        <span>近期生成视频</span>
      </div>
      <div>
        <strong :class="{ 'home-metric-unavailable': !accountId }">{{ accountId ? numberFormat.format(imageCount) : '登录后查看' }}</strong>
        <span>近期生成图片</span>
      </div>
      <div><strong class="home-metric-unavailable">未开放</strong><span>服务商家</span></div>
      <div><strong class="home-metric-unavailable">未开放</strong><span>好评率</span></div>
    </section>
    <section class="home-guides" aria-label="指引与公告">
      <article class="home-card">
        <h2>新手指引</h2>
        <p>制作第一条短视频时，先选择模式和模型，填写提示词、设置参数，再确认报价并生成。</p>
        <button type="button" class="workspace-view-all home-guide-action" @click="emit('navigate', 'support')">开始学习</button>
      </article>
      <article class="home-card">
        <h2>平台公告</h2>
        <ol v-if="accountId && announcements.length" class="home-announcements">
          <li v-for="item in announcements" :key="item.id">
            <div class="home-announcement-preview">
              <strong>{{ item.title }}</strong><span v-if="item.body">{{ item.body }}</span>
            </div>
          </li>
        </ol>
        <p v-else>{{ announcementsStatus }}</p>
        <button type="button" class="workspace-view-all home-guide-action" @click="emit('navigate', 'notifications')">查看公告</button>
      </article>
    </section>
    <section aria-labelledby="workspace-features-title">
      <header class="home-section-heading">
        <h2 id="workspace-features-title">产品能力</h2>
        <button type="button" class="workspace-view-all" @click="emit('navigate', 'skills')">查看技能广场</button>
      </header>
      <div class="home-feature-grid">
        <button v-for="[id, name, detail, status] in features" :key="id" type="button" class="home-card" @click="emit('navigate', id)">
          <strong>{{ name }} <small v-if="status || (id === 'canvas' && !canvasAvailable)" class="availability-label">未开放</small></strong>
          <span>{{ detail }}</span>
        </button>
      </div>
    </section>
    <section aria-labelledby="workspace-plans-title">
      <header class="home-section-heading">
        <div>
          <h2 id="workspace-plans-title">会员价格与权益</h2>
          <p>按会员等级享受对应的并发与作品保留权益。生成费用以工作台报价为准。</p>
        </div>
        <button type="button" class="workspace-view-all" @click="emit('navigate', 'upgrade')">查看完整权益</button>
      </header>
      <div class="home-plans">
        <article v-for="plan in plans" :key="plan.id" class="home-card home-plan" :class="'home-plan-' + plan.id">
          <h3>{{ plan.name }} <span v-if="plan.badge" class="home-plan-badge">{{ plan.badge }}</span></h3>
          <div class="home-plan-price">
            <strong>{{ plan.priceLabel }}</strong>
            <span v-if="plan.id !== 'enterprise'">在线开通</span>
          </div>
          <p>{{ plan.description }}</p>
          <ul>
            <li v-for="benefit in plan.benefits" :key="benefit">{{ benefit }}</li>
          </ul>
          <button type="button" class="workspace-button" :class="{ primary: plan.id === 'enterprise' }"
            @click="emit('navigate', 'upgrade')">{{ plan.action }}</button>
        </article>
      </div>
      <p class="home-plans-note">企业开通费用与可用套餐请查看「会员体系」。</p>
    </section>
  </div>
</template>

<style scoped>
.workspace-home {
  width: min(84%, 2080px);
  margin: 0 auto;
  padding: 0 clamp(14px, 1.5vw, 26px) 64px;
  color: #eef1ff;
}
.workspace-first-screen {
  --home-screen-height: calc(100vh - var(--workspace-nav-height, 64px));
  min-height: var(--home-screen-height);
  padding: clamp(16px, 4vh, 60px) 0 24px;
}
@supports (height: 100svh) {
  .workspace-first-screen {
    --home-screen-height: calc(100svh - var(--workspace-nav-height, 64px));
  }
}
.workspace-hero {
  position: relative;
  isolation: isolate;
  display: grid;
  min-height: max(390px, calc(var(--home-screen-height) * .72));
  overflow: hidden;
  place-items: center;
  padding: 40px 20px 50px;
  border: 1px solid #a855f738;
  border-radius: 25px;
  background:
    radial-gradient(ellipse 34% 68% at 50% 44%, #8b5cf66b, #7c3aed29 45%, transparent),
    radial-gradient(120% 130% at 50% -20%, #7c3aed59, transparent 58%),
    linear-gradient(180deg, #17102eeb, #0b0718f0);
  box-shadow: 0 40px 120px #0009, inset 0 0 0 1px #ffffff0a;
}
.workspace-hero::after {
  content: "";
  position: absolute;
  inset: 0;
  z-index: -1;
  pointer-events: none;
  background:
    radial-gradient(70% 60% at 50% 44%, #08050f05, #08050f9e 80%),
    linear-gradient(180deg, #08050f59, transparent 30%, #08050f8c);
}
.workspace-sky,
.workspace-floor {
  position: absolute;
  z-index: -1;
  pointer-events: none;
}
.workspace-sky { inset: 0; width: 100%; height: 100%; }
.workspace-floor {
  right: -20%;
  bottom: -20%;
  left: -20%;
  height: 42%;
  background-image: linear-gradient(#a855f722 1px, transparent 1px), linear-gradient(90deg, #a855f722 1px, transparent 1px);
  background-size: 48px 21px;
  mask-image: linear-gradient(to bottom, transparent, #000 60%, transparent);
  transform: perspective(190px) rotateX(40deg);
  transform-origin: center top;
}
.workspace-intro { position: relative; text-align: center; animation: workspace-hero-enter .5s cubic-bezier(.22,.7,.2,1) both; }
@keyframes workspace-hero-enter {
  from { opacity: 0; transform: translateY(10px); }
  to { opacity: 1; transform: none; }
}
.workspace-intro h1 {
  margin: 0;
  color: #eef1ff;
  font-size: clamp(36px, 5.1vw, 66px);
  font-weight: 800;
  line-height: 1.16;
  letter-spacing: -.045em;
  text-shadow: 0 12px 34px #1f1039;
}
@supports (background-clip: text) {
  .workspace-intro h1 {
    background: linear-gradient(180deg, #f6f5ff 13%, #eef1ff 47%, #ac8cff 100%);
    background-clip: text;
    color: transparent;
    text-shadow: none;
  }
}
.workspace-intro p {
  margin: 22px 0 31px;
  color: #c6c3e0;
  font-size: clamp(14px, 1.55vw, 19px);
  line-height: 1.55;
}
.workspace-actions { display: flex; justify-content: center; flex-wrap: wrap; gap: 11px; }
.workspace-button {
  min-height: 48px;
  padding: 0 21px;
  border: 1px solid var(--button-line);
  border-radius: 12px;
  background: var(--button-surface);
  color: #eef1ff;
  cursor: pointer;
  font: inherit;
  font-weight: 650;
  white-space: nowrap;
}
.workspace-button.primary {
  min-width: 129px;
  border-color: var(--button-hover-line);
  background: var(--button-gradient);
  box-shadow: 0 8px 22px var(--button-glow);
  color: white;
}
.workspace-button:hover:not(:disabled) { border-color: var(--button-hover-line); box-shadow: 0 0 18px var(--button-glow); }
.workspace-button:hover:not(.primary, :disabled) { background: var(--button-hover-surface); }
.workspace-home button:focus-visible { outline: 2px solid #3fe0ff; outline-offset: 3px; }
.workspace-home > section {
  opacity: var(--section-opacity, 1);
  transition: opacity .2s ease-out;
}
.workspace-home > section:focus-within,
html[data-reduced-motion="true"] .workspace-home > section {
  opacity: 1;
  transition: none;
}
.workspace-cases { padding-top: clamp(12px, 2vh, 24px); }
.workspace-cases-heading, .home-section-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px 20px;
}
.workspace-cases h2, .home-section-heading h2 {
  margin: 0;
  font-size: clamp(24px, 1.45vw, 36px);
  line-height: 1.2;
}
.home-section-heading { margin-bottom: clamp(16px, 1.1vw, 28px); }
.home-section-heading p { margin: 12px 0 0; }
.workspace-home > section + section { margin-top: clamp(40px, 4.25vw, 110px); }
.home-card {
  min-width: 0;
  border: 1px solid #ede4ff1a;
  border-radius: clamp(16px, 1vw, 26px);
  background: #17102e9e;
  box-shadow: inset 0 1px #ffffff0b, 0 16px 46px #05030c35;
}
.home-metrics, .home-feature-grid, .home-guides, .home-plans {
  display: grid;
  gap: clamp(14px, .95vw, 24px);
}
.home-metrics, .home-feature-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); }
.home-metrics {
  min-height: clamp(126px, 7.45vw, 190px);
  padding: clamp(22px, 1.9vw, 48px) clamp(14px, 1.45vw, 36px);
  align-items: center;
  text-align: center;
}
.home-metrics > div { display: grid; justify-items: center; gap: 8px; }
.home-metrics strong {
  color: #e0d4ff;
  font-size: clamp(29px, 2.05vw, 52px);
  font-variant-numeric: tabular-nums;
  letter-spacing: -.025em;
  line-height: 1.1;
}
.home-metrics .home-metric-unavailable {
  display: grid;
  min-height: calc(clamp(29px, 2.05vw, 52px) * 1.1);
  place-items: center;
  font-size: clamp(21px, 1.4vw, 36px);
}
.home-metrics span, .home-section-heading p, .home-feature-grid span, .home-plan p, .home-plans-note {
  color: #a69cc3;
  font-size: clamp(14px, .76vw, 19px);
  line-height: 1.65;
}
.home-guides { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: clamp(16px, 1.4vw, 36px); }
.home-guides article {
  display: flex;
  flex-direction: column;
  min-height: clamp(160px, 9.4vw, 240px);
  padding: clamp(22px, 1.4vw, 36px);
}
.home-guides h2 {
  margin: 0 0 10px;
  font-size: clamp(19px, 1.08vw, 27px);
}
.home-guides p, .home-announcements {
  margin: 0;
  color: #b8afd0;
  font-size: clamp(14px, .84vw, 21px);
  line-height: 1.55;
}
.home-announcements { display: grid; grid-template-columns: minmax(0, 1fr); gap: 6px; padding-left: 1.2em; }
.home-announcements strong { font-weight: 600; }
.home-announcement-preview {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.home-announcement-preview span { margin-inline-start: .45em; }
.home-guide-action { align-self: flex-end; margin-top: auto; }
.home-guides .home-guide-action { padding-top: 12px; }
.home-feature-grid > button {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 10px;
  min-height: clamp(156px, 9.85vw, 252px);
  padding: clamp(20px, 1.18vw, 30px);
  background: radial-gradient(120% 100% at 0% 0%, #7c3aed2e, transparent 65%), #17102e9e;
  color: #e2dbef;
  text-align: left;
  font: inherit;
  cursor: pointer;
}
.home-feature-grid > button:hover { border-color: #aa77ef9e; }
.home-feature-grid strong, .home-plan h3 {
  font-size: clamp(17px, .95vw, 24px);
  font-weight: 600;
}
.home-feature-grid .availability-label { vertical-align: middle; }
.home-plans { grid-template-columns: repeat(3, minmax(0, 1fr)); }
.home-plan {
  display: flex;
  flex-direction: column;
  min-height: clamp(325px, 18.3vw, 468px);
  padding: clamp(20px, 1.18vw, 30px);
}
.home-plan-advanced {
  border-color: #ac69f7a8;
  box-shadow: 0 0 0 1px #ac69f72c, 0 18px 46px #7c3aed26;
}
.home-plan-enterprise {
  border-color: #22d3ee59;
  background: linear-gradient(180deg, #0d1b28, #17102e9e);
}
.home-plan h3 { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin: 0; }
.home-plan-badge {
  border-radius: 999px;
  padding: 2px 8px;
  background: linear-gradient(135deg, #8541ea, #b744f1);
  color: #fff;
  font-size: clamp(11px, .64vw, 16px);
  font-weight: 500;
}
.home-plan-enterprise .home-plan-badge { background: #22c9e5; color: #062c35; }
.home-plan-price {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 8px;
  margin: clamp(14px, 1.05vw, 26px) 0 4px;
  color: #f4eeff;
  font-size: clamp(26px, 1.7vw, 42px);
  letter-spacing: -.025em;
  line-height: 1.12;
}
.home-plan-price span { color: #a69cc3; font-size: clamp(13px, .76vw, 19px); }
.home-plan p { margin: 0; }
.home-plan ul {
  display: grid;
  gap: clamp(6px, .6vw, 14px);
  margin: clamp(14px, 1vw, 24px) 0 24px;
  padding-left: 1em;
  color: #bdb3d5;
  font-size: clamp(14px, .76vw, 19px);
  line-height: 1.45;
}
.home-plan li::marker { color: #bb87ff; }
.home-plan .workspace-button {
  width: 100%;
  min-width: 0;
  min-height: clamp(40px, 2.12vw, 54px);
  margin-top: auto;
  padding: 6px 10px;
  font-size: clamp(14px, .86vw, 21px);
}
.home-plans-note { margin: 16px 0 0; }
@media (max-width: 900px) {
  .home-feature-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .home-plans { grid-template-columns: 1fr; }
  .home-plan { min-height: 0; }
}
@media (max-width: 650px) {
  .home-metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); row-gap: 24px; }
  .home-guides { grid-template-columns: 1fr; }
}
.workspace-view-all {
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: #c6bbff;
  cursor: pointer;
  padding: 6px 0;
  font: inherit;
  font-size: clamp(14px, .82vw, 21px);
}
.workspace-view-all:hover { color: #3fe0ff; }
@media (max-width: 900px) {
  .workspace-home { width: 100%; }
}
@media (max-width: 520px) {
  .workspace-home { padding: 0 12px 40px; }
  .workspace-hero { padding: 35px 13px; border-radius: 18px; }
  .workspace-intro h1 { max-width: 11em; margin: 0 auto; }
  .workspace-intro p { margin: 16px 0 25px; }
  .workspace-actions { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; }
  .workspace-button, .workspace-button.primary { min-width: 0; min-height: 41px; padding: 0 9px; font-size: 13px; }
}
@media (prefers-reduced-motion: reduce) {
  .workspace-intro { animation: none; }
  .workspace-home button { transition: none; }
  .workspace-home > section { opacity: 1; transition: none; }
}
</style>
