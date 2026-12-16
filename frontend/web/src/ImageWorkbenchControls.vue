<script setup>
import { formatBalance, sumBalances } from './balance'
import { computed, ref, useId, watch } from 'vue'
import Icon from './Icon.vue'
import OutputSpecSelect from './OutputSpecSelect.vue'
import { imagePriceRange, imageQualities } from './image-specs'
import { gallery, tools } from './content'

const props = defineProps({
  models: { type: Array, required: true },
  modelId: { type: String, default: '' },
  loading: Boolean,
  modelError: { type: String, default: '' },
  emptyModelMessage: { type: String, required: true },
  loggedIn: Boolean,
  referenceAvailable: { type: Boolean, default: true },
  busy: Boolean,
  canGenerate: Boolean,
  status: { type: String, default: '' },
  promptHistory: { type: Array, default: () => [] },
  generationPoints: { type: Number, default: null },
  commercePoints: { type: Number, default: 0 },
  analysisPoints: { type: Number, default: null },
  estimatePending: Boolean,
  estimateError: { type: String, default: '' },
  optimizationEnabled: Boolean,
  optimizationBusy: Boolean,
  optimizationPrice: { type: Number, default: null },
  optimizationError: { type: String, default: '' },
  optimizedPrompt: { type: String, default: '' },
})
const emit = defineEmits(['selectModel', 'retryModels', 'login', 'generate', 'optimize',
  'requestOptimizationPrice', 'dismissOptimization'])
const prompt = defineModel('prompt', { type: String, required: true })
const referenceMode = defineModel('referenceMode', { type: String, required: true })
const ratio = defineModel('ratio', { type: String, required: true })
const quality = defineModel('quality', { type: String, required: true })

const panelId = useId()
const search = ref('')
const scene = ref('')
const promptPicker = ref('')
const promptInput = ref(null)
const draftSuggestion = ref('')
const confirmingOptimization = ref(false)
const scenes = [
  { id: 'main', label: '商品主图', image: gallery[3].image, match: /主图|product shot|packshot|hero shot/i },
  { id: 'white', label: '白底图', image: gallery[3].image, match: /白底|white background/i },
  { id: 'scene', label: '详情页场景图', image: tools[0].image, match: /场景|详情页|lifestyle/i },
  { id: 'model', label: '模特图', image: tools[2].image, match: /模特|服饰|fashion|try.on/i },
  { id: 'poster', label: '海报', image: gallery[0].image, match: /海报|主视觉|poster/i },
]
const tierNames = { BASIC: '基础档', PRO: '专业档', FLAGSHIP: '旗舰档' }
const templates = [
  ['商品主图', gallery[3].prompt],
  ['详情页场景图', tools[0].prompt],
  ['白底图', '为商品拍摄纯白背景主图，均匀布光，保留自然薄阴影。商品完整居中，保持颜色、材质和包装准确，画面无文字与道具。'],
  ['模特图', '生成一张服饰电商模特图。使用自然站姿和柔和棚拍光线，服饰主体清晰，准确保留剪裁、颜色与面料纹理。'],
  ['活动海报', gallery[0].prompt],
]
const selectedModel = computed(() => props.models.find(item => String(item.id) === props.modelId && item.enabled !== false))
const modelCards = computed(() => props.models.filter(model => model.enabled !== false).map(model => {
  const named = scenes.filter(item => item.match.test(model.name || ''))
  return {
    model, scenes: named,
    image: named[0]?.image || gallery[0].image,
    label: named.map(item => item.label).join(' · ') || '通用电商',
  }
}))
const visibleCards = computed(() => {
  const query = search.value.trim().toLocaleLowerCase()
  return modelCards.value.filter(card =>
    (!scene.value || !card.scenes.length || card.scenes.some(item => item.id === scene.value))
      && [card.model.name, tierNames[card.model.tier], card.label].filter(Boolean).join(' ').toLocaleLowerCase().includes(query))
})
const recentPrompts = computed(() => [...new Set(props.promptHistory.filter(value => typeof value === 'string' && value.trim()))].slice(0, 8))
const estimatedTotal = computed(() => props.generationPoints === null || props.commercePoints === null || props.estimateError
  || (referenceMode.value === 'image' && (props.estimatePending || props.analysisPoints === null))
  ? null : sumBalances(props.generationPoints, props.analysisPoints ?? 0, props.commercePoints))

watch(() => props.optimizedPrompt, (value) => { draftSuggestion.value = value }, { immediate: true })
watch([prompt, () => props.optimizationPrice], () => { confirmingOptimization.value = false })
watch(() => props.loggedIn, (loggedIn) => {
  if (!loggedIn) {
    confirmingOptimization.value = false
    promptPicker.value = ''
  }
})

function focusPrompt() {
  promptInput.value?.focus({ preventScroll: true })
}

defineExpose({ focusPrompt })

function usePrompt(value) {
  prompt.value = value
  promptPicker.value = ''
  focusPrompt()
}

function requestOptimization(confirmed = false) {
  if (!props.loggedIn) {
    emit('login')
    return
  }
  if (!prompt.value.trim() || props.optimizationBusy) return
  if (props.optimizationPrice === null) {
    emit('requestOptimizationPrice')
    return
  }
  if (props.optimizationPrice > 0 && !confirmed) {
    confirmingOptimization.value = true
    return
  }
  confirmingOptimization.value = false
  emit('optimize', { prompt: prompt.value.trim(), expectedPoints: props.optimizationPrice })
}

function adoptSuggestion() {
  const suggestion = draftSuggestion.value.trim()
  if (!suggestion) return
  usePrompt(suggestion)
  emit('dismissOptimization')
}

function submitImage() {
  if (props.busy) return
  if (!props.loggedIn) emit('login')
  else if (props.canGenerate) emit('generate')
}
</script>

<template>
  <form class="image-controls" aria-label="图片生成参数" @submit.prevent="submitImage">
    <section class="control-section">
      <div class="control-head"><h2>模型</h2><span v-if="modelCards.length">{{ modelCards.length }} 个模型</span></div>
      <label class="model-search">
        <Icon name="search" />
        <input v-model="search" type="search" autocomplete="off" maxlength="80" aria-label="搜索图片模型"
          placeholder="搜索图片模型" @keydown.enter.prevent>
      </label>
      <div class="scene-list" role="group" aria-label="模型用途">
        <button type="button" class="small-chip" :aria-pressed="!scene" @click="scene = ''">全部</button>
        <button v-for="item in scenes" :key="item.id" type="button" class="small-chip" :aria-pressed="scene === item.id"
          @click="scene = item.id">{{ item.label }}</button>
      </div>
      <p v-if="loading" class="control-note" role="status">正在加载模型…</p>
      <div v-else-if="modelError" class="control-note" role="alert">
        {{ modelError }} <button class="text-btn" type="button" @click="emit('retryModels')">重试</button>
      </div>
      <div v-else-if="visibleCards.length" class="model-cards" role="group" aria-label="选择图片模型">
        <button v-for="card in visibleCards" :key="card.model.id" class="model-card" type="button"
          :aria-pressed="String(card.model.id) === modelId" :disabled="busy" @click="emit('selectModel', card.model)">
          <span class="model-thumb"><img :src="card.image" alt="" loading="lazy"><span>场景示例</span></span>
          <span class="model-copy">
            <strong>{{ card.model.name }}</strong>
            <span>{{ card.label }}</span>
            <span>{{ tierNames[card.model.tier] }}<template v-if="card.model.referenceImageSupported"> · 图生图</template></span>
          </span>
          <span class="model-price">{{ imagePriceRange(card.model) }}<small>/ 张</small></span>
        </button>
      </div>
      <p v-else-if="modelCards.length" class="control-note">当前筛选条件下没有模型。</p>
      <div v-else class="control-note" role="status">
        {{ emptyModelMessage }}
        <slot name="empty-model-action" />
      </div>
    </section>

    <section class="control-section">
      <div class="control-head"><h2>生成方式</h2></div>
      <div class="reference-modes" role="group" aria-label="生成方式">
        <button type="button" :aria-pressed="referenceMode === 'text'" :disabled="busy" @click="referenceMode = 'text'">
          <Icon name="spark" /> 文生图
        </button>
        <button type="button" :aria-pressed="referenceMode === 'image'" :disabled="busy || !referenceAvailable"
          :aria-describedby="!referenceAvailable ? panelId + '-reference-unavailable' : undefined" @click="referenceMode = 'image'">
          <Icon name="image" /> 图生图
        </button>
      </div>
      <p v-if="!referenceAvailable" :id="panelId + '-reference-unavailable'" class="control-note">当前环境暂未开放参考图上传。</p>
      <template v-else-if="referenceMode === 'image'">
        <p v-if="selectedModel && selectedModel.referenceImageSupported !== true" class="control-note" role="status">请选择支持图生图的模型。</p>
        <div class="workbench-references"><slot name="references" /></div>
      </template>
    </section>

    <section class="control-section">
      <div class="control-head"><h2><label :for="panelId + '-prompt'">提示词</label></h2><span>{{ prompt.length }} / 4000</span></div>
      <textarea :id="panelId + '-prompt'" ref="promptInput" v-model="prompt" maxlength="4000" rows="5"
        placeholder="描述商品主体、背景、光线和你想要的构图" />
      <div class="prompt-tools">
        <button class="small-chip" type="button" :aria-expanded="promptPicker === 'templates'"
          @click="promptPicker = promptPicker === 'templates' ? '' : 'templates'">电商模板</button>
        <button class="small-chip" type="button" :aria-expanded="promptPicker === 'history'"
          @click="promptPicker = promptPicker === 'history' ? '' : 'history'">提示词历史</button>
        <button v-if="optimizationEnabled" class="small-chip optimize-button" type="button"
          :disabled="optimizationBusy || !prompt.trim()" @click="requestOptimization()">
          <Icon name="spark" />
          {{ optimizationBusy ? '处理中…' : '提示词优化' }}
          <small v-if="optimizationPrice !== null">{{ formatBalance(optimizationPrice) }}</small>
        </button>
      </div>
      <div v-if="promptPicker === 'templates'" class="prompt-choices">
        <button v-for="[label, value] in templates" :key="label" type="button" class="small-chip" @click="usePrompt(value)">{{ label }}</button>
      </div>
      <div v-if="promptPicker === 'history'" class="prompt-history">
        <button v-for="value in recentPrompts" :key="value" type="button" class="past-prompt" @click="usePrompt(value)">{{ value }}</button>
        <p v-if="!recentPrompts.length" class="control-note">
          {{ loggedIn ? '提交图片生成后，可在这里找到之前的提示词。' : '登录后查看提示词历史。' }}
        </p>
      </div>
      <div v-if="confirmingOptimization" class="optimization-panel">
        <p>本次提示词优化将扣除 {{ formatBalance(optimizationPrice) }}。</p>
        <div class="optimization-actions">
          <button class="secondary-btn" type="button" @click="confirmingOptimization = false">取消</button>
          <button class="primary-btn" type="button" @click="requestOptimization(true)">确认优化</button>
        </div>
      </div>
      <p v-if="optimizationError" class="control-note form-error" role="alert">{{ optimizationError }}</p>
      <div v-if="optimizedPrompt" class="optimization-panel">
        <label :for="panelId + '-suggestion'">优化建议</label>
        <textarea :id="panelId + '-suggestion'" v-model="draftSuggestion" rows="4" maxlength="4000" />
        <div class="optimization-actions">
          <button class="secondary-btn" type="button" @click="emit('dismissOptimization')">舍弃建议</button>
          <button class="primary-btn" type="button" :disabled="!draftSuggestion.trim()" @click="adoptSuggestion">采用建议</button>
        </div>
      </div>
    </section>

    <section class="control-section">
      <div class="control-head"><h2>图片规格</h2></div>
      <OutputSpecSelect v-model:ratio="ratio" v-model:quality="quality" variant="field"
        :ratios="selectedModel?.specs?.ratios || []" :qualities="imageQualities(selectedModel?.specs)"
        :native-ratios="selectedModel?.specs?.nativeRatios"
        :disabled="busy || loading" />
    </section>

    <section v-if="$slots.commerce" class="control-section">
      <slot name="commerce" />
    </section>

    <footer class="controls-footer">
      <div v-if="estimateError || status" class="control-note" role="status">{{ estimateError || status }}</div>
      <div v-if="estimatedTotal !== null && (referenceMode === 'image' || commercePoints > 0)" class="cost-breakdown">
        生图 {{ formatBalance(generationPoints) }}
        <template v-if="referenceMode === 'image'"> · 参考图分析 {{ formatBalance(analysisPoints) }}</template>
        <template v-if="commercePoints > 0"> · 品牌角标 {{ formatBalance(commercePoints) }}</template>
      </div>
      <div class="footer-row">
        <div class="generation-estimate">
          <span>预计扣除</span>
          <strong aria-live="polite">{{ estimatePending ? '计算中…' : formatBalance(estimatedTotal) }}</strong>
        </div>
        <button type="submit" class="submit-image" :disabled="busy || (loggedIn && !canGenerate)">
          <Icon name="spark" /> {{ loggedIn ? '生成图片' : '登录后生成' }}
        </button>
      </div>
    </footer>
  </form>
</template>

<style scoped>
.image-controls {
  min-width: 0;
  align-self: start;
  border: 1px solid var(--theme-line);
  border-radius: 16px;
  background: var(--theme-surface);
}
.control-section { padding: 14px 16px; border-bottom: 1px solid var(--theme-line); }
.control-head { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; margin-bottom: 10px; }
.control-head h2 { margin: 0; font-size: 14px; font-weight: 650; }
.control-head > span, .control-note { color: var(--hint); font-size: 12px; }
.control-note { margin: 6px 0 0; line-height: 1.5; overflow-wrap: anywhere; }
.model-search { display: flex; align-items: center; gap: 8px; border: 1px solid var(--theme-line); padding: 0 10px; border-radius: 9px; background: var(--workspace-bg); }
.model-search:focus-within { border-color: var(--theme-accent); }
.model-search input { width: 100%; min-height: 36px; padding: 0; background: none; border: 0; outline: 0; }
.model-search .icon { width: 16px; height: 16px; color: var(--hint); }
.scene-list, .prompt-tools, .prompt-choices, .optimization-actions { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.small-chip { display: inline-flex; align-items: center; gap: 5px; min-height: 30px; padding: 3px 8px; border: 1px solid var(--theme-line); border-radius: 7px; background: var(--theme-surface-raised); color: var(--ink); font-size: 11px; }
.small-chip:hover:not(:disabled), .small-chip[aria-pressed='true'], .small-chip[aria-expanded='true'] { border-color: var(--theme-accent); background: var(--theme-tint); }
.small-chip:disabled { opacity: .6; }
.small-chip small { color: var(--hint); font-size: inherit; }
.small-chip .icon { width: 13px; height: 13px; color: var(--theme-accent); }
.model-cards { display: grid; gap: 6px; max-height: 230px; margin-top: 10px; padding: 3px; overflow-y: auto; scrollbar-width: thin; }
.model-card {
  min-width: 0; min-height: 65px; display: grid; grid-template-columns: 61px minmax(0, 1fr) auto; gap: 9px; align-items: center;
  border: 1px solid var(--theme-line); border-radius: 9px; background: var(--theme-surface-raised); padding: 5px 7px 5px 5px; text-align: left;
}
.model-card[aria-pressed='true'] { border-color: var(--theme-accent); background: var(--theme-tint); }
.model-card:hover:not(:disabled) { box-shadow: inset 0 0 0 1px var(--theme-accent); }
.model-card:focus-visible { outline-offset: 0; }
.model-thumb { display: block; position: relative; height: 53px; overflow: hidden; border-radius: 5px; }
.model-thumb img { width: 100%; height: 100%; object-fit: cover; }
.model-thumb > span { position: absolute; inset: auto 0 0; padding: 2px 0; background: #0b1319c9; text-align: center; color: #eef7fd; font-size: 9px; }
.model-copy { min-width: 0; display: grid; gap: 3px; }
.model-copy strong, .model-copy span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.model-copy strong { font-size: 12px; }
.model-copy span { color: var(--hint); font-size: 10px; }
.model-price { align-self: center; display: grid; gap: 2px; text-align: right; color: var(--theme-accent); font-weight: 700; }
.model-price small { color: var(--hint); font-size: 9px; font-weight: 500; }
.reference-modes { display: grid; grid-template-columns: 1fr 1fr; gap: 6px; }
.reference-modes button { display: flex; align-items: center; justify-content: center; gap: 6px; min-height: 34px; border: 1px solid var(--theme-line); border-radius: 8px; background: var(--theme-surface-raised); }
.reference-modes button:hover:not(:disabled), .reference-modes button[aria-pressed='true'] { background: var(--theme-tint); border-color: var(--theme-accent); }
.reference-modes .icon { width: 14px; height: 14px; }
.workbench-references { margin-top: 9px; }
textarea { display: block; width: 100%; min-height: 90px; border: 1px solid var(--theme-line); border-radius: 9px; padding: 9px; resize: vertical; background: var(--workspace-bg); line-height: 1.6; }
textarea::placeholder { color: var(--hint); }
.optimize-button { margin-inline-start: auto; }
.prompt-history { display: grid; gap: 4px; margin-top: 8px; max-height: 164px; padding: 3px; overflow-y: auto; scrollbar-width: thin; }
.past-prompt { overflow: hidden; text-align: left; white-space: nowrap; text-overflow: ellipsis; min-height: 29px; padding-inline: 7px; border: 1px solid var(--theme-line); border-radius: 7px; background: var(--theme-surface-raised); }
.past-prompt:hover { border-color: var(--theme-accent); }
.optimization-panel { display: grid; gap: 8px; margin-top: 9px; padding: 9px; border: 1px solid var(--theme-line); border-radius: 8px; background: var(--theme-surface-raised); }
.optimization-panel p, .optimization-actions { margin: 0; }
.optimization-actions { justify-content: flex-end; }
.optimization-actions button { min-height: 28px; }
.cost-breakdown { color: var(--hint); font-size: 11px; }
.controls-footer { position: sticky; z-index: 3; bottom: 0; padding: 12px 16px; border-radius: 0 0 16px 16px; background: var(--theme-surface-raised); box-shadow: 0 -1px var(--theme-line); }
.controls-footer .control-note, .cost-breakdown { margin: 0 0 8px; }
.footer-row { display: flex; align-items: center; justify-content: space-between; gap: 9px; }
.generation-estimate { display: grid; gap: 2px; }
.generation-estimate span { color: var(--hint); font-size: 10px; }
.generation-estimate strong { color: var(--theme-accent); font-size: 18px; line-height: 1.15; }
.submit-image { display: inline-flex; align-items: center; gap: 5px; padding: 0 13px; min-height: 37px; border: 1px solid var(--theme-accent); border-radius: 9px; background: var(--theme-accent); color: #0c111a; font-weight: 700; }
.submit-image .icon { width: 16px; height: 16px; }
.submit-image:hover:not(:disabled) { box-shadow: 0 0 0 3px var(--theme-tint); }
.submit-image:disabled { opacity: .5; }
</style>
