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
  <div
    class="flex items-center gap-2 bg-white border border-slate-300 rounded-md px-2.5 transition-colors focus-within:border-[#1677ff]"
    :style="{ width }"
  >
    <Search class="w-4 h-4 text-slate-400 shrink-0" />
    <input
      :value="modelValue"
      :placeholder="placeholder"
      type="text"
      class="w-full h-9 bg-transparent outline-none text-[13px] text-slate-700 placeholder:text-slate-400"
      @input="onInput"
      @keydown.enter="emit('enter')"
    />
  </div>
</template>
