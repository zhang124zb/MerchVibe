<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { call } from './api'
import { assetProjectsPath } from './asset-library'

const props = defineProps({
  items: { type: Array, required: true },
  createOnly: Boolean,
  requireItems: Boolean,
  disabled: Boolean,
})
const emit = defineEmits(['saved', 'busy', 'session-expired'])
const projects = ref([])
const target = ref('')
const kind = ref('PRODUCT')
const title = ref('')
const loading = ref(false)
const busy = ref(false)
const listError = ref('')
const error = ref('')
const scope = new AbortController()
const canAddToPeople = computed(() => !props.createOnly && props.items.length > 0 && props.items.every(item => item.type === 'IMAGE'))
const matchingProjects = computed(() => projects.value.filter(project => (project.kind || 'PRODUCT') === kind.value))

function report(reason, destination) {
  if (scope.signal.aborted) return
  if (reason.status === 401) emit('session-expired')
  else destination.value = reason.message
}

async function load() {
  loading.value = true
  listError.value = ''
  try {
    projects.value = await call(assetProjectsPath, { signal: scope.signal })
  } catch (reason) {
    report(reason, listError)
  } finally {
    loading.value = false
  }
}

async function save() {
  if (busy.value || props.disabled || (props.requireItems && !props.items.length)
      || (!target.value && !title.value.trim())) return
  const path = target.value ? `${assetProjectsPath}/${encodeURIComponent(target.value)}/items` : assetProjectsPath
  const body = { items: props.items, ...(target.value ? {} : { title: title.value.trim(), kind: kind.value }) }
  busy.value = true
  emit('busy', true)
  error.value = ''
  let result
  try {
    result = await call(path, { method: 'POST', body, signal: scope.signal })
  } catch (reason) {
    report(reason, error)
  } finally {
    busy.value = false
    emit('busy', false)
  }
  if (result && !scope.signal.aborted) emit('saved', result)
}

onMounted(() => { if (!props.createOnly) void load() })
onUnmounted(() => scope.abort())
</script>

<template>
  <form class="asset-project-form" @submit.prevent="save">
    <p v-if="items.length || requireItems" class="modal-copy" role="status">
      {{ items.length ? `已选 ${items.length} 项素材` : '在画布中勾选图片或视频。' }}
    </p>
    <label v-if="canAddToPeople" class="field">
      <span>资产类型</span>
      <select v-model="kind" :disabled="busy || disabled" @change="target = ''">
        <option value="PRODUCT">产品资产</option>
        <option value="PERSON">人物资产</option>
      </select>
    </label>
    <label v-if="!createOnly && matchingProjects.length" class="field">
      <span>选择资产</span>
      <select v-model="target" :disabled="busy || disabled">
        <option value="">{{ kind === 'PERSON' ? '新建人物资产' : '新建产品资产' }}</option>
        <option v-for="project in matchingProjects" :key="project.id" :value="project.id">{{ project.title }}</option>
      </select>
    </label>
    <p v-if="loading" class="modal-note" role="status">正在读取资产库项目…</p>
    <p v-if="listError" class="modal-note" role="alert">{{ listError }}
      <button type="button" class="text-btn" @click="load">重试</button>
    </p>
    <label v-if="!target" class="field">
      <span>项目名称</span>
      <input v-model="title" required maxlength="80" placeholder="例如：晨曦玫瑰香水" :disabled="busy || disabled">
    </label>
    <p v-if="error" class="modal-note" role="alert">{{ error }}</p>
    <div class="asset-project-actions">
      <button type="submit" class="primary-btn"
        :disabled="busy || disabled || loading || (requireItems && !items.length) || (!target && !title.trim())">
        {{ busy ? '正在保存…' : target ? '加入项目' : '创建项目' }}
      </button>
      <slot name="actions" />
    </div>
  </form>
</template>

<style scoped>
.asset-project-form { display: grid; gap: 12px; }
.asset-project-form .field { margin: 0; }
.asset-project-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.asset-project-form select { width: 100%; }
</style>
