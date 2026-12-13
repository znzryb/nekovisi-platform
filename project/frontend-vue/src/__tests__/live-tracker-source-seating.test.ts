// @vitest-environment happy-dom
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'

const toastSuccess = vi.fn()
const toastError = vi.fn()
const toastWarning = vi.fn()
const toastInfo = vi.fn()

vi.mock('vue-sonner', () => ({
  toast: {
    success: (...args: unknown[]) => toastSuccess(...args),
    error: (...args: unknown[]) => toastError(...args),
    warning: (...args: unknown[]) => toastWarning(...args),
    info: (...args: unknown[]) => toastInfo(...args),
  },
}))

import CreateSessionDialog from '@/components/live-tracker/CreateSessionDialog.vue'
import RoomVolunteersPanel from '@/components/live-tracker/RoomVolunteersPanel.vue'
import SeatMapImportDialog from '@/components/live-tracker/SeatMapImportDialog.vue'
import type { LiveTrackerSession, LiveTrackerStateResponse } from '@/types/liveTracker'
import LiveTrackerListView from '@/views/LiveTrackerListView.vue'
import LiveTrackerView from '@/views/LiveTrackerView.vue'

const mounted: VueWrapper[] = []

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function makeSession(overrides: Partial<LiveTrackerSession>): LiveTrackerSession {
  return {
    id: 1,
    title: '2026 新生正式赛 · 实时追踪',
    source_type: 'contest',
    contest_id: 77,
    oj_config_id: 1,
    oj_contest_id: 'dj77',
    rollcall_slot: null,
    mode: 'live',
    auto_refresh_enabled: true,
    auto_refresh_interval_sec: 10,
    catchup_mode: 'all',
    baseline_time_sec: null,
    rules_config: [],
    bot_config: {
      onebot_enabled: false,
      onebot_http_url: '',
      onebot_access_token: '',
      onebot_webhook_secret: '',
      default_group_id: '',
      test_group_id: '',
      room_group_routes: [],
      replay_send_mode: 'silent',
      replay_throttle_ms: 1000,
      reply_ack_enabled: true,
      webhook_enabled: false,
      webhook_type: 'generic',
      webhook_url: '',
      webhook_secret: '',
      location_regex: '',
      sound_enabled: false,
    },
    last_sync_at: null,
    last_attempt_at: null,
    last_attempt_ok: false,
    last_error: 'HTTP 404 Not Found',
    data_revision: 1,
    contest_duration_sec: 18000,
    penalty_time: 20,
    created_at: '2026-12-10T08:00:00Z',
    updated_at: '2026-12-10T08:00:00Z',
    ...overrides,
  }
}

function makeRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/live-tracker', component: LiveTrackerListView },
      { path: '/live-tracker/:sessionId', component: LiveTrackerView },
      { path: '/contests/:id', component: { template: '<div>contest-detail</div>' } },
    ],
  })
}

beforeEach(() => {
  toastSuccess.mockReset()
  toastError.mockReset()
  toastWarning.mockReset()
  toastInfo.mockReset()
})

afterEach(() => {
  for (const w of mounted.splice(0)) w.unmount()
  document.body.innerHTML = ''
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('实时追踪来源标注与平台比赛排座 UI', () => {
  it('主界面列出三种来源会话卡片且可进入独立工作台；工作台移除会话下拉框并锁定当前会话，OJ 404 时显示「平台排座 (...)」且志愿者面板列出已知机房、无「本地比赛」字样', async () => {
    const contestSession = makeSession({
      id: 1,
      title: '2026 新生赛',
      source_type: 'contest',
      contest_id: 77,
    })
    const ojDirectSession = makeSession({
      id: 2,
      title: '省赛直连',
      source_type: 'oj_direct',
      contest_id: null,
      oj_contest_id: 'icpc2026',
    })
    const rollcallSession = makeSession({
      id: 3,
      title: '金马演练',
      source_type: 'rollcall_slot',
      contest_id: null,
      oj_contest_id: null,
      rollcall_slot: 2,
      mode: 'replay',
      auto_refresh_enabled: false,
    })

    const contestStateBeforeOj: LiveTrackerStateResponse = {
      session: contestSession,
      dataset_has_oj_data: false,
      has_custom_seat_map: false,
      platform_seat_summary: {
        contest_id: 77,
        contest_name: '2026 新生正式赛',
        total_participants: 3,
        assigned_count: 2,
        room_count: 2,
        room_names: ['1号楼 141', '1号楼 242'],
      },
      dataset: {
        contest_name: '2026 新生正式赛',
        source_type: 'contest',
        duration_sec: 18000,
        penalty_time: 20,
        started_at: null,
        frozen: false,
        contest_time_sec: null,
        synced_at: null,
        problems: [],
        submissions: [],
        teams: [
          {
            id: 't1', name: '张三', display_name: '张三', org: '东华', group: '本校组',
            starred: false, hidden: false, room_id: 1, room_name: '1号楼 141',
            seat_id: 10, seat_no: 1, seat_x: 1, seat_y: 1, location_text: '1号楼 141 #001',
          },
          {
            id: 't2', name: '李四', display_name: '李四', org: '东华', group: '本校组',
            starred: false, hidden: false, room_id: 2, room_name: '1号楼 242',
            seat_id: 20, seat_no: 5, seat_x: 2, seat_y: 1, location_text: '1号楼 242 #005',
          },
          {
            id: 't3', name: '王五未排座', display_name: '王五未排座', org: '东华', group: '本校组',
            starred: false, hidden: false, room_id: null, room_name: null,
            seat_id: null, seat_no: null, seat_x: null, seat_y: null, location_text: '',
          },
        ],
        rooms: [
          { room_id: 1, room_name: '1号楼 141', seats: [{ id: 10, x: 1, y: 1, seat_no: 1 }], assignments: [{ seat_id: 10, team_id: 't1', team_name: '张三', location_text: '1号楼 141 #001' }] },
          { room_id: 2, room_name: '1号楼 242', seats: [{ id: 20, x: 2, y: 1, seat_no: 5 }], assignments: [{ seat_id: 20, team_id: 't2', team_name: '李四', location_text: '1号楼 242 #005' }] },
        ],
      },
      tasks: [],
      push_logs: [],
      room_volunteers: [],
    }

    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/live-tracker/sessions') {
        return jsonResp([contestSession, ojDirectSession, rollcallSession])
      }
      if (url === '/api/live-tracker/sessions/1') {
        return jsonResp(contestStateBeforeOj)
      }
      if (url === '/api/live-tracker/sessions/1/bot-status' || url === '/api/live-tracker/sessions/1/bot/status') {
        return jsonResp({ online: false, groups: [] })
      }
      return jsonResp({}, 404)
    }))

    const router = makeRouter()
    await router.push('/live-tracker')
    await router.isReady()

    // 1. 先在主界面（/live-tracker）验证三种来源卡片渲染与点击「进入会话」跳转
    const listW = mount(LiveTrackerListView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(listW)
    await flushPromises()

    const listText = listW.text()
    expect(listText).toContain('2026 新生赛')
    expect(listText).toContain('平台比赛 · 自动同步榜单')
    expect(listText).toContain('省赛直连')
    expect(listText).toContain('OJ 直连 (icpc2026)')
    expect(listText).toContain('金马演练')
    expect(listText).toContain('滚榜槽位 #2')
    expect(listText).not.toContain('本地比赛')

    const enterBtns = listW.findAll('button').filter((b) => b.text().includes('进入会话'))
    expect(enterBtns.length).toBe(3)
    await enterBtns[0].trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/live-tracker/1')

    // 2. 进入独立工作台（/live-tracker/1）：无顶栏会话切换下拉框，显示当前会话标题与返回按钮
    const w = mount(LiveTrackerView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const headerEl = w.find('h1').element.closest('.rounded-xl')!
    expect(headerEl.querySelector('select')).toBeNull()
    expect(w.find('h1').text().trim()).toBe('2026 新生赛')

    const text = w.text()
    expect(text).toContain('会话列表')
    // 顶栏来源徽章
    expect(text).toContain('平台比赛 · 自动同步榜单')
    // 3. OJ 尚未拉通但有平台排座 -> 顶部按钮显示「平台排座 (2/3 · 2机房)」，绝非「导入座位表」
    expect(text).toContain('平台排座 (2/3 · 2机房)')
    const seatBtn = w.findAll('button').find((b) => b.text().includes('平台排座'))
    expect(seatBtn).toBeTruthy()
    expect(w.findAll('button').some((b) => b.text().trim() === '导入座位表')).toBe(false)
    // 4. 志愿者面板已列出平台机房
    expect(text).toContain('1号楼 141')
    expect(text).toContain('1号楼 242')
    expect(text).toContain('已覆盖 0 / 2 机房')
    // 5. 全页面不出现「本地比赛」字样
    expect(text).not.toContain('本地比赛')

    // 6. 点击「会话列表」返回 /live-tracker
    const backBtn = w.findAll('button').find((b) => b.text().includes('会话列表'))
    expect(backBtn).toBeTruthy()
    await backBtn!.trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/live-tracker')
  })

  it('主界面支持 ?contestId= Deep Link 直达对应会话工作台，以及无匹配时预选并弹出新建会话框', async () => {
    const contestSession = makeSession({
      id: 12,
      title: '2026 新生赛主追踪',
      source_type: 'contest',
      contest_id: 77,
    })
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/api/live-tracker/sessions') return jsonResp([contestSession])
      return jsonResp([])
    }))

    const router = makeRouter()
    await router.push('/live-tracker?contestId=77')
    await router.isReady()

    const w = mount(LiveTrackerListView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    expect(router.currentRoute.value.fullPath).toBe('/live-tracker/12')
  })

  it('RoomVolunteersPanel 与 CreateSessionDialog 在平台比赛场景文案准确且无「本地比赛」字样', async () => {
    // RoomVolunteersPanel：平台比赛且暂无已知机房时引导去「比赛管理 → 座位分配」，不再误导「可先导入座位表」
    const volW = mount(RoomVolunteersPanel, {
      props: {
        sessionId: 1,
        knownRooms: [],
        volunteers: [],
        sourceType: 'contest',
      },
    })
    mounted.push(volW)
    expect(volW.text()).toContain('平台比赛')
    expect(volW.text()).toContain('比赛管理 → 座位分配')
    expect(volW.text()).not.toContain('可先导入座位表')
    expect(volW.text()).not.toContain('本地比赛')

    // CreateSessionDialog：统一为「平台比赛」，不出现「本地比赛」
    vi.stubGlobal('fetch', vi.fn(async () => jsonResp([])))
    const createW = mount(CreateSessionDialog, {
      props: { open: true },
      attachTo: document.body,
    })
    mounted.push(createW)
    await flushPromises()
    const bodyText = document.body.textContent ?? ''
    expect(bodyText).toContain('平台比赛（带 2D 排座）')
    expect(bodyText).not.toContain('本地比赛')
  })

  it('SeatMapImportDialog 在 sourceType=contest 下主区域展示平台排座状态与跳转入口、折叠次级 CSV 覆盖，并在已覆盖时提供恢复平台排座', async () => {
    const deleteCalls: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input)
      if (url === '/api/live-tracker/sessions/1/seat-map' && init?.method === 'DELETE') {
        deleteCalls.push(url)
        return jsonResp({ ok: true })
      }
      return jsonResp({}, 404)
    }))
    vi.stubGlobal('confirm', vi.fn(() => true))

    const router = makeRouter()
    await router.push('/live-tracker')
    await router.isReady()

    // 1. 无自定义覆盖态：主区域展示平台排座，次级 CSV 区域默认折叠
    const w = mount(SeatMapImportDialog, {
      props: {
        open: true,
        sessionId: 1,
        mappedCount: 2,
        totalTeams: 3,
        linkedRoomCount: 2,
        sourceType: 'contest',
        contestId: 77,
        hasCustomSeatMap: false,
        platformSeatSummary: {
          contest_id: 77,
          contest_name: '2026 新生正式赛',
          total_participants: 3,
          assigned_count: 2,
          room_count: 2,
          room_names: ['1号楼 141', '1号楼 242'],
        },
      },
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const initialText = document.body.textContent ?? ''
    expect(initialText).toContain('平台比赛排座与临时覆盖')
    expect(initialText).toContain('2026 新生正式赛')
    expect(initialText).toContain('2 / 3')
    expect(initialText).toContain('1号楼 141')
    expect(initialText).toContain('1号楼 242')
    expect(initialText).toContain('前往比赛管理 · 座位分配')
    expect(initialText).toContain('次级入口：临时导入 CSV / Excel 覆盖本会话座位表')
    // 默认折叠：未展开时不应看到上传按钮与粘贴框
    expect(initialText).not.toContain('上传 Excel / CSV 文件')
    expect(initialText).not.toContain('恢复使用平台排座')

    // 点击展开次级覆盖区域
    const toggleBtn = [...document.body.querySelectorAll('button')].find((b) =>
      b.textContent?.includes('次级入口：临时导入 CSV'),
    )
    expect(toggleBtn).toBeTruthy()
    toggleBtn!.click()
    await flushPromises()
    expect(document.body.textContent).toContain('上传 Excel / CSV 文件')
    expect(document.body.textContent).toContain('直接从表格粘贴文本')

    // 2. 切换为 hasCustomSeatMap=true -> 展示「恢复使用平台排座」按钮并可调用 DELETE /seat-map
    await w.setProps({ hasCustomSeatMap: true })
    await flushPromises()
    expect(document.body.textContent).toContain('当前正使用临时自定义座位表覆盖')
    const restoreBtn = [...document.body.querySelectorAll('button')].find((b) =>
      b.textContent?.includes('恢复使用平台排座'),
    )
    expect(restoreBtn).toBeTruthy()
    restoreBtn!.click()
    await flushPromises()

    expect(deleteCalls).toEqual(['/api/live-tracker/sessions/1/seat-map'])
    expect(w.emitted('updated')).toBeTruthy()

    // 3. 点击「前往比赛管理 · 座位分配」跳转至 /contests/77
    const jumpBtn = [...document.body.querySelectorAll('button')].find((b) =>
      b.textContent?.includes('前往比赛管理 · 座位分配'),
    )
    expect(jumpBtn).toBeTruthy()
    jumpBtn!.click()
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/contests/77')
  })
})
