<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch, nextTick } from 'vue'
import {
  BookMarked, Fingerprint, Search, LayoutGrid, List, Plus, FolderOpen, Trash2,
  Folder, FileText, Shuffle, Layers, ArrowLeft, Settings2, CloudUpload,
  Eye, Calendar, Pencil, X, MoreHorizontal, Download, Share2, BookOpen,
} from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import GraphPanel from '@/components/kb/GraphPanel.vue'
import WikiPanel from '@/components/kb/WikiPanel.vue'
import { api, uploadXhr } from '@/api'
import { store, onAction } from '@/store'
import type { KbLibraryRow } from '@/store'
import { addUploadCard } from '@/hooks/useUploadCards'
import { showToast } from '@/hooks/useToast'
import { sqlKey, fileNameOf, fmtSize, docStatusOf } from '@/utils/format'
import { SLICE_NAMES } from '@/utils/constants'
import { kbThemeOf } from '@/utils/constants'
import type { KbDoc, KbSearchHit } from '@/types/admin'

type KbLib = KbLibraryRow

/** 文档类型图标（public/assets/filetype-icons/*.svg，构建时随产物输出），未知扩展名回落 unknown.svg。 */
const DOC_ICONS: Record<string, string> = {
  pdf: 'pdf', doc: 'doc', docx: 'docx', xls: 'xls', xlsx: 'xlsx',
  ppt: 'ppt', pptx: 'pptx', csv: 'csv', md: 'md', txt: 'txt', url: 'url',
}

function docIcon(k: KbDoc): string {
  return '/admin/assets/filetype-icons/' + (DOC_ICONS[extOf(k)] || 'unknown') + '.svg'
}

function extOf(k: KbDoc): string {
  return (fileNameOf(k).split('.').pop() || '').toLowerCase()
}



/** 卡片主题 → 内联 CSS 变量（--kb-*）。 */
function themeVars(i: number): Record<string, string> {
  const t = kbThemeOf(i)
  return { '--kb-bar': t.bar, '--kb-soft': t.soft, '--kb-line': t.line, '--kb-ink': t.ink, '--kb-grad': t.grad, '--kb-sh': t.sh }
}

/** 详情态库信息卡沿用该库在列表中的主题色。 */
const detailThemeVars = computed<Record<string, string>>(() => {
  const idx = store.kbLibCache.findIndex(x => x.libraryId === detailLib.value.libraryId)
  return themeVars(idx >= 0 ? idx : 0)
})

/* ===================== 库列表 ===================== */
const search = ref('')
const viewMode = ref(localStorage.getItem('kb_view') || 'card')
const heroTotal = ref(0)
const heroChunks = ref(0)
const cards = ref<KbLib[]>([])
const listLoading = ref(false)

function filtered(): KbLib[] {
  const q = search.value.trim().toLowerCase()
  return store.kbLibCache.filter(l =>
    !q || (l.name || '').toLowerCase().includes(q) || (l.description || '').toLowerCase().includes(q))
}

async function loadLibraries(): Promise<void> {
  listLoading.value = true
  try {
    const d = await api('/admin/api/kb/libraries')
    store.kbLibCache = (Array.isArray(d) ? d : (d.items || [])).map(sqlKey) as KbLibraryRow[]
  } catch (e) { showToast(`知识库列表加载失败：${(e as Error).message}`, 'error') }
  finally { listLoading.value = false }
  heroTotal.value = store.kbLibCache.length
  heroChunks.value = store.kbLibCache.reduce((t, l) => t + (l.chunkCount ?? 0), 0)
}

/* ===================== 库详情 ===================== */
const detailVisible = ref(false)
const docs = ref<KbDoc[]>([])
const docTotal = ref(0)
const chunkTotal = ref(0)
const detailLib = ref<KbLib>({ libraryId: '', name: '', description: '', embedModel: '', sliceMode: 'AUTO', sliceConfig: '', createdAt: '', docCount: 0, chunkCount: 0 })
const docTab = ref<'docs' | 'set' | 'graph' | 'wiki' | 'test'>('docs')

const uploadInput = ref<HTMLInputElement | null>(null)

function openKb(lib: KbLib): void {
  store.currentKbLibId = lib.libraryId
  detailLib.value = lib
  detailVisible.value = true
  docTab.value = 'docs'
  loadDocs(lib.libraryId)
}

function backToList(): void {
  detailVisible.value = false
  store.currentKbLibId = null
  loadLibraries()
}

async function loadDocs(libraryId: string | null): Promise<void> {
    if (!libraryId) return
    try {
    const d = await api('/admin/api/kb/libraries/' + encodeURIComponent(libraryId) + '/documents')
    docs.value = (d.documents || []).map(sqlKey) as KbDoc[]
    docTotal.value = docs.value.length
    chunkTotal.value = docs.value.reduce((s, k) => s + (Number(k.chunks) || 0), 0)
    if (d.library) detailLib.value = sqlKey(d.library) as KbLib
  } catch (e) { showToast(`库内文档加载失败：${(e as Error).message}`, 'error') }
  scheduleRefresh()
}

/* ---------- 异步摄取状态轮询（自续式：仍有处理中的行则 3s 后再刷，全部完成自动停止） ---------- */
let refreshTimer: ReturnType<typeof setTimeout> | null = null

function scheduleRefresh(): void {
  if (refreshTimer) { clearTimeout(refreshTimer); refreshTimer = null }
  if (!detailVisible.value) return
  const busy = docs.value.some(k => ['PENDING', 'PROCESSING'].includes((k.status || '').toUpperCase())
    || ((k.status || '').toUpperCase() === 'FAILED' && Number(k.retryCount || 0) < 3)
    || ['PENDING', 'PROCESSING'].includes((k.graphStatus || '').toUpperCase())
    || ['PENDING', 'PROCESSING'].includes((k.wikiStatus || '').toUpperCase()))
  if (busy) refreshTimer = setTimeout(() => {
    if (detailVisible.value && store.currentKbLibId) loadDocs(store.currentKbLibId)
  }, 3000)
}

/* ---------- 上传（异步任务化；状态由自续式轮询刷新） ---------- */
async function onUpload(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const files = [...(input.files || [])]
  input.value = ''
  if (!files.length) return
  const uploadedIds: string[] = []
  for (const file of files) {
    const fd = new FormData()
    fd.append('file', file)
    fd.append('libraryId', store.currentKbLibId || '')
    const card = addUploadCard(file)
    try {
      const r = await uploadXhr('/admin/kb/documents', fd, p => card.progress(p))
      const d = r.data || r
      card.done(d.chunks)
      if (d.docId) uploadedIds.push(String(d.docId))
    } catch (err) { card.fail((err as Error).message) }
  }
  await loadDocs(store.currentKbLibId)
  // 兜底：提交/读取竞态导致新文档暂未出现在列表时，延时补刷一次
  if (uploadedIds.some(id => !docs.value.some(k => k.docId === id))) {
    setTimeout(() => { if (detailVisible.value && store.currentKbLibId) loadDocs(store.currentKbLibId) }, 1500)
  }
}

/* ---------- 文档预览（新窗口打开） ---------- */
/** 可预览类型：与后端 PreviewTypes 保持一致（PDF/文本/图片原生渲染；Office 走服务端 HTML 预览页）。 */
const PREVIEWABLE = new Set([
  'pdf', 'txt', 'md', 'markdown', 'csv', 'tsv', 'json', 'log', 'xml', 'yml', 'yaml', 'sql', 'html', 'htm',
  'png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp',
  'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'rtf',
])

function previewable(k: KbDoc): boolean {
  return !!(k.ossKey && k.ossKey.trim()) && PREVIEWABLE.has(extOf(k))
}

/** 预览：新窗口打开后端预览端点（浏览器原生渲染；Office 由服务端渲染预览页）。 */
function previewDoc(k: KbDoc): void {
  if (!previewable(k)) {
    showToast(`该文件类型（${extOf(k) || '未知'}）暂不支持在线预览，请下载后查看`, 'warn')
    return
  }
  window.open('/admin/api/kb/documents/' + encodeURIComponent(k.docId) + '/preview', '_blank', 'noopener')
}

/* ---------- 删除 / 切片设置 / 库设置 ---------- */
const sliceModalVisible = ref(false)
const sliceModalDocId = ref('')
const sliceForm = ref({ docId: '', title: '', mode: 'AUTO', sep: '\\n', min: 1, max: 500, overlap: 50 })

function openSliceModal(docId: string, title: string, mode: string): void {
  sliceModalDocId.value = docId
  sliceForm.value = { docId, title: title || docId, mode, sep: '\\n', min: 1, max: 500, overlap: 50 }
  sliceModalVisible.value = true
}

const reslicing = ref(false)

/** 保存切片配置；resliceNow=true 时随后触发立即重切（任务入队，Worker 数秒内完成）。 */
async function saveSlice(resliceNow: boolean): Promise<void> {
  const isCustom = sliceForm.value.mode === 'CUSTOM'
  try {
    await api('/admin/api/kb/documents/' + encodeURIComponent(sliceModalDocId.value) + '/slice', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        libraryId: store.currentKbLibId,
        sliceMode: sliceForm.value.mode,
        sliceConfig: isCustom ? {
          separator: sliceForm.value.sep || '\\n',
          min: Number(sliceForm.value.min) || 1,
          max: Number(sliceForm.value.max) || 500,
          overlap: Number(sliceForm.value.overlap) || 0,
        } : {},
      }),
    })
    if (resliceNow) {
      reslicing.value = true
      try {
        await api('/admin/api/kb/documents/' + encodeURIComponent(sliceModalDocId.value) + '/reslice', { method: 'POST' })
        showToast('已重新入队重切，完成后自动刷新列表', 'success')
      } catch (e) {
        showToast(`重切入队失败：${(e as Error).message}`, 'error')
      } finally {
        reslicing.value = false
      }
    } else {
      showToast('切片策略已保存', 'success')
    }
    sliceModalVisible.value = false
    loadDocs(store.currentKbLibId)
  } catch (e) { showToast(`保存失败：${(e as Error).message}`, 'error') }
}

async function deleteDoc(k: KbDoc): Promise<void> {
  askConfirm(`确认删除文档「${k.title || k.docId}」？其 ${k.chunks ?? 0} 个切片将一并移除。`, async () => {
    try {
      await api('/admin/kb/documents/' + encodeURIComponent(k.docId), { method: 'DELETE' })
      showToast('文档已删除', 'success')
      loadDocs(store.currentKbLibId)
    } catch (e) { showToast(`删除失败：${(e as Error).message}`, 'error') }
  })
}

async function deleteLib(l: KbLib): Promise<void> {
  askConfirm(`确认删除知识库「${l.name}」？\n库内文档将解挂（不删除文档本身）。`, async () => {
    try {
      await api('/admin/api/kb/libraries/' + encodeURIComponent(l.libraryId), { method: 'DELETE' })
      showToast('知识库已删除', 'success')
      loadLibraries()
    } catch (e) { showToast(`删除失败：${(e as Error).message}`, 'error') }
  })
}

/* ---------- 删除二次确认弹窗（替代浏览器原生 confirm） ---------- */
const confirmVisible = ref(false)
const confirmMessage = ref('')
let confirmAction: (() => void) | null = null

function askConfirm(message: string, action: () => void): void {
  confirmMessage.value = message
  confirmAction = action
  confirmVisible.value = true
}

function onConfirm(): void {
  confirmVisible.value = false
  const action = confirmAction
  confirmAction = null
  action?.()
}

/** 详情「参数设置」tab 草稿：编辑期间不直接改 detailLib，点保存才提交生效。 */
const setForm = ref({ name: '', description: '', sliceMode: 'AUTO', embedModel: '' })

function syncSetForm(): void {
  const lib = detailLib.value
  setForm.value = {
    name: lib.name || '',
    description: lib.description || '',
    sliceMode: lib.sliceMode || 'AUTO',
    embedModel: lib.embedModel || '',
  }
}

watch(docTab, t => { if (t === 'set') syncSetForm() })

/** 详情「参数设置」tab 保存：提交草稿，成功后同步到 detailLib（头部展示随之更新）。 */
async function saveDetailSettings(): Promise<void> {
  const f = setForm.value
  const name = (f.name || '').trim()
  if (!name) { showToast('知识库名称必填', 'error'); return }
  if (!f.embedModel) { showToast('请选择向量模型', 'error'); return }
  let cfg: any = {}
  if (f.sliceMode === 'CUSTOM') {
    try { cfg = detailLib.value.sliceConfig ? JSON.parse(detailLib.value.sliceConfig) : {} } catch { /* 忽略坏 JSON */ }
  }
  try {
    await api('/admin/api/kb/libraries', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        libraryId: detailLib.value.libraryId,
        name,
        description: (f.description || '').trim(),
        embedModel: f.embedModel,
        sliceMode: f.sliceMode || 'AUTO',
        enabled: detailLib.value.enabled === 0 ? 0 : 1,
        sliceConfig: cfg,
      }),
    })
    // 仅保存后更新展示数据与列表
    detailLib.value.name = name
    detailLib.value.description = (f.description || '').trim()
    detailLib.value.sliceMode = f.sliceMode || 'AUTO'
    detailLib.value.embedModel = f.embedModel
    showToast('已保存', 'success')
    loadDocs(store.currentKbLibId)
  } catch (e) { showToast(`保存失败：${(e as Error).message}`, 'error') }
}

/* ---------- 库启用/禁用（禁用的库文档不参与检索） ---------- */
async function toggleLibrary(l: KbLib, checked: boolean): Promise<void> {
  const target = checked ? 1 : 0
  let cfg: any = {}
  try { cfg = l.sliceConfig ? JSON.parse(l.sliceConfig) : {} } catch { /* 忽略坏 JSON */ }
  try {
    await api('/admin/api/kb/libraries', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        libraryId: l.libraryId, name: l.name, description: l.description || '',
        embedModel: l.embedModel || '', sliceMode: l.sliceMode || 'AUTO',
        sliceConfig: cfg, enabled: target,
      }),
    })
    l.enabled = target
  } catch (e) {
    showToast(`操作失败：${(e as Error).message}`, 'error')
    l.enabled = target === 1 ? 0 : 1
  }
}

/* ---------- 库新建/设置弹窗 ---------- */
/** 模型管理配置的向量模型（下拉选择来源） */
interface EmbedModelOption { id: string; name: string; enabled: boolean }
const embedOptions = ref<EmbedModelOption[]>([])

async function loadEmbedModels(): Promise<void> {
  try {
    const list = await api('/admin/api/models/embed')
    embedOptions.value = (Array.isArray(list) ? list : []).map((m: any) => ({
      id: String(m.id ?? ''), name: String(m.name ?? ''), enabled: !!m.enabled,
    }))
  } catch { embedOptions.value = [] }
}

const libModalVisible = ref(false)
const libForm = ref({
  libraryId: null as string | null,
  name: '', description: '', embedModel: '', sliceMode: 'AUTO',
  sep: '\\n', overlap: 50, min: 1, max: 500,
  enabled: 1 as number,
  // 知识图谱 / Wiki 开关：建库即开启，文档摄取后自动触发抽取与百科生成
  graphEnabled: 0 as number,
  wikiEnabled: 0 as number,
})

function openLibModal(lib?: KbLib): void {
  libForm.value = {
    libraryId: lib?.libraryId ?? null,
    name: lib?.name || '', description: lib?.description || '',
    embedModel: lib?.embedModel || '', sliceMode: lib?.sliceMode || 'AUTO',
    sep: '\\n', overlap: 50, min: 1, max: 500,
    enabled: lib?.enabled === 0 ? 0 : 1,
    graphEnabled: lib?.graphEnabled === 1 ? 1 : 0,
    wikiEnabled: lib?.wikiEnabled === 1 ? 1 : 0,
  }
  try {
    const cfg = typeof lib?.sliceConfig === 'string' && lib.sliceConfig
      ? JSON.parse(lib.sliceConfig) : {}
    if (cfg.separator) libForm.value.sep = cfg.separator
    if (cfg.overlap != null) libForm.value.overlap = Number(cfg.overlap)
    if (cfg.min != null) libForm.value.min = Number(cfg.min)
    if (cfg.max != null) libForm.value.max = Number(cfg.max)
  } catch (ignore) { /* 配置解析失败按默认 */ }
  libModalVisible.value = true
}

async function saveLib(): Promise<void> {
  const name = libForm.value.name.trim()
  if (!name) { showToast('知识库名称必填', 'error'); return }
  if (!libForm.value.embedModel) { showToast('请选择向量模型', 'error'); return }
  const isCustom = libForm.value.sliceMode === 'CUSTOM'
  const graphOn = libForm.value.graphEnabled === 1
  const wikiOn = libForm.value.wikiEnabled === 1
  try {
    await api('/admin/api/kb/libraries', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        libraryId: libForm.value.libraryId || undefined,
        name,
        description: libForm.value.description.trim(),
        embedModel: libForm.value.embedModel,
        sliceMode: libForm.value.sliceMode,
        enabled: libForm.value.enabled === 0 ? 0 : 1,
        graphEnabled: graphOn ? 1 : 0,
        wikiEnabled: wikiOn ? 1 : 0,
        sliceConfig: isCustom ? {
          separator: libForm.value.sep || '\\n',
          min: Number(libForm.value.min) || 1,
          max: Number(libForm.value.max) || 500,
          overlap: Number(libForm.value.overlap) || 0,
        } : {},
      }),
    })
    showToast(libForm.value.libraryId ? '设置已保存' : '知识库已创建', 'success')
    libModalVisible.value = false
    if (detailVisible.value && store.currentKbLibId) loadDocs(store.currentKbLibId)
    else loadLibraries()
  } catch (e) { showToast(`保存失败：${(e as Error).message}`, 'error') }
}

/* ---------- 检索测试 ---------- */
const testQ = ref('')
const testLoading = ref(false)
const testResults = ref<Array<{ docId: string; title: string; snippet: string; score: number }>>([])
const testRan = ref(false)

async function runTest(): Promise<void> {
  if (!testQ.value.trim()) { showToast('请输入检索问题', 'warn'); return }
  testLoading.value = true
  try {
    const d = await api('/admin/api/kb/search?q=' + encodeURIComponent(testQ.value.trim()) + '&topK=12')
    const docIds = new Set(docs.value.map(k => k.docId))
    testResults.value = (d || [])
      .filter((r: any) => !r.docId || docIds.size === 0 || docIds.has(r.docId))
      .slice(0, 5)
    testRan.value = true
  } catch (e) { showToast(`检索失败：${(e as Error).message}`, 'error'); testRan.value = true }
  finally { testLoading.value = false }
}

/* ---------- 切片浏览器 ---------- */
interface ChunkItem { no: number; chunkId: string; pageNo: number | null; title: string; content: string }
const chunkViewer = ref({
  visible: false, loading: false,
  doc: null as KbDoc | null,
  items: [] as ChunkItem[], total: 0,
  page: 0, size: 50, query: '',
  selected: null as ChunkItem | null,
  loadingMore: false, hasMore: false,
})

function shortId(id: string): string {
  return id.length > 12 ? id.slice(0, 6) + '…' + id.slice(-4) : id
}

function openChunks(k: KbDoc): void {
  if (!k.chunks) return
  chunkViewer.value = {
    visible: true, loading: false, doc: k,
    items: [], total: Number(k.chunks) || 0,
    page: 0, size: 50, query: '', selected: null, loadingMore: false, hasMore: false,
  }
  loadChunkPage(false)
}

async function loadChunkPage(append: boolean): Promise<void> {
  const cv = chunkViewer.value
  if (!cv.doc || cv.loadingMore || (!append && cv.loading)) return
  if (append && !cv.hasMore) return
  cv.loading = !append
  cv.loadingMore = append
  try {
    const next = append ? cv.page + 1 : 1
    const d = await api('/admin/api/kb/libraries/documents/' + encodeURIComponent(cv.doc.docId)
      + '/chunks?query=' + encodeURIComponent(cv.query) + '&page=' + next + '&size=' + cv.size)
    const items: ChunkItem[] = (d.items || []).map((x: any, i: number) => ({
      no: (next - 1) * cv.size + i + 1,
      chunkId: String(x.chunkId),
      pageNo: x.pageNo ?? null,
      title: x.title || '',
      content: x.content || '',
    }))
    cv.items = append ? [...cv.items, ...items] : items
    cv.total = Number(d.total) || 0
    cv.page = next
    cv.hasMore = cv.items.length < cv.total
    if (!append && cv.items.length) cv.selected = cv.items[0]
    if (!append && !cv.items.length) cv.selected = null
  } catch (e) { showToast(`切片加载失败：${(e as Error).message}`, 'error') }
  finally { cv.loading = false; cv.loadingMore = false }
}

function searchChunks(): void {
  chunkViewer.value.page = 0
  loadChunkPage(false)
}

function onChunkListScroll(ev: Event): void {
  const el = ev.target as HTMLElement
  if (el.scrollTop + el.clientHeight >= el.scrollHeight - 40) loadChunkPage(true)
}

/* ---------- 文档更多操作（预览/下载/重命名） ---------- */
const moreOpenFor = ref<string | null>(null)

function toggleMore(docId: string): void {
  moreOpenFor.value = moreOpenFor.value === docId ? null : docId
}

function closeMore(): void {
  moreOpenFor.value = null
}

function onDocClickOutside(ev: MouseEvent): void {
  if (!(ev.target as HTMLElement).closest('.more-wrap')) moreOpenFor.value = null
}

function downloadDoc(k: KbDoc): void {
  window.open('/admin/api/kb/documents/' + encodeURIComponent(k.docId) + '/download', '_blank')
}

const renameModal = ref({ visible: false, docId: '', title: '' })

function openRename(k: KbDoc): void {
  const name = k.fileName || k.title || fileNameOf(k)
  const dot = name.lastIndexOf('.')
  const base = dot > 0 ? name.slice(0, dot) : name
  renameModal.value = { visible: true, docId: k.docId, title: base }
}

/** 文档展示名：file_name（重命名后） > title > OSS 推导 */
function displayNameOf(k: KbDoc): string {
  return k.fileName || k.title || fileNameOf(k)
}

async function saveRename(): Promise<void> {
  const title = renameModal.value.title.trim()
  if (!title) { showToast('文档名称必填', 'error'); return }
  try {
    await api('/admin/api/kb/documents/' + encodeURIComponent(renameModal.value.docId) + '/rename', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ title }),
    })
    showToast('已重命名', 'success')
    renameModal.value.visible = false
    loadDocs(store.currentKbLibId)
  } catch (e) { showToast(`重命名失败：${(e as Error).message}`, 'error') }
}

/* ---------- 生命周期 ---------- */
function triggerUpload(): void {
  if (detailVisible.value) nextTick(() => uploadInput.value?.click())
  else showToast('请先打开一个知识库再上传', 'warn')
}

function onKbUpload(): void {
  triggerUpload()
}

let offUploadAction: (() => void) | null = null

onMounted(() => {
  loadLibraries()
  loadEmbedModels()
  if (store.pendingAction === 'kb:upload') {
    store.pendingAction = null
    triggerUpload()
  }
  offUploadAction = onAction('kb:upload', onKbUpload)
  document.addEventListener('mousedown', onDocClickOutside)
})

onUnmounted(() => {
  document.removeEventListener('mousedown', onDocClickOutside)
  if (refreshTimer) clearTimeout(refreshTimer)
  offUploadAction?.()
})
</script>

<template>
  <div class="relative flex-1 flex flex-col overflow-y-auto p-6 space-y-5">
    <!-- 库列表态 -->
    <div v-if="!detailVisible" class="flex-1 flex flex-col space-y-5">
      <!-- 原型风格渐变横幅 -->
      <div class="rounded-2xl overflow-hidden px-7 py-6 flex items-center justify-between shrink-0" style="background:linear-gradient(105deg,#eef2ff,#e8ecfd 45%,#dde8fd)">
        <div>
          <div class="flex items-center gap-3">
            <div class="w-11 h-11 rounded-xl bg-gradient-to-br from-blue-500 to-indigo-600 flex items-center justify-center shadow-lg shadow-blue-300/60"><Folder class="w-5 h-5 text-white" /></div>
            <div>
              <h2 class="text-[17px] font-bold text-slate-800">知识中心</h2>
              <p class="text-[12.5px] text-slate-500 mt-0.5">先创建知识库，在其中上传文档，每个文档可单独设置切片策略</p>
            </div>
          </div>
          <div class="mt-4 flex flex-wrap gap-3">
            <div v-for="f in [['file-text', '支持多种文件格式', 'PDF / Word / Excel / TXT'], ['shuffle', '智能切片处理', '支持自定义切片策略'], ['layers', '向量化检索', '提升内容检索效率']]" :key="f[1]"
                 class="flex items-center gap-2.5 bg-white/70 rounded-xl px-3 py-2">
              <div class="w-8 h-8 rounded-lg bg-white flex items-center justify-center text-indigo-500 shadow-sm"><component :is="{ 'file-text': FileText, 'shuffle': Shuffle, 'layers': Layers }[f[0]] || FileText" class="w-4 h-4" /></div>
              <div class="leading-tight"><div class="text-[12.5px] font-bold text-slate-700">{{ f[1] }}</div><div class="text-[10.5px] text-slate-400 mt-0.5">{{ f[2] }}</div></div>
            </div>
          </div>
        </div>
        <div class="hidden lg:block text-right">
          <div class="text-[12px] text-slate-500">当前共有</div>
          <div class="text-[34px] font-bold text-indigo-600 leading-tight">{{ heroTotal }}</div>
          <div class="text-[12px] text-slate-500">个知识库 · {{ heroChunks }} 切片</div>
        </div>
      </div>

      <div class="card-r flex-1 flex flex-col overflow-hidden">
        <div class="px-5 py-3 flex flex-wrap items-center gap-3 border-b border-slate-100">
          <h1 class="text-[16px] font-bold text-slate-800">全部知识库</h1>
          <span class="pill pill-blue">共 {{ filtered().length }} 个</span>
          <div class="ml-auto flex items-center gap-2">
            <SearchBox v-model="search" placeholder="搜索知识库名称 / 描述" width="240px" />
            <div class="flex items-center border border-slate-300 rounded-lg overflow-hidden" title="切换视图">
              <button class="kb-view-btn" :class="{ active: viewMode === 'card' }" @click="viewMode = 'card'"><LayoutGrid class="w-4 h-4" /></button>
              <button class="kb-view-btn" :class="{ active: viewMode === 'list' }" @click="viewMode = 'list'"><List class="w-4 h-4" /></button>
            </div>
            <button class="btn-primary inline-flex items-center gap-1.5" @click="openLibModal()"><Plus class="w-4 h-4" /> 新建知识库</button>
          </div>
        </div>

        <!-- 卡片视图（主题色同参考原型：渐变底 + 左侧色条 + 右上装饰圆） -->
        <div v-if="viewMode === 'card'" class="flex-1 overflow-y-auto p-5">
          <div class="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-3 gap-5">
            <div v-for="(l, i) in filtered()" :key="l.libraryId" class="kb-lib-card anim-up" :style="themeVars(i)" @click="openKb(l)">
              <div class="flex items-start justify-between gap-2 relative">
                <div class="flex items-center gap-3 min-w-0">
                  <div class="kb-ic"><BookMarked class="w-[18px] h-[18px]" /></div>
                  <div class="min-w-0">
                    <div class="kb-name font-bold text-[15px] truncate">{{ l.name }}</div>
                    <div class="text-[11px] text-slate-400 mt-1 flex items-center gap-1 font-mono truncate">
                      <Fingerprint class="w-3 h-3 shrink-0" />{{ l.libraryId }}
                    </div>
                  </div>
                </div>
                <div class="flex items-center gap-0.5 shrink-0" @click.stop>
                  <button class="kb-card-more" title="库设置" @click="openLibModal(l)"><Settings2 class="w-[15px] h-[15px]" /></button>
                  <button class="kb-card-more kb-card-del" title="删除" @click="deleteLib(l)"><Trash2 class="w-[15px] h-[15px]" /></button>
                </div>
              </div>
              <p class="text-[13px] text-slate-500 line-clamp-1 min-h-[1.6em] relative">{{ l.description || '暂无描述' }}</p>
              <div class="grid grid-cols-3 gap-2 relative">
                <div class="kb-stat">
                  <div class="flex items-center gap-1.5 text-[14px] font-bold kb-num"><FileText class="w-3.5 h-3.5" />{{ l.docCount ?? 0 }}</div>
                  <div class="text-[11px] text-slate-400 mt-1">文档数</div>
                </div>
                <div class="kb-stat">
                  <div class="flex items-center gap-1.5 text-[14px] font-bold kb-num"><Layers class="w-3.5 h-3.5" />{{ l.chunkCount ?? 0 }}</div>
                  <div class="text-[11px] text-slate-400 mt-1">切片数</div>
                </div>
                <div class="kb-stat">
                  <div class="flex items-center gap-1.5 text-[13px] font-bold kb-num truncate"><Calendar class="w-3.5 h-3.5" /><span class="text-[12px] font-mono" :title="l.createdAt">{{ (l.createdAt || '-').slice(5, 16) }}</span></div>
                  <div class="text-[11px] text-slate-400 mt-1">创建时间</div>
                </div>
              </div>
              <div class="flex items-center gap-2 relative" @click.stop>
                <button class="kb-open-btn" @click="openKb(l)"><FolderOpen class="w-3.5 h-3.5" /> 打开</button>
                <label class="sw" :title="l.enabled === 0 ? '当前已禁用' : '当前已启用'">
                  <input type="checkbox" :checked="l.enabled !== 0" @change="toggleLibrary(l, ($event.target as HTMLInputElement).checked)">
                  <i></i>
                </label>
              </div>
            </div>
          </div>
          <div v-if="!filtered().length" class="text-center py-16"><div class="w-16 h-16 rounded-2xl bg-slate-100 text-slate-300 flex items-center justify-center text-2xl mx-auto mb-3"><Folder class="w-8 h-8" /></div><p class="text-[13px] text-slate-400">暂无知识库，点击「新建知识库」开始</p></div>
        </div>

        <!-- 列表视图 -->
        <div v-else class="flex-1 overflow-y-auto">
          <div class="table-wrap" :class="{ 'tbl-loading': listLoading }">
            <table>
              <thead><tr>
                <th>知识库名称</th><th>描述</th><th>默认切片策略</th><th>文档数</th><th>分块数</th><th>状态</th><th>创建时间</th><th style="width:130px">操作</th>
              </tr></thead>
              <tbody>
                <tr v-for="l in filtered()" :key="l.libraryId" class="cursor-pointer" @click="openKb(l)">
                  <td>
                    <div class="flex items-center gap-2.5">
                      <div class="w-8 h-8 rounded-lg bg-blue-50 flex items-center justify-center text-blue-500 flex-shrink-0"><BookMarked class="w-4 h-4" /></div>
                      <div class="min-w-0">
                        <div class="font-medium">{{ l.name }}</div>
                        <div class="text-[11px] text-slate-400 font-mono">ID: {{ l.libraryId }}</div>
                      </div>
                    </div>
                  </td>
                  <td class="max-w-[240px] truncate text-slate-500">{{ l.description || '-' }}</td>
                  <td><span class="so-tag so-tag--blue">{{ SLICE_NAMES[l.sliceMode] || l.sliceMode || '动态解析' }}</span></td>
                  <td class="font-bold">{{ l.docCount ?? 0 }}</td>
                  <td class="font-bold">{{ l.chunkCount ?? 0 }}</td>
                  <td>
                  <label class="sw" :title="l.enabled === 0 ? '当前已禁用' : '当前已启用'">
                    <input type="checkbox" :checked="l.enabled !== 0" @change="toggleLibrary(l, ($event.target as HTMLInputElement).checked)">
                    <i></i>
                  </label>
                </td>
                  <td class="text-slate-400 text-[12px]">{{ l.createdAt || '-' }}</td>
                  <td @click.stop>
                    <div class="flex items-center gap-1">
                      <button class="icon-act" title="打开" @click="openKb(l)"><FolderOpen class="w-3.5 h-3.5" /></button>
                      <button class="icon-act" title="设置" @click="openLibModal(l)"><Settings2 class="w-3.5 h-3.5" /></button>
                      <button class="icon-act icon-act--danger" title="删除" @click="deleteLib(l)"><Trash2 class="w-3.5 h-3.5" /></button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!filtered().length"><td colspan="8" class="empty-tip">没有匹配的知识库</td></tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </div>

    <!-- 库详情态 -->
    <div v-else class="flex-1 flex flex-col space-y-5">
      <button class="inline-flex items-center gap-2 text-[13px] text-slate-500 hover:text-indigo-600 w-fit" @click="backToList">
        <ArrowLeft class="w-3.5 h-3.5" />返回知识库列表
      </button>

      <!-- 库信息卡（沿用列表卡片主题色） -->
      <div class="p-6 flex flex-wrap items-center gap-5 shrink-0 rounded-2xl" :style="detailThemeVars"
           style="background:linear-gradient(120deg,var(--kb-soft),#ffffff 60%);border:1px solid var(--kb-line);box-shadow:0 12px 28px -20px var(--kb-sh)">
        <div class="kb-ic" style="width:56px;height:56px;border-radius:16px"><BookMarked class="w-6 h-6" /></div>
        <div class="flex-1 min-w-0">
          <div class="flex items-center gap-2.5">
            <h2 class="text-[19px] font-bold kb-name truncate">{{ detailLib.name }}</h2>
            <span class="pill shrink-0" :class="detailLib.enabled === 0 ? 'pill-slate' : 'pill-green'">{{ detailLib.enabled === 0 ? '已禁用' : '已启用' }}</span>
          </div>
          <p class="text-[12.5px] text-slate-400 mt-1.5 truncate">
            {{ detailLib.description || '暂无描述' }} · ID：<span class="font-mono">{{ detailLib.libraryId }}</span>
          </p>
        </div>
        <div class="flex items-center gap-6 pr-2">
          <div class="text-center"><div class="text-[20px] font-bold kb-num">{{ docTotal }}</div><div class="text-[11px] text-slate-400 mt-1">文档数</div></div>
          <div class="text-center"><div class="text-[20px] font-bold kb-num">{{ chunkTotal }}</div><div class="text-[11px] text-slate-400 mt-1">切片数</div></div>
          <div class="text-center"><div class="text-[20px] font-bold kb-num">{{ detailLib.embedModel || '默认' }}</div><div class="text-[11px] text-slate-400 mt-1">向量模型</div></div>
          <div class="text-center"><div class="text-[20px] font-bold kb-num">{{ SLICE_NAMES[detailLib.sliceMode] || '动态解析' }}</div><div class="text-[11px] text-slate-400 mt-1">切片策略</div></div>
        </div>
      </div>

      <!-- tab 卡 -->
      <div class="card-r flex-1 flex flex-col overflow-hidden">
        <div class="px-5 pt-3 flex items-center gap-1 border-b border-slate-100 shrink-0">
          <button class="kb-doc-tab" :class="{ active: docTab === 'docs' }" @click="docTab = 'docs'"><FileText class="w-3.5 h-3.5 mr-1.5" />文档管理</button>
          <button class="kb-doc-tab" :class="{ active: docTab === 'set' }" @click="docTab = 'set'"><Settings2 class="w-3.5 h-3.5 mr-1.5" />参数设置</button>
          <button class="kb-doc-tab" :class="{ active: docTab === 'graph' }" @click="docTab = 'graph'"><Share2 class="w-3.5 h-3.5 mr-1.5" />知识图谱</button>
          <button class="kb-doc-tab" :class="{ active: docTab === 'wiki' }" @click="docTab = 'wiki'"><BookOpen class="w-3.5 h-3.5 mr-1.5" />Wiki 百科</button>
          <button class="kb-doc-tab" :class="{ active: docTab === 'test' }" @click="docTab = 'test'"><Pencil class="w-3.5 h-3.5 mr-1.5" />检索测试</button>
        </div>

        <!-- 文档管理 -->
        <div v-if="docTab === 'docs'" class="flex-1 flex flex-col overflow-hidden">
          <div class="px-5 py-3 flex items-center gap-2.5 border-b border-slate-50 shrink-0">
            <input ref="uploadInput" type="file" class="hidden" multiple @change="onUpload">
            <button class="btn-primary inline-flex items-center gap-1.5" @click="uploadInput?.click()"><CloudUpload class="w-4 h-4" /> 上传文档</button>
            <span class="ml-auto text-[12px] text-slate-400">共 <b class="text-slate-600">{{ docTotal }}</b> 文档 · <b class="text-slate-600">{{ chunkTotal }}</b> 切片</span>
          </div>
          <div class="flex-1 overflow-y-auto">
            <div class="table-wrap">
              <table>
                <thead><tr>
                  <th>文件名</th><th>文件大小</th><th>切片数</th><th>状态</th><th>更新时间</th><th style="width:130px">操作</th>
                </tr></thead>
                <tbody>
                  <tr v-for="k in docs" :key="k.docId">
                    <td>
                      <div class="flex items-center gap-2.5 min-w-0">
                        <img :src="docIcon(k)" class="w-8 h-8 shrink-0" :title="extOf(k) ? extOf(k).toUpperCase() : '未知类型'">
                        <div class="min-w-0">
                          <div class="font-medium text-slate-700 truncate">{{ displayNameOf(k) || '（未命名）' }}</div>
                          <div class="text-[11px] text-slate-400 font-mono truncate">ID: {{ k.docId }}</div>
                        </div>
                      </div>
                    </td>
                    <td class="text-slate-500">{{ fmtSize(k.fileSize) }}</td>
                    <td>
                      <button v-if="(k.chunks ?? 0) > 0" class="font-bold text-[#1677ff] hover:underline cursor-pointer bg-transparent border-none p-0"
                              :title="'查看 ' + k.chunks + ' 个切片'" @click="openChunks(k)">{{ k.chunks }}</button>
                      <span v-else class="font-bold text-slate-400">{{ k.chunks }}</span>
                    </td>
                    <td>
                      <span class="pill" :class="docStatusOf(k)[1]">{{ docStatusOf(k)[0] }}{{ docStatusOf(k)[2] }}</span>
                    </td>
                    <td class="text-slate-400 text-[12px]">{{ k.ingestedAt || '-' }}</td>
                    <td @click.stop>
                      <div class="flex items-center gap-1">
                        <button class="icon-act" title="设置" @click="openSliceModal(k.docId, k.title, k.sliceMode || 'AUTO')"><Settings2 class="w-3.5 h-3.5" /></button>
                        <button class="icon-act icon-act--danger" title="删除" @click="deleteDoc(k)"><Trash2 class="w-3.5 h-3.5" /></button>
                        <div class="relative more-wrap">
                          <button class="icon-act" title="更多" @click="toggleMore(k.docId)"><MoreHorizontal class="w-3.5 h-3.5" /></button>
                          <div v-if="moreOpenFor === k.docId"
                               class="absolute right-0 top-[30px] z-[500] w-[124px] bg-white rounded-lg shadow-lg border border-slate-100 py-1">
                            <button v-if="previewable(k)" class="more-item" @click="previewDoc(k); closeMore()"><Eye class="w-3.5 h-3.5" /> 预览</button>
                            <button v-if="k.ossKey && k.ossKey.trim()" class="more-item" @click="downloadDoc(k); closeMore()"><Download class="w-3.5 h-3.5" /> 下载</button>
                            <button class="more-item" @click="openRename(k); closeMore()"><Pencil class="w-3.5 h-3.5" /> 重命名</button>
                          </div>
                        </div>
                      </div>
                    </td>
                  </tr>
                  <tr v-if="!docs.length"><td colspan="6" class="empty-tip">库内暂无文档，点击「上传文档」开始</td></tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>

        <!-- 参数设置 -->
        <div v-else-if="docTab === 'set'" class="flex-1 overflow-y-auto">
          <form class="p-6 grid grid-cols-1 lg:grid-cols-2 gap-5" @submit.prevent>
            <div><label class="form-label">知识库名称</label><input v-model="setForm.name" type="text" class="text-input w-full" maxlength="128"></div>
            <div>
              <label class="form-label">向量模型</label>
              <select v-model="setForm.embedModel" class="text-input w-full">
                <option v-if="!embedOptions.length" value="" disabled>暂无向量模型，请先在「模型管理」中配置</option>
                <option v-for="m in embedOptions" :key="m.id" :value="m.name">{{ m.name }}{{ m.enabled ? '' : '（已停用）' }}</option>
              </select>
            </div>
            <div class="lg:col-span-2"><label class="form-label">描述</label>
              <textarea v-model="setForm.description" rows="3" class="form-area text-input !h-auto w-full" maxlength="512" placeholder="一句话说明这个知识库的用途"></textarea></div>
            <div><label class="form-label">默认切片策略</label>
              <select v-model="setForm.sliceMode" class="text-input w-full">
                <option value="AUTO">动态解析（推荐）</option>
                <option value="PARAGRAPH_TOKEN">按 Token+段落切（推荐）</option>
                <option value="HEADING_TITLE">按标题段落切</option>
                <option value="QA_PAIR">按问答对切片</option>
                <option value="BY_LINE">按行切片（表格）</option>
                <option value="CUSTOM">自定义切片</option>
                <option value="BY_PAGE">按页切片（pdf/ppt）</option>
                <option value="SINGLE">按单个切片（表格）</option>
              </select></div>
            <div class="lg:col-span-2 flex items-center justify-between pt-4 border-t border-slate-100">
              <span class="text-[12px] text-slate-400">保存后热生效；新策略对之后上传/重新切片的文档生效</span>
              <button type="button" class="btn-primary inline-flex items-center gap-1.5" @click="saveDetailSettings()">
                <Settings2 class="w-4 h-4" /> 保存设置
              </button>
            </div>
          </form>
        </div>

        <!-- 知识图谱 -->
        <div v-else-if="docTab === 'graph'" class="flex-1 flex flex-col overflow-hidden">
          <GraphPanel :lib="detailLib" :docs="docs" />
        </div>

        <!-- Wiki 百科 -->
        <div v-else-if="docTab === 'wiki'" class="flex-1 flex flex-col overflow-hidden">
          <WikiPanel :lib="detailLib" :docs="docs" />
        </div>

        <!-- 检索测试 -->
        <div v-else-if="docTab === 'test'" class="flex-1 overflow-y-auto">
          <div class="p-6">
            <div class="flex gap-2.5">
              <input v-model="testQ" class="text-input flex-1" placeholder="输入问题，验证知识库召回效果" @keydown.enter="runTest()">
              <button class="btn-primary" @click="runTest()"><Search class="w-4 h-4" /> 检索</button>
            </div>
            <p class="text-[11.5px] text-slate-400 mt-2">走与线上问答相同的混合检索链；结果已按当前知识库过滤</p>
            <div class="mt-4 space-y-3">
              <div v-for="(r, i) in testResults" :key="i" class="rounded-xl border border-slate-200/70 p-4 anim-up">
                <div class="flex items-center gap-2">
                  <span class="pill pill-blue">#{{ i + 1 }}</span>
                  <span class="text-[12px] text-slate-500 truncate flex-1">{{ r.title || r.docId }}</span>
                  <span class="pill" :class="r.score >= 0.6 ? 'pill-green' : r.score >= 0.35 ? 'pill-amber' : 'pill-slate'">score {{ Number(r.score).toFixed(3) }}</span>
                </div>
                <p class="text-[13px] text-slate-600 leading-relaxed mt-2.5">{{ r.snippet }}</p>
              </div>
              <p v-if="!testResults.length && testRan" class="text-[13px] text-slate-400 text-center py-8">未检索到当前知识库的相关切片</p>
              <p v-if="!testRan" class="text-[13px] text-slate-400 text-center py-10">输入问题开始体验混合检索（全文 + 向量）</p>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 切片浏览器弹窗 -->
    <div v-if="chunkViewer.visible" class="absolute inset-0 z-[4000] bg-black/45 flex items-center justify-center p-6"
         @click.self="chunkViewer.visible = false">
      <div class="bg-white rounded-xl w-[1100px] max-w-[94vw] h-[88%] flex flex-col overflow-hidden shadow-2xl" @click.stop>
        <!-- 头部：文档信息 + 右侧关闭 -->
        <div class="h-[56px] min-h-[56px] px-4 border-b border-slate-100 flex items-center gap-3 shrink-0">
          <img :src="docIcon(chunkViewer.doc as KbDoc)" class="w-8 h-8 shrink-0">
          <div class="min-w-0">
            <div class="font-bold text-[15px] truncate">{{ displayNameOf(chunkViewer.doc as KbDoc) || '（未命名）' }}</div>
            <div class="text-[11px] text-slate-400">{{ (chunkViewer.doc as KbDoc).ingestedAt || '' }} · 共 {{ chunkViewer.total }} 个切片</div>
          </div>
          <button class="toolbar-icon-btn ml-auto" title="关闭" @click="chunkViewer.visible = false"><X class="w-4 h-4" /></button>
        </div>
        <!-- 主体：左列表 + 右详情 -->
        <div class="flex-1 min-h-0 flex">
          <div class="w-[250px] shrink-0 border-r border-slate-100 flex flex-col">
            <div class="p-2.5">
              <SearchBox v-model="chunkViewer.query" placeholder="搜索切片" width="100%" @enter="searchChunks()" />
            </div>
            <div class="flex-1 overflow-y-auto px-2 pb-2" @scroll="onChunkListScroll">
              <button v-for="c in chunkViewer.items" :key="c.chunkId"
                      class="w-full flex items-center gap-2 px-2.5 py-2 rounded-lg text-left mb-0.5 border-none bg-transparent cursor-pointer transition"
                      :class="chunkViewer.selected?.chunkId === c.chunkId ? 'bg-[#e8f3ff]' : 'hover:bg-slate-50'"
                      @click="chunkViewer.selected = c">
                <span class="text-[12px] text-slate-400 shrink-0">#{{ c.no }}</span>
                <span class="text-[12.5px] font-mono truncate" :class="chunkViewer.selected?.chunkId === c.chunkId ? 'text-[#1677ff] font-medium' : 'text-slate-600'">{{ shortId(c.chunkId) }}</span>
              </button>
              <p v-if="chunkViewer.loading" class="text-[12px] text-slate-400 text-center py-3">加载中…</p>
              <p v-else-if="!chunkViewer.items.length" class="text-[12px] text-slate-400 text-center py-6">没有匹配的切片</p>
              <p v-else-if="!chunkViewer.hasMore" class="text-[11px] text-slate-300 text-center py-3">没有更多了</p>
            </div>
          </div>
          <div class="flex-1 min-w-0 overflow-y-auto p-5">
            <template v-if="chunkViewer.selected">
              <div class="flex items-center gap-2 mb-4">
                <span class="text-[13px] font-bold text-slate-500">#{{ chunkViewer.selected.no }}</span>
                <span class="text-[12px] font-mono text-slate-500 bg-slate-100 rounded px-2 py-0.5">{{ chunkViewer.selected.chunkId }}</span>
                <span v-if="chunkViewer.selected.pageNo" class="text-[11px] text-slate-400">第 {{ chunkViewer.selected.pageNo }} 页</span>
              </div>
              <h4 class="text-[14px] font-bold text-slate-800 mb-3">切片详情</h4>
              <pre class="text-[13px] leading-relaxed text-slate-700 whitespace-pre-wrap break-words font-sans">{{ chunkViewer.selected.content || '（空）' }}</pre>
            </template>
            <p v-else class="text-[13px] text-slate-400 text-center py-16">选择左侧切片查看详情</p>
          </div>
        </div>
      </div>
    </div>

    <!-- 重命名弹窗 -->
    <Teleport to="body">
      <div v-if="renameModal.visible" class="fixed inset-0 z-[4300] bg-black/45 flex items-center justify-center p-4" @click.self="renameModal.visible = false">
        <div class="bg-white rounded-xl w-[420px] max-w-[92vw] overflow-hidden shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 font-bold text-[15px]">重命名文档</div>
          <div class="p-5">
            <label class="form-label">文档名称</label>
            <input v-model="renameModal.title" type="text" class="text-input w-full" maxlength="200"
                   placeholder="只填文件名称，后缀自动保留" @keydown.enter="saveRename">
            <p class="text-[12px] text-slate-400 mt-2">只需填写文件名称部分，原文件后缀（如 .docx）会自动保留。</p>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2">
            <button class="btn-ghost" @click="renameModal.visible = false">取消</button>
            <button class="btn-primary" @click="saveRename">保存</button>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- 删除二次确认弹窗 -->
    <ConfirmDialog :visible="confirmVisible" :message="confirmMessage" @cancel="confirmVisible = false" @confirm="onConfirm" />

    <!-- 新建/编辑知识库弹窗 -->
    <Teleport to="body">
      <div v-if="libModalVisible" class="fixed inset-0 z-[4200] bg-black/45 flex items-center justify-center p-4" @click.self="libModalVisible = false">
        <div class="bg-white rounded-xl w-[560px] max-w-[94vw] max-h-[90vh] overflow-y-auto shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 flex items-center">
            <div class="font-bold text-[15px]">{{ libForm.libraryId ? '知识库设置' : '新建知识库' }}</div>
            <button class="toolbar-icon-btn ml-auto" @click="libModalVisible = false"><X class="w-4 h-4" /></button>
          </div>
          <div class="p-5 space-y-4">
            <div><label class="form-label">知识库名称 <span class="text-red-500">*</span></label>
              <input v-model="libForm.name" type="text" class="text-input w-full" maxlength="128" placeholder="如：RTK 产品知识库"></div>
            <div><label class="form-label">知识库描述</label>
              <textarea v-model="libForm.description" rows="3" class="form-area text-input !h-auto w-full" maxlength="512" placeholder="这个知识库用来回答什么问题"></textarea></div>
            <div class="grid grid-cols-2 gap-4">
              <div><label class="form-label">向量模型 <span class="text-red-500">*</span></label>
                <select v-model="libForm.embedModel" class="text-input w-full" required>
                  <option v-if="!embedOptions.length" value="" disabled>暂无向量模型，请先在「模型管理」中配置</option>
                  <option v-for="m in embedOptions" :key="m.id" :value="m.name">{{ m.name }}{{ m.enabled ? '' : '（已停用）' }}</option>
                </select></div>
              <div><label class="form-label">启用状态</label>
                <div class="flex items-center gap-3 h-[38px]">
                  <label class="sw"><input type="checkbox" :checked="libForm.enabled === 1" @change="libForm.enabled = ($event.target as HTMLInputElement).checked ? 1 : 0"><i></i></label>
                  <span class="text-[12.5px] text-slate-500">{{ libForm.enabled === 1 ? '启用中，文档参与检索' : '已禁用，文档不参与检索' }}</span>
                </div>
              </div>
              <div><label class="form-label">知识图谱</label>
                <div class="flex items-center gap-3 h-[38px]">
                  <label class="sw"><input type="checkbox" :checked="libForm.graphEnabled === 1" @change="libForm.graphEnabled = ($event.target as HTMLInputElement).checked ? 1 : 0"><i></i></label>
                  <span class="text-[12.5px] text-slate-500">{{ libForm.graphEnabled === 1 ? '摄取后自动抽取实体关系' : '关闭（可在图谱页签开启）' }}</span>
                </div>
              </div>
              <div><label class="form-label">Wiki 百科</label>
                <div class="flex items-center gap-3 h-[38px]">
                  <label class="sw"><input type="checkbox" :checked="libForm.wikiEnabled === 1" @change="libForm.wikiEnabled = ($event.target as HTMLInputElement).checked ? 1 : 0"><i></i></label>
                  <span class="text-[12.5px] text-slate-500">{{ libForm.wikiEnabled === 1 ? '摄取后自动生成词条' : '关闭（可在百科页签开启）' }}</span>
                </div>
              </div>
              <div class="lg:col-span-2 col-span-2"><label class="form-label">默认切片策略</label>
                <select v-model="libForm.sliceMode" class="text-input w-full">
                  <option value="AUTO">动态解析（推荐）</option>
                  <option value="PARAGRAPH_TOKEN">按 Token+段落切（推荐）</option>
                <option value="HEADING_TITLE">按标题段落切</option>
                  <option value="QA_PAIR">按问答对切片</option>
                  <option value="BY_LINE">按行切片（表格）</option>
                  <option value="CUSTOM">自定义切片</option>
                  <option value="BY_PAGE">按页切片（pdf/ppt）</option>
                  <option value="SINGLE">按单个切片（表格）</option>
                </select></div>
            </div>
            <div v-if="libForm.sliceMode === 'CUSTOM'" class="border border-slate-200 rounded-lg p-4 bg-slate-50">
              <div class="text-[13px] font-medium mb-3">自定义切片参数</div>
              <div class="grid grid-cols-2 gap-3">
                <div><label class="form-label">分隔符</label><input v-model="libForm.sep" type="text" class="text-input w-full"></div>
                <div><label class="form-label">切片重叠</label><input v-model.number="libForm.overlap" type="number" class="text-input w-full" min="0"></div>
                <div><label class="form-label">切片最小长度</label><input v-model.number="libForm.min" type="number" class="text-input w-full" min="1"></div>
                <div><label class="form-label">切片最大长度</label><input v-model.number="libForm.max" type="number" class="text-input w-full" min="1"></div>
              </div>
            </div>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2">
            <button class="btn-ghost" @click="libModalVisible = false">取消</button>
            <button class="btn-primary" @click="saveLib">{{ libForm.libraryId ? '保存' : '创建' }}</button>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- 文档切片设置弹窗 -->
    <Teleport to="body">
      <div v-if="sliceModalVisible" class="fixed inset-0 z-[4200] bg-black/45 flex items-center justify-center p-4" @click.self="sliceModalVisible = false">
        <div class="bg-white rounded-xl w-[640px] max-w-[94vw] overflow-hidden shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 flex items-center">
            <div class="font-bold text-[15px]">文档切片设置</div>
            <div class="text-[11px] text-slate-400 ml-3 truncate">{{ sliceForm.title }}</div>
            <button class="toolbar-icon-btn ml-auto" @click="sliceModalVisible = false"><X class="w-4 h-4" /></button>
          </div>
          <div class="p-5 space-y-4">
            <div><label class="form-label">切片模式</label>
              <select v-model="sliceForm.mode" class="text-input w-full">
                <option value="AUTO">动态解析（推荐）</option>
                <option value="PARAGRAPH_TOKEN">按 Token+段落切（推荐）</option>
                <option value="HEADING_TITLE">按标题段落切</option>
                <option value="QA_PAIR">按问答对切片</option>
                <option value="BY_LINE">按行切片（xls/xlsx/csv）</option>
                <option value="CUSTOM">自定义切片</option>
                <option value="BY_PAGE">按页切片（pdf/ppt/pptx）</option>
                <option value="SINGLE">按单个切片（表格）</option>
              </select></div>
            <div v-if="sliceForm.mode === 'CUSTOM'" class="border border-slate-200 rounded-lg p-4 bg-slate-50">
              <div class="text-[13px] font-medium mb-3">自定义切片参数</div>
              <div class="grid grid-cols-2 gap-3">
                <div><label class="form-label">分隔符</label><input v-model="sliceForm.sep" type="text" class="text-input w-full"></div>
                <div><label class="form-label">切片重叠</label><input v-model.number="sliceForm.overlap" type="number" class="text-input w-full" min="0"></div>
                <div><label class="form-label">切片最小长度</label><input v-model.number="sliceForm.min" type="number" class="text-input w-full" min="1"></div>
                <div><label class="form-label">切片最大长度</label><input v-model.number="sliceForm.max" type="number" class="text-input w-full" min="1"></div>
              </div>
            </div>
            <p class="text-[12px] text-slate-400">保存后可点击「保存并重切」立即按新策略重新切片（无需重新上传文档）。</p>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2">
            <button class="btn-ghost" @click="sliceModalVisible = false">取消</button>
            <button class="btn-primary" @click="saveSlice(false)">仅保存</button>
            <button class="btn-primary inline-flex items-center gap-1.5" :disabled="reslicing" @click="saveSlice(true)">
              {{ reslicing ? '重切中…' : '保存并重切' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
