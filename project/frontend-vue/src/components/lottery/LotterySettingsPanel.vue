<script setup lang="ts">
// 抽奖设置面板（100% 消费主站语义令牌，亮暗主题统一；全部字段经 useLottery 持久化）
import { computed, ref, watch } from 'vue'
import { AlertTriangle, RefreshCw, Tag } from 'lucide-vue-next'

import { getContest, getLatestScoreboard, listContests } from '@/api/contests'
import { getForm, listRecords } from '@/api/registration'
import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import { Select } from '@/components/ui/select'
import { Switch } from '@/components/ui/switch'
import { Textarea } from '@/components/ui/textarea'
import type { LotteryContestLoadMode, LotterySource } from '@/composables/useLottery'
import {
  CONTEST_STATUS_LABELS,
  type Contest,
  type ContestListItem,
  type LatestScoreboardResponse,
  type ScoreboardRow,
} from '@/types/contest'
import type { RegistrationForm, RegistrationRecord } from '@/types/registration'
import type { FieldDef } from '@/types/templates'

const props = defineProps<{
  source: LotterySource
  contestId: string | null
  contestLoadMode: LotteryContestLoadMode
  nameField: string
  excludeStarred: boolean
  selectedGroup: string
  manualText: string
  prizeLabel: string
  allowRepeat: boolean
  disabled?: boolean
  loading?: boolean
}>()

const emit = defineEmits<{
  'update:source': [value: LotterySource]
  'update:contestId': [value: string | null]
  'update:contestLoadMode': [value: LotteryContestLoadMode]
  'update:nameField': [value: string]
  'update:excludeStarred': [value: boolean]
  'update:selectedGroup': [value: string]
  'update:manualText': [value: string]
  'update:prizeLabel': [value: string]
  'update:allowRepeat': [value: boolean]
  'update:names': [value: string[], opts?: { preserveResults?: boolean }]
}>()

const PRIZE_PRESETS = ['特等奖', '一等奖', '二等奖', '三等奖', '幸运奖']
const ALL_GROUPS_VALUE = '__ALL__'

// ─── 比赛列表 ──────────────────────────────────────────────────
const contests = ref<ContestListItem[]>([])
const contestsError = ref('')

let contestsReadyResolve!: () => void
const contestsReady = new Promise<void>((resolve) => {
  contestsReadyResolve = resolve
})

async function loadContests() {
  contestsError.value = ''
  try {
    contests.value = await listContests()
  } catch (err) {
    contestsError.value = (err as Error).message
  } finally {
    contestsReadyResolve()
  }
}
void loadContests()

const selectedContest = computed<ContestListItem | null>(() =>
  props.contestId ? contests.value.find((c) => String(c.id) === props.contestId) ?? null : null,
)

const contestOptions = computed(() =>
  contests.value.map((c) => ({
    value: String(c.id),
    label: `${c.name}（${CONTEST_STATUS_LABELS[c.status] ?? c.status}）`,
  })),
)

// ─── 比赛详情 / 报名表字段 / 榜单与报名数据 ─────────────────────
const contestDetail = ref<Contest | null>(null)
const currentForm = ref<RegistrationForm | null>(null)
const latestResponse = ref<LatestScoreboardResponse | null>(null)
const registrationRecords = ref<RegistrationRecord[]>([])
const registrationLoaded = ref(false)
const noOjForScoreboard = ref(false)
const dataLoading = ref(false)
const dataError = ref('')

let requestSeq = 0

const effectiveStatus = computed(() => selectedContest.value?.status ?? contestDetail.value?.status ?? null)
const isArchivedContest = computed(
  () => effectiveStatus.value === 'archived' || effectiveStatus.value === 'archiving',
)

function pickDefaultNameField(fields: FieldDef[]): string {
  if (!fields || fields.length === 0) return ''
  const byLabel = fields.find((f) => /姓名|名字|队员/.test(f.label))
  if (byLabel) return byLabel.key
  const byKey = fields.find((f) => {
    const k = f.key.toLowerCase()
    return k === 'name' || k === 'real_name' || k === 'realname' || k === 'student_name'
  })
  if (byKey) return byKey.key
  return fields[0].key
}

function hasSubmitted(row: ScoreboardRow): boolean {
  if (row.has_submitted === true) return true
  if ((row.submission_count ?? 0) > 0) return true
  return (row.problems ?? []).some((p) => (p.num_judged ?? 0) + (p.num_pending ?? 0) > 0)
}

function extractRowDisplayName(row: ScoreboardRow, field?: FieldDef): string {
  if (field && row.registration_data) {
    const byLabel = row.registration_data[field.label]
    if (byLabel != null && String(byLabel).trim()) return String(byLabel).trim()
    const byKey = row.registration_data[field.key]
    if (byKey != null && String(byKey).trim()) return String(byKey).trim()
  }
  return (row.team_name ?? '').trim()
}

function formatShortTime(iso: string | null | undefined): string {
  if (!iso) return ''
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (n: number) => String(n).padStart(2, '0')
  const now = new Date()
  const sameDay =
    d.getFullYear() === now.getFullYear() &&
    d.getMonth() === now.getMonth() &&
    d.getDate() === now.getDate()
  const hms = `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
  return sameDay ? hms : `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${hms}`
}

const allScoreboardRows = computed(() => latestResponse.value?.scoreboard?.rows ?? [])
const submittedRows = computed(() => allScoreboardRows.value.filter(hasSubmitted))
const zeroSubmitCount = computed(() => Math.max(0, allScoreboardRows.value.length - submittedRows.value.length))
const starredSubmittedCount = computed(() => submittedRows.value.filter((r) => Boolean(r.starred)).length)

const availableGroups = computed<string[]>(() => {
  const seen = new Set<string>()
  const out: string[] = []
  for (const r of submittedRows.value) {
    const g = (r.group ?? '').trim()
    if (g && !seen.has(g)) {
      seen.add(g)
      out.push(g)
    }
  }
  return out
})

const groupOptions = computed(() => [
  { value: ALL_GROUPS_VALUE, label: '全部组别' },
  ...availableGroups.value.map((g) => ({ value: g, label: g })),
])

const filteredScoreboardRows = computed(() =>
  submittedRows.value.filter((r) => {
    if (props.excludeStarred && r.starred) return false
    if (props.selectedGroup && (r.group ?? '').trim() !== props.selectedGroup) return false
    return true
  }),
)

const excludedStarredCount = computed(() =>
  props.excludeStarred
    ? submittedRows.value.filter((r) => {
        if (!r.starred) return false
        if (props.selectedGroup && (r.group ?? '').trim() !== props.selectedGroup) return false
        return true
      }).length
    : 0,
)

function formatScoreboardSourceLabel(source: string | null | undefined): string {
  const map: Record<string, string> = {
    oj_live: '实时最新',
    manual_refresh: '手动刷新',
    scoreboard_fetch: '榜单拉取',
    auto_refresh: '后台自动同步',
    live_tracker: '实时追踪同步',
    rollcall_sync: '滚榜同步',
    resolver_last_good: '滚榜缓存（上次成功）',
    resolver_draft: '滚榜缓存（草稿）',
    resolver_cache: '滚榜缓存',
    archived: '归档终榜',
  }
  return (source && map[source]) || '本地缓存'
}

const sourceMetaText = computed(() => {
  const resp = latestResponse.value
  if (!resp) return ''
  const t = formatShortTime(resp.fetched_at)
  if (resp.archived || resp.source === 'archived') {
    return t ? `归档终榜 · ${t}` : '归档终榜'
  }
  const srcLabel = formatScoreboardSourceLabel(resp.source)
  if (resp.stale_fallback) {
    const label = srcLabel === '本地缓存' ? '离线缓存' : `离线缓存（${srcLabel}）`
    return t ? `${label} · ${t}` : label
  }
  if (!resp.from_cache) {
    const label = resp.source === 'manual_refresh' ? '实时最新（手动刷新）' : '实时最新'
    return t ? `${label} · ${t}` : label
  }
  const label = srcLabel === '本地缓存' ? '本地缓存' : `本地缓存（${srcLabel}）`
  return t ? `${label} · ${t}` : label
})

const activeFieldDef = computed<FieldDef | undefined>(() => {
  const fields = currentForm.value?.fields ?? []
  if (fields.length === 0) return undefined
  return fields.find((f) => f.key === props.nameField) ?? fields[0]
})

function computePoolNames(overrideFieldKey?: string, overrideGroup?: string): string[] {
  const fields = currentForm.value?.fields ?? []
  const fieldKey = overrideFieldKey ?? props.nameField
  const field = fields.find((f) => f.key === fieldKey) ?? fields[0]

  if (props.contestLoadMode === 'scoreboard') {
    const effectiveGroup = overrideGroup !== undefined ? overrideGroup : props.selectedGroup
    const rows = submittedRows.value.filter((r) => {
      if (props.excludeStarred && r.starred) return false
      if (effectiveGroup && (r.group ?? '').trim() !== effectiveGroup) return false
      return true
    })
    return rows.map((r) => extractRowDisplayName(r, field)).filter(Boolean)
  }
  if (!field) return []
  return registrationRecords.value
    .map((rec) => {
      const val = rec.data?.[field.key] ?? rec.data?.[field.label] ?? ''
      return String(val).trim()
    })
    .filter(Boolean)
}

const loadedCount = computed(() => computePoolNames().length)

function syncPoolFromLoadedData(
  preserveResults: boolean,
  overrideFieldKey?: string,
  overrideGroup?: string,
) {
  if (props.disabled) return
  const names = computePoolNames(overrideFieldKey, overrideGroup)
  emit('update:names', names, { preserveResults })
}

async function resolveContestMeta(cid: number): Promise<{
  formId: number | null
  hasOj: boolean
  archived: boolean
}> {
  const item = contests.value.find((c) => c.id === cid) ?? null
  const archivedFromItem = item?.status === 'archived' || item?.status === 'archiving'
  const itemHasFormId = item?.form_id != null
  const itemKnowsOj =
    item != null &&
    (typeof item.has_oj === 'boolean' || 'oj_config_id' in item || 'oj_contest_id' in item)

  if (item && itemHasFormId && itemKnowsOj) {
    const hasOj =
      typeof item.has_oj === 'boolean'
        ? item.has_oj
        : Boolean(item.oj_config_id && item.oj_contest_id)
    return { formId: item.form_id ?? null, hasOj, archived: archivedFromItem }
  }

  try {
    const detail = await getContest(cid)
    contestDetail.value = detail
    return {
      formId: detail.form_id ?? item?.form_id ?? null,
      hasOj: Boolean(detail.oj_config_id && detail.oj_contest_id),
      archived: detail.status === 'archived' || detail.status === 'archiving',
    }
  } catch {
    return {
      formId: item?.form_id ?? null,
      hasOj: typeof item?.has_oj === 'boolean' ? item.has_oj : Boolean(item?.oj_config_id && item?.oj_contest_id),
      archived: archivedFromItem,
    }
  }
}

async function loadContestData(opts: { refresh: boolean; preserveResults: boolean }) {
  if (props.source !== 'contest' || !props.contestId) return
  const cid = Number(props.contestId)
  if (!Number.isFinite(cid) || cid <= 0) return

  const seq = ++requestSeq
  dataLoading.value = true
  dataError.value = ''
  noOjForScoreboard.value = false

  try {
    await contestsReady
    if (seq !== requestSeq) return

    const meta = await resolveContestMeta(cid)
    if (seq !== requestSeq) return

    const formPromise = meta.formId
      ? getForm(meta.formId).catch(() => null as RegistrationForm | null)
      : Promise.resolve<RegistrationForm | null>(null)

    if (props.contestLoadMode === 'scoreboard') {
      if (!meta.hasOj && !meta.archived) {
        const form = await formPromise
        if (seq !== requestSeq) return
        currentForm.value = form
        latestResponse.value = null
        registrationRecords.value = []
        registrationLoaded.value = false
        noOjForScoreboard.value = true
        if (!props.disabled) {
          emit('update:names', [], { preserveResults: opts.preserveResults })
        }
        return
      }

      const [sbResp, form] = await Promise.all([
        getLatestScoreboard(cid, opts.refresh),
        formPromise,
      ])
      if (seq !== requestSeq) return

      currentForm.value = form
      latestResponse.value = sbResp
      registrationRecords.value = []
      registrationLoaded.value = false

      let nextField = props.nameField
      if (form && form.fields.length > 0) {
        if (!nextField || !form.fields.some((f) => f.key === nextField)) {
          nextField = pickDefaultNameField(form.fields)
          emit('update:nameField', nextField)
        }
      }

      // 若之前选中的组别不在新榜单的组别列表中，自动复位为全部组别，并同步传入 '' 避免瞬间空数组闪烁
      let nextGroup = props.selectedGroup
      if (nextGroup && !availableGroups.value.includes(nextGroup)) {
        nextGroup = ''
        emit('update:selectedGroup', '')
      }

      syncPoolFromLoadedData(opts.preserveResults, nextField, nextGroup)
    } else {
      if (!meta.formId) {
        latestResponse.value = null
        currentForm.value = null
        registrationRecords.value = []
        registrationLoaded.value = false
        dataError.value = '该比赛未关联报名表'
        if (!props.disabled) {
          emit('update:names', [], { preserveResults: opts.preserveResults })
        }
        return
      }

      const [form, records] = await Promise.all([
        formPromise,
        listRecords(meta.formId),
      ])
      if (seq !== requestSeq) return

      currentForm.value = form
      latestResponse.value = null
      registrationRecords.value = records
      registrationLoaded.value = true

      let nextField = props.nameField
      if (form && form.fields.length > 0) {
        if (!nextField || !form.fields.some((f) => f.key === nextField)) {
          nextField = pickDefaultNameField(form.fields)
          emit('update:nameField', nextField)
        }
      }

      syncPoolFromLoadedData(opts.preserveResults, nextField)
    }
  } catch (err) {
    if (seq !== requestSeq) return
    dataError.value = (err as Error).message
    if (!opts.refresh && !opts.preserveResults && !props.disabled) {
      emit('update:names', [])
    }
  } finally {
    if (seq === requestSeq) {
      dataLoading.value = false
    }
  }
}

watch(
  () => [props.source, props.contestId, props.contestLoadMode] as const,
  ([source, contestId], oldVal) => {
    if (source !== 'contest' || !contestId) {
      requestSeq++
      contestDetail.value = null
      currentForm.value = null
      latestResponse.value = null
      registrationRecords.value = []
      registrationLoaded.value = false
      noOjForScoreboard.value = false
      dataError.value = ''
      dataLoading.value = false
      return
    }
    const switchedContest = oldVal !== undefined && oldVal[1] !== contestId
    if (switchedContest) {
      contestDetail.value = null
    }
    void loadContestData({ refresh: false, preserveResults: !switchedContest })
  },
  { immediate: true },
)

// 字段 / 打星 / 组别变化时直接基于已加载数据重算奖池，不重复请求网络
watch(
  () => [props.nameField, props.excludeStarred, props.selectedGroup] as const,
  () => {
    if (props.source !== 'contest' || !props.contestId || props.disabled) return
    if (props.contestLoadMode === 'scoreboard' && latestResponse.value) {
      syncPoolFromLoadedData(true)
    } else if (props.contestLoadMode === 'registration' && registrationLoaded.value) {
      syncPoolFromLoadedData(true)
    }
  },
)

function handleManualRefresh() {
  if (props.disabled || dataLoading.value || isArchivedContest.value) return
  void loadContestData({ refresh: true, preserveResults: true })
}

// ─── 手动名单 ──────────────────────────────────────────────────
watch(
  () => props.source,
  (source) => {
    if (source === 'manual' && props.manualText.trim()) {
      applyManual(props.manualText, true)
    }
  },
)

function applyManual(text: string, preserveResults = false) {
  if (props.disabled) return
  const names = text
    .split('\n')
    .map((l) => l.trim())
    .filter(Boolean)
  emit('update:names', names, { preserveResults })
}

function onManualInput(text: string) {
  emit('update:manualText', text)
  applyManual(text, true)
}
</script>

<template>
  <div class="space-y-5">
    <!-- 本轮奖项标签（可选） -->
    <div class="space-y-2">
      <Label class="flex items-center gap-1.5 text-xs font-medium text-muted-foreground">
        <Tag class="size-3.5" />
        当前奖项（可选）
      </Label>
      <Input
        :model-value="prizeLabel"
        placeholder="例如：一等奖、幸运奖..."
        class="h-8 text-sm"
        :disabled="disabled"
        @update:model-value="emit('update:prizeLabel', String($event))"
      />
      <div class="flex flex-wrap gap-1.5">
        <button
          v-for="p in PRIZE_PRESETS"
          :key="p"
          type="button"
          :disabled="disabled"
          class="rounded-sm border px-2 py-0.5 text-[11px] font-medium transition-colors disabled:pointer-events-none disabled:opacity-50"
          :class="
            prizeLabel === p
              ? 'border-primary bg-primary-muted text-primary'
              : 'border-border bg-muted/40 text-muted-foreground hover:bg-muted hover:text-foreground'
          "
          @click="emit('update:prizeLabel', prizeLabel === p ? '' : p)"
        >
          {{ p }}
        </button>
      </div>
    </div>

    <div class="h-px bg-border" />

    <!-- 名单来源 -->
    <div class="space-y-2">
      <Label class="text-xs font-medium text-muted-foreground">名单来源</Label>
      <Select
        :model-value="source"
        :disabled="disabled"
        :options="[
          { value: 'contest', label: '从比赛加载' },
          { value: 'manual', label: '手动输入' },
        ]"
        @update:model-value="emit('update:source', $event as LotterySource)"
      />
    </div>

    <!-- 从比赛加载 -->
    <div v-if="source === 'contest'" class="space-y-3">
      <div class="space-y-2">
        <Label class="text-xs font-medium text-muted-foreground">选择比赛</Label>
        <Select
          :model-value="contestId ?? ''"
          placeholder="选择比赛"
          :disabled="disabled"
          :options="contestOptions"
          @update:model-value="emit('update:contestId', $event || null)"
        />
        <p v-if="contestsError" class="text-xs text-destructive">比赛列表加载失败：{{ contestsError }}</p>
      </div>

      <!-- 数据范围分段切换 -->
      <div v-if="contestId" class="space-y-2">
        <Label class="text-xs font-medium text-muted-foreground">数据范围</Label>
        <div class="grid grid-cols-2 gap-1 rounded-md border border-border bg-muted/40 p-1">
          <button
            type="button"
            :disabled="disabled"
            class="rounded px-2 py-1.5 text-xs font-medium transition-colors disabled:pointer-events-none disabled:opacity-50"
            :class="
              contestLoadMode === 'scoreboard'
                ? 'bg-background text-foreground shadow-xs'
                : 'text-muted-foreground hover:text-foreground'
            "
            @click="emit('update:contestLoadMode', 'scoreboard')"
          >
            比赛榜单（有提交）
          </button>
          <button
            type="button"
            :disabled="disabled"
            class="rounded px-2 py-1.5 text-xs font-medium transition-colors disabled:pointer-events-none disabled:opacity-50"
            :class="
              contestLoadMode === 'registration'
                ? 'bg-background text-foreground shadow-xs'
                : 'text-muted-foreground hover:text-foreground'
            "
            @click="emit('update:contestLoadMode', 'registration')"
          >
            完整报名表
          </button>
        </div>
      </div>

      <!-- 未关联 OJ 提示 -->
      <div
        v-if="contestId && contestLoadMode === 'scoreboard' && noOjForScoreboard"
        class="space-y-2 rounded-md border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-800 dark:text-amber-300"
      >
        <p>该比赛未关联 OJ，暂无榜单数据，可切换为完整报名表加载。</p>
        <Button
          size="sm"
          variant="outline"
          class="h-7 w-full border-amber-500/50 bg-background text-xs text-foreground hover:bg-muted"
          :disabled="disabled"
          @click="emit('update:contestLoadMode', 'registration')"
        >
          切换为完整报名表
        </Button>
      </div>

      <!-- 展示字段选择（有报名表字段时展示） -->
      <div
        v-if="contestId && !noOjForScoreboard && currentForm && currentForm.fields.length > 0"
        class="space-y-2"
      >
        <Label class="text-xs font-medium text-muted-foreground">
          {{ contestLoadMode === 'scoreboard' ? '展示字段（无匹配回退队名）' : '姓名字段' }}
        </Label>
        <Select
          :model-value="activeFieldDef?.key ?? nameField"
          placeholder="选择字段"
          :disabled="disabled"
          :options="currentForm.fields.map((f) => ({ value: f.key, label: f.label }))"
          @update:model-value="emit('update:nameField', $event)"
        />
      </div>

      <!-- 比赛榜单模式：轻量筛选 + 手动刷新 -->
      <template v-if="contestId && contestLoadMode === 'scoreboard' && !noOjForScoreboard">
        <!-- 排除打星队 -->
        <div class="flex items-center justify-between gap-2 rounded-md border border-border/80 bg-muted/25 px-2.5 py-2">
          <label class="flex cursor-pointer items-center gap-2 text-xs text-foreground">
            <Checkbox
              :model-value="excludeStarred"
              :disabled="disabled"
              @update:model-value="(v: boolean | 'indeterminate') => emit('update:excludeStarred', v === true)"
            />
            <span>排除打星队</span>
          </label>
          <span class="text-[11px] text-muted-foreground">
            <template v-if="excludeStarred && excludedStarredCount > 0">
              已排除 {{ excludedStarredCount }} 支
            </template>
            <template v-else-if="starredSubmittedCount > 0">
              共 {{ starredSubmittedCount }} 支打星
            </template>
            <template v-else>
              无打星队
            </template>
          </span>
        </div>

        <!-- 按组别筛选（榜单存在非空 group 时展示） -->
        <div v-if="availableGroups.length > 0" class="space-y-1.5">
          <Label class="text-xs font-medium text-muted-foreground">按组别筛选</Label>
          <Select
            :model-value="selectedGroup || ALL_GROUPS_VALUE"
            :disabled="disabled"
            :options="groupOptions"
            @update:model-value="emit('update:selectedGroup', $event === ALL_GROUPS_VALUE ? '' : $event)"
          />
        </div>

        <!-- 刷新榜单按钮 -->
        <Button
          variant="outline"
          size="sm"
          class="h-8 w-full gap-1.5 text-xs"
          :disabled="disabled || dataLoading || isArchivedContest"
          :title="isArchivedContest ? '已归档比赛读取离线终榜，无需刷新' : '拉取最新榜单并更新奖池（保留已有中奖记录）'"
          @click="handleManualRefresh"
        >
          <RefreshCw :class="['size-3.5', dataLoading && 'animate-spin']" />
          {{ dataLoading ? '刷新榜单中...' : isArchivedContest ? '已归档终榜（无需刷新）' : '刷新榜单' }}
        </Button>

        <!-- 离线降级 / 警告提示条 -->
        <div
          v-if="latestResponse && (latestResponse.stale_fallback || latestResponse.warning)"
          class="flex items-start gap-2 rounded-md border border-amber-500/50 bg-amber-500/10 p-2.5 text-xs text-amber-800 dark:text-amber-300"
        >
          <AlertTriangle class="mt-0.5 size-3.5 shrink-0" />
          <div class="space-y-0.5">
            <p class="font-medium">
              {{ latestResponse.warning || 'OJ 暂时不可达，已自动降级使用离线缓存榜单' }}
            </p>
            <p v-if="latestResponse.fetched_at" class="text-[11px] opacity-85">
              快照时间：{{ formatShortTime(latestResponse.fetched_at) }}
            </p>
          </div>
        </div>
      </template>

      <!-- 状态反馈 -->
      <p v-if="dataLoading && !latestResponse" class="text-xs text-muted-foreground">加载名单中...</p>
      <p v-else-if="dataError" class="text-xs text-destructive">{{ dataError }}</p>
      <div
        v-else-if="contestId && contestLoadMode === 'scoreboard' && latestResponse && !noOjForScoreboard"
        class="space-y-1 rounded-md border border-border/70 bg-muted/30 px-2.5 py-2 text-xs"
      >
        <p class="font-medium text-foreground">
          已加载 {{ loadedCount }} 人（榜单共 {{ allScoreboardRows.length }} 队，过滤 0 提交 {{ zeroSubmitCount }} 队）
        </p>
        <p v-if="sourceMetaText" class="text-[11px] text-muted-foreground">
          来源：{{ sourceMetaText }}
        </p>
      </div>
      <p
        v-else-if="contestId && contestLoadMode === 'registration' && registrationLoaded && !loading"
        class="text-xs text-success"
      >
        已从完整报名表加载 {{ loadedCount }} 人
      </p>
    </div>

    <!-- 手动输入 -->
    <div v-else class="space-y-2">
      <Label class="text-xs font-medium text-muted-foreground">名单（每行一个）</Label>
      <Textarea
        :model-value="manualText"
        placeholder="张三&#10;李四&#10;王五"
        :rows="8"
        :disabled="disabled"
        class="resize-none text-sm"
        @update:model-value="onManualInput"
      />
    </div>

    <div class="h-px bg-border" />

    <!-- 允许重复 -->
    <div class="flex items-center justify-between py-1">
      <div class="space-y-0.5">
        <Label class="text-sm text-foreground">允许重复</Label>
        <p class="text-xs text-muted-foreground">关闭时已抽中不再出现</p>
      </div>
      <Switch
        :model-value="allowRepeat"
        :disabled="disabled"
        @update:model-value="emit('update:allowRepeat', Boolean($event))"
      />
    </div>
  </div>
</template>
