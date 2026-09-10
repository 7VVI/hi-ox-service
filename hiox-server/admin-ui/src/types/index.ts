/** 知识库实体（kb_library 行 + 聚合统计）。 */
export interface KbLibrary {
  libraryId: string
  name: string
  description: string
  embedModel: string
  sliceMode: string
  sliceConfig: string
  createdAt: string
  docCount: number
  chunkCount: number
}

/** 知识库文档行（含异步摄取任务态）。 */
export interface KbDocument {
  docId: string
  title: string
  fileName: string
  mime: string
  ossKey: string
  fileSize: number
  chunks: number
  sliceMode: string
  status: 'ACTIVE' | 'READY' | 'PENDING' | 'PROCESSING' | 'FAILED'
  retryCount: number
  ingestedAt: string
}

/** FAQ 行（Milvus 条目；id 为 Milvus 自增主键，超出 JS 安全整数范围故以字符串传递）。 */
export interface FaqRow {
  id: string
  question: string
  answer: string
  source: string
  category: string
  productLine?: string
  productline?: string
  problemType?: string
  /** 启停状态（禁用时检索自动过滤） */
  enabled?: boolean
}

/** 插件快照行（ExtensionRegistry.PluginSnapshot）。 */
export interface PluginRow {
  pluginId: string
  extensionPoint: string
  priority: number
  channel: string
  enabled: boolean
}

/** SKILL 列表行。 */
export interface SkillRow {
  name: string
  description: string
  fileCount: number
  dirName: string
  enabled: boolean
}

/** SKILL 详情（SKILL.md 原文 + 目录文件清单）。 */
export interface SkillDetail {
  name: string
  description: string
  body: string
  files: Array<{ name: string; size: number }>
  enabled: boolean
}

/** 对话审计行。 */
export interface ConversationRow {
  id: string
  title?: string
  userid?: string
  userId?: string
  channel?: string
  turncount?: number
  turnCount?: number
  createdat?: string
  createdAt?: string
  lastactiveat?: string
  lastActiveAt?: string
}

/** 反馈效果行（后端 FeedbackRowVO：含所属轮次的问题/回答摘要）。 */
export interface FeedbackRow {
  feedbackid?: number | string
  feedbackId?: number | string
  conversationid?: string
  conversationId?: string
  conversationtitle?: string
  conversationTitle?: string
  turnseq?: number | string
  turnSeq?: number | string
  turnid?: string
  turnId?: string
  rating?: string
  userpreview?: string
  userPreview?: string
  assistantdigest?: string
  assistantDigest?: string
  createdat?: string
  createdAt?: string
}

/** 反馈效果统计（指标卡 + 近 N 天趋势）。 */
export interface FeedbackStats {
  total: number
  good: number
  bad: number
  goodrate?: number
  goodRate?: number
  unavailable?: boolean
  trend: Array<{ day: string; good: number; bad: number }>
}

/** 模型配置行（对话 / 向量）。 */
export interface ModelConfig {
  id: string
  configType: 'CHAT' | 'EMBED'
  name: string
  baseUrl: string
  apiKeyMasked?: string
  apiKeyEnv?: string
  priority: number
  contextWindow: number
  role: string
  enabled: boolean
  status?: string
  latency?: number
  dims?: number
  costTier?: string
  multimodal?: boolean
  thinkingConfig?: string | Record<string, unknown>
  thinkingBudget?: number
}
