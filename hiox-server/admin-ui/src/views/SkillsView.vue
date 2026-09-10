<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Search as SearchIcon, RotateCcw, Plus, Pencil, Trash2, Eye, X, FileText, LoaderCircle, FileArchive, FolderUp } from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import ConfirmDialog from '@/components/ConfirmDialog.vue'
import { api, uploadXhr } from '@/api'
import { showToast } from '@/hooks/useToast'
import type { SkillDetail, SkillRow } from '@/types'

const search = ref('')
const rows = ref<SkillRow[]>([])
const loading = ref(false)

const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  return rows.value.filter(s =>
    !q || s.name.toLowerCase().includes(q) || (s.description || '').toLowerCase().includes(q))
})

async function load(): Promise<void> {
  loading.value = true
  try {
    const d = await api('/admin/api/skills')
    rows.value = (Array.isArray(d) ? d : []) as SkillRow[]
  } catch (e) { showToast(`SKILL 列表加载失败：${(e as Error).message}`, 'error') }
  finally { loading.value = false }
}

/* ---------- 查看详情 ---------- */
const viewVisible = ref(false)
const viewData = ref<SkillDetail | null>(null)
const viewLoading = ref(false)

/** 启停切换：禁用后新会话技能目录过滤；老会话触发时引擎层跳过加载。 */
async function toggleEnabled(s: SkillRow, enabled: boolean): Promise<void> {
  try {
    await api('/admin/api/skills/' + encodeURIComponent(s.name) + '/enabled?enabled=' + enabled, { method: 'POST' })
    s.enabled = enabled
    showToast(enabled ? `已启用「${s.name}」`
      : `已禁用「${s.name}」（新会话目录已过滤，老会话触发时自动跳过）`, 'success')
  } catch (e) {
    s.enabled = !enabled
    showToast(`操作失败：${(e as Error).message}`, 'error')
  }
}

async function openView(s: SkillRow): Promise<void> {
  viewVisible.value = true
  viewLoading.value = true
  viewData.value = null
  try {
    viewData.value = await api('/admin/api/skills/' + encodeURIComponent(s.name))
  } catch (e) { showToast(`加载失败：${(e as Error).message}`, 'error') }
  finally { viewLoading.value = false }
}

/* ---------- 新建 / 编辑 ---------- */
const editVisible = ref(false)
const editTitle = ref('新建 Skill')
const editForm = ref({ name: '', description: '', body: '' })
const saving = ref(false)
/** 新建方式：表单填写 / ZIP 上传 */
const createMode = ref<'form' | 'zip'>('form')
const zipFile = ref<File | null>(null)
const zipInput = ref<HTMLInputElement | null>(null)

function openNew(): void {
  editTitle.value = '新建 Skill'
  createMode.value = 'form'
  editForm.value = { name: '', description: '', body: '' }
  zipFile.value = null
  editVisible.value = true
}

function openEdit(s: SkillRow): void {
  editTitle.value = '编辑 Skill'
  createMode.value = 'form'
  editForm.value = { name: s.name, description: s.description || '', body: '' }
  editVisible.value = true
  // 异步拉取原文，剥掉 frontmatter 后正文进编辑器
  api('/admin/api/skills/' + encodeURIComponent(s.name))
    .then((d: SkillDetail) => { editForm.value.body = stripFrontmatter(d.body || '') })
    .catch((e: Error) => showToast(`加载正文失败：${e.message}`, 'error'))
}

function onZipPick(e: Event): void {
  const input = e.target as HTMLInputElement
  zipFile.value = input.files?.[0] || null
  input.value = ''
}

/** SKILL.md 原文 → 正文（去掉开头 --- frontmatter --- 块）。 */
function stripFrontmatter(raw: string): string {
  const lines = raw.split('\n')
  if (!lines.length || lines[0].trim() !== '---') return raw
  const idx = lines.findIndex((l, i) => i > 0 && l.trim() === '---')
  return idx > 0 ? lines.slice(idx + 1).join('\n').replace(/^\n+/, '') : raw
}

async function save(): Promise<void> {
  // ZIP 上传创建
  if (createMode.value === 'zip') {
    if (!zipFile.value) { showToast('请选择 .zip 压缩包', 'error'); return }
    saving.value = true
    try {
      const fd = new FormData()
      fd.append('file', zipFile.value)
      const env = await uploadXhr('/admin/api/skills/upload', fd)
      const payload = (env && env.data !== undefined) ? env.data : env
      const name = payload?.name || zipFile.value.name.replace(/\.zip$/i, '')
      showToast(`已通过压缩包创建 Skill「${name}」`, 'success')
      editVisible.value = false
      load()
    } catch (e) { showToast(`上传失败：${(e as Error).message}`, 'error') }
    finally { saving.value = false }
    return
  }
  // 表单创建/编辑
  const name = editForm.value.name.trim()
  const description = editForm.value.description.trim()
  if (!name) { showToast('名称必填（仅字母/数字/下划线/中划线）', 'error'); return }
  if (!description) { showToast('描述必填', 'error'); return }
  saving.value = true
  try {
    await api('/admin/api/skills', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, description, body: editForm.value.body }),
    })
    showToast(editTitle.value.startsWith('编辑') ? '已保存' : '已创建', 'success')
    editVisible.value = false
    load()
  } catch (e) { showToast(`保存失败：${(e as Error).message}`, 'error') }
  finally { saving.value = false }
}

/* ---------- 删除 ---------- */
const confirmVisible = ref(false)
const confirmMessage = ref('')
let confirmAction: (() => void) | null = null

function askDelete(s: SkillRow): void {
  confirmMessage.value = `确认删除 Skill「${s.name}」？\n技能目录及其全部文件将被移除。`
  confirmAction = async () => {
    try {
      await api('/admin/api/skills/' + encodeURIComponent(s.name), { method: 'DELETE' })
      showToast('已删除', 'success')
      load()
    } catch (e) { showToast(`删除失败：${(e as Error).message}`, 'error') }
  }
  confirmVisible.value = true
}

function onConfirm(): void {
  confirmVisible.value = false
  const action = confirmAction
  confirmAction = null
  action?.()
}

onMounted(load)
</script>

<template>
  <div class="flex-1 flex flex-col gap-4 overflow-hidden p-6">
    <!-- 搜索条件卡片 -->
    <div class="card-r shrink-0 px-5 py-3 flex flex-wrap items-center gap-3">
      <SearchBox v-model="search" placeholder="搜索 Skill 名称 / 描述" />
      <button class="btn-soft inline-flex items-center gap-1.5"><SearchIcon class="w-3.5 h-3.5" /> 搜索</button>
      <button class="btn-ghost inline-flex items-center gap-1.5" @click="search = ''"><RotateCcw class="w-3.5 h-3.5" /> 重置</button>
      <span class="ml-auto text-[12px] text-slate-400">共 <b class="text-slate-600">{{ filtered.length }}</b> 个 Skill</span>
    </div>

    <!-- 表格卡片：标题栏（菜单名 + 新建按钮） -->
    <div class="card-r flex-1 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex flex-wrap items-center gap-3 border-b border-slate-100 shrink-0">
        <h1 class="text-[15px] font-bold text-slate-800">SKILL</h1>
        <span class="text-[12px] text-slate-400 hidden lg:inline">在线维护 skills 目录下的技能，保存/删除即时热重载生效</span>
        <button class="btn-primary inline-flex items-center gap-1.5 ml-auto" @click="openNew()"><Plus class="w-4 h-4" /> 新建 Skill</button>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap tbl-center" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th class="cell-left" style="width:22%">名称</th><th class="cell-left" style="width:42%">描述</th><th style="width:10%">文件数</th><th style="width:90px">状态</th><th style="width:120px;text-align:center">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="s in filtered" :key="s.name">
                <td class="cell-left font-medium text-slate-700">{{ s.name }}</td>
                <td class="cell-left text-slate-500"><div class="max-w-[560px] line-clamp-1">{{ s.description || '-' }}</div></td>
                <td>{{ s.fileCount }}</td>
                <td>
                  <label class="sw" :title="s.enabled ? '当前已启用' : '当前已禁用（新会话不可见）'">
                    <input type="checkbox" :checked="s.enabled" @change="toggleEnabled(s, ($event.target as HTMLInputElement).checked)">
                    <i></i>
                  </label>
                </td>
                <td>
                  <div class="flex items-center justify-center gap-1">
                    <button class="icon-act" title="查看" @click="openView(s)"><Eye class="w-3.5 h-3.5" /></button>
                    <button class="icon-act" title="编辑" @click="openEdit(s)"><Pencil class="w-3.5 h-3.5" /></button>
                    <button class="icon-act icon-act--danger" title="删除" @click="askDelete(s)"><Trash2 class="w-3.5 h-3.5" /></button>
                  </div>
                </td>
              </tr>
              <tr v-if="!filtered.length"><td colspan="5" class="empty-tip">暂无 Skill，点击「新建 Skill」创建</td></tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <!-- 查看弹窗：SKILL.md 原文 + 文件清单 -->
    <Teleport to="body">
      <div v-if="viewVisible" class="fixed inset-0 z-[4200] bg-black/45 flex items-center justify-center p-4" @click.self="viewVisible = false">
        <div class="bg-white rounded-xl w-[760px] max-w-[94vw] h-[82vh] flex flex-col overflow-hidden shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 flex items-center gap-3 shrink-0">
            <div class="font-bold text-[15px] shrink-0 whitespace-nowrap" :title="viewData?.name">{{ viewData?.name || '加载中…' }}</div>
            <span class="text-[12px] text-slate-400 flex-1 min-w-0 truncate" :title="viewData?.description">{{ viewData?.description }}</span>
            <button class="toolbar-icon-btn ml-auto shrink-0" @click="viewVisible = false"><X class="w-4 h-4" /></button>
          </div>
          <div class="flex-1 overflow-y-auto px-5 py-4">
            <div v-if="viewLoading" class="empty-tip">加载中…</div>
            <template v-else-if="viewData">
              <div class="text-[12px] text-slate-400 mb-2 flex items-center gap-2">
                <FileText class="w-3.5 h-3.5" /> SKILL.md 原文 {{ viewData.files.length }} 个文件
              </div>
              <pre class="bg-slate-50 border border-slate-200 rounded-lg p-4 text-[12px] leading-relaxed text-slate-700 whitespace-pre-wrap font-mono max-h-[52vh] overflow-y-auto">{{ viewData.body || '（空）' }}</pre>
              <div class="mt-3 flex flex-wrap gap-2">
                <span v-for="f in viewData.files" :key="f.name"
                      class="text-[11px] text-slate-500 bg-slate-100 rounded px-2 py-1 font-mono">{{ f.name }} · {{ f.size >= 1024 ? (f.size / 1024).toFixed(1) + ' KB' : f.size + ' B' }}</span>
              </div>
            </template>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- 新建/编辑弹窗 -->
    <Teleport to="body">
      <div v-if="editVisible" class="fixed inset-0 z-[4200] bg-black/45 flex items-center justify-center p-4" @click.self="editVisible = false">
        <div class="bg-white rounded-xl w-[680px] max-w-[94vw] max-h-[90vh] flex flex-col overflow-hidden shadow-2xl">
          <div class="px-5 py-4 border-b border-slate-100 flex items-center shrink-0">
            <div class="font-bold text-[15px]">{{ editTitle }}</div>
            <button class="toolbar-icon-btn ml-auto" @click="editVisible = false"><X class="w-4 h-4" /></button>
          </div>
          <div class="flex-1 overflow-y-auto p-5 space-y-4">
            <!-- 新建时可选：表单 或 ZIP 上传（编辑恒为表单） -->
            <div v-if="editTitle.startsWith('新建')" class="flex items-center gap-1 bg-slate-100 rounded-lg p-1 w-fit">
              <button type="button" class="h-8 px-3.5 rounded-md text-[12.5px] transition" :class="createMode === 'form' ? 'bg-white text-indigo-600 font-medium shadow-sm' : 'text-slate-500 hover:text-slate-700'" @click="createMode = 'form'">表单创建</button>
              <button type="button" class="h-8 px-3.5 rounded-md text-[12.5px] transition" :class="createMode === 'zip' ? 'bg-white text-indigo-600 font-medium shadow-sm' : 'text-slate-500 hover:text-slate-700'" @click="createMode = 'zip'">ZIP 上传</button>
            </div>

            <template v-if="createMode === 'form'">
            <div class="grid grid-cols-2 gap-4">
              <div><label class="form-label">名称 <span class="text-red-500">*</span></label>
                <input v-model="editForm.name" type="text" class="text-input w-full" maxlength="64" placeholder="如：after-sales（字母/数字/下划线/中划线）" :disabled="editTitle.startsWith('编辑')"></div>
              <div><label class="form-label">描述 <span class="text-red-500">*</span></label>
                <input v-model="editForm.description" type="text" class="text-input w-full" maxlength="256" placeholder="一句话说明技能用途"></div>
            </div>
            <div><label class="form-label">操作指引（Markdown 正文）</label>
              <textarea v-model="editForm.body" rows="12" class="form-area text-input !h-auto w-full font-mono" placeholder="技能详细步骤、约束与示例…"></textarea></div>
            <p class="text-[12px] text-slate-400">保存时自动生成 SKILL.md frontmatter（name/description），并热重载技能注册表；仅编辑正文时同样生效。</p>
            </template>

            <!-- ZIP 上传方式 -->
            <template v-else>
              <div class="border-2 border-dashed border-slate-200 rounded-xl p-8 flex flex-col items-center gap-3">
                <input ref="zipInput" type="file" class="hidden" accept=".zip" @change="onZipPick">
                <div class="w-12 h-12 rounded-xl bg-indigo-50 text-indigo-500 flex items-center justify-center"><FileArchive class="w-6 h-6" /></div>
                <p class="text-[13px] text-slate-500">{{ zipFile ? zipFile.name + '（' + (zipFile.size / 1024).toFixed(1) + ' KB）' : '选择 SKILL 压缩包（.zip）' }}</p>
                <button type="button" class="btn-primary inline-flex items-center gap-1.5" @click="zipInput?.click()"><FolderUp class="w-4 h-4" /> 选择文件</button>
              </div>
              <p class="text-[12px] text-slate-400 leading-relaxed">压缩包根目录（或唯一顶层目录）需包含 <b>SKILL.md</b>，技能名取 frontmatter 的 name；上传同名技能将整体覆盖，包内附带参考文档会一并入库，保存后即时热重载生效。</p>
            </template>
          </div>
          <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2 shrink-0">
            <button class="btn-ghost" @click="editVisible = false">取消</button>
            <button class="btn-primary inline-flex items-center gap-1.5" :disabled="saving" @click="save">
              <LoaderCircle v-if="saving" class="w-3.5 h-3.5 animate-spin" /> {{ editTitle.startsWith('编辑') ? '保存' : '创建' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>

    <!-- 删除确认 -->
    <ConfirmDialog :visible="confirmVisible" :message="confirmMessage" @cancel="confirmVisible = false" @confirm="onConfirm" />
  </div>
</template>