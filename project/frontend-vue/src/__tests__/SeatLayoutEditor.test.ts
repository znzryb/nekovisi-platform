/**
 * SeatLayoutEditor 最小可用版测试
 *
 * 覆盖：
 * 1. 渲染已有座位（已编号 / 未编号）
 * 2. 框选创建座位（commitBoxSelect 调 batchUpsertSeats）
 * 3. 视口渲染（只渲染可视区格子）
 */
import { mount } from '@vue/test-utils'
import { describe, it, expect, vi } from 'vitest'
import SeatLayoutEditor from '@/components/rooms/SeatLayoutEditor.vue'
import type { Seat } from '@/types/rooms'

vi.mock('vue-sonner', () => ({
  toast: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}))

vi.mock('@/api/rooms', () => ({
  batchUpsertSeats: vi.fn(),
  assignNumberRange: vi.fn(),
  clearRoomSeats: vi.fn(),
  clearSeatNumber: vi.fn(),
  setSeatsDisabled: vi.fn(),
  deleteSeat: vi.fn().mockResolvedValue({ ok: true }),
  patchSeat: vi.fn(),
}))

import * as api from '@/api/rooms'
const mockApi = api as unknown as {
  batchUpsertSeats: ReturnType<typeof vi.fn>
  setSeatsDisabled: ReturnType<typeof vi.fn>
  deleteSeat: ReturnType<typeof vi.fn>
}

function makeSeat(
  id: number,
  roomId: number,
  x: number,
  y: number,
  seatNo: number | null,
  disabled = false,
  disabledReason: string | null = null,
): Seat {
  return {
    id,
    room_id: roomId,
    label: '',
    sort_order: 0,
    x,
    y,
    seat_no: seatNo,
    disabled,
    disabled_reason: disabledReason,
  } as Seat
}

const initialSeats: Seat[] = [
  makeSeat(1, 1, 0, 0, 1),
  makeSeat(2, 1, 1, 0, 2),
  makeSeat(3, 1, 0, 1, 3),
  makeSeat(4, 1, 1, 1, null),
]

function factory(seats = initialSeats) {
  return mount(SeatLayoutEditor, {
    props: { open: true, roomId: 1, initialSeats: seats },
    global: {
      stubs: {
        Dialog: { template: '<div><slot /></div>' },
        DialogContent: { template: '<div><slot /></div>' },
        DialogHeader: { template: '<div><slot /></div>' },
        DialogTitle: { template: '<h1><slot /></h1>' },
        DialogDescription: { template: '<p><slot /></p>' },
      },
    },
    attachTo: document.body,
  })
}

/** 设置画布尺寸（happy-dom 无真实布局，直接注入） */
function setCanvasSize(w: any, width = 800, height = 500) {
  if (w.canvasSize) w.canvasSize = { width, height }
  else if (w.canvasSize?.value) w.canvasSize.value = { width, height }
}

describe('SeatLayoutEditor (最小可用版)', () => {
  it('渲染已有座位：已编号显示数字，未编号显示坐标', async () => {
    const w = factory()
    await new Promise((r) => setTimeout(r, 20))
    setCanvasSize(w.vm)
    await new Promise((r) => setTimeout(r, 20))
    const text = w.text()
    expect(text).toContain('共 4 座位')
    expect(text).toContain('1')
    expect(text).toContain('2')
    expect(text).toContain('3')
    w.unmount()
  })

  it('空房间渲染：显示共 0 座位', async () => {
    const w = factory([])
    await new Promise((r) => setTimeout(r, 20))
    setCanvasSize(w.vm)
    await new Promise((r) => setTimeout(r, 20))
    expect(w.text()).toContain('共 0 座位')
    w.unmount()
  })

  it('框选仅选中：onMouseUp 后 selected 填充矩形', async () => {
    const w = factory([])
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))

    vm.boxStart = { x: 0, y: 0 }
    vm.boxEnd = { x: 1, y: 1 }
    await vm.onMouseUp({} as MouseEvent)
    await new Promise((r) => setTimeout(r, 20))

    expect(vm.selected.size).toBe(4) // (0,0)(1,0)(0,1)(1,1)
    expect(vm.selected.has('0,0')).toBe(true)
    expect(vm.selected.has('1,1')).toBe(true)
    // 框选不自动创建
    expect(mockApi.batchUpsertSeats).not.toHaveBeenCalled()
    w.unmount()
  })

  it('创建选中：createSelected 调 batchUpsertSeats 并合并', { timeout: 15000 }, async () => {
    const w = factory([])
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))

    mockApi.batchUpsertSeats.mockResolvedValue({
      created: [
        makeSeat(10, 1, 0, 0, null),
        makeSeat(11, 1, 1, 0, null),
      ],
      updated: [],
      skipped: [],
    })

    vm.selected = new Set(['0,0', '1,0'])
    await vm.createSelected()
    await new Promise((r) => setTimeout(r, 20))

    expect(mockApi.batchUpsertSeats).toHaveBeenCalled()
    const call = mockApi.batchUpsertSeats.mock.calls[0]
    expect(call[0]).toBe(1) // roomId
    expect(call[1].items.length).toBe(2)
    expect(vm.seats.has('0,0')).toBe(true)
    expect(vm.seats.has('1,0')).toBe(true)
    w.unmount()
  })

  it('删除选中：deleteSelected 调用 deleteSeat', { timeout: 15000 }, async () => {
    const w = factory()
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))

    // (1,1) 是未编号座位 id=4
    vm.selected = new Set(['1,1'])
    await vm.deleteSelected()
    await new Promise((r) => setTimeout(r, 20))

    expect(mockApi.deleteSeat).toHaveBeenCalled()
    expect(vm.seats.has('1,1')).toBe(false)
    w.unmount()
  })

  it('单点编辑：startEditCell 打开编辑框，saveEditCell 保存编号', { timeout: 15000 }, async () => {
    const w = factory()
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))

    // (1,1) 是未编号座位 id=4
    vm.startEditCell(1, 1)
    expect(vm.editingCell).not.toBeNull()
    expect(vm.editingCell.x).toBe(1)
    expect(vm.editingCell.y).toBe(1)

    mockApi.batchUpsertSeats.mockResolvedValue({
      created: [],
      updated: [makeSeat(4, 1, 1, 1, 55)],
      skipped: [],
    })
    vm.editInput = '55'
    await vm.saveEditCell()
    await new Promise((r) => setTimeout(r, 20))

    expect(mockApi.batchUpsertSeats).toHaveBeenCalled()
    const call = mockApi.batchUpsertSeats.mock.calls[0]
    expect(call[1].items[0].seat_no).toBe(55)
    expect(vm.seats.get('1,1').seat_no).toBe(55)
    // 编辑框关闭
    expect(vm.editingCell).toBeNull()
    w.unmount()
  })

  it('单点编辑：留空保存 = 清除编号', { timeout: 15000 }, async () => {
    const w = factory()
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))

    // (0,0) 是已编号座位 id=1
    vm.startEditCell(0, 0)
    vm.editInput = ''
    mockApi.batchUpsertSeats.mockResolvedValue({
      created: [],
      updated: [makeSeat(1, 1, 0, 0, null)],
      skipped: [],
    })
    await vm.saveEditCell()
    await new Promise((r) => setTimeout(r, 20))

    expect(vm.seats.get('0,0').seat_no).toBeNull()
    w.unmount()
  })

  it('视口渲染：只渲染可视区附近格子', async () => {
    const w = factory()
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))
    const cells = vm.cellsToRender as Array<{ x: number; y: number }>
    expect(cells.length).toBeLessThan(2000)
    w.unmount()
  })

  it('批量故障禁用与恢复可用：调用 setSeatsDisabled 更新本地状态与计数', { timeout: 15000 }, async () => {
    mockApi.setSeatsDisabled.mockReset()
    const w = factory()
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))

    vm.selected = new Set(['0,0', '1,0'])
    vm.faultReasonInput = '  黑屏未亮  '
    mockApi.setSeatsDisabled.mockResolvedValueOnce({
      count: 2,
      updated: [
        makeSeat(1, 1, 0, 0, 1, true, '黑屏未亮'),
        makeSeat(2, 1, 1, 0, 2, true, '黑屏未亮'),
      ],
    })
    await vm.toggleSelectedDisabled(true)
    await new Promise((r) => setTimeout(r, 20))

    expect(mockApi.setSeatsDisabled).toHaveBeenCalledWith([1, 2], true, '黑屏未亮')
    expect(vm.disabledCount).toBe(2)
    expect(vm.faultReasonInput).toBe('')
    expect(w.text()).toContain('故障禁用 2')

    // 恢复其中一个座位
    vm.selected = new Set(['0,0'])
    mockApi.setSeatsDisabled.mockResolvedValueOnce({
      count: 1,
      updated: [makeSeat(1, 1, 0, 0, 1, false, null)],
    })
    await vm.toggleSelectedDisabled(false)
    await new Promise((r) => setTimeout(r, 20))

    expect(mockApi.setSeatsDisabled).toHaveBeenLastCalledWith([1], false, null)
    expect(vm.disabledCount).toBe(1)
    expect(vm.seats.get('0,0').disabled).toBe(false)
    expect(vm.seats.get('0,0').disabled_reason).toBeNull()
    w.unmount()
  })

  it('双击单座编辑弹窗：支持勾选故障禁用与原因，取消勾选清空原因，超 200 字拒绝提交', { timeout: 15000 }, async () => {
    mockApi.batchUpsertSeats.mockReset()
    const w = factory()
    await new Promise((r) => setTimeout(r, 20))
    const vm = w.vm as unknown as any
    setCanvasSize(vm)
    await new Promise((r) => setTimeout(r, 20))

    vm.startEditCell(0, 0)
    expect(vm.editDisabled).toBe(false)
    vm.editDisabled = true
    vm.editDisabledReason = '屏幕竖线坏条'
    mockApi.batchUpsertSeats.mockResolvedValueOnce({
      created: [],
      updated: [makeSeat(1, 1, 0, 0, 1, true, '屏幕竖线坏条')],
      skipped: [],
    })
    await vm.saveEditCell()
    await new Promise((r) => setTimeout(r, 20))

    expect(mockApi.batchUpsertSeats).toHaveBeenCalledWith(1, {
      items: [{ x: 0, y: 0, seat_no: 1, disabled: true, disabled_reason: '屏幕竖线坏条' }],
    })
    expect(vm.seats.get('0,0').disabled).toBe(true)
    expect(vm.seats.get('0,0').disabled_reason).toBe('屏幕竖线坏条')

    // 保持禁用状态但清空原因：应显式传空串 "" 以便后端清空原故障原因（而非传 null 导致后端误判为省略字段）
    vm.startEditCell(0, 0)
    expect(vm.editDisabled).toBe(true)
    expect(vm.editDisabledReason).toBe('屏幕竖线坏条')
    vm.editDisabledReason = '   '
    mockApi.batchUpsertSeats.mockResolvedValueOnce({
      created: [],
      updated: [makeSeat(1, 1, 0, 0, 1, true, null)],
      skipped: [],
    })
    await vm.saveEditCell()
    await new Promise((r) => setTimeout(r, 20))
    expect(mockApi.batchUpsertSeats).toHaveBeenLastCalledWith(1, {
      items: [{ x: 0, y: 0, seat_no: 1, disabled: true, disabled_reason: '' }],
    })
    expect(vm.seats.get('0,0').disabled).toBe(true)
    expect(vm.seats.get('0,0').disabled_reason).toBeNull()

    // 超 200 字拦截（不发请求，不关弹窗）
    vm.startEditCell(0, 0)
    expect(vm.editDisabled).toBe(true)
    vm.editDisabledReason = '坏'.repeat(201)
    await vm.saveEditCell()
    expect(mockApi.batchUpsertSeats).toHaveBeenCalledTimes(2)
    expect(vm.editingCell).not.toBeNull()

    // 取消勾选恢复正常，清空 disabled_reason
    vm.editDisabled = false
    mockApi.batchUpsertSeats.mockResolvedValueOnce({
      created: [],
      updated: [makeSeat(1, 1, 0, 0, 1, false, null)],
      skipped: [],
    })
    await vm.saveEditCell()
    await new Promise((r) => setTimeout(r, 20))
    expect(mockApi.batchUpsertSeats).toHaveBeenLastCalledWith(1, {
      items: [{ x: 0, y: 0, seat_no: 1, disabled: false, disabled_reason: null }],
    })
    w.unmount()
  })
})
