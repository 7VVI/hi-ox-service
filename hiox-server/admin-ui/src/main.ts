import { createApp } from 'vue'
import App from './App.vue'
import './styles.css'
import { store, onAction } from '@/store'
import type { AdminView } from '@/store'

declare global {
  interface Window {
    /** Thymeleaf 骨架导航桥接：菜单点击 → Vue 视图切换；顶部栏折叠/刷新。 */
    AdminUI: {
      go: (view: string) => void
      toggleSidebar: () => void
      refresh: () => void
    }
    /** TEMP-DEBUG：Vue errorHandler 捕获的最近错误。 */
    __adminErr?: string
  }
}

const VIEW_WHITELIST: string[] = ['overview', 'conversations', 'feedback', 'faq', 'kb', 'models', 'skills', 'plugins']

const app = createApp(App)
// TEMP-DEBUG
app.config.errorHandler = (err, _inst, info) => {
  ;(window as any).__adminErr = String((err as Error).stack || err) + ' | info=' + info
}
app.mount('#admin-app')

window.AdminUI = {
  go(view: string) {
    if (VIEW_WHITELIST.includes(view)) store.view = view as AdminView
  },
  toggleSidebar() {
    document.body.classList.toggle('sb-mini')
  },
  refresh() {
    window.dispatchEvent(new CustomEvent('adminui:refresh'))
  },
}

// 事件总线：视图间跳转
onAction('go', view => window.AdminUI.go(view))
