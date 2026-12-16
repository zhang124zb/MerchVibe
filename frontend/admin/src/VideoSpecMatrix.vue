<script setup>
import { computed } from 'vue'
import { formatBalance, isBalanceAmount, parseBalanceInput, vBalanceInput } from './balance.js'
import { defaultVideoSpec, videoQualities, videoSpecMatrix } from './video-specs.js'

const props = defineProps({
  modelValue: { type: Array, required: true },
  combinations: Array,
  defaultSpec: Object,
  readonly: Boolean,
})
const emit = defineEmits(['update:modelValue', 'update:defaultSpec'])
const rows = computed(() => props.readonly ? props.modelValue : videoSpecMatrix(props.modelValue, props.combinations))
const durations = computed(() => [...new Set([
  ...rows.value.map(row => row.duration), ...(props.readonly ? [] : [5, 10, 30, 60]),
])].sort((left, right) => left - right))
const shownQualities = computed(() => props.readonly
  ? rows.value.map(row => row.quality) : [...rows.value.map(row => row.quality), '720P'])
const qualityGroups = computed(() => videoQualities.filter(quality => shownQualities.value.includes(quality)).map(quality => ({
  quality, options: durations.value.map(duration => ({ duration, row: rows.value.find(row => row.quality === quality && row.duration === duration) })),
})))
const openCount = computed(() => rows.value.filter(row => row.supported && row.enabled && isBalanceAmount(parseBalanceInput(row.points))).length)
const openOptions = computed(() => rows.value.filter(row => row.supported && row.enabled))
const defaultOption = computed(() => defaultVideoSpec(rows.value, props.defaultSpec))
const optionKey = row => row ? `${row.quality}/${row.duration}` : ''

function edit(choice, change) {
  emit('update:modelValue', rows.value.map(row => row === choice ? { ...row, ...change } : row))
}

function updateEnabled(choice, enabled) {
  edit(choice, { supported: enabled, enabled })
}

function updateDefault(key) {
  const option = openOptions.value.find(row => optionKey(row) === key)
  if (option) emit('update:defaultSpec', { quality: option.quality, duration: option.duration })
}

function updatePoints(choice, input) {
  edit(choice, { points: input.value || null })
}
</script>

<template>
  <section class="video-price-config" aria-label="视频规格与费用">
    <div class="video-price-heading">
      <strong>视频规格与费用</strong>
      <span>{{ openCount }} 个已开放规格</span>
    </div>
    <p v-if="!readonly" class="muted">勾选要开放的组合并填写单条费用。发布模型修订后，创作端显示已勾选组合。</p>
    <label v-if="!readonly && openOptions.length" class="default-video-spec">
      默认规格
      <select :value="optionKey(defaultOption)" @change="updateDefault($event.target.value)">
        <option v-for="option in openOptions" :key="optionKey(option)" :value="optionKey(option)">
          {{ option.quality }} / {{ option.duration }} 秒
        </option>
      </select>
    </label>
    <p v-if="readonly && defaultOption" class="muted">默认规格 {{ defaultOption.quality }} / {{ defaultOption.duration }} 秒</p>
    <p v-if="!rows.length" class="muted">此型号暂无可配置的视频规格。</p>
    <div v-else class="video-price-scroll" tabindex="0" aria-label="清晰度与时长价目表">
      <table class="video-price-matrix">
        <thead>
          <tr>
            <th scope="col">清晰度</th>
            <th v-for="duration in durations" :key="duration" scope="col">{{ duration }} 秒</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="{ quality, options } in qualityGroups" :key="quality">
            <th scope="row">{{ quality }}</th>
            <td v-for="{ duration, row } in options" :key="duration" :class="{ 'price-cell-enabled': row?.enabled }">
              <span v-if="!row" class="muted supplier-unavailable">供应商不支持</span>
              <template v-else-if="readonly">
                <span>{{ !row.supported ? '未支持' : row.enabled ? '已开放' : '未开放' }}</span>
                <strong v-if="row.points != null">{{ formatBalance(row.points) }}</strong>
              </template>
              <template v-else>
                <label>
                  <input type="checkbox" :checked="row.enabled" :aria-label="`${quality} ${row.duration} 秒开放`"
                    @change="updateEnabled(row, $event.target.checked)">
                  开放
                </label>
                <input type="number" :value="row.points" v-balance-input :required="row.enabled" :disabled="!row.enabled" min="0.01" max="10000"
                  step="0.01" placeholder="费用" :aria-label="`${quality} ${row.duration} 秒费用`"
                  @input="updatePoints(row, $event.target)">
              </template>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>

<style scoped>
.video-price-config { min-width: 0; margin: 4px 0 14px; }
.video-price-heading { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 6px; }
.video-price-heading span, .video-price-config p { color: var(--muted); font-size: 12px; }
.video-price-config p { margin: 6px 0 9px; line-height: 1.5; }
.default-video-spec { display: flex; align-items: center; gap: 8px; margin-block: 8px; }
.default-video-spec select { max-width: 100%; }
.video-price-scroll { margin-top: 8px; overflow-x: auto; border: 1px solid var(--line); border-radius: 9px; }
.video-price-matrix { min-width: 536px; width: 100%; border-collapse: collapse; font-size: 12px; }
.video-price-matrix th, .video-price-matrix td { border: 1px solid var(--line); padding: 7px 6px; }
.video-price-matrix th { white-space: nowrap; color: var(--ink); background: var(--field); }
.video-price-matrix td { min-width: 69px; vertical-align: top; }
.video-price-matrix td span, .video-price-matrix td strong { display: block; }
.video-price-matrix td strong { margin-top: 4px; }
.video-price-matrix td.price-cell-enabled { background: var(--accent-soft); }
.video-price-matrix label { display: flex; align-items: center; gap: 4px; margin-bottom: 5px; white-space: nowrap; }
.video-price-matrix input[type='checkbox'] { accent-color: var(--accent); margin: 0; }
.video-price-matrix input[type='number'] { width: 100%; border: 1px solid var(--line); border-radius: 5px;
  background: var(--field); color: var(--ink); padding: 4px; font: inherit; }
.video-price-matrix input:disabled { opacity: .55; }
.supplier-unavailable { opacity: .7; white-space: nowrap; }
</style>
