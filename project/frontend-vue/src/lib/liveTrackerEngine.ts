/**
 * 前端实时榜单与历史时间轴纯函数引擎（与后端 LiveTrackerRuleEngine.java 语义 100% 对齐）。
 * 支持 60fps 时间轴拖拽、倍速回放、跳到下一任务触发点以及动态榜单实时重算。
 */
import type {
  LiveTrackerDataset,
  LiveTrackerRule,
  LiveTrackerTask,
  TrackerSubmissionItem,
  TrackerTeamItem,
} from '@/types/liveTracker'

export interface ComputedProblemCell {
  problem_id: string
  solved: boolean
  first_to_solve: boolean
  wrong_attempts: number
  solve_time_min: number | null
  solve_time_sec: number | null
}

export interface ComputedScoreboardRow {
  rank: number | null
  team: TrackerTeamItem
  num_solved: number
  total_time: number
  last_ac_sec: number
  next_milestone_in: number | null
  cells: Record<string, ComputedProblemCell>
}

export interface TimelineSnapshot {
  cursor_sec: number
  rows: ComputedScoreboardRow[]
  tasks: LiveTrackerTask[]
  first_blood_by_problem: Record<string, LiveTrackerTask>
  all_event_times: number[]
  total_ac_count: number
}

function compareSub(a: TrackerSubmissionItem, b: TrackerSubmissionItem): number {
  if (a.time_sec !== b.time_sec) return a.time_sec - b.time_sec
  const na = Number(a.id)
  const nb = Number(b.id)
  if (Number.isFinite(na) && Number.isFinite(nb) && a.id.trim() !== '' && b.id.trim() !== '') {
    return na - nb
  }
  return String(a.id).localeCompare(String(b.id))
}

export function formatRelTime(sec: number): string {
  const s = Math.max(0, Math.floor(sec))
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const r = s % 60
  return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`
}

/**
 * 计算某时刻 cursorSec（传 null 表示全量）下的动态榜单与期望任务清单。
 */
export function evaluateTimeline(
  dataset: LiveTrackerDataset | null,
  rules: LiveTrackerRule[],
  cursorSec: number | null,
  sessionId = 0,
): TimelineSnapshot {
  if (!dataset) {
    return {
      cursor_sec: cursorSec ?? 0,
      rows: [],
      tasks: [],
      first_blood_by_problem: {},
      all_event_times: [],
      total_ac_count: 0,
    }
  }

  const penaltyPerWrong = dataset.penalty_time > 0 ? dataset.penalty_time : 20
  const probMap = new Map(dataset.problems.map((p) => [p.id, p]))
  const teamMap = new Map(dataset.teams.map((t) => [t.id, t]))

  const sortedSubs = [...dataset.submissions]
    .filter((s) => s.time_sec >= 0 && probMap.has(s.problem_id) && teamMap.has(s.team_id) && !teamMap.get(s.team_id)!.hidden)
    .sort(compareSub)

  // 先用全量数据算出所有任务触发时间点（供时间轴刻度与「跳到下一事件」按钮使用）
  const fullTasks = computeTasksFromSubs(sortedSubs, dataset, rules, sessionId)
  const allEventTimes = [...new Set(fullTasks.map((t) => t.trigger_time_sec))].sort((a, b) => a - b)

  const filteredSubs =
    cursorSec == null ? sortedSubs : sortedSubs.filter((s) => s.time_sec <= cursorSec)

  const tasks =
    cursorSec == null
      ? fullTasks
      : fullTasks.filter((t) => t.trigger_time_sec <= cursorSec)

  // 找出里程碑步长（用于计算「差 X 题领棒棒糖」）
  const activeMilestoneRule = rules.find((r) => r.enabled && r.type === 'milestone')

  // 计算每队每题状态与全局首 A（榜单用）
  const globalFbSubByProb = new Map<string, TrackerSubmissionItem>()
  const teamCells = new Map<string, Map<string, ComputedProblemCell>>()
  let totalAc = 0

  for (const t of dataset.teams) {
    if (!t.hidden) {
      teamCells.set(t.id, new Map())
    }
  }

  for (const sub of filteredSubs) {
    const cells = teamCells.get(sub.team_id)
    if (!cells) continue
    let cell = cells.get(sub.problem_id)
    if (!cell) {
      cell = {
        problem_id: sub.problem_id,
        solved: false,
        first_to_solve: false,
        wrong_attempts: 0,
        solve_time_min: null,
        solve_time_sec: null,
      }
      cells.set(sub.problem_id, cell)
    }
    if (cell.solved) continue
    if (sub.solved) {
      cell.solved = true
      cell.solve_time_sec = sub.time_sec
      cell.solve_time_min = Math.floor(sub.time_sec / 60)
      totalAc++
      if (!globalFbSubByProb.has(sub.problem_id)) {
        globalFbSubByProb.set(sub.problem_id, sub)
        cell.first_to_solve = true
      }
    } else if (sub.penalty) {
      cell.wrong_attempts++
    }
  }

  const rows: ComputedScoreboardRow[] = []
  for (const team of dataset.teams) {
    if (team.hidden) continue
    const cellsMap = teamCells.get(team.id) ?? new Map<string, ComputedProblemCell>()
    let numSolved = 0
    let totalTime = 0
    let lastAcSec = 0
    const cellsObj: Record<string, ComputedProblemCell> = {}
    for (const [pid, c] of cellsMap.entries()) {
      cellsObj[pid] = c
      if (c.solved && c.solve_time_min != null) {
        numSolved++
        totalTime += c.solve_time_min + c.wrong_attempts * penaltyPerWrong
        if ((c.solve_time_sec ?? 0) > lastAcSec) lastAcSec = c.solve_time_sec ?? 0
      }
    }

    let nextMilestoneIn: number | null = null
    if (activeMilestoneRule && (activeMilestoneRule.include_starred || !team.starred)) {
      if (activeMilestoneRule.milestone_mode === 'explicit') {
        const nextTarget = [...(activeMilestoneRule.milestone_targets ?? [])]
          .filter((n) => n > numSolved)
          .sort((a, b) => a - b)[0]
        if (nextTarget != null) nextMilestoneIn = nextTarget - numSolved
      } else {
        const step = Math.max(1, activeMilestoneRule.milestone_step ?? 3)
        nextMilestoneIn = step - (numSolved % step)
      }
    }

    rows.push({
      rank: null,
      team,
      num_solved: numSolved,
      total_time: totalTime,
      last_ac_sec: lastAcSec,
      next_milestone_in: nextMilestoneIn,
      cells: cellsObj,
    })
  }

  rows.sort((a, b) => {
    if (b.num_solved !== a.num_solved) return b.num_solved - a.num_solved
    if (a.total_time !== b.total_time) return a.total_time - b.total_time
    if (a.last_ac_sec !== b.last_ac_sec) return a.last_ac_sec - b.last_ac_sec
    return a.team.name.localeCompare(b.team.name)
  })

  // 正式队连续排名，打星队 rank = null（显示 *）
  let officialIdx = 0
  let prevSolved = -1
  let prevPenalty = -1
  let prevRank = 0
  for (const row of rows) {
    if (row.team.starred) {
      row.rank = null
    } else {
      officialIdx++
      if (row.num_solved === prevSolved && row.total_time === prevPenalty) {
        row.rank = prevRank
      } else {
        row.rank = officialIdx
      }
      prevSolved = row.num_solved
      prevPenalty = row.total_time
      prevRank = row.rank
    }
  }

  const fbByProblem: Record<string, LiveTrackerTask> = {}
  for (const t of tasks) {
    if (t.rule_type === 'first_blood' && t.problem_id && !fbByProblem[t.problem_id]) {
      fbByProblem[t.problem_id] = t
    }
  }

  return {
    cursor_sec: cursorSec ?? dataset.duration_sec,
    rows,
    tasks,
    first_blood_by_problem: fbByProblem,
    all_event_times: allEventTimes,
    total_ac_count: totalAc,
  }
}

function computeTasksFromSubs(
  sortedSubs: TrackerSubmissionItem[],
  dataset: LiveTrackerDataset,
  rules: LiveTrackerRule[],
  sessionId: number,
): LiveTrackerTask[] {
  const probMap = new Map(dataset.problems.map((p) => [p.id, p]))
  const teamMap = new Map(dataset.teams.map((t) => [t.id, t]))

  const firstAcPerTeamProb = new Map<string, TrackerSubmissionItem>()
  const teamAcList = new Map<string, TrackerSubmissionItem[]>()
  for (const s of sortedSubs) {
    if (!s.solved) continue
    const key = `${s.team_id}\u0000${s.problem_id}`
    if (!firstAcPerTeamProb.has(key)) {
      firstAcPerTeamProb.set(key, s)
      const list = teamAcList.get(s.team_id) ?? []
      list.push(s)
      teamAcList.set(s.team_id, list)
    }
  }

  const out: LiveTrackerTask[] = []
  const nowIso = new Date().toISOString()

  for (const rule of rules) {
    if (!rule.enabled) continue
    const includeStarred = rule.include_starred !== false

    if (rule.type === 'first_blood') {
      const scope = rule.first_blood_scope ?? 'global'
      const winners = new Map<string, TrackerSubmissionItem>()
      for (const sub of firstAcPerTeamProb.values()) {
        const team = teamMap.get(sub.team_id)
        if (!team || (!includeStarred && team.starred)) continue
        const scopeKey = scope === 'group' ? (team.group?.trim() || '未分组') : 'global'
        const winKey = `${scopeKey}\u0000${sub.problem_id}`
        if (!winners.has(winKey)) winners.set(winKey, sub)
      }
      for (const [winKey, sub] of winners.entries()) {
        const [scopeKey] = winKey.split('\u0000')
        const team = teamMap.get(sub.team_id)!
        const prob = probMap.get(sub.problem_id)!
        const dedupeKey = `fb:${rule.id}:${scopeKey}:${prob.id}:${team.id}`
        const titlePrefix = scope === 'group' ? `${rule.name}（${scopeKey}）` : rule.name
        const itemLabel = rule.item_label.includes(prob.label)
          ? rule.item_label
          : `${rule.item_label} ${prob.label}`
        out.push(makeVirtualTask(sessionId, dedupeKey, rule, `${titlePrefix} · ${prob.label} 题`, itemLabel, prob, null, team, sub, nowIso))
      }
    } else if (rule.type === 'milestone') {
      const mode = rule.milestone_mode ?? 'every_n'
      const step = Math.max(1, rule.milestone_step ?? 3)
      const explicitSet = new Set(rule.milestone_targets ?? [])
      for (const [teamId, solves] of teamAcList.entries()) {
        const team = teamMap.get(teamId)
        if (!team || (!includeStarred && team.starred)) continue
        solves.forEach((sub, idx) => {
          const k = idx + 1
          const hit = mode === 'explicit' ? explicitSet.has(k) : k % step === 0
          if (!hit) return
          const prob = probMap.get(sub.problem_id)!
          const dedupeKey = `ms:${rule.id}:${team.id}:${k}`
          out.push(
            makeVirtualTask(
              sessionId,
              dedupeKey,
              rule,
              `${rule.name} · 第 ${k} 题（${prob.label}）`,
              rule.item_label,
              prob,
              k,
              team,
              sub,
              nowIso,
            ),
          )
        })
      }
    } else if (rule.type === 'problem_balloon') {
      for (const sub of firstAcPerTeamProb.values()) {
        const team = teamMap.get(sub.team_id)
        const prob = probMap.get(sub.problem_id)
        if (!team || !prob || (!includeStarred && team.starred)) continue
        const dedupeKey = `pb:${rule.id}:${team.id}:${prob.id}`
        out.push(
          makeVirtualTask(
            sessionId,
            dedupeKey,
            rule,
            `${rule.name} · ${prob.label} 题`,
            `${rule.item_label}（${prob.label}）`,
            prob,
            null,
            team,
            sub,
            nowIso,
          ),
        )
      }
    }
  }

  out.sort((a, b) => {
    if (a.trigger_time_sec !== b.trigger_time_sec) return a.trigger_time_sec - b.trigger_time_sec
    const pA = a.rule_type === 'first_blood' ? 0 : a.rule_type === 'milestone' ? 1 : 2
    const pB = b.rule_type === 'first_blood' ? 0 : b.rule_type === 'milestone' ? 1 : 2
    if (pA !== pB) return pA - pB
    return a.dedupe_key.localeCompare(b.dedupe_key)
  })

  out.forEach((t, i) => {
    t.id = i + 1
    t.seq_no = i + 1
  })
  return out
}

function makeVirtualTask(
  sessionId: number,
  dedupeKey: string,
  rule: LiveTrackerRule,
  title: string,
  itemLabel: string,
  prob: { id: string; label: string; color: string },
  milestoneCount: number | null,
  team: TrackerTeamItem,
  sub: TrackerSubmissionItem,
  nowIso: string,
): LiveTrackerTask {
  return {
    id: 0,
    session_id: sessionId,
    seq_no: 0,
    dedupe_key: dedupeKey,
    rule_id: rule.id,
    rule_type: rule.type,
    title,
    item_label: itemLabel,
    problem_id: prob.id,
    problem_label: prob.label,
    problem_color: prob.color,
    milestone_count: milestoneCount,
    team_id: team.id,
    team_name: team.name,
    team_org: team.org,
    team_group: team.group,
    team_starred: team.starred,
    room_id: team.room_id,
    room_name: team.room_name,
    seat_id: team.seat_id,
    seat_no: team.seat_no,
    seat_x: team.seat_x,
    seat_y: team.seat_y,
    location_text: team.location_text,
    submission_id: sub.id,
    trigger_time_sec: sub.time_sec,
    status: 'pending',
    claimed_by: null,
    claimed_by_qq: null,
    claimed_at: null,
    delivered_by: null,
    delivered_at: null,
    rejudge_anomaly: false,
    anomaly_reason: null,
    cancel_reason: null,
    notified: false,
    notified_at: null,
    bot_message_id: null,
    bot_group_id: null,
    created_at: nowIso,
    updated_at: nowIso,
  }
}
