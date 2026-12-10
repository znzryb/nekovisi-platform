<script setup lang="ts">
import { computed, ref } from 'vue'
import { AlertTriangle, ChevronDown, ChevronUp, Loader2, Plus, Trash2, Users, X } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { clearRoomVolunteers, deleteRoomVolunteer, upsertRoomVolunteers } from '@/api/liveTracker'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { buildRoomVolunteerGroups } from '@/lib/liveTrackerEngine'
import type { LiveTrackerRoomVolunteer, TrackerSourceType } from '@/types/liveTracker'

const props = defineProps<{
  sessionId: number
  knownRooms: string[]
  volunteers: LiveTrackerRoomVolunteer[]
  sourceType?: TrackerSourceType
}>()

const emit = defineEmits<{
  updated: [volunteers: LiveTrackerRoomVolunteer[]]
}>()

const expanded = ref(true)
const roomInput = ref('')
const volunteerNameInput = ref('')
const volunteerQqInput = ref('')
const adding = ref(false)
const clearing = ref(false)
const deletingId = ref<number | null>(null)

const datalistId = computed(() => `room-volunteers-list-${props.sessionId}`)

const roomGroups = computed(() => buildRoomVolunteerGroups(props.knownRooms, props.volunteers))

const stats = computed(() => {
  const uniqueVolunteers = new Set(props.volunteers.map((v) => v.volunteer_qq)).size
  const knownGroups = roomGroups.value.filter((g) => g.known)
  const coveredKnown = knownGroups.filter((g) => g.volunteers.length > 0).length
  const uncoveredKnown = knownGroups.length - coveredKnown
  return {
    uniqueVolunteers,
    totalBindings: props.volunteers.length,
    knownTotal: knownGroups.length,
    coveredKnown,
    uncoveredKnown,
  }
})

function formatVolunteerLabel(v: LiveTrackerRoomVolunteer): string {
  const name = (v.volunteer_name || '').trim()
  const qq = (v.volunteer_qq || '').trim()
  if (!name || name === qq) return qq
  return `${name} (${qq})`
}

function prefillRoom(roomKey: string) {
  roomInput.value = roomKey
  expanded.value = true
}

async function handleAdd() {
  const roomKey = roomInput.value.trim()
  const qq = volunteerQqInput.value.trim()
  const name = volunteerNameInput.value.trim()
  if (!roomKey) {
    toast.error('请先选择或输入机房号（如 242）')
    return
  }
  if (!qq) {
    toast.error('请填写志愿者 QQ 号')
    return
  }
  if (!/^\d{5,15}$/.test(qq)) {
    toast.error('志愿者 QQ 号须为 5~15 位纯数字')
    return
  }
  adding.value = true
  try {
    const res = await upsertRoomVolunteers(props.sessionId, {
      room_key: roomKey,
      volunteer_qq: qq,
      volunteer_name: name || undefined,
      replace_existing: false,
    })
    emit('updated', res.room_volunteers ?? [])
    const roomsLabel = (res.bound_rooms?.length ? res.bound_rooms : [roomKey]).join('、')
    toast.success(`已为机房 ${roomsLabel} 绑定志愿者 ${name || qq}`)
    volunteerNameInput.value = ''
    volunteerQqInput.value = ''
  } catch (err) {
    toast.error(`添加绑定失败：${(err as Error).message}`)
  } finally {
    adding.value = false
  }
}

async function handleDelete(v: LiveTrackerRoomVolunteer) {
  deletingId.value = v.id
  try {
    const res = await deleteRoomVolunteer(props.sessionId, v.id)
    emit('updated', res.room_volunteers ?? [])
    toast.success(`已移除 ${v.room_key} 的值守志愿者 ${v.volunteer_name || v.volunteer_qq}`)
  } catch (err) {
    toast.error(`移除失败：${(err as Error).message}`)
  } finally {
    deletingId.value = null
  }
}

async function handleClearAll() {
  if (props.volunteers.length === 0) return
  if (!window.confirm(`确认清空当前会话的全部 ${props.volunteers.length} 条机房值守志愿者绑定？`)) return
  clearing.value = true
  try {
    const res = await clearRoomVolunteers(props.sessionId)
    emit('updated', res.room_volunteers ?? [])
    toast.success('已清空全部机房值守志愿者绑定')
  } catch (err) {
    toast.error(`清空失败：${(err as Error).message}`)
  } finally {
    clearing.value = false
  }
}
</script>

<template>
  <div class="rounded-xl border bg-card p-3.5">
    <!-- 顶部栏 -->
    <div class="flex flex-wrap items-center justify-between gap-2">
      <button
        type="button"
        class="flex flex-wrap items-center gap-2 text-left text-xs font-semibold hover:text-primary"
        @click="expanded = !expanded"
      >
        <Users class="size-4 text-primary" />
        <span>机房值守志愿者</span>
        <span class="rounded-full bg-primary/10 px-2 py-0.5 text-[11px] font-medium text-primary">
          {{ stats.uniqueVolunteers }} 人值守
        </span>
        <span
          v-if="stats.knownTotal > 0"
          class="rounded-full px-2 py-0.5 text-[11px] font-medium"
          :class="
            stats.uncoveredKnown === 0
              ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
              : 'bg-muted text-muted-foreground'
          "
        >
          已覆盖 {{ stats.coveredKnown }} / {{ stats.knownTotal }} 机房
        </span>
        <span
          v-if="stats.uncoveredKnown > 0"
          class="inline-flex items-center gap-1 rounded-full bg-amber-500/15 px-2 py-0.5 text-[11px] font-medium text-amber-700 dark:text-amber-300"
        >
          <AlertTriangle class="size-3" />
          {{ stats.uncoveredKnown }} 间暂无人值守
        </span>
        <ChevronUp v-if="expanded" class="size-3.5 text-muted-foreground" />
        <ChevronDown v-else class="size-3.5 text-muted-foreground" />
      </button>

      <div class="flex items-center gap-1.5">
        <Button
          variant="ghost"
          size="sm"
          class="h-7 text-xs text-destructive hover:text-destructive"
          :disabled="volunteers.length === 0 || clearing"
          @click="handleClearAll"
        >
          <Loader2 v-if="clearing" class="mr-1 size-3 animate-spin" />
          <Trash2 v-else class="mr-1 size-3" />
          一键清空全部绑定
        </Button>
      </div>
    </div>

    <div v-if="expanded" class="mt-2.5 space-y-3">
      <!-- 群指令说明 -->
      <p class="rounded-md bg-muted/40 px-2.5 py-1.5 text-[11px] text-muted-foreground">
        志愿者赛前在 QQ 群发房号（如 <code class="rounded bg-background px-1 font-mono text-foreground">242</code> 或
        <code class="rounded bg-background px-1 font-mono text-foreground">我在 242</code>、<code class="rounded bg-background px-1 font-mono text-foreground">141 142</code>）即可自动绑定；同一房可绑多人，再发新房号默认换房，发
        <code class="rounded bg-background px-1 font-mono text-foreground">解绑</code> 退出。
      </p>

      <!-- 各机房值守卡片网格 -->
      <div
        v-if="roomGroups.length === 0"
        class="rounded-lg border border-dashed px-3 py-4 text-center text-xs text-muted-foreground"
      >
        <template v-if="sourceType === 'contest'">
          暂未检测到该平台比赛的关联机房或绑定记录；可前往「比赛管理 → 座位分配」关联机房，或在下方直接输入房号（如 242）添加志愿者。
        </template>
        <template v-else>
          暂未检测到已知机房或绑定记录；可先导入座位表，或在下方直接输入房号（如 242）添加志愿者。
        </template>
      </div>

      <div v-else class="grid grid-cols-1 gap-2 sm:grid-cols-2 lg:grid-cols-3">
        <div
          v-for="group in roomGroups"
          :key="group.room_key"
          class="flex flex-col justify-between gap-2 rounded-lg border p-2.5 text-xs transition-colors"
          :class="
            group.volunteers.length === 0
              ? 'border-amber-500/60 bg-amber-500/5'
              : 'border-border bg-background/60'
          "
        >
          <div class="flex items-center justify-between gap-2">
            <div class="flex min-w-0 items-center gap-1.5">
              <span class="truncate font-semibold">{{ group.room_key }}</span>
              <span
                v-if="!group.known"
                class="shrink-0 rounded bg-muted px-1.5 py-0.5 text-[10px] font-normal text-muted-foreground"
                title="该房号暂不在当前座位表的已知机房列表中"
              >
                未在座位表
              </span>
            </div>
            <button
              type="button"
              class="shrink-0 rounded px-1.5 py-0.5 text-[11px] text-muted-foreground hover:bg-accent hover:text-foreground"
              title="填入下方机房输入框"
              @click="prefillRoom(group.room_key)"
            >
              + 绑定
            </button>
          </div>

          <div v-if="group.volunteers.length === 0" class="flex items-center gap-1 text-[11px] font-medium text-amber-700 dark:text-amber-300">
            <AlertTriangle class="size-3.5 shrink-0" />
            <span>暂无人值守（新任务不 @ 人）</span>
          </div>

          <div v-else class="flex flex-wrap gap-1.5">
            <span
              v-for="v in group.volunteers"
              :key="v.id"
              class="inline-flex items-center gap-1 rounded-full border border-emerald-500/30 bg-emerald-500/10 py-0.5 pr-1 pl-2 text-[11px] font-medium text-emerald-800 dark:text-emerald-200"
            >
              <span>{{ formatVolunteerLabel(v) }}</span>
              <button
                type="button"
                class="inline-flex size-4 items-center justify-center rounded-full text-emerald-700/80 hover:bg-destructive/15 hover:text-destructive disabled:opacity-50 dark:text-emerald-300/80"
                :disabled="deletingId === v.id"
                :title="`移除 ${formatVolunteerLabel(v)}`"
                @click="handleDelete(v)"
              >
                <Loader2 v-if="deletingId === v.id" class="size-2.5 animate-spin" />
                <X v-else class="size-3" />
              </button>
            </span>
          </div>
        </div>
      </div>

      <!-- 管理员手动添加绑定表单 -->
      <form
        class="grid grid-cols-1 gap-2 rounded-lg border bg-muted/20 p-2.5 sm:grid-cols-12 sm:items-end"
        @submit.prevent="handleAdd"
      >
        <div class="space-y-1 sm:col-span-4">
          <label class="text-[11px] text-muted-foreground">机房（可选已有或输入房号，如 242）</label>
          <input
            v-model="roomInput"
            :list="datalistId"
            type="text"
            placeholder="选择机房或输入房号，如 242"
            class="flex h-8 w-full rounded-md border border-input bg-background px-2.5 text-xs shadow-xs outline-none placeholder:text-muted-foreground focus-visible:border-ring focus-visible:ring-[3px] focus-visible:ring-ring/50"
          />
          <datalist :id="datalistId">
            <option v-for="r in knownRooms" :key="r" :value="r" />
          </datalist>
        </div>

        <div class="space-y-1 sm:col-span-3">
          <label class="text-[11px] text-muted-foreground">志愿者昵称（可选）</label>
          <Input v-model="volunteerNameInput" placeholder="如 小王" class="h-8 text-xs" />
        </div>

        <div class="space-y-1 sm:col-span-3">
          <label class="text-[11px] text-muted-foreground">志愿者 QQ 号</label>
          <Input v-model="volunteerQqInput" placeholder="如 123456789" class="h-8 font-mono text-xs" />
        </div>

        <div class="sm:col-span-2">
          <Button type="submit" size="sm" class="h-8 w-full text-xs" :disabled="adding">
            <Loader2 v-if="adding" class="mr-1 size-3 animate-spin" />
            <Plus v-else class="mr-1 size-3.5" />
            添加绑定
          </Button>
        </div>
      </form>
    </div>
  </div>
</template>
