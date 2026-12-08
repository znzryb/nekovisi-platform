// 机房与座位（契约对齐后端 RoomsController / SeatsController）

/** 单个座位（Excel 画布版本） */
export interface Seat {
  id: number
  room_id: number
  /** @Deprecated 字段保留但前端不再使用；按 (x,y) 渲染为 col_letter(x)+y */
  label: string
  /** @Deprecated sort_order 不再使用；用 (y, x, seat_no) 排序 */
  sort_order: number
  /** 平面 X 坐标 */
  x: number
  /** 平面 Y 坐标 */
  y: number
  /** 用户拖拽编号（NULL=未编号） */
  seat_no: number | null
  /** 是否故障禁用（true 时保留坐标与编号，但排座与手动调座均跳过） */
  disabled?: boolean
  /** 故障禁用原因（可选） */
  disabled_reason?: string | null
}

export interface Room {
  id: number
  name: string
  seat_count: number
  seats: Seat[]
  created_at: string
  updated_at: string
  /** 已编号座位数（seat_no != null） — 后端 fromSeatSelections 计算 */
  numbered_count?: number
  /** 故障禁用座位数（disabled = true） */
  disabled_count?: number
  /** 可用于排座的座位数（已编号且未故障禁用） */
  usable_count?: number
  /** 机房内是否存在重复编号 */
  has_duplicate_numbers?: boolean
  /** 是否可用于比赛座位分配 */
  assignable?: boolean
  /** assignable=false 时的具体原因：empty / no_numbers / duplicate_numbers / all_disabled */
  assignable_issue?: string | null
}

/** POST /api/rooms/{roomId}/seats（旧规则模式/手动列表）— 兼容保留 */
export interface SeatBatchCreate {
  mode: 'rule' | 'manual'
  prefix?: string
  start?: number
  end?: number
  labels?: string[]
}

/** POST /api/rooms/{roomId}/seats/grid — 矩形批量建座位 */
export interface SeatGridCreateRequest {
  x1: number
  y1: number
  x2: number
  y2: number
}

export interface SeatGridCreateResponse {
  created: Seat[]
  skipped: Array<{ x: number; y: number }>
}

/** POST /api/rooms/{roomId}/seats/single — 单点建座位 */
export interface SeatSingleCreateRequest {
  x: number
  y: number
}

/** PATCH /api/seats/{id} — 单座位更新 */
export interface SeatPatchRequest {
  x?: number
  y?: number
  seat_no?: number
  clearSeatNo?: boolean
  clear_seat_no?: boolean
  disabled?: boolean
  disabled_reason?: string | null
}

/** POST /api/seats/assign-number-range — 拖拽编号
 * 注意：Jackson 全局 SNAKE_CASE，所有请求字段必须 snake_case，否则 422 */
export type Direction = 'row-major' | 'col-major'

export interface AssignNumberRangeRequest {
  room_id: number
  x1: number
  y1: number
  x2: number
  y2: number
  direction: Direction
  start_no: number
  asc: boolean
}

export interface AssignNumberSkipped {
  id: number
  x: number
  y: number
  reason: 'already_numbered' | 'seat_no_conflict'
}

export interface AssignNumberRangeResponse {
  assigned: Seat[]
  skipped: AssignNumberSkipped[]
}


/** POST /api/rooms/{roomId}/seats/batch-upsert — 批量 upsert 座位 */
export interface SeatBatchUpsertItem {
  x: number
  y: number
  seat_no?: number | null
  clear_seat_no?: boolean
  disabled?: boolean
  disabled_reason?: string | null
}

export interface SeatBatchUpsertRequest {
  items: SeatBatchUpsertItem[]
}

export interface SeatBatchUpsertSkipped {
  id: number | null
  x: number
  y: number
  reason: string
}

export interface SeatBatchUpsertResponse {
  created: Seat[]
  updated: Seat[]
  skipped: SeatBatchUpsertSkipped[]
}

/** 机房配置导入/导出格式（schema = nekovisi-rooms/1） */
export interface ExportedRoomSeat {
  x: number
  y: number
  seat_no: number | null
  label?: string
  disabled?: boolean
  disabled_reason?: string | null
}

export interface ExportedRoomConfig {
  name: string
  seats: ExportedRoomSeat[]
}

export interface RoomsExportPackage {
  schema: 'nekovisi-rooms/1'
  exported_at?: string
  rooms: ExportedRoomConfig[]
}

export type RoomImportConflictStrategy = 'rename' | 'skip' | 'overwrite'

export interface RoomsImportResult {
  created_count: number
  overwritten_count: number
  skipped_count: number
  created: Room[]
  overwritten: Room[]
  skipped: string[]
  errors: string[]
}
