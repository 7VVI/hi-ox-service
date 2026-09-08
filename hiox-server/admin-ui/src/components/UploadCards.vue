<script setup>
import { FileUp, X, CircleCheck, CircleX } from 'lucide-vue-next'
import { store } from '../store'
</script>

<template>
  <div id="uploadToasts" class="fixed bottom-5 right-5 z-[5000] w-[340px] space-y-2">
    <div v-for="c in store.uploadCards" :key="c.id" class="up-card">
      <div class="flex items-center gap-2">
        <FileUp class="w-4 h-4 text-[#1677ff] flex-shrink-0" />
        <span class="text-[13px] font-medium truncate flex-1">{{ c.name }}</span>
        <button class="text-[#bfbfbf] hover:text-[#595959] leading-none" @click="store.uploadCards.splice(store.uploadCards.indexOf(c), 1)">
          <X class="w-3.5 h-3.5" />
        </button>
      </div>
      <div class="mt-2 h-1.5 bg-[#f0f0f0] rounded-full overflow-hidden">
        <div class="h-full rounded-full transition-all duration-200"
             :class="c.failed ? 'bg-[#ff4d4f]' : c.done ? 'bg-[#52c41a]' : 'bg-[#1677ff]'"
             :style="{ width: c.progress + '%' }"></div>
      </div>
      <div class="mt-1 text-[11px]" :class="c.failed ? 'text-[#ff4d4f]' : c.done ? 'text-[#52c41a]' : 'text-[#8c8c8c]'">{{ c.status }}</div>
    </div>
  </div>
</template>
