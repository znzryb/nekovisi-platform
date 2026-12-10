<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  AlertTriangle,
  Bot,
  CheckCircle2,
  Clock,
  Crown,
  Download,
  FastForward,
  Hand,
  History,
  ListChecks,
  Loader2,
  MapPin,
  OctagonAlert,
  Pause,
  Play,
  Plus,
  Radio,
  RefreshCw,
  RotateCcw,
  Send,
  Settings2,
  SkipForward,
  Table2,
  Trash2,
  Volume2,
  VolumeX,
} from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import {
  advanceReplayTimeline,
  applyTrackerTaskAction,
  deleteTrackerSession,
  emergencyStopTracker,
  getTrackerBotStatus,
  getTrackerExportUrl,
  getTrackerSessionState,
  listTrackerSessions,
  pushReplaySample,
  resetTrackerTasks,
  resumeTracker,
  retryTrackerTaskPush,
  sendTrackerTestNotify,
  simulateGroupReply,
  syncTrackerSession,
  updateTrackerSession,
  type TrackerBotStatusResponse,
} from '@/api/liveTracker'
import CreateSessionDialog from '@/components/live-tracker/CreateSessionDialog.vue'
import RoomVolunteersPanel from '@/components/live-tracker/RoomVolunteersPanel.vue'
import SeatMapImportDialog from '@/components/live-tracker/SeatMapImportDialog.vue'
import TrackerConfigDialog from '@/components/live-tracker/TrackerConfigDialog.vue'
import TrackerRoomMap from '@/components/live-tracker/TrackerRoomMap.vue'
import TrackerScoreboardPanel from '@/components/live-tracker/TrackerScoreboardPanel.vue'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import {
  evaluateReplayAdvanceDecision,
  evaluateTimeline,
  extractKnownRooms,
  formatRelTime,
  isReplaySendModeEnabled,
} from '@/lib/liveTrackerEngine'
import { playFirstBloodSound, playMilestoneSound, playWarningSound } from '@/lib/trackerSound'
import type {
  LiveTrackerDataset,
  LiveTrackerPushLog,
  LiveTrackerRoomVolunteer,
  LiveTrackerSession,
  LiveTrackerTask,
  PlatformSeatSummary,
  TaskStatus,
} from '@/types/liveTracker'

const route = useRoute()
const router = useRouter()

const sessions = ref<LiveTrackerSession[]>([])
const activeSessionId = ref<number | null>(null)
const activeSession = ref<LiveTrackerSession | null>(null)
const dataset = ref<LiveTrackerDataset | null>(null)
const persistedTasks = ref<LiveTrackerTask[]>([])
const pushLogs = ref<LiveTrackerPushLog[]>([])
const roomVolunteers = ref<LiveTrackerRoomVolunteer[]>([])
const hasCustomSeatMap = ref(false)
const datasetHasOjData = ref(true)
const platformSeatSummary = ref<PlatformSeatSummary | null>(null)

const loadingList = ref(true)
const loadingState = ref(false)
const syncing = ref(false)

const createOpen = ref(false)
const createInitialContestId = ref<number | null>(null)
const configOpen = ref(false)
const configInitialTab = ref<'rules' | 'bot'>('rules')
const seatMapOpen = ref(false)
const botStatus = ref<TrackerBotStatusResponse | null>(null)
const pushingTaskKey = ref<string | null>(null)
const sendingQuickTest = ref(false)

const workspaceTab = ref<'tasks' | 'map' | 'scoreboard' | 'logs'>('tasks')
const soundMuted = ref(false)

// 任务队列筛选
const statusFilter = ref<'ALL' | TaskStatus | 'ANOMALY'>('ALL')
const ruleFilter = ref<'ALL' | 'first_blood' | 'milestone' | 'problem_balloon'>('ALL')
const problemFilter = ref<string>('ALL')
const roomFilter = ref<string>('ALL')
const searchQuery = ref('')

// 历史时间轴播放状态
const cursorSec = ref(0)
const isPlaying = ref(false)
const playSpeed = ref(30) // 1x / 10x / 30x / 60x / 300x
let playTimer: ReturnType<typeof setInterval> | undefined
let pollTimer: ReturnType<typeof setInterval> | undefined

// 声音去重记录
const seenLiveTaskIds = new Set<number>()
const seenAnomalyTaskIds = new Set<number>()
const seenReplayKeys = new Set<string>()

// 模拟群回复测试框
const simSenderName = ref('志愿者小王')
const simSenderQq = ref('10086')
const simMessage = ref('242')
const simRunning = ref(false)

const isReplayMode = computed(() => activeSession.value?.mode === 'replay')
const isReplaySendEnabled = computed(() => isReplaySendModeEnabled(activeSession.value?.bot_config))
const isReplayTestGroupMissing = computed(
  () =>
    isReplayMode.value &&
    isReplaySendEnabled.value &&
    Boolean(activeSession.value?.bot_config?.onebot_enabled) &&
    !(activeSession.value?.bot_config?.test_group_id ?? '').trim(),
)
const replayToggleBusy = ref(false)
const isEmergencyStopped = computed(() => Boolean(activeSession.value?.bot_config?.emergency_stopped))
const emergencyBusy = ref(false)
const isScrubbingTimeline = ref(false)
let warnedMissingTestGroupSessionId: number | null = null

const knownRooms = computed(() => {
  const fromDataset = extractKnownRooms(dataset.value)
  const fromSummary = platformSeatSummary.value?.room_names ?? []
  if (fromSummary.length === 0) return fromDataset
  const merged = new Set<string>(fromDataset)
  for (const roomName of fromSummary) {
    const trimmed = roomName.trim()
    if (trimmed) merged.add(trimmed)
  }
  return [...merged]
})

function formatSessionOptionLabel(s: LiveTrackerSession): string {
  if (s.source_type === 'contest') return `[平台比赛] ${s.title}`
  if (s.source_type === 'oj_direct') {
    return `[OJ直连${s.oj_contest_id ? ` · ${s.oj_contest_id}` : ''}] ${s.title}`
  }
  return `[滚榜槽位 ${s.rollcall_slot ?? '?'}] ${s.title}`
}

const sourceBadge = computed(() => {
  const s = activeSession.value
  if (!s) return null
  if (s.source_type === 'contest') {
    const contestLabel = platformSeatSummary.value
      ? `${platformSeatSummary.value.contest_name} (#${platformSeatSummary.value.contest_id})`
      : s.contest_id
        ? `比赛 #${s.contest_id}`
        : '平台比赛'
    return {
      text: '平台比赛 · 自动同步榜单',
      className: 'bg-sky-500/15 text-sky-700 dark:text-sky-300',
      title: `绑定平台比赛：${contestLabel}`,
    }
  }
  if (s.source_type === 'oj_direct') {
    return {
      text: `OJ 直连${s.oj_contest_id ? ` (${s.oj_contest_id})` : ''}`,
      className: 'bg-blue-500/15 text-blue-700 dark:text-blue-300',
      title: `OJ 直连 DOMjudge${s.oj_contest_id ? ` · 比赛 ID: ${s.oj_contest_id}` : ''}`,
    }
  }
  return {
    text: `滚榜槽位 #${s.rollcall_slot ?? '?'}`,
    className: 'bg-amber-500/15 text-amber-700 dark:text-amber-300',
    title: `复用滚榜离线槽位 #${s.rollcall_slot ?? '?'}`,
  }
})

const cursorProgressPct = computed(() => {
  const max = maxDurationSec.value
  if (max <= 0) return 0
  return Math.min(100, Math.max(0, (cursorSec.value / max) * 100))
})

function eventTimePct(t: number) {
  const max = maxDurationSec.value
  if (max <= 0) return 0
  return Math.min(100, Math.max(0, (t / max) * 100))
}

const maxDurationSec = computed(() => {
  const fromDs = dataset.value?.duration_sec ?? 0
  const fromSession = activeSession.value?.contest_duration_sec ?? 14400
  const maxSub = (dataset.value?.submissions ?? []).reduce((m, s) => Math.max(m, s.time_sec), 0)
  return Math.max(fromDs, fromSession, maxSub, 60)
})

const timelineSnapshot = computed(() => {
  if (!activeSession.value || !dataset.value) return null
  const limit = isReplayMode.value ? cursorSec.value : null
  return evaluateTimeline(dataset.value, activeSession.value.rules_config ?? [], limit, activeSession.value.id)
})

/** 当前展示的任务清单：实时模式取持久化任务；回放模式以时间轴虚拟任务为主，同时合并已试发落库任务的实时认领/送达状态。 */
const persistedByDedupeKey = computed(() => {
  const map = new Map<string, LiveTrackerTask>()
  for (const t of persistedTasks.value) {
    map.set(t.dedupe_key, t)
  }
  return map
})

const activeTasks = computed<LiveTrackerTask[]>(() => {
  if (isReplayMode.value) {
    return [...(timelineSnapshot.value?.tasks ?? [])]
      .map((vt) => {
        const persisted = persistedByDedupeKey.value.get(vt.dedupe_key)
        if (!persisted) return vt
        return {
          ...vt,
          id: persisted.id,
          seq_no: persisted.seq_no,
          status: persisted.status,
          claimed_by: persisted.claimed_by,
          claimed_by_qq: persisted.claimed_by_qq,
          claimed_at: persisted.claimed_at,
          delivered_by: persisted.delivered_by,
          delivered_at: persisted.delivered_at,
          notified: persisted.notified,
          bot_message_id: persisted.bot_message_id,
          bot_group_id: persisted.bot_group_id,
        }
      })
      .reverse()
  }
  return persistedTasks.value
})

const roomNames = computed(() => {
  const set = new Set<string>()
  for (const t of activeTasks.value) {
    if (t.room_name) set.add(t.room_name)
  }
  return [...set].sort()
})

const filteredTasks = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  return activeTasks.value.filter((t) => {
    if (statusFilter.value === 'ANOMALY') {
      if (!t.rejudge_anomaly && t.status !== 'cancelled') return false
    } else if (statusFilter.value !== 'ALL' && t.status !== statusFilter.value) {
      return false
    }
    if (ruleFilter.value !== 'ALL' && t.rule_type !== ruleFilter.value) return false
    if (problemFilter.value !== 'ALL' && t.problem_id !== problemFilter.value) return false
    if (roomFilter.value !== 'ALL' && (t.room_name || '') !== roomFilter.value) return false
    if (!q) return true
    return (
      `#${t.seq_no}`.includes(q) ||
      t.team_name.toLowerCase().includes(q) ||
      (t.team_org || '').toLowerCase().includes(q) ||
      (t.location_text || '').toLowerCase().includes(q) ||
      t.title.toLowerCase().includes(q) ||
      (t.claimed_by || '').toLowerCase().includes(q)
    )
  })
})

/** 顶部首 A 气球灯带 */
const firstBloodStrip = computed(() => {
  const problems = dataset.value?.problems ?? []
  const fbMap = new Map<string, LiveTrackerTask>()
  for (const t of activeTasks.value) {
    if (t.rule_type === 'first_blood' && t.status !== 'cancelled' && t.problem_id && !fbMap.has(t.problem_id)) {
      fbMap.set(t.problem_id, t)
    }
  }
  return problems.map((p) => ({
    problem: p,
    task: fbMap.get(p.id) ?? null,
  }))
})

/** 顶部棒棒糖/里程碑库存进度 */
const lollipopStats = computed(() => {
  const rule = (activeSession.value?.rules_config ?? []).find((r) => r.type === 'milestone')
  const list = activeTasks.value.filter((t) => t.rule_type === 'milestone' && t.status !== 'cancelled')
  const pending = list.filter((t) => t.status === 'pending').length
  const claimed = list.filter((t) => t.status === 'claimed').length
  const delivered = list.filter((t) => t.status === 'delivered').length
  const stockLimit = rule?.stock_limit && rule.stock_limit > 0 ? rule.stock_limit : 200
  return {
    name: rule?.name || '过题棒棒糖',
    totalTriggered: list.length,
    pending,
    claimed,
    delivered,
    stockLimit,
    pct: Math.min(100, Math.round((list.length / stockLimit) * 100)),
  }
})

const seatCoverage = computed(() => {
  const teams = (dataset.value?.teams ?? []).filter((t) => !t.hidden)
  const mapped = teams.filter((t) => (t.location_text && t.location_text.trim() !== '') || t.seat_no != null).length
  return {
    mapped,
    total: teams.length,
    rooms: dataset.value?.rooms?.length ?? 0,
  }
})

const seatButtonState = computed(() => {
  const s = activeSession.value
  if (s?.source_type === 'contest') {
    if (hasCustomSeatMap.value) {
      return {
        iconClass: 'text-amber-600',
        label: `自定义座位表覆盖 (${seatCoverage.value.mapped}/${seatCoverage.value.total} · ${seatCoverage.value.rooms}机房)`,
      }
    }
    const assigned =
      seatCoverage.value.mapped > 0
        ? seatCoverage.value.mapped
        : (platformSeatSummary.value?.assigned_count ?? 0)
    const total =
      seatCoverage.value.total > 0
        ? seatCoverage.value.total
        : (platformSeatSummary.value?.total_participants ?? 0)
    const rooms =
      seatCoverage.value.rooms > 0
        ? seatCoverage.value.rooms
        : (platformSeatSummary.value?.room_count ?? 0)
    if (assigned > 0) {
      return {
        iconClass: 'text-emerald-600',
        label: `平台排座 (${assigned}/${total} · ${rooms}机房)`,
      }
    }
    return {
      iconClass: 'text-amber-600',
      label: '平台未排座（可管理/导入）',
    }
  }
  return {
    iconClass: seatCoverage.value.mapped > 0 ? 'text-emerald-600' : 'text-amber-600',
    label:
      seatCoverage.value.mapped > 0
        ? `座位表 (${seatCoverage.value.mapped}/${seatCoverage.value.total} · ${seatCoverage.value.rooms}机房)`
        : '导入座位表',
  }
})

const taskCounts = computed(() => {
  const list = activeTasks.value
  return {
    all: list.length,
    pending: list.filter((t) => t.status === 'pending').length,
    claimed: list.filter((t) => t.status === 'claimed').length,
    delivered: list.filter((t) => t.status === 'delivered').length,
    anomaly: list.filter((t) => t.rejudge_anomaly || t.status === 'cancelled').length,
  }
})

// ==================== 数据加载与轮询 ====================

async function loadSessions(selectId?: number) {
  loadingList.value = true
  try {
    sessions.value = await listTrackerSessions()
    const qContestId = route.query.contestId ? Number(route.query.contestId) : null
    if (selectId) {
      activeSessionId.value = selectId
    } else if (qContestId && Number.isFinite(qContestId)) {
      const matched = sessions.value.find((s) => s.contest_id === qContestId)
      if (matched) {
        activeSessionId.value = matched.id
      } else {
        createInitialContestId.value = qContestId
        createOpen.value = true
      }
      void router.replace({ query: {} })
    } else if (activeSessionId.value == null || !sessions.value.some((s) => s.id === activeSessionId.value)) {
      activeSessionId.value = sessions.value[0]?.id ?? null
    }
  } catch (err) {
    toast.error(`加载追踪会话失败：${(err as Error).message}`)
  } finally {
    loadingList.value = false
  }
}

let loadStateToken = 0
let replayAdvanceInFlight = false
let pendingReplayAdvance: { sessionId: number; cursorSec: number } | null = null

function clearPendingReplayAdvance() {
  pendingReplayAdvance = null
}

async function loadState(id: number, silent = false) {
  const token = ++loadStateToken
  if (!silent) loadingState.value = true
  try {
    const res = await getTrackerSessionState(id)
    if (token !== loadStateToken || activeSessionId.value !== id) return
    const isInitialForSession = activeSession.value?.id !== res.session.id
    activeSession.value = res.session
    dataset.value = res.dataset
    persistedTasks.value = res.tasks ?? []
    pushLogs.value = res.push_logs ?? []
    roomVolunteers.value = res.room_volunteers ?? []
    hasCustomSeatMap.value = Boolean(res.has_custom_seat_map)
    datasetHasOjData.value = res.dataset_has_oj_data ?? true
    platformSeatSummary.value = res.platform_seat_summary ?? null

    // 更新列表中的摘要
    const idx = sessions.value.findIndex((s) => s.id === res.session.id)
    if (idx >= 0) sessions.value[idx] = res.session

    if (isInitialForSession) {
      seenLiveTaskIds.clear()
      seenAnomalyTaskIds.clear()
      for (const t of persistedTasks.value) {
        seenLiveTaskIds.add(t.id)
        if (t.rejudge_anomaly || t.status === 'cancelled') seenAnomalyTaskIds.add(t.id)
      }
      stopPlayback()
      cursorSec.value = res.session.mode === 'replay' ? 0 : (res.dataset?.duration_sec ?? 0)
      seenReplayKeys.clear()
    } else if (res.session.mode === 'live') {
      // 实时模式检测新增任务与重判异常并播放提示音
      let hasNewFb = false
      let hasNewOther = false
      let hasNewWarn = false
      for (const t of persistedTasks.value) {
        if (!seenLiveTaskIds.has(t.id)) {
          seenLiveTaskIds.add(t.id)
          if (t.status !== 'cancelled') {
            if (t.rule_type === 'first_blood') hasNewFb = true
            else hasNewOther = true
          }
        }
        if ((t.rejudge_anomaly || t.status === 'cancelled') && !seenAnomalyTaskIds.has(t.id)) {
          seenAnomalyTaskIds.add(t.id)
          hasNewWarn = true
        }
      }
      if (!soundMuted.value) {
        if (hasNewWarn) playWarningSound()
        else if (hasNewFb) playFirstBloodSound()
        else if (hasNewOther) playMilestoneSound()
      }
    }
  } catch (err) {
    if (!silent) toast.error(`读取会话详情失败：${(err as Error).message}`)
  } finally {
    loadingState.value = false
  }
}

async function loadBotStatus(id: number) {
  try {
    botStatus.value = await getTrackerBotStatus(id)
  } catch {
    botStatus.value = null
  }
}

watch(activeSessionId, (id) => {
  loadStateToken++
  clearPendingReplayAdvance()
  warnedMissingTestGroupSessionId = null
  isScrubbingTimeline.value = false
  if (id != null) {
    void loadState(id)
    void loadBotStatus(id)
  } else {
    activeSession.value = null
    dataset.value = null
    persistedTasks.value = []
    pushLogs.value = []
    roomVolunteers.value = []
    hasCustomSeatMap.value = false
    datasetHasOjData.value = true
    platformSeatSummary.value = null
    botStatus.value = null
  }
})

async function handleQuickSelectGroup(groupId: string) {
  if (!activeSession.value) return
  try {
    const field = isReplayMode.value ? 'test_group_id' : 'default_group_id'
    const updated = await updateTrackerSession(activeSession.value.id, {
      bot_config: {
        ...activeSession.value.bot_config,
        onebot_enabled: true,
        [field]: groupId,
      },
    })
    loadStateToken++
    activeSession.value = updated
    if (isReplayMode.value && groupId.trim()) {
      warnedMissingTestGroupSessionId = null
    }
    const grpName = botStatus.value?.groups.find((g) => g.group_id === groupId)?.group_name || groupId
    toast.success(`已将${isReplayMode.value ? '测试演练群' : '正式通知群'}切换为「${grpName}」`)
  } catch (err) {
    toast.error(`切换群聊失败：${(err as Error).message}`)
  }
}

async function handleQuickTestNotify() {
  if (!activeSession.value) return
  sendingQuickTest.value = true
  try {
    const res = await sendTrackerTestNotify(activeSession.value.id, isReplayMode.value)
    await loadState(activeSession.value.id, true)
    if (res.ok) {
      toast.success(`测试消息已发往 QQ 群 ${res.target}（通道：${res.channel}）`)
    } else {
      toast.error(`发送失败：${res.error || '请检查机器人配置'}`)
    }
  } catch (err) {
    toast.error(`发送失败：${(err as Error).message}`)
  } finally {
    sendingQuickTest.value = false
  }
}

function startFrontendPoll() {
  stopFrontendPoll()
  pollTimer = setInterval(() => {
    if (
      activeSessionId.value != null &&
      (activeSession.value?.mode === 'live' || isReplaySendEnabled.value || persistedTasks.value.length > 0)
    ) {
      void loadState(activeSessionId.value, true)
    }
  }, 3000)
}

function stopFrontendPoll() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = undefined
  }
}

onMounted(() => {
  void loadSessions()
  startFrontendPoll()
})

onBeforeUnmount(() => {
  stopFrontendPoll()
  stopPlayback()
  detachTimelineScrubListeners()
})

// ==================== 同步、模式与时间轴回放 ====================

async function handleManualSync() {
  if (!activeSession.value) return
  syncing.value = true
  try {
    const res = await syncTrackerSession(activeSession.value.id)
    await loadState(activeSession.value.id, true)
    toast.success(
      `已同步：${res.team_count} 队 / ${res.submission_count} 提交` +
        (res.created_tasks > 0 ? `，新增 ${res.created_tasks} 条派发任务` : ''),
    )
  } catch (err) {
    toast.error(`同步失败：${(err as Error).message}`)
  } finally {
    syncing.value = false
  }
}

async function toggleAutoRefresh() {
  if (!activeSession.value) return
  try {
    const next = !activeSession.value.auto_refresh_enabled
    const updated = await updateTrackerSession(activeSession.value.id, {
      mode: 'live',
      auto_refresh_enabled: next,
    })
    activeSession.value = updated
    toast.success(next ? `已开启后台自动拉取（每 ${updated.auto_refresh_interval_sec} 秒）` : '已暂停后台自动拉取')
  } catch (err) {
    toast.error(`切换自动拉取失败：${(err as Error).message}`)
  }
}

async function handleEmergencyStop() {
  if (!activeSession.value) return
  emergencyBusy.value = true
  clearPendingReplayAdvance()
  try {
    const updated = await emergencyStopTracker(activeSession.value.id)
    loadStateToken++
    activeSession.value = updated
    stopPlayback()
    toast.error('🛑 已触发紧急急停：自动拉取与 QQ 群自动推送已立即熔断！')
  } catch (err) {
    toast.error(`急停失败：${(err as Error).message}`)
  } finally {
    emergencyBusy.value = false
  }
}

async function handleResumeFromEmergencyStop() {
  if (!activeSession.value) return
  emergencyBusy.value = true
  try {
    const updated = await resumeTracker(activeSession.value.id, !isReplayMode.value)
    loadStateToken++
    activeSession.value = updated
    toast.success('✅ 已解除急停并恢复正常运行')
  } catch (err) {
    toast.error(`恢复失败：${(err as Error).message}`)
  } finally {
    emergencyBusy.value = false
  }
}

async function switchMode(nextMode: 'live' | 'replay') {
  if (!activeSession.value || activeSession.value.mode === nextMode) return
  if (nextMode === 'live' && activeSession.value.source_type === 'rollcall_slot') {
    const ok = window.confirm(
      '当前为历史比赛离线槽位，切换到「实时追踪模式」会立即对账任务（如需随时中止可点红色「紧急急停」）。确认切换？',
    )
    if (!ok) return
  }
  stopPlayback()
  clearPendingReplayAdvance()
  try {
    const updated = await updateTrackerSession(activeSession.value.id, {
      mode: nextMode,
      ...(nextMode === 'live' ? { auto_refresh_enabled: !isEmergencyStopped.value } : {}),
    })
    loadStateToken++
    activeSession.value = updated
    if (nextMode === 'replay') {
      cursorSec.value = 0
      seenReplayKeys.clear()
      warnedMissingTestGroupSessionId = null
      toast.info('已进入「历史时间轴回放」模式（默认向测试发送群发测试消息，严格隔离正式群，可一键静音或急停）')
    } else {
      await loadState(updated.id, true)
      toast.success(`已切换回「实时追踪」模式（自动更新已默认开启，每 ${updated.auto_refresh_interval_sec} 秒拉取）`)
    }
  } catch (err) {
    toast.error(`切换模式失败：${(err as Error).message}`)
  }
}

function stopPlayback() {
  isPlaying.value = false
  if (playTimer) {
    clearInterval(playTimer)
    playTimer = undefined
  }
}

function togglePlay() {
  if (isPlaying.value) {
    stopPlayback()
    return
  }
  if (cursorSec.value >= maxDurationSec.value) {
    cursorSec.value = 0
    seenReplayKeys.clear()
  }
  isPlaying.value = true
  playTimer = setInterval(() => {
    const step = Math.max(1, Math.round(playSpeed.value * 0.25))
    const next = Math.min(maxDurationSec.value, cursorSec.value + step)
    cursorSec.value = next
    if (next >= maxDurationSec.value) {
      stopPlayback()
    }
  }, 250)
}

function jumpToNextEvent() {
  const times = timelineSnapshot.value?.all_event_times ?? []
  const next = times.find((t) => t > cursorSec.value)
  if (next == null) {
    toast.info('已到达最后一条任务触发点')
    return
  }
  cursorSec.value = next
}

function resetTimeline() {
  stopPlayback()
  clearPendingReplayAdvance()
  cursorSec.value = 0
  seenReplayKeys.clear()
}

async function toggleReplaySendMode() {
  if (!activeSession.value) return
  const nextEnabled = !isReplaySendEnabled.value
  if (nextEnabled) {
    const testGroup = (activeSession.value.bot_config?.test_group_id ?? '').trim()
    if (activeSession.value.bot_config?.onebot_enabled && !testGroup) {
      toast.warning('请先在上方选择「测试发送群」，防止演练消息误发到正式志愿者群')
      return
    }
  }
  replayToggleBusy.value = true
  if (!nextEnabled) clearPendingReplayAdvance()
  try {
    const nextMode = nextEnabled ? 'test_group_throttled' : 'silent'
    const updated = await updateTrackerSession(activeSession.value.id, {
      bot_config: {
        ...(activeSession.value.bot_config ?? {}),
        replay_send_mode: nextMode,
      },
    })
    loadStateToken++
    activeSession.value = updated
    if (nextEnabled) {
      warnedMissingTestGroupSessionId = null
      toast.success('已开启回放测试发送：仅向测试发送群发测试消息（严格隔离正式群）')
      // 若当前时间轴已经往前走过，开启开关后基于当前全量未落库任务数决策是否同步或二次确认
      if (cursorSec.value > 0 && !isEmergencyStopped.value) {
        const currentTasks = timelineSnapshot.value?.tasks ?? []
        const decision = evaluateReplayAdvanceDecision(
          currentTasks,
          activeSession.value.rules_config ?? [],
          persistedByDedupeKey.value,
        )
        if (decision.action === 'confirm') {
          stopPlayback()
          const confirmed = window.confirm(
            `本次时间轴推进将一次性新增 ${decision.pendingPushCount} 条待推送任务并向测试群发送消息，可能触发 QQ 群频控。是否确认全部发送到测试群？（点取消则仅更新本地预览，暂不向测试群发送）`,
          )
          if (confirmed) {
            enqueueReplayAdvance(activeSession.value.id, cursorSec.value)
          } else {
            toast.info('已取消本次批量推群（仅本地预览；如需推送可继续回退或手动开启）')
          }
        } else if (decision.action === 'advance') {
          enqueueReplayAdvance(activeSession.value.id, cursorSec.value)
        }
      }
    } else {
      toast.info('已静音回放测试发送（仅本地预览，绝不向 QQ 群发消息）')
    }
  } catch (err) {
    toast.error(`切换回放发送开关失败：${(err as Error).message}`)
  } finally {
    replayToggleBusy.value = false
  }
}

function enqueueReplayAdvance(sessionId: number, targetCursorSec: number) {
  pendingReplayAdvance = { sessionId, cursorSec: targetCursorSec }
  if (replayAdvanceInFlight) return
  void drainReplayAdvanceQueue()
}

async function drainReplayAdvanceQueue() {
  if (replayAdvanceInFlight) return
  replayAdvanceInFlight = true
  try {
    while (pendingReplayAdvance) {
      const next = pendingReplayAdvance
      pendingReplayAdvance = null
      if (!activeSession.value || activeSession.value.id !== next.sessionId) continue
      if (!isReplayMode.value || !isReplaySendEnabled.value || isEmergencyStopped.value) continue
      if (isReplayTestGroupMissing.value) {
        if (warnedMissingTestGroupSessionId !== next.sessionId) {
          warnedMissingTestGroupSessionId = next.sessionId
          toast.warning('请先在上方选择「测试发送群」，选择后再推进时间轴即可向测试群发演练消息')
        }
        clearPendingReplayAdvance()
        break
      }
      // 使用当前最新游标，防止倒拖时间轴后仍发送过期未来游标
      const effectiveCursor = Math.min(next.cursorSec, cursorSec.value)
      if (effectiveCursor <= 0 && cursorSec.value <= 0) continue
      try {
        const res = await advanceReplayTimeline(next.sessionId, effectiveCursor)
        if (!res.ok && res.skipped) {
          if (warnedMissingTestGroupSessionId !== next.sessionId) {
            warnedMissingTestGroupSessionId = next.sessionId
            toast.warning('回放推送暂未发送：请先选择「测试发送群」或检查急停状态')
          }
          clearPendingReplayAdvance()
          break
        }
        if (res.ok && !res.skipped && activeSession.value?.id === next.sessionId) {
          await loadState(next.sessionId, true)
        }
      } catch (err) {
        toast.error(`回放推进同步失败：${(err as Error).message}`)
      }
    }
  } finally {
    replayAdvanceInFlight = false
  }
}

function detachTimelineScrubListeners() {
  if (typeof window === 'undefined') return
  window.removeEventListener('pointerup', finishTimelineScrub)
  window.removeEventListener('pointercancel', finishTimelineScrub)
}

function startTimelineScrub() {
  if (isScrubbingTimeline.value) return
  isScrubbingTimeline.value = true
  if (typeof window !== 'undefined') {
    window.addEventListener('pointerup', finishTimelineScrub, { once: true })
    window.addEventListener('pointercancel', finishTimelineScrub, { once: true })
  }
}

function finishTimelineScrub() {
  if (!isScrubbingTimeline.value) return
  isScrubbingTimeline.value = false
  detachTimelineScrubListeners()
  processReplayTimelineDelta()
}

function processReplayTimelineDelta() {
  if (!isReplayMode.value || !activeSession.value || !timelineSnapshot.value) return
  const currentTasks = timelineSnapshot.value.tasks
  if (currentTasks.length < seenReplayKeys.size) {
    // 用户往回拖了时间轴，丢弃待发旧游标并重建已见集合
    clearPendingReplayAdvance()
    seenReplayKeys.clear()
    for (const t of currentTasks) seenReplayKeys.add(t.dedupe_key)
    return
  }
  const newlyTriggered: LiveTrackerTask[] = []
  for (const t of currentTasks) {
    if (!seenReplayKeys.has(t.dedupe_key)) {
      seenReplayKeys.add(t.dedupe_key)
      newlyTriggered.push(t)
    }
  }
  if (newlyTriggered.length === 0) return

  if (!soundMuted.value && isPlaying.value) {
    if (newlyTriggered.some((t) => t.rule_type === 'first_blood')) playFirstBloodSound()
    else playMilestoneSound()
  }

  // 回放模式开启消息发送时：与实时模式 100% 走同一套后端 reconcileTasks + checkReminders（仅目标发测试群）
  if (!isReplaySendEnabled.value || isEmergencyStopped.value) return

  if (isReplayTestGroupMissing.value) {
    if (warnedMissingTestGroupSessionId !== activeSession.value.id) {
      warnedMissingTestGroupSessionId = activeSession.value.id
      toast.warning('请先在上方选择「测试发送群」，选择后再推进时间轴即可向测试群发演练消息')
    }
    return
  }

  const decision = evaluateReplayAdvanceDecision(
    currentTasks,
    activeSession.value.rules_config ?? [],
    persistedByDedupeKey.value,
  )
  if (decision.action === 'skip') return
  if (decision.action === 'confirm') {
    stopPlayback()
    const confirmed = window.confirm(
      `本次时间轴推进将一次性新增 ${decision.pendingPushCount} 条待推送任务并向测试群发送消息，可能触发 QQ 群频控。是否确认全部发送到测试群？（点取消则仅更新本地预览，暂不向测试群发送）`,
    )
    if (!confirmed) {
      clearPendingReplayAdvance()
      toast.info('已取消本次批量推群（仅本地预览；如需推送可继续回退或手动开启）')
      return
    }
  }

  enqueueReplayAdvance(activeSession.value.id, cursorSec.value)
}

// 监听回放模式的新增触发事件：拖拽滑块过程中暂缓至松手后再统一判定批量阈值，播放或跳事件时实时处理
watch(
  () => timelineSnapshot.value?.tasks.length ?? 0,
  () => {
    if (isScrubbingTimeline.value) return
    processReplayTimelineDelta()
  },
)

// ==================== 任务操作与测试 ====================

async function handleTaskAction(
  task: LiveTrackerTask,
  action: 'claim' | 'deliver' | 'unclaim' | 'undo_deliver' | 'cancel',
) {
  if (!activeSession.value) return
  if (isReplayMode.value && !persistedByDedupeKey.value.has(task.dedupe_key)) return
  try {
    await applyTrackerTaskAction(activeSession.value.id, task.id, action, '管理员')
    await loadState(activeSession.value.id, true)
    const labelMap: Record<string, string> = {
      claim: '已认领',
      deliver: '已标记送达',
      unclaim: '已退回待认领',
      undo_deliver: '已撤销送达',
      cancel: '已取消',
    }
    toast.success(`任务 #${task.seq_no} ${labelMap[action]}`)
  } catch (err) {
    toast.error(`操作失败：${(err as Error).message}`)
  }
}

async function handleTestPushTask(task: LiveTrackerTask) {
  if (!activeSession.value) return
  const key = `${task.id}-${task.dedupe_key}`
  pushingTaskKey.value = key
  try {
    if (isReplayMode.value) {
      // 用户主动点击「试发到测试群」时，始终要求后端真发到测试群并落库，方便直接测 QQ 群引用回复核销
      const res = await pushReplaySample(activeSession.value.id, {
        real_send: true,
        push_to_group: true,
        force_repush: true,
        seq_no: task.seq_no,
        dedupe_key: task.dedupe_key,
        rule_id: task.rule_id,
        rule_type: task.rule_type,
        title: task.title,
        item_label: task.item_label,
        problem_id: task.problem_id,
        problem_label: task.problem_label,
        problem_color: task.problem_color,
        milestone_count: task.milestone_count,
        team_id: task.team_id,
        team_name: task.team_name,
        team_org: task.team_org,
        team_group: task.team_group,
        team_starred: task.team_starred,
        room_id: task.room_id,
        room_name: task.room_name,
        seat_id: task.seat_id,
        seat_no: task.seat_no,
        seat_x: task.seat_x,
        seat_y: task.seat_y,
        location_text: task.location_text,
        trigger_time_sec: task.trigger_time_sec,
      })
      await loadState(activeSession.value.id, true)
      if (res.ok) {
        const grpName = botStatus.value?.groups.find((g) => g.group_id === res.target)?.group_name
        toast.success(`任务 #${task.seq_no} 已发送到测试群 ${grpName ? `${grpName} (${res.target})` : res.target}`)
      } else {
        toast.error(`试发失败：${res.error || '请检查 QQ 机器人与测试群配置'}`)
      }
    } else {
      const res = await retryTrackerTaskPush(activeSession.value.id, task.id, false)
      await loadState(activeSession.value.id, true)
      if (res.ok) toast.success(`任务 #${task.seq_no} 已推送到群 ${res.target || ''}（${res.channel}）`)
      else toast.error(`推送失败：${res.error || '请检查机器人配置'}`)
    }
  } catch (err) {
    toast.error(`推送失败：${(err as Error).message}`)
  } finally {
    pushingTaskKey.value = null
  }
}

async function handleSimulateReply() {
  if (!activeSession.value || !simMessage.value.trim()) return
  simRunning.value = true
  try {
    const res = await simulateGroupReply(activeSession.value.id, {
      message: simMessage.value.trim(),
      sender_name: simSenderName.value.trim() || '志愿者小王',
      sender_qq: simSenderQq.value.trim() || '10086',
    })
    if (Array.isArray(res.room_volunteers)) {
      roomVolunteers.value = res.room_volunteers
    }
    await loadState(activeSession.value.id, true)
    if (res.handled) {
      toast.success(res.ack_message || '已处理群指令')
    } else {
      toast.warning(`未命中指令（原因：${res.reason || '无匹配房间或任务编号'}）`)
    }
  } catch (err) {
    toast.error(`模拟失败：${(err as Error).message}`)
  } finally {
    simRunning.value = false
  }
}

async function handleResetTasks() {
  if (!activeSession.value) return
  if (!window.confirm('确认清空当前会话的全部派发任务与推送日志？')) return
  try {
    await resetTrackerTasks(activeSession.value.id, false)
    await loadState(activeSession.value.id, true)
    toast.success('已清空任务记录与推送日志')
  } catch (err) {
    toast.error(`清空失败：${(err as Error).message}`)
  }
}

async function handleDeleteSession() {
  if (!activeSession.value) return
  if (!window.confirm(`确认删除追踪会话「${activeSession.value.title}」？`)) return
  const delId = activeSession.value.id
  try {
    await deleteTrackerSession(delId)
    toast.success('已删除追踪会话')
    await loadSessions()
  } catch (err) {
    toast.error(`删除失败：${(err as Error).message}`)
  }
}

function downloadExport(format: 'xlsx' | 'csv') {
  if (!activeSession.value) return
  window.open(getTrackerExportUrl(activeSession.value.id, format), '_blank')
}

function handleRoomVolunteersUpdated(list: LiveTrackerRoomVolunteer[]) {
  loadStateToken++
  roomVolunteers.value = list
}

function onSessionCreated(s: LiveTrackerSession) {
  void loadSessions(s.id)
}
</script>

<template>
  <div class="flex min-h-0 flex-1 flex-col gap-4">
    <!-- 顶栏：标题 + 会话选择 + 控制按钮 -->
    <div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border bg-card px-4 py-3">
      <div class="flex min-w-0 flex-wrap items-center gap-2.5">
        <div class="flex size-9 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
          <Radio class="size-5" />
        </div>
        <div class="min-w-0">
          <div class="flex flex-wrap items-center gap-2">
            <h1 class="truncate text-base font-semibold">实时榜单跟踪与派发任务</h1>
            <span
              v-if="activeSession"
              class="rounded-full px-2 py-0.5 text-[11px] font-medium"
              :class="
                isReplayMode
                  ? 'bg-violet-500/15 text-violet-700 dark:text-violet-300'
                  : activeSession.auto_refresh_enabled
                    ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                    : 'bg-muted text-muted-foreground'
              "
            >
              {{
                isReplayMode
                  ? '历史时间轴回放'
                  : activeSession.auto_refresh_enabled
                    ? `自动轮询 ${activeSession.auto_refresh_interval_sec}s`
                    : '实时手动模式'
              }}
            </span>
            <span
              v-if="sourceBadge"
              class="rounded-full px-2 py-0.5 text-[11px] font-medium"
              :class="sourceBadge.className"
              :title="sourceBadge.title"
            >
              {{ sourceBadge.text }}
            </span>
          </div>
          <p class="text-xs text-muted-foreground">
            首 A 气球与过题棒棒糖实时跟踪 · 机房值守志愿者自动 @ 派单 · QQ 群回复核销（👌=配送中 · 👍=已送达）
          </p>
        </div>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <select
          v-if="sessions.length > 0"
          v-model="activeSessionId"
          class="h-8 max-w-80 rounded-md border border-input bg-background px-2.5 text-xs font-medium sm:max-w-96"
        >
          <option v-for="s in sessions" :key="s.id" :value="s.id">
            {{ formatSessionOptionLabel(s) }}
          </option>
        </select>

        <Button size="sm" class="h-8 text-xs" @click="createInitialContestId = null; createOpen = true">
          <Plus class="mr-1 size-3.5" />
          新建追踪会话
        </Button>

        <template v-if="activeSession">
          <Button
            variant="outline"
            size="sm"
            class="h-8 text-xs"
            :title="soundMuted ? '已静音，点击开启提示音' : '已开启区分音效，点击静音'"
            @click="soundMuted = !soundMuted"
          >
            <VolumeX v-if="soundMuted" class="size-3.5 text-muted-foreground" />
            <Volume2 v-else class="size-3.5 text-primary" />
          </Button>
          <Button variant="outline" size="sm" class="h-8 text-xs" @click="configInitialTab = 'rules'; configOpen = true">
            <Settings2 class="mr-1 size-3.5" />
            规则 / 机器人
          </Button>
          <Button variant="outline" size="sm" class="h-8 text-xs" @click="downloadExport('xlsx')">
            <Download class="mr-1 size-3.5" />
            导出 Excel
          </Button>
          <Button variant="ghost" size="icon" class="h-8 w-8 text-destructive" title="删除当前会话" @click="handleDeleteSession">
            <Trash2 class="size-3.5" />
          </Button>
        </template>
      </div>
    </div>

    <!-- 空态引导 -->
    <div
      v-if="!loadingList && !activeSession"
      class="flex flex-1 flex-col items-center justify-center gap-3 rounded-xl border border-dashed bg-card/50 p-10 text-center"
    >
      <div class="flex size-14 items-center justify-center rounded-2xl bg-primary/10 text-primary">
        <Radio class="size-7" />
      </div>
      <h2 class="text-base font-semibold">还没有实时追踪或演练会话</h2>
      <p class="max-w-lg text-xs text-muted-foreground">
        点击下方按钮即可优先选择「平台比赛」自动联动 2D 机房排座与实时榜单推群，也可复用「滚榜槽位」历史数据拖动时间轴演练，或通过「OJ 直连」快速接入任意 DOMjudge 比赛。
      </p>
      <Button size="sm" @click="createInitialContestId = null; createOpen = true">
        <Plus class="mr-1.5 size-4" />
        立即创建追踪会话
      </Button>
    </div>

    <template v-else-if="activeSession">
      <!-- 急停熔断警示横幅 -->
      <div
        v-if="isEmergencyStopped"
        class="flex flex-wrap items-center justify-between gap-3 rounded-xl border-2 border-destructive bg-destructive/10 px-4 py-3 text-destructive"
      >
        <div class="flex items-center gap-2.5 text-sm font-semibold">
          <OctagonAlert class="size-5 shrink-0" />
          <span>🛑 当前处于紧急急停状态：后台自动拉取与 QQ 群自动推送已全部熔断，不会向任何群发送消息</span>
        </div>
        <Button size="sm" variant="destructive" :disabled="emergencyBusy" @click="handleResumeFromEmergencyStop">
          解除急停并恢复运行
        </Button>
      </div>

      <!-- 模式控制条 + 实时状态 / 历史时间轴控制条 -->
      <div class="space-y-3 rounded-xl border bg-card p-3.5">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div class="flex flex-wrap items-center gap-2">
            <!-- 实时 / 回放模式切换 -->
            <div class="inline-flex rounded-md border bg-muted/40 p-0.5 text-xs">
              <button
                type="button"
                class="flex items-center gap-1 rounded px-2.5 py-1 font-medium transition-colors"
                :class="!isReplayMode ? 'bg-background text-foreground shadow-sm' : 'text-muted-foreground hover:text-foreground'"
                @click="switchMode('live')"
              >
                <Radio class="size-3.5" />
                实时追踪模式
              </button>
              <button
                type="button"
                class="flex items-center gap-1 rounded px-2.5 py-1 font-medium transition-colors"
                :class="isReplayMode ? 'bg-background text-foreground shadow-sm' : 'text-muted-foreground hover:text-foreground'"
                @click="switchMode('replay')"
              >
                <History class="size-3.5" />
                历史时间轴回放
              </button>
            </div>

            <Button variant="outline" size="sm" class="h-8 text-xs" :disabled="syncing" @click="handleManualSync">
              <RefreshCw class="mr-1 size-3.5" :class="syncing && 'animate-spin'" />
              {{ isReplayMode ? '重载数据' : '立即拉取' }}
            </Button>

            <template v-if="!isReplayMode">
              <Button
                :variant="activeSession.auto_refresh_enabled ? 'default' : 'outline'"
                size="sm"
                class="h-8 text-xs"
                :disabled="isEmergencyStopped"
                @click="toggleAutoRefresh"
              >
                <Clock class="mr-1 size-3.5" />
                {{ activeSession.auto_refresh_enabled ? `自动更新中 (${activeSession.auto_refresh_interval_sec}s)` : '开启自动更新' }}
              </Button>
            </template>

            <!-- 醒目红色紧急急停按钮（无论实时还是回放，一键秒断所有自动拉取与 QQ 推群） -->
            <Button
              v-if="!isEmergencyStopped"
              variant="destructive"
              size="sm"
              class="h-8 px-3 text-xs font-bold shadow-sm"
              :disabled="emergencyBusy"
              @click="handleEmergencyStop"
            >
              <OctagonAlert class="mr-1.5 size-4" />
              紧急急停（熔断推群）
            </Button>
            <Button
              v-else
              variant="outline"
              size="sm"
              class="h-8 border-destructive text-xs font-semibold text-destructive"
              :disabled="emergencyBusy"
              @click="handleResumeFromEmergencyStop"
            >
              已急停 · 点击恢复
            </Button>

            <!-- 回放模式专属：一键开启/静音向测试发送群推送（默认开启，严格隔离正式群） -->
            <Button
              v-if="isReplayMode"
              :variant="isReplaySendEnabled ? 'default' : 'outline'"
              size="sm"
              class="h-8 text-xs font-semibold"
              :class="
                isReplaySendEnabled
                  ? 'bg-emerald-600 text-white hover:bg-emerald-700'
                  : 'border-muted-foreground/30 text-muted-foreground'
              "
              :disabled="replayToggleBusy"
              @click="toggleReplaySendMode"
            >
              <Send class="mr-1.5 size-3.5" />
              {{ isReplaySendEnabled ? '回放测试发送：已开启（仅发测试群）' : '回放测试发送：已静音（点击开启）' }}
            </Button>
          </div>

          <div class="flex flex-wrap items-center gap-3 text-xs text-muted-foreground">
            <span v-if="dataset">
              {{ dataset.contest_name }} · {{ dataset.teams.length }} 队 · {{ dataset.problems.length }} 题 · {{ dataset.submissions.length }} 提交
              <template v-if="!datasetHasOjData && activeSession.source_type === 'contest'">
                （OJ 尚未拉通，已加载平台机房与排座）
              </template>
            </span>
            <span v-if="activeSession.last_error" class="flex items-center gap-1 text-destructive">
              <AlertTriangle class="size-3.5" />
              {{ activeSession.last_error }}
            </span>
          </div>
        </div>

        <!-- 快捷 QQ 机器人状态与群聊选择条（随时可见，不用翻弹窗即可选群） -->
        <div class="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/25 px-3 py-2 text-xs">
          <div class="flex flex-wrap items-center gap-2">
            <span
              class="inline-flex items-center gap-1.5 rounded-full px-2 py-0.5 text-[11px] font-medium"
              :class="
                botStatus?.online
                  ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                  : 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
              "
            >
              <span class="size-2 rounded-full" :class="botStatus?.online ? 'bg-emerald-500' : 'bg-amber-500'" />
              {{ botStatus?.online ? `QQ 机器人在线：${botStatus.nickname || botStatus.user_id}` : 'QQ 机器人未连接' }}
            </span>

            <span class="text-muted-foreground">
              {{ isReplayMode ? '测试发送群：' : '正式派发群：' }}
            </span>

            <select
              v-if="(botStatus?.groups?.length ?? 0) > 0"
              :value="isReplayMode ? (activeSession.bot_config?.test_group_id || '') : (activeSession.bot_config?.default_group_id || '')"
              class="h-7 max-w-64 rounded-md border border-input bg-background px-2 text-xs font-medium"
              @change="(e) => handleQuickSelectGroup((e.target as HTMLSelectElement).value)"
            >
              <option value="">-- 请选择发送目标 QQ 群 --</option>
              <option v-for="g in botStatus!.groups" :key="g.group_id" :value="g.group_id">
                {{ g.group_name }} ({{ g.group_id }})
              </option>
            </select>
            <span v-else class="font-mono text-xs font-medium">
              {{ (isReplayMode ? activeSession.bot_config?.test_group_id : activeSession.bot_config?.default_group_id) || '未选择群聊' }}
            </span>

            <span
              v-if="isReplayTestGroupMissing"
              class="inline-flex items-center gap-1 rounded bg-amber-500/15 px-2 py-0.5 text-[11px] font-medium text-amber-700 dark:text-amber-300"
            >
              <AlertTriangle class="size-3" />
              请先选择「测试发送群」再推送回放消息
            </span>

            <span
              v-if="activeSession.source_type === 'rollcall_slot'"
              class="rounded bg-blue-500/10 px-2 py-0.5 text-[11px] text-blue-700 dark:text-blue-300"
            >
              当前为历史离线槽位；正式赛请点「新建追踪会话」选平台比赛或 OJ 直连，默认每 10 秒自动实时拉取 DOMjudge
            </span>
          </div>

          <div class="flex items-center gap-1.5">
            <Button variant="outline" size="sm" class="h-7 text-xs" @click="seatMapOpen = true">
              <MapPin class="mr-1 size-3" :class="seatButtonState.iconClass" />
              {{ seatButtonState.label }}
            </Button>
            <Button variant="outline" size="sm" class="h-7 text-xs" :disabled="sendingQuickTest" @click="handleQuickTestNotify">
              <Loader2 v-if="sendingQuickTest" class="mr-1 size-3 animate-spin" />
              <Send v-else class="mr-1 size-3" />
              发测试消息
            </Button>
            <Button variant="outline" size="sm" class="h-7 text-xs" @click="configInitialTab = 'bot'; configOpen = true">
              <Bot class="mr-1 size-3" />
              配置群聊 / 分机房路由
            </Button>
          </div>
        </div>

        <!-- 历史时间轴播放条（回放模式展开） -->
        <div v-if="isReplayMode" class="space-y-2.5 rounded-lg border bg-muted/30 p-3">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex flex-wrap items-center gap-1.5">
              <Button size="sm" class="h-8 text-xs" @click="togglePlay">
                <Pause v-if="isPlaying" class="mr-1 size-3.5" />
                <Play v-else class="mr-1 size-3.5" />
                {{ isPlaying ? '暂停回放' : '播放时间轴' }}
              </Button>
              <Button variant="outline" size="sm" class="h-8 text-xs" @click="jumpToNextEvent">
                <SkipForward class="mr-1 size-3.5" />
                跳到下一任务事件
              </Button>
              <Button variant="ghost" size="sm" class="h-8 text-xs" @click="resetTimeline">
                <RotateCcw class="mr-1 size-3.5" />
                归零
              </Button>

              <div class="ml-1 flex items-center gap-1 rounded-md border bg-background px-1.5 py-0.5 text-xs">
                <FastForward class="size-3.5 text-muted-foreground" />
                <button
                  v-for="sp in [1, 10, 30, 60, 300]"
                  :key="sp"
                  type="button"
                  class="rounded px-1.5 py-0.5 font-mono text-[11px]"
                  :class="playSpeed === sp ? 'bg-primary text-primary-foreground' : 'text-muted-foreground hover:bg-muted'"
                  @click="playSpeed = sp"
                >
                  {{ sp }}x
                </button>
              </div>
            </div>

            <div class="flex items-center gap-2 text-xs">
              <button
                type="button"
                class="rounded-full px-2.5 py-0.5 text-[11px] font-medium transition-colors"
                :class="
                  isReplaySendEnabled
                    ? 'bg-emerald-500/15 text-emerald-700 hover:bg-emerald-500/25 dark:text-emerald-300'
                    : 'bg-muted text-muted-foreground hover:bg-muted/80'
                "
                @click="toggleReplaySendMode"
              >
                {{
                  isReplaySendEnabled
                    ? '回放测试发送：已开启（仅发测试群）'
                    : '回放测试发送：已静音（点击开启）'
                }}
              </button>
              <span class="font-mono text-sm font-bold text-primary">
                {{ formatRelTime(cursorSec) }} / {{ formatRelTime(maxDurationSec) }}
              </span>
            </div>
          </div>

          <!-- 带事件刻度标记的进度条（滑块圆心、游标竖线与下方黄条共享同一 mx-[8px] 坐标系，严格居中对齐） -->
          <div class="relative select-none pt-1 pb-0.5">
            <div class="relative flex h-5 items-center">
              <!-- 轨道与圆心精确对齐层（左右各内缩 8px = 16px 滑块半径） -->
              <div class="pointer-events-none relative mx-[8px] h-1.5 flex-1 rounded-full bg-muted-foreground/20">
                <div
                  class="absolute inset-y-0 left-0 rounded-full bg-primary"
                  :style="{ width: `${cursorProgressPct}%` }"
                />
                <span
                  class="absolute top-1/2 size-4 -translate-x-1/2 -translate-y-1/2 rounded-full border-2 border-background bg-primary shadow"
                  :style="{ left: `${cursorProgressPct}%` }"
                />
              </div>
              <!-- 透明原生 range 叠加在全宽上，16px 拇指行程恰为 [8px, W-8px]，拖拽与键盘完全原生 -->
              <input
                v-model.number="cursorSec"
                type="range"
                :min="0"
                :max="maxDurationSec"
                class="absolute inset-0 h-full w-full cursor-pointer appearance-none bg-transparent opacity-0 [&::-moz-range-thumb]:size-4 [&::-webkit-slider-thumb]:size-4 [&::-webkit-slider-thumb]:appearance-none"
                @pointerdown="startTimelineScrub"
                @change="finishTimelineScrub"
              />
            </div>
            <!-- 下方事件刻度条：与上方轨道严格共享同一 mx-[8px] 左右内缩，每个黄条居中于其时间点 -->
            <div class="pointer-events-none relative mx-[8px] mt-0.5 h-2.5">
              <span
                v-for="t in (timelineSnapshot?.all_event_times ?? []).slice(0, 180)"
                :key="t"
                class="absolute top-0.5 h-1.5 w-[2px] -translate-x-1/2 rounded-full bg-amber-500/75"
                :style="{ left: `${eventTimePct(t)}%` }"
              />
              <!-- 与滑块圆心严格同列的 1px 蓝色对齐基准线 -->
              <span
                class="absolute top-0 h-2.5 w-[1.5px] -translate-x-1/2 rounded-full bg-primary/70"
                :style="{ left: `${cursorProgressPct}%` }"
              />
            </div>
          </div>
        </div>
      </div>

      <!-- 顶部物资看板：A-J 首 A 气球状态灯带 + 棒棒糖库存进度 -->
      <div class="grid grid-cols-1 gap-3 lg:grid-cols-12">
        <div class="space-y-2 rounded-xl border bg-card p-3.5 lg:col-span-8">
          <div class="flex items-center justify-between text-xs">
            <span class="flex items-center gap-1.5 font-semibold">
              <Crown class="size-4 text-amber-500" />
              首 A 气球进度（点击题号筛选任务）
            </span>
            <span class="text-muted-foreground">
              已产生 {{ firstBloodStrip.filter((x) => x.task).length }} / {{ firstBloodStrip.length }} 题
            </span>
          </div>
          <div class="flex flex-wrap gap-1.5">
            <button
              v-for="item in firstBloodStrip"
              :key="item.problem.id"
              type="button"
              class="flex min-w-16 flex-col items-center rounded-lg border px-2 py-1.5 text-center transition-all"
              :class="[
                problemFilter === item.problem.id ? 'ring-2 ring-primary' : '',
                !item.task
                  ? 'border-dashed bg-muted/20 text-muted-foreground'
                  : item.task.status === 'delivered'
                    ? 'border-emerald-500/50 bg-emerald-500/10 text-emerald-700 dark:text-emerald-300'
                    : item.task.status === 'claimed'
                      ? 'border-blue-500/60 bg-blue-500/10 text-blue-700 dark:text-blue-300'
                      : 'border-amber-500 bg-amber-500/15 text-amber-800 dark:text-amber-200',
              ]"
              :title="item.task ? `${item.task.team_name} · ${item.task.location_text || '未分配座位'}` : '暂无人 AC'"
              @click="problemFilter = problemFilter === item.problem.id ? 'ALL' : item.problem.id; workspaceTab = 'tasks'"
            >
              <div class="flex items-center gap-1 text-xs font-bold">
                <span class="size-2 rounded-full" :style="{ backgroundColor: item.problem.color || '#f59e0b' }" />
                <span>{{ item.problem.label }}</span>
              </div>
              <span class="max-w-16 truncate text-[10px]">
                {{
                  !item.task
                    ? '待破蛋'
                    : item.task.status === 'delivered'
                      ? '已送达'
                      : item.task.status === 'claimed'
                        ? '配送中'
                        : '待派发'
                }}
              </span>
            </button>
          </div>
        </div>

        <div class="flex flex-col justify-between gap-2 rounded-xl border bg-card p-3.5 lg:col-span-4">
          <div class="flex items-center justify-between text-xs">
            <span class="font-semibold">🍭 {{ lollipopStats.name }}物资进度</span>
            <span class="font-mono font-semibold">
              {{ lollipopStats.totalTriggered }} / {{ lollipopStats.stockLimit }}
            </span>
          </div>
          <div class="h-2.5 w-full overflow-hidden rounded-full bg-muted">
            <div
              class="h-full rounded-full transition-all"
              :class="lollipopStats.pct >= 85 ? 'bg-destructive' : 'bg-pink-500'"
              :style="{ width: `${lollipopStats.pct}%` }"
            />
          </div>
          <div class="flex items-center justify-between text-[11px] text-muted-foreground">
            <span>待认领 <strong class="text-amber-600">{{ lollipopStats.pending }}</strong></span>
            <span>配送中 <strong class="text-blue-600">{{ lollipopStats.claimed }}</strong></span>
            <span>已送达 <strong class="text-emerald-600">{{ lollipopStats.delivered }}</strong></span>
            <span>余量 <strong>{{ Math.max(0, lollipopStats.stockLimit - lollipopStats.totalTriggered) }}</strong></span>
          </div>
        </div>
      </div>

      <!-- 机房值守志愿者面板 -->
      <RoomVolunteersPanel
        :session-id="activeSession.id"
        :known-rooms="knownRooms"
        :volunteers="roomVolunteers"
        :source-type="activeSession.source_type"
        @updated="handleRoomVolunteersUpdated"
      />

      <!-- 主工作区 4 标签页 -->
      <div class="flex min-h-0 flex-1 flex-col gap-3">
        <div class="flex flex-wrap items-center justify-between gap-2 border-b">
          <div class="flex items-center gap-1">
            <button
              type="button"
              class="flex items-center gap-1.5 border-b-2 px-3 py-2 text-xs font-medium transition-colors"
              :class="workspaceTab === 'tasks' ? 'border-primary text-primary' : 'border-transparent text-muted-foreground hover:text-foreground'"
              @click="workspaceTab = 'tasks'"
            >
              <ListChecks class="size-3.5" />
              任务派发队列
              <span class="rounded-full bg-amber-500/15 px-1.5 text-[10px] font-bold text-amber-700 dark:text-amber-300">
                {{ taskCounts.pending + taskCounts.claimed }}
              </span>
            </button>
            <button
              type="button"
              class="flex items-center gap-1.5 border-b-2 px-3 py-2 text-xs font-medium transition-colors"
              :class="workspaceTab === 'map' ? 'border-primary text-primary' : 'border-transparent text-muted-foreground hover:text-foreground'"
              @click="workspaceTab = 'map'"
            >
              <MapPin class="size-3.5" />
              2D 机房座位图
              <span v-if="(dataset?.rooms?.length ?? 0) > 0" class="rounded-full bg-muted px-1.5 text-[10px]">
                {{ dataset?.rooms.length }} 间
              </span>
            </button>
            <button
              type="button"
              class="flex items-center gap-1.5 border-b-2 px-3 py-2 text-xs font-medium transition-colors"
              :class="workspaceTab === 'scoreboard' ? 'border-primary text-primary' : 'border-transparent text-muted-foreground hover:text-foreground'"
              @click="workspaceTab = 'scoreboard'"
            >
              <Table2 class="size-3.5" />
              动态实时榜单
            </button>
            <button
              type="button"
              class="flex items-center gap-1.5 border-b-2 px-3 py-2 text-xs font-medium transition-colors"
              :class="workspaceTab === 'logs' ? 'border-primary text-primary' : 'border-transparent text-muted-foreground hover:text-foreground'"
              @click="workspaceTab = 'logs'"
            >
              <Bot class="size-3.5" />
              推送日志与群指令模拟
              <span class="rounded-full bg-muted px-1.5 text-[10px]">{{ pushLogs.length }}</span>
            </button>
          </div>

          <div class="flex items-center gap-2 pb-1">
            <Button variant="ghost" size="sm" class="h-7 text-xs" @click="downloadExport('csv')">导出 CSV</Button>
            <Button v-if="!isReplayMode || persistedTasks.length > 0" variant="ghost" size="sm" class="h-7 text-xs text-muted-foreground" @click="handleResetTasks">
              清空记录
            </Button>
          </div>
        </div>

        <div v-if="loadingState" class="flex items-center justify-center py-12 text-xs text-muted-foreground">
          <Loader2 class="mr-2 size-4 animate-spin" />
          正在加载追踪数据...
        </div>

        <!-- Tab 1: 任务派发队列 -->
        <div v-else-if="workspaceTab === 'tasks'" class="space-y-3">
          <div class="flex flex-wrap items-center justify-between gap-2">
            <div class="flex flex-wrap items-center gap-1.5">
              <button
                v-for="pill in [
                  { k: 'ALL', label: `全部 (${taskCounts.all})` },
                  { k: 'pending', label: `待认领 (${taskCounts.pending})` },
                  { k: 'claimed', label: `配送中 (${taskCounts.claimed})` },
                  { k: 'delivered', label: `已送达 (${taskCounts.delivered})` },
                  { k: 'ANOMALY', label: `异常/撤销 (${taskCounts.anomaly})` },
                ]"
                :key="pill.k"
                type="button"
                class="rounded-full border px-2.5 py-1 text-xs font-medium transition-colors"
                :class="
                  statusFilter === pill.k
                    ? 'border-primary bg-primary text-primary-foreground'
                    : 'bg-background text-muted-foreground hover:bg-accent'
                "
                @click="statusFilter = pill.k as typeof statusFilter"
              >
                {{ pill.label }}
              </button>
            </div>

            <div class="flex flex-wrap items-center gap-2">
              <select v-model="ruleFilter" class="h-8 rounded-md border border-input bg-background px-2 text-xs">
                <option value="ALL">全部规则</option>
                <option value="first_blood">首 A 气球</option>
                <option value="milestone">过题棒棒糖</option>
                <option value="problem_balloon">普通气球</option>
              </select>
              <select v-if="roomNames.length > 0" v-model="roomFilter" class="h-8 rounded-md border border-input bg-background px-2 text-xs">
                <option value="ALL">全部机房</option>
                <option v-for="r in roomNames" :key="r" :value="r">{{ r }}</option>
              </select>
              <Button v-if="problemFilter !== 'ALL'" variant="outline" size="sm" class="h-8 text-xs" @click="problemFilter = 'ALL'">
                清除题号筛选
              </Button>
              <Input v-model="searchQuery" placeholder="搜 #编号 / 姓名 / 座号..." class="h-8 w-48 text-xs" />
            </div>
          </div>

          <div v-if="filteredTasks.length === 0" class="rounded-xl border border-dashed py-12 text-center text-xs text-muted-foreground">
            {{ isReplayMode && cursorSec === 0 ? '拖动上方时间轴或点击「播放 / 跳到下一任务事件」查看任务实时触发' : '当前筛选条件下暂无派发任务' }}
          </div>

          <div v-else class="space-y-2">
            <div
              v-for="t in filteredTasks"
              :key="`${t.id}-${t.dedupe_key}`"
              class="flex flex-wrap items-center justify-between gap-3 rounded-xl border bg-card p-3.5 transition-colors"
              :class="
                t.status === 'cancelled'
                  ? 'border-destructive/40 bg-destructive/5 opacity-75'
                  : t.rejudge_anomaly
                    ? 'border-amber-500 bg-amber-500/5'
                    : t.status === 'pending'
                      ? 'border-l-4 border-l-amber-500'
                      : t.status === 'claimed'
                        ? 'border-l-4 border-l-blue-500'
                        : 'border-l-4 border-l-emerald-500'
              "
            >
              <div class="min-w-0 flex-1 space-y-1">
                <div class="flex flex-wrap items-center gap-2">
                  <span class="font-mono text-xs font-bold text-primary">#{{ t.seq_no }}</span>
                  <span
                    class="rounded px-1.5 py-0.5 text-[11px] font-semibold"
                    :class="
                      t.rule_type === 'first_blood'
                        ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                        : 'bg-pink-500/15 text-pink-700 dark:text-pink-300'
                    "
                  >
                    {{ t.rule_type === 'first_blood' ? '🎈 首 A 气球' : t.rule_type === 'milestone' ? '🍭 棒棒糖' : '🎈 气球' }}
                  </span>
                  <span class="text-sm font-semibold">{{ t.title }}</span>
                  <span class="rounded bg-muted px-1.5 py-0.5 text-[11px] text-muted-foreground">{{ t.item_label }}</span>
                  <span
                    v-if="t.team_starred"
                    class="rounded bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300"
                  >
                    打星
                  </span>
                  <span
                    v-if="t.rejudge_anomaly"
                    class="inline-flex items-center gap-1 rounded bg-destructive/15 px-1.5 py-0.5 text-[10px] font-semibold text-destructive"
                  >
                    <AlertTriangle class="size-3" />
                    重判异常
                  </span>
                </div>

                <div class="flex flex-wrap items-center gap-x-4 gap-y-1 text-xs text-muted-foreground">
                  <span class="font-medium text-foreground">
                    📍 {{ t.location_text || '未分配座位' }}
                  </span>
                  <span>选手：{{ t.team_name }}<template v-if="t.team_org">（{{ t.team_org }}）</template></span>
                  <span v-if="t.team_group">组别：{{ t.team_group }}</span>
                  <span class="font-mono">触发时间：{{ formatRelTime(t.trigger_time_sec) }}</span>
                  <span v-if="t.claimed_by && t.status === 'claimed'" class="font-medium text-blue-600 dark:text-blue-400">
                    配送中：{{ t.claimed_by }}
                  </span>
                  <span v-if="t.delivered_by && t.status === 'delivered'" class="font-medium text-emerald-600 dark:text-emerald-400">
                    已送达（{{ t.delivered_by }}）
                  </span>
                </div>

                <p v-if="t.cancel_reason || t.anomaly_reason" class="text-xs text-destructive">
                  {{ t.cancel_reason || t.anomaly_reason }}
                </p>
              </div>

              <div class="flex flex-wrap items-center gap-1.5">
                <template v-if="(!isReplayMode || persistedByDedupeKey.has(t.dedupe_key)) && t.status !== 'cancelled'">
                  <Button
                    v-if="t.status === 'pending'"
                    variant="outline"
                    size="sm"
                    class="h-7 text-xs"
                    @click="handleTaskAction(t, 'claim')"
                  >
                    <Hand class="mr-1 size-3" />认领
                  </Button>
                  <Button
                    v-if="t.status !== 'delivered'"
                    size="sm"
                    class="h-7 text-xs"
                    @click="handleTaskAction(t, 'deliver')"
                  >
                    <CheckCircle2 class="mr-1 size-3" />已送达
                  </Button>
                  <Button
                    v-if="t.status !== 'pending'"
                    variant="ghost"
                    size="sm"
                    class="h-7 text-xs"
                    @click="handleTaskAction(t, t.status === 'delivered' ? 'undo_deliver' : 'unclaim')"
                  >
                    <RotateCcw class="mr-1 size-3" />退回
                  </Button>
                </template>
                <Button
                  variant="outline"
                  size="sm"
                  class="h-7 text-xs"
                  :disabled="pushingTaskKey === `${t.id}-${t.dedupe_key}`"
                  @click="handleTestPushTask(t)"
                >
                  <Loader2 v-if="pushingTaskKey === `${t.id}-${t.dedupe_key}`" class="mr-1 size-3 animate-spin" />
                  <Send v-else class="mr-1 size-3" />
                  {{ isReplayMode ? (t.notified ? '重发测试群' : '试发测试群') : t.notified ? '重推群' : '推群' }}
                </Button>
              </div>
            </div>
          </div>
        </div>

        <!-- Tab 2: 2D 机房座位图 -->
        <TrackerRoomMap
          v-else-if="workspaceTab === 'map'"
          :rooms="dataset?.rooms ?? []"
          :tasks="activeTasks"
          :is-replay="isReplayMode"
          @action="(t, act) => handleTaskAction(t, act)"
        />

        <!-- Tab 3: 动态实时榜单 -->
        <TrackerScoreboardPanel
          v-else-if="workspaceTab === 'scoreboard'"
          :problems="dataset?.problems ?? []"
          :rows="timelineSnapshot?.rows ?? []"
        />

        <!-- Tab 4: 推送日志与双向群指令模拟 -->
        <div v-else class="grid grid-cols-1 gap-4 lg:grid-cols-12">
          <!-- 左侧模拟群指令测试台 -->
          <div class="space-y-3 rounded-xl border bg-card p-4 lg:col-span-4">
            <div class="flex items-center gap-2 border-b pb-2">
              <Bot class="size-4 text-primary" />
              <span class="text-sm font-semibold">模拟 QQ 群志愿者回复指令</span>
            </div>
            <p class="text-xs text-muted-foreground">
              无需先开 QQ，可直接模拟志愿者在群里发送机房绑定指令（「242」「我在 242」「141 142」「值班」「解绑」）或任务核销指令（「接 1」「已送 1」「退 1」「已送」「待发」），测试自动 @ 当房志愿者、防撞单回执与表态状态（👌=配送中 · 👍=已送达）。
            </p>
            <div class="space-y-2">
              <div class="grid grid-cols-2 gap-2">
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">模拟志愿者昵称</label>
                  <Input v-model="simSenderName" class="h-8 text-xs" />
                </div>
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">模拟 QQ 号</label>
                  <Input v-model="simSenderQq" class="h-8 font-mono text-xs" />
                </div>
              </div>
              <div class="space-y-1">
                <label class="text-[11px] text-muted-foreground">群消息内容</label>
                <Input v-model="simMessage" placeholder="例如：242 / 我在 242 / 接 1 / 已送 1 / 值班 / 解绑" class="h-8 text-xs" @keyup.enter="handleSimulateReply" />
              </div>
              <div class="flex flex-wrap gap-1.5">
                <button
                  v-for="preset in ['242', '我在 242', '141 142', '接 1', '已送 1', '值班', '解绑']"
                  :key="preset"
                  type="button"
                  class="rounded border px-2 py-0.5 text-[11px] hover:bg-accent"
                  @click="simMessage = preset"
                >
                  {{ preset }}
                </button>
              </div>
              <Button size="sm" class="w-full text-xs" :disabled="simRunning" @click="handleSimulateReply">
                <Send class="mr-1.5 size-3.5" />
                发送模拟群指令
              </Button>
            </div>
          </div>

          <!-- 右侧推送日志 -->
          <div class="space-y-2 rounded-xl border bg-card p-4 lg:col-span-8">
            <div class="flex items-center justify-between border-b pb-2">
              <span class="text-sm font-semibold">推送与回执日志（最近 200 条）</span>
              <Button variant="ghost" size="sm" class="h-7 text-xs" @click="activeSessionId && loadState(activeSessionId, true)">
                刷新日志
              </Button>
            </div>
            <div v-if="pushLogs.length === 0" class="py-10 text-center text-xs text-muted-foreground">
              暂无推送记录
            </div>
            <div v-else class="max-h-[520px] space-y-2 overflow-auto">
              <div v-for="lg in pushLogs" :key="lg.id" class="space-y-1 rounded-lg border p-2.5 text-xs">
                <div class="flex flex-wrap items-center justify-between gap-2">
                  <div class="flex items-center gap-1.5">
                    <span
                      class="rounded px-1.5 py-0.5 font-mono text-[10px] font-semibold"
                      :class="
                        lg.status === 'sent'
                          ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                          : lg.status === 'simulated'
                            ? 'bg-violet-500/15 text-violet-700 dark:text-violet-300'
                            : 'bg-destructive/15 text-destructive'
                      "
                    >
                      {{ lg.status }}
                    </span>
                    <span class="rounded bg-muted px-1.5 py-0.5 font-mono text-[10px]">{{ lg.channel }}</span>
                    <span class="text-[11px] text-muted-foreground">{{ lg.event_type }} · {{ lg.target || '-' }}</span>
                  </div>
                  <span class="font-mono text-[10px] text-muted-foreground">{{ lg.created_at }}</span>
                </div>
                <pre class="whitespace-pre-wrap break-words rounded bg-muted/40 p-2 font-sans text-xs">{{ lg.message }}</pre>
                <p v-if="lg.error_message" class="text-[11px] text-destructive">错误：{{ lg.error_message }}</p>
              </div>
            </div>
          </div>
        </div>
      </div>
    </template>

    <!-- 新建会话弹窗 -->
    <CreateSessionDialog
      v-model:open="createOpen"
      :initial-contest-id="createInitialContestId"
      @created="onSessionCreated"
    />

    <!-- 座位表绑定与导入弹窗 -->
    <SeatMapImportDialog
      v-if="activeSession"
      v-model:open="seatMapOpen"
      :session-id="activeSession.id"
      :mapped-count="seatCoverage.mapped"
      :total-teams="seatCoverage.total"
      :linked-room-count="seatCoverage.rooms"
      :source-type="activeSession.source_type"
      :contest-id="activeSession.contest_id"
      :has-custom-seat-map="hasCustomSeatMap"
      :platform-seat-summary="platformSeatSummary"
      @updated="activeSessionId && loadState(activeSessionId, true)"
    />

    <!-- 规则与机器人配置弹窗 -->
    <TrackerConfigDialog
      v-if="activeSession"
      v-model:open="configOpen"
      :session="activeSession"
      :initial-tab="configInitialTab"
      @updated="(u) => { activeSession = u; void loadState(u.id, true); void loadBotStatus(u.id) }"
    />
  </div>
</template>
