<script setup>
import { computed, watchEffect } from 'vue'
import { store } from './store'
import ToastHost from './components/ToastHost.vue'
import UploadCards from './components/UploadCards.vue'
import OverviewView from './views/OverviewView.vue'
import ConversationsView from './views/ConversationsView.vue'
import FaqView from './views/FaqView.vue'
import KbView from './views/KbView.vue'
import ModelsView from './views/ModelsView.vue'

const VIEWS = { overview: OverviewView, conversations: ConversationsView, faq: FaqView, kb: KbView, models: ModelsView }
const VIEW_NAMES = { overview: '数据概览', conversations: '对话审计', faq: '问答管理', kb: '知识中心', models: '模型管理' }

const currentView = computed(() => VIEWS[store.view] || OverviewView)

// Thymeleaf 骨架（侧栏高亮 + 面包屑）由 Vue 侧同步状态
watchEffect(() => {
  const view = store.view
  document.querySelectorAll('#sideNav .nav-item').forEach(a =>
    a.classList.toggle('nav-active', a.dataset.view === view))
  const crumb = document.getElementById('breadcrumbCurrent')
  if (crumb) crumb.textContent = VIEW_NAMES[view] || view
})
</script>

<template>
  <ToastHost />
  <UploadCards />
  <component :is="currentView" />
</template>
