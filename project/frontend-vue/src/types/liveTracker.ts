export type TrackerSourceType = 'contest' | 'oj_direct' | 'rollcall_slot'
export type TrackerMode = 'live' | 'replay'
export type CatchupMode = 'all' | 'new_only'
export type TaskRuleType = 'first_blood' | 'milestone' | 'problem_balloon'
export type TaskStatus = 'pending' | 'claimed' | 'delivered' | 'cancelled'

export interface LiveTrackerRule {
  id: string
  type: TaskRuleType
  name: string
  enabled: boolean
  item_label: string
  include_starred: boolean
  notify_enabled: boolean
  first_blood_scope?: 'global' | 'group'
  milestone_mode?: 'every_n' | 'explicit'
  milestone_step?: number
  milestone_targets?: number[]
  stock_limit?: number | null
}

export interface RoomGroupRoute {
  room_pattern: string
  group_id: string
  label?: string
}

export interface LiveTrackerBotConfig {
  onebot_enabled: boolean
  onebot_http_url: string
  onebot_access_token: string
  onebot_webhook_secret: string
  default_group_id: string
  test_group_id: string
  room_group_routes: RoomGroupRoute[]
  replay_send_mode: 'silent' | 'test_group_throttled'
  replay_throttle_ms: number
  reply_ack_enabled: boolean
  emoji_react_enabled?: boolean
  emoji_claimed_id?: string
  emoji_delivered_id?: string
  backlog_remind_enabled?: boolean
  backlog_remind_minutes?: number
  backlog_remind_count?: number
  backlog_remind_cooldown_sec?: number
  overdue_remind_enabled?: boolean
  overdue_remind_minutes?: number
  webhook_enabled: boolean
  webhook_type: 'wecom' | 'dingtalk' | 'feishu' | 'generic'
  webhook_url: string
  webhook_secret: string
  location_regex: string
  sound_enabled: boolean
  emergency_stopped?: boolean
}

export interface LiveTrackerSession {
  id: number
  title: string
  source_type: TrackerSourceType
  contest_id: number | null
  oj_config_id: number | null
  oj_contest_id: string | null
  rollcall_slot: number | null
  mode: TrackerMode
  auto_refresh_enabled: boolean
  auto_refresh_interval_sec: number
  catchup_mode: CatchupMode
  baseline_time_sec: number | null
  rules_config: LiveTrackerRule[]
  bot_config: LiveTrackerBotConfig
  last_sync_at: string | null
  last_attempt_at: string | null
  last_attempt_ok: boolean | null
  last_error: string | null
  data_revision: number
  contest_duration_sec: number
  penalty_time: number
  created_at: string
  updated_at: string
}

export interface TrackerProblemItem {
  id: string
  label: string
  name: string
  color: string
}

export interface TrackerTeamItem {
  id: string
  name: string
  display_name: string
  org: string
  group: string
  starred: boolean
  hidden: boolean
  room_id: number | null
  room_name: string | null
  seat_id: number | null
  seat_no: number | null
  seat_x: number | null
  seat_y: number | null
  location_text: string
}

export interface TrackerSubmissionItem {
  id: string
  team_id: string
  problem_id: string
  time_sec: number
  verdict: string
  solved: boolean
  penalty: boolean
}

export interface TrackerRoomSeat {
  id: number
  x: number
  y: number
  seat_no: number | null
  disabled?: boolean
  disabled_reason?: string | null
}

export interface TrackerRoomAssign {
  seat_id: number
  team_id: string
  team_name: string
  location_text: string
}

export interface TrackerRoomLayout {
  room_id: number
  room_name: string
  seats: TrackerRoomSeat[]
  assignments: TrackerRoomAssign[]
}

export interface LiveTrackerDataset {
  contest_name: string
  source_type: TrackerSourceType
  duration_sec: number
  penalty_time: number
  started_at: string | null
  frozen: boolean
  contest_time_sec: number | null
  synced_at: string | null
  problems: TrackerProblemItem[]
  teams: TrackerTeamItem[]
  submissions: TrackerSubmissionItem[]
  rooms: TrackerRoomLayout[]
}

export interface LiveTrackerTask {
  id: number
  session_id: number
  seq_no: number
  dedupe_key: string
  rule_id: string
  rule_type: TaskRuleType
  title: string
  item_label: string
  problem_id: string | null
  problem_label: string | null
  problem_color: string | null
  milestone_count: number | null
  team_id: string
  team_name: string
  team_org: string | null
  team_group: string | null
  team_starred: boolean
  room_id: number | null
  room_name: string | null
  seat_id: number | null
  seat_no: number | null
  seat_x: number | null
  seat_y: number | null
  location_text: string | null
  submission_id: string | null
  trigger_time_sec: number
  status: TaskStatus
  claimed_by: string | null
  claimed_by_qq: string | null
  claimed_at: string | null
  delivered_by: string | null
  delivered_at: string | null
  rejudge_anomaly: boolean
  anomaly_reason: string | null
  cancel_reason: string | null
  notified: boolean
  notified_at: string | null
  bot_message_id: string | null
  bot_group_id: string | null
  created_at: string
  updated_at: string
}

export interface LiveTrackerPushLog {
  id: number
  session_id: number
  task_id: number | null
  task_seq_no: number | null
  channel: 'onebot' | 'webhook' | 'simulated'
  event_type:
    | 'new_task'
    | 'rejudge_cancel'
    | 'reply_ack'
    | 'test'
    | 'pull_batch'
    | 'backlog_remind'
    | 'overdue_remind'
    | 'status_query'
    | 'room_bind'
    | (string & {})
  target: string | null
  message: string
  status: 'sent' | 'simulated' | 'failed'
  error_message: string | null
  remote_message_id: string | null
  created_at: string
}

export interface LiveTrackerRoomVolunteer {
  id: number
  session_id: number
  room_key: string
  volunteer_qq: string
  volunteer_name: string
  created_at: string
  updated_at: string
}

export interface PlatformSeatSummary {
  contest_id: number
  contest_name: string
  total_participants: number
  assigned_count: number
  room_count: number
  room_names: string[]
}

export interface LiveTrackerStateResponse {
  session: LiveTrackerSession
  dataset: LiveTrackerDataset | null
  tasks: LiveTrackerTask[]
  push_logs: LiveTrackerPushLog[]
  room_volunteers?: LiveTrackerRoomVolunteer[]
  has_custom_seat_map?: boolean
  dataset_has_oj_data?: boolean
  platform_seat_summary?: PlatformSeatSummary | null
}

export type LiveTrackerSessionState = LiveTrackerStateResponse
