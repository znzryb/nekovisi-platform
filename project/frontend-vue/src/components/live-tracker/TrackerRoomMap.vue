<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { CheckCircle2, Hand, MapPin, RotateCcw } from 'lucide-vue-next'

import { Button } from '@/components/ui/button'
import { formatRelTime } from '@/lib/liveTrackerEngine'
import type { LiveTrackerTask, TrackerRoomLayout, TrackerRoomSeat } from '@/types/liveTracker'

const props = defineProps<{
  rooms: TrackerRoomLayout[]
  tasks: LiveTrackerTask[]
  isReplay: boolean
}>()

const emit = defineEmits<{
  action: [task: LiveTrackerTask, action: 'claim' | 'deliver' | 'unclaim']
}>()

const activeRoomId = ref<number | null>(null)
const selectedSeatId = ref<number | null>(null)

watch(
  () => props.rooms.map((r) => r.room_id).join(','),
  () => {
    if (props.rooms.length > 0 && !props.rooms.some((r) => r.room_id === activeRoomId.value)) {
      activeRoomId.value = props.rooms[0].room_id
      selectedSeatId.value = null
    }
  },
  { immediate: true },
)

const activeRoom = computed(() => props.rooms.find((r) => r.room_id === activeRoomId.value) ?? null)

const tasksBySeatId = computed(() => {
  const map = new Map<number, LiveTrackerTask[]>()
  for (const t of props.tasks) {
    if (t.seat_id == null || t.status === 'cancelled') continue
    const list = map.get(t.seat_id) ?? []
    list.push(t)
    map.set(t.seat_id, list)
  }
  return map
})

function pendingCountInRoom(roomId: number): number {
  return props.tasks.filter(
    (t) => t.room_id === roomId && (t.status === 'pending' || t.status === 'claimed'),
  ).length
}

const roomGrid = computed(() => {
  const r = activeRoom.value
  if (!r || r.seats.length === 0) return null
  let minX = Infinity,
    minY = Infinity,
    maxX = -Infinity,
    maxY = -Infinity
  const seatByCoord = new Map<string, TrackerRoomSeat>()
  for (const s of r.seats) {
    if (s.x < minX) minX = s.x
    if (s.y < minY) minY = s.y
    if (s.x > maxX) maxX = s.x
    if (s.y > maxY) maxY = s.y
    seatByCoord.set(`${s.x},${s.y}`, s)
  }
  const assignBySeatId = new Map(r.assignments.map((a) => [a.seat_id, a]))
  return {
    minX,
    minY,
    cols: maxX - minX + 1,
    rows: maxY - minY + 1,
    seatByCoord,
    assignBySeatId,
  }
})

function cellSeat(col: number, row: number): TrackerRoomSeat | undefined {
  const g = roomGrid.value
  if (!g) return undefined
  return g.seatByCoord.get(`${g.minX + col - 1},${g.minY + row - 1}`)
}

function seatVisualState(seatId: number): 'pending' | 'claimed' | 'delivered' | 'idle' {
  const list = tasksBySeatId.value.get(seatId)
  if (!list || list.length === 0) return 'idle'
  if (list.some((t) => t.status === 'pending')) return 'pending'
  if (list.some((t) => t.status === 'claimed')) return 'claimed'
  return 'delivered'
}

const selectedSeatTasks = computed(() => {
  if (selectedSeatId.value == null) return []
  return tasksBySeatId.value.get(selectedSeatId.value) ?? []
})

const selectedSeatInfo = computed(() => {
  if (!activeRoom.value || selectedSeatId.value == null) return null
  const seat = activeRoom.value.seats.find((s) => s.id === selectedSeatId.value)
  const assign = activeRoom.value.assignments.find((a) => a.seat_id === selectedSeatId.value)
  return seat ? { seat, assign } : null
})
</script>

<template>
  <div v-if="rooms.length === 0" class="flex flex-col items-center justify-center gap-2 rounded-xl border border-dashed py-14 text-center">
    <MapPin class="size-8 text-muted-foreground/50" />
    <p class="text-sm font-medium">当前数据源未绑定本地 2D 机房平面图</p>
    <p class="max-w-md text-xs text-muted-foreground">
      仅绑定 ContestHelper「本地比赛」且完成座位分配后，此处会按真实机房网格比例自动渲染 2D 座位图并高亮待送气球/棒棒糖的机位。
    </p>
  </div>

  <div v-else class="grid grid-cols-1 gap-4 lg:grid-cols-12">
    <div class="space-y-3 rounded-xl border bg-card p-4 lg:col-span-8">
      <!-- 机房切换 + 图例 -->
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex flex-wrap gap-1.5">
          <button
            v-for="r in rooms"
            :key="r.room_id"
            type="button"
            class="inline-flex items-center gap-1.5 rounded-md border px-2.5 py-1 text-xs font-medium transition-colors"
            :class="
              activeRoomId === r.room_id
                ? 'border-primary bg-primary text-primary-foreground'
                : 'bg-background hover:bg-accent'
            "
            @click="
              activeRoomId = r.room_id;
              selectedSeatId = null
            "
          >
            <span>{{ r.room_name }}</span>
            <span
              v-if="pendingCountInRoom(r.room_id) > 0"
              class="rounded-full px-1.5 py-0.2 text-[10px] font-bold"
              :class="activeRoomId === r.room_id ? 'bg-amber-400 text-slate-950' : 'bg-amber-500 text-white'"
            >
              {{ pendingCountInRoom(r.room_id) }}
            </span>
          </button>
        </div>

        <div class="flex flex-wrap items-center gap-3 text-[11px] text-muted-foreground">
          <span class="flex items-center gap-1"><span class="size-2.5 rounded-sm bg-amber-500" />待认领</span>
          <span class="flex items-center gap-1"><span class="size-2.5 rounded-sm bg-blue-500" />配送中</span>
          <span class="flex items-center gap-1"><span class="size-2.5 rounded-sm bg-emerald-500" />已送达</span>
          <span class="flex items-center gap-1"><span class="size-2.5 rounded-sm border border-rose-400/70 bg-rose-500/15" />故障禁用</span>
          <span class="flex items-center gap-1"><span class="size-2.5 rounded-sm border bg-muted" />常规座位</span>
        </div>
      </div>

      <!-- 2D 网格 -->
      <div v-if="roomGrid" class="overflow-auto rounded-lg border bg-muted/20 p-3">
        <div
          class="grid gap-1.5"
          :style="{ gridTemplateColumns: `repeat(${roomGrid.cols}, minmax(44px, 1fr))` }"
        >
          <template v-for="row in roomGrid.rows" :key="row">
            <template v-for="col in roomGrid.cols" :key="`${row}-${col}`">
              <div v-if="!cellSeat(col, row)" class="h-12" />
              <button
                v-else
                type="button"
                class="relative flex h-12 flex-col items-center justify-center rounded-md border text-[11px] transition-all"
                :class="[
                  selectedSeatId === cellSeat(col, row)!.id ? 'ring-2 ring-primary ring-offset-1' : '',
                  seatVisualState(cellSeat(col, row)!.id) === 'pending'
                    ? 'animate-pulse border-amber-500 bg-amber-500/20 font-semibold text-amber-800 dark:text-amber-200'
                    : seatVisualState(cellSeat(col, row)!.id) === 'claimed'
                      ? 'border-blue-500 bg-blue-500/20 font-semibold text-blue-800 dark:text-blue-200'
                      : seatVisualState(cellSeat(col, row)!.id) === 'delivered'
                        ? 'border-emerald-500/60 bg-emerald-500/15 text-emerald-800 dark:text-emerald-200'
                        : cellSeat(col, row)!.disabled
                          ? 'border-rose-400/70 bg-rose-500/10 text-rose-700 dark:text-rose-300'
                          : cellSeat(col, row)!.seat_no == null
                            ? 'border-dashed bg-muted/40 text-muted-foreground/50'
                            : 'border-border bg-background text-muted-foreground hover:border-primary/40',
                ]"
                @click="selectedSeatId = cellSeat(col, row)!.id"
              >
                <span class="font-mono text-[10px]" :class="cellSeat(col, row)!.disabled ? 'line-through' : ''">
                  {{ cellSeat(col, row)!.seat_no != null ? `#${cellSeat(col, row)!.seat_no}` : '空位' }}
                </span>
                <span class="max-w-full truncate px-1 text-[10px]">
                  {{ cellSeat(col, row)!.disabled ? '故障' : (roomGrid.assignBySeatId.get(cellSeat(col, row)!.id)?.team_name || '—') }}
                </span>
                <span
                  v-if="(tasksBySeatId.get(cellSeat(col, row)!.id)?.length ?? 0) > 0"
                  class="absolute -right-1 -top-1 flex size-4 items-center justify-center rounded-full bg-foreground text-[9px] font-bold text-background"
                >
                  {{ tasksBySeatId.get(cellSeat(col, row)!.id)!.length }}
                </span>
              </button>
            </template>
          </template>
        </div>
      </div>
    </div>

    <!-- 右侧座位任务详情卡 -->
    <div class="space-y-3 rounded-xl border bg-card p-4 lg:col-span-4">
      <div class="flex items-center justify-between border-b pb-2.5">
        <span class="text-sm font-semibold">座位任务详情</span>
        <span v-if="selectedSeatInfo" class="font-mono text-xs text-muted-foreground">
          {{ activeRoom?.room_name }} #{{ selectedSeatInfo.seat.seat_no ?? '?' }}
        </span>
      </div>

      <div v-if="!selectedSeatInfo" class="py-10 text-center text-xs text-muted-foreground">
        点击左侧任意高亮座位查看该选手的气球/棒棒糖任务并一键核销
      </div>

      <template v-else>
        <div class="rounded-lg bg-muted/40 p-3 text-xs">
          <div class="font-semibold">{{ selectedSeatInfo.assign?.team_name || (selectedSeatInfo.seat.disabled ? '故障禁用座位' : '未分配选手') }}</div>
          <div class="mt-0.5 text-muted-foreground">
            位置：{{ selectedSeatInfo.assign?.location_text || `${activeRoom?.room_name} ${selectedSeatInfo.seat.seat_no != null ? '#' + selectedSeatInfo.seat.seat_no : '未编号'}` }}
          </div>
          <div v-if="selectedSeatInfo.seat.disabled" class="mt-1 text-rose-600 dark:text-rose-400">
            状态：故障禁用{{ selectedSeatInfo.seat.disabled_reason ? `（${selectedSeatInfo.seat.disabled_reason}）` : '' }}
          </div>
        </div>

        <div v-if="selectedSeatTasks.length === 0" class="py-6 text-center text-xs text-muted-foreground">
          该座位暂无派发任务
        </div>

        <div v-else class="space-y-2">
          <div v-for="t in selectedSeatTasks" :key="t.id" class="space-y-2 rounded-lg border p-3 text-xs">
            <div class="flex items-center justify-between gap-2">
              <span class="font-semibold">#{{ t.seq_no }} · {{ t.title }}</span>
              <span
                class="rounded-full px-2 py-0.5 text-[10px] font-medium"
                :class="
                  t.status === 'pending'
                    ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                    : t.status === 'claimed'
                      ? 'bg-blue-500/15 text-blue-700 dark:text-blue-300'
                      : 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                "
              >
                {{ t.status === 'pending' ? '待认领' : t.status === 'claimed' ? `配送中(${t.claimed_by})` : '已送达' }}
              </span>
            </div>
            <div class="text-muted-foreground">
              物资：{{ t.item_label }} · 触发 {{ formatRelTime(t.trigger_time_sec) }}
            </div>
            <div v-if="!isReplay" class="flex flex-wrap gap-1.5 pt-1">
              <Button v-if="t.status === 'pending'" size="sm" variant="outline" class="h-7 text-xs" @click="emit('action', t, 'claim')">
                <Hand class="mr-1 size-3" />认领
              </Button>
              <Button v-if="t.status !== 'delivered'" size="sm" class="h-7 text-xs" @click="emit('action', t, 'deliver')">
                <CheckCircle2 class="mr-1 size-3" />已送达
              </Button>
              <Button v-if="t.status !== 'pending'" size="sm" variant="ghost" class="h-7 text-xs" @click="emit('action', t, 'unclaim')">
                <RotateCcw class="mr-1 size-3" />退回
              </Button>
            </div>
          </div>
        </div>
      </template>
    </div>
  </div>
</template>
