<script setup>
import { ref, watch } from 'vue'
import Icon from './Icon.vue'

const props = defineProps({
  src: String,
  status: { type: String, required: true },
  video: Boolean,
})
const failedSrc = ref('')
watch(() => props.src, () => { failedSrc.value = '' })
</script>

<template>
  <span class="media-thumb task-thumb">
    <img v-if="src && failedSrc !== src" :key="src" :src="src" alt="" loading="lazy" decoding="async"
      @error="failedSrc = $event.target.getAttribute('src')">
    <Icon v-else :name="video ? 'film' : 'image'" />
    <span class="media-kind">
      <Icon v-if="video && src && failedSrc !== src" name="play" />
      {{ status }}
    </span>
  </span>
</template>
