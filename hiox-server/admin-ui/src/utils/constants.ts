/** 切片模式 → 展示名。 */
export const SLICE_NAMES: Record<string, string> = {
  AUTO: '动态解析（表格按行，其余 Token+段落）',
  PARAGRAPH_TOKEN: '按 Token+段落切',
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

/** 知识库卡片主题色（同参考原型：底色/描边/图标/数字随主题变化）。 */
export interface KbCardTheme {
  bar: string
  soft: string
  line: string
  ink: string
  grad: string
  sh: string
}

export const KB_THEMES: Record<string, KbCardTheme> = {
  indigo: { bar: '#4f46e5', soft: '#eef2ff', line: '#d8dcfb', ink: '#3730a3', grad: 'linear-gradient(135deg,#6366f1,#4338ca)', sh: 'rgba(79,70,229,.32)' },
  violet: { bar: '#7c3aed', soft: '#f5f3ff', line: '#e2d9fd', ink: '#5b21b6', grad: 'linear-gradient(135deg,#a78bfa,#6d28d9)', sh: 'rgba(124,58,237,.30)' },
  blue: { bar: '#2563eb', soft: '#eff6ff', line: '#cfe0fd', ink: '#1d4ed8', grad: 'linear-gradient(135deg,#60a5fa,#1d4ed8)', sh: 'rgba(37,99,235,.30)' },
  emerald: { bar: '#059669', soft: '#ecfdf5', line: '#c3ecdd', ink: '#065f46', grad: 'linear-gradient(135deg,#34d399,#047857)', sh: 'rgba(5,150,105,.28)' },
  amber: { bar: '#d97706', soft: '#fffbeb', line: '#f8e2af', ink: '#92400e', grad: 'linear-gradient(135deg,#fbbf24,#b45309)', sh: 'rgba(217,119,6,.28)' },
  cyan: { bar: '#0891b2', soft: '#ecfeff', line: '#bdeaf5', ink: '#0e7490', grad: 'linear-gradient(135deg,#22d3ee,#0e7490)', sh: 'rgba(8,145,178,.30)' },
  rose: { bar: '#e11d48', soft: '#fff1f2', line: '#fad0d8', ink: '#9f1239', grad: 'linear-gradient(135deg,#fb7185,#be123c)', sh: 'rgba(225,29,72,.28)' },
  teal: { bar: '#0d9488', soft: '#f0fdfa', line: '#bfeae4', ink: '#115e59', grad: 'linear-gradient(135deg,#2dd4bf,#0f766e)', sh: 'rgba(13,148,136,.28)' },
}

const KB_THEME_KEYS = Object.keys(KB_THEMES)

/** 按索引轮换取卡片主题。 */
export function kbThemeOf(i: number): KbCardTheme {
  return KB_THEMES[KB_THEME_KEYS[i % KB_THEME_KEYS.length]]
}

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
