<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowRight, Calendar, ChevronsLeft, ChevronsRight, ChevronLeft, ChevronRight } from 'lucide-vue-next'

const props = defineProps<{ start: string; end: string }>()
const emit = defineEmits<{ change: [start: string, end: string] }>()

const visible = ref(false)
/** 左侧月份基准（m 为 0-based） */
const base = ref({ y: new Date().getFullYear(), m: new Date().getMonth() })
/** 第一次点击选中的日期；第二次点击完成选择 */
const pickStart = ref('')
const hover = ref('')
const wrap = ref<HTMLElement | null>(null)

watch(visible, v => {
  if (!v) return
  pickStart.value = ''
  hover.value = ''
  const anchor = props.start || todayKey()
  const [y, m] = anchor.split('-').map(Number)
  base.value = { y, m: m - 1 }
})

const pad = (n: number): string => String(n).padStart(2, '0')
const key = (y: number, m: number, d: number): string => `${y}-${pad(m + 1)}-${pad(d)}`
const todayKey = (): string => {
  const d = new Date()
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

interface Cell { y: number; m: number; d: number; k: string; muted: boolean }

/** 生成某月 6×7=42 格（周一起始，前后月补位） */
function monthCells(y: number, m: number): Cell[] {
  const cells: Cell[] = []
  const offset = (new Date(y, m, 1).getDay() + 6) % 7
  const pm = m === 0 ? 11 : m - 1
  const py = m === 0 ? y - 1 : y
  const prevLast = new Date(y, m, 0).getDate()
  for (let i = offset - 1; i >= 0; i--) {
    const d = prevLast - i
    cells.push({ y: py, m: pm, d, k: key(py, pm, d), muted: true })
  }
  const days = new Date(y, m + 1, 0).getDate()
  for (let d = 1; d <= days; d++) cells.push({ y, m, d, k: key(y, m, d), muted: false })
  const nm = m === 11 ? 0 : m + 1
  const ny = m === 11 ? y + 1 : y
  for (let d = 1; cells.length < 42; d++) cells.push({ y: ny, m: nm, d, k: key(ny, nm, d), muted: true })
  return cells
}

const rightMonth = computed(() => {
  const m = base.value.m === 11 ? 0 : base.value.m + 1
  const y = base.value.m === 11 ? base.value.y + 1 : base.value.y
  return { y, m }
})
const left = computed(() => monthCells(base.value.y, base.value.m))
const right = computed(() => monthCells(rightMonth.value.y, rightMonth.value.m))
const leftLabel = computed(() => `${base.value.y} 年 ${base.value.m + 1} 月`)
const rightLabel = computed(() => `${rightMonth.value.y} 年 ${rightMonth.value.m + 1} 月`)
const weekDays = ['一', '二', '三', '四', '五', '六', '日']

function shift(n: number): void {
  let m = base.value.m + n
  let y = base.value.y
  if (m < 0) { m = 11; y-- }
  if (m > 11) { m = 0; y++ }
  base.value = { y, m }
}

/** 当前展示中的范围：未点击时显示已提交值；点击一次后用 hover 预览 */
const view = computed<{ s: string; e: string }>(() => {
  if (pickStart.value) {
    const other = hover.value
    if (other && other < pickStart.value) return { s: other, e: pickStart.value }
    return { s: pickStart.value, e: other }
  }
  return { s: props.start, e: props.end }
})

function cls(c: Cell): string {
  const k = c.k
  if ((view.value.s && k === view.value.s) || (view.value.e && k === view.value.e)) return 'dr-edge'
  if (view.value.s && view.value.e && k > view.value.s && k < view.value.e) return 'dr-on'
  return ''
}

function pick(c: Cell): void {
  if (!pickStart.value) {
    pickStart.value = c.k
    hover.value = c.k
    return
  }
  let s = pickStart.value
  let e = c.k
  if (e < s) { const t = s; s = e; e = t }
  emit('change', s, e)
  visible.value = false
}

function onDocMouseDown(ev: MouseEvent): void {
  if (wrap.value && !wrap.value.contains(ev.target as Node)) visible.value = false
}
onMounted(() => document.addEventListener('mousedown', onDocMouseDown))
onBeforeUnmount(() => document.removeEventListener('mousedown', onDocMouseDown))
</script>

<template>
  <div ref="wrap" class="relative">
    <button type="button" class="dr-box" @click="visible = !visible">
      <span :class="{ 'dr-ph': !start }">{{ start || '开始日期' }}</span>
      <ArrowRight class="w-3.5 h-3.5 text-slate-300 shrink-0" />
      <span :class="{ 'dr-ph': !end }">{{ end || '结束日期' }}</span>
      <Calendar class="w-3.5 h-3.5 text-slate-400 shrink-0 ml-0.5" />
    </button>

    <div v-if="visible" class="dr-panel">
      <div class="flex items-center gap-4">
        <div class="dr-month">
          <div class="dr-title">
            <ChevronsLeft class="dr-nav-btn" title="前一年" @click="shift(-12)" />
            <ChevronLeft class="dr-nav-btn" title="上一月" @click="shift(-1)" />
            <span class="w-[86px]">{{ leftLabel }}</span>
            <span class="w-[86px]">{{ rightLabel }}</span>
            <ChevronRight class="dr-nav-btn" title="下一月" @click="shift(1)" />
            <ChevronsRight class="dr-nav-btn" title="后一年" @click="shift(12)" />
          </div>
          <div class="flex gap-6">
            <div v-for="(month, mi) in [left, right]" :key="mi" class="dr-grid">
              <span v-for="w in weekDays" :key="w" class="dr-wd">{{ w }}</span>
              <span v-for="c in month" :key="c.k" class="dr-cell" :class="[cls(c), { 'dr-muted': c.muted, 'dr-today': c.k === todayKey() }]"
                    @mouseenter="hover = c.k" @click="pick(c)">{{ c.d }}</span>
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>
