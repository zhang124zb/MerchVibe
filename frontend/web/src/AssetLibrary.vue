<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, useId, watch } from 'vue'
import { call } from './api'
import { assetProjectsPath, mediaReference, mediaReferenceKey } from './asset-library'
import AssetLibraryMedia from './AssetLibraryMedia.vue'

const props = defineProps({
  target: String,
  embedded: Boolean,
  initialKind: { type: String, default: 'PRODUCT' },
})
const emit = defineEmits(['session-expired'])
const instance = useId()
const scope = new AbortController()
const kind = ref(props.initialKind)
const projects = shallowRef([])
const selection = ref([])
const listLoading = ref(false)
const operation = ref('')
const listError = ref('')
const formError = ref('')
const feedback = ref('')
const activeId = ref('')
const mode = ref('')
const editor = ref(null)
const editorBody = ref(null)
const discardDialog = ref(null)
const editorCloseButton = ref(null)
const createButton = ref(null)
const nameField = ref(null)
const pendingItems = shallowRef([])
const removed = shallowRef([])
const roleChanges = ref({})
const storedItems = shallowRef([])
const deleteIds = ref([])
const deleteDialog = ref(null)
const person = computed(() => kind.value === 'PERSON')
const assetTitle = computed(() => person.value ? '人物资产' : '产品资产')
const categories = computed(() => person.value ? ['真人模特', '数字人'] : ['服饰', '美妆', '食品', '3C', '家居', '其他'])
const formTitle = computed(() => (mode.value === 'read' ? '查看' : mode.value === 'edit' ? '编辑' : '新建') + assetTitle.value)
const items = computed(() => [
  ...storedItems.value.filter(item => !removed.value.includes(item.id))
    .map(item => ({ ...item, role: roleChanges.value[item.id] || item.role })),
  ...pendingItems.value,
])
const allSelected = computed(() => projects.value.length > 0 && selection.value.length === projects.value.length)
let listRequest
let formRevision = 0
let editorTrigger = null
let pressedBackdrop = false
const dateFormat = new Intl.DateTimeFormat('zh-CN', { year: 'numeric', month: '2-digit', day: '2-digit' })
const date = value => value ? dateFormat.format(new Date(value)).replaceAll('/', '-') : '—'

function newFields(asset = null) {
  return {
    title: asset?.title || '', category: asset ? asset.category || '' : categories.value[0], code: asset?.code || '',
    tags: (asset?.tags || []).join(', '), description: asset?.description || '', voiceId: asset?.voiceId || '',
  }
}
const form = ref(newFields())
const savedFields = shallowRef({ ...form.value })
const hasUnsavedChanges = computed(() => ['create', 'edit'].includes(mode.value) && (
  pendingItems.value.length > 0 || removed.value.length > 0 || Object.keys(roleChanges.value).length > 0
  || Object.keys(savedFields.value).some(key => savedFields.value[key] !== form.value[key])
))

function report(error, field) {
  if (scope.signal.aborted || error.name === 'AbortError') return
  if (error.status === 401) emit('session-expired')
  else field.value = error.message
}

function callAsset(suffix, options = {}) {
  return call(assetProjectsPath + suffix, { signal: scope.signal, ...options })
}

async function loadProjects() {
  listRequest?.abort()
  const request = new AbortController()
  listRequest = request
  const { signal } = request
  listLoading.value = true
  listError.value = ''
  try {
    const data = await callAsset('?kind=' + kind.value, { signal })
    if (!signal.aborted) projects.value = data
  } catch (error) {
    if (!signal.aborted) report(error, listError)
  } finally {
    if (!signal.aborted) listLoading.value = false
  }
}

function resetMedia() {
  for (const item of pendingItems.value) {
    if (item.file) URL.revokeObjectURL(item.url)
  }
  pendingItems.value = []
  removed.value = []
  roleChanges.value = {}
}

function setForm(nextMode, asset) {
  resetMedia()
  activeId.value = asset?.id || ''
  mode.value = nextMode
  form.value = newFields(asset)
  savedFields.value = { ...form.value }
  storedItems.value = asset?.items || []
  formError.value = ''
}

function resetForm() {
  formRevision++
  setForm('')
}

watch(mode, (next, previous) => {
  if (!next) {
    discardDialog.value?.close()
    editor.value?.close()
    if (previous) {
      const trigger = editorTrigger?.isConnected ? editorTrigger : createButton.value
      trigger?.focus({ preventScroll: true })
      editorTrigger = null
    }
    return
  }
  if (!editor.value?.open) {
    editor.value?.showModal()
    if (editorBody.value) editorBody.value.scrollTop = 0
  }
  if (next === 'read') editorCloseButton.value?.focus({ preventScroll: true })
  else if (previous !== 'create') nameField.value?.focus({ preventScroll: true })
}, { flush: 'post' })

function requestEditorClose() {
  if (operation.value) return
  if (hasUnsavedChanges.value) {
    if (!discardDialog.value?.open) discardDialog.value?.showModal()
    return
  }
  resetForm()
}

function onBackdrop(event) {
  if (event.target !== editor.value) return false
  const bounds = editor.value.getBoundingClientRect()
  return event.clientX < bounds.left || event.clientX > bounds.right
    || event.clientY < bounds.top || event.clientY > bounds.bottom
}

function closeFromBackdrop(event) {
  if (pressedBackdrop && onBackdrop(event)) requestEditorClose()
  pressedBackdrop = false
}

function changeKind(next) {
  if (kind.value === next || operation.value) return
  kind.value = next
}

watch(kind, () => {
  resetForm()
  selection.value = []
  projects.value = []
  feedback.value = ''
  void loadProjects()
}, { immediate: true })
watch(() => props.initialKind, next => { kind.value = next })

async function openProject(id, nextMode, trigger = null) {
  if (operation.value) return
  const revision = ++formRevision
  operation.value = 'load'
  formError.value = ''
  try {
    const asset = await callAsset('/' + encodeURIComponent(id))
    if (scope.signal.aborted) return
    if (asset.kind && asset.kind !== kind.value) {
      kind.value = asset.kind
      await nextTick()
    } else if (revision !== formRevision) return
    editorTrigger = trigger
    setForm(nextMode, asset)
  } catch (error) {
    report(error, listError)
  } finally {
    operation.value = ''
  }
}

watch(() => props.target, target => {
  if (target) void openProject(target, 'read')
}, { immediate: true })

function startNew() {
  editorTrigger = createButton.value
  formRevision++
  setForm('create')
  feedback.value = ''
}

function selectAll(checked) {
  selection.value = checked ? projects.value.map(project => project.id) : []
}

function addFiles({ files, role, video, limit, count }) {
  if (operation.value) return
  formError.value = ''
  if (limit && count + files.length > limit) {
    formError.value = `该分类最多可添加 ${limit} 张图片。`
    return
  }
  if (items.value.length + files.length > 100) {
    formError.value = '每个资产最多可添加 100 项素材。'
    return
  }
  const validType = file => video ? /^(video\/mp4)?$/.test(file.type) && /\.mp4$/i.test(file.name)
    : ['image/jpeg', 'image/png'].includes(file.type) || (!file.type && /\.(jpe?g|png)$/i.test(file.name))
  const max = video ? 25 : 5
  if (files.some(file => !validType(file) || !file.size || file.size > max * 1024 * 1024)) {
    formError.value = `请选择不超过 ${max} MiB 的${video ? ' MP4 视频' : ' JPG 或 PNG 图片'}。`
    return
  }
  pendingItems.value = [...pendingItems.value, ...files.map(file => ({
    id: randomUuid(), type: video ? 'VIDEO' : 'IMAGE', role,
    file, label: file.name.slice(0, 90).replace(/[\uD800-\uDBFF]$/, ''), url: URL.createObjectURL(file),
  }))]
}

function addGeneratedMedia({ entries, role }) {
  if (operation.value) return
  const known = new Set(items.value.filter(item => item.sourceType === 'TASK').map(mediaReferenceKey))
  const additions = []
  for (const entry of entries) {
    const key = mediaReferenceKey(entry)
    if (known.has(key)) continue
    known.add(key)
    additions.push({ ...entry, id: randomUuid(), role })
  }
  pendingItems.value = [...pendingItems.value, ...additions]
  formError.value = ''
}

function removeMedia(item) {
  if (operation.value) return
  if (pendingItems.value.some(candidate => candidate.id === item.id)) {
    if (item.file) URL.revokeObjectURL(item.url)
    pendingItems.value = pendingItems.value.filter(candidate => candidate.id !== item.id)
  } else {
    removed.value = [...removed.value, item.id]
    delete roleChanges.value[item.id]
  }
}

function setMediaRole(item, role) {
  if (operation.value) return
  const limit = { MAIN: 6, DETAIL: person.value ? 6 : 9, EXPRESSION: 6, FRONT: 1, SIDE: 1, BACK: 1 }[role]
  if (limit && items.value.filter(entry => entry.id !== item.id && entry.role === role).length >= limit) {
    formError.value = `该分类最多可添加 ${limit} 张图片。`
    return
  }
  formError.value = ''
  if (storedItems.value.find(entry => entry.id === item.id)?.role === role) delete roleChanges.value[item.id]
  else roleChanges.value[item.id] = role
}

async function save() {
  if (!['create', 'edit'].includes(mode.value) || operation.value || !form.value.title.trim()) return
  const creating = !activeId.value
  operation.value = 'save'
  formError.value = ''
  feedback.value = ''
  let committed = false
  try {
    const tags = [...new Set(form.value.tags.split(/[,，]/).map(tag => tag.trim()).filter(Boolean))]
    const body = { ...form.value, title: form.value.title.trim(), kind: kind.value, tags }
    const sources = pendingItems.value.filter(item => !item.file)
      .map(item => ({ ...mediaReference(item), role: item.role }))
    let id = activeId.value
    const asset = id
      ? await callAsset('/' + encodeURIComponent(id), { method: 'PUT', body })
      : await callAsset('', { method: 'POST', body: { ...body, items: sources } })
    committed = true
    savedFields.value = { ...form.value }
    activeId.value = id = asset.id
    storedItems.value = asset.items
    const route = '/' + encodeURIComponent(id)
    for (const item of removed.value.slice()) {
      await callAsset(route + '/items/' + encodeURIComponent(item), { method: 'DELETE' })
      removed.value = removed.value.filter(value => value !== item)
      storedItems.value = storedItems.value.filter(value => value.id !== item)
    }
    for (const [item, role] of Object.entries(roleChanges.value)) {
      const updated = await callAsset(route + '/items/' + encodeURIComponent(item), { method: 'PUT', body: { role } })
      storedItems.value = updated.items
      delete roleChanges.value[item]
    }
    if (sources.length) {
      if (!creating) {
        const updated = await callAsset(route + '/items', { method: 'POST', body: { items: sources } })
        storedItems.value = updated.items
      }
      pendingItems.value = pendingItems.value.filter(item => item.file)
    }
    for (const item of pendingItems.value.slice()) {
      const query = new URLSearchParams({ role: item.role, label: item.label })
      const updated = await callAsset(route + '/uploads?' + query, { method: 'POST', body: item.file,
        ...(item.type === 'VIDEO' ? { headers: { 'Content-Type': 'video/mp4' } } : {}) })
      storedItems.value = updated.items
      URL.revokeObjectURL(item.url)
      pendingItems.value = pendingItems.value.filter(value => value.id !== item.id)
    }
    feedback.value = '资产已保存。'
    resetForm()
  } catch (error) {
    report(error, formError)
    if (committed && formError.value) {
      mode.value = 'edit'
      formError.value += ' 档案已保存，可再次保存剩余素材。'
    }
  } finally {
    if (committed && !scope.signal.aborted) void loadProjects()
    operation.value = ''
  }
}

async function copy(project, trigger) {
  if (operation.value) return
  operation.value = 'copy'
  listError.value = ''
  try {
    const result = await callAsset('/' + encodeURIComponent(project.id) + '/copy', { method: 'POST' })
    if (scope.signal.aborted) return
    editorTrigger = trigger
    setForm('edit', result)
    feedback.value = '已创建资产副本。'
    await loadProjects()
  } catch (error) {
    report(error, listError)
  } finally {
    operation.value = ''
  }
}

function confirmDeletion(ids) {
  if (operation.value) return
  deleteIds.value = ids.slice()
  deleteDialog.value?.showModal()
}

async function removeProjects() {
  if (operation.value) return
  deleteDialog.value?.close()
  operation.value = 'delete'
  listError.value = ''
  let count = 0
  try {
    for (const id of deleteIds.value) {
      await callAsset('/' + encodeURIComponent(id), { method: 'DELETE' })
      count++
      selection.value = selection.value.filter(selected => selected !== id)
      if (activeId.value === id) resetForm()
    }
  } catch (error) {
    report(error, listError)
  } finally {
    if (!scope.signal.aborted) await loadProjects()
    feedback.value = count ? `已删除 ${count} 项资产。` : ''
    operation.value = ''
  }
}

onBeforeUnmount(() => {
  scope.abort()
  listRequest?.abort()
  resetMedia()
})
</script>

<template>
  <section class="asset-library" :class="{ 'asset-library-embedded': embedded }" aria-label="资产库">
    <nav class="asset-nav" aria-label="资产库分类">
      <button v-for="[value, label] in [['PRODUCT', '产品资产'], ['PERSON', '人物资产']]" :key="value" type="button"
        :aria-current="kind === value ? 'page' : undefined" :disabled="Boolean(operation)" @click="changeKind(value)">{{ label }}</button>
    </nav>
    <div class="asset-main">
      <header class="asset-heading">
        <component :is="embedded ? 'h2' : 'h1'">{{ assetTitle }}</component>
        <button ref="createButton" type="button" class="primary-btn asset-primary" :disabled="Boolean(operation)"
          aria-haspopup="dialog" @click="startNew">新建{{ assetTitle }}</button>
      </header>
      <p v-if="feedback" class="asset-feedback" role="status">{{ feedback }}</p>
      <p v-if="listError" class="asset-feedback form-error" role="alert">{{ listError }}
        <button type="button" class="text-btn" @click="loadProjects">重试</button>
      </p>
      <div class="asset-list">
          <div class="asset-table-wrap">
            <table class="asset-table" :aria-label="assetTitle + '列表'">
              <thead><tr>
                <th scope="col"><input type="checkbox" aria-label="全选资产" :disabled="!projects.length"
                  :checked="allSelected" :indeterminate="selection.length > 0 && !allSelected" @change="selectAll($event.target.checked)"></th>
                <th scope="col">{{ person ? '头像' : '封面' }}</th><th scope="col">{{ person ? '人物名称' : '资产名称' }}</th>
                <th scope="col">{{ person ? '类型' : '品类' }}</th><th scope="col">使用次数</th><th scope="col">更新时间</th><th scope="col">操作</th>
              </tr></thead>
              <tbody>
                <tr v-for="project in projects" :key="project.id" :class="{ 'asset-row-active': activeId === project.id }">
                  <td><input v-model="selection" type="checkbox" :value="project.id" :aria-label="'选择' + project.title"></td>
                  <td>
                    <button type="button" class="asset-cover" :aria-label="'查看' + project.title" :disabled="Boolean(operation)"
                      aria-haspopup="dialog" @click="openProject(project.id, 'read', $event.currentTarget)">
                      <img v-if="project.coverUrl && project.coverType === 'IMAGE'" :src="project.coverUrl" alt="" loading="lazy">
                      <span v-else>{{ project.coverType === 'VIDEO' ? '视频' : person ? '头像' : '封面' }}</span>
                    </button>
                  </td>
                  <td class="asset-name-cell">
                    <button type="button" class="asset-name" :disabled="Boolean(operation)" aria-haspopup="dialog"
                      @click="openProject(project.id, 'read', $event.currentTarget)">{{ project.title }}</button>
                    <small v-if="project.code">{{ project.code }}</small>
                  </td>
                  <td>{{ project.category || '—' }}</td><td>{{ project.usageCount == null ? '—' : project.usageCount + ' 次' }}</td>
                  <td><time :datetime="project.updatedAt">{{ date(project.updatedAt) }}</time></td>
                  <td><div class="asset-row-actions">
                    <button type="button" class="secondary-btn" :disabled="Boolean(operation)" aria-haspopup="dialog"
                      @click="openProject(project.id, 'read', $event.currentTarget)">详情</button>
                    <button type="button" class="secondary-btn" :disabled="Boolean(operation)" aria-haspopup="dialog"
                      @click="openProject(project.id, 'edit', $event.currentTarget)">编辑</button>
                    <button type="button" class="secondary-btn" :disabled="Boolean(operation)" @click="copy(project, $event.currentTarget)">复制</button>
                    <button type="button" class="secondary-btn" :disabled="Boolean(operation)" @click="confirmDeletion([project.id])">删除</button>
                  </div></td>
                </tr>
                <tr v-if="!projects.length"><td colspan="7" class="asset-empty">
                  {{ listLoading ? '正在读取资产…' : listError ? '资产列表暂不可用。' : '暂无' + assetTitle + '。' }}
                </td></tr>
              </tbody>
            </table>
          </div>
          <div v-if="selection.length" class="asset-batch">
            <span>已选择 {{ selection.length }} 项资产</span>
            <button type="button" class="secondary-btn" disabled>批量移动到分组 · 未开放</button>
            <button type="button" class="secondary-btn" disabled>批量导出 · 未开放</button>
            <button type="button" class="secondary-btn" :disabled="Boolean(operation)" @click="confirmDeletion(selection)">批量删除</button>
            <button type="button" class="text-btn" @click="selection = []">取消选择</button>
          </div>
      </div>
    </div>

    <dialog ref="editor" class="asset-editor" :aria-labelledby="instance + '-editor'"
      @cancel.prevent.stop="requestEditorClose" @pointerdown="pressedBackdrop = onBackdrop($event)"
      @pointercancel="pressedBackdrop = false" @click.self="closeFromBackdrop" @wheel.self.prevent>
      <form v-if="mode" class="asset-editor-form" @submit.prevent="save">
          <header class="asset-editor-header">
            <h2 :id="instance + '-editor'">{{ formTitle }}</h2>
            <button ref="editorCloseButton" type="button" class="secondary-btn asset-editor-close"
              aria-label="关闭" :disabled="Boolean(operation)" @click="requestEditorClose">×</button>
          </header>
          <div ref="editorBody" class="asset-editor-body">
            <fieldset class="asset-fields" :disabled="mode === 'read' || Boolean(operation)">
              <label><span>{{ person ? '人物名称' : '资产名称' }}</span>
                <input ref="nameField" v-model="form.title" required maxlength="80" :placeholder="person ? '填写人物名称' : '填写资产名称'">
              </label>
              <div class="asset-field-pair">
                <label><span>{{ person ? '类型' : '品类' }}</span>
                  <select v-model="form.category">
                    <option value="">请选择</option>
                    <option v-if="form.category && !categories.includes(form.category)">{{ form.category }}</option>
                    <option v-for="category in categories" :key="category">{{ category }}</option>
                  </select>
                </label>
                <label><span>{{ person ? '编号' : 'SKU' }}</span>
                  <input v-model="form.code" maxlength="60" :placeholder="person ? '填写编号' : '填写 SKU'">
                </label>
              </div>
              <AssetLibraryMedia :key="activeId + ':' + mode + ':' + formRevision" :kind="kind" :items="items"
                :readonly="mode === 'read'" @add="addFiles" @add-generated="addGeneratedMedia"
                @remove="removeMedia" @role="setMediaRole" @session-expired="emit('session-expired')" />
              <label v-if="!person"><span>标签</span>
                <input v-model="form.tags" maxlength="500" placeholder="用逗号分隔，例如 女装,夏季,白色">
              </label>
              <div v-else class="asset-voice">
                <label><span>声线</span><select v-model="form.voiceId">
                  <option value="">不使用</option>
                  <option value="FEMALE_SOFT">女声 · 温柔</option>
                  <option value="FEMALE_BRIGHT">女声 · 元气</option>
                  <option value="MALE_CALM">男声 · 沉稳</option>
                </select></label>
                <button type="button" class="secondary-btn" disabled>试听 · 未开放</button>
              </div>
              <label><span>使用说明</span><textarea v-model="form.description" maxlength="2000" rows="4"
                :placeholder="person ? '填写该人物的适用场景' : '填写该产品的卖点与使用注意事项'"></textarea></label>
            </fieldset>
          </div>
          <footer class="asset-editor-footer">
            <p v-if="formError" class="form-error" role="alert">{{ formError }}</p>
            <div v-if="mode !== 'read'" class="asset-form-actions">
              <button type="button" class="secondary-btn" :disabled="Boolean(operation)" @click="requestEditorClose">取消</button>
              <button type="submit" class="primary-btn" :disabled="Boolean(operation) || !form.title.trim()">
                {{ operation === 'save' ? '正在保存…' : '保存资产' }}
              </button>
            </div>
            <div v-else class="asset-form-actions">
              <button type="button" class="secondary-btn" :disabled="Boolean(operation)" @click="requestEditorClose">关闭详情</button>
              <button type="button" class="primary-btn" :disabled="Boolean(operation)" @click="mode = 'edit'">编辑</button>
            </div>
          </footer>
      </form>
    </dialog>
    <dialog ref="discardDialog" class="modal asset-discard" :aria-labelledby="instance + '-discard'"
      @cancel.prevent.stop="discardDialog?.close()">
      <div class="modal-head"><h2 :id="instance + '-discard'" class="modal-title">有未保存的修改</h2></div>
      <div class="modal-body">
        <p class="modal-copy">关闭弹窗将丢弃尚未保存的修改。</p>
        <div class="account-actions">
          <button type="button" class="secondary-btn" autofocus @click="discardDialog?.close()">继续编辑</button>
          <button type="button" class="primary-btn" @click="resetForm">放弃修改</button>
        </div>
      </div>
    </dialog>
    <dialog ref="deleteDialog" class="modal" :aria-labelledby="instance + '-delete'">
      <div class="modal-head"><h2 :id="instance + '-delete'" class="modal-title">删除资产</h2></div>
      <div class="modal-body">
        <p class="modal-copy">确定删除这 {{ deleteIds.length }} 项资产档案？其他项目可以继续使用共享素材。</p>
        <div class="account-actions">
          <button type="button" class="secondary-btn" @click="deleteDialog?.close()">取消</button>
          <button type="button" class="primary-btn" @click="removeProjects">确认删除</button>
        </div>
      </div>
    </dialog>
  </section>
</template>

<style scoped>
.asset-library { display: grid; grid-template-columns: clamp(150px, 12vw, 298px) minmax(0, 1fr); min-height: calc(100svh - 65px); }
.asset-library-embedded { min-height: 0; border: 1px solid var(--theme-line); border-radius: 15px; }
.asset-nav { padding: clamp(14px, 1vw, 24px); border-inline-end: 1px solid #a98cdd15; background: #100b20ad; }
.asset-nav button { display: block; width: 100%; min-height: clamp(42px, 2.35vw, 60px); margin-bottom: 9px; padding: 8px 15px;
  border-radius: 12px; border: 1px solid transparent; background: transparent; color: var(--hint); text-align: start; }
.asset-nav button[aria-current='page'], .asset-nav button:hover:not(:disabled) {
  border-color: #ad6bff64; background: linear-gradient(90deg,#56289266,#23163c80); color: var(--ink); }
.asset-nav button[aria-current='page'] { font-weight: 700; }
.asset-main { min-width: 0; padding: clamp(18px, 1.45vw, 36px); }
.asset-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: clamp(16px, 1vw, 24px); }
.asset-heading :is(h1,h2) { margin: 0; font-size: clamp(22px, 1.48vw, 36px); }
.asset-primary { min-height: clamp(40px, 2.35vw, 60px); padding-inline: clamp(18px, 1.4vw, 36px); }
.asset-list { min-width: 0; }
.asset-table-wrap, .asset-editor, .asset-batch { border: 1px solid #c5a2ef20; border-radius: clamp(13px, .9vw, 23px); background: #150f26; }
.asset-table-wrap { overflow-x: auto; }
.asset-table { width: 100%; min-width: 650px; border-collapse: collapse; text-align: start; }
.asset-table th, .asset-table td { padding: 5px 7px; border-bottom: 1px solid #d5b5ff14; text-align: start; color: var(--hint); }
.asset-table td:first-child, .asset-table th:first-child { padding-inline-start: clamp(10px, .7vw, 18px); }
.asset-table th { padding-block: clamp(12px, .75vw, 20px); font-weight: 500; background: #1b1330; white-space: nowrap; }
.asset-table th:nth-child(n+4), .asset-table td:nth-child(n+4) { white-space: nowrap; }
.asset-table tr:last-child td { border-bottom: 0; }
.asset-table tbody tr:hover, .asset-row-active { background: #261940; }
.asset-table input { width: clamp(15px, 1vw, 24px); height: clamp(15px, 1vw, 24px); margin: 0; color-scheme: light; accent-color: #8f4ef1; vertical-align: middle; }
.asset-cover { display: grid; width: clamp(52px, 3.8vw, 96px); aspect-ratio: 1; overflow: hidden; place-items: center; padding: 0;
  border-radius: 5px; border: 1px solid #9c7bcb25; color: var(--hint); background: linear-gradient(135deg,#231a43,#110c20); }
.asset-cover img { width: 100%; height: 100%; object-fit: cover; }
.asset-name-cell { width: 100%; }
.asset-name { max-width: 100%; padding: 0; border: 0; background: transparent; color: var(--ink); text-align: start; overflow-wrap: anywhere; }
.asset-name-cell small { display: block; margin-top: 4px; }
.asset-row-actions { display: flex; align-items: center; gap: 4px; }
.asset-row-actions button { min-height: clamp(29px, 1.65vw, 42px); padding-inline: clamp(5px, .35vw, 9px); }
.asset-table .asset-empty { padding: 28px 16px; text-align: center; }
.asset-editor {
  position: fixed;
  inset: clamp(12px, 7dvh, 90px) 0 auto;
  width: min(620px, calc(100vw - 24px));
  max-width: none;
  max-height: min(780px, calc(100dvh - clamp(24px, 14dvh, 180px)));
  margin: 0 auto;
  padding: 0;
  overflow: hidden;
  color: var(--ink);
  box-shadow: 0 24px 80px #06020bb3;
}
.asset-editor::backdrop { background: #08041299; backdrop-filter: blur(2px); }
.asset-discard::backdrop { background: #08041280; backdrop-filter: none; }
.asset-editor-form { display: grid; grid-template-rows: auto minmax(0, 1fr) auto; max-height: inherit; }
.asset-editor-header, .asset-editor-footer { padding: 12px clamp(14px, 2.6vw, 24px); }
.asset-editor-header {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  border-bottom: 1px solid var(--theme-line);
}
.asset-editor h2 { margin: 0; font-size: clamp(17px, 1.15vw, 22px); }
.asset-editor-close { min-width: 34px; min-height: 34px; padding: 0; font-size: 22px; }
.asset-editor-body { min-height: 0; overflow: auto; overscroll-behavior: contain; padding: 16px clamp(14px, 2.6vw, 24px); }
.asset-editor-footer { border-top: 1px solid var(--theme-line); }
.asset-editor-footer .form-error { margin: 0 0 10px; }
.asset-fields { display: grid; min-width: 0; gap: clamp(15px, 1.08vw, 27px); margin: 0; padding: 0; border: 0; }
.asset-fields label { display: grid; min-width: 0; gap: 9px; color: var(--hint); }
.asset-fields :is(input:not([type='file']),select,textarea) { width: 100%; min-height: clamp(40px, 2.35vw, 60px); padding: 9px 13px; border: 1px solid #b9a0d02b;
  border-radius: 12px; background: #21182f; color: var(--ink); }
.asset-fields :is(input,textarea)::placeholder { color: #9283a8; }
.asset-field-pair, .asset-form-actions { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.asset-voice { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; align-items: end; }
.asset-feedback { margin: 0 0 12px; }
.asset-batch { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; padding: 10px 12px; margin-top: 12px; }
@media (min-width: 1600px) {
  .asset-library { font-size: clamp(15px, .82vw, 20px); }
  .asset-library button { font-size: inherit; }
}
@media (max-width: 640px) {
  .asset-library { grid-template-columns: minmax(0,1fr); }
  .asset-nav { display: flex; gap: 8px; padding: 9px 12px; border-inline-end: 0; }
  .asset-nav button { margin-bottom: 0; }
  .asset-main { padding: 12px; }
}
</style>
