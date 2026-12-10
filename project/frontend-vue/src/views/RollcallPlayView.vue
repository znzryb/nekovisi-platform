<script setup lang="ts">
/**
 * RollBoard 滚榜播放台（全屏独立页 /rc-play）。
 *
 * 数据来源（URL query 参数）：
 *   source=contest&contest=ID → 读该平台比赛的离线滚榜快照（不连 OJ，支持静默热更新）
 *   slot=1..8                 → 读该槽位的快照（不连 OJ，现场断网也能滚）
 *   slot=live&contest=ID      → 调 preview 实时拉一次（已归档比赛自动读本地归档）
 *   无参数                    → 回落到内置 rollboard/1 演示数据
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'

import RollboardStage, { type RollboardPlaybackState } from '@/components/rollcall/RollboardStage.vue'
import { normalize, validate } from '@/components/rollcall/rollboardSchema'
import {
  attachRollcallListener, detachRollcallListener, reportRollcallState,
} from '@/composables/useRollcallChannel'
import type { RollcallState } from '@/composables/useRollcallChannel'
import { previewRollcall, readPlatformRollcallContest, readRollcallSlot } from '@/api/rollcall'
import { DEFAULT_SETUP, loadSetup } from '@/composables/rollcallSetupPersist'
import { DEMO_ROLLCALL_DATA } from '@/data/demoRollcallData'
import type { AnyRollcallData, RollboardCommand, RollboardCommandName } from '@/types/rollcall'

const route = useRoute()
const q = route.query

const data = ref<AnyRollcallData>(DEMO_ROLLCALL_DATA)
const loadError = ref('')
const loading = ref(true)
const sourceLabel = ref('演示数据')
const loadedSourceKind = ref<'slot' | 'contest' | 'demo'>('demo')
const loadedSlot = ref<number | null>(null)
const loadedContestId = ref<number | null>(null)
const loadedRevision = ref<number | null>(null)

const seq = ref(0)
const command = ref<RollboardCommand | undefined>()

const persisted = { ...DEFAULT_SETUP, ...loadSetup() }
const initialGiveAwards = q.awards === 'false' ? false : (q.awards === 'true' ? true : persisted.giveAwards)
const initialPure = q.pure === '0' || q.pure === 'false' ? false : (q.pure === '1' || q.pure === 'true' ? true : persisted.pure)
const initialStepMode = q.stepMode === 'submission' ? 'submission' : (q.stepMode === 'problem' ? 'problem' : persisted.stepMode)
const initialIncludeStarred = q.starred === 'false' ? false : (q.starred === 'true' ? true : persisted.includeStarred)
const initialSpeedMs = Number(q.speedMs) || persisted.speedMs

const stage = ref<InstanceType<typeof RollboardStage> | null>(null)

let appliedOnce = false
function applyPersisted() {
  if (appliedOnce || !stage.value) return
  appliedOnce = true
  stage.value.applySettings({
    speedMs: initialSpeedMs,
    stepMode: initialStepMode,
    giveAwards: initialGiveAwards,
    includeStarred: initialIncludeStarred,
    animation: persisted.animation,
    sound: persisted.sound,
    focusStyle: persisted.focusStyle,
    pure: initialPure,
  })
}
watch(stage, applyPersisted)

function push(name: RollboardCommandName, payload?: string) {
  seq.value += 1
  command.value = { name, seq: seq.value, payload }
}

function readState(): RollcallState {
  const base = stage.value?.getState() ?? {
    step: 0,
    total: 0,
    view: 'splash' as const,
    auto: false,
    speed: 1,
    speedMs: 1000,
    stepMode: 'problem' as const,
    giveAwards: true,
    includeStarred: false,
    pure: true,
    focusPosition: 0,
    counts: { rows: 0, reveals: 0, awards: 0, ceremonies: 0, firstBloods: 0 },
  }
  return {
    ...base,
    sourceKind: loadedSourceKind.value,
    slot: loadedSlot.value,
    contestId: loadedContestId.value,
    dataRevision: loadedRevision.value,
  }
}

function handleStageState(stageState: RollboardPlaybackState) {
  reportRollcallState({
    ...stageState,
    sourceKind: loadedSourceKind.value,
    slot: loadedSlot.value,
    contestId: loadedContestId.value,
    dataRevision: loadedRevision.value,
  })
}

function onCommand(name: RollboardCommandName, payload?: string) {
  if (name === 'reloadSlot') {
    const targetSlot = payload && /^[1-8]$/.test(payload) ? Number(payload) : loadedSlot.value
    if (targetSlot != null) {
      void reloadSlotInPlace(targetSlot)
    }
    return
  }
  if (name === 'reloadContest') {
    const parsed = payload ? Number(payload) : NaN
    const targetContestId = Number.isFinite(parsed) && parsed > 0 ? parsed : loadedContestId.value
    if (targetContestId != null && targetContestId > 0) {
      void reloadContestInPlace(targetContestId)
    }
    return
  }
  push(name, payload)
}

async function reloadSlotInPlace(slotNum: number) {
  try {
    const r = await readRollcallSlot(slotNum)
    const normalized = normalize(r.data)
    const checked = validate(normalized)
    if (!checked.ok) return
    data.value = r.data
    loadedSourceKind.value = 'slot'
    loadedSlot.value = slotNum
    loadedContestId.value = r.slot.contest_id ?? null
    loadedRevision.value = r.slot.data_revision ?? null
    sourceLabel.value = `槽位 ${slotNum}${r.slot.contest_name ? ` · ${r.slot.contest_name}` : ''}`
    reportRollcallState(readState())
  } catch {
    // 静默兜底：保持当前正在播放的数据不中断
  }
}

async function reloadContestInPlace(cid: number) {
  try {
    const r = await readPlatformRollcallContest(cid)
    const normalized = normalize(r.data)
    const checked = validate(normalized)
    if (!checked.ok) return
    data.value = r.data
    loadedSourceKind.value = 'contest'
    loadedSlot.value = null
    loadedContestId.value = cid
    loadedRevision.value = r.meta.data_revision ?? null
    sourceLabel.value = `平台比赛 · ${r.meta.contest_name}`
    reportRollcallState(readState())
  } catch {
    // 静默兜底：保持当前正在播放的数据不中断
  }
}

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const rawSource = typeof q.source === 'string' ? q.source : ''
    const rawSlot = typeof q.slot === 'string' ? q.slot : ''
    const contestId = Number(q.contest) || 0

    if (rawSource === 'contest' && contestId > 0) {
      const r = await readPlatformRollcallContest(contestId)
      data.value = r.data
      loadedSourceKind.value = 'contest'
      loadedSlot.value = null
      loadedContestId.value = contestId
      loadedRevision.value = r.meta.data_revision ?? null
      sourceLabel.value = `平台比赛 · ${r.meta.contest_name}`
    } else if (rawSlot && /^[1-8]$/.test(rawSlot)) {
      const slotNum = Number(rawSlot)
      const r = await readRollcallSlot(slotNum)
      data.value = r.data
      loadedSourceKind.value = 'slot'
      loadedSlot.value = slotNum
      loadedContestId.value = r.slot.contest_id ?? null
      loadedRevision.value = r.slot.data_revision ?? null
      sourceLabel.value = `槽位 ${rawSlot}${r.slot.contest_name ? ` · ${r.slot.contest_name}` : ''}`
    } else if (rawSlot === 'live' && contestId > 0) {
      const r = await previewRollcall(contestId)
      data.value = r.data
      loadedSourceKind.value = 'contest'
      loadedSlot.value = null
      loadedContestId.value = contestId
      loadedRevision.value = null
      sourceLabel.value = `${r.source === 'archive' ? '档案' : '实时'} · ${r.contest_name}`
      if (r.warnings.length) console.warn('[rollboard] 后端告警:', r.warnings)
    } else {
      data.value = DEMO_ROLLCALL_DATA
      loadedSourceKind.value = 'demo'
      loadedSlot.value = null
      loadedContestId.value = null
      loadedRevision.value = null
      sourceLabel.value = '演示数据（未指定数据源）'
    }

    // 预校验（自动兼容旧版 Resolver 快照）
    const normalized = normalize(data.value)
    const checked = validate(normalized)
    if (!checked.ok) {
      throw new Error(checked.errors.join('；'))
    }
    if (checked.warnings.length) console.warn('[rollboard]', checked.warnings)
  } catch (e) {
    loadError.value = e instanceof Error ? e.message : String(e)
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await load()
  const w = window as unknown as Record<string, unknown>
  w.__dbg = () => stage.value?.getDebug()

  attachRollcallListener({ onCommand, getState: readState })
})

onBeforeUnmount(() => {
  detachRollcallListener()
})
</script>

<template>
  <div class="fixed inset-0 bg-[#05070b]">
    <RollboardStage
      v-if="!loading && !loadError"
      ref="stage"
      :data="data"
      :source-label="sourceLabel"
      :initial-pure="initialPure"
      :initial-give-awards="initialGiveAwards"
      :initial-step-mode="initialStepMode"
      :initial-include-starred="initialIncludeStarred"
      :initial-speed-ms="initialSpeedMs"
      :command="command"
      :on-state="handleStageState"
    />

    <div
      v-else
      class="flex h-full flex-col items-center justify-center gap-3 px-8 text-white/75"
    >
      <p v-if="loading" class="text-lg">正在加载 RollBoard 滚榜数据…</p>
      <template v-else>
        <p class="text-lg text-amber-400">滚榜数据加载失败</p>
        <p class="max-w-2xl text-center text-sm text-white/60">{{ loadError }}</p>
        <p class="text-center text-xs text-white/35">
          请回到滚榜设置页检查快照槽位，或在比赛详情 → 榜单重新生成快照。
        </p>
      </template>
    </div>
  </div>
</template>
