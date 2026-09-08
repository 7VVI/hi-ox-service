<script setup lang="ts">
import { AlertCircle, CheckCircle2, Info, X } from 'lucide-vue-next'
import { useToastState } from '../hooks/useToast'

const ICONS = {
  error: { comp: AlertCircle, color: '#ff4d4f' },
  success: { comp: CheckCircle2, color: '#52c41a' },
  info: { comp: Info, color: '#1677ff' },
  warn: { comp: AlertCircle, color: '#faad14' },
} as const

const state = useToastState()
</script>

<template>
  <div class="fixed top-5 right-5 z-[6000] w-[320px] space-y-2.5">
    <div v-for="t in state.toasts" :key="t.id" class="toast">
      <component
        :is="(ICONS[t.type] || ICONS.info).comp"
        class="w-4 h-4 shrink-0"
        :style="{ color: (ICONS[t.type] || ICONS.info).color }"
      />
      <span class="flex-1 leading-relaxed">{{ t.msg }}</span>
      <button
        class="text-slate-300 hover:text-slate-500 leading-none"
        @click="state.toasts.splice(state.toasts.indexOf(t), 1)"
      >
        <X class="w-3.5 h-3.5" />
      </button>
    </div>
  </div>
</template>
