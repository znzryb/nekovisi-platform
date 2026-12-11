// @vitest-environment happy-dom
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'

import LotterySettingsPanel from '@/components/lottery/LotterySettingsPanel.vue'
import { Checkbox } from '@/components/ui/checkbox'
import { Select } from '@/components/ui/select'
import {
  LOTTERY_SCHEMA_VERSION,
  LOTTERY_STORAGE_KEY,
  rehydrateLotteryFromStorage,
  resetLotteryState,
  useLottery,
} from '@/composables/useLottery'
import LotteryView from '@/views/LotteryView.vue'

const mounted: VueWrapper[] = []

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function makeRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: { template: '<div>home</div>' } },
      { path: '/lottery', component: LotteryView },
    ],
  })
}

beforeEach(() => {
  resetLotteryState()
})

afterEach(() => {
  for (const w of mounted.splice(0)) w.unmount()
  document.body.innerHTML = ''
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  resetLotteryState()
})

describe('抽奖页「从比赛加载」与旧缓存迁移', () => {
  it('旧版 localStorage v1（无 version、contestId 为旧 formId）水合后重置无效 contestId/nameField，完整保留 results/drawnNames/prizeLabel', () => {
    const legacyPayload = {
      source: 'contest',
      contestId: '99',
      nameField: 'legacy_name',
      manualText: '',
      prizeLabel: '特等奖',
      names: ['张三', '李四', '王五'],
      allowRepeat: false,
      drawCount: 1,
      currentWinners: ['张三'],
      results: [{ round: 1, winners: ['张三'], prizeLabel: '特等奖', timestamp: '12:00:00' }],
      drawnNames: ['张三'],
    }
    window.localStorage.setItem(LOTTERY_STORAGE_KEY, JSON.stringify(legacyPayload))

    rehydrateLotteryFromStorage()
    const lottery = useLottery()

    expect(lottery.state.source).toBe('contest')
    expect(lottery.state.contestId).toBeNull()
    expect(lottery.state.nameField).toBe('')
    expect(lottery.state.prizeLabel).toBe('特等奖')
    expect(lottery.state.results).toEqual([
      { round: 1, winners: ['张三'], prizeLabel: '特等奖', timestamp: '12:00:00' },
    ])
    expect(Array.from(lottery.state.drawnNames)).toEqual(['张三'])
    expect(lottery.state.currentWinners).toEqual(['张三'])

    // 任意写操作后会以新版本号 v2 持久化
    lottery.setPrizeLabel('一等奖')
    const saved = JSON.parse(window.localStorage.getItem(LOTTERY_STORAGE_KEY) || '{}')
    expect(saved.version).toBe(LOTTERY_SCHEMA_VERSION)
    expect(saved.contestId).toBeNull()
  })

  it('选择有 OJ 比赛默认加载榜单（含 AC/WA/pending/仅 CE，过滤 0 提交），自动选姓名字段并兼容 label/key 与 team_name 回退，支持打星/组别筛选与刷新保留中奖记录', async () => {
    const contestsData = [
      {
        id: 10,
        name: '2026 新生正式赛',
        status: 'running',
        form_name: '新生报名表',
        registration_count: 5,
        created_at: '2026-12-01T00:00:00Z',
        form_id: 100,
        oj_config_id: 1,
        oj_contest_id: 'dj10',
        has_oj: true,
      },
    ]

    const formData = {
      id: 100,
      name: '新生报名表',
      fields: [
        { key: 'student_id', label: '学号', type: 'text', required: true },
        { key: 'real_name', label: '姓名', type: 'text', required: true },
      ],
      source_groups: {},
      starred_groups: ['打星组'],
    }

    const firstScoreboard = {
      scoreboard: {
        problems: [{ id: 'pA', label: 'A', name: 'A+B' }],
        contest_time: '2:00:00',
        state: { started: '2026-12-10T09:00:00+08:00' },
        medal_config: null,
        rows: [
          // AC 队：registration_data 使用 label（"姓名"）
          {
            rank: 1,
            team_id: 't1',
            team_name: 'OJ队一',
            organization: '东华',
            num_solved: 1,
            total_time: 10,
            problems: [{ problem_id: 'pA', num_judged: 1, num_pending: 0, solved: true, time: 10, first_to_solve: true }],
            registration_data: { 姓名: '张三', 学号: '2026001' },
            medal: 'gold',
            group: '本校组',
            starred: false,
            has_submitted: true,
            submission_count: 1,
          },
          // WA 队 + 打星：registration_data 使用 key（"real_name"）
          {
            rank: null,
            team_id: 't2',
            team_name: 'OJ打星队',
            organization: '复旦',
            num_solved: 0,
            total_time: 0,
            problems: [{ problem_id: 'pA', num_judged: 2, num_pending: 0, solved: false, time: 0, first_to_solve: false }],
            registration_data: { real_name: '李四星', student_id: '2026002' },
            medal: null,
            group: '打星组',
            starred: true,
            has_submitted: true,
            submission_count: 2,
          },
          // pending 队：无报名记录 -> 自动回退 team_name
          {
            rank: 2,
            team_id: 't3',
            team_name: '孤儿待判队',
            organization: '交大',
            num_solved: 0,
            total_time: 0,
            problems: [{ problem_id: 'pA', num_judged: 0, num_pending: 1, solved: false, time: 0, first_to_solve: false }],
            registration_data: {},
            medal: null,
            group: '外校组',
            starred: false,
            has_submitted: true,
            submission_count: 1,
          },
          // 仅 CE 队（num_judged=0, num_pending=0 但 has_submitted=true）
          {
            rank: 3,
            team_id: 't4',
            team_name: '仅CE队伍',
            organization: '东华',
            num_solved: 0,
            total_time: 0,
            problems: [{ problem_id: 'pA', num_judged: 0, num_pending: 0, solved: false, time: 0, first_to_solve: false }],
            registration_data: { 姓名: '王五CE' },
            medal: null,
            group: '本校组',
            starred: false,
            has_submitted: true,
            submission_count: 1,
          },
          // 0 提交队伍：应被过滤
          {
            rank: 4,
            team_id: 't5',
            team_name: '缺席零提交队',
            organization: '东华',
            num_solved: 0,
            total_time: 0,
            problems: [{ problem_id: 'pA', num_judged: 0, num_pending: 0, solved: false, time: 0, first_to_solve: false }],
            registration_data: { 姓名: '赵六缺席' },
            medal: null,
            group: '本校组',
            starred: false,
            has_submitted: false,
            submission_count: 0,
          },
        ],
      },
      source: 'oj_live',
      fetched_at: '2026-12-10T10:30:00+08:00',
      from_cache: false,
      stale_fallback: false,
      archived: false,
      has_pending: true,
      warning: null,
      auto_refresh: { enabled: true, interval_sec: 30, auto_stopped_reason: null, last_attempt_at: null, last_attempt_ok: true, last_error: null, delegated_to_live_tracker: false },
    }

    const refreshedScoreboard = {
      ...firstScoreboard,
      source: 'manual_refresh',
      scoreboard: {
        ...firstScoreboard.scoreboard,
        rows: [
          ...firstScoreboard.scoreboard.rows,
          {
            rank: 5,
            team_id: 't6',
            team_name: '新提交队',
            organization: '东华',
            num_solved: 1,
            total_time: 50,
            problems: [{ problem_id: 'pA', num_judged: 1, num_pending: 0, solved: true, time: 50, first_to_solve: false }],
            registration_data: { 姓名: '钱七新来' },
            medal: null,
            group: '本校组',
            starred: false,
            has_submitted: true,
            submission_count: 1,
          },
        ],
      },
    }

    const regRecords = [
      { id: 1, form_id: 100, source: 'dhu', data: { real_name: '张三', student_id: '2026001' } },
      { id: 2, form_id: 100, source: 'star', data: { real_name: '李四星', student_id: '2026002' } },
      { id: 3, form_id: 100, source: 'dhu', data: { real_name: '王五CE', student_id: '2026003' } },
      { id: 4, form_id: 100, source: 'dhu', data: { real_name: '赵六缺席', student_id: '2026004' } },
    ]

    const latestCalls: string[] = []
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/contests/') return jsonResp(contestsData)
      if (url === '/api/registrations/forms/100') return jsonResp(formData)
      if (url === '/api/registrations/forms/100/records') return jsonResp(regRecords)
      if (url.startsWith('/api/contests/10/scoreboard/latest')) {
        latestCalls.push(url)
        if (url.includes('refresh=true')) return jsonResp(refreshedScoreboard)
        return jsonResp(firstScoreboard)
      }
      return jsonResp({}, 404)
    })
    vi.stubGlobal('fetch', fetchMock)

    const router = makeRouter()
    await router.push('/lottery')
    await router.isReady()

    const w = mount(LotteryView, { global: { plugins: [router] }, attachTo: document.body })
    mounted.push(w)
    await flushPromises()

    const lottery = useLottery()
    lottery.setContestId('10')
    await flushPromises()

    // 自动选中「姓名」字段 real_name
    expect(lottery.state.nameField).toBe('real_name')
    // 默认「比赛榜单（有提交）」：含 AC(张三)、WA打星(李四星)、pending无报名回退(孤儿待判队)、仅CE(王五CE)，排除 0 提交(赵六缺席)
    expect(lottery.state.names).toEqual(['张三', '李四星', '孤儿待判队', '王五CE'])
    expect(w.text()).toContain('过滤 0 提交 1 队')

    const callCountAfterLoad = latestCalls.length

    // 1. 勾选「排除打星队」-> 实时过滤掉李四星，不重复发网络请求
    const checkbox = w.findComponent(Checkbox)
    checkbox.vm.$emit('update:modelValue', true)
    await flushPromises()
    expect(lottery.state.excludeStarred).toBe(true)
    expect(lottery.state.names).toEqual(['张三', '孤儿待判队', '王五CE'])
    expect(latestCalls.length).toBe(callCountAfterLoad)

    // 2. 切换「按组别筛选」为「本校组」-> 只留张三、王五CE
    const selects = w.findAllComponents(Select)
    const groupSelect = selects[selects.length - 1]
    groupSelect.vm.$emit('update:modelValue', '本校组')
    await flushPromises()
    expect(lottery.state.selectedGroup).toBe('本校组')
    expect(lottery.state.names).toEqual(['张三', '王五CE'])

    // 3. 抽一轮奖并落定，再手动点击「刷新榜单」-> 传 refresh=true，新增钱七新来，同时保留中奖记录与已抽去重
    lottery.setPrizeLabel('二等奖')
    lottery.setDrawCount(1)
    lottery.startDraw()
    lottery.completeDraw()
    expect(lottery.state.results).toHaveLength(1)
    const winnerBeforeRefresh = lottery.state.results[0].winners[0]
    expect(lottery.state.drawnNames.has(winnerBeforeRefresh)).toBe(true)

    const refreshBtn = w.findAll('button').find((b) => b.text().includes('刷新榜单'))
    expect(refreshBtn).toBeTruthy()
    await refreshBtn!.trigger('click')
    await flushPromises()

    expect(latestCalls[latestCalls.length - 1]).toContain('refresh=true')
    expect(lottery.state.names).toEqual(['张三', '王五CE', '钱七新来'])
    expect(lottery.state.results).toHaveLength(1)
    expect(lottery.state.results[0].winners).toEqual([winnerBeforeRefresh])
    expect(lottery.state.drawnNames.has(winnerBeforeRefresh)).toBe(true)
    expect(lottery.availableNames.value).not.toContain(winnerBeforeRefresh)
    expect(lottery.availableNames.value).toContain('钱七新来')

    // 4. 切换到「完整报名表」-> 加载全量报名记录（包含 0 提交的赵六缺席）
    const regModeBtn = w.findAll('button').find((b) => b.text().trim() === '完整报名表')
    expect(regModeBtn).toBeTruthy()
    await regModeBtn!.trigger('click')
    await flushPromises()
    expect(lottery.state.contestLoadMode).toBe('registration')
    expect(lottery.state.names).toEqual(['张三', '李四星', '王五CE', '赵六缺席'])
    expect(w.text()).toContain('已从完整报名表加载 4 人')
  })

  it('刷新后若旧选中组别消失，自动平滑复位为全部组别且不发空数组闪烁', async () => {
    const contestsData = [
      { id: 20, name: '组别变化赛', status: 'running', form_name: '表', registration_count: 2, created_at: '2026-12-01', form_id: 200, oj_config_id: 1, oj_contest_id: 'dj20', has_oj: true },
    ]
    const formData = { id: 200, name: '表', fields: [{ key: 'name', label: '姓名', type: 'text', required: true }] }

    const sbInitial = {
      scoreboard: {
        problems: [], contest_time: '1:00:00', state: {}, medal_config: null,
        rows: [
          { rank: 1, team_id: 'a', team_name: 'A', organization: '', num_solved: 1, total_time: 10, problems: [], registration_data: { 姓名: '甲' }, medal: null, group: '旧组A', starred: false, has_submitted: true, submission_count: 1 },
          { rank: 2, team_id: 'b', team_name: 'B', organization: '', num_solved: 1, total_time: 20, problems: [], registration_data: { 姓名: '乙' }, medal: null, group: '保留组B', starred: false, has_submitted: true, submission_count: 1 },
        ],
      },
      source: 'oj_live', fetched_at: '2026-12-10T10:00:00+08:00', from_cache: false, stale_fallback: false, archived: false, has_pending: false, warning: null,
      auto_refresh: { enabled: true, interval_sec: 30, auto_stopped_reason: null, last_attempt_at: null, last_attempt_ok: true, last_error: null, delegated_to_live_tracker: false },
    }

    const sbAfterRefresh = {
      ...sbInitial,
      source: 'manual_refresh',
      scoreboard: {
        ...sbInitial.scoreboard,
        rows: [
          // 「旧组A」已消失，只剩「保留组B」
          { rank: 1, team_id: 'b', team_name: 'B', organization: '', num_solved: 1, total_time: 20, problems: [], registration_data: { 姓名: '乙' }, medal: null, group: '保留组B', starred: false, has_submitted: true, submission_count: 1 },
        ],
      },
    }

    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/contests/') return jsonResp(contestsData)
      if (url === '/api/registrations/forms/200') return jsonResp(formData)
      if (url.includes('/scoreboard/latest?refresh=true')) return jsonResp(sbAfterRefresh)
      if (url.includes('/scoreboard/latest?refresh=false')) return jsonResp(sbInitial)
      return jsonResp({}, 404)
    }))

    const emittedNames: string[][] = []
    const emittedGroups: string[] = []
    const w = mount(LotterySettingsPanel, {
      props: {
        source: 'contest',
        contestId: '20',
        contestLoadMode: 'scoreboard',
        nameField: 'name',
        excludeStarred: false,
        selectedGroup: '旧组A',
        manualText: '',
        prizeLabel: '',
        allowRepeat: false,
        'onUpdate:names': (names: string[]) => emittedNames.push(names),
        'onUpdate:selectedGroup': async (g: string) => {
          emittedGroups.push(g)
          await w.setProps({ selectedGroup: g })
        },
      },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    expect(emittedNames[emittedNames.length - 1]).toEqual(['甲'])
    emittedNames.length = 0

    // 点击刷新榜单：旧组A 消失
    const refreshBtn = w.findAll('button').find((b) => b.text().includes('刷新榜单'))!
    await refreshBtn.trigger('click')
    await flushPromises()

    expect(emittedGroups).toContain('')
    expect(emittedNames.length).toBeGreaterThan(0)
    // 关键断言：全程绝不能发射空数组 [] 闪烁
    for (const batch of emittedNames) {
      expect(batch).not.toEqual([])
      expect(batch).toEqual(['乙'])
    }
  })

  it('离线降级（stale_fallback=true）展示警告与快照时间；无 OJ 非归档比赛提示并提供一键切回完整报名表', async () => {
    const contestsData = [
      { id: 31, name: '离线降级赛', status: 'running', form_name: 'F31', registration_count: 1, created_at: '2026-12-01', form_id: 301, oj_config_id: 1, oj_contest_id: 'dj31', has_oj: true },
      { id: 32, name: '纯线下无OJ赛', status: 'preparing', form_name: 'F32', registration_count: 2, created_at: '2026-12-01', form_id: 302, oj_config_id: null, oj_contest_id: null, has_oj: false },
    ]
    const form301 = { id: 301, name: 'F31', fields: [{ key: 'name', label: '姓名', type: 'text', required: true }] }
    const form302 = { id: 302, name: 'F32', fields: [{ key: 'name', label: '姓名', type: 'text', required: true }] }
    const records302 = [
      { id: 1, form_id: 302, source: 's', data: { name: '线下选手A' } },
      { id: 2, form_id: 302, source: 's', data: { name: '线下选手B' } },
    ]
    const staleResp = {
      scoreboard: {
        problems: [], contest_time: '3:00:00', state: {}, medal_config: null,
        rows: [
          { rank: 1, team_id: 'x1', team_name: '缓存队', organization: '', num_solved: 1, total_time: 10, problems: [], registration_data: { 姓名: '缓存选手' }, medal: null, has_submitted: true, submission_count: 1 },
        ],
      },
      source: 'auto_refresh',
      fetched_at: '2026-12-10T11:22:33+08:00',
      from_cache: true,
      stale_fallback: true,
      archived: false,
      has_pending: false,
      warning: '无法连接 OJ，当前显示本地缓存榜单（抓取于 2026-12-10T11:22:33+08:00）',
      auto_refresh: { enabled: true, interval_sec: 30, auto_stopped_reason: null, last_attempt_at: null, last_attempt_ok: false, last_error: '502', delegated_to_live_tracker: false },
    }

    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/contests/') return jsonResp(contestsData)
      if (url === '/api/registrations/forms/301') return jsonResp(form301)
      if (url === '/api/registrations/forms/302') return jsonResp(form302)
      if (url === '/api/registrations/forms/302/records') return jsonResp(records302)
      if (url.startsWith('/api/contests/31/scoreboard/latest')) return jsonResp(staleResp)
      return jsonResp({}, 404)
    }))

    const router = makeRouter()
    await router.push('/lottery')
    await router.isReady()
    const w = mount(LotteryView, { global: { plugins: [router] }, attachTo: document.body })
    mounted.push(w)
    await flushPromises()

    const lottery = useLottery()
    lottery.setContestId('31')
    await flushPromises()

    expect(w.text()).toContain('无法连接 OJ，当前显示本地缓存榜单')
    expect(w.text()).toContain('快照时间：')
    expect(w.text()).toContain('离线缓存（后台自动同步）')
    expect(lottery.state.names).toEqual(['缓存选手'])

    // 切到无 OJ 比赛 -> 明确提示暂无榜单并提供一键切回「完整报名表」按钮
    lottery.setContestId('32')
    await flushPromises()
    expect(w.text()).toContain('该比赛未关联 OJ，暂无榜单数据')
    expect(lottery.state.names).toEqual([])

    const switchBtn = w.findAll('button').find((b) => b.text().includes('切换为完整报名表'))
    expect(switchBtn).toBeTruthy()
    await switchBtn!.trigger('click')
    await flushPromises()

    expect(lottery.state.contestLoadMode).toBe('registration')
    expect(lottery.state.names).toEqual(['线下选手A', '线下选手B'])
  })

  it('快速连续切换比赛时竞态保护：慢响应绝不覆盖新比赛奖池', async () => {
    const contestsData = [
      { id: 41, name: '慢响应比赛A', status: 'running', form_name: 'FA', registration_count: 1, created_at: '2026-12-01', form_id: 401, oj_config_id: 1, oj_contest_id: 'dj41', has_oj: true },
      { id: 42, name: '快响应比赛B', status: 'running', form_name: 'FB', registration_count: 1, created_at: '2026-12-01', form_id: 402, oj_config_id: 1, oj_contest_id: 'dj42', has_oj: true },
    ]
    const formA = { id: 401, name: 'FA', fields: [{ key: 'name', label: '姓名', type: 'text', required: true }] }
    const formB = { id: 402, name: 'FB', fields: [{ key: 'name', label: '姓名', type: 'text', required: true }] }

    let resolveSlowA!: (resp: Response) => void
    const slowAPromise = new Promise<Response>((resolve) => {
      resolveSlowA = resolve
    })

    const sbA = {
      scoreboard: {
        problems: [], contest_time: '1:00:00', state: {}, medal_config: null,
        rows: [{ rank: 1, team_id: 'a1', team_name: 'A队', organization: '', num_solved: 1, total_time: 10, problems: [], registration_data: { 姓名: '慢比赛选手A' }, medal: null, has_submitted: true, submission_count: 1 }],
      },
      source: 'oj_live', fetched_at: '2026-12-10T10:00:00+08:00', from_cache: false, stale_fallback: false, archived: false, has_pending: false, warning: null,
      auto_refresh: { enabled: true, interval_sec: 30, auto_stopped_reason: null, last_attempt_at: null, last_attempt_ok: true, last_error: null, delegated_to_live_tracker: false },
    }
    const sbB = {
      scoreboard: {
        problems: [], contest_time: '1:00:00', state: {}, medal_config: null,
        rows: [{ rank: 1, team_id: 'b1', team_name: 'B队', organization: '', num_solved: 1, total_time: 10, problems: [], registration_data: { 姓名: '快比赛选手B' }, medal: null, has_submitted: true, submission_count: 1 }],
      },
      source: 'oj_live', fetched_at: '2026-12-10T10:05:00+08:00', from_cache: false, stale_fallback: false, archived: false, has_pending: false, warning: null,
      auto_refresh: { enabled: true, interval_sec: 30, auto_stopped_reason: null, last_attempt_at: null, last_attempt_ok: true, last_error: null, delegated_to_live_tracker: false },
    }

    vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/contests/') return Promise.resolve(jsonResp(contestsData))
      if (url === '/api/registrations/forms/401') return Promise.resolve(jsonResp(formA))
      if (url === '/api/registrations/forms/402') return Promise.resolve(jsonResp(formB))
      if (url.startsWith('/api/contests/41/scoreboard/latest')) return slowAPromise
      if (url.startsWith('/api/contests/42/scoreboard/latest')) return Promise.resolve(jsonResp(sbB))
      return Promise.resolve(jsonResp({}, 404))
    }))

    const router = makeRouter()
    await router.push('/lottery')
    await router.isReady()
    const w = mount(LotteryView, { global: { plugins: [router] }, attachTo: document.body })
    mounted.push(w)
    await flushPromises()

    const lottery = useLottery()
    // 先选慢比赛 A
    lottery.setContestId('41')
    await Promise.resolve()
    // 紧接着立即切到快比赛 B
    lottery.setContestId('42')
    await flushPromises()

    expect(lottery.state.names).toEqual(['快比赛选手B'])

    // 此时慢比赛 A 姗姗来迟
    resolveSlowA(jsonResp(sbA))
    await flushPromises()

    // 绝不被 A 的旧响应覆盖
    expect(lottery.state.contestId).toBe('42')
    expect(lottery.state.names).toEqual(['快比赛选手B'])
  })

  it('LotterySettingsPanel：加载的榜单快照来源为 rollcall_sync（常规缓存与离线降级态）时显示「滚榜同步」，绝不露出英文键', async () => {
    const contestsData = [
      {
        id: 51,
        name: '2026 滚榜写穿常规赛',
        status: 'running',
        form_name: 'F51',
        registration_count: 1,
        created_at: '2026-12-01',
        form_id: 501,
        oj_config_id: 1,
        oj_contest_id: 'dj51',
        has_oj: true,
      },
      {
        id: 52,
        name: '2026 滚榜写穿降级赛',
        status: 'running',
        form_name: 'F52',
        registration_count: 1,
        created_at: '2026-12-01',
        form_id: 502,
        oj_config_id: 1,
        oj_contest_id: 'dj52',
        has_oj: true,
      },
    ]
    const form501 = { id: 501, name: 'F51', fields: [{ key: 'name', label: '姓名', type: 'text', required: true }] }
    const form502 = { id: 502, name: 'F52', fields: [{ key: 'name', label: '姓名', type: 'text', required: true }] }

    const cachedRollcallResp = {
      scoreboard: {
        problems: [],
        contest_time: '4:00:00',
        state: {},
        medal_config: null,
        rows: [
          {
            rank: 1,
            team_id: 'r1',
            team_name: '滚榜同步一队',
            organization: '东华大学',
            num_solved: 3,
            total_time: 120,
            problems: [],
            registration_data: { 姓名: '周八' },
            medal: 'gold',
            has_submitted: true,
            submission_count: 3,
          },
        ],
      },
      source: 'rollcall_sync',
      fetched_at: '2026-12-10T14:25:00+08:00',
      from_cache: true,
      stale_fallback: false,
      archived: false,
      has_pending: false,
      warning: null,
      auto_refresh: {
        enabled: true,
        interval_sec: 30,
        auto_stopped_reason: null,
        last_attempt_at: null,
        last_attempt_ok: true,
        last_error: null,
        delegated_to_live_tracker: false,
      },
    }

    const staleRollcallResp = {
      ...cachedRollcallResp,
      stale_fallback: true,
      warning: '无法连接 OJ，当前显示本地缓存榜单',
    }

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/contests/') return jsonResp(contestsData)
        if (url === '/api/registrations/forms/501') return jsonResp(form501)
        if (url === '/api/registrations/forms/502') return jsonResp(form502)
        if (url.startsWith('/api/contests/51/scoreboard/latest')) return jsonResp(cachedRollcallResp)
        if (url.startsWith('/api/contests/52/scoreboard/latest')) return jsonResp(staleRollcallResp)
        return jsonResp({}, 404)
      }),
    )

    const emittedNames: string[][] = []
    const w = mount(LotterySettingsPanel, {
      props: {
        source: 'contest',
        contestId: '51',
        contestLoadMode: 'scoreboard',
        nameField: 'name',
        excludeStarred: false,
        selectedGroup: '',
        manualText: '',
        prizeLabel: '',
        allowRepeat: false,
        'onUpdate:names': (names: string[]) => emittedNames.push(names),
      },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    expect(emittedNames[emittedNames.length - 1]).toEqual(['周八'])
    expect(w.text()).toContain('来源：本地缓存（滚榜同步）')
    expect(w.text()).not.toContain('rollcall_sync')
    expect(w.html()).not.toContain('rollcall_sync')

    // 切换到离线降级态（stale_fallback=true）的 rollcall_sync 快照
    await w.setProps({ contestId: '52' })
    await flushPromises()

    expect(w.text()).toContain('来源：离线缓存（滚榜同步）')
    expect(w.text()).not.toContain('rollcall_sync')
    expect(w.html()).not.toContain('rollcall_sync')
  })
})
