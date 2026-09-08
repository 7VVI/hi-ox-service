<script setup lang="ts">
import { Search } from 'lucide-vue-next'

// 统一搜索输入框：图标内嵌于 flex 容器，不依赖 absolute + 左侧 padding，
// 避免 .text-input 自定义 padding 覆盖 utility 导致图标与文字重叠
defineProps<{
  modelValue: string
  placeholder?: string
  width?: string
}>()

const emit = defineEmits<{
  'update:modelValue': [value: string]
  enter: []
}>()

function onInput(e: Event): void {
  emit('update:modelValue', (e.target as HTMLInputElement).value)
}
</script>

<template>
  <!-- 默认 240×32（高度与创建时间范围选择器 .dr-box 一致） -->
  <div
    class="flex items-center gap-1.5 bg-white border border-slate-300 rounded-lg px-2.5 h-8 transition-colors focus-within:border-[#1677ff]"
    :style="{ width: width || '240px' }"
  >
    <Search class="w-3.5 h-3.5 text-slate-400 shrink-0" />
    <input
      :value="modelValue"
      :placeholder="placeholder"
      type="text"
      class="w-full h-full bg-transparent outline-none text-[12px] text-slate-700 placeholder:text-slate-400"
      @input="onInput"
      @keydown.enter="emit('enter')"
    />
  </div>
</template>
