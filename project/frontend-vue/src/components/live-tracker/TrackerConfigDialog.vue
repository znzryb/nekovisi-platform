<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Bot, Copy, Plus, RefreshCw, Send, Sparkles, Trash2, X } from 'lucide-vue-next'
import { toast } from 'vue-sonner'

import {
  getTrackerBotStatus,
  getTrackerPresets,
  sendTrackerTestNotify,
  updateTrackerSession,
  type TrackerBotStatusResponse,
} from '@/api/liveTracker'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import type { LiveTrackerBotConfig, LiveTrackerRule, LiveTrackerSession } from '@/types/liveTracker'

const props = defineProps<{
  open: boolean
  session: LiveTrackerSession
  initialTab?: 'rules' | 'bot'
}>()

const emit = defineEmits<{
  'update:open': [val: boolean]
  updated: [session: LiveTrackerSession]
}>()

const activeTab = ref<'rules' | 'bot'>('rules')
const draftTitle = ref('')
const draftInterval = ref('10')
const botStatus = ref<TrackerBotStatusResponse | null>(null)
const loadingGroups = ref(false)
const draftCatchup = ref<'all' | 'new_only'>('all')
const draftRules = ref<LiveTrackerRule[]>([])
const draftBot = ref<LiveTrackerBotConfig>({
  onebot_enabled: false,
  onebot_http_url: 'http://127.0.0.1:3000',
  onebot_access_token: '',
  onebot_webhook_secret: '',
  default_group_id: '',
  test_group_id: '',
  room_group_routes: [],
  replay_send_mode: 'silent',
  replay_throttle_ms: 1500,
  reply_ack_enabled: true,
  pull_batch_size: 4,
  pull_max_per_volunteer: 8,
  emoji_react_enabled: true,
  emoji_claimed_id: '124',
  emoji_delivered_id: '9989',
  backlog_remind_enabled: true,
  backlog_remind_minutes: 3,
  backlog_remind_count: 5,
  backlog_remind_cooldown_sec: 120,
  overdue_remind_enabled: true,
  overdue_remind_minutes: 10,
  webhook_enabled: false,
  webhook_type: 'wecom',
  webhook_url: '',
  webhook_secret: '',
  location_regex: '(\\d{3})[-#_\\s]+(\\d{1,3})',
  sound_enabled: true,
})

const saving = ref(false)
const testing = ref(false)

const webhookCallbackUrl = computed(() => {
  const origin = typeof window !== 'undefined' ? window.location.origin.replace(':5173', ':8800') : 'http://127.0.0.1:8800'
  return `${origin}/api/live-tracker/onebot/webhook/${props.session.id}`
})

function initDraft() {
  draftTitle.value = props.session.title
  draftInterval.value = String(props.session.auto_refresh_interval_sec ?? 10)
  draftCatchup.value = props.session.catchup_mode ?? 'all'
  draftRules.value = JSON.parse(JSON.stringify(props.session.rules_config ?? []))
  draftBot.value = {
    onebot_enabled: false,
    onebot_http_url: 'http://127.0.0.1:3000',
    onebot_access_token: '',
    onebot_webhook_secret: '',
    default_group_id: '',
    test_group_id: '',
    room_group_routes: [],
    replay_send_mode: 'silent',
    replay_throttle_ms: 1500,
    reply_ack_enabled: true,
    pull_batch_size: 4,
    pull_max_per_volunteer: 8,
    emoji_react_enabled: true,
    emoji_claimed_id: '124',
    emoji_delivered_id: '9989',
    backlog_remind_enabled: true,
    backlog_remind_minutes: 3,
    backlog_remind_count: 5,
    backlog_remind_cooldown_sec: 120,
    overdue_remind_enabled: true,
    overdue_remind_minutes: 10,
    webhook_enabled: false,
    webhook_type: 'wecom',
    webhook_url: '',
    webhook_secret: '',
    location_regex: '(\\d{3})[-#_\\s]+(\\d{1,3})',
    sound_enabled: true,
    ...JSON.parse(JSON.stringify(props.session.bot_config ?? {})),
  }
  if (!Array.isArray(draftBot.value.room_group_routes)) {
    draftBot.value.room_group_routes = []
  }
}

async function loadBotGroups() {
  loadingGroups.value = true
  try {
    botStatus.value = await getTrackerBotStatus(props.session.id)
  } catch {
    botStatus.value = null
  } finally {
    loadingGroups.value = false
  }
}

watch(
  [() => props.open, () => props.session.id],
  ([isOpen, sid], [wasOpen, prevSid]) => {
    if (isOpen && (!wasOpen || sid !== prevSid)) {
      activeTab.value = props.initialTab ?? 'rules'
      initDraft()
      void loadBotGroups()
    }
  },
  { immediate: true },
)

async function applyFreshmenPreset() {
  try {
    const presets = await getTrackerPresets()
    draftRules.value = JSON.parse(JSON.stringify(presets.freshmen_2026_rules))
    toast.success('已套用「2026 东华萌新赛」默认规则（首 A 气球含打星 + 每 3 题棒棒糖含打星）')
  } catch (err) {
    toast.error(`加载预设失败：${(err as Error).message}`)
  }
}

function addRoomRoute() {
  draftBot.value.room_group_routes.push({ room_pattern: '', group_id: '', label: '' })
}

function removeRoomRoute(idx: number) {
  draftBot.value.room_group_routes.splice(idx, 1)
}

function generateSecret() {
  const chars = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'
  let s = 'ch_ob_'
  for (let i = 0; i < 20; i++) s += chars[Math.floor(Math.random() * chars.length)]
  draftBot.value.onebot_webhook_secret = s
}

function copyText(text: string, label: string) {
  void navigator.clipboard.writeText(text).then(() => toast.success(`已复制${label}`))
}

function updateTargetsText(rule: LiveTrackerRule, text: string) {
  rule.milestone_targets = text
    .split(/[,，\s]+/)
    .map((x) => parseInt(x, 10))
    .filter((n) => Number.isFinite(n) && n > 0)
}

async function handleSave() {
  saving.value = true
  try {
    const updated = await updateTrackerSession(props.session.id, {
      title: draftTitle.value.trim() || props.session.title,
      auto_refresh_interval_sec: Math.max(2, Math.min(60, Number(draftInterval.value) || 10)),
      catchup_mode: draftCatchup.value,
      rules_config: draftRules.value,
      bot_config: draftBot.value,
    })
    toast.success('规则与机器人配置已保存')
    emit('updated', updated)
    emit('update:open', false)
  } catch (err) {
    toast.error(`保存失败：${(err as Error).message}`)
  } finally {
    saving.value = false
  }
}

async function handleTestSend() {
  testing.value = true
  try {
    // 先保存再发测试消息，确保后端拿到最新配置
    const updated = await updateTrackerSession(props.session.id, {
      rules_config: draftRules.value,
      bot_config: draftBot.value,
    })
    emit('updated', updated)
    const res = await sendTrackerTestNotify(props.session.id, true)
    if (res.ok) {
      toast.success(`测试消息已发送（通道：${res.channel}，目标：${res.target || '默认'}）`)
    } else {
      toast.error(`测试发送失败：${res.error || '请检查 OneBot/Webhook 地址'}`)
    }
  } catch (err) {
    toast.error(`测试失败：${(err as Error).message}`)
  } finally {
    testing.value = false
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
      <div class="flex max-h-[92vh] w-full max-w-3xl flex-col overflow-hidden rounded-xl border bg-card shadow-2xl">
        <div class="flex items-center justify-between border-b px-5 py-3.5">
          <div>
            <h2 class="text-base font-semibold">规则引擎与 QQ 机器人配置</h2>
            <p class="text-xs text-muted-foreground">封榜不影响首 A 气球与棒棒糖派发；修改规则后立即对账生效</p>
          </div>
          <Button variant="ghost" size="icon" class="size-8" @click="emit('update:open', false)">
            <X class="size-4" />
          </Button>
        </div>

        <!-- Tabs -->
        <div class="flex items-center gap-2 border-b bg-muted/20 px-5 pt-2">
          <button
            type="button"
            class="flex items-center gap-1.5 border-b-2 px-3 py-2 text-xs font-medium transition-colors"
            :class="activeTab === 'rules' ? 'border-primary text-primary' : 'border-transparent text-muted-foreground hover:text-foreground'"
            @click="activeTab = 'rules'"
          >
            <Sparkles class="size-3.5" />
            发奖规则与拉取设置
          </button>
          <button
            type="button"
            class="flex items-center gap-1.5 border-b-2 px-3 py-2 text-xs font-medium transition-colors"
            :class="activeTab === 'bot' ? 'border-primary text-primary' : 'border-transparent text-muted-foreground hover:text-foreground'"
            @click="activeTab = 'bot'"
          >
            <Bot class="size-3.5" />
            QQ 机器人 (OneBot v11) & Webhook
          </button>
        </div>

        <div class="space-y-4 overflow-auto p-5">
          <!-- Tab 1: 发奖规则 -->
          <template v-if="activeTab === 'rules'">
            <div class="grid grid-cols-1 gap-3 rounded-lg border bg-muted/20 p-3 sm:grid-cols-3">
              <div class="space-y-1">
                <label class="text-xs font-medium text-muted-foreground">会话名称</label>
                <Input v-model="draftTitle" class="h-8 text-xs" />
              </div>
              <div class="space-y-1">
                <label class="text-xs font-medium text-muted-foreground">自动拉取间隔（2–60 秒）</label>
                <Input v-model="draftInterval" type="number" min="2" max="60" class="h-8 text-xs" />
              </div>
              <div class="space-y-1">
                <label class="text-xs font-medium text-muted-foreground">中途接入策略</label>
                <select v-model="draftCatchup" class="h-8 w-full rounded-md border border-input bg-background px-2 text-xs">
                  <option value="all">补齐历史所有任务</option>
                  <option value="new_only">仅追踪接入后新增 AC</option>
                </select>
              </div>
            </div>

            <div class="flex items-center justify-between">
              <span class="text-xs font-semibold">派发规则列表</span>
              <Button variant="outline" size="sm" class="h-7 text-xs" @click="applyFreshmenPreset">
                <RefreshCw class="mr-1 size-3" />
                套用 2026 新生赛预设
              </Button>
            </div>

            <div class="space-y-3">
              <div
                v-for="rule in draftRules"
                :key="rule.id"
                class="space-y-3 rounded-lg border p-3.5 transition-colors"
                :class="rule.enabled ? 'border-primary/40 bg-card' : 'bg-muted/20 opacity-75'"
              >
                <div class="flex flex-wrap items-center justify-between gap-2">
                  <label class="flex cursor-pointer items-center gap-2 text-sm font-semibold">
                    <input v-model="rule.enabled" type="checkbox" class="size-4 accent-primary" />
                    <span>{{ rule.name }}</span>
                    <span class="rounded bg-muted px-1.5 py-0.5 font-mono text-[11px] font-normal text-muted-foreground">
                      {{ rule.type }}
                    </span>
                  </label>
                  <div class="flex items-center gap-3 text-xs">
                    <label class="flex cursor-pointer items-center gap-1.5">
                      <input v-model="rule.include_starred" type="checkbox" class="size-3.5 accent-primary" />
                      <span>包含打星队</span>
                    </label>
                    <label v-if="rule.type === 'first_blood'" class="flex cursor-pointer items-center gap-1.5">
                      <input v-model="rule.notify_enabled" type="checkbox" class="size-3.5 accent-primary" />
                      <span>自动秒推到群</span>
                    </label>
                    <span
                      v-else
                      class="rounded bg-muted px-2 py-0.5 text-[11px] text-muted-foreground"
                      title="棒棒糖等常规物资永不逐条推群，统一走群内「领」单排队与积压轻提醒"
                    >
                      静默排队 · 走「领」单（不刷群）
                    </span>
                  </div>
                </div>

                <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">展示名称</label>
                    <Input v-model="rule.name" class="h-8 text-xs" />
                  </div>
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">派发物资文案</label>
                    <Input v-model="rule.item_label" class="h-8 text-xs" />
                  </div>
                </div>

                <!-- 首 A 专属参数 -->
                <div v-if="rule.type === 'first_blood'" class="flex flex-wrap items-center gap-4 text-xs">
                  <span class="text-muted-foreground">首 A 范围：</span>
                  <label class="flex cursor-pointer items-center gap-1.5">
                    <input v-model="rule.first_blood_scope" type="radio" value="global" class="accent-primary" />
                    <span>全场唯一首 A（按精确提交时间）</span>
                  </label>
                  <label class="flex cursor-pointer items-center gap-1.5">
                    <input v-model="rule.first_blood_scope" type="radio" value="group" class="accent-primary" />
                    <span>按组别分别算首 A</span>
                  </label>
                </div>

                <!-- 里程碑专属参数 -->
                <div v-if="rule.type === 'milestone'" class="grid grid-cols-1 gap-3 sm:grid-cols-3">
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">触发模式</label>
                    <select v-model="rule.milestone_mode" class="h-8 w-full rounded-md border border-input bg-background px-2 text-xs">
                      <option value="every_n">每满 N 题循环触发</option>
                      <option value="explicit">指定题数列表触发</option>
                    </select>
                  </div>
                  <div v-if="rule.milestone_mode !== 'explicit'" class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">每隔几题发 1 份</label>
                    <Input
                      :model-value="String(rule.milestone_step ?? 3)"
                      type="number"
                      min="1"
                      max="20"
                      class="h-8 text-xs"
                      @update:model-value="(v) => (rule.milestone_step = Math.max(1, parseInt(String(v), 10) || 1))"
                    />
                  </div>
                  <div v-else class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">指定题数（逗号分隔）</label>
                    <Input
                      :model-value="(rule.milestone_targets ?? []).join(',')"
                      placeholder="1,3,6,9"
                      class="h-8 text-xs"
                      @update:model-value="(v) => updateTargetsText(rule, String(v))"
                    />
                  </div>
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">预算总库存（用于进度条）</label>
                    <Input
                      :model-value="rule.stock_limit == null ? '' : String(rule.stock_limit)"
                      type="number"
                      min="0"
                      placeholder="200"
                      class="h-8 text-xs"
                      @update:model-value="(v) => (rule.stock_limit = String(v).trim() === '' ? null : Math.max(0, parseInt(String(v), 10) || 0))"
                    />
                  </div>
                </div>
              </div>
            </div>
          </template>

          <!-- Tab 2: QQ 机器人与 Webhook -->
          <template v-else>
            <div class="space-y-3 rounded-lg border p-4">
              <div class="flex flex-wrap items-center justify-between gap-2">
                <div class="flex flex-wrap items-center gap-2">
                  <label class="flex cursor-pointer items-center gap-2 text-sm font-semibold">
                    <input v-model="draftBot.onebot_enabled" type="checkbox" class="size-4 accent-primary" />
                    <span>启用 QQ 群机器人（OneBot v11）</span>
                  </label>
                  <span
                    v-if="botStatus"
                    class="rounded-full px-2 py-0.5 text-[11px] font-medium"
                    :class="
                      botStatus.online
                        ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300'
                        : 'bg-destructive/15 text-destructive'
                    "
                  >
                    {{ botStatus.online ? `在线：${botStatus.nickname || botStatus.user_id}` : `未连接${botStatus.error ? ` (${botStatus.error})` : ''}` }}
                  </span>
                </div>
                <div class="flex items-center gap-1.5">
                  <Button variant="outline" size="sm" class="h-7 text-xs" :disabled="loadingGroups" @click="loadBotGroups">
                    <RefreshCw class="mr-1 size-3" :class="loadingGroups && 'animate-spin'" />
                    刷新群列表
                  </Button>
                  <Button variant="outline" size="sm" class="h-7 text-xs" :disabled="testing" @click="handleTestSend">
                    <Send class="mr-1 size-3" />
                    发测试消息到测试群
                  </Button>
                </div>
              </div>

              <div class="grid grid-cols-1 gap-3 sm:grid-cols-2">
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">OneBot HTTP API 地址</label>
                  <Input v-model="draftBot.onebot_http_url" placeholder="http://127.0.0.1:3000" class="h-8 text-xs font-mono" />
                </div>
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">OneBot Access Token（可选）</label>
                  <Input v-model="draftBot.onebot_access_token" type="password" placeholder="若 NapCat 未设可留空" class="h-8 text-xs font-mono" />
                </div>
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">正式志愿者总群（实时模式发送目标）</label>
                  <select
                    v-if="(botStatus?.groups?.length ?? 0) > 0"
                    v-model="draftBot.default_group_id"
                    class="h-8 w-full rounded-md border border-input bg-background px-2 text-xs"
                  >
                    <option value="">-- 请选择 QQ 群 --</option>
                    <option v-for="g in botStatus!.groups" :key="g.group_id" :value="g.group_id">
                      {{ g.group_name }} ({{ g.group_id }}{{ g.member_count ? ` · ${g.member_count}人` : '' }})
                    </option>
                  </select>
                  <Input v-model="draftBot.default_group_id" placeholder="或直接输入群号，如 1131041530" class="h-8 text-xs font-mono" />
                </div>
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">测试/演练专用群（点「试发到测试群」发送目标）</label>
                  <select
                    v-if="(botStatus?.groups?.length ?? 0) > 0"
                    v-model="draftBot.test_group_id"
                    class="h-8 w-full rounded-md border border-input bg-background px-2 text-xs"
                  >
                    <option value="">-- 请选择测试 QQ 群 --</option>
                    <option v-for="g in botStatus!.groups" :key="g.group_id" :value="g.group_id">
                      {{ g.group_name }} ({{ g.group_id }}{{ g.member_count ? ` · ${g.member_count}人` : '' }})
                    </option>
                  </select>
                  <Input v-model="draftBot.test_group_id" placeholder="或直接输入测试群号，如 1131041530" class="h-8 text-xs font-mono" />
                </div>
              </div>

              <!-- 双向事件回调配置 -->
              <div class="space-y-2 rounded-md bg-muted/40 p-3">
                <div class="flex flex-wrap items-center justify-between gap-2">
                  <span class="text-xs font-semibold">双向群回复回调（HTTP Post 上报给本机后端）</span>
                  <label class="flex cursor-pointer items-center gap-1.5 text-xs">
                    <input v-model="draftBot.reply_ack_enabled" type="checkbox" class="size-3.5 accent-primary" />
                    <span>认领/送达后机器人自动回执确认（防撞单）</span>
                  </label>
                </div>
                <div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">NapCat 上报地址（填到 NapCat HTTP Post）</label>
                    <div class="flex gap-1">
                      <Input :model-value="webhookCallbackUrl" readonly class="h-8 font-mono text-[11px]" />
                      <Button variant="outline" size="icon" class="h-8 w-8 shrink-0" @click="copyText(webhookCallbackUrl, '回调地址')">
                        <Copy class="size-3.5" />
                      </Button>
                    </div>
                  </div>
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">回调签名 Secret（必填，用于 X-Signature 校验）</label>
                    <div class="flex gap-1">
                      <Input v-model="draftBot.onebot_webhook_secret" placeholder="点击右侧随机生成" class="h-8 font-mono text-xs" />
                      <Button variant="outline" size="sm" class="h-8 shrink-0 text-xs" @click="generateSecret">生成</Button>
                    </div>
                  </div>
                </div>
              </div>

              <!-- 按需领单（Pull）、表态状态图标与防积压提醒 -->
              <div class="space-y-3 rounded-md border bg-muted/20 p-3">
                <div class="flex flex-wrap items-center justify-between gap-2">
                  <span class="text-xs font-semibold">防刷屏按需领单（「领」/「已送」/「待发」）与状态表态</span>
                  <label class="flex cursor-pointer items-center gap-1.5 text-xs">
                    <input v-model="draftBot.emoji_react_enabled" type="checkbox" class="size-3.5 accent-primary" />
                    <span>自动给原消息贴 👌(配送中) / ✅(已送达) 表态图标</span>
                  </label>
                </div>
                <div class="grid grid-cols-2 gap-2 sm:grid-cols-4">
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">单次「领」默认单数</label>
                    <Input
                      :model-value="String(draftBot.pull_batch_size ?? 4)"
                      type="number"
                      min="1"
                      max="6"
                      class="h-8 text-xs"
                      @update:model-value="(v) => (draftBot.pull_batch_size = Math.max(1, Math.min(6, parseInt(String(v), 10) || 4)))"
                    />
                  </div>
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">单人同时在途上限</label>
                    <Input
                      :model-value="String(draftBot.pull_max_per_volunteer ?? 8)"
                      type="number"
                      min="1"
                      max="20"
                      class="h-8 text-xs"
                      @update:model-value="(v) => (draftBot.pull_max_per_volunteer = Math.max(1, Math.min(20, parseInt(String(v), 10) || 8)))"
                    />
                  </div>
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">配送中表态 ID</label>
                    <Input v-model="draftBot.emoji_claimed_id" placeholder="124" class="h-8 font-mono text-xs" />
                  </div>
                  <div class="space-y-1">
                    <label class="text-[11px] text-muted-foreground">已送达表态 ID</label>
                    <Input v-model="draftBot.emoji_delivered_id" placeholder="9989" class="h-8 font-mono text-xs" />
                  </div>
                </div>
                <div class="grid grid-cols-1 gap-2 sm:grid-cols-2">
                  <div class="flex flex-wrap items-center gap-2 text-xs">
                    <label class="flex cursor-pointer items-center gap-1.5">
                      <input v-model="draftBot.backlog_remind_enabled" type="checkbox" class="size-3.5 accent-primary" />
                      <span>积压轻提醒：等待 ≥</span>
                    </label>
                    <Input
                      :model-value="String(draftBot.backlog_remind_minutes ?? 3)"
                      type="number"
                      min="1"
                      max="60"
                      class="h-7 w-14 text-xs"
                      @update:model-value="(v) => (draftBot.backlog_remind_minutes = Math.max(1, parseInt(String(v), 10) || 3))"
                    />
                    <span class="text-muted-foreground">分钟或 ≥</span>
                    <Input
                      :model-value="String(draftBot.backlog_remind_count ?? 5)"
                      type="number"
                      min="1"
                      max="50"
                      class="h-7 w-14 text-xs"
                      @update:model-value="(v) => (draftBot.backlog_remind_count = Math.max(1, parseInt(String(v), 10) || 5))"
                    />
                    <span class="text-muted-foreground">单</span>
                  </div>
                  <div class="flex flex-wrap items-center gap-2 text-xs">
                    <label class="flex cursor-pointer items-center gap-1.5">
                      <input v-model="draftBot.overdue_remind_enabled" type="checkbox" class="size-3.5 accent-primary" />
                      <span>在途超时提醒：认领 ≥</span>
                    </label>
                    <Input
                      :model-value="String(draftBot.overdue_remind_minutes ?? 10)"
                      type="number"
                      min="2"
                      max="120"
                      class="h-7 w-14 text-xs"
                      @update:model-value="(v) => (draftBot.overdue_remind_minutes = Math.max(2, parseInt(String(v), 10) || 10))"
                    />
                    <span class="text-muted-foreground">分钟未核销</span>
                  </div>
                </div>
              </div>

              <!-- 按机房分群路由 -->
              <div class="space-y-2">
                <div class="flex items-center justify-between">
                  <span class="text-xs font-medium">按机房分群路由（可选，未命中自动发往默认总群）</span>
                  <Button variant="outline" size="sm" class="h-7 text-xs" @click="addRoomRoute">
                    <Plus class="mr-1 size-3" />
                    添加机房路由
                  </Button>
                </div>
                <div v-if="draftBot.room_group_routes.length === 0" class="text-[11px] text-muted-foreground">
                  暂未配置分群路由，所有机房任务将统一推送到默认总群。
                </div>
                <div v-for="(rt, idx) in draftBot.room_group_routes" :key="idx" class="flex items-center gap-2">
                  <Input v-model="rt.room_pattern" placeholder="机房关键词/正则，如 141" class="h-8 text-xs" />
                  <select
                    v-if="(botStatus?.groups?.length ?? 0) > 0"
                    v-model="rt.group_id"
                    class="h-8 w-full rounded-md border border-input bg-background px-2 text-xs"
                  >
                    <option value="">选择对应 QQ 群</option>
                    <option v-for="g in botStatus!.groups" :key="g.group_id" :value="g.group_id">
                      {{ g.group_name }} ({{ g.group_id }})
                    </option>
                  </select>
                  <Input v-else v-model="rt.group_id" placeholder="对应 QQ 群号" class="h-8 font-mono text-xs" />
                  <Button variant="ghost" size="icon" class="size-8 shrink-0" @click="removeRoomRoute(idx)">
                    <Trash2 class="size-3.5 text-destructive" />
                  </Button>
                </div>
              </div>

              <!-- 回放保护 & 位置兜底正则 -->
              <div class="grid grid-cols-1 gap-3 border-t pt-3 sm:grid-cols-2">
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">历史时间轴回放推送策略</label>
                  <select v-model="draftBot.replay_send_mode" class="h-8 w-full rounded-md border border-input bg-background px-2 text-xs">
                    <option value="silent">静音演练（推荐，仅写模拟日志，绝不炸群）</option>
                    <option value="test_group_throttled">允许推到测试群（带限速保护）</option>
                  </select>
                </div>
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">非本地比赛位置提取正则（捕获组1=机房, 组2=座号）</label>
                  <Input v-model="draftBot.location_regex" class="h-8 font-mono text-xs" />
                </div>
              </div>
            </div>

            <!-- 备选单向 Webhook -->
            <div class="space-y-3 rounded-lg border p-4">
              <label class="flex cursor-pointer items-center gap-2 text-sm font-semibold">
                <input v-model="draftBot.webhook_enabled" type="checkbox" class="size-4 accent-primary" />
                <span>启用备选群 Webhook（企业微信 / 钉钉 / 飞书 / 通用 JSON）</span>
              </label>
              <div class="grid grid-cols-1 gap-3 sm:grid-cols-3">
                <div class="space-y-1">
                  <label class="text-[11px] text-muted-foreground">平台类型</label>
                  <select v-model="draftBot.webhook_type" class="h-8 w-full rounded-md border border-input bg-background px-2 text-xs">
                    <option value="wecom">企业微信机器人</option>
                    <option value="dingtalk">钉钉机器人</option>
                    <option value="feishu">飞书机器人</option>
                    <option value="generic">通用 JSON Webhook</option>
                  </select>
                </div>
                <div class="space-y-1 sm:col-span-2">
                  <label class="text-[11px] text-muted-foreground">Webhook URL</label>
                  <Input v-model="draftBot.webhook_url" placeholder="https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=..." class="h-8 font-mono text-xs" />
                </div>
              </div>
            </div>
          </template>
        </div>

        <div class="flex items-center justify-end gap-2 border-t bg-muted/20 px-5 py-3">
          <Button variant="outline" size="sm" @click="emit('update:open', false)">取消</Button>
          <Button size="sm" :disabled="saving" @click="handleSave">保存配置</Button>
        </div>
      </div>
    </div>
  </Teleport>
</template>
