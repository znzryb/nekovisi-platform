/**
 * RollBoard 统一滚榜数据契约（rollboard/1）与旧版 Resolver 快照兼容类型。
 *
 * 后端 RollcallDataAssembler 直接产出 canonical `rollboard/1`，前端
 * `rollboardSchema.ts` 也自动兼容磁盘上可能残留的旧版 ResolverContestData 快照。
 */

export type RollboardMedal = 'gold' | 'silver' | 'bronze' | ''

export interface RollboardProblem {
  id: string
  label: string
  name: string
  color: string
}

export interface RollboardTeam {
  id: string
  name: string
  org: string
  orgShort?: string
  logo?: string
  group: string
  starred: boolean
  hidden: boolean
}

export interface RollboardCell {
  attempts: number
  nonPenalty: number
  lastFailVerdict: string
  pending: number
  solved: boolean
  solveSec: number | null
  firstBlood: boolean
}

export interface RollboardSubmission {
  id: string
  teamId: string
  problemId: string
  timeSec: number
  verdict: string
  penalty: boolean
  pendingAtFreeze: boolean
}

export interface RollboardMeta {
  id: string
  title: string
  subtitle: string
  sourceType: string
  sourceName: string
  sourceUrl?: string
  contestId: string
  startTime: string
  endTime: string
  freezeTime: string
  durationSec: number
  freezeSec: number
  freezeEnabled?: boolean
  penaltyMin: number
  medals: {
    gold: number
    silver: number
    bronze: number
  }
  /** 平台 MedalPolicy 计算出的权威每队奖项（支持全局/分组/独立配额/0=无奖） */
  medalsByTeam?: Record<string, 'gold' | 'silver' | 'bronze' | null>
  groups?: string[]
  awardPolicyVersion?: number
  medalConfig?: Record<string, unknown> | null
  fetchedAt?: string
  note?: string
  stats?: Record<string, unknown>
  validation?: unknown
}

export interface RollboardData {
  schema: 'rollboard/1'
  meta: RollboardMeta
  problems: RollboardProblem[]
  teams: RollboardTeam[]
  frozen: Record<string, Record<string, RollboardCell>>
  submissions: RollboardSubmission[]
  __warnings?: string[]
}

/** 兼容旧版 Resolver 快照（磁盘旧槽位/历史归档） */
export type LegacyProblemResult =
  | {
      status: 'SOLVED' | 'PENDING' | 'FAILED'
      attempts: number
      time: number
      fts: boolean
      penalty?: number
    }
  | null

export interface LegacyResolverContestData {
  contest: {
    name: string
    subtitle?: string
    duration: number
    penaltyTime?: number
  }
  problems: string[]
  teams: Array<{
    id: string
    name: string
    org: string
    label?: string
    members?: string[]
    group?: string
  }>
  initialOrder: string[]
  results: Record<string, Record<string, LegacyProblemResult>>
  pending: Array<{
    team: string
    problem: string
    attempts: number
    time: number
    solved: boolean
  }>
  firstToSolve?: Record<string, { team: string; time: number }>
  finalResults?: Record<string, Record<string, LegacyProblemResult>>
  medals?: Record<string, 'gold' | 'silver' | 'bronze' | null>
}

export type AnyRollcallData = RollboardData | LegacyResolverContestData

export type RollboardStepMode = 'problem' | 'submission'
export type RollboardFocusStyle = 'invert' | 'accent'
export type RollboardTheme = 'dark' | 'light'

export interface RollboardBuildOptions {
  stepMode?: RollboardStepMode
  includeStarred?: boolean
  giveAwards?: boolean
}

export interface RollboardRankRow {
  teamId: string
  name: string
  org: string
  group: string
  starred: boolean
  hidden: boolean
  solved: number
  penaltyMin: number
  lastSolve: number
  rank: number | null
  officialIndex: number
  medal: RollboardMedal
}

export interface RollboardFrame {
  state: Record<string, Record<string, RollboardCell>>
  ranks: RollboardRankRow[]
  focusTeamId: string | null
  focusPosition: number
}

export interface RollboardRevealItem {
  id: string
  timeSec: number
  verdict: string
  penalty: boolean
}

export interface RollboardStep {
  index: number
  kind: 'select' | 'reveal' | 'ceremony' | 'empty' | 'move'
  teamId: string
  teamName: string
  focusPosition: number
  focusTeamId: string | null
  frame: RollboardFrame
  reveals: RollboardRevealItem[]
  // select
  prepare?: 'reveal' | 'ceremony'
  pendingCount?: number
  // reveal
  problemId?: string
  problemLabel?: string
  changedCell?: { teamId: string; problemId: string }
  cellBefore?: RollboardCell
  cellAfter?: RollboardCell
  solvedNow?: boolean
  firstBlood?: boolean
  rankBefore?: number | null
  rankAfter?: number | null
  rankDelta?: number
  positionBefore?: number
  positionAfter?: number
  positionDelta?: number
  solvedBefore?: number
  solvedAfter?: number
  penaltyBefore?: number
  penaltyAfter?: number
  medalBefore?: RollboardMedal
  medalAfter?: RollboardMedal
  focusTeamBefore?: string
  focusTeamAfter?: string
  rankMoved?: boolean
  // ceremony
  ceremonyType?: 'firstBlood' | 'award'
  org?: string
  group?: string
  problems?: string[]
  medal?: RollboardMedal
  rank?: number | null
  solved?: number
  penaltyMin?: number
  // move
  via?: 'scan-up' | 'rescan'
  fromPosition?: number
  toPosition?: number
  toTeamId?: string
}

export interface RollboardBuildStats {
  totalSteps: number
  revealSteps: number
  selectSteps: number
  ceremonySteps: number
  emptySteps: number
  moveSteps: number
  revealedSubmissions: number
  revealedCells: number
  acReveals: number
  rankChanges: number
  rankMoved: number
  firstBloods: number
  firstBloodPresentations: number
  awards: number
  champion: string | null
}

export interface RollboardBuildResult {
  steps: RollboardStep[]
  initialFrame: RollboardFrame
  finalRanks: RollboardRankRow[]
  fastestAc: Record<string, number>
  stats: RollboardBuildStats
}

export type RollboardCommandName =
  | 'begin'
  | 'reverse'
  | 'advance'
  | 'toggleAuto'
  | 'play'
  | 'pause'
  | 'speedUp'
  | 'speedDown'
  | 'setSpeed'
  | 'togglePure'
  | 'setPure'
  | 'setStepMode'
  | 'setGiveAwards'
  | 'setIncludeStarred'
  | 'setAnimation'
  | 'setSound'
  | 'setFocusStyle'
  | 'toggleTheme'
  | 'closeSplash'
  | 'skipPan'
  | 'jumpEnd'
  | 'jumpRevealNext'
  | 'jumpRevealPrev'
  | 'jumpCeremonyNext'
  | 'jumpTeamNext'
  | 'reloadSlot'
  | 'reloadContest'

export interface RollboardCommand {
  name: RollboardCommandName
  seq: number
  payload?: string
}
