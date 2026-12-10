/**
 * 滚榜跨标签页同步通道（BroadcastChannel）。
 * 设置页（/rollcall） → 播放台（/rc-play）下发 RollBoard 命令，播放台实时回传进度与状态。
 */
import { ref } from 'vue'
import type { RollboardCommandName } from '@/types/rollcall'
import type { RollboardPlaybackState } from '@/components/rollcall/RollboardStage.vue'

const CHANNEL = 'nekovisi.rollcall.v2'
const PROTOCOL = 2

export interface RollcallState extends RollboardPlaybackState {
  sourceKind?: 'slot' | 'contest' | 'demo'
  slot?: number | null
  contestId?: number | null
  dataRevision?: number | null
}

export interface PlaybackStatus extends RollcallState {
  lastSeen: number
}

const TAB_ID = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 8)}`

const ch: BroadcastChannel | null =
  typeof BroadcastChannel !== 'undefined' ? new BroadcastChannel(CHANNEL) : null

export const rollcallChannelAvailable = ch !== null

const seq = ref(0)
export const playback = ref<PlaybackStatus | null>(null)

export function isPlaybackLive() {
  const p = playback.value
  return p !== null && Date.now() - p.lastSeen < 3000
}

export function sendRollcallCommand(name: RollboardCommandName, payload?: string) {
  const s = ++seq.value
  const msgId = `${TAB_ID}#${s}`
  ch?.postMessage({ type: 'command', protocol: PROTOCOL, msgId, name, payload, from: TAB_ID })
  return msgId
}

type Handlers = {
  onCommand: (name: RollboardCommandName, payload?: string) => void
  getState: () => RollcallState
}

let handlers: Handlers | null = null
let hb: ReturnType<typeof setInterval> | null = null
const seen = new Set<string>()
const SEEN_MAX = 64

function markSeen(id: string) {
  if (seen.has(id)) return false
  seen.add(id)
  if (seen.size > SEEN_MAX) {
    const first = seen.values().next().value
    if (first !== undefined) seen.delete(first)
  }
  return true
}

function report() {
  if (!handlers) return
  reportRollcallState(handlers.getState())
}

export function attachRollcallListener(h: Handlers) {
  handlers = h
  seen.clear()
  if (hb) clearInterval(hb)
  hb = setInterval(report, 1000)
  report()
}

export function reportRollcallState(state: RollcallState) {
  if (!handlers) return
  ch?.postMessage({ type: 'state', protocol: PROTOCOL, state, from: TAB_ID })
}

export function detachRollcallListener() {
  handlers = null
  if (hb) { clearInterval(hb); hb = null }
}

if (ch) {
  ch.onmessage = (ev: MessageEvent<Record<string, unknown>>) => {
    const m = ev.data
    if (!m || m.protocol !== PROTOCOL || m.from === TAB_ID) return

    if (m.type === 'state' && !handlers) {
      playback.value = { ...(m.state as RollcallState), lastSeen: Date.now() }
    } else if (m.type === 'command' && handlers) {
      const id = (m.msgId as string) || `${m.from}#${m.seq}`
      if (!markSeen(id)) return
      handlers.onCommand(m.name as RollboardCommandName, m.payload as string | undefined)
      report()
    }
  }
}
