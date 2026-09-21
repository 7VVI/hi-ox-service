<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'
import { RefreshCw, Sparkles, Save, Play, Info, Database, Settings2, X } from 'lucide-vue-next'
import { api } from '@/api'
import { showToast } from '@/hooks/useToast'
import type { KbDoc } from '@/types/admin'
import type { KbLibraryRow } from '@/store'

const props = defineProps<{ lib: KbLibraryRow; docs: KbDoc[] }>()

/* ===================== 本体信息与开关 ===================== */
interface EntityTypeDef { name: string; description: string; propsText: string }
interface RelationTypeDef { name: string; description: string; source: string; target: string }

const info = ref({
  graphEnabled: 0, wikiEnabled: 0, neo4jAvailable: false, isDefault: true,
  autoDetect: true, presets: [] as Array<{ id: string; name: string; description: string; ontology: any }>,
})
const entityTypes = ref<EntityTypeDef[]>([])
const relationTypes = ref<RelationTypeDef[]>([])
const ontologyLoading = ref(false)
const ontologySaving = ref(false)
const suggesting = ref(false)
/** 本体编辑弹窗：低频配置操作收进弹窗，图谱画布常态占满面板 */
const ontologyModal = ref(false)

async function loadOntology(): Promise<void> {
  ontologyLoading.value = true
  try {
    const d = await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/ontology')
    info.value = {
      graphEnabled: d.graphEnabled ? 1 : 0,
      wikiEnabled: d.wikiEnabled ? 1 : 0,
      neo4jAvailable: !!d.neo4jAvailable,
      isDefault: !!d.isDefault,
      autoDetect: !!d.autoDetect,
      presets: d.presets || [],
    }
    applyOntology(d.ontology || {})
  } catch (e) { showToast(`本体加载失败：${(e as Error).message}`, 'error') }
  finally { ontologyLoading.value = false }
}

/** 套用内置模板到编辑器（需点保存本体才落库） */
function applyPreset(p: { id: string; name: string; ontology: any }): void {
  applyOntology(p.ontology || {})
  showToast(`已套用「${p.name}」模板，点「保存本体」生效`, 'success')
}

function applyOntology(o: any): void {
  entityTypes.value = (o.entityTypes || []).map((t: any) => ({
    name: t.name || '', description: t.description || '',
    propsText: (t.properties || []).map((p: any) => p.name).filter(Boolean).join(' | '),
  }))
  relationTypes.value = (o.relationTypes || []).map((t: any) => ({
    name: t.name || '', description: t.description || '', source: t.source || '', target: t.target || '',
  }))
}

function buildOntologyJson(): string {
  return JSON.stringify({
    entityTypes: entityTypes.value
      .filter(t => t.name.trim())
      .map(t => ({
        name: t.name.trim(), description: t.description.trim(),
        properties: t.propsText.split(/[|｜,，]/).map(s => s.trim()).filter(Boolean)
          .map(n => ({ name: n, description: '' })),
      })),
    relationTypes: relationTypes.value
      .filter(t => t.name.trim())
      .map(t => ({
        name: t.name.trim(), description: t.description.trim(),
        source: t.source.trim(), target: t.target.trim(),
      })),
  })
}

async function saveOntology(): Promise<void> {
  ontologySaving.value = true
  try {
    const d = await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/ontology', {
      method: 'PUT', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ontology: buildOntologyJson() }),
    })
    applyOntology(d.ontology || {})
    ontologyModal.value = false
    showToast('本体已保存，重建后按新本体抽取', 'success')
  } catch (e) { showToast(`保存失败：${(e as Error).message}`, 'error') }
  finally { ontologySaving.value = false }
}

/** AI 本体建议：用草案直接覆盖编辑区（可再手工调整） */
async function suggestOntology(): Promise<void> {
  suggesting.value = true
  try {
    const d = await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/ontology/suggest', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}',
    })
    let draft = d.draft || ''
    try {
      const s = draft.indexOf('{'), e = draft.lastIndexOf('}')
      if (s >= 0 && e > s) draft = draft.slice(s, e + 1)
      applyOntology(JSON.parse(draft))
      showToast('已生成建议草案，确认后请保存', 'success')
    } catch { showToast('建议草案解析失败，请重试', 'error') }
  } catch (e) { showToast(`AI 建议失败：${(e as Error).message}`, 'error') }
  finally { suggesting.value = false }
}

function addEntityType(): void {
  entityTypes.value.push({ name: '', description: '', propsText: '' })
}
function addRelationType(): void {
  relationTypes.value.push({ name: '', description: '', source: '', target: '' })
}

/* ===================== 图谱 / Wiki 开关（走库保存接口） ===================== */
const toggling = ref(false)

async function toggleGraph(on: boolean): Promise<void> {
  await saveLibFlags({ graphEnabled: on ? 1 : 0 })
  info.value.graphEnabled = on ? 1 : 0
  if (on) {
    showToast('图谱已开启：库内文档将进入抽取队列', 'success')
    // 画布由隐藏转可见：等 DOM 显示后重算 echarts 尺寸
    await nextTick()
    chart?.resize()
    void loadGraph()
  }
}

async function toggleWiki(on: boolean): Promise<void> {
  await saveLibFlags({ wikiEnabled: on ? 1 : 0 })
  info.value.wikiEnabled = on ? 1 : 0
}

async function saveLibFlags(flags: Record<string, number>): Promise<void> {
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
        enabled: props.lib.enabled === 0 ? 0 : 1, ...flags,
      }),
    })
  } catch (e) {
    showToast(`操作失败：${(e as Error).message}`, 'error')
    throw e
  } finally { toggling.value = false }
}

/* ===================== 文档抽取状态 ===================== */
const rebuilding = ref('')

function statusMeta(s?: string): Array<any> {
  // 库级图谱开关关闭时，PENDING 任务不会被 Worker 消费：明确提示而非误导性的"排队中"
  if (info.value.graphEnabled !== 1) return ['图谱未开启', 'pill-slate']
  const v = (s || '').toUpperCase()
  if (!v) return ['未入队', 'pill-slate']
  if (v === 'READY') return ['已完成', 'pill-green']
  if (v === 'PROCESSING') return ['抽取中', 'pill-blue']
  if (v === 'PENDING') return ['排队中', 'pill-amber']
  return ['失败', 'pill-red']
}

async function rebuild(docId?: string): Promise<void> {
  rebuilding.value = docId || 'all'
  const wasOff = info.value.graphEnabled !== 1
  try {
    await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/graph/rebuild', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(docId ? { docId } : {}),
    })
    if (wasOff) {
      // 后端重建会顺带开启库图谱开关：同步前端状态与父组件列表，避免显示不一致
      info.value.graphEnabled = 1
      props.lib.graphEnabled = 1
      showToast('已自动开启图谱并加入抽取队列', 'success')
    } else {
      showToast('已加入抽取队列，完成后自动刷新', 'success')
    }
    scheduleGraphRefresh()
  } catch (e) { showToast(`重建失败：${(e as Error).message}`, 'error') }
  finally { rebuilding.value = '' }
}

/* ===================== 图谱可视化（echarts 力导向） ===================== */
const canvasEl = ref<HTMLDivElement | null>(null)
const stats = ref<{ nodes: number; relations: number; byType: Array<{ type: string; count: number }> } | null>(null)
const graphLoading = ref(false)
const detail = ref<any>(null)
const detailLoading = ref(false)
let chart: echarts.ECharts | null = null
let pollTimer: ReturnType<typeof setTimeout> | null = null

const TYPE_COLORS = ['#5470c6', '#91cc75', '#fac858', '#ee6666', '#73c0de', '#3ba272', '#fc8452', '#9a60b4', '#ea7ccc', '#5d7092']

function colorOf(type: string): string {
  const i = Math.abs(hash(type || '其他')) % TYPE_COLORS.length
  return TYPE_COLORS[i]
}

function hash(s: string): number {
  let h = 0
  for (let i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0
  return h
}

async function loadGraph(): Promise<void> {
  if (!info.value.neo4jAvailable) return
  graphLoading.value = true
  try {
    const [st, full] = await Promise.all([
      api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/graph/stats'),
      api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId) + '/graph/full?limit=300'),
    ])
    stats.value = st
    renderGraph(full)
  } catch (e) {
    showToast(`图谱加载失败：${(e as Error).message}`, 'error')
  } finally { graphLoading.value = false }
}

function renderGraph(full: any): void {
  if (!canvasEl.value) return
  if (!chart) chart = echarts.init(canvasEl.value)
  // 节点 id 必须用 name：links 的 source/target 按名称关联（库内实体名唯一，Neo4j MERGE 键即 name）；
  // 若 id 用 elementId，links 会被按 id 匹配而全部失配（表现为节点散落无边）
  const nodes = (full.nodes || []).map((n: any) => ({
    id: n.name,
    elementId: n.elementId,
    name: n.name,
    symbolSize: Math.min(60, 16 + Math.sqrt(n.degree || 0) * 7),
    itemStyle: { color: colorOf(n.type) },
    label: { show: n.degree > 2 || (full.nodes || []).length <= 80 },
    rawType: n.type,
  }))
  const links = (full.edges || []).map((e: any) => ({
    source: e.sourceName, target: e.targetName,
    lineStyle: { width: 1.2, color: 'source', opacity: 0.45 },
  }))
  chart.setOption({
    tooltip: { formatter: (p: any) => p.dataType === 'node'
      ? `<b>${p.name}</b><br/>类型：${p.data.rawType || '未分类'}`
      : `${p.data.source} —${p.data.type || '关联'}→ ${p.data.target}` },
    series: [{
      type: 'graph', layout: 'force', roam: true, draggable: true,
      data: nodes, links,
      edgeSymbol: ['none', 'arrow'],
      edgeSymbolSize: 7,
      force: { repulsion: 220, edgeLength: [40, 120], gravity: 0.08 },
      label: { position: 'right', fontSize: 11, color: '#475569' },
      emphasis: { focus: 'adjacency', lineStyle: { width: 3 } },
      scaleLimit: { min: 0.4, max: 4 },
    }],
  }, true)
}

async function onNodeClick(params: any): Promise<void> {
  if (params.dataType !== 'node') return
  const eid: string = params.data.elementId
  detailLoading.value = true
  detail.value = null
  try {
    detail.value = await api('/admin/api/kb/libraries/' + encodeURIComponent(props.lib.libraryId)
      + '/graph/entity/' + encodeURIComponent(eid))
  } catch (e) { showToast(`实体详情失败：${(e as Error).message}`, 'error') }
  finally { detailLoading.value = false }
}

/** 有排队/抽取中的文档时轻量轮询刷新画布与统计 */
function scheduleGraphRefresh(): void {
  if (pollTimer) { clearTimeout(pollTimer); pollTimer = null }
  const busy = props.docs.some(d => ['PENDING', 'PROCESSING'].includes((d.graphStatus || '').toUpperCase()))
  if (busy) pollTimer = setTimeout(() => { loadGraph(); scheduleGraphRefresh() }, 6000)
}

onMounted(async () => {
  await loadOntology()
  await loadGraph()
  scheduleGraphRefresh()
  chart?.on('click', (params: any) => { void onNodeClick(params) })
  window.addEventListener('resize', onResize)
})

function onResize(): void {
  chart?.resize()
}

watch(() => props.docs, scheduleGraphRefresh)
watch(() => props.lib.libraryId, () => {
  detail.value = null
  loadOntology().then(loadGraph)
})

onBeforeUnmount(() => {
  if (pollTimer) clearTimeout(pollTimer)
  window.removeEventListener('resize', onResize)
  chart?.dispose()
  chart = null
})

const graphDisabled = computed(() => !info.value.graphEnabled)
</script>

<template>
  <div class="flex-1 overflow-y-auto p-5 space-y-4">
    <!-- 顶部：开关 + Neo4j 健康 + 统计 -->
    <div class="rounded-xl border border-slate-200/70 p-4 flex flex-wrap items-center gap-x-6 gap-y-3">
      <div class="flex items-center gap-3">
        <Database class="w-4 h-4 text-indigo-500" />
        <div>
          <div class="text-[13px] font-bold text-slate-700">知识图谱</div>
          <div class="text-[11px] text-slate-400 mt-0.5">开启后文档摄取完成自动抽取实体关系（LLM）</div>
        </div>
      </div>
      <label class="sw" title="知识图谱开关">
        <input type="checkbox" :checked="info.graphEnabled === 1" :disabled="toggling"
               @change="toggleGraph(($event.target as HTMLInputElement).checked)"><i></i>
      </label>
      <span class="pill" :class="info.neo4jAvailable ? 'pill-green' : 'pill-slate'">
        {{ info.neo4jAvailable ? 'Neo4j 已连接' : 'Neo4j 未连接' }}
      </span>
      <button class="btn-ghost inline-flex items-center gap-1.5 text-[12.5px]" @click="ontologyModal = true">
        <Settings2 class="w-3.5 h-3.5" /> 本体配置
        <span class="pill" :class="info.autoDetect ? 'pill-blue' : 'pill-green'"
              :title="info.autoDetect ? '未配置本体时，每个文档按内容自动识别最合适的模板' : '抽取时模型只能使用清单内的实体/关系类型'">
          {{ info.autoDetect ? '按内容自动识别' : `已配置 ${entityTypes.length} 实体 / ${relationTypes.length} 关系` }}
        </span>
      </button>
      <div v-if="stats" class="flex items-center gap-4 ml-auto">
        <div class="text-center"><div class="text-[16px] font-bold text-slate-700">{{ stats.nodes }}</div><div class="text-[10.5px] text-slate-400">实体</div></div>
        <div class="text-center"><div class="text-[16px] font-bold text-slate-700">{{ stats.relations }}</div><div class="text-[10.5px] text-slate-400">关系</div></div>
      </div>
    </div>
    <p v-if="!info.neo4jAvailable" class="flex items-center gap-1.5 text-[12px] text-amber-600">
      <Info class="w-3.5 h-3.5" /> 未连接 Neo4j：请在部署 Neo4j 后于 application.yml 开启 hiox.graph.enabled 并重启服务。
    </p>

    <!-- 图谱画布 + 实体详情（占满面板主体） -->
    <div class="rounded-xl border border-slate-200/70 overflow-hidden flex flex-col" style="height: calc(100vh - 260px); min-height: 560px;">
      <div class="px-4 py-3 flex items-center gap-2 border-b border-slate-100 shrink-0">
        <span class="text-[13px] font-bold text-slate-700">图谱预览</span>
        <span class="text-[11px] text-slate-400">按度数取前 300 实体 · 点击节点查看详情 · 滚轮缩放 / 拖拽平移</span>
        <button class="ml-auto btn-ghost inline-flex items-center gap-1.5 text-[12.5px]" :disabled="graphLoading || graphDisabled" @click="loadGraph">
          <RefreshCw class="w-3.5 h-3.5" :class="{ 'animate-spin': graphLoading }" /> 刷新
        </button>
      </div>
      <div class="flex flex-1 min-h-0">
        <div class="flex-1 min-w-0">
          <div v-show="!graphDisabled" ref="canvasEl" class="w-full h-full" style="min-height: 520px;"></div>
          <div v-if="graphDisabled" class="h-full flex flex-col items-center justify-center text-slate-400 gap-2" style="min-height: 520px;">
            <Database class="w-10 h-10 text-slate-200" />
            <p class="text-[13px]">开启图谱开关并连接 Neo4j 后查看</p>
          </div>
        </div>
        <div class="w-[300px] shrink-0 border-l border-slate-100 overflow-y-auto">
          <div v-if="detailLoading" class="p-4 text-[12.5px] text-slate-400">加载中…</div>
          <div v-else-if="detail" class="p-4 space-y-3">
            <div>
              <div class="flex items-center gap-2">
                <span class="w-2.5 h-2.5 rounded-full shrink-0" :style="{ background: colorOf(detail.type) }"></span>
                <span class="text-[15px] font-bold text-slate-800 break-all">{{ detail.name }}</span>
              </div>
              <span class="pill pill-blue mt-1.5 inline-block">{{ detail.type || '未分类' }}</span>
            </div>
            <p v-if="detail.description" class="text-[12.5px] text-slate-600 leading-relaxed">{{ detail.description }}</p>
            <div>
              <div class="text-[12px] font-bold text-slate-500 mb-1">关系（{{ detail.relations.length }}）</div>
              <div class="space-y-1">
                <div v-for="(r, i) in detail.relations" :key="i" class="text-[12px] text-slate-600 bg-slate-50 rounded px-2 py-1">
                  <b>{{ r.sourceName }}</b> <span class="text-indigo-500">—{{ r.type }}→</span> <b>{{ r.targetName }}</b>
                </div>
                <p v-if="!detail.relations.length" class="text-[12px] text-slate-400">暂无关系</p>
              </div>
            </div>
            <div>
              <div class="text-[12px] font-bold text-slate-500 mb-1">来源切片（{{ detail.sources.length }}）</div>
              <div class="space-y-1.5">
                <div v-for="(s, i) in detail.sources" :key="i" class="text-[11.5px] text-slate-500 bg-slate-50 rounded px-2 py-1.5 leading-relaxed">
                  <span v-if="s.pageNo" class="text-slate-400">第 {{ s.pageNo }} 页 · </span>{{ s.content }}
                </div>
                <p v-if="!detail.sources.length" class="text-[12px] text-slate-400">暂无可展示的来源</p>
              </div>
            </div>
          </div>
          <div v-else class="p-4 text-[12.5px] text-slate-400 text-center pt-16">点击图中节点查看实体详情</div>
        </div>
      </div>
    </div>

    <!-- 文档抽取状态 -->
    <div class="rounded-xl border border-slate-200/70 overflow-hidden">
      <div class="px-4 py-3 flex items-center gap-2 border-b border-slate-100">
        <span class="text-[13px] font-bold text-slate-700">文档抽取状态</span>
        <button class="ml-auto btn-ghost inline-flex items-center gap-1.5 text-[12.5px]"
                :disabled="rebuilding === 'all' || !info.neo4jAvailable" @click="rebuild()">
          <RefreshCw class="w-3.5 h-3.5" :class="{ 'animate-spin': rebuilding === 'all' }" /> 全部重建
        </button>
      </div>
      <table class="w-full text-[12.5px]">
        <thead><tr class="text-left text-slate-400 border-b border-slate-100">
          <th class="px-4 py-2 font-normal">文档</th><th class="px-4 py-2 font-normal">图谱状态</th><th class="px-4 py-2 font-normal w-[90px]">操作</th>
        </tr></thead>
        <tbody>
          <tr v-for="d in docs" :key="d.docId" class="border-b border-slate-50 last:border-0">
            <td class="px-4 py-2 text-slate-700 truncate max-w-[380px]">{{ d.title || d.fileName || d.docId }}</td>
            <td class="px-4 py-2">
              <span class="pill" :class="statusMeta(d.graphStatus)[1]" :title="d.graphError || ''">{{ statusMeta(d.graphStatus)[0] }}</span>
            </td>
            <td class="px-4 py-2">
              <button class="text-indigo-500 hover:underline bg-transparent border-none cursor-pointer text-[12px] disabled:text-slate-300"
                      :disabled="rebuilding === d.docId" @click="rebuild(d.docId)">重建</button>
            </td>
          </tr>
          <tr v-if="!docs.length"><td colspan="3" class="px-4 py-6 text-center text-slate-400">库内暂无文档</td></tr>
        </tbody>
      </table>
    </div>

    <!-- 本体配置弹窗 -->
    <Teleport to="body">
      <div v-if="ontologyModal" class="fixed inset-0 z-[4200] bg-black/45 flex items-center justify-center p-4" @click.self="ontologyModal = false">
        <div class="bg-white rounded-xl w-[780px] max-w-[94vw] max-h-[88vh] flex flex-col shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 flex items-center shrink-0">
            <div class="font-bold text-[15px]">本体配置（Ontology）</div>
            <span v-if="info.autoDetect" class="pill pill-blue ml-2" title="未配置本体时，每个文档按内容自动识别最合适的模板">未配置 · 按内容自动识别</span>
            <button class="toolbar-icon-btn ml-auto" @click="ontologyModal = false"><X class="w-4 h-4" /></button>
          </div>
          <div class="p-5 space-y-4 overflow-y-auto">
            <!-- 内置模板：一键套用到编辑器（保存后生效） -->
            <div v-if="info.presets.length">
              <div class="flex items-center gap-2 mb-1.5">
                <span class="text-[12.5px] font-bold text-slate-500">本体模板</span>
                <span class="text-[11px] text-slate-400">未配置时按文档内容自动识别套用；也可手动选定后保存</span>
              </div>
              <div class="flex flex-wrap gap-1.5">
                <button v-for="p in info.presets" :key="p.id" class="pill pill-slate hover:pill-blue border border-slate-200 cursor-pointer bg-white"
                        :title="p.description" @click="applyPreset(p)">{{ p.name }}</button>
              </div>
            </div>
            <div>
              <div class="flex items-center gap-2 mb-2">
                <span class="text-[12.5px] font-bold text-slate-500">实体类型</span>
                <button class="text-[11.5px] text-indigo-500 hover:underline bg-transparent border-none cursor-pointer" @click="addEntityType">+ 添加</button>
              </div>
              <div class="space-y-1.5">
                <div v-for="(t, i) in entityTypes" :key="i" class="grid grid-cols-[140px_1fr_220px_32px] gap-2">
                  <input v-model="t.name" class="text-input text-[12.5px]" placeholder="类型名（如 产品）">
                  <input v-model="t.description" class="text-input text-[12.5px]" placeholder="类型描述（帮助模型理解）">
                  <input v-model="t.propsText" class="text-input text-[12.5px]" placeholder="属性，用 | 分隔">
                  <button class="text-slate-300 hover:text-red-500 bg-transparent border-none cursor-pointer text-[13px]" title="删除" @click="entityTypes.splice(i, 1)">✕</button>
                </div>
                <p v-if="!entityTypes.length" class="text-[12px] text-slate-400">暂无实体类型（空 = 自由抽取）</p>
              </div>
            </div>
            <div>
              <div class="flex items-center gap-2 mb-2">
                <span class="text-[12.5px] font-bold text-slate-500">关系类型</span>
                <button class="text-[11.5px] text-indigo-500 hover:underline bg-transparent border-none cursor-pointer" @click="addRelationType">+ 添加</button>
              </div>
              <div class="space-y-1.5">
                <div v-for="(t, i) in relationTypes" :key="i" class="grid grid-cols-[130px_1fr_140px_140px_32px] gap-2">
                  <input v-model="t.name" class="text-input text-[12.5px]" placeholder="关系名（如 包含）">
                  <input v-model="t.description" class="text-input text-[12.5px]" placeholder="关系描述">
                  <select v-model="t.source" class="text-input text-[12.5px]">
                    <option value="">源头不限</option>
                    <option v-for="et in entityTypes.filter(x => x.name.trim())" :key="et.name" :value="et.name">{{ et.name }}</option>
                  </select>
                  <select v-model="t.target" class="text-input text-[12.5px]">
                    <option value="">目标不限</option>
                    <option v-for="et in entityTypes.filter(x => x.name.trim())" :key="et.name" :value="et.name">{{ et.name }}</option>
                  </select>
                  <button class="text-slate-300 hover:text-red-500 bg-transparent border-none cursor-pointer text-[13px]" title="删除" @click="relationTypes.splice(i, 1)">✕</button>
                </div>
                <p v-if="!relationTypes.length" class="text-[12px] text-slate-400">暂无关系类型（空 = 自由抽取）</p>
              </div>
            </div>
            <p class="text-[11.5px] text-slate-400">抽取时模型只能使用清单内的实体/关系类型；关系两端类型不符时按声明类型自动补建端点。</p>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2 shrink-0">
            <button class="btn-ghost inline-flex items-center gap-1.5 text-[12.5px]" :disabled="suggesting" @click="suggestOntology">
              <Sparkles class="w-3.5 h-3.5" :class="{ 'animate-spin': suggesting }" /> AI 建议
            </button>
            <button class="btn-primary inline-flex items-center gap-1.5 text-[12.5px]" :disabled="ontologySaving" @click="saveOntology">
              <Save class="w-3.5 h-3.5" /> {{ ontologySaving ? '保存中…' : '保存本体' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
