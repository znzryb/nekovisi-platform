/**
 * RoomCard 缩略图布局测试
 *
 * 验证：
 * 1. 座位方块永远正方形（不论 1×6 还是 30×1）
 * 2. cellSize 算法正确
 * 3. 边界场景（空、cols>rows、rows>cols）
 */
import { mount } from '@vue/test-utils'
import { describe, it, expect, vi } from 'vitest'
import RoomCard from '@/components/rooms/RoomCard.vue'
import type { Room } from '@/types/rooms'

// 测试只测缩略图，不渲染座位编辑器（避免超大房间渲染卡死）
vi.mock('@/components/rooms/SeatLayoutEditor.vue', () => ({
  default: { template: '<div data-test="seat-editor-stub" />' },
}))
vi.mock('vue-sonner', () => ({
  toast: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}))

function makeRoom(id: number, name: string, seats: { x: number; y: number }[]): Room {
  return {
    id,
    name,
    cols: 0,
    rows: 0,
    seat_count: seats.length,
    seats: seats.map((s, i) => ({
      id: id * 100 + i,
      room_id: id,
      x: s.x,
      y: s.y,
      seat_no: null,
    })),
  } as unknown as Room
}

/* 算法常量（和组件内一致） */
const THUMB_GAP = 2
const THUMB_MAX_W = 240
const THUMB_MAX_H = 120
function expectedCellSize(cols: number, rows: number): number {
  const maxCellW = (THUMB_MAX_W - THUMB_GAP * (cols - 1)) / cols
  const maxCellH = (THUMB_MAX_H - THUMB_GAP * (rows - 1)) / rows
  return Math.max(2, Math.min(maxCellW, maxCellH))
}

/* 提取 cellSize 数值（容忍 Vue 的浮点格式：22.2 或 22.20 都接受） */
function extractCellSize(style: string, count: number): number {
  const m = style.match(new RegExp(`repeat\\(${count},\\s*([\\d.]+)px`))
  return m ? parseFloat(m[1]) : -1
}

describe('RoomCard 缩略图布局：cellSize 正方形算法', () => {
  it('1×6 (细长)：cellSize 由 height 决定，cell 正方形', async () => {
    const room = makeRoom(1, '细长机房', [
      { x: 1, y: 1 }, { x: 1, y: 2 }, { x: 1, y: 3 },
      { x: 1, y: 4 }, { x: 1, y: 5 }, { x: 1, y: 6 },
    ])
    const w = mount(RoomCard, { props: { room } })
    await w.vm.$nextTick()
    const grid = w.find('div[style*="display: grid"]')
    const style = grid.attributes('style') || ''
    const colSize = extractCellSize(style, 1)
    const rowSize = extractCellSize(style, 6)
    const expected = expectedCellSize(1, 6)
    expect(colSize).toBeCloseTo(expected, 1)
    expect(rowSize).toBeCloseTo(expected, 1)
    expect(colSize).toBeCloseTo(rowSize, 1)
    w.unmount()
  })

  it('5×5 (正方形)：cellSize 一致', async () => {
    const seats = []
    for (let x = 1; x <= 5; x++) {
      for (let y = 1; y <= 5; y++) seats.push({ x, y })
    }
    const w = mount(RoomCard, { props: { room: makeRoom(2, '正方形机房', seats) } })
    await w.vm.$nextTick()
    const grid = w.find('div[style*="display: grid"]')
    const style = grid.attributes('style') || ''
    const colSize = extractCellSize(style, 5)
    const expected = expectedCellSize(5, 5)
    expect(colSize).toBeCloseTo(expected, 1)
    w.unmount()
  })

  it('10×3 (宽扁)：cell 正方形（cellSize 由 height 决定）', async () => {
    const seats = []
    for (let x = 1; x <= 10; x++) {
      for (let y = 1; y <= 3; y++) seats.push({ x, y })
    }
    const w = mount(RoomCard, { props: { room: makeRoom(3, '宽扁机房', seats) } })
    await w.vm.$nextTick()
    const grid = w.find('div[style*="display: grid"]')
    const style = grid.attributes('style') || ''
    const colSize = extractCellSize(style, 10)
    const rowSize = extractCellSize(style, 3)
    const expected = expectedCellSize(10, 3)
    expect(colSize).toBeCloseTo(22.2, 1)
    expect(rowSize).toBeCloseTo(22.2, 1)
    expect(expected).toBeCloseTo(22.2, 1)
    expect(colSize).toBeCloseTo(rowSize, 1)
    w.unmount()
  })

  it('30×1 (极宽扁)：cellSize 较小但 ≥ 2px，cell 正方形', async () => {
    const seats = []
    for (let x = 1; x <= 30; x++) seats.push({ x, y: 1 })
    const w = mount(RoomCard, { props: { room: makeRoom(4, '极宽扁机房', seats) } })
    await w.vm.$nextTick()
    const grid = w.find('div[style*="display: grid"]')
    const style = grid.attributes('style') || ''
    const colSize = extractCellSize(style, 30)
    const rowSize = extractCellSize(style, 1)
    const expected = expectedCellSize(30, 1)
    expect(expected).toBeCloseTo(6.07, 1)
    expect(colSize).toBeCloseTo(expected, 1)
    expect(rowSize).toBeCloseTo(expected, 1)
    expect(colSize).toBeCloseTo(rowSize, 1)
    w.unmount()
  })

  it('空机房：占位提示，无 grid', async () => {
    const w = mount(RoomCard, { props: { room: makeRoom(5, '空机房', []) } })
    await w.vm.$nextTick()
    expect(w.text()).toContain('尚未创建座位')
    expect(w.find('div[style*="display: grid"]').exists()).toBe(false)
    w.unmount()
  })

  it('不规则布局 (L形 5 座)：只渲染有座位的位置', async () => {
    const w = mount(RoomCard, {
      props: {
        room: makeRoom(6, 'L 形机房', [
          { x: 1, y: 1 }, { x: 2, y: 1 },
          { x: 1, y: 2 }, { x: 2, y: 2 },
          { x: 1, y: 3 },
        ]),
      },
    })
    await w.vm.$nextTick()
    const cells = w.findAll('div.bg-primary\\/60')
    expect(cells.length).toBe(5)
    w.unmount()
  })

  it('非法坐标（x=null）被跳过，bbox 用合法座位计算', async () => {
    const room = makeRoom(7, '部分坐标', [
      { x: 1, y: 1 }, { x: 2, y: 1 }, { x: 1, y: 2 },
    ])
    ;(room.seats as any[]).push({ id: 700, room_id: 7, x: null as any, y: 1, seat_no: null })
    const w = mount(RoomCard, { props: { room } })
    await w.vm.$nextTick()
    const cells = w.findAll('div.bg-primary\\/60')
    expect(cells.length).toBe(3)
    w.unmount()
  })

  it('极端 100×40：cellSize 接近 2px（不被负值保护）', { timeout: 20000 }, async () => {
    const seats = []
    for (let x = 1; x <= 100; x++) {
      for (let y = 1; y <= 40; y++) seats.push({ x, y })
    }
    const w = mount(RoomCard, { props: { room: makeRoom(8, '巨大机房', seats) } })
    await w.vm.$nextTick()
    const grid = w.find('div[style*="display: grid"]')
    const style = grid.attributes('style') || ''
    const colSize = extractCellSize(style, 100)
    expect(colSize).toBeGreaterThanOrEqual(2)
    expect(colSize).toBeLessThanOrEqual(3)
    w.unmount()
  })

  it('可分配机房（assignable=true, assignable_issue=null）不显示「不可用于分配」警告徽章', async () => {
    const room = {
      id: 9,
      name: '正常分段机房',
      seat_count: 2,
      numbered_count: 2,
      assignable: true,
      assignable_issue: null,
      seats: [
        { id: 1, room_id: 9, x: 1, y: 1, seat_no: 1 },
        { id: 2, room_id: 9, x: 3, y: 1, seat_no: 2 },
      ],
    } as unknown as Room
    const w = mount(RoomCard, { props: { room } })
    await w.vm.$nextTick()
    expect(w.text()).not.toContain('不可用于分配')
    w.unmount()
  })

  it('故障禁用座位：缩略图用玫红色 bg-rose-500/85 标记并展示故障禁用数量', async () => {
    const room = {
      id: 10,
      name: '信息楼 301',
      seat_count: 3,
      numbered_count: 3,
      disabled_count: 1,
      usable_count: 2,
      assignable: true,
      assignable_issue: null,
      seats: [
        { id: 1, room_id: 10, x: 1, y: 1, seat_no: 1, disabled: false },
        { id: 2, room_id: 10, x: 2, y: 1, seat_no: 2, disabled: true, disabled_reason: '黑屏未亮' },
        { id: 3, room_id: 10, x: 3, y: 1, seat_no: 3, disabled: false },
      ],
    } as unknown as Room
    const w = mount(RoomCard, { props: { room } })
    await w.vm.$nextTick()
    expect(w.findAll('div.bg-rose-500\\/85')).toHaveLength(1)
    expect(w.findAll('div.bg-primary\\/60')).toHaveLength(2)
    expect(w.text()).toContain('1 故障禁用')
    expect(w.text()).not.toContain('不可用于分配')
    w.unmount()
  })

  it('全部已编号座位均故障禁用：展示 all_disabled 警告（含后端字段与本地兜底）', async () => {
    const roomFromBackend = {
      id: 11,
      name: '全故障机房',
      seat_count: 2,
      numbered_count: 2,
      disabled_count: 2,
      usable_count: 0,
      assignable: false,
      assignable_issue: 'all_disabled',
      seats: [
        { id: 1, room_id: 11, x: 1, y: 1, seat_no: 1, disabled: true, disabled_reason: '黑屏' },
        { id: 2, room_id: 11, x: 2, y: 1, seat_no: 2, disabled: true, disabled_reason: '花屏' },
      ],
    } as unknown as Room
    const w1 = mount(RoomCard, { props: { room: roomFromBackend } })
    await w1.vm.$nextTick()
    expect(w1.findAll('div.bg-rose-500\\/85')).toHaveLength(2)
    expect(w1.text()).toContain('2 故障禁用')
    expect(w1.text()).toContain('座位均已故障禁用')
    w1.unmount()

    // 本地降级兜底（不传 assignable / assignable_issue）
    const roomLegacy = {
      id: 12,
      name: '老接口全故障',
      seat_count: 1,
      seats: [{ id: 1, room_id: 12, x: 1, y: 1, seat_no: 1, disabled: true }],
    } as unknown as Room
    const w2 = mount(RoomCard, { props: { room: roomLegacy } })
    await w2.vm.$nextTick()
    expect(w2.text()).toContain('座位均已故障禁用')
    w2.unmount()
  })
})