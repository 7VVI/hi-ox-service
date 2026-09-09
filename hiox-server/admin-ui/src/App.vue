<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watchEffect } from 'vue'
import { store } from '@/store'
import { VIEW_NAMES } from '@/store'
import ToastHost from '@/components/ToastHost.vue'
import UploadCards from '@/components/UploadCards.vue'
import OverviewView from '@/views/OverviewView.vue'
import ConversationsView from '@/views/ConversationsView.vue'
import FeedbackView from '@/views/FeedbackView.vue'
import FaqView from '@/views/FaqView.vue'
import KbView from '@/views/KbView.vue'
import ModelsView from '@/views/ModelsView.vue'
import SkillsView from '@/views/SkillsView.vue'
import PluginsView from '@/views/PluginsView.vue'

const VIEWS = {
  overview: OverviewView,
  conversations: ConversationsView,
  feedback: FeedbackView,
  faq: FaqView,
  kb: KbView,
  models: ModelsView,
  skills: SkillsView,
  plugins: PluginsView,
} as const

type ViewKey = keyof typeof VIEWS

const currentView = computed(() => VIEWS[store.view])

// 顶部栏「刷新」按钮：重挂载当前视图，重新触发其数据加载
const refreshTick = ref(0)
const onViewRefresh = () => { refreshTick.value++ }
onMounted(() => window.addEventListener('adminui:refresh', onViewRefresh))
onBeforeUnmount(() => window.removeEventListener('adminui:refresh', onViewRefresh))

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
  <component :is="currentView" :key="refreshTick" />
</template>
