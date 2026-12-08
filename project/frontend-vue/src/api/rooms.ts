import { request } from './http'

import type {
  AssignNumberRangeRequest,
  AssignNumberRangeResponse,
  ExportedRoomConfig,
  Room,
  RoomImportConflictStrategy,
  RoomsExportPackage,
  RoomsImportResult,
  SeatBatchCreate,
  SeatBatchUpsertRequest,
  SeatBatchUpsertResponse,
  SeatGridCreateRequest,
  SeatGridCreateResponse,
  SeatPatchRequest,
  SeatSingleCreateRequest,
} from '@/types/rooms'

/** GET /api/rooms/ */
export function listRooms(): Promise<Room[]> {
  return request<Room[]>('/api/rooms/')
}

/** POST /api/rooms/ */
export function createRoom(data: { name: string }): Promise<Room> {
  return request<Room>('/api/rooms/', { method: 'POST', body: JSON.stringify(data) })
}

/** PUT /api/rooms/{id} */
export function updateRoom(id: number, data: { name: string }): Promise<Room> {
  return request<Room>(`/api/rooms/${id}`, { method: 'PUT', body: JSON.stringify(data) })
}

/** DELETE /api/rooms/{id} */
export function deleteRoom(id: number): Promise<void> {
  return request<void>(`/api/rooms/${id}`, { method: 'DELETE' })
}

/** POST /api/rooms/{roomId}/seats（追加，兼容旧端点） */
export function addSeats(roomId: number, data: SeatBatchCreate): Promise<unknown> {
  return request(`/api/rooms/${roomId}/seats`, { method: 'POST', body: JSON.stringify(data) })
}

/** PUT /api/rooms/{roomId}/seats（全量替换，兼容旧端点） */
export function replaceSeats(roomId: number, data: SeatBatchCreate): Promise<unknown> {
  return request(`/api/rooms/${roomId}/seats`, { method: 'PUT', body: JSON.stringify(data) })
}

/** DELETE /api/rooms/{roomId}/seats（清空，兼容旧端点） */
export function clearSeats(roomId: number): Promise<void> {
  return request<void>(`/api/rooms/${roomId}/seats`, { method: 'DELETE' })
}

// ───────── Excel 画布新端点 ─────────

/** POST /api/rooms/{roomId}/seats/grid — 矩形批量建座位 */
export function createGrid(roomId: number, data: SeatGridCreateRequest): Promise<SeatGridCreateResponse> {
  return request<SeatGridCreateResponse>(`/api/rooms/${roomId}/seats/grid`, {
    method: 'POST', body: JSON.stringify(data),
  })
}

/** POST /api/rooms/{roomId}/seats/single — 单点建座位 */
export function createSingleSeat(roomId: number, data: SeatSingleCreateRequest): Promise<{ seat: import('@/types/rooms').Seat }> {
  return request(`/api/rooms/${roomId}/seats/single`, {
    method: 'POST', body: JSON.stringify(data),
  })
}

/** PATCH /api/seats/{id} — 单座位更新 */
export function patchSeat(id: number, data: SeatPatchRequest): Promise<{ seat: import('@/types/rooms').Seat }> {
  return request(`/api/seats/${id}`, { method: 'PATCH', body: JSON.stringify(data) })
}

/** DELETE /api/seats/{id} — 删除单座位 */
export function deleteSeat(id: number): Promise<{ ok: boolean }> {
  return request(`/api/seats/${id}`, { method: 'DELETE' })
}

/** POST /api/rooms/{roomId}/seats/clear — 清空房间 */
export function clearRoomSeats(roomId: number): Promise<{ deleted: number }> {
  return request(`/api/rooms/${roomId}/seats/clear`, { method: 'POST' })
}

/** POST /api/seats/assign-number-range — 拖拽编号 */
export function assignNumberRange(data: AssignNumberRangeRequest): Promise<AssignNumberRangeResponse> {
  return request<AssignNumberRangeResponse>('/api/seats/assign-number-range', {
    method: 'POST', body: JSON.stringify(data),
  })
}

/** POST /api/seats/clear-number — 批量清编号
 * 注意：Jackson SNAKE_CASE 序列化，请求字段必须 seat_ids */
export function clearSeatNumber(seatIds: number[]): Promise<{ cleared: number }> {
  return request('/api/seats/clear-number', {
    method: 'POST', body: JSON.stringify({ seat_ids: seatIds }),
  })
}

/** POST /api/seats/set-disabled — 批量设置/恢复座位故障禁用状态 */
export function setSeatsDisabled(
  seatIds: number[],
  disabled: boolean,
  disabledReason?: string | null,
): Promise<{ updated: import('@/types/rooms').Seat[]; count: number }> {
  return request('/api/seats/set-disabled', {
    method: 'POST',
    body: JSON.stringify({
      seat_ids: seatIds,
      disabled,
      ...(disabled && disabledReason && disabledReason.trim()
        ? { disabled_reason: disabledReason.trim() }
        : {}),
    }),
  })
}


/** POST /api/rooms/{roomId}/seats/batch-upsert — 批量 upsert 座位（方案 A：画布即落库）*/
export function batchUpsertSeats(
  roomId: number,
  data: SeatBatchUpsertRequest,
): Promise<SeatBatchUpsertResponse> {
  return request<SeatBatchUpsertResponse>(`/api/rooms/${roomId}/seats/batch-upsert`, {
    method: 'POST', body: JSON.stringify(data),
  })
}

/** GET /api/rooms/export?ids= — 导出单个/多个/全部机房配置（JSON） */
export function exportRoomsConfig(roomIds?: number[]): Promise<RoomsExportPackage> {
  const qs = roomIds && roomIds.length > 0 ? `?ids=${roomIds.join(',')}` : ''
  return request<RoomsExportPackage>(`/api/rooms/export${qs}`)
}

/** POST /api/rooms/import — 导入单个或多个机房配置 */
export function importRoomsConfig(payload: {
  rooms: ExportedRoomConfig[]
  conflict_strategy: RoomImportConflictStrategy
}): Promise<RoomsImportResult> {
  return request<RoomsImportResult>('/api/rooms/import', {
    method: 'POST',
    body: JSON.stringify({
      schema: 'nekovisi-rooms/1',
      conflict_strategy: payload.conflict_strategy,
      rooms: payload.rooms,
    }),
  })
}

/** 将机房导出包触发为本地 .json 文件下载 */
export function downloadRoomsJson(pkg: RoomsExportPackage, filename: string) {
  const blob = new Blob([JSON.stringify(pkg, null, 2)], { type: 'application/json;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename.endsWith('.json') ? filename : `${filename}.json`
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}
