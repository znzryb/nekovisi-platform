// @vitest-environment happy-dom
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const toastSuccess = vi.fn()
const toastError = vi.fn()
const toastWarning = vi.fn()

vi.mock('vue-sonner', () => ({
  toast: {
    success: (...args: unknown[]) => toastSuccess(...args),
    error: (...args: unknown[]) => toastError(...args),
    warning: (...args: unknown[]) => toastWarning(...args),
    info: vi.fn(),
  },
}))

import ScoreboardTab from '@/components/contests/scoreboard/ScoreboardTab.vue'
import ScoreboardToolbar from '@/components/contests/scoreboard/ScoreboardToolbar.vue'
import { Switch } from '@/components/ui/switch'
import type { Contest, ScoreboardData } from '@/types/contest'

const mounted: VueWrapper[] = []

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function makeContest(status: Contest['status']): Contest {
  return {
    id: 55,
    name: '2026 榜单自动更新测试赛',
    prefix: 'SB55',
    status,
    form_id: 10,
    oj_config_id: 1,
    oj_contest_id: 'dj55',
    oj_warmup_id: null,
    password_length: 10,
    start_time: '2026-12-10T09:00:00+08:00',
    duration: '5:00:00',
    freeze_duration: '1:00:00',
    penalty_time: 20,
    warmup_start_time: null,
    warmup_duration: null,
    is_public: true,
    export_fields: [],
    medal_config: { mode: 'percent', gold: 10, silver: 20, bronze: 30 },
    room_ids: [],
    group_mappings: [],
    registration_count: 10,
    assigned_count: 10,
    account_count: 10,
    created_at: '2026-12-01T00:00:00Z',
    updated_at: '2026-12-01T00:00:00Z',
  }
}

const sampleSb: ScoreboardData = {
  problems: [{ id: 'A', label: 'A', name: 'Hello' }],
  contest_time: '1:00:00',
  state: { started: '2026-12-10T09:00:00+08:00' },
  medal_config: { mode: 'percent', gold: 10, silver: 20, bronze: 30 },
  rows: [
    {
      rank: 1,
      team_id: 't1',
      team_name: 'Team One',
      organization: 'DHU',
      num_solved: 1,
      total_time: 15,
      problems: [{ problem_id: 'A', num_judged: 1, num_pending: 0, solved: true, time: 15, first_to_solve: true }],
      registration_data: {},
      medal: 'gold',
      has_submitted: true,
      submission_count: 1,
    },
  ],
}

beforeEach(() => {
  toastSuccess.mockReset()
  toastError.mockReset()
  toastWarning.mockReset()
})

afterEach(() => {
  for (const w of mounted.splice(0)) w.unmount()
  document.body.innerHTML = ''
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('比赛榜单自动更新控件与状态守卫', () => {
  it('running 态可开关后台自动更新并修改轮询间隔，调用 PUT /scoreboard/auto-refresh', async () => {
    const putBodies: Array<Record<string, unknown>> = []
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url === '/api/registrations/forms/10') return jsonResp({ id: 10, name: 'F10', fields: [], source_groups: {}, starred_groups: [] })
      if (url === '/api/contests/55/resolver/status') return jsonResp({ running: false })
      if (url === '/api/contests/55/resolver/environment') return jsonResp({ installed: false, blockers: [], usable: false })
      if (url === '/api/contests/55/scoreboard/cache') {
        return jsonResp({
          has_draft: false,
          has_last_good: false,
          current_default: 'none',
          draft: null,
          last_good: null,
          scoreboard: null,
          auto_refresh: {
            enabled: true,
            interval_sec: 30,
            auto_stopped_reason: null,
            last_attempt_at: '2026-12-10T10:00:00+08:00',
            last_attempt_ok: true,
            last_error: null,
            delegated_to_live_tracker: false,
          },
          latest_store: {
            exists: true,
            fetched_at: '2026-12-10T10:00:00+08:00',
            source: 'auto_refresh',
            has_pending: false,
          },
        })
      }
      if (url.startsWith('/api/contests/55/scoreboard/latest')) {
        return jsonResp({
          scoreboard: sampleSb,
          source: 'auto_refresh',
          fetched_at: '2026-12-10T10:00:00+08:00',
          from_cache: true,
          stale_fallback: false,
          archived: false,
          has_pending: false,
          warning: null,
          auto_refresh: {
            enabled: true,
            interval_sec: 30,
            auto_stopped_reason: null,
            last_attempt_at: '2026-12-10T10:00:00+08:00',
            last_attempt_ok: true,
            last_error: null,
            delegated_to_live_tracker: false,
          },
        })
      }
      if (url === '/api/contests/55/scoreboard/auto-refresh' && init?.method === 'PUT') {
        const body = JSON.parse(String(init.body)) as Record<string, unknown>
        putBodies.push(body)
        return jsonResp({
          ok: true,
          auto_refresh: {
            enabled: Boolean(body.enabled),
            interval_sec: Number(body.interval_sec ?? 30),
            auto_stopped_reason: null,
            last_attempt_at: null,
            last_attempt_ok: true,
            last_error: null,
            delegated_to_live_tracker: false,
          },
        })
      }
      return jsonResp({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)

    const w = mount(ScoreboardTab, {
      props: { contestId: 55, contest: makeContest('running') },
      attachTo: document.body,
      global: {
        stubs: {
          RollcallSnapshotPanel: { template: '<div data-stub="rollcall" />' },
          LiveControlPanel: { template: '<div data-stub="live-control" />' },
          MedalConfigPanel: { props: ['readonly'], template: '<div data-stub="medal" :data-readonly="readonly" />' },
          ScoreboardTable: { template: '<div data-stub="table" />' },
        },
      },
    })
    mounted.push(w)
    await flushPromises()

    expect(w.text()).toContain('后台自动更新')
    expect(w.text()).toContain('运行中')

    const sw = w.findComponent(Switch)
    expect(sw.props('disabled')).toBe(false)

    // 关闭后台自动更新
    sw.vm.$emit('update:modelValue', false)
    await flushPromises()
    expect(putBodies[0]).toEqual({ enabled: false, interval_sec: 30 })

    // 切换轮询间隔为 60s
    const intervalSelect = w.find('select[aria-label="自动更新间隔"]')
    expect(intervalSelect.exists()).toBe(true)
    expect((intervalSelect.element as HTMLSelectElement).disabled).toBe(false)
    await intervalSelect.setValue('60')
    await flushPromises()
    expect(putBodies[1]).toEqual({ enabled: false, interval_sec: 60 })
  })

  it('finished 态禁用自动更新开关并展示 auto_stopped_reason 中文文案（绝不露出原始英文键名），resolver 来源展示中文文案', () => {
    const cases: Array<{ reason: string; expectedZh: string; storeSource: string; expectedSourceZh: string }> = [
      {
        reason: 'contest_status_finished',
        expectedZh: '比赛已结束，自动更新已停止',
        storeSource: 'resolver_last_good',
        expectedSourceZh: '滚榜缓存（上次成功）',
      },
      {
        reason: 'contest_finalized',
        expectedZh: 'OJ 终榜已审定，自动更新已停止',
        storeSource: 'resolver_draft',
        expectedSourceZh: '滚榜缓存（草稿）',
      },
      {
        reason: 'contest_ended_no_pending',
        expectedZh: 'OJ 比赛已结束且无未判提交，自动更新已停止',
        storeSource: 'live_tracker',
        expectedSourceZh: '实时追踪同步',
      },
    ]

    for (const c of cases) {
      const w = mount(ScoreboardToolbar, {
        props: {
          isFetching: false,
          isExporting: false,
          hasScoreboard: true,
          mockMode: false,
          scoreboardSource: 'latest',
          hasLastGood: false,
          isRestoring: false,
          archived: false,
          autoRefreshDisabled: true,
          updatingAutoRefresh: false,
          autoRefresh: {
            enabled: false,
            interval_sec: 30,
            auto_stopped_reason: c.reason,
            last_attempt_at: null,
            last_attempt_ok: true,
            last_error: null,
            delegated_to_live_tracker: false,
          },
          latestStore: {
            exists: true,
            fetched_at: '2026-12-10T14:00:00+08:00',
            source: c.storeSource,
            has_pending: false,
          },
        },
      })
      mounted.push(w)

      // 开关与间隔下拉框必须被禁用
      const sw = w.findComponent(Switch)
      expect(sw.props('disabled')).toBe(true)
      const select = w.find('select[aria-label="自动更新间隔"]')
      expect((select.element as HTMLSelectElement).disabled).toBe(true)

      const text = w.text()
      expect(text).toContain(c.expectedZh)
      expect(text).toContain(c.expectedSourceZh)
      // 严禁露出原始英文键名
      expect(text).not.toContain('contest_status_finished')
      expect(text).not.toContain('contest_finalized')
      expect(text).not.toContain('contest_ended_no_pending')
      expect(text).not.toContain('resolver_last_good')
      expect(text).not.toContain('resolver_draft')
      w.unmount()
    }
  })

  it('ScoreboardToolbar：最新快照来源为 rollcall_sync 时渲染「滚榜同步」，绝不露出原始英文键', () => {
    const w = mount(ScoreboardToolbar, {
      props: {
        isFetching: false,
        isExporting: false,
        hasScoreboard: true,
        mockMode: false,
        scoreboardSource: 'latest',
        hasLastGood: false,
        isRestoring: false,
        archived: false,
        autoRefreshDisabled: false,
        updatingAutoRefresh: false,
        hasNewerLatestStore: true,
        autoRefresh: {
          enabled: true,
          interval_sec: 30,
          auto_stopped_reason: null,
          last_attempt_at: '2026-12-10T14:20:00+08:00',
          last_attempt_ok: true,
          last_error: null,
          delegated_to_live_tracker: false,
        },
        latestStore: {
          exists: true,
          fetched_at: '2026-12-10T14:25:00+08:00',
          source: 'rollcall_sync',
          has_pending: false,
        },
      },
    })
    mounted.push(w)

    const text = w.text()
    expect(text).toContain('最新快照：滚榜同步')
    expect(text).not.toContain('rollcall_sync')
    expect(w.html()).not.toContain('rollcall_sync')
  })

  it('archiving 态按只读处理：不渲染写操作按钮与自动更新栏，仅读取归档/最新快照', async () => {
    const calledUrls: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      calledUrls.push(url)
      if (url === '/api/registrations/forms/10') return jsonResp({ id: 10, name: 'F10', fields: [], source_groups: {}, starred_groups: [] })
      if (url.startsWith('/api/contests/55/scoreboard/latest')) {
        return jsonResp({
          scoreboard: sampleSb,
          source: 'archived',
          fetched_at: '2026-12-10T15:00:00+08:00',
          from_cache: true,
          stale_fallback: false,
          archived: true,
          has_pending: false,
          warning: null,
          auto_refresh: {
            enabled: false,
            interval_sec: 30,
            auto_stopped_reason: 'contest_archived',
            last_attempt_at: null,
            last_attempt_ok: true,
            last_error: null,
            delegated_to_live_tracker: false,
          },
        })
      }
      return jsonResp({}, 404)
    }))

    const w = mount(ScoreboardTab, {
      props: { contestId: 55, contest: makeContest('archiving') },
      attachTo: document.body,
      global: {
        stubs: {
          RollcallSnapshotPanel: { template: '<div data-stub="rollcall" />' },
          LiveControlPanel: { props: ['archived'], template: '<div data-stub="live-control" :data-archived="archived" />' },
          MedalConfigPanel: { props: ['readonly'], template: '<div data-stub="medal" :data-readonly="readonly" />' },
          ScoreboardTable: { template: '<div data-stub="table" />' },
        },
      },
    })
    mounted.push(w)
    await flushPromises()

    expect(calledUrls.some((u) => u.includes('/api/contests/55/scoreboard/latest?refresh=false'))).toBe(true)
    expect(calledUrls.some((u) => u.includes('/scoreboard/fetch'))).toBe(false)

    const text = w.text()
    expect(text).toContain('导出 Excel')
    expect(text).toContain('当前显示：已归档终榜（离线档案）')
    // 不渲染任何写操作控件
    expect(text).not.toContain('拉取榜单')
    expect(text).not.toContain('Mock 测试')
    expect(text).not.toContain('恢复上次成功数据')
    expect(text).not.toContain('后台自动更新')

    // 子面板均收到 readonly / archived = true
    expect(w.find('[data-stub="live-control"]').attributes('data-archived')).toBe('true')
    expect(w.find('[data-stub="medal"]').attributes('data-readonly')).toBe('true')
  })
})
