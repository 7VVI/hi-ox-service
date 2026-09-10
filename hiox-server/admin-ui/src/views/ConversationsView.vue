<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { Search as SearchIcon, RotateCcw, ChevronLeft, ChevronRight, Eye, X } from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import DateRangePicker from '@/components/DateRangePicker.vue'
import PageSizeSelect from '@/components/PageSizeSelect.vue'
import { api } from '@/api'
import { store } from '@/store'
import { showToast } from '@/hooks/useToast'
import type { ConversationRow } from '@/types'

const CONV_PAGE_SIZES = [10, 20, 30, 40, 50]
const pageSize = ref(20)
const page = ref(1)
const hasMore = ref(false)
const search = ref('')
/** 创建时间范围（YYYY-MM-DD，空串不限） */
const startDate = ref('')
const endDate = ref('')
const rows = ref<ConversationRow[]>([])
const total = ref<string | number>('-')
const loading = ref(false)

interface TurnRow {
  turnseq?: number | string
  turnSeq?: number | string
  createdat?: string
  createdAt?: string
  userpreview?: string
  userPreview?: string
  assistantdigest?: string
  assistantDigest?: string
}

interface ConversationDetail {
  id: string
  turns: TurnRow[]
  loadError?: string
}

const detail = ref<ConversationDetail | null>(null)
/** 模板安全引用：detail 为 null 时给空数组 */
const turns = computed<TurnRow[]>(() => detail.value?.turns ?? [])
const detailError = ref('')
const detailVisible = ref(false)
const detailTitle = ref('')
const detailSub = ref('')
const detailUser = ref('-')
const convTab = ref<'messages' | 'turns' | 'events'>('messages')
const detailLoading = ref(false)
const eventsLoadedFor = ref('')
const events = ref<Array<{ seq: number | string; type: string; payloadJson: string }>>([])
const eventsError = ref('')

// 事件回放：懒加载（首次切到该 Tab 才拉 rollout）
watch(convTab, tab => {
  if (tab !== 'events' || !detail.value) return
  if (eventsLoadedFor.value === detail.value.id) return
  eventsError.value = ''
  events.value = []
  const cid = detail.value.id
  api('/admin/api/conversations/' + encodeURIComponent(cid) + '/events?limit=200')
    .then((d: any) => {
      if (detail.value && detail.value.id === cid) {
        eventsLoadedFor.value = cid
        events.value = (d.events || []).map((ev: any) => ({
          seq: ev.seq, type: ev.type, payloadJson: ev.payloadJson,
        }))
      }
    })
    .catch((e: Error) => { eventsError.value = e.message })
})

async function load(p = 1): Promise<void> {
  p = Math.max(1, Number(p) || 1)
  loading.value = true
  try {
    const d = await api(`/admin/api/conversations?query=${encodeURIComponent(search.value.trim())}&startDate=${encodeURIComponent(startDate.value)}&endDate=${encodeURIComponent(endDate.value)}&page=${p}&size=${pageSize.value}`)
    const items: ConversationRow[] = d.items || []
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

interface ConvRef {
  id: string
  title?: string
  user?: string
}

async function openConversation(c: ConvRef): Promise<void> {
  detailTitle.value = c.title || '（无标题）'
  detailUser.value = c.user || '-'
  detailSub.value = c.id + ' · 用户 ' + detailUser.value
  detailVisible.value = true
  detailError.value = ''
  detail.value = { id: c.id, turns: [] }
  convTab.value = 'messages'
  detailLoading.value = true
  try {
    detail.value = await api('/admin/api/conversations/' + encodeURIComponent(c.id))
  } catch (e) {
    detailError.value = (e as Error).message
    detail.value = { id: c.id, turns: [] }
  }
  detailLoading.value = false
}

function closeDetail(): void {
  detailVisible.value = false
  detail.value = null
}

function onKeydown(e: KeyboardEvent): void {
  if (e.key === 'Escape') detailVisible.value = false
}

// 概览“最近会话动态”点击 → 打开详情。
// immediate：convRequest 在本视图挂载前已被赋值，仅靠后续变更触发不到；
// 消费后置空，避免下次正常进入审计页误开旧抽屉
watch(() => store.convRequest, req => {
  if (req) {
    store.convRequest = null
    openConversation(req)
  }
}, { immediate: true })

defineExpose({ load })
onMounted(() => {
  load(1)
  window.addEventListener('keydown', onKeydown)
})
onUnmounted(() => window.removeEventListener('keydown', onKeydown))
</script>

<template>
  <div class="flex-1 flex flex-col gap-4 overflow-hidden p-6 relative">
    <!-- 搜索条件卡片 -->
    <div class="card-r shrink-0 px-5 py-3 flex flex-wrap items-center gap-3">
      <SearchBox v-model="search" placeholder="搜索会话 ID / 标题 / 用户" @enter="load(1)" />
      <div class="flex items-center gap-2">
        <span class="text-[12px] text-slate-500 shrink-0">创建时间</span>
        <DateRangePicker :start="startDate" :end="endDate" @change="onRangeChange" />
      </div>
      <button class="btn-soft inline-flex items-center gap-1.5" @click="load(1)"><SearchIcon class="w-3.5 h-3.5" /> 搜索</button>
      <button class="btn-ghost inline-flex items-center gap-1.5" @click="resetSearch()"><RotateCcw class="w-3.5 h-3.5" /> 重置</button>
    </div>

    <!-- 表格卡片：标题栏（菜单名） -->
    <div class="card-r flex-1 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex flex-wrap items-center gap-3 border-b border-slate-100 shrink-0">
        <h1 class="text-[15px] font-bold text-slate-800">对话审计</h1>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap tbl-center" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th>会话 ID</th><th>标题</th><th>用户</th><th>渠道</th><th>轮数</th><th>创建时间</th><th>最近活跃</th><th style="width:120px">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="c in rows" :key="c.id">
                <td class="font-mono text-[12px] text-[#1677ff]">{{ c.id }}</td>
                <td class="max-w-[220px]">
                  <span class="truncate text-[#1677ff] cursor-pointer hover:underline inline-block max-w-full"
                        @click="openConversation({ id: c.id, title: c.title, user: c.userid || c.userId })">
                    {{ c.title || '（无标题）' }}
                  </span>
                </td>
                <td>{{ c.userid || c.userId || '-' }}</td>
                <td><span class="so-tag so-tag--cyan">{{ c.channel || '-' }}</span></td>
                <td>{{ c.turncount ?? c.turnCount ?? 0 }}</td>
                <td class="text-slate-400 text-[12px]">{{ c.createdat || c.createdAt || '-' }}</td>
                <td class="text-slate-400 text-[12px]">{{ c.lastactiveat || c.lastActiveAt || '-' }}</td>
                <td>
                  <button class="btn-ghost !h-[28px] !px-3 !text-[12px] inline-flex items-center gap-1.5" @click="openConversation({ id: c.id, title: c.title, user: c.userid || c.userId })">
                    <Eye class="w-3 h-3" /> 详情
                  </button>
                </td>
              </tr>
              <tr v-if="!rows.length"><td colspan="8" class="empty-tip">暂无会话数据</td></tr>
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
          <PageSizeSelect v-model="pageSize" :options="CONV_PAGE_SIZES" class="ml-1" @change="load(1)" />
        </div>
      </div>
    </div>

    <!-- 会话详情弹窗：相对内容区（main.relative）居中，缩小窗口不遮左侧菜单 -->
    <div v-if="detailVisible" class="absolute inset-0 z-[4000] bg-black/45 flex items-center justify-center p-6"
         @click.self="detailVisible = false">
      <div class="bg-white rounded-xl w-[900px] max-w-full h-[88%] flex flex-col overflow-hidden shadow-2xl" @click.stop>
        <div class="h-[56px] min-h-[56px] px-5 border-b border-slate-100 flex items-center gap-2 flex-shrink-0">
          <div class="min-w-0 flex-1">
            <div class="font-bold text-[16px] truncate">{{ detailTitle }}</div>
            <div class="text-[11px] text-slate-400 font-mono truncate mt-0.5">{{ detailSub }}</div>
          </div>
          <button class="toolbar-icon-btn" title="关闭" @click="detailVisible = false"><X class="w-4 h-4" /></button>
        </div>
        <div class="px-5 border-b border-slate-100 flex items-center gap-6 flex-shrink-0">
          <button v-for="t in [['messages', '消息'], ['turns', '轮次'], ['events', '事件回放']]" :key="t[0]"
                  class="conv-tab" :class="{ active: convTab === t[0] }" @click="convTab = t[0]">{{ t[1] }}</button>
        </div>
          <div class="flex-1 overflow-y-auto px-5 py-4">
            <template v-if="detailLoading"><div class="empty-tip">加载中…</div></template>
            <template v-else-if="convTab === 'messages' || convTab === 'turns'">
              <div v-if="!(turns || []).length" class="empty-tip">该会话暂无持久化轮次</div>
              <template v-else-if="convTab === 'messages'">
                <template v-for="t in turns" :key="t.turnseq ?? t.turnSeq">
                  <div class="msg-card">
                    <span class="msg-role-tag user">USER</span><span class="msg-time" style="margin-left:10px">TEXT</span>
                    <span class="msg-time" style="float:right">{{ t.createdat || t.createdAt || '' }}</span>
                    <div class="msg-text">{{ t.userpreview ?? t.userPreview ?? '' }}</div>
                  </div>
                  <div class="msg-card">
                    <span class="msg-role-tag assistant">ASSISTANT</span><span class="msg-time" style="margin-left:10px">TEXT</span>
                    <div class="msg-text">{{ t.assistantdigest ?? t.assistantDigest ?? '' }}</div>
                  </div>
                </template>
              </template>
              <template v-else>
                <div v-for="t in turns" :key="'turn-' + (t.turnseq ?? t.turnSeq)" class="turn-card">
                  <div class="turn-head">
                    <span class="font-bold text-[#1677ff]">Turn #{{ t.turnseq ?? t.turnSeq ?? '-' }}</span>
                    <span class="text-[#bfbfbf]">{{ t.createdat || t.createdAt || '' }}</span>
                  </div>
                  <div class="turn-body">
                    <div class="turn-bubble"><span class="who" style="color:#1677ff">用户</span><br>{{ t.userpreview ?? t.userPreview ?? '' }}</div>
                    <div class="turn-bubble"><span class="who" style="color:#52c41a">助手</span><br>{{ t.assistantdigest ?? t.assistantDigest ?? '' }}</div>
                  </div>
                </div>
              </template>
            </template>
            <template v-else>
              <div v-if="eventsError" class="empty-tip">事件加载失败：{{ eventsError }}</div>
              <div v-else-if="!events.length" class="empty-tip">该会话暂无事件流水（rollout 为空或服务重启前未开启持久化）</div>
              <div v-for="ev in events" :key="ev.seq" class="ev-row">
                <div class="ev-seq">#{{ ev.seq }}</div>
                <div class="flex-1 min-w-0">
                  <div class="ev-type">{{ ev.type }}</div>
                  <div class="ev-json">{{ ev.payloadJson }}</div>
                </div>
              </div>
            </template>
            <div v-if="detail && detailError" class="empty-tip">加载失败：{{ detailError }}</div>
          </div>
        </div>
      </div>
  </div>
</template>
