import { fileURLToPath, URL } from 'node:url'

import tailwindcss from '@tailwindcss/vite'
import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'

import { rollboardStandalonePlugin } from './vite.rollboard-standalone'

// https://vite.dev/config/
export default defineConfig({
  plugins: [vue(), tailwindcss(), rollboardStandalonePlugin()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    proxy: {
      // 开发环境代理：/api -> 后端（同源携带 httpOnly cookie）
      '/api': {
        target: 'http://localhost:8800',
        changeOrigin: true,
      },
    },
  },
})
