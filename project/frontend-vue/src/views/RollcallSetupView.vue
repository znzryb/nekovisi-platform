<script setup lang="ts">
/**
 * RollBoard 滚榜控制台（/rollcall）。
 *
 * - 8 个离线持久化槽位（支持从 DOMjudge 已有比赛直接拉取、从本地比赛榜单存入、或上传/导出 .rboard.json）
 * - 后台常驻静默自动更新（失败零弹窗、永不自动关停、保留最后一份成功离线快照）
 * - 支持离线调整分组角色/合并算奖组/奖牌配额/封榜时长并秒重算
 * - 通过 BroadcastChannel 实时遥控全屏播放台（/rc-play）；后台更新绝不打断正在播放的大屏
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { toast } from 'vue-sonner'
import {
  Download,
  FileUp,
  Loader2,
  Plus,
  RefreshCw,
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
  exportRollcallSlotJsonUrl,
  importRollcallSlotJson,
  listRollcallSlots,
  refreshRollcallSlot,
  updateSlotAutoRefresh,
  type RollcallSlotMeta,
} from '@/api/rollcall'
import OjDirectImportPanel from '@/components/rollcall/OjDirectImportPanel.vue'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'

const route = useRoute()
const router = useRouter()

const slots = ref<RollcallSlotMeta[]>([])
const dataSource = ref<string>('1')
const contestId = ref<number | null>(null)
const dataError = ref('')

// 面板展开状态：直连拉取 / 离线重算编辑
const panelMode = ref<'closed' | 'pull' | 'edit'>('closed')
const preselectOjConfigId = ref<number | null>(null)
const preselectOjContestId = ref<string | null>(null)

// 单槽操作态
const refreshingSlot = ref<number | null>(null)
const confirmingClearSlot = ref<number | null>(null)
const jsonFileInput = ref<HTMLInputElement | null>(null)
const jsonUploadTargetSlot = ref<number>(1)

async function loadSlots(silent = false) {
  try {
    slots.value = await listRollcallSlots()
    if (!silent) dataError.value = ''
  } catch (e) {
    // 后台轮询完全静默，不弹通知也不覆盖已有状态
    if (!silent) {
      dataError.value = e instanceof Error ? e.message : String(e)
    }
  }
}

const selectedSlotNum = computed(() => Number(dataSource.value) || 1)
const selectedSlotMeta = computed<RollcallSlotMeta | null>(
  () => slots.value.find((s) => s.slot === selectedSlotNum.value) ?? null,
)

const sourceHasFreeze = computed<boolean | null>(() => {
  const s = selectedSlotMeta.value
  if (!s?.occupied) return null
  return s.freeze_enabled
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

function sourceTypeLabel(s: RollcallSlotMeta): string {
  if (s.source_type === 'oj_direct') return 'OJ 直连'
  if (s.source_type === 'json_import') return '离线 JSON'
  return '比赛快照'
}

const occupiedCount = computed(() => slots.value.filter((s) => s.occupied).length)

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

/** 当前播放大屏正在播放的槽位是否已有更新版本的离线快照（后台刷新静默落盘，不自动打断大屏） */
const liveSlotHasNewerData = computed(() => {
  if (!live.value || !pb.value?.slot) return null
  const s = slots.value.find((x) => x.slot === pb.value?.slot)
  if (!s?.occupied || s.data_revision == null || pb.value.dataRevision == null) return null
  return s.data_revision > pb.value.dataRevision ? s : null
})

const canStart = computed(() => !!selectedSlotMeta.value?.occupied)

watch([dataSource, slots], ([ds, list]) => {
  const s = list.find((x) => String(x.slot) === ds)
  if (s?.occupied && s.contest_id != null) {
    contestId.value = s.contest_id
  }
}, { immediate: true })

function openPlayer() {
  if (!canStart.value) {
    dataError.value = `槽位 ${dataSource.value} 是空的，请先拉取比赛或导入 JSON`
    return
  }
  dataError.value = ''
  const effContest = contestId.value ?? selectedSlotMeta.value?.contest_id ?? null
  const q = new URLSearchParams({
    contest: effContest != null ? String(effContest) : '',
    slot: dataSource.value,
    awards: String(settings.value.giveAwards),
    pure: settings.value.pure ? '1' : '0',
    stepMode: settings.value.stepMode,
    starred: String(settings.value.includeStarred),
    speedMs: String(settings.value.speedMs),
  })
  window.open(`/rc-play?${q}`, 'nekovisi-rollcall', 'noopener,width=1920,height=1080')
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

let slotPollTimer: ReturnType<typeof setInterval> | null = null

onMounted(() => {
  void loadSlots()
  window.addEventListener('keydown', onKey)

  // 从 OJ 概览页跳转过来时自动打开直连拉取面板并预选比赛
  const qOj = Number(route.query.ojConfigId)
  const qCid = typeof route.query.ojContestId === 'string' ? route.query.ojContestId : ''
  if (qOj > 0 && qCid) {
    preselectOjConfigId.value = qOj
    preselectOjContestId.value = qCid
    panelMode.value = 'pull'
    void router.replace({ path: '/rollcall' })
  }

  // 每 8 秒静默刷新槽位状态（完全不弹窗、不报错，仅更新时间戳与 data_revision）
  slotPollTimer = setInterval(() => { void loadSlots(true) }, 8000)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKey)
  if (slotPollTimer) clearInterval(slotPollTimer)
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
          支持直接拉取 DOMjudge 已有比赛、8 槽位离线保存与静默自动更新。选好槽位后点「开始滚榜」在新窗口打开全屏大屏。
        </p>
      </div>
      <div class="flex shrink-0 flex-wrap items-center gap-2">
        <span
          class="inline-flex items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium"
          :class="live ? 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400'
                        : 'bg-muted text-muted-foreground'"
        >
          <span class="size-1.5 rounded-full" :class="live ? 'bg-emerald-500' : 'bg-muted-foreground/50'" />
          {{ live ? `播放台已连接${pb?.slot ? `（槽位 ${pb.slot}）` : ''}` : '播放台未打开' }}
        </span>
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
          :disabled="!canStart"
          :title="canStart ? '' : '所选槽位是空的，请先从 DOMjudge 拉取比赛或导入 JSON'"
          @click="openPlayer"
        >
          开始滚榜
        </Button>
      </div>
    </header>

    <p
      v-if="!rollcallChannelAvailable"
      class="rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs"
    >
      当前浏览器不支持 BroadcastChannel，设置改动无法自动同步到播放台，请直接在播放台操作。
    </p>

    <!-- 后台拉到新数据时的温和提示：绝不打断大屏，由操作员手动决定是否应用 -->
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
    <section class="rounded-lg border p-4 space-y-3">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h2 class="text-sm font-semibold">离线快照槽位（共 8 槽）</h2>
          <p class="text-xs text-muted-foreground">
            所有槽位均保存在本地磁盘，现场断网可直接离线滚榜；也可在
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
          class="flex flex-col items-start gap-1.5 rounded-lg border p-3 text-left transition-[transform,box-shadow,border-color] duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring cursor-pointer hover:-translate-y-px hover:shadow-md"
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
            :class="s.occupied ? 'text-foreground/90 font-medium' : 'italic text-muted-foreground'"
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
            <!-- 静默自动更新状态点：绝不弹窗，仅角落极轻指示，悬停看上次尝试情况 -->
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

    <!-- 实时遥控 & RollBoard 播放设置 -->
    <section class="rounded-lg border p-4 space-y-4">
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
