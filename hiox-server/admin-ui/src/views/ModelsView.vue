<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  Bot, SquareDashed, Blend, Plus, Pencil, RotateCcw,
  Trash2, Server, Info, Cpu, CircleCheck, CircleX, LoaderCircle, Radar,
} from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import { api } from '@/api'
import { showToast } from '@/hooks/useToast'
import { store } from '@/store'

interface ModelRow {
  id: string
  configType: 'CHAT' | 'EMBED' | 'Rerank'
  name: string
  baseUrl: string
  apiKeyMasked?: string
  apiFormat?: string
  priority: number
  contextWindow: number
  maxOutputTokens?: number | null
  role: string
  enabled: boolean
  status?: string
  latency?: number
  dims?: number
  costTier?: string
  multimodal?: boolean
  thinkingConfig?: string | Record<string, unknown>
  thinkingBudget?: number
}

/** API 协议格式（对话模型） */
const API_FORMATS: Array<[string, string]> = [
  ['ANTHROPIC_MESSAGES', 'Anthropic Messages（/v1/messages）'],
  ['OPENAI_CHAT_COMPLETIONS', 'Chat Completions（/chat/completions）'],
  ['OPENAI_RESPONSES', 'Responses（/responses）'],
]

/** 常用规格快捷选择（参考主流模型档位；K=1024，1M=1024²） */
const CTX_CHIPS: Array<[string, number]> = [
  ['32K', 32768], ['64K', 65536], ['128K', 131072], ['256K', 262144], ['1M', 1048576],
]
const OUT_CHIPS: Array<[string, number]> = [
  ['8K', 8192], ['16K', 16384], ['32K', 32768], ['64K', 65536], ['138K', 141312],
]

const MTYPE: Record<string, [string, string, string, string, string]> = {
  CHAT: ['大语言模型', 'pill-blue', 'bg-blue-50 text-blue-500', 'bot', 'LLM'],
  EMBED: ['向量模型', 'pill-violet', 'bg-violet-50 text-violet-500', 'vector', 'Embedding'],
  Rerank: ['重排模型', 'pill-amber', 'bg-amber-50 text-amber-500', 'rerank', 'Rerank'],
}

/** 类型图标（lucide 组件）与底色 */
const MTYPE_COMP: Record<string, unknown> = { CHAT: Bot, EMBED: Blend, Rerank: Cpu }
const MTYPE_CLS: Record<string, string> = {
  CHAT: 'bg-blue-50 text-blue-500', EMBED: 'bg-violet-50 text-violet-500', Rerank: 'bg-amber-50 text-amber-500',
}

/** 添加/编辑抽屉的模型类型定义（tab 切换 + 副标题描述）。 */
const MODEL_TYPES: Array<{ id: 'CHAT' | 'EMBED' | 'Rerank'; label: string; desc: string }> = [
  { id: 'CHAT', label: '对话', desc: '配置用于对话兜底链的大语言模型' },
  { id: 'EMBED', label: 'Embedding', desc: '配置用于知识库向量化与检索的向量模型' },
  { id: 'Rerank', label: 'ReRank', desc: '配置用于检索融合精排的重排模型' },
]
const activeTypeDesc = computed(() =>
  MODEL_TYPES.find(t => t.id === editingType.value)?.desc || '')

const DEFAULT_FORM = () => ({
  name: '', baseUrl: '', apiKey: '', apiFormat: 'OPENAI_CHAT_COMPLETIONS', priority: 100,
  contextWindow: 32768, maxOutputTokens: null as number | null,
  role: 'NORMAL', costTier: 'MID', multimodal: false,
  thinkingBudget: 4096, thinking: '', dims: 1024, enabled: true,
})

/** 抽屉内切换模型类型（仅新增模式；编辑时类型锁定）。切换后重置为该类型默认表单。 */
function switchType(id: 'CHAT' | 'EMBED' | 'Rerank'): void {
  if (editingId.value || editingType.value === id) return
  editingType.value = id
  form.value = DEFAULT_FORM()
}

const rows = ref<ModelRow[]>([])
const loading = ref(false)

const modalVisible = ref(false)
const modalTitle = ref('接入模型')
const editingId = ref<string | null>(null)
const editingType = ref<'CHAT' | 'EMBED' | 'Rerank'>('CHAT')
const saving = ref(false)
const form = ref({
  name: '', baseUrl: '', apiKey: '', apiFormat: 'OPENAI_CHAT_COMPLETIONS', priority: 100,
  contextWindow: 32768, maxOutputTokens: null as number | null,
  role: 'NORMAL', costTier: 'MID', multimodal: false,
  thinkingBudget: 4096, thinking: '', dims: 1024, enabled: true,
})

// ===== 搜索/筛选 =====
const search = ref('')
const typeFilter = ref<'ALL' | 'CHAT' | 'EMBED' | 'Rerank'>('ALL')
const enabledFilter = ref<'ALL' | 'ON' | 'OFF'>('ALL')

const filteredRows = computed(() => rows.value.filter(m => {
  const kw = search.value.trim().toLowerCase()
  if (kw && !(m.name || '').toLowerCase().includes(kw)) return false
  if (typeFilter.value !== 'ALL' && m.configType !== typeFilter.value) return false
  if (enabledFilter.value === 'ON' && !m.enabled) return false
  if (enabledFilter.value === 'OFF' && m.enabled) return false
  return true
}))

function resetSearch(): void {
  search.value = ''
  typeFilter.value = 'ALL'
  enabledFilter.value = 'ALL'
}

async function load(): Promise<void> {
  loading.value = true
  try {
    const [chat, embed, rerank] = await Promise.all([
      api('/admin/api/models/chat'),
      api('/admin/api/models/embed'),
      api('/admin/api/models/rerank'),
    ])
    rows.value = [
      ...((chat || []) as ModelRow[]).map(m => ({ ...m, configType: 'CHAT' as const })),
      ...((embed || []) as ModelRow[]).map(m => ({ ...m, configType: 'EMBED' as const })),
      ...((rerank || []) as ModelRow[]).map(m => ({ ...m, configType: 'Rerank' as const })),
    ]
  } catch (e) { showToast(`模型配置加载失败：${(e as Error).message}`, 'error') }
  finally { loading.value = false }
}

function openModal(type: 'CHAT' | 'EMBED' | 'Rerank'): void {
  editingId.value = null
  editingType.value = type
  modalTitle.value = '添加模型'
  form.value = DEFAULT_FORM()
  modalVisible.value = true
}

function editModal(m: ModelRow): void {
  editingId.value = m.id
  editingType.value = m.configType
  modalTitle.value = '编辑模型'
  let thinking = ''
  try {
    const cfg = typeof m.thinkingConfig === 'string' && m.thinkingConfig
      ? JSON.parse(m.thinkingConfig) : (m.thinkingConfig || {})
    thinking = Object.keys(cfg).length ? JSON.stringify(cfg) : ''
  } catch (ignore) { /* 配置解析失败按默认 */ }
  form.value = {
    name: m.name || '', baseUrl: m.baseUrl || '', apiKey: '',
    apiFormat: m.apiFormat || 'OPENAI_CHAT_COMPLETIONS',
    priority: m.priority ?? 100, contextWindow: m.contextWindow ?? 32768,
    maxOutputTokens: m.maxOutputTokens ?? null,
    role: m.role || 'NORMAL', costTier: m.costTier || 'MID', multimodal: !!m.multimodal,
    thinkingBudget: m.thinkingBudget ?? 4096, thinking, dims: m.dims ?? 1024,
    enabled: m.enabled !== false,
  }
  modalVisible.value = true
}

async function save(): Promise<void> {
  const f = form.value
  if (!f.name?.trim() || !f.baseUrl?.trim()) { showToast('模型名称 / Base URL 必填', 'error'); return }
  let thinking: Record<string, unknown> = {}
  if (f.thinking?.trim()) {
    try { thinking = JSON.parse(f.thinking) }
    catch (e) { showToast('思考参数不是合法 JSON：' + (e as Error).message, 'error'); return }
  }
  const body = {
    id: editingId.value || undefined,
    configType: editingType.value,
    name: f.name.trim(), baseUrl: f.baseUrl.trim(),
    apiKey: f.apiKey.trim(),
    apiFormat: editingType.value === 'CHAT' ? f.apiFormat : 'OPENAI_CHAT_COMPLETIONS',
    priority: Number(f.priority) || 100, multimodal: !!f.multimodal,
    contextWindow: Number(f.contextWindow) || 32768,
    maxOutputTokens: f.maxOutputTokens != null && Number(f.maxOutputTokens) > 0
      ? Number(f.maxOutputTokens) : null,
    role: f.role, costTier: f.costTier, thinking,
    thinkingBudget: Number(f.thinkingBudget) || 4096,
    dims: Number(f.dims) || 1024,
    enabled: !!f.enabled,
  }
  saving.value = true
  try {
    const path = editingType.value === 'CHAT' ? '/admin/api/models/chat'
      : editingType.value === 'EMBED' ? '/admin/api/models/embed' : '/admin/api/models/rerank'
    const d = await api(path, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    })
    if (!d.ok) throw new Error(d.message || '保存失败')
    showToast(d.message || '已保存并热生效', 'success')
    modalVisible.value = false
    load()
  } catch (e) { showToast(`保存失败：${(e as Error).message}`, 'error') }
  finally { saving.value = false }
}

/** 测试连接：行内 loading，结果含真实耗时与失败原因。 */
const testingId = ref<string | null>(null)

async function testModel(m: ModelRow): Promise<void> {
  testingId.value = m.id
  try {
    const d = await api(`/admin/api/models/${encodeURIComponent(m.id)}/test`, { method: 'POST' })
    if (d?.ok) {
      showToast(`${m.name} ${d.message}（${d.latencyMs} ms）`, 'success')
    } else {
      showToast(`${m.name} 连接失败：${d?.message || '未知原因'}`, 'error')
    }
  } catch (e) {
    showToast(`${m.name} 连接失败：${(e as Error).message}`, 'error')
  } finally {
    testingId.value = null
  }
}

async function toggle(m: ModelRow, enabled: boolean): Promise<void> {
  try {
    const d = await api(`/admin/api/models/${encodeURIComponent(m.id)}/enabled?enabled=${enabled}`, { method: 'POST' })
    showToast(d.ok ? (enabled ? '已启用并热生效' : '已停用并热生效') : '操作失败', d.ok ? 'success' : 'error')
    load()
  } catch (e) { showToast(`操作失败：${(e as Error).message}`, 'error') }
}

async function remove(m: ModelRow): Promise<void> {
  if (!confirm(`确定移除模型 ${m.name} ？`)) return
  try {
    await api('/admin/api/models/' + encodeURIComponent(m.id), { method: 'DELETE' })
    showToast('模型已移除', 'success')
    load()
  } catch (e) { showToast(`删除失败：${(e as Error).message}`, 'error') }
}

onMounted(load)
</script>

<template>
  <div class="flex-1 flex flex-col overflow-y-auto p-6 space-y-5">
    <!-- 搜索条件卡片 -->
    <div class="card-r shrink-0 px-5 py-3 flex flex-wrap items-center gap-3">
      <SearchBox v-model="search" placeholder="搜索模型名称" />
      <div class="flex items-center gap-2">
        <span class="text-[12px] text-slate-500 shrink-0">类型</span>
        <select v-model="typeFilter" class="text-input filter-select">
          <option value="ALL">全部</option>
          <option value="CHAT">大语言模型</option>
          <option value="EMBED">向量模型</option>
          <option value="Rerank">重排模型</option>
        </select>
      </div>
      <div class="flex items-center gap-2">
        <span class="text-[12px] text-slate-500 shrink-0">启用状态</span>
        <select v-model="enabledFilter" class="text-input filter-select">
          <option value="ALL">全部</option>
          <option value="ON">已启用</option>
          <option value="OFF">已停用</option>
        </select>
      </div>
      <button class="btn-soft inline-flex items-center gap-1.5" @click="resetSearch"><RotateCcw class="w-3.5 h-3.5" /> 重置</button>
    </div>

    <div class="card-r flex-1 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex items-center gap-3 border-b border-slate-100">
        <div class="flex items-center gap-2 text-[13px] text-slate-600 font-medium"><Server class="w-4 h-4 text-slate-400" />模型服务列表</div>
        <div class="ml-auto flex items-center gap-2">
          <button class="btn-primary inline-flex items-center gap-1.5" @click="openModal('CHAT')"><Plus class="w-4 h-4" /> 添加模型</button>
        </div>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap tbl-dense" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th>类型</th><th>模型名称</th><th>Base URL</th><th>API Key</th><th>优先级</th><th>上下文</th><th>最长输出</th><th>角色</th><th>启用</th><th style="width:120px;text-align:center">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="m in filteredRows" :key="m.id">
                <td>
                  <div class="flex items-center gap-2">
                    <div class="w-8 h-8 rounded-lg flex items-center justify-center shrink-0" :class="MTYPE_CLS[m.configType] || MTYPE_CLS.Rerank">
                      <component :is="MTYPE_COMP[m.configType] || Cpu" class="w-4 h-4" />
                    </div>
                    <span class="pill" :class="MTYPE[m.configType]?.[1] || MTYPE.Rerank[1]">{{ MTYPE[m.configType]?.[0] || '未知' }}</span>
                  </div>
                </td>
                <td>
                  <div class="font-medium text-slate-700">{{ m.name }}</div>
                  <div class="text-[11px] text-slate-400">配置热生效</div>
                </td>
                <td class="font-mono text-[11px] text-slate-400 max-w-[150px] truncate">{{ m.baseUrl }}</td>
                <td class="font-mono text-[11px]">{{ m.apiKeyMasked || '-' }}</td>
                <td>{{ m.priority }}</td>
                <td>{{ m.contextWindow }}</td>
                <td>{{ m.maxOutputTokens ?? '不限' }}</td>
                <td><span class="so-tag so-tag--info">{{ m.role }}</span></td>
                <td><label class="sw"><input type="checkbox" :checked="m.enabled" @change="toggle(m, ($event.target as HTMLInputElement).checked)"><i></i></label></td>
                <td>
                  <div class="flex items-center justify-center gap-1">
                    <button class="icon-act" title="测试连接" :disabled="testingId === m.id" @click="testModel(m)">
                      <LoaderCircle v-if="testingId === m.id" class="w-3.5 h-3.5 animate-spin" />
                      <Radar v-else class="w-3.5 h-3.5" />
                    </button>
                    <button class="icon-act" title="编辑" @click="editModal(m)"><Pencil class="w-3.5 h-3.5" /></button>
                    <button class="icon-act icon-act--danger" title="删除" @click="remove(m)"><Trash2 class="w-3.5 h-3.5" /></button>
                  </div>
                </td>
              </tr>
              <tr v-if="!filteredRows.length"><td colspan="10" class="empty-tip">{{ rows.length ? '没有符合筛选条件的模型' : '暂无模型配置' }}</td></tr>
            </tbody>
          </table>
        </div>
      </div>
      <div class="px-5 py-3 text-[12px] text-slate-400 border-t border-slate-100 flex items-center gap-1.5">
        <Info class="w-3.5 h-3.5" />
        提示：向量模型仅一条生效（优先级最小者，dims 修改后需重启）；对话模型按优先级升序构成兜底链（FALLBACK 角色排链尾）；
        重排模型仅一条生效（优先级最小者），驱动知识库检索的融合精排，未配置时融合退化为 RRF 排序。
      </div>
    </div>

    <!-- 添加/编辑模型抽屉：从右侧滑出，顶部类型 tab，表单随类型切换 -->
    <Teleport to="body">
      <div v-if="modalVisible" class="fixed inset-0 z-[4200]">
        <div class="absolute inset-0 bg-black/45" @click="modalVisible = false"></div>
        <div class="model-drawer absolute right-0 top-0 h-full w-[500px] max-w-[95vw] bg-white shadow-2xl flex flex-col">
          <!-- 头部：图标 + 标题 + 类型描述 -->
          <div class="px-6 pt-5 pb-4 border-b border-slate-100 shrink-0">
            <div class="flex items-center gap-3">
              <div class="w-10 h-10 rounded-xl flex items-center justify-center shrink-0" :class="MTYPE_CLS[editingType] || MTYPE_CLS.CHAT">
                <component :is="MTYPE_COMP[editingType] || Bot" class="w-5 h-5" />
              </div>
              <div class="min-w-0">
                <div class="font-bold text-[15px] text-slate-800">{{ modalTitle }}</div>
                <div class="text-[12px] text-slate-400 mt-0.5 truncate">{{ activeTypeDesc }}</div>
              </div>
              <button class="toolbar-icon-btn ml-auto" @click="modalVisible = false"><CircleX class="w-4 h-4" /></button>
            </div>
          </div>
          <!-- 身体：分组表单 -->
          <div class="flex-1 overflow-y-auto px-6 py-4">
            <!-- 模型类型 -->
            <div class="drawer-group-title">模型类型</div>
            <div class="flex items-center gap-2">
              <button v-for="t in MODEL_TYPES" :key="t.id" type="button"
                      class="type-chip" :class="{ 'type-chip--active': editingType === t.id, 'type-chip--locked': !!editingId }"
                      @click="switchType(t.id)">
                <component :is="MTYPE_COMP[t.id]" class="w-3.5 h-3.5" /> {{ t.label }}
              </button>
              <span v-if="editingId" class="text-[11px] text-slate-400 ml-1">编辑时类型不可切换</span>
            </div>

            <!-- 接入配置 -->
            <div class="drawer-group-title mt-6">接入配置</div>
            <div class="space-y-3.5">
              <div><label class="form-label">模型名称 <span class="text-red-500">*</span></label>
                <input v-model="form.name" type="text" class="text-input w-full" placeholder="例如：qwen-max / bge-reranker-v2-m3"></div>
              <div><label class="form-label">Base URL <span class="text-red-500">*</span></label>
                <input v-model="form.baseUrl" type="text" class="text-input w-full" placeholder="例如：https://api.deepseek.com/v1"></div>
              <div><label class="form-label">API Key（留空保留原值）</label>
                <input v-model="form.apiKey" type="password" class="text-input w-full" placeholder="sk-..."></div>
              <div class="grid grid-cols-2 gap-3.5">
                <div><label class="form-label">优先级（越小越优先）</label>
                  <input v-model.number="form.priority" type="number" class="text-input w-full" min="1"></div>
                <div v-if="editingType === 'CHAT'"><label class="form-label">API 格式</label>
                  <select v-model="form.apiFormat" class="text-input w-full">
                    <option v-for="[val, label] in API_FORMATS" :key="val" :value="val">{{ label }}</option>
                  </select></div>
              </div>
              <div v-if="editingType === 'CHAT'"><label class="form-label">角色</label>
                <select v-model="form.role" class="text-input w-full">
                  <option value="NORMAL">NORMAL（常规）</option>
                  <option value="FALLBACK">FALLBACK（链尾兜底）</option>
                </select></div>
            </div>

            <!-- 高级选项 -->
            <div class="drawer-group-title mt-6">高级选项</div>
            <div class="space-y-3.5">
              <template v-if="editingType === 'CHAT'">
                <div><label class="form-label">上下文窗口</label>
                  <input v-model.number="form.contextWindow" type="number" class="text-input w-full" min="1024">
                  <div class="flex gap-1.5 mt-1.5">
                    <button v-for="[label, val] in CTX_CHIPS" :key="'c' + label" type="button"
                            class="h-6 px-2 rounded-md border text-[11.5px] transition"
                            :class="form.contextWindow === val
                              ? 'border-indigo-300 bg-indigo-50 text-indigo-600'
                              : 'border-slate-200 text-slate-500 hover:border-indigo-300 hover:text-indigo-600'"
                            @click="form.contextWindow = val">{{ label }}</button>
                  </div>
                </div>
                <div><label class="form-label">最长输出 tokens（留空不限制）</label>
                  <input v-model.number="form.maxOutputTokens" type="number" class="text-input w-full" min="0" placeholder="不限制">
                  <div class="flex gap-1.5 mt-1.5">
                    <button v-for="[label, val] in OUT_CHIPS" :key="'o' + label" type="button"
                            class="h-6 px-2 rounded-md border text-[11.5px] transition"
                            :class="form.maxOutputTokens === val
                              ? 'border-indigo-300 bg-indigo-50 text-indigo-600'
                              : 'border-slate-200 text-slate-500 hover:border-indigo-300 hover:text-indigo-600'"
                            @click="form.maxOutputTokens = val">{{ label }}</button>
                  </div>
                </div>
                <div class="grid grid-cols-2 gap-3.5">
                  <div><label class="form-label">成本档位</label>
                    <select v-model="form.costTier" class="text-input w-full">
                      <option value="LOW">LOW</option><option value="MID">MID</option><option value="HIGH">HIGH</option>
                    </select></div>
                  <div><label class="form-label">思考预算 tokens</label>
                    <input v-model.number="form.thinkingBudget" type="number" class="text-input w-full" min="0"></div>
                </div>
                <div class="grid grid-cols-2 gap-3.5 items-end">
                  <div><label class="form-label">多模态</label>
                    <label class="sw !mt-1"><input v-model="form.multimodal" type="checkbox"><i></i></label></div>
                  <div><label class="form-label">思考参数 JSON</label>
                    <input v-model="form.thinking" type="text" class="text-input w-full font-mono !text-[12px]" placeholder='{"enable_thinking":false}'></div>
                </div>
              </template>
              <template v-else-if="editingType === 'EMBED'">
                <div><label class="form-label">向量维度 dims（改后需重启）</label>
                  <input v-model.number="form.dims" type="number" class="text-input w-full" min="1"></div>
              </template>
              <p v-else class="text-[12px] text-slate-400 leading-relaxed">重排模型调用 {{ '{base}/rerank' }} 兼容协议（Jina / SiliconFlow / Cohere 通用），仅优先级最小者生效，驱动知识库检索融合精排。</p>
            </div>

            <label class="sw mt-5"><input v-model="form.enabled" type="checkbox"><i></i></label>
            <span class="text-[12.5px] text-slate-500 ml-2 align-middle">保存后立即启用并热生效</span>
          </div>
          <!-- 底部：测试连接 + 取消/保存 -->
          <div class="px-6 py-4 border-t border-slate-100 flex items-center gap-2 shrink-0 bg-white">
            <button v-if="editingId" class="btn-ghost inline-flex items-center gap-1.5 text-[12.5px]" :disabled="testingId === editingId" @click="testModel(rows.find(r => r.id === editingId)!)">
              <LoaderCircle v-if="testingId === editingId" class="w-3.5 h-3.5 animate-spin" />
              <Radar v-else class="w-3.5 h-3.5" /> 测试连接
            </button>
            <div class="ml-auto flex items-center gap-2">
              <button class="btn-ghost" @click="modalVisible = false">取消</button>
              <button class="btn-primary inline-flex items-center gap-1.5" :disabled="saving" @click="save">
                <LoaderCircle v-if="saving" class="w-3.5 h-3.5 animate-spin" />{{ editingId ? '保存' : '添加' }}
              </button>
            </div>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style>
.model-drawer { animation: modelDrawerIn .22s ease-out; }
@keyframes modelDrawerIn { from { transform: translateX(100%); } to { transform: translateX(0); } }
.drawer-group-title { display: flex; align-items: center; gap: 8px; font-size: 13px; font-weight: 700; color: #0f172a; margin-bottom: 12px; }
.drawer-group-title::before { content: ''; width: 3px; height: 14px; border-radius: 2px; background: #4f46e5; }
.type-chip { display: inline-flex; align-items: center; gap: 6px; height: 32px; padding: 0 14px; border-radius: 10px; border: 1px solid #e2e8f0; background: #fff; color: #475569; font-size: 12.5px; cursor: pointer; transition: .15s; }
.type-chip:hover { border-color: #a5b4fc; color: #4f46e5; }
.type-chip--active { border-color: #4f46e5; background: #eef2ff; color: #4f46e5; font-weight: 600; }
.type-chip--locked { cursor: not-allowed; opacity: .75; }
</style>
