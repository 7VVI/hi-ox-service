import { reactive } from 'vue'

/** 管理后台视图标识。 */
export type AdminView = 'overview' | 'conversations' | 'feedback' | 'faq' | 'kb' | 'models' | 'skills' | 'plugins' | 'settings-users'

export const VIEW_NAMES: Record<AdminView, string> = {
  overview: '数据概览',
  conversations: '对话审计',
  feedback: '反馈效果',
  faq: '问答管理',
  kb: '知识中心',
  models: '模型管理',
  skills: 'SKILL',
  plugins: '插件',
  'settings-users': '系统设置 / 用户管理',
}

/** 共享状态：当前视图 / 知识库缓存 / 跨视图动作。 */
export const store = reactive({
  view: 'overview' as AdminView,
  kbLibCache: [] as KbLibraryRow[],
  currentKbLibId: null as string | null,
  /** 概览快捷入口的待执行动作（如 kb:upload、faq:new、model:new）。 */
  pendingAction: null as string | null,
  /** 概览「最近会话动态」→ 对话审计：请求打开某会话详情。 */
  convRequest: null as { id: string; title: string; user: string } | null,
})

export interface KbLibraryRow {
  libraryId: string
  name: string
  description: string
  embedModel: string
  sliceMode: string
  sliceConfig: string
  /** 1=启用 / 0=禁用（禁用的库文档不参与检索） */
  enabled?: number
  /** 知识图谱 / Wiki 开关（1/0）与库级本体 JSON */
  graphEnabled?: number
  wikiEnabled?: number
  ontology?: string
  createdAt: string
  docCount: number
  chunkCount: number
}

const listeners: Record<string, Array<(payload?: any) => void>> = {}

/** 跨视图动作总线；返回取消函数。 */
export function onAction(event: string, fn: (payload?: any) => void): () => void {
  ;(listeners[event] = listeners[event] || []).push(fn)
  return () => {
    listeners[event] = (listeners[event] || []).filter(f => f !== fn)
  }
}

export function emitAction(event: string, payload?: any): void {
  ;(listeners[event] || []).forEach(fn => fn(payload))
}
