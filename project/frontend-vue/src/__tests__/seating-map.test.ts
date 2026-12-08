import { flushPromises, mount } from '@vue/test-utils'
import { describe, expect, it, vi } from 'vitest'

import RoomAccordion from '@/components/contests/RoomAccordion.vue'
import VisualSeatPicker from '@/components/contests/VisualSeatPicker.vue'
import TrackerRoomMap from '@/components/live-tracker/TrackerRoomMap.vue'
import RoomImportDialog from '@/components/rooms/RoomImportDialog.vue'
import { assignableIssueLabel } from '@/constants/roomAssignability'
import type { RoomAssignmentGroup } from '@/types/contest'
import type { TrackerRoomLayout } from '@/types/liveTracker'

vi.mock('vue-sonner', () => ({
  toast: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}))

const importRoomsConfigMock = vi.fn()
vi.mock('@/api/rooms', () => ({
  importRoomsConfig: (...args: unknown[]) => importRoomsConfigMock(...args),
}))

describe('RoomAccordion 2D irregular seat map & fault-disabled seats', () => {
  it('renders irregular segmented layout with aisles, unnumbered placeholder seats, disabled seats, and blocks clicking disabled seat', async () => {
    const rooms: RoomAssignmentGroup[] = [
      {
        room_id: 1,
        room_name: '图文 301（分段）',
        total_seats: 2,
        disabled_count: 1,
        assigned_count: 1,
        seats: [
          { id: 101, x: 1, y: 1, seat_no: 1 },
          // x=2 is an empty aisle!
          { id: 102, x: 3, y: 1, seat_no: 2 },
          { id: 103, x: 1, y: 2, seat_no: null }, // unnumbered placeholder
          { id: 104, x: 3, y: 2, seat_no: 3, disabled: true, disabled_reason: '黑屏未亮' },
        ],
        assignments: [
          {
            id: 1,
            seat_id: 101,
            seat_label: '1',
            seat_no: 1,
            room_id: 1,
            room_name: '图文 301（分段）',
            registration_id: 11,
            registration_data: {
              name: '锦绣松江',
              school: '东华大学',
              __source__: '正式组',
            },
          },
        ],
      },
    ]

    const wrapper = mount(RoomAccordion, {
      props: {
        rooms,
        unassignedCount: 1,
        editable: true,
        sourceGroups: { 正式组: '正式组' },
      },
    })

    // First room is expanded by default
    expect(wrapper.text()).toContain('平面图')
    expect(wrapper.text()).toContain('明细表')
    expect(wrapper.text()).toContain('锦绣松江')
    expect(wrapper.text()).toContain('故障禁用')
    expect(wrapper.text()).toContain('未编号占位')
    expect(wrapper.text()).toContain('1 故障禁用')

    // Verify 4 rendered seat buttons in the 2D map grid (skipping empty aisle at x=2,y=1)
    const mapGrid = wrapper.find('div[style*="grid-template-columns"]')
    const seatButtons = mapGrid.findAll('button')
    expect(seatButtons).toHaveLength(4)
    expect(seatButtons.some((b) => (b.attributes('title') ?? '').includes('东华大学 - 锦绣松江'))).toBe(true)
    expect(seatButtons.some((b) => (b.attributes('title') ?? '').includes('未编号占位座'))).toBe(true)

    const disabledBtn = seatButtons.find((b) => (b.attributes('title') ?? '').includes('故障禁用：黑屏未亮'))
    expect(disabledBtn).toBeTruthy()
    expect(disabledBtn!.attributes('disabled')).toBeDefined()
    expect(disabledBtn!.text()).toContain('3')
    expect(disabledBtn!.text()).toContain('故')
    expect(disabledBtn!.html()).toContain('line-through')

    await disabledBtn!.trigger('click')
    expect(wrapper.emitted('select-assigned')).toBeUndefined()
    expect(wrapper.emitted('click-empty-seat')).toBeUndefined()

    wrapper.unmount()
  })
})

describe('VisualSeatPicker fault-disabled seats', () => {
  it('disables clicking fault-disabled seats while allowing normal empty seats', async () => {
    const rooms: RoomAssignmentGroup[] = [
      {
        room_id: 1,
        room_name: '信息楼 401',
        total_seats: 1,
        disabled_count: 1,
        assigned_count: 0,
        assignable: true,
        seats: [
          { id: 201, x: 1, y: 1, seat_no: 1, disabled: false },
          { id: 202, x: 2, y: 1, seat_no: 2, disabled: true, disabled_reason: '屏幕竖线坏条' },
        ],
        assignments: [],
      },
    ]

    const wrapper = mount(VisualSeatPicker, {
      props: {
        rooms,
        modelValue: null,
        allowSwap: true,
      },
    })

    const faultyBtn = wrapper.find('button[title*="故障禁用：屏幕竖线坏条"]')
    expect(faultyBtn.exists()).toBe(true)
    expect(faultyBtn.attributes('disabled')).toBeDefined()
    expect(faultyBtn.text()).toContain('故')
    await faultyBtn.trigger('click')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    const normalBtn = wrapper.find('button[title*="座位 #1 · 空座"]')
    expect(normalBtn.exists()).toBe(true)
    await normalBtn.trigger('click')
    expect(wrapper.emitted('update:modelValue')).toEqual([[201]])

    wrapper.unmount()
  })
})

describe('TrackerRoomMap fault-disabled seats', () => {
  it('renders fault-disabled legend, badge, and detail panel with reason on click', async () => {
    const rooms: TrackerRoomLayout[] = [
      {
        room_id: 1,
        room_name: '图文 301',
        seats: [
          { id: 301, x: 1, y: 1, seat_no: 1, disabled: false },
          { id: 302, x: 2, y: 1, seat_no: 2, disabled: true, disabled_reason: '黑屏未亮' },
        ],
        assignments: [],
      },
    ]

    const wrapper = mount(TrackerRoomMap, {
      props: {
        rooms,
        tasks: [],
        isReplay: false,
      },
    })

    expect(wrapper.text()).toContain('故障禁用')
    const faultyCell = wrapper.findAll('button').find((b) => b.text().includes('#2') && b.text().includes('故障'))
    expect(faultyCell).toBeTruthy()
    expect(faultyCell!.html()).toContain('line-through')

    await faultyCell!.trigger('click')
    expect(wrapper.text()).toContain('故障禁用座位')
    expect(wrapper.text()).toContain('状态：故障禁用（黑屏未亮）')

    wrapper.unmount()
  })
})

describe('RoomImportDialog & roomAssignability', () => {
  it('maps all_disabled assignable issue label to Chinese copy', () => {
    expect(assignableIssueLabel('all_disabled')).toBe('座位均已故障禁用')
  })

  it('imports legacy and fault-disabled JSON, shows fault count, and drops disabled_reason when disabled=false', async () => {
    importRoomsConfigMock.mockReset()
    importRoomsConfigMock.mockResolvedValue({
      created_count: 1,
      overwritten_count: 0,
      skipped_count: 0,
      created: [],
      overwritten: [],
      skipped: [],
      errors: [],
    })

    const wrapper = mount(RoomImportDialog, {
      props: {
        open: true,
        existingNames: [],
      },
      global: {
        stubs: {
          Dialog: { template: '<div><slot /></div>' },
          DialogContent: { template: '<div><slot /></div>' },
          DialogHeader: { template: '<div><slot /></div>' },
          DialogTitle: { template: '<h1><slot /></h1>' },
          DialogDescription: { template: '<p><slot /></p>' },
          DialogFooter: { template: '<div><slot /></div>' },
        },
      },
    })

    const payload = {
      schema: 'nekovisi-rooms/1',
      rooms: [
        {
          name: '信息楼 301',
          seats: [
            { x: 1, y: 1, seat_no: 1 },
            { x: 2, y: 1, seat_no: 2, disabled: true, disabled_reason: '  黑屏未亮  ' },
            { x: 3, y: 1, seat_no: 3, disabled: false, disabled_reason: '应忽略' },
          ],
        },
      ],
    }

    const fakeFile = {
      name: 'rooms.json',
      text: async () => JSON.stringify(payload),
    } as unknown as File

    const input = wrapper.find('input[type="file"]')
    Object.defineProperty(input.element, 'files', { value: [fakeFile], configurable: true })
    await input.trigger('change')
    await flushPromises()

    expect(wrapper.text()).toContain('信息楼 301')
    expect(wrapper.text()).toContain('1 故障')

    const importBtn = wrapper.findAll('button').find((b) => b.text().includes('导入'))
    expect(importBtn).toBeTruthy()
    await importBtn!.trigger('click')
    await flushPromises()

    expect(importRoomsConfigMock).toHaveBeenCalledTimes(1)
    const sent = importRoomsConfigMock.mock.calls[0][0]
    expect(sent.rooms[0].seats).toEqual([
      { x: 1, y: 1, seat_no: 1 },
      { x: 2, y: 1, seat_no: 2, disabled: true, disabled_reason: '黑屏未亮' },
      { x: 3, y: 1, seat_no: 3 },
    ])

    wrapper.unmount()
  })
})
