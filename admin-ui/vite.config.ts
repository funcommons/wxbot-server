import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

// admin 挂在服务端 /admin/ 子路径下（Spring Boot 静态路由 + SPA fallback）
export default defineConfig({
  base: '/admin/',
  plugins: [vue()],
  resolve: {
    alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
  },
  server: {
    port: 5173,
    proxy: {
      '/v1/ws': { target: 'ws://127.0.0.1:8080', ws: true },   // 消息化接口的 WebSocket 绑定
      '/v1': 'http://127.0.0.1:8080',
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    // 整个 Element Plus 是一体引入的（app.use(ElementPlus)），它那一块本身就大：阈值照旧放宽，不当成问题
    chunkSizeWarningLimit: 1500,
    rollupOptions: {
      output: {
        // 第三方库各自成块：Vue 一家与 Element Plus 分开下载、分开缓存——只改业务代码发新版本时这两块的
        // 哈希不变，浏览器直接用缓存；首屏也能并行拉
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined
          return /[\\/]node_modules[\\/](element-plus|@element-plus|@popperjs|@vueuse|lodash|lodash-es|async-validator|dayjs)[\\/]/.test(id)
            ? 'element-plus'
            : 'vendor'
        },
      },
    },
  },
})
