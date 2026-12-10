// 抽奖状态机（模块级单态 + localStorage 持久化：切换页面与刷新浏览器均保留抽奖记录与名单配置）
import { computed, reactive } from 'vue'

export type LotterySource = 'contest' | 'manual'
export type LotteryContestLoadMode = 'scoreboard' | 'registration'
export type LotteryStatus = 'idle' | 'rolling' | 'revealing' | 'complete'

export interface LotteryRound {
  round: number
  winners: string[]
  prizeLabel?: string
  timestamp: string
}

export interface LotteryState {
  source: LotterySource
  contestId: string | null
  contestLoadMode: LotteryContestLoadMode
  nameField: string
  excludeStarred: boolean
  selectedGroup: string
  manualText: string
  prizeLabel: string
  names: string[]
  allowRepeat: boolean
  drawCount: number
  status: LotteryStatus
  currentWinners: string[]
  results: LotteryRound[]
  drawnNames: Set<string>
}

export const LOTTERY_STORAGE_KEY = 'nekovisi:lottery:v1'
export const LOTTERY_SCHEMA_VERSION = 2

interface PersistedLotteryPayload {
  version?: number
  source: LotterySource
  contestId: string | null
  contestLoadMode?: LotteryContestLoadMode
  nameField: string
  excludeStarred?: boolean
  selectedGroup?: string
  manualText: string
  prizeLabel: string
  names: string[]
  allowRepeat: boolean
  drawCount: number
  currentWinners: string[]
  results: LotteryRound[]
  drawnNames: string[]
}

function defaultState(): LotteryState {
  return {
    source: 'contest',
    contestId: null,
    contestLoadMode: 'scoreboard',
    nameField: '',
    excludeStarred: false,
    selectedGroup: '',
    manualText: '',
    prizeLabel: '',
    names: [],
    allowRepeat: false,
    drawCount: 1,
    status: 'idle',
    currentWinners: [],
    results: [],
    drawnNames: new Set(),
  }
}

function loadPersisted(): Partial<PersistedLotteryPayload> | null {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return null
    const raw = window.localStorage.getItem(LOTTERY_STORAGE_KEY)
    if (!raw) return null
    const parsed = JSON.parse(raw) as Partial<PersistedLotteryPayload>
    if (!parsed || typeof parsed !== 'object') return null
    return parsed
  } catch {
    return null
  }
}

function savePersisted(s: LotteryState) {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return
    const payload: PersistedLotteryPayload = {
      version: LOTTERY_SCHEMA_VERSION,
      source: s.source,
      contestId: s.contestId,
      contestLoadMode: s.contestLoadMode,
      nameField: s.nameField,
      excludeStarred: s.excludeStarred,
      selectedGroup: s.selectedGroup,
      manualText: s.manualText,
      prizeLabel: s.prizeLabel,
      names: [...s.names],
      allowRepeat: s.allowRepeat,
      drawCount: s.drawCount,
      currentWinners: [...s.currentWinners],
      results: s.results.map((r) => ({
        round: r.round,
        winners: [...r.winners],
        prizeLabel: r.prizeLabel,
        timestamp: r.timestamp,
      })),
      drawnNames: Array.from(s.drawnNames),
    }
    window.localStorage.setItem(LOTTERY_STORAGE_KEY, JSON.stringify(payload))
  } catch {
    /* 隐私模式或存储配额满时降级为内存态 */
  }
}

function hydrateState(target: LotteryState) {
  const base = defaultState()
  const saved = loadPersisted()
  const savedVersion = typeof saved?.version === 'number' ? saved.version : 1
  const isLegacyV1 = Boolean(saved) && savedVersion < LOTTERY_SCHEMA_VERSION

  target.source = saved?.source === 'manual' ? 'manual' : base.source
  if (isLegacyV1) {
    // 旧版 v1 的 contestId 实际是报名表 formId，升级至 v2 时必须重置，避免拿旧 formId 去请求比赛接口
    target.contestId = null
    target.nameField = ''
  } else {
    target.contestId = typeof saved?.contestId === 'string' ? saved.contestId : base.contestId
    target.nameField = typeof saved?.nameField === 'string' ? saved.nameField : base.nameField
  }
  target.contestLoadMode = saved?.contestLoadMode === 'registration' ? 'registration' : base.contestLoadMode
  target.excludeStarred = Boolean(saved?.excludeStarred)
  target.selectedGroup = typeof saved?.selectedGroup === 'string' ? saved.selectedGroup : base.selectedGroup
  target.manualText = typeof saved?.manualText === 'string' ? saved.manualText : base.manualText
  target.prizeLabel = typeof saved?.prizeLabel === 'string' ? saved.prizeLabel : base.prizeLabel
  target.names = Array.isArray(saved?.names) ? saved.names.map(String).filter(Boolean) : base.names
  target.allowRepeat = Boolean(saved?.allowRepeat)
  target.drawCount = typeof saved?.drawCount === 'number' && saved.drawCount >= 1 ? Math.floor(saved.drawCount) : base.drawCount
  target.status = 'idle'
  target.results = Array.isArray(saved?.results)
    ? saved.results
        .filter((r) => r && Array.isArray(r.winners))
        .map((r, idx) => ({
          round: typeof r.round === 'number' ? r.round : idx + 1,
          winners: r.winners.map(String),
          prizeLabel: typeof r.prizeLabel === 'string' ? r.prizeLabel : undefined,
          timestamp: typeof r.timestamp === 'string' ? r.timestamp : '',
        }))
    : []
  const drawn = new Set<string>()
  if (Array.isArray(saved?.drawnNames)) {
    for (const n of saved.drawnNames) drawn.add(String(n))
  } else {
    for (const r of target.results) {
      for (const w of r.winners) drawn.add(w)
    }
  }
  target.drawnNames = drawn
  target.currentWinners = Array.isArray(saved?.currentWinners)
    ? saved.currentWinners.map(String)
    : target.results.length > 0
      ? [...target.results[target.results.length - 1].winners]
      : []
}

// 模块级共享状态：路由切换后再次回到 /lottery 仍保持完整抽奖状态与记录
const sharedState = reactive<LotteryState>(defaultState())
let initialized = false

function ensureHydrated() {
  if (!initialized) {
    hydrateState(sharedState)
    initialized = true
  }
}

/** 供单测在用例间重置共享状态（不会影响生产运行） */
export function resetLotteryState() {
  try {
    if (typeof window !== 'undefined' && window.localStorage) {
      window.localStorage.removeItem(LOTTERY_STORAGE_KEY)
    }
  } catch {
    /* ignore */
  }
  hydrateState(sharedState)
  initialized = true
}

/** 供单测模拟页面刷新（从 localStorage 重新水合） */
export function rehydrateLotteryFromStorage() {
  hydrateState(sharedState)
  initialized = true
}

/** Fisher-Yates shuffle（原地副本） */
function shuffle<T>(arr: T[]): T[] {
  const a = [...arr]
  for (let i = a.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1))
    ;[a[i], a[j]] = [a[j], a[i]]
  }
  return a
}

function sameStringList(a: string[], b: string[]): boolean {
  if (a.length !== b.length) return false
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false
  }
  return true
}

function formatNowTime(): string {
  const d = new Date()
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

export function useLottery() {
  ensureHydrated()
  const state = sharedState

  function setSource(source: LotterySource) {
    state.source = source
    savePersisted(state)
  }

  function setContestId(id: string | null) {
    if (state.contestId !== id) {
      state.contestId = id
      state.nameField = ''
      state.selectedGroup = ''
      savePersisted(state)
    }
  }

  function setContestLoadMode(mode: LotteryContestLoadMode) {
    if (state.contestLoadMode !== mode) {
      state.contestLoadMode = mode
      savePersisted(state)
    }
  }

  function setNameField(field: string) {
    state.nameField = field
    savePersisted(state)
  }

  function setExcludeStarred(exclude: boolean) {
    if (state.excludeStarred !== exclude) {
      state.excludeStarred = exclude
      savePersisted(state)
    }
  }

  function setSelectedGroup(group: string) {
    if (state.selectedGroup !== group) {
      state.selectedGroup = group
      savePersisted(state)
    }
  }

  function setManualText(text: string) {
    state.manualText = text
    savePersisted(state)
  }

  function setPrizeLabel(label: string) {
    state.prizeLabel = label
    savePersisted(state)
  }

  function setNames(names: string[], opts?: { preserveResults?: boolean }) {
    const next = names.map((s) => s.trim()).filter(Boolean)
    const unchanged = sameStringList(state.names, next)
    state.names = next
    if (!unchanged && !opts?.preserveResults) {
      // 仅在显式要求不保留或列表变更时保留历史记录，避免切回页面或微调名单时丢失历史
      const nameSet = new Set(next)
      const nextDrawn = new Set<string>()
      for (const n of state.drawnNames) {
        if (nameSet.has(n)) nextDrawn.add(n)
      }
      state.drawnNames = nextDrawn
    }
    const availCount = state.allowRepeat
      ? state.names.length
      : state.names.filter((n) => !state.drawnNames.has(n)).length
    if (availCount > 0 && state.drawCount > availCount) {
      state.drawCount = availCount
    }
    savePersisted(state)
  }

  function setAllowRepeat(allow: boolean) {
    state.allowRepeat = allow
    savePersisted(state)
  }

  function setDrawCount(count: number) {
    state.drawCount = Math.max(1, Math.min(count || 1, state.names.length || 999))
    savePersisted(state)
  }

  function startDraw() {
    const available = state.allowRepeat ? state.names : state.names.filter((n) => !state.drawnNames.has(n))
    if (available.length < state.drawCount || state.status === 'rolling') return
    const winners = shuffle(available).slice(0, state.drawCount)
    state.status = 'rolling'
    state.currentWinners = winners
  }

  function completeDraw() {
    if (state.currentWinners.length === 0) {
      state.status = 'idle'
      return
    }
    const newDrawn = new Set(state.drawnNames)
    for (const w of state.currentWinners) newDrawn.add(w)
    const label = state.prizeLabel.trim()
    state.results.push({
      round: state.results.length + 1,
      winners: [...state.currentWinners],
      prizeLabel: label || undefined,
      timestamp: formatNowTime(),
    })
    state.status = 'complete'
    state.drawnNames = newDrawn
    savePersisted(state)
  }

  function undoLastRound() {
    if (state.results.length === 0 || state.status === 'rolling') return
    state.results.pop()
    const rebuilt = new Set<string>()
    for (const r of state.results) {
      for (const w of r.winners) rebuilt.add(w)
    }
    state.drawnNames = rebuilt
    state.currentWinners = state.results.length > 0 ? [...state.results[state.results.length - 1].winners] : []
    state.status = 'idle'
    savePersisted(state)
  }

  function clearResults() {
    state.results = []
    state.drawnNames = new Set()
    state.currentWinners = []
    state.status = 'idle'
    savePersisted(state)
  }

  function resetStatus() {
    state.status = 'idle'
  }

  const availableNames = computed(() =>
    state.allowRepeat ? state.names : state.names.filter((n) => !state.drawnNames.has(n)),
  )

  const canDraw = computed(
    () => state.names.length > 0 && availableNames.value.length >= state.drawCount && state.status !== 'rolling',
  )

  const isExhausted = computed(
    () => !state.allowRepeat && availableNames.value.length === 0 && state.names.length > 0,
  )

  return {
    state,
    setSource,
    setContestId,
    setContestLoadMode,
    setNameField,
    setExcludeStarred,
    setSelectedGroup,
    setManualText,
    setPrizeLabel,
    setNames,
    setAllowRepeat,
    setDrawCount,
    startDraw,
    completeDraw,
    undoLastRound,
    clearResults,
    resetStatus,
    availableNames,
    canDraw,
    isExhausted,
  }
}
