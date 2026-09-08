<script setup>
import { Search } from 'lucide-vue-next'

// 统一搜索输入框：图标内嵌于容器，不再依赖 absolute + 左侧 padding，
// 避免图标与文字重叠（pl-9 会被 .text-input 自定义 padding 覆盖）
defineProps({
  modelValue: String,
  placeholder: String,
  width: { type: String, default: '280px' },
})
const emit = defineEmits(['update:modelValue', 'enter'])
</script>

<template>
  <div class="flex items-center gap-2 bg-white border border-slate-300 rounded-[6px] px-2.5 transition-colors focus-within:border-[#1677ff]"
       :style="{ width }">
    <Search class="w-4 h-4 text-slate-400 shrink-0" />
    <input
      :value="modelValue"
      :placeholder="placeholder"
      type="text"
      class="w-full h-9 bg-transparent outline-none text-[13px] text-slate-700 placeholder:text-slate-400"
      @input="emit('update:modelValue', $event.target.value)"
      @keydown.enter="emit('enter')"
    >
  </div>
</template>
