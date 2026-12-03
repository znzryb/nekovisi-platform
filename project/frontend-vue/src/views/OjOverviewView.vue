<script setup lang="ts">
import { computed, h, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'

import { Building2, ExternalLink, Layers, ListOrdered, Radar, Shield, Trophy, Users } from 'lucide-vue-next'

import {
  ojProxyCategories,
  ojProxyContests,
  ojProxyOrganizations,
  ojProxyTeams,
  ojProxyUsers,
  listOjConfigs,
} from '@/api/oj'
import { Badge } from '@/components/ui/badge'
import { Button } from '@/components/ui/button'
import { Select } from '@/components/ui/select'
import { EmptyState, ErrorState, type DataColumn } from '@/components/common'
import PageHeader from '@/components/layout/PageHeader.vue'
import OjProxyTable from '@/components/accounts/OjProxyTable.vue'
import SegmentedControl from '@/components/accounts/SegmentedControl.vue'
import type {
  OjConfig,
  OjProxyCategory,
  OjProxyContest,
  OjProxyOrganization,
  OjProxyTeam,
  OjProxyUser,
} from '@/types/oj'

type ViewKey = 'contests' | 'teams' | 'users' | 'categories' | 'organizations'

interface ViewState {
  data: unknown[]
  loading: boolean
  error: boolean
  errorMessage: string
}

function freshState(): ViewState {
  return { data: [], loading: false, error: false, errorMessage: '' }
}

const views = reactive<Record<ViewKey, ViewState>>({
  contests: freshState(),
  teams: freshState(),
  users: freshState(),
  categories: freshState(),
  organizations: freshState(),
})

const router = useRouter()
const configs = ref<OjConfig[]>([])
const selectedConfigId = ref('')
const selectedContest = ref('')
const activeView = ref<ViewKey>('teams')

const activeConfig = computed(() => configs.value.find((c) => c.is_active) ?? null)
const effectiveConfigId = computed(() => {
  if (selectedConfigId.value) return selectedConfigId.value
  return activeConfig.value ? String(activeConfig.value.id) : ''
})
const currentConfig = computed(() =>
  configs.value.find((c) => String(c.id) === effectiveConfigId.value) ?? activeConfig.value,
)
const ojWebRoot = computed(() => {
  const raw = currentConfig.value?.base_url ?? ''
  return raw.replace(/\/+$/, '').replace(/\/api(?:\/v4)?$/i, '')
})
const configIdNum = computed(() => {
  const v = effectiveConfigId.value
  return v ? Number(v) : null
})

const contestsList = computed(() => views.contests.data as unknown as OjProxyContest[])
const effectiveContest = computed(() => {
  if (selectedContest.value) return selectedContest.value
  const first = contestsList.value[0]
  return first && first.id != null ? String(first.id) : ''
})

/** 比赛下拉在「团队 / 分组 / 机构」视图下生效；比赛/用户为 OJ 全局视图 */
const contestScopedView = computed(
  () => activeView.value === 'teams' || activeView.value === 'categories' || activeView.value === 'organizations',
)

function numericIdOf(primary: string | number | undefined, fallback: string | number | undefined): string | null {
  if (primary != null && /^\d+$/.test(String(primary))) return String(primary)
  if (fallback != null && /^\d+$/.test(String(fallback))) return String(fallback)
  return null
}

function ojSectionPath(view: ViewKey): string {
  switch (view) {
    case 'contests':
      return '/jury/contests'
    case 'teams':
      return '/jury/teams'
    case 'users':
      return '/jury/users'
    case 'categories':
      return '/jury/categories'
    case 'organizations':
      return '/jury/affiliations'
  }
}

function ojSectionUrl(view: ViewKey): string {
  if (!ojWebRoot.value) return ''
  return `${ojWebRoot.value}${ojSectionPath(view)}`
}

function ojItemUrl(view: ViewKey, row: Record<string, unknown>): string {
  if (!ojWebRoot.value) return ''
  const base = `${ojWebRoot.value}${ojSectionPath(view)}`
  let numId: string | null = null
  if (view === 'contests') numId = numericIdOf(row.cid as string | number | undefined, row.id as string | number | undefined)
  else if (view === 'teams') numId = numericIdOf(row.teamid as string | number | undefined, row.id as string | number | undefined)
  else if (view === 'users') numId = numericIdOf(row.userid as string | number | undefined, row.id as string | number | undefined)
  else if (view === 'categories') numId = numericIdOf(row.categoryid as string | number | undefined, row.id as string | number | undefined)
  else numId = numericIdOf(row.affilid as string | number | undefined, row.id as string | number | undefined)
  return numId ? `${base}/${numId}` : base
}

const viewOptions = [
  { key: 'contests' as ViewKey, label: '比赛', icon: Trophy },
  { key: 'teams' as ViewKey, label: '团队', icon: Shield },
  { key: 'users' as ViewKey, label: '用户', icon: Users },
  { key: 'categories' as ViewKey, label: '分组', icon: Layers },
  { key: 'organizations' as ViewKey, label: '机构', icon: Building2 },
]

async function loadConfigs() {
  try {
    configs.value = await listOjConfigs()
  } catch {
    configs.value = []
  }
}

async function fetchView(key: ViewKey, force = false) {
  const state = views[key]
  const configId = configIdNum.value
  if (configId == null) return
  if (!force && state.data.length > 0 && !state.error) return

  state.loading = true
  state.error = false
  state.errorMessage = ''
  try {
    let data: unknown[] = []
    if (key === 'contests') {
      data = await ojProxyContests(configId)
    } else if (key === 'teams') {
      data = await ojProxyTeams(configId, selectedContest.value || undefined)
    } else if (key === 'users') {
      data = await ojProxyUsers(configId)
    } else if (key === 'categories') {
      if (!effectiveContest.value) {
        state.loading = false
        return
      }
      data = await ojProxyCategories(configId, effectiveContest.value)
    } else {
      if (!effectiveContest.value) {
        state.loading = false
        return
      }
      data = await ojProxyOrganizations(configId, effectiveContest.value)
    }
    state.data = data
  } catch (err) {
    state.error = true
    state.errorMessage = err instanceof Error ? err.message : '加载失败，请重试'
  } finally {
    state.loading = false
  }
}

onMounted(async () => {
  await loadConfigs()
})

// 配置加载完成 / 切换实例 → 重载比赛列表与当前视图
watch(configIdNum, async (id) => {
  selectedContest.value = ''
  if (id == null) return
  views.contests.data = []
  await fetchView('contests', true)
  await fetchView(activeView.value, true)
}, { immediate: true })

// 切换比赛 → 清空依赖比赛的视图缓存并重载当前视图（团队 / 分组 / 机构）
watch(selectedContest, () => {
  views.teams.data = []
  views.categories.data = []
  views.organizations.data = []
  if (activeView.value === 'teams' || activeView.value === 'categories' || activeView.value === 'organizations') {
    fetchView(activeView.value, true)
  }
})

watch(effectiveContest, () => {
  if (!selectedContest.value && (activeView.value === 'categories' || activeView.value === 'organizations')) {
    fetchView(activeView.value, true)
  }
})

// 切换视图 → 首次进入时加载
watch(activeView, (v) => {
  fetchView(v)
})

const countText = computed(() => {
  const state = views[activeView.value]
  const n = state.data.length
  switch (activeView.value) {
    case 'contests':
      return `共 ${n} 个比赛`
    case 'teams':
      return `共 ${n} 个团队`
    case 'users':
      return `共 ${n} 个用户`
    case 'categories':
      return `共 ${n} 个分组 — 决定排行榜分组和排序`
    default:
      return `共 ${n} 个机构`
  }
})

const emptyTitle = computed(() => {
  switch (activeView.value) {
    case 'categories':
      return '该比赛暂无分组数据'
    case 'organizations':
      return '该比赛暂无机构数据'
    default:
      return '暂无数据'
  }
})

const boolBadge = (value: boolean, yes = '✓', no = '✗') =>
  h(Badge, { variant: value ? 'success' : 'neutral' }, () => (value ? yes : no))

const roleText = (roles: OjProxyUser['roles']) =>
  (roles ?? []).map((r) => (typeof r === 'string' ? r : r.roleid ?? '')).filter(Boolean).join(', ') ||
  '—'

// ─── 五个视图的列配置 ─────────────────────────────────────────────

const contestsColumns = computed<DataColumn<OjProxyContest>[]>(() => [
  { key: 'id', header: 'ID', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', width: '90px' },
  { key: 'name', header: '名称', sortable: true, className: 'font-medium whitespace-nowrap', cell: (c) => c.name || c.formal_name || '—' },
  { key: 'start_time', header: '开始时间', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', cell: (c) => c.start_time || '—' },
  { key: 'duration', header: '时长', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', cell: (c) => c.duration || '—' },
  { key: 'scoreboard_freeze_duration', header: '封榜', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', cell: (c) => c.scoreboard_freeze_duration || '—' },
  { key: 'penalty_time', header: '罚时', cell: (c) => c.penalty_time ?? '—' },
])

const teamsColumns = computed<DataColumn<OjProxyTeam>[]>(() => [
  { key: 'id', header: 'ID', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', width: '90px' },
  { key: 'name', header: '名称', sortable: true, className: 'font-mono whitespace-nowrap', cell: (t) => t.name || '—' },
  { key: 'display_name', header: '显示名', cell: (t) => t.display_name || '—' },
  { key: 'group_ids', header: '分组', cell: (t) => t.group_ids?.join(', ') || '—' },
  { key: 'organization_id', header: '机构', className: 'font-mono text-xs', cell: (t) => String(t.organization_id ?? '—') },
])

const usersColumns = computed<DataColumn<OjProxyUser>[]>(() => [
  { key: 'id', header: 'ID', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', width: '90px' },
  { key: 'username', header: '用户名', sortable: true, className: 'font-mono whitespace-nowrap', cell: (u) => u.username || '—' },
  { key: 'name', header: '名称', cell: (u) => u.name || '—' },
  { key: 'roles', header: '角色', className: 'text-xs', cell: (u) => roleText(u.roles) },
  { key: 'team_id', header: '团队', className: 'font-mono text-xs', cell: (u) => String(u.team_id ?? '—') },
  { key: 'enabled', header: '启用', align: 'center', className: 'whitespace-nowrap', cell: (u) => boolBadge(u.enabled !== false) },
])

const categoriesColumns = computed<DataColumn<OjProxyCategory>[]>(() => [
  { key: 'id', header: 'ID', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', width: '90px' },
  { key: 'name', header: '名称', sortable: true, className: 'font-medium whitespace-nowrap', cell: (c) => c.name || '—' },
  { key: 'sortorder', header: '排序权重', className: 'text-xs', cell: (c) => c.sortorder ?? '—' },
  {
    key: 'color',
    header: '颜色',
    className: 'whitespace-nowrap',
    cell: (c) =>
      c.color
        ? h('div', { class: 'flex items-center gap-1.5' }, [
            h('span', { class: 'h-3 w-3 rounded-sm border', style: { backgroundColor: c.color } }),
            h('span', { class: 'font-mono text-xs' }, c.color),
          ])
        : '—',
  },
  { key: 'visible', header: '可见', align: 'center', cell: (c) => (c.hidden === false ? boolBadge(true) : h(Badge, { variant: 'warning' }, () => '✗ 隐藏')) },
  { key: 'scoring', header: '计分', align: 'center', cell: (c) => (c.sortorder != null ? boolBadge(true, '✓', '—') : '—') },
])

const organizationsColumns = computed<DataColumn<OjProxyOrganization>[]>(() => [
  { key: 'id', header: 'ID', className: 'font-mono text-xs text-muted-foreground whitespace-nowrap', width: '120px' },
  { key: 'name', header: '名称', sortable: true, className: 'whitespace-nowrap', cell: (o) => o.name || o.formal_name || '—' },
  { key: 'shortname', header: '简称', className: 'font-mono text-xs whitespace-nowrap', cell: (o) => o.shortname || '—' },
  { key: 'country', header: '国家', cell: (o) => o.country || '—' },
])

function openInOjColumn<T extends Record<string, unknown>>(view: ViewKey): DataColumn<T> {
  return {
    key: '_oj_open',
    header: '操作',
    align: 'right',
    width: view === 'contests' ? '188px' : '96px',
    className: 'whitespace-nowrap',
    cell: (row) => {
      const href = ojItemUrl(view, row)
      const nodes = []
      if (view === 'contests' && configIdNum.value != null && row.id != null) {
        nodes.push(
          h(
            'button',
            {
              type: 'button',
              class:
                'inline-flex h-7 items-center gap-1 rounded-md border border-primary/40 bg-primary/10 px-2 text-xs font-medium text-primary transition-colors hover:bg-primary/20',
              title: '跳转到滚榜控制台并预选该 DOMjudge 比赛',
              onClick: () => {
                void router.push({
                  path: '/rollcall',
                  query: {
                    ojConfigId: String(configIdNum.value),
                    ojContestId: String(row.id),
                  },
                })
              },
            },
            [h(ListOrdered, { class: 'size-3' }), '导入滚榜'],
          ),
        )
      }
      if (href) {
        nodes.push(
          h(
            'a',
            {
              href,
              target: '_blank',
              rel: 'noopener noreferrer',
              class:
                'inline-flex h-7 items-center gap-1 rounded-md border border-border bg-background px-2 text-xs font-medium text-foreground transition-colors hover:bg-accent hover:text-accent-foreground',
              title: `在 DOMjudge 中打开：${href}`,
            },
            [h(ExternalLink, { class: 'size-3' }), '打开 OJ'],
          ),
        )
      }
      if (nodes.length === 0) return '—'
      return h('div', { class: 'inline-flex items-center justify-end gap-1.5' }, nodes)
    },
  }
}

const activeColumns = computed<DataColumn<Record<string, unknown>>[]>(() => {
  const cols = (() => {
    switch (activeView.value) {
      case 'contests':
        return contestsColumns.value as unknown as DataColumn<Record<string, unknown>>[]
      case 'users':
        return usersColumns.value as unknown as DataColumn<Record<string, unknown>>[]
      case 'categories':
        return categoriesColumns.value as unknown as DataColumn<Record<string, unknown>>[]
      case 'organizations':
        return organizationsColumns.value as unknown as DataColumn<Record<string, unknown>>[]
      default:
        return teamsColumns.value as unknown as DataColumn<Record<string, unknown>>[]
    }
  })()
  return ojWebRoot.value ? [...cols, openInOjColumn(activeView.value)] : cols
})

const activeData = computed(() => views[activeView.value].data as Record<string, unknown>[])
</script>

<template>
  <PageHeader title="OJ 概览" desc="查看 DOMjudge 上的比赛、团队、用户、分组和机构数据，并支持一键跳转对应 OJ 管理页">
    <template v-if="ojWebRoot" #actions>
      <a
        :href="ojSectionUrl(activeView)"
        target="_blank"
        rel="noopener noreferrer"
        class="inline-flex h-9 items-center gap-1.5 rounded-md border border-input bg-background px-3 text-sm font-medium shadow-sm transition-colors hover:bg-accent hover:text-accent-foreground"
      >
        <ExternalLink class="size-3.5" />
        打开 OJ 后台
      </a>
    </template>
  </PageHeader>

  <!-- 无实例：引导去 OJ 设置激活 -->
  <EmptyState
    v-if="configs.length === 0"
    :icon="Radar"
    title="未配置 OJ 实例"
    description="请先在「OJ 配置」中添加并激活一个 DOMjudge 实例。"
  >
    <template #action>
      <RouterLink to="/settings/oj">
        <Button>
          前往 OJ 配置
        </Button>
      </RouterLink>
    </template>
  </EmptyState>

  <template v-else>
    <!-- 顶部上下文栏（05 §5）：实例 / 比赛 / 视图切换 -->
    <div class="flex flex-wrap items-center gap-3">
      <span v-if="activeConfig" class="text-sm font-medium text-foreground">
        {{ activeConfig.name }}
      </span>
      <Select
        v-else
        class="w-48"
        :model-value="effectiveConfigId"
        :placeholder="'选择 OJ 实例...'"
        :options="configs.map((c) => ({ value: String(c.id), label: c.name }))"
        @update:model-value="selectedConfigId = $event"
      />

      <template v-if="configIdNum != null && contestsList.length > 0 && contestScopedView">
        <span class="text-sm text-muted-foreground">/</span>
        <Select
          class="w-56"
          :model-value="activeView === 'teams' ? (selectedContest || '__all__') : effectiveContest"
          :placeholder="activeView === 'teams' ? '全部比赛（全局团队）' : '选择比赛...'"
          :options="
            activeView === 'teams'
              ? [
                  { value: '__all__', label: '全部比赛（全局团队）' },
                  ...contestsList.map((c) => ({ value: String(c.id), label: c.name || c.formal_name || String(c.id) })),
                ]
              : contestsList.map((c) => ({ value: String(c.id), label: c.name || c.formal_name || String(c.id) }))
          "
          @update:model-value="selectedContest = $event === '__all__' ? '' : $event"
        />
      </template>

      <div class="ml-auto">
        <SegmentedControl
          :model-value="activeView"
          :options="viewOptions"
          @update:model-value="activeView = $event as ViewKey"
        />
      </div>
    </div>

    <!-- 视图错误提示（整体） -->
    <ErrorState
      v-if="views[activeView].error"
      :message="views[activeView].errorMessage"
      @retry="fetchView(activeView, true)"
    />

    <OjProxyTable
      v-else
      :columns="activeColumns"
      :data="activeData"
      :loading="views[activeView].loading"
      :count-text="countText"
      :refreshing="views[activeView].loading"
      :empty-title="
        (activeView === 'categories' || activeView === 'organizations') && !effectiveContest
          ? '请先选择比赛'
          : emptyTitle
      "
      :empty-description="
        (activeView === 'categories' || activeView === 'organizations') && !effectiveContest
          ? '在顶部比赛下拉中选择一个比赛后查看'
          : ''
      "
      @refresh="fetchView(activeView, true)"
    />
  </template>
</template>
