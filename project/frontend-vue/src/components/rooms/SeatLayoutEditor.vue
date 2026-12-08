<script setup lang="ts">
/**
 * SeatLayoutEditor.vue — 机房 2D 座位布局编辑器
 *
 * 核心功能：
 * 1. 无限画布：中/右键拖动平移，左键框选任意区域，视口裁剪仅渲染可视区格子
 * 2. 座位管理：框选后批量创建座位 / 删除座位，双击单点改号
 * 3. 智能编号：按行/按列跨过道顺序编号，清除编号保留占位座，Excel 风格右下角拖拽把手连续填号
 *
 * 坐标模型：
 * - 格子坐标 (gx, gy)：整数，可为负（后端支持 -9999..9999）
 * - viewX/viewY：画布内容相对容器左上角的像素偏移
 * - 格子屏幕位置 = gx * CELL - viewX
 */
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import {
  AlertTriangle,
  ArrowDown,
  ArrowRight,
  Ban,
  CheckCircle2,
  Crosshair,
  Eraser,
  LayoutGrid,
  Loader2,
  Plus,
  Trash2,
  X,
} from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { batchUpsertSeats, deleteSeat, setSeatsDisabled } from '@/api/rooms'
import { Button } from '@/components/ui/button'
import type { Seat } from '@/types/rooms'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog'

const props = defineProps<{
  open: boolean
  roomId: number
  roomName?: string
  initialSeats: Seat[]
}>()

const emit = defineEmits<{
  'update:open': [v: boolean]
  changed: []
}>()

// ───────── 状态 ─────────

/** 所有座位：Map<"gx,gy", Seat> */
const seats = reactive(new Map<string, Seat>())
/** 当前框选的格子：Set<"gx,gy"> */
const selected = ref<Set<string>>(new Set())
/** 画布偏移（像素）：内容相对容器左上角 */
const viewX = ref(0)
const viewY = ref(0)
/** 格子基准尺寸 */
const CELL = 32

/** 单点编辑：正在编辑的座位 */
const editingCell = ref<{ x: number; y: number; seatNo: number | null; disabled: boolean; disabledReason: string } | null>(null)
const editInput = ref('')
const editDisabled = ref(false)
const editDisabledReason = ref('')
const editInputEl = ref<HTMLInputElement | null>(null)
/** 批量故障禁用原因输入（留空则不写原因） */
const faultReasonInput = ref('')
/** 按下位置（区分单击/拖拽） */
const mouseDownPos = ref<{ px: number; py: number } | null>(null)
/** 鼠标悬停的网格坐标（状态提示用） */
const hoverCell = ref<{ x: number; y: number } | null>(null)

const saving = ref(false)
const canvasEl = ref<HTMLElement | null>(null)
const canvasSize = ref({ width: 800, height: 500 })

// 框选状态
const boxStart = ref<{ x: number; y: number } | null>(null)
const boxEnd = ref<{ x: number; y: number } | null>(null)
const panning = ref<{ sx: number; sy: number; vx: number; vy: number } | null>(null)

// ───────── 初始化与视图控制 ─────────

/** 将所有座位居中显示；无座位时回到原点 (0,0) */
function centerView() {
  if (seats.size === 0) {
    viewX.value = 0
    viewY.value = 0
    return
  }
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity
  for (const s of seats.values()) {
    if (s.x < minX) minX = s.x
    if (s.y < minY) minY = s.y
    if (s.x > maxX) maxX = s.x
    if (s.y > maxY) maxY = s.y
  }
  const cx = (minX + maxX + 1) / 2
  const cy = (minY + maxY + 1) / 2
  viewX.value = cx * CELL - canvasSize.value.width / 2
  viewY.value = cy * CELL - canvasSize.value.height / 2
}

// 同步初始化座位集合，避免 Teleport 挂载画布触发 watch(canvasEl) 时 seats 尚未就绪
for (const s of props.initialSeats) seats.set(`${s.x},${s.y}`, s)

// 画布尺寸观察：Dialog 内容经 Teleport 挂载，canvasEl 在 onMounted 后才就绪，需用 watch 监听
let ro: ResizeObserver | null = null
let centeredAfterMeasure = false

watch(
  canvasEl,
  (el) => {
    if (ro) {
      ro.disconnect()
      ro = null
    }
    if (!el) return
    const update = () => {
      const r = el.getBoundingClientRect()
      if (r.width > 0 && r.height > 0) {
        canvasSize.value = { width: r.width, height: r.height }
        if (!centeredAfterMeasure) {
          centeredAfterMeasure = true
          if (seats.size > 0) centerView()
        }
      }
    }
    update()
    ro = new ResizeObserver(update)
    ro.observe(el)
  },
  { immediate: true },
)

onMounted(() => {
  if (seats.size > 0 && !centeredAfterMeasure) {
    centerView()
  }
})
onUnmounted(() => { if (ro) ro.disconnect() })

// ───────── 工具 ─────────

const keyOf = (x: number, y: number) => `${x},${y}`
const parseKey = (k: string): [number, number] => k.split(',').map(Number) as [number, number]

/**
 * 视口内的格子范围。
 * 屏幕像素 p → 格子坐标 g = floor((p + view) / CELL)
 * 视口 = 容器 0..w → 格子 x ∈ [floor(view/CELL), floor((view+w)/CELL)]
 */
const viewportCells = computed(() => {
  const x1 = Math.floor(viewX.value / CELL) - 2
  const y1 = Math.floor(viewY.value / CELL) - 2
  const x2 = Math.floor((viewX.value + canvasSize.value.width) / CELL) + 2
  const y2 = Math.floor((viewY.value + canvasSize.value.height) / CELL) + 2
  return { x1, y1, x2, y2 }
})

/** 渲染所有格子（视口内） */
const cellsToRender = computed(() => {
  const out: Array<{ x: number; y: number; key: string; seat: Seat | null }> = []
  const { x1, y1, x2, y2 } = viewportCells.value
  const seatKeys = new Set(seats.keys())
  for (let y = y1; y <= y2; y++) {
    for (let x = x1; x <= x2; x++) {
      const k = keyOf(x, y)
      out.push({ x, y, key: k, seat: seatKeys.has(k) ? (seats.get(k) ?? null) : null })
    }
  }
  return out
})

/** 格子 → 屏幕像素（相对容器） */
const gridToScreen = (gx: number, gy: number) => ({
  px: gx * CELL - viewX.value,
  py: gy * CELL - viewY.value,
})

/** 屏幕像素（相对容器）→ 格子 */
const screenToGrid = (px: number, py: number) => ({
  x: Math.floor((px + viewX.value) / CELL),
  y: Math.floor((py + viewY.value) / CELL),
})

// ───────── 统计指标 ─────────

const numberedCount = computed(() => {
  let n = 0
  for (const s of seats.values()) {
    if (s.seat_no != null) n++
  }
  return n
})

const placeholderCount = computed(() => seats.size - numberedCount.value)

const disabledCount = computed(() => {
  let n = 0
  for (const s of seats.values()) {
    if (s.disabled) n++
  }
  return n
})

const hoverSeat = computed(() => {
  if (!hoverCell.value) return null
  return seats.get(keyOf(hoverCell.value.x, hoverCell.value.y)) ?? null
})

// ───────── 交互 ─────────

function onMouseDown(e: MouseEvent) {
  // 点击画布其他区域：关闭单点编辑弹窗并默认保存（弹窗自身有 @mousedown.stop 不会触发这里）
  if (editingCell.value && e.button === 0) {
    void saveEditCell()
  }
  const rect = (canvasEl.value as HTMLElement).getBoundingClientRect()
  const px = e.clientX - rect.left
  const py = e.clientY - rect.top
  if (e.button === 1 || e.button === 2) {
    // 中/右键：平移
    panning.value = { sx: e.clientX, sy: e.clientY, vx: viewX.value, vy: viewY.value }
    e.preventDefault()
    return
  }
  if (e.button === 0) {
    // 左键：框选（记录按下位置，用于区分单击/拖拽）
    const g = screenToGrid(px, py)
    boxStart.value = g
    boxEnd.value = g
    mouseDownPos.value = { px, py }
  }
}

function onMouseMove(e: MouseEvent) {
  const rect = (canvasEl.value as HTMLElement | null)?.getBoundingClientRect()
  if (rect) {
    const g = screenToGrid(e.clientX - rect.left, e.clientY - rect.top)
    hoverCell.value = g
    if (boxStart.value) {
      boxEnd.value = g
    }
  }
  if (panning.value) {
    viewX.value = panning.value.vx - (e.clientX - panning.value.sx)
    viewY.value = panning.value.vy - (e.clientY - panning.value.sy)
  }
}

function onMouseLeave(e: MouseEvent) {
  hoverCell.value = null
  onMouseUp(e)
}

function onMouseUp(e: MouseEvent) {
  if (panning.value) {
    panning.value = null
    return
  }
  // 单击/拖拽统一走框选：单击 = 1x1 选区，拖拽 = 矩形选区。
  // 单点编辑由格子的 @dblclick 触发（避免单击弹窗干扰框选）。
  if (mouseDownPos.value) {
    mouseDownPos.value = null
  }
  if (boxStart.value && boxEnd.value) {
    // 框选完成：只选中矩形内格子（不自动创建）
    const xa = Math.min(boxStart.value.x, boxEnd.value.x)
    const xb = Math.max(boxStart.value.x, boxEnd.value.x)
    const ya = Math.min(boxStart.value.y, boxEnd.value.y)
    const yb = Math.max(boxStart.value.y, boxEnd.value.y)
    const sel = new Set<string>()
    for (let y = ya; y <= yb; y++) {
      for (let x = xa; x <= xb; x++) {
        sel.add(keyOf(x, y))
      }
    }
    selected.value = sel
  }
  boxStart.value = null
  boxEnd.value = null
}

function clearSelection() {
  selected.value = new Set()
}

// ───────── 工具栏操作 ─────────

/** 把选中的空格变成座位 */
async function createSelected() {
  const items: Array<{ x: number; y: number; seat_no: null }> = []
  for (const k of selected.value) {
    if (!seats.has(k)) {
      const [x, y] = parseKey(k)
      items.push({ x, y, seat_no: null })
    }
  }
  if (items.length === 0) {
    toast.info('选中区域没有空格')
    return
  }
  if (items.length > 500) {
    toast.error(`单次最多创建 500 个座位（当前 ${items.length}）`)
    return
  }
  saving.value = true
  try {
    const res = await batchUpsertSeats(props.roomId, { items })
    for (const s of res.created) seats.set(keyOf(s.x, s.y), s)
    toast.success(`已创建 ${res.created.length} 个座位${res.skipped.length ? `（${res.skipped.length} 个跳过）` : ''}`)
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '创建失败')
  } finally {
    saving.value = false
  }
}

/** 删除选中的座位（变回空格） */
async function deleteSelected() {
  const ids: number[] = []
  for (const k of selected.value) {
    const seat = seats.get(k)
    if (seat && seat.id) ids.push(seat.id)
  }
  if (ids.length === 0) {
    toast.info('选中区域没有座位')
    return
  }
  saving.value = true
  try {
    // 以服务端结果为准：全部成功才本地删除，部分失败只删成功的（避免本地 map 与 DB 漂移）
    const results = await Promise.allSettled(ids.map(id => deleteSeat(id)))
    const failedIdx: number[] = []
    results.forEach((r, i) => {
      if (r.status === 'rejected') failedIdx.push(i)
    })
    if (failedIdx.length === 0) {
      for (const k of [...selected.value]) {
        seats.delete(k)
      }
      selected.value = new Set()
      toast.success(`已删除 ${ids.length} 个座位`)
    } else {
      const failedKeys = new Set(failedIdx.map(i => ids[i]).map(id => {
        for (const [k, s] of seats) if (s.id === id) return k
        return ''
      }))
      for (const k of [...selected.value]) {
        if (!failedKeys.has(k)) seats.delete(k)
      }
      selected.value = new Set()
      toast.error(`删除失败 ${failedIdx.length} 个（如被进行中的比赛引用），已删除 ${ids.length - failedIdx.length} 个`)
    }
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '删除失败')
  } finally {
    saving.value = false
  }
}

/** 选区中已有座位列表（不规则分段布局可跨过道框选，仅对已有座位生效） */
const selectedSeatsList = computed(() => {
  const out: Seat[] = []
  for (const k of selected.value) {
    const s = seats.get(k)
    if (s) out.push(s)
  }
  return out
})

const selectedEmptyCount = computed(() => selected.value.size - selectedSeatsList.value.length)
const selectedUnnumberedCount = computed(() => selectedSeatsList.value.filter((s) => s.seat_no == null).length)
const selectedNumberedCount = computed(() => selectedSeatsList.value.filter((s) => s.seat_no != null).length)
const selectedEnabledCount = computed(() => selectedSeatsList.value.filter((s) => !s.disabled).length)
const selectedDisabledCount = computed(() => selectedSeatsList.value.filter((s) => !!s.disabled).length)

const nextAvailableSeatNo = computed(() => {
  let maxNo = 0
  for (const s of seats.values()) {
    if (s.seat_no != null && s.seat_no > maxNo) maxNo = s.seat_no
  }
  return maxNo + 1
})

const seqStartInput = ref('')

/** 跨过道/分断顺序编号：仅给选中区域内“尚未编号的已有座位”连续编号，自动跳过空白过道/柱子与已编号座 */
async function numberSelectedSeats(direction: 'row' | 'col') {
  const targets = selectedSeatsList.value.filter((s) => s.seat_no == null)
  if (targets.length === 0) {
    toast.info('选中区域没有待编号的已有座位（空白过道不会自动建座）')
    return
  }
  if (targets.length > 500) {
    toast.error(`单次最多编号 500 个座位（当前 ${targets.length}）`)
    return
  }
  const parsed = Number(seqStartInput.value.trim())
  const startNo = Number.isInteger(parsed) && parsed > 0 ? parsed : nextAvailableSeatNo.value
  targets.sort((a, b) =>
    direction === 'row' ? (a.y - b.y) || (a.x - b.x) : (a.x - b.x) || (a.y - b.y),
  )
  const items = targets.map((s, idx) => ({ x: s.x, y: s.y, seat_no: startNo + idx }))
  saving.value = true
  try {
    const res = await batchUpsertSeats(props.roomId, { items })
    for (const s of res.updated) seats.set(keyOf(s.x, s.y), s)
    for (const s of res.created) seats.set(keyOf(s.x, s.y), s)
    seqStartInput.value = ''
    toast.success(`已按${direction === 'row' ? '行' : '列'}顺序编号 ${res.updated.length + res.created.length} 个座位（#${startNo}..#${startNo + items.length - 1}）`)
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '顺序编号失败')
  } finally {
    saving.value = false
  }
}

/** 清空选中座位编号（保留机位作为故障/备用占位座，排座时自动跳过） */
async function clearSelectedNumbers() {
  const targets = selectedSeatsList.value.filter((s) => s.seat_no != null)
  if (targets.length === 0) {
    toast.info('选中区域没有已编号的座位')
    return
  }
  saving.value = true
  try {
    const items = targets.map((s) => ({ x: s.x, y: s.y, seat_no: null, clear_seat_no: true }))
    const res = await batchUpsertSeats(props.roomId, { items })
    for (const s of res.updated) seats.set(keyOf(s.x, s.y), s)
    toast.success(`已清除 ${res.updated.length} 个座位编号（保留为占位座）`)
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '清除编号失败')
  } finally {
    saving.value = false
  }
}

/** 批量标记/取消选中座位的故障禁用状态（保留编号与物理坐标，排座自动跳过） */
async function toggleSelectedDisabled(disabled: boolean) {
  const targets = selectedSeatsList.value.filter((s) => (disabled ? !s.disabled : !!s.disabled))
  if (targets.length === 0) {
    toast.info(disabled ? '选中区域没有可禁用的正常座位' : '选中区域没有已禁用的故障座位')
    return
  }
  const ids = targets.map((s) => s.id).filter((id): id is number => typeof id === 'number' && id > 0)
  if (ids.length === 0) return
  const reason = disabled ? faultReasonInput.value.trim() || null : null
  if (reason && reason.length > 200) {
    toast.error('故障原因不能超过 200 字')
    return
  }
  saving.value = true
  try {
    const res = await setSeatsDisabled(ids, disabled, reason)
    for (const s of res.updated) seats.set(keyOf(s.x, s.y), s)
    if (disabled) faultReasonInput.value = ''
    toast.success(
      disabled
        ? `已标记 ${res.count} 个座位为故障禁用（排座自动跳过）`
        : `已恢复 ${res.count} 个座位为正常可用`,
    )
  } catch (err) {
    toast.error(err instanceof Error ? err.message : (disabled ? '标记故障失败' : '恢复可用失败'))
  } finally {
    saving.value = false
  }
}

/** 双击座位：弹出编号与故障状态编辑框 */
function startEditCell(x: number, y: number) {
  const seat = seats.get(keyOf(x, y))
  if (!seat) return
  const isDis = Boolean(seat.disabled)
  const reason = seat.disabled_reason ?? ''
  editingCell.value = { x, y, seatNo: seat.seat_no, disabled: isDis, disabledReason: reason }
  editInput.value = seat.seat_no == null ? '' : String(seat.seat_no)
  editDisabled.value = isDis
  editDisabledReason.value = reason
  void nextTick(() => {
    editInputEl.value?.focus()
    editInputEl.value?.select()
  })
}

/** 保存单点编号与故障状态（回车 / 确认按钮） */
async function saveEditCell() {
  if (!editingCell.value) return
  const { x, y } = editingCell.value
  const val = String(editInput.value ?? '').trim()
  let seatNo: number | null = null
  if (val !== '') {
    const n = Number(val)
    if (!Number.isFinite(n) || n <= 0) {
      toast.error('编号必须是正整数')
      return
    }
    seatNo = n
  }
  const disabled = editDisabled.value
  const disabledReason = disabled ? editDisabledReason.value.trim() : null
  if (disabledReason && disabledReason.length > 200) {
    toast.error('故障原因不能超过 200 字')
    return
  }
  editingCell.value = null
  saving.value = true
  try {
    const items = [{ x, y, seat_no: seatNo, disabled, disabled_reason: disabledReason }]
    const res = await batchUpsertSeats(props.roomId, { items })
    for (const s of res.updated) seats.set(keyOf(s.x, s.y), s)
    for (const s of res.created) seats.set(keyOf(s.x, s.y), s)
    if (res.skipped.length > 0) {
      toast.error(res.skipped[0].reason === 'seat_no_conflict' ? '编号冲突，已被其他座位占用' : '保存失败')
    }
  } catch (err) {
    toast.error(err instanceof Error ? err.message : '保存失败')
  } finally {
    saving.value = false
  }
}

function cancelEditCell() {
  editingCell.value = null
}

/** 单点编辑弹框位置（基于真实画布尺寸夹紧，防止右侧/顶部溢出） */
const editPopoverStyle = computed(() => {
  if (!editingCell.value) return {}
  const p = gridToScreen(editingCell.value.x, editingCell.value.y)
  const popW = 280
  const popH = 204
  const maxLeft = Math.max(8, canvasSize.value.width - popW - 8)
  const left = Math.min(Math.max(p.px, 8), maxLeft)
  const top = p.py - popH - 8 >= 8 ? p.py - popH - 8 : Math.min(p.py + CELL + 8, Math.max(8, canvasSize.value.height - popH - 8))
  return { left: `${left}px`, top: `${top}px` }
})

/** 当前选中矩形（用于把手判断） */
const selectionRect = computed(() => {
  if (selected.value.size === 0) return null
  let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity
  for (const k of selected.value) {
    const [x, y] = parseKey(k)
    if (x < minX) minX = x
    if (y < minY) minY = y
    if (x > maxX) maxX = x
    if (y > maxY) maxY = y
  }
  if (!Number.isFinite(minX)) return null
  return { x1: minX, y1: minY, x2: maxX, y2: maxY }
})

/** 选中区域是否全为座位（决定是否显示编号把手） */
const allSelectedAreSeats = computed(() => {
  const r = selectionRect.value
  if (!r) return false
  for (let y = r.y1; y <= r.y2; y++) {
    for (let x = r.x1; x <= r.x2; x++) {
      if (!seats.has(keyOf(x, y))) return false
    }
  }
  return true
})

/** 选中矩形是否为完整矩形（无空洞，Excel 把手需要） */
const selectionIsRect = computed(() => {
  const r = selectionRect.value
  if (!r) return false
  const total = (r.x2 - r.x1 + 1) * (r.y2 - r.y1 + 1)
  return total === selected.value.size
})

const selectionDimLabel = computed(() => {
  if (selected.value.size === 0) return ''
  const r = selectionRect.value
  if (r && selectionIsRect.value) {
    const cols = r.x2 - r.x1 + 1
    const rows = r.y2 - r.y1 + 1
    return `${cols}×${rows} (${selected.value.size} 格)`
  }
  return `${selected.value.size} 格`
})

// ───────── Excel 编号填充（右下角把手）─────────

/** 编号填充拖拽状态 */
const fillDragging = ref(false)
const fillStart = ref<{ x: number; y: number } | null>(null)  // 把手起点（网格）
const fillEnd = ref<{ x: number; y: number } | null>(null)    // 当前拖到哪（网格）
const fillRawStart = ref<{ px: number; py: number } | null>(null)  // 原始像素起点（方向判定用）
const fillRawEnd = ref<{ px: number; py: number } | null>(null)    // 原始像素当前点

/** 拖拽主轴（基于原始像素位移，避免 sub-cell 时被 floor 误判成横向） */
function fillAxis(): 'row' | 'col' | null {
  if (!fillRawStart.value || !fillRawEnd.value) return null
  const dx = fillRawEnd.value.px - fillRawStart.value.px
  const dy = fillRawEnd.value.py - fillRawStart.value.py
  return Math.abs(dx) >= Math.abs(dy) ? 'row' : 'col'
}

/** 计算填充目标范围：选择矩形 + 拖拽扩展。
 * 把手画在选区右下角外侧 (x2+1, y2+1)，向右/下扩展要 -1（拖 N 格 = 扩展 N 格），向左/上直接用终点。 */
function computeFillRange(): { x1: number; x2: number; y1: number; y2: number; axis: 'row' | 'col' } | null {
  const r = selectionRect.value
  if (!r || !fillStart.value || !fillEnd.value) return null
  const axis = fillAxis()
  if (!axis) return null
  const dx = fillEnd.value.x - fillStart.value.x
  const dy = fillEnd.value.y - fillStart.value.y
  let x1 = r.x1, x2 = r.x2, y1 = r.y1, y2 = r.y2
  if (axis === 'row') {
    if (dx >= 0) x2 = Math.max(x2, fillEnd.value.x - 1)
    else x1 = Math.min(x1, fillEnd.value.x)
  } else {
    if (dy >= 0) y2 = Math.max(y2, fillEnd.value.y - 1)
    else y1 = Math.min(y1, fillEnd.value.y)
  }
  return { x1, x2, y1, y2, axis }
}

/** 房间内被重复使用的编号（重号格子背景高亮提醒） */
const dupSeatNos = computed(() => {
  const counts = new Map<number, number>()
  for (const s of seats.values()) {
    if (s.seat_no != null) counts.set(s.seat_no, (counts.get(s.seat_no) ?? 0) + 1)
  }
  const set = new Set<number>()
  for (const [no, c] of counts) if (c > 1) set.add(no)
  return set
})

/** 选中矩形内是否有已编号座位（无编号的选区不显示把手，拖了也没序列可续） */
const selectionHasNumber = computed(() => {
  const r = selectionRect.value
  if (!r) return false
  for (let y = r.y1; y <= r.y2; y++) {
    for (let x = r.x1; x <= r.x2; x++) {
      const s = seats.get(keyOf(x, y))
      if (s && s.seat_no != null) return true
    }
  }
  return false
})

/** 把手位置（选中矩形右下角） */
const handlePos = computed(() => {
  if (!selectionRect.value || !allSelectedAreSeats.value || !selectionIsRect.value || !selectionHasNumber.value) return null
  const r = selectionRect.value
  const p = gridToScreen(r.x2 + 1, r.y2 + 1)  // 右下角外侧
  return { px: p.px - 5, py: p.py - 5 }
})

/** 拖把手 → 给拖拽范围填充编号（Excel 语义：每行/列用各自源序列续号，重号允许由前端高亮提醒） */
async function fillNumbers() {
  if (!fillStart.value || !fillEnd.value || !selectionRect.value) return
  const r = selectionRect.value
  const range = computeFillRange()
  if (!range) return
  const { x1, x2, y1, y2, axis } = range
  const dx = fillEnd.value.x - fillStart.value.x
  const dy = fillEnd.value.y - fillStart.value.y

  // 按拖拽方向读取源序列：向右=逐行读 [x1..x2]，向下=逐列读 [y1..y2]；向左/上方向反转
  const seqs: number[][] = []
  if (axis === 'row') {
    for (let y = r.y1; y <= r.y2; y++) {
      const rowNums: number[] = []
      for (let x = r.x1; x <= r.x2; x++) {
        const s = seats.get(keyOf(x, y))
        if (s?.seat_no != null) rowNums.push(s.seat_no)
      }
      if (rowNums.length > 0) seqs.push(dx >= 0 ? rowNums : [...rowNums].reverse())
    }
  } else {
    for (let x = r.x1; x <= r.x2; x++) {
      const colNums: number[] = []
      for (let y = r.y1; y <= r.y2; y++) {
        const s = seats.get(keyOf(x, y))
        if (s?.seat_no != null) colNums.push(s.seat_no)
      }
      if (colNums.length > 0) seqs.push(dy >= 0 ? colNums : [...colNums].reverse())
    }
  }
  if (seqs.length === 0 || !seqs.some((s) => s.length > 0)) {
    toast.info('请先给选中的座位输入编号，再拖拽填充')
    return
  }

  // 上限保护：超大范围直接拒绝（后端单批 500，双循环也会卡死页面）
  const area = (x2 - x1 + 1) * (y2 - y1 + 1)
  if (area > 500) {
    toast.error(`填充范围过大（${area} 格，上限 500），请缩小拖拽范围`)
    return
  }

  // 收集填充目标：范围内【空位（无座位）→ 创建】+【已有座位但未编号 → 补号】；排除源选区；已编号的跳过不覆盖
  const cells: Array<{ x: number; y: number }> = []
  for (let y = y1; y <= y2; y++) {
    for (let x = x1; x <= x2; x++) {
      if (x >= r.x1 && x <= r.x2 && y >= r.y1 && y <= r.y2) continue
      const seat = seats.get(keyOf(x, y))
      if (!seat || seat.seat_no == null) cells.push({ x, y })
    }
  }
  if (cells.length === 0) {
    toast.info('拖拽范围内没有可填充的位置')
    return
  }

  // 排序：向右=行优先（x 升序），向下=列优先（y 升序）
  const sorted = [...cells]
  if (axis === 'row') sorted.sort((a, b) => (a.x - b.x) || (a.y - b.y))
  else sorted.sort((a, b) => (a.y - b.y) || (a.x - b.x))

  // 编号分配：每行/列用各自的源序列续号（Excel 规则）；重号允许，不回避；续号 <1 截断
  const numItems: Array<{ x: number; y: number; seat_no: number }> = []
  let tooLow = 0
  const fallbackSeq = seqs[seqs.length - 1]
  for (const c of sorted) {
    const idx = axis === 'row' ? c.y - r.y1 : c.x - r.x1
    const seq = seqs[idx] && seqs[idx].length > 0 ? seqs[idx] : fallbackSeq
    if (!seq || seq.length === 0) continue
    const st = seq.length >= 2 ? (seq[1] - seq[0] || 1) : 1
    const last = seq[seq.length - 1]
    const no =
      axis === 'row'
        ? last + (dx >= 0 ? c.x - r.x2 : r.x1 - c.x) * st
        : last + (dy >= 0 ? c.y - r.y2 : r.y1 - c.y) * st
    if (no < 1) {
      tooLow++
      continue
    }
    numItems.push({ x: c.x, y: c.y, seat_no: no })
  }
  if (numItems.length === 0) {
    toast.warning('该方向续号会变成 0 或负数（座位编号必须为正整数），请先增大源区编号或缩小范围')
    return
  }
  saving.value = true
  try {
    const res = await batchUpsertSeats(props.roomId, { items: numItems })
    for (const s of res.created) seats.set(keyOf(s.x, s.y), s)
    for (const s of res.updated) seats.set(keyOf(s.x, s.y), s)
    // 选区扩展：填充成功的格子并入选中（Excel 行为：填充后选区 = 原选区 + 新填充区，把手随之移到新角）
    for (const s of [...res.created, ...res.updated]) selected.value.add(keyOf(s.x, s.y))
    const applied = res.created.length + res.updated.length
    if (res.skipped.length > 0) {
      const invalid = res.skipped.filter((s) => s.reason === 'invalid_seat_no' || s.reason === 'invalid_coordinates')
      toast.warning(`已填充 ${applied} 个；${res.skipped.length} 个被跳过（${invalid.length} 个非法编号/坐标）`)
    } else {
      toast.success(`已填充 ${applied} 个（新建 ${res.created.length}，补号 ${res.updated.length}）`)
    }
    if (tooLow > 0) toast.info(`另有 ${tooLow} 个因续号 <1 未填充`)
  } catch (err) {
    toast.error(`填充失败：${(err as Error).message}`)
  } finally {
    saving.value = false
  }
}

/** 把手 mousedown：开始填充拖拽（全局监听，不干扰画布框选/平移） */
function onHandleMouseDown(e: MouseEvent) {
  e.stopPropagation()
  e.preventDefault()
  if (!selectionRect.value) return
  // 把手画在选区右下角外侧一格 (x2+1, y2+1)，拖拽起点以把手为准
  const g = { x: selectionRect.value.x2 + 1, y: selectionRect.value.y2 + 1 }
  const p = gridToScreen(g.x, g.y)
  fillStart.value = g
  fillEnd.value = g
  fillRawStart.value = { px: p.px, py: p.py }
  fillRawEnd.value = { px: p.px, py: p.py }
  fillDragging.value = true
  // 全局监听 mousemove/mouseup（避免画布容器事件分支冲突）
  window.addEventListener('mousemove', onHandleWindowMove)
  window.addEventListener('mouseup', onHandleWindowUp)
}

function onHandleWindowMove(e: MouseEvent) {
  if (!fillDragging.value) return
  const rect = (canvasEl.value as HTMLElement).getBoundingClientRect()
  fillEnd.value = screenToGrid(e.clientX - rect.left, e.clientY - rect.top)
  fillRawEnd.value = { px: e.clientX - rect.left, py: e.clientY - rect.top }
}

async function onHandleWindowUp() {
  if (!fillDragging.value) return
  fillDragging.value = false
  window.removeEventListener('mousemove', onHandleWindowMove)
  window.removeEventListener('mouseup', onHandleWindowUp)
  if (fillStart.value && fillEnd.value) {
    await fillNumbers()
  }
  fillStart.value = null
  fillEnd.value = null
  fillRawStart.value = null
  fillRawEnd.value = null
}

/** 组件卸载时清理（防内存泄漏） */
onUnmounted(() => {
  window.removeEventListener('mousemove', onHandleWindowMove)
  window.removeEventListener('mouseup', onHandleWindowUp)
})

/** 框选矩形（用于预览） */
const boxRect = computed(() => {
  if (!boxStart.value || !boxEnd.value) return null
  const xa = Math.min(boxStart.value.x, boxEnd.value.x)
  const xb = Math.max(boxStart.value.x, boxEnd.value.x)
  const ya = Math.min(boxStart.value.y, boxEnd.value.y)
  const yb = Math.max(boxStart.value.y, boxEnd.value.y)
  const p = gridToScreen(xa, ya)
  return {
    left: p.px,
    top: p.py,
    width: (xb - xa + 1) * CELL,
    height: (yb - ya + 1) * CELL,
    cols: xb - xa + 1,
    rows: yb - ya + 1,
  }
})

/** 填充目标范围预览（拖把手时实时显示目标范围） */
const fillPreviewRect = computed(() => {
  if (!fillDragging.value || !selectionRect.value) return null
  const range = computeFillRange()
  if (!range) return null
  const p = gridToScreen(range.x1, range.y1)
  return {
    left: p.px,
    top: p.py,
    width: (range.x2 - range.x1 + 1) * CELL,
    height: (range.y2 - range.y1 + 1) * CELL,
  }
})

defineExpose({ seats, selected, viewX, viewY, canvasSize, cellsToRender, boxStart, boxEnd, createSelected, deleteSelected, numberSelectedSeats, clearSelectedNumbers, toggleSelectedDisabled, disabledCount, faultReasonInput, selectionRect, allSelectedAreSeats, selectionIsRect, handlePos, fillNumbers, fillDragging, fillStart, fillEnd, fillPreviewRect, onHandleMouseDown, editingCell, editInput, editDisabled, editDisabledReason, startEditCell, saveEditCell, cancelEditCell, centerView })
</script>

<template>
  <Dialog
    :open="open"
    @update:open="(v) => {
      // 关闭时通知父组件刷新（本地已改动的座位同步到列表）
      if (!v) emit('changed')
      emit('update:open', v)
    }"
  >
    <DialogContent
      class="flex max-h-[92vh] max-w-6xl flex-col gap-0 overflow-hidden p-0 sm:p-0"
      @pointer-down-outside.prevent
      @interact-outside.prevent
    >
      <!-- 顶部标题栏 + 实时座位统计 -->
      <DialogHeader class="border-b bg-card px-5 py-4 pr-12 text-left">
        <div class="flex flex-wrap items-center justify-between gap-3">
          <div class="flex min-w-0 items-center gap-3">
            <div class="flex size-9 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
              <LayoutGrid class="size-4.5" aria-hidden="true" />
            </div>
            <div class="min-w-0">
              <DialogTitle class="flex flex-wrap items-baseline gap-2 text-base font-semibold tracking-tight text-foreground">
                <span>座位布局编辑器</span>
                <span v-if="roomName" class="truncate text-sm font-normal text-muted-foreground">
                  {{ roomName }}
                </span>
              </DialogTitle>
              <DialogDescription class="mt-0.5 text-xs text-muted-foreground">
                在 2D 无限网格中框选建座、顺序编号或拖拽右下角把手连续填号
              </DialogDescription>
            </div>
          </div>

          <!-- 实时统计芯片 -->
          <div class="flex flex-wrap items-center gap-1.5 text-xs tabular-nums">
            <span
              v-if="saving"
              class="inline-flex items-center gap-1.5 rounded-full bg-primary/10 px-2.5 py-1 font-medium text-primary"
              role="status"
            >
              <Loader2 class="size-3 animate-spin" aria-hidden="true" />
              保存中
            </span>
            <span class="inline-flex items-center rounded-full border bg-background px-2.5 py-1 font-medium text-foreground">
              共 {{ seats.size }} 座位
            </span>
            <span
              v-if="seats.size > 0"
              class="inline-flex items-center gap-1 rounded-full bg-primary/10 px-2.5 py-1 font-medium text-primary"
            >
              已编号 {{ numberedCount }}
            </span>
            <span
              v-if="placeholderCount > 0"
              class="inline-flex items-center gap-1 rounded-full bg-muted px-2.5 py-1 font-medium text-muted-foreground"
            >
              占位 {{ placeholderCount }}
            </span>
            <span
              v-if="disabledCount > 0"
              class="inline-flex items-center gap-1 rounded-full border border-rose-500/40 bg-rose-500/10 px-2.5 py-1 font-medium text-rose-700 dark:text-rose-300"
            >
              <Ban class="size-3" aria-hidden="true" />
              故障禁用 {{ disabledCount }}
            </span>
            <span
              v-if="dupSeatNos.size > 0"
              class="inline-flex items-center gap-1 rounded-full border border-amber-500/40 bg-amber-500/15 px-2.5 py-1 font-medium text-amber-700 dark:text-amber-300"
              role="alert"
            >
              <AlertTriangle class="size-3.5" aria-hidden="true" />
              {{ dupSeatNos.size }} 个重号
            </span>
          </div>
        </div>
      </DialogHeader>

      <!-- 分组工具栏 -->
      <div
        class="flex flex-wrap items-center justify-between gap-2 border-b bg-muted/35 px-5 py-2.5"
        role="toolbar"
        aria-label="布局编辑工具栏"
      >
        <div class="flex flex-wrap items-center gap-2">
          <!-- 分组 1：座位创建 / 删除 -->
          <div class="flex items-center gap-1.5">
            <Button
              size="sm"
              class="h-8 gap-1.5 px-3 text-xs"
              :disabled="saving || selectedEmptyCount === 0"
              title="将选中区域中的空白格创建为座位"
              @click="createSelected"
            >
              <Plus class="size-3.5" aria-hidden="true" />
              <span>创建选中</span>
              <span
                v-if="selectedEmptyCount > 0"
                class="rounded bg-primary-foreground/20 px-1 py-0.5 font-mono text-[10px] leading-none tabular-nums"
              >{{ selectedEmptyCount }}</span>
            </Button>
            <Button
              size="sm"
              variant="ghost"
              class="h-8 gap-1.5 border border-border bg-background px-2.5 text-xs text-destructive hover:border-destructive/40 hover:bg-destructive/10 hover:text-destructive disabled:text-muted-foreground"
              :disabled="saving || selectedSeatsList.length === 0"
              title="删除选中区域内的已有座位"
              @click="deleteSelected"
            >
              <Trash2 class="size-3.5" aria-hidden="true" />
              <span>删除选中</span>
              <span
                v-if="selectedSeatsList.length > 0"
                class="font-mono text-[11px] tabular-nums opacity-80"
              >({{ selectedSeatsList.length }})</span>
            </Button>
          </div>

          <span class="hidden h-5 w-px bg-border sm:inline-block" aria-hidden="true" />

          <!-- 分组 2：批量编号 -->
          <div class="flex flex-wrap items-center gap-1.5">
            <div
              class="flex h-8 items-center overflow-hidden rounded-md border border-input bg-background focus-within:ring-2 focus-within:ring-ring"
            >
              <label
                for="seat-seq-start"
                class="flex h-full select-none items-center border-r bg-muted/50 px-2 text-[11px] font-medium text-muted-foreground"
              >
                起始号
              </label>
              <input
                id="seat-seq-start"
                v-model="seqStartInput"
                type="text"
                inputmode="numeric"
                class="h-full w-14 bg-transparent px-2 font-mono text-xs text-foreground outline-none tabular-nums placeholder:text-muted-foreground/70"
                :placeholder="`#${nextAvailableSeatNo}`"
                title="跨过道顺序编号的起始座号（留空默认接续最大座号）"
              />
            </div>

            <Button
              size="sm"
              variant="secondary"
              class="h-8 gap-1 px-2.5 text-xs"
              :disabled="saving || selectedUnnumberedCount === 0"
              title="对选区内的未编号座位按行顺序编号，自动跳过空白过道/柱子"
              @click="numberSelectedSeats('row')"
            >
              <ArrowRight class="size-3.5" aria-hidden="true" />
              按行编号
            </Button>
            <Button
              size="sm"
              variant="secondary"
              class="h-8 gap-1 px-2.5 text-xs"
              :disabled="saving || selectedUnnumberedCount === 0"
              title="对选区内的未编号座位按列顺序编号，自动跳过空白过道/柱子"
              @click="numberSelectedSeats('col')"
            >
              <ArrowDown class="size-3.5" aria-hidden="true" />
              按列编号
            </Button>
            <Button
              size="sm"
              variant="ghost"
              class="h-8 gap-1 border border-border bg-background px-2.5 text-xs text-foreground hover:bg-amber-500/10 hover:text-amber-700 hover:border-amber-500/40 dark:hover:text-amber-300"
              :disabled="saving || selectedNumberedCount === 0"
              title="清除所选座位的编号，保留为占位座（排座时自动跳过）"
              @click="clearSelectedNumbers"
            >
              <Eraser class="size-3.5" aria-hidden="true" />
              清编号/占位
            </Button>
          </div>

          <span class="hidden h-5 w-px bg-border sm:inline-block" aria-hidden="true" />

          <!-- 分组 2.5：故障禁用 / 恢复可用 -->
          <div class="flex flex-wrap items-center gap-1.5">
            <input
              v-model="faultReasonInput"
              type="text"
              maxlength="200"
              aria-label="故障原因（可选）"
              class="h-8 w-28 rounded-md border border-input bg-background px-2 text-xs text-foreground outline-none focus:ring-2 focus:ring-ring placeholder:text-muted-foreground/70"
              placeholder="故障原因(可选)"
              title="标记故障禁用时附带的原因说明（如：黑屏未亮、屏幕竖线坏条）"
            />
            <Button
              size="sm"
              variant="ghost"
              class="h-8 gap-1 border border-rose-500/40 bg-rose-500/10 px-2.5 text-xs text-rose-700 hover:bg-rose-500/20 hover:text-rose-800 disabled:border-border disabled:bg-background disabled:text-muted-foreground dark:text-rose-300"
              :disabled="saving || selectedEnabledCount === 0"
              title="将选中座位标记为故障禁用（保留编号与物理坐标，排座与调座自动跳过）"
              @click="toggleSelectedDisabled(true)"
            >
              <Ban class="size-3.5" aria-hidden="true" />
              <span>故障禁用</span>
              <span v-if="selectedEnabledCount > 0" class="font-mono text-[11px] tabular-nums opacity-80">({{ selectedEnabledCount }})</span>
            </Button>
            <Button
              size="sm"
              variant="ghost"
              class="h-8 gap-1 border border-emerald-500/40 bg-emerald-500/10 px-2.5 text-xs text-emerald-700 hover:bg-emerald-500/20 hover:text-emerald-800 disabled:border-border disabled:bg-background disabled:text-muted-foreground dark:text-emerald-300"
              :disabled="saving || selectedDisabledCount === 0"
              title="恢复选中的故障座位为正常可用"
              @click="toggleSelectedDisabled(false)"
            >
              <CheckCircle2 class="size-3.5" aria-hidden="true" />
              <span>恢复可用</span>
              <span v-if="selectedDisabledCount > 0" class="font-mono text-[11px] tabular-nums opacity-80">({{ selectedDisabledCount }})</span>
            </Button>
          </div>
        </div>

        <!-- 分组 3：选区信息与视图重置 -->
        <div class="flex items-center gap-1.5">
          <div
            v-if="selected.size > 0"
            class="inline-flex h-8 items-center gap-1.5 rounded-md border border-primary/30 bg-primary/10 pl-2.5 pr-1 text-xs font-medium text-primary tabular-nums"
          >
            <span>已选 {{ selectionDimLabel }}</span>
            <button
              type="button"
              class="rounded p-0.5 transition-colors hover:bg-primary/20 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              aria-label="取消选区"
              title="取消选区"
              @click="clearSelection"
            >
              <X class="size-3.5" aria-hidden="true" />
            </button>
          </div>
          <Button
            size="sm"
            variant="ghost"
            class="h-8 gap-1.5 px-2.5 text-xs text-muted-foreground hover:text-foreground"
            title="将所有座位居中显示（空画布时回到原点）"
            @click="centerView"
          >
            <Crosshair class="size-3.5" aria-hidden="true" />
            居中视图
          </Button>
        </div>
      </div>

      <!-- 2D 网格画布舞台 -->
      <div
        ref="canvasEl"
        class="relative h-[520px] min-h-[420px] flex-1 overflow-hidden bg-background select-none"
        :class="panning ? 'cursor-grabbing' : 'cursor-crosshair'"
        @mousedown="onMouseDown"
        @mousemove="onMouseMove"
        @mouseup="onMouseUp"
        @mouseleave="onMouseLeave"
        @contextmenu.prevent
      >
        <!-- 网格与座位渲染 -->
        <div
          v-for="cell in cellsToRender"
          :key="cell.key"
          class="absolute box-border select-none"
          :class="[
            cell.seat ? 'cursor-pointer' : '',
            !cell.seat && selected.has(cell.key)
              ? 'border border-primary/50 bg-primary/10'
              : 'border-[0.5px] border-border/55 dark:border-border/45',
          ]"
          :style="{
            left: gridToScreen(cell.x, cell.y).px + 'px',
            top: gridToScreen(cell.x, cell.y).py + 'px',
            width: CELL + 'px',
            height: CELL + 'px',
          }"
          @dblclick.stop="cell.seat && startEditCell(cell.x, cell.y)"
        >
          <!-- 已编号座位（故障禁用 / 重号 / 正常） -->
          <div
            v-if="cell.seat && cell.seat.seat_no != null"
            class="absolute inset-[2px] flex items-center justify-center rounded-md font-mono text-[11px] font-semibold tracking-tight tabular-nums transition-shadow"
            :class="[
              cell.seat.disabled
                ? 'border border-rose-500/80 bg-rose-500/15 text-rose-700 line-through dark:bg-rose-500/25 dark:text-rose-200'
                : dupSeatNos.has(cell.seat.seat_no)
                  ? 'bg-amber-500 text-white shadow-xs dark:bg-amber-400 dark:text-amber-950'
                  : 'bg-primary text-primary-foreground shadow-xs hover:brightness-105',
              selected.has(cell.key)
                ? 'ring-2 ring-foreground/85 ring-offset-1 ring-offset-background dark:ring-white'
                : '',
            ]"
            :title="
              cell.seat.disabled
                ? `座位 #${cell.seat.seat_no}（故障禁用${cell.seat.disabled_reason ? '：' + cell.seat.disabled_reason : ''}）· 坐标 (${cell.x}, ${cell.y}) · 双击修改`
                : dupSeatNos.has(cell.seat.seat_no)
                  ? `座位 #${cell.seat.seat_no}（编号重复）· 坐标 (${cell.x}, ${cell.y}) · 双击修改`
                  : `座位 #${cell.seat.seat_no} · 坐标 (${cell.x}, ${cell.y}) · 双击修改`
            "
          >
            {{ cell.seat.seat_no }}
          </div>

          <!-- 未编号占位座 -->
          <div
            v-else-if="cell.seat"
            class="absolute inset-[2px] flex items-center justify-center rounded-md border font-mono text-[9px] tabular-nums transition-colors"
            :class="[
              cell.seat.disabled
                ? 'border-rose-500/70 bg-rose-500/15 text-rose-700 line-through dark:text-rose-300'
                : selected.has(cell.key)
                  ? 'border-solid border-primary bg-primary/15 text-primary ring-1 ring-primary/40'
                  : 'border-dashed border-muted-foreground/45 bg-muted/75 text-muted-foreground hover:border-primary/60 dark:bg-muted/50',
              cell.seat.disabled && selected.has(cell.key)
                ? 'ring-2 ring-foreground/85 ring-offset-1 ring-offset-background dark:ring-white'
                : '',
            ]"
            :title="
              cell.seat.disabled
                ? `占位座（故障禁用${cell.seat.disabled_reason ? '：' + cell.seat.disabled_reason : ''}）· 坐标 (${cell.x}, ${cell.y}) · 双击修改`
                : `占位座（未编号）· 坐标 (${cell.x}, ${cell.y}) · 双击输入编号`
            "
          >
            {{ cell.x }},{{ cell.y }}
          </div>
        </div>

        <!-- 空画布引导提示（非阻塞，一旦有座位或选中即自动隐藏） -->
        <div
          v-if="seats.size === 0 && selected.size === 0 && !boxRect"
          class="pointer-events-none absolute inset-0 flex items-center justify-center p-6"
        >
          <div class="rounded-xl border bg-card/95 px-5 py-3.5 text-center shadow-sm backdrop-blur-xs">
            <p class="text-sm font-medium text-foreground">在网格中按住鼠标左键拖拽框选区域</p>
            <p class="mt-1 text-xs text-muted-foreground">
              松开后点击上方「创建选中」即可批量生成座位，再用「按行/按列编号」快速分配座号
            </p>
          </div>
        </div>

        <!-- 框选预览 + 实时维度浮标 -->
        <div
          v-if="boxRect"
          class="pointer-events-none absolute z-20 rounded-md border-2 border-primary/80 bg-primary/12"
          :style="{
            left: boxRect.left + 'px',
            top: boxRect.top + 'px',
            width: boxRect.width + 'px',
            height: boxRect.height + 'px',
          }"
        >
          <span
            class="absolute -top-6 left-0 whitespace-nowrap rounded bg-primary px-1.5 py-0.5 font-mono text-[10px] font-medium text-primary-foreground shadow-sm tabular-nums"
          >
            {{ boxRect.cols }} × {{ boxRect.rows }} ({{ boxRect.cols * boxRect.rows }})
          </span>
        </div>

        <!-- 填充范围预览（拖把手时实时显示目标范围） -->
        <div
          v-if="fillPreviewRect"
          class="pointer-events-none absolute z-40 rounded-md border-2 border-dashed border-primary bg-primary/10"
          :style="{
            left: fillPreviewRect.left + 'px',
            top: fillPreviewRect.top + 'px',
            width: fillPreviewRect.width + 'px',
            height: fillPreviewRect.height + 'px',
          }"
        />

        <!-- Excel 编号把手（选中矩形全为座位且含编号时显示） -->
        <div
          v-if="handlePos"
          class="absolute z-50 size-2.5 cursor-crosshair rounded-[3px] border-2 border-background bg-primary shadow-sm transition-transform hover:scale-125"
          :style="{
            left: handlePos.px + 'px',
            top: handlePos.py + 'px',
          }"
          title="拖拽以按序列连续填充座位编号"
          @mousedown="onHandleMouseDown"
        />

        <!-- 右下角坐标指示浮标 -->
        <div
          v-if="hoverCell || panning"
          class="pointer-events-none absolute right-3 bottom-3 z-20 rounded-md border bg-popover/90 px-2.5 py-1 font-mono text-[11px] text-muted-foreground shadow-xs backdrop-blur-xs tabular-nums"
        >
          <template v-if="panning">平移画布中…</template>
          <template v-else-if="hoverCell">
            ({{ hoverCell.x }}, {{ hoverCell.y }})
            <span v-if="hoverSeat && hoverSeat.seat_no != null" class="ml-1.5 font-semibold" :class="hoverSeat.disabled ? 'text-rose-600 dark:text-rose-400' : 'text-primary'">
              #{{ hoverSeat.seat_no }}<template v-if="hoverSeat.disabled"> · 故障禁用<template v-if="hoverSeat.disabled_reason">（{{ hoverSeat.disabled_reason }}）</template></template>
            </span>
            <span v-else-if="hoverSeat" class="ml-1.5 text-muted-foreground">
              {{ hoverSeat.disabled ? '故障禁用占位' : '占位座' }}
            </span>
          </template>
        </div>

        <!-- 单点编号与故障状态编辑弹框 -->
        <div
          v-if="editingCell"
          class="absolute z-30 w-70 rounded-xl border bg-popover p-3 text-popover-foreground shadow-lg"
          :style="editPopoverStyle"
          @mousedown.stop
          @click.stop
        >
          <div class="mb-2 flex items-center justify-between gap-2">
            <span class="text-xs font-medium text-foreground">编辑座位</span>
            <span class="rounded bg-muted px-1.5 py-0.5 font-mono text-[11px] text-muted-foreground tabular-nums">
              ({{ editingCell.x }}, {{ editingCell.y }})
            </span>
          </div>
          <div class="flex items-center gap-1.5">
            <input
              ref="editInputEl"
              v-model="editInput"
              type="text"
              inputmode="numeric"
              aria-label="座位编号"
              class="h-8 w-full min-w-0 flex-1 rounded-md border border-input bg-background px-2.5 font-mono text-sm text-foreground tabular-nums focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              placeholder="输入正整数"
              @keydown.enter="saveEditCell"
              @keydown.esc.stop="cancelEditCell"
            />
            <Button size="sm" class="h-8 shrink-0 px-2.5 text-xs" @click="saveEditCell">
              保存
            </Button>
            <Button size="sm" variant="secondary" class="h-8 shrink-0 px-2.5 text-xs" @click="cancelEditCell">
              取消
            </Button>
          </div>
          <div class="mt-2.5 space-y-1.5 border-t pt-2">
            <label class="inline-flex cursor-pointer items-center gap-2 text-xs font-medium text-foreground">
              <input v-model="editDisabled" type="checkbox" class="accent-rose-600" />
              <span :class="editDisabled ? 'text-rose-600 dark:text-rose-400' : ''">标记为故障禁用（排座自动跳过）</span>
            </label>
            <input
              v-if="editDisabled"
              v-model="editDisabledReason"
              type="text"
              maxlength="200"
              aria-label="故障原因"
              class="h-7 w-full rounded-md border border-rose-500/40 bg-background px-2 text-xs text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-rose-500/40"
              placeholder="故障原因（如：黑屏未亮、屏幕竖线坏条）"
              @keydown.enter="saveEditCell"
              @keydown.esc.stop="cancelEditCell"
            />
          </div>
          <p class="mt-1.5 text-[11px] text-muted-foreground">
            留空清除编号 · Enter 保存 · Esc 取消
          </p>
        </div>
      </div>

      <!-- 底部图例与快捷提示栏 -->
      <div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-2 border-t bg-card px-5 py-2.5 text-xs text-muted-foreground">
        <!-- 图例 -->
        <div class="flex flex-wrap items-center gap-3.5">
          <span class="inline-flex items-center gap-1.5">
            <span class="size-3 rounded-[3px] bg-primary" aria-hidden="true" />
            已编号
          </span>
          <span class="inline-flex items-center gap-1.5">
            <span class="size-3 rounded-[3px] border border-dashed border-muted-foreground/60 bg-muted" aria-hidden="true" />
            占位座（排座跳过）
          </span>
          <span class="inline-flex items-center gap-1.5">
            <span class="size-3 rounded-[3px] border border-rose-500/80 bg-rose-500/20" aria-hidden="true" />
            故障禁用（排座跳过）
          </span>
          <span class="inline-flex items-center gap-1.5">
            <span class="size-3 rounded-[3px] bg-amber-500" aria-hidden="true" />
            编号重复
          </span>
          <span class="inline-flex items-center gap-1.5">
            <span class="size-3 rounded-[3px] border border-primary bg-primary/15" aria-hidden="true" />
            当前选区
          </span>
        </div>

        <!-- 快捷操作提示 -->
        <div class="flex flex-wrap items-center gap-2 text-[11px]">
          <span>左键拖拽框选</span>
          <span aria-hidden="true" class="text-border">·</span>
          <span>双击座位改号</span>
          <span aria-hidden="true" class="text-border">·</span>
          <span>拖右下角把手续号</span>
          <span aria-hidden="true" class="text-border">·</span>
          <span>中/右键平移画布</span>
        </div>
      </div>
    </DialogContent>
  </Dialog>
</template>
