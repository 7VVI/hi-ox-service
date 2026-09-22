import { createApp } from 'vue'
import App from './App.vue'
import './styles.css'
import { store, onAction } from '@/store'
import type { AdminView } from '@/store'

declare global {
  interface Window {
    /** Thymeleaf 骨架导航桥接：菜单点击 → Vue 视图切换；顶部栏折叠/刷新/退出登录。 */
    AdminUI: {
      go: (view: string) => void
      toggleSidebar: () => void
      refresh: () => void
      logout: () => void
    }
    /** TEMP-DEBUG：Vue errorHandler 捕获的最近错误。 */
    __adminErr?: string
  }
}

/**
 * 壳级确认弹窗（替代浏览器原生 confirm，风格与后台一致）。
 * 动态注入 DOM，Esc / 点遮罩 = 取消，确认/取消经 Promise 返回。
 */
function confirmDialog(title: string, message: string, confirmText = '确定'): Promise<boolean> {
  return new Promise(resolve => {
    if (document.getElementById('adminui-confirm-style') === null) {
      const style = document.createElement('style')
      style.id = 'adminui-confirm-style'
      style.textContent = `
@keyframes adminui-pop { from { opacity: 0; transform: scale(.94) translateY(8px); } to { opacity: 1; transform: none; } }
.adminui-mask { position: fixed; inset: 0; z-index: 6000; background: rgba(15,23,42,.45); display: flex; align-items: center; justify-content: center; animation: adminui-pop .16s ease-out; }
.adminui-card { width: 360px; max-width: 92vw; background: #fff; border-radius: 14px; box-shadow: 0 20px 50px -12px rgba(15,23,42,.35); padding: 22px 24px 18px; animation: adminui-pop .18s ease-out; }
.adminui-title { font-size: 15px; font-weight: 700; color: #0f172a; display: flex; align-items: center; gap: 8px; }
.adminui-title svg { width: 18px; height: 18px; stroke: #f59e0b; flex-shrink: 0; }
.adminui-msg { margin: 12px 0 20px; font-size: 13px; color: #64748b; line-height: 1.6; }
.adminui-actions { display: flex; justify-content: flex-end; gap: 10px; }
.adminui-btn { height: 34px; padding: 0 18px; border-radius: 9px; font-size: 13px; cursor: pointer; border: none; transition: .15s; }
.adminui-btn-ghost { background: #f1f5f9; color: #475569; }
.adminui-btn-ghost:hover { background: #e2e8f0; }
.adminui-btn-primary { background: linear-gradient(135deg, #6366f1, #4f46e5); color: #fff; }
.adminui-btn-primary:hover { opacity: .9; }`
      document.head.appendChild(style)
    }
    const mask = document.createElement('div')
    mask.className = 'adminui-mask'
    mask.innerHTML = `
<div class="adminui-card" role="dialog" aria-modal="true">
  <div class="adminui-title">
    <svg viewBox="0 0 24 24" fill="none" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3"/><path d="M12 9v4"/><path d="M12 17h.01"/></svg>
    ${title}
  </div>
  <div class="adminui-msg">${message}</div>
  <div class="adminui-actions">
    <button type="button" class="adminui-btn adminui-btn-ghost" data-act="cancel">取消</button>
    <button type="button" class="adminui-btn adminui-btn-primary" data-act="ok">${confirmText}</button>
  </div>
</div>`
    const close = (ok: boolean) => {
      mask.remove()
      document.removeEventListener('keydown', onKey)
      resolve(ok)
    }
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') close(false)
    }
    mask.addEventListener('click', e => {
      const act = (e.target as HTMLElement).closest('[data-act]')?.getAttribute('data-act')
      if (act === 'ok') close(true)
      else if (act === 'cancel' || e.target === mask) close(false)
    })
    document.addEventListener('keydown', onKey)
    document.body.appendChild(mask)
  })
}

const VIEW_WHITELIST: string[] = ['overview', 'conversations', 'feedback', 'faq', 'kb', 'models', 'skills', 'plugins', 'settings-users']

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
  async logout() {
    // 自定义确认弹窗（壳级，风格与后台一致），不用浏览器原生 confirm
    if (!(await confirmDialog('退出登录', '确定要退出当前账号吗？退出后需重新登录。', '退出登录'))) return
    try {
      // 会话可能已过期（401）——无论结果如何都以跳转登录页收尾
      await fetch('/admin/api/auth/logout', { method: 'POST' })
    } catch {
      /* 网络失败也照常跳转，本地 cookie 会随过期失效 */
    }
    location.href = '/admin/login'
  },
}

// 事件总线：视图间跳转
onAction('go', view => window.AdminUI.go(view))
