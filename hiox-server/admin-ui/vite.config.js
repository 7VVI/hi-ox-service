import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import tailwindcss from '@tailwindcss/vite'
import { fileURLToPath, URL } from 'node:url'

// 管理后台前端构建：
// - build.outDir 直接输出到 Spring Boot static（Thymeleaf 模板以固定路径引用，便于服务端渲染骨架）
// - dev 模式配合 vite-plugin 代理访问本地 8088 后端接口，支持 HMR
export default defineConfig({
  plugins: [vue(), tailwindcss()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5175,
    proxy: {
      // 与后端交互的全部接口前缀，开发期代理到本地服务
      '/admin/api': 'http://localhost:8088',
      '/admin/models': 'http://localhost:8088',
      '/admin/kb': 'http://localhost:8088',
      '/admin/faq': 'http://localhost:8088',
    },
  },
  build: {
    // 输出到 Spring Boot static，Thymeleaf 模板按固定文件名引用（内部系统，不散列）
    outDir: '../src/main/resources/static/admin',
    emptyOutDir: true,
    rollupOptions: {
      output: {
        entryFileNames: 'assets/admin-app.js',
        chunkFileNames: 'assets/[name].js',
        // CSS 文件名由 rolldown 决定（当前单入口产出 index.css），模板 <link> 引用须与其一致
        assetFileNames: 'assets/[name][extname]',
      },
    },
  },
})
