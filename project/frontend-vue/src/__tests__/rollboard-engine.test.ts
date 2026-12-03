/**
 * RollBoard 滚榜内核、格式适配、校徽解析与播放台组件测试。
 *
 * 重点覆盖 RollBoard 核心滚榜语义与平台业务不变量：
 * 1. 原子步骤序列：select → reveal → ceremony(firstBlood / award) → empty → move
 * 2. 焦点停驻在名次槽位，名次上升时焦点让给被挤下的队伍（绝不随上升队伍跑）
 * 3. 非罚时失败（CE/PE 等）不增加罚时但计入 nonPenalty 展示为 -N
 * 4. 封榜前与封榜后一血均在收尾播报，封榜后一血绝不提前剧透
 * 5. 对接平台 MedalPolicy（meta.medalsByTeam）：支持分组奖项、0=无奖，且待揭晓队伍不提前剧透
 * 6. 逐条提交（submission）vs 一队一题（problem）与 O(1) snapshotAt 跳转一致性
 * 7. 打星队（starred）默认不占正式名次（rank=null），开启 includeStarred 后参与排名
 * 8. 旧版 ResolverContestData 快照自动无损转换
 * 9. 高校校徽离线别名匹配
 * 10. RollboardStage 组件挂载、开场序幕关闭、单步推进与终榜一致性
 */
import { describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'

import { normalize, validate, convertLegacyResolverData, SCHEMA } from '@/components/rollcall/rollboardSchema'
import { buildSteps, formatClock, initialState, rankTeams, snapshotAt } from '@/components/rollcall/rollboardEngine'
import { resolveTeamLogo } from '@/components/rollcall/rollboardLogos'
import RollboardStage from '@/components/rollcall/RollboardStage.vue'
import { DEMO_ROLLCALL_DATA } from '@/data/demoRollcallData'
import type { LegacyResolverContestData, RollboardData } from '@/types/rollcall'

function makeBaseData(overrides: Partial<RollboardData> = {}): RollboardData {
  return {
    schema: SCHEMA,
    meta: {
      id: 'test-1',
      title: '2026 滚榜测试赛',
      subtitle: '',
      sourceType: 'nekovisi',
      sourceName: 'ContestHelper',
      contestId: '1',
      startTime: '2026-10-01T09:00:00+08:00',
      endTime: '2026-10-01T14:00:00+08:00',
      freezeTime: '2026-10-01T13:00:00+08:00',
      durationSec: 18000,
      freezeSec: 14400,
      freezeEnabled: true,
      penaltyMin: 20,
      medals: { gold: 1, silver: 1, bronze: 1 },
      awardPolicyVersion: 2,
      ...(overrides.meta || {}),
    },
    problems: overrides.problems || [
      { id: 'A', label: 'A', name: 'Alpha', color: '#e11d48' },
      { id: 'B', label: 'B', name: 'Beta', color: '#2563eb' },
      { id: 'C', label: 'C', name: 'Gamma', color: '#16a34a' },
    ],
    teams: overrides.teams || [
      { id: 'T1', name: '一队', org: '清华大学', group: '正式组', starred: false, hidden: false },
      { id: 'T2', name: '二队', org: '东华大学', group: '正式组', starred: false, hidden: false },
      { id: 'T3', name: '三队', org: '复旦大学', group: '新生组', starred: false, hidden: false },
      { id: 'T4', name: '零解题队', org: '上海大学', group: '新生组', starred: false, hidden: false },
    ],
    frozen: overrides.frozen || {
      T1: {
        A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 600, firstBlood: false },
        B: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 1800, firstBlood: false },
        C: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
      },
      T2: {
        A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 1200, firstBlood: false },
        B: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
        C: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
      },
      T3: {
        A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
        B: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
        C: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
      },
      T4: {
        A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
        B: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
        C: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
      },
    },
    submissions: overrides.submissions || [
      // T3 封榜后 CE + AC 过 A（不计罚时）且过 C 拿一血，反超 T2
      { id: 's1', teamId: 'T3', problemId: 'A', timeSec: 15000, verdict: 'CE', penalty: false, pendingAtFreeze: true },
      { id: 's2', teamId: 'T3', problemId: 'A', timeSec: 15120, verdict: 'AC', penalty: false, pendingAtFreeze: true },
      { id: 's3', teamId: 'T3', problemId: 'C', timeSec: 15600, verdict: 'AC', penalty: false, pendingAtFreeze: true },
      // T2 封榜后 WA 过不了 B，保持 1 题
      { id: 's4', teamId: 'T2', problemId: 'B', timeSec: 15300, verdict: 'WA', penalty: true, pendingAtFreeze: true },
    ],
  }
}

describe('RollBoard 滚榜引擎核心逻辑', () => {
  it('原子步骤序列：零解题行不跳过（empty → move），待揭晓格先 select 再 reveal，名次上升时焦点留原槽位', () => {
    const data = makeBaseData()
    const built = buildSteps(data, { stepMode: 'problem', giveAwards: true })

    // 初始顺序：T1(2), T2(1), T3(0), T4(0)；焦点在最后一行第 4 名 T4
    expect(built.initialFrame.focusPosition).toBe(4)
    expect(built.initialFrame.focusTeamId).toBe('T4')

    // T4 无待揭晓无荣誉 → 必须产出 empty + move（焦点上移到第 3 行 T3）
    expect(built.steps[0].kind).toBe('empty')
    expect(built.steps[0].teamId).toBe('T4')
    expect(built.steps[1].kind).toBe('move')
    expect(built.steps[1].fromPosition).toBe(4)
    expect(built.steps[1].toPosition).toBe(3)
    expect(built.steps[1].focusTeamId).toBe('T3')

    // T3 先 select A，再 reveal A（CE+AC 合并为一步，CE 不加罚时）
    expect(built.steps[2].kind).toBe('select')
    expect(built.steps[2].teamId).toBe('T3')
    expect(built.steps[2].problemId).toBe('A')
    expect(built.steps[2].pendingCount).toBe(2)

    const revA = built.steps[3]
    expect(revA.kind).toBe('reveal')
    expect(revA.teamId).toBe('T3')
    expect(revA.solvedNow).toBe(true)
    expect(revA.cellAfter?.attempts).toBe(0) // CE 不加罚时 attempts
    expect(revA.cellAfter?.nonPenalty).toBe(1)
    expect(revA.penaltyAfter).toBe(252) // 15120 / 60 = 252，无 20 分钟 CE 罚时

    // T3 接下来 select C → reveal C（2 题反超 T2 升至第 2 名，并夺得 C 题封榜后一血）
    const revC = built.steps.find((s) => s.kind === 'reveal' && s.teamId === 'T3' && s.problemId === 'C')!
    expect(revC).toBeTruthy()
    expect(revC.firstBlood).toBe(true)
    expect(revC.rankMoved).toBe(true)
    // 关键不变量：T3 上升后焦点仍停驻在第 3 行槽位，补位队伍变为被挤下来的 T2！
    expect(revC.focusPosition).toBe(3)
    expect(revC.focusTeamAfter).toBe('T2')
    expect(revC.frame.focusTeamId).toBe('T2')

    // 终榜校验：T1(2题,40分) #1，T3(2题,512分) #2，T2(1题,20分) #3，T4(0题) #4
    expect(built.finalRanks.map((r) => r.teamId)).toEqual(['T1', 'T3', 'T2', 'T4'])
    expect(built.finalRanks[1].penaltyMin).toBe(252 + 260)
  })

  it('一血与获奖播报：封榜前与封榜后一血均正确触发 ceremony，且可被 giveAwards=false 关闭', () => {
    const data = makeBaseData()
    const withAwards = buildSteps(data, { giveAwards: true })
    const fbSteps = withAwards.steps.filter((s) => s.kind === 'ceremony' && s.ceremonyType === 'firstBlood')
    const awardSteps = withAwards.steps.filter((s) => s.kind === 'ceremony' && s.ceremonyType === 'award')

    // T1 有 A、B 两题封榜前一血；T3 有 C 题封榜后一血
    expect(fbSteps.find((s) => s.teamId === 'T1')?.problems).toEqual(['A', 'B'])
    expect(fbSteps.find((s) => s.teamId === 'T3')?.problems).toEqual(['C'])
    expect(awardSteps.map((s) => `${s.teamId}:${s.medal}`)).toEqual(['T2:bronze', 'T3:silver', 'T1:gold'])

    // 封榜初始帧绝不剧透 T3 的 C 题一血
    expect(withAwards.initialFrame.state.T3.C.firstBlood).toBe(false)
    expect(withAwards.initialFrame.state.T1.A.firstBlood).toBe(true)

    // 关闭 giveAwards 时零 ceremony 步骤
    const noAwards = buildSteps(data, { giveAwards: false })
    expect(noAwards.steps.filter((s) => s.kind === 'ceremony')).toHaveLength(0)
    expect(noAwards.finalRanks).toEqual(withAwards.finalRanks)
  })

  it('对齐平台 MedalPolicy：尊重 meta.medalsByTeam（含分组奖项与 0=无奖），且未揭晓完不剧透奖牌', () => {
    const data = makeBaseData({
      meta: {
        id: 'grouped',
        title: '分组赛',
        subtitle: '',
        sourceType: 'nekovisi',
        sourceName: 'ContestHelper',
        contestId: '2',
        startTime: '',
        endTime: '',
        freezeTime: '',
        durationSec: 18000,
        freezeSec: 14400,
        freezeEnabled: true,
        penaltyMin: 20,
        medals: { gold: 2, silver: 0, bronze: 0 },
        groups: ['正式组', '新生组'],
        // 正式组第一 T1 金奖，新生组第一 T3 也金奖，T2 无奖（null），T4 零解无奖
        medalsByTeam: { T1: 'gold', T2: null, T3: 'gold', T4: null },
        awardPolicyVersion: 2,
      },
    })
    const built = buildSteps(data, { giveAwards: true })

    // 封榜初始时 T3 还有 pending，绝不能在初始帧提前显示金奖
    const initT3 = built.initialFrame.ranks.find((r) => r.teamId === 'T3')!
    expect(initT3.medal).toBe('')

    // 终榜后 T1 与 T3 均为金奖，T2 为无奖
    expect(built.finalRanks.find((r) => r.teamId === 'T1')?.medal).toBe('gold')
    expect(built.finalRanks.find((r) => r.teamId === 'T3')?.medal).toBe('gold')
    expect(built.finalRanks.find((r) => r.teamId === 'T2')?.medal).toBe('')

    const awards = built.steps.filter((s) => s.kind === 'ceremony' && s.ceremonyType === 'award')
    expect(awards.map((s) => `${s.teamId}:${s.group}:${s.medal}`)).toEqual([
      'T3:新生组:gold',
      'T1:正式组:gold',
    ])
  })

  it('存在 meta.medalConfig 时全程按实时排名与分组规则一律显示奖牌色带，不再因待揭晓而断层', () => {
    const data = makeBaseData({
      teams: [
        { id: 'T1', name: '甲队', org: 'A校', group: '正式组', starred: false, hidden: false },
        { id: 'T2', name: '乙队', org: 'A校', group: '正式组', starred: false, hidden: false },
        { id: 'T3', name: '丙队', org: 'B校', group: '新生组', starred: false, hidden: false },
        { id: 'T4', name: '丁队', org: 'B校', group: '新生组', starred: false, hidden: false },
      ],
      frozen: {
        T1: { A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 600, firstBlood: true } },
        T2: { A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 1200, firstBlood: false } },
        T3: { A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 1800, firstBlood: false } },
        T4: {},
      },
      submissions: [
        // T2 有待揭晓的 B 题 AC（翻盘超 T1 拿金，T1 变银）
        { id: 's1', teamId: 'T2', problemId: 'B', timeSec: 15000, verdict: 'AC', penalty: true },
        // T4 封榜时 0 解，封榜后过 A 题（揭晓前不应剧透奖牌）
        { id: 's2', teamId: 'T4', problemId: 'A', timeSec: 15600, verdict: 'AC', penalty: true },
      ],
      meta: {
        id: 'live-policy',
        title: '实时分组赛',
        subtitle: '',
        sourceType: 'nekovisi',
        sourceName: 'ContestHelper',
        contestId: '3',
        startTime: '',
        endTime: '',
        freezeTime: '',
        durationSec: 18000,
        freezeSec: 14400,
        freezeEnabled: true,
        penaltyMin: 20,
        medals: { gold: 2, silver: 2, bronze: 0 },
        groups: ['正式组', '新生组'],
        medalConfig: {
          mode: 'count',
          gold: 1,
          silver: 1,
          bronze: 0,
          groups: {
            正式组: { gold: 1, silver: 1, bronze: 0 },
            新生组: { gold: 1, silver: 1, bronze: 0 },
          },
        },
        medalsByTeam: { T2: 'gold', T1: 'silver', T3: 'gold', T4: 'silver' },
        awardPolicyVersion: 2,
      },
    })

    const built = buildSteps(data, { giveAwards: true })

    // 封榜初始时：T2 虽有 pending 但已解题排正式组第 2，实时显示 silver；T1 实时 gold；T3 实时 gold；T4 为 0 解无奖牌
    expect(built.initialFrame.ranks.find((r) => r.teamId === 'T1')?.medal).toBe('gold')
    expect(built.initialFrame.ranks.find((r) => r.teamId === 'T2')?.medal).toBe('silver')
    expect(built.initialFrame.ranks.find((r) => r.teamId === 'T3')?.medal).toBe('gold')
    expect(built.initialFrame.ranks.find((r) => r.teamId === 'T4')?.medal).toBe('')

    // 终榜后：T2 翻盘拿金，T1 变银，T3 金，T4 银，与后端 MedalPolicy 完全一致
    expect(built.finalRanks.find((r) => r.teamId === 'T2')?.medal).toBe('gold')
    expect(built.finalRanks.find((r) => r.teamId === 'T1')?.medal).toBe('silver')
    expect(built.finalRanks.find((r) => r.teamId === 'T3')?.medal).toBe('gold')
    expect(built.finalRanks.find((r) => r.teamId === 'T4')?.medal).toBe('silver')
  })

  it('逐条提交（submission）模式与 O(1) snapshotAt 跳转和终榜完全一致', () => {
    const data = makeBaseData()
    const byProb = buildSteps(data, { stepMode: 'problem' })
    const bySub = buildSteps(data, { stepMode: 'submission' })

    // T3 的 A 题有 2 条提交（CE + AC），submission 模式多出 1 次 reveal
    expect(bySub.stats.revealSteps).toBe(byProb.stats.revealSteps + 1)
    expect(bySub.finalRanks).toEqual(byProb.finalRanks)

    // 随机跳转 + 回退到 -1 一致性
    const mid = snapshotAt(bySub, 3)
    expect(mid.stepIndex).toBe(3)
    const start = snapshotAt(bySub, -1)
    expect(start.step).toBeNull()
    expect(start.focusPosition).toBe(4)
    const end = snapshotAt(bySub, bySub.steps.length - 1)
    expect(end.ranks).toEqual(bySub.finalRanks)
  })

  it('打星队默认 rank=null 不占奖牌名额，includeStarred=true 时计入正式名次', () => {
    const data = makeBaseData({
      teams: [
        { id: 'S1', name: '打星强队', org: '北京大学', group: '打星', starred: true, hidden: false },
        { id: 'T1', name: '正式队', org: '东华大学', group: '正式', starred: false, hidden: false },
      ],
      frozen: {
        S1: { A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 300, firstBlood: true } },
        T1: { A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 900, firstBlood: false } },
      },
      problems: [{ id: 'A', label: 'A', name: 'Alpha', color: '#e11d48' }],
      submissions: [],
      meta: {
        id: 'star', title: '打星测试', subtitle: '', sourceType: 'test', sourceName: '', contestId: '',
        startTime: '', endTime: '', freezeTime: '', durationSec: 18000, freezeSec: 14400, penaltyMin: 20,
        medals: { gold: 1, silver: 0, bronze: 0 },
      },
    })
    const st = initialState(data)
    const excl = rankTeams(data, st, { includeStarred: false })
    expect(excl[0].teamId).toBe('S1')
    expect(excl[0].rank).toBeNull()
    expect(excl[0].medal).toBe('')
    expect(excl[1].teamId).toBe('T1')
    expect(excl[1].rank).toBe(1)
    expect(excl[1].medal).toBe('gold')

    const incl = rankTeams(data, st, { includeStarred: true })
    expect(incl[0].rank).toBe(1)
    expect(incl[0].medal).toBe('gold')
    expect(incl[1].rank).toBe(2)
  })

  it('旧版 ResolverContestData 快照可无损转换为 rollboard/1 并保持奖牌语义', () => {
    const legacy: LegacyResolverContestData = {
      contest: { name: 'Legacy Contest', duration: 300, penaltyTime: 20 },
      problems: ['A', 'B'],
      teams: [
        { id: 'T1', name: 'Team A', org: '东华大学', group: '正式组' },
        { id: 'T2', name: 'Team B', org: '复旦大学', group: '正式组' },
      ],
      initialOrder: ['T1', 'T2'],
      results: {
        T1: { A: { status: 'SOLVED', attempts: 2, time: 30, fts: true }, B: null },
        T2: { A: { status: 'PENDING', attempts: 2, time: 250, fts: false }, B: null },
      },
      pending: [
        { team: 'T2', problem: 'A', attempts: 2, time: 250, solved: true },
      ],
      medals: { T1: 'gold', T2: null },
    }
    const converted = convertLegacyResolverData(legacy)
    expect(validate(converted).ok).toBe(true)
    expect(converted.meta.medalsByTeam).toEqual({ T1: 'gold', T2: null })
    // T1 封榜前 2 次尝试（1 次失败 + 1 次 AC）：罚时 30 + 20*1 = 50
    // T2 封榜前 1 次失败 + 封榜后第 2 次 AC 在 250 分：罚时 250 + 20*1 = 270
    const built = buildSteps(converted)
    expect(built.finalRanks[0].teamId).toBe('T1')
    expect(built.finalRanks[0].penaltyMin).toBe(50)
    expect(built.finalRanks[0].medal).toBe('gold')
    expect(built.finalRanks[1].teamId).toBe('T2')
    expect(built.finalRanks[1].penaltyMin).toBe(270)
    expect(built.finalRanks[1].medal).toBe('')
  })

  it('内置高校校徽别名与时间格式化正常', () => {
    expect(resolveTeamLogo({ org: '东华大学' })).toBe('/rollboard-logos/DHU.png')
    expect(resolveTeamLogo({ org: '复旦大学（邯郸校区）' })).toBe('/rollboard-logos/FDU.svg')
    expect(resolveTeamLogo({ org: 'Tsinghua University' })).toBe('/rollboard-logos/THU.svg')
    expect(resolveTeamLogo({ org: '未知学院' })).toBeNull()
    expect(formatClock(14405)).toBe('4:00:05')
    expect(formatClock(65)).toBe('01:05')
  })

  it('RollboardStage 组件可挂载内置演示数据并完成序幕关闭、单步揭晓与跳到终榜', async () => {
    const normalized = normalize(DEMO_ROLLCALL_DATA)
    expect(validate(normalized).ok).toBe(true)

    const wrapper = mount(RollboardStage, {
      props: { data: DEMO_ROLLCALL_DATA, initialPure: false },
      attachTo: document.body,
    })
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      getState: () => { step: number; total: number; view: string }
      executeCommand: (name: string, payload?: string) => void
      getDebug: () => { finalRanks: Array<{ teamId: string }> }
    }
    expect(vm.getState().view).toBe('splash')
    expect(vm.getState().total).toBeGreaterThan(20)

    vm.executeCommand('closeSplash', 'false')
    expect(vm.getState().view).toBe('board')

    vm.executeCommand('advance')
    expect(vm.getState().step).toBe(1)

    vm.executeCommand('jumpEnd')
    expect(vm.getState().step).toBe(vm.getState().total)
    expect(vm.getDebug().finalRanks[0].teamId).toBe('T03') // 东华大学绝杀夺冠

    wrapper.unmount()
  })
})
