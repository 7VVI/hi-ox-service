<script setup lang="ts">
import { computed, watchEffect } from 'vue'
import { store } from '@/store'
import { VIEW_NAMES } from '@/store'
import ToastHost from '@/components/ToastHost.vue'
import UploadCards from '@/components/UploadCards.vue'
import OverviewView from '@/views/OverviewView.vue'
import ConversationsView from '@/views/ConversationsView.vue'
import FaqView from '@/views/FaqView.vue'
import KbView from '@/views/KbView.vue'
import ModelsView from '@/views/ModelsView.vue'

const VIEWS = {
  overview: OverviewView,
  conversations: ConversationsView,
  faq: FaqView,
  kb: KbView,
  models: ModelsView,
} as const

type ViewKey = keyof typeof VIEWS

const currentView = computed(() => VIEWS[store.view])

// Thymeleaf 骨架（侧栏高亮 + 面包屑）由 Vue 侧同步状态
watchEffect(() => {
  const view = store.view
  document.querySelectorAll('#sideNav .nav-item').forEach(a =>
    a.classList.toggle('nav-active', (a as HTMLElement).dataset.view === view))
  const crumb = document.getElementById('breadcrumbCurrent')
  if (crumb) crumb.textContent = VIEW_NAMES[view] || view
})
</script>

<template>
  <ToastHost />
  <UploadCards />
  <component :is="currentView" />
</template>
