<script setup lang="ts">
import { FileUp, X } from 'lucide-vue-next'
import { useUploadCards } from '../hooks/useUploadCards'

const state = useUploadCards()

function remove(id: number): void {
  const i = state.cards.findIndex(c => c.id === id)
  if (i >= 0) state.cards.splice(i, 1)
}
</script>

<template>
  <div class="fixed bottom-5 right-5 z-[5000] w-[340px] space-y-2">
    <div v-for="c in state.cards" :key="c.id" class="up-card">
      <div class="flex items-center gap-2">
        <FileUp class="w-4 h-4 text-[#1677ff] flex-shrink-0" />
        <span class="text-[13px] font-medium truncate flex-1">{{ c.name }}</span>
        <button class="text-slate-400 hover:text-slate-600 leading-none" @click="remove(c.id)">
          <X class="w-3.5 h-3.5" />
        </button>
      </div>
      <div class="mt-2 h-1.5 bg-slate-200 rounded-full overflow-hidden">
        <div
          class="h-full rounded-full transition-all duration-200"
          :class="c.failed ? 'bg-red-500' : c.done ? 'bg-emerald-500' : 'bg-blue-500'"
          :style="{ width: c.progress + '%' }"
        ></div>
      </div>
      <div class="mt-1 text-[11px]" :class="c.failed ? 'text-red-500' : c.done ? 'text-emerald-500' : 'text-slate-500'">
        {{ c.status }}
      </div>
    </div>
  </div>
</template>
