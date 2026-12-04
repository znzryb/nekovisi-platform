<script setup lang="ts">
import { computed, ref } from 'vue'
import { Crown, Search } from 'lucide-vue-next'

import { Input } from '@/components/ui/input'
import type { ComputedScoreboardRow } from '@/lib/liveTrackerEngine'
import type { TrackerProblemItem } from '@/types/liveTracker'

const props = defineProps<{
  problems: TrackerProblemItem[]
  rows: ComputedScoreboardRow[]
}>()

const search = ref('')
const groupFilter = ref('ALL')
const showStarred = ref(true)

const groups = computed(() => {
  const set = new Set<string>()
  for (const r of props.rows) {
    if (r.team.group) set.add(r.team.group)
  }
  return [...set]
})

const filteredRows = computed(() => {
  const q = search.value.trim().toLowerCase()
  return props.rows.filter((r) => {
    if (!showStarred.value && r.team.starred) return false
    if (groupFilter.value !== 'ALL' && (r.team.group || '') !== groupFilter.value) return false
    if (!q) return true
    return (
      r.team.name.toLowerCase().includes(q) ||
      (r.team.org || '').toLowerCase().includes(q) ||
      (r.team.location_text || '').toLowerCase().includes(q) ||
      (r.team.display_name || '').toLowerCase().includes(q)
    )
  })
})
</script>

<template>
  <div class="space-y-3">
    <div class="flex flex-wrap items-center justify-between gap-2">
      <div class="flex flex-wrap items-center gap-2">
        <div class="relative w-56">
          <Search class="pointer-events-none absolute left-2.5 top-2 size-3.5 text-muted-foreground" />
          <Input v-model="search" placeholder="搜索队名 / 学校 / 座号..." class="h-8 pl-8 text-xs" />
        </div>
        <select
          v-if="groups.length > 0"
          v-model="groupFilter"
          class="h-8 rounded-md border border-input bg-background px-2.5 text-xs"
        >
          <option value="ALL">全部组别 ({{ rows.length }})</option>
          <option v-for="g in groups" :key="g" :value="g">{{ g }}</option>
        </select>
        <label class="flex cursor-pointer items-center gap-1.5 text-xs text-muted-foreground">
          <input v-model="showStarred" type="checkbox" class="size-3.5 accent-primary" />
          <span>显示打星队</span>
        </label>
      </div>
      <span class="text-xs text-muted-foreground">共 {{ filteredRows.length }} 支队伍</span>
    </div>

    <div class="overflow-auto rounded-xl border bg-card">
      <table class="w-full border-collapse text-xs">
        <thead class="sticky top-0 z-10 border-b bg-muted/60 backdrop-blur">
          <tr>
            <th class="w-12 px-2 py-2.5 text-center font-semibold">#</th>
            <th class="min-w-44 px-3 py-2.5 text-left font-semibold">队伍 / 选手</th>
            <th class="min-w-28 px-2 py-2.5 text-left font-semibold">位置</th>
            <th class="w-20 px-2 py-2.5 text-center font-semibold">过题</th>
            <th class="w-16 px-2 py-2.5 text-center font-semibold">罚时</th>
            <th
              v-for="p in problems"
              :key="p.id"
              class="min-w-14 px-1.5 py-2 text-center font-semibold"
              :title="p.name"
            >
              <div class="flex flex-col items-center gap-0.5">
                <span>{{ p.label }}</span>
                <span class="h-1 w-6 rounded-full" :style="{ backgroundColor: p.color || '#94a3b8' }" />
              </div>
            </th>
          </tr>
        </thead>
        <tbody class="divide-y">
          <tr v-for="row in filteredRows" :key="row.team.id" class="hover:bg-muted/30">
            <td class="px-2 py-2 text-center font-mono font-semibold">
              <span v-if="row.team.starred" class="text-amber-600" title="打星队">*</span>
              <span v-else>{{ row.rank ?? '-' }}</span>
            </td>
            <td class="px-3 py-2">
              <div class="flex items-center gap-1.5 font-medium">
                <span class="truncate">{{ row.team.name }}</span>
                <span
                  v-if="row.team.starred"
                  class="shrink-0 rounded bg-amber-500/15 px-1 py-0.5 text-[10px] text-amber-700 dark:text-amber-300"
                >
                  打星
                </span>
              </div>
              <div class="flex items-center gap-1.5 text-[11px] text-muted-foreground">
                <span v-if="row.team.org" class="truncate">{{ row.team.org }}</span>
                <span v-if="row.team.group" class="rounded bg-muted px-1 py-0.2 text-[10px]">{{ row.team.group }}</span>
              </div>
            </td>
            <td class="px-2 py-2 font-mono text-[11px] text-muted-foreground">
              {{ row.team.location_text || '—' }}
            </td>
            <td class="px-2 py-2 text-center">
              <div class="font-mono text-sm font-bold">{{ row.num_solved }}</div>
              <div
                v-if="row.next_milestone_in != null && row.next_milestone_in === 1"
                class="text-[10px] font-medium text-pink-600 dark:text-pink-400"
              >
                差1题🍭
              </div>
            </td>
            <td class="px-2 py-2 text-center font-mono text-muted-foreground">{{ row.total_time }}</td>
            <td v-for="p in problems" :key="p.id" class="p-1 text-center">
              <div
                v-if="row.cells[p.id]?.solved"
                class="flex flex-col items-center justify-center rounded px-1 py-1 font-mono"
                :class="
                  row.cells[p.id].first_to_solve
                    ? 'bg-amber-500 text-white shadow-sm'
                    : 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                "
              >
                <div class="flex items-center gap-0.5 text-[11px] font-bold">
                  <Crown v-if="row.cells[p.id].first_to_solve" class="size-3" />
                  <span>+{{ row.cells[p.id].wrong_attempts > 0 ? row.cells[p.id].wrong_attempts : '' }}</span>
                </div>
                <span class="text-[10px] opacity-90">{{ row.cells[p.id].solve_time_min }}</span>
              </div>
              <div
                v-else-if="(row.cells[p.id]?.wrong_attempts ?? 0) > 0"
                class="rounded bg-destructive/10 py-1.5 font-mono text-[11px] text-destructive"
              >
                -{{ row.cells[p.id].wrong_attempts }}
              </div>
              <span v-else class="text-muted-foreground/30">·</span>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>
