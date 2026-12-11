/**
 * 离线单文件 RollBoard 滚榜播放器入口（经 Vite 打包为经典 IIFE，支持 `file://` 双击直接播放）。
 *
 * 与 `/rc-play`（RollcallPlayView.vue）共用同一套 `RollboardStage.vue` 舞台组件和初始参数语义，
 * 数据、初始设置与按需内联的高校校徽全部来自同文档内的 `<script id="rollboard-payload" type="application/json">`。
 */
import { createApp, defineComponent, h, onMounted, ref } from 'vue'

import RollboardStage from '@/components/rollcall/RollboardStage.vue'
import { registerInlineLogos } from '@/components/rollcall/rollboardLogos'
import { normalize, validate } from '@/components/rollcall/rollboardSchema'
import type { AnyRollcallData, RollboardFocusStyle, RollboardStepMode } from '@/types/rollcall'

export interface RollboardStandaloneSettings {
  speedMs: number
  stepMode: RollboardStepMode
  giveAwards: boolean
  includeStarred: boolean
  animation: boolean
  sound: boolean
  focusStyle: RollboardFocusStyle
  pure: boolean
}

export interface RollboardStandalonePayload {
  data: AnyRollcallData
  sourceLabel?: string
  settings?: Partial<RollboardStandaloneSettings>
  inlineLogos?: Record<string, string>
}

const DEFAULT_STANDALONE_SETTINGS: RollboardStandaloneSettings = {
  speedMs: 1000,
  stepMode: 'problem',
  giveAwards: true,
  includeStarred: false,
  animation: true,
  sound: true,
  focusStyle: 'invert',
  pure: true,
}

const VALID_SPEEDS = new Set([2000, 1000, 500, 250, 120, 60])

function normalizeSettings(raw?: Partial<RollboardStandaloneSettings>): RollboardStandaloneSettings {
  const s = raw ?? {}
  return {
    speedMs: typeof s.speedMs === 'number' && VALID_SPEEDS.has(s.speedMs)
      ? s.speedMs
      : DEFAULT_STANDALONE_SETTINGS.speedMs,
    stepMode: s.stepMode === 'submission' ? 'submission' : 'problem',
    giveAwards: typeof s.giveAwards === 'boolean' ? s.giveAwards : DEFAULT_STANDALONE_SETTINGS.giveAwards,
    includeStarred: typeof s.includeStarred === 'boolean' ? s.includeStarred : DEFAULT_STANDALONE_SETTINGS.includeStarred,
    animation: typeof s.animation === 'boolean' ? s.animation : DEFAULT_STANDALONE_SETTINGS.animation,
    sound: typeof s.sound === 'boolean' ? s.sound : DEFAULT_STANDALONE_SETTINGS.sound,
    focusStyle: s.focusStyle === 'accent' ? 'accent' : 'invert',
    pure: typeof s.pure === 'boolean' ? s.pure : DEFAULT_STANDALONE_SETTINGS.pure,
  }
}

function renderFatalError(container: HTMLElement, message: string) {
  container.innerHTML = ''
  const wrap = document.createElement('div')
  wrap.style.cssText = [
    'position:fixed',
    'inset:0',
    'background:#05070b',
    'color:rgba(255,255,255,0.8)',
    'display:flex',
    'flex-direction:column',
    'align-items:center',
    'justify-content:center',
    'gap:12px',
    'padding:32px',
    'font-family:-apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif',
    'text-align:center',
  ].join(';')
  const title = document.createElement('p')
  title.textContent = '离线滚榜数据加载失败'
  title.style.cssText = 'margin:0;font-size:18px;color:#fbbf24;font-weight:600;'
  const detail = document.createElement('p')
  detail.textContent = message
  detail.style.cssText = 'margin:0;font-size:14px;color:rgba(255,255,255,0.65);max-width:640px;'
  wrap.append(title, detail)
  container.appendChild(wrap)
}

function mountStandalone() {
  const container = document.getElementById('rollboard-app')
  if (!container) return

  let payload: RollboardStandalonePayload
  try {
    const rawText = document.getElementById('rollboard-payload')?.textContent ?? ''
    if (!rawText.trim()) throw new Error('未找到内嵌的滚榜数据（#rollboard-payload）')
    payload = JSON.parse(rawText) as RollboardStandalonePayload
    if (!payload || typeof payload !== 'object' || !payload.data) {
      throw new Error('内嵌的滚榜数据格式无效')
    }
    const normalized = normalize(payload.data)
    const checked = validate(normalized)
    if (!checked.ok) {
      throw new Error(checked.errors.join('；'))
    }
  } catch (e) {
    renderFatalError(container, e instanceof Error ? e.message : String(e))
    return
  }

  // 在挂载 RollboardStage 之前注册离线内联校徽，确保骨架与开场巡礼全部零外链加载
  registerInlineLogos(payload.inlineLogos, { offline: true })
  const settings = normalizeSettings(payload.settings)
  const sourceLabel = payload.sourceLabel || '离线单文件'

  const StandaloneApp = defineComponent({
    name: 'RollboardStandaloneApp',
    setup() {
      const stage = ref<InstanceType<typeof RollboardStage> | null>(null)

      onMounted(() => {
        stage.value?.applySettings({
          speedMs: settings.speedMs,
          stepMode: settings.stepMode,
          giveAwards: settings.giveAwards,
          includeStarred: settings.includeStarred,
          animation: settings.animation,
          sound: settings.sound,
          focusStyle: settings.focusStyle,
          pure: settings.pure,
        })
        const w = window as unknown as Record<string, unknown>
        w.__dbg = () => stage.value?.getDebug()
      })

      return () =>
        h(
          'div',
          { style: 'position:fixed;inset:0;background:#05070b;' },
          [
            h(RollboardStage, {
              ref: stage,
              data: payload.data,
              sourceLabel,
              initialPure: settings.pure,
              initialGiveAwards: settings.giveAwards,
              initialStepMode: settings.stepMode,
              initialIncludeStarred: settings.includeStarred,
              initialSpeedMs: settings.speedMs,
            }),
          ],
        )
    },
  })

  createApp(StandaloneApp).mount(container)
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', mountStandalone, { once: true })
} else {
  mountStandalone()
}
