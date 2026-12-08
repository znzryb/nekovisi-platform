<script setup lang="ts">
// 组别-机房映射编辑器（05 §8.2）：组别 chips ↔ 机房多选，保存即生效
import { computed, onMounted, ref } from 'vue'
import { Pencil, Plus, Trash2 } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { updateGroupMappings } from '@/api/contests'
import { getForm, listForms } from '@/api/registration'
import { listRooms } from '@/api/rooms'
import { ConfirmDialog } from '@/components/common'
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
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import type { Contest, GroupRoomMapping } from '@/types/contest'

const props = defineProps<{
  contest: Contest
}>()

const emit = defineEmits<{
  updated: [contest?: Contest]
}>()

const rooms = ref<Awaited<ReturnType<typeof listRooms>>>([])
const sourceGroups = ref<Record<string, string>>({})
const starredGroups = ref<string[]>([])
const sourceCounts = ref<Record<string, number>>({})

const starredGroupSet = computed(() => new Set(starredGroups.value))

const editOpen = ref(false)
const editGroupName = ref('')
const editRoomIds = ref<number[]>([])
const isNew = ref(false)
const saving = ref(false)

const deleteTarget = ref<GroupRoomMapping | null>(null)
const deleteOpen = ref(false)

onMounted(async () => {
  try {
    const [r, forms] = await Promise.all([listRooms(), listForms()])
    rooms.value = r
    const form = forms.find((f) => f.id === props.contest.form_id) ?? (await getForm(props.contest.form_id).catch(() => null))
    if (form) {
      sourceGroups.value = form.source_groups ?? {}
      starredGroups.value = form.starred_groups ?? []
      sourceCounts.value = form.source_counts ?? {}
    }
  } catch {
    /* 选项加载失败时编辑器降级为只读展示 */
  }
})

const roomMap = computed(() => new Map(rooms.value.map((r) => [r.id, r])))
const contestRoomIds = computed(() => new Set(props.contest.room_ids ?? []))
const selectableRooms = computed(() => rooms.value.filter((r) => contestRoomIds.value.has(r.id)))

const availableGroups = computed(() => {
  const groups = new Set(Object.values(sourceGroups.value))
  return Array.from(groups).sort()
})

const groupCounts = computed(() => {
  const counts: Record<string, number> = {}
  for (const [source, group] of Object.entries(sourceGroups.value)) {
    counts[group] = (counts[group] ?? 0) + (sourceCounts.value[source] ?? 0)
  }
  return counts
})

const roomUsedByGroups = computed(() => {
  const map: Record<number, string[]> = {}
  for (const mapping of props.contest.group_mappings) {
    for (const rid of mapping.room_ids) {
      ;(map[rid] ??= []).push(mapping.group_name)
    }
  }
  return map
})

const selectedSeatsTotal = computed(() =>
  editRoomIds.value.reduce((sum, rid) => {
    const r = roomMap.value.get(rid)
    return sum + (r?.usable_count ?? r?.numbered_count ?? r?.seat_count ?? 0)
  }, 0),
)
const canModify = computed(() => props.contest.status === 'preparing' || props.contest.status === 'running')
const canDelete = computed(() => props.contest.status === 'preparing')

function openAdd() {
  editGroupName.value = ''
  editRoomIds.value = []
  isNew.value = true
  editOpen.value = true
}

function openEdit(mapping: GroupRoomMapping) {
  editGroupName.value = mapping.group_name
  editRoomIds.value = [...mapping.room_ids]
  isNew.value = false
  editOpen.value = true
}

function toggleRoom(roomId: number) {
  editRoomIds.value = editRoomIds.value.includes(roomId)
    ? editRoomIds.value.filter((id) => id !== roomId)
    : [...editRoomIds.value, roomId]
}

async function save() {
  if (!editGroupName.value.trim()) {
    toast.error('请选择组别')
    return
  }
  if (editRoomIds.value.length === 0) {
    toast.error('请至少选择一个机房')
    return
  }
  let newMappings: GroupRoomMapping[]
  if (isNew.value) {
    if (props.contest.group_mappings.some((m) => m.group_name === editGroupName.value.trim())) {
      toast.error('该组别已存在映射')
      return
    }
    newMappings = [...props.contest.group_mappings, { group_name: editGroupName.value.trim(), room_ids: editRoomIds.value }]
  } else {
    newMappings = props.contest.group_mappings.map((m) =>
      m.group_name === editGroupName.value ? { ...m, room_ids: editRoomIds.value } : m,
    )
  }
  saving.value = true
  try {
    const updated = await updateGroupMappings(props.contest.id, newMappings)
    toast.success(isNew.value ? '映射已添加' : '映射已更新')
    // 本地直接接管后端返回的最新 contest，并通知父级（避免父级异步 fetch 期间 UI 显示旧值）
    emit('updated', updated)
    editOpen.value = false
  } catch (err) {
    toast.error(`操作失败：${(err as Error).message}`)
  } finally {
    saving.value = false
  }
}

async function confirmDelete() {
  if (!deleteTarget.value) return
  saving.value = true
  try {
    const newMappings = props.contest.group_mappings.filter((m) => m.group_name !== deleteTarget.value!.group_name)
    const updated = await updateGroupMappings(props.contest.id, newMappings)
    toast.success('映射已删除')
    emit('updated', updated)
    deleteOpen.value = false
    deleteTarget.value = null
  } catch (err) {
    toast.error(`操作失败：${(err as Error).message}`)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <div class="space-y-3">
    <div class="flex items-center justify-between">
      <h3 class="text-sm font-semibold">组别-机房映射</h3>
      <Button variant="outline" size="sm" :disabled="!canModify" @click="openAdd">
        <Plus class="size-3" />
        添加映射
      </Button>
    </div>

    <div v-if="(contest.group_mappings ?? []).length > 0" class="overflow-hidden rounded-lg border bg-card">
      <table class="w-full text-[13px]">
        <thead class="bg-muted/80">
          <tr class="border-b">
            <th scope="col" class="px-3 py-2.5 text-left text-xs font-medium text-muted-foreground">组别</th>
            <th scope="col" class="px-3 py-2.5 text-left text-xs font-medium text-muted-foreground">分配机房</th>
            <th scope="col" class="w-24 px-3 py-2.5 text-right text-xs font-medium text-muted-foreground">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="mapping in contest.group_mappings" :key="mapping.group_name" class="border-b transition-colors duration-100 last:border-0 hover:bg-muted/40">
            <td class="px-3 py-2 font-medium">
              <span>{{ mapping.group_name }}</span>
              <span
                v-if="starredGroupSet.has(mapping.group_name)"
                class="ml-1.5 inline-flex items-center rounded border border-amber-500/40 bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300"
              >
                ★ 打星组
              </span>
            </td>
            <td class="px-3 py-2 text-muted-foreground">
              {{ mapping.room_ids.map((id) => roomMap.get(id)?.name ?? `#${id}`).join('、') }}
            </td>
            <td class="px-3 py-2">
              <div class="flex justify-end gap-1">
                <Button variant="ghost" size="icon" class="size-7" aria-label="编辑" :disabled="!canModify" @click="openEdit(mapping)">
                  <Pencil class="size-3.5" />
                </Button>
                <Button
                  variant="ghost"
                  size="icon"
                  class="size-7 text-destructive hover:text-destructive"
                  aria-label="删除"
                  :disabled="!canDelete"
                  @click="deleteTarget = mapping; deleteOpen = true"
                >
                  <Trash2 class="size-3.5" />
                </Button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else class="text-sm text-muted-foreground">
      暂无映射。添加映射后可按组别分配座位到指定机房。
    </p>

    <Dialog v-model:open="editOpen">
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{{ isNew ? '添加映射' : '编辑映射' }}</DialogTitle>
          <DialogDescription>指定该组别选手优先分配的机房列表。</DialogDescription>
        </DialogHeader>
        <div class="space-y-4 py-4">
          <div class="space-y-2">
            <Label>组别名称</Label>
            <Select
              v-if="isNew"
              v-model="editGroupName"
              placeholder="选择组别..."
              :options="
                availableGroups
                  .filter((g) => !contest.group_mappings.some((m) => m.group_name === g))
                  .map((g) => ({ value: g, label: `${g}（${groupCounts[g] ?? 0} 人）` }))
              "
            />
            <div v-else class="flex h-9 w-full items-center rounded-md border border-input bg-muted px-3 text-sm">
              {{ editGroupName }}
            </div>
            <p v-if="editGroupName" class="text-xs text-muted-foreground">
              该组别共 {{ groupCounts[editGroupName] ?? 0 }} 人
            </p>
            <p v-if="isNew && availableGroups.length === 0" class="text-xs text-muted-foreground">
              报名表未配置数据源组别，请先在报名管理中设置。
            </p>
          </div>
          <div class="space-y-2">
            <div class="flex items-center justify-between">
              <Label>选择机房</Label>
              <span v-if="editRoomIds.length > 0" class="text-xs text-muted-foreground">
                已选 {{ editRoomIds.length }} 个，共 {{ selectedSeatsTotal }} 座
              </span>
            </div>
            <div class="max-h-40 space-y-2 overflow-y-auto rounded-md border p-3">
              <p v-if="selectableRooms.length === 0" class="text-xs text-muted-foreground">
                本比赛暂未引用任何机房，请先在机房管理中把机房加入本比赛。
              </p>
              <div v-for="room in selectableRooms" :key="room.id" class="flex items-center gap-2">
                <Checkbox
                  :id="`mapping-room-${room.id}`"
                  :model-value="editRoomIds.includes(room.id)"
                  :disabled="room.assignable === false"
                  @update:model-value="toggleRoom(room.id)"
                />
                <label :for="`mapping-room-${room.id}`" class="flex-1 cursor-pointer text-sm">
                  {{ room.name }}（{{ room.usable_count ?? room.numbered_count ?? room.seat_count }} 可用座<template v-if="(room.disabled_count ?? 0) > 0">，含 {{ room.disabled_count }} 故障</template>）
                  <span v-if="room.assignable === false && room.assignable_issue" class="ml-1 text-xs text-amber-600 dark:text-amber-400">
                    · {{ assignableIssueLabel(room.assignable_issue) }}
                  </span>
                  <span v-if="(roomUsedByGroups[room.id] ?? []).filter((g) => g !== editGroupName).length > 0" class="ml-1 text-xs text-muted-foreground">
                    · 已分配给：{{ (roomUsedByGroups[room.id] ?? []).filter((g) => g !== editGroupName).join('、') }}
                  </span>
                </label>
              </div>
            </div>
          </div>
        </div>
        <DialogFooter>
          <Button variant="outline" @click="editOpen = false">取消</Button>
          <Button :disabled="saving" @click="save">保存</Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>

    <ConfirmDialog
      v-model:open="deleteOpen"
      title="删除映射"
      :description="`删除组别「${deleteTarget?.group_name}」的机房映射？`"
      warning="删除后该组别将不再分配到任何机房，且该组别已分配的座位与账号座位关联将被清空。"
      danger-level="danger"
      confirm-text="确认删除"
      :loading="saving"
      @confirm="confirmDelete"
    />
  </div>
</template>
