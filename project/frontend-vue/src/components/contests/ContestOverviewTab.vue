<script setup lang="ts">
// 比赛详情 · 概览 Tab（05 §8.2）：信息卡 + 时间配置（InlineSaveStatus）+ 同步 DOMjudge + 组别-机房映射
import { computed, onMounted, ref, watch } from 'vue'
import { AlertTriangle, CheckCircle2, RefreshCw, Upload, XCircle } from 'lucide-vue-next'
import { PopoverContent, PopoverPortal, PopoverRoot, PopoverTrigger } from 'reka-ui'
import { toast } from 'vue-sonner'

import { createOjContests, getContest, getOjStatus, syncStatusFromOj, updateContest } from '@/api/contests'
import { getForm } from '@/api/registration'
import { listOjConfigs } from '@/api/oj'
import { listRooms } from '@/api/rooms'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { cn } from '@/lib/utils'
import { CONTEST_STATUS_LABELS, type Contest, type OjContestStatusResponse } from '@/types/contest'

import GroupRoomMappingEditor from './GroupRoomMappingEditor.vue'
import InlineSaveStatus, { type SaveStatus } from './InlineSaveStatus.vue'

const props = defineProps<{
  contest: Contest
}>()

const emit = defineEmits<{
  updated: [contest?: Contest]
}>()

const formName = ref('')
const ojName = ref('')
const ojConfigId = ref('')
const ojConfigs = ref<Awaited<ReturnType<typeof listOjConfigs>>>([])
const contestRooms = ref<Array<{ id: number; name: string; seat_count: number }>>([])
const syncing = ref(false)
const syncResult = ref<{ contest: string | null; warmup: string | null; errors: string[] } | null>(null)
const syncPopoverOpen = ref(false)
const ojStatus = ref<OjContestStatusResponse | null>(null)
const checkingOj = ref(false)
const aligningStatus = ref(false)
const saveStatus = ref<SaveStatus>('idle')
let lastPayload: Record<string, unknown> | null = null
let savedTimer: ReturnType<typeof setTimeout> | undefined

async function loadOjStatus() {
  if (!props.contest.oj_config_id || (!props.contest.oj_contest_id && !props.contest.oj_warmup_id)) {
    ojStatus.value = null
    return
  }
  checkingOj.value = true
  try {
    ojStatus.value = await getOjStatus(props.contest.id)
  } catch {
    ojStatus.value = null
  } finally {
    checkingOj.value = false
  }
}

async function handleAlignStatusFromOj() {
  aligningStatus.value = true
  try {
    const updated = await syncStatusFromOj(props.contest.id)
    toast.success(`已按 DOMjudge 实况将比赛状态对齐为「${CONTEST_STATUS_LABELS[updated.status]}」`)
    emit('updated', updated)
    await loadOjStatus()
  } catch (err) {
    toast.error(`状态对齐失败：${(err as Error).message}`)
  } finally {
    aligningStatus.value = false
  }
}

const ojDiffList = computed(() => {
  const out: string[] = []
  if (ojStatus.value?.contest?.diffs?.length) {
    for (const d of ojStatus.value.contest.diffs) out.push(`正赛：${d}`)
  }
  if (ojStatus.value?.warmup?.diffs?.length) {
    for (const d of ojStatus.value.warmup.diffs) out.push(`热身赛：${d}`)
  }
  return out
})

const totalSeats = computed(() => contestRooms.value.reduce((sum, r) => sum + r.seat_count, 0))
const pendingAssign = computed(() => Math.max(0, props.contest.registration_count - props.contest.assigned_count))
const pendingAccount = computed(() =>
  Math.max(0, props.contest.registration_count - (props.contest.contest_account_count ?? props.contest.account_count)),
)
const hasPending = computed(() => pendingAssign.value > 0 || pendingAccount.value > 0)

const canEdit = computed(() => props.contest.status === 'preparing' || props.contest.status === 'running')
const canEditOj = computed(() => props.contest.status === 'preparing')
const canSync = computed(
  () => !!props.contest.oj_config_id && props.contest.status !== 'archived' && props.contest.status !== 'archiving',
)

onMounted(async () => {
  try {
    const [form, ojConfigsRaw, rooms] = await Promise.all([getForm(props.contest.form_id), listOjConfigs(), listRooms()])
    formName.value = form.name
    ojConfigs.value = ojConfigsRaw
    ojName.value = ojConfigsRaw.find((c) => c.id === props.contest.oj_config_id)?.name ?? ''
    contestRooms.value = rooms
      .filter((r) => props.contest.room_ids.includes(r.id))
      .map((r) => ({ id: r.id, name: r.name, seat_count: r.usable_count ?? r.numbered_count ?? r.seat_count }))
    ojConfigId.value = props.contest.oj_config_id ? String(props.contest.oj_config_id) : ''
    void loadOjStatus()
  } catch {
    /* 信息卡字段缺失时显示 - */
  }
})

watch(
  () => props.contest.oj_config_id,
  (v) => {
    ojConfigId.value = v ? String(v) : ''
  },
)

function parseDuration(val: string | null | undefined): { h: string; m: string } {
  if (!val) return { h: '0', m: '0' }
  const parts = val.split(':')
  return { h: parts[0] || '0', m: parts[1] || '0' }
}

function toLocalDatetime(iso: string | null | undefined): string {
  if (!iso) return ''
  try {
    const d = new Date(iso)
    const pad = (n: number) => String(n).padStart(2, '0')
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`
  } catch {
    return ''
  }
}

function markSaved() {
  saveStatus.value = 'saved'
  if (savedTimer) clearTimeout(savedTimer)
  savedTimer = setTimeout(() => (saveStatus.value = 'idle'), 2000)
}

async function save(payload: Record<string, unknown>) {
  lastPayload = payload
  saveStatus.value = 'saving'
  try {
    const updated = await updateContest(props.contest.id, payload)
    markSaved()
    emit('updated', updated)
    void loadOjStatus()
  } catch (err) {
    saveStatus.value = 'error'
    toast.error(`保存失败：${(err as Error).message}`)
  }
}

function saveDuration(field: string, h: string, m: string) {
  void save({ [field]: `${parseInt(h) || 0}:${String(parseInt(m) || 0).padStart(2, '0')}:00` })
}

function saveTime(field: string, localValue: string) {
  void save({ [field]: localValue ? new Date(localValue).toISOString() : null })
}

function savePenalty(rawValue: string) {
  const parsed = Number.parseInt(rawValue, 10)
  void save({ penalty_time: Number.isNaN(parsed) ? 20 : Math.max(0, parsed) })
}

function retrySave() {
  if (lastPayload) void save(lastPayload)
}

/** 关联 OJ：绑定/切换配置（创建比赛后仍可修改；解绑后推送按钮恢复禁用） */
async function saveOjConfig(v: string) {
  await save({ oj_config_id: v ? parseInt(v) : null })
  if (saveStatus.value === 'error') {
    ojConfigId.value = props.contest.oj_config_id ? String(props.contest.oj_config_id) : ''
  }
}

function unbindOjConfig() {
  ojConfigId.value = ''
  void save({ oj_config_id: null })
}

async function handleSyncToOj() {
  syncing.value = true
  syncResult.value = null
  try {
    const res = await createOjContests(props.contest.id)
    syncResult.value = res
    if (res.errors.length > 0) {
      syncPopoverOpen.value = true
      toast.error(`部分失败：${res.errors.length} 项`)
    } else {
      const parts: string[] = []
      if (res.contest) parts.push(`正赛: ${res.contest}`)
      if (res.warmup) parts.push(`热身赛: ${res.warmup}`)
      toast.success(parts.length > 0 ? `已创建 ${parts.join(', ')}` : '无需创建（未配置时间）')
    }
    // 同步到 DOMjudge 后 contest.oj_contest_id 变了，emit 新值让父级直接接管
    try {
      const updated = await getContest(props.contest.id)
      emit('updated', updated)
    } catch {
      emit('updated', props.contest)
    }
    void loadOjStatus()
  } catch (err) {
    toast.error(`同步失败：${(err as Error).message}`)
  } finally {
    syncing.value = false
  }
}

const dur = computed(() => parseDuration(props.contest.duration))
const freeze = computed(() => parseDuration(props.contest.freeze_duration))
const warmupDur = computed(() => parseDuration(props.contest.warmup_duration))

const timeFieldClass = 'h-8 w-48 text-sm'
const numClass = 'h-8 text-sm'
</script>

<template>
  <div class="space-y-6">
    <!-- 待办提示 -->
    <div v-if="hasPending" class="flex flex-wrap gap-2">
      <Badge variant="warning">{{ pendingAssign }} 名待分配</Badge>
      <Badge variant="warning">{{ pendingAccount }} 名待生成账号</Badge>
    </div>

    <!-- 比赛信息 -->
    <div class="space-y-3 rounded-lg border bg-card p-4">
      <h3 class="text-sm font-semibold">比赛信息</h3>
      <div class="grid grid-cols-2 gap-x-4 gap-y-2 text-sm">
        <div><span class="text-muted-foreground">名称：</span>{{ contest.name }}</div>
        <div><span class="text-muted-foreground">前缀：</span><span class="font-mono">{{ contest.prefix }}</span></div>
        <div><span class="text-muted-foreground">关联报名表：</span>{{ formName || '-' }}</div>
        <div class="flex items-center gap-2">
          <span class="text-muted-foreground">关联 OJ：</span>
          <Select
            v-if="canEditOj"
            v-model="ojConfigId"
            :options="ojConfigs.map((o) => ({ value: String(o.id), label: o.name }))"
            placeholder="选择 OJ 配置"
            class="w-48"
            @update:model-value="saveOjConfig"
          />
          <span v-else>{{ ojName || '未配置' }}</span>
          <Button
            v-if="canEditOj && ojConfigId"
            variant="ghost"
            size="sm"
            class="h-6 px-2 text-xs text-destructive"
            @click="unbindOjConfig"
          >
            解绑
          </Button>
        </div>
        <div><span class="text-muted-foreground">机房/座位：</span>{{ contestRooms.length }} 个机房 / {{ totalSeats }} 个座位</div>
        <div><span class="text-muted-foreground">选手数：</span>{{ contest.registration_count }}</div>
        <div class="flex items-center gap-2">
          <span class="text-muted-foreground">正赛 ID：</span>
          <span v-if="contest.oj_contest_id" class="font-mono">{{ contest.oj_contest_id }}</span>
          <span v-else class="text-muted-foreground">未创建</span>
          <Button v-if="!contest.oj_contest_id && canSync" variant="outline" size="sm" class="h-6 px-2 text-xs" :disabled="syncing" @click="handleSyncToOj">
            创建
          </Button>
        </div>
        <div class="flex items-center gap-2">
          <span class="text-muted-foreground">热身赛 ID：</span>
          <span v-if="contest.oj_warmup_id" class="font-mono">{{ contest.oj_warmup_id }}</span>
          <span v-else class="text-muted-foreground">未创建</span>
          <Button v-if="!contest.oj_warmup_id && canSync" variant="outline" size="sm" class="h-6 px-2 text-xs" :disabled="syncing" @click="handleSyncToOj">
            创建
          </Button>
        </div>
      </div>
    </div>

    <!-- DOMjudge 实时状态与配置一致性检查 -->
    <div
      v-if="contest.oj_config_id && (contest.oj_contest_id || contest.oj_warmup_id)"
      class="space-y-2.5 rounded-lg border bg-card p-4 text-sm"
    >
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div class="flex items-center gap-2">
          <h3 class="text-sm font-semibold">DOMjudge 同步与状态核对</h3>
          <Badge v-if="ojStatus && ojStatus.reachable && !ojStatus.has_config_drift && !ojStatus.status_mismatch" variant="success">
            已一致
          </Badge>
          <Badge v-else-if="ojStatus && (!ojStatus.reachable || ojStatus.has_config_drift || ojStatus.status_mismatch)" variant="warning">
            存在差异
          </Badge>
          <Badge v-if="ojStatus?.contest?.remote_frozen" variant="warning">OJ 已封榜</Badge>
          <Badge v-if="ojStatus?.contest?.remote_finalized" variant="success">OJ 已审定终榜</Badge>
        </div>
        <Button variant="ghost" size="sm" class="h-7 gap-1 text-xs" :disabled="checkingOj" @click="loadOjStatus">
          <RefreshCw :class="cn('size-3.5', checkingOj && 'animate-spin')" />
          {{ checkingOj ? '核对中...' : '刷新核对' }}
        </Button>
      </div>

      <div v-if="ojStatus && !ojStatus.reachable" class="rounded-md border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive">
        {{ ojStatus.error || '无法连接 DOMjudge 检查远端状态' }}
      </div>

      <div v-if="ojStatus?.status_mismatch" class="flex flex-wrap items-center justify-between gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-300">
        <span class="flex items-center gap-1.5">
          <AlertTriangle class="size-3.5 shrink-0" />
          {{ ojStatus.status_hint }}
        </span>
        <Button
          size="sm"
          variant="outline"
          class="h-6 border-amber-500/50 px-2 text-xs"
          :disabled="aligningStatus"
          @click="handleAlignStatusFromOj"
        >
          {{ aligningStatus ? '对齐中...' : '按 DOMjudge 状态对齐' }}
        </Button>
      </div>

      <div v-if="ojDiffList.length > 0" class="space-y-1.5 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-300">
        <div class="flex items-center justify-between gap-2 font-medium">
          <span class="flex items-center gap-1.5">
            <AlertTriangle class="size-3.5 shrink-0" />
            本地比赛设置与 DOMjudge 存在漂移：
          </span>
          <Button
            v-if="canSync"
            size="sm"
            variant="outline"
            class="h-6 border-amber-500/50 px-2 text-xs"
            :disabled="syncing"
            @click="handleSyncToOj"
          >
            {{ syncing ? '同步中...' : '同步覆盖到 DOMjudge' }}
          </Button>
        </div>
        <ul class="list-disc space-y-0.5 pl-4">
          <li v-for="(d, idx) in ojDiffList" :key="idx">{{ d }}</li>
        </ul>
      </div>
    </div>

    <!-- 比赛时间配置 -->
    <div class="space-y-4 rounded-lg border bg-card p-4">
      <div class="flex items-center justify-between">
        <div class="flex items-center gap-3">
          <h3 class="text-sm font-semibold">比赛时间配置</h3>
          <InlineSaveStatus :status="saveStatus" @retry="retrySave" />
        </div>
        <div class="flex items-center gap-2">
          <Button variant="outline" size="sm" class="h-7 text-xs" :disabled="syncing || !canSync" @click="handleSyncToOj">
            <Upload class="size-3.5" />
            {{ syncing ? '同步中...' : '同步到 DOMjudge' }}
          </Button>
          <!-- 同步结果 popover（部分失败时展示明细；trigger 与操作按钮分离，避免 as-child 吞掉点击） -->
          <PopoverRoot v-model:open="syncPopoverOpen">
            <PopoverTrigger as-child>
              <Button
                variant="ghost"
                size="icon"
                class="size-7 text-muted-foreground"
                :aria-label="syncResult && syncResult.errors.length > 0 ? '同步失败详情' : '同步结果'"
              >
                <XCircle v-if="syncResult && syncResult.errors.length > 0" class="size-4 text-destructive" />
                <CheckCircle2 v-else-if="syncResult" class="size-4 text-success" />
                <Upload v-else class="size-4" />
              </Button>
            </PopoverTrigger>
            <PopoverPortal>
              <PopoverContent class="z-50 w-80 rounded-lg border bg-popover p-3 text-[13px] shadow-lg" side="bottom" align="end">
                <div v-if="syncResult && syncResult.errors.length > 0" class="space-y-1.5">
                  <p class="flex items-center gap-1.5 font-medium text-destructive">
                    <XCircle class="size-4" /> 部分同步失败
                  </p>
                  <ul class="max-h-40 space-y-1 overflow-y-auto">
                    <li v-for="(err, i) in syncResult.errors" :key="i" class="text-xs leading-relaxed text-destructive">{{ err }}</li>
                  </ul>
                  <p class="text-xs text-muted-foreground">成功部分：正赛 {{ syncResult.contest ?? '—' }} / 热身赛 {{ syncResult.warmup ?? '—' }}</p>
                </div>
                <div v-else-if="syncResult" class="flex items-center gap-1.5 text-success">
                  <CheckCircle2 class="size-4" />
                  正赛/热身赛已创建（ID: {{ syncResult.contest ?? '-' }} / {{ syncResult.warmup ?? '-' }}）
                </div>
                <div v-else class="text-muted-foreground">等待同步结果...</div>
              </PopoverContent>
            </PopoverPortal>
          </PopoverRoot>
        </div>
      </div>

      <div class="space-y-4 text-sm">
        <!-- 正赛 -->
        <div class="space-y-2">
          <span class="text-xs font-semibold text-muted-foreground">正赛</span>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label class="text-xs">开始时间</Label>
              <Input :value="toLocalDatetime(contest.start_time)" type="datetime-local" :class="timeFieldClass" :disabled="!canEdit" @blur="(e: Event) => saveTime('start_time', (e.target as HTMLInputElement).value)" />
            </div>
            <div class="space-y-1">
              <Label class="text-xs">时长</Label>
              <div class="flex items-center gap-1">
                <Input :value="dur.h" class="w-14" :class="numClass" type="number" min="0" max="24" :disabled="!canEdit" @blur="(e: Event) => saveDuration('duration', (e.target as HTMLInputElement).value, dur.m)" />
                <span class="text-xs text-muted-foreground">时</span>
                <Input :value="dur.m" class="w-14" :class="numClass" type="number" min="0" max="59" :disabled="!canEdit" @blur="(e: Event) => saveDuration('duration', dur.h, (e.target as HTMLInputElement).value)" />
                <span class="text-xs text-muted-foreground">分</span>
              </div>
            </div>
          </div>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label class="text-xs">封榜时长</Label>
              <div class="flex items-center gap-1">
                <Input :value="freeze.h" class="w-14" :class="numClass" type="number" min="0" max="24" :disabled="!canEdit" @blur="(e: Event) => saveDuration('freeze_duration', (e.target as HTMLInputElement).value, freeze.m)" />
                <span class="text-xs text-muted-foreground">时</span>
                <Input :value="freeze.m" class="w-14" :class="numClass" type="number" min="0" max="59" :disabled="!canEdit" @blur="(e: Event) => saveDuration('freeze_duration', freeze.h, (e.target as HTMLInputElement).value)" />
                <span class="text-xs text-muted-foreground">分</span>
              </div>
            </div>
            <div class="space-y-1">
              <Label class="text-xs">罚时（分钟）</Label>
              <Input :value="contest.penalty_time" class="w-20" :class="numClass" type="number" min="0" :disabled="!canEdit" @blur="(e: Event) => savePenalty((e.target as HTMLInputElement).value)" />
            </div>
          </div>
        </div>

        <!-- 热身赛 -->
        <div class="space-y-2">
          <span class="text-xs font-semibold text-muted-foreground">热身赛</span>
          <div class="grid grid-cols-2 gap-3">
            <div class="space-y-1">
              <Label class="text-xs">开始时间</Label>
              <Input :value="toLocalDatetime(contest.warmup_start_time)" type="datetime-local" :class="timeFieldClass" :disabled="!canEdit" @blur="(e: Event) => saveTime('warmup_start_time', (e.target as HTMLInputElement).value)" />
            </div>
            <div class="space-y-1">
              <Label class="text-xs">时长</Label>
              <div class="flex items-center gap-1">
                <Input :value="warmupDur.h" class="w-14" :class="numClass" type="number" min="0" max="24" :disabled="!canEdit" @blur="(e: Event) => saveDuration('warmup_duration', (e.target as HTMLInputElement).value, warmupDur.m)" />
                <span class="text-xs text-muted-foreground">时</span>
                <Input :value="warmupDur.m" class="w-14" :class="numClass" type="number" min="0" max="59" :disabled="!canEdit" @blur="(e: Event) => saveDuration('warmup_duration', warmupDur.h, (e.target as HTMLInputElement).value)" />
                <span class="text-xs text-muted-foreground">分</span>
              </div>
            </div>
          </div>
        </div>

        <!-- 公开 -->
        <div class="flex items-center gap-2">
          <Checkbox id="is-public" :model-value="contest.is_public" :disabled="!canEdit" @update:model-value="(v: boolean | 'indeterminate') => save({ is_public: v === true })" />
          <label for="is-public" class="cursor-pointer text-sm" :class="cn(!canEdit && 'text-muted-foreground')">公开榜单</label>
        </div>
      </div>
    </div>

    <!-- 组别-机房映射 -->
    <GroupRoomMappingEditor :contest="contest" @updated="emit('updated', $event)" />
  </div>
</template>
