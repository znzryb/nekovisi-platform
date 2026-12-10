import { request } from './http'

import type {
  AddContestParticipantPayload,
  AddContestParticipantResult,
  AssignSeatsResult,
  CleanupStatus,
  Contest,
  ContestCreate,
  ContestListItem,
  ContestParticipantsResponse,
  ContestProblem,
  ContestProblemsResponse,
  ContestStatus,
  CreateOjContestsResult,
  ExportCheckResult,
  FixPushResult,
  GenerateAccountsResult,
  GroupRoomMapping,
  IncrementalSyncResult,
  LatestScoreboardResponse,
  ManualAssignSeatResult,
  MedalConfig,
  OjContestStatusResponse,
  PolygonContestProblemItem,
  PolygonImportResult,
  PushAllProblemsResult,
  PushTaskStatus,
  ScoreboardAutoRefreshStatus,
  ScoreboardCacheResponse,
  ScoreboardData,
  SeatAssignmentsResponse,
  UnassignSeatResult,
  UploadProblemsResult,
  VerifyPushResult,
} from '@/types/contest'

// ─── 比赛 CRUD ────────────────────────────────────────────────

/** GET /api/contests/ */
export function listContests(): Promise<ContestListItem[]> {
  return request<ContestListItem[]>('/api/contests/')
}

/** GET /api/contests/{id}（完整详情，含计算字段） */
export function getContest(id: number): Promise<Contest> {
  return request<Contest>(`/api/contests/${id}`)
}

/** POST /api/contests/ */
export function createContest(data: ContestCreate): Promise<Contest> {
  return request<Contest>('/api/contests/', { method: 'POST', body: JSON.stringify(data) })
}

/** PUT /api/contests/{id}（部分字段） */
export function updateContest(id: number, data: Record<string, unknown>): Promise<Contest> {
  return request<Contest>(`/api/contests/${id}`, { method: 'PUT', body: JSON.stringify(data) })
}

/** DELETE /api/contests/{id} */
export function deleteContest(id: number): Promise<void> {
  return request<void>(`/api/contests/${id}`, { method: 'DELETE' })
}

/** PUT /api/contests/{id}/status */
export function updateContestStatus(id: number, status: ContestStatus): Promise<Contest> {
  return request<Contest>(`/api/contests/${id}/status`, { method: 'PUT', body: JSON.stringify({ status }) })
}

// ─── 组别-机房映射 ────────────────────────────────────────────

/** PUT /api/contests/{id}/group-mappings */
export function updateGroupMappings(id: number, mappings: GroupRoomMapping[]): Promise<Contest> {
  return request<Contest>(`/api/contests/${id}/group-mappings`, {
    method: 'PUT',
    body: JSON.stringify({ mappings }),
  })
}

// ─── 座位分配 ─────────────────────────────────────────────────

/** GET /api/contests/{id}/seat-assignments */
export function getSeatAssignments(id: number): Promise<SeatAssignmentsResponse> {
  return request<SeatAssignmentsResponse>(`/api/contests/${id}/seat-assignments`)
}

/** POST /api/contests/{id}/assign-seats?force=&mode= */
export function assignSeats(id: number, opts: { force?: boolean; mode?: string } = {}): Promise<AssignSeatsResult> {
  const params = new URLSearchParams()
  if (opts.force) params.set('force', 'true')
  if (opts.mode) params.set('mode', opts.mode)
  const qs = params.toString()
  return request<AssignSeatsResult>(`/api/contests/${id}/assign-seats${qs ? `?${qs}` : ''}`, { method: 'POST' })
}

/** DELETE /api/contests/{id}/seat-assignments */
export function clearSeatAssignments(id: number): Promise<{ ok: boolean; deleted_count: number }> {
  return request<{ ok: boolean; deleted_count: number }>(`/api/contests/${id}/seat-assignments`, { method: 'DELETE' })
}

/** PUT /api/contests/{id}/seat-assignments/manual（手动指定 / 移座 / 互换） */
export function manualAssignSeat(
  id: number,
  payload: { registration_id: number; seat_id: number; swap_if_occupied?: boolean },
): Promise<ManualAssignSeatResult> {
  return request<ManualAssignSeatResult>(`/api/contests/${id}/seat-assignments/manual`, {
    method: 'PUT',
    body: JSON.stringify(payload),
  })
}

/** DELETE /api/contests/{id}/seat-assignments/{assignmentId}（撤销单个座位） */
export function unassignSingleSeat(id: number, assignmentId: number): Promise<UnassignSeatResult> {
  return request<UnassignSeatResult>(`/api/contests/${id}/seat-assignments/${assignmentId}`, {
    method: 'DELETE',
  })
}

// ─── 比赛内统一选手管理 ───────────────────────────────────────

/** GET /api/contests/{id}/participants */
export function listContestParticipants(id: number): Promise<ContestParticipantsResponse> {
  return request<ContestParticipantsResponse>(`/api/contests/${id}/participants`)
}

/** POST /api/contests/{id}/participants（一站式新增选手 + 落座 + 生成账号） */
export function addContestParticipant(
  id: number,
  payload: AddContestParticipantPayload,
): Promise<AddContestParticipantResult> {
  return request<AddContestParticipantResult>(`/api/contests/${id}/participants`, {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

/** PATCH /api/contests/{id}/participants/{registrationId}（受控修正信息） */
export function updateContestParticipant(
  id: number,
  registrationId: number,
  data: Record<string, unknown>,
): Promise<{ ok: boolean; registration_id: number; display_name: string; accounts_marked_pending: number }> {
  return request(`/api/contests/${id}/participants/${registrationId}`, {
    method: 'PATCH',
    body: JSON.stringify({ data }),
  })
}

/** POST /api/contests/{id}/incremental-sync?mode=（一键增量补座 + 补账号） */
export function incrementalSyncContest(id: number, mode = 'sequential'): Promise<IncrementalSyncResult> {
  const qs = new URLSearchParams({ mode }).toString()
  return request<IncrementalSyncResult>(`/api/contests/${id}/incremental-sync?${qs}`, {
    method: 'POST',
  })
}

// ─── 账号生成 / 推送 / 核验 ───────────────────────────────────

/** GET /api/contests/{id}/accounts */
export function getContestAccounts(id: number): Promise<import('@/types/contest').ContestAccount[]> {
  return request<import('@/types/contest').ContestAccount[]>(`/api/contests/${id}/accounts`)
}

/** POST /api/contests/{id}/generate-accounts */
export function generateAccounts(id: number, passwordLength?: number): Promise<GenerateAccountsResult> {
  return request<GenerateAccountsResult>(`/api/contests/${id}/generate-accounts`, {
    method: 'POST',
    body: JSON.stringify({ password_length: passwordLength }),
  })
}

/** POST /api/contests/{id}/push-to-oj?account_type=&force= */
export function pushToOj(id: number, accountType = 'all', force = false): Promise<{ ok: boolean; message: string }> {
  const params = new URLSearchParams({ account_type: accountType })
  if (force) params.set('force', 'true')
  return request<{ ok: boolean; message: string }>(`/api/contests/${id}/push-to-oj?${params.toString()}`, {
    method: 'POST',
  })
}

/** GET /api/contests/{id}/push-status?account_type= */
export function getPushStatus(id: number, accountType = 'all'): Promise<PushTaskStatus> {
  return request<PushTaskStatus>(`/api/contests/${id}/push-status?account_type=${accountType}`)
}

/** GET /api/contests/{id}/verify-push?account_type= */
export function verifyPush(id: number, accountType = 'all'): Promise<VerifyPushResult> {
  return request<VerifyPushResult>(`/api/contests/${id}/verify-push?account_type=${accountType}`)
}

/** POST /api/contests/{id}/fix-push?account_type= */
export function fixPush(id: number, accountType = 'all'): Promise<FixPushResult> {
  return request<FixPushResult>(`/api/contests/${id}/fix-push?account_type=${accountType}`, { method: 'POST' })
}

// ─── 归档清理 ─────────────────────────────────────────────────

/** GET /api/contests/{id}/cleanup-status */
export function getCleanupStatus(id: number): Promise<CleanupStatus> {
  return request<CleanupStatus>(`/api/contests/${id}/cleanup-status`)
}

/** POST /api/contests/{id}/cleanup */
export function startCleanup(id: number): Promise<{ ok: boolean; message: string }> {
  return request<{ ok: boolean; message: string }>(`/api/contests/${id}/cleanup`, { method: 'POST' })
}

// ─── DOMjudge 同步 ────────────────────────────────────────────

/** POST /api/contests/{id}/create-oj-contests */
export function createOjContests(id: number): Promise<CreateOjContestsResult> {
  return request<CreateOjContestsResult>(`/api/contests/${id}/create-oj-contests`, { method: 'POST' })
}

/** GET /api/contests/{id}/oj-status */
export function getOjStatus(id: number): Promise<OjContestStatusResponse> {
  return request<OjContestStatusResponse>(`/api/contests/${id}/oj-status`)
}

/** POST /api/contests/{id}/sync-status-from-oj */
export function syncStatusFromOj(id: number): Promise<Contest> {
  return request<Contest>(`/api/contests/${id}/sync-status-from-oj`, { method: 'POST' })
}

// ─── 导出 ─────────────────────────────────────────────────────

/** GET /api/contests/{id}/export-check */
export function getExportCheck(id: number): Promise<ExportCheckResult> {
  return request<ExportCheckResult>(`/api/contests/${id}/export-check`)
}

/** PUT /api/contests/{id}/export-fields */
export function updateExportFields(id: number, fields: string[]): Promise<{ ok: boolean }> {
  return request<{ ok: boolean }>(`/api/contests/${id}/export-fields`, {
    method: 'PUT',
    // 后端改用 ExportFieldsUpdateRequest wrapper，body 形状从裸数组变成 { fields: [...] }
    body: JSON.stringify({ fields }),
  })
}

/** POST /api/contests/{id}/export（二进制流 → 直接触发下载） */
export async function exportPrintTable(
  id: number,
  contestName: string,
  data: { format: 'excel' | 'pdf'; fields: string[]; room_ids: number[] | null; account_type?: 'contest' | 'warmup' },
): Promise<void> {
  const res = await fetch(`/api/contests/${id}/export`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(data),
  })
  if (!res.ok) {
    let detail = `${res.status} ${res.statusText}`
    try {
      const body = await res.json()
      if (body.detail) detail = body.detail
    } catch {
      /* ignore */
    }
    throw new Error(detail)
  }
  const blob = await res.blob()
  const ext = data.format === 'excel' ? 'xlsx' : 'pdf'
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `${contestName}_打印表.${ext}`
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

// ─── 榜单 ─────────────────────────────────────────────────────

/** GET /api/contests/{id}/scoreboard */
export function getScoreboard(id: number): Promise<ScoreboardData> {
  return request<ScoreboardData>(`/api/contests/${id}/scoreboard`)
}

/** GET /api/contests/{id}/scoreboard/latest?refresh=false */
export function getLatestScoreboard(id: number, refresh = false): Promise<LatestScoreboardResponse> {
  const qs = refresh ? '?refresh=true' : '?refresh=false'
  return request<LatestScoreboardResponse>(`/api/contests/${id}/scoreboard/latest${qs}`)
}

/** PUT /api/contests/{id}/scoreboard/auto-refresh */
export function updateScoreboardAutoRefresh(
  id: number,
  payload: { enabled: boolean; interval_sec?: number },
): Promise<{ ok: boolean; auto_refresh: ScoreboardAutoRefreshStatus }> {
  return request<{ ok: boolean; auto_refresh: ScoreboardAutoRefreshStatus }>(
    `/api/contests/${id}/scoreboard/auto-refresh`,
    {
      method: 'PUT',
      body: JSON.stringify(payload),
    },
  )
}

/** POST /api/contests/{id}/scoreboard/fetch */
export function fetchScoreboard(
  id: number,
  allowPending = false,
): Promise<{ source: 'draft'; scoreboard: ScoreboardData; warnings: string[] }> {
  const qs = allowPending ? '?allow_pending=true' : ''
  return request<{ source: 'draft'; scoreboard: ScoreboardData; warnings: string[] }>(
    `/api/contests/${id}/scoreboard/fetch${qs}`,
    { method: 'POST' },
  )
}

/** GET /api/contests/{id}/scoreboard/cache */
export function getScoreboardCache(id: number): Promise<ScoreboardCacheResponse> {
  return request<ScoreboardCacheResponse>(`/api/contests/${id}/scoreboard/cache`)
}

/** POST /api/contests/{id}/scoreboard/restore-last-good */
export function restoreLastGood(id: number): Promise<{ has_last_good: boolean; scoreboard: ScoreboardData }> {
  return request<{ has_last_good: boolean; scoreboard: ScoreboardData }>(
    `/api/contests/${id}/scoreboard/restore-last-good`,
    { method: 'POST' },
  )
}

/** PUT /api/contests/{id}/medal-config */
export function updateMedalConfig(id: number, config: MedalConfig): Promise<{ ok: boolean; medal_config: MedalConfig }> {
  return request<{ ok: boolean; medal_config: MedalConfig }>(`/api/contests/${id}/medal-config`, {
    method: 'PUT',
    body: JSON.stringify(config),
  })
}

/** POST /api/contests/{id}/mock-generate */
export function mockGenerate(id: number): Promise<ScoreboardData & { mock: boolean }> {
  return request<ScoreboardData & { mock: boolean }>(`/api/contests/${id}/mock-generate`, { method: 'POST' })
}

/** POST /api/contests/{id}/scoreboard/export（二进制流 → 下载） */
export async function exportScoreboard(id: number, contestName: string, medalConfig: MedalConfig): Promise<void> {
  const res = await fetch(`/api/contests/${id}/scoreboard/export`, {
    method: 'POST',
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ medal_config: medalConfig }),
  })
  if (!res.ok) {
    let detail = `${res.status}`
    try {
      const b = await res.json()
      if (b.detail) detail = b.detail
    } catch {
      /* ignore */
    }
    throw new Error(detail)
  }
  const blob = await res.blob()
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `${contestName}_榜单.xlsx`
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

// ─── Resolver / 现场操控台 ────────────────────────────────────

export interface ResolverStatus {
  running: boolean
  ready?: boolean
}

export function getResolverStatus(id: number): Promise<ResolverStatus> {
  return request<ResolverStatus>(`/api/contests/${id}/resolver/status`)
}

export function startResolver(id: number, payload: Record<string, unknown>): Promise<{
  ok: boolean
  pid: number
  test_mode: boolean
  warnings: string[]
  event_feed_path: string
}> {
  return request(`/api/contests/${id}/resolver/start`, {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function stopResolver(id: number): Promise<{ ok: boolean }> {
  return request<{ ok: boolean }>(`/api/contests/${id}/resolver/stop`, { method: 'POST' })
}

// ─── 比赛题目管理 ─────────────────────────────────────────────

/** GET /api/contests/{id}/problems */
export function listContestProblems(id: number): Promise<ContestProblemsResponse> {
  return request<ContestProblemsResponse>(`/api/contests/${id}/problems`)
}

/** POST /api/contests/{id}/problems/upload（支持多选 Polygon / DOMjudge ZIP 题包） */
export async function uploadContestProblems(
  id: number,
  files: File[],
  autoPush = false,
): Promise<UploadProblemsResult> {
  const form = new FormData()
  for (const file of files) {
    form.append('files', file)
  }
  form.append('auto_push', String(autoPush))

  const res = await fetch(`/api/contests/${id}/problems/upload`, {
    method: 'POST',
    credentials: 'same-origin',
    body: form,
  })
  const text = await res.text()
  let parsed: unknown = null
  try {
    parsed = text ? JSON.parse(text) : null
  } catch {
    parsed = null
  }
  if (!res.ok) {
    const detail = (parsed as { detail?: string } | null)?.detail || `上传失败（HTTP ${res.status}）`
    throw new Error(detail)
  }
  return parsed as UploadProblemsResult
}

/** POST /api/contests/{id}/problems/polygon/contest-preview */
export function previewPolygonContest(
  id: number,
  payload: { base_url?: string; api_key: string; api_secret: string; polygon_contest_id: string },
): Promise<{ problems: PolygonContestProblemItem[] }> {
  return request<{ problems: PolygonContestProblemItem[] }>(`/api/contests/${id}/problems/polygon/contest-preview`, {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

/** POST /api/contests/{id}/problems/polygon/import */
export function importPolygonProblems(
  id: number,
  payload: {
    base_url?: string
    api_key: string
    api_secret: string
    auto_push?: boolean
    items?: Array<{ problem_id: string; label?: string }>
    problem_id?: string
    label?: string
  },
): Promise<PolygonImportResult> {
  return request<PolygonImportResult>(`/api/contests/${id}/problems/polygon/import`, {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

/** PATCH /api/contests/{id}/problems/{problemId}（更新元信息并自动重打包） */
export function updateContestProblem(
  id: number,
  problemId: number,
  payload: {
    label?: string
    title?: string
    color?: string | null
    ordinal?: number
    time_limit_ms?: number
    memory_limit_mb?: number
  },
): Promise<ContestProblem> {
  return request<ContestProblem>(`/api/contests/${id}/problems/${problemId}`, {
    method: 'PATCH',
    body: JSON.stringify(payload),
  })
}

/** POST /api/contests/{id}/problems/{problemId}/push */
export function pushContestProblem(id: number, problemId: number): Promise<ContestProblem> {
  return request<ContestProblem>(`/api/contests/${id}/problems/${problemId}/push`, {
    method: 'POST',
  })
}

/** POST /api/contests/{id}/problems/push-all */
export function pushAllContestProblems(id: number, force = false): Promise<PushAllProblemsResult> {
  const qs = force ? '?force=true' : ''
  return request<PushAllProblemsResult>(`/api/contests/${id}/problems/push-all${qs}`, {
    method: 'POST',
  })
}

/** DELETE /api/contests/{id}/problems/{problemId} */
export function deleteContestProblem(id: number, problemId: number): Promise<{ ok: boolean }> {
  return request<{ ok: boolean }>(`/api/contests/${id}/problems/${problemId}`, {
    method: 'DELETE',
  })
}

export function getProblemPackageDownloadUrl(id: number, problemId: number, kind: 'converted' | 'source' = 'converted'): string {
  return `/api/contests/${id}/problems/${problemId}/download?kind=${kind}`
}

export function getProblemStatementUrl(id: number, problemId: number): string {
  return `/api/contests/${id}/problems/${problemId}/statement`
}
