import type { KbLibraryRow } from '@/store'

export type { KbLibraryRow }

/** 知识库文档行（异步摄取任务态）。 */
export interface KbDoc {
  docId: string
  title: string
  fileName: string
  mime: string
  ossKey: string
  fileSize: number
  chunks: number
  sliceMode: string
  status: string
  retryCount: number
  ingestedAt: string
  /** 图谱抽取 / Wiki 生成任务态（''=未启用，PENDING/PROCESSING/READY/FAILED） */
  graphStatus?: string
  graphError?: string
  wikiStatus?: string
  wikiError?: string
}

/** 检索测试命中结果。 */
export interface KbSearchHit {
  docId: string
  title: string
  snippet: string
  score: number
}
