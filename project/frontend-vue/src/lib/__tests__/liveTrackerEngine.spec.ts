import { afterEach, describe, expect, it, vi } from 'vitest'

import {
  advanceReplayTimeline,
  clearRoomVolunteers,
  deleteRoomVolunteer,
  listRoomVolunteers,
  upsertRoomVolunteers,
} from '@/api/liveTracker'
import {
  buildRoomVolunteerGroups,
  countPendingReplayPushTasks,
  evaluateReplayAdvanceDecision,
  evaluateTimeline,
  extractKnownRooms,
  formatRelTime,
  isReplaySendModeEnabled,
  REPLAY_BULK_CONFIRM_THRESHOLD,
  shouldConfirmReplayBulkPush,
} from '../liveTrackerEngine'
import type {
  LiveTrackerDataset,
  LiveTrackerRoomVolunteer,
  LiveTrackerRule,
  LiveTrackerTask,
} from '@/types/liveTracker'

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

function makeDummyTask(index: number, ruleId = 'rule-fb', dedupeKey = `k:${index}`): LiveTrackerTask {
  return {
    id: index,
    session_id: 1,
    seq_no: index,
    dedupe_key: dedupeKey,
    rule_id: ruleId,
    rule_type: ruleId === 'rule-ms' ? 'milestone' : 'first_blood',
    title: `任务 #${index}`,
    item_label: '物资',
    problem_id: 'pA',
    problem_label: 'A',
    problem_color: '#f59e0b',
    milestone_count: null,
    team_id: `t${index}`,
    team_name: `队伍${index}`,
    team_org: '东华大学',
    team_group: '东华本校',
    team_starred: false,
    room_id: 1,
    room_name: '242',
    seat_id: 1,
    seat_no: index,
    seat_x: 0,
    seat_y: 0,
    location_text: `242 #00${index}`,
    submission_id: String(index),
    trigger_time_sec: index * 10,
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
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
  }
}

function makeVolunteer(id: number, roomKey: string, qq: string, name: string): LiveTrackerRoomVolunteer {
  return {
    id,
    session_id: 1,
    room_key: roomKey,
    volunteer_qq: qq,
    volunteer_name: name,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
  }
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

  it('isReplaySendModeEnabled defaults to true except when explicitly silent', () => {
    expect(isReplaySendModeEnabled(undefined)).toBe(true)
    expect(isReplaySendModeEnabled(null)).toBe(true)
    expect(isReplaySendModeEnabled({})).toBe(true)
    expect(isReplaySendModeEnabled({ replay_send_mode: undefined })).toBe(true)
    expect(isReplaySendModeEnabled({ replay_send_mode: 'test_group_throttled' })).toBe(true)
    expect(isReplaySendModeEnabled({ replay_send_mode: 'silent' })).toBe(false)
  })

  it('countPendingReplayPushTasks excludes persisted tasks and notify_enabled=false rules, and enforces >10 confirm boundary', () => {
    expect(REPLAY_BULK_CONFIRM_THRESHOLD).toBe(10)
    expect(shouldConfirmReplayBulkPush(0)).toBe(false)
    expect(shouldConfirmReplayBulkPush(10)).toBe(false)
    expect(shouldConfirmReplayBulkPush(11)).toBe(true)
    expect(shouldConfirmReplayBulkPush(5, 5)).toBe(false)
    expect(shouldConfirmReplayBulkPush(6, 5)).toBe(true)

    const rules: LiveTrackerRule[] = [
      { ...freshmenRules[0], id: 'rule-fb', notify_enabled: true },
      { ...freshmenRules[1], id: 'rule-ms-off', notify_enabled: false },
    ]
    const triggered: LiveTrackerTask[] = [
      // 11 条开启推送的任务，其中 1 条已落库 -> 净新增 10 条（边界：不弹窗）
      ...Array.from({ length: 11 }, (_, i) => makeDummyTask(i + 1, 'rule-fb', `fb:${i + 1}`)),
      // 3 条 notify_enabled=false 的任务 -> 不计入待推送数量
      makeDummyTask(21, 'rule-ms-off', 'ms:1'),
      makeDummyTask(22, 'rule-ms-off', 'ms:2'),
      makeDummyTask(23, 'rule-ms-off', 'ms:3'),
    ]
    const persisted = new Set<string>(['fb:1'])

    const pendingAt10 = countPendingReplayPushTasks(triggered, rules, persisted)
    expect(pendingAt10).toBe(10)
    expect(shouldConfirmReplayBulkPush(pendingAt10)).toBe(false)

    // 再新增 1 条未落库的开启推送任务 -> 净新增 11 条（严格 > 10，触发弹窗确认）
    const pendingAt11 = countPendingReplayPushTasks(
      [...triggered, makeDummyTask(12, 'rule-fb', 'fb:12')],
      rules,
      persisted,
    )
    expect(pendingAt11).toBe(11)
    expect(shouldConfirmReplayBulkPush(pendingAt11)).toBe(true)

    // 空输入返回 0
    expect(countPendingReplayPushTasks([], rules, persisted)).toBe(0)
  })

  it('evaluateReplayAdvanceDecision prevents confirm bypass across cancel/backtrack/partial-persisted/skip states', () => {
    const rules: LiveTrackerRule[] = [
      { ...freshmenRules[0], id: 'rule-fb', notify_enabled: true },
      { ...freshmenRules[1], id: 'rule-ms-off', notify_enabled: false },
    ]
    const all51Tasks = Array.from({ length: 51 }, (_, i) => makeDummyTask(i + 1, 'rule-fb', `fb:${i + 1}`))
    const emptyPersisted = new Set<string>()

    // 1. 从 0 拖到 50 条后取消确认（persisted 仍空），再前进 1 条到 51 条 -> 必须仍触发 confirm(51)，杜绝绕过！
    expect(evaluateReplayAdvanceDecision(all51Tasks.slice(0, 50), rules, emptyPersisted)).toEqual({
      action: 'confirm',
      pendingPushCount: 50,
    })
    expect(evaluateReplayAdvanceDecision(all51Tasks.slice(0, 51), rules, emptyPersisted)).toEqual({
      action: 'confirm',
      pendingPushCount: 51,
    })

    // 2. 从 50 条倒拖到 45 条后再前进 1 条到 46 条（persisted 仍空）-> 必须返回 confirm(46)
    expect(evaluateReplayAdvanceDecision(all51Tasks.slice(0, 45), rules, emptyPersisted)).toEqual({
      action: 'confirm',
      pendingPushCount: 45,
    })
    expect(evaluateReplayAdvanceDecision(all51Tasks.slice(0, 46), rules, emptyPersisted)).toEqual({
      action: 'confirm',
      pendingPushCount: 46,
    })

    // 3. 其中 42 条已落库、仅剩 9 条未落库 -> 返回 advance(9)
    const persisted42 = new Set<string>(all51Tasks.slice(0, 42).map((t) => t.dedupe_key))
    expect(evaluateReplayAdvanceDecision(all51Tasks, rules, persisted42)).toEqual({
      action: 'advance',
      pendingPushCount: 9,
    })

    // 4. 全部已落库 或 全部为 notify_enabled=false -> 返回 skip(0)
    const persistedAll = new Set<string>(all51Tasks.map((t) => t.dedupe_key))
    expect(evaluateReplayAdvanceDecision(all51Tasks, rules, persistedAll)).toEqual({
      action: 'skip',
      pendingPushCount: 0,
    })
    const mutedTasks = Array.from({ length: 15 }, (_, i) => makeDummyTask(i + 1, 'rule-ms-off', `ms:${i + 1}`))
    expect(evaluateReplayAdvanceDecision(mutedTasks, rules, emptyPersisted)).toEqual({
      action: 'skip',
      pendingPushCount: 0,
    })
  })

  it('extractKnownRooms deduplicates and naturally sorts rooms from dataset.rooms and dataset.teams', () => {
    expect(extractKnownRooms(null)).toEqual([])

    const ds: LiveTrackerDataset = {
      ...sampleDataset,
      rooms: [
        { room_id: 2, room_name: ' 1号学院楼 242 ', seats: [], assignments: [] },
        { room_id: 1, room_name: '1号学院楼 141', seats: [], assignments: [] },
        { room_id: 3, room_name: '   ', seats: [], assignments: [] },
      ],
      teams: [
        { ...sampleDataset.teams[0], room_name: '1号学院楼 141' },
        { ...sampleDataset.teams[1], room_name: '1号学院楼 358' },
        { ...sampleDataset.teams[1], id: 't3', room_name: '1号学院楼 24' },
        { ...sampleDataset.teams[1], id: 't4', room_name: null },
      ],
    }

    expect(extractKnownRooms(ds)).toEqual([
      '1号学院楼 24',
      '1号学院楼 141',
      '1号学院楼 242',
      '1号学院楼 358',
    ])
  })

  it('buildRoomVolunteerGroups preserves unattended known rooms and unknown bound rooms in natural order', () => {
    const knownRooms = ['1号学院楼 242', '1号学院楼 141', '1号学院楼 358', '  ']
    const volunteers: LiveTrackerRoomVolunteer[] = [
      makeVolunteer(1, '1号学院楼 242', '100001', '小王'),
      makeVolunteer(2, '1号学院楼 242', '100002', '小李'),
      makeVolunteer(3, '临时机房 999', '100003', '小张'),
    ]

    const groups = buildRoomVolunteerGroups(knownRooms, volunteers)
    expect(groups.map((g) => g.room_key)).toEqual([
      '1号学院楼 141',
      '1号学院楼 242',
      '1号学院楼 358',
      '临时机房 999',
    ])

    const g141 = groups.find((g) => g.room_key === '1号学院楼 141')!
    expect(g141.known).toBe(true)
    expect(g141.volunteers).toEqual([])

    const g242 = groups.find((g) => g.room_key === '1号学院楼 242')!
    expect(g242.known).toBe(true)
    expect(g242.volunteers.map((v) => v.volunteer_qq)).toEqual(['100001', '100002'])

    const gUnknown = groups.find((g) => g.room_key === '临时机房 999')!
    expect(gUnknown.known).toBe(false)
    expect(gUnknown.volunteers).toHaveLength(1)
    expect(gUnknown.volunteers[0].volunteer_name).toBe('小张')
  })
})

describe('liveTracker API contract', () => {
  const originalFetch = globalThis.fetch

  afterEach(() => {
    globalThis.fetch = originalFetch
  })

  it('advanceReplayTimeline posts clamped integer cursor_sec to /replay-advance', async () => {
    const fetchMock = vi.fn().mockImplementation(async () =>
      new Response(JSON.stringify({ ok: true, created: 2, cancelled: 0, data_revision: 5 }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    )
    globalThis.fetch = fetchMock as typeof fetch

    const res1 = await advanceReplayTimeline(42, 185.9)
    expect(res1.ok).toBe(true)
    expect(res1.created).toBe(2)
    expect(fetchMock).toHaveBeenCalledTimes(1)
    const [url1, init1] = fetchMock.mock.calls[0]
    expect(url1).toBe('/api/live-tracker/sessions/42/replay-advance')
    expect(init1?.method).toBe('POST')
    expect(JSON.parse(String(init1?.body))).toEqual({ cursor_sec: 185 })

    await advanceReplayTimeline(42, -30)
    const [, init2] = fetchMock.mock.calls[1]
    expect(JSON.parse(String(init2?.body))).toEqual({ cursor_sec: 0 })
  })

  it('room volunteers CRUD API calls exact endpoints and HTTP methods', async () => {
    const fetchMock = vi.fn().mockImplementation(async (_url: string, init?: RequestInit) => {
      const method = init?.method ?? 'GET'
      const body =
        method === 'GET'
          ? [makeVolunteer(1, '242', '100001', '小王')]
          : { ok: true, bound_rooms: ['242'], items: [], room_volunteers: [], deleted_id: 1, data_revision: 2 }
      return new Response(JSON.stringify(body), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      })
    })
    globalThis.fetch = fetchMock as typeof fetch

    const list = await listRoomVolunteers(7)
    expect(list).toHaveLength(1)
    expect(fetchMock.mock.calls[0][0]).toBe('/api/live-tracker/sessions/7/room-volunteers')

    await upsertRoomVolunteers(7, {
      room_key: '242',
      volunteer_qq: '100001',
      volunteer_name: '小王',
      replace_existing: false,
    })
    expect(fetchMock.mock.calls[1][0]).toBe('/api/live-tracker/sessions/7/room-volunteers')
    expect(fetchMock.mock.calls[1][1]?.method).toBe('POST')
    expect(JSON.parse(String(fetchMock.mock.calls[1][1]?.body))).toEqual({
      room_key: '242',
      volunteer_qq: '100001',
      volunteer_name: '小王',
      replace_existing: false,
    })

    await deleteRoomVolunteer(7, 99)
    expect(fetchMock.mock.calls[2][0]).toBe('/api/live-tracker/sessions/7/room-volunteers/99')
    expect(fetchMock.mock.calls[2][1]?.method).toBe('DELETE')

    await clearRoomVolunteers(7)
    expect(fetchMock.mock.calls[3][0]).toBe('/api/live-tracker/sessions/7/room-volunteers')
    expect(fetchMock.mock.calls[3][1]?.method).toBe('DELETE')
  })
})
