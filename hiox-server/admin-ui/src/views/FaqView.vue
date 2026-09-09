<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Search as SearchIcon, RotateCcw, FileUp, Plus, Pencil, Trash2, AlertTriangle, X, ChevronLeft, ChevronRight, LoaderCircle } from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import PageSizeSelect from '@/components/PageSizeSelect.vue'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import { api, uploadXhr } from '@/api'
import { store } from '@/store'
import { addUploadCard } from '@/hooks/useUploadCards'
import { showToast } from '@/hooks/useToast'
import type { FaqRow } from '@/types'

const LINE_COLOR: Record<string, string> = { RTK: 'so-tag--blue', MARINE: 'so-tag--cyan', THREE_D: 'so-tag--purple', TOTAL_STATION: 'so-tag--orange' }

const search = ref('')
/** 当前页可见行 */
const rows = ref<FaqRow[]>([])
/** 一次取回的全量（后端按 query 过滤，最多 500）——本地分页 */
const allRows = ref<FaqRow[]>([])
const total = ref<number>(0)
const page = ref(1)
const FAQ_PAGE_SIZES = [10, 20, 30, 40, 50]
const pageSize = ref(10)
const totalPages = computed(() => Math.max(1, Math.ceil(total.value / pageSize.value)))
const unavailable = ref(false)
const loading = ref(false)

const modalVisible = ref(false)
const modalTitle = ref('新建问答')
const form = ref({ id: null as string | null, question: '', answer: '', category: '', productLine: 'RTK' })

/** 批量删除勾选（id 为字符串，避免大整数精度丢失） */
const selectedIds = ref<Set<string>>(new Set())

function toggleAll(): void {
  if (selectedIds.value.size === rows.value.length && rows.value.length > 0) selectedIds.value = new Set()
  else selectedIds.value = new Set(rows.value.map(r => r.id))
}

function toggleOne(id: string, checked: boolean): void {
  const next = new Set(selectedIds.value)
  if (checked) next.add(id)
  else next.delete(id)
  selectedIds.value = next
}

function applyPage(): void {
  rows.value = allRows.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value)
}

async function load(resetPage = true): Promise<void> {
  loading.value = true
  try {
    const d = await api('/admin/api/faq?query=' + encodeURIComponent(search.value.trim()) + '&limit=500')
    unavailable.value = d.available === false
    total.value = Number(d.total ?? 0)
    allRows.value = d.items || []
    if (resetPage) page.value = 1
    page.value = Math.min(page.value, totalPages.value)
    applyPage()
    // 清理已消失行的勾选（删除/刷新后）
    const alive = new Set(rows.value.map(r => r.id))
    if ([...selectedIds.value].some(id => !alive.has(id))) {
      selectedIds.value = new Set([...selectedIds.value].filter(id => alive.has(id)))
    }
  } catch (e) { showToast((e as Error).message, 'error') }
  finally { loading.value = false }
}

function prevPage(): void {
  if (page.value > 1) { page.value--; applyPage() }
}

function nextPage(): void {
  if (page.value < totalPages.value) { page.value++; applyPage() }
}

function resetSearch(): void {
  search.value = ''
  load()
}

function openModal(): void {
  modalTitle.value = '新建问答'
  form.value = { id: null, question: '', answer: '', category: '', productLine: 'RTK' }
  modalVisible.value = true
}

function editModal(f: FaqRow): void {
  modalTitle.value = '编辑问答'
  form.value = {
    id: f.id,
    question: f.question || '', answer: f.answer || '',
    category: f.category || '', productLine: f.productline || f.productLine || 'RTK',
  }
  modalVisible.value = true
}

const saving = ref(false)

async function save(): Promise<void> {
  const body = {
    id: form.value.id,
    question: form.value.question.trim(),
    answer: form.value.answer.trim(),
    productLine: form.value.productLine,
    category: form.value.category.trim(),
  }
  if (!body.question || !body.answer) { showToast('问题和答案必填', 'error'); return }
  saving.value = true
  try {
    await api('/admin/api/faq', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    })
    showToast('已保存', 'success')
    modalVisible.value = false
    load()
  } catch (e) { showToast('保存失败：' + (e as Error).message, 'error') }
  finally { saving.value = false }
}

async function remove(f: FaqRow): Promise<void> {
  askConfirm(`确认删除该问答？\n${f.question}`, () => doDelete([f.id]))
}

/** 批量删除选中行 */
async function removeSelected(): Promise<void> {
  const ids = [...selectedIds.value]
  if (!ids.length) return
  askConfirm(`确认删除选中的 ${ids.length} 条问答？`, () => {
    doDelete(ids).then(ok => { if (ok) selectedIds.value = new Set() })
  })
}

async function doDelete(ids: string[]): Promise<boolean> {
  try {
    await api('/admin/api/faq/delete', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ ids }),
    })
    showToast(ids.length > 1 ? `已删除 ${ids.length} 条问答` : '已删除', 'success')
    load()
    return true
  } catch (e) {
    showToast('删除失败：' + (e as Error).message, 'error')
    return false
  }
}

/** 启停切换（禁用后检索自动过滤） */
async function toggleStatus(f: FaqRow, checked: boolean): Promise<void> {
  try {
    await api('/admin/api/faq/' + encodeURIComponent(f.id) + '/status', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled: checked }),
    })
    f.enabled = checked
  } catch (e) {
    showToast(`操作失败：${(e as Error).message}`, 'error')
    f.enabled = !checked
  }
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

const importInput = ref<HTMLInputElement | null>(null)

async function importFile(e: Event): Promise<void> {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  const card = addUploadCard(file)
  try {
    card.parsing()
    const fd = new FormData()
    fd.append('file', file)
    const env = await uploadXhr('/admin/faq/import', fd)
    // uploadXhr 解析的是 Result 信封，再解一层 data
    const payload = env.data !== undefined ? env.data : env
    card.done(payload.imported, `导入完成 · ${payload.imported} 条问答`)
    showToast(`「${file.name}」导入成功，共 ${payload.imported} 条问答`, 'success')
    load()
  } catch (e) { card.fail((e as Error).message) }
}

onMounted(() => {
  load()
  // 概览快捷入口：自动打开新建弹窗
  if (store.pendingAction === 'faq:new') {
    store.pendingAction = null
    openModal()
  }
})
</script>

<template>
  <div class="flex-1 flex flex-col gap-4 overflow-hidden p-6">
    <div id="faqUnavailable" v-show="unavailable"
         class="bg-[#fffbe6] border border-[#ffe58f] text-[#8c6c00] text-[13px] rounded-xl px-4 py-2.5 flex items-center gap-2 shrink-0">
      <AlertTriangle class="w-4 h-4" /> Milvus 或嵌入服务未配置，FAQ 功能不可用
    </div>

    <!-- 搜索条件卡片 -->
    <div class="card-r shrink-0 px-5 py-3 flex flex-wrap items-center gap-3">
      <SearchBox v-model="search" placeholder="搜索问题 / 答案" @enter="load()" />
      <button class="btn-soft inline-flex items-center gap-1.5" @click="load()"><SearchIcon class="w-3.5 h-3.5" /> 搜索</button>
      <button class="btn-ghost inline-flex items-center gap-1.5" @click="search = ''; load()"><RotateCcw class="w-3.5 h-3.5" /> 重置</button>
    </div>

    <!-- 表格卡片：标题栏（菜单名 + 功能按钮） -->
    <div class="card-r flex-1 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex flex-wrap items-center gap-3 border-b border-slate-100 shrink-0">
        <h1 class="text-[15px] font-bold text-slate-800">问答管理</h1>
        <div class="ml-auto flex items-center gap-2">
          <button v-if="selectedIds.size > 0" class="btn-danger inline-flex items-center gap-1.5" @click="removeSelected()"><Trash2 class="w-3.5 h-3.5" /> 批量删除（{{ selectedIds.size }}）</button>
          <input ref="importInput" type="file" class="hidden" accept=".doc,.docx,.md,.txt" @change="importFile">
          <button class="btn-ghost inline-flex items-center gap-1.5" @click="importInput?.click()"><FileUp class="w-3.5 h-3.5" /> 导入</button>
          <button class="btn-primary inline-flex items-center gap-1.5" @click="openModal()"><Plus class="w-4 h-4" /> 新建问答</button>
        </div>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap tbl-center" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th style="width:40px">
                <input type="checkbox" class="faq-check" :checked="rows.length > 0 && selectedIds.size === rows.length" @change="toggleAll()">
              </th>
              <th class="cell-left" style="width:28%">问题</th><th class="cell-left" style="width:30%">答案</th><th>产品线</th><th>分类</th><th>来源</th><th style="width:90px">状态</th><th style="width:170px">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="f in rows" :key="f.id">
                <td>
                  <input type="checkbox" class="faq-check" :checked="selectedIds.has(f.id)"
                         @change="($event.target as HTMLInputElement).checked ? toggleOne(f.id, true) : toggleOne(f.id, false)">
                </td>
                <td class="cell-left font-medium">{{ f.question }}</td>
                <td class="cell-left text-[#595959]"><div class="max-w-[420px] line-clamp-2">{{ f.answer }}</div></td>
                <td><span class="so-tag" :class="LINE_COLOR[f.productline || f.productLine || ''] || 'so-tag--info'">{{ f.productline || f.productLine || '-' }}</span></td>
                <td class="whitespace-nowrap">{{ f.category || '-' }}</td>
                <td class="whitespace-nowrap"><span class="so-tag" :class="(f.source || '') === 'manual' ? 'so-tag--success' : 'so-tag--info'">{{ f.source || '-' }}</span></td>
                <td>
                  <label class="sw" :title="f.enabled === false ? '当前已禁用' : '当前已启用'">
                    <input type="checkbox" :checked="f.enabled !== false" @change="toggleStatus(f, ($event.target as HTMLInputElement).checked)">
                    <i></i>
                  </label>
                </td>
                <td>
                  <div class="flex items-center justify-center gap-1.5">
                    <button class="btn-ghost !h-[26px] !px-2 !text-[12px] inline-flex items-center gap-1" @click="editModal(f)"><Pencil class="w-3 h-3" /> 编辑</button>
                    <button class="btn-danger-mini inline-flex items-center gap-1" @click="remove(f)"><Trash2 class="w-3 h-3" /> 删除</button>
                  </div>
                </td>
              </tr>
              <tr v-if="!rows.length"><td colspan="8" class="empty-tip">暂无 FAQ 数据</td></tr>
            </tbody>
          </table>
        </div>
      </div>
      <!-- 分页条：本地分页（一次取回，按页切片）+ 每页条数下拉 -->
      <div class="px-5 py-2.5 border-t border-slate-100 flex items-center justify-between shrink-0">
        <span class="text-[12px] text-slate-400">共 <b class="text-slate-600">{{ total }}</b> 条记录</span>
        <div class="flex items-center gap-1.5">
          <button class="toolbar-icon-btn" title="上一页" :disabled="page <= 1" :style="{ opacity: page <= 1 ? .35 : 1 }" @click="prevPage()">
            <ChevronLeft class="w-4 h-4" />
          </button>
          <span class="text-xs text-slate-400">第 <b class="text-slate-600">{{ page }}</b> / {{ totalPages }} 页</span>
          <button class="toolbar-icon-btn" title="下一页" :disabled="page >= totalPages" :style="{ opacity: page >= totalPages ? .35 : 1 }" @click="nextPage()">
            <ChevronRight class="w-4 h-4" />
          </button>
          <PageSizeSelect v-model="pageSize" :options="FAQ_PAGE_SIZES" class="ml-1" @change="load()" />
        </div>
      </div>
    </div>

    <!-- 删除二次确认弹窗 -->
    <ConfirmDialog :visible="confirmVisible" :message="confirmMessage" @cancel="confirmVisible = false" @confirm="onConfirm" />

    <!-- 新建/编辑弹窗 -->
    <Teleport to="body">
      <div v-if="modalVisible" class="fixed inset-0 z-[4200] bg-black/45 flex items-center justify-center p-4" @click.self="modalVisible = false">
        <div class="bg-white rounded-xl w-[560px] max-w-[94vw] overflow-hidden shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 flex items-center">
            <div class="font-bold text-[15px]">{{ modalTitle }}</div>
            <button class="toolbar-icon-btn ml-auto" @click="modalVisible = false"><X class="w-4 h-4" /></button>
          </div>
          <div class="p-5 space-y-4">
            <div><label class="form-label">问题 <span class="text-red-500">*</span></label>
              <input v-model="form.question" type="text" class="text-input w-full" maxlength="256" placeholder="例如：RTK 怎么安装？"></div>
            <div><label class="form-label">答案 <span class="text-red-500">*</span></label>
              <textarea v-model="form.answer" rows="4" class="form-area text-input !h-auto w-full" maxlength="1024" placeholder="标准答案，将用于直接回复用户"></textarea></div>
            <div class="grid grid-cols-2 gap-4">
              <div><label class="form-label">分类</label>
                <input v-model="form.category" type="text" class="text-input w-full" maxlength="64" placeholder="如：安装与部署"></div>
              <div><label class="form-label">产品线</label>
                <select v-model="form.productLine" class="text-input w-full">
                  <option value="RTK">RTK</option><option value="MARINE">MARINE</option>
                  <option value="THREE_D">THREE_D</option><option value="TOTAL_STATION">TOTAL_STATION</option>
                </select></div>
            </div>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2">
            <button class="btn-ghost" @click="modalVisible = false">取消</button>
            <button class="btn-primary inline-flex items-center gap-1.5" :disabled="saving" @click="save">
              <LoaderCircle v-if="saving" class="w-3.5 h-3.5 animate-spin" /> 保存
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
