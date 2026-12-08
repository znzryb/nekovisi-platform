<script setup lang="ts">
import { computed, ref } from 'vue'

import { AlertTriangle, Download, LayoutGrid, Pencil, Plus, Trash2 } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { deleteRoom, downloadRoomsJson, exportRoomsConfig } from '@/api/rooms'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import { ConfirmDialog } from '@/components/common'
import { assignableIssueLabel } from '@/constants/roomAssignability'
import type { Room, Seat } from '@/types/rooms'

import RoomDialog from './RoomDialog.vue'
import SeatEditor from './SeatEditor.vue'
import SeatLayoutEditor from './SeatLayoutEditor.vue'

const props = withDefaults(
  defineProps<{
    room: Room
    selectable?: boolean
    selected?: boolean
  }>(),
  { selectable: false, selected: false },
)

const emit = defineEmits<{
  changed: []
  'toggle-select': [selected: boolean]
}>()

const editOpen = ref(false)
const seatEditorOpen = ref(false)
const editorOpen = ref(false)
const deleteOpen = ref(false)
const deleting = ref(false)
const exporting = ref(false)

async function handleExportSingle() {
  exporting.value = true
  try {
    const pkg = await exportRoomsConfig([props.room.id])
    downloadRoomsJson(pkg, `${props.room.name}_机房配置.json`)
    toast.success(`已导出「${props.room.name}」配置`)
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '导出失败')
  } finally {
    exporting.value = false
  }
}

/* ───────── 缩略图：按真实 (cols × rows) 比例渲染 + cell 正方形 ───────── */
interface ThumbBox { x1: number; x2: number; y1: number; y2: number; cols: number; rows: number; cellSize: number }
/* cellSize 算法：让每个 cell 保持正方形，且整体不超过 maxWidth=240, maxHeight=120 */
const THUMB_GAP = 2
const THUMB_MAX_W = 240
const THUMB_MAX_H = 120
const thumb = computed<ThumbBox | null>(() => {
  const seats: Seat[] = props.room.seats ?? []
  if (!seats.length) return null
  let x1 = Infinity, y1 = Infinity, x2 = -Infinity, y2 = -Infinity
  for (const s of seats) {
    const sx = typeof s.x === 'number' && Number.isFinite(s.x) ? s.x : NaN
    const sy = typeof s.y === 'number' && Number.isFinite(s.y) ? s.y : NaN
    if (Number.isNaN(sx) || Number.isNaN(sy)) continue  // 跳过非法坐标
    if (sx < x1) x1 = sx
    if (sy < y1) y1 = sy
    if (sx > x2) x2 = sx
    if (sy > y2) y2 = sy
  }
  if (!Number.isFinite(x1)) return null
  const cols = x2 - x1 + 1
  const rows = y2 - y1 + 1
  // cell 必须正方形：在 maxW/MAX_H 限制下取 cellSize
  const maxCellW = (THUMB_MAX_W - THUMB_GAP * (cols - 1)) / cols
  const maxCellH = (THUMB_MAX_H - THUMB_GAP * (rows - 1)) / rows
  const cellSize = Math.max(2, Math.min(maxCellW, maxCellH))
  return { x1, x2, y1, y2, cols, rows, cellSize }
})

const numberedSet = computed(() => {
  const set = new Set<string>()
  for (const s of props.room.seats) {
    if (s.seat_no != null) set.add(`${s.x},${s.y}`)
  }
  return set
})

/* 全部座位坐标集合（用于渲染缩略图 + 跳过空白格） */
const allSeatsSet = computed(() => {
  const set = new Set<string>()
  for (const s of props.room.seats) set.add(`${s.x},${s.y}`)
  return set
})

/* 重复编号坐标集合（缩略图琥珀色高亮） */
const dupCoordsSet = computed(() => {
  const counts = new Map<number, number>()
  for (const s of props.room.seats) {
    if (s.seat_no != null) counts.set(s.seat_no, (counts.get(s.seat_no) ?? 0) + 1)
  }
  const set = new Set<string>()
  for (const s of props.room.seats) {
    if (s.seat_no != null && (counts.get(s.seat_no) ?? 0) > 1) {
      set.add(`${s.x},${s.y}`)
    }
  }
  return set
})

/* 故障禁用座位坐标集合（缩略图玫红色标记） */
const disabledCoordsSet = computed(() => {
  const set = new Set<string>()
  for (const s of props.room.seats) {
    if (s.disabled) set.add(`${s.x},${s.y}`)
  }
  return set
})

const disabledCount = computed(() => props.room.disabled_count ?? disabledCoordsSet.value.size)

function thumbSeatClass(lx: number, ly: number): string {
  if (!thumb.value) return 'rounded-[2px] bg-primary/60'
  const key = `${thumb.value.x1 + (lx - 1)},${thumb.value.y1 + (ly - 1)}`
  if (disabledCoordsSet.value.has(key)) return 'rounded-[2px] bg-rose-500/85'
  if (dupCoordsSet.value.has(key)) return 'rounded-[2px] bg-primary/60 !bg-amber-500'
  if (numberedSet.value.has(key)) return 'rounded-[2px] bg-primary/60'
  return 'rounded-[2px] bg-primary/60 opacity-30 border border-dashed border-muted-foreground/70'
}

const numberedCount = computed(() => numberedSet.value.size)

const usableCount = computed(() => {
  if (props.room.usable_count != null) return props.room.usable_count
  let n = 0
  for (const s of props.room.seats) {
    if (s.seat_no != null && s.seat_no > 0 && !s.disabled) n++
  }
  return n
})

/* 机房是否可用于比赛座位分配：后端 assignable 优先；老版本 API 无该字段时按本地规则降级计算 */
const assignableIssue = computed<string | null>(() => {
  const r = props.room
  if (r.assignable_issue) return r.assignable_issue
  if (r.assignable === true) return null
  if (r.assignable === false) {
    if (r.seat_count === 0) return 'empty'
    if (numberedCount.value === 0) return 'no_numbers'
    if (usableCount.value === 0) return 'all_disabled'
    return null
  }
  // 完全没字段时本地兜底
  if (r.seat_count === 0) return 'empty'
  if (numberedCount.value === 0) return 'no_numbers'
  // 重号检测
  const seen = new Set<string>()
  for (const s of r.seats) {
    if (s.seat_no == null) continue
    const k = String(s.seat_no)
    if (seen.has(k)) return 'duplicate_numbers'
    seen.add(k)
  }
  if (usableCount.value === 0) return 'all_disabled'
  return null
})

const assignableLabel = computed(() =>
  assignableIssue.value ? assignableIssueLabel(assignableIssue.value) : null,
)

/* 真实 (cols × rows) 网格 bbox（用于给不规则布局预留画布） */
interface BBox { cols: number; rows: number }
const bbox = computed<BBox>(() => {
  const t = thumb.value
  if (!t) return { cols: 0, rows: 0 }
  return { cols: t.cols, rows: t.rows }
})

/* 缩略图某格是否有座位（lx, ly 是 1-based 缩略图本地坐标） */
function hasSeat(lx: number, ly: number): boolean {
  if (!thumb.value) return false
  const x = thumb.value.x1 + (lx - 1)
  const y = thumb.value.y1 + (ly - 1)
  return allSeatsSet.value.has(`${x},${y}`)
}

async function handleDelete() {
  deleting.value = true
  try {
    await deleteRoom(props.room.id)
    toast.success(`机房「${props.room.name}」已删除`)
    emit('changed')
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '删除失败，请重试')
  } finally {
    deleting.value = false
    deleteOpen.value = false
  }
}
</script>

<template>
  <div
    class="group relative flex flex-col overflow-hidden rounded-xl border bg-card p-4 transition-all hover:shadow-md"
    :class="selected ? 'border-primary ring-2 ring-primary/30' : 'border-border/60 hover:border-border'"
  >
    <!-- 顶部：标题 + 编号状态 -->
    <div class="mb-3 flex items-start justify-between gap-3">
      <div class="flex min-w-0 flex-1 items-start gap-2">
        <Checkbox
          v-if="selectable"
          class="mt-0.5 shrink-0"
          :model-value="selected"
          @update:model-value="(v: boolean | 'indeterminate') => emit('toggle-select', v === true)"
        />
        <div class="min-w-0 flex-1">
          <h3 class="line-clamp-2 text-[15px] font-semibold leading-snug text-foreground">
            {{ room.name }}
          </h3>
          <!-- 不可用于比赛分配时的徽章 -->
          <div v-if="assignableLabel" class="mt-1.5">
            <span
              class="inline-flex items-center gap-1 rounded-md border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-[11px] font-medium text-amber-600 dark:text-amber-400"
              :title="assignableLabel + ' — 该机房不会用于比赛座位分配'"
            >
              <AlertTriangle class="size-3" />
              {{ assignableLabel }}
            </span>
          </div>
        </div>
      </div>
      <div v-if="thumb" class="shrink-0 text-right">
        <div class="text-[10px] uppercase tracking-wider text-muted-foreground">编号</div>
        <div class="text-[13px] font-medium leading-tight">
          <span :class="numberedCount > 0 ? 'text-primary' : 'text-muted-foreground'">{{ numberedCount }}</span>
          <span class="text-muted-foreground">/{{ room.seat_count }}</span>
        </div>
      </div>
      <div v-else class="shrink-0 text-right text-[10px] uppercase tracking-wider text-muted-foreground">
        空机房
      </div>
    </div>

    <!-- 缩略图：按真实 (cols × rows) 比例 + 座位永远正方形 -->
    <div class="mb-3 rounded-lg bg-muted/40 p-3">
      <div v-if="thumb" class="space-y-2">
        <!-- 外层 wrapper: flex 居中，溢出隐藏 -->
        <div class="flex h-[140px] items-center justify-center overflow-hidden">
          <div
            :style="{
              width: `${thumb.cellSize * bbox.cols + (bbox.cols - 1) * 2}px`,
              height: `${thumb.cellSize * bbox.rows + (bbox.rows - 1) * 2}px`,
              display: 'grid',
              gridTemplateColumns: `repeat(${bbox.cols}, ${thumb.cellSize}px)`,
              gridTemplateRows: `repeat(${bbox.rows}, ${thumb.cellSize}px)`,
              gap: '2px',
            }"
          >
            <template v-for="ly in bbox.rows" :key="ly">
              <template v-for="lx in bbox.cols" :key="lx">
                <div
                  v-if="hasSeat(lx, ly)"
                  :class="thumbSeatClass(lx, ly)"
                  :style="{ gridColumn: lx, gridRow: ly }"
                />
              </template>
            </template>
          </div>
        </div>
        <!-- 网格规格 -->
        <div class="flex items-center justify-between text-[11px] text-muted-foreground">
          <span class="font-mono">{{ thumb.cols }} × {{ thumb.rows }}</span>
          <span>
            {{ numberedCount }} 个已编号<template v-if="disabledCount > 0"> · <span class="font-medium text-rose-600 dark:text-rose-400">{{ disabledCount }} 故障禁用</span></template><template v-if="room.seat_count > numberedCount"> · {{ room.seat_count - numberedCount }} 占位</template>
          </span>
        </div>
      </div>

      <div v-else class="flex h-24 items-center justify-center text-[13px] text-muted-foreground">
        尚未创建座位
      </div>
    </div>

    <!-- 底部：主操作（左）+ 次要操作（右） -->
    <div class="mt-auto flex items-center justify-between gap-2">
      <Button
        size="sm"
        variant="outline"
        class="h-8 gap-1.5 border-primary/40 text-[12px] font-medium text-primary hover:bg-primary hover:text-primary-foreground"
        @click="editorOpen = true"
      >
        <LayoutGrid class="size-3.5" />
        布局编辑器
      </Button>

      <div class="flex shrink-0 items-center gap-0.5">
        <Button
          variant="ghost"
          size="icon"
          class="size-7 text-muted-foreground hover:text-foreground"
          aria-label="导出机房配置"
          title="导出该机房配置（JSON）"
          :disabled="exporting"
          @click="handleExportSingle"
        >
          <Download class="size-4" />
        </Button>
        <Button
          variant="ghost"
          size="icon"
          class="size-7 text-muted-foreground hover:text-foreground"
          aria-label="添加座位"
          @click="seatEditorOpen = true"
        >
          <Plus class="size-4" />
        </Button>
        <Button
          variant="ghost"
          size="icon"
          class="size-7 text-muted-foreground hover:text-foreground"
          aria-label="编辑机房"
          @click="editOpen = true"
        >
          <Pencil class="size-4" />
        </Button>
        <Button
          variant="ghost"
          size="icon"
          class="size-7 text-muted-foreground hover:text-destructive"
          aria-label="删除机房"
          @click="deleteOpen = true"
        >
          <Trash2 class="size-4" />
        </Button>
      </div>
    </div>
  </div>

  <RoomDialog :open="editOpen" :room="room" @update:open="editOpen = $event" @saved="emit('changed')" />
  <SeatEditor
    :open="seatEditorOpen"
    :room="room"
    @update:open="seatEditorOpen = $event"
    @saved="emit('changed')"
  />
  <SeatLayoutEditor
    v-if="editorOpen"
    :open="editorOpen"
    :room-id="room.id"
    :room-name="room.name"
    :initial-seats="room.seats"
    @update:open="editorOpen = $event"
    @changed="emit('changed')"
  />

  <ConfirmDialog
    :open="deleteOpen"
    :title="`删除机房「${room.name}」`"
    description="确认删除该机房及其所有座位？"
    :warning="'删除后无法恢复；若机房仍被未归档比赛引用，请先在比赛中移除该机房。'"
    danger-level="danger"
    confirm-text="确认删除"
    :loading="deleting"
    @update:open="deleteOpen = $event"
    @confirm="handleDelete"
  />
</template>