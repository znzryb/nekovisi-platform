// @vitest-environment happy-dom
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'

const mocks = vi.hoisted(() => ({
  toastSuccess: vi.fn(),
  toastError: vi.fn(),
  toastWarning: vi.fn(),
  toastInfo: vi.fn(),
  sendRollcallCommand: vi.fn(),
  attachRollcallListener: vi.fn(),
  detachRollcallListener: vi.fn(),
  reportRollcallState: vi.fn(),
  stageApplySettingsSpy: vi.fn(),
  lastStageOnState: null as ((s: Record<string, unknown>) => void) | null,
  lastStageInitialIncludeStarred: undefined as boolean | undefined,
  playbackRef: null as { value: Record<string, unknown> | null } | null,
}))

vi.mock('vue-sonner', () => ({
  toast: {
    success: (...args: unknown[]) => mocks.toastSuccess(...args),
    error: (...args: unknown[]) => mocks.toastError(...args),
    warning: (...args: unknown[]) => mocks.toastWarning(...args),
    info: (...args: unknown[]) => mocks.toastInfo(...args),
  },
}))

vi.mock('@/composables/useRollcallChannel', async () => {
  const { ref } = await vi.importActual<typeof import('vue')>('vue')
  const playback = ref<Record<string, unknown> | null>(null)
  mocks.playbackRef = playback
  return {
    rollcallChannelAvailable: true,
    playback,
    isPlaybackLive: () => {
      const p = playback.value as { lastSeen?: number } | null
      return p !== null && Date.now() - (p.lastSeen ?? 0) < 3000
    },
    sendRollcallCommand: (...args: unknown[]) => mocks.sendRollcallCommand(...args),
    attachRollcallListener: (...args: unknown[]) => mocks.attachRollcallListener(...args),
    detachRollcallListener: (...args: unknown[]) => mocks.detachRollcallListener(...args),
    reportRollcallState: (...args: unknown[]) => mocks.reportRollcallState(...args),
  }
})

vi.mock('@/components/rollcall/RollboardStage.vue', async () => {
  const { defineComponent, h } = await vi.importActual<typeof import('vue')>('vue')
  const RollboardStageStub = defineComponent({
    name: 'RollboardStage',
    props: {
      data: { type: Object, required: true },
      sourceLabel: { type: String, default: '' },
      initialPure: { type: Boolean, default: true },
      initialGiveAwards: { type: Boolean, default: true },
      initialStepMode: { type: String, default: 'problem' },
      initialIncludeStarred: { type: Boolean, default: false },
      initialSpeedMs: { type: Number, default: 1000 },
      command: { type: Object, default: undefined },
      onState: { type: Function, default: undefined },
    },
    setup(props, { expose }) {
      mocks.lastStageOnState = (props.onState as ((s: Record<string, unknown>) => void) | undefined) ?? null
      mocks.lastStageInitialIncludeStarred = props.initialIncludeStarred

      const getState = () => ({
        step: 3,
        total: 10,
        view: 'board' as const,
        auto: false,
        speed: 1,
        speedMs: props.initialSpeedMs,
        stepMode: props.initialStepMode,
        giveAwards: props.initialGiveAwards,
        includeStarred: props.initialIncludeStarred,
        pure: props.initialPure,
        focusPosition: 2,
        counts: { rows: 2, reveals: 1, awards: 0, ceremonies: 0, firstBloods: 0 },
      })

      expose({
        applySettings: (...args: unknown[]) => mocks.stageApplySettingsSpy(...args),
        getState,
        getDebug: () => ({}),
      })

      return () =>
        h('div', { 'data-testid': 'rollboard-stage-stub' }, [
          h('span', { 'data-testid': 'stage-source-label' }, props.sourceLabel),
          h('span', { 'data-testid': 'stage-include-starred' }, String(props.initialIncludeStarred)),
          h('span', { 'data-testid': 'stage-title' }, String((props.data as { meta?: { title?: string } })?.meta?.title ?? '')),
        ])
    },
  })
  return { default: RollboardStageStub }
})

import type { PlatformRollcallMeta, RollcallSlotMeta } from '@/api/rollcall'
import CreateSessionDialog from '@/components/live-tracker/CreateSessionDialog.vue'
import PlatformRollcallRulePanel from '@/components/rollcall/PlatformRollcallRulePanel.vue'
import { clearSetup } from '@/composables/rollcallSetupPersist'
import type { ContestListItem } from '@/types/contest'
import type { RollboardData } from '@/types/rollcall'
import LiveTrackerListView from '@/views/LiveTrackerListView.vue'
import LiveTrackerView from '@/views/LiveTrackerView.vue'
import RollcallPlayView from '@/views/RollcallPlayView.vue'
import RollcallSetupView from '@/views/RollcallSetupView.vue'

const mounted: VueWrapper[] = []

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function makeRollboardData(title: string): RollboardData {
  return {
    schema: 'rollboard/1',
    meta: {
      id: 'rb-1',
      title,
      subtitle: '',
      sourceType: 'nekovisi',
      sourceName: 'ContestHelper',
      contestId: 'dj-1',
      startTime: '2026-12-10T09:00:00+08:00',
      endTime: '2026-12-10T14:00:00+08:00',
      freezeTime: '2026-12-10T13:00:00+08:00',
      durationSec: 18000,
      freezeSec: 14400,
      freezeEnabled: true,
      penaltyMin: 20,
      medals: { gold: 1, silver: 0, bronze: 0 },
    },
    problems: [{ id: 'A', label: 'A', name: 'Alpha', color: '#ff0000' }],
    teams: [
      { id: 't1', name: '东华一队', org: '东华大学', group: '新生组', starred: false, hidden: false },
      { id: 't2', name: '高年级队', org: '东华大学', group: '高年级组', starred: true, hidden: false },
    ],
    frozen: {
      t1: { A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 1, solved: false, solveSec: null, firstBlood: false } },
      t2: { A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 600, firstBlood: true } },
    },
    submissions: [
      { id: 's1', teamId: 't1', problemId: 'A', timeSec: 15000, verdict: 'AC', penalty: false, pendingAtFreeze: true },
    ],
  }
}

function makePlatformMeta(overrides: Partial<PlatformRollcallMeta>): PlatformRollcallMeta {
  return {
    contest_id: 101,
    contest_name: '2026 东华新生赛',
    contest_status: 'running',
    has_oj: true,
    oj_config_id: 1,
    oj_config_name: '校内 DOMjudge',
    oj_contest_id: 'dj101',
    has_snapshot: true,
    source: 'oj_sync',
    saved_at: '2026-12-10T10:00:00+08:00',
    team_count: 120,
    problem_count: 10,
    pending_count: 35,
    pending_judgements: 0,
    freeze_enabled: true,
    freeze_minutes: 60,
    default_freeze_minutes: 60,
    auto_refresh_enabled: false,
    auto_refresh_interval_sec: 30,
    auto_stopped_reason: null,
    last_success_at: '2026-12-10T10:00:00+08:00',
    last_attempt_at: '2026-12-10T10:00:00+08:00',
    last_attempt_ok: true,
    last_error: null,
    data_revision: 1,
    has_raw_feed: true,
    has_rule_override: false,
    rule_override: null,
    default_rule_summary: {
      freeze_minutes: 60,
      medal_config: { mode: 'count', gold: 5, silver: 10, bronze: 15 },
      groups: [
        { id: 'g-fresh', name: '新生组', role: 'official', team_count: 100, starred: false },
        { id: 'g-senior', name: '高年级组', role: 'starred', team_count: 20, starred: true },
      ],
    },
    ...overrides,
  }
}

function makeSlots(overridesBySlot: Record<number, Partial<RollcallSlotMeta>> = {}): RollcallSlotMeta[] {
  return Array.from({ length: 8 }, (_, idx) => {
    const slot = idx + 1
    return {
      slot,
      occupied: false,
      contest_id: null,
      contest_name: null,
      saved_at: null,
      team_count: 0,
      problem_count: 0,
      pending_count: 0,
      freeze_enabled: false,
      ...(overridesBySlot[slot] ?? {}),
    }
  })
}

function makeRollcallRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/rollcall', component: RollcallSetupView },
      { path: '/rc-play', component: RollcallPlayView },
      { path: '/live-tracker', component: LiveTrackerListView },
      { path: '/live-tracker/:sessionId', component: LiveTrackerView },
      { path: '/contests', component: { template: '<div>contests</div>' } },
      { path: '/accounts', component: { template: '<div>accounts</div>' } },
    ],
  })
}

beforeEach(() => {
  localStorage.clear()
  clearSetup()
  if (mocks.playbackRef) mocks.playbackRef.value = null
  mocks.sendRollcallCommand.mockReset()
  mocks.attachRollcallListener.mockReset()
  mocks.detachRollcallListener.mockReset()
  mocks.reportRollcallState.mockReset()
  mocks.stageApplySettingsSpy.mockReset()
  mocks.lastStageOnState = null
  mocks.lastStageInitialIncludeStarred = undefined
  mocks.toastSuccess.mockReset()
  mocks.toastError.mockReset()
  mocks.toastWarning.mockReset()
  mocks.toastInfo.mockReset()
})

afterEach(() => {
  for (const w of mounted.splice(0)) w.unmount()
  document.body.innerHTML = ''
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('CreateSessionDialog：默认平台比赛与重开重置契约', () => {
  it('数据源卡片顺序为「平台比赛（带 2D 排座）」置顶默认选中 →「复用滚榜槽位」→「OJ 直连 DOMjudge」，优先预选 has_oj 比赛且默认 live/自动拉取/new_only，提交正确载荷', async () => {
    const contests: ContestListItem[] = [
      {
        id: 11,
        name: '未绑OJ的筹备赛',
        prefix: 'P11',
        status: 'preparing',
        form_id: 1,
        form_name: '报名表A',
        oj_config_id: null,
        oj_contest_id: null,
        has_oj: false,
        registration_count: 30,
        created_at: '2026-12-01T00:00:00Z',
        updated_at: '2026-12-01T00:00:00Z',
      } as ContestListItem,
      {
        id: 22,
        name: '2026 新生正式赛',
        prefix: 'F26',
        status: 'running',
        form_id: 2,
        form_name: '新生赛报名表',
        oj_config_id: 1,
        oj_contest_id: 'dj22',
        has_oj: true,
        registration_count: 150,
        created_at: '2026-12-02T00:00:00Z',
        updated_at: '2026-12-02T00:00:00Z',
      } as ContestListItem,
    ]

    let capturedBody: Record<string, unknown> | null = null
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        if (url === '/api/rollcall/slots') return jsonResp(makeSlots({ 1: { occupied: true, contest_name: '金马赛', team_count: 50, problem_count: 10 } }))
        if (url === '/api/contests' || url === '/api/contests/') return jsonResp(contests)
        if (url === '/api/oj/configs' || url === '/api/oj/configs/') return jsonResp([{ id: 1, name: '校内OJ', base_url: 'http://oj', is_active: true }])
        if (url === '/api/live-tracker/sessions' && init?.method === 'POST') {
          capturedBody = JSON.parse(String(init.body)) as Record<string, unknown>
          return jsonResp({ id: 99, title: '2026 新生正式赛', ...capturedBody })
        }
        return jsonResp([])
      }),
    )

    const w = mount(CreateSessionDialog, {
      props: { open: true },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const bodyText = document.body.textContent ?? ''
    expect(bodyText).toContain('平台比赛（带 2D 排座）')
    expect(bodyText).not.toContain('本地比赛')

    // 校验 3 张数据源卡片顺序：平台比赛（第一位且选中）→ 复用滚榜槽位 → OJ 直连 DOMjudge
    const sourceButtons = Array.from(document.body.querySelectorAll('button')).filter(
      (b) =>
        b.textContent?.includes('平台比赛（带 2D 排座）') ||
        b.textContent?.includes('复用滚榜槽位') ||
        b.textContent?.includes('OJ 直连 DOMjudge'),
    )
    expect(sourceButtons.map((b) => b.textContent?.trim())).toEqual([
      expect.stringContaining('平台比赛（带 2D 排座）'),
      expect.stringContaining('复用滚榜槽位'),
      expect.stringContaining('OJ 直连 DOMjudge'),
    ])
    expect(sourceButtons[0].className).toContain('border-primary')

    // 优先选中 has_oj === true 的比赛 #22，默认 catchup_mode=new_only，auto_refresh=true
    const selects = Array.from(document.body.querySelectorAll('select')) as HTMLSelectElement[]
    expect(selects[0].value).toBe('22')
    expect(selects[1].value).toBe('new_only')
    const checkbox = document.body.querySelector('input[type="checkbox"]') as HTMLInputElement
    expect(checkbox.checked).toBe(true)

    // 点击「创建并进入」验证提交载荷
    const submitBtn = Array.from(document.body.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('创建并进入'),
    )!
    submitBtn.click()
    await flushPromises()

    expect(capturedBody).toEqual({
      source_type: 'contest',
      contest_id: 22,
      mode: 'live',
      catchup_mode: 'new_only',
      auto_refresh_enabled: true,
      auto_refresh_interval_sec: 10,
    })
    expect(w.emitted('created')).toHaveLength(1)
    expect(w.emitted('update:open')?.[0]).toEqual([false])
  })

  it('切到其他数据源后关闭重开自动重置回平台比赛，支持 initialContestId 预选，且空比赛列表展示空态卡片不崩溃', async () => {
    const contests: ContestListItem[] = [
      { id: 11, name: '未绑OJ赛', prefix: 'P11', status: 'preparing', form_id: 1, form_name: '表1', oj_config_id: null, oj_contest_id: null, has_oj: false, registration_count: 10, created_at: '', updated_at: '' } as ContestListItem,
      { id: 22, name: '已绑OJ赛', prefix: 'P22', status: 'running', form_id: 2, form_name: '表2', oj_config_id: 1, oj_contest_id: 'dj22', has_oj: true, registration_count: 20, created_at: '', updated_at: '' } as ContestListItem,
    ]
    let returnEmpty = false
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/contests' || url === '/api/contests/') return jsonResp(returnEmpty ? [] : contests)
        if (url === '/api/rollcall/slots') return jsonResp(makeSlots())
        if (url === '/api/oj/configs' || url === '/api/oj/configs/') return jsonResp([])
        return jsonResp([])
      }),
    )

    const w = mount(CreateSessionDialog, {
      props: { open: true, initialContestId: 11 },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 带 initialContestId=11 时预选 11（即使 22 是 has_oj）
    const contestSelect = document.body.querySelector('select') as HTMLSelectElement
    expect(contestSelect.value).toBe('11')

    // 修改自动拉取间隔为 25 秒
    const intervalInput = document.body.querySelector('input[type="number"]') as HTMLInputElement
    expect(intervalInput.value).toBe('10')
    intervalInput.value = '25'
    intervalInput.dispatchEvent(new Event('input'))
    await flushPromises()
    expect(intervalInput.value).toBe('25')

    // 切到「复用滚榜槽位」会切成 replay + autoRefresh=false
    const slotCard = Array.from(document.body.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('复用滚榜槽位'),
    )!
    slotCard.click()
    await flushPromises()
    expect(slotCard.className).toContain('border-primary')

    // 关闭再重开（同时切换为空比赛列表） -> 重置回平台比赛 + live + 自动拉取间隔恢复 '10' + 空态提示卡片
    returnEmpty = true
    await w.setProps({ open: false, initialContestId: null })
    await flushPromises()
    await w.setProps({ open: true, initialContestId: null })
    await flushPromises()

    const bodyText = document.body.textContent ?? ''
    expect(bodyText).toContain('当前还没有平台比赛')
    expect(bodyText).not.toContain('本地比赛')
    const contestCard = Array.from(document.body.querySelectorAll('button')).find((b) =>
      b.textContent?.includes('平台比赛（带 2D 排座）'),
    )!
    expect(contestCard.className).toContain('border-primary')
    const checkbox = document.body.querySelector('input[type="checkbox"]') as HTMLInputElement
    expect(checkbox.checked).toBe(true)
    const intervalInputReopened = document.body.querySelector('input[type="number"]') as HTMLInputElement
    expect(intervalInputReopened.value).toBe('10')
  })

  it('LiveTrackerListView 空态引导文案突出平台比赛，点击「立即创建追踪会话」打开默认平台比赛弹窗', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/live-tracker/sessions') return jsonResp([])
        if (url === '/api/contests' || url === '/api/contests/') {
          return jsonResp([
            {
              id: 55,
              name: '2026 空态入口平台赛',
              prefix: 'C55',
              status: 'running',
              form_id: 1,
              form_name: '报名表',
              oj_config_id: 1,
              oj_contest_id: 'dj55',
              has_oj: true,
              registration_count: 80,
              created_at: '',
              updated_at: '',
            },
          ])
        }
        if (url === '/api/rollcall/slots') return jsonResp(makeSlots())
        if (url === '/api/oj/configs' || url === '/api/oj/configs/') return jsonResp([])
        return jsonResp([])
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/live-tracker')
    await router.isReady()

    const w = mount(LiveTrackerListView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    expect(w.text()).toContain('优先选择「平台比赛」自动联动 2D 机房排座与实时榜单推群')
    expect(w.text()).not.toContain('本地比赛')

    const createBtn = w.findAll('button').find((b) => b.text().includes('立即创建追踪会话'))!
    await createBtn.trigger('click')
    await flushPromises()

    expect(document.body.textContent).toContain('平台比赛（带 2D 排座）')
    const contestSelect = document.body.querySelector('select') as HTMLSelectElement
    expect(contestSelect.value).toBe('55')
  })
})

describe('RollcallSetupView：平台比赛主视图、双页签隔离、离线微调与热更新提示', () => {
  it('默认进入「平台比赛」页签，渲染所有中文状态/来源/停机原因，次级槽位切换绝不污染平台 contestId', async () => {
    const platformList: PlatformRollcallMeta[] = [
      makePlatformMeta({
        contest_id: 201,
        contest_name: '同步来源-platform_oj',
        contest_status: 'running',
        source: 'platform_oj',
        data_revision: 3,
      }),
      makePlatformMeta({
        contest_id: 202,
        contest_name: '同步来源-oj_sync-已停机',
        contest_status: 'finished',
        source: 'oj_sync',
        auto_refresh_enabled: false,
        auto_stopped_reason: 'contest_finalized',
      }),
      makePlatformMeta({
        contest_id: 203,
        contest_name: '归档原榜',
        contest_status: 'archived',
        source: 'archive',
        auto_stopped_reason: 'contest_archived',
      }),
      makePlatformMeta({
        contest_id: 204,
        contest_name: '归档微调榜',
        contest_status: 'archiving',
        source: 'archive_override',
        has_rule_override: true,
      }),
      makePlatformMeta({
        contest_id: 205,
        contest_name: '离线重算榜',
        contest_status: 'preparing',
        source: 'offline_recalc',
        has_rule_override: true,
      }),
      makePlatformMeta({
        contest_id: 206,
        contest_name: '历史缓存榜',
        contest_status: 'finished',
        source: 'resolver_cache',
      }),
      makePlatformMeta({
        contest_id: 207,
        contest_name: '后台自动同步榜',
        contest_status: 'running',
        source: 'auto_refresh',
      }),
    ]

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/contests') return jsonResp(platformList)
        if (url === '/api/rollcall/slots') {
          return jsonResp(
            makeSlots({
              1: { occupied: true, contest_name: '外赛槽1', team_count: 10, problem_count: 5 },
              4: { occupied: true, contest_name: '外赛槽4', team_count: 20, problem_count: 8 },
            }),
          )
        }
        return jsonResp([])
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall?contestId=202')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 1. 默认落在「平台比赛」页签且按 ?contestId=202 选中 202
    const tabs = w.findAll('[role="tab"]')
    expect(tabs[0].attributes('aria-selected')).toBe('true')
    expect(tabs[0].text()).toContain('平台比赛')

    const text = w.text()
    // 2. 中文状态与来源齐全
    expect(text).toContain('进行中')
    expect(text).toContain('已结束')
    expect(text).toContain('已归档')
    expect(text).toContain('归档中')
    expect(text).toContain('准备中')
    expect(text).toContain('平台同步')
    expect(text).toContain('后台自动同步')
    expect(text).toContain('永久归档')
    expect(text).toContain('永久归档（已微调）')
    expect(text).toContain('离线重算')
    expect(text).toContain('历史缓存')
    // 3. 自动停机原因渲染中文文案，绝不暴露原始英文枚举键
    expect(text).toContain('终榜已审定且无未判提交，自动更新已停机')
    expect(text).not.toContain('contest_finalized')
    expect(text).not.toContain('contest_archived')

    // 4. 选中归档中（204）时显示只读提示，不显示静默自动更新开关
    const card204 = w.findAll('[role="radio"]').find((b) => b.text().includes('归档微调榜'))!
    await card204.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('归档中（只读离线终榜，不访问 OJ）')
    expect(w.text()).not.toContain('静默自动更新')

    // 切回 202
    const card202 = w.findAll('[role="radio"]').find((b) => b.text().includes('同步来源-oj_sync-已停机'))!
    await card202.trigger('click')
    expect(card202.attributes('aria-checked')).toBe('true')

    // 5. 切到次级「外部比赛 / 离线槽位」并切换槽位 1 -> 4，再切回「平台比赛」 -> 202 绝不被污染！
    await tabs[1].trigger('click')
    await flushPromises()
    expect(tabs[1].attributes('aria-selected')).toBe('true')
    const slot4 = w.findAll('[role="radio"]').find((b) => b.text().includes('槽位 4'))!
    await slot4.trigger('click')
    expect(slot4.attributes('aria-checked')).toBe('true')

    await tabs[0].trigger('click')
    await flushPromises()
    const card202Again = w.findAll('[role="radio"]').find((b) => b.text().includes('同步来源-oj_sync-已停机'))!
    expect(card202Again.attributes('aria-checked')).toBe('true')
  })

  it('带 ?ojConfigId=...&ojContestId=... 进入自动切到次级槽位页签并展开拉取面板', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/contests') return jsonResp([])
        if (url === '/api/rollcall/slots') return jsonResp(makeSlots())
        if (url === '/api/oj/configs') return jsonResp([{ id: 3, name: '外部OJ', base_url: 'http://oj', is_active: true }])
        if (url.includes('/inspect')) {
          return jsonResp({
            oj_config_id: 3,
            oj_config_name: '外部OJ',
            oj_contest_id: '2026JinMa',
            contest_name: '金马赛',
            shortname: 'jm',
            start_time: null,
            end_time: null,
            duration_sec: 18000,
            oj_freeze_duration_sec: 3600,
            freeze_from_oj: true,
            default_freeze_minutes: 60,
            penalty_time: 20,
            problem_count: 10,
            team_count: 50,
            groups: [],
            state: {},
          })
        }
        return jsonResp([])
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall?ojConfigId=3&ojContestId=2026JinMa')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const tabs = w.findAll('[role="tab"]')
    expect(tabs[1].attributes('aria-selected')).toBe('true')
    expect(w.text()).toContain('离线快照槽位')
    expect(w.findComponent({ name: 'OjDirectImportPanel' }).exists()).toBe(true)
  })

  it('支持一键同步、自动更新开关、临时规则微调（PUT/DELETE /rules）、打开 /rc-play?source=contest 及温和热更新提示发 reloadContest', async () => {
    let currentMeta = makePlatformMeta({
      contest_id: 301,
      contest_name: '2026 平台测试赛',
      data_revision: 1,
      auto_refresh_enabled: false,
      has_rule_override: false,
    })

    const apiCalls: Array<{ method: string; url: string; body?: unknown }> = []
    const openSpy = vi.fn(() => ({}))
    vi.stubGlobal('open', openSpy)

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        const body = init?.body ? JSON.parse(String(init.body)) : undefined
        apiCalls.push({ method, url, body })

        if (url === '/api/rollcall/contests' && method === 'GET') {
          return jsonResp([currentMeta])
        }
        if (url === '/api/rollcall/slots' && method === 'GET') {
          return jsonResp(makeSlots())
        }
        if (url === '/api/rollcall/contests/301/sync' && method === 'POST') {
          currentMeta = { ...currentMeta, data_revision: currentMeta.data_revision + 1 }
          return jsonResp({ meta: currentMeta, pending_count: 35, pending_judgements: 0 })
        }
        if (url === '/api/rollcall/contests/301/auto-refresh' && method === 'PUT') {
          const b = body as { enabled: boolean; interval_sec?: number }
          currentMeta = {
            ...currentMeta,
            auto_refresh_enabled: b.enabled,
            auto_refresh_interval_sec: b.interval_sec ?? 30,
          }
          return jsonResp({ meta: currentMeta })
        }
        if (url === '/api/rollcall/contests/301/rules' && method === 'PUT') {
          const b = body as { title?: string; freeze_minutes: number }
          currentMeta = {
            ...currentMeta,
            source: 'offline_recalc',
            freeze_minutes: b.freeze_minutes,
            has_rule_override: true,
            rule_override: { title: b.title, freeze_minutes: b.freeze_minutes },
            data_revision: currentMeta.data_revision + 1,
          }
          return jsonResp({ meta: currentMeta, pending_count: 20 })
        }
        if (url === '/api/rollcall/contests/301/rules' && method === 'DELETE') {
          currentMeta = {
            ...currentMeta,
            source: 'offline_recalc',
            freeze_minutes: 60,
            has_rule_override: false,
            rule_override: null,
            data_revision: currentMeta.data_revision + 1,
          }
          return jsonResp({ meta: currentMeta, pending_count: 35 })
        }
        return jsonResp([])
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 1. 点击「立即同步」 -> POST /sync (rev 1 -> 2)
    const syncBtn = w.findAll('button').find((b) => b.text().includes('立即同步'))!
    await syncBtn.trigger('click')
    await flushPromises()
    expect(apiCalls.some((c) => c.method === 'POST' && c.url === '/api/rollcall/contests/301/sync')).toBe(true)

    // 2. 开启「静默自动更新」 -> PUT /auto-refresh
    const autoLabel = w.findAll('label').find((l) => l.text().includes('静默自动更新'))!
    const autoCheckbox = autoLabel.find('button[role="checkbox"], input[type="checkbox"]')
    await autoCheckbox.trigger('click')
    await flushPromises()
    expect(
      apiCalls.some(
        (c) =>
          c.method === 'PUT' &&
          c.url === '/api/rollcall/contests/301/auto-refresh' &&
          (c.body as { enabled?: boolean })?.enabled === true,
      ),
    ).toBe(true)

    // 3. 打开离线规则微调面板 -> 选 30m -> 点「应用临时规则（离线重算）」(rev 2 -> 3)
    const ruleBtn = w.findAll('button').find((b) => b.text().includes('调封榜 / 分组 / 奖牌'))!
    await ruleBtn.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('仅作用于本次滚榜快照，不修改「比赛管理」原配置')

    const preset30 = w.findAll('button').find((b) => b.text().trim() === '30m')!
    await preset30.trigger('click')
    const applyBtn = w.findAll('button').find((b) => b.text().includes('应用临时规则（离线重算）'))!
    await applyBtn.trigger('click')
    await flushPromises()

    const putRuleCall = apiCalls.find((c) => c.method === 'PUT' && c.url === '/api/rollcall/contests/301/rules')
    expect(putRuleCall).toBeTruthy()
    expect((putRuleCall?.body as { freeze_minutes: number }).freeze_minutes).toBe(30)

    // 4. 点「恢复平台默认」 -> DELETE /rules (rev 3 -> 4)
    const resetBtn = w.findAll('button').find((b) => b.text().includes('恢复平台默认'))!
    await resetBtn.trigger('click')
    await flushPromises()
    expect(apiCalls.some((c) => c.method === 'DELETE' && c.url === '/api/rollcall/contests/301/rules')).toBe(true)

    // 5. 点「开始滚榜」打开 /rc-play?source=contest&contest=301&...（不传 noopener 特性，改为手动置 opener=null）
    const fakeWin: { opener: unknown } = { opener: window }
    openSpy.mockReturnValueOnce(fakeWin)
    const startBtn = w.findAll('button').find((b) => b.text().trim() === '开始滚榜')!
    await startBtn.trigger('click')
    expect(openSpy).toHaveBeenCalledTimes(1)
    const openedUrl = String(openSpy.mock.calls[0][0])
    const openedFeatures = String(openSpy.mock.calls[0][2] ?? '')
    expect(openedUrl).toContain('/rc-play?')
    expect(openedUrl).toContain('source=contest')
    expect(openedUrl).toContain('contest=301')
    expect(openedFeatures).not.toContain('noopener')
    expect(fakeWin.opener).toBeNull()

    // 6. 模拟大屏正在播放旧版 rev=2 -> 出现温和提示条 -> 点击发送 reloadContest('301')
    mocks.playbackRef!.value = {
      step: 5,
      total: 35,
      view: 'board',
      auto: false,
      speed: 1,
      speedMs: 1000,
      stepMode: 'problem',
      giveAwards: true,
      includeStarred: false,
      pure: true,
      focusPosition: 1,
      counts: { rows: 10, reveals: 5, awards: 0, ceremonies: 0, firstBloods: 0 },
      sourceKind: 'contest',
      slot: null,
      contestId: 301,
      dataRevision: 2,
      lastSeen: Date.now(),
    }
    await flushPromises()
    expect(w.text()).toContain('当前正在播放的大屏未被中断')
    const reloadBtn = w.findAll('button').find((b) => b.text().includes('应用新数据到大屏'))!
    await reloadBtn.trigger('click')
    expect(mocks.sendRollcallCommand).toHaveBeenCalledWith('reloadContest', '301')
  })

  it('慢轮询 GET /api/rollcall/contests 响应晚于 POST /sync 返回时，绝不被旧轮询数据回退覆盖', async () => {
    const staleMeta = makePlatformMeta({
      contest_id: 401,
      contest_name: '竞态保护赛',
      team_count: 100,
      data_revision: 1,
    })
    const freshMeta = makePlatformMeta({
      contest_id: 401,
      contest_name: '竞态保护赛',
      team_count: 125,
      data_revision: 2,
    })

    let listCallCount = 0
    let resolveSlowList!: (resp: Response) => void
    const slowListPromise = new Promise<Response>((resolve) => {
      resolveSlowList = resolve
    })

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        if (url === '/api/rollcall/contests' && method === 'GET') {
          listCallCount += 1
          if (listCallCount === 1) return jsonResp([staleMeta]) // 首次挂载
          if (listCallCount === 2) return slowListPromise // 慢轮询（故意挂起）
          return jsonResp([freshMeta]) // sync 后新拉取
        }
        if (url === '/api/rollcall/slots') return jsonResp(makeSlots())
        if (url === '/api/rollcall/contests/401/sync' && method === 'POST') {
          return jsonResp({ meta: freshMeta, pending_count: 35, pending_judgements: 0 })
        }
        return jsonResp([])
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()
    expect(w.text()).toContain('100')

    // 1. 触发一次慢 GET（点击「刷新列表」），此时尚未返回
    const refreshListBtn = w.findAll('button').find((b) => b.text().includes('刷新列表'))!
    await refreshListBtn.trigger('click')

    // 2. 在慢 GET 返回之前点击「立即同步」，拿到 freshMeta (team_count=125, rev=2)
    const syncBtn = w.findAll('button').find((b) => b.text().includes('立即同步'))!
    await syncBtn.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('125')

    // 3. 此时早先发起的慢 GET 终于带着旧数据（team_count=100, rev=1）返回 -> 必须被序号丢弃，不回退
    resolveSlowList(jsonResp([staleMeta]))
    await flushPromises()
    expect(w.text()).toContain('125')
    expect(w.text()).not.toContain('100队')
  })

  it('PlatformRollcallRulePanel：隐藏组不被「全部设正式」误改、脏态不被高版本 props 覆盖且展示温和提示、清空标题提交 title: ""', async () => {
    let submittedPayload: Record<string, unknown> | null = null
    const baseMeta = makePlatformMeta({
      contest_id: 501,
      contest_name: '2026 微调保护赛',
      data_revision: 1,
      has_rule_override: false,
      rule_override: null,
      default_rule_summary: {
        freeze_minutes: 60,
        medal_config: { mode: 'count', gold: 1, silver: 2, bronze: 3 },
        groups: [
          { id: 'g-fresh', name: '新生组', role: 'official', team_count: 50, starred: false, hidden: false },
          { id: 'g-senior', name: '高年级组', role: 'starred', team_count: 10, starred: true, hidden: false },
          { id: 'g-jury', name: 'Jury', role: 'exclude', team_count: 2, starred: false, hidden: true },
        ],
      },
    })

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        if (url === '/api/rollcall/contests/501/rules' && init?.method === 'PUT') {
          submittedPayload = JSON.parse(String(init.body)) as Record<string, unknown>
          return jsonResp({
            meta: { ...baseMeta, data_revision: 3, has_rule_override: true },
            pending_count: 12,
          })
        }
        return jsonResp({})
      }),
    )

    const w = mount(PlatformRollcallRulePanel, {
      props: { meta: baseMeta },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 1. 隐藏组展示「隐藏组」标记且默认 exclude；点击「全部设正式」仅改非隐藏组，Jury 仍保持 exclude
    expect(w.text()).toContain('隐藏组')
    const juryRow = w.findAll('tbody tr').find((tr) => tr.text().includes('Jury'))!
    const seniorRow = w.findAll('tbody tr').find((tr) => tr.text().includes('高年级组'))!
    expect((juryRow.find('select').element as HTMLSelectElement).value).toBe('exclude')
    expect((seniorRow.find('select').element as HTMLSelectElement).value).toBe('starred')

    const allOfficialBtn = w.findAll('button').find((b) => b.text().trim() === '全部设正式')!
    await allOfficialBtn.trigger('click')
    await flushPromises()
    expect((seniorRow.find('select').element as HTMLSelectElement).value).toBe('official')
    expect((juryRow.find('select').element as HTMLSelectElement).value).toBe('exclude')

    // 2. 编辑标题（进入脏态），此时外部传入更高 data_revision -> 表单编辑不被覆盖且出现温和提示
    const titleInput = w.find('input[placeholder="留空则沿用平台比赛名称"]')
    await titleInput.setValue('现场临时编辑中')
    await flushPromises()

    await w.setProps({
      meta: { ...baseMeta, data_revision: 2, contest_name: '后台轮询更新名' },
    })
    await flushPromises()
    expect((titleInput.element as HTMLInputElement).value).toBe('现场临时编辑中')
    expect(w.text()).toContain('后台已静默同步到新版本快照，当前正在编辑的表单已保留未被覆盖。')

    // 3. 清空自定义标题并点击应用 -> 请求体显式包含 title: ""
    await titleInput.setValue('   ')
    await flushPromises()
    const applyBtn = w.findAll('button').find((b) => b.text().includes('应用临时规则（离线重算）'))!
    await applyBtn.trigger('click')
    await flushPromises()

    expect(submittedPayload).not.toBeNull()
    expect(submittedPayload).toHaveProperty('title', '')
  })

  it('三方互通来源文案（live_tracker / scoreboard_sync）、实时追踪委派徽标、归档屏蔽与手动立即同步仍可用', async () => {
    let delegatedMeta = makePlatformMeta({
      contest_id: 601,
      contest_name: '2026 新生正式赛',
      contest_status: 'running',
      source: 'live_tracker',
      delegated_to_live_tracker: true,
      auto_refresh_enabled: true,
      auto_refresh_interval_sec: 30,
      data_revision: 5,
      team_count: 118,
      pending_count: 42,
    })
    const scoreboardSyncMeta = makePlatformMeta({
      contest_id: 602,
      contest_name: '2026 热身练习赛',
      contest_status: 'running',
      source: 'scoreboard_sync',
      delegated_to_live_tracker: false,
      auto_refresh_enabled: false,
      data_revision: 2,
      team_count: 86,
      pending_count: 15,
    })
    const archivedDelegatedMeta = makePlatformMeta({
      contest_id: 603,
      contest_name: '2025 历届归档赛',
      contest_status: 'archived',
      source: 'archive',
      delegated_to_live_tracker: true,
      auto_refresh_enabled: false,
      data_revision: 1,
      team_count: 90,
      pending_count: 0,
    })
    const archivingDelegatedMeta = makePlatformMeta({
      contest_id: 604,
      contest_name: '2026 正在归档赛',
      contest_status: 'archiving',
      source: 'archive',
      delegated_to_live_tracker: true,
      auto_refresh_enabled: false,
      data_revision: 1,
      team_count: 95,
      pending_count: 0,
    })

    const syncCalls: string[] = []
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        if (url === '/api/rollcall/contests' && method === 'GET') {
          return jsonResp([delegatedMeta, scoreboardSyncMeta, archivedDelegatedMeta, archivingDelegatedMeta])
        }
        if (url === '/api/rollcall/slots' && method === 'GET') {
          return jsonResp(makeSlots())
        }
        if (url === '/api/rollcall/contests/601/sync' && method === 'POST') {
          syncCalls.push(url)
          delegatedMeta = {
            ...delegatedMeta,
            source: 'oj_sync',
            data_revision: delegatedMeta.data_revision + 1,
            team_count: 120,
            pending_count: 44,
          }
          return jsonResp({ meta: delegatedMeta, pending_count: 44, pending_judgements: 0 })
        }
        return jsonResp([])
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall?contestId=601')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const cards = w.findAll('[role="radio"]')
    const card601 = cards.find((c) => c.text().includes('2026 新生正式赛'))!
    const card602 = cards.find((c) => c.text().includes('2026 热身练习赛'))!
    const card603 = cards.find((c) => c.text().includes('2025 历届归档赛'))!
    const card604 = cards.find((c) => c.text().includes('2026 正在归档赛'))!

    // 1. 来源映射为中文，且整个 DOM（文本与 HTML）绝不露出 live_tracker / scoreboard_sync 原始枚举键
    expect(card601.text()).toContain('实时追踪同步')
    expect(card602.text()).toContain('榜单刷新同步')
    expect(w.text()).not.toContain('live_tracker')
    expect(w.text()).not.toContain('scoreboard_sync')
    expect(w.html()).not.toContain('live_tracker')
    expect(w.html()).not.toContain('scoreboard_sync')

    // 2. 非归档且 delegated_to_live_tracker=true：卡片底行与选中操作条均展示「由实时追踪自动同步」徽标
    expect(card601.text()).toContain('由实时追踪自动同步')
    expect(card602.text()).not.toContain('由实时追踪自动同步')
    // 卡片 601 底行 1 处 + 选中操作条 1 处，共 2 处（603/604 虽为 true 但归档态被屏蔽）
    const delegatedBadges = w.findAll('span').filter((el) => el.text().trim() === '由实时追踪自动同步')
    expect(delegatedBadges).toHaveLength(2)
    expect(delegatedBadges[0].attributes('title')).toContain('立即同步')
    expect(delegatedBadges[1].attributes('title')).toContain('立即同步')

    // 3. 委派状态下「立即同步」按钮仍保持可用，点击能触发 POST /sync
    const syncBtn = w.findAll('button').find((b) => b.text().includes('立即同步'))!
    expect(syncBtn).toBeTruthy()
    expect((syncBtn.element as HTMLButtonElement).disabled).toBe(false)
    await syncBtn.trigger('click')
    await flushPromises()
    expect(syncCalls).toEqual(['/api/rollcall/contests/601/sync'])
    expect(mocks.toastSuccess).toHaveBeenCalledTimes(1)
    expect(w.text()).toContain('120')

    // 4. 归档态（archived / archiving）即使 delegated_to_live_tracker=true 也不展示委派徽标（卡片与操作条均不展示）
    expect(card603.text()).not.toContain('由实时追踪自动同步')
    expect(card604.text()).not.toContain('由实时追踪自动同步')

    await card603.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('已归档（只读离线终榜，不访问 OJ）')
    // 仅剩未归档的卡片 601 底行有 1 处，选中操作条与卡片 603 均无委派徽标
    const badgesWhenArchivedSelected = w.findAll('span').filter((el) => el.text().trim() === '由实时追踪自动同步')
    expect(badgesWhenArchivedSelected).toHaveLength(1)
    expect(card601.text()).toContain('由实时追踪自动同步')

    await card604.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('归档中（只读离线终榜，不访问 OJ）')
    const badgesWhenArchivingSelected = w.findAll('span').filter((el) => el.text().trim() === '由实时追踪自动同步')
    expect(badgesWhenArchivingSelected).toHaveLength(1)
  })

  it('后台写穿递增 data_revision 且大屏版本落后时，弹出温和热更新提示条且不自动打断，点击触发 reloadContest', async () => {
    let meta = makePlatformMeta({
      contest_id: 610,
      contest_name: '2026 热更新验证赛',
      contest_status: 'running',
      source: 'live_tracker',
      delegated_to_live_tracker: true,
      data_revision: 3,
    })

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/contests') return jsonResp([meta])
        if (url === '/api/rollcall/slots') return jsonResp(makeSlots())
        return jsonResp([])
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall?contestId=610')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 大屏当前版本与快照版本一致（rev=3） -> 不弹热更新提示条
    mocks.playbackRef!.value = {
      step: 8,
      total: 35,
      view: 'board',
      auto: true,
      speed: 1,
      speedMs: 1000,
      stepMode: 'problem',
      giveAwards: true,
      includeStarred: false,
      pure: true,
      focusPosition: 2,
      counts: { rows: 10, reveals: 8, awards: 0, ceremonies: 0, firstBloods: 0 },
      sourceKind: 'contest',
      slot: null,
      contestId: 610,
      dataRevision: 3,
      lastSeen: Date.now(),
    }
    await flushPromises()
    expect(w.text()).not.toContain('应用新数据到大屏')
    expect(w.text()).not.toContain('当前正在播放的大屏未被中断')

    // 模拟实时追踪写穿使 data_revision 递增到 4，刷新列表后出现温和提示条且绝不自动下发 reloadContest
    meta = {
      ...meta,
      source: 'live_tracker',
      data_revision: 4,
      pending_count: 38,
    }
    const refreshListBtn = w.findAll('button').find((b) => b.text().includes('刷新列表'))!
    await refreshListBtn.trigger('click')
    await flushPromises()

    expect(mocks.sendRollcallCommand).not.toHaveBeenCalled()
    expect(w.text()).toContain('平台比赛「2026 热更新验证赛」后台已静默同步到更新的离线快照')
    expect(w.text()).toContain('当前正在播放的大屏未被中断')
    expect(w.text()).not.toContain('live_tracker')

    const applyNewBtn = w.findAll('button').find((b) => b.text().includes('应用新数据到大屏'))!
    expect(applyNewBtn).toBeTruthy()
    await applyNewBtn.trigger('click')
    expect(mocks.sendRollcallCommand).toHaveBeenCalledTimes(1)
    expect(mocks.sendRollcallCommand).toHaveBeenCalledWith('reloadContest', '610')
  })
})

describe('RollcallPlayView：支持 source=contest、on-state 保留元信息、热重载与 starred=false 覆盖', () => {
  it('source=contest&contest=88&starred=false 覆盖持久化 includeStarred=true，on-state 不丢 sourceKind/contestId/dataRevision，且 reloadContest 静默热重载', async () => {
    // 预设 localStorage 里持久化了 includeStarred: true
    localStorage.setItem(
      'nekovisi.rollcall.setup.v2',
      JSON.stringify({
        dataSource: '1',
        contestId: 88,
        giveAwards: true,
        stepMode: 'problem',
        includeStarred: true,
        pure: true,
        speedMs: 1000,
        animation: true,
        sound: true,
        focusStyle: 'invert',
      }),
    )

    let rev = 3
    let title = '2026 新生赛 v3'
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/contests/88') {
          return jsonResp({
            meta: makePlatformMeta({ contest_id: 88, contest_name: title, data_revision: rev }),
            data: makeRollboardData(title),
          })
        }
        return jsonResp({}, 404)
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rc-play?source=contest&contest=88&starred=false')
    await router.isReady()

    const w = mount(RollcallPlayView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 1. starred=false 正确覆盖持久化的 includeStarred=true
    expect(mocks.lastStageInitialIncludeStarred).toBe(false)
    expect(w.find('[data-testid="stage-include-starred"]').text()).toBe('false')
    expect(mocks.stageApplySettingsSpy).toHaveBeenCalledWith(
      expect.objectContaining({ includeStarred: false }),
    )
    expect(w.find('[data-testid="stage-source-label"]').text()).toBe('平台比赛 · 2026 新生赛 v3')

    // 2. :on-state 触发上报时完整保留 sourceKind / slot / contestId / dataRevision
    expect(mocks.lastStageOnState).toBeTypeOf('function')
    mocks.lastStageOnState!({
      step: 7,
      total: 10,
      view: 'board',
      auto: true,
      speed: 2,
      speedMs: 500,
      stepMode: 'problem',
      giveAwards: true,
      includeStarred: false,
      pure: true,
      focusPosition: 1,
      counts: { rows: 2, reveals: 1, awards: 0, ceremonies: 0, firstBloods: 0 },
    })
    expect(mocks.reportRollcallState).toHaveBeenLastCalledWith(
      expect.objectContaining({
        step: 7,
        sourceKind: 'contest',
        slot: null,
        contestId: 88,
        dataRevision: 3,
      }),
    )

    // 3. 收到 reloadContest('88') 命令 -> 静默热重载 rev=4 并重新上报新版本
    expect(mocks.attachRollcallListener).toHaveBeenCalledTimes(1)
    const listener = mocks.attachRollcallListener.mock.calls[0][0] as {
      onCommand: (name: string, payload?: string) => void
      getState: () => Record<string, unknown>
    }
    rev = 4
    title = '2026 新生赛 v4'
    listener.onCommand('reloadContest', '88')
    await flushPromises()

    expect(w.find('[data-testid="stage-title"]').text()).toBe('2026 新生赛 v4')
    expect(w.find('[data-testid="stage-source-label"]').text()).toBe('平台比赛 · 2026 新生赛 v4')
    expect(mocks.reportRollcallState).toHaveBeenLastCalledWith(
      expect.objectContaining({
        sourceKind: 'contest',
        slot: null,
        contestId: 88,
        dataRevision: 4,
      }),
    )
    expect(listener.getState()).toMatchObject({
      sourceKind: 'contest',
      slot: null,
      contestId: 88,
      dataRevision: 4,
    })
  })

  it('槽位模式 (?slot=2) 收到 reloadSlot 命令静默热重载并上报更新后的 dataRevision', async () => {
    let slotRev = 1
    let slotTitle = '槽位2 v1'
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/slots/2') {
          return jsonResp({
            slot: {
              slot: 2,
              occupied: true,
              contest_id: null,
              contest_name: slotTitle,
              saved_at: '2026-12-10T10:00:00+08:00',
              team_count: 2,
              problem_count: 1,
              pending_count: 1,
              freeze_enabled: true,
              data_revision: slotRev,
            },
            data: makeRollboardData(slotTitle),
          })
        }
        return jsonResp({}, 404)
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rc-play?slot=2')
    await router.isReady()

    const w = mount(RollcallPlayView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const listener = mocks.attachRollcallListener.mock.calls[0][0] as {
      onCommand: (name: string, payload?: string) => void
      getState: () => Record<string, unknown>
    }
    expect(listener.getState()).toMatchObject({
      sourceKind: 'slot',
      slot: 2,
      dataRevision: 1,
    })

    slotRev = 2
    slotTitle = '槽位2 v2'
    listener.onCommand('reloadSlot', '2')
    await flushPromises()

    expect(w.find('[data-testid="stage-title"]').text()).toBe('槽位2 v2')
    expect(mocks.reportRollcallState).toHaveBeenLastCalledWith(
      expect.objectContaining({
        sourceKind: 'slot',
        slot: 2,
        dataRevision: 2,
      }),
    )
  })
})
