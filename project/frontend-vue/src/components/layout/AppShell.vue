<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { Component } from 'vue'
import { useRoute } from 'vue-router'
import {
  Award,
  ClipboardList,
  Dices,
  FileText,
  FolderOpen,
  LayoutDashboard,
  ListOrdered,
  Monitor,
  Radar,
  Radio,
  Settings,
  Trophy,
  Wrench,
} from 'lucide-vue-next'

import SidebarNav, { type NavGroup } from './SidebarNav.vue'
import Topbar from './Topbar.vue'

const STORAGE_KEY = 'nekovisi-sidebar-collapsed'

const route = useRoute()
const collapsed = ref(false)
const mobileOpen = ref(false)

function onKeydown(e: KeyboardEvent) {
  if (e.key === 'Escape' && mobileOpen.value) {
    mobileOpen.value = false
  }
}

onMounted(() => {
  collapsed.value =
    localStorage.getItem(STORAGE_KEY) === '1' || window.innerWidth < 1280
  window.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
})

watch(collapsed, (v) => {
  localStorage.setItem(STORAGE_KEY, v ? '1' : '0')
})

// 路由切换时自动收起移动端抽屉导航
watch(
  () => route.fullPath,
  () => {
    mobileOpen.value = false
  },
)

const navGroups: NavGroup[] = [
  {
    label: '主菜单',
    items: [
      { to: '/', label: '首页', icon: LayoutDashboard as Component },
      { to: '/contests', label: '比赛管理', icon: Trophy as Component },
      { to: '/registration', label: '报名管理', icon: ClipboardList as Component },
      { to: '/rooms', label: '机房管理', icon: Monitor as Component },
      { to: '/accounts', label: 'OJ 概览', icon: Radar as Component },
      { to: '/files', label: '资料管理', icon: FolderOpen as Component },
    ],
  },
  {
    label: '工具',
    items: [
      { to: '/templates', label: '模板管理', icon: FileText as Component },
      { to: '/tools', label: '工具中心', icon: Wrench as Component },
    ],
  },
  {
    label: '功能',
    items: [
      { to: '/lottery', label: '抽奖', icon: Dices as Component },
      { to: '/award', label: '颁奖', icon: Award as Component },
      { to: '/rollcall', label: '滚榜', icon: ListOrdered as Component },
      { to: '/live-tracker', label: '实时追踪', icon: Radio as Component },
    ],
  },
  {
    label: '设置',
    items: [{ to: '/settings/oj', label: 'OJ 配置', icon: Settings as Component }],
  },
]
</script>

<template>
  <div class="relative flex h-full overflow-hidden bg-background">
    <!-- 键盘跳过导航链接（WCAG 2.2 AA） -->
    <a
      href="#main-content"
      class="sr-only focus:not-sr-only focus:fixed focus:left-3 focus:top-3 focus:z-50 focus:rounded-md focus:bg-primary focus:px-3 focus:py-2 focus:text-xs focus:font-medium focus:text-primary-foreground focus:shadow-md"
    >
      跳到主内容
    </a>

    <!-- 移动端抽屉遮罩 -->
    <div
      v-if="mobileOpen"
      class="fixed inset-0 z-30 bg-foreground/30 backdrop-blur-[1px] md:hidden"
      aria-hidden="true"
      @click="mobileOpen = false"
    />

    <SidebarNav
      :collapsed="collapsed"
      :mobile-open="mobileOpen"
      :groups="navGroups"
      @close-mobile="mobileOpen = false"
    />

    <div class="flex min-w-0 flex-1 flex-col">
      <Topbar
        :collapsed="collapsed"
        :mobile-open="mobileOpen"
        @toggle-collapsed="collapsed = !collapsed"
        @toggle-mobile="mobileOpen = !mobileOpen"
      />
      <main
        id="main-content"
        tabindex="-1"
        data-scroll-main
        class="min-h-0 flex-1 overflow-auto focus:outline-none"
      >
        <div class="mx-auto flex h-full w-full max-w-[1440px] flex-col gap-6 p-4 sm:p-6">
          <slot />
        </div>
      </main>
    </div>
  </div>
</template>
