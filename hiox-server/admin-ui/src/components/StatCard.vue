<script setup lang="ts">
import { TrendingDown, TrendingUp } from 'lucide-vue-next'

defineProps<{
  label: string
  value: string | number
  icon: object
  bg: string
  fg: string
  trend?: string
  trendUp?: boolean
  sub?: string
}>()
</script>

<template>
  <div class="card-r p-5 anim-up">
    <div class="flex items-start justify-between">
      <div>
        <p class="text-xs text-slate-400">{{ label }}</p>
        <p class="text-[26px] font-bold text-slate-800 mt-2 leading-none">{{ value }}</p>
      </div>
      <div class="w-11 h-11 rounded-xl flex items-center justify-center" :class="[bg, fg]">
        <component :is="icon" class="w-5 h-5" />
      </div>
    </div>
    <div class="mt-3.5 flex items-center gap-2 text-[11px]">
      <span v-if="trend" class="pill" :class="trendUp ? 'pill-green' : 'pill-red'">
        <component :is="trendUp ? TrendingUp : TrendingDown" class="w-3 h-3" />{{ trend }}
      </span>
      <span class="text-slate-400">{{ sub }}</span>
    </div>
  </div>
</template>
