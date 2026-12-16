<script setup>
import { caseCategories } from './case-catalog'

const selected = defineModel({ type: String, required: true })
</script>

<template>
  <div class="case-filters" role="group" aria-label="案例分类">
    <button v-for="name in ['全部', ...caseCategories]" :key="name" type="button"
      :aria-pressed="selected === name" @click="selected = name">{{ name }}</button>
  </div>
</template>

<style scoped>
.case-filters { display: flex; flex-wrap: wrap; gap: 5px; margin: 16px 0; }
.case-filters button { min-height: 32px; padding: 5px 16px; border: 1px solid var(--button-line); border-radius: 9px; color: var(--hint); background: var(--button-surface); font-size: 13px; }
.case-filters button:hover:not(:disabled) { border-color: var(--button-hover-line); color: var(--ink); }
.case-filters button[aria-pressed='true'] { border-color: var(--button-hover-line); color: #fff; background: var(--button-gradient); box-shadow: 0 4px 18px var(--button-glow); }
@media (max-width: 600px) { .case-filters button { padding-inline: 10px; } }
</style>
