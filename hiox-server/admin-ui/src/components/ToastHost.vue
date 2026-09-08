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
  <!-- 顶部栏下方水平居中（相对 main 主区域绝对定位，top 60px = 48px 顶栏 + 12px 间距） -->
  <div class="absolute left-1/2 top-[60px] -translate-x-1/2 z-[6000] flex w-max max-w-[80vw] flex-col items-center gap-2.5">
    <div v-for="t in state.toasts" :key="t.id" class="toast" :class="`toast--${t.type}`">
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
