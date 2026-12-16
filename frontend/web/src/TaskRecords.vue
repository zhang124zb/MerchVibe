<script setup>
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import { mediaReferenceKey, taskMediaReference } from './asset-library'
import { formatBalance } from './balance'
import { imageVersionDetail, imageVersionTag } from './image-records'
import { videoVersionDetail, videoVersionTag } from './video-records'
import WorkThumbnail from './WorkThumbnail.vue'
import TaskRecordActions from './TaskRecordActions.vue'

const props = defineProps({
  tasks: { type: Array, required: true },
  type: { type: String, default: '' },
  saved: Boolean,
  canvasAvailable: Boolean,
  revision: Number,
  status: { type: Function, required: true },
  thumbnail: { type: Function, required: true },
  results: { type: Function, required: true },
  date: { type: Function, required: true },
})
const emit = defineEmits(['back', 'select', 'resume', 'refresh', 'saved', 'add-assets', 'add-canvas', 'session-expired', 'record-action'])

const tab = ref('sessions')
const search = ref('')
const media = ref('')
const state = ref('')
const period = ref(0)
const reload = ref(0)
const snapshots = shallowRef([])
const loading = ref(false)
const error = ref('')
const chosen = shallowRef(new Map())
const sessionVersions = shallowRef(new Map())
const versionRequests = new Map()
const title = computed(() => props.type === 'VIDEO' ? '视频生成记录' : props.type === 'IMAGE' ? '图片生成记录' : '作品总库')
const taskKey = task => task.id || task.taskId
const mediaType = computed(() => props.type || media.value)
const recentTasks = computed(() => {
  const byId = new Map(snapshots.value.map(task => [taskKey(task), task]))
  for (const task of props.tasks) byId.set(taskKey(task), task)
  return [...byId.values()].filter(task => (!mediaType.value || task.type === mediaType.value)
    && (!props.saved || task.storageState === 'SAVED'))
    .sort((left, right) => Date.parse(right.createdAt) - Date.parse(left.createdAt)).slice(0, 10)
})
const statuses = computed(() => [...new Set(recentTasks.value.map(task => props.status(task)))])
const knownTasks = computed(() => {
  const byId = new Map()
  for (const session of sessionVersions.value.values()) {
    for (const task of session.items) byId.set(taskKey(task), task)
  }
  for (const task of snapshots.value) byId.set(taskKey(task), task)
  for (const task of props.tasks) byId.set(taskKey(task), task)
  return [...byId.values()]
})

const versionTag = task => task.type === 'VIDEO'
  ? videoVersionTag(task, knownTasks.value) : imageVersionTag(task, knownTasks.value)
const versionDetail = task => task.type === 'VIDEO'
  ? videoVersionDetail(task, knownTasks.value) : imageVersionDetail(task, knownTasks.value)
const isEditedTask = task => Boolean(task.imageEdit || task.videoEdit)

function matchesFilters(task) {
  const term = search.value.trim().toLocaleLowerCase()
  return (!state.value || props.status(task) === state.value)
    && (!period.value || Date.parse(task.createdAt) >= Date.now() - period.value * 86400000)
    && (!term || [task.prompt, task.modelName, taskKey(task), versionTag(task)].some(value => String(value || '').toLocaleLowerCase().includes(term)))
    && (!mediaType.value || task.type === mediaType.value)
    && (!props.saved || task.storageState === 'SAVED')
}

const filtered = computed(() => {
  const groups = new Map()
  for (const task of recentTasks.value) {
    const id = task.sessionId || taskKey(task)
    const session = groups.get(id) || { id, title: task.prompt || task.modelName || '创作会话', matching: [] }
    groups.set(id, session)
    if (taskKey(task) === id) session.title = task.prompt || task.modelName || session.title
    if (!matchesFilters(task)) continue
    session.matching.push(task)
  }
  return [...groups.values()].filter(session => session.matching.length)
})

function updateSession(id, changes) {
  const next = new Map(sessionVersions.value)
  next.set(id, { items: [], cursor: '', expanded: true, loading: false, error: '', ...next.get(id), ...changes })
  sessionVersions.value = next
}

function sessionRows(session) {
  const versions = sessionVersions.value.get(session.id)
  if (!versions?.expanded) return session.matching
  const ids = new Set([...session.matching, ...versions.items].map(taskKey))
  return knownTasks.value.filter(task => ids.has(taskKey(task)) && matchesFilters(task))
    .sort((left, right) => Date.parse(right.createdAt) - Date.parse(left.createdAt))
}

async function loadSessionVersions(id, append = false) {
  const previous = sessionVersions.value.get(id)
  if (append && (!previous?.cursor || previous.loading)) return
  versionRequests.get(id)?.abort()
  const request = new AbortController()
  versionRequests.set(id, request)
  updateSession(id, { loading: true, error: '', expanded: true })
  const query = new URLSearchParams()
  if (mediaType.value) query.set('type', mediaType.value)
  if (props.saved) query.set('storage', 'saved')
  if (append) query.set('before', previous.cursor)
  try {
    const result = await call('/generation/sessions/' + encodeURIComponent(id) + '/tasks?' + query, { signal: request.signal })
    if (request.signal.aborted) return
    if (!Array.isArray(result?.items)) throw new Error('暂时无法读取会话版本，请重试。')
    const byId = new Map((append ? previous.items : []).map(task => [taskKey(task), task]))
    for (const task of result.items) byId.set(taskKey(task), task)
    updateSession(id, { items: [...byId.values()], cursor: result.nextCursor || '' })
  } catch (reason) {
    if (request.signal.aborted) return
    if (reason.status === 401) emit('session-expired')
    else updateSession(id, { error: reason.message })
  } finally {
    if (!request.signal.aborted) updateSession(id, { loading: false })
    if (versionRequests.get(id) === request) versionRequests.delete(id)
  }
}

function toggleSessionVersions(id) {
  if (sessionVersions.value.get(id)?.expanded) {
    versionRequests.get(id)?.abort()
    versionRequests.delete(id)
    updateSession(id, { expanded: false, loading: false })
  } else void loadSessionVersions(id)
}

async function loadRecent(signal) {
  error.value = ''
  loading.value = true
  const endpoint = props.saved ? '/generation/tasks?storage=saved' : mediaType.value
    ? '/generation/' + (mediaType.value === 'VIDEO' ? 'video' : 'image') + '-history' : '/generation/tasks'
  try {
    const data = await call(endpoint, { signal })
    if (!signal.aborted) snapshots.value = Array.isArray(data) ? data : data.items || []
  } catch (reason) {
    if (signal.aborted) return
    if (reason.status === 401) emit('session-expired')
    else error.value = reason.message
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

watch([() => props.saved, mediaType, () => props.revision, reload], (_, __, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  snapshots.value = []
  for (const request of versionRequests.values()) request.abort()
  versionRequests.clear()
  sessionVersions.value = new Map()
  void loadRecent(controller.signal)
}, { immediate: true })

onBeforeUnmount(() => {
  for (const request of versionRequests.values()) request.abort()
})

function refresh() {
  reload.value++
  emit('refresh')
}

function mark(task, url, checked) {
  const item = taskMediaReference(task, url)
  const next = new Map(chosen.value)
  const key = mediaReferenceKey(item)
  if (checked) next.set(key, item)
  else next.delete(key)
  chosen.value = next
}

const selection = computed(() => [...chosen.value.values()])
const isChosen = (task, url) => chosen.value.has(mediaReferenceKey(taskMediaReference(task, url)))
</script>

<template>
  <section class="reference-wrap reference-records" aria-labelledby="task-records-title">
    <header class="reference-page-heading">
      <div class="reference-inline">
        <button v-if="type" type="button" class="secondary-btn" @click="emit('back')">← 返回</button>
        <h1 id="task-records-title">{{ title }}</h1>
      </div>
      <div v-if="!type" class="reference-inline" role="group" aria-label="作品总库分类">
        <button type="button" class="category-tab" :class="{ active: tab === 'sessions' }"
          :aria-pressed="tab === 'sessions'" @click="tab = 'sessions'">历史生成记录</button>
        <button type="button" class="category-tab" :class="{ active: tab === 'assets' }"
          :aria-pressed="tab === 'assets'" @click="tab = 'assets'">资产库项目</button>
      </div>
    </header>
    <slot v-if="tab === 'assets'" name="assets" />
    <template v-else>
      <div class="reference-panel reference-filter">
        <input v-model="search" type="search" aria-label="搜索作品或任务" placeholder="搜索最近的作品名称或任务 ID">
        <select v-if="!type" v-model="media" aria-label="作品类型"><option value="">全部类型</option><option value="VIDEO">视频</option><option value="IMAGE">图片</option></select>
        <select v-model="state" aria-label="任务状态"><option value="">全部状态</option><option v-for="status in statuses" :key="status">{{ status }}</option></select>
        <select v-model.number="period" aria-label="提交时间"><option :value="0">全部时间</option><option :value="7">近 7 天</option><option :value="30">近 30 天</option></select>
        <button v-if="!type" type="button" class="secondary-btn" :aria-pressed="saved" @click="emit('saved')">已保存</button>
        <button type="button" class="secondary-btn" :disabled="loading" @click="refresh">刷新</button>
      </div>
      <div v-if="selection.length" class="reference-panel session-selection">
        <span>已选 {{ selection.length }} 项作品</span>
        <button type="button" class="primary-btn" @click="emit('add-assets', selection)">加入资产库</button>
        <button v-if="canvasAvailable" type="button" class="secondary-btn" @click="emit('add-canvas', selection)">加入无限画布</button>
        <button type="button" class="text-btn" @click="chosen = new Map()">清空选择</button>
      </div>
      <p v-if="error" class="reference-panel" role="alert">{{ error }}
        <button type="button" class="text-btn" @click="refresh">重试</button>
      </p>
      <p v-if="!filtered.length && !error" class="reference-panel">
        {{ loading ? '正在读取生成记录…' : '暂无匹配的生成记录。' }}
      </p>
      <div class="session-records">
        <article v-for="session in filtered" :key="session.id" class="reference-panel session-record">
          <div class="session-heading">
            <h2 :title="session.title">{{ session.title }}</h2>
            <button type="button" class="secondary-btn"
              :aria-expanded="Boolean(sessionVersions.get(session.id)?.expanded)" @click="toggleSessionVersions(session.id)">
              {{ sessionVersions.get(session.id)?.expanded ? '收起会话版本' : '查看会话版本' }}
            </button>
            <button type="button" class="secondary-btn" @click="emit('resume', session.matching[0])">继续创作</button>
          </div>
          <p v-if="sessionVersions.get(session.id)?.error" class="session-version-message" role="alert">
            {{ sessionVersions.get(session.id).error }}
            <button type="button" class="text-btn" @click="loadSessionVersions(session.id)">重试</button>
          </p>
          <ol class="session-works">
            <li v-for="task in sessionRows(session)" :key="taskKey(task)" class="session-work">
              <button type="button" class="session-preview" @click="emit('select', task)">
                <WorkThumbnail :src="thumbnail(task)" :video="task.type === 'VIDEO'" :status="status(task)" />
              </button>
              <div class="session-work-copy">
                <span v-if="versionTag(task)" class="session-version-tag" :class="{ 'is-edit': isEditedTask(task) }">{{ versionTag(task) }}</span>
                <strong>{{ task.prompt || task.modelName }}</strong>
                <small>{{ task.type === 'VIDEO' ? '视频' : '图片' }} · {{ task.modelName || '—' }} · {{ date(task.createdAt) }}<template v-if="task.points != null"> · 消耗 {{ formatBalance(task.points) }}</template></small>
                <small v-if="versionDetail(task)">{{ versionDetail(task) }}</small>
                <div v-if="results(task).length" class="session-media-select">
                  <label v-for="(url, index) in results(task)" :key="url">
                    <input type="checkbox" :checked="isChosen(task, url)" @change="mark(task, url, $event.target.checked)">
                    {{ results(task).length > 1 ? `选择结果 ${index + 1}` : '选择作品' }}
                  </label>
                </div>
              </div>
              <div class="session-work-actions">
                <TaskRecordActions :task="task" :urls="results(task)" :canvas-available="canvasAvailable"
                  @record-action="(...args) => emit('record-action', ...args)" />
                <button type="button" class="secondary-btn session-work-details" @click="emit('select', task)">详情</button>
              </div>
            </li>
          </ol>
          <p v-if="sessionVersions.get(session.id)?.loading" class="session-version-message" role="status">正在读取会话版本…</p>
          <button v-else-if="sessionVersions.get(session.id)?.expanded && sessionVersions.get(session.id)?.cursor"
            type="button" class="secondary-btn session-more-versions" @click="loadSessionVersions(session.id, true)">加载更早版本</button>
        </article>
      </div>
    </template>
  </section>
</template>

<style scoped>
.session-records, .session-record, .session-works, .session-work-copy { display: grid; gap: 12px; }
.session-heading, .session-selection, .session-media-select { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.session-selection { margin-bottom: 14px; }
.session-heading { justify-content: space-between; }
.session-heading h2 { margin: 0; font-size: 17px; flex: 1 1 220px; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.session-works { list-style: none; margin: 0; padding: 0; }
.session-work { display: grid; grid-template-columns: clamp(90px, 12vw, 144px) minmax(0, 1fr) fit-content(56%); align-items: center; gap: 12px; padding: 10px 0; border-top: 1px solid var(--theme-line); }
.session-preview { padding: 0; border: 0; border-radius: 8px; background: transparent; overflow: hidden; }
.session-work-copy {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  align-items: center;
  column-gap: 8px;
  row-gap: 5px;
  overflow-wrap: anywhere;
}
.session-work-copy > :not(.session-version-tag):not(strong) { grid-column: 1 / -1; }
.session-work-copy > strong:first-child { grid-column: 1 / -1; }
.session-version-tag {
  align-self: start;
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid #3fe0ff4d;
  background: #3fe0ff14;
  color: #9df0ff;
  font-size: 12px;
  font-weight: 600;
  line-height: 1.4;
  white-space: nowrap;
}
.session-version-tag.is-edit {
  border-color: #b783f985;
  background: #9d53ff29;
  color: #e5d4ff;
}
.session-work-copy small, .session-media-select { color: var(--hint); }
.session-media-select label { display: inline-flex; align-items: center; gap: 5px; font-size: 13px; }
.session-media-select input { accent-color: var(--theme-accent); }
.session-record > button { justify-self: start; }
.session-work-actions { display: flex; justify-content: flex-end; align-items: center; flex-wrap: wrap; gap: 6px; }
.session-work-details { min-height: 32px; padding: 5px 9px; font-size: 12px; }
.session-version-message { margin: 0; color: var(--hint); }
.session-more-versions { justify-self: start; }
@media (max-width: 820px) {
  .session-work { grid-template-columns: clamp(80px, 15vw, 120px) minmax(0, 1fr); }
  .session-work-actions { grid-column: 1 / -1; justify-content: flex-start; }
}
</style>
