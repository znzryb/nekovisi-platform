/**
 * RollBoard 滚榜引擎（纯函数，无任何 DOM 依赖）。
 *
 * 完整移植自 RollBoard Studio `lib/engine.js`，并无损对接平台 MedalPolicy（全局/分组/0=无奖）：
 *  1. 以「封榜瞬间」的榜单作为起点，保留封榜前已公开的一血；
 *  2. 焦点初始停驻在最后一名，且始终停驻在「名次槽位」上；
 *  3. 原子步骤序列：
 *     - select    先高亮目标待揭晓格子 / 即将展示的荣誉（榜单不变）
 *     - reveal    揭晓该格子（按 stepMode='problem'|'submission'），名次上升时队伍上移，
 *                 焦点留在原槽位由被挤下来的队伍补位，绝不跟随上升队伍
 *     - ceremony  当焦点队伍已无待揭晓提交时，依次播报一血（含封榜前与封榜后）与获奖荣誉
 *     - empty     无待揭晓也无展示项的行不跳过，单独占一步
 *     - move      empty 之后焦点上移一行，单独占一步
 *  4. 结构共享（Structural Sharing）预计算全部帧，任意跳转/回退均为 O(1)。
 */
import type {
  RollboardBuildOptions,
  RollboardBuildResult,
  RollboardCell,
  RollboardData,
  RollboardFrame,
  RollboardMedal,
  RollboardProblem,
  RollboardRankRow,
  RollboardStep,
  RollboardSubmission,
} from '@/types/rollcall'
import { num, str } from './rollboardSchema'

export type BoardState = Record<string, Record<string, RollboardCell>>

export function blankCell(): RollboardCell {
  return {
    attempts: 0,
    nonPenalty: 0,
    lastFailVerdict: '',
    pending: 0,
    solved: false,
    solveSec: null,
    firstBlood: false,
  }
}

export function copyCell(c: RollboardCell): RollboardCell {
  return {
    attempts: c.attempts,
    nonPenalty: c.nonPenalty || 0,
    lastFailVerdict: c.lastFailVerdict || '',
    pending: c.pending,
    solved: c.solved,
    solveSec: c.solveSec,
    firstBlood: !!c.firstBlood,
  }
}

export function naturalCompare(a: string, b: string): number {
  return String(a).localeCompare(String(b), 'en', { numeric: true, sensitivity: 'base' })
}

export function groupKey(teamId: string, problemId: string): string {
  return `${teamId}\u0000${problemId}`
}

/** 按 (提交时间, 提交号) 排序后的待揭示提交，按 队伍+题目 分组 */
export function groupSubmissions(data: RollboardData): Map<string, RollboardSubmission[]> {
  const byCell = new Map<string, RollboardSubmission[]>()
  const sorted = (data.submissions || []).slice().sort((a, b) =>
    (a.timeSec - b.timeSec) || naturalCompare(a.id, b.id),
  )
  for (const s of sorted) {
    const k = groupKey(s.teamId, s.problemId)
    let list = byCell.get(k)
    if (!list) {
      list = []
      byCell.set(k, list)
    }
    list.push(s)
  }
  return byCell
}

/** 预计算每题的最快 AC 时间（含封榜前已公开的 AC 与封榜后待揭晓的 AC） */
export function fastestAC(data: RollboardData): Record<string, number> {
  const map: Record<string, number> = {}
  for (const p of data.problems) map[p.id] = Infinity
  for (const t of data.teams) {
    const row = (data.frozen || {})[t.id] || {}
    for (const p of data.problems) {
      const c = row[p.id]
      if (c && c.solved && c.solveSec != null) {
        map[p.id] = Math.min(map[p.id], num(c.solveSec, 0))
      }
    }
  }
  for (const s of data.submissions || []) {
    if (s.verdict === 'AC' && map[s.problemId] !== undefined) {
      map[s.problemId] = Math.min(map[s.problemId], num(s.timeSec, 0))
    }
  }
  return map
}

/** 封榜瞬间的完整状态；pending 由待揭示提交数推导，封榜前已产生的一血直接标上 firstBlood */
export function initialState(
  data: RollboardData,
  groups?: Map<string, RollboardSubmission[]>,
  fbMap?: Record<string, number>,
): BoardState {
  const fb = fbMap || fastestAC(data)
  const state: BoardState = {}
  for (const t of data.teams) {
    const row: Record<string, RollboardCell> = {}
    const fRow = (data.frozen || {})[t.id] || {}
    for (const p of data.problems) {
      const f = fRow[p.id]
      const solved = !!f?.solved
      const solveSec = solved ? num(f?.solveSec, 0) : null
      const preFirstBlood = solved && solveSec != null && solveSec <= fb[p.id]
      row[p.id] = {
        attempts: num(f?.attempts, 0),
        nonPenalty: num(f?.nonPenalty, 0),
        lastFailVerdict: str(f?.lastFailVerdict, ''),
        pending: 0,
        solved,
        solveSec,
        firstBlood: !!f?.firstBlood || preFirstBlood,
      }
    }
    state[t.id] = row
  }
  const g = groups || groupSubmissions(data)
  for (const [k, subs] of g) {
    const [teamId, problemId] = k.split('\u0000')
    const cell = state[teamId]?.[problemId]
    if (!cell) continue
    cell.pending = subs.length
    if (cell.solved && cell.solveSec != null) {
      for (const s of subs) {
        const timeSec = num(s.timeSec, null)
        if (timeSec !== null && timeSec < cell.solveSec && s.verdict !== 'AC'
            && s.verdict !== 'PENDING' && s.penalty !== false) {
          cell.attempts += 1
        }
      }
    }
  }
  return state
}

export function hasPending(state: BoardState, teamId: string, problems: RollboardProblem[]): boolean {
  const row = state[teamId]
  if (!row) return false
  for (const p of problems) {
    const c = row[p.id]
    if (c && c.pending > 0) return true
  }
  return false
}

function firstPendingProblem(
  state: BoardState,
  teamId: string,
  problems: RollboardProblem[],
): RollboardProblem | null {
  const row = state[teamId]
  if (!row) return null
  for (const p of problems) {
    const c = row[p.id]
    if (c && c.pending > 0) return p
  }
  return null
}

const MEDAL_KEYS = ['gold', 'silver', 'bronze'] as const
const MEDAL_FALLBACK: Record<(typeof MEDAL_KEYS)[number], number> = {
  gold: 10,
  silver: 20,
  bronze: 30,
}

/**
 * 1:1 对齐后端 MedalPolicy.calculate，按当前实时榜单与 meta.medalConfig 计算每行奖牌。
 * 让所有处于奖牌区的队伍全程一律显示对应颜色，不再因仍有 pending 提交而出现左条断层，
 * 且基于当前已揭晓成绩计算，不提前剧透未揭晓的翻盘结果。
 */
function applyMedalPolicy(rows: RollboardRankRow[], policy: Record<string, unknown>) {
  const percent = policy.mode !== 'count'
  const rawGroups = policy.groups
  const groups: Record<string, Record<string, unknown>> =
    rawGroups && typeof rawGroups === 'object' && !Array.isArray(rawGroups)
      ? (rawGroups as Record<string, Record<string, unknown>>)
      : {}
  const hasGroups = Object.keys(groups).length > 0

  const buckets = new Map<string, number[]>()
  for (let i = 0; i < rows.length; i++) {
    const r = rows[i]
    r.medal = ''
    if (r.rank == null || r.rank <= 0 || r.solved <= 0) continue
    const grp = r.group || ''
    if (hasGroups && !Object.prototype.hasOwnProperty.call(groups, grp)) continue
    const key = hasGroups ? grp : ''
    let list = buckets.get(key)
    if (!list) {
      list = []
      buckets.set(key, list)
    }
    list.push(i)
  }

  for (const [key, indices] of buckets) {
    indices.sort((a, b) => (rows[a].rank ?? 0) - (rows[b].rank ?? 0))
    const rawLocal = hasGroups ? groups[key] : undefined
    const local: Record<string, unknown> =
      rawLocal && typeof rawLocal === 'object' && !Array.isArray(rawLocal) ? rawLocal : {}
    let position = 0
    for (const medal of MEDAL_KEYS) {
      const fb = MEDAL_FALLBACK[medal]
      const quota = Math.trunc(num(local[medal], num(policy[medal], fb)))
      let count = percent ? Math.ceil((indices.length * quota) / 100) : quota
      const maxCap = Math.trunc(num(local[`${medal}_max`], 0))
      if (maxCap > 0) count = Math.min(count, maxCap)
      for (let n = 0; n < Math.max(0, count) && position < indices.length; n++) {
        rows[indices[position++]].medal = medal
      }
    }
  }
}

/** 计算当前榜单排名与奖牌。存在 meta.medalConfig 时按实时排名与 MedalPolicy 一律计算显示；否则回退 medalsByTeam / meta.medals。 */
export function rankTeams(
  data: RollboardData,
  state: BoardState,
  options?: RollboardBuildOptions,
): RollboardRankRow[] {
  const opts = options || {}
  const includeStarred = opts.includeStarred !== false
  const penaltyPerWrong = num(data.meta?.penaltyMin, 20)
  const rawMedalConfig = data.meta?.medalConfig
  const medalConfig = rawMedalConfig && typeof rawMedalConfig === 'object' && !Array.isArray(rawMedalConfig)
    && Object.keys(rawMedalConfig).length > 0
    ? rawMedalConfig
    : null
  const medalsByTeam = data.meta?.medalsByTeam

  const rows: RollboardRankRow[] = data.teams.map((t) => {
    let solved = 0
    let penaltyMin = 0
    let lastSolve = 0
    const row = state[t.id] || {}
    for (const p of data.problems) {
      const c = row[p.id]
      if (!c || !c.solved) continue
      solved += 1
      penaltyMin += Math.floor(num(c.solveSec, 0) / 60) + penaltyPerWrong * c.attempts
      lastSolve = Math.max(lastSolve, num(c.solveSec, 0))
    }
    return {
      teamId: t.id,
      name: t.name,
      org: t.org,
      group: t.group || '',
      starred: !!t.starred,
      hidden: !!t.hidden,
      solved,
      penaltyMin,
      lastSolve,
      rank: 0,
      officialIndex: 0,
      medal: '',
    }
  })

  rows.sort((a, b) =>
    (b.solved - a.solved)
    || (a.penaltyMin - b.penaltyMin)
    || (a.lastSolve - b.lastSolve)
    || (Number(a.starred) - Number(b.starred))
    || naturalCompare(a.teamId, b.teamId),
  )

  const m = data.meta?.medals || { gold: 0, silver: 0, bronze: 0 }
  const gold = num(m.gold, 0)
  const silver = num(m.silver, 0)
  const bronze = num(m.bronze, 0)
  let official = 0

  for (let i = 0; i < rows.length; i++) {
    const r = rows[i]
    if (r.starred && !includeStarred) {
      r.rank = null
      r.medal = ''
      continue
    }
    official += 1
    r.officialIndex = official
    r.rank = official
    if (!medalConfig) {
      if (medalsByTeam) {
        // 仅有 medalsByTeam 而无 medalConfig 时（兼容旧数据）：未揭晓完毕时不提前剧透最终奖牌
        if (r.solved > 0 && !hasPending(state, r.teamId, data.problems)) {
          const assigned = medalsByTeam[r.teamId]
          r.medal = (assigned === 'gold' || assigned === 'silver' || assigned === 'bronze') ? assigned : ''
        } else {
          r.medal = ''
        }
      } else {
        r.medal = official <= gold ? 'gold'
          : official <= gold + silver ? 'silver'
            : official <= gold + silver + bronze ? 'bronze' : ''
      }
    }
  }
  if (medalConfig) {
    applyMedalPolicy(rows, medalConfig)
  }
  return rows
}

/** 把待揭示提交应用到单个格子（原地修改传入 cell） */
export function applyToCell(cell: RollboardCell, subs: RollboardSubmission[]) {
  const before = copyCell(cell)
  let ac: RollboardSubmission | null = null
  for (const s of subs) {
    cell.pending = Math.max(0, cell.pending - 1)
    if (cell.solved) continue
    if (s.verdict === 'AC') {
      cell.solved = true
      cell.solveSec = num(s.timeSec, 0)
      if (!ac) ac = s
    } else if (s.verdict !== 'PENDING') {
      if (s.penalty !== false) {
        cell.attempts += 1
      } else {
        cell.nonPenalty = (cell.nonPenalty || 0) + 1
        if (s.verdict) cell.lastFailVerdict = s.verdict
      }
    }
  }
  return { before, after: copyCell(cell), ac }
}

export function applyReveals(
  state: BoardState,
  teamId: string,
  problemId: string,
  subs: RollboardSubmission[],
) {
  const cell = state[teamId]?.[problemId]
  if (!cell) return { before: blankCell(), after: blankCell(), ac: null }
  return applyToCell(cell, subs)
}

function shareState(
  prev: BoardState,
  teamId: string,
  problemId: string,
  cell: RollboardCell,
): BoardState {
  return {
    ...prev,
    [teamId]: {
      ...prev[teamId],
      [problemId]: copyCell(cell),
    },
  }
}

/** 一次性预计算全部原子步骤与每一步之后的结构共享帧 */
export function buildSteps(
  data: RollboardData,
  options?: RollboardBuildOptions,
): RollboardBuildResult {
  const opts = options || {}
  const groups = groupSubmissions(data)
  const fb = fastestAC(data)
  let state = initialState(data, groups, fb)
  const steps: RollboardStep[] = []
  const problems = data.problems
  const stepMode = opts.stepMode === 'submission' ? 'submission' : 'problem'
  const giveAwards = opts.giveAwards !== false

  const cursorMap = new Map<string, number>()
  const bloodToShow = new Map<string, string[]>()
  const bloodShown = new Set<string>()
  const awarded = new Set<string>()
  const teamById = new Map(data.teams.map((t) => [t.id, t]))
  const teamNameOf = (id: string) => teamById.get(id)?.name || id

  const addBlood = (tid: string, label: string) => {
    let list = bloodToShow.get(tid)
    if (!list) {
      list = []
      bloodToShow.set(tid, list)
    }
    if (!list.includes(label)) list.push(label)
  }

  for (const t of data.teams) {
    for (const p of problems) {
      if (state[t.id]?.[p.id]?.firstBlood) {
        addBlood(t.id, p.label)
      }
    }
  }

  let ranks = rankTeams(data, state, opts)
  let focus = ranks.length - 1
  let focusTeamId = ranks[focus]?.teamId ?? null
  let frame: RollboardFrame = { state, ranks, focusTeamId, focusPosition: focus + 1 }
  const initialFrame = frame

  const mkFrame = (
    st: BoardState,
    rk: RollboardRankRow[],
    ft: string | null,
    fp: number,
  ): RollboardFrame => ({ state: st, ranks: rk, focusTeamId: ft, focusPosition: fp })

  const push = (
    partial: Omit<RollboardStep, 'index' | 'focusPosition' | 'focusTeamId' | 'frame'>,
    nextFrame: RollboardFrame,
  ) => {
    const step: RollboardStep = {
      ...partial,
      index: steps.length,
      focusPosition: nextFrame.focusPosition,
      focusTeamId: nextFrame.focusTeamId,
      frame: nextFrame,
    }
    steps.push(step)
    frame = nextFrame
  }

  let guard = 0
  const maxGuard = (data.submissions || []).length * 3 + data.teams.length * (problems.length + 12) + 400

  while (guard++ < maxGuard) {
    if (focus < 0) {
      if (ranks.some((r) => hasPending(state, r.teamId, problems))) {
        focus = ranks.length - 1
        focusTeamId = ranks[focus].teamId
        push(
          {
            kind: 'move',
            via: 'rescan',
            fromPosition: 0,
            toPosition: focus + 1,
            toTeamId: focusTeamId,
            teamId: focusTeamId,
            teamName: teamNameOf(focusTeamId),
            reveals: [],
          },
          mkFrame(state, ranks, focusTeamId, focus + 1),
        )
        continue
      }
      break
    }
    if (focus >= ranks.length) {
      focus = ranks.length - 1
      continue
    }

    const row = ranks[focus]
    const teamId = row.teamId
    const focusPosition = focus + 1

    /* ① 有待揭晓提交：先高亮，下一步才揭晓 */
    if (hasPending(state, teamId, problems)) {
      const problem = firstPendingProblem(state, teamId, problems)
      if (!problem) {
        for (const p of problems) if (state[teamId]?.[p.id]) state[teamId][p.id].pending = 0
        continue
      }
      const key = groupKey(teamId, problem.id)
      const all = groups.get(key) || []
      const at = cursorMap.get(key) || 0
      const subs = stepMode === 'submission' ? all.slice(at, at + 1) : all.slice(at)
      if (!subs.length) {
        state[teamId][problem.id].pending = 0
        continue
      }
      cursorMap.set(key, at + subs.length)

      push(
        {
          kind: 'select',
          prepare: 'reveal',
          teamId,
          problemId: problem.id,
          teamName: teamNameOf(teamId),
          problemLabel: problem.label,
          pendingCount: subs.length,
          reveals: [],
        },
        frame,
      )

      const newCell = copyCell(state[teamId][problem.id])
      const { before, after, ac } = applyToCell(newCell, subs)
      const isFirstBlood = !!(ac && !before.solved && num(ac.timeSec, 0) <= fb[problem.id])
      if (isFirstBlood) {
        newCell.firstBlood = true
        addBlood(teamId, problem.label)
      }
      state = shareState(state, teamId, problem.id, newCell)
      const afterRanks = rankTeams(data, state, opts)
      const afterRow = afterRanks.find((r) => r.teamId === teamId)
      const newIndex = afterRanks.findIndex((r) => r.teamId === teamId)
      const rankMoved = newIndex >= 0 && newIndex < focus
      const focusTeamAfter = rankMoved && afterRanks[focus]
        ? afterRanks[focus].teamId : teamId
      ranks = afterRanks
      focusTeamId = focusTeamAfter

      const rankBefore = row.rank
      const rankAfter = afterRow ? afterRow.rank : null
      push(
        {
          kind: 'reveal',
          teamId,
          problemId: problem.id,
          teamName: teamNameOf(teamId),
          problemLabel: problem.label,
          reveals: subs.map((s) => ({
            id: s.id, timeSec: s.timeSec, verdict: s.verdict, penalty: s.penalty,
          })),
          changedCell: { teamId, problemId: problem.id },
          cellBefore: before,
          cellAfter: copyCell(newCell),
          solvedNow: !before.solved && after.solved,
          firstBlood: isFirstBlood,
          rankBefore,
          rankAfter,
          rankDelta: (rankBefore != null && rankAfter != null) ? rankBefore - rankAfter : 0,
          positionBefore: focusPosition,
          positionAfter: newIndex >= 0 ? newIndex + 1 : focusPosition,
          positionDelta: rankMoved ? focus - newIndex : 0,
          solvedBefore: row.solved,
          solvedAfter: afterRow ? afterRow.solved : 0,
          penaltyBefore: row.penaltyMin,
          penaltyAfter: afterRow ? afterRow.penaltyMin : 0,
          medalBefore: row.medal,
          medalAfter: (afterRow ? afterRow.medal : '') as RollboardMedal,
          focusTeamBefore: teamId,
          focusTeamAfter,
          rankMoved,
        },
        mkFrame(state, ranks, focusTeamId, focusPosition),
      )
      continue
    }

    /* ② 已揭晓完毕：先高亮准备，再展示一血 / 获奖（受 giveAwards 控制） */
    const ceremony = giveAwards
      ? ((bloodToShow.has(teamId) && !bloodShown.has(teamId))
          ? ({ type: 'firstBlood' } as const)
          : ((!awarded.has(teamId) && row.medal && !row.starred) ? ({ type: 'award' } as const) : null))
      : null

    if (ceremony) {
      push(
        {
          kind: 'select',
          prepare: 'ceremony',
          ceremonyType: ceremony.type,
          teamId,
          teamName: teamNameOf(teamId),
          reveals: [],
        },
        frame,
      )
      if (ceremony.type === 'firstBlood') {
        bloodShown.add(teamId)
        push(
          {
            kind: 'ceremony',
            ceremonyType: 'firstBlood',
            teamId,
            teamName: teamNameOf(teamId),
            org: row.org,
            group: row.group,
            problems: (bloodToShow.get(teamId) || []).slice(),
            rank: row.rank,
            reveals: [],
          },
          frame,
        )
      } else {
        awarded.add(teamId)
        push(
          {
            kind: 'ceremony',
            ceremonyType: 'award',
            teamId,
            teamName: teamNameOf(teamId),
            org: row.org,
            group: row.group,
            medal: row.medal,
            rank: row.rank,
            solved: row.solved,
            penaltyMin: row.penaltyMin,
            reveals: [],
          },
          frame,
        )
      }
      continue
    }

    /* ③ 无待揭晓、无展示项：不跳过，单独占一步 */
    push(
      {
        kind: 'empty',
        teamId,
        teamName: teamNameOf(teamId),
        rank: row.rank,
        reveals: [],
      },
      frame,
    )

    /* ④ 下一步把焦点移到上面一行 */
    const next = focus - 1
    if (next >= 0) {
      focus = next
      focusTeamId = ranks[focus].teamId
      push(
        {
          kind: 'move',
          via: 'scan-up',
          fromPosition: focusPosition,
          toPosition: focus + 1,
          toTeamId: focusTeamId,
          teamId: focusTeamId,
          teamName: teamNameOf(focusTeamId),
          reveals: [],
        },
        mkFrame(state, ranks, focusTeamId, focus + 1),
      )
    } else {
      focus = -1
    }
  }

  const reveals = steps.filter((s) => s.kind === 'reveal')
  const stats = {
    totalSteps: steps.length,
    revealSteps: reveals.length,
    selectSteps: steps.filter((s) => s.kind === 'select').length,
    ceremonySteps: steps.filter((s) => s.kind === 'ceremony').length,
    emptySteps: steps.filter((s) => s.kind === 'empty').length,
    moveSteps: steps.filter((s) => s.kind === 'move').length,
    revealedSubmissions: (data.submissions || []).length,
    revealedCells: reveals.length,
    acReveals: reveals.filter((s) => s.solvedNow).length,
    rankChanges: reveals.filter((s) => (s.rankDelta || 0) > 0).length,
    rankMoved: reveals.filter((s) => s.rankMoved).length,
    firstBloods: reveals.filter((s) => s.firstBlood).length,
    firstBloodPresentations: steps.filter((s) => s.ceremonyType === 'firstBlood' && s.kind === 'ceremony').length,
    awards: steps.filter((s) => s.ceremonyType === 'award' && s.kind === 'ceremony').length,
    champion: ranks.length ? ranks[0].teamId : null,
  }
  return { steps, initialFrame, finalRanks: ranks, fastestAc: fb, stats }
}

/** O(1) 取第 index 步的预计算帧（index = -1 为封榜初始帧） */
export function snapshotAt(built: RollboardBuildResult, index: number) {
  const n = Math.min(Math.max(index, -1), built.steps.length - 1)
  if (n >= 0 && built.steps[n]) {
    const s = built.steps[n]
    return {
      step: s,
      stepIndex: n,
      state: s.frame.state,
      ranks: s.frame.ranks,
      focusTeamId: s.frame.focusTeamId,
      focusPosition: s.frame.focusPosition,
      fb: built.fastestAc,
    }
  }
  const f = built.initialFrame
  return {
    step: null as RollboardStep | null,
    stepIndex: -1,
    state: f.state,
    ranks: f.ranks,
    focusTeamId: f.focusTeamId,
    focusPosition: f.focusPosition,
    fb: built.fastestAc,
  }
}

export function formatClock(sec: number): string {
  const s = Math.max(0, Math.floor(num(sec, 0)))
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const ss = s % 60
  return (h > 0 ? `${h}:` : '') + String(m).padStart(2, '0') + ':' + String(ss).padStart(2, '0')
}
