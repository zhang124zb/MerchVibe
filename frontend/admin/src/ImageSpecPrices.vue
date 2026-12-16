<script setup>
import { computed } from 'vue'
import { formatBalance, vBalanceInput } from './balance.js'
import { imageSpecRows } from './image-specs.js'

const props = defineProps({
  modelValue: { type: Array, required: true },
  qualities: Array,
  readonly: Boolean,
})
const emit = defineEmits(['update:modelValue'])
const rows = computed(() => imageSpecRows(props.modelValue, props.qualities))

function edit(row, change) {
  emit('update:modelValue', [...props.modelValue.filter(item => item.quality !== row.quality), { ...row, ...change }])
}

function updateSupport(row, supported) {
  edit(row, supported ? { supported } : { supported, enabled: false, points: null })
}
</script>

<template>
  <section class="image-price-config" aria-label="图片清晰度与费用">
    <strong>图片清晰度与费用</strong>
    <p v-if="!readonly" class="muted">勾选供应商支持的清晰度。向用户开放时填写单张费用，画面比例免费。</p>
    <table class="image-price-table">
      <thead><tr><th scope="col">清晰度</th><th scope="col">支持</th><th scope="col">开放</th><th scope="col">单张费用</th></tr></thead>
      <tbody>
        <tr v-for="row in rows" :key="row.quality">
          <th scope="row">{{ row.quality }}<small v-if="row.quality === '4K'">放大输出</small></th>
          <template v-if="readonly">
            <td>{{ row.supported ? '支持' : '未支持' }}</td>
            <td>{{ row.enabled ? '已开放' : '未开放' }}</td>
            <td>{{ formatBalance(row.points) }}</td>
          </template>
          <template v-else>
            <td><input type="checkbox" :checked="row.supported" :aria-label="`${row.quality} 支持`"
              @change="updateSupport(row, $event.target.checked)"></td>
            <td><input type="checkbox" :checked="row.enabled" :disabled="!row.supported" :aria-label="`${row.quality} 开放`"
              @change="edit(row, { enabled: $event.target.checked })"></td>
            <td><input type="number" min="0.01" max="10000" step="0.01" placeholder="费用"
              :aria-label="`${row.quality} 单张费用`" :value="row.points" v-balance-input :required="row.enabled" :disabled="!row.supported"
              @input="edit(row, { points: $event.target.value || null })"></td>
          </template>
        </tr>
      </tbody>
    </table>
  </section>
</template>

<style scoped>
.image-price-config { min-width: 0; margin: 4px 0 14px; }
.image-price-config p { margin: 6px 0 9px; font-size: 12px; line-height: 1.5; }
.image-price-table { width: 100%; margin-top: 8px; border-collapse: collapse; font-size: 13px; }
.image-price-table th, .image-price-table td { padding: 7px 8px; border: 1px solid var(--line); }
.image-price-table th { white-space: nowrap; color: var(--ink); background: var(--field); }
.image-price-table th small { display: block; color: var(--muted); font-size: 11px; font-weight: 400; }
.image-price-table input[type='checkbox'] { accent-color: var(--accent); margin: 0; }
.image-price-table input[type='number'] { width: 100%; min-width: 54px; border: 1px solid var(--line); border-radius: 5px;
  background: var(--field); color: var(--ink); padding: 4px; font: inherit; }
.image-price-table input:disabled { opacity: .55; }
</style>
