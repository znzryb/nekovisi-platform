<script setup lang="ts">
// 榜单工具栏（05 §8.6）：拉取/刷新（Mock 开关）+ 导出 Excel + 恢复上次成功 + 数据源徽标 + 生命周期后台自动更新
import { computed } from 'vue'
import { AlertTriangle, Clock, Download, Radio, RefreshCw } from 'lucide-vue-next'

import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import { Switch } from '@/components/ui/switch'
import type {
  ScoreboardAutoRefreshStatus,
  ScoreboardLatestStoreMeta,
  ScoreboardSource,
} from '@/types/contest'

const props = defineProps<{
  isFetching: boolean
  isExporting: boolean
  hasScoreboard: boolean
  mockMode: boolean
  scoreboardSource: ScoreboardSource
  hasLastGood: boolean
  isRestoring: boolean
  archived?: boolean
  autoRefresh?: ScoreboardAutoRefreshStatus | null
  autoRefreshDisabled?: boolean
  updatingAutoRefresh?: boolean
  latestStore?: ScoreboardLatestStoreMeta | null
  hasNewerLatestStore?: boolean
}>()

const emit = defineEmits<{
  fetch: []
  export: []
  toggleMock: [checked: boolean]
  restoreLastGood: []
  updateAutoRefresh: [payload: { enabled: boolean; interval_sec: number }]
  loadLatestStore: []
}>()

const sourceStatus: Partial<Record<ScoreboardSource, { text: string; variant: 'info' | 'warning' }>> = {
  last_good: { text: '当前显示：上次成功滚榜数据', variant: 'info' },
  draft: { text: '当前显示：新拉取数据（启动成功后保存）', variant: 'warning' },
  latest: { text: '当前显示：持久化最新榜单', variant: 'info' },
  mock: { text: '当前显示：Mock 临时数据（不保存）', variant: 'warning' },
  archived: { text: '当前显示：已归档终榜（离线档案）', variant: 'info' },
}

const INTERVAL_PRESETS = [15, 30, 60, 120]

const currentEnabled = computed(() => Boolean(props.autoRefresh?.enabled))
const currentIntervalSec = computed(() => props.autoRefresh?.interval_sec || 30)

const intervalOptions = computed(() => {
  const cur = currentIntervalSec.value
  if (INTERVAL_PRESETS.includes(cur)) return INTERVAL_PRESETS
  return [...INTERVAL_PRESETS, cur].sort((a, b) => a - b)
})

function formatShortTime(iso: string | null | undefined): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

function formatAutoStopReason(reason: string): string {
  const map: Record<string, string> = {
    contest_status_finished: '比赛已结束，自动更新已停止',
    contest_finished: '比赛已结束，自动更新已停止',
    contest_archived: '比赛已归档，自动更新已停止',
    contest_archiving: '比赛归档中，自动更新已停止',
    contest_finalized: 'OJ 终榜已审定，自动更新已停止',
    contest_ended_no_pending: 'OJ 比赛已结束且无未判提交，自动更新已停止',
    oj_finalized: 'OJ 终榜已审定，自动更新已停止',
    oj_ended: 'OJ 比赛已结束且无未判提交，自动更新已停止',
    oj_ended_no_pending: 'OJ 比赛已结束且无未判提交，自动更新已停止',
    no_oj: '未关联 OJ，自动更新已停止',
  }
  if (map[reason]) return map[reason]
  if (/[\u4e00-\u9fa5]/.test(reason)) return reason
  return '比赛已结束或已审定，自动更新已停止'
}

function formatStoreSource(src: string | null | undefined): string {
  const map: Record<string, string> = {
    oj_live: '实时拉取',
    manual_refresh: '手动刷新',
    scoreboard_fetch: '榜单拉取',
    auto_refresh: '后台自动同步',
    live_tracker: '实时追踪同步',
    rollcall_sync: '滚榜同步',
    resolver_last_good: '滚榜缓存（上次成功）',
    resolver_draft: '滚榜缓存（草稿）',
    resolver_cache: '滚榜缓存',
    archived: '归档终榜',
  }
  return (src && map[src]) || '本地存储'
}

function handleToggleAutoRefresh(checked: boolean) {
  emit('updateAutoRefresh', {
    enabled: checked,
    interval_sec: currentIntervalSec.value,
  })
}

function handleIntervalChange(e: Event) {
  const val = Number((e.target as HTMLSelectElement).value) || 30
  emit('updateAutoRefresh', {
    enabled: currentEnabled.value,
    interval_sec: val,
  })
}
</script>

<template>
  <div class="space-y-2.5">
    <!-- 主操作栏 -->
    <div class="flex shrink-0 flex-wrap items-center gap-3">
      <Button v-if="!archived" :disabled="isFetching" class="min-w-[140px]" @click="emit('fetch')">
        <RefreshCw :class="['mr-2 size-4', isFetching && 'animate-spin']" />
        {{ isFetching ? '生成中...' : mockMode ? '生成 Mock 数据' : '拉取榜单' }}
      </Button>
      <Button variant="outline" :disabled="isExporting || !hasScoreboard" @click="emit('export')">
        <Download class="mr-2 size-4" />
        导出 Excel
      </Button>
      <Button
        v-if="!archived && hasLastGood && scoreboardSource !== 'last_good'"
        variant="outline"
        :disabled="isRestoring"
        @click="emit('restoreLastGood')"
      >
        {{ isRestoring ? '恢复中...' : '恢复上次成功数据' }}
      </Button>
      <label v-if="!archived" class="ml-2 flex cursor-pointer items-center gap-1.5 text-sm">
        <Checkbox
          :model-value="mockMode"
          @update:model-value="(v: boolean | 'indeterminate') => emit('toggleMock', v === true)"
        />
        Mock 测试
      </label>
      <Badge v-if="sourceStatus[scoreboardSource]" :variant="sourceStatus[scoreboardSource]!.variant">
        {{ sourceStatus[scoreboardSource]!.text }}
      </Badge>
      <span v-if="!archived && mockMode" class="text-xs text-warning">使用随机生成的模拟数据</span>
    </div>

    <!-- 后台自动更新 & 独立持久化快照状态条（非归档且已关联 OJ 时显示） -->
    <div
      v-if="!archived"
      class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-border/80 bg-muted/25 px-3 py-2 text-xs"
    >
      <div class="flex flex-wrap items-center gap-2.5">
        <div
          class="flex items-center gap-2"
          :title="autoRefreshDisabled ? '已结束的比赛不可开启后台自动更新，请使用手动刷新' : undefined"
        >
          <Switch
            :model-value="currentEnabled"
            :disabled="updatingAutoRefresh || autoRefreshDisabled"
            aria-label="后台自动更新"
            @update:model-value="handleToggleAutoRefresh(Boolean($event))"
          />
          <span class="font-medium" :class="autoRefreshDisabled ? 'text-muted-foreground' : 'text-foreground'">
            后台自动更新
          </span>
        </div>

        <label
          class="flex items-center gap-1.5 text-muted-foreground"
          :title="autoRefreshDisabled ? '已结束的比赛不可开启后台自动更新，请使用手动刷新' : undefined"
        >
          <Clock class="size-3.5" />
          <select
            :value="currentIntervalSec"
            :disabled="updatingAutoRefresh || autoRefreshDisabled"
            aria-label="自动更新间隔"
            class="h-7 rounded-md border border-input bg-background px-2 text-xs text-foreground disabled:cursor-not-allowed disabled:opacity-50"
            @change="handleIntervalChange"
          >
            <option v-for="sec in intervalOptions" :key="sec" :value="sec">
              每 {{ sec }}s
            </option>
          </select>
        </label>

        <!-- 委派给实时追踪 -->
        <span
          v-if="autoRefresh?.delegated_to_live_tracker"
          class="inline-flex items-center gap-1 rounded-full bg-sky-500/15 px-2 py-0.5 text-[11px] font-medium text-sky-700 dark:text-sky-300"
        >
          <Radio class="size-3" />
          由实时追踪自动同步
        </span>

        <!-- 终态自动停止原因 -->
        <span
          v-else-if="!currentEnabled && autoRefresh?.auto_stopped_reason"
          class="rounded-full bg-muted px-2 py-0.5 text-[11px] text-muted-foreground"
        >
          {{ formatAutoStopReason(autoRefresh.auto_stopped_reason) }}
        </span>

        <!-- 运行中状态 -->
        <span
          v-else-if="currentEnabled"
          class="rounded-full bg-emerald-500/15 px-2 py-0.5 text-[11px] font-medium text-emerald-700 dark:text-emerald-300"
        >
          运行中
          <template v-if="autoRefresh?.last_attempt_at">
            · 上次 {{ formatShortTime(autoRefresh.last_attempt_at) }}
          </template>
        </span>

        <!-- 最近静默拉取失败提醒 -->
        <span
          v-if="autoRefresh?.last_error"
          class="inline-flex items-center gap-1 rounded-full bg-amber-500/15 px-2 py-0.5 text-[11px] font-medium text-amber-800 dark:text-amber-300"
          :title="autoRefresh.last_error"
        >
          <AlertTriangle class="size-3 shrink-0" />
          最近同步失败（已保留旧快照）
        </span>
      </div>

      <!-- 独立持久化快照信息 -->
      <div v-if="latestStore?.exists" class="flex flex-wrap items-center gap-2 text-[11px] text-muted-foreground">
        <span>
          最新快照：{{ formatStoreSource(latestStore.source) }}
          <template v-if="latestStore.fetched_at"> · {{ formatShortTime(latestStore.fetched_at) }}</template>
          <template v-if="latestStore.has_pending"> · 含未判提交</template>
        </span>
        <Button
          v-if="hasNewerLatestStore"
          variant="outline"
          size="sm"
          class="h-6 px-2 text-[11px]"
          :disabled="isFetching"
          @click="emit('loadLatestStore')"
        >
          加载最新快照
        </Button>
      </div>
    </div>
  </div>
</template>
