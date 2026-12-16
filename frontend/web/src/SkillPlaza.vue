<script setup>
import { randomUuid } from '../../shared/random-uuid.mjs'
import { computed, nextTick, onUnmounted, ref, shallowRef, watch } from 'vue'
import { call } from './api'
import ComposerSelect from './ComposerSelect.vue'
import Icon from './Icon.vue'

const props = defineProps({
  owner: { type: String, default: '' },
  context: { type: Object, default: null },
  parentModalOpen: Boolean,
  canvasAvailable: Boolean,
})
const emit = defineEmits(['login', 'session-expired', 'use-skill'])
const skills = [
  { id: 'COMMERCE', name: '电商增强', icon: 'bag', category: '商品展示', summary: '为商品图片或视频添加品牌角标，为视频加卖点字幕和配乐。', configuration: '选择品牌角标样式、位置和大小。视频还可设置卖点字幕与背景音乐。' },
  { id: 'MUSIC', name: '背景音乐', icon: 'wave', category: '后期处理', summary: '为画布里的视频选择曲目，或上传自己的音乐。', configuration: '选用曲库或上传音频，试听后为现有视频应用配乐。' },
  { id: 'VOICE', name: '商品口播', icon: 'play', category: '人物口播', summary: '为视频拟稿、试听旁白，并生成同步字幕。', configuration: '编辑口播稿，选择音色与语速，试听后应用口播与同步字幕。' },
]
const catalogueView = ref('browse')
const filters = [['browse', '技能广场'], ['favorites', '我的收藏'], ['published', '我的发布'], ['usage', '使用记录']]
const keyword = ref('')
const category = ref('')
const filteredSkills = computed(() => skills.filter(skill => (!category.value || skill.category === category.value)
  && (skill.name + skill.summary).toLowerCase().includes(keyword.value.trim().toLowerCase())))
const previewSkill = ref(null)
const previewDialog = ref(null)

async function showDetails(skill) {
  previewSkill.value = skill
  await nextTick()
  if (!previewDialog.value?.open) previewDialog.value?.showModal()
}

function closeDetails() {
  previewDialog.value?.close()
  previewSkill.value = null
}
const newProject = 'new'
const type = ref(props.context?.type === 'VIDEO' ? 'VIDEO' : 'IMAGE')
const source = ref('EXISTING')
const projects = shallowRef([])
const destination = ref(newProject)
const title = ref('')
const selectedSkill = ref(null)
const loading = ref(false)
const creating = ref(false)
const error = ref('')
const setupDialog = ref(null)
let request

const audioSkill = computed(() => selectedSkill.value && selectedSkill.value.id !== 'COMMERCE')
const projectOptions = computed(() => [
  ...projects.value.map(project => ({ value: project.id, label: project.title })),
  ...(audioSkill.value ? [] : [{ value: newProject, label: '新建项目', icon: 'plus' }]),
])
const canOpen = computed(() => Boolean(props.canvasAvailable && props.owner && !loading.value && !creating.value && destination.value
  && (destination.value === newProject
    ? !audioSkill.value && source.value === 'NEW' && title.value.trim()
    : projects.value.some(project => project.id === destination.value))))
const medium = [
  { value: 'IMAGE', label: '图片', icon: 'image' },
  { value: 'VIDEO', label: '视频', icon: 'video' },
]

async function loadProjects() {
  if (!props.canvasAvailable || !props.owner) return
  request?.abort()
  request = new AbortController()
  const { signal } = request
  loading.value = true
  error.value = ''
  try {
    const result = await call('/canvas/projects', { signal })
    if (signal.aborted) return
    projects.value = result
    chooseProject()
  } catch (problem) {
    if (signal.aborted) return
    if (problem.status === 401) emit('session-expired')
    else error.value = problem.message
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

function chooseProject() {
  const preferred = projects.value.find(project => project.id === props.context?.projectId) || projects.value[0]
  destination.value = preferred?.id || (audioSkill.value ? '' : newProject)
  type.value = audioSkill.value || props.context?.type === 'VIDEO' ? 'VIDEO' : 'IMAGE'
  source.value = destination.value === newProject ? 'NEW' : 'EXISTING'
}

async function showPicker() {
  await nextTick()
  if (selectedSkill.value && props.owner && !props.parentModalOpen && setupDialog.value && !setupDialog.value.open) {
    setupDialog.value.showModal()
  }
}

function showSetup(skill) {
  if (!props.canvasAvailable || creating.value) return
  selectedSkill.value = skill
  chooseProject()
  if (!props.owner) emit('login')
}

function closeSetup() {
  if (creating.value) return
  setupDialog.value?.close()
  request?.abort()
  request = undefined
  selectedSkill.value = null
  projects.value = []
  loading.value = false
  title.value = ''
  error.value = ''
}

async function openWorkbench() {
  if (!canOpen.value) return
  error.value = ''
  let projectId = destination.value
  if (projectId === newProject) {
    creating.value = true
    const owner = props.owner
    const { signal } = request
    try {
      const result = await call('/canvas/projects', { method: 'POST', body: { title: title.value.trim() }, signal })
      if (signal.aborted || owner !== props.owner) return
      projects.value = [result, ...projects.value]
      projectId = result.id
      destination.value = projectId
    } catch (problem) {
      if (signal.aborted) return
      if (problem.status === 401) emit('session-expired')
      else error.value = problem.message
      return
    } finally {
      if (!signal.aborted) creating.value = false
    }
  }
  const workbench = {
    projectId, skill: selectedSkill.value.id, type: type.value, source: source.value,
    itemId: projectId === props.context?.projectId ? props.context.itemId : undefined,
    token: randomUuid(),
  }
  closeSetup()
  emit('use-skill', workbench)
}

watch(destination, value => {
  if (value === newProject) source.value = 'NEW'
})
watch(() => props.owner, owner => {
  request?.abort()
  projects.value = []
  destination.value = newProject
  title.value = ''
  error.value = ''
  loading.value = false
  creating.value = false
  if (owner && selectedSkill.value) {
    void loadProjects()
    void showPicker()
  }
})
watch(selectedSkill, skill => {
  if (!skill || !props.owner) return
  void loadProjects()
  void showPicker()
})
watch(() => props.parentModalOpen, open => {
  if (open || !selectedSkill.value) return
  if (props.owner) void showPicker()
  else if (!setupDialog.value?.open) closeSetup()
})
onUnmounted(() => request?.abort())
</script>

<template>
  <section class="reference-wrap skill-plaza" aria-labelledby="skill-plaza-heading">
    <header class="reference-page-heading">
      <h1 id="skill-plaza-heading">{{ filters.find(([id]) => id === catalogueView)[1] }}</h1>
      <button type="button" class="secondary-btn" :disabled="catalogueView === 'published'" @click="catalogueView = 'published'">发布技能 · 未开放</button>
    </header>
    <nav class="reference-tabs skill-catalogue-tabs" aria-label="技能广场导航">
      <button v-for="[id, name] in filters" :key="id" type="button" :aria-pressed="catalogueView === id" @click="catalogueView = id">{{ name }}</button>
    </nav>
    <template v-if="catalogueView === 'browse'">
      <div class="reference-panel reference-filter">
        <input v-model="keyword" type="search" aria-label="搜索技能" placeholder="搜索技能名称或描述">
        <select v-model="category" aria-label="技能分类"><option value="">全部分类</option><option v-for="value in ['商品展示','人物口播','后期处理']" :key="value">{{ value }}</option></select>
        <select aria-label="排序" disabled><option>热度排序 · 未开放</option></select>
      </div>
      <div class="skill-list">
      <article v-for="skill in filteredSkills" :key="skill.id" class="skill-card">
        <button type="button" class="skill-cover" :data-skill="skill.id" :aria-label="'查看' + skill.name + '详情'" @click="showDetails(skill)">
          <Icon :name="skill.icon" />
        </button>
        <div class="skill-card-body">
          <h2>{{ skill.name }}</h2>
          <p>{{ skill.summary }}</p>
          <div class="skill-formats" aria-label="支持的素材">
            <span v-if="skill.id === 'COMMERCE'"><Icon name="image" />图片</span>
            <span><Icon name="video" />视频</span>
          </div>
          <div class="skill-card-actions">
            <button type="button" class="secondary-btn" @click="showDetails(skill)">详情</button>
            <button type="button" class="primary-btn" aria-haspopup="dialog"
              :disabled="creating || !canvasAvailable" @click="showSetup(skill)">{{ canvasAvailable ? '使用技能' : '使用技能 · 未开放' }}</button>
          </div>
        </div>
      </article>
      </div>
      <p v-if="!filteredSkills.length" class="reference-panel">暂无匹配技能。</p>
    </template>
    <div v-else-if="catalogueView === 'usage'" class="reference-table-shell">
      <table class="reference-table">
        <thead><tr><th scope="col">技能名称</th><th scope="col">消耗</th><th scope="col">任务 ID</th><th scope="col">使用时间</th></tr></thead>
        <tbody><tr><td colspan="4" class="reference-table-empty">技能使用记录 · 未开放</td></tr></tbody>
      </table>
    </div>
    <div v-else class="reference-panel">
      <p>{{ catalogueView === 'favorites' ? '技能收藏' : '技能发布和审核' }} · 未开放</p>
    </div>

    <dialog ref="previewDialog" class="modal" aria-labelledby="skill-details-title" @cancel.prevent="closeDetails" @click.self="closeDetails">
      <template v-if="previewSkill">
        <header class="modal-head"><h2 id="skill-details-title" class="modal-title">{{ previewSkill.name }}</h2>
          <button class="modal-close" type="button" aria-label="关闭" @click="closeDetails"><Icon name="close" /></button>
        </header>
        <div class="modal-body">
          <p>{{ previewSkill.summary }}</p><h3>配置说明</h3><p class="modal-copy">{{ previewSkill.configuration }}</p>
          <div class="account-actions">
            <button type="button" class="primary-btn" :disabled="!canvasAvailable"
              @click="showSetup(previewSkill); closeDetails()">{{ canvasAvailable ? '应用到工作台' : '应用到工作台 · 未开放' }}</button>
            <button type="button" class="secondary-btn" disabled>收藏 · 未开放</button>
            <button type="button" class="secondary-btn" disabled>分享 · 未开放</button>
          </div>
        </div>
      </template>
    </dialog>

    <dialog ref="setupDialog" class="modal skill-setup" aria-labelledby="skill-setup-title" @cancel.prevent="closeSetup">
      <header v-if="selectedSkill" class="modal-head">
        <h2 id="skill-setup-title" class="modal-title">{{ selectedSkill.name }} · {{ audioSkill ? '选择项目' : '选择项目和工作台' }}</h2>
        <button type="button" class="modal-close" aria-label="关闭" :disabled="creating" @click="closeSetup">
          <Icon name="close" />
        </button>
      </header>
      <form v-if="selectedSkill" class="modal-body" @submit.prevent="openWorkbench">
        <template v-if="owner">
          <p v-if="loading" role="status">正在读取项目…</p>
          <p v-else-if="audioSkill && !projects.length && !error">请先在项目画布中生成视频。 <a class="text-btn" href="#canvas">打开项目画布</a></p>
          <div v-else class="skill-settings">
            <ComposerSelect v-model="destination" variant="field" label="项目" :options="projectOptions"
              :disabled="creating" />
            <label v-if="destination === newProject" class="skill-title">
              项目名称
              <input v-model="title" maxlength="60" autocomplete="off" :disabled="creating" required placeholder="输入项目名称">
            </label>
            <fieldset v-if="!audioSkill" class="skill-choices" :disabled="creating">
              <legend>工作台</legend>
              <label v-for="option in medium" :key="option.value">
                <input v-model="type" type="radio" name="skill-media" :value="option.value">
                <Icon :name="option.icon" />{{ option.label }}
              </label>
            </fieldset>
            <fieldset v-if="!audioSkill" class="skill-choices" :disabled="creating">
              <legend>使用方式</legend>
              <label>
                <input v-model="source" type="radio" name="skill-source" value="EXISTING" :disabled="destination === newProject">
                增强已有作品
              </label>
              <label>
                <input v-model="source" type="radio" name="skill-source" value="NEW">
                生成新作品
              </label>
            </fieldset>
            <p v-if="audioSkill" class="skill-note">在视频工作台选择已有视频，完成后保存为新版本。</p>
            <p v-else-if="source === 'EXISTING'" class="skill-note">在工作台选择画布上的成品，完成后保存为新增强版。</p>
          </div>
          <p v-if="error" role="alert" class="skill-error">{{ error }} <button type="button" class="text-btn" @click="loadProjects">重新读取项目</button></p>
        </template>
        <div class="skill-actions">
          <button type="button" class="secondary-btn" :disabled="creating" @click="closeSetup">取消</button>
          <button v-if="owner" type="submit" class="primary-btn" :disabled="!canOpen">{{ creating ? '正在创建项目…' : '打开工作台' }}</button>
          <button v-else type="button" class="primary-btn" @click="emit('login')">登录并选择项目</button>
        </div>
      </form>
    </dialog>
  </section>
</template>

<style scoped>
.skill-catalogue-tabs { margin-bottom: 16px; }
.skill-cover { display: grid; place-content: center; width: 100%; aspect-ratio: 16/9; border: 0; border-bottom: 1px solid var(--theme-line); background: radial-gradient(ellipse at 45% 20%,#6c49c95e,transparent 75%),var(--theme-surface-raised); color: #c5b2ff; }
.skill-cover[data-skill='MUSIC'] { background: radial-gradient(ellipse at 45% 20%,#3f81b35d,transparent 75%),var(--theme-surface-raised); color: #a6dbff; }
.skill-cover[data-skill='VOICE'] { background: radial-gradient(ellipse at 45% 20%,#6f62dd5d,transparent 75%),var(--theme-surface-raised); color: #bcb9ff; }
.skill-cover .icon { width: 37px; height: 37px; }
.skill-card-actions { display: flex; flex-wrap: wrap; gap: 6px; }
.skill-list { display: grid; grid-template-columns: repeat(4,minmax(0,1fr)); gap: 16px; }
.skill-card {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--theme-surface);
  border: 1px solid var(--theme-line);
  border-radius: 16px;
}
.skill-card-body { flex: 1; display: grid; justify-items: start; grid-template-rows: auto 1fr auto auto; padding: 15px; gap: 10px; }
@media (max-width: 870px) { .skill-list { grid-template-columns: repeat(2,minmax(0,1fr)); } }
@media (max-width: 430px) { .skill-list { grid-template-columns: minmax(0,1fr); } }
.skill-card h2 { font-size: 18px; margin: 0; }
.skill-card p, .skill-setup p { margin: 0; color: var(--hint); line-height: 1.5; }
.skill-setup {
  background: linear-gradient(150deg, var(--theme-surface-raised), var(--theme-surface));
  border-color: var(--theme-line);
  max-height: calc(100dvh - 34px);
}
.skill-formats, .skill-formats span { display: flex; align-items: center; gap: 8px; }
.skill-formats span {
  color: var(--hint);
  border: 1px solid var(--theme-line);
  border-radius: 20px;
  padding: 3px 8px;
  font-size: 12px;
}
.skill-formats .icon, .skill-choices .icon { width: 15px; height: 15px; }
.skill-settings { display: grid; gap: 16px; }
.skill-actions { display: flex; justify-content: flex-end; flex-wrap: wrap; gap: 8px; margin-top: 20px; }
.skill-title { display: grid; gap: 5px; font-size: 13px; }
.skill-title input {
  min-height: 36px;
  padding: 7px 10px;
  background: var(--theme-surface-raised);
  border: 1px solid var(--theme-line);
  border-radius: 8px;
  color: var(--ink);
}
.skill-choices { display: flex; flex-wrap: wrap; gap: 10px; border: 0; padding: 0; margin: 0; }
.skill-choices legend { padding: 0; margin-bottom: 6px; font-size: 13px; }
.skill-choices label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  border: 1px solid var(--theme-line);
  border-radius: 8px;
  padding: 6px 10px;
  cursor: pointer;
  font-size: 13px;
}
.skill-choices label:has(input:checked) { border-color: var(--theme-accent); background: var(--theme-tint); }
.skill-choices label:has(input:disabled) { opacity: .55; cursor: default; }
.skill-choices input { margin: 0; accent-color: var(--theme-accent); }
.skill-note { font-size: 13px; }
.skill-setup .skill-error { margin-top: 12px; color: var(--danger, #ef9a98); font-size: 13px; }
</style>
