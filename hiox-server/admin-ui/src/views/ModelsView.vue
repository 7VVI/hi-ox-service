<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  Bot, SquareDashed, Blend, Gauge, HeartCrack, Plus, Pencil,
  Trash2, Server, Info, Cpu, CircleCheck, CircleX, LoaderCircle,
} from 'lucide-vue-next'
import StatCard from '@/components/StatCard.vue'
import { api } from '@/api'
import { showToast } from '@/hooks/useToast'
import { store } from '@/store'

interface ModelRow {
  id: string
  configType: 'CHAT' | 'EMBED'
  name: string
  baseUrl: string
  apiKeyMasked?: string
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

/** 常用规格快捷选择（参考主流模型档位） */
const CTX_CHIPS: Array<[string, number]> = [
  ['32K', 32768], ['64K', 65536], ['128K', 131072], ['256K', 262144],
]
const OUT_CHIPS: Array<[string, number]> = [
  ['8K', 8192], ['16K', 16384], ['32K', 32768], ['64K', 65536],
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

const rows = ref<ModelRow[]>([])
const loading = ref(false)

const modalVisible = ref(false)
const modalTitle = ref('接入模型')
const editingId = ref<string | null>(null)
const editingType = ref<'CHAT' | 'EMBED'>('CHAT')
const saving = ref(false)
const form = ref({
  name: '', baseUrl: '', apiKey: '', priority: 100,
  contextWindow: 32768, maxOutputTokens: null as number | null,
  role: 'NORMAL', costTier: 'MID', multimodal: false,
  thinkingBudget: 4096, thinking: '', dims: 1024, enabled: true,
})

const enabledRows = computed(() => rows.value.filter(m => m.enabled))
const avgLatency = computed(() => {
  const lat = enabledRows.value.filter(m => m.latency).map(m => m.latency as number)
  return lat.length ? Math.round(lat.reduce((t, x) => t + x, 0) / lat.length) : 0
})
const errorCount = computed(() => rows.value.filter(m => m.status === 'error').length)

async function load(): Promise<void> {
  loading.value = true
  try {
    const [chat, embed] = await Promise.all([
      api('/admin/api/models/chat'),
      api('/admin/api/models/embed'),
    ])
    rows.value = [
      ...((chat || []) as ModelRow[]).map(m => ({ ...m, configType: 'CHAT' as const })),
      ...((embed || []) as ModelRow[]).map(m => ({ ...m, configType: 'EMBED' as const })),
    ]
  } catch (e) { showToast(`模型配置加载失败：${(e as Error).message}`, 'error') }
  finally { loading.value = false }
}

function openModal(type: 'CHAT' | 'EMBED'): void {
  editingId.value = null
  editingType.value = type
  modalTitle.value = type === 'CHAT' ? '新增对话模型' : '新增向量模型'
  form.value = {
    name: '', baseUrl: '', apiKey: '', priority: 100,
    contextWindow: 32768, maxOutputTokens: null,
    role: 'NORMAL', costTier: 'MID', multimodal: false,
    thinkingBudget: 4096, thinking: '', dims: 1024, enabled: true,
  }
  modalVisible.value = true
}

function editModal(m: ModelRow): void {
  editingId.value = m.id
  editingType.value = m.configType
  modalTitle.value = m.configType === 'CHAT' ? '编辑对话模型' : '编辑向量模型'
  let thinking = ''
  try {
    const cfg = typeof m.thinkingConfig === 'string' && m.thinkingConfig
      ? JSON.parse(m.thinkingConfig) : (m.thinkingConfig || {})
    thinking = Object.keys(cfg).length ? JSON.stringify(cfg) : ''
  } catch (ignore) { /* 配置解析失败按默认 */ }
  form.value = {
    name: m.name || '', baseUrl: m.baseUrl || '', apiKey: '',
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
    const path = editingType.value === 'CHAT' ? '/admin/api/models/chat' : '/admin/api/models/embed'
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
    <div class="grid grid-cols-1 sm:grid-cols-3 gap-5 shrink-0">
      <StatCard label="已接入模型" :value="rows.length" :icon="Cpu" bg="bg-indigo-50" fg="text-indigo-600"
                :trend="enabledRows.length + ' 个启用'" trend-up sub="对话 / 向量" />
      <StatCard label="平均响应延迟" :value="avgLatency + ' ms'" :icon="Gauge" bg="bg-sky-50" fg="text-sky-600"
                trend="-12ms" :trend-up="false" sub="基于在线模型" />
      <StatCard label="连接异常" :value="errorCount" :icon="HeartCrack" bg="bg-red-50" fg="text-red-500"
                :trend="errorCount ? '需处理' : '正常'" :trend-up="!errorCount" sub="检查密钥与端点" />
    </div>

    <div class="card-r flex-1 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex items-center gap-3 border-b border-slate-100">
        <div class="flex items-center gap-2 text-[13px] text-slate-600 font-medium"><Server class="w-4 h-4 text-slate-400" />模型服务列表</div>
        <div class="ml-auto flex items-center gap-2">
          <button class="btn-primary inline-flex items-center gap-1.5" @click="openModal('CHAT')"><Plus class="w-4 h-4" /> 新增对话模型</button>
          <button class="btn-primary inline-flex items-center gap-1.5" @click="openModal('EMBED')"><Plus class="w-4 h-4" /> 新增向量模型</button>
        </div>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th>类型</th><th>模型名称</th><th>Base URL</th><th>API Key</th><th>优先级</th><th>上下文</th><th>最长输出</th><th>角色</th><th>启用</th><th style="width:170px">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="m in rows" :key="m.id">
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
                <td class="font-mono text-[11px] text-slate-400 max-w-[220px] truncate">{{ m.baseUrl }}</td>
                <td class="font-mono text-[11px]">{{ m.apiKeyMasked || '-' }}</td>
                <td>{{ m.priority }}</td>
                <td>{{ m.contextWindow }}</td>
                <td>{{ m.maxOutputTokens ?? '不限' }}</td>
                <td><span class="so-tag so-tag--info">{{ m.role }}</span></td>
                <td><label class="sw"><input type="checkbox" :checked="m.enabled" @change="toggle(m, ($event.target as HTMLInputElement).checked)"><i></i></label></td>
                <td>
                  <div class="flex items-center gap-1.5">
                    <button class="btn-ghost !h-[26px] !px-2 !text-[12px] inline-flex items-center gap-1" @click="editModal(m)"><Pencil class="w-3 h-3" /> 编辑</button>
                    <button class="btn-danger-mini inline-flex items-center gap-1" @click="remove(m)"><Trash2 class="w-3 h-3" /></button>
                  </div>
                </td>
              </tr>
              <tr v-if="!rows.length"><td colspan="10" class="empty-tip">暂无模型配置</td></tr>
            </tbody>
          </table>
        </div>
      </div>
      <div class="px-5 py-3 text-[12px] text-slate-400 border-t border-slate-100 flex items-center gap-1.5">
        <Info class="w-3.5 h-3.5" />
        提示：向量模型仅一条生效（优先级最小者，dims 修改后需重启）；对话模型按优先级升序构成兜底链（FALLBACK 角色排链尾）。
      </div>
    </div>

    <!-- 接入/编辑模型弹窗 -->
    <Teleport to="body">
      <div v-if="modalVisible" class="fixed inset-0 z-[4200] bg-black/45 flex items-center justify-center p-4" @click.self="modalVisible = false">
        <div class="bg-white rounded-xl w-[640px] max-w-[94vw] max-h-[90vh] overflow-y-auto shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 flex items-center">
            <div class="font-bold text-[15px]">{{ modalTitle }}</div>
            <button class="toolbar-icon-btn ml-auto" @click="modalVisible = false"><CircleX class="w-4 h-4" /></button>
          </div>
          <div class="p-5 space-y-4">
            <div class="grid grid-cols-2 gap-4">
              <div><label class="form-label">模型名称 <span class="text-red-500">*</span></label>
                <input v-model="form.name" type="text" class="text-input w-full" placeholder="例如：qwen-max"></div>
              <div><label class="form-label">角色</label>
                <select v-model="form.role" class="text-input w-full">
                  <option value="NORMAL">NORMAL（常规）</option>
                  <option value="FALLBACK">FALLBACK（链尾兜底）</option>
                </select></div>
            </div>
            <div><label class="form-label">Base URL <span class="text-red-500">*</span></label>
              <input v-model="form.baseUrl" type="text" class="text-input w-full" placeholder="https://.../compatible-mode/v1"></div>
            <div><label class="form-label">API Key（留空保留原值）</label>
                <input v-model="form.apiKey" type="password" class="text-input w-full" placeholder="sk-..."></div>
            <div class="grid grid-cols-2 gap-4">
              <div><label class="form-label">优先级（越小越优先）</label>
                <input v-model.number="form.priority" type="number" class="text-input w-full" min="1"></div>
              <div>
                <label class="form-label">上下文窗口</label>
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
            </div>
            <div v-if="editingType === 'CHAT'" class="grid grid-cols-2 gap-4">
              <div>
                <label class="form-label">最长输出 tokens（留空不限制）</label>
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
              <div><label class="form-label">成本档位</label>
                <select v-model="form.costTier" class="text-input w-full">
                  <option value="LOW">LOW</option><option value="MID">MID</option><option value="HIGH">HIGH</option>
                </select></div>
              <div><label class="form-label">思考预算 tokens</label>
                <input v-model.number="form.thinkingBudget" type="number" class="text-input w-full" min="0"></div>
              <div><label class="form-label">多模态</label>
                <label class="sw !mt-1"><input v-model="form.multimodal" type="checkbox"><i></i></label></div>
              <div><label class="form-label">思考参数 JSON</label>
                <input v-model="form.thinking" type="text" class="text-input w-full font-mono !text-[12px]" placeholder='{"enable_thinking":false}'></div>
            </div>
            <div v-if="editingType === 'EMBED'" class="grid grid-cols-2 gap-4">
              <div><label class="form-label">向量维度 dims（改后需重启）</label>
                <input v-model.number="form.dims" type="number" class="text-input w-full" min="1"></div>
            </div>
            <div class="flex items-center gap-3">
              <label class="sw"><input v-model="form.enabled" type="checkbox"><i></i></label>
              <span class="text-[13px] text-slate-500">接入后立即启用</span>
            </div>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2">
            <button class="btn-ghost" @click="modalVisible = false">取消</button>
            <button class="btn-primary inline-flex items-center gap-1.5" :disabled="saving" @click="save">
              <LoaderCircle v-if="saving" class="w-3.5 h-3.5 animate-spin" />保存
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>
