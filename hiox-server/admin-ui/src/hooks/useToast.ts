import { reactive } from 'vue'

export interface ToastItem {
  id: number
  msg: string
  type: 'success' | 'error' | 'info' | 'warn'
}

interface ToastState {
  toasts: ToastItem[]
}

const state: ToastState = reactive({ toasts: [] })
let seq = 0

export function useToastState(): ToastState {
  return state
}

/** 全局通知（ToastHost 组件渲染）。 */
export function showToast(msg: string, type: ToastItem['type'] = 'success'): void {
  const id = ++seq
  state.toasts.push({ id, msg, type })
  setTimeout(() => {
    const i = state.toasts.findIndex(t => t.id === id)
    if (i >= 0) state.toasts.splice(i, 1)
  }, 3000)
}
