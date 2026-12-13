import { createRouter, createWebHistory } from 'vue-router'
import type { RouteRecordRaw } from 'vue-router'

import { setUnauthorizedHandler } from '@/api/http'
import DefaultLayout from '@/layouts/DefaultLayout.vue'
import { useAuthStore } from '@/stores/auth'

const routes: RouteRecordRaw[] = [
  {
    path: '/login',
    name: 'login',
    component: () => import('@/views/LoginView.vue'),
    meta: { public: true, title: '登录' },
  },
  {
    path: '/',
    component: DefaultLayout,
    children: [
      {
        path: '',
        name: 'home',
        component: () => import('@/views/HomeView.vue'),
        meta: { title: '首页' },
      },
      // ── Phase 1 已迁移页面 ─────────────────────────────────
      {
        path: 'rooms',
        name: 'rooms',
        component: () => import('@/views/RoomsView.vue'),
        meta: { title: '机房管理', group: '主菜单' },
      },
      {
        path: 'templates',
        name: 'templates',
        component: () => import('@/views/TemplatesView.vue'),
        meta: { title: '模板管理', group: '工具' },
      },
      {
        path: 'accounts',
        name: 'accounts',
        component: () => import('@/views/OjOverviewView.vue'),
        meta: { title: 'OJ 概览', group: '主菜单' },
      },
      {
        path: 'settings/oj',
        name: 'settings-oj',
        component: () => import('@/views/OjSettingsView.vue'),
        meta: { title: 'OJ 配置', group: '设置' },
      },
      // ── Phase 2b 已迁移页面 ────────────────────────────────
      {
        path: 'contests',
        name: 'contests',
        component: () => import('@/views/ContestListView.vue'),
        meta: { title: '比赛管理', group: '主菜单' },
      },
      {
        path: 'contests/:contestId',
        name: 'contest-detail',
        component: () => import('@/views/ContestDetailView.vue'),
        meta: { title: '比赛详情', group: '主菜单' },
      },
      // ── 未迁移页面：占位壳（06 Phase 0：全量注册，保证导航可点） ──
      {
        path: 'registration',
        name: 'registration',
        component: () => import('@/views/RegistrationView.vue'),
        meta: { title: '报名管理', group: '主菜单' },
      },
      {
        path: 'registration/:formId',
        name: 'registration-detail',
        component: () => import('@/views/RegistrationView.vue'),
        meta: { title: '报名详情', group: '主菜单' },
      },
      // ── Phase 3 已迁移页面 ────────────────────────────────────
      {
        path: 'files',
        name: 'files',
        component: () => import('@/views/FilesView.vue'),
        meta: { title: '资料管理', group: '主菜单' },
      },
      {
        path: 'tools',
        name: 'tools',
        component: () => import('@/views/ToolsIndexView.vue'),
        meta: { title: '工具中心', group: '工具' },
      },
      {
        path: 'award',
        name: 'award',
        component: () => import('@/views/AwardPickerView.vue'),
        meta: { title: '颁奖', group: '功能' },
      },
      {
        path: 'rollcall',
        name: 'rollcall-setup',
        component: () => import('@/views/RollcallSetupView.vue'),
        meta: { title: '滚榜', group: '功能' },
      },
      {
        path: 'live-tracker',
        name: 'live-tracker',
        component: () => import('@/views/LiveTrackerListView.vue'),
        meta: { title: '实时追踪', group: '功能' },
      },
      {
        path: 'live-tracker/:sessionId',
        name: 'live-tracker-detail',
        component: () => import('@/views/LiveTrackerView.vue'),
        meta: { title: '实时追踪工作台', group: '功能' },
      },
    ],
  },
  // 滚榜播放台：设置页「开始滚榜」新标签页打开，独立全屏、无导航。
  // 所有控制都在设置页（/rollcall），这里只渲染 + 执行来自设置页的远程命令。
  {
    path: '/rc-play',
    name: 'rollcall-play',
    component: () => import('@/views/RollcallPlayView.vue'),
    // fullscreen（而非 public）：投屏页常在另一台机器/另一个浏览器打开，
    // 也常是已登录态的浏览器 —— 两个方向都要放行，见守卫注释。
    // 数据本身仍由后端 API 的鉴权决定。
    meta: { title: '滚榜播放', fullscreen: true },
  },
  // ── Phase 3 全屏页（独立于 AppShell，完整视口） ───────────────
  {
    path: '/tools/:toolId',
    name: 'tool-detail',
    component: () => import('@/views/ToolView.vue'),
    meta: { title: '工具', group: '工具' },
  },
  {
    path: '/lottery',
    name: 'lottery',
    component: () => import('@/views/LotteryView.vue'),
    meta: { title: '抽奖', group: '功能' },
  },
  {
    path: '/award/:contestId',
    name: 'award-slideshow',
    component: () => import('@/views/AwardView.vue'),
    meta: { title: '颁奖', group: '功能' },
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/',
  },
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
})

// 业务请求 401 统一处理：清空会话并跳转登录（保留来源路径，登录后回跳）
setUnauthorizedHandler(() => {
  const auth = useAuthStore()
  auth.clearSession()

  const current = router.currentRoute.value
  if (current.meta.public) return
  void router.replace({ path: '/login', query: { redirect: current.fullPath } })
})

// 路由守卫：- 受保护路由：未登录先尝试 fetchMe() 恢复会话，仍失败则重定向 /login（带 redirect）
// - 公开路由：已登录（含通过 fetchMe 恢复的会话）访问 /login 重定向 /
//
// ⚠️ meta.fullscreen（如 /rc-play 滚榜播放台）**两个方向都放行**：
//   · 未登录可进 —— 投屏大屏常是另一台机器/另一个浏览器，不该被登录挡住
//   · 已登录也进 —— 原设计里「已登录访问 public 路由 → 重定向 /」，
//     而投屏大屏往往就是开着登录态的浏览器，一进去就被弹回首页，
//     画面变成导航栏（实测：URL 变 /、播放台 DOM 为空）。
router.beforeEach(async (to) => {
  const auth = useAuthStore()

  // 投屏/全屏页：登录与否都直接放行
  if (to.meta.fullscreen) return true

  if (to.meta.public) {
    if (auth.isAuthenticated) return { path: '/' }
    const user = await auth.fetchMe()
    if (user) return { path: '/' }
    return true
  }

  if (auth.isAuthenticated) return true
  try {
    const user = await auth.fetchMe()
    if (user) return true
    // 401 → 明确未登录，重定向登录页
    return { path: '/login', query: { redirect: to.fullPath } }
  } catch {
    // 网络错误/5xx：不误判未登录，放行导航（页面自行处理错误）（审查 B1）
    return true
  }
})

router.afterEach((to) => {
  const title = to.meta.title as string | undefined
  document.title = title ? `${title} · Nekovisi 平台` : 'Nekovisi 平台'
})

export default router
