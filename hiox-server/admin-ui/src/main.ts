import { createApp } from 'vue'
import App from './App.vue'
import './styles.css'
import { store, onAction } from '@/store'
import type { AdminView } from '@/store'

declare global {
  interface Window {
    /** Thymeleaf 骨架导航桥接：菜单点击 → Vue 视图切换。 */
    AdminUI: { go: (view: string) => void }
  }
}

const VIEW_WHITELIST: string[] = ['overview', 'conversations', 'faq', 'kb', 'models']

const app = createApp(App)
app.mount('#admin-app')

window.AdminUI = {
  go(view: string) {
    if (VIEW_WHITELIST.includes(view)) store.view = view as AdminView
  },
}

// 事件总线：视图间跳转
onAction('go', view => window.AdminUI.go(view))
