<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { Database, Disc3, Globe, Loader2, X } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import { listContests } from '@/api/contests'
import { createTrackerSession, type CreateTrackerSessionPayload } from '@/api/liveTracker'
import { listOjConfigs, ojProxyContests } from '@/api/oj'
import { listRollcallSlots, type RollcallSlotMeta } from '@/api/rollcall'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import type { ContestListItem } from '@/types/contest'
import type { CatchupMode, LiveTrackerSession, TrackerMode, TrackerSourceType } from '@/types/liveTracker'
import type { OjConfig, OjProxyContest } from '@/types/oj'

const props = defineProps<{
  open: boolean
  initialContestId?: number | null
}>()

const emit = defineEmits<{
  'update:open': [val: boolean]
  created: [session: LiveTrackerSession]
}>()

const sourceType = ref<TrackerSourceType>('contest')
const title = ref('')
const mode = ref<TrackerMode>('live')
const catchupMode = ref<CatchupMode>('new_only')
const autoRefreshEnabled = ref(true)
const autoRefreshIntervalSec = ref('10')

const slots = ref<RollcallSlotMeta[]>([])
const selectedSlot = ref<number | null>(null)

const contests = ref<ContestListItem[]>([])
const selectedContestId = ref<number | null>(null)

const ojConfigs = ref<OjConfig[]>([])
const selectedOjConfigId = ref<number | null>(null)
const ojContests = ref<OjProxyContest[]>([])
const selectedOjContestId = ref('')
const loadingOjContests = ref(false)

const loadingOptions = ref(false)
const submitting = ref(false)

const occupiedSlots = computed(() => slots.value.filter((s) => s.occupied))

function resetFormOnOpen() {
  title.value = ''
  sourceType.value = 'contest'
  mode.value = 'live'
  autoRefreshEnabled.value = true
  autoRefreshIntervalSec.value = '10'
  catchupMode.value = 'new_only'
}

async function loadOptions() {
  loadingOptions.value = true
  try {
    const [slotList, contestList, ojList] = await Promise.all([
      listRollcallSlots().catch(() => [] as RollcallSlotMeta[]),
      listContests().catch(() => [] as ContestListItem[]),
      listOjConfigs().catch(() => [] as OjConfig[]),
    ])
    slots.value = slotList
    contests.value = contestList
    ojConfigs.value = ojList

    if (props.initialContestId) {
      sourceType.value = 'contest'
      selectedContestId.value = props.initialContestId
      mode.value = 'live'
    } else if (contestList.length > 0) {
      const preferred = contestList.find((c) => c.has_oj) ?? contestList[0]
      selectedContestId.value = preferred.id
    } else {
      selectedContestId.value = null
    }

    if (occupiedSlots.value.length > 0 && selectedSlot.value == null) {
      selectedSlot.value = occupiedSlots.value[0].slot
    }
    const activeOj = ojList.find((o) => o.is_active) ?? ojList[0]
    if (activeOj && selectedOjConfigId.value == null) {
      selectedOjConfigId.value = activeOj.id
    }
  } finally {
    loadingOptions.value = false
  }
}

watch(
  () => props.open,
  (isOpen) => {
    if (isOpen) {
      resetFormOnOpen()
      void loadOptions()
    }
  },
)

watch(sourceType, (val) => {
  if (val === 'rollcall_slot') {
    mode.value = 'replay'
    autoRefreshEnabled.value = false
  } else {
    mode.value = 'live'
    autoRefreshEnabled.value = true
  }
  if (val === 'oj_direct' && selectedOjConfigId.value) {
    void loadOjContests(selectedOjConfigId.value)
  }
})

watch(selectedOjConfigId, (id) => {
  if (sourceType.value === 'oj_direct' && id) {
    void loadOjContests(id)
  }
})

async function loadOjContests(configId: number) {
  loadingOjContests.value = true
  ojContests.value = []
  try {
    ojContests.value = await ojProxyContests(configId)
    if (ojContests.value.length > 0 && !selectedOjContestId.value) {
      selectedOjContestId.value = String(ojContests.value[0].id)
    }
  } catch {
    /* 允许手动输入比赛 ID */
  } finally {
    loadingOjContests.value = false
  }
}

onMounted(() => {
  if (props.open) {
    resetFormOnOpen()
    void loadOptions()
  }
})

async function handleCreate() {
  const payload: CreateTrackerSessionPayload = {
    source_type: sourceType.value,
    title: title.value.trim() || undefined,
    mode: mode.value,
    catchup_mode: catchupMode.value,
    auto_refresh_enabled: mode.value === 'live' && autoRefreshEnabled.value,
    auto_refresh_interval_sec: Math.max(2, Math.min(60, Number(autoRefreshIntervalSec.value) || 10)),
  }

  if (sourceType.value === 'rollcall_slot') {
    if (!selectedSlot.value) {
      toast.error('请先选择一个已保存数据的滚榜槽位')
      return
    }
    payload.rollcall_slot = selectedSlot.value
  } else if (sourceType.value === 'contest') {
    if (!selectedContestId.value) {
      toast.error('请选择一个平台比赛')
      return
    }
    payload.contest_id = selectedContestId.value
  } else {
    if (!selectedOjConfigId.value || !selectedOjContestId.value.trim()) {
      toast.error('请选择 OJ 配置并填写/选择比赛 ID')
      return
    }
    payload.oj_config_id = selectedOjConfigId.value
    payload.oj_contest_id = selectedOjContestId.value.trim()
  }

  submitting.value = true
  try {
    const created = await createTrackerSession(payload)
    toast.success(`已创建追踪会话「${created.title}」（已套用 2026 新生赛规则预设）`)
    emit('created', created)
    emit('update:open', false)
  } catch (err) {
    toast.error(`创建失败：${(err as Error).message}`)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <Teleport to="body">
    <div
      v-if="open"
      class="fixed inset-0 z-50 flex items-center justify-center bg-foreground/40 p-4 backdrop-blur-[1px]"
      @click.self="emit('update:open', false)"
    >
      <div class="flex max-h-[90vh] w-full max-w-2xl flex-col overflow-hidden rounded-xl border bg-card shadow-2xl">
        <div class="flex items-center justify-between border-b px-5 py-3.5">
          <div>
            <h2 class="text-base font-semibold">新建实时榜单追踪 / 历史演练会话</h2>
            <p class="text-xs text-muted-foreground">
              默认自动套用「2026 新生赛预设」：首 A 金色字母气球（含打星）+ 每过 3 题棒棒糖（含打星）
            </p>
          </div>
          <Button variant="ghost" size="icon" class="size-8" @click="emit('update:open', false)">
            <X class="size-4" />
          </Button>
        </div>

        <div class="space-y-4 overflow-auto p-5">
          <!-- 数据源三选一 -->
          <div class="grid grid-cols-1 gap-2 sm:grid-cols-3">
            <button
              type="button"
              class="flex flex-col items-start gap-1 rounded-lg border p-3 text-left transition-colors"
              :class="
                sourceType === 'contest'
                  ? 'border-primary bg-primary/5 ring-1 ring-primary'
                  : 'hover:bg-accent/50'
              "
              @click="sourceType = 'contest'"
            >
              <div class="flex items-center gap-1.5 text-sm font-medium">
                <Database class="size-4 text-emerald-600" />
                平台比赛（带 2D 排座）
              </div>
              <span class="text-xs text-muted-foreground">自动关联机房、座号、2D 平面图高亮与组别</span>
            </button>

            <button
              type="button"
              class="flex flex-col items-start gap-1 rounded-lg border p-3 text-left transition-colors"
              :class="
                sourceType === 'rollcall_slot'
                  ? 'border-primary bg-primary/5 ring-1 ring-primary'
                  : 'hover:bg-accent/50'
              "
              @click="sourceType = 'rollcall_slot'"
            >
              <div class="flex items-center gap-1.5 text-sm font-medium">
                <Disc3 class="size-4 text-primary" />
                复用滚榜槽位
              </div>
              <span class="text-xs text-muted-foreground">直接载入历史赛（如金马槽位 1）拖动时间轴测试</span>
            </button>

            <button
              type="button"
              class="flex flex-col items-start gap-1 rounded-lg border p-3 text-left transition-colors"
              :class="
                sourceType === 'oj_direct'
                  ? 'border-primary bg-primary/5 ring-1 ring-primary'
                  : 'hover:bg-accent/50'
              "
              @click="sourceType = 'oj_direct'"
            >
              <div class="flex items-center gap-1.5 text-sm font-medium">
                <Globe class="size-4 text-blue-600" />
                OJ 直连 DOMjudge
              </div>
              <span class="text-xs text-muted-foreground">直连任意 DOMjudge 比赛实时拉取或回放</span>
            </button>
          </div>

          <div v-if="loadingOptions" class="flex items-center gap-2 py-4 text-xs text-muted-foreground">
            <Loader2 class="size-4 animate-spin" />
            正在读取可用槽位与比赛列表...
          </div>

          <!-- 平台比赛选择 -->
          <div v-else-if="sourceType === 'contest'" class="space-y-2">
            <label class="text-xs font-medium text-muted-foreground">选择平台比赛</label>
            <div
              v-if="contests.length === 0"
              class="rounded-lg border border-dashed bg-muted/20 p-4 text-xs text-muted-foreground"
            >
              当前还没有平台比赛，请先前往「比赛管理」创建比赛，或切换其他数据源（复用滚榜槽位 / OJ 直连 DOMjudge）。
            </div>
            <select
              v-else
              v-model="selectedContestId"
              class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm"
            >
              <option v-for="c in contests" :key="c.id" :value="c.id">
                {{ c.name }}（{{ c.form_name || '报名表' }} · {{ c.registration_count }} 人{{ c.has_oj ? ' · 已绑定 OJ' : ' · 未绑定 OJ' }}）
              </option>
            </select>
          </div>

          <!-- 滚榜槽位选择 -->
          <div v-else-if="sourceType === 'rollcall_slot'" class="space-y-2">
            <label class="text-xs font-medium text-muted-foreground">选择已有滚榜离线槽位</label>
            <div v-if="occupiedSlots.length === 0" class="rounded-lg border border-dashed p-4 text-xs text-muted-foreground">
              当前没有已保存数据的滚榜槽位，请先到「功能 → 滚榜」拉取或导入比赛快照。
            </div>
            <div v-else class="grid grid-cols-1 gap-2 sm:grid-cols-2">
              <button
                v-for="s in occupiedSlots"
                :key="s.slot"
                type="button"
                class="flex flex-col items-start gap-1 rounded-lg border p-3 text-left transition-colors"
                :class="selectedSlot === s.slot ? 'border-primary bg-primary/5' : 'hover:bg-accent/40'"
                @click="selectedSlot = s.slot"
              >
                <div class="flex w-full items-center justify-between gap-2">
                  <span class="text-xs font-semibold text-primary">槽位 {{ s.slot }}</span>
                  <span class="text-[11px] text-muted-foreground">{{ s.team_count }} 队 · {{ s.problem_count }} 题</span>
                </div>
                <div class="line-clamp-1 text-sm font-medium">{{ s.contest_name || `槽位 ${s.slot}` }}</div>
              </button>
            </div>
          </div>

          <!-- OJ 直连 -->
          <div v-else class="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div class="space-y-1.5">
              <label class="text-xs font-medium text-muted-foreground">OJ 实例</label>
              <select
                v-model="selectedOjConfigId"
                class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm"
              >
                <option v-for="o in ojConfigs" :key="o.id" :value="o.id">
                  {{ o.name }}（{{ o.base_url }}）
                </option>
              </select>
            </div>
            <div class="space-y-1.5">
              <label class="text-xs font-medium text-muted-foreground">DOMjudge 比赛 ID</label>
              <div class="flex gap-1.5">
                <select
                  v-if="ojContests.length > 0"
                  v-model="selectedOjContestId"
                  class="h-9 w-full rounded-md border border-input bg-background px-3 text-sm"
                >
                  <option v-for="oc in ojContests" :key="String(oc.id)" :value="String(oc.id)">
                    {{ oc.formal_name || oc.name || oc.id }} ({{ oc.id }})
                  </option>
                </select>
                <Input v-else v-model="selectedOjContestId" placeholder="如 2026JinMa 或 cid" />
              </div>
              <p v-if="loadingOjContests" class="text-[11px] text-muted-foreground">正在拉取远端比赛列表...</p>
            </div>
          </div>

          <!-- 会话名称 + 模式 -->
          <div class="grid grid-cols-1 gap-3 border-t pt-4 sm:grid-cols-2">
            <div class="space-y-1.5">
              <label class="text-xs font-medium text-muted-foreground">会话名称（留空自动生成）</label>
              <Input v-model="title" placeholder="例如：2026 萌新正式赛 · 现场派发" />
            </div>
            <div class="space-y-1.5">
              <label class="text-xs font-medium text-muted-foreground">运行模式</label>
              <div class="flex gap-2">
                <Button
                  type="button"
                  size="sm"
                  :variant="mode === 'live' ? 'default' : 'outline'"
                  class="flex-1"
                  @click="mode = 'live'"
                >
                  实时追踪（落库/推群）
                </Button>
                <Button
                  type="button"
                  size="sm"
                  :variant="mode === 'replay' ? 'default' : 'outline'"
                  class="flex-1"
                  @click="mode = 'replay'"
                >
                  历史时间轴回放
                </Button>
              </div>
            </div>
          </div>

          <!-- 实时模式专有选项 -->
          <div v-if="mode === 'live'" class="grid grid-cols-1 gap-3 rounded-lg bg-muted/40 p-3 sm:grid-cols-2">
            <div class="space-y-1">
              <label class="text-xs font-medium">中途接入处理策略</label>
              <select
                v-model="catchupMode"
                class="h-8 w-full rounded-md border border-input bg-background px-2.5 text-xs"
              >
                <option value="all">补齐历史所有未发任务（开赛前开启推荐）</option>
                <option value="new_only">仅追踪接入后的新增 AC（赛中临时开启防重发）</option>
              </select>
            </div>
            <div class="flex items-center justify-between gap-2 pt-3 sm:pt-4">
              <label class="flex cursor-pointer items-center gap-2 text-xs">
                <input v-model="autoRefreshEnabled" type="checkbox" class="size-4 accent-primary" />
                <span>默认开启自动拉取（推荐）</span>
              </label>
              <div class="flex items-center gap-1 text-xs">
                <span>每</span>
                <Input v-model="autoRefreshIntervalSec" type="number" min="2" max="60" class="h-7 w-14 text-center text-xs" />
                <span>秒</span>
              </div>
            </div>
          </div>
        </div>

        <div class="flex items-center justify-end gap-2 border-t bg-muted/20 px-5 py-3">
          <Button variant="outline" size="sm" @click="emit('update:open', false)">取消</Button>
          <Button size="sm" :disabled="submitting" @click="handleCreate">
            <Loader2 v-if="submitting" class="mr-1.5 size-3.5 animate-spin" />
            创建并进入
          </Button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
