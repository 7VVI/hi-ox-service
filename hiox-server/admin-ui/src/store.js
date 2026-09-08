import { reactive } from 'vue'

/**
 * 管理后台共享状态：
 * - view 当前视图；toasts 全局通知；uploadCards 右下角上传进度卡
 * - kbLibCache 知识库列表缓存（概览图表 / 知识中心列表 / 详情回填共用）
 * - events 轻量事件总线（跨视图动作，如概览快捷键跳知识中心并触发上传）
 */
export const store = reactive({
  view: 'overview',
  toasts: [],
  uploadCards: [],
  kbLibCache: [],
  currentKbLibId: null,
  /** 概览 → 对话审计：请求打开某会话详情 */
  convRequest: null,
  /** 跨视图动作 payload（kb:upload / faq:new / model:new） */
  pendingAction: null,
})

let toastSeq = 0
export function showToast(msg, type = 'success') {
  const id = ++toastSeq
  store.toasts.push({ id, msg, type })
  setTimeout(() => {
    const i = store.toasts.findIndex(t => t.id === id)
    if (i >= 0) store.toasts.splice(i, 1)
  }, 3000)
}

let cardSeq = 0
/** 上传进度卡：返回 progress/parsing/done/fail 四个更新方法。 */
export function addUploadCard(file) {
  const id = ++cardSeq
  store.uploadCards.push({ id, name: file.name, progress: 0, status: '上传中 0%', done: false, failed: false })
  const find = () => store.uploadCards.find(c => c.id === id)
  const finish = (text, failed) => {
    const c = find()
    if (!c) return
    c.progress = 100
    c.status = text
    c.done = !failed
    c.failed = !!failed
    setTimeout(() => {
      const i = store.uploadCards.findIndex(x => x.id === id)
      if (i >= 0) store.uploadCards.splice(i, 1)
    }, failed ? 6000 : 4000)
  }
  return {
    progress(pct) {
      const c = find()
      if (c) { c.progress = Math.min(100, pct); c.status = '上传中 ' + Math.floor(pct) + '%' }
    },
    parsing() {
      const c = find()
      if (c) c.status = '解析入库中…'
    },
    done(chunks, label) {
      finish(label || (chunks > 0 ? '已入库 · ' + chunks + ' 个分块' : '已上传 · 后台处理中'), false)
    },
    fail(msg) {
      finish('失败：' + msg, true)
    },
  }
}

const listeners = {}
/** 跨视图动作总线：on(event, fn) / emit(event, payload)。 */
export function on(event, fn) {
  (listeners[event] = listeners[event] || []).push(fn)
}
export function emit(event, payload) {
  (listeners[event] || []).forEach(fn => fn(payload))
}
