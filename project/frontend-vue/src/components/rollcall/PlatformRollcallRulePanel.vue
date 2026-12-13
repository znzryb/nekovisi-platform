<script setup lang="ts">
/**
 * 平台比赛滚榜现场临时规则微调面板（100% 离线重算）。
 *
 * 所有调整仅作用于当前平台比赛的滚榜快照，绝不修改「比赛管理」中的原配置，
 * 随时可一键恢复平台默认规则。
 */
import { computed, ref, watch } from 'vue'
import { toast } from 'vue-sonner'
import { Info, Loader2, RotateCcw, SlidersHorizontal, X } from 'lucide-vue-next'

import {
  resetPlatformRollcallRules,
  updatePlatformRollcallRules,
  type GroupRole,
  type OjGroupRule,
  type PlatformRollcallMeta,
} from '@/api/rollcall'
import type { GroupMedalConfig, MedalConfig } from '@/types/contest'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'

interface EditableGroupRow {
  id: string
  name: string
  hidden: boolean
  teamCount: number
  role: GroupRole
  mergeInto: string
}

const props = defineProps<{
  meta: PlatformRollcallMeta
}>()

const emit = defineEmits<{
  saved: [meta: PlatformRollcallMeta]
  close: []
}>()

const FREEZE_PRESETS = [
  { minutes: 0, label: '0 分钟（不封榜）' },
  { minutes: 30, label: '30 分钟' },
  { minutes: 60, label: '60 分钟' },
  { minutes: 90, label: '90 分钟' },
]

const customTitle = ref('')
const freezeMinutes = ref<number>(60)
const groupRows = ref<EditableGroupRow[]>([])
const showZeroTeamGroups = ref(false)

type MedalScope = 'grouped' | 'global' | 'none'
const medalScope = ref<MedalScope>('grouped')
const medalMode = ref<'percent' | 'count'>('percent')
const globalGold = ref(10)
const globalSilver = ref(20)
const globalBronze = ref(30)
const groupMedals = ref<Record<string, GroupMedalConfig>>({})

const submitting = ref(false)
const resetting = ref(false)

function defaultGroupMedal(): GroupMedalConfig {
  return { gold: 10, gold_max: 0, silver: 20, silver_max: 0, bronze: 30, bronze_max: 0 }
}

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

const hiddenZeroCount = computed(() => groupRows.value.length - visibleGroupRows.value.length)

const dirty = ref(false)
const pendingRemoteUpdate = ref(false)
let initializing = false
let lastLoadedContestId: number | null = null

watch(
  effectiveAwardGroups,
  (groups) => {
    let changed = false
    const next = { ...groupMedals.value }
    for (const g of groups) {
      if (!next[g]) {
        next[g] = defaultGroupMedal()
        changed = true
      }
    }
    if (changed) {
      const prevInit = initializing
      initializing = true
      try {
        groupMedals.value = next
      } finally {
        initializing = prevInit
      }
    }
  },
  { immediate: true, flush: 'sync' },
)

function initFromMeta(meta: PlatformRollcallMeta) {
  const override = meta.rule_override
  const defaults = meta.default_rule_summary

  customTitle.value = override?.title?.trim() || meta.contest_name || ''
  freezeMinutes.value =
    override?.freeze_minutes ??
    meta.freeze_minutes ??
    defaults?.freeze_minutes ??
    meta.default_freeze_minutes ??
    60

  const savedRules = override?.group_rules ?? []
  const ruleById = new Map(savedRules.map((r) => [r.id, r]))
  const ruleByName = new Map(savedRules.map((r) => [r.name, r]))

  const rawGroups = override?.raw_groups ?? []
  const defaultGroups = defaults?.groups ?? []

  if (rawGroups.length > 0) {
    groupRows.value = rawGroups.map((g) => {
      const m = ruleById.get(g.id) ?? ruleByName.get(g.name)
      return {
        id: g.id,
        name: g.name,
        hidden: g.hidden,
        teamCount: g.team_count,
        role: m?.role ?? g.default_role,
        mergeInto: m?.merge_into ?? '',
      }
    })
  } else if (defaultGroups.length > 0) {
    groupRows.value = defaultGroups.map((g) => {
      const m = ruleById.get(g.id) ?? ruleByName.get(g.name)
      const fallbackRole: GroupRole = g.role ?? (g.starred ? 'starred' : 'official')
      return {
        id: g.id,
        name: g.name,
        hidden: Boolean(g.hidden),
        teamCount: g.team_count,
        role: m?.role ?? fallbackRole,
        mergeInto: m?.merge_into ?? '',
      }
    })
  } else {
    groupRows.value = savedRules.map((r) => ({
      id: r.id,
      name: r.name,
      hidden: false,
      teamCount: 0,
      role: r.role,
      mergeInto: r.merge_into ?? '',
    }))
  }

  const mc = meta.has_rule_override
    ? (override?.medal_config ?? null)
    : (override?.medal_config ?? defaults?.medal_config ?? null)

  if (!mc) {
    medalScope.value = 'none'
    medalMode.value = 'percent'
    globalGold.value = 10
    globalSilver.value = 20
    globalBronze.value = 30
  } else if (mc.groups && Object.keys(mc.groups).length > 0) {
    medalScope.value = 'grouped'
    medalMode.value = mc.mode === 'count' ? 'count' : 'percent'
    globalGold.value = mc.gold ?? 10
    globalSilver.value = mc.silver ?? 20
    globalBronze.value = mc.bronze ?? 30
  } else {
    medalScope.value = 'global'
    medalMode.value = mc.mode === 'count' ? 'count' : 'percent'
    globalGold.value = mc.gold ?? 10
    globalSilver.value = mc.silver ?? 20
    globalBronze.value = mc.bronze ?? 30
  }
  const seededGroupMedals: Record<string, GroupMedalConfig> =
    mc?.groups && Object.keys(mc.groups).length > 0 ? { ...mc.groups } : {}
  for (const g of effectiveAwardGroups.value) {
    if (!seededGroupMedals[g]) seededGroupMedals[g] = defaultGroupMedal()
  }
  groupMedals.value = seededGroupMedals
}

function syncFormFromMeta(meta: PlatformRollcallMeta) {
  initializing = true
  try {
    initFromMeta(meta)
    dirty.value = false
    pendingRemoteUpdate.value = false
    lastLoadedContestId = meta.contest_id
  } finally {
    initializing = false
  }
}

// 追踪本地编辑脏态：使用 flush: 'sync' 确保 initializing 守卫与同步赋值原子对齐
watch(
  [customTitle, freezeMinutes, groupRows, medalScope, medalMode, globalGold, globalSilver, globalBronze, groupMedals],
  () => {
    if (!initializing) {
      dirty.value = true
    }
  },
  { deep: true, flush: 'sync' },
)

// 切换比赛总是重新回填；同一比赛后台版本更新时，仅在无未保存编辑时回填，否则保留编辑并温和提示
watch(
  () => `${props.meta.contest_id}:${props.meta.data_revision}:${props.meta.has_rule_override}`,
  () => {
    const contestChanged = lastLoadedContestId !== props.meta.contest_id
    if (contestChanged || !dirty.value) {
      syncFormFromMeta(props.meta)
    } else {
      pendingRemoteUpdate.value = true
    }
  },
  { immediate: true },
)

function setAllVisibleRole(role: GroupRole) {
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

function buildGroupRules(): OjGroupRule[] {
  return groupRows.value.map((r) => ({
    id: r.id,
    name: r.name,
    role: r.role,
    merge_into: r.mergeInto.trim(),
  }))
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
    gold: Math.max(0, Number(globalGold.value) || 0),
    silver: Math.max(0, Number(globalSilver.value) || 0),
    bronze: Math.max(0, Number(globalBronze.value) || 0),
    groups,
  }
}

async function handleApply() {
  submitting.value = true
  try {
    const res = await updatePlatformRollcallRules(props.meta.contest_id, {
      title: customTitle.value.trim(),
      freeze_minutes: Math.max(0, Number(freezeMinutes.value) || 0),
      group_rules: buildGroupRules(),
      medal_config: buildMedalConfig(),
    })
    dirty.value = false
    pendingRemoteUpdate.value = false
    toast.success(
      `已应用临时规则并离线重算：${res.meta.team_count} 队 / ${res.pending_count} 步待揭晓`,
    )
    emit('saved', res.meta)
  } catch (e) {
    toast.error(e instanceof Error ? e.message : '应用临时规则失败')
  } finally {
    submitting.value = false
  }
}

async function handleReset() {
  resetting.value = true
  try {
    const res = await resetPlatformRollcallRules(props.meta.contest_id)
    dirty.value = false
    pendingRemoteUpdate.value = false
    toast.success(
      `已恢复平台默认规则并离线重算：${res.meta.team_count} 队 / ${res.pending_count} 步待揭晓`,
    )
    emit('saved', res.meta)
  } catch (e) {
    toast.error(e instanceof Error ? e.message : '恢复平台默认规则失败')
  } finally {
    resetting.value = false
  }
}
</script>

<template>
  <section class="space-y-4 rounded-lg border border-primary/30 bg-card p-4 shadow-sm">
    <div class="flex items-start justify-between gap-3">
      <div class="flex items-start gap-2">
        <SlidersHorizontal class="mt-0.5 size-4 shrink-0 text-primary" />
        <div>
          <h2 class="text-sm font-semibold">
            平台比赛现场临时规则微调 · {{ meta.contest_name }}
          </h2>
          <p class="mt-0.5 text-xs text-muted-foreground">
            基于本地离线原始赛果即时重算封榜时长、分组角色与奖牌配额，断网也可随时调整。
          </p>
        </div>
      </div>
      <Button variant="ghost" size="sm" class="h-7 px-2" @click="emit('close')">
        <X class="size-4" />
      </Button>
    </div>

    <!-- 醒目隔离提示 -->
    <div class="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs text-amber-800 dark:text-amber-300">
      <Info class="mt-0.5 size-3.5 shrink-0" />
      <span>
        以下微调<strong>仅作用于本次滚榜快照，不修改「比赛管理」原配置</strong>；如需还原，随时可点击下方「恢复平台默认规则」。
      </span>
    </div>

    <div
      v-if="pendingRemoteUpdate"
      class="flex flex-wrap items-center justify-between gap-2 rounded-md border border-primary/40 bg-primary/10 px-3 py-2 text-xs"
    >
      <span>后台已静默同步到新版本快照，当前正在编辑的表单已保留未被覆盖。</span>
      <Button type="button" size="sm" variant="secondary" class="h-6 px-2 text-xs" @click="syncFormFromMeta(meta)">
        载入最新默认
      </Button>
    </div>

    <!-- 大屏标题与封榜时长 -->
    <div class="grid gap-3 rounded-md border bg-muted/25 p-3 sm:grid-cols-2">
      <label class="space-y-1">
        <span class="text-xs font-medium text-muted-foreground">自定义滚榜大屏标题</span>
        <Input
          v-model="customTitle"
          class="h-8 text-sm"
          placeholder="留空则沿用平台比赛名称"
        />
      </label>

      <div class="space-y-1.5">
        <div class="flex items-center justify-between gap-2">
          <span class="text-xs font-medium text-muted-foreground">封榜时长（分钟）</span>
          <span class="text-[11px] text-muted-foreground">
            平台默认：{{ meta.default_freeze_minutes }} 分钟
          </span>
        </div>
        <div class="flex flex-wrap items-center gap-1.5">
          <Input
            type="number"
            min="0"
            class="h-8 w-24 font-mono text-sm"
            :model-value="String(freezeMinutes)"
            @update:model-value="(v: string) => { freezeMinutes = Math.max(0, Number(v) || 0) }"
          />
          <Button
            v-for="preset in FREEZE_PRESETS"
            :key="preset.minutes"
            type="button"
            size="sm"
            :variant="freezeMinutes === preset.minutes ? 'default' : 'outline'"
            class="h-7 px-2 text-xs"
            @click="freezeMinutes = preset.minutes"
          >
            {{ preset.minutes === 0 ? '0（不封榜）' : `${preset.minutes}m` }}
          </Button>
        </div>
      </div>
    </div>

    <!-- 分组角色与合并算奖组 -->
    <div v-if="groupRows.length > 0" class="space-y-2">
      <div class="flex flex-wrap items-center justify-between gap-2">
        <div>
          <h3 class="text-xs font-semibold">分组角色与合并算奖组</h3>
          <p class="text-[11px] text-muted-foreground">
            可临时切换各组为「正式算奖 / 打星 / 排除」，或填写相同的「合并算奖组」名将多个组合并算奖。
          </p>
        </div>
        <div class="flex flex-wrap items-center gap-1.5">
          <Button variant="outline" size="sm" class="h-7 px-2 text-xs" @click="setAllVisibleRole('official')">
            全部设正式
          </Button>
          <Button
            v-if="hiddenZeroCount > 0 || showZeroTeamGroups"
            variant="ghost"
            size="sm"
            class="h-7 px-2 text-xs"
            @click="showZeroTeamGroups = !showZeroTeamGroups"
          >
            {{ showZeroTeamGroups ? '隐藏空组' : `展开其余 ${hiddenZeroCount} 个空组` }}
          </Button>
        </div>
      </div>

      <div class="overflow-x-auto rounded-md border">
        <table class="w-full border-collapse text-xs">
          <thead>
            <tr class="border-b bg-muted/40 text-left">
              <th class="px-2.5 py-1.5 font-medium">分组名称</th>
              <th class="px-2 py-1.5 text-center font-medium">队数</th>
              <th class="px-2 py-1.5 font-medium">角色</th>
              <th class="px-2 py-1.5 font-medium">合并到算奖组（选填）</th>
              <th class="px-2 py-1.5 text-right font-medium">快捷操作</th>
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
                <span
                  v-if="g.hidden"
                  class="ml-1 rounded bg-muted px-1 py-0.5 text-[10px] text-muted-foreground"
                >
                  隐藏组
                </span>
              </td>
              <td class="px-2 py-1.5 text-center font-mono">{{ g.teamCount }}</td>
              <td class="px-2 py-1.5">
                <select
                  v-model="g.role"
                  class="h-7 rounded border bg-background px-1.5 text-xs"
                >
                  <option value="official">正式算奖（排名+发牌）</option>
                  <option value="starred">★ 打星（不占名次）</option>
                  <option value="exclude">排除（不进本次滚榜）</option>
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
                  title="仅保留该组为正式算奖，其余组暂排除"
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

    <!-- 奖牌规则配置 -->
    <div class="space-y-2.5 rounded-md border p-3">
      <div class="flex flex-wrap items-center gap-3">
        <span class="text-xs font-semibold">奖牌规则</span>
        <select
          v-model="medalScope"
          class="h-7 rounded border bg-background px-2 text-xs"
        >
          <option value="grouped">分组算奖（各算奖组独立配额）</option>
          <option value="global">全场统一算奖</option>
          <option value="none">不发牌（仅滚排名与一血）</option>
        </select>
        <select
          v-if="medalScope !== 'none'"
          v-model="medalMode"
          class="h-7 rounded border bg-background px-2 text-xs"
        >
          <option value="percent">按有题队百分比 (%)</option>
          <option value="count">按固定名额（人/队）</option>
        </select>
      </div>

      <div v-if="medalScope === 'global'" class="flex flex-wrap items-center gap-3 text-xs">
        <label class="flex items-center gap-1.5">
          金 {{ medalMode === 'percent' ? '%' : '名额' }}
          <Input
            type="number"
            min="0"
            class="h-7 w-16 text-xs"
            :model-value="String(globalGold)"
            @update:model-value="(v: string) => { globalGold = Math.max(0, Number(v) || 0) }"
          />
        </label>
        <label class="flex items-center gap-1.5">
          银 {{ medalMode === 'percent' ? '%' : '名额' }}
          <Input
            type="number"
            min="0"
            class="h-7 w-16 text-xs"
            :model-value="String(globalSilver)"
            @update:model-value="(v: string) => { globalSilver = Math.max(0, Number(v) || 0) }"
          />
        </label>
        <label class="flex items-center gap-1.5">
          铜 {{ medalMode === 'percent' ? '%' : '名额' }}
          <Input
            type="number"
            min="0"
            class="h-7 w-16 text-xs"
            :model-value="String(globalBronze)"
            @update:model-value="(v: string) => { globalBronze = Math.max(0, Number(v) || 0) }"
          />
        </label>
        <span class="text-[11px] text-muted-foreground">（填 0 表示不发该奖）</span>
      </div>

      <div v-else-if="medalScope === 'grouped' && effectiveAwardGroups.length > 0" class="overflow-x-auto">
        <table class="w-full border-collapse text-xs">
          <thead>
            <tr class="border-b text-muted-foreground">
              <th class="py-1 pr-2 text-left font-medium">算奖组</th>
              <th class="px-1 py-1 text-center font-medium">金{{ medalMode === 'percent' ? '%' : '名额' }}</th>
              <th class="px-1 py-1 text-center font-medium">金上限</th>
              <th class="px-1 py-1 text-center font-medium">银{{ medalMode === 'percent' ? '%' : '名额' }}</th>
              <th class="px-1 py-1 text-center font-medium">银上限</th>
              <th class="px-1 py-1 text-center font-medium">铜{{ medalMode === 'percent' ? '%' : '名额' }}</th>
              <th class="px-1 py-1 text-center font-medium">铜上限</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="ag in effectiveAwardGroups" :key="ag" class="border-b last:border-0">
              <td class="whitespace-nowrap py-1 pr-2 font-medium">{{ ag }}</td>
              <td class="px-1 py-1">
                <Input
                  type="number"
                  min="0"
                  class="mx-auto h-7 w-14 text-xs"
                  :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).gold)"
                  @update:model-value="(v: string) => updateGroupMedalField(ag, 'gold', v)"
                />
              </td>
              <td class="px-1 py-1">
                <Input
                  type="number"
                  min="0"
                  class="mx-auto h-7 w-14 text-xs"
                  :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).gold_max)"
                  @update:model-value="(v: string) => updateGroupMedalField(ag, 'gold_max', v)"
                />
              </td>
              <td class="px-1 py-1">
                <Input
                  type="number"
                  min="0"
                  class="mx-auto h-7 w-14 text-xs"
                  :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).silver)"
                  @update:model-value="(v: string) => updateGroupMedalField(ag, 'silver', v)"
                />
              </td>
              <td class="px-1 py-1">
                <Input
                  type="number"
                  min="0"
                  class="mx-auto h-7 w-14 text-xs"
                  :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).silver_max)"
                  @update:model-value="(v: string) => updateGroupMedalField(ag, 'silver_max', v)"
                />
              </td>
              <td class="px-1 py-1">
                <Input
                  type="number"
                  min="0"
                  class="mx-auto h-7 w-14 text-xs"
                  :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).bronze)"
                  @update:model-value="(v: string) => updateGroupMedalField(ag, 'bronze', v)"
                />
              </td>
              <td class="px-1 py-1">
                <Input
                  type="number"
                  min="0"
                  class="mx-auto h-7 w-14 text-xs"
                  :model-value="String((groupMedals[ag] ?? defaultGroupMedal()).bronze_max)"
                  @update:model-value="(v: string) => updateGroupMedalField(ag, 'bronze_max', v)"
                />
              </td>
            </tr>
          </tbody>
        </table>
        <p class="mt-1 text-[11px] text-muted-foreground">
          0 表示不发该奖，上限 0 表示不限；打星组自动不占名次与奖牌。
        </p>
      </div>
      <p v-else-if="medalScope === 'grouped'" class="text-xs text-muted-foreground">
        当前没有可用的正式算奖组，请先在上方保留至少一个「正式算奖」分组，或改用「全场统一算奖」。
      </p>
    </div>

    <!-- 操作底栏 -->
    <div class="flex flex-wrap items-center justify-between gap-2 pt-1">
      <Button
        variant="outline"
        size="sm"
        :disabled="resetting || submitting || !meta.has_rule_override"
        :title="meta.has_rule_override ? '清除现场临时规则并恢复平台默认配置' : '当前已为平台默认规则'"
        @click="handleReset"
      >
        <Loader2 v-if="resetting" class="mr-1.5 size-3.5 animate-spin" />
        <RotateCcw v-else class="mr-1.5 size-3.5" />
        恢复平台默认规则
      </Button>

      <div class="flex items-center gap-2">
        <Button variant="outline" size="sm" @click="emit('close')">取消</Button>
        <Button size="sm" :disabled="submitting || resetting" @click="handleApply">
          <Loader2 v-if="submitting" class="mr-1.5 size-3.5 animate-spin" />
          应用临时规则（离线重算）
        </Button>
      </div>
    </div>
  </section>
</template>
