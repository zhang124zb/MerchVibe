<script setup>
import { computed, onUnmounted, ref, useId, watch } from 'vue'
import { call } from './api'
import Icon from './Icon.vue'

const props = defineProps({ owner: { type: String, default: '' }, workbench: Boolean, disabled: Boolean })
const emit = defineEmits(['login', 'sessionExpired', 'busyChange'])
const selectedReference = defineModel({ type: Object, default: null })
const maxImages = 10
const maxBytes = 5 * 1024 * 1024
const collection = '/assets/reference-images'
const imageId = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const hintId = useId()
const input = ref(null)
const images = ref([])
const loading = ref(false)
const operation = ref('')
const listError = ref('')
const error = ref('')
const status = ref('')
const dragging = ref(false)
const remaining = computed(() => maxImages - images.value.length)
const cannotUpload = computed(() => props.disabled || Boolean(props.owner && (loading.value || operation.value || listError.value || !remaining.value)))
const cannotChange = computed(() => props.disabled || loading.value || Boolean(operation.value))
let session

watch([loading, operation], ([pending, action]) => emit('busyChange', pending || Boolean(action)), { immediate: true, flush: 'sync' })
onUnmounted(() => emit('busyChange', false))

function parseImage(result) {
  const id = result?.id
  return typeof id === 'string' && imageId.test(id) ? { id, url: '/api/v1' + collection + '/' + id } : null
}

function showFailure(failure, signal, message) {
  if (signal.aborted) return
  if (failure.status === 401) emit('sessionExpired')
  else message.value = failure.message
}

async function loadImages(signal) {
  loading.value = true
  listError.value = ''
  try {
    const result = await call(collection, { signal })
    if (signal.aborted) return
    if (!Array.isArray(result)) throw new Error('无法读取参考图列表，请重新加载。')
    images.value = result.map(parseImage).filter(Boolean)
    if (selectedReference.value && !selectedReference.value.taskId && !selectedReference.value.libraryProjectId
        && !selectedReference.value.projectId && !images.value.some(image => image.id === selectedReference.value.id)) {
      selectedReference.value = null
      error.value = '已选参考图不再可用，请重新选择。'
    }
  } catch (failure) {
    showFailure(failure, signal, listError)
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

watch(() => props.owner, (owner, _, onCleanup) => {
  images.value = []
  loading.value = false
  operation.value = ''
  listError.value = ''
  error.value = ''
  status.value = ''
  dragging.value = false
  if (!owner) {
    session = null
    return
  }
  const controller = new AbortController()
  session = controller
  onCleanup(() => controller.abort())
  void loadImages(controller.signal)
}, { immediate: true, flush: 'sync' })

function chooseFiles() {
  if (cannotUpload.value) return
  if (!props.owner) emit('login')
  else input.value?.click()
}

function reload() {
  if (session) void loadImages(session.signal)
}

function select(image) {
  if (cannotChange.value) return
  selectedReference.value = selectedReference.value?.id === image.id ? null : image
  error.value = ''
  status.value = selectedReference.value ? '已选中本次使用的参考图。' : '已取消本次参考图。'
}

async function upload(event) {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  await uploadFiles(files)
}

function dragOver(event) {
  if (!props.workbench || !Array.from(event.dataTransfer?.types || []).includes('Files')) return
  event.preventDefault()
  dragging.value = !cannotUpload.value
  event.dataTransfer.dropEffect = cannotUpload.value ? 'none' : 'copy'
}

function dragLeave(event) {
  if (!event.currentTarget.contains(event.relatedTarget)) dragging.value = false
}

function drop(event) {
  if (!props.workbench) return
  event.preventDefault()
  dragging.value = false
  void uploadFiles(Array.from(event.dataTransfer?.files || []))
}

function paste(event) {
  if (!props.workbench) return
  const files = Array.from(event.clipboardData?.files || [])
  if (!files.length) return
  event.preventDefault()
  void uploadFiles(files)
}

async function uploadFiles(files) {
  if (!files.length || cannotUpload.value) return
  if (!props.owner) return emit('login')
  const signal = session?.signal
  if (!signal || signal.aborted) return
  error.value = ''
  status.value = ''
  if (files.length > remaining.value) {
    error.value = `还可以上传 ${remaining.value} 张参考图，请减少选中的文件。`
    return
  }
  if (files.some(file => file.type ? !['image/jpeg', 'image/png'].includes(file.type) : !/\.(jpe?g|png)$/i.test(file.name))) {
    error.value = '请选择 JPG 或 PNG 格式的图片。'
    return
  }
  if (files.some(file => file.size === 0 || file.size > maxBytes)) {
    error.value = '每张参考图须大于 0 字节且不超过 5 MiB。'
    return
  }

  let uploaded = 0
  operation.value = 'upload'
  try {
    for (const file of files) {
      const result = await call(collection, { method: 'POST', body: file, signal })
      if (signal.aborted) return
      const image = parseImage(result)
      if (!image) throw new Error('无法确认上传结果，请查看最新的参考图列表。')
      images.value.unshift(image)
      uploaded += 1
      if (props.workbench && uploaded === 1) selectedReference.value = image
    }
  } catch (failure) {
    showFailure(failure, signal, error)
    if (!signal.aborted && (!failure.status || failure.status === 409)) await loadImages(signal)
  } finally {
    if (!signal.aborted) {
      operation.value = ''
      if (uploaded) status.value = props.workbench
        ? `已上传 ${uploaded} 张参考图，已选中本次使用的图片。` : `已上传 ${uploaded} 张参考图。`
    }
  }
}

async function remove(image) {
  const signal = session?.signal
  if (!signal || signal.aborted || cannotChange.value) return
  operation.value = image.id
  error.value = ''
  status.value = ''
  try {
    await call(collection + '/' + image.id, { method: 'DELETE', signal })
    if (signal.aborted) return
    if (selectedReference.value?.id === image.id) selectedReference.value = null
    images.value = images.value.filter(item => item.id !== image.id)
    status.value = '已删除参考图。'
  } catch (failure) {
    showFailure(failure, signal, error)
    if (!signal.aborted && (!failure.status || failure.status === 404)) await loadImages(signal)
  } finally {
    if (!signal.aborted) operation.value = ''
  }
}
</script>

<template>
  <section class="reference-images" :class="{ 'reference-workbench': workbench, 'reference-dragging': dragging }"
    aria-label="参考图" :aria-busy="loading || Boolean(operation)" :tabindex="workbench ? 0 : undefined"
    @dragover="dragOver" @dragleave="dragLeave" @drop="drop" @paste="paste">
    <input ref="input" type="file" accept="image/jpeg,image/png,.jpg,.jpeg,.png" multiple hidden @change="upload">
    <div class="reference-toolbar">
      <button type="button" class="reference-add" :aria-describedby="hintId"
        :disabled="cannotUpload" @click="chooseFiles">
        <Icon name="image" />
        {{ operation === 'upload' ? '上传中…' : workbench ? '添加参考图' : '上传参考图' }}
      </button>
      <slot name="toolbar" />
      <span v-if="owner && !loading && !listError" class="reference-count" :aria-label="`已上传 ${images.length} 张，最多 ${maxImages} 张`">
        {{ images.length }} / {{ maxImages }}
      </span>
      <span v-else-if="workbench && loading" class="reference-count" role="status">正在读取参考图…</span>
      <span :id="hintId" class="reference-hint">JPG / PNG · 单张最多 5 MiB · {{ workbench ? '可保存 10 张，每次选 1 张生图' : '点击缩略图选择本次使用的商品图' }}</span>
      <button v-if="selectedReference" type="button" class="reference-retry" :disabled="cannotChange" @click="select(selectedReference)">取消选图</button>
    </div>
    <button v-if="workbench" type="button" class="reference-dropzone" :class="{ 'reference-dropzone-active': dragging }"
      :disabled="cannotUpload" :aria-describedby="hintId" @click="chooseFiles">
      <Icon name="image" />
      <strong>{{ operation === 'upload' ? '正在上传参考图…' : dragging ? '松开上传图片' : '点击或拖入参考图' }}</strong>
      <span>也可在此处粘贴图片 · 上传后自动选中</span>
    </button>
    <ul v-if="images.length || (workbench && !loading && !listError)" class="reference-list">
      <li v-for="(image, index) in images" :key="image.id" class="reference-thumb">
        <button type="button" class="reference-pick" :aria-pressed="selectedReference?.id === image.id"
          :aria-label="`第 ${index + 1} 张参考图，用于本次生成`" :disabled="cannotChange"
          @click="select(image)">
          <img :src="image.url" alt="" decoding="async">
          <span v-if="selectedReference?.id === image.id" class="reference-check" aria-hidden="true"><Icon name="check" /></span>
        </button>
        <a class="reference-preview" :href="image.url" target="_blank" rel="noopener"
          :aria-label="`查看第 ${index + 1} 张参考图（新标签页）`" title="查看原图"><Icon name="search" /></a>
        <button type="button" class="reference-remove" :aria-label="`删除第 ${index + 1} 张参考图`"
          title="删除此图" :disabled="cannotChange" @click="remove(image)"><Icon name="close" /></button>
      </li>
      <li v-if="workbench && images.length && remaining > 0 && !loading && !listError" class="reference-plus">
        <button type="button" :aria-describedby="hintId" :disabled="cannotUpload" @click="chooseFiles">
          <span class="reference-plus-mark" aria-hidden="true">＋</span>
          <span>{{ operation === 'upload' ? '上传中…' : '添加参考图' }}</span>
        </button>
      </li>
    </ul>
    <div v-if="listError" class="reference-feedback">
      <span role="alert">{{ listError }}</span>
      <button type="button" class="reference-retry" @click="reload">重新加载</button>
    </div>
    <p v-if="error" class="reference-feedback" role="alert">{{ error }}</p>
    <p :class="workbench ? 'reference-status' : 'sr-only'" role="status">{{ status }}</p>
  </section>
</template>

<style scoped>
.reference-images { min-width: 0; margin: 0 2px 10px; }
.reference-toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 5px 9px; }
.reference-add {
  display: inline-flex; align-items: center; gap: 6px; min-height: 34px; padding: 0 9px;
  border: 1px dashed #77c6d28c; border-radius: 9px; background: #76e8ee0c; color: #e0faff;
  font-size: 12px; white-space: nowrap;
}
.reference-add .icon { width: 15px; height: 15px; color: #9ce7eb; }
.reference-add:hover:not(:disabled) { border-color: #88e9ec; background: #76e8ee24; }
.reference-add:disabled { opacity: .6; }
.reference-hint, .reference-count { color: #bcc8d6; font-size: 11px; line-height: 1.5; }
.reference-count { font-variant-numeric: tabular-nums; }
.reference-list { display: flex; flex-wrap: wrap; gap: 8px; padding: 0; margin: 9px 0 0; list-style: none; }
.reference-thumb { width: 69px; height: 69px; position: relative; }
.reference-pick {
  display: grid; place-items: center; width: 100%; height: 100%; padding: 0; border: 1px solid #90d0e362;
  border-radius: 9px; overflow: hidden; background: #121c29; box-sizing: border-box;
}
.reference-pick:hover { border-color: #8cecf2; }
.reference-pick[aria-pressed="true"] { border: 2px solid #8cecf2; }
.reference-thumb img { width: 100%; height: 100%; object-fit: cover; }
.reference-remove, .reference-preview, .reference-check {
  position: absolute; right: 4px; width: 25px; height: 25px; padding: 0; display: grid; place-items: center;
  color: #f4f7fa; border: 1px solid #b6ced052; border-radius: 7px; background: #0b1626eb;
}
.reference-remove { top: 4px; }
.reference-preview { bottom: 4px; }
.reference-preview:hover { color: #a9edf7; border-color: #a9edf7; }
.reference-check { bottom: 4px; left: 4px; color: #051c26; background: #8cecf2; pointer-events: none; }
.reference-remove:hover:not(:disabled) { background: #54263b; border-color: #e2a9b8; }
.reference-remove:disabled { opacity: .65; }
.reference-remove .icon, .reference-preview .icon, .reference-check .icon { width: 13px; height: 13px; }
.reference-feedback { display: flex; flex-wrap: wrap; align-items: baseline; gap: 6px; margin: 6px 0 0; color: #ffc4ce; font-size: 12px; }
.reference-retry { border: 0; padding: 2px 3px; background: transparent; color: #a9edf7; text-decoration: underline; }

.reference-workbench { margin: 0; }
.reference-dropzone {
  display: grid; justify-items: center; gap: 6px; width: 100%; min-height: 116px; margin-top: 10px; padding: 14px 8px;
  border: 1px dashed var(--theme-line); border-radius: 10px; background: var(--theme-surface-raised);
  color: var(--hint); text-align: center;
}
.reference-dropzone .icon { width: 23px; height: 23px; color: var(--workbench-accent,var(--theme-accent)); }
.reference-dropzone strong { color: var(--ink); font-size: 13px; font-weight: 500; }
.reference-dropzone span, .reference-status { font-size: 11px; line-height: 1.6; }
.reference-dropzone-active, .reference-dropzone:enabled:hover {
  border-color: var(--workbench-accent,var(--theme-accent)); background: var(--workbench-tint,var(--theme-surface-raised));
}
.reference-dropzone:disabled { opacity: .6; }
.reference-workbench:focus-visible { outline: 2px solid var(--workbench-accent,var(--theme-accent)); outline-offset: 4px; border-radius: 9px; }
.reference-status { margin: 8px 0 0; color: var(--workbench-accent,var(--theme-accent)); }
.reference-status:empty { display: none; }
.reference-workbench .reference-toolbar { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 7px 8px; }
.reference-workbench .reference-toolbar > button { min-width: 0; justify-content: center; }
.reference-workbench .reference-toolbar > button:not(.reference-retry) { min-height: 36px; white-space: normal; }
.reference-workbench .reference-add {
  padding: 4px 5px; border-style: solid; border-color: var(--theme-line);
  background: var(--button-surface,var(--theme-surface-raised)); color: var(--ink);
}
.reference-workbench .reference-add .icon, .reference-workbench .reference-retry { color: var(--workbench-accent,var(--theme-accent)); }
.reference-workbench .reference-hint { grid-column: 1 / -1; order: 1; color: var(--hint); }
.reference-workbench .reference-count { color: var(--hint); }
.reference-workbench .reference-toolbar .reference-retry { justify-self: end; padding: 0; }
.reference-workbench .reference-list { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 8px; margin-top: 11px; }
.reference-workbench .reference-thumb, .reference-plus { width: 100%; height: auto; min-width: 0; aspect-ratio: 4 / 5; }
.reference-workbench .reference-pick { position: absolute; inset: 0; border-color: var(--theme-line); background: var(--theme-surface-raised); }
.reference-workbench .reference-check { color: #181227; background: var(--workbench-accent,var(--theme-accent)); }
.reference-workbench .reference-pick[aria-pressed="true"] { border-color: var(--workbench-accent,var(--theme-accent)); }
.reference-plus { display: flex; border-radius: 9px; background: var(--theme-surface-raised); }
.reference-plus button {
  display: grid; place-content: center; justify-items: center; align-content: center; gap: 6px; width: 100%;
  padding: 7px 4px; border: 1px dashed var(--theme-line); border-radius: inherit; background: transparent;
  color: var(--hint); font-size: 11px; text-align: center;
}
.reference-plus-mark { font-size: 23px; line-height: 1; }
.reference-workbench :is(.reference-add,.reference-pick,.reference-plus button):enabled:hover {
  border-color: var(--workbench-accent,var(--theme-accent));
  background-color: var(--workbench-tint,var(--theme-surface-raised));
  color: var(--ink);
}
.reference-plus button:disabled { opacity: .6; }
@media (hover: hover) {
  .reference-workbench .reference-thumb:not(:hover,:focus-within) :is(.reference-remove,.reference-preview) { opacity: 0; }
}
@media (max-width: 630px) {
  .reference-add { min-height: 40px; }
  .reference-workbench .reference-toolbar > button:not(.reference-retry) { min-height: 40px; }
}
</style>
