<script setup lang="ts">
import { AlertTriangle, X } from 'lucide-vue-next'

defineProps<{
  visible: boolean
  message: string
  title?: string
  okText?: string
}>()

const emit = defineEmits<{
  cancel: []
  confirm: []
}>()
</script>

<template>
  <Teleport to="body">
    <div v-if="visible" class="fixed inset-0 z-[4400] bg-black/45 flex items-center justify-center p-4" @click.self="emit('cancel')">
      <div class="bg-white rounded-xl w-[400px] max-w-[92vw] overflow-hidden shadow-2xl anim-up">
        <div class="px-5 py-4 flex items-center">
          <div class="font-bold text-[15px]">{{ title || '删除确认' }}</div>
          <button class="toolbar-icon-btn ml-auto" title="关闭" @click="emit('cancel')"><X class="w-4 h-4" /></button>
        </div>
        <div class="px-5 pb-5 flex gap-3.5">
          <div class="w-10 h-10 rounded-xl bg-red-50 text-red-500 flex items-center justify-center shrink-0">
            <AlertTriangle class="w-5 h-5" />
          </div>
          <p class="text-[13px] text-slate-600 leading-relaxed whitespace-pre-line">{{ message }}</p>
        </div>
        <div class="px-5 py-4 border-t border-slate-100 flex justify-end gap-2">
          <button class="btn-ghost" @click="emit('cancel')">取消</button>
          <button class="btn-danger inline-flex items-center" @click="emit('confirm')">{{ okText || '确认删除' }}</button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
