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

/** FAQ 行（Milvus 条目，id 为 Milvus 自增主键）。 */
export interface FaqRow {
  id: number
  question: string
  answer: string
  source: string
  category: string
  productLine?: string
  productline?: string
  problemType?: string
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
