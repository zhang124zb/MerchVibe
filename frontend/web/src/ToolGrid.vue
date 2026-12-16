<script setup>
import { tools } from './content'

defineEmits(['select'])
</script>

<template>
  <div class="tools-grid">
    <button v-for="tool in tools" :key="tool.id" class="tool-card" type="button"
      @click="$emit('select', tool)">
      <img :src="tool.image" alt="">
      <span class="tool-card-copy">
        <strong class="tool-title">{{ tool.name }}</strong>
        <span class="tool-description">{{ tool.note }}</span>
      </span>
    </button>
  </div>
</template>

<style scoped>
.tools-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
</style>
