<script setup lang="ts">
/**
 * RollBoard 滚榜大屏舞台组件（完整移植自 RollBoard Studio board.html + board.js）。
 *
 * 重点特性：
 * - 严格保留 RollBoard 原子步进滚榜逻辑（select → reveal → ceremony → empty → move）
 * - 焦点始终锚定在名次槽位，名次上升时队伍从前景滑过（WAAPI composite:'add' 解耦动画），
 *   焦点由被挤下的下一支队伍无缝补位
 * - 平滑 rAF 焦点视角滑行 + GPU translate3d 金边焦点滑轨
 * - 全幅开场序幕（真实赛题气球色带 + 赛事指标 + 参赛高校校徽巡礼）+ 可跳过顶部到底部巡礼滚动
 * - 全屏广电级一血 / 获奖播报舞台（完整支持平台全局/分组 MedalPolicy 与 42 所离线校徽）
 * - 默认纯净大屏模式（按 P / Esc 呼出控制栏），同时完整响应 /rollcall 设置页 BroadcastChannel 遥控
 */
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import './rollboard.css'

import type {
  AnyRollcallData,
  RollboardBuildResult,
  RollboardCell,
  RollboardCommand,
  RollboardCommandName,
  RollboardData,
  RollboardFocusStyle,
  RollboardFrame,
  RollboardStep,
  RollboardStepMode,
  RollboardTheme,
} from '@/types/rollcall'
import { normalize } from './rollboardSchema'
import { buildSteps, formatClock, snapshotAt } from './rollboardEngine'
import { applyLogoBadge, resolveTeamLogo } from './rollboardLogos'

export interface RollboardPlaybackState {
  step: number
  total: number
  view: 'splash' | 'pan' | 'board' | 'ceremony' | 'finale'
  auto: boolean
  speed: number
  speedMs: number
  stepMode: RollboardStepMode
  giveAwards: boolean
  includeStarred: boolean
  pure: boolean
  focusPosition: number
  currentKind?: string
  counts: {
    rows: number
    reveals: number
    awards: number
    ceremonies: number
    firstBloods: number
  }
}

export interface RollboardSettingsPatch {
  speedMs?: number
  speed?: number
  stepMode?: RollboardStepMode
  giveAwards?: boolean
  includeStarred?: boolean
  animation?: boolean
  sound?: boolean
  focusStyle?: RollboardFocusStyle
  pure?: boolean
  theme?: RollboardTheme
}

const props = withDefaults(
  defineProps<{
    data: AnyRollcallData
    sourceLabel?: string
    initialPure?: boolean
    initialGiveAwards?: boolean
    initialStepMode?: RollboardStepMode
    initialIncludeStarred?: boolean
    initialSpeedMs?: number
    command?: RollboardCommand
    onState?: (s: RollboardPlaybackState) => void
  }>(),
  {
    sourceLabel: '',
    initialPure: true,
    initialGiveAwards: true,
    initialStepMode: 'problem',
    initialIncludeStarred: false,
    initialSpeedMs: 1000,
  },
)

/* ── DOM 引用 ── */
const rootEl = ref<HTMLElement | null>(null)
const tableWrapEl = ref<HTMLElement | null>(null)
const tableEl = ref<HTMLTableElement | null>(null)
const headRowEl = ref<HTMLTableRowElement | null>(null)
const tbodyEl = ref<HTMLTableSectionElement | null>(null)
const progressBarEl = ref<HTMLElement | null>(null)
const progressTextEl = ref<HTMLElement | null>(null)
const remainTextEl = ref<HTMLElement | null>(null)
const freezeTextEl = ref<HTMLElement | null>(null)
const titleEl = ref<HTMLElement | null>(null)
const subtitleEl = ref<HTMLElement | null>(null)
const revealBarEl = ref<HTMLElement | null>(null)
const rbLabelTextEl = ref<HTMLElement | null>(null)
const rbTeamEl = ref<HTMLElement | null>(null)
const rbProbEl = ref<HTMLElement | null>(null)
const rbResultEl = ref<HTMLElement | null>(null)
const rbRankEl = ref<HTMLElement | null>(null)
const pureHudEl = ref<HTMLElement | null>(null)
const panHudEl = ref<HTMLElement | null>(null)
const splashEl = ref<HTMLElement | null>(null)
const splashTitleEl = ref<HTMLElement | null>(null)
const splashWatermarkEl = ref<HTMLElement | null>(null)
const splashLiveEl = ref<HTMLElement | null>(null)
const splashBalloonsEl = ref<HTMLElement | null>(null)
const splashStatsEl = ref<HTMLElement | null>(null)
const splashParadeWrapEl = ref<HTMLElement | null>(null)
const splashParadeEl = ref<HTMLElement | null>(null)
const awardScreenEl = ref<HTMLElement | null>(null)
const awardContestEl = ref<HTMLElement | null>(null)
const awardTagEl = ref<HTMLElement | null>(null)
const awardEmblemEl = ref<HTMLElement | null>(null)
const awardCornerEl = ref<HTMLElement | null>(null)
const awardKickerEl = ref<HTMLElement | null>(null)
const awardTitleEl = ref<HTMLElement | null>(null)
const awardFbPillsEl = ref<HTMLElement | null>(null)
const awardTeamEl = ref<HTMLElement | null>(null)
const awardOrgEl = ref<HTMLElement | null>(null)
const awardGroupEl = ref<HTMLElement | null>(null)
const awardCitationEl = ref<HTMLElement | null>(null)
const awardMetricsEl = ref<HTMLElement | null>(null)
const awardStripLabelEl = ref<HTMLElement | null>(null)
const awardStripEl = ref<HTMLElement | null>(null)
const awardRankEl = ref<HTMLElement | null>(null)
const finaleEl = ref<HTMLElement | null>(null)
const championNameEl = ref<HTMLElement | null>(null)
const championInfoEl = ref<HTMLElement | null>(null)
const finaleMedalsEl = ref<HTMLElement | null>(null)

/* ── 响应式设置状态 ── */
const SPEEDS = [2000, 1000, 500, 250, 120, 60] as const
const SPEED_LABEL: Record<number, string> = {
  2000: '0.5×',
  1000: '1×',
  500: '2×',
  250: '4×',
  120: '8×',
  60: '极速',
}
const SPEED_MULTIPLIER: Record<number, number> = {
  2000: 0.5,
  1000: 1,
  500: 2,
  250: 4,
  120: 8,
  60: 16,
}

const speedMs = ref<number>(SPEEDS.includes(props.initialSpeedMs as (typeof SPEEDS)[number]) ? props.initialSpeedMs : 1000)
const stepMode = ref<RollboardStepMode>(props.initialStepMode)
const giveAwards = ref<boolean>(props.initialGiveAwards)
const includeStarred = ref<boolean>(props.initialIncludeStarred)
const animEnabled = ref<boolean>(true)
const soundEnabled = ref<boolean>(true)
const focusStyle = ref<RollboardFocusStyle>('invert')
const theme = ref<RollboardTheme>('dark')
const pureMode = ref<boolean>(props.initialPure)
const pureShowCursor = ref<boolean>(false)
const fxOff = ref<boolean>(false)
const fxCalm = ref<boolean>(true)
const playing = ref<boolean>(false)
const drawerOpen = ref<boolean>(false)
const helpOpen = ref<boolean>(false)

/* ── 内部非响应式运行态（保证 60fps 零 Vue 代理开销） ── */
let boardData: RollboardData | null = null
let built: RollboardBuildResult | null = null
let steps: RollboardStep[] = []
let cursor = -1
let timer: ReturnType<typeof setTimeout> | null = null
let audioCtx: AudioContext | null = null
let finaleShown = false
let splashActive = false
let introPanning = false
let introPanRaf = 0
let displayedFrame: RollboardFrame | null = null
let displayedOrder: string[] = []
let prevFocusTeamId: string | null = null
let hudTimer: ReturnType<typeof setTimeout> | null = null
let moveCursorTimer: ReturnType<typeof setTimeout> | null = null

interface RowMetaEls {
  rank: HTMLElement
  solved: HTMLElement
  penalty: HTMLElement
}
interface AnimatableEl extends HTMLElement {
  __anim?: Animation & { __kind?: string }
  __selAnim?: Animation & { __kind?: string }
  __flipAnim?: Animation & { __kind?: string }
  __flipAnims?: Set<Animation>
  __risingCount?: number
  __shiftingCount?: number
}

let rowEls = new Map<string, AnimatableEl>()
let cellEls = new Map<string, Record<string, AnimatableEl>>()
let metaEls = new Map<string, RowMetaEls>()
let highlighted: { rows: HTMLElement[]; cells: HTMLElement[] } = { rows: [], cells: [] }
const movingRows = new Set<AnimatableEl>()

let rowH = 46
let headH = 30
let viewH = 600
let maxScrollY = -1
let pendingScroll: number | null = null
let pendingSmooth = false
let scrollRaf = 0
let lastScrollTarget: number | null = null
let currentScrollY = 0
let scrollAnim: { from: number; to: number; start: number; duration: number } | null = null
let railEl: HTMLElement | null = null
let sweepEl: AnimatableEl | null = null
let stepBudget = 1000
let transitionBudget: number | null = null

const ANCHOR_RATIO = 0.78
const PACE: Record<string, number> = { select: 0.4, empty: 0.45, move: 0.45, ceremony: 2.0, reveal: 1 }
const MIN_SELECT_MS = 50

const BADGE_COLORS = [
  '#3b6cf0', '#8a5cf0', '#c0568f', '#d1743c', '#2e9e78',
  '#3f86b5', '#b8862f', '#6b6bd6', '#c05555', '#3f9e8f',
]

function esc(s: unknown): string {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function badgeColor(id: string): string {
  let h = 0
  for (let i = 0; i < id.length; i++) h = (h * 31 + id.charCodeAt(i)) >>> 0
  return BADGE_COLORS[h % BADGE_COLORS.length]
}

function badgeText(name: string, id: string): string {
  const s = String(name || id || '?').trim()
  return s ? s[0].toUpperCase() : '?'
}

function nearestSpeedMsFromMultiplier(mult: number): number {
  const target = Math.round(1000 / Math.max(0.25, mult))
  let best: number = SPEEDS[1]
  let bestDiff = Infinity
  for (const s of SPEEDS) {
    const d = Math.abs(s - target)
    if (d < bestDiff) { bestDiff = d; best = s }
  }
  return best
}

/* ── 状态汇报 ── */
function currentView(): RollboardPlaybackState['view'] {
  if (splashActive) return 'splash'
  if (introPanning) return 'pan'
  if (finaleEl.value && !finaleEl.value.hidden) return 'finale'
  if (awardScreenEl.value && !awardScreenEl.value.hidden) return 'ceremony'
  return 'board'
}

function getState(): RollboardPlaybackState {
  const st = built?.stats
  const stepObj = cursor >= 0 ? steps[cursor] : null
  return {
    step: Math.max(0, cursor + 1),
    total: steps.length,
    view: currentView(),
    auto: playing.value,
    speed: SPEED_MULTIPLIER[speedMs.value] ?? 1,
    speedMs: speedMs.value,
    stepMode: stepMode.value,
    giveAwards: giveAwards.value,
    includeStarred: includeStarred.value,
    pure: pureMode.value,
    focusPosition: displayedFrame?.focusPosition ?? (boardData?.teams.length || 0),
    currentKind: stepObj?.kind,
    counts: {
      rows: boardData?.teams.length || 0,
      reveals: st?.revealSteps || 0,
      awards: st?.awards || 0,
      ceremonies: st?.ceremonySteps || 0,
      firstBloods: st?.firstBloodPresentations || 0,
    },
  }
}

function emitState() {
  props.onState?.(getState())
}

/* ── HUD / 纯净模式 ── */
function hud(html: string, hint?: string) {
  if (!pureMode.value || !pureHudEl.value) return
  const el = pureHudEl.value
  el.innerHTML = html + (hint ? `<span class="hud-sep">·</span><span>${hint}</span>` : '')
  el.hidden = false
  requestAnimationFrame(() => el.classList.add('show'))
  if (hudTimer) clearTimeout(hudTimer)
  hudTimer = setTimeout(() => {
    el.classList.remove('show')
    setTimeout(() => { if (pureHudEl.value) pureHudEl.value.hidden = true }, 260)
  }, 1800)
}

function setPure(on: boolean, silent = false) {
  pureMode.value = !!on
  if (pureMode.value) {
    drawerOpen.value = false
    helpOpen.value = false
    if (document.activeElement instanceof HTMLElement) document.activeElement.blur()
    if (!silent) hud('纯净模式 · 只显示榜单', '按 <kbd>P</kbd> 退出')
  }
  cancelScrollGlide()
  requestAnimationFrame(() => {
    measureMetrics()
    if (splashActive) {
      const wrap = tableWrapEl.value
      if (wrap) wrap.scrollTop = 0
      currentScrollY = 0
      lastScrollTarget = 0
      if (displayedFrame) moveFocusRail(displayedFrame.focusPosition, false, focusMedalOf(displayedFrame))
      return
    }
    const focusTr = displayedFrame?.focusTeamId ? rowEls.get(displayedFrame.focusTeamId) : null
    if (focusTr && displayedFrame) {
      moveFocusRail(displayedFrame.focusPosition, false, focusMedalOf(displayedFrame))
      anchorFocusRow(focusTr, displayedFrame.focusPosition, false)
      tickScroll(performance.now())
    }
  })
  emitState()
}

function setSpeed(ms: number, silent = false) {
  if (!SPEEDS.includes(ms as (typeof SPEEDS)[number])) return
  speedMs.value = ms
  if (playing.value) schedule()
  if (!silent) hud(`速度 <kbd>${SPEED_LABEL[ms]}</kbd>`)
  emitState()
}

function speedUp() {
  const i = SPEEDS.indexOf(speedMs.value as (typeof SPEEDS)[number])
  const nextIdx = i < 0 ? 1 : Math.min(SPEEDS.length - 1, i + 1)
  setSpeed(SPEEDS[nextIdx])
}

function speedDown() {
  const i = SPEEDS.indexOf(speedMs.value as (typeof SPEEDS)[number])
  const nextIdx = i <= 0 ? 0 : i - 1
  setSpeed(SPEEDS[nextIdx])
}

/* ── 开场序幕 & 全榜巡礼 ── */
function openSplash() {
  stopIntroPan()
  if (!boardData) return
  const title = boardData.meta.title || '滚榜仪式'
  if (splashTitleEl.value) splashTitleEl.value.textContent = title
  const yearMatch = /\b(20\d{2})\b/.exec(title) || /\b(20\d{2})\b/.exec(boardData.meta.startTime || '')
  if (splashWatermarkEl.value) splashWatermarkEl.value.textContent = yearMatch ? yearMatch[1] : 'FINAL'

  const uniqueOrgs = new Set(boardData.teams.map((t) => String(t.org || '').trim()).filter(Boolean))
  const freezeMin = Math.round((boardData.meta.freezeSec || 0) / 60)
  if (splashLiveEl.value) {
    const parts: string[] = []
    if (uniqueOrgs.size > 1) parts.push(`${uniqueOrgs.size} 所高校`)
    if (boardData.meta.freezeEnabled !== false && freezeMin > 0 && boardData.meta.freezeSec < boardData.meta.durationSec) {
      parts.push(`FREEZE ${formatClock(boardData.meta.freezeSec)}`)
    }
    splashLiveEl.value.textContent = parts.join('  ·  ') || 'FINAL STANDINGS'
  }

  if (splashBalloonsEl.value) {
    splashBalloonsEl.value.innerHTML = boardData.problems
      .map((p) => `<span class="sp-balloon" style="--pc:${esc(p.color || '#3b82f6')}" title="${esc(p.name || p.label)}">${esc(p.label)}</span>`)
      .join('')
  }

  const medals = boardData.meta.medals || { gold: 0, silver: 0, bronze: 0 }
  const g = Number(medals.gold) || 0
  const si = Number(medals.silver) || 0
  const b = Number(medals.bronze) || 0
  const pendingCells = new Set(boardData.submissions.map((s) => `${s.teamId}\u0000${s.problemId}`)).size
  if (splashStatsEl.value) {
    const medalHtml = (g || si || b)
      ? `<div class="sm-medals"><span class="sm-m-g">${g}</span><span class="sm-sep">/</span><span class="sm-m-s">${si}</span><span class="sm-sep">/</span><span class="sm-m-b">${b}</span></div>`
      : '<b class="sm-v">—</b>'
    splashStatsEl.value.innerHTML = `
      <div class="sm-item"><b class="sm-v">${boardData.teams.length}</b><span class="sm-k">参赛队伍</span></div>
      <div class="sm-item"><b class="sm-v">${boardData.problems.length}</b><span class="sm-k">竞赛题目</span></div>
      <div class="sm-item"><b class="sm-v">${pendingCells}</b><span class="sm-k">待揭晓悬念</span></div>
      <div class="sm-item">${medalHtml}<span class="sm-k">金 / 银 / 铜</span></div>
    `
  }

  if (splashParadeWrapEl.value && splashParadeEl.value) {
    const seen = new Set<string>()
    const schools: { org: string; url: string }[] = []
    for (const t of boardData.teams) {
      const org = String(t.org || '').trim()
      if (!org || seen.has(org)) continue
      const url = resolveTeamLogo(t)
      if (!url) continue
      seen.add(org)
      schools.push({ org, url })
    }
    if (schools.length >= 3) {
      const rowHtml = schools
        .map((sc) => `<div class="sp-school"><img src="${esc(sc.url)}" alt="${esc(sc.org)}"><span>${esc(sc.org)}</span></div>`)
        .join('')
      splashParadeEl.value.innerHTML = rowHtml + rowHtml
      splashParadeWrapEl.value.hidden = false
    } else {
      splashParadeWrapEl.value.hidden = true
    }
  }

  cancelScrollGlide()
  if (tableWrapEl.value) tableWrapEl.value.scrollTop = 0
  currentScrollY = 0
  lastScrollTarget = 0
  if (splashEl.value) splashEl.value.hidden = false
  splashActive = true
  emitState()
}

function closeSplash(withIntroPan = false): boolean {
  const wasActive = splashActive
  splashActive = false
  if (splashEl.value) splashEl.value.hidden = true
  if (wasActive && withIntroPan && boardData && steps.length) {
    startIntroPan()
  } else {
    emitState()
  }
  return wasActive
}

function computeAnchorScroll(focusPosition: number): number {
  if (!viewH) measureMetrics()
  if (!viewH) return 0
  const pos = focusPosition || 1
  const rowTop = headH + (pos - 1) * rowH
  const targetBottom = viewH * ANCHOR_RATIO
  const delta = (rowTop + rowH) - targetBottom
  const minScroll = Math.max(0, rowTop + rowH - viewH + 4)
  const maxScroll = Math.max(0, rowTop - headH - 4)
  let want = delta
  if (want > maxScroll) want = maxScroll
  if (want < minScroll) want = minScroll
  return Math.max(0, want)
}

function stopIntroPan() {
  introPanning = false
  if (introPanRaf) { cancelAnimationFrame(introPanRaf); introPanRaf = 0 }
  if (panHudEl.value) panHudEl.value.hidden = true
}

function startIntroPan() {
  stopIntroPan()
  const wrap = tableWrapEl.value
  if (!wrap || !boardData || !boardData.teams.length) return
  measureMetrics()
  cancelScrollGlide()

  const startY = 0
  const maxPossible = Math.max(0, wrap.scrollHeight - wrap.clientHeight)
  const endY = Math.min(maxPossible, computeAnchorScroll(boardData.teams.length))
  wrap.scrollTop = startY
  currentScrollY = startY
  lastScrollTarget = startY

  if (endY <= 8) {
    play()
    return
  }

  const duration = Math.max(3200, Math.min(8500, Math.round((endY / 150) * 1000)))
  const t0 = performance.now()
  introPanning = true
  if (panHudEl.value) panHudEl.value.hidden = false
  emitState()

  const easeInOut = (t: number) => (t < 0.5 ? 2 * t * t : 1 - Math.pow(-2 * t + 2, 2) / 2)
  const tick = (now: number) => {
    if (!introPanning) return
    const p = Math.min(1, (now - t0) / duration)
    const y = startY + (endY - startY) * easeInOut(p)
    wrap.scrollTop = y
    currentScrollY = y
    lastScrollTarget = y
    if (p < 1) {
      introPanRaf = requestAnimationFrame(tick)
    } else {
      stopIntroPan()
      wrap.scrollTop = endY
      currentScrollY = endY
      lastScrollTarget = endY
      play()
    }
  }
  introPanRaf = requestAnimationFrame(tick)
}

function skipIntroPan(autoStart = true): boolean {
  if (!introPanning) return false
  const wrap = tableWrapEl.value
  stopIntroPan()
  if (wrap && boardData) {
    const maxPossible = Math.max(0, wrap.scrollHeight - wrap.clientHeight)
    const endY = Math.min(maxPossible, computeAnchorScroll(boardData.teams.length))
    wrap.scrollTop = endY
    currentScrollY = endY
    lastScrollTarget = endY
  }
  if (autoStart) play()
  else emitState()
  return true
}

/* ── 表格骨架 ── */
function buildSkeleton() {
  if (!boardData || !headRowEl.value || !tbodyEl.value || !tableEl.value) return
  headRowEl.value.innerHTML =
    '<th scope="col" class="rank-col">RANK</th>'
    + '<th scope="col" class="team-col">NAME</th>'
    + boardData.problems
      .map((p) => `<th scope="col" class="prob-col" style="--pc:${esc(p.color || 'var(--rb-prob-border)')}" title="${esc(p.name)}">${esc(p.label)}</th>`)
      .join('')
    + '<th scope="col" class="score-col">SOLVED</th>'
    + '<th scope="col" class="time-col">TIME</th>'

  tableEl.value.style.minWidth = Math.max(980, 460 + boardData.problems.length * 62) + 'px'

  const tbody = tbodyEl.value
  tbody.innerHTML = ''
  rowEls = new Map()
  cellEls = new Map()
  metaEls = new Map()
  displayedFrame = null
  displayedOrder = []
  highlighted = { rows: [], cells: [] }

  const showGroupPill = (boardData.meta.groups?.length || 0) > 1
  for (const t of boardData.teams) {
    const tr = document.createElement('tr') as AnimatableEl
    tr.dataset.team = t.id
    if (t.starred) tr.classList.add('starred')

    const rankTd = document.createElement('td')
    rankTd.className = 'rank-cell'
    rankTd.innerHTML = '<span class="rank-num">—</span>'

    const teamTd = document.createElement('td')
    teamTd.className = 'team-cell'
    const grpHtml = showGroupPill && t.group ? `<span class="team-grp-pill">${esc(t.group)}</span>` : ''
    teamTd.innerHTML = `<div class="team-wrap">
      <div class="team-badge" style="--badge:${badgeColor(t.id)}"><span class="badge-fallback">${esc(badgeText(t.name, t.id))}</span></div>
      <div class="team-text">
        <div class="team-name">${esc(t.name)}${t.starred ? '<span class="star-badge">打星</span>' : ''}${grpHtml}</div>
        <div class="team-org">${esc(t.org || '')}</div>
      </div></div>`
    applyLogoBadge(teamTd.querySelector('.team-badge'), t, badgeColor(t.id), badgeText(t.name, t.id))

    const cells: Record<string, AnimatableEl> = {}
    const probTds: HTMLTableCellElement[] = []
    for (const p of boardData.problems) {
      const td = document.createElement('td')
      td.className = 'prob-cell'
      td.dataset.prob = p.id
      const div = document.createElement('div') as AnimatableEl
      div.className = 'pcell blank'
      td.appendChild(div)
      probTds.push(td)
      cells[p.id] = div
    }

    const solvedTd = document.createElement('td')
    solvedTd.innerHTML = '<span class="solved-num">0</span>'
    const timeTd = document.createElement('td')
    timeTd.innerHTML = '<span class="penalty-num">0</span>'

    tr.append(rankTd, teamTd, ...probTds, solvedTd, timeTd)
    cellEls.set(t.id, cells)
    metaEls.set(t.id, {
      rank: rankTd.querySelector('.rank-num') as HTMLElement,
      solved: solvedTd.querySelector('.solved-num') as HTMLElement,
      penalty: timeTd.querySelector('.penalty-num') as HTMLElement,
    })
    rowEls.set(t.id, tr)
    tbody.appendChild(tr)
  }
  measureMetrics()
}

function rebuild(keepSplash = false) {
  if (!boardData) return
  built = buildSteps(boardData, {
    stepMode: stepMode.value,
    includeStarred: includeStarred.value,
    giveAwards: giveAwards.value,
  })
  steps = built.steps
  const w = window as unknown as Record<string, unknown>
  w.__data = boardData
  w.__steps = steps
  w.__frames = built.initialFrame
  w.__finalRanks = built.finalRanks
  w.__stats = built.stats
  finaleShown = false
  displayedFrame = null
  displayedOrder = []
  prevFocusTeamId = null
  render(-1, false)
  if (!keepSplash) emitState()
}

/* ── 增量渲染 & WAAPI 动效 ── */
function cellHTML(c: RollboardCell) {
  if (c.solved) {
    return { cls: 'solved', main: '+' + (c.attempts + 1), sub: '/' + Math.floor((c.solveSec || 0) / 60) }
  }
  if (c.pending > 0) {
    return { cls: 'pending', main: '?' + c.pending, sub: c.attempts ? '/-' + c.attempts : '' }
  }
  const failedTries = (c.attempts || 0) + (c.nonPenalty || 0)
  if (failedTries > 0) return { cls: 'failed', main: '-' + failedTries, sub: '' }
  return { cls: 'blank', main: '·', sub: '' }
}

function updateCell(teamId: string, problemId: string, c: RollboardCell) {
  const el = cellEls.get(teamId)?.[problemId]
  if (!el) return
  const v = cellHTML(c)
  const keep = el.classList.contains('selecting') ? ' selecting' : ''
  el.className = 'pcell ' + v.cls + (c.firstBlood ? ' firstblood' : '') + keep
  el.innerHTML = `<span>${v.main}</span>` + (v.sub ? `<small>${v.sub}</small>` : '')
}

function clearHighlights() {
  for (const tr of highlighted.rows) tr.classList.remove('focus', 'current')
  for (const el of highlighted.cells) el.classList.remove('flash-ac', 'flash-wa', 'selecting')
  highlighted = { rows: [], cells: [] }
}

function clearMovingRows(cancelAnims: boolean) {
  for (const tr of movingRows) {
    tr.classList.remove('rising', 'shifting')
    tr.__risingCount = 0
    tr.__shiftingCount = 0
    if (cancelAnims && tr.__flipAnims) {
      for (const a of tr.__flipAnims) { try { a.cancel() } catch { /* ignore */ } }
      tr.__flipAnims.clear()
    }
  }
  movingRows.clear()
}

const markRow = (tr: HTMLElement | null | undefined, ...cls: string[]) => {
  if (tr) { tr.classList.add(...cls); highlighted.rows.push(tr) }
}
const markCell = (el: HTMLElement | null | undefined, ...cls: string[]) => {
  if (el) { el.classList.add(...cls); highlighted.cells.push(el) }
}

const ANIM: Record<string, Keyframe[]> = {
  bump: [
    { transform: 'translateY(-26%) scale(.94)', opacity: 0.75 },
    { transform: 'translateY(4%) scale(1.05)', opacity: 1, offset: 0.6 },
    { transform: 'none', opacity: 1 },
  ],
  gain: [
    { color: 'var(--rb-gold)', textShadow: '0 0 18px rgba(242,193,78,.9)' },
    { color: 'currentColor', textShadow: 'none' },
  ],
  sweep: [
    { opacity: 0, transform: 'translateX(-40%)' },
    { opacity: 0.9, transform: 'translateX(0%)', offset: 0.25 },
    { opacity: 0, transform: 'translateX(40%)' },
  ],
  flashAc: [
    { transform: 'scale(.86)', filter: 'brightness(1.55)' },
    { transform: 'scale(1.1)', filter: 'brightness(1.28)', offset: 0.45 },
    { transform: 'scale(1)', filter: 'none' },
  ],
  flashWa: [
    { transform: 'scale(.9)', filter: 'brightness(1.4)' },
    { transform: 'scale(1.06)', offset: 0.45 },
    { transform: 'scale(1)', filter: 'none' },
  ],
  pulseSelect: [
    { boxShadow: '0 0 16px var(--rb-select-glow)' },
    { boxShadow: '0 0 30px var(--rb-select-glow)', offset: 0.45 },
    { boxShadow: '0 0 16px var(--rb-select-glow)' },
  ],
  rankPop: [
    { transform: 'scale(1)', opacity: 1 },
    { transform: 'scale(1.18)', opacity: 1, offset: 0.45 },
    { transform: 'scale(1)', opacity: 1 },
  ],
}
const ANIM_OPT: Record<string, { duration: number; easing: string }> = {
  bump: { duration: 500, easing: 'cubic-bezier(.3,1.4,.5,1)' },
  gain: { duration: 800, easing: 'ease-out' },
  sweep: { duration: 620, easing: 'ease-out' },
  flashAc: { duration: 620, easing: 'cubic-bezier(.2,.9,.3,1.15)' },
  flashWa: { duration: 460, easing: 'ease-out' },
  pulseSelect: { duration: 700, easing: 'ease-in-out' },
  rankPop: { duration: 420, easing: 'cubic-bezier(.3,1.4,.5,1)' },
}

function risingDuration(jumpRows: number): number {
  const base = speedMs.value
  const scale = base >= 2000 ? 1.75
    : base >= 1000 ? 1.4
      : base >= 500 ? 1.0
        : base >= 250 ? 0.68
          : base >= 120 ? 0.40 : 0.20
  const raw = Math.min(3600, 1400 + Math.max(1, jumpRows || 1) * 90)
  return Math.max(240, Math.round(raw * scale))
}

function shiftingDuration(): number {
  return Math.max(120, Math.min(780, Math.round(speedMs.value * 0.75)))
}

function setBudget(ms: number) {
  stepBudget = Math.max(24, ms || 1000)
  const t = stepBudget < 70 ? 0 : Math.max(16, Math.min(220, Math.round(stepBudget * 0.5)))
  if (t !== transitionBudget && rootEl.value) {
    rootEl.value.style.setProperty('--rb-fx-t', t + 'ms')
    transitionBudget = t
  }
  fxOff.value = stepBudget < 70
  fxCalm.value = stepBudget >= 380
}

function budgetOf(nominal: number, ratio: number): number {
  const cap = Math.max(16, Math.round(stepBudget * 0.5))
  return Math.max(16, Math.min(nominal, Math.round(stepBudget * ratio), cap))
}

function intensity(): number {
  if (stepBudget >= 600) return 1
  if (stepBudget >= 300) return 0.75 + ((stepBudget - 300) / 300) * 0.25
  return Math.max(0.25, (stepBudget / 300) * 0.75)
}

function isPlaying(anim: (Animation & { __kind?: string }) | undefined, kind: string): boolean {
  if (!anim) return false
  try {
    if (anim.playState === 'finished' || anim.playState === 'idle') return false
    if (anim.__kind && anim.__kind !== kind) return false
    const dur = Number(anim.effect?.getTiming?.().duration || 0)
    if (!dur) return false
    return Number(anim.currentTime || 0) / dur < 0.85
  } catch { return false }
}

function pulse(el: HTMLElement | null | undefined, kind: string, slot: 'main' | 'sel' = 'main') {
  if (!el || !ANIM[kind] || typeof el.animate !== 'function') return
  const aEl = el as AnimatableEl
  const key = slot === 'sel' ? '__selAnim' : '__anim'
  if (isPlaying(aEl[key], kind)) return
  if (aEl[key]) { try { aEl[key]!.cancel() } catch { /* ignore */ } }
  const opt = ANIM_OPT[kind]
  const ratio = kind === 'sweep' ? 0.85 : kind === 'gain' ? 0.8
    : kind === 'flashAc' ? 0.9 : kind === 'pulseSelect' ? 0.9 : 0.85
  const duration = budgetOf(opt.duration, ratio)

  let frames = ANIM[kind]
  const k = intensity()
  if (k < 1 && (kind === 'bump' || kind === 'flashAc' || kind === 'flashWa' || kind === 'rankPop')) {
    frames = frames.map((f) => {
      const out: Keyframe = {}
      for (const prop of Object.keys(f)) {
        const v = f[prop]
        if (prop === 'transform' && typeof v === 'string') {
          out[prop] = v
            .replace(/translateY\(([-\d.]+)px\)/g, (_m, n) => `translateY(${+(Number(n) * k).toFixed(2)}px)`)
            .replace(/translateY\(([-\d.]+)%\)/g, (_m, n) => `translateY(${+(Number(n) * k).toFixed(2)}%)`)
            .replace(/scale\(([\d.]+)\)/g, (_m, n) => `scale(${(1 + (Number(n) - 1) * k).toFixed(3)})`)
        } else if (prop === 'filter' && typeof v === 'string') {
          out[prop] = v.replace(/brightness\(([\d.]+)\)/g, (_m, n) => `brightness(${(1 + (Number(n) - 1) * k).toFixed(3)})`)
        } else {
          out[prop] = v
        }
      }
      return out
    })
  }
  try {
    const anim = el.animate(frames, { duration, easing: opt.easing }) as Animation & { __kind?: string }
    anim.__kind = kind
    aEl[key] = anim
  } catch { /* ignore */ }
}

function sweepRow(tr: HTMLElement | null | undefined, focusPosition: number) {
  if (!tr || stepBudget < 200 || !tableWrapEl.value) return
  if (!sweepEl || !sweepEl.isConnected) {
    sweepEl = document.createElement('div') as AnimatableEl
    sweepEl.className = 'focus-sweep'
    tableWrapEl.value.appendChild(sweepEl)
  }
  const pos = focusPosition || 1
  sweepEl.style.top = headH + (pos - 1) * rowH + 'px'
  sweepEl.style.height = rowH + 'px'
  pulse(sweepEl, 'sweep')
}

function sameOrder(a: string[], b: string[]): boolean {
  if (a.length !== b.length) return false
  for (let i = 0; i < a.length; i++) if (a[i] !== b[i]) return false
  return true
}

/* ── 平滑 rAF 焦点视角滑行 & 金边滑轨 ── */
function focusGlideDuration(): number {
  return Math.max(110, Math.min(340, Math.round(stepBudget * 0.88)))
}

function cancelScrollGlide() {
  pendingScroll = null
  pendingSmooth = false
  scrollAnim = null
  if (scrollRaf) { cancelAnimationFrame(scrollRaf); scrollRaf = 0 }
}

function focusMedalOf(frame: RollboardFrame | null | undefined): string | null {
  if (!frame?.focusTeamId) return null
  return frame.ranks.find((r) => r.teamId === frame.focusTeamId)?.medal ?? null
}

function moveFocusRail(focusPosition: number, smooth: boolean, medal: string | null = null) {
  const wrap = tableWrapEl.value
  if (!wrap || !focusPosition) return
  if (!railEl || !railEl.isConnected) {
    railEl = document.createElement('div')
    railEl.className = 'focus-rail snap'
    wrap.appendChild(railEl)
  }
  const y = headH + (focusPosition - 1) * rowH
  railEl.style.height = rowH + 'px'
  railEl.style.setProperty('--rb-focus-t', focusGlideDuration() + 'ms')
  railEl.classList.toggle('snap', !smooth)
  railEl.classList.remove('medal-gold', 'medal-silver', 'medal-bronze')
  if (medal) railEl.classList.add('medal-' + medal)
  railEl.style.transform = `translate3d(0, ${y}px, 0)`
}

function tickScroll(now: number) {
  scrollRaf = 0
  const wrap = tableWrapEl.value
  if (!wrap) { scrollAnim = null; pendingScroll = null; return }

  if (pendingScroll != null) {
    const want = pendingScroll
    const smooth = pendingSmooth
    pendingScroll = null
    pendingSmooth = false

    if (lastScrollTarget === null) currentScrollY = wrap.scrollTop
    if (!smooth || Math.abs(want - currentScrollY) < 0.5) {
      scrollAnim = null
      if (lastScrollTarget === null || Math.abs(want - currentScrollY) >= 0.5) wrap.scrollTop = want
      currentScrollY = want
      lastScrollTarget = want
      return
    }
    scrollAnim = { from: currentScrollY, to: want, start: now, duration: focusGlideDuration() }
    lastScrollTarget = want
  }

  if (!scrollAnim) return
  const p = Math.min(1, (now - scrollAnim.start) / scrollAnim.duration)
  const eased = 1 - Math.pow(1 - p, 3)
  const y = scrollAnim.from + (scrollAnim.to - scrollAnim.from) * eased
  wrap.scrollTop = y
  currentScrollY = y
  if (p < 1) {
    scrollRaf = requestAnimationFrame(tickScroll)
  } else {
    wrap.scrollTop = scrollAnim.to
    currentScrollY = scrollAnim.to
    scrollAnim = null
  }
}

function anchorFocusRow(tr: HTMLElement | null | undefined, focusPosition: number, smooth: boolean) {
  if (!tr || !viewH) return
  const pos = focusPosition || 1
  const rowTop = headH + (pos - 1) * rowH
  const targetBottom = viewH * ANCHOR_RATIO
  const delta = (rowTop + rowH) - targetBottom
  const minScroll = Math.max(0, rowTop + rowH - viewH + 4)
  const maxScroll = Math.max(0, rowTop - headH - 4)
  let want = delta
  if (want > maxScroll) want = maxScroll
  if (want < minScroll) want = minScroll
  if (want < 0) want = 0
  if (maxScrollY >= 0 && want > maxScrollY) want = maxScrollY

  pendingScroll = want
  pendingSmooth = smooth
  if (!scrollRaf) scrollRaf = requestAnimationFrame(tickScroll)
}

function measureMetrics() {
  lastScrollTarget = null
  const wrap = tableWrapEl.value
  const tbody = tbodyEl.value
  if (tbody && rowEls.size) {
    const totalH = tbody.getBoundingClientRect().height
    if (totalH) rowH = totalH / rowEls.size
  }
  const thead = tableEl.value?.querySelector('thead')
  if (thead) {
    const h = thead.getBoundingClientRect().height
    if (h) headH = h
  }
  if (wrap) {
    const h = wrap.clientHeight
    if (h) viewH = h
    maxScrollY = Math.max(0, wrap.scrollHeight - wrap.clientHeight)
  }
}

/* ── 主渲染 ── */
function render(index: number, animate: boolean) {
  if (!boardData || !built) return
  if (introPanning) stopIntroPan()
  const prevCursor = cursor
  cursor = Math.min(Math.max(index, -1), steps.length - 1)
  const isStepAdjacent = Math.abs(cursor - prevCursor) <= 1
  const snap = snapshotAt(built, cursor)
  const step = snap.step
  const frame: RollboardFrame = {
    state: snap.state,
    ranks: snap.ranks,
    focusTeamId: snap.focusTeamId,
    focusPosition: snap.focusPosition,
  }
  const full = !displayedFrame
  const flip = animate && isStepAdjacent && animEnabled.value

  setBudget(stepInterval(step?.kind))
  clearHighlights()
  hideAward()

  /* ① 格子（结构共享） */
  if (full) {
    for (const t of boardData.teams) {
      for (const p of boardData.problems) updateCell(t.id, p.id, frame.state[t.id][p.id])
    }
  } else if (displayedFrame && frame.state !== displayedFrame.state) {
    for (const t of boardData.teams) {
      const oldRow = displayedFrame.state[t.id]
      const newRow = frame.state[t.id]
      if (oldRow === newRow) continue
      for (const p of boardData.problems) {
        if (oldRow[p.id] !== newRow[p.id]) updateCell(t.id, p.id, newRow[p.id])
      }
    }
  }

  /* ② 名次 / 通过数 / 罚时 / 奖牌 */
  if (full || !displayedFrame || frame.ranks !== displayedFrame.ranks) {
    const oldRanks = full || !displayedFrame ? null : new Map(displayedFrame.ranks.map((r) => [r.teamId, r]))
    for (const r of frame.ranks) {
      const tr = rowEls.get(r.teamId)
      const m = metaEls.get(r.teamId)
      if (!tr || !m) continue
      const prev = oldRanks?.get(r.teamId) ?? null
      if (!prev || prev.medal !== r.medal) {
        tr.classList.remove('medal-gold', 'medal-silver', 'medal-bronze')
        if (r.medal) tr.classList.add('medal-' + r.medal)
      }
      if (prev && prev.rank !== r.rank && !full && animate) pulse(m.rank, 'bump')
      if (!prev || prev.rank !== r.rank) m.rank.textContent = r.rank == null ? '*' : String(r.rank)

      if (prev && prev.solved < r.solved && !full && animate) pulse(m.solved, 'gain')
      if (!prev || prev.solved !== r.solved) m.solved.textContent = String(r.solved)
      if (!prev || prev.penaltyMin !== r.penaltyMin) m.penalty.textContent = String(r.penaltyMin)
    }
  }

  /* ③ 行顺序（从后往前最小化 DOM 写 + WAAPI composite:'add' 解耦上移） */
  const newOrder = frame.ranks.map((r) => r.teamId)
  if (!sameOrder(newOrder, displayedOrder) && tbodyEl.value) {
    const oldIndex = new Map<string, number>()
    displayedOrder.forEach((id, i) => oldIndex.set(id, i))
    const tbody = tbodyEl.value
    let start = 0
    while (start < newOrder.length && newOrder[start] === displayedOrder[start]) start++
    const suppressTransitions = flip && stepBudget >= 70
    if (suppressTransitions) tableWrapEl.value?.classList.add('flipping')

    for (let i = newOrder.length - 1; i >= start; i--) {
      const tr = rowEls.get(newOrder[i])
      if (!tr) continue
      const nextTr = i + 1 < newOrder.length ? rowEls.get(newOrder[i + 1]) : null
      if (nextTr) {
        if (nextTr.previousSibling !== tr) nextTr.before(tr)
      } else if (tbody.lastChild !== tr) {
        tbody.appendChild(tr)
      }
    }

    const moved: { id: string; i: number; oi: number }[] = []
    for (let i = start; i < newOrder.length; i++) {
      const oi = oldIndex.get(newOrder[i])
      if (oi === undefined || oi === i) continue
      moved.push({ id: newOrder[i], i, oi })
    }

    if (flip) {
      const shiftDur = shiftingDuration()
      const easing = 'cubic-bezier(.25,.1,.25,1)'
      for (const m of moved) {
        const tr = rowEls.get(m.id)
        if (!tr) continue
        const dy = (m.oi - m.i) * rowH
        const isRising = m.i < m.oi
        const dur = isRising ? risingDuration(m.oi - m.i) : shiftDur
        if (!tr.__flipAnims) tr.__flipAnims = new Set()
        movingRows.add(tr)
        if (isRising) {
          tr.__risingCount = (tr.__risingCount || 0) + 1
          tr.classList.remove('shifting')
          tr.classList.add('rising')
        } else {
          tr.__shiftingCount = (tr.__shiftingCount || 0) + 1
          if (!tr.__risingCount) tr.classList.add('shifting')
        }
        try {
          const anim = tr.animate(
            [{ transform: `translateY(${dy}px)` }, { transform: 'translateY(0)' }],
            { duration: dur, easing, composite: 'add' },
          ) as Animation & { __kind?: string }
          anim.__kind = 'flip'
          tr.__flipAnim = anim
          tr.__flipAnims.add(anim)
          const cleanup = () => {
            tr.__flipAnims?.delete(anim)
            if (isRising) {
              tr.__risingCount = Math.max(0, (tr.__risingCount || 0) - 1)
              if (tr.__risingCount === 0) {
                tr.classList.remove('rising')
                if ((tr.__shiftingCount || 0) > 0) tr.classList.add('shifting')
              }
            } else {
              tr.__shiftingCount = Math.max(0, (tr.__shiftingCount || 0) - 1)
              if (tr.__shiftingCount === 0) tr.classList.remove('shifting')
            }
            if (!tr.__risingCount && !tr.__shiftingCount) movingRows.delete(tr)
          }
          anim.onfinish = cleanup
          anim.oncancel = cleanup
        } catch {
          tr.classList.remove('rising', 'shifting')
        }
      }
      if (suppressTransitions) requestAnimationFrame(() => tableWrapEl.value?.classList.remove('flipping'))
    } else {
      clearMovingRows(true)
    }
  }

  /* ④ 焦点行 */
  const focusTr = frame.focusTeamId ? rowEls.get(frame.focusTeamId) : null
  markRow(focusTr, 'focus')
  if (animate && !full && focusTr && frame.focusTeamId !== prevFocusTeamId) {
    sweepRow(focusTr, frame.focusPosition)
  }
  prevFocusTeamId = frame.focusTeamId

  /* ⑤ 当前步骤视觉 */
  if (step) {
    const tr = rowEls.get(step.teamId)
    markRow(tr, 'current')
    if (step.kind === 'select') {
      if (step.problemId) {
        const cell = cellEls.get(step.teamId)?.[step.problemId]
        markCell(cell, 'selecting')
        if (cell && animate) pulse(cell, 'pulseSelect', 'sel')
      }
    } else if (step.kind === 'reveal' && step.problemId) {
      const cell = cellEls.get(step.teamId)?.[step.problemId]
      if (cell) {
        markCell(cell, 'selecting')
        pulse(cell, step.solvedNow ? 'flashAc' : 'flashWa')
      }
    } else if (step.kind === 'ceremony') {
      showAward(step, frame)
    }
  }

  /* ⑥ 平滑焦点视角 & 滑轨 */
  const smoothFocus = !!(animate && !full && isStepAdjacent && animEnabled.value)
  moveFocusRail(frame.focusPosition, smoothFocus, focusMedalOf(frame))
  anchorFocusRow(focusTr, frame.focusPosition, smoothFocus)

  updateBar(step)
  if (progressTextEl.value) progressTextEl.value.textContent = `${cursor + 1} / ${steps.length}`
  if (remainTextEl.value) remainTextEl.value.textContent = String(Math.max(0, steps.length - cursor - 1))
  if (progressBarEl.value) {
    progressBarEl.value.style.width = (steps.length ? ((cursor + 1) / steps.length) * 100 : 0) + '%'
  }
  if (step && step.kind === 'reveal' && ((step.rankDelta || 0) > 0 || step.rankMoved) && animate) {
    pulse(rbRankEl.value, 'rankPop')
  }
  if (step && animate && (step.kind === 'reveal' || step.kind === 'ceremony')) beep(step)

  displayedFrame = frame
  displayedOrder = newOrder
  ;(window as unknown as Record<string, unknown>).__cursor = cursor
  emitState()
}

/* ── 全屏播报舞台 ── */
const AWARD_ICONS = {
  crown: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M3 18h18v2H3v-2zm0-2 2-9 5 4 2-6 2 6 5-4 2 9H3z"/></svg>',
  trophy: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M18 4V2H6v2H2v3c0 2.76 2.02 5.05 4.66 5.44A6.01 6.01 0 0 0 11 15.9V19H7v2h10v-2h-4v-3.1a6.01 6.01 0 0 0 4.34-3.46C19.98 12.05 22 9.76 22 7V4h-4zM4 7V6h2v4.3A3.5 3.5 0 0 1 4 7zm16 0a3.5 3.5 0 0 1-2 3.3V6h2v1z"/></svg>',
  bolt: '<svg viewBox="0 0 24 24" fill="currentColor"><path d="M13 2 4 14h6l-1 8 9-12h-6l1-8z"/></svg>',
}

function hideAward() {
  if (awardScreenEl.value) awardScreenEl.value.hidden = true
}

function showAward(step: RollboardStep, frame: RollboardFrame) {
  const s = awardScreenEl.value
  if (!s || !boardData) return
  const medalCN: Record<string, string> = { gold: '金 奖', silver: '银 奖', bronze: '铜 奖' }
  const medalShort: Record<string, string> = { gold: '金奖', silver: '银奖', bronze: '铜奖' }
  const blood = step.ceremonyType === 'firstBlood'
  const isChamp = !blood && step.rank === 1 && step.medal === 'gold'
  const team = boardData.teams.find((t) => t.id === step.teamId) || {
    id: step.teamId, name: step.teamName, org: step.org || '', group: step.group || '', starred: false, hidden: false,
  }
  const teamRow = frame.ranks.find((r) => r.teamId === step.teamId)
  const teamCells = frame.state[step.teamId] || {}
  const initFrame = built?.initialFrame
  const initCells = initFrame?.state[step.teamId] || {}
  const initPos = initFrame ? initFrame.ranks.findIndex((r) => r.teamId === step.teamId) : -1
  const curPos = frame.ranks.findIndex((r) => r.teamId === step.teamId)
  const climbRows = (initPos >= 0 && curPos >= 0) ? Math.max(0, initPos - curPos) : 0

  const probs = boardData.problems
  let solvedCnt = 0, preSolved = 0, oneShot = 0, lastSolveSec = 0
  const fbList: string[] = []
  for (const p of probs) {
    const c = teamCells[p.id]
    const ic = initCells[p.id]
    if (ic?.solved) preSolved++
    if (c?.solved) {
      solvedCnt++
      if (!c.attempts) oneShot++
      if (c.solveSec != null) lastSolveSec = Math.max(lastSolveSec, c.solveSec)
      if (c.firstBlood) fbList.push(p.label)
    }
  }
  const freezeGain = Math.max(0, solvedCnt - preSolved)
  const penaltyMin = teamRow ? teamRow.penaltyMin : (step.penaltyMin || 0)
  const hasMedalConfig = !!boardData.meta.medalConfig && Object.keys(boardData.meta.medalConfig).length > 0
  const isGroupedContest = hasMedalConfig
    ? (!!boardData.meta.medalConfig?.groups && Object.keys(boardData.meta.medalConfig.groups).length > 0)
    : (boardData.meta.groups?.length || 0) > 1

  s.className = 'award-screen ' + (blood ? 'blood' : (step.medal || 'gold')) + (isChamp ? ' champion' : '')
  if (awardContestEl.value) awardContestEl.value.textContent = boardData.meta.title || 'RollBoard'
  if (awardTagEl.value) {
    awardTagEl.value.textContent = blood
      ? 'FIRST TO SOLVE · 全场一血'
      : (isChamp ? 'CHAMPION · 总冠军时刻' : `${(step.medal || '').toUpperCase()} MEDAL · 颁奖时刻`)
  }

  applyLogoBadge(awardEmblemEl.value, team, badgeColor(team.id), blood ? '★' : badgeText(step.teamName, step.teamId))
  if (awardCornerEl.value) {
    awardCornerEl.value.innerHTML = blood ? AWARD_ICONS.bolt : (isChamp ? AWARD_ICONS.crown : AWARD_ICONS.trophy)
  }
  if (awardKickerEl.value) {
    awardKickerEl.value.textContent = blood
      ? 'FIRST TO SOLVE'
      : (isChamp ? 'CONTEST CHAMPION · GOLD MEDAL' : `${(step.medal || '').toUpperCase()} MEDAL`)
  }
  if (awardTitleEl.value) {
    awardTitleEl.value.textContent = blood ? '全 场 一 血' : (isChamp ? '冠 军 · 金 奖' : (medalCN[step.medal || ''] || '获 奖'))
  }

  const highlightProbs = new Set<string>()
  if (awardFbPillsEl.value) {
    if (blood) {
      const labels = step.problems || []
      const pills = labels.map((lbl) => {
        const p = probs.find((x) => x.label === lbl || x.id === lbl)
        if (p) highlightProbs.add(p.id)
        const c = p ? teamCells[p.id] : null
        const clockStr = c?.solveSec != null ? formatClock(c.solveSec) : ''
        const rawName = p && p.name && p.name !== p.label ? String(p.name).trim() : ''
        const cleanName = rawName.replace(new RegExp('^' + lbl.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '[.\\s：:·\\-]+', 'i'), '').trim()
        const pName = cleanName || `题目 ${lbl}`
        const color = p?.color || 'var(--rb-blue)'
        return `<span class="award-fb-pill" style="--pc:${esc(color)}"><i class="fb-dot"></i><b>${esc(lbl)}</b><span>${esc(pName)}</span>${clockStr ? `<em>${esc(clockStr)}</em>` : ''}</span>`
      })
      awardFbPillsEl.value.innerHTML = pills.join('')
      awardFbPillsEl.value.hidden = !pills.length
    } else {
      awardFbPillsEl.value.innerHTML = ''
      awardFbPillsEl.value.hidden = true
    }
  }

  if (awardTeamEl.value) awardTeamEl.value.textContent = step.teamName
  if (awardOrgEl.value) awardOrgEl.value.textContent = step.org || team.org || '独立参赛队伍'
  if (awardGroupEl.value) {
    const grpText = team.starred ? '★ 打星参赛' : (team.group || step.group || '')
    if (grpText) { awardGroupEl.value.textContent = grpText; awardGroupEl.value.hidden = false }
    else { awardGroupEl.value.hidden = true }
  }

  if (blood) {
    const labels = step.problems || []
    const firstProb = probs.find((x) => x.label === labels[0] || x.id === labels[0])
    const fc = firstProb ? teamCells[firstProb.id] : null
    const freezeSec = boardData.meta.freezeSec ?? Infinity
    const postFreeze = fc?.solveSec != null && fc.solveSec >= freezeSec
    const clockText = fc?.solveSec != null ? formatClock(fc.solveSec) : '—'
    const tryText = fc ? (fc.attempts === 0 ? '一发入魂 (1A)' : `第 ${fc.attempts + 1} 次通过`) : '—'
    if (awardCitationEl.value) {
      awardCitationEl.value.textContent = labels.length > 1
        ? `以全场最快速度连夺 ${labels.join(' / ')} 题一血，展现统治级解题效率`
        : `以 ${clockText} 的全场最快用时率先攻克题目 ${labels[0]}（${postFreeze ? '封榜后绝杀首破' : '封榜前率先首破'}）`
    }
    if (awardMetricsEl.value) {
      awardMetricsEl.value.innerHTML = [
        { k: '一血题目', v: labels.join(' / '), sub: `${labels.length} 项最快通过` },
        { k: '破题时刻', v: clockText, sub: postFreeze ? '封榜后首破' : '封榜前首破' },
        { k: '提交效率', v: tryText, sub: fc?.attempts ? `AC 前罚时尝试 ${fc.attempts} 次` : '零失误一次通过' },
        { k: '当前总战绩', v: `${solvedCnt} 题 · ${penaltyMin}′`, sub: step.rank == null ? '打星参赛' : `当前正式第 ${step.rank} 名` },
      ].map((m) => `<div class="am-card"><span class="am-k">${esc(m.k)}</span><b class="am-v">${esc(m.v)}</b><small class="am-sub">${esc(m.sub)}</small></div>`).join('')
    }
  } else {
    const medalsCfg = boardData.meta.medals || { gold: 0, silver: 0, bronze: 0 }
    const mShort = medalShort[step.medal || ''] || '获奖'
    let ordinalSub = mShort
    if (isGroupedContest && team.group) {
      ordinalSub = `${team.group} · ${mShort}`
    } else if (step.medal === 'gold' && step.rank != null && medalsCfg.gold) {
      ordinalSub = isChamp ? `全场总冠军 · 金牌第 1 / ${medalsCfg.gold}` : `金牌第 ${step.rank} / ${medalsCfg.gold}`
    } else if (step.medal === 'silver' && step.rank != null && medalsCfg.silver) {
      ordinalSub = `银牌第 ${Math.max(1, step.rank - medalsCfg.gold)} / ${medalsCfg.silver}`
    } else if (step.medal === 'bronze' && step.rank != null && medalsCfg.bronze) {
      ordinalSub = `铜牌第 ${Math.max(1, step.rank - medalsCfg.gold - medalsCfg.silver)} / ${medalsCfg.bronze}`
    }

    const breakthroughVal = freezeGain > 0 ? `封榜 +${freezeGain} 题` : (fbList.length ? `${fbList.length} 题一血` : '稳健发挥')
    const breakthroughSub = climbRows > 0
      ? `封榜后逆袭上升 ${climbRows} 行`
      : (fbList.length ? `荣获 ${fbList.join(' / ')} 题全场一血` : `一次过题 ${oneShot} 道`)

    if (awardCitationEl.value) {
      awardCitationEl.value.textContent = isChamp
        ? `以 ${solvedCnt} 题、总罚时 ${penaltyMin} 分钟荣膺全场总冠军，登顶本届赛事榜首！`
        : `以 ${solvedCnt} 题、总罚时 ${penaltyMin} 分钟的优异表现荣获${isGroupedContest && team.group ? `${team.group}` : '本届赛事'}${mShort}`
    }
    if (awardMetricsEl.value) {
      awardMetricsEl.value.innerHTML = [
        { k: '最终名次', v: step.rank == null ? '*' : `#${step.rank}`, sub: ordinalSub },
        { k: '通过题数', v: `${solvedCnt} / ${probs.length}`, sub: `一发通过 ${oneShot} 题` },
        { k: '总罚时', v: `${penaltyMin} 分钟`, sub: lastSolveSec ? `末题 AC ${formatClock(lastSolveSec)}` : '—' },
        { k: '高光亮点', v: breakthroughVal, sub: breakthroughSub },
      ].map((m) => `<div class="am-card"><span class="am-k">${esc(m.k)}</span><b class="am-v">${esc(m.v)}</b><small class="am-sub">${esc(m.sub)}</small></div>`).join('')
    }
  }

  if (awardStripLabelEl.value) awardStripLabelEl.value.textContent = `本队赛题战绩全览（${solvedCnt} / ${probs.length} 题通过）`
  if (awardStripEl.value) {
    awardStripEl.value.innerHTML = probs.map((p) => {
      const c = teamCells[p.id]
      const color = p.color || 'var(--rb-prob-border)'
      const hi = highlightProbs.has(p.id) ? ' is-hi' : ''
      let cls = 'blank', stat = '·'
      if (c?.solved) {
        cls = 'solved'
        stat = `+${(c.attempts || 0) + 1}/${Math.floor((c.solveSec || 0) / 60)}`
      } else if (c && (c.attempts || 0) + (c.nonPenalty || 0) > 0) {
        cls = 'failed'
        stat = `-${(c.attempts || 0) + (c.nonPenalty || 0)}`
      } else if (c && c.pending > 0) {
        cls = 'pending'
        stat = `?${c.pending}`
      }
      const fbTag = c?.firstBlood ? '<i class="as-fb">FB</i>' : ''
      return `<div class="as-pill ${cls}${hi}" style="--pc:${esc(color)}" title="${esc(p.name || p.label)}">${fbTag}<span class="as-lbl">${esc(p.label)}</span><b>${esc(stat)}</b></div>`
    }).join('')
  }

  if (awardRankEl.value) {
    awardRankEl.value.textContent = step.rank == null
      ? '打星参赛（不占正式名次与奖牌名额）'
      : `最终正式排名 · 第 ${step.rank} 名${fbList.length ? ' · 含 ' + fbList.join('/') + ' 题一血' : ''}`
  }
  s.hidden = false
}

/* ── 顶部状态条 ── */
const STEP_LABEL: Record<string, string> = {
  select: '定位高亮',
  reveal: '当前揭晓',
  ceremony: '荣誉时刻',
  empty: '逐行检查',
  move: '焦点移动',
}

function updateBar(step: RollboardStep | null) {
  if (!boardData) return
  const medalCN: Record<string, string> = { gold: '金', silver: '银', bronze: '铜' }
  if (rbLabelTextEl.value) rbLabelTextEl.value.textContent = step ? (STEP_LABEL[step.kind] || '当前揭晓') : '当前揭晓'
  revealBarEl.value?.classList.toggle('ceremony', !!(step && step.kind === 'ceremony'))
  if (!step) {
    if (rbTeamEl.value) rbTeamEl.value.textContent = '封榜瞬间榜单'
    if (rbProbEl.value) { rbProbEl.value.textContent = '—'; rbProbEl.value.className = 'rb-prob'; rbProbEl.value.style.borderColor = '' }
    if (rbResultEl.value) {
      rbResultEl.value.className = 'rb-result'
      rbResultEl.value.textContent = `焦点在第 ${boardData.teams.length} 行 · 共 ${steps.length} 个原子步骤 · 空格 播放/暂停 · ← → 单步 · P 纯净模式 · E 终榜`
    }
    if (rbRankEl.value) rbRankEl.value.textContent = ''
    return
  }
  if (rbTeamEl.value) rbTeamEl.value.textContent = step.teamName
  if (rbResultEl.value) rbResultEl.value.className = 'rb-result'

  if (step.kind === 'select') {
    if (rbProbEl.value) { rbProbEl.value.textContent = step.problemLabel || '★'; rbProbEl.value.className = 'rb-prob waiting'; rbProbEl.value.style.borderColor = '' }
    if (rbResultEl.value) {
      rbResultEl.value.textContent = step.prepare === 'ceremony'
        ? '本队已全部揭晓 · 下一步展示荣誉'
        : `即将揭晓 · 题目 ${step.problemLabel} · ${step.pendingCount} 条待定结果`
    }
    if (rbRankEl.value) rbRankEl.value.textContent = `焦点第 ${step.focusPosition} 行`
    return
  }
  if (step.kind === 'empty') {
    if (rbProbEl.value) { rbProbEl.value.textContent = '·'; rbProbEl.value.className = 'rb-prob'; rbProbEl.value.style.borderColor = '' }
    if (rbResultEl.value) rbResultEl.value.textContent = '本行无待揭晓提交、无展示项 · 不跳过'
    if (rbRankEl.value) rbRankEl.value.textContent = `焦点第 ${step.focusPosition} 行 · 下一步上移`
    return
  }
  if (step.kind === 'move') {
    if (rbProbEl.value) { rbProbEl.value.textContent = '↑'; rbProbEl.value.className = 'rb-prob'; rbProbEl.value.style.borderColor = '' }
    if (rbResultEl.value) rbResultEl.value.textContent = `焦点从第 ${step.fromPosition} 行移到第 ${step.toPosition} 行`
    if (rbRankEl.value) rbRankEl.value.textContent = `焦点第 ${step.focusPosition} 行 · ${step.teamName}`
    return
  }
  if (step.kind === 'ceremony') {
    if (rbProbEl.value) {
      rbProbEl.value.textContent = step.ceremonyType === 'firstBlood' ? 'FB' : (medalCN[step.medal || ''] || '奖')
      rbProbEl.value.className = 'rb-prob'
      rbProbEl.value.style.borderColor = ''
    }
    if (rbResultEl.value) {
      rbResultEl.value.className = 'rb-result ac'
      rbResultEl.value.textContent = step.ceremonyType === 'firstBlood'
        ? `全场最快通过 ${(step.problems || []).join('、')} 题`
        : `获得${step.group ? `${step.group} ` : ''}${medalCN[step.medal || ''] || ''}奖 · 第 ${step.rank} 名`
    }
    if (rbRankEl.value) rbRankEl.value.textContent = `焦点第 ${step.focusPosition} 行 · 已揭晓完毕`
    return
  }

  const prob = boardData.problems.find((p) => p.id === step.problemId)
  if (rbProbEl.value) {
    rbProbEl.value.textContent = step.problemLabel || '—'
    rbProbEl.value.className = 'rb-prob'
    rbProbEl.value.style.borderColor = prob?.color || ''
  }
  const chain = step.reveals.map((r) => r.verdict).join(' → ')
  if (rbResultEl.value) {
    if (step.solvedNow) {
      rbResultEl.value.className = 'rb-result ac'
      rbResultEl.value.textContent = `✔ 通过！${chain} · 用时 ${formatClock(step.cellAfter?.solveSec || 0)}${step.firstBlood ? ' · 一血 (FB)' : ''}`
    } else {
      rbResultEl.value.className = 'rb-result wa'
      rbResultEl.value.textContent = `✘ 未通过 · ${chain}`
    }
  }
  if (rbRankEl.value) {
    if (step.rankMoved) {
      const next = boardData.teams.find((t) => t.id === step.focusTeamAfter)
      const moveText = (step.rankDelta || 0) > 0
        ? `↑ 升 ${step.rankDelta} 名`
        : `↑ 上移 ${step.positionDelta || 0} 行`
      rbRankEl.value.textContent = `${moveText} · 焦点 → ${next ? next.name : step.focusTeamAfter}`
    } else {
      const rankText = step.rankAfter == null ? '打星 (*)' : `第 ${step.rankAfter} 名`
      rbRankEl.value.textContent = `${rankText} · 焦点第 ${step.focusPosition} 行`
    }
  }
}

/* ── 播放控制 ── */
function stepInterval(kind?: string): number {
  const scaled = speedMs.value * (PACE[kind || ''] || 1)
  if (kind === 'select') return Math.max(MIN_SELECT_MS, scaled)
  return Math.max(40, scaled)
}

function schedule() {
  if (timer) clearTimeout(timer)
  if (!playing.value) return
  const wait = stepInterval(steps[cursor]?.kind)
  timer = setTimeout(() => {
    if (!playing.value) return
    if (cursor >= steps.length - 1) { pause(); showFinale(); return }
    render(cursor + 1, true)
    schedule()
  }, wait)
}

function play() {
  if (!boardData || !steps.length) return
  closeSplash(false)
  stopIntroPan()
  if (cursor >= steps.length - 1) render(-1, false)
  playing.value = true
  emitState()
  schedule()
}

function pause() {
  playing.value = false
  if (timer) { clearTimeout(timer); timer = null }
  emitState()
}

function next() {
  if (splashActive) { closeSplash(true); return }
  if (introPanning) { skipIntroPan(false); return }
  pause()
  if (cursor >= steps.length - 1) { showFinale(); return }
  render(cursor + 1, true)
}

function prev() {
  closeSplash(false)
  stopIntroPan()
  pause()
  hideFinale()
  if (cursor > -1) render(cursor - 1, true)
}

function reset() {
  closeSplash(false)
  stopIntroPan()
  pause()
  hideFinale()
  finaleShown = false
  render(-1, false)
}

function goEnd() {
  closeSplash(false)
  stopIntroPan()
  pause()
  hideFinale()
  finaleShown = false
  render(steps.length - 1, true)
  hideAward()
}

function findStep(from: number, dir: 1 | -1, pred: (s: RollboardStep) => boolean): number {
  for (let i = from + dir; i >= 0 && i < steps.length; i += dir) {
    if (pred(steps[i])) return i
  }
  return -1
}

function jumpReveal(dir: 1 | -1) {
  closeSplash(false)
  stopIntroPan()
  const i = findStep(cursor, dir, (s) => s.kind === 'reveal')
  if (i >= 0) { pause(); render(i, true); hud(dir > 0 ? '下一个揭晓' : '上一个揭晓') }
  else hud('没有更多揭晓')
}

function jumpCeremony(dir: 1 | -1) {
  closeSplash(false)
  stopIntroPan()
  const i = findStep(cursor, dir, (s) => s.kind === 'ceremony')
  if (i >= 0) { pause(); render(i, true); hud('下一个荣誉时刻') }
  else hud('没有更多荣誉时刻')
}

function jumpTeam(dir: 1 | -1) {
  closeSplash(false)
  stopIntroPan()
  const i = findStep(cursor, dir, (s) => s.kind === 'move')
  if (i >= 0) { pause(); render(i, true); hud('下一支队伍') }
  else hud('已在队首')
}

function hideFinale() {
  if (finaleEl.value) finaleEl.value.hidden = true
  emitState()
}

function showFinale() {
  hideAward()
  if (!boardData || !built || !finaleEl.value) return
  if (finaleShown) { finaleEl.value.hidden = false; emitState(); return }
  finaleShown = true
  const ranks = built.finalRanks
  const champ = ranks.find((r) => !r.starred) || ranks[0]
  if (championNameEl.value) championNameEl.value.textContent = champ ? champ.name : '—'
  if (championInfoEl.value) {
    championInfoEl.value.textContent = champ
      ? `${champ.org || ''}${champ.group ? ` · ${champ.group}` : ''} · 通过 ${champ.solved} 题 · 罚时 ${champ.penaltyMin} 分钟`
      : ''
  }
  const medalLabel: Record<string, string> = { gold: '金奖', silver: '银奖', bronze: '铜奖' }
  const awardedRows = ranks.filter((r) => r.medal)
  if (finaleMedalsEl.value) {
    finaleMedalsEl.value.innerHTML = awardedRows
      .slice(0, 12)
      .map((r) => `<div class="fm ${r.medal}"><b>${medalLabel[r.medal]}${r.group ? `(${esc(r.group)})` : ''} · ${esc(r.name)}</b><span>${esc(r.org || '')} · ${r.solved} 题 / ${r.penaltyMin}′</span></div>`)
      .join('')
  }
  finaleEl.value.hidden = false
  emitState()
}

function replayFinale() {
  hideFinale()
  finaleShown = false
  render(-1, false)
  play()
}

function toggleFullscreen() {
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
  else document.documentElement.requestFullscreen?.().catch(() => {})
}

function beep(step: RollboardStep) {
  if (!soundEnabled.value) return
  const ceremony = step.kind === 'ceremony'
  const ac = step.kind === 'reveal' && step.solvedNow
  try {
    const AudioCtor = window.AudioContext || (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext
    audioCtx = audioCtx || new AudioCtor()
    if (audioCtx.state === 'suspended') audioCtx.resume()
    const t = audioCtx.currentTime
    const notes = ceremony ? [523, 659, 784, 1046] : (ac ? [660, 880, 1174] : [220])
    const gap = ceremony ? 0.09 : 0.07
    notes.forEach((f, i) => {
      if (!audioCtx) return
      const o = audioCtx.createOscillator()
      const g = audioCtx.createGain()
      o.type = (ceremony || ac) ? 'sine' : 'triangle'
      o.frequency.value = f
      g.gain.setValueAtTime(0.0001, t + i * gap)
      g.gain.exponentialRampToValueAtTime(ceremony ? 0.16 : (ac ? 0.14 : 0.07), t + i * gap + 0.02)
      g.gain.exponentialRampToValueAtTime(0.0001, t + i * gap + 0.26)
      o.connect(g)
      g.connect(audioCtx.destination)
      o.start(t + i * gap)
      o.stop(t + i * gap + 0.28)
    })
  } catch { /* silent */ }
}

/* ── 命令执行（供 BroadcastChannel & 外部调用） ── */
function executeCommand(name: RollboardCommandName, payload?: string) {
  switch (name) {
    case 'begin': reset(); break
    case 'reverse': prev(); break
    case 'advance': next(); break
    case 'toggleAuto': playing.value ? pause() : play(); break
    case 'play': play(); break
    case 'pause': pause(); break
    case 'speedUp': speedUp(); break
    case 'speedDown': speedDown(); break
    case 'setSpeed': {
      const n = Number(payload)
      if (Number.isFinite(n)) {
        if (SPEEDS.includes(n as (typeof SPEEDS)[number])) setSpeed(n)
        else setSpeed(nearestSpeedMsFromMultiplier(n))
      }
      break
    }
    case 'togglePure': setPure(!pureMode.value); break
    case 'setPure': setPure(payload !== 'false'); break
    case 'setStepMode':
      stepMode.value = payload === 'submission' ? 'submission' : 'problem'
      pause()
      rebuild()
      break
    case 'setGiveAwards':
      giveAwards.value = payload !== 'false'
      pause()
      rebuild()
      break
    case 'setIncludeStarred':
      includeStarred.value = payload === 'true'
      pause()
      rebuild()
      break
    case 'setAnimation': animEnabled.value = payload !== 'false'; break
    case 'setSound': soundEnabled.value = payload !== 'false'; break
    case 'setFocusStyle': focusStyle.value = payload === 'accent' ? 'accent' : 'invert'; break
    case 'toggleTheme': theme.value = theme.value === 'dark' ? 'light' : 'dark'; break
    case 'closeSplash': closeSplash(payload !== 'false'); break
    case 'skipPan': skipIntroPan(payload !== 'false'); break
    case 'jumpEnd': goEnd(); break
    case 'jumpRevealNext': jumpReveal(1); break
    case 'jumpRevealPrev': jumpReveal(-1); break
    case 'jumpCeremonyNext': jumpCeremony(1); break
    case 'jumpTeamNext': jumpTeam(1); break
  }
}

function applySettings(patch: RollboardSettingsPatch) {
  let needRebuild = false
  if (patch.speedMs != null && SPEEDS.includes(patch.speedMs as (typeof SPEEDS)[number])) {
    speedMs.value = patch.speedMs
  } else if (patch.speed != null && Number.isFinite(patch.speed)) {
    speedMs.value = nearestSpeedMsFromMultiplier(patch.speed)
  }
  if (patch.stepMode && patch.stepMode !== stepMode.value) {
    stepMode.value = patch.stepMode
    needRebuild = true
  }
  if (patch.giveAwards !== undefined && patch.giveAwards !== giveAwards.value) {
    giveAwards.value = patch.giveAwards
    needRebuild = true
  }
  if (patch.includeStarred !== undefined && patch.includeStarred !== includeStarred.value) {
    includeStarred.value = patch.includeStarred
    needRebuild = true
  }
  if (patch.animation !== undefined) animEnabled.value = patch.animation
  if (patch.sound !== undefined) soundEnabled.value = patch.sound
  if (patch.focusStyle) focusStyle.value = patch.focusStyle
  if (patch.theme) theme.value = patch.theme
  if (patch.pure !== undefined) setPure(patch.pure, true)
  if (needRebuild && boardData) {
    pause()
    rebuild(splashActive)
  } else {
    emitState()
  }
}

/* ── 载入数据 ── */
async function loadData(raw: AnyRollcallData) {
  pause()
  hideFinale()
  hideAward()
  boardData = normalize(raw)
  await nextTick()
  if (titleEl.value) titleEl.value.textContent = boardData.meta.title || '滚榜'
  if (subtitleEl.value) {
    const src = props.sourceLabel || boardData.meta.sourceName || boardData.meta.sourceType
    subtitleEl.value.textContent = `${boardData.meta.subtitle ? boardData.meta.subtitle + ' · ' : ''}${boardData.teams.length} 队 / ${boardData.problems.length} 题 · ${src}`
  }
  if (freezeTextEl.value) {
    freezeTextEl.value.textContent = boardData.meta.freezeEnabled === false
      ? '无封榜'
      : `${Math.round((boardData.meta.freezeSec || 0) / 60)} min`
  }
  buildSkeleton()
  rebuild(true)
  openSplash()
}

/* ── 键盘 & 鼠标 & 视口监听 ── */
function onKeyDown(e: KeyboardEvent) {
  const t = e.target as HTMLElement | null
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT')) return

  if (splashActive) {
    if ([' ', 'Enter', 'ArrowRight', 'ArrowDown'].includes(e.key)) {
      e.preventDefault()
      closeSplash(true)
    } else if (e.key === 'Escape') {
      e.preventDefault()
      closeSplash(false)
    }
    return
  }
  if (introPanning) {
    if ([' ', 'Enter', 'ArrowRight', 'ArrowDown'].includes(e.key)) {
      e.preventDefault()
      skipIntroPan(true)
    } else if (e.key === 'Escape') {
      e.preventDefault()
      skipIntroPan(false)
    }
    return
  }
  if (e.key === 'Escape') {
    if (helpOpen.value) { helpOpen.value = false; return }
    if (drawerOpen.value) { drawerOpen.value = false; return }
    if (pureMode.value) { setPure(false); return }
    hideFinale()
    hideAward()
    pause()
    return
  }
  if (drawerOpen.value || helpOpen.value) return

  const k = e.key
  if (k === ' ') { e.preventDefault(); playing.value ? pause() : play() }
  else if (k === 'ArrowRight' || k === 'Enter' || k === 'PageDown') { e.preventDefault(); next() }
  else if (k === 'ArrowLeft' || k === 'PageUp' || k === 'b' || k === 'B') { e.preventDefault(); prev() }
  else if (k === 'r' || k === 'R' || k === '0') { e.preventDefault(); reset() }
  else if (k === 'e' || k === 'E') { e.preventDefault(); goEnd() }
  else if (k === 'p' || k === 'P') { e.preventDefault(); setPure(!pureMode.value) }
  else if (k === '.' || k === '+' || k === '=') { e.preventDefault(); speedUp() }
  else if (k === ',' || k === '-' || k === '_') { e.preventDefault(); speedDown() }
  else if (k === ']') { e.preventDefault(); jumpReveal(1) }
  else if (k === '[') { e.preventDefault(); jumpReveal(-1) }
  else if (k === 'c' || k === 'C') { e.preventDefault(); jumpCeremony(1) }
  else if (k === 'n' || k === 'N') { e.preventDefault(); jumpTeam(1) }
  else if (k === 's' || k === 'S') { e.preventDefault(); drawerOpen.value = !drawerOpen.value }
  else if (k === 'h' || k === 'H') { e.preventDefault(); helpOpen.value = !helpOpen.value }
  else if (k === 't' || k === 'T') { e.preventDefault(); theme.value = theme.value === 'dark' ? 'light' : 'dark' }
  else if (k === 'f' || k === 'F') { e.preventDefault(); toggleFullscreen() }
}

function onMouseMove() {
  if (!pureMode.value) return
  pureShowCursor.value = true
  if (moveCursorTimer) clearTimeout(moveCursorTimer)
  moveCursorTimer = setTimeout(() => { pureShowCursor.value = false }, 1600)
}

function onWheel(e: WheelEvent) {
  if (e.ctrlKey) return
  e.preventDefault()
}

function onResize() {
  requestAnimationFrame(() => {
    measureMetrics()
    if (displayedFrame?.focusTeamId) {
      const focusTr = rowEls.get(displayedFrame.focusTeamId)
      if (focusTr) {
        moveFocusRail(displayedFrame.focusPosition, false, focusMedalOf(displayedFrame))
        anchorFocusRow(focusTr, displayedFrame.focusPosition, false)
      }
    }
  })
}

watch(() => props.data, (v) => { if (v) void loadData(v) })
watch(() => props.command, (cmd) => { if (cmd) executeCommand(cmd.name, cmd.payload) })

onMounted(() => {
  const w = window as unknown as Record<string, unknown>
  w.__goto = (i: number) => {
    closeSplash(false)
    stopIntroPan()
    pause()
    render(Math.min(Math.max(i | 0, -1), steps.length - 1), true)
  }
  w.__renderAt = w.__goto
  document.addEventListener('keydown', onKeyDown)
  document.addEventListener('mousemove', onMouseMove)
  window.addEventListener('resize', onResize)
  document.addEventListener('fullscreenchange', onResize)
  tableWrapEl.value?.addEventListener('wheel', onWheel, { passive: false })
  void loadData(props.data)
})

onBeforeUnmount(() => {
  pause()
  stopIntroPan()
  cancelScrollGlide()
  if (hudTimer) clearTimeout(hudTimer)
  if (moveCursorTimer) clearTimeout(moveCursorTimer)
  document.removeEventListener('keydown', onKeyDown)
  document.removeEventListener('mousemove', onMouseMove)
  window.removeEventListener('resize', onResize)
  document.removeEventListener('fullscreenchange', onResize)
  tableWrapEl.value?.removeEventListener('wheel', onWheel)
})

defineExpose({
  executeCommand,
  applySettings,
  getState,
  getDebug: () => ({
    cursor,
    totalSteps: steps.length,
    splashActive,
    introPanning,
    playing: playing.value,
    pureMode: pureMode.value,
    stepMode: stepMode.value,
    giveAwards: giveAwards.value,
    stats: built?.stats,
    finalRanks: built?.finalRanks,
  }),
})
</script>

<template>
  <div
    ref="rootEl"
    class="rb-root"
    :class="{
      pure: pureMode,
      'pure-show-cursor': pureShowCursor,
      'focus-accent': focusStyle === 'accent',
      'fx-off': fxOff,
      'fx-calm': fxCalm,
    }"
    :data-theme="theme"
  >
    <div class="board-shell">
      <header class="board-head">
        <div class="bh-left">
          <div class="logo">RB</div>
          <div class="bh-title">
            <h1 ref="titleEl">载入中…</h1>
            <p ref="subtitleEl">RollBoard</p>
          </div>
        </div>
        <div class="bh-center">
          <div class="progress"><div ref="progressBarEl" /></div>
        </div>
        <div class="bh-right">
          <div class="stat"><span>STEP</span><b ref="progressTextEl">0 / 0</b></div>
          <div class="stat"><span>REMAIN</span><b ref="remainTextEl">0</b></div>
          <div class="stat"><span>FREEZE</span><b ref="freezeTextEl">—</b></div>
        </div>
      </header>

      <div ref="revealBarEl" class="reveal-bar">
        <div class="rb-label"><span class="pulse" /><span ref="rbLabelTextEl">当前揭晓</span></div>
        <div ref="rbTeamEl" class="rb-team">准备就绪</div>
        <div ref="rbProbEl" class="rb-prob">—</div>
        <div ref="rbResultEl" class="rb-result">按空格或「开始滚榜」</div>
        <div ref="rbRankEl" class="rb-rank" />
      </div>

      <div class="stage">
        <div
          ref="tableWrapEl"
          class="table-wrap"
          @click="introPanning && skipIntroPan(true)"
          @pointerdown="lastScrollTarget = null"
          @pointerup="lastScrollTarget = null"
        >
          <table ref="tableEl" class="board-table">
            <thead><tr ref="headRowEl" /></thead>
            <tbody ref="tbodyEl" />
          </table>
        </div>
      </div>

      <footer class="controls">
        <div class="ctl-group">
          <button class="cbtn primary" type="button" title="播放 / 暂停（空格）" @click="playing ? pause() : play()">
            {{ playing ? '❚❚ 暂停' : '▶ 开始滚榜' }}
          </button>
          <button class="cbtn" type="button" title="上一步（←）" @click="prev">◀</button>
          <button class="cbtn" type="button" title="下一步（→）" @click="next">▶</button>
          <button class="cbtn" type="button" title="重置（R）" @click="reset">↺</button>
          <button class="cbtn" type="button" title="跳到最终榜单（E）" @click="goEnd">⏭ 终榜</button>
          <button class="cbtn" type="button" title="纯净模式（P）" @click="setPure(!pureMode)">⛶ 纯净</button>
        </div>
        <div class="ctl-group right">
          <label class="ctl-label">
            速度
            <select :value="speedMs" @change="setSpeed(Number(($event.target as HTMLSelectElement).value))">
              <option :value="2000">0.5×</option>
              <option :value="1000">1×</option>
              <option :value="500">2×</option>
              <option :value="250">4×</option>
              <option :value="120">8×</option>
              <option :value="60">极速</option>
            </select>
          </label>
          <button class="cbtn" type="button" title="快捷键帮助（H）" @click="helpOpen = !helpOpen">⌨</button>
          <button class="cbtn" type="button" title="设置（S）" @click="drawerOpen = !drawerOpen">⚙</button>
          <button class="cbtn" type="button" title="切换深浅主题（T）" @click="theme = theme === 'dark' ? 'light' : 'dark'">◐</button>
          <button class="cbtn" type="button" title="全屏（F）" @click="toggleFullscreen">⛶</button>
        </div>
      </footer>

      <!-- 设置抽屉 -->
      <aside class="drawer" :class="{ show: drawerOpen }" :hidden="!drawerOpen">
        <div class="drawer-head">
          <h3>播放设置</h3>
          <button class="icon-btn" type="button" title="关闭（Esc）" @click="drawerOpen = false">×</button>
        </div>
        <div class="drawer-body">
          <label class="d-row">
            <span>揭晓粒度</span>
            <select
              :value="stepMode"
              @change="executeCommand('setStepMode', ($event.target as HTMLSelectElement).value)"
            >
              <option value="problem">一队一题</option>
              <option value="submission">逐条提交</option>
            </select>
          </label>
          <label class="d-row">
            <span>播放速度</span>
            <select :value="speedMs" @change="setSpeed(Number(($event.target as HTMLSelectElement).value))">
              <option :value="2000">0.5×</option>
              <option :value="1000">1×</option>
              <option :value="500">2×</option>
              <option :value="250">4×</option>
              <option :value="120">8×</option>
              <option :value="60">极速</option>
            </select>
          </label>
          <label class="d-row">
            <span>插入荣誉播报</span>
            <input
              type="checkbox"
              :checked="giveAwards"
              @change="executeCommand('setGiveAwards', String(($event.target as HTMLInputElement).checked))"
            >
          </label>
          <label class="d-row">
            <span>行移动动画</span>
            <input v-model="animEnabled" type="checkbox">
          </label>
          <label class="d-row">
            <span>打星队计入排名</span>
            <input
              type="checkbox"
              :checked="includeStarred"
              @change="executeCommand('setIncludeStarred', String(($event.target as HTMLInputElement).checked))"
            >
          </label>
          <label class="d-row">
            <span>音效</span>
            <input v-model="soundEnabled" type="checkbox">
          </label>
          <label class="d-row">
            <span>焦点样式</span>
            <select v-model="focusStyle">
              <option value="invert">反色（对比最强）</option>
              <option value="accent">主色高亮</option>
            </select>
          </label>
          <div class="d-note">改动即时生效；「揭晓粒度」「插入荣誉播报」「打星队」会重建原子步骤。</div>
        </div>
      </aside>
      <div class="drawer-mask" :class="{ show: drawerOpen }" :hidden="!drawerOpen" @click="drawerOpen = false" />

      <!-- 纯净模式浮层 -->
      <div ref="pureHudEl" class="pure-hud" hidden />

      <!-- 开场全榜巡礼跳过提示 -->
      <div ref="panHudEl" class="pan-hud" hidden @click="skipIntroPan(true)">
        <span class="pan-dot" />
        <span>正在纵览封榜榜单</span>
        <span class="hud-sep">·</span>
        <span>点击画面或按 <kbd>空格</kbd> / <kbd>→</kbd> 跳过</span>
      </div>

      <!-- 快捷键帮助 -->
      <div class="help-mask" :hidden="!helpOpen" @click.self="helpOpen = false">
        <div class="help-card">
          <div class="help-head">
            <h3>现场快捷键</h3>
            <button class="icon-btn" type="button" title="关闭（Esc / H）" @click="helpOpen = false">×</button>
          </div>
          <div class="help-grid">
            <div class="help-group">
              <h4>播放控制</h4>
              <div class="help-item"><span>播放 / 暂停</span><kbd class="hk">Space</kbd></div>
              <div class="help-item"><span>下一步</span><kbd class="hk">→ / Enter</kbd></div>
              <div class="help-item"><span>上一步</span><kbd class="hk">← / B</kbd></div>
              <div class="help-item"><span>重置到封榜</span><kbd class="hk">R / 0</kbd></div>
              <div class="help-item"><span>跳到终榜</span><kbd class="hk">E</kbd></div>
            </div>
            <div class="help-group">
              <h4>节奏与跳转</h4>
              <div class="help-item"><span>加速</span><kbd class="hk">. / +</kbd></div>
              <div class="help-item"><span>减速</span><kbd class="hk">, / -</kbd></div>
              <div class="help-item"><span>下 / 上一个揭晓</span><kbd class="hk">] / [</kbd></div>
              <div class="help-item"><span>下一个荣誉时刻</span><kbd class="hk">C</kbd></div>
              <div class="help-item"><span>下一支队伍</span><kbd class="hk">N</kbd></div>
            </div>
            <div class="help-group">
              <h4>舞台与界面</h4>
              <div class="help-item"><span>纯净模式开关</span><kbd class="hk">P</kbd></div>
              <div class="help-item"><span>播放设置抽屉</span><kbd class="hk">S</kbd></div>
              <div class="help-item"><span>切换深浅主题</span><kbd class="hk">T</kbd></div>
              <div class="help-item"><span>全屏切换</span><kbd class="hk">F</kbd></div>
              <div class="help-item"><span>退出 / 关闭浮层</span><kbd class="hk">Esc</kbd></div>
            </div>
          </div>
        </div>
      </div>

      <!-- 终榜总结卡 -->
      <div ref="finaleEl" class="finale" hidden>
        <div class="finale-card">
          <div class="finale-kicker">FINAL STANDINGS</div>
          <h2>滚榜完成</h2>
          <div ref="championNameEl" class="finale-champion">—</div>
          <div ref="championInfoEl" class="finale-sub">—</div>
          <div ref="finaleMedalsEl" class="finale-medals" />
          <div class="finale-actions">
            <button class="cbtn primary" type="button" @click="replayFinale">↺ 重新滚榜</button>
            <button class="cbtn" type="button" @click="hideFinale(); hideAward()">查看最终榜单</button>
          </div>
        </div>
      </div>
    </div>

    <!-- 开场序幕 -->
    <div ref="splashEl" class="splash" hidden @click="closeSplash(true)">
      <div class="splash-backdrop" aria-hidden="true">
        <div class="splash-spot splash-spot-l" />
        <div class="splash-spot splash-spot-r" />
        <div ref="splashWatermarkEl" class="splash-watermark">2026</div>
        <div class="splash-grid" />
        <div class="splash-frame"><i /><i /><i /><i /></div>
      </div>
      <div class="splash-layout">
        <header class="splash-bar">
          <div class="splash-brand"><span class="sb-dot" /><span>FINAL STANDINGS · 颁奖与滚榜仪式</span></div>
          <div ref="splashLiveEl" class="splash-live">FROZEN</div>
        </header>
        <main class="splash-hero">
          <div ref="splashBalloonsEl" class="splash-balloons" aria-hidden="true" />
          <h1 ref="splashTitleEl">比赛</h1>
          <p class="splash-tagline">封榜终局将启 · 每一份悬念即将揭晓</p>
          <div ref="splashStatsEl" class="splash-metrics" />
        </main>
        <section ref="splashParadeWrapEl" class="splash-parade-wrap" hidden aria-label="参赛高校巡礼">
          <div ref="splashParadeEl" class="splash-parade-track" />
        </section>
        <footer class="splash-foot">
          <div class="splash-cta-btn">
            <span class="cta-tri" aria-hidden="true">▶</span>
            <span>开启滚榜</span>
          </div>
          <div class="splash-hint">按 <kbd>空格</kbd> 或点击画面任意处</div>
        </footer>
      </div>
    </div>

    <!-- 全屏奖项 / 一血播报舞台 -->
    <div ref="awardScreenEl" class="award-screen" hidden @click="next">
      <div class="award-backdrop" aria-hidden="true">
        <div class="award-glow" />
        <div class="award-grid" />
        <div class="award-beam" />
      </div>
      <div class="award-stage">
        <div class="award-topbar">
          <span ref="awardContestEl" class="award-contest">—</span>
          <span ref="awardTagEl" class="award-tag">MEDAL CEREMONY</span>
        </div>
        <div class="award-hero">
          <div class="award-crest-wrap">
            <div class="award-ring" aria-hidden="true" />
            <div ref="awardEmblemEl" class="award-emblem">★</div>
            <div ref="awardCornerEl" class="award-corner" aria-hidden="true" />
          </div>
          <div class="award-heading">
            <div ref="awardKickerEl" class="award-kicker">GOLD MEDAL</div>
            <h2 ref="awardTitleEl">金 奖</h2>
            <div ref="awardFbPillsEl" class="award-fb-pills" hidden />
          </div>
        </div>
        <div class="award-identity">
          <div ref="awardTeamEl" class="award-team">—</div>
          <div class="award-org-row">
            <span ref="awardOrgEl" class="award-org" />
            <span ref="awardGroupEl" class="award-group" hidden />
          </div>
          <div ref="awardCitationEl" class="award-citation" />
        </div>
        <div ref="awardMetricsEl" class="award-metrics" />
        <div class="award-strip-wrap">
          <div ref="awardStripLabelEl" class="award-strip-label">本队赛题战绩全览</div>
          <div ref="awardStripEl" class="award-strip" />
        </div>
        <div class="award-footer">
          <div ref="awardRankEl" class="award-rank" />
          <div class="award-hint">按 <kbd>→</kbd> 或 <kbd>空格</kbd> 继续 · 点击画面继续 · <kbd>Esc</kbd> 返回榜单</div>
        </div>
      </div>
    </div>
  </div>
</template>
