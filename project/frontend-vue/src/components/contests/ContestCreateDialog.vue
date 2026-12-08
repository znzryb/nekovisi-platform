<script setup lang="ts">
// 创建比赛对话框（05 §7）：名称/前缀/报名表/关联 OJ/时间配置/机房多选
import { computed, ref, watch } from 'vue'
import { toast } from 'vue-sonner'

import { createContest } from '@/api/contests'
import { listForms } from '@/api/registration'
import { listRooms } from '@/api/rooms'
import { listOjConfigs } from '@/api/oj'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import { assignableIssueLabel } from '@/constants/roomAssignability'
import {
  Dialog,
  DialogContent,
  DialogFooter,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'

const open = defineModel<boolean>('open', { required: true })

const emit = defineEmits<{
  created: []
}>()

const name = ref('')
const prefix = ref('')
const formId = ref('')
const ojConfigId = ref('')
const selectedRoomIds = ref<number[]>([])

const startTime = ref('')
const durationH = ref('5')
const durationM = ref('0')
const freezeH = ref('1')
const freezeM = ref('0')
const penaltyTime = ref('20')
const warmupStartTime = ref('')
const warmupH = ref('2')
const warmupM = ref('0')

const forms = ref<Awaited<ReturnType<typeof listForms>>>([])
const rooms = ref<Awaited<ReturnType<typeof listRooms>>>([])
const ojConfigs = ref<Awaited<ReturnType<typeof listOjConfigs>>>([])
const loading = ref(false)
const submitting = ref(false)

const canSubmit = computed(() => name.value.trim() !== '' && prefix.value.trim() !== '' && formId.value !== '')

const toDuration = (h: string, m: string) => `${parseInt(h) || 0}:${String(parseInt(m) || 0).padStart(2, '0')}:00`

function toggleRoom(roomId: number) {
  selectedRoomIds.value = selectedRoomIds.value.includes(roomId)
    ? selectedRoomIds.value.filter((id) => id !== roomId)
    : [...selectedRoomIds.value, roomId]
}

function resetForm() {
  name.value = ''
  prefix.value = ''
  formId.value = ''
  ojConfigId.value = ''
  selectedRoomIds.value = []
  startTime.value = ''
  durationH.value = '5'
  durationM.value = '0'
  freezeH.value = '1'
  freezeM.value = '0'
  penaltyTime.value = '20'
  warmupStartTime.value = ''
  warmupH.value = '2'
  warmupM.value = '0'
}

async function loadOptions() {
  loading.value = true
  try {
    const [f, r, o] = await Promise.all([listForms(), listRooms(), listOjConfigs()])
    forms.value = f
    rooms.value = r
    ojConfigs.value = o
  } catch (err) {
    toast.error(`加载选项失败：${(err as Error).message}`)
  } finally {
    loading.value = false
  }
}

watch(open, (v) => {
  if (v) void loadOptions()
})

async function handleSubmit() {
  if (!name.value.trim() || !prefix.value.trim() || !formId.value) {
    toast.error('请填写必填字段（名称、前缀、报名表）')
    return
  }
  if (!/^[a-zA-Z0-9_-]+$/.test(prefix.value)) {
    toast.error('前缀只允许字母、数字、下划线和连字符')
    return
  }
  if (warmupStartTime.value && !warmupH.value && !warmupM.value) {
    toast.error('设置了热身赛开始时间，请同时填写热身赛时长')
    return
  }
  submitting.value = true
  try {
    const parsedPenalty = Number.parseInt(penaltyTime.value, 10)
    await createContest({
      name: name.value.trim(),
      prefix: prefix.value.trim(),
      form_id: parseInt(formId.value),
      oj_config_id: ojConfigId.value ? parseInt(ojConfigId.value) : null,
      room_ids: selectedRoomIds.value,
      start_time: startTime.value ? new Date(startTime.value).toISOString() : undefined,
      duration: toDuration(durationH.value, durationM.value),
      freeze_duration: toDuration(freezeH.value, freezeM.value),
      penalty_time: Number.isNaN(parsedPenalty) ? 20 : Math.max(0, parsedPenalty),
      warmup_start_time: warmupStartTime.value ? new Date(warmupStartTime.value).toISOString() : undefined,
      warmup_duration: warmupStartTime.value ? toDuration(warmupH.value, warmupM.value) : undefined,
    })
    toast.success('比赛创建成功')
    emit('created')
    open.value = false
    resetForm()
  } catch (err) {
    toast.error(`创建失败：${(err as Error).message}`)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <Dialog v-model:open="open">
    <DialogContent class="max-w-lg max-h-[85vh] overflow-y-auto">
      <DialogHeader>
        <DialogTitle>创建比赛</DialogTitle>
        <DialogDescription>填写比赛基本信息并关联报名表、机房与可选 OJ 实例。</DialogDescription>
      </DialogHeader>

      <div class="space-y-5 py-4">
        <!-- 基本信息 -->
        <div class="space-y-3">
          <h4 class="text-sm font-semibold text-muted-foreground">基本信息</h4>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label for="contest-name">比赛名称 *</Label>
              <Input id="contest-name" v-model="name" placeholder="如：2025新生赛" maxlength="200" />
            </div>
            <div class="space-y-1">
              <Label for="contest-prefix">前缀 *</Label>
              <Input id="contest-prefix" v-model="prefix" placeholder="如：2025fr" maxlength="50" class="font-mono" />
            </div>
          </div>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label>关联报名表 *</Label>
              <Select v-model="formId" placeholder="选择报名表" :options="forms.map((f) => ({ value: String(f.id), label: f.name }))" />
            </div>
            <div class="space-y-1">
              <Label>关联 OJ</Label>
              <Select v-model="ojConfigId" placeholder="选择 OJ" :options="ojConfigs.map((o) => ({ value: String(o.id), label: o.name }))" />
            </div>
          </div>
        </div>

        <!-- 正赛时间 -->
        <div class="space-y-3">
          <h4 class="text-sm font-semibold text-muted-foreground">正赛配置</h4>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label for="start-time">开始时间</Label>
              <Input id="start-time" v-model="startTime" type="datetime-local" />
            </div>
            <div class="space-y-1">
              <Label>时长</Label>
              <div class="flex items-center gap-1">
                <Input v-model="durationH" class="w-16" type="number" min="0" max="24" />
                <span class="text-xs text-muted-foreground">时</span>
                <Input v-model="durationM" class="w-16" type="number" min="0" max="59" />
                <span class="text-xs text-muted-foreground">分</span>
              </div>
            </div>
          </div>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label>封榜时长</Label>
              <div class="flex items-center gap-1">
                <Input v-model="freezeH" class="w-16" type="number" min="0" max="24" />
                <span class="text-xs text-muted-foreground">时</span>
                <Input v-model="freezeM" class="w-16" type="number" min="0" max="59" />
                <span class="text-xs text-muted-foreground">分</span>
              </div>
            </div>
            <div class="space-y-1">
              <Label for="penalty">罚时（分钟）</Label>
              <Input id="penalty" v-model="penaltyTime" type="number" min="0" />
            </div>
          </div>
        </div>

        <!-- 热身赛时间 -->
        <div class="space-y-3">
          <h4 class="text-sm font-semibold text-muted-foreground">热身赛配置（选填）</h4>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label for="warmup-start">开始时间</Label>
              <Input id="warmup-start" v-model="warmupStartTime" type="datetime-local" />
            </div>
            <div class="space-y-1">
              <Label>时长</Label>
              <div class="flex items-center gap-1">
                <Input v-model="warmupH" class="w-16" type="number" min="0" max="24" />
                <span class="text-xs text-muted-foreground">时</span>
                <Input v-model="warmupM" class="w-16" type="number" min="0" max="59" />
                <span class="text-xs text-muted-foreground">分</span>
              </div>
            </div>
          </div>
        </div>

        <!-- 机房选择 -->
        <div class="space-y-3">
          <h4 class="text-sm font-semibold text-muted-foreground">机房</h4>
          <div class="max-h-32 space-y-2 overflow-y-auto rounded-md border p-3">
            <p v-if="loading" class="text-sm text-muted-foreground">加载中...</p>
            <template v-else-if="rooms.length > 0">
              <div v-for="room in rooms" :key="room.id" class="flex items-center gap-2">
                <Checkbox
                  :id="`room-${room.id}`"
                  :model-value="selectedRoomIds.includes(room.id)"
                  @update:model-value="toggleRoom(room.id)"
                />
                <label :for="`room-${room.id}`" class="cursor-pointer text-sm">
                  {{ room.name }}（{{ room.usable_count ?? room.numbered_count ?? room.seat_count }} 可用座<template v-if="(room.disabled_count ?? 0) > 0">，含 {{ room.disabled_count }} 故障</template>）
                  <span v-if="room.assignable === false && room.assignable_issue" class="ml-1 text-xs text-amber-600 dark:text-amber-400">
                    · {{ assignableIssueLabel(room.assignable_issue) }}
                  </span>
                </label>
              </div>
            </template>
            <p v-else class="text-sm text-muted-foreground">暂无机房，请先在机房管理中添加</p>
          </div>
        </div>
      </div>

      <DialogFooter>
        <Button variant="outline" :disabled="submitting" @click="open = false">取消</Button>
        <Button :disabled="!canSubmit || submitting" @click="handleSubmit">
          {{ submitting ? '创建中...' : '创建比赛' }}
        </Button>
      </DialogFooter>
    </DialogContent>
  </Dialog>
</template>
