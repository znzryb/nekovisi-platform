<script setup lang="ts">
// 比赛详情 /contests/:contestId（05 §8）：页头状态区（分级 ConfirmDialog 含归档确认词）+ 5 Tab + 归档清理 AsyncTaskCard
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowLeft, ChevronDown, Radio } from 'lucide-vue-next'
import {
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuPortal,
  DropdownMenuRoot,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from 'reka-ui'
import { useRoute, useRouter } from 'vue-router'
import { toast } from 'vue-sonner'

import { getCleanupStatus, getContest, updateContestStatus } from '@/api/contests'
import { AsyncTaskBar, ConfirmDialog, ErrorState, SkeletonTable, StatusBadge } from '@/components/common'
import { Button } from '@/components/ui/button'
import { Tabs, TabsContent, TabsList, TabsTrigger } from '@/components/ui/tabs'
import {
  CONTEST_STATUS_LABELS,
  TRANSITION_CONSEQUENCES,
  VALID_TRANSITIONS,
  type CleanupStatus,
  type Contest,
  type ContestStatus,
} from '@/types/contest'

import ContestAccountPanel from '@/components/contests/ContestAccountPanel.vue'
import ContestOverviewTab from '@/components/contests/ContestOverviewTab.vue'
import ContestParticipantsTab from '@/components/contests/ContestParticipantsTab.vue'
import ContestProblemsTab from '@/components/contests/ContestProblemsTab.vue'
import ExportTab from '@/components/contests/ExportTab.vue'
import ScoreboardTab from '@/components/contests/scoreboard/ScoreboardTab.vue'
import SeatAssignmentTab from '@/components/contests/SeatAssignmentTab.vue'

const route = useRoute()
const router = useRouter()

const contestId = computed(() => {
  const raw = route.params.contestId
  if (Array.isArray(raw)) return undefined
  const n = Number(raw)
  return Number.isFinite(n) && n > 0 ? n : undefined
})

const contest = ref<Contest | null>(null)
const loading = ref(true)
const error = ref('')
const activeTab = ref('overview')

// 状态切换
const confirmOpen = ref(false)
const targetStatus = ref<ContestStatus | null>(null)
const switching = ref(false)
const transitionMenuOpen = ref(false)

// 归档清理轮询
const cleanupStatus = ref<CleanupStatus | null>(null)
let cleanupTimer: ReturnType<typeof setInterval> | undefined

const isArchiving = computed(() => contest.value?.status === 'archiving')
const allowedTransitions = computed<ContestStatus[]>(() => (contest.value ? VALID_TRANSITIONS[contest.value.status] ?? [] : []))

async function fetchContest(silent = false) {
  if (!contestId.value) return
  if (!silent) {
    loading.value = true
    error.value = ''
  }
  try {
    contest.value = await getContest(contestId.value)
  } catch (err) {
    error.value = (err as Error).message
  } finally {
    loading.value = false
  }
}

onMounted(fetchContest)

async function pollCleanup() {
  if (!contestId.value) return
  try {
    const status = await getCleanupStatus(contestId.value)
    cleanupStatus.value = status
    if (status.status === 'completed' || status.status === 'failed') {
      stopCleanupPoll()
      await fetchContest()
    }
  } catch {
    /* 轮询失败下轮重试 */
  }
}

function startCleanupPoll() {
  stopCleanupPoll()
  cleanupTimer = setInterval(() => void pollCleanup(), 1000)
}

function stopCleanupPoll() {
  if (cleanupTimer) {
    clearInterval(cleanupTimer)
    cleanupTimer = undefined
  }
}

// archiving 状态变化时启停轮询（immediate 保证刷新页面处于 archiving 时立刻恢复轮询）
watch(
  isArchiving,
  (archiving) => {
    if (archiving) {
      void pollCleanup()
      startCleanupPoll()
    } else {
      stopCleanupPoll()
    }
  },
  { immediate: true },
)

onBeforeUnmount(stopCleanupPoll)

function pickTransition(status: ContestStatus) {
  targetStatus.value = status
  transitionMenuOpen.value = false
  confirmOpen.value = true
}

const consequenceKey = computed(() =>
  contest.value && targetStatus.value ? `${contest.value.status}→${targetStatus.value}` : '',
)
const consequenceText = computed(() =>
  consequenceKey.value ? TRANSITION_CONSEQUENCES[consequenceKey.value] ?? '' : '',
)
/** finished→archived 为不可逆操作：要求输入确认词（比赛前缀） */
const isIrreversible = computed(() => consequenceKey.value === 'finished→archived')

async function confirmStatusChange() {
  if (!contestId.value || !targetStatus.value) return
  switching.value = true
  try {
    const updated = await updateContestStatus(contestId.value, targetStatus.value)
    contest.value = updated
    toast.success(`状态已切换为「${CONTEST_STATUS_LABELS[updated.status]}」`)
    confirmOpen.value = false
    targetStatus.value = null
  } catch (err) {
    toast.error(`状态切换失败：${(err as Error).message}`)
  } finally {
    switching.value = false
  }
}

function refresh(updated?: Contest) {
  // 优先用子组件传回的最新 contest（如组别-机房映射保存），否则静默重拉
  if (updated) {
    contest.value = updated
    return
  }
  // 静默刷新：不切换 loading 骨架，避免子组件重新挂载导致重复副作用（如账号面板 mount 轮询）
  void fetchContest(true)
}

const transitionLabel = (s: ContestStatus) => CONTEST_STATUS_LABELS[s]
</script>

<template>
  <div v-if="loading" class="space-y-4">
    <SkeletonTable :rows="3" />
  </div>

  <div v-else-if="error || !contest" class="flex h-64 items-center justify-center">
    <ErrorState :message="error" @retry="fetchContest" />
  </div>

  <div v-else class="flex h-full flex-col gap-4">
    <!-- 页头状态区 -->
    <div class="flex shrink-0 flex-wrap items-center justify-between gap-3">
      <div class="flex min-w-0 items-center gap-3">
        <Button variant="ghost" size="sm" class="shrink-0" aria-label="返回比赛列表" @click="router.push('/contests')">
          <ArrowLeft class="size-4" />
        </Button>
        <h1 class="truncate text-xl font-semibold">{{ contest.name }}</h1>
        <StatusBadge :status="contest.status" />
      </div>

      <div class="flex items-center gap-2">
        <Button
          variant="outline"
          size="sm"
          class="h-8 text-xs"
          @click="router.push({ path: '/live-tracker', query: { contestId: String(contest.id) } })"
        >
          <Radio class="mr-1.5 size-3.5 text-primary" />
          实时追踪与派发
        </Button>

        <DropdownMenuRoot v-if="allowedTransitions.length > 0 && !isArchiving" v-model:open="transitionMenuOpen">
        <DropdownMenuTrigger as-child>
          <!-- 用原生 button（reka as-child 对组件子节点的 pointerdown 合并在该版本不可靠） -->
          <button
            type="button"
            class="inline-flex h-8 items-center justify-center gap-2 whitespace-nowrap rounded-md border border-input bg-background px-3 text-xs font-medium shadow-sm transition-colors hover:bg-accent hover:text-accent-foreground focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-ring"
          >
            切换状态
            <ChevronDown class="size-4" />
          </button>
        </DropdownMenuTrigger>
        <DropdownMenuPortal>
          <DropdownMenuContent class="z-50 min-w-56 rounded-lg border bg-popover p-1 shadow-lg" side="bottom" align="end">
            <template v-for="s in allowedTransitions" :key="s">
              <DropdownMenuItem
                class="cursor-pointer rounded-md px-2 py-1.5 text-[13px] outline-none transition-colors hover:bg-accent hover:text-accent-foreground data-[highlighted]:bg-accent data-[highlighted]:text-accent-foreground"
                @select="pickTransition(s)"
              >
                <div class="space-y-0.5">
                  <span class="font-medium">{{ transitionLabel(s) }}</span>
                  <p class="text-xs text-muted-foreground">{{ TRANSITION_CONSEQUENCES[`${contest.status}→${s}`] ?? '' }}</p>
                </div>
              </DropdownMenuItem>
              <DropdownMenuSeparator v-if="s !== allowedTransitions[allowedTransitions.length - 1]" class="my-1 h-px bg-border" />
            </template>
          </DropdownMenuContent>
        </DropdownMenuPortal>
      </DropdownMenuRoot>
      </div>
    </div>

    <!-- 归档清理任务卡（AsyncTaskBar card 形态，轮询 cleanup-status） -->
    <AsyncTaskBar
      v-if="cleanupStatus && (isArchiving || cleanupStatus.status === 'failed')"
      variant="card"
      :title="cleanupStatus.status === 'failed' ? '归档清理失败（已回退为已结束）' : '正在清理 DOMjudge 数据...'"
      :status="cleanupStatus.status === 'idle' ? 'running' : cleanupStatus.status"
      :total="0"
      :success="cleanupStatus.deleted"
      :failed="cleanupStatus.failed"
      :errors="cleanupStatus.errors"
      @close="cleanupStatus = null"
    >
      <template #actions>
        <Button v-if="isArchiving" variant="outline" size="sm" class="h-7 text-xs" @click="pickTransition('finished')">
          中止归档
        </Button>
      </template>
    </AsyncTaskBar>

    <!-- 7 Tab -->
    <Tabs v-model="activeTab" default-value="overview" class="flex min-h-0 flex-1 flex-col">
      <TabsList class="shrink-0">
        <TabsTrigger value="overview">概览</TabsTrigger>
        <TabsTrigger value="problems">题目管理</TabsTrigger>
        <TabsTrigger value="participants">
          选手管理
          <span
            v-if="contest.registration_count > contest.assigned_count || contest.registration_count > (contest.contest_account_count ?? contest.account_count)"
            class="ml-1.5 inline-block size-1.5 rounded-full bg-amber-500"
            title="存在未排座或未生成账号的新增选手"
          />
        </TabsTrigger>
        <TabsTrigger value="seats">座位分配</TabsTrigger>
        <TabsTrigger value="accounts">账号</TabsTrigger>
        <TabsTrigger value="export">导出</TabsTrigger>
        <TabsTrigger value="scoreboard">榜单</TabsTrigger>
      </TabsList>

      <TabsContent value="overview" class="min-h-0 flex-1 overflow-auto">
        <ContestOverviewTab :contest="contest" @updated="refresh" />
      </TabsContent>
      <TabsContent value="problems" class="flex min-h-0 flex-1 flex-col">
        <ContestProblemsTab
          :contest-id="contest.id"
          :contest="contest"
          :active="activeTab === 'problems'"
          @updated="refresh"
        />
      </TabsContent>
      <TabsContent value="participants" class="flex min-h-0 flex-1 flex-col">
        <ContestParticipantsTab
          :contest-id="contest.id"
          :contest="contest"
          :active="activeTab === 'participants'"
          @updated="refresh"
          @switch-tab="(t: string) => (activeTab = t)"
        />
      </TabsContent>
      <TabsContent value="seats" class="min-h-0 flex-1 overflow-auto">
        <SeatAssignmentTab
          :contest-id="contest.id"
          :contest="contest"
          :active="activeTab === 'seats'"
          @updated="refresh"
        />
      </TabsContent>
      <TabsContent value="accounts" class="flex min-h-0 flex-1 flex-col">
        <ContestAccountPanel
          :contest-id="contest.id"
          :contest="contest"
          :active="activeTab === 'accounts'"
          @updated="refresh"
        />
      </TabsContent>
      <TabsContent value="export" class="flex min-h-0 flex-1 flex-col">
        <ExportTab :contest-id="contest.id" :contest="contest" />
      </TabsContent>
      <TabsContent value="scoreboard" class="min-h-0 flex-1 overflow-auto">
        <ScoreboardTab :contest-id="contest.id" :contest="contest" @updated="refresh" />
      </TabsContent>
    </Tabs>

    <!-- 状态切换确认（分级） -->
    <ConfirmDialog
      v-model:open="confirmOpen"
      :title="isIrreversible ? '归档比赛' : '确认状态切换'"
      :description="
        contest && targetStatus
          ? `将比赛状态从「${CONTEST_STATUS_LABELS[contest.status]}」切换为「${CONTEST_STATUS_LABELS[targetStatus]}」？`
          : ''
      "
      :warning="consequenceText"
      :danger-level="isIrreversible ? 'irreversible' : 'danger'"
      :confirm-word="contest.prefix"
      :confirm-text="isIrreversible ? '确认归档' : '确认切换'"
      :loading="switching"
      @confirm="confirmStatusChange"
    />
  </div>
</template>
