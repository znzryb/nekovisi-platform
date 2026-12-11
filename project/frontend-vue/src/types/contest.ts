// 比赛工作流类型 — 契约对齐 project/frontend/src/types/contest.ts + 后端 ContestsController 实测

// ─── 比赛 ─────────────────────────────────────────────────────

export type ContestStatus = 'preparing' | 'running' | 'finished' | 'archiving' | 'archived'

export interface GroupRoomMapping {
  group_name: string
  room_ids: number[]
}

export interface Contest {
  id: number
  name: string
  prefix: string
  status: ContestStatus
  form_id: number
  oj_config_id: number | null
  oj_contest_id: string | null
  oj_warmup_id: string | null
  password_length: number
  start_time: string | null
  duration: string | null
  freeze_duration: string | null
  penalty_time: number
  warmup_start_time: string | null
  warmup_duration: string | null
  is_public: boolean
  export_fields: string[]
  medal_config: MedalConfig | null
  room_ids: number[]
  group_mappings: GroupRoomMapping[]
  registration_count: number
  assigned_count: number
  account_count: number
  contest_account_count?: number
  created_at: string
  updated_at: string
}

/** GET /api/contests/ 列表项（后端仅返回这些字段；assigned/account 由详情接口补充） */
export interface ContestListItem {
  id: number
  name: string
  status: ContestStatus
  form_name: string
  registration_count: number
  created_at: string
  /** 关联报名表 ID（供抽奖页等一次拉取直接关联字段） */
  form_id?: number | null
  /** 关联 OJ 配置 ID */
  oj_config_id?: number | null
  /** 关联 OJ 比赛 ID */
  oj_contest_id?: string | null
  /** 是否已关联有效 OJ 比赛 */
  has_oj?: boolean
  /** 比赛时长，如 "5:00:00"（2026-10-04 加，供滚榜设置页显示） */
  duration?: string
  /** 封榜时长，如 "1:00:00"；空 = 无封榜期，滚榜无内容可揭晓 */
  freeze_duration?: string
}

export interface ContestCreate {
  name: string
  prefix: string
  form_id: number
  oj_config_id?: number | null
  room_ids?: number[]
  start_time?: string
  duration?: string
  freeze_duration?: string
  penalty_time?: number
  warmup_start_time?: string
  warmup_duration?: string
}

export const CONTEST_STATUS_LABELS: Record<ContestStatus, string> = {
  preparing: '准备中',
  running: '进行中',
  finished: '已结束',
  archiving: '归档清理中',
  archived: '已归档',
}

/** 状态迁移表（与后端 VALID_TRANSITIONS 一致） */
export const VALID_TRANSITIONS: Record<ContestStatus, ContestStatus[]> = {
  preparing: ['running'],
  running: ['preparing', 'finished'],
  finished: ['running', 'archived'],
  archiving: ['finished'],
  archived: [],
}

export const TRANSITION_CONSEQUENCES: Record<string, string> = {
  'preparing→running': '切换后将无法重新分配已有座位和账号，只能进行增量操作。',
  'running→preparing': '回退到准备中，可重新分配座位和账号。',
  'running→finished': '切换后比赛数据将变为只读。',
  'finished→running': '回退到进行中，可继续增量操作。',
  'finished→archived': '先保存并校验比赛档案，再清理本场 DOMjudge 队伍、用户和比赛。共享组织与组别保留；历史赛果和滚榜可从档案读取。',
  'archiving→finished': '申请停止后续归档清理，回退到已结束。已经发出的删除无法撤回；比赛档案保留。',
}

// ─── 座位分配 ─────────────────────────────────────────────────

export interface SeatAssignment {
  id: number
  seat_id: number
  seat_label: string
  seat_no?: number | null
  seat_coordinate?: string
  room_id: number
  room_name: string
  registration_id: number
  registration_data: Record<string, string>
  account_username?: string | null
  push_status?: AccountPushStatus | null
}

export interface UnassignedParticipant {
  registration_id: number
  source: string
  group: string
  registration_data: Record<string, string>
  account_username?: string | null
  push_status?: AccountPushStatus | null
}

export interface ManualAssignSeatResult {
  ok: boolean
  action: 'assigned' | 'moved' | 'swapped' | 'unchanged'
  affected_registration_ids: number[]
  accounts_marked_pending: number
}

export interface UnassignSeatResult {
  ok: boolean
  registration_id: number | null
  accounts_marked_pending: number
}

export interface RoomLayoutSeat {
  id: number
  x: number
  y: number
  seat_no: number | null
  disabled?: boolean
  disabled_reason?: string | null
}

export interface RoomAssignmentGroup {
  room_id: number
  room_name: string
  total_seats: number
  disabled_count?: number
  assigned_count: number
  assignments: SeatAssignment[]
  seats?: RoomLayoutSeat[]
  // 机房可用性元信息（与 RoomResponse.assignable 同源）— SeatAssignmentTab 用此禁用按钮 + 显示琥珀 banner
  assignable?: boolean
  assignable_issue?: 'empty' | 'no_numbers' | 'duplicate_numbers' | 'all_disabled' | null
}

export interface OjRemoteContestInfo {
  external_id: string
  reachable: boolean
  exists: boolean
  cid?: number | string
  remote_name?: string
  remote_start_time?: string
  remote_duration?: string
  remote_freeze_duration?: string
  remote_penalty_time?: number
  remote_frozen?: boolean
  remote_finalized?: boolean
  state?: Record<string, string | null> | null
  recommended_status?: ContestStatus | null
  diffs?: string[]
  has_drift?: boolean
  error?: string
}

export interface OjContestStatusResponse {
  local_status: ContestStatus
  oj_config_id: number | null
  reachable: boolean
  error?: string | null
  contest?: OjRemoteContestInfo | null
  warmup?: OjRemoteContestInfo | null
  recommended_status?: ContestStatus | null
  status_mismatch: boolean
  status_hint?: string | null
  has_config_drift: boolean
}

export interface SeatAssignmentsResponse {
  rooms: RoomAssignmentGroup[]
  unassigned_count: number
  unassigned?: UnassignedParticipant[]
}

export interface AssignSeatsResult {
  assigned_count: number
  errors: string[]
}

// ─── 比赛内统一选手管理 ───────────────────────────────────────

export interface ContestParticipant {
  registration_id: number
  source: string
  group: string
  starred: boolean
  display_name: string
  data: Record<string, string>
  seat_assignment_id: number | null
  room_id: number | null
  room_name: string | null
  seat_id: number | null
  seat_label: string | null
  seat_no: number | null
  contest_account_id: number | null
  username: string | null
  password: string | null
  push_status: AccountPushStatus | null
  push_error: string | null
  pushed_at: string | null
  warmup_username: string | null
  warmup_push_status: AccountPushStatus | null
  created_at: string | null
}

export interface ContestParticipantsSummary {
  total: number
  seated_count: number
  unseated_count: number
  account_count: number
  missing_account_count: number
  pending_push_count: number
  pushed_count: number
  failed_count: number
}

export interface ContestParticipantsResponse {
  form_id: number
  form_name: string
  fields: Array<{ key: string; label: string; required?: boolean; type?: string }>
  sources: string[]
  source_groups: Record<string, string>
  starred_groups: string[]
  summary: ContestParticipantsSummary
  participants: ContestParticipant[]
}

export interface AddContestParticipantPayload {
  source: string
  data: Record<string, unknown>
  seat_mode?: 'auto' | 'manual' | 'none'
  seat_id?: number | null
  auto_mode?: string
  generate_account?: boolean
}

export interface AddContestParticipantResult {
  ok: boolean
  registration_id: number
  display_name: string
  room_name: string | null
  seat_label: string | null
  username: string | null
  password: string | null
  generated_accounts: number
  warnings: string[]
}

export interface IncrementalSyncResult {
  assigned_seats: number
  generated_accounts: number
  warnings: string[]
}

// ─── 账号 ─────────────────────────────────────────────────────

export type AccountPushStatus = 'pending' | 'pushing' | 'pushed' | 'failed'

export type AccountType = 'warmup' | 'contest'

export const ACCOUNT_TYPE_LABELS: Record<AccountType, string> = {
  warmup: '热身赛',
  contest: '正赛',
}

export interface ContestAccount {
  id: number
  account_type: AccountType
  username: string
  password: string
  display_name: string
  seat_label: string | null
  room_name: string | null
  registration_data: Record<string, string>
  push_status: AccountPushStatus
  push_error: string | null
  pushed_at: string | null
}

export interface GenerateAccountsResult {
  generated_count: number
  errors: string[]
}

export interface PushTaskStatus {
  status: 'idle' | 'running' | 'completed' | 'failed'
  total: number
  success: number
  failed: number
  errors: string[]
  started_at: string | null
  finished_at: string | null
}

export interface CleanupStatus {
  status: 'idle' | 'running' | 'completed' | 'failed'
  deleted: number
  failed: number
  errors: string[]
  started_at: string | null
  finished_at: string | null
}

export interface VerifyPushIssue {
  username: string
  display_name: string
  issue: string
  detail: string
}

export interface VerifyPushResult {
  total_checked: number
  consistent: number
  issues: VerifyPushIssue[]
  orphans: VerifyPushIssue[]
}

export interface FixPushResult {
  fixed: number
  deleted_orphans: number
  errors: string[]
}

// ─── 导出 ─────────────────────────────────────────────────────

export interface ExportCheckResult {
  total_registrations: number
  assigned_count: number
  unassigned_count: number
  warnings: string[]
  room_stats: Array<{ room_id: number; room_name: string; total_seats: number; assigned: number }>
}

// ─── 榜单（契约对齐 project/frontend/src/types/scoreboard.ts） ──

export interface ScoreboardProblem {
  id: string
  label: string
  name: string
  color?: string
}

export interface ProblemResult {
  problem_id: string
  num_judged: number
  num_pending: number
  solved: boolean
  time: number
  first_to_solve: boolean
}

export interface ScoreboardRow {
  rank: number | null
  team_id: string
  team_name: string
  organization: string
  num_solved: number
  total_time: number
  problems: ProblemResult[]
  registration_data: Record<string, string>
  medal: 'gold' | 'silver' | 'bronze' | null
  group?: string | null
  starred?: boolean
  has_submitted?: boolean
  submission_count?: number
}

export interface ScoreboardState {
  started?: string
  frozen?: string
  ended?: string
  thawed?: string
  finalized?: string
}

export interface ScoreboardData {
  rows: ScoreboardRow[]
  problems: ScoreboardProblem[]
  contest_time: string
  state: ScoreboardState
  medal_config: MedalConfig | null
}

export type ScoreboardSource = 'draft' | 'last_good' | 'latest' | 'mock' | 'archived' | 'none'

export interface ScoreboardAutoRefreshStatus {
  enabled: boolean
  interval_sec: number
  auto_stopped_reason: string | null
  last_attempt_at: string | null
  last_attempt_ok: boolean | null
  last_error: string | null
  delegated_to_live_tracker: boolean
}

export interface ScoreboardLatestStoreMeta {
  exists: boolean
  fetched_at: string | null
  source: string | null
  has_pending: boolean
}

export interface LatestScoreboardResponse {
  scoreboard: ScoreboardData
  source:
    | 'oj_live'
    | 'manual_refresh'
    | 'scoreboard_fetch'
    | 'auto_refresh'
    | 'live_tracker'
    | 'rollcall_sync'
    | 'resolver_last_good'
    | 'resolver_draft'
    | 'resolver_cache'
    | 'archived'
    | string
  fetched_at: string | null
  from_cache: boolean
  stale_fallback: boolean
  archived: boolean
  has_pending: boolean
  warning: string | null
  auto_refresh: ScoreboardAutoRefreshStatus
}

export interface ScoreboardCacheResponse {
  has_draft: boolean
  has_last_good: boolean
  current_default: 'last_good' | 'draft' | 'none'
  draft: { source: 'oj'; created_at: string; team_count: number; problem_count: number; warnings: string[] } | null
  last_good: { source: 'oj'; created_at: string; team_count: number; problem_count: number; warnings: string[] } | null
  scoreboard: ScoreboardData | null
  auto_refresh?: ScoreboardAutoRefreshStatus
  latest_store?: ScoreboardLatestStoreMeta | null
}

export interface GroupMedalConfig {
  gold: number
  gold_max: number
  silver: number
  silver_max: number
  bronze: number
  bronze_max: number
}

export interface MedalConfig {
  mode: 'percent' | 'count'
  gold: number
  silver: number
  bronze: number
  groups?: Record<string, GroupMedalConfig>
}

// ─── DOMjudge 同步 ────────────────────────────────────────────

export interface CreateOjContestsResult {
  contest: string | null
  warmup: string | null
  errors: string[]
}

// ─── 比赛题目管理（压缩包 / Polygon 导入 + 自动转换 OJ 题包） ──

export type ProblemSourceType = 'zip_polygon' | 'zip_domjudge' | 'polygon_api'
export type ProblemSyncStatus = 'pending' | 'synced' | 'failed'

export interface ContestProblem {
  id: number
  contest_id: number
  label: string
  ordinal: number
  short_name: string
  title: string
  color: string | null
  source_type: ProblemSourceType
  polygon_problem_id: string | null
  polygon_revision: number | null
  time_limit_ms: number
  memory_limit_mb: number
  sample_count: number
  secret_count: number
  checker_type: string
  interactive: boolean
  has_statement_pdf: boolean
  converted_format: string
  conversion_warnings: string[]
  oj_problem_id: string | null
  sync_status: ProblemSyncStatus
  sync_error: string | null
  synced_at: string | null
  created_at: string | null
  updated_at: string | null
}

export interface ContestProblemsResponse {
  target_oj_type: string
  can_push_to_oj: boolean
  oj_contest_id: string | null
  problems: ContestProblem[]
}

export interface UploadProblemsResult {
  uploaded_count: number
  problems: ContestProblem[]
  errors: string[]
}

export interface PolygonContestProblemItem {
  label: string
  problem_id: string
  name: string
  revision: number | null
  owner: string
}

export interface PolygonImportResult {
  imported_count: number
  problems: ContestProblem[]
  errors: string[]
}

export interface PushAllProblemsResult {
  synced_count: number
  failed_count: number
  errors: string[]
}
