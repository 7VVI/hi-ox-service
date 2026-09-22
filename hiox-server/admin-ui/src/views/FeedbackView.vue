<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import * as echarts from 'echarts'
import { RotateCcw, Search as SearchIcon, ChevronLeft, ChevronRight, ThumbsDown, ThumbsUp, BarChart3, BadgeCheck } from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import DateRangePicker from '@/components/DateRangePicker.vue'
import PageSizeSelect from '@/components/PageSizeSelect.vue'
import { api } from '@/api'
import { showToast } from '@/hooks/useToast'
import type { FeedbackRow, FeedbackStats } from '@/types'

const PAGE_SIZES = [10, 20, 30, 40, 50]
const pageSize = ref(20)
const page = ref(1)
const hasMore = ref(false)
const search = ref('')
/** 评价过滤：''=全部 / good / bad */
const rating = ref('')
const startDate = ref('')
const endDate = ref('')
const rows = ref<FeedbackRow[]>([])
const total = ref<string | number>('-')
const loading = ref(false)

/** 指标卡（unavailable 时降级为 —） */
const statTotal = ref<string | number>('-')
const statGood = ref<string | number>('-')
const statBad = ref<string | number>('-')
const statRate = ref<string | number>('-')
const statTrend = ref('')

let trendChart: echarts.ECharts | null = null

async function load(p = 1): Promise<void> {
  p = Math.max(1, Number(p) || 1)
  loading.value = true
  try {
    const d = await api(`/admin/api/feedback?query=${encodeURIComponent(search.value.trim())}&rating=${encodeURIComponent(rating.value)}&startDate=${encodeURIComponent(startDate.value)}&endDate=${encodeURIComponent(endDate.value)}&page=${p}&size=${pageSize.value}`)
    const items: FeedbackRow[] = d.items || []
    // 页码越界保护：空页且非首页 → 回退到最后一页（按 total 计算，total 未知则退一页）
    if (items.length === 0 && p > 1) {
      const totalPages = (d.total != null && d.total >= 0) ? Math.max(1, Math.ceil(d.total / pageSize.value)) : p - 1
      const target = Math.min(p - 1, totalPages)
      if (target >= 1 && target < p) return load(target)
    }
    page.value = d.page ?? p
    hasMore.value = items.length >= pageSize.value
      && (d.total == null || d.total < 0 || page.value * pageSize.value < d.total)
    total.value = d.total < 0 ? '不可用' : d.total
    rows.value = items
  } catch (e) { showToast((e as Error).message, 'error') }
  finally { loading.value = false }
}

function resetSearch(): void {
  search.value = ''
  rating.value = ''
  startDate.value = ''
  endDate.value = ''
  load(1)
}

/** 范围选择器选完 → 记录并刷新列表 */
function onRangeChange(s: string, e: string): void {
  startDate.value = s
  endDate.value = e
  load(1)
}

/** 指标卡 + 趋势图（独立加载：失败不打断列表） */
async function loadStats(): Promise<void> {
  try {
    const d: FeedbackStats = await api('/admin/api/feedback/stats')
    const unavailable = !!d.unavailable
    statTotal.value = unavailable ? '—' : d.total
    statGood.value = unavailable ? '—' : d.good
    statBad.value = unavailable ? '—' : d.bad
    const rate = d.goodRate ?? d.goodrate ?? 0
    statRate.value = unavailable ? '—' : `${rate}%`
    statTrend.value = unavailable ? '数据库暂不可用' : `好评率 · 近 14 天累计 ${d.good + d.bad} 条`
    renderTrend(d.trend || [])
  } catch (e) {
    statTotal.value = '—'
    statGood.value = '—'
    statBad.value = '—'
    statRate.value = '—'
    statTrend.value = '统计暂不可用'
  }
}

/** 近 14 天好评/差评双线趋势（服务端已按日补零） */
function renderTrend(trend: FeedbackStats['trend']): void {
  const dom = document.getElementById('fbTrend')
  if (!dom) return
  trendChart = trendChart || echarts.init(dom)
  trendChart.setOption({
    tooltip: {
      trigger: 'axis',
      backgroundColor: 'rgba(15,23,42,.92)', borderWidth: 0, padding: [8, 12],
      textStyle: { color: '#e2e8f0', fontSize: 12 },
    },
    legend: {
      top: 0, right: 0, itemWidth: 14, itemHeight: 8, icon: 'roundRect',
      textStyle: { color: '#64748b', fontSize: 11 },
    },
    grid: { left: 8, right: 14, top: 26, bottom: 6, containLabel: true },
    xAxis: {
      type: 'category', boundaryGap: false, data: trend.map(t => t.day.slice(5)),
      axisLine: { lineStyle: { color: '#e2e8f0' } }, axisTick: { show: false },
      axisLabel: { color: '#94a3b8', fontSize: 10 },
    },
    yAxis: {
      type: 'value', minInterval: 1,
      splitNumber: 3,
      splitLine: { lineStyle: { color: '#eef2f7' } },
      axisLabel: { color: '#94a3b8', fontSize: 10, hideOverlap: true },
    },
    series: [
      {
        name: '好评', type: 'line', smooth: true, symbol: 'circle', symbolSize: 6,
        data: trend.map(t => t.good),
        lineStyle: { color: '#10b981', width: 2.2 },
        itemStyle: { color: '#10b981', borderColor: '#fff', borderWidth: 2 },
      },
      {
        name: '差评', type: 'line', smooth: true, symbol: 'circle', symbolSize: 6,
        data: trend.map(t => t.bad),
        lineStyle: { color: '#f43f5e', width: 2.2 },
        itemStyle: { color: '#f43f5e', borderColor: '#fff', borderWidth: 2 },
      },
    ],
  })
}

function onResize(): void {
  trendChart?.resize()
}

onMounted(() => {
  load(1)
  loadStats()
  window.addEventListener('resize', onResize)
})
onUnmounted(() => window.removeEventListener('resize', onResize))
</script>

<template>
  <div class="flex-1 flex flex-col gap-4 overflow-hidden p-6 min-h-0">
    <!-- 指标 + 趋势：压缩为一行，把首屏让给明细表 -->
    <div class="flex gap-4 items-stretch shrink-0">
      <!-- 紧凑指标 2×2 -->
      <div class="w-[320px] shrink-0 grid grid-cols-2 gap-3">
        <div class="rounded-xl border border-slate-200/70 bg-white p-3 flex items-center gap-3">
          <div class="w-9 h-9 rounded-lg flex items-center justify-center shrink-0 bg-indigo-50 text-indigo-600"><BarChart3 class="w-4 h-4" /></div>
          <div class="min-w-0">
            <div class="text-[18px] font-bold text-slate-800 leading-none">{{ statTotal }}</div>
            <div class="text-[11px] text-slate-400 mt-1 truncate">反馈总数</div>
          </div>
        </div>
        <div class="rounded-xl border border-slate-200/70 bg-white p-3 flex items-center gap-3">
          <div class="w-9 h-9 rounded-lg flex items-center justify-center shrink-0 bg-emerald-50 text-emerald-600"><ThumbsUp class="w-4 h-4" /></div>
          <div class="min-w-0">
            <div class="text-[18px] font-bold text-slate-800 leading-none">{{ statGood }}</div>
            <div class="text-[11px] text-slate-400 mt-1 truncate">好评 · 有帮助</div>
          </div>
        </div>
        <div class="rounded-xl border border-slate-200/70 bg-white p-3 flex items-center gap-3">
          <div class="w-9 h-9 rounded-lg flex items-center justify-center shrink-0 bg-rose-50 text-rose-600"><ThumbsDown class="w-4 h-4" /></div>
          <div class="min-w-0">
            <div class="text-[18px] font-bold text-slate-800 leading-none">{{ statBad }}</div>
            <div class="text-[11px] text-slate-400 mt-1 truncate">差评 · 待优化</div>
          </div>
        </div>
        <div class="rounded-xl border border-slate-200/70 bg-white p-3 flex items-center gap-3">
          <div class="w-9 h-9 rounded-lg flex items-center justify-center shrink-0 bg-sky-50 text-sky-600"><BadgeCheck class="w-4 h-4" /></div>
          <div class="min-w-0">
            <div class="text-[18px] font-bold text-slate-800 leading-none">{{ statRate }}</div>
            <div class="text-[11px] text-slate-400 mt-1 truncate">好评率</div>
          </div>
        </div>
      </div>
      <!-- 趋势图 -->
      <section class="card-r flex-1 min-w-0 px-4 pt-3 pb-1 flex flex-col">
        <div class="flex items-center gap-2 shrink-0">
          <h3 class="text-[13px] font-bold text-slate-800">近 14 天好评 / 差评趋势</h3>
          <span class="text-[11px] text-slate-400">按反馈提交日聚合</span>
          <span class="ml-auto text-[11px] text-slate-400 truncate">{{ statTrend }}</span>
        </div>
        <div id="fbTrend" class="w-full flex-1 min-h-0" style="height:170px"></div>
      </section>
    </div>

    <!-- 搜索条件卡片 -->
    <div class="card-r shrink-0 px-5 py-3 flex flex-wrap items-center gap-3">
      <SearchBox v-model="search" placeholder="搜索会话 ID / 标题" @enter="load(1)" />
      <select v-model="rating" class="text-input h-8 text-[13px]" style="width:110px" title="评价">
        <option value="">全部评价</option>
        <option value="good">好评</option>
        <option value="bad">差评</option>
      </select>
      <div class="flex items-center gap-2">
        <span class="text-[12px] text-slate-500 shrink-0">反馈时间</span>
        <DateRangePicker :start="startDate" :end="endDate" @change="onRangeChange" />
      </div>
      <button class="btn-soft inline-flex items-center gap-1.5" @click="load(1)"><SearchIcon class="w-3.5 h-3.5" /> 搜索</button>
      <button class="btn-ghost inline-flex items-center gap-1.5" @click="resetSearch()"><RotateCcw class="w-3.5 h-3.5" /> 重置</button>
    </div>

    <!-- 反馈明细表 -->
    <div class="card-r flex-1 min-h-0 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex flex-wrap items-center gap-3 border-b border-slate-100 shrink-0">
        <h1 class="text-[15px] font-bold text-slate-800">反馈效果</h1>
        <span class="text-[12px] text-slate-400">点赞 / 点踩明细（一轮一评，含所属对话轮次）</span>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap tbl-center" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th>会话</th><th>轮次</th><th>评价</th><th>用户问题</th><th>回答摘要</th><th>反馈时间</th>
            </tr></thead>
            <tbody>
              <tr v-for="f in rows" :key="String(f.feedbackid ?? f.feedbackId)">
                <td class="max-w-[220px]">
                  <div class="font-mono text-[12px] text-[#1677ff] truncate">{{ f.conversationid || f.conversationId }}</div>
                  <div class="text-[12px] text-slate-500 truncate">{{ f.conversationtitle || f.conversationTitle || '（无标题）' }}</div>
                </td>
                <td>
                  <span class="so-tag so-tag--info">Turn #{{ f.turnseq ?? f.turnSeq ?? '-' }}</span>
                </td>
                <td>
                  <span v-if="(f.rating || '') === 'good'" class="pill pill-green rate-pill"><ThumbsUp class="w-3 h-3" /> 好评</span>
                  <span v-else-if="(f.rating || '') === 'bad'" class="pill pill-red rate-pill"><ThumbsDown class="w-3 h-3" /> 差评</span>
                  <span v-else class="pill pill-slate">{{ f.rating || '-' }}</span>
                </td>
                <td class="max-w-[260px]">
                  <div class="truncate text-slate-600 text-[13px]" :title="f.userpreview ?? f.userPreview">{{ f.userpreview ?? f.userPreview ?? '（轮次历史已滚动丢弃）' }}</div>
                </td>
                <td class="max-w-[300px]">
                  <div class="truncate text-slate-500 text-[13px]" :title="f.assistantdigest ?? f.assistantDigest">{{ f.assistantdigest ?? f.assistantDigest ?? '（轮次历史已滚动丢弃）' }}</div>
                </td>
                <td class="text-slate-400 text-[12px] whitespace-nowrap">{{ f.createdat || f.createdAt || '-' }}</td>
              </tr>
              <tr v-if="!rows.length"><td colspan="6" class="empty-tip">暂无反馈数据</td></tr>
            </tbody>
          </table>
        </div>
      </div>
      <!-- 分页条（底部：总数记录 + 每页条数下拉 + 翻页） -->
      <div class="px-5 py-2.5 border-t border-slate-100 flex items-center justify-between shrink-0">
        <span class="text-[12px] text-slate-400">共 <b class="text-slate-600">{{ total }}</b> 条记录</span>
        <div class="flex items-center gap-1.5">
          <button class="toolbar-icon-btn" title="上一页" :disabled="page <= 1" :style="{ opacity: page <= 1 ? .35 : 1 }" @click="load(page - 1)">
            <ChevronLeft class="w-4 h-4" />
          </button>
          <span class="text-xs text-slate-400">第 <b class="text-slate-600">{{ page }}</b> 页</span>
          <button class="toolbar-icon-btn" title="下一页" :disabled="!hasMore" :style="{ opacity: hasMore ? 1 : .35 }" @click="load(page + 1)">
            <ChevronRight class="w-4 h-4" />
          </button>
          <PageSizeSelect v-model="pageSize" :options="PAGE_SIZES" class="ml-1" @change="load(1)" />
        </div>
      </div>
    </div>
  </div>
</template>
<style scoped>
/* 评价 pill：线性图标与文字对齐（与对话界面点赞/点踩图标同款） */
.rate-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
</style>
