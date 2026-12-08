<script setup lang="ts">
// 可视化 2D 选座器（VisualSeatPicker）：用于新增选手手动指定空座、快捷选座与弹窗调座
import { computed, ref, watch } from 'vue'
import { Check } from 'lucide-vue-next'

import { cn } from '@/lib/utils'
import type { RoomAssignmentGroup, RoomLayoutSeat, SeatAssignment } from '@/types/contest'

const props = withDefaults(
  defineProps<{
    rooms: RoomAssignmentGroup[]
    modelValue: number | null
    initialRoomId?: number | null
    /** true 时允许点击其他已占座作为互换目标；false 时只允许点击空座 */
    allowSwap?: boolean
    /** 正在调座的选手 registration_id（用于标记其自身当前座位） */
    currentRegistrationId?: number | null
    disabled?: boolean
  }>(),
  {
    initialRoomId: null,
    allowSwap: false,
    currentRegistrationId: null,
    disabled: false,
  },
)

const emit = defineEmits<{
  'update:modelValue': [seatId: number | null]
  'update:roomId': [roomId: number | null]
}>()

const assignableRooms = computed(() => props.rooms.filter((r) => r.assignable !== false))
const activeRoomId = ref<number | null>(null)

function pickDefaultRoom() {
  if (props.initialRoomId != null && assignableRooms.value.some((r) => r.room_id === props.initialRoomId)) {
    activeRoomId.value = props.initialRoomId
  } else if (activeRoomId.value == null || !assignableRooms.value.some((r) => r.room_id === activeRoomId.value)) {
    activeRoomId.value = assignableRooms.value[0]?.room_id ?? null
  }
}

watch(
  () => [props.initialRoomId, assignableRooms.value.map((r) => r.room_id).join(',')],
  () => pickDefaultRoom(),
  { immediate: true },
)

const activeRoom = computed<RoomAssignmentGroup | null>(
  () => assignableRooms.value.find((r) => r.room_id === activeRoomId.value) ?? null,
)

function selectRoom(rid: number) {
  activeRoomId.value = rid
  emit('update:roomId', rid)
}

function displayName(data: Record<string, string> | undefined): string {
  return data?.['姓名'] ?? data?.['name'] ?? data?.['team_name'] ?? '已占'
}

const roomMap = computed(() => {
  const room = activeRoom.value
  if (!room || !room.seats || room.seats.length === 0) return null
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity
  const seatByCoord = new Map<string, RoomLayoutSeat>()
  for (const s of room.seats) {
    if (s.x < minX) minX = s.x
    if (s.y < minY) minY = s.y
    if (s.x > maxX) maxX = s.x
    if (s.y > maxY) maxY = s.y
    seatByCoord.set(`${s.x},${s.y}`, s)
  }
  const assignBySeatId = new Map<number, SeatAssignment>()
  for (const a of room.assignments) assignBySeatId.set(a.seat_id, a)
  return {
    minX,
    minY,
    cols: maxX - minX + 1,
    rows: maxY - minY + 1,
    seatByCoord,
    assignBySeatId,
  }
})

function cellSeat(lx: number, ly: number): RoomLayoutSeat | undefined {
  const m = roomMap.value
  if (!m) return undefined
  return m.seatByCoord.get(`${m.minX + lx - 1},${m.minY + ly - 1}`)
}

function isSelfSeat(assignment: SeatAssignment | undefined): boolean {
  return props.currentRegistrationId != null && assignment?.registration_id === props.currentRegistrationId
}

function canClickSeat(seat: RoomLayoutSeat, assignment: SeatAssignment | undefined): boolean {
  if (props.disabled || seat.disabled || seat.seat_no == null || seat.seat_no <= 0) return false
  if (!assignment) return true
  if (isSelfSeat(assignment)) return false
  return props.allowSwap
}

function onSeatClick(seat: RoomLayoutSeat, assignment: SeatAssignment | undefined) {
  if (!canClickSeat(seat, assignment)) return
  emit('update:modelValue', props.modelValue === seat.id ? null : seat.id)
}

function seatTitle(seat: RoomLayoutSeat, assignment: SeatAssignment | undefined): string {
  if (seat.disabled) {
    const label = seat.seat_no != null ? `座位 #${seat.seat_no}` : `坐标 (${seat.x},${seat.y})`
    const reason = seat.disabled_reason ? `：${seat.disabled_reason}` : ''
    return `${label} · 故障禁用${reason}（不可选）`
  }
  if (seat.seat_no == null) return `坐标 (${seat.x},${seat.y}) · 未编号占位（不可选）`
  if (!assignment) return `座位 #${seat.seat_no} · 空座（点击选中）`
  const who = displayName(assignment.registration_data)
  if (isSelfSeat(assignment)) return `座位 #${seat.seat_no} · 当前所在位置（${who}）`
  if (props.allowSwap) return `座位 #${seat.seat_no} · ${who}（点击与其互换座位）`
  return `座位 #${seat.seat_no} · 已被「${who}」占用`
}

const selectedInfo = computed(() => {
  if (props.modelValue == null) return null
  for (const r of assignableRooms.value) {
    const s = (r.seats ?? []).find((x) => x.id === props.modelValue)
    if (s) {
      const occ = r.assignments.find((a) => a.seat_id === s.id)
      return {
        roomName: r.room_name,
        seatNo: s.seat_no,
        swapWith: occ ? displayName(occ.registration_data) : null,
      }
    }
  }
  return null
})
</script>

<template>
  <div v-if="assignableRooms.length === 0" class="rounded-md border border-dashed p-4 text-center text-xs text-muted-foreground">
    暂无可用机房，请先在比赛概览中关联可用机房。
  </div>

  <div v-else class="space-y-2.5">
    <!-- 机房切换标签条 -->
    <div class="flex flex-wrap items-center gap-1.5">
      <button
        v-for="r in assignableRooms"
        :key="r.room_id"
        type="button"
        :class="cn(
          'inline-flex items-center gap-1.5 rounded-md border px-2.5 py-1 text-xs font-medium transition-colors',
          activeRoomId === r.room_id
            ? 'border-primary bg-primary text-primary-foreground'
            : 'border-border bg-background text-muted-foreground hover:border-primary/50 hover:text-foreground',
        )"
        @click="selectRoom(r.room_id)"
      >
        <span>{{ r.room_name }}</span>
        <span :class="activeRoomId === r.room_id ? 'opacity-85' : 'text-emerald-600 dark:text-emerald-400'">
          余 {{ Math.max(0, r.total_seats - r.assigned_count) }}
        </span>
      </button>
    </div>

    <!-- 图例 + 当前选中结果 -->
    <div class="flex flex-wrap items-center justify-between gap-2 text-[11px] text-muted-foreground">
      <div class="flex flex-wrap items-center gap-3">
        <span class="inline-flex items-center gap-1">
          <span class="inline-block size-2.5 rounded-sm border border-primary/70 bg-background" />
          空座（可选）
        </span>
        <span class="inline-flex items-center gap-1">
          <span class="inline-block size-2.5 rounded-sm bg-primary" />
          已选中
        </span>
        <span class="inline-flex items-center gap-1">
          <span class="inline-block size-2.5 rounded-sm bg-sky-500/80" />
          {{ allowSwap ? '已占（可互换）' : '已占用' }}
        </span>
        <span class="inline-flex items-center gap-1">
          <span class="inline-block size-2.5 rounded-sm border border-rose-500/70 bg-rose-500/15" />
          故障禁用
        </span>
        <span class="inline-flex items-center gap-1">
          <span class="inline-block size-2.5 rounded-sm border border-dashed border-muted-foreground/60 bg-muted" />
          未编号占位
        </span>
      </div>
      <span v-if="selectedInfo" class="font-medium text-primary">
        {{ selectedInfo.swapWith
          ? `互换：${selectedInfo.roomName} #${selectedInfo.seatNo}（${selectedInfo.swapWith}）`
          : `已选：${selectedInfo.roomName} #${selectedInfo.seatNo}` }}
      </span>
      <span v-else class="text-amber-600 dark:text-amber-400">
        {{ allowSwap ? '请点击空座移动，或点击已占座互换' : '请点击下方图中的空座' }}
      </span>
    </div>

    <!-- 2D 可视化选座平面图 -->
    <div v-if="roomMap" class="max-h-72 overflow-auto rounded-lg border bg-muted/20 p-3">
      <div
        class="mx-auto inline-grid gap-1.5"
        :style="{
          gridTemplateColumns: `repeat(${roomMap.cols}, 38px)`,
          gridTemplateRows: `repeat(${roomMap.rows}, 38px)`,
        }"
      >
        <template v-for="ly in roomMap.rows" :key="ly">
          <template v-for="lx in roomMap.cols" :key="`${lx}-${ly}`">
            <button
              v-if="cellSeat(lx, ly)"
              type="button"
              :disabled="!canClickSeat(cellSeat(lx, ly)!, roomMap.assignBySeatId.get(cellSeat(lx, ly)!.id))"
              :title="seatTitle(cellSeat(lx, ly)!, roomMap.assignBySeatId.get(cellSeat(lx, ly)!.id))"
              :style="{ gridColumn: lx, gridRow: ly }"
              :class="cn(
                'relative flex flex-col items-center justify-center rounded-md border font-mono text-[10px] leading-none transition-all',
                cellSeat(lx, ly)!.disabled
                  ? 'cursor-not-allowed border-rose-400/70 bg-rose-500/15 text-rose-700 dark:text-rose-300'
                  : cellSeat(lx, ly)!.seat_no == null
                    ? 'cursor-not-allowed border-dashed border-muted-foreground/40 bg-muted/70 text-muted-foreground/60'
                    : modelValue === cellSeat(lx, ly)!.id
                      ? 'scale-105 cursor-pointer border-primary bg-primary text-primary-foreground shadow-sm ring-2 ring-primary/40 ring-offset-1 ring-offset-background'
                      : isSelfSeat(roomMap.assignBySeatId.get(cellSeat(lx, ly)!.id))
                        ? 'cursor-not-allowed border-amber-500 bg-amber-500/20 text-amber-800 dark:text-amber-200'
                        : roomMap.assignBySeatId.has(cellSeat(lx, ly)!.id)
                          ? allowSwap
                            ? 'cursor-pointer border-sky-600/80 bg-sky-500/85 text-white hover:scale-105 hover:bg-sky-500'
                            : 'cursor-not-allowed border-sky-600/40 bg-sky-500/25 text-sky-900/75 dark:text-sky-200/75'
                          : 'cursor-pointer border-primary/45 bg-background text-foreground hover:scale-105 hover:border-primary hover:bg-primary/10',
              )"
              @click="onSeatClick(cellSeat(lx, ly)!, roomMap.assignBySeatId.get(cellSeat(lx, ly)!.id))"
            >
              <Check v-if="modelValue === cellSeat(lx, ly)!.id" class="absolute right-0.5 top-0.5 size-2.5" />
              <span :class="cn('font-bold', cellSeat(lx, ly)!.disabled && 'line-through')">{{ cellSeat(lx, ly)!.seat_no ?? '×' }}</span>
              <span
                v-if="cellSeat(lx, ly)!.disabled"
                class="mt-0.5 text-[8px] font-sans font-medium text-rose-600 dark:text-rose-300"
              >故</span>
              <span
                v-else-if="roomMap.assignBySeatId.has(cellSeat(lx, ly)!.id)"
                class="mt-0.5 max-w-[34px] truncate text-[8px] font-sans opacity-90"
              >{{ displayName(roomMap.assignBySeatId.get(cellSeat(lx, ly)!.id)!.registration_data) }}</span>
              <span v-else-if="cellSeat(lx, ly)!.seat_no != null" class="mt-0.5 text-[8px] font-sans opacity-60">空</span>
            </button>
          </template>
        </template>
      </div>
    </div>

    <div v-else class="rounded-md border border-dashed p-4 text-center text-xs text-muted-foreground">
      该机房尚未配置 2D 座位图。
    </div>
  </div>
</template>
