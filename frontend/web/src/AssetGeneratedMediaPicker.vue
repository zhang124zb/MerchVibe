<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, useId, watch } from 'vue'
import { call } from './api'
import { mediaReferenceKey, taskMediaReference } from './asset-library'
import WorkThumbnail from './WorkThumbnail.vue'

const props = defineProps({
  video: Boolean,
  limit: { type: Number, required: true },
  excludedKeys: { type: Array, default: () => [] },
})
const emit = defineEmits(['select', 'cancel', 'session-expired'])
const headingId = useId()
const heading = ref(null)
const media = shallowRef(new Map())
const chosen = shallowRef([])
const cursor = ref('')
const pending = ref(false)
const error = ref('')
const scope = new AbortController()
const mediaLabel = computed(() => props.video ? '视频' : '图片')
const excluded = computed(() => new Set(props.excludedKeys))
const candidates = computed(() => [...media.value].filter(([key]) => !excluded.value.has(key)))
const chosenKeys = computed(() => new Set(chosen.value.map(mediaReferenceKey)))

watch([excluded, () => props.limit], () => {
  chosen.value = chosen.value.filter(item => !excluded.value.has(mediaReferenceKey(item))).slice(0, props.limit)
})

function mediaFromTask(task) {
  const id = task?.id || task?.taskId
  if (!id || task.type !== (props.video ? 'VIDEO' : 'IMAGE') || task.status !== 'SUCCEEDED' ||
      ['DELETED', 'EXPIRED'].includes(task.storageState)) return []
  const taskPath = '/api/v1/generation/tasks/' + encodeURIComponent(id)
  const prefix = taskPath + '/media/'
  const posterUrl = props.video && task.posterUrl === taskPath + '/poster' ? task.posterUrl : undefined
  const urls = task.resultUrls?.length ? task.resultUrls : [task.resultUrl]
  return urls.filter(url => props.video ? url === prefix + '0'
    : typeof url === 'string' && url.startsWith(prefix) && /^\d+$/.test(url.slice(prefix.length)))
    .map(url => ({ ...taskMediaReference(task, url), url, posterUrl }))
}

async function loadPage() {
  if (pending.value) return
  pending.value = true
  error.value = ''
  const { signal } = scope
  const params = new URLSearchParams({ status: 'SUCCEEDED' })
  if (cursor.value) params.set('before', cursor.value)
  try {
    const endpoint = props.video ? '/generation/video-history' : '/generation/image-history'
    const page = await call(endpoint + '?' + params, { signal })
    if (signal.aborted) return
    if (!Array.isArray(page?.items)) throw new Error('暂时无法读取生成作品。')
    const next = new Map(media.value)
    for (const task of page.items) {
      for (const item of mediaFromTask(task)) next.set(mediaReferenceKey(item), item)
    }
    media.value = next
    cursor.value = page.nextCursor || ''
  } catch (reason) {
    if (signal.aborted) return
    if (reason.status === 401) emit('session-expired')
    else error.value = reason.message
  } finally {
    if (!signal.aborted) pending.value = false
  }
}

function toggle(key, item) {
  if (chosenKeys.value.has(key)) {
    chosen.value = chosen.value.filter(selected => mediaReferenceKey(selected) !== key)
  } else if (!excluded.value.has(key) && chosen.value.length < props.limit) {
    chosen.value = [...chosen.value, item]
  }
}

function dropUnavailable(key) {
  const next = new Map(media.value)
  next.delete(key)
  media.value = next
  chosen.value = chosen.value.filter(item => mediaReferenceKey(item) !== key)
}

onMounted(() => {
  heading.value?.focus()
  void loadPage()
})
onBeforeUnmount(() => scope.abort())
</script>

<template>
  <section class="generated-picker" :aria-labelledby="headingId" :aria-busy="pending">
    <div class="generated-picker-heading">
      <h3 :id="headingId" ref="heading" tabindex="-1">我的生成{{ mediaLabel }}</h3>
      <span role="status">已选 {{ chosen.length }} / {{ limit }} {{ video ? '条' : '张' }}</span>
    </div>

    <div v-if="candidates.length" class="generated-picker-grid" :class="{ 'generated-picker-grid-video': video }">
      <div v-for="[key, item] in candidates" :key="key" class="generated-picker-entry">
        <button type="button" class="generated-picker-item"
          :title="item.label" :aria-label="item.label" :aria-pressed="chosenKeys.has(key)"
          :disabled="!chosenKeys.has(key) && chosen.length >= limit"
          @click="toggle(key, item)">
          <span class="generated-picker-image">
            <WorkThumbnail v-if="video" :src="item.posterUrl" video status="视频" />
            <img v-else :src="item.url" alt="" loading="lazy" decoding="async" @error="dropUnavailable(key)">
            <span v-if="chosenKeys.has(key)" class="generated-picker-check" aria-hidden="true">✓</span>
          </span>
          <span class="generated-picker-label">{{ item.label }}</span>
        </button>
        <a v-if="video" class="text-btn generated-picker-preview" :href="item.url" target="_blank" rel="noopener"
          :aria-label="'在新标签页预览' + item.label">预览</a>
      </div>
    </div>
    <p v-if="error" class="form-error" role="alert">
      {{ error }}
      <button type="button" class="text-btn" @click="loadPage">重试</button>
    </p>
    <p v-else-if="pending" role="status">正在读取{{ mediaLabel }}…</p>
    <p v-else-if="!candidates.length && !cursor">暂无可选的生成{{ mediaLabel }}。</p>

    <div class="generated-picker-actions">
      <button v-if="cursor && !error" type="button" class="text-btn" :disabled="pending" @click="loadPage">加载更多</button>
      <button type="button" class="secondary-btn generated-picker-cancel" @click="emit('cancel')">取消选择</button>
      <button type="button" class="primary-btn" :disabled="!chosen.length" @click="emit('select', chosen)">添加所选{{ mediaLabel }}</button>
    </div>
  </section>
</template>

<style scoped>
.generated-picker {
  display: grid;
  min-width: 0;
  gap: 10px;
  padding: 12px;
  border: 1px solid var(--theme-line);
  border-radius: 10px;
  background: var(--theme-surface-raised);
}
.generated-picker-heading, .generated-picker-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.generated-picker-heading { justify-content: space-between; }
.generated-picker-heading h3 { margin: 0; color: var(--ink); font-size: 14px; }
.generated-picker-heading span, .generated-picker p { color: var(--hint); font-size: 12px; }
.generated-picker p { margin: 0; }
.generated-picker-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(70px, 1fr));
  gap: 7px;
  max-height: 300px;
  overflow-y: auto;
  padding: 2px;
}
.generated-picker-grid-video { grid-template-columns: repeat(auto-fill, minmax(100px, 1fr)); }
.generated-picker-entry { display: grid; gap: 3px; min-width: 0; }
.generated-picker-item {
  display: grid;
  min-width: 0;
  gap: 4px;
  padding: 3px;
  border: 1px solid var(--theme-line);
  border-radius: 7px;
  color: var(--ink);
  background: var(--theme-surface);
  text-align: start;
}
.generated-picker-item[aria-pressed="true"] {
  border-color: var(--theme-accent);
  box-shadow: 0 0 0 1px var(--theme-accent);
}
.generated-picker-image { position: relative; display: block; aspect-ratio: 1; }
.generated-picker-image img { display: block; width: 100%; height: 100%; object-fit: cover; border-radius: 4px; }
.generated-picker-grid-video .generated-picker-image { aspect-ratio: 16 / 9; }
.generated-picker-image .media-thumb { height: 100%; border-radius: 4px; }
.generated-picker-preview { justify-self: end; padding: 3px 5px; font-size: 11px; }
.generated-picker-check {
  position: absolute;
  top: 3px;
  right: 3px;
  display: grid;
  place-items: center;
  width: 19px;
  height: 19px;
  border-radius: 50%;
  background: var(--theme-accent);
  color: #19112c;
  font-size: 12px;
  font-weight: 700;
}
.generated-picker-label { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 11px; }
.generated-picker-cancel { margin-inline-start: auto; }
</style>
