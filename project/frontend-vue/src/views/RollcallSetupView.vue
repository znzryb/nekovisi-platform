<script setup lang="ts">
/**
 * RollBoard 滚榜控制台（/rollcall）。
 *
 * - 主视图「平台比赛」：直读平台比赛离线滚榜快照、一键同步、后台静默自动更新与现场临时规则微调（不修改「比赛管理」原配置）
 * - 次级页签「外部比赛 / 离线槽位」：8 个离线持久化槽位（支持 DOMjudge 直连拉取、离线重算与 JSON 导入导出）
 * - 通过 BroadcastChannel 实时遥控全屏播放台（/rc-play）；后台更新绝不打断正在播放的大屏
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { toast } from 'vue-sonner'
import {
  AlertTriangle,
  Archive,
  Database,
  Disc3,
  Download,
  FileUp,
  Loader2,
  Plus,
  Radio,
  RefreshCw,
  RotateCcw,
  SlidersHorizontal,
  Trash2,
} from 'lucide-vue-next'

import {
  isPlaybackLive,
  playback,
  rollcallChannelAvailable,
  sendRollcallCommand,
} from '@/composables/useRollcallChannel'
import { usePersistentSetup, VALID_SPEED_MS } from '@/composables/rollcallSetupPersist'
import type { RollboardCommandName, RollboardFocusStyle, RollboardStepMode } from '@/types/rollcall'
import {
  clearRollcallSlot,
  exportPlatformRollcallJsonUrl,
  exportRollcallSlotJsonUrl,
  importRollcallSlotJson,
  listPlatformRollcallContests,
  listRollcallSlots,
  readPlatformRollcallContest,
  readRollcallSlot,
  refreshRollcallSlot,
  resetPlatformRollcallRules,
  syncPlatformRollcallContest,
  updatePlatformRollcallAutoRefresh,
  updateSlotAutoRefresh,
  type PlatformRollcallMeta,
  type RollcallSlotMeta,
} from '@/api/rollcall'
import { downloadRollboardOfflineHtml } from '@/components/rollcall/rollboardHtmlExport'
import OjDirectImportPanel from '@/components/rollcall/OjDirectImportPanel.vue'
import PlatformRollcallRulePanel from '@/components/rollcall/PlatformRollcallRulePanel.vue'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'

const route = useRoute()
const router = useRouter()

// 顶部双页签：默认永远落在「平台比赛」
const activeTab = ref<'contest' | 'slots'>('contest')

// ==================== 平台比赛主视图状态 ====================
const platformContests = ref<PlatformRollcallMeta[]>([])
const loadingContests = ref(false)
const contestError = ref('')
const contestId = ref<number | null>(null)
const syncingContestId = ref<number | null>(null)
const resettingContestId = ref<number | null>(null)
const exportingContestHtmlId = ref<number | null>(null)
const exportingSlotHtml = ref<number | null>(null)
const rulePanelOpen = ref(false)

// ==================== 外部比赛 / 离线槽位状态 ====================
const slots = ref<RollcallSlotMeta[]>([])
const dataSource = ref<string>('1')
const dataError = ref('')

// 面板展开状态：直连拉取 / 离线重算编辑（仅外部槽位页签）
const panelMode = ref<'closed' | 'pull' | 'edit'>('closed')
const preselectOjConfigId = ref<number | null>(null)
const preselectOjContestId = ref<string | null>(null)

// 单槽操作态
const refreshingSlot = ref<number | null>(null)
const confirmingClearSlot = ref<number | null>(null)
const jsonFileInput = ref<HTMLInputElement | null>(null)
const jsonUploadTargetSlot = ref<number>(1)

let platformLoadSeq = 0
let slotLoadSeq = 0

async function loadPlatformContests(silent = false) {
  const seq = ++platformLoadSeq
  if (!silent) loadingContests.value = true
  try {
    const list = await listPlatformRollcallContests()
    if (seq !== platformLoadSeq) return
    platformContests.value = list
    if (!silent) contestError.value = ''

    if (contestId.value != null && list.some((c) => c.contest_id === contestId.value)) {
      return
    }
    const preferred =
      list.find((c) => c.has_snapshot) ??
      list.find((c) => c.has_oj) ??
      list[0] ??
      null
    contestId.value = preferred ? preferred.contest_id : null
  } catch (e) {
    if (seq !== platformLoadSeq) return
    if (!silent) {
      contestError.value = e instanceof Error ? e.message : String(e)
    }
  } finally {
    if (!silent && seq === platformLoadSeq) loadingContests.value = false
  }
}

async function loadSlots(silent = false) {
  const seq = ++slotLoadSeq
  try {
    const list = await listRollcallSlots()
    if (seq !== slotLoadSeq) return
    slots.value = list
    if (!silent) dataError.value = ''
  } catch (e) {
    if (seq !== slotLoadSeq) return
    // 后台轮询完全静默，不弹通知也不覆盖已有状态
    if (!silent) {
      dataError.value = e instanceof Error ? e.message : String(e)
    }
  }
}

const selectedContestMeta = computed<PlatformRollcallMeta | null>(
  () => platformContests.value.find((c) => c.contest_id === contestId.value) ?? null,
)

const selectedSlotNum = computed(() => Number(dataSource.value) || 1)
const selectedSlotMeta = computed<RollcallSlotMeta | null>(
  () => slots.value.find((s) => s.slot === selectedSlotNum.value) ?? null,
)

const sourceHasFreeze = computed<boolean | null>(() => {
  const s = selectedSlotMeta.value
  if (!s?.occupied) return null
  return s.freeze_enabled
})

const contestHasFreeze = computed<boolean | null>(() => {
  const c = selectedContestMeta.value
  if (!c?.has_snapshot) return null
  return c.freeze_enabled
})

function relativeTime(iso: string | null | undefined): string {
  if (!iso) return ''
  const then = new Date(iso).getTime()
  if (Number.isNaN(then)) return ''
  const secs = Math.floor((Date.now() - then) / 1000)
  if (secs < 10) return '刚刚'
  if (secs < 60) return `${secs} 秒前`
  const mins = Math.floor(secs / 60)
  if (mins < 60) return `${mins} 分钟前`
  const hours = Math.floor(mins / 60)
  if (hours < 24) return `${hours} 小时前`
  const days = Math.floor(hours / 24)
  return days < 30 ? `${days} 天前` : new Date(iso).toLocaleDateString('zh-CN')
}

function contestStatusLabel(status: string): string {
  const map: Record<string, string> = {
    preparing: '准备中',
    running: '进行中',
    finished: '已结束',
    archiving: '归档中',
    archived: '已归档',
  }
  return map[status] ?? '未知状态'
}

function contestStatusBadgeClass(status: string): string {
  if (status === 'running') {
    return 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
  }
  if (status === 'finished') {
    return 'bg-sky-500/15 text-sky-700 dark:text-sky-300'
  }
  if (status === 'archived' || status === 'archiving') {
    return 'bg-violet-500/15 text-violet-700 dark:text-violet-300'
  }
  return 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
}

const DELEGATED_TO_LIVE_TRACKER_TITLE =
  '当前存在活跃实时追踪会话，赛果变更将自动写穿同步至滚榜，无需重复拉取 OJ；仍允许随时点「立即同步」手动拉取'

function platformSourceLabel(c: PlatformRollcallMeta): string {
  if (!c.has_snapshot) return '尚未同步'
  if (c.source === 'platform_oj' || c.source === 'oj_sync') return '平台同步'
  if (c.source === 'auto_refresh') return '后台自动同步'
  if (c.source === 'live_tracker') return '实时追踪同步'
  if (c.source === 'scoreboard_sync') return '榜单刷新同步'
  if (c.source === 'archive') return '永久归档'
  if (c.source === 'archive_override') return '永久归档（已微调）'
  if (c.source === 'offline_recalc') return '离线重算'
  if (c.source === 'resolver_cache') return '历史缓存'
  return '离线快照'
}

function formatAutoStopReason(reason: string): string {
  const map: Record<string, string> = {
    contest_status_finished: '比赛已结束，自动更新已停机',
    contest_finished: '比赛已结束，自动更新已停机',
    contest_archived: '比赛已归档，自动更新已停机',
    contest_archiving: '比赛归档中，自动更新已停机',
    contest_finalized: '终榜已审定且无未判提交，自动更新已停机',
    contest_ended_no_pending: '比赛已结束且无未判提交，自动更新已停机',
    oj_finalized: '终榜已审定且无未判提交，自动更新已停机',
    oj_ended: '比赛已结束且无未判提交，自动更新已停机',
    oj_ended_no_pending: '比赛已结束且无未判提交，自动更新已停机',
    no_oj: '未绑定 OJ，自动更新已停机',
  }
  if (map[reason]) return map[reason]
  if (/[\u4e00-\u9fa5]/.test(reason)) return reason
  return '终榜已审定且无未判提交，自动更新已停机'
}

function sourceTypeLabel(s: RollcallSlotMeta): string {
  if (s.source_type === 'oj_direct') return 'OJ 直连'
  if (s.source_type === 'json_import') return '离线 JSON'
  return '比赛快照'
}

const occupiedCount = computed(() => slots.value.filter((s) => s.occupied).length)

function pickPlatformContest(id: number) {
  contestId.value = id
  const target = platformContests.value.find((c) => c.contest_id === id)
  if (!target?.has_snapshot || !target.has_raw_feed) {
    rulePanelOpen.value = false
  }
}

function pickSource(slotNum: number) {
  dataSource.value = String(slotNum)
  confirmingClearSlot.value = null
}

const settings = ref({
  giveAwards: true,
  stepMode: 'problem' as RollboardStepMode,
  includeStarred: false,
  pure: true,
  speedMs: 1000,
  animation: true,
  sound: true,
  focusStyle: 'invert' as RollboardFocusStyle,
})

usePersistentSetup(
  () => ({
    dataSource: dataSource.value,
    contestId: contestId.value,
    ...settings.value,
  }),
  (s) => {
    dataSource.value = s.dataSource
    contestId.value = s.contestId
    settings.value.giveAwards = s.giveAwards
    settings.value.stepMode = s.stepMode
    settings.value.includeStarred = s.includeStarred
    settings.value.pure = s.pure
    settings.value.speedMs = s.speedMs
    settings.value.animation = s.animation
    settings.value.sound = s.sound
    settings.value.focusStyle = s.focusStyle
  },
)

const SPEED_OPTIONS = [
  { ms: 2000, label: '0.5×' },
  { ms: 1000, label: '1×' },
  { ms: 500, label: '2×' },
  { ms: 250, label: '4×' },
  { ms: 120, label: '8×' },
  { ms: 60, label: '极速' },
]

const INTERVAL_OPTIONS = [
  { sec: 15, label: '15秒' },
  { sec: 30, label: '30秒' },
  { sec: 60, label: '60秒' },
  { sec: 300, label: '5分钟' },
]

const speedLabel = computed(() => SPEED_OPTIONS.find((o) => o.ms === settings.value.speedMs)?.label ?? '1×')

const step = ref(0)
const total = ref(0)
const auto = ref(false)

function send(name: RollboardCommandName, payload?: string) {
  sendRollcallCommand(name, payload)
}

const live = computed(() => isPlaybackLive())
const pb = computed(() => playback.value)

const liveConnectionLabel = computed(() => {
  if (!live.value) return '播放台未打开'
  if (pb.value?.sourceKind === 'contest' && pb.value.contestId) {
    const matched = platformContests.value.find((c) => c.contest_id === pb.value?.contestId)
    return `播放台已连接（${matched ? matched.contest_name : `平台比赛 #${pb.value.contestId}`}）`
  }
  if (pb.value?.slot) return `播放台已连接（槽位 ${pb.value.slot}）`
  return '播放台已连接'
})

/** 当前大屏播放的平台比赛是否有更新版本的离线快照（后台刷新静默落盘，不自动打断大屏） */
const liveContestHasNewerData = computed(() => {
  if (!live.value || pb.value?.sourceKind !== 'contest' || !pb.value.contestId) return null
  const c = platformContests.value.find((x) => x.contest_id === pb.value?.contestId)
  if (!c?.has_snapshot || pb.value.dataRevision == null) return null
  return c.data_revision > pb.value.dataRevision ? c : null
})

/** 当前播放大屏正在播放的槽位是否已有更新版本的离线快照 */
const liveSlotHasNewerData = computed(() => {
  if (!live.value || pb.value?.sourceKind === 'contest' || !pb.value?.slot) return null
  const s = slots.value.find((x) => x.slot === pb.value?.slot)
  if (!s?.occupied || s.data_revision == null || pb.value.dataRevision == null) return null
  return s.data_revision > pb.value.dataRevision ? s : null
})

function isArchivedContestStatus(status: string | null | undefined): boolean {
  return status === 'archived' || status === 'archiving'
}

const canStartContest = computed(() => {
  const c = selectedContestMeta.value
  return !!c && (c.has_snapshot || isArchivedContestStatus(c.contest_status))
})

const canSyncAndStartContest = computed(() => {
  const c = selectedContestMeta.value
  return !!c && !canStartContest.value && c.has_oj
})

const canStartSlot = computed(() => !!selectedSlotMeta.value?.occupied)

function buildCommonPlayParams() {
  return {
    awards: String(settings.value.giveAwards),
    pure: settings.value.pure ? '1' : '0',
    stepMode: settings.value.stepMode,
    starred: String(settings.value.includeStarred),
    speedMs: String(settings.value.speedMs),
  }
}

function openContestPlayer(cid: number) {
  contestError.value = ''
  const q = new URLSearchParams({
    source: 'contest',
    contest: String(cid),
    ...buildCommonPlayParams(),
  })
  const win = window.open(`/rc-play?${q}`, 'nekovisi-rollcall', 'width=1920,height=1080')
  if (win) {
    try {
      win.opener = null
    } catch {
      // 忽略跨上下文只读属性异常
    }
  } else {
    toast.info('已准备就绪，如新窗口被浏览器拦截请再次点击「开始滚榜」')
  }
}

async function handleStartPlatformRollcall() {
  const c = selectedContestMeta.value
  if (!c) {
    contestError.value = '请先选择一场平台比赛'
    return
  }
  if (c.has_snapshot || isArchivedContestStatus(c.contest_status)) {
    openContestPlayer(c.contest_id)
    return
  }
  if (!c.has_oj) {
    contestError.value = '该平台比赛尚未绑定 OJ 且无离线快照，请先前往「比赛管理」绑定 OJ'
    return
  }
  const ok = await handleSyncPlatformContest(c.contest_id)
  if (ok) {
    openContestPlayer(c.contest_id)
  }
}

function openSlotPlayer() {
  if (!canStartSlot.value) {
    dataError.value = `槽位 ${dataSource.value} 是空的，请先拉取比赛或导入 JSON`
    return
  }
  dataError.value = ''
  const effContest = selectedSlotMeta.value?.contest_id ?? null
  const q = new URLSearchParams({
    contest: effContest != null ? String(effContest) : '',
    slot: dataSource.value,
    ...buildCommonPlayParams(),
  })
  const win = window.open(`/rc-play?${q}`, 'nekovisi-rollcall', 'width=1920,height=1080')
  if (win) {
    try {
      win.opener = null
    } catch {
      // 忽略跨上下文只读属性异常
    }
  } else {
    toast.info('已准备就绪，如新窗口被浏览器拦截请再次点击「开始滚榜」')
  }
}

function upsertPlatformMeta(meta: PlatformRollcallMeta) {
  platformLoadSeq += 1
  const idx = platformContests.value.findIndex((c) => c.contest_id === meta.contest_id)
  if (idx >= 0) {
    platformContests.value[idx] = meta
  } else {
    platformContests.value = [meta, ...platformContests.value]
  }
}

async function handleSyncPlatformContest(cid: number): Promise<boolean> {
  syncingContestId.value = cid
  try {
    const res = await syncPlatformRollcallContest(cid)
    upsertPlatformMeta(res.meta)
    await loadPlatformContests(true)
    const pendingNote =
      res.pending_judgements > 0 ? `（另有 ${res.pending_judgements} 条未判提交）` : ''
    toast.success(
      `「${res.meta.contest_name}」已同步：${res.meta.team_count} 队 / ${res.pending_count} 步待揭晓${pendingNote}`,
    )
    return true
  } catch (e) {
    await loadPlatformContests(true)
    toast.error(e instanceof Error ? e.message : '同步平台比赛数据失败')
    return false
  } finally {
    syncingContestId.value = null
  }
}

async function handleTogglePlatformAutoRefresh(cid: number, enabled: boolean, intervalSec?: number) {
  try {
    const res = await updatePlatformRollcallAutoRefresh(cid, enabled, intervalSec)
    upsertPlatformMeta(res.meta)
    await loadPlatformContests(true)
  } catch (e) {
    toast.error(e instanceof Error ? e.message : '更新平台比赛自动刷新设置失败')
  }
}

async function handleResetPlatformRules(cid: number) {
  resettingContestId.value = cid
  try {
    const res = await resetPlatformRollcallRules(cid)
    upsertPlatformMeta(res.meta)
    await loadPlatformContests(true)
    toast.success(
      `已恢复平台默认规则并离线重算：${res.meta.team_count} 队 / ${res.pending_count} 步待揭晓`,
    )
  } catch (e) {
    toast.error(e instanceof Error ? e.message : '恢复平台默认规则失败')
  } finally {
    resettingContestId.value = null
  }
}

function handlePlatformRulesSaved(meta: PlatformRollcallMeta) {
  upsertPlatformMeta(meta)
  rulePanelOpen.value = false
  void loadPlatformContests(true)
}

function formatExportHtmlSuccess(
  filename: string,
  sizeBytes: number,
  inlinedLogoCount: number,
  failedLogoCount: number,
): string {
  const sizeKb = Math.max(1, Math.round(sizeBytes / 1024))
  let logoNote = ''
  if (inlinedLogoCount > 0) {
    logoNote = `，内联 ${inlinedLogoCount} 枚校徽`
      + (failedLogoCount > 0 ? `（另有 ${failedLogoCount} 枚未获取到已降级首字徽章）` : '')
  } else if (failedLogoCount > 0) {
    logoNote = `（${failedLogoCount} 枚校徽未获取到，已降级为首字徽章）`
  }
  return `已导出离线 HTML：${filename}（约 ${sizeKb} KB${logoNote}）`
}

async function handleExportPlatformHtml(meta: PlatformRollcallMeta) {
  if (exportingContestHtmlId.value !== null) return
  exportingContestHtmlId.value = meta.contest_id
  try {
    const res = await readPlatformRollcallContest(meta.contest_id)
    const overrideTitle = res.meta?.rule_override?.title
    const title = (typeof overrideTitle === 'string' && overrideTitle.trim())
      || (res.meta?.contest_name || '').trim()
      || (meta.contest_name || '').trim()
    const out = await downloadRollboardOfflineHtml({
      data: res.data,
      title,
      fallbackFilename: `contest-${meta.contest_id}`,
      sourceLabel: `平台比赛 · ${title || `contest-${meta.contest_id}`}`,
      settings: { ...settings.value },
    })
    toast.success(
      formatExportHtmlSuccess(out.filename, out.sizeBytes, out.inlinedLogoCount, out.failedLogoCount),
    )
  } catch (e) {
    toast.error(e instanceof Error ? `导出离线 HTML 失败：${e.message}` : '导出离线 HTML 失败')
  } finally {
    exportingContestHtmlId.value = null
  }
}

async function handleExportSlotHtml(slotMeta: RollcallSlotMeta) {
  if (exportingSlotHtml.value !== null) return
  exportingSlotHtml.value = slotMeta.slot
  try {
    const res = await readRollcallSlot(slotMeta.slot)
    const title = (res.slot?.contest_name || '').trim() || (slotMeta.contest_name || '').trim()
    const sourceLabel = `槽位 ${slotMeta.slot}${title ? ` · ${title}` : ''}`
    const out = await downloadRollboardOfflineHtml({
      data: res.data,
      title,
      fallbackFilename: `slot-${slotMeta.slot}`,
      sourceLabel,
      settings: { ...settings.value },
    })
    toast.success(
      formatExportHtmlSuccess(out.filename, out.sizeBytes, out.inlinedLogoCount, out.failedLogoCount),
    )
  } catch (e) {
    toast.error(e instanceof Error ? `导出离线 HTML 失败：${e.message}` : '导出离线 HTML 失败')
  } finally {
    exportingSlotHtml.value = null
  }
}

async function handleManualRefresh(slotNum: number) {
  refreshingSlot.value = slotNum
  try {
    const res = await refreshRollcallSlot(slotNum)
    await loadSlots(true)
    const pendingNote = (res.pending_judgements ?? 0) > 0
      ? `（另有 ${res.pending_judgements} 条未判提交）` : ''
    toast.success(`槽位 ${slotNum} 已更新：${res.slot.team_count} 队 / ${res.pending_count} 步待揭晓${pendingNote}`)
  } catch (e) {
    await loadSlots(true)
    toast.error(e instanceof Error ? e.message : `刷新槽位 ${slotNum} 失败（已保留原有离线快照）`)
  } finally {
    refreshingSlot.value = null
  }
}

async function handleToggleAutoRefresh(slotNum: number, enabled: boolean, intervalSec?: number) {
  try {
    await updateSlotAutoRefresh(slotNum, enabled, intervalSec)
    await loadSlots(true)
  } catch (e) {
    toast.error(e instanceof Error ? e.message : '更新自动刷新设置失败')
  }
}

async function handleClearSlot(slotNum: number) {
  if (confirmingClearSlot.value !== slotNum) {
    confirmingClearSlot.value = slotNum
    return
  }
  confirmingClearSlot.value = null
  try {
    await clearRollcallSlot(slotNum)
    if (panelMode.value === 'edit' && selectedSlotNum.value === slotNum) {
      panelMode.value = 'closed'
    }
    await loadSlots(true)
    toast.success(`槽位 ${slotNum} 已清空`)
  } catch (e) {
    toast.error(e instanceof Error ? e.message : '清空槽位失败')
  }
}

function triggerImportJson(slotNum: number) {
  jsonUploadTargetSlot.value = slotNum
  jsonFileInput.value?.click()
}

async function onJsonFileChange(ev: Event) {
  const input = ev.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  try {
    const text = await file.text()
    const parsed = JSON.parse(text) as Record<string, unknown>
    const target = jsonUploadTargetSlot.value
    const fallbackTitle = file.name.replace(/\.rboard\.json$/i, '').replace(/\.json$/i, '')
    const res = await importRollcallSlotJson(target, parsed, true, undefined)
    await loadSlots(true)
    dataSource.value = String(res.slot.slot)
    toast.success(`已导入到槽位 ${res.slot.slot}：${res.slot.contest_name || fallbackTitle}（${res.slot.team_count} 队）`)
  } catch (e) {
    toast.error(e instanceof Error ? `导入 JSON 失败：${e.message}` : '导入 JSON 失败，请检查文件格式')
  }
}

function handlePanelSaved(slotNum: number) {
  panelMode.value = 'closed'
  dataSource.value = String(slotNum)
  void loadSlots(true)
}

function openPullPanel() {
  preselectOjConfigId.value = null
  preselectOjContestId.value = null
  panelMode.value = panelMode.value === 'pull' ? 'closed' : 'pull'
}

function openOfflineEditPanel() {
  if (!selectedSlotMeta.value?.has_raw_feed) return
  panelMode.value = panelMode.value === 'edit' ? 'closed' : 'edit'
}

function setSpeedMs(ms: number) {
  if (!(VALID_SPEED_MS as readonly number[]).includes(ms)) return
  settings.value.speedMs = ms
  send('setSpeed', String(ms))
}

function stepSpeed(dir: 1 | -1) {
  const idx = VALID_SPEED_MS.indexOf(settings.value.speedMs as (typeof VALID_SPEED_MS)[number])
  const nextIdx = Math.min(VALID_SPEED_MS.length - 1, Math.max(0, (idx < 0 ? 1 : idx) + dir))
  setSpeedMs(VALID_SPEED_MS[nextIdx])
}

function onKey(e: KeyboardEvent) {
  const t = e.target as HTMLElement | null
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT')) return
  const k = e.key
  if (k === ' ') { e.preventDefault(); auto.value = !auto.value; send('toggleAuto') }
  else if (k === 'ArrowRight' || k === 'PageDown') { e.preventDefault(); send('advance') }
  else if (k === 'ArrowLeft' || k === 'PageUp' || k === 'b' || k === 'B') { e.preventDefault(); send('reverse') }
  else if (k === 'r' || k === 'R' || k === '0') send('begin')
  else if (k === 'e' || k === 'E') send('jumpEnd')
  else if (k === 'p' || k === 'P') { settings.value.pure = !settings.value.pure; send('setPure', String(settings.value.pure)) }
  else if (k === '+' || k === '=' || k === '.') stepSpeed(1)
  else if (k === '-' || k === '_' || k === ',') stepSpeed(-1)
  else if (k === ']') send('jumpRevealNext')
  else if (k === '[') send('jumpRevealPrev')
  else if (k === 'c' || k === 'C') send('jumpCeremonyNext')
}

let pollTimer: ReturnType<typeof setInterval> | null = null

onMounted(() => {
  // 处理路由直达参数
  const qOj = Number(route.query.ojConfigId)
  const qCid = typeof route.query.ojContestId === 'string' ? route.query.ojContestId : ''
  const qContestId = Number(route.query.contestId)

  if (qOj > 0 && qCid) {
    activeTab.value = 'slots'
    preselectOjConfigId.value = qOj
    preselectOjContestId.value = qCid
    panelMode.value = 'pull'
    void router.replace({ path: '/rollcall' })
  } else if (qContestId > 0) {
    activeTab.value = 'contest'
    contestId.value = qContestId
    void router.replace({ path: '/rollcall' })
  }

  void loadPlatformContests()
  void loadSlots()
  window.addEventListener('keydown', onKey)

  // 每 8 秒静默刷新平台比赛与槽位状态（完全不弹窗、不报错，仅更新时间戳与版本）
  pollTimer = setInterval(() => {
    void loadPlatformContests(true)
    void loadSlots(true)
  }, 8000)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKey)
  if (pollTimer) clearInterval(pollTimer)
})

watch(pb, (s) => {
  if (!s) return
  step.value = s.step
  total.value = s.total
  auto.value = s.auto
  if ((VALID_SPEED_MS as readonly number[]).includes(s.speedMs)) {
    settings.value.speedMs = s.speedMs
  }
  settings.value.pure = s.pure
  settings.value.giveAwards = s.giveAwards
  settings.value.stepMode = s.stepMode
  settings.value.includeStarred = s.includeStarred
})
</script>

<template>
  <div class="space-y-5 p-1">
    <input
      ref="jsonFileInput"
      type="file"
      accept=".json,.rboard.json,application/json"
      class="hidden"
      @change="onJsonFileChange"
    />

    <header class="flex flex-wrap items-start justify-between gap-4">
      <div>
        <h1 class="text-lg font-semibold">滚榜控制台（RollBoard）</h1>
        <p class="mt-1 text-sm text-muted-foreground">
          优先选择「平台比赛」一键同步并离线滚榜；也可切换至「外部比赛 / 离线槽位」直连 DOMjudge 或导入 JSON 快照。
        </p>
      </div>
      <div class="flex shrink-0 flex-wrap items-center gap-2">
        <span
          class="inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium"
          :class="live ? 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400'
                        : 'bg-muted text-muted-foreground'"
        >
          <span class="size-1.5 rounded-full" :class="live ? 'bg-emerald-500' : 'bg-muted-foreground/50'" />
          {{ liveConnectionLabel }}
        </span>

        <!-- 平台比赛页签主操作 -->
        <template v-if="activeTab === 'contest'">
          <Button
            v-if="canStartContest"
            @click="handleStartPlatformRollcall"
          >
            开始滚榜
          </Button>
          <Button
            v-else-if="canSyncAndStartContest"
            :disabled="syncingContestId === selectedContestMeta?.contest_id"
            @click="handleStartPlatformRollcall"
          >
            <Loader2
              v-if="syncingContestId === selectedContestMeta?.contest_id"
              class="mr-1.5 size-4 animate-spin"
            />
            同步并开始滚榜
          </Button>
          <Button
            v-else
            disabled
            title="请先选择一场已绑定 OJ 或已有离线快照的平台比赛"
          >
            开始滚榜
          </Button>
        </template>

        <!-- 外部比赛 / 离线槽位页签操作 -->
        <template v-else>
          <Button variant="outline" size="sm" @click="openPullPanel">
            <Plus class="mr-1.5 size-3.5" />
            从 DOMjudge 拉取比赛
          </Button>
          <Button
            variant="outline"
            size="sm"
            :title="`导入 JSON 到当前选中的槽位 ${selectedSlotNum}`"
            @click="triggerImportJson(selectedSlotNum)"
          >
            <FileUp class="mr-1.5 size-3.5" />
            导入 JSON
          </Button>
          <Button
            :disabled="!canStartSlot"
            :title="canStartSlot ? '' : '所选槽位是空的，请先从 DOMjudge 拉取比赛或导入 JSON'"
            @click="openSlotPlayer"
          >
            开始滚榜
          </Button>
        </template>
      </div>
    </header>

    <!-- 顶部双页签切换 -->
    <div
      role="tablist"
      aria-label="滚榜数据源模式"
      class="flex flex-wrap items-center gap-1 border-b"
    >
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'contest'"
        class="inline-flex items-center gap-2 border-b-2 px-3.5 py-2.5 text-sm font-medium transition-colors"
        :class="
          activeTab === 'contest'
            ? 'border-primary text-primary'
            : 'border-transparent text-muted-foreground hover:text-foreground'
        "
        @click="activeTab = 'contest'"
      >
        <Database class="size-4" />
        <span>平台比赛</span>
        <span class="rounded-full bg-muted px-1.5 py-0.5 text-[11px] font-mono text-muted-foreground">
          {{ platformContests.length }}
        </span>
      </button>

      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'slots'"
        class="inline-flex items-center gap-2 border-b-2 px-3.5 py-2.5 text-sm font-medium transition-colors"
        :class="
          activeTab === 'slots'
            ? 'border-primary text-primary'
            : 'border-transparent text-muted-foreground hover:text-foreground'
        "
        @click="activeTab = 'slots'"
      >
        <Disc3 class="size-4" />
        <span>外部比赛 / 离线槽位</span>
        <span class="hidden text-xs text-muted-foreground sm:inline">（DOMjudge 直连 / JSON / 8 槽位）</span>
        <span class="rounded-full bg-muted px-1.5 py-0.5 text-[11px] font-mono text-muted-foreground">
          {{ occupiedCount }}/8
        </span>
      </button>
    </div>

    <p
      v-if="!rollcallChannelAvailable"
      class="rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs"
    >
      当前浏览器不支持 BroadcastChannel，设置改动无法自动同步到播放台，请直接在播放台操作。
    </p>

    <!-- 后台拉到新数据时的温和提示（平台比赛模式）：绝不打断大屏，由操作员手动决定是否应用 -->
    <div
      v-if="liveContestHasNewerData"
      class="flex flex-wrap items-center justify-between gap-2 rounded-md border border-primary/40 bg-primary/10 px-3 py-2 text-xs"
    >
      <span>
        平台比赛「{{ liveContestHasNewerData.contest_name }}」后台已静默同步到更新的离线快照（{{ relativeTime(liveContestHasNewerData.last_success_at || liveContestHasNewerData.saved_at) }}），当前正在播放的大屏未被中断。
      </span>
      <Button
        size="sm"
        variant="secondary"
        class="h-7 text-xs"
        @click="send('reloadContest', String(liveContestHasNewerData.contest_id))"
      >
        应用新数据到大屏
      </Button>
    </div>

    <!-- 后台拉到新数据时的温和提示（槽位模式） -->
    <div
      v-if="liveSlotHasNewerData"
      class="flex flex-wrap items-center justify-between gap-2 rounded-md border border-primary/40 bg-primary/10 px-3 py-2 text-xs"
    >
      <span>
        槽位 {{ liveSlotHasNewerData.slot }}（{{ liveSlotHasNewerData.contest_name }}）后台已静默同步到更新的离线快照（{{ relativeTime(liveSlotHasNewerData.last_success_at || liveSlotHasNewerData.saved_at) }}），当前正在播放的大屏未被中断。
      </span>
      <Button
        size="sm"
        variant="secondary"
        class="h-7 text-xs"
        @click="send('reloadSlot', String(liveSlotHasNewerData.slot))"
      >
        应用新数据到大屏
      </Button>
    </div>

    <!-- ==================== 页签 1：平台比赛（主视图） ==================== -->
    <template v-if="activeTab === 'contest'">
      <PlatformRollcallRulePanel
        v-if="rulePanelOpen && selectedContestMeta && selectedContestMeta.has_snapshot && selectedContestMeta.has_raw_feed"
        :meta="selectedContestMeta"
        @saved="handlePlatformRulesSaved"
        @close="rulePanelOpen = false"
      />

      <section class="space-y-3 rounded-lg border p-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 class="text-sm font-semibold">平台比赛滚榜快照</h2>
            <p class="text-xs text-muted-foreground">
              直接联动「<RouterLink to="/contests" class="underline underline-offset-2 hover:text-foreground">比赛管理</RouterLink>」中的平台比赛与奖项配置，离线快照保存于本地磁盘，现场断网也可直接滚榜。
            </p>
          </div>
          <Button variant="ghost" size="sm" class="h-7 text-xs" @click="loadPlatformContests(false)">
            <RefreshCw class="mr-1 size-3" :class="loadingContests && 'animate-spin'" />
            刷新列表
          </Button>
        </div>

        <div v-if="loadingContests && platformContests.length === 0" class="flex items-center gap-2 py-8 text-xs text-muted-foreground">
          <Loader2 class="size-4 animate-spin" />
          正在加载平台比赛滚榜状态…
        </div>

        <div
          v-else-if="platformContests.length === 0"
          class="flex flex-col items-center justify-center gap-2.5 rounded-lg border border-dashed bg-muted/20 p-8 text-center"
        >
          <p class="text-sm font-medium">当前还没有平台比赛</p>
          <p class="max-w-md text-xs text-muted-foreground">
            请先前往「比赛管理」创建并绑定平台比赛，或切换到「外部比赛 / 离线槽位」直接从 DOMjudge 拉取或导入 JSON 滚榜。
          </p>
          <div class="flex flex-wrap items-center gap-2 pt-1">
            <RouterLink
              to="/contests"
              class="inline-flex h-8 items-center rounded-md bg-primary px-3 text-xs font-medium text-primary-foreground hover:bg-primary/90"
            >
              前往比赛管理
            </RouterLink>
            <Button variant="outline" size="sm" class="h-8 text-xs" @click="activeTab = 'slots'">
              切换到外部比赛 / 离线槽位
            </Button>
          </div>
        </div>

        <div
          v-else
          role="radiogroup"
          aria-label="平台比赛滚榜列表"
          class="grid auto-rows-fr grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-3"
        >
          <button
            v-for="c in platformContests"
            :key="c.contest_id"
            type="button"
            role="radio"
            :aria-checked="contestId === c.contest_id"
            class="flex cursor-pointer flex-col items-start gap-1.5 rounded-lg border p-3.5 text-left transition-[transform,box-shadow,border-color] duration-150 hover:-translate-y-px hover:shadow-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            :class="[
              !c.has_snapshot && !isArchivedContestStatus(c.contest_status) ? 'border-dashed' : '',
              contestId === c.contest_id
                ? 'border-primary bg-primary-muted shadow-sm'
                : 'border-border bg-card hover:border-primary/50',
            ]"
            @click="pickPlatformContest(c.contest_id)"
          >
            <!-- 顶行：选中状态 + 比赛状态 + 封榜标签 -->
            <span class="flex w-full flex-wrap items-center gap-1.5">
              <span
                v-if="contestId === c.contest_id"
                class="inline-flex items-center gap-1 text-[10px] font-medium text-primary"
              >
                <span aria-hidden="true">●</span>选中
              </span>
              <span
                class="rounded-full px-1.5 py-0.5 text-[10px] font-medium"
                :class="contestStatusBadgeClass(c.contest_status)"
              >
                {{ contestStatusLabel(c.contest_status) }}
              </span>
              <span
                v-if="c.has_rule_override"
                class="rounded-full bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300"
              >
                已微调规则
              </span>
              <span
                v-if="c.has_snapshot && c.freeze_enabled"
                class="ml-auto rounded-full bg-success-muted px-1.5 py-0.5 text-[10px] font-medium text-success"
              >
                封榜{{ c.freeze_minutes ? ` ${c.freeze_minutes}m` : '' }}
              </span>
              <span
                v-else-if="c.has_snapshot"
                class="ml-auto rounded-full bg-muted px-1.5 py-0.5 text-[10px] text-muted-foreground"
              >
                无封榜
              </span>
              <span
                v-else-if="c.default_freeze_minutes > 0"
                class="ml-auto rounded-full bg-muted px-1.5 py-0.5 text-[10px] text-muted-foreground"
              >
                默认封榜 {{ c.default_freeze_minutes }}m
              </span>
            </span>

            <!-- 比赛名 -->
            <span class="line-clamp-2 w-full text-sm font-semibold text-foreground">
              {{ c.contest_name }}
            </span>

            <!-- 离线快照统计 -->
            <span v-if="c.has_snapshot" class="mt-auto flex flex-wrap items-baseline gap-x-2.5 gap-y-0.5 pt-1">
              <span class="flex items-baseline gap-0.5 text-xs">
                <b class="font-mono text-sm text-foreground">{{ c.team_count }}</b>
                <span class="text-muted-foreground">队</span>
              </span>
              <span class="flex items-baseline gap-0.5 text-xs">
                <b class="font-mono text-sm text-foreground">{{ c.problem_count }}</b>
                <span class="text-muted-foreground">题</span>
              </span>
              <span class="flex items-baseline gap-0.5 text-xs">
                <b class="font-mono text-sm text-foreground">{{ c.pending_count }}</b>
                <span class="text-muted-foreground">待揭晓</span>
              </span>
              <span
                v-if="c.pending_judgements > 0"
                class="text-[11px] text-amber-600 dark:text-amber-400"
              >
                · {{ c.pending_judgements }} 未判
              </span>
            </span>
            <span v-else class="mt-auto pt-1 text-xs text-muted-foreground">
              {{ c.has_oj ? '尚未同步快照，点「同步比赛数据」即可生成' : '尚未绑定 OJ 实例' }}
            </span>

            <!-- 底行：来源说明 + 实时追踪委派徽标 / 静默自动更新小点 -->
            <span class="flex w-full items-center justify-between gap-1 text-[11px] leading-tight text-muted-foreground">
              <span class="truncate">
                {{ platformSourceLabel(c) }}
                <template v-if="c.has_snapshot && (c.last_success_at || c.saved_at)">
                  · {{ relativeTime(c.last_success_at || c.saved_at) }}
                </template>
              </span>
              <span
                v-if="c.delegated_to_live_tracker && !isArchivedContestStatus(c.contest_status)"
                class="inline-flex shrink-0 items-center gap-1 rounded-full bg-sky-500/15 px-2 py-0.5 text-[10px] font-medium text-sky-700 dark:text-sky-300"
                :title="DELEGATED_TO_LIVE_TRACKER_TITLE"
              >
                <Radio class="size-2.5" />
                由实时追踪自动同步
              </span>
              <span
                v-else-if="c.auto_refresh_enabled"
                class="inline-flex shrink-0 items-center gap-1"
                :title="
                  c.last_attempt_ok === false
                    ? `静默自动更新保持开启（每 ${c.auto_refresh_interval_sec}s）。最近一次尝试失败（已保留旧快照）：${c.last_error || '网络异常'}`
                    : `后台静默自动更新运行中（每 ${c.auto_refresh_interval_sec}s）`
                "
              >
                <span
                  class="size-1.5 rounded-full"
                  :class="c.last_attempt_ok === false ? 'bg-amber-500' : 'bg-emerald-500'"
                />
                <span>{{ c.auto_refresh_interval_sec }}s</span>
              </span>
            </span>
          </button>
        </div>

        <!-- 当前选中平台比赛操作条 -->
        <div
          v-if="selectedContestMeta"
          class="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-muted/20 px-3 py-2.5"
        >
          <div class="flex flex-wrap items-center gap-2 text-xs">
            <span class="font-semibold">{{ selectedContestMeta.contest_name }}</span>

            <!-- 归档比赛：只读提示 -->
            <template v-if="isArchivedContestStatus(selectedContestMeta.contest_status)">
              <span class="inline-flex items-center gap-1 rounded-full bg-violet-500/15 px-2 py-0.5 text-[11px] font-medium text-violet-700 dark:text-violet-300">
                <Archive class="size-3" />
                {{ selectedContestMeta.contest_status === 'archiving' ? '归档中（只读离线终榜，不访问 OJ）' : '已归档（只读离线终榜，不访问 OJ）' }}
              </span>
            </template>

            <!-- 非归档且已绑定 OJ -->
            <template v-else-if="selectedContestMeta.has_oj">
              <span class="text-muted-foreground">
                绑定：{{ selectedContestMeta.oj_config_name || `OJ #${selectedContestMeta.oj_config_id}` }}
                <template v-if="selectedContestMeta.oj_contest_id"> / {{ selectedContestMeta.oj_contest_id }}</template>
              </span>

              <Button
                variant="outline"
                size="sm"
                class="h-7 px-2.5 text-xs"
                :disabled="syncingContestId === selectedContestMeta.contest_id"
                @click="handleSyncPlatformContest(selectedContestMeta.contest_id)"
              >
                <Loader2
                  v-if="syncingContestId === selectedContestMeta.contest_id"
                  class="mr-1 size-3 animate-spin"
                />
                <RefreshCw v-else class="mr-1 size-3" />
                {{ selectedContestMeta.has_snapshot ? '立即同步' : '同步比赛数据' }}
              </Button>

              <label class="inline-flex items-center gap-1.5 pl-1">
                <Checkbox
                  :model-value="selectedContestMeta.auto_refresh_enabled"
                  @update:model-value="(v: any) => handleTogglePlatformAutoRefresh(selectedContestMeta!.contest_id, !!v, selectedContestMeta!.auto_refresh_interval_sec || 30)"
                />
                <span>静默自动更新</span>
              </label>

              <select
                v-if="selectedContestMeta.auto_refresh_enabled"
                :value="selectedContestMeta.auto_refresh_interval_sec || 30"
                class="h-7 rounded border bg-background px-1.5 text-xs"
                @change="(e) => handleTogglePlatformAutoRefresh(selectedContestMeta!.contest_id, true, Number((e.target as HTMLSelectElement).value))"
              >
                <option v-for="opt in INTERVAL_OPTIONS" :key="opt.sec" :value="opt.sec">
                  每 {{ opt.label }}
                </option>
              </select>

              <span
                v-if="selectedContestMeta.delegated_to_live_tracker"
                class="inline-flex items-center gap-1 rounded-full bg-sky-500/15 px-2 py-0.5 text-[11px] font-medium text-sky-700 dark:text-sky-300"
                :title="DELEGATED_TO_LIVE_TRACKER_TITLE"
              >
                <Radio class="size-3" />
                由实时追踪自动同步
              </span>

              <span
                v-else-if="!selectedContestMeta.auto_refresh_enabled && selectedContestMeta.auto_stopped_reason"
                class="rounded-full bg-muted px-2 py-0.5 text-[11px] text-muted-foreground"
              >
                {{ formatAutoStopReason(selectedContestMeta.auto_stopped_reason) }}
              </span>

              <span
                v-if="selectedContestMeta.last_attempt_ok === false && selectedContestMeta.last_error"
                class="inline-flex items-center gap-1 rounded-full bg-amber-500/15 px-2 py-0.5 text-[11px] text-amber-800 dark:text-amber-300"
                :title="selectedContestMeta.last_error"
              >
                <AlertTriangle class="size-3 shrink-0" />
                最近同步失败（已保留旧快照）
              </span>
            </template>

            <!-- 非归档且未绑定 OJ -->
            <template v-else>
              <span class="text-muted-foreground">
                未绑定 OJ（请前往「比赛管理」关联 DOMjudge 比赛后同步）
              </span>
            </template>
          </div>

          <div class="flex flex-wrap items-center gap-1.5">
            <Button
              v-if="selectedContestMeta.has_snapshot && selectedContestMeta.has_raw_feed"
              variant="outline"
              size="sm"
              class="h-7 px-2.5 text-xs"
              @click="rulePanelOpen = !rulePanelOpen"
            >
              <SlidersHorizontal class="mr-1 size-3" />
              调封榜 / 分组 / 奖牌（临时微调）
            </Button>

            <Button
              v-if="selectedContestMeta.has_snapshot && selectedContestMeta.has_rule_override"
              variant="ghost"
              size="sm"
              class="h-7 px-2 text-xs text-amber-700 hover:text-amber-800 dark:text-amber-300"
              :disabled="resettingContestId === selectedContestMeta.contest_id"
              @click="handleResetPlatformRules(selectedContestMeta.contest_id)"
            >
              <Loader2
                v-if="resettingContestId === selectedContestMeta.contest_id"
                class="mr-1 size-3 animate-spin"
              />
              <RotateCcw v-else class="mr-1 size-3" />
              恢复平台默认
            </Button>

            <a
              v-if="selectedContestMeta.has_snapshot"
              :href="exportPlatformRollcallJsonUrl(selectedContestMeta.contest_id)"
              download
              class="inline-flex h-7 items-center gap-1 rounded-md border border-input bg-background px-2.5 text-xs font-medium hover:bg-accent hover:text-accent-foreground"
            >
              <Download class="size-3" />
              导出 JSON
            </a>

            <Button
              v-if="selectedContestMeta.has_snapshot"
              variant="outline"
              size="sm"
              class="h-7 px-2.5 text-xs"
              :disabled="exportingContestHtmlId !== null"
              @click="handleExportPlatformHtml(selectedContestMeta)"
            >
              <Loader2
                v-if="exportingContestHtmlId === selectedContestMeta.contest_id"
                class="mr-1 size-3 animate-spin"
              />
              <Download v-else class="mr-1 size-3" />
              {{ exportingContestHtmlId === selectedContestMeta.contest_id ? '导出中…' : '导出离线 HTML' }}
            </Button>
          </div>
        </div>

        <p
          v-if="contestHasFreeze === false"
          class="text-xs text-amber-600 dark:text-amber-400"
        >
          所选平台比赛当前封榜时长为 0，滚榜只能扫榜、不会有揭晓步骤；可点击上方「调封榜 / 分组 / 奖牌（临时微调）」离线临时改为 60 分钟（不改动原比赛配置）。
        </p>
        <p v-if="contestError" class="text-xs text-amber-600 dark:text-amber-400">
          {{ contestError }}
        </p>
      </section>
    </template>

    <!-- ==================== 页签 2：外部比赛 / 离线槽位 ==================== -->
    <template v-else>
      <!-- DOMjudge 直连拉取 / 离线重算规则面板 -->
      <OjDirectImportPanel
        v-if="panelMode !== 'closed'"
        :slots="slots"
        :selected-slot="selectedSlotNum"
        :initial-oj-config-id="preselectOjConfigId"
        :initial-oj-contest-id="preselectOjContestId"
        :editing-slot-meta="panelMode === 'edit' ? selectedSlotMeta : null"
        @saved="handlePanelSaved"
        @close="panelMode = 'closed'"
      />

      <!-- 8 槽位离线快照 -->
      <section class="space-y-3 rounded-lg border p-4">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h2 class="text-sm font-semibold">离线快照槽位（共 8 槽）</h2>
            <p class="text-xs text-muted-foreground">
              用于外部 DOMjudge 比赛直连、导入离线 JSON 或分槽子榜演练；所有槽位均保存在本地磁盘，现场断网可直接离线滚榜。也可在
              <RouterLink to="/accounts" class="underline underline-offset-2 hover:text-foreground">OJ 概览</RouterLink>
              或
              <RouterLink to="/contests" class="underline underline-offset-2 hover:text-foreground">比赛管理</RouterLink>
              中导入。
            </p>
          </div>
          <Button variant="ghost" size="sm" class="h-7 text-xs" @click="loadSlots(false)">
            <RefreshCw class="mr-1 size-3" />刷新槽位
          </Button>
        </div>

        <div
          role="radiogroup"
          aria-label="滚榜离线快照槽位"
          class="grid auto-rows-fr grid-cols-2 gap-2.5 lg:grid-cols-4"
        >
          <button
            v-for="s in slots"
            :key="s.slot"
            type="button"
            role="radio"
            :aria-checked="dataSource === String(s.slot)"
            class="flex cursor-pointer flex-col items-start gap-1.5 rounded-lg border p-3 text-left transition-[transform,box-shadow,border-color] duration-150 hover:-translate-y-px hover:shadow-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            :class="[
              !s.occupied ? 'border-dashed opacity-75 hover:opacity-100' : '',
              dataSource === String(s.slot)
                ? 'border-primary bg-primary-muted shadow-sm'
                : 'border-border bg-card hover:border-primary/50',
            ]"
            @click="pickSource(s.slot)"
          >
            <span class="flex w-full items-center gap-1.5">
              <span
                v-if="dataSource === String(s.slot)"
                class="inline-flex items-center gap-1 text-[10px] font-medium text-primary"
              >
                <span aria-hidden="true">●</span>选中
              </span>
              <span class="text-sm font-semibold">槽位 {{ s.slot }}</span>
              <span
                v-if="s.occupied && s.freeze_enabled"
                class="ml-auto rounded-full bg-success-muted px-1.5 py-0.5 text-[10px] font-medium text-success"
              >
                封榜{{ s.freeze_minutes ? ` ${s.freeze_minutes}m` : '' }}
              </span>
              <span
                v-else-if="s.occupied"
                class="ml-auto rounded-full bg-muted px-1.5 py-0.5 text-[10px] text-muted-foreground"
              >
                无封榜
              </span>
            </span>

            <span
              class="line-clamp-2 w-full text-xs"
              :class="s.occupied ? 'font-medium text-foreground/90' : 'italic text-muted-foreground'"
            >
              {{ s.occupied ? (s.contest_name || '（无标题）') : '空槽位（可拉取或导入 JSON）' }}
            </span>

            <span v-if="s.occupied" class="mt-auto flex flex-wrap gap-x-2.5 gap-y-0.5 pt-1">
              <span class="flex items-baseline gap-0.5 text-xs">
                <b class="font-mono text-sm text-foreground">{{ s.team_count }}</b>
                <span class="text-muted-foreground">队</span>
              </span>
              <span class="flex items-baseline gap-0.5 text-xs">
                <b class="font-mono text-sm text-foreground">{{ s.problem_count }}</b>
                <span class="text-muted-foreground">题</span>
              </span>
              <span class="flex items-baseline gap-0.5 text-xs">
                <b class="font-mono text-sm text-foreground">{{ s.pending_count }}</b>
                <span class="text-muted-foreground">待揭晓</span>
              </span>
              <span
                v-if="(s.pending_judgements ?? 0) > 0"
                class="text-[11px] text-amber-600 dark:text-amber-400"
              >
                · {{ s.pending_judgements }} 未判
              </span>
            </span>
            <span v-else class="mt-auto" />

            <span v-if="s.occupied" class="flex w-full items-center justify-between gap-1 text-[11px] leading-tight text-muted-foreground">
              <span class="truncate">
                {{ sourceTypeLabel(s) }} · {{ relativeTime(s.last_success_at || s.saved_at) }}
              </span>
              <span
                v-if="s.auto_refresh_enabled"
                class="inline-flex shrink-0 items-center gap-1"
                :title="s.last_attempt_ok === false
                  ? `自动更新保持开启（每 ${s.auto_refresh_interval_sec ?? 30}s）。最近一次尝试失败（已保留旧快照）：${s.last_error || '网络异常'}`
                  : `后台自动更新运行中（每 ${s.auto_refresh_interval_sec ?? 30}s）`"
              >
                <span
                  class="size-1.5 rounded-full"
                  :class="s.last_attempt_ok === false ? 'bg-amber-500' : 'bg-emerald-500'"
                />
                <span>{{ s.auto_refresh_interval_sec ?? 30 }}s</span>
              </span>
            </span>
            <span v-else class="text-[11px] leading-tight text-muted-foreground">
              点上方拉取或导入 JSON
            </span>
          </button>
        </div>

        <!-- 当前选中槽位操作条 -->
        <div
          v-if="selectedSlotMeta && selectedSlotMeta.occupied"
          class="flex flex-wrap items-center justify-between gap-2 rounded-md border bg-muted/20 px-3 py-2"
        >
          <div class="flex flex-wrap items-center gap-2 text-xs">
            <span class="font-semibold">槽位 {{ selectedSlotMeta.slot }}</span>
            <template v-if="selectedSlotMeta.occupied && selectedSlotMeta.oj_config_id && selectedSlotMeta.oj_contest_id">
              <span class="text-muted-foreground">
                绑定：{{ selectedSlotMeta.oj_config_name || `OJ #${selectedSlotMeta.oj_config_id}` }} / {{ selectedSlotMeta.oj_contest_id }}
              </span>
              <Button
                variant="outline"
                size="sm"
                class="h-7 px-2.5 text-xs"
                :disabled="refreshingSlot === selectedSlotMeta.slot"
                @click="handleManualRefresh(selectedSlotMeta.slot)"
              >
                <Loader2 v-if="refreshingSlot === selectedSlotMeta.slot" class="mr-1 size-3 animate-spin" />
                <RefreshCw v-else class="mr-1 size-3" />
                手动更新
              </Button>

              <label class="inline-flex items-center gap-1.5 pl-1">
                <Checkbox
                  :model-value="!!selectedSlotMeta.auto_refresh_enabled"
                  @update:model-value="(v: any) => handleToggleAutoRefresh(selectedSlotMeta!.slot, !!v, selectedSlotMeta!.auto_refresh_interval_sec ?? 30)"
                />
                <span>自动更新</span>
              </label>
              <select
                v-if="selectedSlotMeta.auto_refresh_enabled"
                :value="selectedSlotMeta.auto_refresh_interval_sec ?? 30"
                class="h-7 rounded border bg-background px-1.5 text-xs"
                @change="(e) => handleToggleAutoRefresh(selectedSlotMeta!.slot, true, Number((e.target as HTMLSelectElement).value))"
              >
                <option v-for="opt in INTERVAL_OPTIONS" :key="opt.sec" :value="opt.sec">
                  每 {{ opt.label }}
                </option>
              </select>
            </template>
          </div>

          <div class="flex flex-wrap items-center gap-1.5">
            <Button
              v-if="selectedSlotMeta.occupied && selectedSlotMeta.has_raw_feed"
              variant="outline"
              size="sm"
              class="h-7 px-2.5 text-xs"
              @click="openOfflineEditPanel"
            >
              <SlidersHorizontal class="mr-1 size-3" />
              调分组 / 奖牌 / 封榜（离线）
            </Button>

            <a
              v-if="selectedSlotMeta.occupied"
              :href="exportRollcallSlotJsonUrl(selectedSlotMeta.slot)"
              download
              class="inline-flex h-7 items-center gap-1 rounded-md border border-input bg-background px-2.5 text-xs font-medium hover:bg-accent hover:text-accent-foreground"
            >
              <Download class="size-3" />
              导出 JSON
            </a>

            <Button
              v-if="selectedSlotMeta.occupied"
              variant="outline"
              size="sm"
              class="h-7 px-2.5 text-xs"
              :disabled="exportingSlotHtml !== null"
              @click="handleExportSlotHtml(selectedSlotMeta)"
            >
              <Loader2
                v-if="exportingSlotHtml === selectedSlotMeta.slot"
                class="mr-1 size-3 animate-spin"
              />
              <Download v-else class="mr-1 size-3" />
              {{ exportingSlotHtml === selectedSlotMeta.slot ? '导出中…' : '导出离线 HTML' }}
            </Button>

            <Button
              v-if="selectedSlotMeta.occupied"
              variant="ghost"
              size="sm"
              class="h-7 px-2 text-xs"
              :class="confirmingClearSlot === selectedSlotMeta.slot ? 'text-destructive' : 'text-muted-foreground'"
              @click="handleClearSlot(selectedSlotMeta.slot)"
            >
              <Trash2 class="mr-1 size-3" />
              {{ confirmingClearSlot === selectedSlotMeta.slot ? '确认清空' : '清空' }}
            </Button>
          </div>
        </div>

        <p
          v-if="sourceHasFreeze === false"
          class="text-xs text-amber-600 dark:text-amber-400"
        >
          选中的槽位当前封榜时长为 0，滚榜只能扫榜、不会有揭晓步骤；如果是 OJ 直连槽位，点上方「调分组 / 奖牌 / 封榜（离线）」即可直接改成 60 分钟。
        </p>
        <p v-if="dataError" class="text-xs text-amber-600 dark:text-amber-400">
          {{ dataError }}
        </p>
        <p v-if="occupiedCount === 0" class="text-xs text-muted-foreground">
          8 个槽位目前都是空的。点击右上角「从 DOMjudge 拉取比赛」或选中任一槽位「导入 JSON」即可开始。
        </p>
      </section>
    </template>

    <!-- 实时遥控 & RollBoard 播放设置（两种页签共用） -->
    <section class="space-y-4 rounded-lg border p-4">
      <div class="flex items-center justify-between">
        <h2 class="text-sm font-semibold">远程播放控制</h2>
        <span class="font-mono text-xs text-muted-foreground">
          第 {{ step }} / {{ total }} 步
          <span v-if="pb?.counts?.reveals"> · {{ pb.counts.reveals }} 揭晓 / {{ pb.counts.ceremonies }} 荣誉</span>
        </span>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <Button variant="outline" size="sm" @click="send('begin')">↺ 回到封榜</Button>
        <Button variant="outline" size="sm" @click="send('reverse')">◀ 上一步</Button>
        <Button variant="outline" size="sm" @click="send('advance')">下一步 ▶</Button>
        <Button
          :variant="auto ? 'default' : 'outline'"
          size="sm"
          @click="auto = !auto; send('toggleAuto')"
        >
          {{ auto ? '❚❚ 暂停自动' : '▶ 自动滚榜' }}
        </Button>
        <Button variant="outline" size="sm" @click="send('jumpRevealNext')">⏭ 下一个揭晓</Button>
        <Button variant="outline" size="sm" @click="send('jumpCeremonyNext')">★ 下一个荣誉</Button>
        <Button variant="outline" size="sm" @click="send('jumpEnd')">⏭ 终榜</Button>
      </div>

      <div class="flex flex-wrap items-center gap-2">
        <span class="text-xs text-muted-foreground">播放速度：</span>
        <Button
          v-for="opt in SPEED_OPTIONS"
          :key="opt.ms"
          :variant="settings.speedMs === opt.ms ? 'default' : 'outline'"
          size="sm"
          class="h-7 px-2.5 text-xs"
          @click="setSpeedMs(opt.ms)"
        >
          {{ opt.label }}
        </Button>
        <span class="ml-2 font-mono text-xs text-muted-foreground">当前 {{ speedLabel }}</span>
      </div>

      <div class="grid gap-3 pt-1 sm:grid-cols-2 lg:grid-cols-3">
        <label class="flex items-center gap-2 text-sm">
          <Checkbox
            :model-value="settings.pure"
            @update:model-value="(v: any) => { settings.pure = !!v; send('setPure', String(settings.pure)) }"
          />
          纯净大屏模式（仅榜单）
        </label>
        <label class="flex items-center gap-2 text-sm">
          <Checkbox
            :model-value="settings.giveAwards"
            @update:model-value="(v: any) => { settings.giveAwards = !!v; send('setGiveAwards', String(settings.giveAwards)) }"
          />
          插入一血与获奖播报
        </label>
        <label class="flex items-center gap-2 text-sm">
          <Checkbox
            :model-value="settings.includeStarred"
            @update:model-value="(v: any) => { settings.includeStarred = !!v; send('setIncludeStarred', String(settings.includeStarred)) }"
          />
          打星队计入正式排名
        </label>
        <label class="flex items-center gap-2 text-sm">
          <Checkbox
            :model-value="settings.animation"
            @update:model-value="(v: any) => { settings.animation = !!v; send('setAnimation', String(settings.animation)) }"
          />
          平滑上移与焦点滑行动效
        </label>
        <label class="flex items-center gap-2 text-sm">
          <Checkbox
            :model-value="settings.sound"
            @update:model-value="(v: any) => { settings.sound = !!v; send('setSound', String(settings.sound)) }"
          />
          揭晓与颁奖音效
        </label>
        <label class="flex items-center gap-2 text-sm">
          <span class="text-muted-foreground">揭晓粒度</span>
          <select
            :value="settings.stepMode"
            class="h-8 rounded-md border bg-background px-2 text-xs"
            @change="(e) => {
              const v = (e.target as HTMLSelectElement).value as RollboardStepMode
              settings.stepMode = v
              send('setStepMode', v)
            }"
          >
            <option value="problem">一队一题（ICPC 标准）</option>
            <option value="submission">逐条提交</option>
          </select>
        </label>
      </div>

      <div class="flex flex-wrap items-center gap-2 pt-1">
        <Button variant="ghost" size="sm" @click="send('closeSplash', 'true')">关闭序幕并开始巡礼</Button>
        <Button variant="ghost" size="sm" @click="send('skipPan', 'true')">跳过开场巡礼</Button>
        <Button variant="ghost" size="sm" @click="send('toggleTheme')">切换深色 / 浅色主题</Button>
      </div>
    </section>

    <!-- 快捷键 -->
    <section class="rounded-lg border p-4">
      <h2 class="mb-2 text-sm font-semibold">快捷键（控制台与播放台均可用）</h2>
      <dl class="grid grid-cols-2 gap-x-6 gap-y-1.5 text-sm sm:grid-cols-4">
        <div class="flex justify-between gap-2"><dt><kbd>空格</kbd></dt><dd class="text-muted-foreground">播放 / 暂停</dd></div>
        <div class="flex justify-between gap-2"><dt><kbd>→</kbd> / <kbd>←</kbd></dt><dd class="text-muted-foreground">单步前进 / 回退</dd></div>
        <div class="flex justify-between gap-2"><dt><kbd>R</kbd> / <kbd>0</kbd></dt><dd class="text-muted-foreground">回到封榜</dd></div>
        <div class="flex justify-between gap-2"><dt><kbd>E</kbd></dt><dd class="text-muted-foreground">跳到终榜</dd></div>
        <div class="flex justify-between gap-2"><dt><kbd>.</kbd> / <kbd>,</kbd></dt><dd class="text-muted-foreground">加速 / 减速</dd></div>
        <div class="flex justify-between gap-2"><dt><kbd>]</kbd> / <kbd>[</kbd></dt><dd class="text-muted-foreground">下 / 上一揭晓</dd></div>
        <div class="flex justify-between gap-2"><dt><kbd>C</kbd></dt><dd class="text-muted-foreground">下一荣誉时刻</dd></div>
        <div class="flex justify-between gap-2"><dt><kbd>P</kbd></dt><dd class="text-muted-foreground">纯净模式</dd></div>
      </dl>
    </section>
  </div>
</template>
