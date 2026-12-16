<script setup>
import { onBeforeUnmount, onMounted, ref, useTemplateRef } from 'vue'
import BrandLogo from './BrandLogo.vue'
import { startLandingMotion } from './landing-motion'
import heroImage from './landing-assets/bg-hero.jpg'
import casesImage from './landing-assets/bg-cases.jpg'
import dataImage from './landing-assets/bg-data.jpg'
import featuresImage from './landing-assets/bg-feature.jpg'
import priceImage from './landing-assets/bg-price.jpg'
import contactImage from './landing-assets/bg-contact.jpg'
import advisorQr from './landing-assets/advisor-wechat-qr.jpg'
import serum from './landing-assets/case-01.jpg'
import portrait from './landing-assets/case-02.jpg'
import city from './landing-assets/case-03.jpg'
import earbuds from './landing-assets/case-04.jpg'
import lipstick from './landing-assets/case-05.jpg'
import presenter from './landing-assets/case-06.jpg'
import tea from './landing-assets/case-07.jpg'
import jewelry from './landing-assets/case-08.jpg'

defineProps({ signedIn: Boolean })
const emit = defineEmits(['enter', 'register', 'help'])
const loginButton = useTemplateRef('loginButton')
const landing = useTemplateRef('landing')
const hero = useTemplateRef('hero')
const stars = useTemplateRef('stars')
const casesPaused = ref(false)
const contactFeedback = ref(null)
let stopMotion
let contactFeedbackTimer

onMounted(() => { stopMotion = startLandingMotion(landing.value, hero.value, stars.value) })
onBeforeUnmount(() => {
  stopMotion?.()
  clearTimeout(contactFeedbackTimer)
})

function focusLogin() {
  loginButton.value?.focus({ preventScroll: true })
}

defineExpose({ focusLogin })

const sections = [
  ['xingshu-hero', '品牌'],
  ['xingshu-cases', '案例'],
  ['xingshu-data', '数据'],
  ['xingshu-features', '功能'],
  ['xingshu-price', '价格'],
  ['xingshu-contact', '联系'],
]

const caseRows = [
  [
    [serum, '翡翠精华', '商品图', '9:16'],
    [city, '云上古城', 'TVC', '16:9'],
    [portrait, '银发少女', '仿真人剧', '9:16'],
    [lipstick, '暗红唇膏', '商品图', '9:16'],
    [earbuds, '无线耳机', '商品图', '3:4'],
  ],
  [
    [presenter, '通勤口播', '口播', '16:9'],
    [jewelry, '平安扣', 'TVC', '9:16'],
    [tea, '琥珀茶饮', '商品图', '3:4'],
    [serum, '翡翠精华', '商品图', '9:16'],
    [city, '古城夜景', 'TVC', '16:9'],
  ],
  [
    [lipstick, '唇膏特写', '商品图', '9:16'],
    [earbuds, '耳机悬浮', '商品图', '3:4'],
    [portrait, '机甲肩甲', '仿真人剧', '9:16'],
    [presenter, '口播近景', '口播', '16:9'],
    [tea, '茶饮水花', '商品图', '3:4'],
  ],
]
const metrics = ['累计生成视频', '入驻商家', '日均出片量', '成片可用率']
const capabilities = [
  ['文生视频', '描述商品、画面与镜头，生成电商短片。'],
  ['图生视频', '上传商品参考图，选择模型支持的时长、比例和清晰度。'],
  ['智能口播', '为成片添加可编辑的商品画外音与同步字幕。'],
  ['电商增强', '在工作台添加品牌角标、卖点字幕或背景音乐。'],
  ['视频超分', '未开放'],
]
const plans = [
  { name: '余额计费', headline: '按次', subtitle: '个人试用 · 按需创作', items: ['使用余额生成图片和视频', '确认任务前查看本次报价', '在账户总览查看消耗与充值'] },
  { name: '个人会员', headline: '按档', subtitle: '日常创作 · 作品管理', items: ['按会员档位提供并发额度', '作品容量和保留时长随档位调整', '在线开通 · 未开放'] },
  { name: '企业会员', headline: '企业方案', subtitle: '企业创作 · 专属方案', items: ['专属生成单价', '支持企业加油包', '登录后查看可用套餐'] },
]
const contactChannels = [
  ['微信', 'A1838888_'],
  ['电话', '18331080813'],
  ['邮箱', 'Lishibo789@outlook.com'],
]

async function copyContact(label, value) {
  clearTimeout(contactFeedbackTimer)
  let copied = false
  try {
    await navigator.clipboard.writeText(value)
    copied = true
  } catch {
    // Local network HTTP links may not expose the Clipboard API.
    const field = document.createElement('textarea')
    const activeElement = document.activeElement
    field.value = value
    field.readOnly = true
    field.style.cssText = 'position:fixed;inset:0 auto auto 0;opacity:0;pointer-events:none'
    document.body.append(field)
    field.select()
    try { copied = document.execCommand('copy') } catch { /* Show manual-copy feedback below. */ }
    finally {
      field.remove()
      activeElement?.focus({ preventScroll: true })
    }
  }
  contactFeedback.value = { label, message: copied ? '已复制' : '请手动复制' }
  contactFeedbackTimer = setTimeout(() => { contactFeedback.value = null }, 2500)
}

function goToSection(id) {
  const section = document.getElementById(id)
  if (!section) return
  const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    || document.documentElement.dataset.reducedMotion === 'true'
  section.focus({ preventScroll: true })
  section.scrollIntoView({ behavior: reduceMotion ? 'instant' : 'smooth' })
}
</script>

<template>
  <div ref="landing" class="xingshu-landing">
    <canvas ref="stars" class="landing-stars" aria-hidden="true"></canvas>
    <div class="landing-glow" aria-hidden="true"></div>
    <div class="landing-scroll-progress" aria-hidden="true"></div>

    <header class="landing-header" data-landing-scroll-header>
      <div class="landing-header-inner">
        <a class="landing-brand" href="#xingshu-hero" aria-label="星枢 AI 官网首页" @click.prevent="goToSection('xingshu-hero')">
          <BrandLogo />
        </a>
        <nav class="landing-nav" aria-label="官网导航">
          <a v-for="[id, title] in sections.slice(1)" :key="id" :href="'#' + id" @click.prevent="goToSection(id)">{{ title }}</a>
        </nav>
        <div class="landing-account">
          <button v-if="signedIn" class="landing-button landing-button-try" type="button" @click="emit('enter')">进入工作台</button>
          <template v-else>
            <button ref="loginButton" class="landing-login" type="button" @click="emit('enter')">登录</button>
            <button class="landing-button landing-button-try" type="button" @click="emit('register')">免费试用</button>
          </template>
        </div>
      </div>
    </header>

    <nav class="landing-dots" aria-label="首页章节">
      <a v-for="[id, title] in sections" :key="id" :href="'#' + id" :data-landing-dot="id"
        :aria-current="id === 'xingshu-hero' ? 'location' : undefined" @click.prevent="goToSection(id)">
        <span>{{ title }}</span><i aria-hidden="true"></i>
      </a>
    </nav>

    <main>
      <section id="xingshu-hero" ref="hero" class="landing-scene landing-hero" tabindex="-1" aria-labelledby="xingshu-hero-title">
        <img class="landing-background" data-landing-parallax=".18" :src="heroImage" alt="" fetchpriority="high" />
        <svg class="landing-orbit" viewBox="0 0 600 600" fill="none" aria-hidden="true">
          <g>
            <circle cx="300" cy="300" r="292" stroke="#7896ff" stroke-opacity=".20" stroke-width=".8" />
            <circle cx="300" cy="300" r="286" stroke="#3fe0ff" stroke-opacity=".18" stroke-width=".6" stroke-dasharray="1 12" />
            <path d="M300 8v18M300 574v18M8 300h18M574 300h18M96 96l12 12M492 492l12 12M504 96l-12 12M108 492l-12 12"
              stroke="#bed2ff" stroke-opacity=".35" stroke-width=".8" />
          </g>
          <g>
            <circle cx="300" cy="300" r="246" stroke="#9682ff" stroke-opacity=".16" stroke-width=".8" stroke-dasharray="26 18" />
            <circle cx="300" cy="300" r="212" stroke="#3fe0ff" stroke-opacity=".12" stroke-width="1.2" stroke-dasharray="2 22" />
          </g>
          <g>
            <circle cx="300" cy="300" r="168" stroke="#d2dcff" stroke-opacity=".10" stroke-width=".7" />
            <circle cx="300" cy="300" r="120" stroke="#3fe0ff" stroke-opacity=".10" stroke-width=".7" stroke-dasharray="4 10" />
          </g>
        </svg>
        <div class="landing-hero-content">
          <span class="landing-eyebrow">AI COMMERCE FILM ENGINE</span>
          <h1 id="xingshu-hero-title">
            <span class="landing-title-line"><span>以 AI 为笔</span></span>
            <span class="landing-title-line"><span class="landing-hero-gradient">重塑电商影像</span></span>
          </h1>
          <p>从一句提示词开始，制作商品图与电商短视频。<br />在工作台生成素材，为成片加入商品口播、配乐和品牌角标。</p>
          <div class="landing-actions">
            <button class="landing-button landing-button-primary" type="button" @click="emit('enter')">开始创作</button>
            <a class="landing-button landing-button-quiet" href="#xingshu-cases" @click.prevent="goToSection('xingshu-cases')">观看作品</a>
          </div>
        </div>
        <div class="landing-hero-meta">
          <span>商品图 · 电商短视频 · 智能口播</span>
          <a href="#xingshu-cases" aria-label="向下浏览作品" @click.prevent="goToSection('xingshu-cases')">
            SCROLL<i aria-hidden="true"></i>
          </a>
        </div>
      </section>

      <section id="xingshu-cases" class="landing-scene landing-cases" tabindex="-1" aria-labelledby="xingshu-cases-title">
        <img class="landing-background" data-landing-parallax=".10" :src="casesImage" alt="" loading="lazy" decoding="async" />
        <header class="landing-section-head">
          <div>
            <span class="landing-eyebrow">SELECTED WORKS</span>
            <h2 id="xingshu-cases-title" data-landing-reveal>万物，皆可<em>入镜</em></h2>
          </div>
          <div data-landing-reveal style="--landing-reveal-delay: .12s">
            <p>商品特写、品牌画面与视频分镜。<br />不同画幅，适配不同投放场景。</p>
            <button class="landing-case-control" type="button" @click="casesPaused = !casesPaused">
              {{ casesPaused ? '继续滚动' : '暂停滚动' }}
            </button>
          </div>
        </header>
        <div class="landing-case-wall" :class="{ 'landing-case-wall-paused': casesPaused }">
          <div v-for="(row, index) in caseRows" :key="index" class="landing-case-strip">
            <div v-for="copy in 4" :key="copy" class="landing-case-group" :aria-hidden="copy !== 1 || undefined">
              <figure v-for="[image, title, tag, ratio] in row" :key="title" class="landing-case" :style="{ aspectRatio: ratio.replace(':', '/') }">
                <img :src="image" alt="" loading="lazy" decoding="async" />
                <span class="landing-case-tag">{{ tag }}</span>
                <figcaption><strong>{{ title }}</strong><span>{{ ratio }}</span></figcaption>
              </figure>
            </div>
          </div>
        </div>
      </section>

      <section id="xingshu-data" class="landing-scene landing-data" tabindex="-1" aria-labelledby="xingshu-data-title">
        <div class="landing-data-ring" data-landing-parallax=".06">
          <img :src="dataImage" alt="" loading="lazy" decoding="async" />
        </div>
        <div class="landing-section-head">
          <span class="landing-eyebrow">BY THE NUMBERS</span>
          <h2 id="xingshu-data-title" data-landing-reveal>数字，自成<em>星河</em></h2>
        </div>
        <div class="landing-data-grid">
          <div v-for="(metric, index) in metrics" :key="metric" class="landing-metric" data-landing-reveal
            :style="{ '--landing-reveal-delay': (index * .12) + 's' }">
            <strong aria-hidden="true">—</strong><span>{{ metric }}</span>
          </div>
        </div>
        <p class="landing-section-note">平台统计 · 未开放。登录后可在账户总览查看自己的创作数据。</p>
      </section>

      <section id="xingshu-features" class="landing-scene landing-features" tabindex="-1" aria-labelledby="xingshu-features-title">
        <img class="landing-background" data-landing-parallax=".12" :src="featuresImage" alt="" loading="lazy" decoding="async" />
        <div class="landing-feature-layout">
          <div class="landing-section-head">
            <span class="landing-eyebrow">CAPABILITY</span>
            <h2 id="xingshu-features-title" data-landing-reveal>一条链路<br />走完<em>整支片子</em></h2>
            <p data-landing-reveal>从提示词到成片，在工作台中生成、精修并管理电商素材。</p>
            <a class="landing-inline-link" href="#xingshu-price" data-landing-reveal @click.prevent="goToSection('xingshu-price')">查看计费方式 <span aria-hidden="true">→</span></a>
          </div>
          <ol class="landing-capabilities">
            <li v-for="([name, description], index) in capabilities" :key="name" data-landing-reveal
              :style="{ '--landing-reveal-delay': (index * .12) + 's' }">
              <span class="landing-capability-index" aria-hidden="true">{{ String(index + 1).padStart(2, '0') }}</span>
              <strong>{{ name }}</strong><span>{{ description }}</span>
            </li>
          </ol>
        </div>
      </section>

      <section id="xingshu-price" class="landing-scene landing-price" tabindex="-1" aria-labelledby="xingshu-price-title">
        <img class="landing-background" data-landing-parallax=".10" :src="priceImage" alt="" loading="lazy" decoding="async" />
        <div class="landing-section-head">
          <span class="landing-eyebrow">PRICING</span>
          <h2 id="xingshu-price-title" data-landing-reveal>选一条<em>航道</em></h2>
          <p data-landing-reveal>生成费用随模型与规格变化。<br />登录后可查看账户可用的余额与会员方案。</p>
        </div>
        <div class="landing-plans">
          <article v-for="(plan, index) in plans" :key="plan.name" data-landing-reveal
            :style="{ '--landing-reveal-delay': (index * .12) + 's' }">
            <h3>{{ plan.name }}</h3>
            <p>{{ plan.subtitle }}</p>
            <strong>{{ plan.headline }}</strong>
            <ul><li v-for="item in plan.items" :key="item">{{ item }}</li></ul>
            <button class="landing-plan-action" type="button" @click="emit('enter')">{{ signedIn ? '进入工作台' : '登录查看' }} <span aria-hidden="true">→</span></button>
          </article>
        </div>
        <p class="landing-section-note">每次生成的费用以提交前显示的报价为准。</p>
      </section>

      <section id="xingshu-contact" class="landing-scene landing-contact" tabindex="-1" aria-labelledby="xingshu-contact-title">
        <img class="landing-background" data-landing-parallax=".08" :src="contactImage" alt="" loading="lazy" decoding="async" />
        <div class="landing-contact-layout">
          <div class="landing-section-head">
            <span class="landing-eyebrow"><span>陆</span> TALK TO US</span>
            <h2 id="xingshu-contact-title" data-landing-reveal>还有什么<em>想问的</em>？</h2>
            <p data-landing-reveal>加一位懂业务的顾问，比看一百页文档更快。<br />我们可以先帮你跑一条成片，再谈合作。</p>
            <div class="landing-contact-channels" data-landing-reveal>
              <button v-for="[label, value] in contactChannels" :key="label" type="button"
                :aria-label="'复制' + label + '：' + value" @click="copyContact(label, value)">
                <span class="landing-contact-label">{{ label }}</span>
                <span class="landing-contact-value">{{ value }}</span>
                <span class="landing-contact-copy">{{ contactFeedback?.label === label ? contactFeedback.message : '点击复制' }}</span>
              </button>
            </div>
            <span class="landing-contact-status" role="status">{{ contactFeedback ? contactFeedback.label + (contactFeedback.message === '已复制' ? '已复制' : '复制失败，请手动复制联系方式') : '' }}</span>
          </div>
          <figure class="landing-contact-qr" data-landing-reveal>
            <div class="landing-contact-qr-frame"><img :src="advisorQr" alt="顾问微信二维码，微信号 A1838888_" width="698" height="697" loading="lazy" decoding="async" /></div>
            <figcaption><strong>扫码添加顾问</strong><span>备注「短视频」优先通过</span></figcaption>
          </figure>
        </div>
      </section>
    </main>

    <footer class="landing-footer">
      <span>星枢 AI · XINGSHU STUDIO</span>
      <nav aria-label="页脚导航">
        <a href="#xingshu-hero" @click.prevent="goToSection('xingshu-hero')">回到顶部</a>
        <a href="#xingshu-price" @click.prevent="goToSection('xingshu-price')">价格</a>
        <a href="#xingshu-contact" @click.prevent="goToSection('xingshu-contact')">联系我们</a>
      </nav>
    </footer>
  </div>
</template>

<style scoped src="./public-landing.css"></style>
