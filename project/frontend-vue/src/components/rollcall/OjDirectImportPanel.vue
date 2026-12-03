<script setup lang="ts">
/**
 * DOMjudge 直连拉取与多分组/奖牌/封榜规则配置面板：
 * - 模式 pull：选 OJ 实例 → 选 DOMjudge 比赛 → 自动探查时长/封榜（无封榜默认最后 60 分钟）/真实多分组 → 拉入指定槽位
 * - 模式 edit-offline：对已存入槽位且含 raw-feed 的快照，100% 离线调整分组角色/合并算奖组/奖牌配额/封榜时长并重算
 */
import { computed, onMounted, ref, watch } from 'vue'
import { toast } from 'vue-sonner'
import { Download, Loader2, RefreshCw, SlidersHorizontal, Sparkles, X } from 'lucide-vue-next'

import { listOjConfigs, ojProxyContests } from '@/api/oj'
import {
  inspectOjContest,
  pullOjContestToSlot,
  ROLLCALL_SLOT_COUNT,
  updateSlotRulesOffline,
  type GroupRole,
  type OjContestInspectResult,
  type OjGroupRule,
  type OjRawGroupInfo,
  type RollcallSlotMeta,
} from '@/api/rollcall'
import type { GroupMedalConfig, MedalConfig } from '@/types/contest'
import type { OjConfig, OjProxyContest } from '@/types/oj'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import { Input } from '@/components/ui/input'

export interface EditableGroupRow {
  id: string
  name: string
  sortorder: number
  hidden: boolean
  teamCount: number
  role: GroupRole
  mergeInto: string
}

const props = defineProps<{
  slots: RollcallSlotMeta[]
  selectedSlot: number
  initialOjConfigId?: number | null
  initialOjContestId?: string | null
  editingSlotMeta?: RollcallSlotMeta | null
}>()

const emit = defineEmits<{
  saved: [slot: number]
  close: []
}>()

const isOfflineEdit = computed(() => !!props.editingSlotMeta)

// OJ 选择与比赛列表
const ojConfigs = ref<OjConfig[]>([])
const selectedOjId = ref<string>('')
const ojContests = ref<OjProxyContest[]>([])
const loadingContests = ref(false)
const selectedContestId = ref<string>('')

// 探查结果
const inspecting = ref(false)
const inspectInfo = ref<OjContestInspectResult | null>(null)
const inspectError = ref('')

// 表单状态
const targetSlot = ref<number>(props.selectedSlot || 1)
const customTitle = ref('')
const freezeMinutes = ref<number>(60)
const groupRows = ref<EditableGroupRow[]>([])
const showZeroTeamGroups = ref(false)

// 奖牌规则配置
type MedalScope = 'grouped' | 'global' | 'none'
const medalScope = ref<MedalScope>('grouped')
const medalMode = ref<'percent' | 'count'>('percent')
const globalGold = ref(10)
const globalSilver = ref(20)
const globalBronze = ref(30)
const groupMedals = ref<Record<string, GroupMedalConfig>>({})

// 自动更新配置（pull 模式）
const autoRefreshEnabled = ref(true)
const autoRefreshIntervalSec = ref(30)

// 提交与覆盖确认
const submitting = ref(false)
const confirmOverwriteSlot = ref<number | null>(null)

const INTERVAL_OPTIONS = [
  { value: 15, label: '每 15 秒' },
  { value: 30, label: '每 30 秒（推荐）' },
  { value: 60, label: '每 60 秒' },
  { value: 300, label: '每 5 分钟' },
]

function defaultGroupMedal(): GroupMedalConfig {
  return { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 }
}

/** 当前正式角色产出的有效算奖组名（合并去重） */
const effectiveAwardGroups = computed<string[]>(() => {
  const set = new Set<string>()
  for (const r of groupRows.value) {
    if (r.role !== 'official') continue
    const name = r.mergeInto.trim() || r.name
    if (name) set.add(name)
  }
  return Array.from(set)
})

const visibleGroupRows = computed(() => {
  if (showZeroTeamGroups.value) return groupRows.value
  const nonEmpty = groupRows.value.filter((g) => g.teamCount > 0 || g.role !== 'exclude')
  return nonEmpty.length > 0 ? nonEmpty : groupRows.value
})

const hiddenZeroCount = computed(() =>
  groupRows.value.length - visibleGroupRows.value.length,
)

const targetSlotMeta = computed(() =>
  props.slots.find((s) => s.slot === targetSlot.value) ?? null,
)

watch(effectiveAwardGroups, (groups) => {
  const next = { ...groupMedals.value }
  for (const g of groups) {
    if (!next[g]) next[g] = defaultGroupMedal()
  }
  groupMedals.value = next
}, { immediate: true })

watch(() => props.selectedSlot, (s) => {
  if (!isOfflineEdit.value && s >= 1 && s <= ROLLCALL_SLOT_COUNT) {
    targetSlot.value = s
  }
})

// 离线编辑模式：从槽位 oj_binding 回填规则
watch(() => props.editingSlotMeta, (meta) => {
  confirmOverwriteSlot.value = null
  if (!meta) return
  targetSlot.value = meta.slot
  customTitle.value = meta.contest_name ?? ''
  const b = meta.oj_binding
  freezeMinutes.value = meta.freeze_minutes ?? b?.freeze_minutes ?? 60
  const rawGroups = b?.raw_groups ?? []
  const savedRules = b?.group_rules ?? []
  const ruleById = new Map(savedRules.map((r) => [r.id, r]))
  const ruleByName = new Map(savedRules.map((r) => [r.name, r]))

  if (rawGroups.length > 0) {
    groupRows.value = rawGroups.map((g) => {
      const m = ruleById.get(g.id) ?? ruleByName.get(g.name)
      return {
        id: g.id,
        name: g.name,
        sortorder: g.sortorder,
        hidden: g.hidden,
        teamCount: g.team_count,
        role: m?.role ?? g.default_role,
        mergeInto: m?.merge_into ?? '',
      }
    })
  } else {
    groupRows.value = savedRules.map((r) => ({
      id: r.id,
      name: r.name,
      sortorder: 0,
      hidden: false,
      teamCount: 0,
      role: r.role,
      mergeInto: r.merge_into ?? '',
    }))
  }

  const mc = b?.medal_config
  if (!mc) {
    medalScope.value = 'none'
  } else if (mc.groups && Object.keys(mc.groups).length > 0) {
    medalScope.value = 'grouped'
    medalMode.value = mc.mode === 'count' ? 'count' : 'percent'
    groupMedals.value = { ...mc.groups }
  } else {
    medalScope.value = 'global'
    medalMode.value = mc.mode === 'count' ? 'count' : 'percent'
    globalGold.value = mc.gold ?? 10
    globalSilver.value = mc.silver ?? 20
    globalBronze.value = mc.bronze ?? 30
  }
}, { immediate: true })

async function loadOjList() {
  try {
    ojConfigs.value = await listOjConfigs()
    if (props.initialOjConfigId) {
      selectedOjId.value = String(props.initialOjConfigId)
    } else {
      const active = ojConfigs.value.find((c) => c.is_active) ?? ojConfigs.value[0]
      if (active) selectedOjId.value = String(active.id)
    }
  } catch {
    ojConfigs.value = []
  }
}

async function loadOjContests() {
  const id = Number(selectedOjId.value)
  if (!id) {
    ojContests.value = []
    return
  }
  loadingContests.value = true
  inspectError.value = ''
  try {
    const list = await ojProxyContests(id)
    ojContests.value = list
    if (props.initialOjContestId && list.some((c) => String(c.id) === String(props.initialOjContestId))) {
      selectedContestId.value = String(props.initialOjContestId)
    } else if (!selectedContestId.value || !list.some((c) => String(c.id) === selectedContestId.value)) {
      selectedContestId.value = list[0]?.id != null ? String(list[0].id) : ''
    }
  } catch (e) {
    ojContests.value = []
    inspectError.value = e instanceof Error ? e.message : '加载 DOMjudge 比赛列表失败'
  } finally {
    loadingContests.value = false
  }
}

async function runInspect() {
  const oid = Number(selectedOjId.value)
  const cid = selectedContestId.value
  if (!oid || !cid || isOfflineEdit.value) return
  inspecting.value = true
  inspectError.value = ''
  confirmOverwriteSlot.value = null
  try {
    const res = await inspectOjContest(oid, cid)
    inspectInfo.value = res
    customTitle.value = res.contest_name
    freezeMinutes.value = res.default_freeze_minutes
    groupRows.value = res.groups.map((g: OjRawGroupInfo) => ({
      id: g.id,
      name: g.name,
      sortorder: g.sortorder,
      hidden: g.hidden,
      teamCount: g.team_count,
      role: g.default_role,
      mergeInto: '',
    }))
    // 如果存在多个有队伍的正式组，默认选「分组独立算奖」，否则默认「全局统一算奖」
    const officialNonEmpty = groupRows.value.filter((g) => g.role === 'official' && g.teamCount > 0)
    medalScope.value = officialNonEmpty.length > 1 ? 'grouped' : 'global'
    const nextMedals: Record<string, GroupMedalConfig> = {}
    for (const g of officialNonEmpty) {
      nextMedals[g.name] = defaultGroupMedal()
    }
    groupMedals.value = nextMedals
  } catch (e) {
    inspectInfo.value = null
    inspectError.value = e instanceof Error ? e.message : '探查 DOMjudge 比赛失败'
  } finally {
    inspecting.value = false
  }
}

watch(selectedOjId, () => {
  if (!isOfflineEdit.value) void loadOjContests()
})

watch(selectedContestId, () => {
  if (!isOfflineEdit.value && selectedContestId.value) void runInspect()
})

watch(() => [props.initialOjConfigId, props.initialOjContestId], async ([oid, cid]) => {
  if (isOfflineEdit.value) return
  if (oid && String(oid) !== selectedOjId.value) {
    selectedOjId.value = String(oid)
  } else if (cid && String(cid) !== selectedContestId.value) {
    selectedContestId.value = String(cid)
  }
})

onMounted(() => {
  if (!isOfflineEdit.value) {
    void loadOjList()
  }
})

function setAllNonHiddenRole(role: GroupRole) {
  for (const r of groupRows.value) {
    if (!r.hidden) r.role = role
  }
}

function keepOnlySingleGroup(targetId: string) {
  for (const r of groupRows.value) {
    r.role = r.id === targetId ? 'official' : 'exclude'
  }
}

function updateGroupMedalField(groupName: string, field: keyof GroupMedalConfig, raw: string) {
  const num = Math.max(0, Number(raw) || 0)
  const cur = groupMedals.value[groupName] ?? defaultGroupMedal()
  groupMedals.value = {
    ...groupMedals.value,
    [groupName]: { ...cur, [field]: num },
  }
}

function buildMedalConfig(): MedalConfig | null {
  if (medalScope.value === 'none') return null
  if (medalScope.value === 'global' || effectiveAwardGroups.value.length === 0) {
    return {
      mode: medalMode.value,
      gold: Math.max(0, Number(globalGold.value) || 0),
      silver: Math.max(0, Number(globalSilver.value) || 0),
      bronze: Math.max(0, Number(globalBronze.value) || 0),
    }
  }
  const groups: Record<string, GroupMedalConfig> = {}
  for (const g of effectiveAwardGroups.value) {
    groups[g] = groupMedals.value[g] ?? defaultGroupMedal()
  }
  return {
    mode: medalMode.value,
    gold: globalGold.value,
    silver: globalSilver.value,
    bronze: globalBronze.value,
    groups,
  }
}

function buildGroupRules(): OjGroupRule[] {
  return groupRows.value.map((r) => ({
    id: r.id,
    name: r.name,
    role: r.role,
    merge_into: r.mergeInto.trim(),
  }))
}

async function handleSubmit() {
  if (isOfflineEdit.value && props.editingSlotMeta) {
    submitting.value = true
    try {
      const res = await updateSlotRulesOffline(props.editingSlotMeta.slot, {
        title: customTitle.value.trim() || undefined,
        freeze_minutes: Math.max(0, Number(freezeMinutes.value) || 0),
        group_rules: buildGroupRules(),
        medal_config: buildMedalConfig(),
      })
      toast.success(
        `槽位 ${res.slot.slot} 已离线重算：${res.slot.team_count} 队 / ${res.pending_count} 条封榜待揭晓`,
      )
      emit('saved', res.slot.slot)
    } catch (e) {
      toast.error(e instanceof Error ? e.message : '离线重算失败')
    } finally {
      submitting.value = false
    }
    return
  }

  const oid = Number(selectedOjId.value)
  const cid = selectedContestId.value
  if (!oid || !cid) {
    toast.error('请先选择 OJ 实例与 DOMjudge 比赛')
    return
  }

  const occupied = !!targetSlotMeta.value?.occupied
  if (occupied && confirmOverwriteSlot.value !== targetSlot.value) {
    confirmOverwriteSlot.value = targetSlot.value
    return
  }

  submitting.value = true
  try {
    const res = await pullOjContestToSlot({
      oj_config_id: oid,
      oj_contest_id: cid,
      slot: targetSlot.value,
      overwrite: occupied,
      title: customTitle.value.trim() || undefined,
      freeze_minutes: Math.max(0, Number(freezeMinutes.value) || 0),
      group_rules: buildGroupRules(),
      medal_config: buildMedalConfig(),
      auto_refresh_enabled: autoRefreshEnabled.value,
      auto_refresh_interval_sec: autoRefreshIntervalSec.value,
    })
    confirmOverwriteSlot.value = null
    const pendingNote = (res.pending_judgements ?? 0) > 0
      ? `（另有 ${res.pending_judgements} 条未判提交已暂跳过）` : ''
    toast.success(
      `已存入槽位 ${res.slot.slot}：${res.slot.team_count} 队 / ${res.slot.problem_count} 题 / ${res.pending_count} 步待揭晓${pendingNote}`,
    )
    emit('saved', res.slot.slot)
  } catch (e) {
    toast.error(e instanceof Error ? e.message : '拉取 DOMjudge 比赛失败')
  } finally {
    submitting.value = false
  }
}

function formatDuration(sec: number): string {
  const h = Math.floor(sec / 3600)
  const m = Math.floor((sec % 3600) / 60)
  return `${h} 小时 ${m} 分钟`
}
</script>

<template>
  <section class="rounded-lg border bg-card p-4 space-y-4">
    <div class="flex items-start justify-between gap-3">
      <div class="flex items-center gap-2">
        <SlidersHorizontal v-if="isOfflineEdit" class="size-4 text-primary" />
        <Download v-else class="size-4 text-primary" />
        <div>
          <h2 class="text-sm font-semibold">
            {{ isOfflineEdit ? `离线调整槽位 ${editingSlotMeta?.slot} 规则（不连 OJ，秒重算）` : '直接从 DOMjudge 已有比赛拉取滚榜' }}
          </h2>
          <p class="text-xs text-muted-foreground">
            {{
              isOfflineEdit
                ? '基于本地缓存的原始赛果重算分组角色、合并算奖组、奖牌配额与封榜时长，断网也能改。'
                : '无需先建本地报名表和比赛，直接选 DOMjudge 比赛并配好封榜/多分组/奖牌即可入槽离线滚榜。'
            }}
          </p>
        </div>
      </div>
      <Button variant="ghost" size="sm" class="h-7 px-2" @click="emit('close')">
        <X class="size-4" />
      </Button>
    </div>

    <!-- Step 1: 选择 OJ 与比赛（仅 pull 模式） -->
    <div v-if="!isOfflineEdit" class="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
      <label class="space-y-1">
        <span class="text-xs font-medium text-muted-foreground">OJ 实例</span>
        <select
          v-model="selectedOjId"
          class="h-9 w-full rounded-md border bg-background px-2.5 text-sm"
        >
          <option v-if="ojConfigs.length === 0" value="">暂无 OJ 配置</option>
          <option v-for="c in ojConfigs" :key="c.id" :value="String(c.id)">
            {{ c.name }}{{ c.is_active ? '（当前激活）' : '' }}
          </option>
        </select>
      </label>

      <label class="space-y-1 lg:col-span-2">
        <span class="flex items-center justify-between text-xs font-medium text-muted-foreground">
          <span>DOMjudge 比赛</span>
          <button
            type="button"
            class="inline-flex items-center gap-1 text-[11px] text-primary hover:underline"
            :disabled="loadingContests || inspecting"
            @click="loadOjContests"
          >
            <RefreshCw class="size-3" :class="{ 'animate-spin': loadingContests || inspecting }" />
            刷新列表
          </button>
        </span>
        <select
          v-model="selectedContestId"
          class="h-9 w-full rounded-md border bg-background px-2.5 text-sm"
          :disabled="loadingContests || ojContests.length === 0"
        >
          <option v-if="loadingContests" value="">加载比赛列表中…</option>
          <option v-else-if="ojContests.length === 0" value="">未找到比赛</option>
          <option v-for="c in ojContests" :key="String(c.id)" :value="String(c.id)">
            [{{ c.id }}] {{ c.name || c.formal_name }}
            {{ c.scoreboard_freeze_duration ? `（封榜 ${c.scoreboard_freeze_duration}）` : '（未设封榜 → 默认最后60分）' }}
          </option>
        </select>
      </label>
    </div>

    <p v-if="inspectError" class="rounded-md border border-destructive/40 bg-destructive/10 px-3 py-2 text-xs text-destructive">
      {{ inspectError }}
    </p>

    <div v-if="inspecting" class="flex items-center gap-2 py-4 text-xs text-muted-foreground">
      <Loader2 class="size-4 animate-spin" />
      正在探查 DOMjudge 比赛信息与真实分组…
    </div>

    <template v-else-if="isOfflineEdit || inspectInfo">
      <!-- 比赛摘要与封榜时长 -->
      <div class="grid gap-3 rounded-md border bg-muted/25 p-3 sm:grid-cols-2 lg:grid-cols-4">
        <label class="space-y-1 sm:col-span-2">
          <span class="text-xs font-medium text-muted-foreground">滚榜展示标题</span>
          <Input v-model="customTitle" class="h-8 text-sm" placeholder="比赛名称（可区分分槽子榜，如：校内组）" />
        </label>

        <label class="space-y-1">
          <span class="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
            封榜时长（分钟）
            <span
              v-if="inspectInfo"
              class="rounded px-1.5 py-0.5 text-[10px]"
              :class="inspectInfo.freeze_from_oj ? 'bg-emerald-500/15 text-emerald-600 dark:text-emerald-400' : 'bg-amber-500/15 text-amber-700 dark:text-amber-300'"
            >
              {{ inspectInfo.freeze_from_oj ? '来自 OJ' : '无封榜默认60分' }}
            </span>
          </span>
          <Input
            type="number"
            min="0"
            class="h-8 text-sm font-mono"
            :model-value="String(freezeMinutes)"
            @update:model-value="(v: string) => { freezeMinutes = Math.max(0, Number(v) || 0) }"
          />
        </label>

        <div class="flex flex-col justify-end text-xs text-muted-foreground">
          <template v-if="inspectInfo">
            <span>时长：{{ formatDuration(inspectInfo.duration_sec) }}</span>
            <span>共 {{ inspectInfo.team_count }} 队 · {{ inspectInfo.problem_count }} 题</span>
          </template>
          <template v-else-if="editingSlotMeta">
            <span>填 0 表示不封榜；大于 0 表示最后 N 分钟封榜</span>
          </template>
        </div>
      </div>

      <!-- 多分组角色与合并算奖组 -->
      <div v-if="groupRows.length > 0" class="space-y-2">
        <div class="flex flex-wrap items-center justify-between gap-2">
          <div>
            <h3 class="text-xs font-semibold">多分组治理（角色与合并算奖组）</h3>
            <p class="text-[11px] text-muted-foreground">
              「排除」的组不进本槽榜单（适合把不同组分别存到不同槽位）；填相同的「合并算奖组」名可把多个原组合并到同一套奖牌（如把本校新生 + 外校新生合并为「大学组」）。
            </p>
          </div>
          <div class="flex flex-wrap items-center gap-1.5">
            <Button variant="outline" size="sm" class="h-7 px-2 text-xs" @click="setAllNonHiddenRole('official')">
              非隐藏全设正式
            </Button>
            <Button
              v-if="hiddenZeroCount > 0 || showZeroTeamGroups"
              variant="ghost"
              size="sm"
              class="h-7 px-2 text-xs"
              @click="showZeroTeamGroups = !showZeroTeamGroups"
            >
              {{ showZeroTeamGroups ? '隐藏空/系统组' : `展开其余 ${hiddenZeroCount} 个空/系统组` }}
            </Button>
          </div>
        </div>

        <div class="overflow-x-auto rounded-md border">
          <table class="w-full border-collapse text-xs">
            <thead>
              <tr class="border-b bg-muted/40 text-left">
                <th class="px-2.5 py-1.5 font-medium">DOMjudge 原组别</th>
                <th class="px-2 py-1.5 text-center font-medium">队数</th>
                <th class="px-2 py-1.5 font-medium">角色</th>
                <th class="px-2 py-1.5 font-medium">合并到算奖组（选填）</th>
                <th class="px-2 py-1.5 text-right font-medium">分槽快捷</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="g in visibleGroupRows"
                :key="g.id"
                class="border-b last:border-0"
                :class="g.role === 'exclude' ? 'opacity-55' : ''"
              >
                <td class="px-2.5 py-1.5">
                  <span class="font-medium">{{ g.name }}</span>
                  <span v-if="g.hidden" class="ml-1 rounded bg-muted px-1 py-0.5 text-[10px] text-muted-foreground">hidden</span>
                  <span v-else-if="g.sortorder > 0" class="ml-1 rounded bg-amber-500/15 px-1 py-0.5 text-[10px] text-amber-700 dark:text-amber-300">sort={{ g.sortorder }}</span>
                </td>
                <td class="px-2 py-1.5 text-center font-mono">{{ g.teamCount }}</td>
                <td class="px-2 py-1.5">
                  <select
                    v-model="g.role"
                    class="h-7 rounded border bg-background px-1.5 text-xs"
                  >
                    <option value="official">正式（排名+算奖）</option>
                    <option value="starred">★ 打星（不占名次）</option>
                    <option value="exclude">排除（不进本槽）</option>
                  </select>
                </td>
                <td class="px-2 py-1.5">
                  <Input
                    v-model="g.mergeInto"
                    :disabled="g.role === 'exclude'"
                    class="h-7 text-xs"
                    :placeholder="`留空沿用「${g.name}」`"
                  />
                </td>
                <td class="px-2 py-1.5 text-right">
                  <button
                    type="button"
                    class="text-[11px] text-primary hover:underline"
                    title="只保留该组为正式，其余全部排除（适合单独存一个分槽）"
                    @click="keepOnlySingleGroup(g.id)"
                  >
                    仅留此组
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <!-- 奖牌配置 -->
      <div class="space-y-2.5 rounded-md border p-3">
        <div class="flex flex-wrap items-center gap-3">
          <span class="text-xs font-semibold">奖牌算奖方式</span>
          <select
            v-model="medalScope"
            class="h-7 rounded border bg-background px-2 text-xs"
          >
            <option value="grouped">按算奖组分别算奖（推荐）</option>
            <option value="global">全场正式队统一算奖</option>
            <option value="none">不算奖牌（仅滚排名与一血）</option>
          </select>
          <select
            v-if="medalScope !== 'none'"
            v-model="medalMode"
            class="h-7 rounded border bg-background px-2 text-xs"
          >
            <option value="percent">按有题队百分比 (%)</option>
            <option value="count">按固定人数</option>
          </select>
        </div>

        <div v-if="medalScope === 'global'" class="flex flex-wrap items-center gap-3 text-xs">
          <label class="flex items-center gap-1.5">
            金 {{ medalMode === 'percent' ? '%' : '人' }}
            <Input type="number" min="0" class="h-7 w-16 text-xs" :model-value="String(globalGold)" @update:model-value="(v: string) => { globalGold = Math.max(0, Number(v) || 0) }" />
          </label>
          <label class="flex items-center gap-1.5">
            银 {{ medalMode === 'percent' ? '%' : '人' }}
            <Input type="number" min="0" class="h-7 w-16 text-xs" :model-value="String(globalSilver)" @update:model-value="(v: string) => { globalSilver = Math.max(0, Number(v) || 0) }" />
          </label>
          <label class="flex items-center gap-1.5">
            铜 {{ medalMode === 'percent' ? '%' : '人' }}
            <Input type="number" min="0" class="h-7 w-16 text-xs" :model-value="String(globalBronze)" @update:model-value="(v: string) => { globalBronze = Math.max(0, Number(v) || 0) }" />
          </label>
          <span class="text-[11px] text-muted-foreground">（0 表示不发该奖）</span>
        </div>

        <div v-else-if="medalScope === 'grouped' && effectiveAwardGroups.length > 0" class="overflow-x-auto">
          <table class="w-full border-collapse text-xs">
            <thead>
              <tr class="border-b text-muted-foreground">
                <th class="py-1 pr-2 text-left font-medium">算奖组</th>
                <th class="px-1 py-1 text-center font-medium">金{{ medalMode === 'percent' ? '%' : '人' }}</th>
                <th class="px-1 py-1 text-center font-medium">金上限</th>
                <th class="px-1 py-1 text-center font-medium">银{{ medalMode === 'percent' ? '%' : '人' }}</th>
                <th class="px-1 py-1 text-center font-medium">银上限</th>
                <th class="px-1 py-1 text-center font-medium">铜{{ medalMode === 'percent' ? '%' : '人' }}</th>
                <th class="px-1 py-1 text-center font-medium">铜上限</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="ag in effectiveAwardGroups" :key="ag" class="border-b last:border-0">
                <td class="whitespace-nowrap py-1 pr-2 font-medium">{{ ag }}</td>
                <td class="px-1 py-1"><Input type="number" min="0" class="mx-auto h-7 w-14 text-xs" :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).gold)" @update:model-value="(v: string) => updateGroupMedalField(ag, 'gold', v)" /></td>
                <td class="px-1 py-1"><Input type="number" min="0" class="mx-auto h-7 w-14 text-xs" :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).gold_max)" @update:model-value="(v: string) => updateGroupMedalField(ag, 'gold_max', v)" /></td>
                <td class="px-1 py-1"><Input type="number" min="0" class="mx-auto h-7 w-14 text-xs" :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).silver)" @update:model-value="(v: string) => updateGroupMedalField(ag, 'silver', v)" /></td>
                <td class="px-1 py-1"><Input type="number" min="0" class="mx-auto h-7 w-14 text-xs" :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).silver_max)" @update:model-value="(v: string) => updateGroupMedalField(ag, 'silver_max', v)" /></td>
                <td class="px-1 py-1"><Input type="number" min="0" class="mx-auto h-7 w-14 text-xs" :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).bronze)" @update:model-value="(v: string) => updateGroupMedalField(ag, 'bronze', v)" /></td>
                <td class="px-1 py-1"><Input type="number" min="0" class="mx-auto h-7 w-14 text-xs" :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).bronze_max)" @update:model-value="(v: string) => updateGroupMedalField(ag, 'bronze_max', v)" /></td>
              </tr>
            </tbody>
          </table>
          <p class="mt-1 text-[11px] text-muted-foreground">0 表示不发该奖，上限 0 表示不限；打星组自动不占名次与奖牌。</p>
        </div>
      </div>

      <!-- 目标槽位与自动更新（pull 模式） -->
      <div v-if="!isOfflineEdit" class="flex flex-wrap items-center justify-between gap-3 rounded-md border bg-muted/20 p-3">
        <div class="flex flex-wrap items-center gap-4">
          <label class="flex items-center gap-2 text-xs">
            <span class="font-medium">存入槽位</span>
            <select
              v-model.number="targetSlot"
              class="h-8 rounded border bg-background px-2 text-xs"
              @change="confirmOverwriteSlot = null"
            >
              <option v-for="n in ROLLCALL_SLOT_COUNT" :key="n" :value="n">
                槽位 {{ n }}{{ slots[n - 1]?.occupied ? `（已存：${slots[n - 1]?.contest_name ?? '有数据'}）` : '（空）' }}
              </option>
            </select>
          </label>

          <label class="flex items-center gap-2 text-xs">
            <Checkbox
              :model-value="autoRefreshEnabled"
              @update:model-value="(v: any) => { autoRefreshEnabled = !!v }"
            />
            <span>后台静默自动更新（失败不弹窗、不关停、保留离线快照）</span>
          </label>

          <select
            v-if="autoRefreshEnabled"
            v-model.number="autoRefreshIntervalSec"
            class="h-8 rounded border bg-background px-2 text-xs"
          >
            <option v-for="opt in INTERVAL_OPTIONS" :key="opt.value" :value="opt.value">
              {{ opt.label }}
            </option>
          </select>
        </div>

        <div class="flex items-center gap-2">
          <span
            v-if="confirmOverwriteSlot === targetSlot"
            class="text-xs font-medium text-amber-600 dark:text-amber-400"
          >
            ⚠ 槽位 {{ targetSlot }} 已有「{{ targetSlotMeta?.contest_name }}」，再点一次确认覆盖
          </span>
          <Button size="sm" :disabled="submitting" @click="handleSubmit">
            <Loader2 v-if="submitting" class="mr-1.5 size-3.5 animate-spin" />
            <Sparkles v-else class="mr-1.5 size-3.5" />
            {{ confirmOverwriteSlot === targetSlot ? `确认覆盖槽位 ${targetSlot}` : `拉取并存入槽位 ${targetSlot}` }}
          </Button>
        </div>
      </div>

      <!-- 离线重算提交栏 -->
      <div v-else class="flex items-center justify-end gap-2">
        <Button variant="outline" size="sm" @click="emit('close')">取消</Button>
        <Button size="sm" :disabled="submitting" @click="handleSubmit">
          <Loader2 v-if="submitting" class="mr-1.5 size-3.5 animate-spin" />
          应用规则并离线重算槽位 {{ editingSlotMeta?.slot }}
        </Button>
      </div>
    </template>
  </section>
</template>
