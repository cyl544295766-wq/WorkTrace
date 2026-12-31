import { fileURLToPath, URL } from 'node:url'

import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// https://vite.dev/config/
export default defineConfig({
  plugins: [vue()],

  resolve: {
    alias: {
      // '@' → 项目 src 目录（tsconfig.json 的 paths 已同步配置）
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },

  server: {
    port: 5173,
    proxy: {
      // 前端请求 /api/** 时转发给本地后端，规避开发期跨域
      '/api': {
        target: process.env.WORKTRACE_PROXY_TARGET || 'http://localhost:8080',
        changeOrigin: true,
        // 后端本身就以 /api 为前缀，无需 rewrite 去掉前缀；
        // 若后端没有 /api 前缀，改为：
        // rewrite: (path) => path.replace(/^\/api/, ''),
      },
    },
  },
})
