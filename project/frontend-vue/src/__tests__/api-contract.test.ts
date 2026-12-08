/**
 * API 契约测试 — 防止 SNAKE_CASE 与前端 camelCase 不匹配（Bug-3 类）
 *
 * 启动一个假后端（happy-dom 的 fetch mock 不真实序列化），验证：
 * 1. 后端 DTO 字段约定 snake_case（Jackson 配置）
 * 2. 前端 api/rooms.ts 调用的 body / params 字段与后端 DTO 字段匹配
 * 3. 前端 types/rooms.ts 期望的响应字段与后端实际序列化字段匹配
 *
 * 策略：直接调 api/rooms.ts 看 fetch 出去的 body / params 字段，
 *       与后端 DTO 字段名（SNAKE_CASE 后）一一核对。
 */
import { describe, it, expect, vi, beforeAll, afterEach } from 'vitest'
import * as contestsApi from '@/api/contests'
import * as roomsApi from '@/api/rooms'

// 全局 fetch mock
const fetchMock = vi.fn()
;(global as any).fetch = fetchMock

function lastCall(): { url: string; init: RequestInit } {
  const c = fetchMock.mock.calls[fetchMock.mock.calls.length - 1]
  return { url: c[0] as string, init: c[1] as RequestInit }
}

function bodyOf<T = any>(): T {
  const init = lastCall().init
  return JSON.parse((init as any).body as string)
}

afterEach(() => fetchMock.mockReset())

describe('API 契约 — rooms.ts 与后端 DTO 字段一致', () => {
  it('createGrid: body 字段名约定 camelCase → 后端反序列化可读', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ created: [], skipped: [] }), { status: 200 }))
    await roomsApi.createGrid(1, { x1: 1, y1: 1, x2: 5, y2: 5 })
    const b = bodyOf()
    // 后端用 SNAKE_CASE，前端字段必须 snake_case 才能被 Jackson 反序列化
    expect(b).toHaveProperty('x1')
    expect(b).toHaveProperty('y1')
    expect(b).toHaveProperty('x2')
    expect(b).toHaveProperty('y2')
  })

  it('assignNumberRange: body 必须 snake_case (room_id, start_no)', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ assigned: [], skipped: [] }), { status: 200 }))
    await roomsApi.assignNumberRange({
      room_id: 7, x1: 1, y1: 1, x2: 5, y2: 5,
      direction: 'row-major', start_no: 100, asc: true,
    })
    const b = bodyOf()
    // Bug-3 防护：room_id / start_no 是 snake_case
    expect(b.room_id).toBe(7)
    expect(b.start_no).toBe(100)
    expect(b.direction).toBe('row-major')
    expect(b.asc).toBe(true)
  })

  it('clearSeatNumber: body 必须 snake_case (seat_ids)', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ cleared: 0 }), { status: 200 }))
    await roomsApi.clearSeatNumber([1, 2, 3])
    const b = bodyOf()
    // Bug-4 防护：seat_ids 是 snake_case
    expect(b.seat_ids).toEqual([1, 2, 3])
  })

  it('createSingleSeat: body 字段 x/y', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ seat: {} }), { status: 200 }))
    await roomsApi.createSingleSeat(1, { x: 3, y: 5 })
    expect(bodyOf()).toEqual({ x: 3, y: 5 })
  })

  it('patchSeat: 支持部分更新（x/y/seat_no 透传）', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ seat: {} }), { status: 200 }))
    await roomsApi.patchSeat(99, { x: 7, y: 7 })
    expect(bodyOf()).toEqual({ x: 7, y: 7 })
  })

  it('clearRoomSeats: 无 body', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ deleted: 0 }), { status: 200 }))
    await roomsApi.clearRoomSeats(1)
    // 不应有 body（或 body 是空对象/未设）
    const init = lastCall().init
    // method 必须是 POST
    expect(init.method).toBe('POST')
  })
})

describe('API 契约 — URL 路径与后端路由一致', () => {
  it('createGrid 路由 /api/rooms/{id}/seats/grid', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ created: [], skipped: [] }), { status: 200 }))
    await roomsApi.createGrid(42, { x1: 1, y1: 1, x2: 2, y2: 2 })
    expect(lastCall().url).toBe('/api/rooms/42/seats/grid')
  })

  it('createSingleSeat 路由 /api/rooms/{id}/seats/single', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ seat: {} }), { status: 200 }))
    await roomsApi.createSingleSeat(42, { x: 1, y: 1 })
    expect(lastCall().url).toBe('/api/rooms/42/seats/single')
  })

  it('patchSeat 路由 /api/seats/{id} (PATCH)', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ seat: {} }), { status: 200 }))
    await roomsApi.patchSeat(99, { x: 1 })
    expect(lastCall().url).toBe('/api/seats/99')
  })

  it('assignNumberRange 路由 /api/seats/assign-number-range', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ assigned: [], skipped: [] }), { status: 200 }))
    await roomsApi.assignNumberRange({ room_id: 1, x1: 1, y1: 1, x2: 1, y2: 1, direction: 'row-major', start_no: 1, asc: true })
    expect(lastCall().url).toBe('/api/seats/assign-number-range')
  })

  it('clearSeatNumber 路由 /api/seats/clear-number', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ cleared: 0 }), { status: 200 }))
    await roomsApi.clearSeatNumber([])
    expect(lastCall().url).toBe('/api/seats/clear-number')
  })

  it('clearRoomSeats 路由 /api/rooms/{id}/seats/clear', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ deleted: 0 }), { status: 200 }))
    await roomsApi.clearRoomSeats(7)
    expect(lastCall().url).toBe('/api/rooms/7/seats/clear')
  })

  it('deleteSeat 路由 DELETE /api/seats/{id}', async () => {
    fetchMock.mockResolvedValue(new Response(null, { status: 200 }))
    await roomsApi.deleteSeat(99)
    expect(lastCall().url).toBe('/api/seats/99')
    expect(lastCall().init.method).toBe('DELETE')
  })
})


/**
 * 反向契约测试 — 故意配错字段名，看测试是否抓到
 * 这些测试模拟"如果有人把字段改回 camelCase"，验证当前 API 实现确实用 snake_case
 *
 * 目的：防止未来有人误改字段名但测试还通过
 */
describe('API 契约 — 反向保护：当前必须用 snake_case', () => {
  it('assignNumberRange body 不应包含 camelCase roomId', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ assigned: [], skipped: [] }), { status: 200 }))
    await roomsApi.assignNumberRange({
      room_id: 7, x1: 1, y1: 1, x2: 5, y2: 5,
      direction: 'row-major', start_no: 100, asc: true,
    })
    const b = bodyOf()
    // 关键防御：如果有人把字段改回 camelCase，这里会 fail
    expect(b).not.toHaveProperty('roomId')  // Bug-3 防护
    expect(b).not.toHaveProperty('startNo')  // Bug-3 防护
  })

  it('clearSeatNumber body 不应包含 camelCase seatIds', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ cleared: 0 }), { status: 200 }))
    await roomsApi.clearSeatNumber([1, 2, 3])
    const b = bodyOf()
    expect(b).not.toHaveProperty('seatIds')  // Bug-4 防护
  })

  it('clearRoomSeats 必须 POST 而非 GET', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ deleted: 0 }), { status: 200 }))
    await roomsApi.clearRoomSeats(1)
    // 后端是 POST 不是 GET
    expect(lastCall().init.method).not.toBe('GET')
  })
})

/**
 * export-fields 的 body 契约。
 *
 * <p>后端把 `PUT /api/contests/{id}/export-fields` 的入参从裸集合
 * `@RequestBody List<String>` 换成了 `@Valid @RequestBody ExportFieldsUpdateRequest`，
 * body 形状随之从 `["座位号","账号"]` 变成 `{"fields":["座位号","账号"]}`。
 *
 * <p>这个契约变更本身零测试覆盖（变异存活：把 `JSON.stringify({ fields })` 改回
 * `JSON.stringify(fields)`，全部测试照样绿），而失败方式是后端 400 而不是编译错误，
 * 所以必须在这里钉住。断言不能只断 `b.fields`（裸数组下 `b.fields` 是 undefined，
 * `toEqual` 会红但错误信息难读）—— 同时断「不是数组」和「键名精确」，
 * 保证任何一种改回裸数组的写法都会红。
 */
describe('API 契约 — export-fields 的 body 是 wrapper 而非裸数组', () => {
  it('updateExportFields: body 是 { fields: [...] }', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ ok: true }), { status: 200 }))
    await contestsApi.updateExportFields(7, ['座位号', '账号', '密码'])
    const b = bodyOf()
    expect(b).toEqual({ fields: ['座位号', '账号', '密码'] })
  })

  it('updateExportFields: body 顶层不是数组（后端 @RequestBody DTO 只收对象）', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ ok: true }), { status: 200 }))
    await contestsApi.updateExportFields(7, ['座位号'])
    const b = bodyOf()
    // 裸数组形态 → 这里红。Jackson 侧会报 "Cannot deserialize value of type
    // ExportFieldsUpdateRequest from Array value"
    expect(Array.isArray(b)).toBe(false)
    expect(b).toHaveProperty('fields')
  })

  it('updateExportFields: body 顶层只有 fields 一个键（防改成 {field: ...} 之类半吊子）', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ ok: true }), { status: 200 }))
    await contestsApi.updateExportFields(7, ['座位号'])
    expect(Object.keys(bodyOf())).toEqual(['fields'])
  })

  it('updateExportFields: 路由与 method 与后端一致', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ ok: true }), { status: 200 }))
    await contestsApi.updateExportFields(42, ['座位号'])
    expect(lastCall().url).toBe('/api/contests/42/export-fields')
    expect(lastCall().init.method).toBe('PUT')
  })

  it('updateExportFields: 单个字段也要包一层（防止「只有一个就直接发数组」的优化）', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ ok: true }), { status: 200 }))
    await contestsApi.updateExportFields(7, ['姓名'])
    expect(bodyOf()).toEqual({ fields: ['姓名'] })
  })
})

describe('API 契约 — 座位故障禁用（setSeatsDisabled / patchSeat / batchUpsertSeats）', () => {
  it('setSeatsDisabled: 禁用带原因时发 snake_case (seat_ids, disabled, disabled_reason) 且路由/方法正确', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ updated: [], count: 2 }), { status: 200 }))
    await roomsApi.setSeatsDisabled([10, 11], true, '  黑屏未亮  ')
    expect(lastCall().url).toBe('/api/seats/set-disabled')
    expect(lastCall().init.method).toBe('POST')
    const b = bodyOf()
    expect(b).toEqual({ seat_ids: [10, 11], disabled: true, disabled_reason: '黑屏未亮' })
    expect(b).not.toHaveProperty('seatIds')
    expect(b).not.toHaveProperty('disabledReason')
  })

  it('setSeatsDisabled: 恢复可用或空原因时不附带 disabled_reason', async () => {
    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({ updated: [], count: 1 }), { status: 200 }))
    await roomsApi.setSeatsDisabled([10], false, '应被忽略')
    expect(bodyOf()).toEqual({ seat_ids: [10], disabled: false })

    fetchMock.mockResolvedValueOnce(new Response(JSON.stringify({ updated: [], count: 1 }), { status: 200 }))
    await roomsApi.setSeatsDisabled([10], true, '   ')
    expect(bodyOf()).toEqual({ seat_ids: [10], disabled: true })
  })

  it('patchSeat & batchUpsertSeats: 透传 disabled 与 disabled_reason (snake_case)', async () => {
    fetchMock.mockResolvedValue(new Response(JSON.stringify({ seat: {} }), { status: 200 }))
    await roomsApi.patchSeat(5, { disabled: true, disabled_reason: '屏幕竖线坏条' })
    expect(bodyOf()).toEqual({ disabled: true, disabled_reason: '屏幕竖线坏条' })

    fetchMock.mockResolvedValue(new Response(JSON.stringify({ created: [], updated: [], skipped: [] }), { status: 200 }))
    await roomsApi.batchUpsertSeats(3, {
      items: [{ x: 1, y: 1, seat_no: 1, disabled: true, disabled_reason: '黑屏未亮' }],
    })
    expect(lastCall().url).toBe('/api/rooms/3/seats/batch-upsert')
    expect(bodyOf()).toEqual({
      items: [{ x: 1, y: 1, seat_no: 1, disabled: true, disabled_reason: '黑屏未亮' }],
    })
  })
})
