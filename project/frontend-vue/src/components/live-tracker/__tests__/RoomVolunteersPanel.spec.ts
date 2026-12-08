// @vitest-environment happy-dom
import { flushPromises, mount } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const toastSuccess = vi.fn()
const toastError = vi.fn()

vi.mock('vue-sonner', () => ({
  toast: {
    success: (...args: unknown[]) => toastSuccess(...args),
    error: (...args: unknown[]) => toastError(...args),
    warning: vi.fn(),
    info: vi.fn(),
  },
}))

import RoomVolunteersPanel from '@/components/live-tracker/RoomVolunteersPanel.vue'
import type { LiveTrackerRoomVolunteer } from '@/types/liveTracker'

function makeVol(id: number, roomKey: string, qq: string, name: string): LiveTrackerRoomVolunteer {
  return {
    id,
    session_id: 9,
    room_key: roomKey,
    volunteer_qq: qq,
    volunteer_name: name,
    created_at: '2026-01-01T00:00:00Z',
    updated_at: '2026-01-01T00:00:00Z',
  }
}

describe('RoomVolunteersPanel', () => {
  const originalFetch = globalThis.fetch

  beforeEach(() => {
    toastSuccess.mockReset()
    toastError.mockReset()
  })

  afterEach(() => {
    globalThis.fetch = originalFetch
    vi.restoreAllMocks()
    document.body.innerHTML = ''
  })

  it('highlights unattended known rooms, shows coverage stats, and preserves unknown bound rooms', () => {
    const wrapper = mount(RoomVolunteersPanel, {
      props: {
        sessionId: 9,
        knownRooms: ['1号学院楼 141', '1号学院楼 242'],
        volunteers: [
          makeVol(1, '1号学院楼 242', '100001', '小王'),
          makeVol(2, '临时机房 305', '100002', '小李'),
        ],
      },
    })

    const text = wrapper.text()
    expect(text).toContain('2 人值守')
    expect(text).toContain('已覆盖 1 / 2 机房')
    expect(text).toContain('1 间暂无人值守')
    expect(text).toContain('暂无人值守（新任务不 @ 人）')
    expect(text).toContain('未在座位表')
    expect(text).toContain('小王 (100001)')
    expect(text).toContain('小李 (100002)')

    // 无人值守机房卡片带琥珀色高亮边框类
    const unattendedCard = wrapper
      .findAll('.rounded-lg.border')
      .find((el) => el.text().includes('1号学院楼 141'))
    expect(unattendedCard).toBeTruthy()
    expect(unattendedCard!.classes()).toContain('border-amber-500/60')
  })

  it('prefills room, validates empty fields, and submits add-binding form to API', async () => {
    const returnedVols = [
      makeVol(1, '1号学院楼 242', '100001', '小王'),
      makeVol(2, '1号学院楼 141', '200002', '小张'),
    ]
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          ok: true,
          bound_rooms: ['1号学院楼 141'],
          items: [returnedVols[1]],
          room_volunteers: returnedVols,
          data_revision: 3,
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    globalThis.fetch = fetchMock as typeof fetch

    const wrapper = mount(RoomVolunteersPanel, {
      props: {
        sessionId: 9,
        knownRooms: ['1号学院楼 141', '1号学院楼 242'],
        volunteers: [returnedVols[0]],
      },
    })

    // 1. 空提交校验：不调接口并提示错误
    await wrapper.find('form').trigger('submit')
    expect(fetchMock).not.toHaveBeenCalled()
    expect(toastError).toHaveBeenCalledWith(expect.stringContaining('机房号'))

    // 2. 点击 1号学院楼 141 卡片的「+ 绑定」自动填入机房输入框
    const card141 = wrapper
      .findAll('.rounded-lg.border')
      .find((el) => el.text().includes('1号学院楼 141'))!
    const prefillBtn = card141.findAll('button').find((b) => b.text().includes('+ 绑定'))!
    await prefillBtn.trigger('click')

    const inputs = wrapper.findAll('form input')
    expect((inputs[0].element as HTMLInputElement).value).toBe('1号学院楼 141')

    // 未填 QQ 提交：拦截并提示
    toastError.mockReset()
    await wrapper.find('form').trigger('submit')
    expect(fetchMock).not.toHaveBeenCalled()
    expect(toastError).toHaveBeenCalledWith(expect.stringContaining('QQ'))

    // 3. 非法 QQ 格式（非数字 / 不足 5 位 / 超过 15 位）：前端拦截不发 POST 并提示错误
    for (const badQq of ['abc', '1234', '1234567890123456']) {
      toastError.mockReset()
      await inputs[1].setValue('小张')
      await inputs[2].setValue(badQq)
      await wrapper.find('form').trigger('submit')
      expect(fetchMock).not.toHaveBeenCalled()
      expect(toastError).toHaveBeenCalledWith(expect.stringContaining('5~15 位纯数字'))
    }

    // 4. 填写合法昵称和 QQ 提交表单 -> 发起 POST 并触发 updated 事件、清空姓名与 QQ
    await inputs[1].setValue('小张')
    await inputs[2].setValue('200002')
    await wrapper.find('form').trigger('submit')
    await flushPromises()

    expect(fetchMock).toHaveBeenCalledTimes(1)
    const [url, init] = fetchMock.mock.calls[0]
    expect(url).toBe('/api/live-tracker/sessions/9/room-volunteers')
    expect(init?.method).toBe('POST')
    expect(JSON.parse(String(init?.body))).toEqual({
      room_key: '1号学院楼 141',
      volunteer_qq: '200002',
      volunteer_name: '小张',
      replace_existing: false,
    })

    expect(wrapper.emitted('updated')).toBeTruthy()
    expect(wrapper.emitted('updated')![0]).toEqual([returnedVols])
    expect(toastSuccess).toHaveBeenCalled()
    expect((inputs[1].element as HTMLInputElement).value).toBe('')
    expect((inputs[2].element as HTMLInputElement).value).toBe('')
  })

  it('removes a single volunteer binding via DELETE API and emits updated', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          ok: true,
          deleted_id: 11,
          room_volunteers: [],
          data_revision: 4,
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    globalThis.fetch = fetchMock as typeof fetch

    const wrapper = mount(RoomVolunteersPanel, {
      props: {
        sessionId: 9,
        knownRooms: ['242'],
        volunteers: [makeVol(11, '242', '100001', '小王')],
      },
    })

    const removeBtn = wrapper.find('button[title="移除 小王 (100001)"]')
    expect(removeBtn.exists()).toBe(true)
    await removeBtn.trigger('click')
    await flushPromises()

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(fetchMock.mock.calls[0][0]).toBe('/api/live-tracker/sessions/9/room-volunteers/11')
    expect(fetchMock.mock.calls[0][1]?.method).toBe('DELETE')
    expect(wrapper.emitted('updated')?.[0]).toEqual([[]])
    expect(toastSuccess).toHaveBeenCalled()
  })

  it('requires confirmation before clearing all bindings and calls DELETE when confirmed', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          ok: true,
          room_volunteers: [],
          data_revision: 5,
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      ),
    )
    globalThis.fetch = fetchMock as typeof fetch

    const wrapper = mount(RoomVolunteersPanel, {
      props: {
        sessionId: 9,
        knownRooms: ['242'],
        volunteers: [
          makeVol(11, '242', '100001', '小王'),
          makeVol(12, '242', '100002', '小李'),
        ],
      },
    })

    const clearBtn = wrapper.findAll('button').find((b) => b.text().includes('一键清空全部绑定'))!
    expect(clearBtn.exists()).toBe(true)

    // 1. 取消确认：不调用接口
    const confirmSpy = vi.fn().mockReturnValueOnce(false).mockReturnValueOnce(true)
    vi.stubGlobal('confirm', confirmSpy)
    await clearBtn.trigger('click')
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalledTimes(1)
    expect(fetchMock).not.toHaveBeenCalled()

    // 2. 确认清空：调用 DELETE /room-volunteers 并触发 updated([])
    await clearBtn.trigger('click')
    await flushPromises()
    expect(confirmSpy).toHaveBeenCalledTimes(2)
    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(fetchMock.mock.calls[0][0]).toBe('/api/live-tracker/sessions/9/room-volunteers')
    expect(fetchMock.mock.calls[0][1]?.method).toBe('DELETE')
    expect(wrapper.emitted('updated')?.[0]).toEqual([[]])
    vi.unstubAllGlobals()
  })
})
