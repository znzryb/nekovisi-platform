import { request } from './http'
import type {
  CatchupMode,
  LiveTrackerBotConfig,
  LiveTrackerRoomVolunteer,
  LiveTrackerRule,
  LiveTrackerSession,
  LiveTrackerStateResponse,
  LiveTrackerTask,
  TrackerMode,
  TrackerSourceType,
} from '@/types/liveTracker'

export interface CreateTrackerSessionPayload {
  title?: string
  source_type: TrackerSourceType
  contest_id?: number | null
  oj_config_id?: number | null
  oj_contest_id?: string | null
  rollcall_slot?: number | null
  mode?: TrackerMode
  catchup_mode?: CatchupMode
  auto_refresh_enabled?: boolean
  auto_refresh_interval_sec?: number
  rules_config?: LiveTrackerRule[]
  bot_config?: Partial<LiveTrackerBotConfig>
}

export interface UpdateTrackerSessionPayload {
  title?: string
  mode?: TrackerMode
  auto_refresh_enabled?: boolean
  auto_refresh_interval_sec?: number
  catchup_mode?: CatchupMode
  rules_config?: LiveTrackerRule[]
  bot_config?: Partial<LiveTrackerBotConfig>
}

export function getTrackerPresets() {
  return request<{
    freshmen_2026_rules: LiveTrackerRule[]
    default_bot_config: LiveTrackerBotConfig
  }>('/api/live-tracker/presets')
}

export function listTrackerSessions() {
  return request<LiveTrackerSession[]>('/api/live-tracker/sessions')
}

export function createTrackerSession(payload: CreateTrackerSessionPayload) {
  return request<LiveTrackerSession>('/api/live-tracker/sessions', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function getTrackerSessionState(id: number) {
  return request<LiveTrackerStateResponse>(`/api/live-tracker/sessions/${id}`)
}

export function updateTrackerSession(id: number, payload: UpdateTrackerSessionPayload) {
  return request<LiveTrackerSession>(`/api/live-tracker/sessions/${id}`, {
    method: 'PUT',
    body: JSON.stringify(payload),
  })
}

export function deleteTrackerSession(id: number) {
  return request<void>(`/api/live-tracker/sessions/${id}`, { method: 'DELETE' })
}

export function syncTrackerSession(id: number) {
  return request<{
    session: LiveTrackerSession
    team_count: number
    problem_count: number
    submission_count: number
    created_tasks: number
    cancelled_tasks: number
    anomaly_tasks: number
  }>(`/api/live-tracker/sessions/${id}/sync`, { method: 'POST' })
}

export function emergencyStopTracker(id: number) {
  return request<LiveTrackerSession>(`/api/live-tracker/sessions/${id}/emergency-stop`, {
    method: 'POST',
  })
}

export function resumeTracker(id: number, autoRefresh = true) {
  return request<LiveTrackerSession>(`/api/live-tracker/sessions/${id}/resume?auto_refresh=${autoRefresh}`, {
    method: 'POST',
  })
}

export function resetTrackerTasks(id: number, reEvaluate = false) {
  return request<{ ok: boolean }>(`/api/live-tracker/sessions/${id}/reset-tasks?re_evaluate=${reEvaluate}`, {
    method: 'POST',
  })
}

export function applyTrackerTaskAction(
  sessionId: number,
  taskId: number,
  action: 'claim' | 'deliver' | 'unclaim' | 'undo_deliver' | 'cancel',
  actor = '管理员',
) {
  return request<LiveTrackerTask>(`/api/live-tracker/sessions/${sessionId}/tasks/${taskId}/action`, {
    method: 'POST',
    body: JSON.stringify({ action, actor }),
  })
}

export function retryTrackerTaskPush(sessionId: number, taskId: number, useTestGroup = false) {
  return request<{ ok: boolean; channel: string; target: string; error?: string }>(
    `/api/live-tracker/sessions/${sessionId}/tasks/${taskId}/push?use_test_group=${useTestGroup}`,
    { method: 'POST' },
  )
}

export interface OneBotGroupInfo {
  group_id: string
  group_name: string
  member_count?: number
}

export interface TrackerBotStatusResponse {
  enabled: boolean
  http_url: string
  online: boolean
  user_id?: string
  nickname?: string
  groups: OneBotGroupInfo[]
  error?: string
}

export function getTrackerBotStatus(sessionId: number) {
  return request<TrackerBotStatusResponse>(`/api/live-tracker/sessions/${sessionId}/bot-status`)
}

export function sendTrackerTestNotify(sessionId: number, useTestGroup = true, message?: string) {
  return request<{ ok: boolean; channel: string; target: string; error?: string }>(
    `/api/live-tracker/sessions/${sessionId}/test-notify`,
    {
      method: 'POST',
      body: JSON.stringify({ use_test_group: useTestGroup, message }),
    },
  )
}

export function pushReplaySample(
  sessionId: number,
  payload: {
    real_send: boolean
    push_to_group?: boolean
    force_repush?: boolean
    seq_no: number
    dedupe_key?: string
    rule_id?: string
    rule_type: string
    title: string
    item_label: string
    problem_id?: string | null
    problem_label?: string | null
    problem_color?: string | null
    milestone_count?: number | null
    team_id?: string
    team_name: string
    team_org?: string | null
    team_group?: string | null
    team_starred?: boolean
    room_id?: number | null
    room_name?: string | null
    seat_id?: number | null
    seat_no?: number | null
    seat_x?: number | null
    seat_y?: number | null
    location_text?: string | null
    trigger_time_sec: number
  },
) {
  return request<{ ok: boolean; channel: string; target: string; task_seq_no?: number; error?: string }>(
    `/api/live-tracker/sessions/${sessionId}/replay-push`,
    {
      method: 'POST',
      body: JSON.stringify(payload),
    },
  )
}

export function advanceReplayTimeline(sessionId: number, cursorSec: number) {
  return request<{ ok: boolean; skipped?: boolean; created?: number; cancelled?: number; data_revision?: number }>(
    `/api/live-tracker/sessions/${sessionId}/replay-advance`,
    {
      method: 'POST',
      body: JSON.stringify({ cursor_sec: Math.max(0, Math.floor(cursorSec)) }),
    },
  )
}

export interface SeatMapImportResult {
  ok: boolean
  imported_rows: number
  matched_count: number
  total_teams: number
  linked_rooms: string[]
  unmatched_sample: string[]
}

export async function uploadTrackerSeatMapFile(sessionId: number, file: File): Promise<SeatMapImportResult> {
  const form = new FormData()
  form.append('file', file)
  const res = await fetch(`/api/live-tracker/sessions/${sessionId}/seat-map/upload`, {
    method: 'POST',
    credentials: 'same-origin',
    body: form,
  })
  const data = await res.json().catch(() => ({}))
  if (!res.ok) {
    throw new Error(data?.detail || `上传失败（HTTP ${res.status}）`)
  }
  return data as SeatMapImportResult
}

export function importTrackerSeatMapText(sessionId: number, text: string) {
  return request<SeatMapImportResult>(`/api/live-tracker/sessions/${sessionId}/seat-map`, {
    method: 'POST',
    body: JSON.stringify({ text }),
  })
}

export function clearTrackerSeatMap(sessionId: number) {
  return request<{ ok: boolean }>(`/api/live-tracker/sessions/${sessionId}/seat-map`, {
    method: 'DELETE',
  })
}

export interface UpsertRoomVolunteerPayload {
  room_key?: string
  room_keys?: string[]
  volunteer_qq: string
  volunteer_name?: string
  replace_existing?: boolean
}

export interface UpsertRoomVolunteerResponse {
  ok: boolean
  bound_rooms: string[]
  items: LiveTrackerRoomVolunteer[]
  room_volunteers: LiveTrackerRoomVolunteer[]
  data_revision: number
}

export interface DeleteRoomVolunteerResponse {
  ok: boolean
  deleted_id: number
  room_volunteers: LiveTrackerRoomVolunteer[]
  data_revision: number
}

export interface ClearRoomVolunteersResponse {
  ok: boolean
  room_volunteers: LiveTrackerRoomVolunteer[]
  data_revision: number
}

export function listRoomVolunteers(sessionId: number) {
  return request<LiveTrackerRoomVolunteer[]>(`/api/live-tracker/sessions/${sessionId}/room-volunteers`)
}

export function upsertRoomVolunteers(sessionId: number, payload: UpsertRoomVolunteerPayload) {
  return request<UpsertRoomVolunteerResponse>(`/api/live-tracker/sessions/${sessionId}/room-volunteers`, {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function deleteRoomVolunteer(sessionId: number, volunteerId: number) {
  return request<DeleteRoomVolunteerResponse>(
    `/api/live-tracker/sessions/${sessionId}/room-volunteers/${volunteerId}`,
    { method: 'DELETE' },
  )
}

export function clearRoomVolunteers(sessionId: number) {
  return request<ClearRoomVolunteersResponse>(`/api/live-tracker/sessions/${sessionId}/room-volunteers`, {
    method: 'DELETE',
  })
}

export function simulateGroupReply(
  sessionId: number,
  payload: {
    message: string
    sender_name?: string
    sender_qq?: string
    reply_message_id?: string
  },
) {
  return request<{
    ok: boolean
    handled: boolean
    changed?: boolean
    action?: string
    ack_message?: string
    reason?: string
    task?: LiveTrackerTask
    bound_rooms?: string[]
    room_volunteers?: LiveTrackerRoomVolunteer[]
  }>(`/api/live-tracker/sessions/${sessionId}/simulate-reply`, {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function getTrackerExportUrl(sessionId: number, format: 'xlsx' | 'csv' = 'xlsx') {
  return `/api/live-tracker/sessions/${sessionId}/export?format=${format}`
}
