/**
 * 浏览器端 Web Audio 合成提示音（零外部音频文件依赖，支持静音开关）：
 * - 首 A 气球：明亮上行三音和弦
 * - 棒棒糖 / 普通气球：清脆双音叮咚
 * - 重判撤销/异常警告：双脉冲警示音
 */
let audioCtx: AudioContext | null = null

function getCtx(): AudioContext | null {
  if (typeof window === 'undefined') return null
  const Ctor = window.AudioContext || (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext
  if (!Ctor) return null
  if (!audioCtx) {
    audioCtx = new Ctor()
  }
  if (audioCtx.state === 'suspended') {
    void audioCtx.resume().catch(() => {})
  }
  return audioCtx
}

function playTone(freq: number, startOffset: number, duration: number, type: OscillatorType = 'sine', gainPeak = 0.14) {
  const ctx = getCtx()
  if (!ctx) return
  const now = ctx.currentTime + startOffset
  const osc = ctx.createOscillator()
  const gain = ctx.createGain()
  osc.type = type
  osc.frequency.setValueAtTime(freq, now)
  gain.gain.setValueAtTime(0.001, now)
  gain.gain.exponentialRampToValueAtTime(gainPeak, now + 0.02)
  gain.gain.exponentialRampToValueAtTime(0.001, now + duration)
  osc.connect(gain)
  gain.connect(ctx.destination)
  osc.start(now)
  osc.stop(now + duration + 0.02)
}

export function playFirstBloodSound() {
  playTone(587.33, 0, 0.14, 'triangle', 0.16)     // D5
  playTone(783.99, 0.11, 0.16, 'triangle', 0.16)  // G5
  playTone(1174.66, 0.22, 0.34, 'triangle', 0.18) // D6
}

export function playMilestoneSound() {
  playTone(659.25, 0, 0.12, 'sine', 0.12)     // E5
  playTone(880.0, 0.1, 0.22, 'sine', 0.14)    // A5
}

export function playWarningSound() {
  playTone(440, 0, 0.16, 'sawtooth', 0.09)
  playTone(330, 0.18, 0.24, 'sawtooth', 0.09)
}
