<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  AlertTriangle,
  ArrowRight,
  Bot,
  Clock,
  History,
  Loader2,
  OctagonAlert,
  Plus,
  Radio,
  RefreshCw,
  Search,
  Trash2,
} from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { deleteTrackerSession, listTrackerSessions } from '@/api/liveTracker'
import { ConfirmDialog } from '@/components/common'
import CreateSessionDialog from '@/components/live-tracker/CreateSessionDialog.vue'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import type { LiveTrackerSession, TrackerSourceType } from '@/types/liveTracker'

const route = useRoute()
const router = useRouter()

const sessions = ref<LiveTrackerSession[]>([])
const loading = ref(true)
const error = ref('')
const sourceFilter = ref<'all' | TrackerSourceType>('all')
const searchQuery = ref('')

const createOpen = ref(false)
const createInitialContestId = ref<number | null>(null)

const deleteTarget = ref<LiveTrackerSession | null>(null)
const deleteOpen = ref(false)
const deleting = ref(false)

const sourceFilterOptions = computed(() => {
  const counts: Record<'all' | TrackerSourceType, number> = {
    all: sessions.value.length,
    contest: 0,
    oj_direct: 0,
    rollcall_slot: 0,
  }
  for (const s of sessions.value) {
    counts[s.source_type] = (counts[s.source_type] ?? 0) + 1
  }
  return [
    { value: 'all' as const, label: '全部会话', count: counts.all },
    { value: 'contest' as const, label: '平台比赛', count: counts.contest },
    { value: 'oj_direct' as const, label: 'OJ 直连', count: counts.oj_direct },
    { value: 'rollcall_slot' as const, label: '滚榜槽位', count: counts.rollcall_slot },
  ]
})

const filteredSessions = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  return sessions.value.filter((s) => {
    if (sourceFilter.value !== 'all' && s.source_type !== sourceFilter.value) return false
    if (!q) return true
    return (
      s.title.toLowerCase().includes(q) ||
      `#${s.id}`.includes(q) ||
      (s.oj_contest_id || '').toLowerCase().includes(q) ||
      (s.bot_config?.default_group_id || '').includes(q) ||
      (s.bot_config?.test_group_id || '').includes(q)
    )
  })
})

function sourceMeta(s: LiveTrackerSession) {
  if (s.source_type === 'contest') {
    return {
      prefix: '[平台比赛]',
      badgeText: '平台比赛 · 自动同步榜单',
      className: 'bg-sky-500/15 text-sky-700 dark:text-sky-300',
      detail: s.contest_id ? `关联比赛 #${s.contest_id}` : '平台比赛',
    }
  }
  if (s.source_type === 'oj_direct') {
    return {
      prefix: `[OJ直连${s.oj_contest_id ? ` · ${s.oj_contest_id}` : ''}]`,
      badgeText: `OJ 直连${s.oj_contest_id ? ` (${s.oj_contest_id})` : ''}`,
      className: 'bg-blue-500/15 text-blue-700 dark:text-blue-300',
      detail: s.oj_contest_id ? `DOMjudge 比赛 ${s.oj_contest_id}` : 'OJ 直连',
    }
  }
  return {
    prefix: `[滚榜槽位 ${s.rollcall_slot ?? '?'}]`,
    badgeText: `滚榜槽位 #${s.rollcall_slot ?? '?'}`,
    className: 'bg-amber-500/15 text-amber-700 dark:text-amber-300',
    detail: `离线槽位 #${s.rollcall_slot ?? '?'}`,
  }
}

function statusMeta(s: LiveTrackerSession) {
  if (s.bot_config?.emergency_stopped) {
    return {
      text: '急停熔断',
      className: 'bg-destructive/15 text-destructive',
      kind: 'emergency' as const,
    }
  }
  if (s.mode === 'replay') {
    return {
      text: '历史时间轴回放',
      className: 'bg-violet-500/15 text-violet-700 dark:text-violet-300',
      kind: 'replay' as const,
    }
  }
  if (s.auto_refresh_enabled) {
    return {
      text: `自动轮询 ${s.auto_refresh_interval_sec}s`,
      className: 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300',
      kind: 'live_auto' as const,
    }
  }
  return {
    text: '实时手动模式',
    className: 'bg-muted text-muted-foreground',
    kind: 'live_manual' as const,
  }
}

function botSummary(s: LiveTrackerSession): string {
  const cfg = s.bot_config
  if (!cfg?.onebot_enabled) return 'QQ 推群未开启'
  if (s.mode === 'replay') {
    const group = (cfg.test_group_id || '').trim()
    const sendLabel = cfg.replay_send_mode === 'test_group_throttled' ? '演练推群中' : '仅本地静音'
    return group ? `测试群 ${group}（${sendLabel}）` : `未选测试群（${sendLabel}）`
  }
  const group = (cfg.default_group_id || '').trim()
  const routeCount = (cfg.room_group_routes ?? []).length
  const base = group ? `正式群 ${group}` : '未选正式群'
  return routeCount > 0 ? `${base} + ${routeCount} 条分机房路由` : base
}

function formatDateTime(iso: string | null | undefined): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return d.toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  })
}

async function loadSessions(handleQuery = false) {
  loading.value = true
  error.value = ''
  try {
    sessions.value = await listTrackerSessions()
    if (handleQuery) {
      const qContestId = route.query.contestId ? Number(route.query.contestId) : null
      if (qContestId && Number.isFinite(qContestId)) {
        const matched = sessions.value.find((s) => s.contest_id === qContestId)
        if (matched) {
          void router.replace(`/live-tracker/${matched.id}`)
          return
        }
        createInitialContestId.value = qContestId
        createOpen.value = true
        void router.replace({ path: '/live-tracker', query: {} })
      }
    }
  } catch (err) {
    const msg = (err as Error).message
    error.value = msg
    toast.error(`加载追踪会话失败：${msg}`)
  } finally {
    loading.value = false
  }
}

function enterSession(id: number) {
  void router.push(`/live-tracker/${id}`)
}

function openCreateDialog() {
  createInitialContestId.value = null
  createOpen.value = true
}

function onSessionCreated(s: LiveTrackerSession) {
  void router.push(`/live-tracker/${s.id}`)
}

function askDeleteSession(s: LiveTrackerSession) {
  deleteTarget.value = s
  deleteOpen.value = true
}

async function confirmDeleteSession() {
  if (!deleteTarget.value) return
  deleting.value = true
  try {
    const target = deleteTarget.value
    await deleteTrackerSession(target.id)
    toast.success(`已删除追踪会话「${target.title}」`)
    deleteOpen.value = false
    deleteTarget.value = null
    await loadSessions(false)
  } catch (err) {
    toast.error(`删除失败：${(err as Error).message}`)
  } finally {
    deleting.value = false
  }
}

onMounted(() => {
  void loadSessions(true)
})
</script>

<template>
  <div class="flex min-h-0 flex-1 flex-col gap-4">
    <!-- 顶栏：追踪会话主界面 -->
    <div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border bg-card px-4 py-3.5">
      <div class="flex min-w-0 items-center gap-3">
        <div class="flex size-10 shrink-0 items-center justify-center rounded-xl bg-primary/10 text-primary">
          <Radio class="size-5" />
        </div>
        <div class="min-w-0">
          <div class="flex flex-wrap items-center gap-2">
            <h1 class="truncate text-base font-semibold">实时追踪会话</h1>
            <span class="rounded-full bg-muted px-2 py-0.5 text-[11px] font-medium text-muted-foreground">
              共 {{ sessions.length }} 个会话
            </span>
          </div>
          <p class="text-xs text-muted-foreground">
            选择指定追踪会话进入独立工作台，会话内锁定操作目标、杜绝现场误切会话
          </p>
        </div>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <Button variant="outline" size="sm" class="h-8 text-xs" :disabled="loading" @click="loadSessions(false)">
          <RefreshCw class="mr-1 size-3.5" :class="loading && 'animate-spin'" />
          刷新列表
        </Button>
        <Button size="sm" class="h-8 text-xs" @click="openCreateDialog">
          <Plus class="mr-1 size-3.5" />
          新建追踪会话
        </Button>
      </div>
    </div>

    <!-- 筛选与搜索栏（有会话时显示） -->
    <div
      v-if="sessions.length > 0"
      class="flex flex-wrap items-center justify-between gap-2.5 rounded-xl border bg-card/70 px-3.5 py-2.5"
    >
      <div class="flex flex-wrap items-center gap-1.5">
        <button
          v-for="opt in sourceFilterOptions"
          :key="opt.value"
          type="button"
          class="inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1 text-xs font-medium transition-colors"
          :class="
            sourceFilter === opt.value
              ? 'bg-primary text-primary-foreground shadow-xs'
              : 'bg-muted/60 text-muted-foreground hover:bg-muted hover:text-foreground'
          "
          @click="sourceFilter = opt.value"
        >
          <span>{{ opt.label }}</span>
          <span
            class="rounded-full px-1.5 py-0.2 text-[10px]"
            :class="sourceFilter === opt.value ? 'bg-primary-foreground/20 text-primary-foreground' : 'bg-background text-muted-foreground'"
          >
            {{ opt.count }}
          </span>
        </button>
      </div>

      <div class="relative w-full sm:w-64">
        <Search class="pointer-events-none absolute left-2.5 top-1/2 size-3.5 -translate-y-1/2 text-muted-foreground" />
        <Input
          v-model="searchQuery"
          placeholder="搜索会话名 / ID / 群号..."
          class="h-8 pl-8 text-xs"
        />
      </div>
    </div>

    <!-- 加载中 -->
    <div
      v-if="loading && sessions.length === 0"
      class="flex flex-1 items-center justify-center gap-2 rounded-xl border bg-card/50 p-10 text-sm text-muted-foreground"
    >
      <Loader2 class="size-4 animate-spin" />
      <span>正在加载追踪会话...</span>
    </div>

    <!-- 加载错误 -->
    <div
      v-else-if="error && sessions.length === 0"
      class="flex flex-1 flex-col items-center justify-center gap-3 rounded-xl border border-destructive/30 bg-destructive/5 p-10 text-center"
    >
      <AlertTriangle class="size-7 text-destructive" />
      <h2 class="text-sm font-semibold text-destructive">加载追踪会话失败</h2>
      <p class="max-w-md text-xs text-muted-foreground">{{ error }}</p>
      <Button variant="outline" size="sm" @click="loadSessions(false)">重试</Button>
    </div>

    <!-- 空态引导 -->
    <div
      v-else-if="sessions.length === 0"
      class="flex flex-1 flex-col items-center justify-center gap-3 rounded-xl border border-dashed bg-card/50 p-10 text-center"
    >
      <div class="flex size-14 items-center justify-center rounded-2xl bg-primary/10 text-primary">
        <Radio class="size-7" />
      </div>
      <h2 class="text-base font-semibold">还没有实时追踪或演练会话</h2>
      <p class="max-w-lg text-xs text-muted-foreground">
        点击下方按钮即可优先选择「平台比赛」自动联动 2D 机房排座与实时榜单推群，也可复用「滚榜槽位」历史数据拖动时间轴演练，或通过「OJ 直连」快速接入任意 DOMjudge 比赛。
      </p>
      <Button size="sm" @click="openCreateDialog">
        <Plus class="mr-1.5 size-4" />
        立即创建追踪会话
      </Button>
    </div>

    <!-- 筛选后为空 -->
    <div
      v-else-if="filteredSessions.length === 0"
      class="flex flex-1 flex-col items-center justify-center gap-2 rounded-xl border border-dashed bg-card/50 p-10 text-center"
    >
      <p class="text-sm font-medium text-muted-foreground">没有符合筛选条件的追踪会话</p>
      <Button
        variant="outline"
        size="sm"
        @click="sourceFilter = 'all'; searchQuery = ''"
      >
        重置筛选
      </Button>
    </div>

    <!-- 会话卡片列表 -->
    <div v-else class="grid grid-cols-1 gap-4 md:grid-cols-2 xl:grid-cols-3">
      <div
        v-for="s in filteredSessions"
        :key="s.id"
        role="button"
        tabindex="0"
        class="group flex flex-col justify-between gap-3 rounded-xl border bg-card p-4 text-left transition-all hover:border-primary/60 hover:shadow-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        @click="enterSession(s.id)"
        @keydown.enter.self="enterSession(s.id)"
      >
        <div class="space-y-2.5">
          <!-- 标题与状态徽章 -->
          <div class="flex items-start justify-between gap-2">
            <div class="min-w-0 space-y-1">
              <div class="flex flex-wrap items-center gap-1.5">
                <span class="rounded bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground">
                  #{{ s.id }}
                </span>
                <span
                  class="rounded-full px-2 py-0.5 text-[11px] font-medium"
                  :class="sourceMeta(s).className"
                >
                  {{ sourceMeta(s).badgeText }}
                </span>
              </div>
              <h2 class="line-clamp-2 text-sm font-semibold leading-snug text-foreground group-hover:text-primary">
                {{ s.title }}
              </h2>
            </div>

            <span
              class="inline-flex shrink-0 items-center gap-1 rounded-full px-2 py-0.5 text-[11px] font-medium"
              :class="statusMeta(s).className"
            >
              <OctagonAlert v-if="statusMeta(s).kind === 'emergency'" class="size-3" />
              <History v-else-if="statusMeta(s).kind === 'replay'" class="size-3" />
              <span
                v-else-if="statusMeta(s).kind === 'live_auto'"
                class="size-1.5 animate-pulse rounded-full bg-emerald-500"
              />
              {{ statusMeta(s).text }}
            </span>
          </div>

          <!-- 关键概况 -->
          <div class="space-y-1.5 rounded-lg bg-muted/40 px-3 py-2 text-xs text-muted-foreground">
            <div class="flex items-center gap-1.5">
              <Bot class="size-3.5 shrink-0 text-primary/80" />
              <span class="truncate">{{ botSummary(s) }}</span>
            </div>
            <div class="flex items-center gap-1.5">
              <Clock class="size-3.5 shrink-0" />
              <span v-if="s.last_sync_at" class="truncate">
                最近同步：{{ formatDateTime(s.last_sync_at) }}
              </span>
              <span v-else class="truncate">尚未同步榜单数据</span>
            </div>
            <div
              v-if="s.last_attempt_ok === false && s.last_error"
              class="flex items-center gap-1.5 text-amber-700 dark:text-amber-300"
            >
              <AlertTriangle class="size-3.5 shrink-0" />
              <span class="truncate" :title="s.last_error">同步提示：{{ s.last_error }}</span>
            </div>
          </div>
        </div>

        <!-- 底部操作栏 -->
        <div class="flex items-center justify-between gap-2 border-t pt-3">
          <span class="font-mono text-[11px] text-muted-foreground">
            {{ sourceMeta(s).detail }}
          </span>
          <div class="flex items-center gap-1.5">
            <Button
              variant="ghost"
              size="icon"
              class="size-8 text-destructive hover:bg-destructive/10 hover:text-destructive"
              :aria-label="`删除会话 ${s.title}`"
              title="删除追踪会话"
              @click.stop="askDeleteSession(s)"
            >
              <Trash2 class="size-3.5" />
            </Button>
            <Button
              size="sm"
              class="h-8 gap-1 text-xs"
              @click.stop="enterSession(s.id)"
            >
              进入会话
              <ArrowRight class="size-3.5" />
            </Button>
          </div>
        </div>
      </div>
    </div>

    <!-- 新建会话弹窗 -->
    <CreateSessionDialog
      v-model:open="createOpen"
      :initial-contest-id="createInitialContestId"
      @created="onSessionCreated"
    />

    <!-- 删除二次确认 -->
    <ConfirmDialog
      v-model:open="deleteOpen"
      title="删除追踪会话"
      :description="`确认删除追踪会话「${deleteTarget?.title ?? ''}」？`"
      warning="该会话的派发任务记录、推送日志与值守志愿者绑定将被一并清理，此操作不可撤销。"
      danger-level="danger"
      confirm-text="确认删除"
      :loading="deleting"
      @confirm="confirmDeleteSession"
    />
  </div>
</template>
