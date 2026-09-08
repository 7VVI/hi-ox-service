/** 切片模式 → 展示名。 */
export const SLICE_NAMES: Record<string, string> = {
  AUTO: '动态解析（推荐）',
  HEADING_TITLE: '按标题段落切',
  QA_PAIR: '按问答对切片',
  BY_LINE: '按行切片',
  CUSTOM: '自定义切片',
  BY_PAGE: '按页切片（pdf/ppt）',
  SINGLE: '按单个切片（表格）',
}

/** FAQ 产品线 → so-tag 配色。 */
export const FAQ_LINE_COLOR: Record<string, string> = {
  RTK: 'so-tag--blue',
  MARINE: 'so-tag--cyan',
  THREE_D: 'so-tag--purple',
  TOTAL_STATION: 'so-tag--orange',
}

/** 知识库卡片轮换配色（左 accent / 图标块 / 统计小图标）。 */
export const KB_ACCENTS = [
  { bar: '#3b82f6', iconBg: '#eff6ff', iconFg: '#3b82f6', ico: '#60a5fa' },
  { bar: '#8b5cf6', iconBg: '#f5f3ff', iconFg: '#8b5cf6', ico: '#a78bfa' },
  { bar: '#10b981', iconBg: '#ecfdf5', iconFg: '#10b981', ico: '#34d399' },
  { bar: '#f59e0b', iconBg: '#fffbeb', iconFg: '#f59e0b', ico: '#fbbf24' },
]

/** 图表配色轮换。 */
export const CHART_COLORS = ['#4f46e5', '#0ea5e9', '#8b5cf6', '#f59e0b', '#10b981', '#f43f5e']

/** 工具名 → 展示名。 */
export const TOOL_LABELS: Record<string, string> = {
  knowledge_search: '知识检索',
  product_catalog: '产品目录',
  document_delivery: '文档检索',
  web_search: '联网搜索',
  ask_clarify: '澄清',
  transfer_human: '转人工',
  create_ticket: '建工单',
}
