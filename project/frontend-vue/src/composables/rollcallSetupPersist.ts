/**
 * RollBoard 滚榜设置项的本地持久化（供 /rollcall 设置页与 /rc-play 播放台共用）。
 */
import { watch } from 'vue'
import type { RollboardFocusStyle, RollboardStepMode } from '@/types/rollcall'

const STORAGE_KEY = 'nekovisi.rollcall.setup.v2'

export const VALID_SPEED_MS = [2000, 1000, 500, 250, 120, 60] as const

export interface RollcallSetup {
  /** '1'..'8' */
  dataSource: string
  contestId: number | null
  giveAwards: boolean
  stepMode: RollboardStepMode
  includeStarred: boolean
  pure: boolean
  speedMs: number
  animation: boolean
  sound: boolean
  focusStyle: RollboardFocusStyle
}

export const DEFAULT_SETUP: RollcallSetup = {
  dataSource: '1',
  contestId: null,
  giveAwards: true,
  stepMode: 'problem',
  includeStarred: false,
  pure: true,
  speedMs: 1000,
  animation: true,
  sound: true,
  focusStyle: 'invert',
}

const SLOT_RE = /^[1-8]$/

function sanitize(raw: unknown): Partial<RollcallSetup> {
  if (typeof raw !== 'object' || raw === null) return {}
  const v = raw as Record<string, unknown>
  const out: Partial<RollcallSetup> = {}

  if (typeof v.dataSource === 'string' && SLOT_RE.test(v.dataSource)) {
    out.dataSource = v.dataSource
  }
  if (typeof v.contestId === 'number' && Number.isFinite(v.contestId)) {
    out.contestId = v.contestId
  } else if (v.contestId === null) {
    out.contestId = null
  }
  for (const k of ['giveAwards', 'includeStarred', 'pure', 'animation', 'sound'] as const) {
    if (typeof v[k] === 'boolean') out[k] = v[k]
  }
  if (v.stepMode === 'problem' || v.stepMode === 'submission') {
    out.stepMode = v.stepMode
  }
  if (v.focusStyle === 'invert' || v.focusStyle === 'accent') {
    out.focusStyle = v.focusStyle
  }
  if (typeof v.speedMs === 'number' && (VALID_SPEED_MS as readonly number[]).includes(v.speedMs)) {
    out.speedMs = v.speedMs
  }
  return out
}

export function loadSetup(): Partial<RollcallSetup> {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (!raw) return {}
    return sanitize(JSON.parse(raw))
  } catch {
    return {}
  }
}

function writeSetup(s: RollcallSetup) {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(s))
  } catch {
    // 配额满 / 无痕模式忽略
  }
}

export function usePersistentSetup(
  snapshot: () => RollcallSetup,
  applyRestored: (s: RollcallSetup) => void,
): void {
  const merged: RollcallSetup = { ...DEFAULT_SETUP, ...snapshot(), ...loadSetup() }
  applyRestored(merged)
  writeSetup(merged)
  watch(snapshot, (s) => writeSetup(s), { deep: true })
}

export function clearSetup() {
  try {
    localStorage.removeItem(STORAGE_KEY)
  } catch {
    // ignore
  }
}
