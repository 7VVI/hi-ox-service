<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import * as echarts from 'echarts'
import {
  Activity, ArrowRight, BookOpen, Bot, Database, FileText, Layers, MessagesSquare, PlusCircle,
  Sparkles, Stethoscope, Upload, Cpu,
} from 'lucide-vue-next'
import StatCard from '@/components/StatCard.vue'
import { api } from '@/api'
import { sqlKey } from '@/utils/format'
import { CHART_COLORS } from '@/utils/constants'
import { store, emitAction } from '@/store'
import type { KbLibraryRow } from '@/store'
import { showToast } from '@/hooks/useToast'

interface TrendDay {
  key: string
  d: string
  sessions: number
  active: number
}

interface DonutSlice {
  name: string
  v: number
  color: string
}

const statLibs = ref<string | number>('-')
const statLibsSub = ref('—')
const statKbDocs = ref<string | number>('-')
const statKbChunks = ref<string | number>('-')
const statConversations = ref<string | number>('-')
const pgOk = ref<boolean | null>(null)
const milvusOk = ref<boolean | null>(null)
const kbWarn = ref(false)
const modelWarn = ref(false)
const statusPg = ref('检测中…')
const statusMilvus = ref('检测中…')
const statusKb = ref('检测中…')
const statusModel = ref('检测中…')
const donutLegend = ref<DonutSlice[]>([])
const activity = ref<Array<{ id: string; title: string; user: string; time: string }>>([])
const hotFaq = ref<Array<{ q: string; line: string }>>([])

let trendChart: echarts.ECharts | null = null
let donutChart: echarts.ECharts | null = null

async function load(): Promise<void> {
  /* --- 知识库规模（best-effort，失败不影响其余指标） --- */
  let libs: KbLibraryRow[] = []
  try {
    const d = await api('/admin/api/kb/libraries')
    libs = (Array.isArray(d) ? d : (d.items || [])).map(sqlKey) as KbLibraryRow[]
    store.kbLibCache = libs
  } catch {
    /* 知识库接口不可用时其余指标照常展示 */
  }
  const docSum = libs.reduce((t, l) => t + (l.docCount ?? 0), 0)
  statLibs.value = libs.length
  statLibsSub.value = libs.length ? `覆盖 ${docSum} 篇文档` : '暂无知识库'

  try {
    const d = await api('/admin/api/overview')
    const ok = d.conversations >= 0
    statConversations.value = ok ? d.conversations : '—'
    pgOk.value = ok
    statusPg.value = ok ? 'MySQL · 已连接' : '未接入（文件模式）'
    const vt = (d.vectorType || 'milvus') === 'pgvector' ? 'PGVector' : 'Milvus'
    milvusOk.value = !!d.faqAvailable
    statusMilvus.value = d.faqAvailable
      ? `${vt} · 已连接（${d.faqCount} 条）`
      : `${vt} / 嵌入服务未配置`
    statKbDocs.value = d.kbDocuments
    statKbChunks.value = d.kbChunks
    kbWarn.value = !(d.kbChunks > 0)
    statusKb.value = `${d.kbDocuments} 文档 · ${d.kbChunks} 分块`
  } catch (e) {
    showToast(`概览加载失败：${(e as Error).message}`, 'error')
  }

  // 主模型状态：best-effort（失败不打断概览）
  try {
    const h = await api('/admin/models/health')
    const breakers: Array<{ state: string }> = h.breakers || []
    const open = breakers.filter(b => b.state === 'OPEN').length
    statusModel.value = h.primaryModel
      + (breakers.length ? `（熔断器 ${breakers.length} 个${open ? `，${open} 个打开` : '，全部闭合'}）` : '')
    modelWarn.value = open > 0 || !h.primaryModel
  } catch {
    statusModel.value = '状态未知'
    modelWarn.value = true
  }

  /* --- 知识库文档分布环形图（真实分布） --- */
  const donut: DonutSlice[] = libs.map((l, i) => ({
    name: l.name || l.libraryId, v: l.docCount ?? 0, color: CHART_COLORS[i % CHART_COLORS.length],
  }))
  donutLegend.value = donut
  renderDonut(donut)

  /* --- 近 14 天会话趋势（后端按日聚合：新增=当日创建，活跃=当日有互动去重） --- */
  try {
    const d = await api('/admin/api/overview/session-trend?days=14')
    const items: Array<{ day: string; sessions: number; activeSessions: number }> = Array.isArray(d) ? d : (d.items || [])
    const byDay = new Map(items.map(x => [String(x.day).slice(0, 10), x]))
    const days: TrendDay[] = []
    for (let i = 13; i >= 0; i--) {
      const t = new Date(Date.now() - i * 864e5)
      const key = `${t.getFullYear()}-${String(t.getMonth() + 1).padStart(2, '0')}-${String(t.getDate()).padStart(2, '0')}`
      const hit = byDay.get(key)
      days.push({ key, d: key.slice(5), sessions: hit?.sessions ?? 0, active: hit?.activeSessions ?? 0 })
    }
    renderTrend(days)
  } catch {
    /* 趋势接口不可用（旧版后端）时回退为「最近会话采样」折线 */
    await renderTrendLegacy()
  }

  /* --- 最近会话动态（真实列表前 8 条） --- */
  try {
    const d = await api('/admin/api/conversations?query=&page=1&size=8')
    activity.value = (d.items || []).map((c: any) => ({
      id: c.id,
      title: c.title || '（无标题）',
      user: c.userid || c.userId || '-',
      time: c.createdat || c.createdAt || '',
    }))
  } catch (ignore) {
    /* 动态加载失败不打断 */
  }

  /* --- 最新 FAQ（真实列表前 5 条） --- */
  try {
    const d = await api('/admin/api/faq?query=&limit=2')
    hotFaq.value = (d.items || []).slice(0, 2).map((f: any) => ({
      q: f.question, line: f.productline || f.productLine || '-',
    }))
  } catch (ignore) {
    /* FAQ 加载失败不打断 */
  }
}

function openConversation(c: { id: string; title: string; user: string }): void {
  store.convRequest = c
  emitAction('go', 'conversations')
}

/** 旧版后端回退：最近 200 条会话按创建日采样，只画单线。 */
async function renderTrendLegacy(): Promise<void> {
  try {
    const d = await api('/admin/api/conversations?query=&page=1&size=200')
    const items: Array<{ createdat?: string; createdAt?: string }> = d.items || []
    const days: TrendDay[] = []
    for (let i = 13; i >= 0; i--) {
      const t = new Date(Date.now() - i * 864e5)
      const key = `${t.getFullYear()}-${String(t.getMonth() + 1).padStart(2, '0')}-${String(t.getDate()).padStart(2, '0')}`
      days.push({ key, d: key.slice(5), sessions: 0, active: 0 })
    }
    const byKey = Object.fromEntries(days.map(x => [x.key, x]))
    for (const c of items) {
      const day = String(c.createdat || c.createdAt || '').slice(0, 10)
      if (byKey[day]) byKey[day].sessions++
    }
    renderTrend(days)
  } catch (ignore) {
    /* 趋势图失败不打断 */
  }
}

function renderTrend(days: TrendDay[]): void {
  const dom = document.getElementById('cvTrend')
  if (!dom) return
  trendChart = trendChart || echarts.init(dom)
  // notMerge：双线/单线（回退态）切换时不残留旧 legend 与系列
  trendChart.setOption({
    legend: {
      top: 0, right: 0, itemWidth: 16, itemGap: 14, icon: 'roundRect',
      textStyle: { color: '#64748b', fontSize: 11 },
    },
    tooltip: {
      trigger: 'axis',
      backgroundColor: 'rgba(15,23,42,.92)', borderWidth: 0, padding: [8, 12],
      textStyle: { color: '#e2e8f0', fontSize: 12 },
      formatter: (ps: any[]) => `<b>${ps[0].axisValue}</b>`
        + ps.map(p => `<br/>${p.marker}${p.seriesName}：<b style="color:#a5b4fc">${p.value}</b> 次`).join(''),
    },
    grid: { left: 40, right: 16, top: 32, bottom: 26 },
    xAxis: {
      type: 'category', boundaryGap: false, data: days.map(d => d.d),
      axisLine: { lineStyle: { color: '#e2e8f0' } }, axisTick: { show: false },
      axisLabel: { color: '#94a3b8', fontSize: 10 },
    },
    yAxis: {
      type: 'value', minInterval: 1,
      splitLine: { lineStyle: { color: '#eef2f7' } },
      axisLabel: { color: '#94a3b8', fontSize: 10 },
    },
    series: [
      {
        name: '新增会话', type: 'line', smooth: true, symbol: 'circle', symbolSize: 7,
        data: days.map(d => d.sessions),
        lineStyle: { color: '#4f46e5', width: 2.4 },
        itemStyle: { color: '#4f46e5', borderColor: '#fff', borderWidth: 2 },
        areaStyle: {
          color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
            { offset: 0, color: 'rgba(79,70,229,.28)' },
            { offset: 1, color: 'rgba(79,70,229,0)' },
          ]),
        },
      },
      {
        name: '活跃会话', type: 'line', smooth: true, symbol: 'circle', symbolSize: 6,
        data: days.map(d => d.active),
        lineStyle: { color: '#10b981', width: 2.2 },
        itemStyle: { color: '#10b981', borderColor: '#fff', borderWidth: 2 },
      },
    ],
  }, true)
}

function renderDonut(data: DonutSlice[]): void {
  const dom = document.getElementById('cvDonut')
  if (!dom) return
  donutChart = donutChart || echarts.init(dom)
  const total = data.reduce((t, d) => t + d.v, 0)
  donutChart.setOption({
    tooltip: {
      trigger: 'item', backgroundColor: 'rgba(15,23,42,.92)', borderWidth: 0, padding: [8, 12],
      textStyle: { color: '#e2e8f0', fontSize: 12 },
      formatter: (p: any) => `<b>${p.name}</b><br/>文档数：<b style="color:#a5b4fc">${p.value}</b> 篇（${p.percent}%）`,
    },
    series: [{
      type: 'pie', radius: ['58%', '82%'], center: ['50%', '46%'],
      data: data.map(d => ({ name: d.name, value: d.v, itemStyle: { color: d.color } })),
      label: { show: false }, itemStyle: { borderColor: '#fff', borderWidth: 2 },
      emphasis: { scaleSize: 6 },
    }],
    graphic: total ? [
      { type: 'text', left: 'center', top: '38%', style: { text: String(total), fontSize: 20, fontWeight: 'bold', fill: '#0f172a', textAlign: 'center' } },
      { type: 'text', left: 'center', top: '50%', style: { text: '文档总数', fontSize: 10, fill: '#94a3b8', textAlign: 'center' } },
    ] : [],
  })
}

function onResize(): void {
  trendChart?.resize()
  donutChart?.resize()
}

onMounted(() => {
  load()
  window.addEventListener('resize', onResize)
})
onUnmounted(() => window.removeEventListener('resize', onResize))
</script>

<template>
  <div class="flex-1 flex flex-col overflow-y-auto p-6">
    <div class="space-y-5">
      <!-- 指标卡 -->
      <div class="grid grid-cols-2 xl:grid-cols-4 gap-5">
        <StatCard label="知识库总数" :value="statLibs" :icon="BookOpen" bg="bg-indigo-50" fg="text-indigo-600"
                  :trend="statLibsSub.startsWith('覆盖') ? '持续运营中' : '—'" :trend-up="true" :sub="statLibsSub" />
        <StatCard label="文档总数" :value="statKbDocs" :icon="FileText" bg="bg-sky-50" fg="text-sky-600"
                  trend="MySQL" :trend-up="true" sub="文档元数据实时统计" />
        <StatCard label="切片总数" :value="statKbChunks" :icon="Layers" bg="bg-violet-50" fg="text-violet-600"
                  trend="Milvus" :trend-up="true" sub="向量检索 · 全文双路召回" />
        <StatCard label="会话总数" :value="statConversations" :icon="MessagesSquare" bg="bg-emerald-50" fg="text-emerald-600"
                  :trend="pgOk === true ? 'MySQL 已连接' : pgOk === false ? '不可用' : '检测中'" :trend-up="pgOk !== false" sub="对话持久化 · MySQL" />
      </div>

      <!-- 图表行 -->
      <div class="grid grid-cols-1 xl:grid-cols-3 gap-5">
        <section class="xl:col-span-2 card-r p-5">
          <div class="flex items-center justify-between mb-1">
            <div>
              <h3 class="text-[14px] font-bold text-slate-800">近 14 天会话趋势</h3>
              <p class="text-[11px] text-slate-400 mt-1">新增按会话创建日；活跃=当日有互动的去重会话（Redis 统计 · 定时落库）</p>
            </div>
            <span class="pill pill-blue inline-flex items-center gap-1"><Activity class="w-3 h-3" />实时</span>
          </div>
          <div id="cvTrend" class="w-full" style="height:230px"></div>
        </section>

        <section class="card-r p-5">
          <h3 class="text-[14px] font-bold text-slate-800">知识库文档分布</h3>
          <p class="text-[11px] text-slate-400 mt-1 mb-2">各知识库收录文档数量</p>
          <div id="cvDonut" class="w-full" style="height:190px"></div>
        </section>
      </div>

      <!-- 最近动态 + 右列 -->
      <div class="grid grid-cols-1 xl:grid-cols-3 gap-5">
        <section class="xl:col-span-2 card-r p-5">
          <div class="flex items-center justify-between mb-4">
            <h3 class="text-[14px] font-bold text-slate-800">最近会话动态</h3>
            <button
              class="inline-flex items-center gap-1 text-[12px] text-slate-400 hover:text-indigo-600"
              @click="emitAction('go', 'conversations')"
            >
              查看全部 <ArrowRight class="w-3 h-3" />
            </button>
          </div>
          <div class="space-y-0">
            <div
              v-for="(c, i) in activity" :key="c.id"
              class="flex items-center gap-3 py-2 border-b border-slate-50"
              :class="i === activity.length - 1 ? 'border-b-0' : ''"
            >
              <div class="w-8 h-8 rounded-lg bg-indigo-50 text-indigo-500 flex items-center justify-center shrink-0">
                <MessagesSquare class="w-3.5 h-3.5" />
              </div>
              <div class="flex-1 min-w-0">
                <p
                  class="text-[13px] text-slate-700 truncate cursor-pointer hover:text-indigo-600"
                  @click="openConversation(c)"
                >{{ c.title }}</p>
                <p class="text-[11px] text-slate-400 mt-0.5 truncate">{{ c.user }} · {{ c.time }}</p>
              </div>
              <ArrowRight
                class="w-3.5 h-3.5 text-slate-300 shrink-0 cursor-pointer hover:text-indigo-600"
                @click="openConversation(c)"
              />
            </div>
            <p v-if="!activity.length" class="text-[13px] text-slate-400 py-6 text-center">暂无会话</p>
          </div>
        </section>

        <div class="space-y-5">
          <section class="relative rounded-2xl overflow-hidden p-5 text-white" style="background:linear-gradient(135deg,#4f46e5,#2563eb 60%,#0ea5e9)">
            <div class="flex items-center gap-4">
              <div class="w-12 h-12 rounded-2xl bg-white/15 flex items-center justify-center shrink-0"><Bot class="w-7 h-7" /></div>
              <div>
                <h3 class="text-[15px] font-bold">小达助手</h3>
                <p class="text-[11.5px] text-white/75 mt-1 leading-relaxed">帮你巡检知识库与模型、<br />维护 FAQ 与知识文档</p>
              </div>
            </div>
            <div class="mt-4 grid grid-cols-2 gap-2">
              <button
                class="h-9 rounded-xl bg-white/15 hover:bg-white/25 text-[12px] font-medium transition inline-flex items-center justify-center gap-1.5"
                @click="store.pendingAction = 'kb:upload'; emitAction('go', 'kb')"
              ><Upload class="w-3.5 h-3.5" />上传文档</button>
              <button
                class="h-9 rounded-xl bg-white/15 hover:bg-white/25 text-[12px] font-medium transition inline-flex items-center justify-center gap-1.5"
                @click="store.pendingAction = 'faq:new'; emitAction('go', 'faq')"
              ><PlusCircle class="w-3.5 h-3.5" />新建 FAQ</button>
              <button
                class="h-9 rounded-xl bg-white/15 hover:bg-white/25 text-[12px] font-medium transition inline-flex items-center justify-center gap-1.5"
                @click="store.pendingAction = 'model:new'; emitAction('go', 'models')"
              ><Cpu class="w-3.5 h-3.5" />接入模型</button>
              <button
                class="h-9 rounded-xl bg-white/15 hover:bg-white/25 text-[12px] font-medium transition inline-flex items-center justify-center gap-1.5"
                @click="load()"
              ><Stethoscope class="w-3.5 h-3.5" />一键巡检</button>
            </div>
          </section>

          <section class="card-r p-5">
            <div class="flex items-center justify-between mb-3">
              <h3 class="text-[14px] font-bold text-slate-800">最新 FAQ</h3>
              <button class="inline-flex items-center gap-1 text-[12px] text-slate-400 hover:text-indigo-600" @click="emitAction('go', 'faq')">
                全部 <ArrowRight class="w-3 h-3" />
              </button>
            </div>
            <div class="space-y-3">
              <div v-for="(f, i) in hotFaq" :key="i" class="flex items-center gap-3">
                <span
                  class="w-5 h-5 rounded-md text-[11px] font-bold flex items-center justify-center shrink-0"
                  :class="i === 0 ? 'bg-amber-100 text-amber-600' : 'bg-slate-100 text-slate-500'"
                >{{ i + 1 }}</span>
                <span class="text-[13px] text-slate-600 flex-1 truncate" :title="f.q">{{ f.q }}</span>
                <span class="pill pill-slate">{{ f.line }}</span>
              </div>
              <p v-if="!hotFaq.length" class="text-[12px] text-slate-400">暂无 FAQ</p>
            </div>
          </section>

          <section class="stat-card">
            <div class="font-bold text-[14px] mb-3">系统状态</div>
            <div class="grid grid-cols-1 gap-y-2.5">
              <div class="flex items-center gap-2.5 text-[13px]">
                <span class="w-2 h-2 rounded-full" :class="pgOk === true ? 'bg-[#52c41a]' : pgOk === false ? 'bg-[#ff4d4f]' : 'bg-[#d9d9d9]'"></span>
                <span class="text-[#595959] w-[88px] flex-shrink-0">对话存储</span>
                <span class="text-[#8c8c8c] text-xs">{{ statusPg }}</span>
              </div>
              <div class="flex items-center gap-2.5 text-[13px]">
                <span class="w-2 h-2 rounded-full" :class="milvusOk === true ? 'bg-[#52c41a]' : milvusOk === false ? 'bg-[#ff4d4f]' : 'bg-[#d9d9d9]'"></span>
                <span class="text-[#595959] w-[88px] flex-shrink-0">FAQ 检索</span>
                <span class="text-[#8c8c8c] text-xs">{{ statusMilvus }}</span>
              </div>
              <div class="flex items-center gap-2.5 text-[13px]">
                <span class="w-2 h-2 rounded-full" :class="kbWarn ? 'bg-[#faad14]' : 'bg-[#52c41a]'"></span>
                <span class="text-[#595959] w-[88px] flex-shrink-0">知识库</span>
                <span class="text-[#8c8c8c] text-xs">{{ statusKb }}</span>
              </div>
              <div class="flex items-center gap-2.5 text-[13px]">
                <span class="w-2 h-2 rounded-full" :class="modelWarn ? 'bg-[#faad14]' : 'bg-[#52c41a]'"></span>
                <span class="text-[#595959] w-[88px] flex-shrink-0">主模型</span>
                <span class="text-[#8c8c8c] text-xs">{{ statusModel }}</span>
              </div>
            </div>
          </section>
        </div>
      </div>
    </div>
  </div>
</template>
