<script setup>
defineProps({ compact: Boolean })
</script>

<template>
  <span class="brand-logo" :class="{ 'brand-logo-compact': compact }" role="img" aria-label="星枢 AI">
    <img class="brand-symbol" src="/assets/xingshu-mark.svg" alt="" width="40" height="40">
    <span v-if="!compact" class="brand-namegroup" aria-hidden="true">
      <span class="brand-wordmark">星枢 AI</span>
      <span class="brand-subtitle">XINGSHU STUDIO</span>
    </span>
  </span>
</template>

<style scoped>
.brand-logo { display: inline-flex; align-items: center; gap: 8px; flex: none; color: #eef1ff; line-height: 1; white-space: nowrap; }
.brand-symbol { display: block; flex: none; width: clamp(28px, 2.2vw, 40px); height: auto; aspect-ratio: 1; }
.brand-namegroup { display: grid; gap: 4px; }
.brand-wordmark { font-size: clamp(16px, 1.2vw, 21px); font-weight: 730; letter-spacing: .13em; }
.brand-subtitle { font-size: 8px; font-weight: 580; letter-spacing: .23em; color: #9ba6c8; }
.brand-logo-compact { gap: 0; }
.category-logo .brand-symbol { width: 20px; }
</style>
