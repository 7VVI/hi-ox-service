<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ChevronDown } from 'lucide-vue-next'

const props = defineProps<{ modelValue: number; options: number[] }>()
const emit = defineEmits<{ 'update:modelValue': [v: number]; change: [] }>()

const open = ref(false)
const wrap = ref<HTMLElement | null>(null)

function choose(v: number): void {
  open.value = false
  if (v === props.modelValue) return
  emit('update:modelValue', v)
  emit('change')
}

function onDocMouseDown(ev: MouseEvent): void {
  if (wrap.value && !wrap.value.contains(ev.target as Node)) open.value = false
}
onMounted(() => document.addEventListener('mousedown', onDocMouseDown))
onBeforeUnmount(() => document.removeEventListener('mousedown', onDocMouseDown))
</script>

<template>
  <div ref="wrap" class="relative">
    <button type="button" class="ps-box" :class="{ open }" title="每页条数" @click="open = !open">
      {{ modelValue }}条/页
      <ChevronDown class="ps-chev" :class="{ 'ps-rotate': open }" />
    </button>
    <!-- 分页条在页面底部，向上展开 -->
    <ul v-if="open" class="ps-pop">
      <li v-for="s in options" :key="s" class="ps-opt" :class="{ 'ps-active': s === modelValue }" @click="choose(s)">{{ s }}条/页</li>
    </ul>
  </div>
</template>
