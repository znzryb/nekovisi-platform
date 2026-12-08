/**
 * 机房可用性元信息的中文文案常量 + 类型 alias + 工具函数。
 *
 * 4 处组件（RoomCard / ContestCreateDialog / GroupRoomMappingEditor / SeatAssignmentTab）
 * 之前各自内联相同的文案对象，抽到此处统一，避免文案漂移。
 *
 * 对齐后端 com.contesthelper.dto.RoomResponse.assignableIssue 字段（snake_case 字符串）。
 */

export const ROOM_ASSIGNABILITY_LABEL = {
  empty: '尚未创建座位',
  no_numbers: '座位均未编号',
  duplicate_numbers: '存在重复座位编号',
  all_disabled: '座位均已故障禁用',
} as const

export type AssignableIssue = keyof typeof ROOM_ASSIGNABILITY_LABEL

/** 返回 issue 对应的中文文案，未知值返回通用 fallback */
export function assignableIssueLabel(issue: AssignableIssue | string | null | undefined): string {
  if (!issue) return '不可用于分配'
  return ROOM_ASSIGNABILITY_LABEL[issue as AssignableIssue] ?? '不可用于分配'
}
