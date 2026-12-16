<script setup>
defineProps({
  entries: { type: Array, required: true },
})
const emit = defineEmits(['select'])
</script>

<template>
  <div class="case-masonry">
    <button v-for="work in entries" :key="work.title" type="button" class="case-tile"
      :style="{ aspectRatio: work.dimensions.join('/') }" @click="emit('select', work)">
      <img :src="work.src" alt="" :width="work.dimensions[0]" :height="work.dimensions[1]" loading="lazy" decoding="async">
      <span class="case-type">{{ work.kind === 'video' ? '视频' : '图片' }}</span>
      <span class="case-ratio">{{ work.ratio }}</span>
      <span class="case-caption">
        <strong>{{ work.title }}</strong>
        <small>{{ work.section }} · {{ work.note }}</small>
      </span>
    </button>
  </div>
</template>

<style scoped>
.case-masonry { column-count: 4; column-gap: 16px; }
.case-tile { position: relative; display: block; width: 100%; max-height: 500px; margin: 0 0 16px; padding: 0; overflow: hidden; break-inside: avoid; border: 1px solid var(--theme-line); border-radius: 14px; background: var(--theme-surface-raised); color: #fff; text-align: left; isolation: isolate; transition: border-color .22s, transform .22s; }
.case-tile:hover { border-color: var(--theme-accent); transform: translateY(-2px); }
.case-tile img { display: block; width: 100%; height: 100%; object-fit: cover; }
.case-tile::after { content: ""; position: absolute; inset: 0; pointer-events: none; background: linear-gradient(180deg,#08050f14 32%,#08050fdd 100%); }
.case-type, .case-ratio, .case-caption { position: absolute; z-index: 1; }
.case-type, .case-ratio { top: 10px; padding: 4px 7px; background: #0c081cb8; font-size: 11px; line-height: 1.2; }
.case-type { left: 10px; border: 1px solid #ffffff26; border-radius: 999px; }
.case-ratio { right: 10px; border-radius: 6px; font-variant-numeric: tabular-nums; }
.case-caption { inset: auto 12px 12px; display: grid; gap: 4px; }
.case-caption strong { font-size: 14px; }
.case-caption small { color: #e4ddf4; line-height: 1.4; font-size: 11.5px; }
@media (max-width: 880px) { .case-masonry { column-count: 3; } }
@media (max-width: 600px) { .case-masonry { column-count: 2; column-gap: 10px; } .case-tile { margin-bottom: 10px; border-radius: 10px; min-height: 118px; } .case-caption { inset: auto 8px 8px; } .case-caption strong { font-size: 12px; } .case-caption small { font-size: 10px; } }
</style>
