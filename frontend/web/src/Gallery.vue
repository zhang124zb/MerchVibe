<script setup>
import { computed, ref } from 'vue'
import Icon from './Icon.vue'
import BrandLogo from './BrandLogo.vue'
import { categories, gallery } from './content'

defineEmits(['select'])
const selectedCategory = ref(categories[0])
const query = ref('')
const works = gallery.map(work => ({ ...work, src: work.image }))
const matches = computed(() => works.filter(work => {
  const term = query.value.trim().toLowerCase()
  return (selectedCategory.value === categories[0] || work.category === selectedCategory.value)
    && [work.title, work.category, work.note, work.prompt].some(value => value.toLowerCase().includes(term))
}))
</script>

<template>
  <section class="gallery" aria-label="商业创作灵感">
    <div class="gallery-toolbar">
      <div class="category-list" aria-label="作品分类">
        <button v-for="category in categories" :key="category" class="category-tab"
          :class="{ active: category === selectedCategory }" :aria-pressed="category === selectedCategory"
          type="button" @click="selectedCategory = category">
          {{ category }}<BrandLogo v-if="category === '精选' && category === selectedCategory" compact class="category-logo" aria-hidden="true" />
        </button>
      </div>
      <label class="gallery-search">
        <Icon name="search" /><input v-model="query" aria-label="搜索灵感" type="search" placeholder="搜索产品与广告灵感">
      </label>
    </div>
    <h2 class="gallery-heading">{{ selectedCategory === '精选' ? '商业创作示例' : selectedCategory }}</h2>
    <div class="media-grid">
      <button v-for="work in matches" :key="work.title" class="media-card" type="button" @click="$emit('select', work)">
        <span class="media-thumb"><img :src="work.src" alt="" loading="lazy">
          <span class="media-kind"><Icon :name="work.kind === 'video' ? 'play' : 'image'" />{{ work.kind === 'video' ? '视频' : '图片' }}</span>
        </span>
        <span class="media-caption"><strong>{{ work.title }}</strong><span>{{ work.note }}</span></span>
      </button>
      <div v-if="!matches.length" class="empty-state">
        <p>没有匹配的作品。</p>
        <button class="secondary-btn" type="button" @click="query = ''; selectedCategory = '精选'">清除筛选</button>
      </div>
    </div>
  </section>
</template>
