<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { caseGroups, cases } from './case-catalog'
import CaseFilters from './CaseFilters.vue'
import CasesGrid from './CasesGrid.vue'

const emit = defineEmits(['back', 'select'])
const activeCategory = ref('全部')
const visibleCount = ref(2)
const sentinel = ref(null)
const populatedGroups = caseGroups.filter(group => group.entries.length)
const activeGroups = computed(() => activeCategory.value === '全部'
  ? populatedGroups.slice(0, visibleCount.value)
  : caseGroups.filter(group => group.title === activeCategory.value))
const canLoadMore = computed(() => activeCategory.value === '全部' && visibleCount.value < populatedGroups.length)
let observer

function loadMore() {
  if (canLoadMore.value) visibleCount.value += 2
}

watch(activeCategory, () => { visibleCount.value = 2 })
watch([sentinel, visibleCount], ([node]) => {
  observer?.disconnect()
  if (!node || typeof IntersectionObserver === 'undefined') return
  observer = new IntersectionObserver(([entry]) => {
    if (entry.isIntersecting) loadMore()
  }, { rootMargin: '200px' })
  observer.observe(node)
}, { flush: 'post' })
onBeforeUnmount(() => observer?.disconnect())
</script>

<template>
  <section class="cases-library" aria-labelledby="cases-library-title">
    <header class="cases-library-head">
      <div><button type="button" class="secondary-btn" @click="emit('back')">← 返回</button><h1 id="cases-library-title">案例</h1></div>
      <p>共 {{ cases.length }} 个案例 · 按类型展示</p>
    </header>
    <CaseFilters v-model="activeCategory" />
    <section v-for="group in activeGroups" :key="group.title" class="cases-library-group">
      <h2>{{ group.title }} <small v-if="group.entries.length">{{ group.entries.length }} 个案例</small></h2>
      <CasesGrid v-if="group.entries.length" :entries="group.entries" @select="work => emit('select', work)" />
      <p v-else class="cases-library-empty">{{ group.title }}案例 · 未开放</p>
    </section>
    <div v-if="canLoadMore" ref="sentinel" class="cases-library-footer">
      <button type="button" class="secondary-btn" @click="loadMore">加载更多案例</button>
    </div>
    <p v-else-if="activeGroups.some(group => group.entries.length)" class="cases-library-footer">已显示全部{{ activeCategory === '全部' ? '' : activeCategory }}案例</p>
  </section>
</template>

<style scoped>
.cases-library { width: min(100%,1400px); margin-inline: auto; padding: 0 24px 42px; }
.cases-library-head, .cases-library-head > div { display: flex; align-items: center; gap: 16px; }
.cases-library-head { justify-content: space-between; flex-wrap: wrap; }
.cases-library-head h1, .cases-library-head p { margin: 0; }
.cases-library-head h1 { font-size: 24px; }
.cases-library-head p, .cases-library-group small, .cases-library-footer { color: var(--hint); font-size: 12px; }
.cases-library-group h2 { display: flex; align-items: center; gap: 10px; margin: 8px 0 13px; font-size: 14px; }
.cases-library-group h2::after { content: ''; flex: 1; height: 1px; background: linear-gradient(90deg,var(--theme-line),transparent); }
.cases-library-group small { font-weight: 400; }
.cases-library-empty { padding: 24px; border: 1px solid var(--theme-line); border-radius: 14px; background: var(--theme-surface); color: var(--hint); }
.cases-library-footer { display: flex; justify-content: center; margin: 0; padding: 18px 0; }
@media (max-width: 600px) { .cases-library { padding: 10px 12px 30px; } .cases-library-head { gap: 6px; } }
</style>
