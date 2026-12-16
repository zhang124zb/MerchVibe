<script setup>
import { computed, nextTick, ref, useId } from 'vue'
import { mediaReferenceKey } from './asset-library'
import AssetGeneratedMediaPicker from './AssetGeneratedMediaPicker.vue'

const props = defineProps({
  kind: { type: String, required: true },
  items: { type: Array, required: true },
  readonly: Boolean,
})
const emit = defineEmits(['add', 'add-generated', 'remove', 'role', 'session-expired'])
const instance = useId()
const source = ref(null)
const pickingGenerated = ref(false)
let sourceTrigger
const fileInput = ref(null)
const generatedButton = ref(null)
const excludedKeys = computed(() => props.items.filter(item => item.sourceType === 'TASK').map(mediaReferenceKey))
const slotCount = computed(() => props.items.filter(item => item.role === source.value?.role).length)
const availableSlots = computed(() => Math.max(0, Math.min(100 - props.items.length, (source.value?.limit ?? 100) - slotCount.value)))

const productGroups = [
  { label: '主图', role: 'MAIN', limit: 6 },
  { label: '细节图', role: 'DETAIL', limit: 9 },
  { label: '参考视频', role: 'REFERENCE_VIDEO', video: true },
]
const personGroups = [
  {
    label: '多视图（正面 / 侧面 / 背面）', role: 'MULTIVIEW',
    angles: [{ role: 'FRONT', label: '正面' }, { role: 'SIDE', label: '侧面' }, { role: 'BACK', label: '背面' }],
  },
  { label: '表情图', role: 'EXPRESSION', limit: 6 },
  { label: '细节图', role: 'DETAIL', limit: 6 },
]

const groups = computed(() => {
  const schema = props.kind === 'PERSON' ? personGroups : productGroups
  const knownRoles = new Set(schema.flatMap(group => [group.role, ...(group.angles?.map(angle => angle.role) || [])]))
  const grouped = schema.map(group => ({
    ...group,
    items: props.items.filter(item => item.role === group.role || group.angles?.some(angle => angle.role === item.role)),
    missingAngles: group.angles?.filter(angle => !props.items.some(item => item.role === angle.role)) || [],
  }))
  const otherItems = props.items.filter(item => !knownRoles.has(item.role))
  if (otherItems.length) grouped.push({ label: '其他素材', role: 'OTHER', items: otherItems, missingAngles: [] })
  return grouped
})

function selectFiles(event, target) {
  const files = Array.from(event.target.files || [])
  event.target.value = ''
  if (!files.length) return
  emit('add', { files, ...target, count: props.items.filter(item => item.role === target.role).length })
  void closeSource()
}

async function openSource(event, group, angle) {
  if (source.value?.role === (angle?.role || group.role)) return closeSource()
  sourceTrigger = event.currentTarget
  source.value = {
    group: group.role, role: angle?.role || group.role,
    label: angle ? `${angle.label}图` : group.role === 'MULTIVIEW' ? '其他视角图片' : group.label,
    video: group.video === true,
    limit: angle ? 1 : group.limit,
  }
  pickingGenerated.value = false
  await nextTick()
  fileInput.value?.focus()
}

async function closeSource() {
  const group = source.value?.group
  const trigger = sourceTrigger
  sourceTrigger = null
  source.value = null
  pickingGenerated.value = false
  await nextTick()
  if (source.value) return
  if (trigger?.isConnected) trigger.focus()
  else if (group) document.getElementById(instance + '-group-' + group)?.focus()
}

async function closePicker() {
  pickingGenerated.value = false
  await nextTick()
  generatedButton.value?.focus()
}

function addGenerated(entries) {
  if (entries.length > availableSlots.value || !source.value) return
  emit('add-generated', { entries, role: source.value.role })
  void closeSource()
}

function escapeSource(event, group) {
  if (source.value?.group !== group) return
  event.stopPropagation()
  event.preventDefault()
  if (pickingGenerated.value) void closePicker()
  else void closeSource()
}

function mediaLabel(item, group) {
  return item.label || group.angles?.find(angle => angle.role === item.role)?.label || group.label
}

function roleOptions(item) {
  if (item.type === 'VIDEO') return [['REFERENCE_VIDEO', '参考视频']]
  if (props.kind === 'PERSON') return [
    ['FRONT', '正面'], ['SIDE', '侧面'], ['BACK', '背面'], ['MULTIVIEW', '其他视角'], ['EXPRESSION', '表情图'], ['DETAIL', '细节图'],
  ]
  return [['MAIN', '主图'], ['DETAIL', '细节图']]
}
</script>

<template>
  <section v-for="group in groups" :key="group.role" class="asset-media-group" @keydown.esc="escapeSource($event, group.role)">
    <div :id="instance + '-group-' + group.role" tabindex="-1" class="asset-media-title">{{ group.label }}<template v-if="group.limit">（最多 {{ group.limit }} 张）</template></div>
    <div class="asset-media-grid" :class="{ 'asset-media-grid-wide': group.video }">
      <div v-for="item in group.items" :key="item.id" class="asset-media-entry">
        <div class="asset-media-thumb" :class="{ 'asset-media-portrait': group.angles }">
          <a :href="item.url" target="_blank" rel="noopener" :aria-label="`预览${mediaLabel(item, group)}`">
            <img v-if="item.type === 'IMAGE'" :src="item.url" :alt="mediaLabel(item, group)" loading="lazy">
            <video v-else-if="item.type === 'VIDEO'" :src="item.url" :poster="item.posterUrl" preload="none" muted playsinline aria-hidden="true"></video>
            <span v-if="item.type === 'VIDEO'" class="asset-video-label">视频</span>
          </a>
          <button v-if="!readonly" type="button" class="asset-media-remove" :aria-label="`移除${mediaLabel(item, group)}`"
            @click="emit('remove', item)">×</button>
        </div>
        <select v-if="!readonly && group.role === 'OTHER'" class="asset-media-role" :aria-label="'归类' + mediaLabel(item, group)"
          value="" @change="$event.target.value && emit('role', item, $event.target.value)">
          <option value="" disabled>归类</option>
          <option v-for="[role, label] in roleOptions(item)" :key="role" :value="role">{{ label }}</option>
        </select>
      </div>
      <template v-if="!readonly && items.length < 100 && group.role !== 'OTHER' && (!group.limit || group.items.length < group.limit)">
        <button v-for="angle in group.missingAngles" :key="angle.role" type="button" class="asset-media-upload asset-media-portrait"
          :aria-label="`添加${angle.label}图`" :aria-expanded="source?.role === angle.role" @click="openSource($event, group, angle)">
          <span aria-hidden="true">＋</span><small aria-hidden="true">{{ angle.label }}</small>
        </button>
        <button type="button" class="asset-media-upload" :class="{ 'asset-media-portrait': group.angles }"
          :aria-label="`添加${group.role === 'MULTIVIEW' ? '其他视角图片' : group.label}`" :aria-expanded="source?.role === group.role"
          @click="openSource($event, group)">
          <span aria-hidden="true">＋</span>
        </button>
      </template>
      <p v-else-if="!group.items.length" class="asset-media-empty">暂无素材</p>
    </div>
    <div v-if="!readonly && source?.group === group.role" class="asset-media-sources" :aria-label="'添加' + source.label" role="group">
      <AssetGeneratedMediaPicker v-if="pickingGenerated" :key="source.role" :video="source.video"
        :limit="availableSlots" :excluded-keys="excludedKeys"
        @select="addGenerated" @cancel="closePicker" @session-expired="emit('session-expired')" />
      <div v-else class="asset-media-source-actions">
        <label class="secondary-btn asset-media-local">
          本地上传
          <input :ref="node => fileInput = node" type="file" :accept="source.video ? 'video/mp4' : 'image/jpeg,image/png'" aria-label="本地上传"
            :multiple="source.limit !== 1" :disabled="!availableSlots" @change="selectFiles($event, source)">
        </label>
        <button :ref="node => generatedButton = node" type="button" class="secondary-btn" :disabled="!availableSlots"
          @click="pickingGenerated = true">从我的生成作品选择</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.asset-media-group { display: grid; gap: 8px; }
.asset-media-title { color: var(--hint); font-size: 13px; }
.asset-media-grid { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 8px; align-items: start; }
.asset-media-grid-wide { grid-template-columns: repeat(auto-fill, minmax(clamp(75px, 4.15vw, 106px), 1fr)); }
.asset-media-entry { display: grid; gap: 4px; min-width: 0; }
.asset-media-role { min-width: 0; font-size: 11px; }
.asset-media-thumb, .asset-media-upload {
  position: relative;
  min-width: 0;
  aspect-ratio: 1;
  border: 1px solid var(--theme-line);
  border-radius: 6px;
  background: var(--theme-surface-raised);
}
.asset-media-portrait { aspect-ratio: 9 / 16; }
.asset-media-grid-wide .asset-media-thumb, .asset-media-grid-wide .asset-media-upload { aspect-ratio: 16 / 9; }
.asset-media-thumb a { display: block; width: 100%; height: 100%; overflow: hidden; border-radius: inherit; }
.asset-media-thumb img, .asset-media-thumb video { display: block; width: 100%; height: 100%; object-fit: cover; }
.asset-video-label { position: absolute; bottom: 4px; left: 4px; color: #eae3f9; background: #0b0718bc; padding: 0 3px; border-radius: 3px; font-size: 10px; }
.asset-media-upload {
  display: grid;
  place-content: center;
  justify-items: center;
  padding: 0;
  border-style: dashed;
  color: var(--hint);
  background: #17112d;
  font-size: 19px;
  cursor: pointer;
}
.asset-media-upload small { font-size: 11px; }
.asset-media-upload:hover, .asset-media-upload:focus-visible { border-color: var(--theme-accent); color: var(--fg); }
.asset-media-sources { min-width: 0; }
.asset-media-source-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.asset-media-source-actions .asset-media-local { display: inline-grid; align-items: center; position: relative; min-width: max-content; }
.asset-media-local:focus-within { outline: 2px solid var(--theme-accent); outline-offset: 2px; }
.asset-media-local input { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: pointer; }
.asset-media-remove {
  position: absolute;
  top: 2px;
  right: 2px;
  display: grid;
  place-items: center;
  width: 22px;
  height: 22px;
  padding: 0;
  border: 1px solid var(--theme-line);
  border-radius: 5px;
  background: #0b0718ee;
  color: #fff;
  cursor: pointer;
}
.asset-media-empty { grid-column: 1 / -1; margin: 0; color: var(--hint); font-size: 12px; }
</style>
