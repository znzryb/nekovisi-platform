<script setup lang="ts">
import { ref } from 'vue'
import { CheckCircle2, Download, FileSpreadsheet, Loader2, MapPin, Trash2, Upload, X } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import {
  clearTrackerSeatMap,
  importTrackerSeatMapText,
  uploadTrackerSeatMapFile,
  type SeatMapImportResult,
} from '@/api/liveTracker'
import { Button } from '@/components/ui/button'

const props = defineProps<{
  open: boolean
  sessionId: number
  mappedCount: number
  totalTeams: number
  linkedRoomCount: number
}>()

const emit = defineEmits<{
  'update:open': [val: boolean]
  updated: []
}>()

const tab = ref<'file' | 'paste'>('file')
const pasteText = ref('')
const uploading = ref(false)
const lastResult = ref<SeatMapImportResult | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)

async function handleFileChange(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) return
  uploading.value = true
  try {
    const res = await uploadTrackerSeatMapFile(props.sessionId, file)
    lastResult.value = res
    toast.success(`座位表导入成功：匹配 ${res.matched_count} / ${res.total_teams} 队，关联 ${res.linked_rooms.length} 个 2D 机房`)
    emit('updated')
  } catch (err) {
    toast.error(`导入失败：${(err as Error).message}`)
  } finally {
    uploading.value = false
    input.value = ''
  }
}

async function handlePasteImport() {
  if (!pasteText.value.trim()) {
    toast.error('请先粘贴座位表内容（至少包含 账号/队名、机房、座号）')
    return
  }
  uploading.value = true
  try {
    const res = await importTrackerSeatMapText(props.sessionId, pasteText.value)
    lastResult.value = res
    toast.success(`座位表导入成功：匹配 ${res.matched_count} / ${res.total_teams} 队，关联 ${res.linked_rooms.length} 个 2D 机房`)
    emit('updated')
  } catch (err) {
    toast.error(`导入失败：${(err as Error).message}`)
  } finally {
    uploading.value = false
  }
}

async function handleClear() {
  if (!window.confirm('确认清空当前会话导入的自定义座位表？')) return
  uploading.value = true
  try {
    await clearTrackerSeatMap(props.sessionId)
    lastResult.value = null
    toast.success('已清空自定义座位表')
    emit('updated')
  } catch (err) {
    toast.error(`清空失败：${(err as Error).message}`)
  } finally {
    uploading.value = false
  }
}

function downloadTemplate() {
  const csv = '\uFEFF账号,队名,机房,座号\n2026JinMa001,东华大学-示例选手,141,1\n2026JinMa002,复旦大学-示例选手,242,12\n'
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = '座位表导入模板.csv'
  a.click()
  URL.revokeObjectURL(url)
}
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="fixed inset-0 z-50 flex items-center justify-center bg-foreground/40 p-4 backdrop-blur-[1px]"
      @click.self="emit('update:open', false)"
    >
      <div class="flex max-h-[90vh] w-full max-w-2xl flex-col overflow-hidden rounded-xl border bg-card shadow-2xl">
        <div class="flex items-center justify-between border-b px-5 py-3.5">
          <div>
            <h2 class="flex items-center gap-1.5 text-base font-semibold">
              <MapPin class="size-4 text-primary" />
              绑定 / 导入比赛座位表
            </h2>
            <p class="text-xs text-muted-foreground">
              支持 CSV / Excel 上传或直接从表格粘贴；命中「机房管理」中的机房名/编号后自动点亮 2D 座位平面图
            </p>
          </div>
          <Button variant="ghost" size="icon" class="size-8" @click="emit('update:open', false)">
            <X class="size-4" />
          </Button>
        </div>

        <div class="space-y-4 overflow-auto p-5">
          <!-- 当前状态条 -->
          <div class="flex flex-wrap items-center justify-between gap-2 rounded-lg border bg-muted/30 px-3.5 py-2.5 text-xs">
            <div class="flex items-center gap-2">
              <CheckCircle2 v-if="mappedCount > 0" class="size-4 text-emerald-600" />
              <MapPin v-else class="size-4 text-muted-foreground" />
              <span>
                当前已定位 <strong>{{ mappedCount }} / {{ totalTeams }}</strong> 支队伍
                <template v-if="linkedRoomCount > 0">
                  · 已联动 <strong>{{ linkedRoomCount }}</strong> 个 2D 机房平面图
                </template>
              </span>
            </div>
            <div class="flex items-center gap-1.5">
              <Button variant="outline" size="sm" class="h-7 text-xs" @click="downloadTemplate">
                <Download class="mr-1 size-3" />
                下载 CSV 模板
              </Button>
              <Button
                v-if="mappedCount > 0"
                variant="ghost"
                size="sm"
                class="h-7 text-xs text-destructive"
                :disabled="uploading"
                @click="handleClear"
              >
                <Trash2 class="mr-1 size-3" />
                清空座位表
              </Button>
            </div>
          </div>

          <!-- 导入方式切换 -->
          <div class="flex gap-2">
            <Button
              size="sm"
              class="flex-1 text-xs"
              :variant="tab === 'file' ? 'default' : 'outline'"
              @click="tab = 'file'"
            >
              <FileSpreadsheet class="mr-1.5 size-3.5" />
              上传 Excel / CSV 文件
            </Button>
            <Button
              size="sm"
              class="flex-1 text-xs"
              :variant="tab === 'paste' ? 'default' : 'outline'"
              @click="tab = 'paste'"
            >
              直接从表格粘贴文本
            </Button>
          </div>

          <div v-if="tab === 'file'" class="space-y-2">
            <input
              ref="fileInput"
              type="file"
              accept=".csv,.xlsx,.xls"
              class="hidden"
              @change="handleFileChange"
            />
            <button
              type="button"
              class="flex w-full flex-col items-center justify-center gap-2 rounded-xl border-2 border-dashed bg-muted/15 py-10 text-center transition-colors hover:border-primary/50 hover:bg-muted/30"
              :disabled="uploading"
              @click="fileInput?.click()"
            >
              <Loader2 v-if="uploading" class="size-8 animate-spin text-primary" />
              <Upload v-else class="size-8 text-muted-foreground" />
              <div class="text-sm font-medium">点击选择 `.xlsx` / `.xls` / `.csv` 座位表</div>
              <p class="max-w-md text-xs text-muted-foreground">
                自动识别表头：账号 / 队名 / 姓名 · 机房 / 考场 · 座号 / 座位号（支持 UTF-8 与 GB18030 中文 CSV）
              </p>
            </button>
          </div>

          <div v-else class="space-y-2">
            <textarea
              v-model="pasteText"
              rows="8"
              placeholder="直接从 Excel/WPS 复制粘贴，或按逗号/Tab 分隔输入：&#10;账号,队名,机房,座号&#10;2026JinMa001,东华大学-张三,141,1&#10;2026JinMa002,复旦大学-李四,242,12"
              class="w-full rounded-lg border border-input bg-background p-3 font-mono text-xs focus-visible:outline-none focus-visible:ring-1 focus-visible:ring-ring"
            />
            <div class="flex justify-end">
              <Button size="sm" :disabled="uploading" @click="handlePasteImport">
                <Loader2 v-if="uploading" class="mr-1.5 size-3.5 animate-spin" />
                解析并绑定座位表
              </Button>
            </div>
          </div>

          <!-- 导入结果反馈 -->
          <div v-if="lastResult" class="space-y-2 rounded-lg border border-emerald-500/40 bg-emerald-500/5 p-3.5 text-xs">
            <div class="font-semibold text-emerald-700 dark:text-emerald-300">
              ✅ 导入完成：读取 {{ lastResult.imported_rows }} 行，成功匹配 {{ lastResult.matched_count }} / {{ lastResult.total_teams }} 支队伍
            </div>
            <div v-if="lastResult.linked_rooms.length > 0" class="text-muted-foreground">
              已自动联动 2D 机房：<strong>{{ lastResult.linked_rooms.join('、') }}</strong>
            </div>
            <div v-if="lastResult.unmatched_sample.length > 0" class="text-amber-700 dark:text-amber-300">
              未匹配示例（最多 10 条）：{{ lastResult.unmatched_sample.join('；') }}
            </div>
          </div>
        </div>

        <div class="flex items-center justify-end border-t bg-muted/20 px-5 py-3">
          <Button variant="outline" size="sm" @click="emit('update:open', false)">完成</Button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
