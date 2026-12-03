<script setup lang="ts">
/**
 * 滚榜快照面板（比赛详情 → 榜单）。
 *
 * 为什么放在这里而不是滚榜设置页：拉数据这件事需要完整的比赛上下文
 * （这场比赛封榜时长多少、队伍数、题数、现在是什么状态），这些在比赛详情
 * 里都是现成的；滚榜设置页只该回答「播哪一份」。两边各留一个入口会让操作员
 * 不知道该去哪一页。
 *
 * 与 ICPC Resolver 桌面应用**并存**而非替代：那个是给裁判现场手动点空格用的
 * 官方工具，这份快照是给投屏滚榜内核用的离线数据。两者互不依赖。
 */
import { computed, onMounted, ref } from 'vue'
import { Database, Loader2 } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { listRollcallSlots, snapshotRollcall, type RollcallSlotMeta } from '@/api/rollcall'
import type { Contest } from '@/types/contest'
import { Button } from '@/components/ui/button'

const props = defineProps<{ contest: Contest }>()

const slots = ref<RollcallSlotMeta[]>([])
/** 正在写入的槽位号（null = 空闲）。用于逐按钮的 loading 与禁用。 */
const savingSlot = ref<number | null>(null)
/** 等待二次确认的槽位：非 null 时，再点一次就是覆盖 */
const pendingOverwrite = ref<number | null>(null)
/** 因存在未判题的赛内提交而受阻的槽位与错误详情：提供现场一键「忽略未判提交应急存入」 */
const pendingRetry = ref<{ slot: number; overwrite: boolean; message: string } | null>(null)
const loading = ref(false)

const SLOT_COUNT = 8

/** 这场比赛已经存在哪几个槽位 —— 决定按钮上写「存入」还是「覆盖」 */
const mine = computed(() => slots.value.filter(s => s.contest_id === props.contest.id))
/** 存着**别的**比赛数据的槽位：点它就是覆盖别人的快照，必须区别对待 */
const foreign = computed(() =>
  slots.value.filter(s => s.occupied && s.contest_id !== props.contest.id))
const foreignSlots = computed(() => new Set(foreign.value.map(s => s.slot)))

async function loadSlots(silent = false) {
  if (!silent) loading.value = true
  try {
    slots.value = await listRollcallSlots()
  } catch (e) {
    // 列表拉不到不该挡住主流程：按钮仍可点，报错在点击时再报
    if (!silent) toast.error(`槽位状态读取失败：${e instanceof Error ? e.message : String(e)}`)
  } finally {
    loading.value = false
  }
}

onMounted(() => { void loadSlots() })

/** 这场比赛没封榜期时先说清楚：存出来的数据滚榜只能扫榜，不会有揭晓步骤 */
const hasFreeze = computed(() => {
  const f = props.contest.freeze_duration
  return !!f && f.trim() !== '' && !/^0+(:0+)*$/.test(f.trim())
})

async function save(slot: number, allowPending = false, forceOverwrite?: boolean) {
  savingSlot.value = slot
  const overwrite = forceOverwrite ?? (pendingOverwrite.value === slot)
  try {
    const r = await snapshotRollcall(props.contest.id, slot, overwrite, allowPending)
    toast.success(
      `已存入槽位 ${slot}：${r.slot.team_count} 队 / ${r.slot.problem_count} 题，`
      + `${r.pending_count} 条待揭晓`,
    )
    if (r.warnings.length) toast.warning(r.warnings.join('；'))
    pendingOverwrite.value = null
    pendingRetry.value = null
    await loadSlots(true)
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    // 409 = 槽位已占用。转成「再点一次即覆盖」，而不是弹原生 confirm
    // （部分内嵌浏览器禁用了 window.confirm，会静默返回 false）。
    if (msg.includes('占用')) {
      pendingOverwrite.value = slot
      pendingRetry.value = null
      const owner = slots.value[slot - 1]?.contest_name ?? '其他比赛'
      toast.warning(`槽位 ${slot} 已被「${owner}」占用。再点一次即覆盖（原快照会丢失）。`)
    } else if (!allowPending && (msg.includes('尚未判题') || msg.includes('未判题'))) {
      pendingRetry.value = { slot, overwrite, message: msg }
      toast.error(msg)
    } else {
      toast.error(msg)
    }
  } finally {
    savingSlot.value = null
  }
}

function label(n: number): string {
  const s = slots.value[n - 1]
  if (s?.occupied) {
    const same = s.contest_id === props.contest.id
    return same ? `覆盖槽位 ${n}（本场）` : `覆盖槽位 ${n}（${s.contest_name ?? '其他比赛'}）`
  }
  return `存入槽位 ${n}`
}
</script>

<template>
  <div class="shrink-0 space-y-2.5 rounded-lg border bg-card p-4">
    <div class="flex items-center gap-2">
      <Database class="size-4 text-info" />
      <span class="text-sm font-semibold">滚榜快照</span>
      <span class="text-xs text-muted-foreground">（拉取本场数据存进滚榜槽位）</span>
      <Button
        v-if="loading"
        variant="ghost"
        size="sm"
        class="ml-auto h-7"
        :disabled="true"
      >
        <Loader2 class="mr-1.5 size-3.5 animate-spin" />读取中
      </Button>
    </div>

    <div class="flex flex-wrap gap-2">
      <Button
        v-for="n in SLOT_COUNT"
        :key="n"
        variant="outline"
        size="sm"
        :disabled="savingSlot !== null"
        :class="pendingOverwrite === n
          ? 'border-destructive bg-destructive/10 text-destructive hover:bg-destructive/15'
          : (foreignSlots.has(n) ? 'border-amber-500/60 text-amber-600 dark:text-amber-400' : '')"
        @click="save(n)"
      >
        <Loader2 v-if="savingSlot === n" class="mr-1.5 size-3.5 animate-spin" />
        {{ savingSlot === n ? '存入中…' : label(n) }}
      </Button>
    </div>

    <!-- 覆盖别人数据的槽位单独提示：按钮变琥珀色只是「注意」，
         这行红字才说清「谁的快照会被顶掉」，点之前必须看得见。 -->
    <p v-if="foreignSlots.size" class="text-xs text-amber-600 dark:text-amber-400">
      注意：槽位
      <span v-for="(s, i) in foreign" :key="s.slot">
        {{ i > 0 ? '、' : '' }}{{ s.slot }}（{{ s.contest_name ?? '其他比赛' }}，{{ s.team_count }} 队）
      </span>
      存的是别的比赛，覆盖会丢失原快照。
    </p>

    <p v-if="pendingOverwrite !== null" class="text-xs font-medium text-destructive">
      ⚠ 再点一次「{{ label(pendingOverwrite) }}」即覆盖槽位 {{ pendingOverwrite }}，原快照不可恢复。
    </p>

    <div
      v-if="pendingRetry"
      class="flex flex-wrap items-center justify-between gap-2 rounded-md border border-amber-500/50 bg-amber-500/10 px-3 py-2 text-xs text-amber-700 dark:text-amber-300"
    >
      <span>{{ pendingRetry.message }}</span>
      <Button
        variant="outline"
        size="sm"
        class="h-7 shrink-0 border-amber-500/60 text-xs"
        :disabled="savingSlot !== null"
        @click="save(pendingRetry.slot, true, pendingRetry.overwrite)"
      >
        忽略未判提交并存入槽位 {{ pendingRetry.slot }}（应急）
      </Button>
    </div>

    <p v-if="mine.length" class="text-xs text-success">
      本场已存入：
      <span v-for="(s, i) in mine" :key="s.slot">
        {{ i > 0 ? '、' : '' }}槽位 {{ s.slot }}（{{ s.team_count }} 队 / {{ s.pending_count }} 步）
      </span>
    </p>

    <p v-if="!hasFreeze" class="text-xs text-amber-600 dark:text-amber-400">
      本场没设封榜时长，存出来的数据滚榜只能扫榜、不会有揭晓步骤
    </p>

    <p class="text-xs text-muted-foreground">
      快照存好后，滚榜设置页选这张卡就能播 —— 现场断网或 OJ 关掉都不影响。
    </p>
  </div>
</template>
