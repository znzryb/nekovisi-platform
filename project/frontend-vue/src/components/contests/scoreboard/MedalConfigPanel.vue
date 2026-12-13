<script setup lang="ts">
// 奖牌配置面板（05 §8.6 / scoreboard/MedalConfigPanel）：模式（百分比/名额）+ 全局或分组配置 + 统计
import { computed } from 'vue'
import { Trophy } from 'lucide-vue-next'

import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import type { GroupMedalConfig, MedalConfig } from '@/types/contest'

const props = defineProps<{
  medalConfig: MedalConfig
  isSaving: boolean
  medalStats: { gold: number; silver: number; bronze: number } | null
  contestGroups?: string[]
  starredGroups?: string[]
  explicitGlobal?: boolean
  readonly?: boolean
}>()

const starredGroupSet = computed(() => new Set(props.starredGroups ?? []))

const emit = defineEmits<{
  change: [config: MedalConfig]
  save: []
}>()

const DEFAULT_GROUP_CONFIG: GroupMedalConfig = {
  gold: 10,
  gold_max: 0,
  silver: 20,
  silver_max: 0,
  bronze: 30,
  bronze_max: 0,
}

const officialGroups = computed(() =>
  (props.contestGroups ?? []).filter((g) => g && !starredGroupSet.value.has(g)),
)

const hasOfficialGroups = computed(
  () => (props.contestGroups?.length ?? 0) > 0 && officialGroups.value.length > 0,
)

const hasConfiguredGroups = computed(
  () => Boolean(props.medalConfig.groups && Object.keys(props.medalConfig.groups).length > 0),
)

const hasGroups = computed(
  () => hasOfficialGroups.value && (hasConfiguredGroups.value || !props.explicitGlobal),
)

function setScope(scope: 'grouped' | 'global') {
  const base: MedalConfig = {
    mode: props.medalConfig.mode,
    gold: clampNonNegInt(props.medalConfig.gold),
    silver: clampNonNegInt(props.medalConfig.silver),
    bronze: clampNonNegInt(props.medalConfig.bronze),
  }
  if (scope === 'grouped' && hasOfficialGroups.value) {
    base.groups = buildCompleteGroups()
  }
  emit('change', base)
}

function clampNonNegInt(value: number): number {
  if (!Number.isFinite(value)) return 0
  return Math.max(0, Math.trunc(value))
}

function buildCompleteGroups(
  patch?: { groupName: string; field: keyof GroupMedalConfig; value: number },
): Record<string, GroupMedalConfig> {
  const existing = props.medalConfig.groups ?? {}
  const groups: Record<string, GroupMedalConfig> = {}
  for (const g of officialGroups.value) {
    const base = existing[g] ?? DEFAULT_GROUP_CONFIG
    groups[g] = {
      gold: clampNonNegInt(base.gold ?? DEFAULT_GROUP_CONFIG.gold),
      gold_max: clampNonNegInt(base.gold_max ?? DEFAULT_GROUP_CONFIG.gold_max),
      silver: clampNonNegInt(base.silver ?? DEFAULT_GROUP_CONFIG.silver),
      silver_max: clampNonNegInt(base.silver_max ?? DEFAULT_GROUP_CONFIG.silver_max),
      bronze: clampNonNegInt(base.bronze ?? DEFAULT_GROUP_CONFIG.bronze),
      bronze_max: clampNonNegInt(base.bronze_max ?? DEFAULT_GROUP_CONFIG.bronze_max),
    }
  }
  if (patch && officialGroups.value.includes(patch.groupName)) {
    groups[patch.groupName] = {
      ...(groups[patch.groupName] ?? DEFAULT_GROUP_CONFIG),
      [patch.field]: clampNonNegInt(patch.value),
    }
  }
  return groups
}

function setField<K extends keyof MedalConfig>(field: K, value: MedalConfig[K]) {
  const nextValue = typeof value === 'number' ? (clampNonNegInt(value) as MedalConfig[K]) : value
  const next: MedalConfig = {
    mode: props.medalConfig.mode,
    gold: clampNonNegInt(props.medalConfig.gold),
    silver: clampNonNegInt(props.medalConfig.silver),
    bronze: clampNonNegInt(props.medalConfig.bronze),
    [field]: nextValue,
  }
  if (hasGroups.value) {
    next.groups = buildCompleteGroups()
  }
  emit('change', next)
}

function setGroupField(groupName: string, field: keyof GroupMedalConfig, value: number) {
  if (starredGroupSet.value.has(groupName)) return
  emit('change', {
    mode: props.medalConfig.mode,
    gold: clampNonNegInt(props.medalConfig.gold),
    silver: clampNonNegInt(props.medalConfig.silver),
    bronze: clampNonNegInt(props.medalConfig.bronze),
    groups: buildCompleteGroups({ groupName, field, value }),
  })
}

function groupConfig(groupName: string): GroupMedalConfig {
  return props.medalConfig.groups?.[groupName] ?? DEFAULT_GROUP_CONFIG
}
</script>

<template>
  <div class="shrink-0 space-y-3 rounded-lg border bg-card p-4">
    <div class="flex items-center gap-2">
      <Trophy class="size-4 text-medal-gold" />
      <span class="text-sm font-semibold">奖牌配置</span>
    </div>

    <div class="flex flex-wrap items-end gap-4">
      <div class="space-y-1">
        <Label class="text-xs">模式</Label>
        <Select
          :model-value="medalConfig.mode"
          :disabled="readonly"
          class="h-8 w-28"
          :options="[
            { value: 'percent', label: '按百分比' },
            { value: 'count', label: '按人数' },
          ]"
          @update:model-value="(v: string) => setField('mode', v as 'percent' | 'count')"
        />
      </div>
      <div v-if="hasOfficialGroups" class="space-y-1">
        <Label class="text-xs">评奖范围</Label>
        <Select
          :model-value="hasGroups ? 'grouped' : 'global'"
          :disabled="readonly"
          class="h-8 w-32"
          :options="[
            { value: 'grouped', label: '按组独立评奖' },
            { value: 'global', label: '全场统一评奖' },
          ]"
          @update:model-value="(v: string) => setScope(v as 'grouped' | 'global')"
        />
      </div>
      <template v-if="!hasGroups">
        <div class="space-y-1">
          <Label class="text-xs">金奖{{ medalConfig.mode === 'percent' ? ' (%)' : ' (人)' }}</Label>
          <Input type="number" class="h-8 w-20" :disabled="readonly" :model-value="String(medalConfig.gold)" @update:model-value="(v: string) => setField('gold', Number(v))" />
        </div>
        <div class="space-y-1">
          <Label class="text-xs">银奖{{ medalConfig.mode === 'percent' ? ' (%)' : ' (人)' }}</Label>
          <Input type="number" class="h-8 w-20" :disabled="readonly" :model-value="String(medalConfig.silver)" @update:model-value="(v: string) => setField('silver', Number(v))" />
        </div>
        <div class="space-y-1">
          <Label class="text-xs">铜奖{{ medalConfig.mode === 'percent' ? ' (%)' : ' (人)' }}</Label>
          <Input type="number" class="h-8 w-20" :disabled="readonly" :model-value="String(medalConfig.bronze)" @update:model-value="(v: string) => setField('bronze', Number(v))" />
        </div>
      </template>
      <Button v-if="!readonly" size="sm" variant="secondary" :disabled="isSaving" @click="emit('save')">
        保存配置
      </Button>
      <span v-else class="text-xs text-muted-foreground">已归档，奖牌配置只读</span>
    </div>

    <!-- 分组配置表格 -->
    <div v-if="hasGroups" class="space-y-2">
      <p class="text-xs font-medium text-muted-foreground">分组奖牌配置</p>
      <div class="overflow-x-auto">
        <table class="w-full border-collapse text-xs">
          <thead>
            <tr class="border-b">
              <th scope="col" class="py-1.5 pr-3 text-left font-medium">组别</th>
              <th scope="col" class="px-1 py-1.5 text-center font-medium">金 {{ medalConfig.mode === 'percent' ? '%' : '人' }}</th>
              <th scope="col" class="px-1 py-1.5 text-center font-medium">金上限</th>
              <th scope="col" class="px-1 py-1.5 text-center font-medium">银 {{ medalConfig.mode === 'percent' ? '%' : '人' }}</th>
              <th scope="col" class="px-1 py-1.5 text-center font-medium">银上限</th>
              <th scope="col" class="px-1 py-1.5 text-center font-medium">铜 {{ medalConfig.mode === 'percent' ? '%' : '人' }}</th>
              <th scope="col" class="px-1 py-1.5 text-center font-medium">铜上限</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="group in contestGroups" :key="group" class="border-b last:border-0">
              <td class="whitespace-nowrap py-1.5 pr-3 font-medium">
                <span>{{ group }}</span>
                <span
                  v-if="starredGroupSet.has(group)"
                  class="ml-1.5 inline-flex items-center rounded border border-amber-500/40 bg-amber-500/15 px-1.5 py-0.5 text-[10px] font-medium text-amber-700 dark:text-amber-300"
                >
                  ★ 打星组
                </span>
              </td>
              <template v-if="starredGroupSet.has(group)">
                <td colspan="6" class="px-2 py-1.5 text-center text-muted-foreground">
                  打星组不计正式排名与奖牌（可在报名表「数据来源」中调整）
                </td>
              </template>
              <template v-else>
                <td class="px-1 py-1.5"><Input type="number" class="mx-auto h-7 w-16 text-xs" :disabled="readonly" :model-value="String(groupConfig(group).gold)" @update:model-value="(v: string) => setGroupField(group, 'gold', Number(v))" /></td>
                <td class="px-1 py-1.5"><Input type="number" class="mx-auto h-7 w-16 text-xs" :disabled="readonly" :model-value="String(groupConfig(group).gold_max)" @update:model-value="(v: string) => setGroupField(group, 'gold_max', Number(v))" /></td>
                <td class="px-1 py-1.5"><Input type="number" class="mx-auto h-7 w-16 text-xs" :disabled="readonly" :model-value="String(groupConfig(group).silver)" @update:model-value="(v: string) => setGroupField(group, 'silver', Number(v))" /></td>
                <td class="px-1 py-1.5"><Input type="number" class="mx-auto h-7 w-16 text-xs" :disabled="readonly" :model-value="String(groupConfig(group).silver_max)" @update:model-value="(v: string) => setGroupField(group, 'silver_max', Number(v))" /></td>
                <td class="px-1 py-1.5"><Input type="number" class="mx-auto h-7 w-16 text-xs" :disabled="readonly" :model-value="String(groupConfig(group).bronze)" @update:model-value="(v: string) => setGroupField(group, 'bronze', Number(v))" /></td>
                <td class="px-1 py-1.5"><Input type="number" class="mx-auto h-7 w-16 text-xs" :disabled="readonly" :model-value="String(groupConfig(group).bronze_max)" @update:model-value="(v: string) => setGroupField(group, 'bronze_max', Number(v))" /></td>
              </template>
            </tr>
          </tbody>
        </table>
      </div>
      <p class="text-xs text-muted-foreground">上限为 0 表示不限制数量</p>
    </div>

    <p v-if="medalConfig.mode === 'percent' && !hasGroups" class="text-xs text-muted-foreground">
      以有解题的队伍为基数，各奖级独立计算。金10%、银20%、铜30%表示总计60%获奖；0表示不发该奖。
    </p>
    <p v-if="medalConfig.mode === 'percent' && hasGroups" class="text-xs text-muted-foreground">
      各组以有解题的队伍为基数，各奖级使用独立名额或比例；0表示不发该奖，上限为0表示不限。
    </p>
    <p class="text-xs text-muted-foreground">奖牌配置只影响 ContestHelper 榜单展示、Excel 导出和本系统颁奖页。</p>
    <div v-if="medalStats" class="flex gap-4 text-xs">
      <span class="text-medal-gold">金奖 {{ medalStats.gold }} 人</span>
      <span class="text-medal-silver">银奖 {{ medalStats.silver }} 人</span>
      <span class="text-medal-bronze">铜奖 {{ medalStats.bronze }} 人</span>
    </div>
  </div>
</template>
