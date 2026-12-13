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

import MedalConfigPanel from '@/components/contests/scoreboard/MedalConfigPanel.vue'
import ScoreboardTab from '@/components/contests/scoreboard/ScoreboardTab.vue'
import PlatformRollcallRulePanel from '@/components/rollcall/PlatformRollcallRulePanel.vue'
import { Input } from '@/components/ui/input'
import { Select } from '@/components/ui/select'
import type { PlatformRollcallMeta } from '@/api/rollcall'
import type { Contest, MedalConfig, ScoreboardData } from '@/types/contest'

const mounted: VueWrapper[] = []

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function makeMultiGroupContest(overrides: Partial<Contest> = {}): Contest {
  return {
    id: 88,
    name: '2026 东华大学新生赛',
    prefix: 'DHU26',
    status: 'finished',
    form_id: 20,
    oj_config_id: 1,
    oj_contest_id: 'dj88',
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
    medal_config: null,
    room_ids: [],
    group_mappings: [
      { id: 1, group_name: '镜月启航', room_ids: [1] },
      { id: 2, group_name: '云霄折桂', room_ids: [2] },
      { id: 3, group_name: '特邀打星', room_ids: [2] },
    ],
    registration_count: 100,
    assigned_count: 100,
    account_count: 100,
    created_at: '2026-12-01T00:00:00Z',
    updated_at: '2026-12-01T00:00:00Z',
    ...overrides,
  }
}

function makeSampleScoreboard(medalConfig: MedalConfig | null): ScoreboardData {
  return {
    problems: [{ id: 'A', label: 'A', name: 'Alpha' }],
    contest_time: '5:00:00',
    state: { ended: '2026-12-10T14:00:00+08:00' },
    medal_config: medalConfig,
    rows: [
      {
        rank: 1,
        team_id: 'y1',
        team_name: '云霄一队',
        organization: '东华大学',
        num_solved: 5,
        total_time: 120,
        problems: [],
        registration_data: {},
        group: '云霄折桂',
        starred: false,
        medal: 'gold',
        has_submitted: true,
        submission_count: 5,
      },
      {
        rank: 2,
        team_id: 'j1',
        team_name: '镜月一队',
        organization: '东华大学',
        num_solved: 2,
        total_time: 200,
        problems: [],
        registration_data: {},
        group: '镜月启航',
        starred: false,
        medal: 'gold',
        has_submitted: true,
        submission_count: 2,
      },
    ],
  }
}

function makePlatformRollcallMeta(overrides: Partial<PlatformRollcallMeta> = {}): PlatformRollcallMeta {
  return {
    contest_id: 88,
    contest_name: '2026 东华大学新生赛',
    contest_status: 'running',
    has_oj: true,
    oj_config_id: 1,
    oj_config_name: '校内 DOMjudge',
    oj_contest_id: 'dj88',
    has_snapshot: true,
    source: 'oj_sync',
    saved_at: '2026-12-10T12:00:00+08:00',
    team_count: 110,
    problem_count: 10,
    pending_count: 25,
    pending_judgements: 0,
    freeze_enabled: true,
    freeze_minutes: 60,
    default_freeze_minutes: 60,
    auto_refresh_enabled: true,
    auto_refresh_interval_sec: 30,
    auto_stopped_reason: null,
    last_success_at: '2026-12-10T12:00:00+08:00',
    last_attempt_at: '2026-12-10T12:00:00+08:00',
    last_attempt_ok: true,
    last_error: null,
    data_revision: 1,
    has_raw_feed: true,
    has_rule_override: false,
    rule_override: null,
    default_rule_summary: {
      freeze_minutes: 60,
      medal_config: {
        mode: 'percent',
        gold: 10,
        silver: 20,
        bronze: 30,
        groups: {
          镜月启航: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
          云霄折桂: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
        },
      },
      groups: [
        { id: 'g-jy', name: '镜月启航', role: 'official', team_count: 50, starred: false },
        { id: 'g-yx', name: '云霄折桂', role: 'official', team_count: 50, starred: false },
        { id: 'g-star', name: '特邀打星', role: 'starred', team_count: 10, starred: true },
      ],
    },
    ...overrides,
  }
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

describe('MedalConfigPanel：防漏组、剔除打星组 key、非负整型钳制与全打星兜底', () => {
  it('多正式组（含打星组）且初始 medalConfig 无 groups 时，改任一组输入框或切换 mode 均补齐全部非打星正式组并剔除打星 key', async () => {
    const dirtyInitialConfig: MedalConfig = {
      mode: 'percent',
      gold: 10,
      silver: 20,
      bronze: 30,
      // 模拟历史或脏数据里仅混入打星组 key、漏掉两个正式组
      groups: {
        特邀打星: { gold: 99, gold_max: 0, silver: 0, silver_max: 0, bronze: 0, bronze_max: 0 },
      },
    }

    const w = mount(MedalConfigPanel, {
      props: {
        medalConfig: dirtyInitialConfig,
        isSaving: false,
        medalStats: null,
        contestGroups: ['镜月启航', '云霄折桂', '特邀打星'],
        starredGroups: ['特邀打星'],
      },
    })
    mounted.push(w)

    // 表格应为两个正式组各渲染 6 个输入框，打星组 0 个输入框
    const rows = w.findAll('tbody tr')
    expect(rows).toHaveLength(3)
    expect(rows[0]!.findAll('input')).toHaveLength(6)
    expect(rows[1]!.findAll('input')).toHaveLength(6)
    expect(rows[2]!.findAll('input')).toHaveLength(0)

    // 1. 仅修改「镜月启航」的金牌比例为 15 -> emit('change') 必须补齐「镜月启航」与「云霄折桂」并剔除「特邀打星」
    const jyGoldInput = rows[0]!.findAllComponents(Input)[0]!
    jyGoldInput.vm.$emit('update:modelValue', '15')
    await flushPromises()

    const emitted1 = w.emitted('change')?.[0]?.[0] as MedalConfig
    expect(emitted1).toEqual({
      mode: 'percent',
      gold: 10,
      silver: 20,
      bronze: 30,
      groups: {
        镜月启航: { gold: 15, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
        云霄折桂: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
      },
    })
    expect(emitted1.groups).not.toHaveProperty('特邀打星')

    // 2. 在初始无 groups 状态下切换 mode 为 count -> 同样必须带完整非打星正式组 groups（不含打星组）
    await w.setProps({
      medalConfig: { mode: 'percent', gold: 10, silver: 20, bronze: 30 },
    })
    const modeSelect = w.findComponent(Select)
    modeSelect.vm.$emit('update:modelValue', 'count')
    await flushPromises()

    const emitted2 = w.emitted('change')?.[1]?.[0] as MedalConfig
    expect(emitted2).toEqual({
      mode: 'count',
      gold: 10,
      silver: 20,
      bronze: 30,
      groups: {
        镜月启航: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
        云霄折桂: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
      },
    })
    expect(emitted2.groups).not.toHaveProperty('特邀打星')
  })

  it('对负数、小数、NaN 输入均钳制为非负整数', async () => {
    const w = mount(MedalConfigPanel, {
      props: {
        medalConfig: { mode: 'percent', gold: 10, silver: 20, bronze: 30 },
        isSaving: false,
        medalStats: null,
        contestGroups: ['镜月启航', '云霄折桂'],
        starredGroups: [],
      },
    })
    mounted.push(w)

    const jyInputs = w.findAll('tbody tr')[0]!.findAllComponents(Input)
    // 负数 -> 0
    jyInputs[0]!.vm.$emit('update:modelValue', '-8')
    // 小数 -> 截断为整数 12
    jyInputs[1]!.vm.$emit('update:modelValue', '12.9')
    // 非法非数字（NaN）-> 0
    jyInputs[2]!.vm.$emit('update:modelValue', 'abc')
    await flushPromises()

    const changes = (w.emitted('change') ?? []).map((args) => args[0] as MedalConfig)
    expect(changes).toHaveLength(3)
    expect(changes[0]!.groups!['镜月启航']!.gold).toBe(0)
    expect(changes[1]!.groups!['镜月启航']!.gold_max).toBe(12)
    expect(changes[2]!.groups!['镜月启航']!.silver).toBe(0)
  })

  it('当全部组均为打星组（无正式组）时，不隐藏全局输入框且不产生 groups 字段', async () => {
    const w = mount(MedalConfigPanel, {
      props: {
        medalConfig: { mode: 'percent', gold: 10, silver: 20, bronze: 30 },
        isSaving: false,
        medalStats: null,
        contestGroups: ['特邀打星', '高年级打星'],
        starredGroups: ['特邀打星', '高年级打星'],
      },
    })
    mounted.push(w)

    // 不渲染分组表格，保留 3 个全局金/银/铜输入框
    expect(w.find('table').exists()).toBe(false)
    const inputs = w.findAllComponents(Input)
    expect(inputs).toHaveLength(3)
    expect(w.text()).toContain('金奖 (%)')
    expect(w.text()).toContain('银奖 (%)')
    expect(w.text()).toContain('铜奖 (%)')

    inputs[0]!.vm.$emit('update:modelValue', '15.7')
    await flushPromises()
    const emitted = w.emitted('change')?.[0]?.[0] as MedalConfig
    expect(emitted).toEqual({ mode: 'percent', gold: 15, silver: 20, bronze: 30 })
    expect(emitted.groups).toBeUndefined()
  })
})

describe('ScoreboardTab：未改直接保存/导出补齐分组、保存回写与 emit(updated)、干净态同步与脏态保护', () => {
  it('contest.medal_config === null 时，不改输入框直接点「保存配置」或「导出 Excel」均带完整非打星正式组 groups（不含打星组），并回写且 emit updated', async () => {
    const putMedalPayloads: MedalConfig[] = []
    const exportPayloads: Array<{ medal_config: MedalConfig }> = []
    const serverReturnedConfig: MedalConfig = {
      mode: 'percent',
      gold: 10,
      silver: 20,
      bronze: 30,
      groups: {
        镜月启航: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
        云霄折桂: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
      },
    }

    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock-excel')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        if (url === '/api/registrations/forms/20') {
          return jsonResp({
            id: 20,
            name: '新生赛报名表',
            fields: [],
            source_groups: { s1: '镜月启航', s2: '云霄折桂', s3: '特邀打星' },
            starred_groups: ['特邀打星'],
          })
        }
        if (url === '/api/contests/88/resolver/status') return jsonResp({ running: false })
        if (url === '/api/contests/88/scoreboard/cache') {
          return jsonResp({
            has_draft: false,
            has_last_good: false,
            current_default: 'none',
            draft: null,
            last_good: null,
            scoreboard: null,
            latest_store: { exists: true, fetched_at: '2026-12-10T14:00:00+08:00', source: 'auto_refresh', has_pending: false },
          })
        }
        if (url.startsWith('/api/contests/88/scoreboard/latest')) {
          // 刻意让初始返回不带 medal_config，测试纯前端兜底补齐
          return jsonResp({
            scoreboard: makeSampleScoreboard(null),
            source: 'auto_refresh',
            fetched_at: '2026-12-10T14:00:00+08:00',
            from_cache: true,
            stale_fallback: false,
            archived: false,
            has_pending: false,
            warning: null,
          })
        }
        if (url === '/api/contests/88/medal-config' && method === 'PUT') {
          const body = JSON.parse(String(init?.body)) as MedalConfig
          putMedalPayloads.push(body)
          return jsonResp({ ok: true, medal_config: serverReturnedConfig })
        }
        if (url === '/api/contests/88/scoreboard/fetch' && method === 'POST') {
          return jsonResp({
            source: 'draft',
            scoreboard: makeSampleScoreboard(serverReturnedConfig),
            warnings: [],
          })
        }
        if (url === '/api/contests/88/scoreboard/export' && method === 'POST') {
          const body = JSON.parse(String(init?.body)) as { medal_config: MedalConfig }
          exportPayloads.push(body)
          return new Response(new Blob(['xlsx']), {
            status: 200,
            headers: { 'Content-Type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' },
          })
        }
        return jsonResp({}, 404)
      }),
    )

    const w = mount(ScoreboardTab, {
      props: { contestId: 88, contest: makeMultiGroupContest({ medal_config: null }) },
      attachTo: document.body,
      global: {
        stubs: {
          RollcallSnapshotPanel: { template: '<div data-stub="rollcall" />' },
          LiveControlPanel: { template: '<div data-stub="live-control" />' },
          ScoreboardTable: { template: '<div data-stub="table" />' },
        },
      },
    })
    mounted.push(w)
    await flushPromises()

    // 1. 不修改任何输入框，直接点击「导出 Excel」
    const exportBtn = w.findAll('button').find((b) => b.text().includes('导出 Excel'))!
    await exportBtn.trigger('click')
    await flushPromises()

    expect(exportPayloads).toHaveLength(1)
    expect(exportPayloads[0]!.medal_config).toEqual(serverReturnedConfig)
    expect(exportPayloads[0]!.medal_config.groups).not.toHaveProperty('特邀打星')
    expect(toastError).not.toHaveBeenCalled()
    expect(toastSuccess).toHaveBeenCalledWith('榜单导出成功')

    // 2. 不修改任何输入框，直接点击「保存配置」
    const saveBtn = w.findAll('button').find((b) => b.text().trim() === '保存配置')!
    await saveBtn.trigger('click')
    await flushPromises()

    expect(putMedalPayloads).toHaveLength(1)
    expect(putMedalPayloads[0]).toEqual(serverReturnedConfig)
    expect(putMedalPayloads[0]!.groups).not.toHaveProperty('特邀打星')

    // 保存后触发 emit('updated') 并回写本地 MedalConfigPanel 的 medalConfig
    expect(w.emitted('updated')).toHaveLength(1)
    const panel = w.findComponent(MedalConfigPanel)
    expect(panel.props('medalConfig')).toEqual(serverReturnedConfig)
  })

  it('未脏态自动同步后端返回的 medal_config，脏态绝不覆盖用户输入，保存后恢复同步', async () => {
    const initialBackendCfg: MedalConfig = {
      mode: 'percent',
      gold: 10,
      silver: 20,
      bronze: 30,
      groups: {
        镜月启航: { gold: 12, gold_max: 0, silver: 22, silver_max: 0, bronze: 32, bronze_max: 0 },
        云霄折桂: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
      },
    }
    const updatedBackendCfg: MedalConfig = {
      mode: 'count',
      gold: 5,
      silver: 10,
      bronze: 15,
      groups: {
        镜月启航: { gold: 3, gold_max: 0, silver: 6, silver_max: 0, bronze: 9, bronze_max: 0 },
        云霄折桂: { gold: 4, gold_max: 0, silver: 8, silver_max: 0, bronze: 12, bronze_max: 0 },
      },
    }

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        if (url === '/api/registrations/forms/20') {
          return jsonResp({
            id: 20,
            name: '报名表',
            fields: [],
            source_groups: { s1: '镜月启航', s2: '云霄折桂', s3: '特邀打星' },
            starred_groups: ['特邀打星'],
          })
        }
        if (url === '/api/contests/88/resolver/status') return jsonResp({ running: false })
        if (url === '/api/contests/88/scoreboard/cache') {
          return jsonResp({
            has_draft: true,
            has_last_good: false,
            current_default: 'draft',
            draft: { created_at: '2026-12-10T12:00:00+08:00' },
            last_good: null,
            scoreboard: makeSampleScoreboard(initialBackendCfg),
            latest_store: null,
          })
        }
        if (url === '/api/contests/88/medal-config' && method === 'PUT') {
          const body = JSON.parse(String(init?.body)) as MedalConfig
          return jsonResp({ ok: true, medal_config: body })
        }
        if (url === '/api/contests/88/scoreboard/fetch' && method === 'POST') {
          return jsonResp({
            source: 'draft',
            scoreboard: makeSampleScoreboard(updatedBackendCfg),
            warnings: [],
          })
        }
        return jsonResp({}, 404)
      }),
    )

    const contest = makeMultiGroupContest({ medal_config: null })
    const w = mount(ScoreboardTab, {
      props: { contestId: 88, contest },
      attachTo: document.body,
      global: {
        stubs: {
          RollcallSnapshotPanel: { template: '<div data-stub="rollcall" />' },
          LiveControlPanel: { template: '<div data-stub="live-control" />' },
          ScoreboardTable: { template: '<div data-stub="table" />' },
        },
      },
    })
    mounted.push(w)
    await flushPromises()

    const panel = w.findComponent(MedalConfigPanel)
    // 1. 未脏态挂载：自动同步缓存榜单返回的 initialBackendCfg
    expect(panel.props('medalConfig')).toEqual(initialBackendCfg)

    // 2. 用户修改「镜月启航」金牌为 18 -> 进入脏态
    const jyGoldInput = panel.findAll('tbody tr')[0]!.findAllComponents(Input)[0]!
    jyGoldInput.vm.$emit('update:modelValue', '18')
    await flushPromises()
    expect(panel.props('medalConfig').groups!['镜月启航']!.gold).toBe(18)

    // 3. 此时父组件 props.contest.medal_config 发生变化 -> 脏态下绝不覆盖用户输入
    await w.setProps({
      contest: makeMultiGroupContest({ medal_config: updatedBackendCfg }),
    })
    await flushPromises()
    expect(panel.props('medalConfig').groups!['镜月启航']!.gold).toBe(18)
    expect(panel.props('medalConfig').mode).toBe('percent')

    // 4. 点击保存后清空脏态 -> 随后 handleFetch 返回 updatedBackendCfg 应重新恢复自动同步
    const saveBtn = w.findAll('button').find((b) => b.text().trim() === '保存配置')!
    await saveBtn.trigger('click')
    await flushPromises()
    expect(panel.props('medalConfig')).toEqual(updatedBackendCfg)
  })
})

describe('PlatformRollcallRulePanel：初始化同步多组规则不误触发 dirty', () => {
  it('初始化同步多组规则（含缺省补齐 groupMedals）后保持非脏态，后台轮询递增 data_revision 时静默同步不弹未保存提示', async () => {
    // 构造一个最容易误触发 dirty 的场景：
    // default_rule_summary.groups 有 2 个正式组 + 1 个打星组，而 medal_config.groups 仅配置了其中 1 组（触发 effectiveAwardGroups watcher 补齐另一组）
    const metaV1 = makePlatformRollcallMeta({
      contest_id: 88,
      contest_name: '2026 东华新生赛 v1',
      data_revision: 1,
      freeze_minutes: 60,
      default_rule_summary: {
        freeze_minutes: 60,
        medal_config: {
          mode: 'percent',
          gold: 10,
          silver: 20,
          bronze: 30,
          groups: {
            镜月启航: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
          },
        },
        groups: [
          { id: 'g-jy', name: '镜月启航', role: 'official', team_count: 50, starred: false },
          { id: 'g-yx', name: '云霄折桂', role: 'official', team_count: 50, starred: false },
          { id: 'g-star', name: '特邀打星', role: 'starred', team_count: 10, starred: true },
        ],
      },
    })

    const w = mount(PlatformRollcallRulePanel, {
      props: { meta: metaV1 },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 确认两组均已渲染且未提示 pendingRemoteUpdate
    expect(w.text()).toContain('镜月启航')
    expect(w.text()).toContain('云霄折桂')
    expect(w.text()).not.toContain('当前正在编辑的表单已保留未被覆盖')

    // 后台轮询递增 data_revision: 1 -> 2（并变更比赛名与封榜时长为 45 分钟）
    // 如果初始化误触发了 dirty=true，此处会错误弹出「当前正在编辑的表单已保留未被覆盖」且拒绝更新标题！
    const metaV2 = makePlatformRollcallMeta({
      contest_id: 88,
      contest_name: '2026 东华新生赛 v2',
      data_revision: 2,
      freeze_minutes: 45,
      default_freeze_minutes: 45,
    })
    await w.setProps({ meta: metaV2 })
    await flushPromises()

    expect(w.text()).not.toContain('当前正在编辑的表单已保留未被覆盖')
    const titleInput = w.find('input[placeholder="留空则沿用平台比赛名称"]').element as HTMLInputElement
    expect(titleInput.value).toBe('2026 东华新生赛 v2')

    // 对比验证：用户真正修改输入框进入 dirty 后，再递增 data_revision: 2 -> 3 必须保护用户输入并展示温和提示条
    const titleComp = w.findAllComponents(Input).find((c) => c.props('placeholder') === '留空则沿用平台比赛名称')!
    titleComp.vm.$emit('update:modelValue', '现场手改标题')
    await flushPromises()

    const metaV3 = makePlatformRollcallMeta({
      contest_id: 88,
      contest_name: '2026 东华新生赛 v3',
      data_revision: 3,
    })
    await w.setProps({ meta: metaV3 })
    await flushPromises()

    expect(w.text()).toContain('当前正在编辑的表单已保留未被覆盖')
    expect((w.find('input[placeholder="留空则沿用平台比赛名称"]').element as HTMLInputElement).value).toBe('现场手改标题')
  })
})

describe('Code Review 修复专项回归：显式全局保护、单正式组对齐、归档态导出与评奖范围切换', () => {
  it('MedalConfigPanel：切换「评奖范围（按组独立评奖 ↔ 全场统一评奖）」正确增删 groups 并剔除打星组', async () => {
    const w = mount(MedalConfigPanel, {
      props: {
        medalConfig: {
          mode: 'percent',
          gold: 10,
          silver: 20,
          bronze: 30,
          groups: {
            镜月启航: { gold: 15, gold_max: 0, silver: 25, silver_max: 0, bronze: 35, bronze_max: 0 },
            云霄折桂: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
          },
        },
        isSaving: false,
        medalStats: null,
        contestGroups: ['镜月启航', '云霄折桂', '特邀打星'],
        starredGroups: ['特邀打星'],
        explicitGlobal: false,
      },
    })
    mounted.push(w)

    const selects = w.findAllComponents(Select)
    expect(selects).toHaveLength(2)
    const scopeSelect = selects[1]!
    expect(scopeSelect.props('modelValue')).toBe('grouped')
    expect(w.find('table').exists()).toBe(true)

    // 1. 切为「全场统一评奖」-> emit('change') 删除 groups 字段，保留全局配额
    scopeSelect.vm.$emit('update:modelValue', 'global')
    await flushPromises()
    const toGlobal = w.emitted('change')?.[0]?.[0] as MedalConfig
    expect(toGlobal).toEqual({ mode: 'percent', gold: 10, silver: 20, bronze: 30 })
    expect(toGlobal.groups).toBeUndefined()

    // 2. 传入 explicitGlobal=true 且无 groups -> 展示全局输入框，再切回「按组独立评奖」补齐全部非打星正式组
    await w.setProps({
      medalConfig: toGlobal,
      explicitGlobal: true,
    })
    await flushPromises()
    expect(w.find('table').exists()).toBe(false)
    expect(w.findAllComponents(Select)[1]!.props('modelValue')).toBe('global')

    w.findAllComponents(Select)[1]!.vm.$emit('update:modelValue', 'grouped')
    await flushPromises()
    const toGrouped = w.emitted('change')?.[1]?.[0] as MedalConfig
    expect(toGrouped).toEqual({
      mode: 'percent',
      gold: 10,
      silver: 20,
      bronze: 30,
      groups: {
        镜月启航: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
        云霄折桂: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
      },
    })
    expect(toGrouped.groups).not.toHaveProperty('特邀打星')
  })

  it('ScoreboardTab：多正式组 + 显式全局配置（15/25/35 与全 0 count 0/0/0）直接点「导出 Excel」和「保存配置」绝不注入 groups', async () => {
    const cases: MedalConfig[] = [
      { mode: 'percent', gold: 15, silver: 25, bronze: 35 },
      { mode: 'count', gold: 0, silver: 0, bronze: 0 },
    ]

    for (const explicitCfg of cases) {
      const putPayloads: MedalConfig[] = []
      const exportPayloads: Array<{ medal_config: MedalConfig }> = []

      vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock-excel')
      vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
      vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

      vi.stubGlobal(
        'fetch',
        vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
          const url = String(input)
          const method = init?.method ?? 'GET'
          if (url === '/api/registrations/forms/20') {
            return jsonResp({
              id: 20,
              name: '新生赛报名表',
              fields: [],
              source_groups: { s1: '镜月启航', s2: '云霄折桂', s3: '特邀打星' },
              starred_groups: ['特邀打星'],
            })
          }
          if (url === '/api/contests/88/resolver/status') return jsonResp({ running: false })
          if (url === '/api/contests/88/scoreboard/cache') {
            return jsonResp({
              has_draft: true,
              has_last_good: false,
              current_default: 'draft',
              draft: { created_at: '2026-12-10T14:00:00+08:00' },
              last_good: null,
              scoreboard: makeSampleScoreboard(explicitCfg),
              latest_store: null,
            })
          }
          if (url === '/api/contests/88/medal-config' && method === 'PUT') {
            const body = JSON.parse(String(init?.body)) as MedalConfig
            putPayloads.push(body)
            return jsonResp({ ok: true, medal_config: body })
          }
          if (url === '/api/contests/88/scoreboard/fetch' && method === 'POST') {
            return jsonResp({
              source: 'draft',
              scoreboard: makeSampleScoreboard(explicitCfg),
              warnings: [],
            })
          }
          if (url === '/api/contests/88/scoreboard/export' && method === 'POST') {
            const body = JSON.parse(String(init?.body)) as { medal_config: MedalConfig }
            exportPayloads.push(body)
            return new Response(new Blob(['xlsx']), {
              status: 200,
              headers: { 'Content-Type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' },
            })
          }
          return jsonResp({}, 404)
        }),
      )

      const w = mount(ScoreboardTab, {
        props: { contestId: 88, contest: makeMultiGroupContest({ medal_config: explicitCfg }) },
        attachTo: document.body,
        global: {
          stubs: {
            RollcallSnapshotPanel: { template: '<div data-stub="rollcall" />' },
            LiveControlPanel: { template: '<div data-stub="live-control" />' },
            ScoreboardTable: { template: '<div data-stub="table" />' },
          },
        },
      })
      mounted.push(w)
      await flushPromises()

      // 展示全局输入框而非分组表格
      const panel = w.findComponent(MedalConfigPanel)
      expect(panel.props('explicitGlobal')).toBe(true)
      expect(panel.find('table').exists()).toBe(false)

      // 直接点击「导出 Excel」-> 绝不注入 groups
      const exportBtn = w.findAll('button').find((b) => b.text().includes('导出 Excel'))!
      await exportBtn.trigger('click')
      await flushPromises()
      expect(exportPayloads).toHaveLength(1)
      expect(exportPayloads[0]!.medal_config).toEqual(explicitCfg)
      expect(exportPayloads[0]!.medal_config.groups).toBeUndefined()

      // 直接点击「保存配置」-> 绝不注入 groups
      const saveBtn = w.findAll('button').find((b) => b.text().trim() === '保存配置')!
      await saveBtn.trigger('click')
      await flushPromises()
      expect(putPayloads).toHaveLength(1)
      expect(putPayloads[0]).toEqual(explicitCfg)
      expect(putPayloads[0]!.groups).toBeUndefined()

      w.unmount()
    }
  })

  it('ScoreboardTab：1 正式组 + 1 打星组且 contest.medal_config === null 时默认全局（与 MedalPolicy 对齐），并可显式切换为按组评奖', async () => {
    const putPayloads: MedalConfig[] = []
    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        if (url === '/api/registrations/forms/20') {
          return jsonResp({
            id: 20,
            name: '单轨含打星报名表',
            fields: [],
            source_groups: { s1: '镜月启航', s2: '特邀打星' },
            starred_groups: ['特邀打星'],
          })
        }
        if (url === '/api/contests/88/resolver/status') return jsonResp({ running: false })
        if (url === '/api/contests/88/scoreboard/cache') {
          return jsonResp({
            has_draft: false,
            has_last_good: false,
            current_default: 'none',
            draft: null,
            last_good: null,
            scoreboard: null,
            latest_store: null,
          })
        }
        if (url === '/api/contests/88/medal-config' && method === 'PUT') {
          const body = JSON.parse(String(init?.body)) as MedalConfig
          putPayloads.push(body)
          return jsonResp({ ok: true, medal_config: body })
        }
        return jsonResp({}, 404)
      }),
    )

    const singleOfficialContest = makeMultiGroupContest({
      medal_config: null,
      group_mappings: [
        { id: 1, group_name: '镜月启航', room_ids: [1] },
        { id: 2, group_name: '特邀打星', room_ids: [1] },
      ],
    })

    const w = mount(ScoreboardTab, {
      props: { contestId: 88, contest: singleOfficialContest },
      attachTo: document.body,
      global: {
        stubs: {
          RollcallSnapshotPanel: { template: '<div data-stub="rollcall" />' },
          LiveControlPanel: { template: '<div data-stub="live-control" />' },
          ScoreboardTable: { template: '<div data-stub="table" />' },
        },
      },
    })
    mounted.push(w)
    await flushPromises()

    // 1. 默认与后端 MedalPolicy 一致：仅 1 个正式组时默认全局（无分组表格）
    const panel = w.findComponent(MedalConfigPanel)
    expect(panel.props('explicitGlobal')).toBe(true)
    expect(panel.find('table').exists()).toBe(false)

    const saveBtn = w.findAll('button').find((b) => b.text().trim() === '保存配置')!
    await saveBtn.trigger('click')
    await flushPromises()
    expect(putPayloads).toHaveLength(1)
    expect(putPayloads[0]).toEqual({ mode: 'percent', gold: 10, silver: 20, bronze: 30 })
    expect(putPayloads[0]!.groups).toBeUndefined()

    // 2. 用户手动切换「评奖范围」为「按组独立评奖」-> 展开分组表格，保存带正式组 groups（不含打星组）
    const scopeSelect = panel.findAllComponents(Select)[1]!
    scopeSelect.vm.$emit('update:modelValue', 'grouped')
    await flushPromises()
    expect(panel.find('table').exists()).toBe(true)

    await saveBtn.trigger('click')
    await flushPromises()
    expect(putPayloads).toHaveLength(2)
    expect(putPayloads[1]).toEqual({
      mode: 'percent',
      gold: 10,
      silver: 20,
      bronze: 30,
      groups: {
        镜月启航: { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 },
      },
    })
    expect(putPayloads[1]!.groups).not.toHaveProperty('特邀打星')
  })

  it('ScoreboardTab：isReadOnlyArchive === true 归档态导出严格复用归档终榜的 medal_config', async () => {
    const archivedMedalConfig: MedalConfig = {
      mode: 'count',
      gold: 2,
      silver: 3,
      bronze: 4,
    }
    const exportPayloads: Array<{ medal_config: MedalConfig }> = []

    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock-archive-excel')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input)
        const method = init?.method ?? 'GET'
        if (url === '/api/registrations/forms/20') {
          return jsonResp({
            id: 20,
            name: '归档报名表',
            fields: [],
            source_groups: { s1: '镜月启航', s2: '云霄折桂', s3: '特邀打星' },
            starred_groups: ['特邀打星'],
          })
        }
        if (url === '/api/contests/88/scoreboard' && method === 'GET') {
          return jsonResp(makeSampleScoreboard(archivedMedalConfig))
        }
        if (url === '/api/contests/88/scoreboard/export' && method === 'POST') {
          const body = JSON.parse(String(init?.body)) as { medal_config: MedalConfig }
          exportPayloads.push(body)
          return new Response(new Blob(['xlsx']), {
            status: 200,
            headers: { 'Content-Type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet' },
          })
        }
        return jsonResp({}, 404)
      }),
    )

    const w = mount(ScoreboardTab, {
      props: {
        contestId: 88,
        contest: makeMultiGroupContest({ status: 'archived', medal_config: null }),
      },
      attachTo: document.body,
      global: {
        stubs: {
          RollcallSnapshotPanel: { template: '<div data-stub="rollcall" />' },
          LiveControlPanel: { template: '<div data-stub="live-control" />' },
          ScoreboardTable: { template: '<div data-stub="table" />' },
        },
      },
    })
    mounted.push(w)
    await flushPromises()

    const exportBtn = w.findAll('button').find((b) => b.text().includes('导出 Excel'))!
    await exportBtn.trigger('click')
    await flushPromises()

    expect(exportPayloads).toHaveLength(1)
    expect(exportPayloads[0]!.medal_config).toEqual(archivedMedalConfig)
    expect(exportPayloads[0]!.medal_config.groups).toBeUndefined()
    expect(toastError).not.toHaveBeenCalled()
    expect(toastSuccess).toHaveBeenCalledWith('榜单导出成功')
  })
})
