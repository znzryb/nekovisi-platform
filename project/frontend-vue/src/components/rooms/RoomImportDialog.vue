<script setup lang="ts">
// 机房配置导入弹窗：支持导入单个或多个机房 JSON（含勾选子集、冲突预览与策略选择）
import { computed, ref, watch } from 'vue'
import { AlertTriangle, FileJson, Loader2, Upload } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { importRoomsConfig } from '@/api/rooms'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog'
import { Label } from '@/components/ui/label'
import type { ExportedRoomConfig, RoomImportConflictStrategy } from '@/types/rooms'

const props = defineProps<{
  open: boolean
  existingNames: string[]
}>()

const emit = defineEmits<{
  'update:open': [value: boolean]
  imported: []
}>()

const parsedRooms = ref<ExportedRoomConfig[]>([])
const selectedIndexes = ref<Set<number>>(new Set())
const fileName = ref('')
const strategy = ref<RoomImportConflictStrategy>('rename')
const importing = ref(false)
const isDragging = ref(false)
const importErrors = ref<string[]>([])

const existingNameSet = computed(() => new Set(props.existingNames.map((n) => n.trim())))
const selectedCount = computed(() => selectedIndexes.value.size)
const conflictCount = computed(() =>
  parsedRooms.value.filter((r, i) => selectedIndexes.value.has(i) && existingNameSet.value.has(r.name.trim())).length,
)

function reset() {
  parsedRooms.value = []
  selectedIndexes.value = new Set()
  fileName.value = ''
  strategy.value = 'rename'
  isDragging.value = false
  importErrors.value = []
}

watch(
  () => props.open,
  (open, wasOpen) => {
    if (!open && wasOpen) reset()
  },
)

function normalizeRoomsPayload(raw: unknown): ExportedRoomConfig[] {
  let list: unknown[] = []
  if (Array.isArray(raw)) {
    list = raw
  } else if (raw && typeof raw === 'object') {
    const obj = raw as Record<string, unknown>
    if (Array.isArray(obj.rooms)) {
      list = obj.rooms
    } else if (typeof obj.name === 'string' && Array.isArray(obj.seats)) {
      list = [obj]
    }
  }
  const out: ExportedRoomConfig[] = []
  for (const item of list) {
    if (!item || typeof item !== 'object') continue
    const rec = item as Record<string, unknown>
    const name = typeof rec.name === 'string' ? rec.name.trim() : ''
    const rawSeats = Array.isArray(rec.seats) ? rec.seats : []
    const seats = rawSeats
      .filter((s): s is Record<string, unknown> => !!s && typeof s === 'object')
      .map((s) => ({
        x: Number(s.x),
        y: Number(s.y),
        seat_no: s.seat_no === null || s.seat_no === undefined || s.seat_no === '' ? null : Number(s.seat_no),
        ...(typeof s.label === 'string' && s.label.trim() ? { label: s.label.trim() } : {}),
        ...(s.disabled === true ? { disabled: true } : {}),
        ...(s.disabled === true && typeof s.disabled_reason === 'string' && s.disabled_reason.trim()
          ? { disabled_reason: s.disabled_reason.trim() }
          : {}),
      }))
    if (name) {
      out.push({ name, seats })
    }
  }
  return out
}

async function handleFile(file: File) {
  importErrors.value = []
  try {
    const text = await file.text()
    const json = JSON.parse(text)
    const rooms = normalizeRoomsPayload(json)
    if (rooms.length === 0) {
      toast.error('文件中未识别到有效的机房配置（需包含 name 与 seats）')
      return
    }
    parsedRooms.value = rooms
    selectedIndexes.value = new Set(rooms.map((_, i) => i))
    fileName.value = file.name
  } catch {
    toast.error('JSON 解析失败，请检查文件格式')
  }
}

function onFileChange(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (file) void handleFile(file)
}

function onDrop(e: DragEvent) {
  e.preventDefault()
  isDragging.value = false
  const file = e.dataTransfer?.files?.[0]
  if (file) void handleFile(file)
}

function toggleIndex(idx: number, checked: boolean) {
  const next = new Set(selectedIndexes.value)
  if (checked) next.add(idx)
  else next.delete(idx)
  selectedIndexes.value = next
}

function toggleAll(checked: boolean) {
  selectedIndexes.value = checked ? new Set(parsedRooms.value.map((_, i) => i)) : new Set()
}

function numberedOf(r: ExportedRoomConfig): number {
  return r.seats.filter((s) => s.seat_no != null && Number.isFinite(s.seat_no)).length
}

function disabledOf(r: ExportedRoomConfig): number {
  return r.seats.filter((s) => s.disabled === true).length
}

async function submitImport() {
  const chosen = parsedRooms.value.filter((_, i) => selectedIndexes.value.has(i))
  if (chosen.length === 0) {
    toast.error('请至少勾选一个要导入的机房')
    return
  }
  importing.value = true
  importErrors.value = []
  try {
    const res = await importRoomsConfig({
      rooms: chosen,
      conflict_strategy: strategy.value,
    })
    const summary: string[] = []
    if (res.created_count > 0) summary.push(`新建 ${res.created_count} 个`)
    if (res.overwritten_count > 0) summary.push(`覆盖 ${res.overwritten_count} 个`)
    if (res.skipped_count > 0) summary.push(`跳过 ${res.skipped_count} 个`)
    if (summary.length > 0) {
      toast.success(`机房导入完成：${summary.join('，')}`)
      emit('imported')
    }
    if (res.errors.length > 0) {
      importErrors.value = res.errors
      toast.warning(`有 ${res.errors.length} 项未导入，请查看详情`)
    } else {
      emit('update:open', false)
    }
  } catch (err) {
    toast.error(`导入失败：${(err as Error).message}`)
  } finally {
    importing.value = false
  }
}
</script>

<template>
  <Dialog :open="open" @update:open="emit('update:open', $event)">
    <DialogContent class="max-h-[88vh] max-w-xl overflow-y-auto">
      <DialogHeader>
        <DialogTitle>导入机房配置</DialogTitle>
        <DialogDescription>
          支持导入单个或多个机房的 JSON 配置文件（保留完整 2D 坐标、过道、座位编号与故障占位格）。
        </DialogDescription>
      </DialogHeader>

      <div class="space-y-4 py-2">
        <!-- 文件上传区 -->
        <label
          v-if="parsedRooms.length === 0"
          class="flex cursor-pointer flex-col items-center gap-2 rounded-lg border-2 border-dashed p-8 text-center transition-colors"
          :class="isDragging ? 'border-primary bg-primary/5' : 'border-border hover:border-primary/50'"
          @dragenter.prevent="isDragging = true"
          @dragover.prevent="isDragging = true"
          @dragleave.prevent="isDragging = false"
          @drop="onDrop"
        >
          <input type="file" accept=".json,application/json" class="hidden" @change="onFileChange" />
          <Upload class="size-8 text-muted-foreground" />
          <span class="text-sm font-medium">拖拽机房 JSON 配置文件到此处，或点击选择</span>
          <span class="text-xs text-muted-foreground">兼容单机房与多机房导出包（.json）</span>
        </label>

        <!-- 解析预览 -->
        <template v-else>
          <div class="flex items-center justify-between gap-2 rounded-md bg-muted/50 px-3 py-2 text-xs">
            <div class="flex min-w-0 items-center gap-2">
              <FileJson class="size-4 shrink-0 text-primary" />
              <span class="truncate font-medium">{{ fileName }}</span>
              <span class="shrink-0 text-muted-foreground">（共 {{ parsedRooms.length }} 个机房）</span>
            </div>
            <Button variant="ghost" size="sm" class="h-7 text-xs" @click="reset">重新选择</Button>
          </div>

          <!-- 待导入机房勾选列表 -->
          <div class="space-y-2">
            <div class="flex items-center justify-between text-xs">
              <label class="inline-flex cursor-pointer items-center gap-2 font-medium">
                <Checkbox
                  :model-value="selectedCount === parsedRooms.length"
                  @update:model-value="(v: boolean | 'indeterminate') => toggleAll(v === true)"
                />
                <span>选择要导入的机房（已选 {{ selectedCount }} / {{ parsedRooms.length }}）</span>
              </label>
              <span v-if="conflictCount > 0" class="text-amber-600 dark:text-amber-400">
                {{ conflictCount }} 个与现有机房重名
              </span>
            </div>

            <div class="max-h-52 divide-y overflow-y-auto rounded-md border">
              <label
                v-for="(room, idx) in parsedRooms"
                :key="`${room.name}-${idx}`"
                class="flex cursor-pointer items-center justify-between gap-3 px-3 py-2 text-sm hover:bg-muted/40"
              >
                <div class="flex min-w-0 items-center gap-2.5">
                  <Checkbox
                    :model-value="selectedIndexes.has(idx)"
                    @update:model-value="(v: boolean | 'indeterminate') => toggleIndex(idx, v === true)"
                  />
                  <span class="truncate font-medium">{{ room.name }}</span>
                  <Badge v-if="existingNameSet.has(room.name.trim())" variant="warning" class="shrink-0 text-[10px]">
                    同名冲突
                  </Badge>
                </div>
                <span class="shrink-0 font-mono text-xs text-muted-foreground">
                  {{ numberedOf(room) }} 编号 / {{ room.seats.length }} 座<template v-if="disabledOf(room) > 0"> · <span class="text-rose-600 dark:text-rose-400">{{ disabledOf(room) }} 故障</span></template>
                </span>
              </label>
            </div>
          </div>

          <!-- 同名冲突策略 -->
          <div class="space-y-2 rounded-md border bg-muted/25 p-3">
            <Label class="text-xs font-semibold">同名机房处理方式</Label>
            <div class="flex flex-wrap gap-3 text-xs">
              <label class="inline-flex cursor-pointer items-center gap-1.5">
                <input v-model="strategy" type="radio" value="rename" class="accent-primary" />
                <span>自动重命名新建（推荐，不覆盖原机房）</span>
              </label>
              <label class="inline-flex cursor-pointer items-center gap-1.5">
                <input v-model="strategy" type="radio" value="skip" class="accent-primary" />
                <span>跳过同名机房</span>
              </label>
              <label class="inline-flex cursor-pointer items-center gap-1.5">
                <input v-model="strategy" type="radio" value="overwrite" class="accent-primary" />
                <span>覆盖同名机房布局（活跃比赛占用时自动拦截）</span>
              </label>
            </div>
          </div>
        </template>

        <!-- 导入错误明细 -->
        <div
          v-if="importErrors.length > 0"
          class="rounded-md border border-destructive/40 bg-destructive/10 p-3 text-xs text-destructive"
        >
          <div class="mb-1 flex items-center gap-1.5 font-medium">
            <AlertTriangle class="size-3.5" />
            以下机房导入失败或被拦截：
          </div>
          <ul class="list-disc space-y-0.5 pl-4">
            <li v-for="(err, i) in importErrors" :key="i">{{ err }}</li>
          </ul>
        </div>
      </div>

      <DialogFooter>
        <Button variant="outline" @click="emit('update:open', false)">取消</Button>
        <Button :disabled="selectedCount === 0 || importing" @click="submitImport">
          <Loader2 v-if="importing" class="size-4 animate-spin" />
          {{ importing ? '导入中...' : `确认导入（${selectedCount} 个机房）` }}
        </Button>
      </DialogFooter>
    </DialogContent>
  </Dialog>
</template>
