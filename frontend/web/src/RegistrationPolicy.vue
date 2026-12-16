<script setup>
import { computed, onMounted, ref } from 'vue'
import agreementText from './content/user-agreement.txt?raw'

const props = defineProps({ kind: { type: String, required: true } })
const emit = defineEmits(['close'])
const heading = ref(null)
const documents = agreementText.replace(/^\uFEFF/, '').split(/\r?\n---\r?\n/).map(section => {
  const [title, ...lines] = section.trim().split(/\r?\n/)
  return { title, lines }
})
const document = computed(() => documents[props.kind === 'privacy' ? 1 : 0])
const isHeading = line => /^(第[一二三四五六七八九十百]+章|[一二三四五六七八九十]+、)/.test(line)

onMounted(() => {
  heading.value?.focus({ preventScroll: true })
  heading.value?.scrollIntoView({ block: 'nearest' })
})
</script>

<template>
  <section class="registration-policy" aria-labelledby="registration-policy-title" @keydown.esc.stop.prevent="emit('close')">
    <button type="button" class="secondary-btn policy-back" @click="emit('close')">返回注册</button>
    <h3 id="registration-policy-title" ref="heading" tabindex="-1">{{ document.title }}</h3>
    <div class="policy-copy" tabindex="0" role="region" :aria-label="`${document.title}全文`">
      <p v-for="(line, index) in document.lines" :key="index" :class="{ 'policy-chapter': isHeading(line) }">{{ line }}</p>
    </div>
    <div class="account-actions">
      <button type="button" class="secondary-btn" @click="emit('close')">返回注册并继续</button>
    </div>
  </section>
</template>

<style scoped>
.registration-policy { min-width: 0; }
.registration-policy h3 { margin: 16px 0 12px; color: var(--ink); font-size: 18px; line-height: 1.5; }
.policy-back { min-height: 40px; }
.policy-copy {
  max-height: min(52vh, 460px);
  max-block-size: min(52dvh, 460px);
  overflow: auto;
  overscroll-behavior: contain;
  padding: 14px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: #08050f59;
  color: var(--ink);
  font-size: 13px;
  line-height: 1.85;
  overflow-wrap: anywhere;
}
.policy-copy p { margin: 0 0 12px; white-space: pre-wrap; }
.policy-copy p:last-child { margin-bottom: 0; }
.policy-copy .policy-chapter { margin-top: 22px; font-size: 14px; font-weight: 700; }
.policy-copy .policy-chapter:first-child { margin-top: 0; }
.policy-copy:focus-visible { outline: 2px solid var(--cyan); outline-offset: 3px; }
</style>
