<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { Search as SearchIcon, RotateCcw, Power, PowerOff } from 'lucide-vue-next'
import SearchBox from '@/components/SearchBox.vue'
import { api } from '@/api'
import { showToast } from '@/hooks/useToast'
import type { PluginRow } from '@/types'

const search = ref('')
const rows = ref<PluginRow[]>([])
const loading = ref(false)

/** 按插件 ID / 扩展点 / 渠道本地过滤 */
const filtered = computed(() => {
  const q = search.value.trim().toLowerCase()
  return rows.value.filter(p =>
    !q || p.pluginId.toLowerCase().includes(q)
    || p.extensionPoint.toLowerCase().includes(q)
    || p.channel.toLowerCase().includes(q))
})

async function load(): Promise<void> {
  loading.value = true
  try {
    const list = await api('/admin/plugins')
    rows.value = (Array.isArray(list) ? list : []).map((p: any) => ({
      pluginId: String(p.pluginId ?? ''),
      extensionPoint: String(p.extensionPoint ?? ''),
      priority: Number(p.priority ?? 0),
      channel: String(p.channel ?? ''),
      enabled: !!p.enabled,
    }))
  } catch (e) { showToast(`插件列表加载失败：${(e as Error).message}`, 'error') }
  finally { loading.value = false }
}

/** 启用/停用切换（404 = 插件不存在） */
async function toggle(p: PluginRow): Promise<void> {
  const action = p.enabled ? 'disable' : 'enable'
  try {
    const r = await api(`/admin/plugins/${encodeURIComponent(p.pluginId)}/${action}`, { method: 'POST' })
    p.enabled = !!r.enabled
    showToast(`插件「${p.pluginId}」已${p.enabled ? '启用' : '停用'}`, 'success')
  } catch (e) { showToast(`操作失败：${(e as Error).message}`, 'error') }
}

function resetSearch(): void {
  search.value = ''
}

onMounted(load)
</script>

<template>
  <div class="flex-1 flex flex-col gap-4 overflow-hidden p-6">
    <!-- 搜索条件卡片 -->
    <div class="card-r shrink-0 px-5 py-3 flex flex-wrap items-center gap-3">
      <SearchBox v-model="search" placeholder="搜索插件 ID / 扩展点 / 渠道" />
      <button class="btn-soft inline-flex items-center gap-1.5"><SearchIcon class="w-3.5 h-3.5" /> 搜索</button>
      <button class="btn-ghost inline-flex items-center gap-1.5" @click="resetSearch()"><RotateCcw class="w-3.5 h-3.5" /> 重置</button>
      <span class="ml-auto text-[12px] text-slate-400">共 <b class="text-slate-600">{{ filtered.length }}</b> 个插件</span>
    </div>

    <!-- 表格卡片：标题栏（菜单名） -->
    <div class="card-r flex-1 flex flex-col overflow-hidden">
      <div class="px-5 py-3 flex flex-wrap items-center gap-3 border-b border-slate-100 shrink-0">
        <h1 class="text-[15px] font-bold text-slate-800">插件</h1>
        <span class="text-[12px] text-slate-400">Agent 扩展插件的全局启停管理，停用后立即对新一轮对话生效</span>
      </div>
      <div class="flex-1 overflow-y-auto">
        <div class="table-wrap tbl-center" :class="{ 'tbl-loading': loading }">
          <table>
            <thead><tr>
              <th class="cell-left" style="width:30%">插件 ID</th><th style="width:22%">扩展点</th><th style="width:10%">优先级</th><th style="width:12%">渠道</th><th style="width:12%">状态</th><th style="width:80px">操作</th>
            </tr></thead>
            <tbody>
              <tr v-for="p in filtered" :key="p.pluginId">
                <td class="cell-left font-medium text-slate-700">{{ p.pluginId }}</td>
                <td><span class="so-tag so-tag--blue">{{ p.extensionPoint }}</span></td>
                <td>{{ p.priority }}</td>
                <td><span class="so-tag so-tag--cyan">{{ p.channel || '-' }}</span></td>
                <td>
                  <span class="pill" :class="p.enabled ? 'pill-green' : 'pill-slate'">{{ p.enabled ? '已启用' : '已停用' }}</span>
                </td>
                <td>
                  <button class="icon-act" :class="{ 'icon-act--danger': p.enabled }" :title="p.enabled ? '停用' : '启用'" @click="toggle(p)">
                    <PowerOff v-if="p.enabled" class="w-3.5 h-3.5" />
                    <Power v-else class="w-3.5 h-3.5" />
                  </button>
                </td>
              </tr>
              <tr v-if="!filtered.length"><td colspan="6" class="empty-tip">暂无插件数据</td></tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>
  </div>
</template>
