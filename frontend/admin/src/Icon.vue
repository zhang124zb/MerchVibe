<script setup>
defineProps({ name: String, size: { type: Number, default: 20 } })

const icons = {
  grid: 'M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z',
  queue: 'M8 6h13M8 12h13M8 18h13M3 6h.01M3 12h.01M3 18h.01',
  cube: 'M12 2 3 7v10l9 5 9-5V7l-9-5Zm0 20V12M3 7l9 5 9-5',
  link: 'M10 13a4 4 0 0 0 6 .5l4-4a4 4 0 0 0-5.7-5.7l-2 2M14 11a4 4 0 0 0-6-.5l-4 4a4 4 0 0 0 5.7 5.7l2-2',
  shield: 'm12 22 1-.5c5-2.6 7-6 7-11V5l-8-3-8 3v5.5c0 5 2 8.4 7 11l1 .5Zm-3-10 2 2 4-4',
  audit: 'M6 3h8l4 4v14H6zM14 3v5h4M9 12h6m-6 4h6',
  search: 'M21 21l-4.4-4.4M19 11a8 8 0 1 1-16 0 8 8 0 0 1 16 0Z',
  moon: 'M21 13.5A9 9 0 0 1 10.5 3 9 9 0 1 0 21 13.5ZM17 4v4m-2-2h4',
  sun: 'M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19m0-14-1.5 1.5m-11 11L5 19m11-7a4 4 0 1 1-8 0 4 4 0 0 1 8 0Z',
  bell: 'M18 8a6 6 0 1 0-12 0c0 7-3 8-3 9h18c0-1-3-2-3-9M10 21h4',
  plus: 'M12 5v14M5 12h14',
  arrow: 'M5 12h14m-6-6 6 6-6 6',
  refresh: 'M20 7V3m0 4h-4M4 17v4m0-4h4M20 7a9 9 0 0 0-15 0M4 17a9 9 0 0 0 15 0',
  pulse: 'M2 12h5l3-8 4 16 3-8h5',
  check: 'm5 12 5 5L20 7',
  film: 'M3 8h18v13H3zM3 8l-1-4 17-3 1 4L3 8Zm4-6 3 4m3-5 3 4',
  image: 'M3 3h18v18H3zM3 17l6-6 5 5 3-3 4 4M16 8h.01',
  folder: 'M3 6h7l2 3h9v11H3z',
  user: 'M20 21a8 8 0 0 0-16 0m13-14a5 5 0 1 1-10 0 5 5 0 0 1 10 0Z',
  close: 'm6 6 12 12M6 18 18 6',
  menu: 'M4 6h16M4 12h16M4 18h16',
  download: 'M12 3v12m-4-4 4 4 4-4M4 16v5h16v-5',
  clock: 'M12 6v6l4 2m5-2a9 9 0 1 1-18 0 9 9 0 0 1 18 0Z',
  eye: 'M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7-10-7-10-7Zm13 0a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z',
  'eye-off': 'm3 3 18 18M10.5 5.1 12 5c6.5 0 10 7 10 7a18 18 0 0 1-3.2 4.1M6.1 6.1A21 21 0 0 0 2 12s3.5 7 10 7a11 11 0 0 0 5.2-1.3M10 10a3 3 0 0 0 4 4',
  text: 'M4 4h16v12h-9l-5 5v-5H4V4Zm4 4h8m-8 4h6',
}
</script>

<template>
  <svg aria-hidden="true" :width="size" :height="size" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
    <path :d="icons[name] || icons.grid"/>
  </svg>
</template>
