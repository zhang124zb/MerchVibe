<script setup>
import { formatBalance } from './balance'
import { computed, ref, useId, watch } from 'vue'
import ComposerSelect from './ComposerSelect.vue'
import Icon from './Icon.vue'
import { brandLimit, captionLimit, draftCommerceCaptions } from './video-commerce'

const props = defineProps({
  commerce: { type: Object, required: true },
  owner: { type: String, default: '' },
  prompt: { type: String, default: '' },
  disabled: Boolean,
  openOnMount: Boolean,
  active: { type: Boolean, default: true },
})
const emit = defineEmits(['login'])
const { imageOnly, draft, options, loading, optionsError, operation, logoError, enabled, validation,
  surcharge, loadOptions, uploadLogo, removeLogo } = props.commerce
const panelId = useId()
const show = ref(enabled.value)
const fileInput = ref(null)
const captionFeedback = ref('')
const styles = computed(() => [
  { value: 'OUTLINE', label: '简洁描边 · 含在字幕中' },
  { value: 'CALLOUT', label: '电商卖点卡' + priceLabel(options.value?.prices.advancedStyle) },
  { value: 'BRAND', label: '品牌色' + priceLabel(options.value?.prices.advancedStyle) },
])
const positions = [
  { value: 'TOP_LEFT', label: '左上角' }, { value: 'TOP_RIGHT', label: '右上角' },
  { value: 'BOTTOM_LEFT', label: '左下角' }, { value: 'BOTTOM_RIGHT', label: '右下角' },
]
const sizes = [
  { value: 'SMALL', label: '小号' }, { value: 'MEDIUM', label: '中号' }, { value: 'LARGE', label: '大号' },
]
const brandStyles = [
  { value: 'BADGE', label: '品牌色底' }, { value: 'LIGHT', label: '浅色底' }, { value: 'DARK', label: '深色底' },
]
const tracks = computed(() => options.value?.musicTracks.map(track => ({ value: track.id, label: track.label })) || [])
const track = computed(() => options.value?.musicTracks.find(item => item.id === draft.musicTrack))

function priceLabel(points) {
  return points ? ' · +' + formatBalance(points) : ' · 免费'
}

function togglePanel() {
  show.value = !show.value
  if (show.value) void loadOptions()
}

function suggestCaptions(explicitOnly = false) {
  const suggestions = draftCommerceCaptions(props.prompt, explicitOnly)
  if (!suggestions.length) {
    if (explicitOnly) return
    captionFeedback.value = '可在创作描述中注明「卖点：…」，或直接填写下方字幕。'
    return
  }
  const used = new Set(draft.captions.map(line => line.trim()).filter(Boolean))
  const available = suggestions.filter(line => !used.has(line))
  let filled = 0
  for (let index = 0; index < draft.captions.length && filled < available.length; index++) {
    if (!draft.captions[index].trim()) draft.captions[index] = available[filled++]
  }
  captionFeedback.value = filled ? '已从创作描述填入 ' + filled + ' 条卖点，可继续编辑。'
    : '已有字幕会保留。清空一条后可以再提取。'
}

function prefillCaptions() {
  if (draft.captionsEnabled && draft.captions.every(line => !line.trim())) suggestCaptions(true)
}

function chooseLogo() {
  if (!props.owner) emit('login')
  else fileInput.value?.click()
}

function uploadSelectedLogo(event) {
  const file = event.target.files[0]
  event.target.value = ''
  void uploadLogo(file)
}

function logoUnavailable(id) {
  if (draft.logo?.id !== id || operation.value) return
  draft.logo = null
  logoError.value = '原 Logo 已不可用，请重新上传。'
}

watch(() => props.owner, () => { captionFeedback.value = '' })
watch(() => props.openOnMount, open => {
  if (open) {
    show.value = true
    void loadOptions()
  }
}, { immediate: true })
</script>

<template>
  <section class="commerce-enhancements" aria-label="电商增强">
    <button type="button" class="commerce-trigger" :aria-expanded="show" :aria-controls="panelId" @click="togglePanel">
      <Icon name="spark" />
      <strong>电商增强</strong>
      <span class="commerce-summary">
        <template v-if="enabled">{{ surcharge == null ? '计算附加费用' : '+' + formatBalance(surcharge) }}</template>
        <template v-else>{{ imageOnly ? '品牌角标' : '字幕、Logo、配乐' }}</template>
      </span>
      <Icon name="down" class="commerce-chevron" />
    </button>
    <div :id="panelId" v-show="show" class="commerce-content">
      <p v-if="loading" class="commerce-note" role="status">正在读取电商增强价格…</p>
      <p v-else-if="optionsError" class="form-error" role="status">
        {{ optionsError }} <button type="button" class="text-btn" @click="loadOptions">重试</button>
        <button v-if="enabled" type="button" class="text-btn" :disabled="disabled || operation" @click="commerce.reset()">清空电商增强</button>
      </p>
      <div v-else-if="options" class="commerce-grid">
        <fieldset v-if="!imageOnly" class="commerce-group" :disabled="disabled">
          <legend>字幕</legend>
          <div class="commerce-toggle">
            <label><input v-model="draft.captionsEnabled" type="checkbox" @change="prefillCaptions"> 自动叠加卖点字幕</label>
            <span>+{{ formatBalance(options.prices.captions) }}</span>
          </div>
          <div v-if="draft.captionsEnabled" class="commerce-fields">
            <div class="commerce-field-heading">
              <span>每条最多 {{ captionLimit }} 个字</span>
              <button type="button" class="text-btn" :disabled="disabled"
                @click="suggestCaptions()">从创作描述提取</button>
            </div>
            <input v-for="(_, index) in draft.captions" :key="index" v-model="draft.captions[index]" type="text"
              :maxlength="captionLimit" :aria-label="'卖点字幕 ' + (index + 1)" :placeholder="'卖点 ' + (index + 1)"
              @keydown.enter.prevent>
            <p v-if="captionFeedback" class="commerce-note" role="status">{{ captionFeedback }}</p>
            <ComposerSelect v-model="draft.captionStyle" variant="field" label="字幕样式" :options="styles" :disabled="disabled" />
            <div class="caption-example" :data-style="draft.captionStyle" aria-label="字幕样式预览">
              <span>{{ draft.captions.find(line => line.trim()) || '卖点字幕预览' }}</span>
            </div>
          </div>
        </fieldset>
        <fieldset class="commerce-group" :disabled="disabled || operation">
          <legend>品牌</legend>
          <div class="commerce-toggle">
            <label><input v-model="draft.brandingEnabled" type="checkbox"> 添加品牌角标</label>
            <span>+{{ formatBalance(options.prices.logo) }}</span>
          </div>
          <div v-if="draft.brandingEnabled" class="commerce-fields">
            <div class="commerce-kind" role="group" aria-label="品牌角标来源">
              <button type="button" :aria-pressed="draft.brandKind === 'text'" @click="draft.brandKind = 'text'">输入品牌名</button>
              <button type="button" :aria-pressed="draft.brandKind === 'image'" @click="draft.brandKind = 'image'">上传 Logo</button>
            </div>
            <template v-if="draft.brandKind === 'text'">
              <input v-model="draft.brandText" type="text" :maxlength="brandLimit"
                aria-label="品牌名称" :placeholder="'品牌名称，最多 ' + brandLimit + ' 个字'" @keydown.enter.prevent>
              <template v-if="imageOnly">
                <ComposerSelect v-model="draft.brandStyle" variant="field" label="文字角标样式" :options="brandStyles"
                  :disabled="disabled || operation" />
                <div class="caption-example brand-example" :data-style="draft.brandStyle" aria-label="文字角标预览">
                  <span>{{ draft.brandText.trim() || '品牌角标' }}</span>
                </div>
              </template>
            </template>
            <template v-else>
              <input ref="fileInput" type="file" accept="image/png,image/jpeg,.png,.jpg,.jpeg" hidden @change="uploadSelectedLogo">
              <div class="commerce-logo">
                <img v-if="draft.logo" :key="draft.logo.id" :src="draft.logo.url" alt="品牌 Logo"
                  :data-logo-id="draft.logo.id" @error="logoUnavailable($event.currentTarget.dataset.logoId)">
                <button type="button" class="secondary-btn" @click="chooseLogo">
                  {{ operation ? '正在处理…' : draft.logo ? '更换图片' : '选择图片' }}
                </button>
                <button v-if="draft.logo" type="button" class="text-btn" @click="removeLogo">移除</button>
              </div>
              <p v-if="logoError" class="form-error" role="status">{{ logoError }}</p>
              <p v-else class="commerce-note">JPG / PNG，最大 5 MiB</p>
            </template>
            <ComposerSelect v-model="draft.logoPosition" variant="field" label="角标位置" :options="positions"
              :disabled="disabled || operation" />
            <ComposerSelect v-model="draft.logoSize" variant="field" label="角标大小" :options="sizes"
              :disabled="disabled || operation" />
          </div>
        </fieldset>
        <fieldset v-if="!imageOnly" class="commerce-group" :disabled="disabled || !tracks.length">
          <legend>配乐</legend>
          <div class="commerce-toggle">
            <label><input v-model="draft.musicEnabled" type="checkbox"> 添加背景音乐</label>
            <span>+{{ formatBalance(options.prices.music) }}</span>
          </div>
          <div v-if="draft.musicEnabled" class="commerce-fields">
            <ComposerSelect v-model="draft.musicTrack" variant="field" label="音乐风格" :options="tracks" :disabled="disabled" />
            <audio v-if="show && active && track" :key="track.id" :src="track.previewUrl" controls preload="none"
              :aria-label="'试听 ' + track.label" />
          </div>
        </fieldset>
        <p v-if="validation" class="form-error commerce-validation" role="status">{{ validation }}</p>
      </div>
    </div>
  </section>
</template>

<style scoped>
.commerce-enhancements { min-width: 0; font-size: 12px; }
.commerce-trigger { display: inline-flex; align-items: center; gap: 7px; max-width: 100%; min-height: 31px; padding: 4px 9px; color: var(--ink); border: 1px solid var(--theme-line); border-radius: 8px; background: var(--theme-surface-raised); }
.commerce-trigger:hover, .commerce-trigger[aria-expanded="true"] { border-color: var(--theme-accent); }
.commerce-trigger > .icon { width: 14px; height: 14px; color: var(--theme-accent); }
.commerce-summary { color: var(--hint); }
.commerce-chevron { transition: transform .15s ease; }
.commerce-trigger[aria-expanded="true"] .commerce-chevron { transform: rotate(180deg); }
.commerce-content { margin-top: 8px; }
.commerce-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(200px, 100%), 1fr)); align-items: start; gap: 9px; }
.commerce-group { min-width: 0; margin: 0; padding: 8px; border: 1px solid var(--theme-line); border-radius: 9px; background: var(--theme-surface); }
.commerce-group legend { color: var(--hint); padding-inline: 4px; }
.commerce-toggle, .commerce-field-heading, .commerce-logo { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 5px 7px; min-width: 0; }
.commerce-toggle label { display: inline-flex; align-items: center; gap: 5px; padding-block: 3px; cursor: pointer; }
.commerce-toggle input { margin: 0; accent-color: var(--theme-accent); }
.commerce-toggle > span { color: var(--theme-accent); white-space: nowrap; }
.commerce-fields { display: grid; gap: 7px; margin-top: 8px; }
.commerce-fields input[type="text"] { width: 100%; min-width: 0; min-height: 31px; border: 1px solid var(--theme-line); border-radius: 6px; padding: 5px 8px; background: var(--theme-surface-raised); color: var(--ink); }
.commerce-fields input[type="text"]:focus { border-color: var(--theme-accent); }
.commerce-fields :deep(.composer-select) { min-width: 0; }
.commerce-fields audio { width: 100%; min-width: 0; height: 34px; }
.commerce-field-heading > span, .commerce-note { color: var(--hint); }
.commerce-note, .commerce-validation { margin: 0; }
.commerce-validation { grid-column: 1 / -1; }
.commerce-kind { display: flex; flex-wrap: wrap; gap: 5px; }
.commerce-kind button { min-height: 28px; padding: 3px 7px; border: 1px solid var(--theme-line); border-radius: 6px; background: var(--theme-surface-raised); }
.commerce-kind button[aria-pressed="true"] { background: var(--theme-tint); border-color: var(--theme-accent); }
.commerce-logo { justify-content: start; }
.commerce-logo img { width: 44px; height: 35px; object-fit: contain; border-radius: 5px; background: var(--theme-surface-raised); }
.caption-example { display: grid; place-items: center; min-height: 45px; padding: 5px; border: 1px solid var(--theme-line); border-radius: 6px; background: linear-gradient(145deg, var(--theme-tint), var(--workspace-bg)); color: #fff; text-align: center; overflow-wrap: anywhere; }
.caption-example span { display: inline-block; font-weight: 700; }
.caption-example[data-style="OUTLINE"] span { text-shadow: 1px 1px #000, -1px -1px #000, -1px 1px #000, 1px -1px #000; }
.caption-example[data-style="CALLOUT"] span { background: #fff; color: #111827; padding: 2px 9px; border-radius: 3px; }
.caption-example[data-style="BRAND"] span { background: #53247e; color: #fff; padding: 2px 9px; border-radius: 3px; }
.brand-example span { padding: 3px 9px; border-radius: 4px; background: rgb(102 55 166 / 90%); }
.brand-example[data-style="LIGHT"] span { background: rgb(251 249 255 / 92%); color: #181428; }
.brand-example[data-style="DARK"] span { background: rgb(20 24 35 / 89%); }
</style>
