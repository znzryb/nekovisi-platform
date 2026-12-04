import { describe, expect, it } from 'vitest'

import { evaluateTimeline, formatRelTime } from '../liveTrackerEngine'
import type { LiveTrackerDataset, LiveTrackerRule } from '@/types/liveTracker'

const freshmenRules: LiveTrackerRule[] = [
  {
    id: 'rule-fb',
    type: 'first_blood',
    name: '首 A 气球',
    enabled: true,
    item_label: '16寸金色字母气球',
    first_blood_scope: 'global',
    include_starred: true,
    notify_enabled: true,
  },
  {
    id: 'rule-ms',
    type: 'milestone',
    name: '过题棒棒糖',
    enabled: true,
    item_label: '水果味棒棒糖 ×1',
    milestone_mode: 'every_n',
    milestone_step: 3,
    stock_limit: 200,
    include_starred: true,
    notify_enabled: true,
  },
]

const sampleDataset: LiveTrackerDataset = {
  contest_name: '2026萌新测试赛',
  source_type: 'rollcall_slot',
  duration_sec: 14400,
  penalty_time: 20,
  started_at: null,
  frozen: false,
  contest_time_sec: 14400,
  synced_at: null,
  problems: [
    { id: 'pA', label: 'A', name: '标签栏', color: '#f59e0b' },
    { id: 'pB', label: 'B', name: '彩带', color: '#3b82f6' },
    { id: 'pC', label: 'C', name: '复习', color: '#10b981' },
  ],
  teams: [
    {
      id: 't1',
      name: '打星队',
      display_name: 'star1',
      org: '东华大学',
      group: '打星组',
      starred: true,
      hidden: false,
      room_id: 1,
      room_name: '141',
      seat_id: 10,
      seat_no: 1,
      seat_x: 0,
      seat_y: 0,
      location_text: '141 #001',
    },
    {
      id: 't2',
      name: '正式队',
      display_name: 'fresh1',
      org: '东华大学',
      group: '东华本校',
      starred: false,
      hidden: false,
      room_id: 1,
      room_name: '141',
      seat_id: 11,
      seat_no: 12,
      seat_x: 1,
      seat_y: 0,
      location_text: '141 #012',
    },
  ],
  submissions: [
    { id: '1', team_id: 't1', problem_id: 'pA', time_sec: 100, verdict: 'AC', solved: true, penalty: false },
    { id: '2', team_id: 't2', problem_id: 'pA', time_sec: 200, verdict: 'AC', solved: true, penalty: false },
    { id: '3', team_id: 't2', problem_id: 'pB', time_sec: 300, verdict: 'WA', solved: false, penalty: true },
    { id: '4', team_id: 't2', problem_id: 'pB', time_sec: 360, verdict: 'AC', solved: true, penalty: false },
    { id: '5', team_id: 't2', problem_id: 'pC', time_sec: 600, verdict: 'AC', solved: true, penalty: false },
  ],
  rooms: [],
}

describe('liveTrackerEngine', () => {
  it('formats relative contest seconds accurately', () => {
    expect(formatRelTime(0)).toBe('00:00:00')
    expect(formatRelTime(3661)).toBe('01:01:01')
  })

  it('evaluates timeline scrubbing, first-blood (including starred), and 3-solve lollipop milestone', () => {
    // t=150: 只有打星队 t1 过 A，产生 1 条首 A 任务
    const snap150 = evaluateTimeline(sampleDataset, freshmenRules, 150)
    expect(snap150.tasks).toHaveLength(1)
    expect(snap150.tasks[0].rule_type).toBe('first_blood')
    expect(snap150.tasks[0].team_id).toBe('t1')
    expect(snap150.rows.find((r) => r.team.id === 't1')?.rank).toBeNull() // 打星队 rank 为 *

    // t=600: 全部事件发生：A/B/C 三条首 A + t2 第 3 题棒棒糖 = 4 条任务
    const snap600 = evaluateTimeline(sampleDataset, freshmenRules, 600)
    expect(snap600.tasks).toHaveLength(4)
    expect(snap600.tasks.filter((t) => t.rule_type === 'first_blood')).toHaveLength(3)
    const ms = snap600.tasks.find((t) => t.rule_type === 'milestone')
    expect(ms?.team_id).toBe('t2')
    expect(ms?.milestone_count).toBe(3)
    expect(snap600.all_event_times).toEqual([100, 360, 600])

    // 验证 t2 罚时：pA(3min) + pB(6min + 20) + pC(10min) = 39
    const t2Row = snap600.rows.find((r) => r.team.id === 't2')
    expect(t2Row?.num_solved).toBe(3)
    expect(t2Row?.total_time).toBe(39)
    expect(t2Row?.rank).toBe(1)
  })
})
