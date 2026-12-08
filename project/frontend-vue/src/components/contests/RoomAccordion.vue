<script setup lang="ts">
// 座位分配 · 机房折叠组（RoomAccordion）：支持 2D 平面图交互式手动调座（点选移座 / 互换 / 为未分配选手选座）、搜索定位与明细表操作
import { computed, ref, watch } from 'vue'
import { ArrowLeftRight, ChevronRight, LayoutGrid, Table2, Undo2 } from 'lucide-vue-next'

import { StatusBadge } from '@/components/common'
import { Button } from '@/components/ui/button'
import { cn } from '@/lib/utils'
import type {
  ContestStatus,
  RoomAssignmentGroup,
  RoomLayoutSeat,
  SeatAssignment,
  UnassignedParticipant,
} from '@/types/contest'

export type SelectedSeatTarget =
  | { type: 'assigned'; assignment: SeatAssignment }
  | { type: 'unassigned'; participant: UnassignedParticipant }

const props = withDefaults(
  defineProps<{
    rooms: RoomAssignmentGroup[]
    unassignedCount: number
    sourceGroups?: Record<string, string>
    editable?: boolean
    contestStatus?: ContestStatus
    selectedTarget?: SelectedSeatTarget | null
    searchQuery?: string
    busy?: boolean
  }>(),
  {
    sourceGroups: () => ({}),
    editable: false,
    contestStatus: 'preparing',
    selectedTarget: null,
    searchQuery: '',
    busy: false,
  },
)

const emit = defineEmits<{
  'select-assigned': [assignment: SeatAssignment]
  'click-empty-seat': [room: RoomAssignmentGroup, seat: RoomLayoutSeat]
  unassign: [assignment: SeatAssignment]
  'open-move-dialog': [assignment: SeatAssignment]
}>()

const expanded = ref<Set<number>>(new Set())
const viewMode = ref<Record<number, 'map' | 'table' | 'both'>>({})
const highlightedSeatId = ref<number | null>(null)

const isEmpty = computed(() => props.rooms.length === 0 && props.unassignedCount === 0)
const normalizedQuery = computed(() => props.searchQuery.trim().toLowerCase())

// 首次加载有数据时默认展开第一个机房，方便立刻查看与手动调座
watch(
  () => props.rooms.map((r) => r.room_id).join(','),
  () => {
    if (expanded.value.size === 0 && props.rooms.length > 0) {
      expanded.value = new Set([props.rooms[0].room_id])
    }
  },
  { immediate: true },
)

// 搜索时自动展开命中的机房
watch(normalizedQuery, (q) => {
  if (!q) return
  const next = new Set(expanded.value)
  for (const room of props.rooms) {
    if (room.assignments.some((a) => matchesAssignment(a, q))) {
      next.add(room.room_id)
    }
  }
  expanded.value = next
})

function toggle(roomId: number) {
  const next = new Set(expanded.value)
  if (next.has(roomId)) next.delete(roomId)
  else next.add(roomId)
  expanded.value = next
}

function getRoomViewMode(room: RoomAssignmentGroup): 'map' | 'table' | 'both' {
  if (!room.seats || room.seats.length === 0) return 'table'
  return viewMode.value[room.room_id] ?? 'both'
}

function setRoomViewMode(roomId: number, mode: 'map' | 'table' | 'both') {
  viewMode.value = { ...viewMode.value, [roomId]: mode }
}

function displayName(data: Record<string, string> | undefined): string {
  return data?.['姓名'] ?? data?.['name'] ?? data?.['team_name'] ?? '-'
}

function displayGroup(data: Record<string, string> | undefined): string {
  if (!data) return '-'
  const source = data['__source__'] ?? ''
  return (source && props.sourceGroups[source] ? props.sourceGroups[source] : '') ||
    data['组别'] ||
    data['group'] ||
    '-'
}

function displaySchool(data: Record<string, string> | undefined): string {
  return data?.['学校'] ?? data?.['school'] ?? '-'
}

function matchesAssignment(a: SeatAssignment, q: string): boolean {
  if (!q) return true
  const fields = [
    a.seat_label,
    a.room_name,
    displayName(a.registration_data),
    displaySchool(a.registration_data),
    displayGroup(a.registration_data),
    a.account_username ?? '',
  ]
  return fields.some((v) => v && v.toLowerCase().includes(q))
}

function roomMatchCount(room: RoomAssignmentGroup): number {
  if (!normalizedQuery.value) return 0
  return room.assignments.filter((a) => matchesAssignment(a, normalizedQuery.value)).length
}

function filteredAssignments(room: RoomAssignmentGroup): SeatAssignment[] {
  if (!normalizedQuery.value) return room.assignments
  return room.assignments.filter((a) => matchesAssignment(a, normalizedQuery.value))
}

function roomPercent(room: RoomAssignmentGroup): number {
  return room.total_seats > 0 ? Math.round((room.assigned_count / room.total_seats) * 100) : 0
}

function canUnassignRow(a: SeatAssignment): boolean {
  if (!props.editable) return false
  if (props.contestStatus === 'running' && a.push_status === 'pushed') return false
  return true
}

function isSelectedSeat(seatId: number): boolean {
  return props.selectedTarget?.type === 'assigned' && props.selectedTarget.assignment.seat_id === seatId
}

// 组别配色（2D 平面图按组别着不同色，便于核查跨区/分组分布）
const GROUP_PALETTE = [
  { bg: 'bg-sky-500/90 text-white border-sky-600', dot: 'bg-sky-500' },
  { bg: 'bg-emerald-500/90 text-white border-emerald-600', dot: 'bg-emerald-500' },
  { bg: 'bg-violet-500/90 text-white border-violet-600', dot: 'bg-violet-500' },
  { bg: 'bg-rose-500/90 text-white border-rose-600', dot: 'bg-rose-500' },
  { bg: 'bg-amber-500/90 text-white border-amber-600', dot: 'bg-amber-500' },
]

function buildRoomMap(room: RoomAssignmentGroup) {
  const seats = room.seats ?? []
  if (seats.length === 0) return null
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity
  const seatByCoord = new Map<string, RoomLayoutSeat>()
  for (const s of seats) {
    if (s.x < minX) minX = s.x
    if (s.y < minY) minY = s.y
    if (s.x > maxX) maxX = s.x
    if (s.y > maxY) maxY = s.y
    seatByCoord.set(`${s.x},${s.y}`, s)
  }
  const assignBySeatId = new Map<number, SeatAssignment>()
  const groupColors = new Map<string, (typeof GROUP_PALETTE)[number]>()
  for (const a of room.assignments) {
    assignBySeatId.set(a.seat_id, a)
    const g = displayGroup(a.registration_data)
    if (!groupColors.has(g)) {
      groupColors.set(g, GROUP_PALETTE[groupColors.size % GROUP_PALETTE.length])
    }
  }
  return {
    minX,
    minY,
    cols: maxX - minX + 1,
    rows: maxY - minY + 1,
    seatByCoord,
    assignBySeatId,
    groupColors,
  }
}

function cellSeat(map: NonNullable<ReturnType<typeof buildRoomMap>>, lx: number, ly: number): RoomLayoutSeat | undefined {
  return map.seatByCoord.get(`${map.minX + lx - 1},${map.minY + ly - 1}`)
}

function cellTitle(seat: RoomLayoutSeat, assignment: SeatAssignment | undefined): string {
  if (seat.disabled) {
    const label = seat.seat_no != null ? `座位 #${seat.seat_no}` : `坐标 (${seat.x},${seat.y})`
    const reason = seat.disabled_reason ? `：${seat.disabled_reason}` : ''
    return `${label} · 故障禁用${reason}（不可落座）`
  }
  if (seat.seat_no == null) return `坐标 (${seat.x},${seat.y}) · 未编号占位座（不可落座）`
  if (!assignment) {
    if (props.editable && props.selectedTarget) {
      const targetName = props.selectedTarget.type === 'assigned'
        ? displayName(props.selectedTarget.assignment.registration_data)
        : displayName(props.selectedTarget.participant.registration_data)
      return `座位 #${seat.seat_no} · 空座（点击将「${targetName}」移至此座）`
    }
    return `座位 #${seat.seat_no} · 空座`
  }
  const g = displayGroup(assignment.registration_data)
  const school = displaySchool(assignment.registration_data)
  const name = displayName(assignment.registration_data)
  const base = `座位 #${seat.seat_no} · ${school} - ${name}（${g}）`
  if (!props.editable) return base
  if (isSelectedSeat(seat.id)) return `${base}（当前选中，再次点击取消）`
  if (props.selectedTarget?.type === 'assigned') return `${base}（点击与其互换座位）`
  return `${base}（点击选中以移座或互换）`
}

function onCellClick(room: RoomAssignmentGroup, seat: RoomLayoutSeat, assignment: SeatAssignment | undefined) {
  if (seat.seat_no == null || seat.disabled || props.busy) return
  highlightedSeatId.value = highlightedSeatId.value === seat.id ? null : seat.id
  if (!props.editable) return
  if (assignment) {
    emit('select-assigned', assignment)
  } else if (props.selectedTarget) {
    emit('click-empty-seat', room, seat)
  }
}
</script>

<template>
  <div v-if="isEmpty" class="rounded-lg border border-dashed p-8 text-center text-sm text-muted-foreground">
    暂无分配数据，请先配置组别映射后执行座位分配。
  </div>

  <div v-else class="space-y-2.5">
    <div v-for="room in rooms" :key="room.room_id" class="overflow-hidden rounded-lg border bg-card">
      <button
        type="button"
        class="flex w-full items-center justify-between gap-3 px-4 py-3 text-left transition-colors hover:bg-muted/50"
        :aria-expanded="expanded.has(room.room_id)"
        @click="toggle(room.room_id)"
      >
        <div class="flex min-w-0 flex-1 items-center gap-2">
          <ChevronRight :class="cn('size-4 shrink-0 text-muted-foreground transition-transform', expanded.has(room.room_id) && 'rotate-90')" />
          <h4 class="text-sm font-semibold">{{ room.room_name }}</h4>
          <span class="shrink-0 text-xs text-muted-foreground">
            已分配 {{ room.assigned_count }} / {{ room.total_seats }} 座
            <span v-if="room.total_seats - room.assigned_count > 0" class="ml-1 text-emerald-600 dark:text-emerald-400">
              （余 {{ room.total_seats - room.assigned_count }} 空座）
            </span>
            <span v-if="(room.disabled_count ?? 0) > 0" class="ml-1 text-rose-600 dark:text-rose-400">
              · {{ room.disabled_count }} 故障禁用
            </span>
          </span>
          <span
            v-if="normalizedQuery && roomMatchCount(room) > 0"
            class="rounded-full bg-amber-500/15 px-2 py-0.5 text-[11px] font-medium text-amber-700 dark:text-amber-300"
          >
            命中 {{ roomMatchCount(room) }}
          </span>
        </div>
        <div class="h-1.5 w-28 shrink-0 overflow-hidden rounded-full bg-muted">
          <div
            class="h-full rounded-full bg-primary transition-all duration-300"
            :style="{ width: `${roomPercent(room)}%` }"
          />
        </div>
      </button>

      <div v-if="expanded.has(room.room_id)" class="border-t">
        <!-- 视图切换栏（仅当机房有 2D 坐标时显示） -->
        <div
          v-if="room.seats && room.seats.length > 0"
          class="flex flex-wrap items-center justify-between gap-2 border-b bg-muted/30 px-4 py-2 text-xs"
        >
          <div class="flex flex-wrap items-center gap-3 text-muted-foreground">
            <template v-for="[gName, palette] in (buildRoomMap(room)?.groupColors ?? new Map())" :key="gName">
              <span class="inline-flex items-center gap-1">
                <span :class="cn('inline-block size-2.5 rounded-sm', palette.dot)" />
                {{ gName }}
              </span>
            </template>
            <span class="inline-flex items-center gap-1">
              <span class="inline-block size-2.5 rounded-sm border border-border bg-background" />
              空座
            </span>
            <span class="inline-flex items-center gap-1">
              <span class="inline-block size-2.5 rounded-sm border border-rose-500/70 bg-rose-500/15" />
              故障禁用
            </span>
            <span class="inline-flex items-center gap-1">
              <span class="inline-block size-2.5 rounded-sm border border-dashed border-muted-foreground/60 bg-muted" />
              未编号占位
            </span>
            <span v-if="editable" class="text-[11px] text-primary">
              · 点击座位可选中移座或互换
            </span>
          </div>
          <div class="inline-flex items-center rounded-md border bg-background p-0.5">
            <button
              type="button"
              :class="cn('inline-flex items-center gap-1 rounded px-2 py-0.5 text-[11px] transition-colors', getRoomViewMode(room) !== 'table' ? 'bg-primary text-primary-foreground' : 'text-muted-foreground hover:text-foreground')"
              @click="setRoomViewMode(room.room_id, getRoomViewMode(room) === 'map' ? 'both' : 'map')"
            >
              <LayoutGrid class="size-3" />
              平面图
            </button>
            <button
              type="button"
              :class="cn('inline-flex items-center gap-1 rounded px-2 py-0.5 text-[11px] transition-colors', getRoomViewMode(room) !== 'map' ? 'bg-primary text-primary-foreground' : 'text-muted-foreground hover:text-foreground')"
              @click="setRoomViewMode(room.room_id, getRoomViewMode(room) === 'table' ? 'both' : 'table')"
            >
              <Table2 class="size-3" />
              明细表
            </button>
          </div>
        </div>

        <!-- 2D 不规则分段平面排座图 -->
        <div
          v-if="room.seats && room.seats.length > 0 && getRoomViewMode(room) !== 'table'"
          class="overflow-x-auto border-b bg-muted/15 p-4"
        >
          <template v-for="rmap in [buildRoomMap(room)]" :key="room.room_id">
            <div
              v-if="rmap"
              class="mx-auto inline-grid gap-1.5"
              :style="{
                gridTemplateColumns: `repeat(${rmap.cols}, 38px)`,
                gridTemplateRows: `repeat(${rmap.rows}, 38px)`,
              }"
            >
              <template v-for="ly in rmap.rows" :key="ly">
                <template v-for="lx in rmap.cols" :key="`${lx}-${ly}`">
                  <button
                    v-if="cellSeat(rmap, lx, ly)"
                    type="button"
                    :disabled="busy || cellSeat(rmap, lx, ly)!.seat_no == null || !!cellSeat(rmap, lx, ly)!.disabled"
                    :title="cellTitle(cellSeat(rmap, lx, ly)!, rmap.assignBySeatId.get(cellSeat(rmap, lx, ly)!.id))"
                    :style="{ gridColumn: lx, gridRow: ly }"
                    :class="cn(
                      'flex flex-col items-center justify-center rounded-md border font-mono text-[10px] leading-none transition-all',
                      cellSeat(rmap, lx, ly)!.disabled
                        ? 'cursor-not-allowed border-rose-400/70 bg-rose-500/15 text-rose-700 dark:text-rose-300'
                        : cellSeat(rmap, lx, ly)!.seat_no == null
                          ? 'cursor-not-allowed border-dashed border-muted-foreground/40 bg-muted/70 text-muted-foreground/60'
                          : rmap.assignBySeatId.has(cellSeat(rmap, lx, ly)!.id)
                            ? [
                                rmap.groupColors.get(displayGroup(rmap.assignBySeatId.get(cellSeat(rmap, lx, ly)!.id)!.registration_data))?.bg ?? 'bg-primary text-primary-foreground border-primary',
                                editable ? 'cursor-pointer shadow-xs hover:scale-105' : 'shadow-xs',
                              ]
                            : editable && selectedTarget
                              ? 'cursor-pointer border-dashed border-primary/80 bg-primary/10 text-primary hover:scale-105 hover:bg-primary/20'
                              : 'border-border bg-background text-muted-foreground hover:border-primary/40',
                      isSelectedSeat(cellSeat(rmap, lx, ly)!.id) && 'scale-105 ring-2 ring-amber-400 ring-offset-2 ring-offset-background',
                      !isSelectedSeat(cellSeat(rmap, lx, ly)!.id) && highlightedSeatId === cellSeat(rmap, lx, ly)!.id && 'ring-2 ring-foreground ring-offset-1',
                      normalizedQuery && rmap.assignBySeatId.has(cellSeat(rmap, lx, ly)!.id) && matchesAssignment(rmap.assignBySeatId.get(cellSeat(rmap, lx, ly)!.id)!, normalizedQuery)
                        && 'ring-2 ring-amber-500 ring-offset-1',
                      normalizedQuery && rmap.assignBySeatId.has(cellSeat(rmap, lx, ly)!.id) && !matchesAssignment(rmap.assignBySeatId.get(cellSeat(rmap, lx, ly)!.id)!, normalizedQuery)
                        && 'opacity-35',
                    )"
                    @click="onCellClick(room, cellSeat(rmap, lx, ly)!, rmap.assignBySeatId.get(cellSeat(rmap, lx, ly)!.id))"
                  >
                    <span :class="cn('font-bold', cellSeat(rmap, lx, ly)!.disabled && 'line-through')">{{ cellSeat(rmap, lx, ly)!.seat_no ?? '×' }}</span>
                    <span
                      v-if="cellSeat(rmap, lx, ly)!.disabled"
                      class="mt-0.5 text-[8px] font-sans font-medium text-rose-600 dark:text-rose-300"
                    >故</span>
                    <span
                      v-else-if="rmap.assignBySeatId.has(cellSeat(rmap, lx, ly)!.id)"
                      class="mt-0.5 max-w-[34px] truncate text-[8px] font-sans opacity-95"
                    >{{ displayName(rmap.assignBySeatId.get(cellSeat(rmap, lx, ly)!.id)!.registration_data) }}</span>
                  </button>
                </template>
              </template>
            </div>
          </template>
        </div>

        <!-- 明细表（按座位号递增排序） -->
        <template v-if="getRoomViewMode(room) !== 'map'">
          <div v-if="filteredAssignments(room).length > 0" class="max-h-80 overflow-auto">
            <table class="w-full text-[13px]">
              <thead class="sticky top-0 z-10 bg-muted/80 backdrop-blur-xs">
                <tr class="border-b">
                  <th scope="col" class="w-20 px-3 py-2 text-left text-xs font-medium text-muted-foreground">座位号</th>
                  <th scope="col" class="px-3 py-2 text-left text-xs font-medium text-muted-foreground">姓名</th>
                  <th scope="col" class="px-3 py-2 text-left text-xs font-medium text-muted-foreground">组别</th>
                  <th scope="col" class="px-3 py-2 text-left text-xs font-medium text-muted-foreground">学校</th>
                  <th scope="col" class="px-3 py-2 text-left text-xs font-medium text-muted-foreground">账号</th>
                  <th scope="col" v-if="editable" class="w-36 px-3 py-2 text-right text-xs font-medium text-muted-foreground">调座</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="a in filteredAssignments(room)"
                  :key="a.id"
                  :class="cn(
                    'cursor-pointer border-b transition-colors duration-100 last:border-0 hover:bg-muted/40',
                    isSelectedSeat(a.seat_id) && 'bg-amber-500/10',
                    !isSelectedSeat(a.seat_id) && highlightedSeatId === a.seat_id && 'bg-primary/10',
                  )"
                  @click="highlightedSeatId = highlightedSeatId === a.seat_id ? null : a.seat_id"
                >
                  <td class="px-3 py-2 font-mono text-sm font-medium">#{{ a.seat_label }}</td>
                  <td class="px-3 py-2 font-medium">{{ displayName(a.registration_data) }}</td>
                  <td class="px-3 py-2 text-muted-foreground">{{ displayGroup(a.registration_data) }}</td>
                  <td class="px-3 py-2 text-muted-foreground">{{ displaySchool(a.registration_data) }}</td>
                  <td class="px-3 py-2">
                    <div v-if="a.account_username" class="flex items-center gap-1.5">
                      <span class="font-mono text-xs">{{ a.account_username }}</span>
                      <StatusBadge v-if="a.push_status" :status="a.push_status" />
                    </div>
                    <span v-else class="text-xs text-muted-foreground">未生成</span>
                  </td>
                  <td v-if="editable" class="px-3 py-1.5 text-right" @click.stop>
                    <div class="inline-flex items-center gap-1">
                      <Button
                        variant="ghost"
                        size="sm"
                        class="h-7 px-2 text-xs"
                        :disabled="busy"
                        :title="isSelectedSeat(a.seat_id) ? '取消选中' : '点选移座或与其他选手互换'"
                        @click="emit('select-assigned', a)"
                      >
                        <ArrowLeftRight class="size-3.5" />
                        {{ isSelectedSeat(a.seat_id) ? '已选' : selectedTarget?.type === 'assigned' ? '互换' : '调座' }}
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        class="h-7 px-1.5 text-xs text-muted-foreground hover:text-foreground"
                        :disabled="busy"
                        title="在弹窗中选择目标机房与座位"
                        @click="emit('open-move-dialog', a)"
                      >
                        指定
                      </Button>
                      <Button
                        variant="ghost"
                        size="sm"
                        class="h-7 px-1.5 text-xs text-muted-foreground hover:text-destructive"
                        :disabled="busy || !canUnassignRow(a)"
                        :title="canUnassignRow(a) ? '撤销此座位，移回待分配列表' : '赛中已推送选手请直接移座或互换'"
                        @click="emit('unassign', a)"
                      >
                        <Undo2 class="size-3.5" />
                      </Button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <div v-else class="px-4 py-6 text-center text-sm text-muted-foreground">
            {{ normalizedQuery ? '该机房无匹配选手' : '该机房暂无分配' }}
          </div>
        </template>
      </div>
    </div>
  </div>
</template>
