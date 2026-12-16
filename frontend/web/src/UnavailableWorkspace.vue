<script setup>
import { computed } from 'vue'

const props = defineProps({ view: { type: String, required: true } })
defineEmits(['navigate'])

const tables = {
  assets: { title: '产品资产', action: '新建产品资产', columns: ['封面', '资产名称', '分类', '更新时间', '操作'], detail: '产品资料' },
  people: { title: '人物资产', action: '新建人物资产', columns: ['头像', '资产名称', '分类', '更新时间', '操作'], detail: '人物资料' },
  invoices: { title: '发票管理', action: '申请开票', columns: ['申请单号', '发票类型', '金额', '状态', '申请时间', '操作'], search: '搜索发票申请单号' },
  team: { title: '团队管理', action: '邀请成员', columns: ['成员', '角色', '状态', '加入时间', '操作'], search: '搜索成员名称或邮箱' },
  'upscale-records': { title: '超分记录', columns: ['文件', '文件与参数', '状态', '提交时间', '操作'], search: '搜索文件名或任务 ID' },
}
const assetView = computed(() => ['assets', 'people'].includes(props.view))
const upscale = computed(() => ['upscale', 'image-upscale'].includes(props.view))
const current = computed(() => tables[props.view])
</script>

<template>
  <section v-if="view === 'canvas'" class="reference-wrap" aria-labelledby="canvas-unavailable-title">
    <header class="reference-page-heading">
      <h1 id="canvas-unavailable-title">无限画布 <span class="availability-label">未开放</span></h1>
    </header>
    <div class="reference-panel">
      <p>已有画布项目已保留。当前可以在资产库管理图片和视频素材。</p>
      <button type="button" class="secondary-btn" @click="$emit('navigate', 'assets')">前往资产库</button>
    </div>
  </section>
  <section v-else-if="upscale" aria-label="超分工作台" class="reference-upscale">
    <header class="reference-workbar">
      <span class="availability-label">未开放</span>
      <button type="button" class="secondary-btn" @click="$emit('navigate', 'upscale-records')">历史记录</button>
    </header>
    <div class="reference-wrap reference-upscale-layout">
      <div class="reference-panel reference-upscale-controls">
        <nav class="reference-tabs" aria-label="超分类型">
          <button v-for="[id, name] in [['upscale','视频超分'],['image-upscale','图片超分']]" :key="id"
            type="button" :aria-pressed="view === id" @click="$emit('navigate', id)">{{ name }}</button>
        </nav>
        <button type="button" class="reference-upload" disabled>↑<span>上传{{ view === 'upscale' ? '视频' : '图片' }} · 未开放</span></button>
        <fieldset disabled>
          <legend>目标分辨率</legend>
          <div class="reference-tabs"><button v-for="quality in ['1080P', '2K', '4K']" :key="quality" type="button">{{ quality }}</button></div>
        </fieldset>
        <div class="reference-comparison"><div>原片</div><div>修复后</div></div>
        <footer><span>预计费用 —</span><button type="button" class="primary-btn" disabled>开始超分 · 未开放</button></footer>
      </div>
      <div class="reference-panel reference-upscale-queue"><h1>任务队列</h1><p>超分功能未开放。</p></div>
    </div>
  </section>

  <section v-else-if="current" class="reference-static-page" :class="{ 'reference-assets-layout': assetView }" :aria-label="current.title">
    <nav v-if="assetView" class="reference-side reference-asset-nav" aria-label="资产库分类">
      <button v-for="[id, label] in [['assets','产品资产'], ['people','人物资产']]" :key="id"
        type="button" :aria-current="view === id ? 'page' : undefined" @click="$emit('navigate', id)">{{ label }}</button>
    </nav>
    <div class="reference-wrap">
      <header class="reference-page-heading">
        <div>
          <button v-if="view === 'upscale-records'" type="button" class="text-btn" @click="$emit('navigate', 'upscale')">返回视频超分</button>
          <h1>{{ current.title }} <span class="availability-label">未开放</span></h1>
        </div>
        <button v-if="current.action" type="button" class="primary-btn" disabled>{{ current.action }} · 未开放</button>
      </header>
      <div v-if="current.search" class="reference-panel reference-filter">
        <select aria-label="状态" disabled><option>全部状态</option></select>
        <input :aria-label="current.search" :placeholder="current.search" disabled>
        <button type="button" class="secondary-btn" disabled>搜索</button>
      </div>
      <div :class="{ 'reference-asset-columns': assetView }">
        <div class="reference-table-shell">
          <table class="reference-table">
            <thead><tr><th v-for="label in current.columns" :key="label" scope="col">{{ label }}</th></tr></thead>
            <tbody><tr><td :colspan="current.columns.length" class="reference-table-empty">功能未开放</td></tr></tbody>
          </table>
        </div>
        <aside v-if="assetView" class="reference-panel reference-asset-detail">
          <h2>{{ current.detail }}</h2><p>未开放</p>
          <button type="button" class="secondary-btn" @click="$emit('navigate', 'canvas')">进入项目画布</button>
        </aside>
      </div>
    </div>
  </section>
</template>
