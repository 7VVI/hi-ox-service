import { createApp } from 'vue'
import App from './App.vue'
import './styles.css'
import { store, on } from './store'

const app = createApp(App)
app.mount('#admin-app')

// Thymeleaf 骨架（侧栏菜单/面包屑为服务端渲染）通过该桥接触发 Vue 侧的视图切换
window.AdminUI = {
  go(view) {
    if (['overview', 'conversations', 'faq', 'kb', 'models'].includes(view)) {
      store.view = view
    }
  },
}

// 事件总线：视图间跳转
on('go', view => window.AdminUI.go(view))

