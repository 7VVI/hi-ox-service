<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  RefreshCw, Pencil, Trash2, Link2, BookOpen, Play,
  ListTree, List as ListIcon, ChevronDown, ChevronRight,
} from 'lucide-vue-next'
import { api } from '@/api'
import { showToast } from '@/hooks/useToast'
import type { KbDoc } from '@/types/admin'
import type { KbLibraryRow } from '@/store'

const props = defineProps<{ lib: KbLibraryRow; docs: KbDoc[] }>()

/* ===================== 开关 ===================== */
const wikiOn = ref(0)
const toggling = ref(false)

async function loadFlag(): Promise<void> {
  try {
    const d = await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/ontology')
    wikiOn.value = d.wikiEnabled ? 1 : 0
  } catch { wikiOn.value = props.lib.wikiEnabled === 1 ? 1 : 0 }
}

async function toggleWiki(on: boolean): Promise<void> {
  toggling.value = true
  let cfg: any = {}
  try { cfg = props.lib.sliceConfig ? JSON.parse(props.lib.sliceConfig) : {} } catch { /* 忽略坏 JSON */ }
  try {
    await api('/admin/api/kb/libraries', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        libraryId: props.lib.libraryId, name: props.lib.name,
        description: props.lib.description || '', embedModel: props.lib.embedModel || '',
        sliceMode: props.lib.sliceMode || 'AUTO', sliceConfig: cfg,
        enabled: props.lib.enabled === 0 ? 0 : 1, wikiEnabled: on ? 1 : 0,
      }),
    })
    wikiOn.value = on ? 1 : 0
    if (on) showToast('百科已开启：文档摄取完成将自动生成词条', 'success')
  } catch (e) { showToast(`操作失败：${(e as Error).message}`, 'error') }
  finally { toggling.value = false }
}

/* ===================== 页面列表 ===================== */
interface WikiPageRow {
  pageId: number; slug: string; title: string; pageType: string
  category?: string
  docId: string | null; backlinks: number; updatedAt: string
  outgoing: Array<{ slug: string; title: string }>
}

const pages = ref<WikiPageRow[]>([])
const listLoading = ref(false)
const typeFilter = ref('')
const searchQ = ref('')

const TYPE_NAMES: Record<string, string> = { SUMMARY: '文档摘要', ENTITY: '实体词条', INDEX: '索引' }

/** 视图模式：树状（文档摘要 → 其派生词条）/ 列表，记忆到 localStorage */
const viewMode = ref<'tree' | 'list'>(
  localStorage.getItem('kb_wiki_view') === 'list' ? 'list' : 'tree')

watch(viewMode, v => localStorage.setItem('kb_wiki_view', v))

async function loadPages(): Promise<void> {
  listLoading.value = true
  try {
    // 始终拉全量：树视图需要完整父子归属，类型/搜索过滤在前端做（页面量小）
    const d = await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/wiki/pages')
    pages.value = d.pages || []
    // 详情页若已被删除则清空
    if (current.value && !pages.value.some(p => p.pageId === current.value)) current.value = null
  } catch (e) { showToast(`页面加载失败：${(e as Error).message}`, 'error') }
  finally { listLoading.value = false }
}

/** 类型 + 搜索过滤（列表视图与树视图共用同一匹配规则） */
function matchPage(p: WikiPageRow): boolean {
  const q = searchQ.value.trim().toLowerCase()
  if (q && !p.title.toLowerCase().includes(q) && !p.slug.toLowerCase().includes(q)) return false
  return !typeFilter.value || p.pageType === typeFilter.value
}

const filteredPages = computed(() => pages.value.filter(matchPage))

/** 树结构：文档摘要页为根（按 docId 聚合其派生的实体词条），词条再按概念分类分组；索引页挂根级 */
interface TreeGroup { name: string; items: WikiPageRow[] }
interface TreeNode { page: WikiPageRow; groups: TreeGroup[]; total: number }

const pageTree = computed<TreeNode[]>(() => {
  const nodes: TreeNode[] = []
  const summaries = pages.value.filter(p => p.pageType === 'SUMMARY')
  const groupedDocs = new Set(summaries.map(s => s.docId))
  for (const s of summaries) {
    const entities = pages.value.filter(p => p.pageType === 'ENTITY' && p.docId && p.docId === s.docId && matchPage(p))
    if (!matchPage(s) && !entities.length) continue
    // 按概念分类分组（保持出现顺序）；无 category 的词条归入无名组（不渲染分组行，保持平铺视觉）
    const order: string[] = []
    const byCat = new Map<string, WikiPageRow[]>()
    for (const e of entities) {
      const cat = (e.category || '').trim()
      if (!byCat.has(cat)) { byCat.set(cat, []); order.push(cat) }
      byCat.get(cat)!.push(e)
    }
    nodes.push({
      page: s,
      groups: order.map(name => ({ name, items: byCat.get(name)! })),
      total: entities.length,
    })
  }
  for (const p of pages.value) {
    if (p.pageType === 'SUMMARY') continue
    if (p.pageType === 'ENTITY' && p.docId && groupedDocs.has(p.docId)) continue
    if (matchPage(p)) nodes.push({ page: p, groups: [], total: 0 })
  }
  return nodes
})

/** 折叠状态：被手动折叠的父节点 slug / 分组 key（slug##分类名），默认全部展开 */
const collapsed = ref<Set<string>>(new Set())

function toggleCollapse(key: string): void {
  const next = new Set(collapsed.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  collapsed.value = next
}

/* ===================== 页面阅读 ===================== */
const current = ref<number | null>(null)
const pageDetail = ref<any>(null)
const detailLoading = ref(false)

async function openPage(id: number): Promise<void> {
  current.value = id
  detailLoading.value = true
  try {
    pageDetail.value = await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId)
      + '/wiki/pages/' + id)
  } catch (e) { showToast(`页面加载失败：${(e as Error).message}`, 'error') }
  finally { detailLoading.value = false }
}

function openBySlug(slug: string): void {
  const p = pages.value.find(x => x.slug === slug)
  if (p) openPage(p.pageId)
  else showToast('目标页面不存在（可能尚未生成）', 'warn')
}

/**
 * 轻量 Markdown 渲染器（内容为系统生成，覆盖实际会用到的语法全集）：
 * 标题 / 无序·有序·嵌套列表 / 加粗 / 斜体 / 删除线 / 行内代码 / 围栏代码块 /
 * 表格（含对齐） / 引用块 / 分隔线 / [[互链]]。
 */
function renderWiki(content: string): string {
  const esc = (s: string) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  // 互链标题解析用全库页面映射（出链可能指向本页 outgoing 之外的页面）
  const slugTitle = (slug: string) =>
    pages.value.find(x => x.slug === slug)?.title || slug
  // 行内渲染：先转义；行内代码用占位符保护（内部不再做加粗/斜体/互链替换）
  const codes: string[] = []
  const inline = (raw: string): string => {
    let s = esc(raw)
    s = s.replace(/`([^`]+)`/g, (_m, c: string) => {
      codes.push(c)
      return `\u0000${codes.length - 1}\u0000`
    })
    s = s.replace(/\*\*(.+?)\*\*/g, '<b>$1</b>')
    s = s.replace(/(^|[^*])\*([^*\n]+)\*(?!\*)/g, '$1<em>$2</em>')
    s = s.replace(/~~([^~\n]+)~~/g, '<del>$1</del>')
    s = s.replace(/\[\[([^\]]+)\]\]/g, (_m, slug: string) =>
      `<a class="wiki-link" data-slug="${slug}" href="javascript:;">${slugTitle(slug)}</a>`)
    return s.replace(/\u0000(\d+)\u0000/g, (_m, i: string) => `<code class="wt-code">${codes[Number(i)]}</code>`)
  }
  const html: string[] = []
  // 列表开标签栈：支持缩进嵌套（li 未闭合时其内追加子列表）
  const open: Array<{ tag: 'ul' | 'ol'; indent: number; liOpen: boolean }> = []
  const closeLists = (depth: number): void => {
    while (open.length > depth) {
      const top = open[open.length - 1]
      if (top.liOpen) { html.push('</li>'); top.liOpen = false }
      html.push(`</${top.tag}>`)
      open.pop()
    }
  }
  const closeAllLists = (): void => closeLists(0)
  let inCode = false
  let codeBuf: string[] = []
  const lines = (content || '').split(/\r?\n/)
  /** 表格分隔行（:--- / ---: / :---: 的组合） */
  const isSep = (s: string) => /^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$/.test(s)
    && s.includes('|') && s.includes('-')
  const cells = (s: string): string[] => {
    let x = s.trim()
    if (x.startsWith('|')) x = x.slice(1)
    if (x.endsWith('|')) x = x.slice(0, -1)
    return x.split('|').map(c => c.trim())
  }
  let i = 0
  while (i < lines.length) {
    const rawLine = lines[i]
    const t = rawLine.trim()
    // 围栏代码块：``` 开关；块内原样保留（只转义），不做任何行内替换
    if (t.startsWith('```')) {
      if (!inCode) { inCode = true; codeBuf = []; closeAllLists() }
      else {
        html.push(`<pre class="wt-pre"><code>${esc(codeBuf.join('\n'))}</code></pre>`)
        inCode = false
      }
      i++
      continue
    }
    if (inCode) { codeBuf.push(rawLine); i++; continue }
    // 表格：本行以 | 开头且下一行是分隔行
    if (t.startsWith('|') && i + 1 < lines.length && isSep(lines[i + 1])) {
      closeAllLists()
      const aligns = cells(lines[i + 1]).map(c => {
        const left = c.startsWith(':'), right = c.endsWith(':')
        return left && right ? 'center' : right ? 'right' : 'left'
      })
      const header = cells(t)
      i += 2
      const rows: string[][] = []
      while (i < lines.length && lines[i].trim().startsWith('|')) { rows.push(cells(lines[i])); i++ }
      const ths = header.map((h, idx) =>
        `<th style="text-align:${aligns[idx] || 'left'}">${inline(h)}</th>`).join('')
      const body = rows.map(r =>
        '<tr>' + r.map((c, idx) =>
          `<td style="text-align:${aligns[idx] || 'left'}">${inline(c)}</td>`).join('') + '</tr>').join('')
      html.push(`<table class="wt-table"><thead><tr>${ths}</tr></thead><tbody>${body}</tbody></table>`)
      continue
    }
    // 引用块：连续 > 行合并为一个 blockquote
    if (t.startsWith('>')) {
      closeAllLists()
      const buf: string[] = []
      while (i < lines.length && lines[i].trim().startsWith('>')) {
        buf.push(lines[i].trim().replace(/^>\s?/, ''))
        i++
      }
      html.push(`<blockquote class="wt-quote">${
        buf.map(b => `<p class="wt-p">${inline(b)}</p>`).join('')}</blockquote>`)
      continue
    }
    // 分隔线
    if (/^(-{3,}|\*{3,}|_{3,})$/.test(t)) {
      closeAllLists()
      html.push('<hr class="wt-hr"/>')
      i++
      continue
    }
    const hm = t.match(/^(#{1,4})\s+(.*)$/)
    if (hm) {
      closeAllLists()
      html.push(`<h${hm[1].length + 2} class="wt-h">${inline(hm[2])}</h${hm[1].length + 2}>`)
      i++
      continue
    }
    // 列表（支持缩进嵌套：li 未闭合时子列表追加其内）
    const lm = rawLine.match(/^(\s*)([-*]|\d+[.、)])\s+(.*)$/)
    if (lm) {
      const indent = lm[1].replace(/\t/g, '  ').length
      const ordered = /\d/.test(lm[2])
      // 收拢比当前更深的层级
      while (open.length && open[open.length - 1].indent > indent) closeLists(open.length - 1)
      if (open.length && open[open.length - 1].liOpen) {
        html.push('</li>')
        open[open.length - 1].liOpen = false
      }
      if (!open.length || open[open.length - 1].indent < indent) {
        open.push({ tag: ordered ? 'ol' : 'ul', indent, liOpen: false })
        html.push(`<${ordered ? 'ol' : 'ul'} class="wt-ul">`)
      }
      html.push(`<li>${inline(lm[3])}`)
      open[open.length - 1].liOpen = true
      i++
      continue
    }
    if (t) {
      closeAllLists()
      html.push(`<p class="wt-p">${inline(rawLine)}</p>`)
    }
    i++
  }
  // 收尾：未闭合的围栏/列表全部收拢
  if (inCode && codeBuf.length) html.push(`<pre class="wt-pre"><code>${esc(codeBuf.join('\n'))}</code></pre>`)
  closeAllLists()
  return html.join('')
}

function onContentClick(ev: MouseEvent): void {
  const a = (ev.target as HTMLElement).closest('a.wiki-link') as HTMLElement | null
  if (a?.dataset.slug) openBySlug(a.dataset.slug)
}

/* ===================== 编辑 / 删除 / 重建 ===================== */
const editModal = ref(false)
const editForm = ref({ pageId: 0, title: '', content: '', aliases: '' })
const saving = ref(false)
const rebuilding = ref('')

function openEdit(): void {
  if (!pageDetail.value) return
  editForm.value = {
    pageId: pageDetail.value.pageId,
    title: pageDetail.value.title || '',
    content: pageDetail.value.content || '',
    aliases: (pageDetail.value.aliases || []).join(', '),
  }
  editModal.value = true
}

async function saveEdit(): Promise<void> {
  saving.value = true
  try {
    await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId)
      + '/wiki/pages/' + editForm.value.pageId, {
      method: 'PUT', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        title: editForm.value.title,
        content: editForm.value.content,
        aliases: editForm.value.aliases.split(/[,，]/).map(s => s.trim()).filter(Boolean),
      }),
    })
    showToast('页面已保存', 'success')
    editModal.value = false
    await loadPages()
    if (current.value === editForm.value.pageId) openPage(current.value)
  } catch (e) { showToast(`保存失败：${(e as Error).message}`, 'error') }
  finally { saving.value = false }
}

async function deletePage(): Promise<void> {
  if (!pageDetail.value) return
  if (!confirm(`确认删除页面「${pageDetail.value.title}」？`)) return
  try {
    await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId)
      + '/wiki/pages/' + pageDetail.value.pageId, { method: 'DELETE' })
    showToast('页面已删除', 'success')
    current.value = null
    pageDetail.value = null
    loadPages()
  } catch (e) { showToast(`删除失败：${(e as Error).message}`, 'error') }
}

async function rebuild(docId?: string): Promise<void> {
  rebuilding.value = docId || 'all'
  const wasOff = wikiOn.value !== 1
  try {
    await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/wiki/rebuild', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(docId ? { docId } : {}),
    })
    if (wasOff) {
      // 后端重建会顺带开启库 Wiki 开关：同步前端状态与父组件列表，避免显示不一致
      wikiOn.value = 1
      props.lib.wikiEnabled = 1
      showToast('已自动开启百科并加入生成队列', 'success')
    } else {
      showToast('已加入生成队列，完成后自动刷新', 'success')
    }
    scheduleRefresh()
  } catch (e) { showToast(`重建失败：${(e as Error).message}`, 'error') }
  finally { rebuilding.value = '' }
}

async function refreshLinks(): Promise<void> {
  try {
    await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/wiki/refresh-links',
      { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' })
    showToast('互链与索引已刷新', 'success')
    loadPages()
  } catch (e) { showToast(`刷新失败：${(e as Error).message}`, 'error') }
}

/** 排队/生成中时轮询刷新列表 */
let timer: ReturnType<typeof setTimeout> | null = null

function scheduleRefresh(): void {
  if (timer) { clearTimeout(timer); timer = null }
  const busy = props.docs.some(d => ['PENDING', 'PROCESSING'].includes((d.wikiStatus || '').toUpperCase()))
  if (busy) timer = setTimeout(() => { loadPages(); scheduleRefresh() }, 6000)
}

onMounted(async () => {
  await loadFlag()
  loadPages()
  scheduleRefresh()
})

watch(() => props.lib.libraryId, () => {
  current.value = null
  pageDetail.value = null
  loadFlag().then(loadPages)
})
watch(() => props.docs, scheduleRefresh)
</script>

<template>
  <div class="flex-1 flex overflow-hidden">
    <!-- 左：页面列表 -->
    <div class="w-[340px] shrink-0 border-r border-slate-100 flex flex-col">
      <div class="p-3 space-y-2.5 border-b border-slate-100">
        <div class="flex items-center gap-2.5">
          <BookOpen class="w-4 h-4 text-indigo-500 shrink-0" />
          <div>
            <div class="text-[13px] font-bold text-slate-700">Wiki 百科</div>
            <div class="text-[10.5px] text-slate-400 mt-0.5">自动生成交互式知识词条</div>
          </div>
          <label class="sw ml-auto" title="Wiki 开关">
            <input type="checkbox" :checked="wikiOn === 1" :disabled="toggling"
                   @change="toggleWiki(($event.target as HTMLInputElement).checked)"><i></i>
          </label>
        </div>
        <div class="flex gap-1.5">
          <input v-model="searchQ" class="text-input flex-1 !h-[30px] text-[12px]" placeholder="搜索页面">
          <button class="btn-ghost !px-2" title="全部重建" :disabled="rebuilding === 'all'" @click="rebuild()">
            <Play class="w-3.5 h-3.5" />
          </button>
          <button class="btn-ghost !px-2" title="刷新互链" @click="refreshLinks">
            <Link2 class="w-3.5 h-3.5" />
          </button>
          <button class="btn-ghost !px-2" title="刷新列表" @click="loadPages()">
            <RefreshCw class="w-3.5 h-3.5" :class="{ 'animate-spin': listLoading }" />
          </button>
        </div>
        <div class="flex items-center gap-1">
          <button v-for="t in ['', 'SUMMARY', 'ENTITY', 'INDEX']" :key="t" class="pill cursor-pointer bg-transparent border-none"
                  :class="typeFilter === t ? 'pill-blue' : 'pill-slate'"
                  @click="typeFilter = t">{{ t === '' ? '全部' : TYPE_NAMES[t] }}</button>
          <div class="ml-auto flex items-center border border-slate-300 rounded-lg overflow-hidden shrink-0" title="切换视图">
            <button class="kb-view-btn" :class="{ active: viewMode === 'tree' }" title="树状视图" @click="viewMode = 'tree'"><ListTree class="w-3.5 h-3.5" /></button>
            <button class="kb-view-btn" :class="{ active: viewMode === 'list' }" title="列表视图" @click="viewMode = 'list'"><ListIcon class="w-3.5 h-3.5" /></button>
          </div>
        </div>
      </div>
      <div class="flex-1 overflow-y-auto p-2">
        <!-- 树状视图：文档摘要 → 概念分类 → 实体词条 -->
        <div v-if="viewMode === 'tree'">
          <div v-for="node in pageTree" :key="node.page.slug" class="mb-0.5">
            <div class="w-full flex items-center gap-1 px-2 py-1.5 rounded-lg cursor-pointer transition border border-transparent"
                 :class="current === node.page.pageId ? 'bg-[#e8f3ff] border-blue-100' : 'hover:bg-slate-50'"
                 @click="openPage(node.page.pageId)">
              <button v-if="node.total" class="shrink-0 bg-transparent border-none p-0.5 cursor-pointer text-slate-400 hover:text-slate-600 flex items-center"
                      :title="collapsed.has(node.page.slug) ? '展开' : '折叠'"
                      @click.stop="toggleCollapse(node.page.slug)">
                <ChevronDown v-if="!collapsed.has(node.page.slug)" class="w-3.5 h-3.5" />
                <ChevronRight v-else class="w-3.5 h-3.5" />
              </button>
              <span v-else class="w-[18px] shrink-0"></span>
              <span class="text-[12.5px] font-medium truncate flex-1"
                    :class="current === node.page.pageId ? 'text-[#1677ff]' : node.total ? 'font-bold text-slate-700' : 'text-slate-700'">{{ node.page.title }}</span>
              <span v-if="node.total" class="text-[10.5px] text-slate-400 shrink-0">{{ node.total }}</span>
              <span class="pill text-[10px] shrink-0" :class="node.page.pageType === 'INDEX' ? 'pill-amber' : 'pill-blue'">{{ TYPE_NAMES[node.page.pageType] || node.page.pageType }}</span>
            </div>
            <template v-if="node.total && !collapsed.has(node.page.slug)">
              <template v-for="group in node.groups" :key="node.page.slug + '#' + group.name">
                <!-- 概念分组行（有分类名才渲染；折叠 key 含分类名） -->
                <div v-if="group.name"
                     class="w-full flex items-center gap-1 pl-[22px] pr-2 py-1 rounded-lg cursor-pointer transition bg-transparent"
                     @click="toggleCollapse(node.page.slug + '##' + group.name)">
                  <button class="shrink-0 bg-transparent border-none p-0.5 cursor-pointer text-slate-400 hover:text-slate-600 flex items-center">
                    <ChevronRight v-if="collapsed.has(node.page.slug + '##' + group.name)" class="w-3 h-3" />
                    <ChevronDown v-else class="w-3 h-3" />
                  </button>
                  <span class="text-[12px] font-bold text-slate-700 truncate flex-1">{{ group.name }}</span>
                  <span class="text-[10.5px] text-slate-400 shrink-0">{{ group.items.length }}</span>
                </div>
                <!-- 词条行（有分类名时多缩进一级） -->
                <template v-if="!group.name || !collapsed.has(node.page.slug + '##' + group.name)">
                  <div v-for="c in group.items" :key="c.pageId"
                       class="w-full flex items-center gap-2 pr-2 py-1.5 rounded-lg cursor-pointer transition border border-transparent bg-transparent"
                       :class="[group.name ? 'pl-[46px]' : 'pl-[30px]', current === c.pageId ? 'bg-[#e8f3ff] border-blue-100' : 'hover:bg-slate-50']"
                       @click="openPage(c.pageId)">
                    <span class="text-[12px] truncate flex-1" :class="current === c.pageId ? 'text-[#1677ff] font-medium' : 'text-slate-600'">{{ c.title }}</span>
                    <span class="text-[10px] text-slate-300 shrink-0">反链 {{ c.backlinks }}</span>
                  </div>
                </template>
              </template>
            </template>
          </div>
          <p v-if="!pageTree.length && !listLoading" class="text-[12px] text-slate-400 text-center py-8">
            {{ wikiOn ? '暂无页面：上传文档后自动生成，或点 ▶ 全部重建' : 'Wiki 未开启' }}
          </p>
        </div>
        <!-- 列表视图 -->
        <template v-else>
          <button v-for="p in filteredPages" :key="p.pageId"
                  class="w-full text-left px-3 py-2 rounded-lg mb-0.5 border border-transparent bg-transparent cursor-pointer transition"
                  :class="current === p.pageId ? 'bg-[#e8f3ff] border-blue-100' : 'hover:bg-slate-50'"
                  @click="openPage(p.pageId)">
            <div class="flex items-center gap-2">
              <span class="text-[12.5px] font-medium truncate flex-1" :class="current === p.pageId ? 'text-[#1677ff]' : 'text-slate-700'">{{ p.title }}</span>
              <span class="pill text-[10px]" :class="p.pageType === 'ENTITY' ? 'pill-violet' : p.pageType === 'INDEX' ? 'pill-amber' : 'pill-blue'">{{ TYPE_NAMES[p.pageType] || p.pageType }}</span>
            </div>
            <div class="text-[10.5px] text-slate-400 mt-0.5">反链 {{ p.backlinks }} · {{ p.updatedAt || '' }}</div>
          </button>
          <p v-if="!filteredPages.length && !listLoading" class="text-[12px] text-slate-400 text-center py-8">
            {{ wikiOn ? '暂无页面：上传文档后自动生成，或点 ▶ 全部重建' : 'Wiki 未开启' }}
          </p>
        </template>
      </div>
    </div>

    <!-- 右：阅读视图 -->
    <div class="flex-1 min-w-0 flex flex-col">
      <template v-if="pageDetail">
        <div class="px-5 py-3 border-b border-slate-100 flex items-center gap-2.5">
          <div class="min-w-0">
            <div class="text-[15px] font-bold text-slate-800 truncate">{{ pageDetail.title }}</div>
            <div class="text-[11px] text-slate-400 mt-0.5">
              {{ TYPE_NAMES[pageDetail.pageType] || pageDetail.pageType }} · 版本 v{{ pageDetail.version }} · 更新于 {{ pageDetail.updatedAt }}
            </div>
          </div>
          <div class="ml-auto flex items-center gap-1.5 shrink-0">
            <button class="btn-ghost inline-flex items-center gap-1.5 text-[12.5px]" @click="openEdit"><Pencil class="w-3.5 h-3.5" /> 编辑</button>
            <button class="btn-ghost inline-flex items-center gap-1.5 text-[12.5px] !text-red-500" @click="deletePage"><Trash2 class="w-3.5 h-3.5" /> 删除</button>
          </div>
        </div>
        <div class="flex-1 overflow-y-auto p-6" @click="onContentClick">
          <div class="max-w-[760px] mx-auto wiki-body" v-html="renderWiki(pageDetail.content)"></div>
          <div class="max-w-[760px] mx-auto mt-8 pt-4 border-t border-slate-100 grid grid-cols-2 gap-6">
            <div>
              <div class="text-[12px] font-bold text-slate-500 mb-1.5">链入（{{ pageDetail.backlinks.length }}）</div>
              <div class="flex flex-wrap gap-1.5">
                <button v-for="b in pageDetail.backlinks" :key="b.slug" class="pill pill-blue border-none cursor-pointer bg-transparent"
                        @click="openBySlug(b.slug)">{{ b.title }}</button>
                <span v-if="!pageDetail.backlinks.length" class="text-[12px] text-slate-400">暂无</span>
              </div>
            </div>
            <div>
              <div class="text-[12px] font-bold text-slate-500 mb-1.5">链出（{{ pageDetail.outgoing.length }}）</div>
              <div class="flex flex-wrap gap-1.5">
                <button v-for="o in pageDetail.outgoing" :key="o.slug" class="pill pill-slate border-none cursor-pointer bg-transparent"
                        @click="openBySlug(o.slug)">{{ o.title }}</button>
                <span v-if="!pageDetail.outgoing.length" class="text-[12px] text-slate-400">暂无</span>
              </div>
            </div>
          </div>
          <div v-if="pageDetail.sourceRefs?.length" class="max-w-[760px] mx-auto mt-6">
            <div class="text-[12px] font-bold text-slate-500 mb-1.5">来源</div>
            <div class="space-y-1">
              <div v-for="(s, i) in pageDetail.sourceRefs" :key="i" class="text-[11.5px] text-slate-500 bg-slate-50 rounded px-2.5 py-1.5">
                {{ s.title || s.docId }}<span v-if="s.pageNo"> · 第 {{ s.pageNo }} 页</span> — {{ s.snippet }}
              </div>
            </div>
          </div>
        </div>
      </template>
      <div v-else class="flex-1 flex flex-col items-center justify-center text-slate-300 gap-3">
        <BookOpen class="w-12 h-12" />
        <p class="text-[13px] text-slate-400">选择左侧页面开始阅读</p>
      </div>
    </div>

    <!-- 编辑弹窗 -->
    <Teleport to="body">
      <div v-if="editModal" class="fixed inset-0 z-[4300] bg-black/45 flex items-center justify-center p-4" @click.self="editModal = false">
        <div class="bg-white rounded-xl w-[760px] max-w-[94vw] h-[84vh] flex flex-col overflow-hidden shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 font-bold text-[15px]">编辑页面</div>
          <div class="p-5 flex-1 overflow-y-auto space-y-3">
            <div><label class="form-label">标题</label>
              <input v-model="editForm.title" type="text" class="text-input w-full" maxlength="200"></div>
            <div><label class="form-label">别名（逗号分隔，用于互链匹配）</label>
              <input v-model="editForm.aliases" type="text" class="text-input w-full" placeholder="如：RTK, 接收机"></div>
            <div class="flex flex-col h-[calc(100%-140px)]">
              <label class="form-label">正文（Markdown，[[slug]] 为互链）</label>
              <textarea v-model="editForm.content" class="form-area text-input !h-auto w-full flex-1 font-mono text-[12.5px] leading-relaxed"></textarea>
            </div>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2">
            <button class="btn-ghost" @click="editModal = false">取消</button>
            <button class="btn-primary" :disabled="saving" @click="saveEdit">{{ saving ? '保存中…' : '保存' }}</button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.wiki-body :deep(.wt-h) { font-weight: 700; color: #1e293b; margin: 1.2em 0 0.5em; }
.wiki-body :deep(h3.wt-h) { font-size: 16px; }
.wiki-body :deep(h4.wt-h) { font-size: 14.5px; }
.wiki-body :deep(h5.wt-h) { font-size: 13.5px; }
.wiki-body :deep(.wt-p) { font-size: 13.5px; line-height: 1.85; color: #334155; margin: 0.5em 0; }
.wiki-body :deep(.wt-ul) { padding-left: 1.4em; margin: 0.5em 0; }
.wiki-body :deep(.wt-ul li) { font-size: 13.5px; line-height: 1.85; color: #334155; list-style: disc; }
.wiki-body :deep(ol.wt-ul li) { list-style: decimal; }
.wiki-body :deep(.wt-pre) {
  background: #0f172a; color: #e2e8f0; border-radius: 8px;
  padding: 12px 14px; margin: 0.7em 0; overflow-x: auto;
}
.wiki-body :deep(.wt-pre code) {
  font-family: ui-monospace, Consolas, "Courier New", monospace;
  font-size: 12.5px; line-height: 1.7; white-space: pre; color: inherit;
}
.wiki-body :deep(.wt-code) {
  font-family: ui-monospace, Consolas, "Courier New", monospace;
  font-size: 12.5px; background: #f1f5f9; color: #0f172a;
  border-radius: 4px; padding: 1px 5px; margin: 0 1px;
}
.wiki-body :deep(.wt-table) {
  border-collapse: collapse; width: 100%; margin: 0.7em 0; font-size: 12.5px;
}
.wiki-body :deep(.wt-table th),
.wiki-body :deep(.wt-table td) {
  border: 1px solid #e2e8f0; padding: 6px 10px; line-height: 1.7; color: #334155;
}
.wiki-body :deep(.wt-table th) { background: #f8fafc; font-weight: 600; color: #1e293b; }
.wiki-body :deep(.wt-table tr:nth-child(even) td) { background: #fcfcfd; }
.wiki-body :deep(.wt-quote) {
  border-left: 3px solid #c7d2fe; background: #f8fafc;
  margin: 0.7em 0; padding: 4px 12px; border-radius: 0 6px 6px 0;
}
.wiki-body :deep(.wt-hr) { border: none; border-top: 1px solid #e2e8f0; margin: 1.2em 0; }
.wiki-body :deep(.wt-ul .wt-ul) { margin: 0.1em 0; }
.wiki-body :deep(.wiki-link) { color: #2563eb; cursor: pointer; text-decoration: none; border-bottom: 1px dashed #93c5fd; }
.wiki-body :deep(.wiki-link:hover) { border-bottom-style: solid; }
</style>
