<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { assetProjectsPath, mediaReferenceKey } from './asset-library'
import Icon from './Icon.vue'

const props = defineProps({ selected: { type: Object, default: null } })
const emit = defineEmits(['select', 'session-expired'])
const kind = ref(props.selected?.libraryKind === 'PERSON' ? 'PERSON' : 'PRODUCT')
const query = ref('')
const projects = shallowRef([])
const project = shallowRef(null)
const activeId = ref('')
const chosenId = ref('')
const failedImages = shallowRef(new Set())
const listLoading = ref(false)
const detailLoading = ref(false)
const confirming = ref(false)
const listError = ref('')
const detailError = ref('')
const scope = new AbortController()
let listRequest
let detailRequest

const filteredProjects = computed(() => {
  const term = query.value.trim().toLocaleLowerCase()
  return projects.value.filter(item => !term || [item.title, item.code, item.category, ...(item.tags || [])]
    .some(value => String(value || '').toLocaleLowerCase().includes(term)))
})
const images = computed(() => (project.value?.items || []).filter(item => item.type === 'IMAGE' && item.id && item.url))
const chosen = computed(() => images.value.find(item => item.id === chosenId.value))
const roleLabels = { MAIN: '主图', DETAIL: '细节图', FRONT: '正面图', SIDE: '侧面图', BACK: '背面图',
  MULTIVIEW: '多视图', EXPRESSION: '表情图', OTHER: '其他图片' }
const imageRole = item => roleLabels[item.role] || '图片'

function report(reason, target) {
  if (reason.status === 401) emit('session-expired')
  else target.value = reason.message || '暂时无法读取资产，请重试。'
}

async function loadProjects() {
  listRequest?.abort()
  const request = new AbortController()
  listRequest = request
  listLoading.value = true
  listError.value = ''
  try {
    const result = await call(assetProjectsPath + '?kind=' + kind.value, { signal: request.signal })
    if (request.signal.aborted) return
    if (!Array.isArray(result)) throw new Error('暂时无法读取资产列表，请重试。')
    projects.value = result
    const previous = result.find(item => item.id === props.selected?.libraryProjectId)
    if (previous && !activeId.value) void openProject(previous.id)
  } catch (reason) {
    if (!request.signal.aborted) report(reason, listError)
  } finally {
    if (!request.signal.aborted) listLoading.value = false
  }
}

async function openProject(id) {
  if (confirming.value) return
  detailRequest?.abort()
  const request = new AbortController()
  detailRequest = request
  activeId.value = id
  project.value = null
  chosenId.value = ''
  failedImages.value = new Set()
  detailLoading.value = true
  detailError.value = ''
  try {
    const result = await call(assetProjectsPath + '/' + encodeURIComponent(id), { signal: request.signal })
    if (request.signal.aborted) return
    if (result?.id !== id || !Array.isArray(result.items)) throw new Error('暂时无法读取资产图片，请重试。')
    project.value = result
    if (id === props.selected?.libraryProjectId
      && result.items.some(item => item.id === props.selected?.libraryItemId && item.type === 'IMAGE')) {
      chosenId.value = props.selected.libraryItemId
    }
  } catch (reason) {
    if (!request.signal.aborted) report(reason, detailError)
  } finally {
    if (!request.signal.aborted) detailLoading.value = false
  }
}

function unavailable(item) {
  if (!images.value.some(image => image.id === item.id)) return
  failedImages.value = new Set([...failedImages.value, item.id])
  if (chosenId.value === item.id) chosenId.value = ''
}

async function confirmSelection() {
  const selected = chosen.value
  const id = activeId.value
  if (!selected || confirming.value || failedImages.value.has(selected.id)) return
  confirming.value = true
  detailError.value = ''
  try {
    const latest = await call(assetProjectsPath + '/' + encodeURIComponent(id), { signal: scope.signal })
    if (scope.signal.aborted) return
    if (latest?.id !== id || !Array.isArray(latest.items)) throw new Error('暂时无法确认资产状态，请重试。')
    const item = latest.items.find(entry => entry.id === selected.id && entry.type === 'IMAGE' && entry.url
      && mediaReferenceKey(entry) === mediaReferenceKey(selected))
    project.value = latest
    if (!item) {
      chosenId.value = ''
      detailError.value = '已选图片已不可用，请重新选择。'
      return
    }
    emit('select', { item, project: latest })
  } catch (reason) {
    if (scope.signal.aborted) return
    if (reason.status === 404) {
      projects.value = projects.value.filter(item => item.id !== id)
      project.value = null
      chosenId.value = ''
      detailError.value = '该资产已不可用，请选择其他资产。'
    } else report(reason, detailError)
  } finally {
    if (!scope.signal.aborted) confirming.value = false
  }
}

watch(kind, () => {
  detailRequest?.abort()
  projects.value = []
  project.value = null
  activeId.value = ''
  chosenId.value = ''
  failedImages.value = new Set()
  detailLoading.value = false
  detailError.value = ''
  void loadProjects()
}, { immediate: true })

onBeforeUnmount(() => {
  scope.abort()
  listRequest?.abort()
  detailRequest?.abort()
})
</script>

<template>
  <section class="asset-reference-picker" aria-label="选择资产参考图" :aria-busy="confirming">
    <div class="asset-reference-toolbar">
      <div class="asset-reference-tabs" role="group" aria-label="资产类型">
        <button v-for="[value, label] in [['PRODUCT', '产品资产'], ['PERSON', '人物资产']]" :key="value"
          type="button" class="category-tab" :class="{ active: kind === value }" :aria-pressed="kind === value"
          :disabled="confirming" @click="kind = value">{{ label }}</button>
      </div>
      <input v-model="query" type="search" aria-label="搜索资产" placeholder="搜索资产名称、SKU 或标签" :disabled="confirming">
    </div>
    <div class="asset-reference-body">
      <div class="asset-reference-projects" role="group" aria-label="资产项目" :aria-busy="listLoading">
        <p v-if="listError" class="form-error" role="alert">{{ listError }}
          <button type="button" class="text-btn" @click="loadProjects">重试</button>
        </p>
        <p v-else-if="listLoading" class="asset-reference-empty" role="status">正在读取资产…</p>
        <p v-else-if="!filteredProjects.length" class="asset-reference-empty">
          {{ query.trim() ? '没有符合条件的资产。' : kind === 'PERSON' ? '暂时没有人物资产。' : '暂时没有产品资产。' }}
        </p>
        <button v-for="entry in filteredProjects" v-else :key="entry.id" type="button" class="asset-reference-project"
          :aria-pressed="activeId === entry.id" :disabled="confirming" @click="openProject(entry.id)">
          <strong>{{ entry.title }}</strong>
          <small v-if="entry.category || entry.code">{{ [entry.category, entry.code].filter(Boolean).join(' · ') }}</small>
        </button>
      </div>
      <div class="asset-reference-media" :aria-busy="detailLoading">
        <h3 v-if="project">{{ project.title }}</h3>
        <p v-if="detailError" class="form-error" role="alert">{{ detailError }}
          <button v-if="activeId" type="button" class="text-btn" :disabled="confirming" @click="openProject(activeId)">重试</button>
        </p>
        <p v-if="detailLoading" class="asset-reference-empty" role="status">正在读取图片…</p>
        <p v-else-if="!activeId" class="asset-reference-empty">选择一个资产，查看可用图片。</p>
        <p v-else-if="project && !images.length" class="asset-reference-empty">这个资产暂时没有图片。</p>
        <div v-else-if="project" class="asset-reference-grid" role="group" aria-label="资产图片">
          <button v-for="item in images" :key="item.id" type="button" class="asset-reference-image"
            :aria-label="imageRole(item) + (item.label ? ' · ' + item.label : '')"
            :aria-pressed="chosenId === item.id" :disabled="confirming || failedImages.has(item.id)"
            @click="chosenId = item.id; detailError = ''">
            <span class="asset-reference-thumbnail">
              <img v-if="!failedImages.has(item.id)" :src="item.url" alt="" loading="lazy" decoding="async"
                @error="unavailable(item)">
              <span v-else class="asset-reference-unavailable"><Icon name="image" />图片暂不可用</span>
              <span v-if="chosenId === item.id" class="asset-reference-check" aria-hidden="true"><Icon name="check" /></span>
            </span>
            <span class="asset-reference-image-label">{{ item.label || imageRole(item) }}</span>
            <small v-if="item.label">{{ imageRole(item) }}</small>
          </button>
        </div>
      </div>
    </div>
    <footer class="asset-reference-footer">
      <span role="status">{{ chosen ? '已选 1 张图片' : '请选择一张图片作为参考图' }}</span>
      <button type="button" class="primary-btn" :disabled="!chosen || confirming || detailLoading"
        @click="confirmSelection">{{ confirming ? '确认中…' : '使用所选图片' }}</button>
    </footer>
  </section>
</template>

<style scoped>
.asset-reference-picker {
  --theme-accent: #b69cff;
  --theme-line: var(--button-line);
  --theme-surface: #130d20;
  --theme-surface-raised: #21182f;
  display: grid; min-width: 0; gap: 14px;
}
.asset-reference-toolbar, .asset-reference-tabs, .asset-reference-footer { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.asset-reference-toolbar { justify-content: space-between; }
.asset-reference-toolbar input { flex: 1 1 220px; min-width: 0; min-height: 38px; padding: 8px 11px; border: 1px solid var(--theme-line); border-radius: 9px; background: var(--theme-surface-raised); }
.asset-reference-toolbar input::placeholder { color: var(--hint); }
.asset-reference-toolbar input:focus-visible { outline-color: var(--theme-accent); }
.asset-reference-tabs { flex: none; }
.asset-reference-body { display: grid; grid-template-columns: minmax(150px, 1fr) minmax(0, 2fr); min-height: 290px; max-height: 55svh; overflow: hidden; border: 1px solid var(--theme-line); border-radius: 12px; background: var(--theme-surface); }
.asset-reference-projects, .asset-reference-media { min-width: 0; overflow-y: auto; padding: 10px; scrollbar-gutter: stable; }
.asset-reference-projects { display: flex; flex-direction: column; gap: 6px; border-inline-end: 1px solid var(--theme-line); }
.asset-reference-project { display: grid; gap: 5px; min-width: 0; padding: 12px 10px; border: 1px solid transparent; border-radius: 9px; color: var(--ink); background: transparent; text-align: start; overflow-wrap: anywhere; }
.asset-reference-project[aria-pressed="true"] { border-color: var(--theme-accent); background: var(--theme-surface-raised); }
.asset-reference-project:hover { background: var(--theme-surface-raised); }
.asset-reference-project small, .asset-reference-image small, .asset-reference-footer > span, .asset-reference-empty { color: var(--hint); font-size: 12px; line-height: 1.6; }
.asset-reference-media h3 { margin: 2px 0 12px; color: var(--ink); font-size: 15px; overflow-wrap: anywhere; }
.asset-reference-empty { margin: 10px 4px; }
.asset-reference-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(106px, 1fr)); gap: 8px; }
.asset-reference-image { display: grid; align-content: start; gap: 5px; min-width: 0; padding: 6px; border: 1px solid var(--theme-line); border-radius: 9px; color: var(--ink); background: var(--theme-surface-raised); text-align: start; }
.asset-reference-image[aria-pressed="true"] { border-color: var(--theme-accent); box-shadow: 0 0 0 1px var(--theme-accent); }
.asset-reference-thumbnail { position: relative; display: grid; place-items: center; width: 100%; aspect-ratio: 1; overflow: hidden; border-radius: 5px; background: var(--theme-surface); }
.asset-reference-thumbnail img { display: block; width: 100%; height: 100%; object-fit: contain; }
.asset-reference-image-label { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 12px; }
.asset-reference-check { position: absolute; top: 4px; right: 4px; display: grid; place-items: center; width: 23px; height: 23px; border-radius: 50%; color: var(--ink); background: var(--theme-accent); }
.asset-reference-check .icon { width: 14px; height: 14px; }
.asset-reference-unavailable { display: grid; justify-items: center; gap: 6px; padding: 8px; color: var(--hint); font-size: 11px; }
.asset-reference-unavailable .icon { width: 24px; height: 24px; }
.asset-reference-footer { justify-content: space-between; }
.asset-reference-footer .primary-btn { margin-inline-start: auto; }
.asset-reference-picker .form-error { margin: 5px 0 10px; font-size: 12px; }
@media (max-width: 580px) {
  .asset-reference-toolbar input { flex-basis: 100%; }
  .asset-reference-body { grid-template-columns: minmax(100px, .8fr) minmax(0, 1.3fr); max-height: 50svh; min-height: 260px; }
  .asset-reference-projects, .asset-reference-media { padding: 7px; }
  .asset-reference-project { padding: 10px 6px; }
  .asset-reference-project strong { font-size: 12px; }
  .asset-reference-grid { grid-template-columns: repeat(auto-fill, minmax(90px, 1fr)); gap: 7px; }
}
</style>
