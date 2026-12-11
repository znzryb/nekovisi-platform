/**
 * 滚榜后端接口封装（8 槽位离线存储 + DOMjudge 直连拉取 + 多分组规则离线重算 + 静默自动更新 + JSON 导入导出）。
 */
import type { AnyRollcallData } from '@/types/rollcall'
import type { MedalConfig } from '@/types/contest'

export const ROLLCALL_SLOT_COUNT = 8

export type GroupRole = 'official' | 'starred' | 'exclude'

export interface OjRawGroupInfo {
  id: string
  name: string
  sortorder: number
  hidden: boolean
  team_count: number
  default_role: GroupRole
}

export interface OjGroupRule {
  id: string
  name: string
  role: GroupRole
  merge_into: string
}

export interface OjSlotBinding {
  title?: string
  freeze_minutes?: number
  contest_duration_sec?: number
  oj_freeze_duration_sec?: number
  raw_groups?: OjRawGroupInfo[]
  group_rules?: OjGroupRule[]
  medal_config?: MedalConfig | null
}

/**
 * 与后端 RollcallSlotService.SlotMeta 对应（全字段 snake_case）。
 */
export interface RollcallSlotMeta {
  slot: number
  occupied: boolean
  contest_id: number | null
  contest_name: string | null
  saved_at: string | null
  team_count: number
  problem_count: number
  pending_count: number
  freeze_enabled: boolean
  source_type?: 'contest' | 'oj_direct' | 'json_import' | null
  oj_config_id?: number | null
  oj_config_name?: string | null
  oj_contest_id?: string | null
  freeze_minutes?: number | null
  pending_judgements?: number | null
  auto_refresh_enabled?: boolean | null
  auto_refresh_interval_sec?: number | null
  last_success_at?: string | null
  last_attempt_at?: string | null
  last_attempt_ok?: boolean | null
  last_error?: string | null
  data_revision?: number | null
  has_raw_feed?: boolean | null
  oj_binding?: OjSlotBinding | null
}

export interface OjContestInspectResult {
  oj_config_id: number
  oj_config_name: string
  oj_contest_id: string
  contest_name: string
  shortname: string
  start_time: string | null
  end_time: string | null
  duration_sec: number
  oj_freeze_duration_sec: number
  freeze_from_oj: boolean
  default_freeze_minutes: number
  penalty_time: number
  problem_count: number
  team_count: number
  groups: OjRawGroupInfo[]
  state: Record<string, unknown>
}

export interface RollcallPayload {
  source: string
  contest_id: number
  contest_name: string
  data: AnyRollcallData
  warnings: string[]
  freeze_enabled: boolean
  pending_count: number
}

export interface RollcallSnapshotResult {
  slot: RollcallSlotMeta
  warnings: string[]
  freeze_enabled: boolean
  pending_count: number
  pending_judgements?: number
  source?: string
  offline?: boolean
}

export interface OjDirectPullPayload {
  oj_config_id: number
  oj_contest_id: string
  slot: number
  overwrite: boolean
  title?: string
  freeze_minutes?: number
  group_rules?: OjGroupRule[]
  medal_config?: MedalConfig | null
  auto_refresh_enabled?: boolean
  auto_refresh_interval_sec?: number
}

export interface SlotRuleUpdatePayload {
  title?: string
  freeze_minutes?: number
  group_rules?: OjGroupRule[]
  medal_config?: MedalConfig | null
}

export interface PlatformRollcallRuleOverride {
  title?: string | null
  freeze_minutes?: number | null
  group_rules?: OjGroupRule[]
  medal_config?: MedalConfig | null
  raw_groups?: OjRawGroupInfo[]
}

export interface PlatformRollcallDefaultGroupSummary {
  id: string
  name: string
  role: GroupRole
  team_count: number
  starred?: boolean
  hidden?: boolean
}

export interface PlatformRollcallDefaultRuleSummary {
  freeze_minutes: number
  medal_config?: MedalConfig | null
  groups?: PlatformRollcallDefaultGroupSummary[]
}

export interface PlatformRollcallMeta {
  contest_id: number
  contest_name: string
  contest_status: string
  has_oj: boolean
  oj_config_id: number | null
  oj_config_name: string | null
  oj_contest_id: string | null
  has_snapshot: boolean
  source:
    | 'platform_oj'
    | 'oj_sync'
    | 'auto_refresh'
    | 'live_tracker'
    | 'scoreboard_sync'
    | 'archive'
    | 'archive_override'
    | 'resolver_cache'
    | 'offline_recalc'
    | null
  saved_at: string | null
  team_count: number
  problem_count: number
  pending_count: number
  pending_judgements: number
  freeze_enabled: boolean
  freeze_minutes: number | null
  default_freeze_minutes: number
  auto_refresh_enabled: boolean
  auto_refresh_interval_sec: number
  auto_stopped_reason: string | null
  delegated_to_live_tracker?: boolean
  last_success_at: string | null
  last_attempt_at: string | null
  last_attempt_ok: boolean | null
  last_error: string | null
  data_revision: number
  has_raw_feed: boolean
  has_rule_override: boolean
  rule_override: PlatformRollcallRuleOverride | null
  default_rule_summary: PlatformRollcallDefaultRuleSummary | null
}

export interface PlatformRollcallRuleUpdatePayload {
  title?: string
  freeze_minutes: number
  group_rules: OjGroupRule[]
  medal_config?: MedalConfig | null
}

function qs(params: Record<string, string | number | boolean | undefined>) {
  const p = new URLSearchParams()
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined) p.set(k, String(v))
  }
  const s = p.toString()
  return s ? `?${s}` : ''
}

async function unwrap<T>(res: Response): Promise<T> {
  if (!res.ok) {
    let detail = `${res.status} ${res.statusText}`
    try {
      const body = await res.json()
      if (body?.detail) detail = String(body.detail)
    } catch {
      // ignore non-json
    }
    throw new Error(detail)
  }
  return res.json() as Promise<T>
}

/** 列出全部 8 个槽位（含空槽）。 */
export async function listRollcallSlots(): Promise<RollcallSlotMeta[]> {
  return unwrap<RollcallSlotMeta[]>(await fetch('/api/rollcall/slots', { credentials: 'include' }))
}

/** 读一个槽位的完整滚榜数据。空槽 → 404。 */
export async function readRollcallSlot(slot: number): Promise<{
  slot: RollcallSlotMeta
  data: AnyRollcallData
}> {
  return unwrap(await fetch(`/api/rollcall/slots/${slot}`, { credentials: 'include' }))
}

/** 清空槽位。 */
export async function clearRollcallSlot(slot: number): Promise<void> {
  const res = await fetch(`/api/rollcall/slots/${slot}`, {
    method: 'DELETE',
    credentials: 'include',
  })
  if (!res.ok) throw new Error(`清空槽位 ${slot} 失败：${res.status}`)
}

/** 拉 OJ 实时数据 → 播放台数据（不入槽）。 */
export async function previewRollcall(contestId: number, allowPending = false): Promise<RollcallPayload> {
  return unwrap<RollcallPayload>(await fetch(
    `/api/rollcall/preview/${contestId}${qs({ allow_pending: allowPending || undefined })}`,
    { method: 'POST', credentials: 'include' },
  ))
}

/** 拉 OJ 实时数据并存入槽位。 */
export async function snapshotRollcall(
  contestId: number,
  slot: number,
  overwrite = false,
  allowPending = false,
): Promise<RollcallSnapshotResult> {
  return unwrap(await fetch(
    `/api/rollcall/snapshot/${contestId}${qs({ slot, overwrite, allow_pending: allowPending || undefined })}`,
    { method: 'POST', credentials: 'include' },
  ))
}

/** 用已有缓存（draft / last_good）组装并入槽 —— 不连 OJ。 */
export async function snapshotFromCache(
  contestId: number,
  slot: number,
  source: 'draft' | 'last_good' = 'last_good',
  overwrite = false,
): Promise<RollcallSnapshotResult> {
  return unwrap(await fetch(
    `/api/rollcall/snapshot-from-cache/${contestId}${qs({ slot, source, overwrite })}`,
    { method: 'POST', credentials: 'include' },
  ))
}

/** 探查指定 OJ 实例上的某场 DOMjudge 比赛（时长、默认封榜、真实组别与人数）。 */
export async function inspectOjContest(
  ojConfigId: number,
  ojContestId: string,
): Promise<OjContestInspectResult> {
  return unwrap(await fetch(
    `/api/rollcall/oj/${ojConfigId}/contests/${encodeURIComponent(ojContestId)}/inspect`,
    { credentials: 'include' },
  ))
}

/** 直接拉取 DOMjudge 已有比赛存入滚榜槽位。 */
export async function pullOjContestToSlot(payload: OjDirectPullPayload): Promise<RollcallSnapshotResult> {
  return unwrap(await fetch('/api/rollcall/oj/pull', {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  }))
}

/** 手动刷新已绑定 DOMjudge 比赛的槽位。 */
export async function refreshRollcallSlot(slot: number): Promise<RollcallSnapshotResult> {
  return unwrap(await fetch(`/api/rollcall/slots/${slot}/refresh`, {
    method: 'POST',
    credentials: 'include',
  }))
}

/** 修改槽位规则并基于本地 raw-feed 100% 离线重算。 */
export async function updateSlotRulesOffline(
  slot: number,
  payload: SlotRuleUpdatePayload,
): Promise<RollcallSnapshotResult> {
  return unwrap(await fetch(`/api/rollcall/slots/${slot}/rules`, {
    method: 'PUT',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  }))
}

/** 开关槽位后台静默自动更新及周期。 */
export async function updateSlotAutoRefresh(
  slot: number,
  enabled: boolean,
  intervalSec?: number,
): Promise<RollcallSlotMeta> {
  return unwrap(await fetch(`/api/rollcall/slots/${slot}/auto-refresh`, {
    method: 'PUT',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ enabled, interval_sec: intervalSec }),
  }))
}

/** 从本地导入 .rboard.json 到指定槽位。 */
export async function importRollcallSlotJson(
  slot: number,
  data: Record<string, unknown>,
  overwrite = false,
  title?: string,
): Promise<{ slot: RollcallSlotMeta }> {
  return unwrap(await fetch(`/api/rollcall/slots/${slot}/import-json${qs({ overwrite })}`, {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ title, data }),
  }))
}

/** 单槽导出 .rboard.json 下载链接。 */
export function exportRollcallSlotJsonUrl(slot: number): string {
  return `/api/rollcall/slots/${slot}/export-json`
}

// ==================== 平台比赛滚榜 ====================

/** 列出全部平台比赛的滚榜快照与自动更新状态。 */
export async function listPlatformRollcallContests(): Promise<PlatformRollcallMeta[]> {
  return unwrap<PlatformRollcallMeta[]>(await fetch('/api/rollcall/contests', { credentials: 'include' }))
}

/** 读取指定平台比赛的离线滚榜快照。 */
export async function readPlatformRollcallContest(contestId: number): Promise<{
  meta: PlatformRollcallMeta
  data: AnyRollcallData
}> {
  return unwrap(await fetch(`/api/rollcall/contests/${contestId}`, { credentials: 'include' }))
}

/** 立即同步指定平台比赛的最新赛果到滚榜离线快照。 */
export async function syncPlatformRollcallContest(contestId: number): Promise<{
  meta: PlatformRollcallMeta
  pending_count: number
  pending_judgements: number
}> {
  return unwrap(await fetch(`/api/rollcall/contests/${contestId}/sync`, {
    method: 'POST',
    credentials: 'include',
  }))
}

/** 更新平台比赛滚榜快照的后台静默自动更新开关与周期。 */
export async function updatePlatformRollcallAutoRefresh(
  contestId: number,
  enabled: boolean,
  intervalSec?: number,
): Promise<{ meta: PlatformRollcallMeta }> {
  return unwrap(await fetch(`/api/rollcall/contests/${contestId}/auto-refresh`, {
    method: 'PUT',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ enabled, interval_sec: intervalSec }),
  }))
}

/** 离线应用临时滚榜规则重算平台比赛快照（不修改「比赛管理」原配置）。 */
export async function updatePlatformRollcallRules(
  contestId: number,
  payload: PlatformRollcallRuleUpdatePayload,
): Promise<{ meta: PlatformRollcallMeta; pending_count: number }> {
  return unwrap(await fetch(`/api/rollcall/contests/${contestId}/rules`, {
    method: 'PUT',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(payload),
  }))
}

/** 清除临时滚榜规则并恢复平台默认配置重算快照。 */
export async function resetPlatformRollcallRules(
  contestId: number,
): Promise<{ meta: PlatformRollcallMeta; pending_count: number }> {
  return unwrap(await fetch(`/api/rollcall/contests/${contestId}/rules`, {
    method: 'DELETE',
    credentials: 'include',
  }))
}

/** 平台比赛滚榜快照导出 .rboard.json 下载链接。 */
export function exportPlatformRollcallJsonUrl(contestId: number): string {
  return `/api/rollcall/contests/${contestId}/export-json`
}
