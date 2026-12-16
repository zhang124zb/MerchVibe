import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

const apiPort = Number(process.env.STUDIO_ADMIN_API_PORT || 8081)
if (!Number.isInteger(apiPort) || apiPort < 1024 || apiPort > 65535) throw new Error('Invalid admin API port')
const proxy = {
  '^/api/admin/v1(?:/|$)': { target: `http://127.0.0.1:${apiPort}`, changeOrigin: true },
}

export default defineConfig({
  plugins: [vue()],
  server: { host: '127.0.0.1', port: 5174, strictPort: true, proxy },
  preview: { host: '127.0.0.1', port: 4174, strictPort: true, proxy },
})
