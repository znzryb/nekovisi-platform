<script setup lang="ts">
// 比赛详情 · 座位分配 Tab：支持自动增量/全量分配（4 种模式）+ 2D 平面图与弹窗手动调座（指定 / 移座 / 互换 / 撤座）+ 未分配池
import { computed, onMounted, ref, watch } from 'vue'
import { ArrowLeftRight, ChevronDown, ChevronRight, MousePointerClick, Undo2, UserCheck, X } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import {
  assignSeats,
  getContest,
  getSeatAssignments,
  manualAssignSeat,
  unassignSingleSeat,
} from '@/api/contests'
import { getForm } from '@/api/registration'
import { ConfirmDialog, SkeletonTable } from '@/components/common'
import SearchInput from '@/components/registration/SearchInput.vue'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog'
import { Select } from '@/components/ui/select'
import { assignableIssueLabel, type AssignableIssue } from '@/constants/roomAssignability'
import type {
  Contest,
  RoomAssignmentGroup,
  RoomLayoutSeat,
  SeatAssignment,
  SeatAssignmentsResponse,
  UnassignedParticipant,
} from '@/types/contest'

import RoomAccordion, { type SelectedSeatTarget } from './RoomAccordion.vue'
import VisualSeatPicker from './VisualSeatPicker.vue'

const props = defineProps<{
  contestId: number
  contest: Contest
  active?: boolean
}>()

const emit = defineEmits<{
  /** 分配或调座后通知父级刷新 — payload 为最新 contest */
  updated: [contest?: Contest]
}>()

const data = ref<SeatAssignmentsResponse | null>(null)
const loading = ref(true)
const assigning = ref(false)
const mutating = ref(false)
const mode = ref('sequential')
const reassignOpen = ref(false)
const sourceGroups = ref<Record<string, string>>({})
const assignErrors = ref<string[]>([])
const searchQuery = ref('')

// 手动调座状态
const selectedTarget = ref<SelectedSeatTarget | null>(null)
const unassignedExpanded = ref(true)

// 指定座位弹窗（可视化 2D 选座）
const moveDialogOpen = ref(false)
const moveSubject = ref<{ registrationId: number; name: string; currentLabel: string | null; initialRoomId: number | null } | null>(null)
const moveSeatId = ref<number | null>(null)

const canAssign = computed(() => props.contest.status === 'preparing' || props.contest.status === 'running')
const canReassign = computed(() => props.contest.status === 'preparing')

const unassignedList = computed<UnassignedParticipant[]>(() => data.value?.unassigned ?? [])
const filteredUnassigned = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  if (!q) return unassignedList.value
  return unassignedList.value.filter((u) => {
    const name = displayName(u.registration_data)
    const school = u.registration_data?.['学校'] ?? u.registration_data?.['school'] ?? ''
    return [name, school, u.group, u.source, u.account_username ?? ''].some((v) => v.toLowerCase().includes(q))
  })
})

const allRoomsAssignable = computed(() => {
  const rooms = data.value?.rooms ?? []
  if (rooms.length === 0) return null
  return rooms.every((r) => r.assignable !== false)
})

type BlockedRoom = { name: string; issue: AssignableIssue | null }
const blockedRooms = computed<BlockedRoom[]>(() =>
  (data.value?.rooms ?? [])
    .filter((r) => r.assignable === false)
    .map((r) => ({ name: r.room_name, issue: r.assignable_issue ?? null })),
)

function displayName(d: Record<string, string> | undefined): string {
  return d?.['姓名'] ?? d?.['name'] ?? d?.['team_name'] ?? '未命名选手'
}

function displaySchool(d: Record<string, string> | undefined): string {
  return d?.['学校'] ?? d?.['school'] ?? ''
}

const selectedSummary = computed(() => {
  if (!selectedTarget.value) return ''
  if (selectedTarget.value.type === 'assigned') {
    const a = selectedTarget.value.assignment
    return `「${displayName(a.registration_data)}」（${a.room_name} #${a.seat_label}）`
  }
  const u = selectedTarget.value.participant
  return `未分配选手「${displayName(u.registration_data)}」${u.group ? `（${u.group}）` : ''}`
})

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    const [seats, form] = await Promise.all([
      getSeatAssignments(props.contestId),
      getForm(props.contest.form_id).catch(() => null),
    ])
    data.value = seats
    if (form) sourceGroups.value = form.source_groups ?? {}
  } catch (err) {
    toast.error(`加载座位分配失败：${(err as Error).message}`)
  } finally {
    loading.value = false
  }
}

async function syncParentContest() {
  try {
    const fresh = await getContest(props.contestId)
    emit('updated', fresh)
  } catch {
    toast.warning('操作已生效，但刷新比赛详情失败，请刷新页面查看最新状态')
  }
}

onMounted(() => void load())
watch(() => props.active, (isActive) => {
  if (isActive) void load(true)
})

async function handleAssign(force = false) {
  assigning.value = true
  assignErrors.value = []
  selectedTarget.value = null
  try {
    const result = await assignSeats(props.contestId, { force, mode: mode.value })
    if (force) {
      if (result.errors.length > 0 && result.assigned_count === 0) {
        toast.error('重新分配失败，原有座位分配保持不变')
      } else {
        toast.success(`座位重新分配完成：共分配 ${result.assigned_count} 人`)
      }
      reassignOpen.value = false
    } else if (result.assigned_count > 0) {
      toast.success(`增量座位分配完成：新增分配 ${result.assigned_count} 人`)
    } else if (result.errors.length === 0) {
      toast.info('所有选手均已分配座位')
    }
    if (result.errors.length > 0) {
      assignErrors.value = result.errors
    }
    await load(true)
    await syncParentContest()
  } catch (err) {
    toast.error(`${force ? '重新分配' : '分配'}失败：${(err as Error).message}`)
    if (force) reassignOpen.value = false
  } finally {
    assigning.value = false
  }
}

async function performManualSeat(registrationId: number, seatId: number, swapIfOccupied: boolean) {
  mutating.value = true
  try {
    const res = await manualAssignSeat(props.contestId, {
      registration_id: registrationId,
      seat_id: seatId,
      swap_if_occupied: swapIfOccupied,
    })
    const syncHint = res.accounts_marked_pending > 0
      ? `（已将 ${res.accounts_marked_pending} 个已推送账号标为待同步 OJ）`
      : ''
    if (res.action === 'assigned') toast.success(`手动落座成功${syncHint}`)
    else if (res.action === 'moved') toast.success(`移座成功${syncHint}`)
    else if (res.action === 'swapped') toast.success(`互换座位成功${syncHint}`)
    else toast.info('座位未变化')
    selectedTarget.value = null
    moveDialogOpen.value = false
    await load(true)
    await syncParentContest()
  } catch (err) {
    toast.error(`调座失败：${(err as Error).message}`)
  } finally {
    mutating.value = false
  }
}

function handleSelectAssigned(assignment: SeatAssignment) {
  if (!canAssign.value || mutating.value) return
  if (selectedTarget.value?.type === 'assigned') {
    if (selectedTarget.value.assignment.seat_id === assignment.seat_id) {
      selectedTarget.value = null
      return
    }
    // 已选中另一位已落座选手 → 直接互换座位！
    void performManualSeat(selectedTarget.value.assignment.registration_id, assignment.seat_id, true)
    return
  }
  selectedTarget.value = { type: 'assigned', assignment }
}

function handleSelectUnassigned(participant: UnassignedParticipant) {
  if (!canAssign.value || mutating.value) return
  if (
    selectedTarget.value?.type === 'unassigned' &&
    selectedTarget.value.participant.registration_id === participant.registration_id
  ) {
    selectedTarget.value = null
    return
  }
  selectedTarget.value = { type: 'unassigned', participant }
}

function handleClickEmptySeat(_room: RoomAssignmentGroup, seat: RoomLayoutSeat) {
  if (!canAssign.value || mutating.value || !selectedTarget.value) return
  const regId = selectedTarget.value.type === 'assigned'
    ? selectedTarget.value.assignment.registration_id
    : selectedTarget.value.participant.registration_id
  void performManualSeat(regId, seat.id, false)
}

async function handleUnassign(assignment: SeatAssignment) {
  if (!canAssign.value || mutating.value) return
  mutating.value = true
  try {
    const res = await unassignSingleSeat(props.contestId, assignment.id)
    const syncHint = res.accounts_marked_pending > 0
      ? `（${res.accounts_marked_pending} 个账号已标记待同步）`
      : ''
    toast.success(`已将「${displayName(assignment.registration_data)}」移回待分配列表${syncHint}`)
    if (selectedTarget.value?.type === 'assigned' && selectedTarget.value.assignment.id === assignment.id) {
      selectedTarget.value = null
    }
    await load(true)
    await syncParentContest()
  } catch (err) {
    toast.error(`撤座失败：${(err as Error).message}`)
  } finally {
    mutating.value = false
  }
}

function openMoveDialogForAssigned(assignment: SeatAssignment) {
  moveSubject.value = {
    registrationId: assignment.registration_id,
    name: displayName(assignment.registration_data),
    currentLabel: `${assignment.room_name} #${assignment.seat_label}`,
    initialRoomId: assignment.room_id,
  }
  moveSeatId.value = null
  moveDialogOpen.value = true
}

function openMoveDialogForUnassigned(u: UnassignedParticipant) {
  moveSubject.value = {
    registrationId: u.registration_id,
    name: displayName(u.registration_data),
    currentLabel: null,
    initialRoomId: null,
  }
  moveSeatId.value = null
  moveDialogOpen.value = true
}

function confirmMoveDialog() {
  if (!moveSubject.value || moveSeatId.value == null) return
  void performManualSeat(
    moveSubject.value.registrationId,
    moveSeatId.value,
    !!moveSubject.value.currentLabel,
  )
}
</script>

<template>
  <div class="space-y-4">
    <!-- 机房不可分配警告 -->
    <div
      v-if="blockedRooms.length > 0"
      class="rounded-md border border-amber-500/50 bg-amber-500/10 px-4 py-3 text-sm"
      role="alert"
    >
      <div class="flex items-start gap-2">
        <span class="font-medium text-amber-700 dark:text-amber-400">
          有 {{ blockedRooms.length }} 个机房不可用于分配：
        </span>
        <ul class="list-disc space-y-1 pl-4 text-amber-700/90 dark:text-amber-300/90">
          <li v-for="(r, i) in blockedRooms" :key="i">
            「{{ r.name }}」— {{ assignableIssueLabel(r.issue) }}
          </li>
        </ul>
      </div>
      <p class="mt-2 text-xs text-muted-foreground">
        请到「机房管理」检查座位与编号后，再到「座位分配」分配。
      </p>
    </div>

    <!-- 分配错误内联 banner -->
    <div
      v-if="assignErrors.length > 0"
      class="rounded-md border border-destructive/50 bg-destructive/10 px-4 py-3 text-sm"
      role="alert"
    >
      <div class="flex items-start gap-2">
        <span class="font-medium text-destructive">分配提示：</span>
        <ul class="list-disc space-y-1 pl-4 text-destructive/90">
          <li v-for="(err, i) in assignErrors" :key="i">{{ err }}</li>
        </ul>
      </div>
      <p class="mt-2 text-xs text-muted-foreground">
        请到「概览」tab 检查组别-机房映射，或直接选中下方待分配选手手动指定空座。
      </p>
      <button
        type="button"
        class="mt-2 text-xs text-muted-foreground underline hover:text-foreground"
        @click="assignErrors = []"
      >
        收起
      </button>
    </div>

    <!-- 操作行 -->
    <div class="flex flex-wrap items-center gap-3">
      <template v-if="canAssign">
        <Select
          v-model="mode"
          :options="[
            { value: 'random', label: '随机分配' },
            { value: 'sequential', label: '顺序分配' },
            { value: 'row_spaced', label: '同排间隔（左右不相邻）' },
            { value: 'grid_spaced', label: '棋盘间隔（前后左右不相邻）' },
          ]"
          trigger-class="w-56"
        />
        <Button
          :disabled="assigning || mutating || allRoomsAssignable === false"
          :title="
            allRoomsAssignable === false
              ? '有机房不可用于分配，请先在「机房管理」修复'
              : '仅为未分配的新选手按当前模式增量分配座位'
          "
          @click="handleAssign(false)"
        >
          {{ assigning ? '分配中...' : (data?.unassigned_count ? `增量分配（${data.unassigned_count} 人）` : '分配座位') }}
        </Button>
      </template>
      <Button
        v-if="canReassign"
        variant="outline"
        :disabled="assigning || mutating || allRoomsAssignable === false"
        :title="
          allRoomsAssignable === false
            ? '有机房不可用于分配，请先在「机房管理」修复'
            : '清除当前所有座位分配并重新分配'
        "
        @click="reassignOpen = true"
      >
        重新分配
      </Button>
      <span v-if="!canAssign && !canReassign" class="text-sm text-muted-foreground">
        比赛已结束/归档，座位分配只读。
      </span>

      <SearchInput
        v-model="searchQuery"
        placeholder="搜索姓名/学校/座位号/账号..."
        class="ml-auto w-56"
      />
    </div>

    <!-- 手动调座进行中引导条 -->
    <div
      v-if="selectedTarget && canAssign"
      class="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-primary/50 bg-primary/10 px-4 py-2.5 text-sm"
    >
      <div class="flex items-center gap-2">
        <MousePointerClick class="size-4 shrink-0 text-primary" />
        <span>
          已选中 <strong>{{ selectedSummary }}</strong>：
          <span v-if="selectedTarget.type === 'assigned'" class="text-muted-foreground">
            点击任意机房的<strong class="text-foreground">空座</strong>移动，或点击<strong class="text-foreground">另一位选手</strong>直接互换（支持跨机房）。
          </span>
          <span v-else class="text-muted-foreground">
            请点击下方任意机房的<strong class="text-foreground">空座</strong>完成手动落座。
          </span>
        </span>
      </div>
      <div class="flex shrink-0 items-center gap-2">
        <Button
          v-if="selectedTarget.type === 'assigned'"
          variant="outline"
          size="sm"
          class="h-7 text-xs"
          :disabled="mutating"
          @click="openMoveDialogForAssigned(selectedTarget.assignment)"
        >
          <ArrowLeftRight class="size-3.5" />
          弹窗选座
        </Button>
        <Button
          v-if="selectedTarget.type === 'assigned' && !(contest.status === 'running' && selectedTarget.assignment.push_status === 'pushed')"
          variant="outline"
          size="sm"
          class="h-7 text-xs text-destructive hover:text-destructive"
          :disabled="mutating"
          @click="handleUnassign(selectedTarget.assignment)"
        >
          <Undo2 class="size-3.5" />
          移回未分配
        </Button>
        <Button variant="ghost" size="sm" class="h-7 text-xs" @click="selectedTarget = null">
          <X class="size-3.5" />
          取消
        </Button>
      </div>
    </div>

    <!-- 待分配选手池（支持手动选人落座） -->
    <div
      v-if="!loading && unassignedList.length > 0"
      class="overflow-hidden rounded-lg border border-amber-500/40 bg-amber-500/5"
    >
      <button
        type="button"
        class="flex w-full items-center justify-between gap-2 px-4 py-2.5 text-left text-sm transition-colors hover:bg-amber-500/10"
        @click="unassignedExpanded = !unassignedExpanded"
      >
        <div class="flex items-center gap-2">
          <component :is="unassignedExpanded ? ChevronDown : ChevronRight" class="size-4 text-amber-600 dark:text-amber-400" />
          <span class="font-medium text-amber-800 dark:text-amber-300">
            待分配选手（{{ unassignedList.length }} 人）
          </span>
          <span v-if="canAssign" class="text-xs text-muted-foreground">
            点选下方选手后再点机房空座即可手动落座，或点右上角自动增量分配
          </span>
        </div>
        <Badge variant="warning">{{ unassignedList.length }} 未落座</Badge>
      </button>

      <div v-if="unassignedExpanded" class="border-t border-amber-500/20 px-4 py-3">
        <div v-if="filteredUnassigned.length === 0" class="text-xs text-muted-foreground">
          没有匹配当前搜索条件的未分配选手
        </div>
        <div v-else class="flex flex-wrap gap-2">
          <div
            v-for="u in filteredUnassigned"
            :key="u.registration_id"
            class="inline-flex items-center overflow-hidden rounded-md border bg-background text-xs transition-all"
            :class="
              selectedTarget?.type === 'unassigned' && selectedTarget.participant.registration_id === u.registration_id
                ? 'border-primary ring-2 ring-primary/40'
                : 'border-border hover:border-primary/60'
            "
          >
            <button
              type="button"
              class="inline-flex items-center gap-1.5 px-2.5 py-1.5 text-left"
              :disabled="!canAssign || mutating"
              @click="handleSelectUnassigned(u)"
            >
              <UserCheck
                v-if="selectedTarget?.type === 'unassigned' && selectedTarget.participant.registration_id === u.registration_id"
                class="size-3.5 text-primary"
              />
              <span class="font-medium">{{ displayName(u.registration_data) }}</span>
              <span v-if="displaySchool(u.registration_data)" class="text-muted-foreground">
                {{ displaySchool(u.registration_data) }}
              </span>
              <span v-if="u.group" class="rounded bg-muted px-1 py-0.5 text-[10px] text-muted-foreground">
                {{ u.group }}
              </span>
            </button>
            <button
              v-if="canAssign"
              type="button"
              class="border-l px-2 py-1.5 text-[11px] text-primary hover:bg-muted"
              title="弹窗选择机房与空座"
              :disabled="mutating"
              @click="openMoveDialogForUnassigned(u)"
            >
              选座
            </button>
          </div>
        </div>
      </div>
    </div>

    <!-- 机房 2D 平面图 + 明细表 -->
    <SkeletonTable v-if="loading" :rows="4" />
    <RoomAccordion
      v-else
      :rooms="data?.rooms ?? []"
      :unassigned-count="data?.unassigned_count ?? 0"
      :source-groups="sourceGroups"
      :editable="canAssign"
      :contest-status="contest.status"
      :selected-target="selectedTarget"
      :search-query="searchQuery"
      :busy="mutating || assigning"
      @select-assigned="handleSelectAssigned"
      @click-empty-seat="handleClickEmptySeat"
      @unassign="handleUnassign"
      @open-move-dialog="openMoveDialogForAssigned"
    />

    <!-- 指定/换座弹窗（可视化 2D 选座） -->
    <Dialog v-model:open="moveDialogOpen">
      <DialogContent class="max-h-[90vh] max-w-2xl overflow-y-auto">
        <DialogHeader>
          <DialogTitle>{{ moveSubject?.currentLabel ? '调整选手座位' : '手动指定空座' }}</DialogTitle>
          <DialogDescription>
            选手：{{ moveSubject?.name }}
            <span v-if="moveSubject?.currentLabel">（当前：{{ moveSubject.currentLabel }}）</span>
          </DialogDescription>
        </DialogHeader>
        <div class="py-2">
          <VisualSeatPicker
            v-model="moveSeatId"
            :rooms="data?.rooms ?? []"
            :initial-room-id="moveSubject?.initialRoomId ?? null"
            :allow-swap="!!moveSubject?.currentLabel"
            :current-registration-id="moveSubject?.registrationId ?? null"
            :disabled="mutating"
          />
        </div>
        <DialogFooter>
          <Button variant="outline" @click="moveDialogOpen = false">取消</Button>
          <Button :disabled="moveSeatId == null || mutating" @click="confirmMoveDialog">
            {{ mutating ? '保存中...' : '确认调整' }}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <!-- 重新分配确认（danger） -->
    <ConfirmDialog
      v-model:open="reassignOpen"
      title="重新分配座位"
      description="将清除当前所有座位分配并重新分配。"
      warning="已推送的账号关联不受影响，换座账号将自动标记待同步。确认继续？"
      danger-level="danger"
      confirm-text="确认重新分配"
      :loading="assigning"
      @confirm="handleAssign(true)"
    />
  </div>
</template>
