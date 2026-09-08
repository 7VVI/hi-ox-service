/** HTML 转义（插值防御）。 */
export function esc(s: unknown): string {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/** 千分位数字。 */
export function num(n: number | undefined | null): string {
  return (n || 0).toLocaleString('zh-CN')
}

/** 字节数 → 人类可读大小。 */
export function fmtSize(bytes: number | undefined | null): string {
  const n = Number(bytes)
  if (!n || n <= 0) return '-'
  if (n < 1024) return n + ' B'
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB'
  return (n / 1024 / 1024).toFixed(2) + ' MB'
}

/** kb_document.oss_key → 原文件名（解码）。 */
export function fileNameOf(k: { ossKey?: string }): string {
  const key = k.ossKey || ''
  let name = key.substring(key.lastIndexOf('/') + 1)
  try {
    name = decodeURIComponent(name)
  } catch {
    /* 保留原值 */
  }
  return name
}

/** 后端列名（小写/驼峰混排）→ 前端驼峰。 */
export function sqlKey<T>(o: Record<string, any> | null | undefined): T {
  const src = o || {}
  return {
    ...Object.fromEntries(
      Object.entries(src).map(([k, v]) => [k.replace(/_([a-z])/g, (_, c) => c.toUpperCase()), v]),
    ),
  } as T
}

/** Milvus 过滤表达式字符串字面量：单引号双写转义。 */
export function escapeSingleQuote(s: string): string {
  return s.replace(/'/g, "''")
}

/** kb_document 异步任务态 → [文案, pill 配色, 重试提示]。 */
export function docStatusOf(k: {
  status?: string
  retryCount?: number | null
}): [string, string, string] {
  const s = (k.status || 'READY').toUpperCase()
  const retry = Number(k.retryCount || 0)
  if (s === 'PENDING') return ['待处理', 'pill-amber', retry > 0 ? `（自动重试 ${retry}/3）` : '']
  if (s === 'PROCESSING') return ['处理中', 'pill-blue', '']
  if (s === 'FAILED') return ['失败（已达重试上限）', 'pill-red', '']
  return ['数据完成', 'pill-green', '']
}
