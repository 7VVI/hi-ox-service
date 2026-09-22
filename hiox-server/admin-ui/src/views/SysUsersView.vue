<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { Plus, Pencil, Trash2, Search as SearchIcon, RotateCcw, Users } from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import PageSizeSelect from '@/components/PageSizeSelect.vue'
import { api } from '@/api'
import { showToast } from '@/hooks/useToast'

interface SysUserRow {
  id: number
  username: string
  nickname: string
  enabled: boolean
  createdAt: string | null
}

const PAGE_SIZES = [10, 20, 30, 50]
const rows = ref<SysUserRow[]>([])
/** 内置管理员：系统保留账号，前端禁用全部操作（后端同步拒绝）。 */
const isBuiltin = (u: SysUserRow): boolean => u.username === 'admin'
const total = ref<string | number>('-')
const page = ref(1)
const pageSize = ref(20)
const hasMore = ref(false)
const loading = ref(false)
const search = ref('')
const enabledFilter = ref<'ALL' | 'ON' | 'OFF'>('ALL')

/** 抽屉表单 */
const drawerVisible = ref(false)
const editingId = ref<number | null>(null)
const saving = ref(false)
const form = ref({ username: '', password: '', nickname: '', enabled: true })

async function load(p = 1): Promise<void> {
  p = Math.max(1, Number(p) || 1)
  loading.value = true
  try {
    const enabled = enabledFilter.value === 'ALL' ? '' : String(enabledFilter.value === 'ON')
    const d = await api(`/admin/api/users?query=${encodeURIComponent(search.value.trim())}&enabled=${enabled}&page=${p}&size=${pageSize.value}`)
    rows.value = d.items || []
    total.value = d.total < 0 ? '不可用' : d.total
    page.value = d.page ?? p
    hasMore.value = rows.value.length >= pageSize.value
      && (d.total == null || d.total < 0 || page.value * pageSize.value < d.total)
  } catch (e) { showToast((e as Error).message, 'error') }
  finally { loading.value = false }
}

function resetSearch(): void {
  search.value = ''
  enabledFilter.value = 'ALL'
  load(1)
}

function openCreate(): void {
  editingId.value = null
  form.value = { username: '', password: '', nickname: '', enabled: true }
  drawerVisible.value = true
}

function openEdit(u: SysUserRow): void {
  editingId.value = u.id
  form.value = { username: u.username, password: '', nickname: u.nickname, enabled: u.enabled }
  drawerVisible.value = true
}

async function save(): Promise<void> {
  const f = form.value
  if (!editingId.value && !f.username.trim()) { showToast('用户名不能为空', 'error'); return }
  if (!editingId.value && f.password.length < 6) { showToast('密码至少 6 位', 'error'); return }
  if (editingId.value && f.password && f.password.length < 6) { showToast('密码至少 6 位', 'error'); return }
  saving.value = true
  try {
    const body = {
      username: f.username.trim(), password: f.password,
      nickname: f.nickname.trim(), enabled: f.enabled,
    }
    if (editingId.value) {
      const d = await api('/admin/api/users/' + editingId.value, {
        method: 'PUT', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      })
      showToast(`用户 ${d.username} 已更新`, 'success')
    } else {
      const d = await api('/admin/api/users', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      })
      showToast(`用户 ${d.username} 已创建`, 'success')
    }
    drawerVisible.value = false
    load(page.value)
  } catch (e) { showToast((e as Error).message, 'error') }
  finally { saving.value = false }
}

async function toggle(u: SysUserRow, enabled: boolean): Promise<void> {
  try {
    await api('/admin/api/users/' + u.id, {
      method: 'PUT', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ nickname: u.nickname, enabled }),
    })
    showToast(enabled ? `已启用 ${u.username}` : `已停用 ${u.username}`, enabled ? 'success' : 'warn')
    load(page.value)
  } catch (e) { showToast((e as Error).message, 'error') }
}

async function remove(u: SysUserRow): Promise<void> {
  if (!confirm(`确定删除用户 ${u.username}？删除后无法登录。`)) return
  try {
    await api('/admin/api/users/' + u.id, { method: 'DELETE' })
    showToast(`用户 ${u.username} 已删除`, 'success')
    load(page.value)
  } catch (e) { showToast((e as Error).message, 'error') }
}

onMounted(() => load(1))
</script>

<template>
  <div class="flex-1 flex flex-col gap-4 overflow-hidden p-6 min-h-0">
    <!-- 搜索条件 -->
    <div class="card-r shrink-0 px-5 py-3 flex flex-wrap items-center gap-3">
      <SearchBox v-model="search" placeholder="搜索用户名 / 显示名" @enter="load(1)" />
      <div class="flex items-center gap-2">
        <span class="text-[12px] text-slate-500 shrink-0">状态</span>
        <select v-model="enabledFilter" class="text-input filter-select" @change="load(1)">
          <option value="ALL">全部</option>
          <option value="ON">已启用</option>
          <option value="OFF">已停用</option>
        </select>
      </div>
      <button class="btn-soft inline-flex items-center gap-1.5" @click="load(1)"><SearchIcon class="w-3.5 h-3.5" /> 搜索</button>
      <button class="btn-ghost inline-flex items-center gap-1.5" @click="resetSearch"><RotateCcw class="w-3.5 h-3.5" /> 重置</button>
      <button class="btn-primary inline-flex items-center gap-1.5 ml-auto" @click="openCreate"><Plus class="w-4 h-4" /> 添加用户</button>
    </div>

    <!-- 用户列表 -->
    <div class="card-r flex-1 min-h-0 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex flex-wrap items-center gap-3 border-b border-slate-100 shrink-0">
        <div class="flex items-center gap-2 text-[15px] font-bold text-slate-800">
          <Users class="w-4 h-4 text-indigo-500" /> 用户管理
        </div>
        <span class="text-[12px] text-slate-400">管理台登录账号（sa-token），支持增删改查与启停</span>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th>用户名</th><th>显示名</th><th>启用</th><th>创建时间</th><th style="width:120px;text-align:center">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="u in rows" :key="u.id">
                <td>
                  <div class="font-medium text-slate-700">{{ u.username }}<span v-if="isBuiltin(u)" class="pill pill-blue ml-1.5" title="系统内置账号，不可修改或删除">内置</span></div>
                </td>
                <td class="text-slate-500">{{ u.nickname || '—' }}</td>
                <td><label class="sw" :title="isBuiltin(u) ? '内置账号不可操作' : ''"><input type="checkbox" :checked="u.enabled" :disabled="isBuiltin(u)" @change="toggle(u, ($event.target as HTMLInputElement).checked)"><i></i></label></td>
                <td class="text-slate-400 text-[12px] whitespace-nowrap">{{ u.createdAt || '-' }}</td>
                <td>
                  <div class="flex items-center justify-center gap-1">
                    <button class="icon-act" title="编辑" :disabled="isBuiltin(u)" :style="{ opacity: isBuiltin(u) ? .3 : 1, cursor: isBuiltin(u) ? 'not-allowed' : 'pointer' }" @click="openEdit(u)"><Pencil class="w-3.5 h-3.5" /></button>
                    <button class="icon-act icon-act--danger" title="删除" :disabled="isBuiltin(u)" :style="{ opacity: isBuiltin(u) ? .3 : 1, cursor: isBuiltin(u) ? 'not-allowed' : 'pointer' }" @click="remove(u)"><Trash2 class="w-3.5 h-3.5" /></button>
                  </div>
                </td>
              </tr>
              <tr v-if="!rows.length"><td colspan="5" class="empty-tip">暂无用户</td></tr>
            </tbody>
          </table>
        </div>
      </div>
      <!-- 分页 -->
      <div class="px-5 py-2.5 border-t border-slate-100 flex items-center justify-between shrink-0">
        <span class="text-[12px] text-slate-400">共 <b class="text-slate-600">{{ total }}</b> 条记录</span>
        <div class="flex items-center gap-1.5">
          <button class="toolbar-icon-btn" title="上一页" :disabled="page <= 1" :style="{ opacity: page <= 1 ? .35 : 1 }" @click="load(page - 1)">‹</button>
          <span class="text-xs text-slate-400">第 <b class="text-slate-600">{{ page }}</b> 页</span>
          <button class="toolbar-icon-btn" title="下一页" :disabled="!hasMore" :style="{ opacity: hasMore ? 1 : .35 }" @click="load(page + 1)">›</button>
          <PageSizeSelect v-model="pageSize" :options="PAGE_SIZES" class="ml-1" @change="load(1)" />
        </div>
      </div>
    </div>

    <!-- 添加/编辑用户抽屉 -->
    <Teleport to="body">
      <div v-if="drawerVisible" class="fixed inset-0 z-[4200]">
        <div class="absolute inset-0 bg-black/45" @click="drawerVisible = false"></div>
        <div class="model-drawer absolute right-0 top-0 h-full w-[440px] max-w-[95vw] bg-white shadow-2xl flex flex-col">
          <div class="px-6 pt-5 pb-4 border-b border-slate-100 shrink-0">
            <div class="flex items-center gap-3">
              <div class="w-10 h-10 rounded-xl bg-indigo-50 text-indigo-600 flex items-center justify-center shrink-0">
                <Users class="w-5 h-5" />
              </div>
              <div class="min-w-0">
                <div class="font-bold text-[15px] text-slate-800">{{ editingId ? '编辑用户' : '添加用户' }}</div>
                <div class="text-[12px] text-slate-400 mt-0.5">管理台登录账号（密码 BCrypt 加密存储）</div>
              </div>
              <button class="toolbar-icon-btn ml-auto" @click="drawerVisible = false">✕</button>
            </div>
          </div>
          <div class="flex-1 overflow-y-auto px-6 py-4">
            <div class="drawer-group-title">账号信息</div>
            <div class="space-y-3.5">
              <div><label class="form-label">用户名 <span class="text-red-500">*</span></label>
                <input v-model="form.username" type="text" class="text-input w-full"
                       placeholder="登录名，例如 ops-admin" :disabled="!!editingId">
                <p v-if="editingId" class="text-[11px] text-slate-400 mt-1">用户名创建后不可修改</p>
              </div>
              <div><label class="form-label">{{ editingId ? '重置密码（留空 = 不修改）' : '密码' }} <span v-if="!editingId" class="text-red-500">*</span></label>
                <input v-model="form.password" type="password" class="text-input w-full" placeholder="至少 6 位"></div>
              <div><label class="form-label">显示名</label>
                <input v-model="form.nickname" type="text" class="text-input w-full" placeholder="界面展示名称，留空同用户名"></div>
              <div class="flex items-center gap-3">
                <label class="sw"><input v-model="form.enabled" type="checkbox"><i></i></label>
                <span class="text-[12.5px] text-slate-500">启用账号（停用后该用户无法登录）</span>
              </div>
            </div>
          </div>
          <div class="px-6 py-4 border-t border-slate-100 flex justify-end gap-2 shrink-0 bg-white">
            <button class="btn-ghost" @click="drawerVisible = false">取消</button>
            <button class="btn-primary inline-flex items-center gap-1.5" :disabled="saving" @click="save">
              {{ editingId ? '保存' : '添加' }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style>
.drawer-group-title { display: flex; align-items: center; gap: 8px; font-size: 13px; font-weight: 700; color: #0f172a; margin-bottom: 12px; }
.drawer-group-title::before { content: ''; width: 3px; height: 14px; border-radius: 2px; background: #4f46e5; }
.model-drawer { animation: modelDrawerIn .22s ease-out; }
@keyframes modelDrawerIn { from { transform: translateX(100%); } to { transform: translateX(0); } }
</style>
