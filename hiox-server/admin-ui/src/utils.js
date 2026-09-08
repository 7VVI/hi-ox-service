export function esc(s) {
  return String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

export function num(n) {
  return (n || 0).toLocaleString('zh-CN');
}

export function fmtSize(bytes) {
  const n = Number(bytes);
  if (!n || n <= 0) return '-';
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / 1024 / 1024).toFixed(2) + ' MB';
}

/** kb_document.oss_key → 原文件名（解码）。 */
export function fileNameOf(k) {
  const key = k.ossKey || '';
  let name = key.substring(key.lastIndexOf('/') + 1);
  try { name = decodeURIComponent(name); } catch (ignore) { /* 保留原值 */ }
  return name;
}

/** 后端列名（小写/驼峰混排）→ 前端驼峰。 */
export const SQL_KEY = o => ({
  libraryId: o.libraryid ?? o.libraryId, name: o.name, description: o.description,
  embedModel: o.embedmodel ?? o.embedModel, sliceMode: o.slicemode ?? o.sliceMode,
  sliceConfig: o.sliceconfig ?? o.sliceConfig, createdAt: o.createdat ?? o.createdAt,
  docCount: o.doccount ?? o.docCount, chunkCount: o.chunkcount ?? o.chunkCount,
  docId: o.docid ?? o.docId, title: o.title, ossKey: o.osskey ?? o.ossKey,
  chunks: o.chunks, ingestedAt: o.ingestedat ?? o.ingestedAt,
  fileName: o.filename ?? o.fileName, fileSize: o.filesize ?? o.fileSize,
  status: o.status, retryCount: o.retrycount ?? o.retryCount,
});

export const SLICE_NAMES = {
  AUTO: '动态解析（推荐）', HEADING_TITLE: '按标题段落切', QA_PAIR: '按问答对切片',
  BY_LINE: '按行切片', CUSTOM: '自定义切片', BY_PAGE: '按页切片（pdf/ppt）', SINGLE: '按单个切片（表格）',
};

/** kb_document 异步任务态 → 展示文案 + pill 配色 + 重试提示。 */
export function docStatusOf(k) {
  const s = (k.status || 'READY').toUpperCase();
  const retry = Number(k.retryCount || 0);
  if (s === 'PENDING') return ['待处理', 'pill-amber', retry > 0 ? `（自动重试 ${retry}/3）` : ''];
  if (s === 'PROCESSING') return ['处理中', 'pill-blue', ''];
  if (s === 'FAILED') return ['失败（已达重试上限）', 'pill-red', ''];
  return ['数据完成', 'pill-green', ''];
}
