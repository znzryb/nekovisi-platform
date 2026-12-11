// @vitest-environment happy-dom
/**
 * RollBoard 离线单文件 HTML 导出全链路自动化测试：
 *
 * 1. `rollboardLogos.ts`：内联校徽注册/覆盖/清空、既有 `/rollboard-logos/...` 契约不受影响、
 *    `collectBuiltinLogoPaths` 去重与过滤（排除外部 `http(s)://` 定制 logo、纳入显式 `/rollboard-logos/...`）、
 *    `applyLogoBadge` 正常渲染与加载失败降级首字徽章。
 * 2. `rollboardHtmlExport.ts`：
 *    - 端到端拼装（校徽按需去重抓取、PNG/SVG base64 data URI 校验、设置与 `rollboard/1` 数据完整保留）
 *    - XSS / 脚本闭合注入（`</script><script>alert(1)</script>`、`<!--`、`\u2028`、`\u2029`）与
 *      `String.replace` 特殊模式（`$&`、`$$`、`$'`, `` $` ``）往返零失真
 *    - 模板校验（HTTP 404/500、SPA fallback `index.html`、缺失任一占位符均拒绝导出）
 *    - 校徽容错（404 / `text/html` SPA 回落 / 网络异常 / 空字节体均降级计数且不阻断其他校徽与整体导出）
 *    - 旧版 Resolver 快照自动无损升级 `rollboard/1`
 *    - 非法滚榜数据在下载前被拒绝
 *    - `sanitizeRollboardFilename` 非法路径字符清理、长度截断与空串兜底
 *    - `downloadRollboardOfflineHtml` Blob 下载、点击清理与 `URL.revokeObjectURL` 释放
 * 3. `RollcallSetupView.vue` 双页签集成：
 *    - 页签 1（平台比赛）：仅 `has_snapshot === true` 时展示（含运行中与已归档）、请求 `GET /api/rollcall/contests/{id}`、
 *      `rule_override.title` 优先于 `contest_name`、完整透传修改后的全部播放设置、导出中防重入双击、成功/失败 toast
 *    - 页签 2（外部比赛 / 离线槽位）：仅 `occupied === true` 时展示、请求 `GET /api/rollcall/slots/{slot}`、
 *      使用槽位比赛名与当前播放设置、导出中防重入、API 失败 toast
 * 4. 真实构建产物检查（`dist/rollboard-standalone-template.html`）：经典 IIFE `<script>`（无 `type="module"`）、
 *    双占位符齐全、内联 RollBoard CSS 完整、零外链脚本/样式。
 */
import fs from 'node:fs'
import path from 'node:path'

import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createMemoryHistory, createRouter } from 'vue-router'

const mocks = vi.hoisted(() => ({
  toastSuccess: vi.fn(),
  toastError: vi.fn(),
  toastWarning: vi.fn(),
  toastInfo: vi.fn(),
  sendRollcallCommand: vi.fn(),
}))

vi.mock('vue-sonner', () => ({
  toast: {
    success: (...args: unknown[]) => mocks.toastSuccess(...args),
    error: (...args: unknown[]) => mocks.toastError(...args),
    warning: (...args: unknown[]) => mocks.toastWarning(...args),
    info: (...args: unknown[]) => mocks.toastInfo(...args),
  },
}))

vi.mock('@/composables/useRollcallChannel', async () => {
  const { ref } = await vi.importActual<typeof import('vue')>('vue')
  return {
    rollcallChannelAvailable: true,
    playback: ref(null),
    isPlaybackLive: () => false,
    sendRollcallCommand: (...args: unknown[]) => mocks.sendRollcallCommand(...args),
    attachRollcallListener: vi.fn(),
    detachRollcallListener: vi.fn(),
    reportRollcallState: vi.fn(),
  }
})

import type { PlatformRollcallMeta, RollcallSlotMeta } from '@/api/rollcall'
import {
  PAYLOAD_PLACEHOLDER,
  STANDALONE_TEMPLATE_URL,
  TITLE_PLACEHOLDER,
  buildRollboardOfflineHtml,
  downloadRollboardOfflineHtml,
  escapeHtmlText,
  sanitizeRollboardFilename,
  serializeJsonForInlineScript,
} from '@/components/rollcall/rollboardHtmlExport'
import {
  applyLogoBadge,
  clearInlineLogos,
  collectBuiltinLogoPaths,
  registerInlineLogos,
  resolveTeamLogo,
} from '@/components/rollcall/rollboardLogos'
import { clearSetup } from '@/composables/rollcallSetupPersist'
import type { RollboardStandalonePayload, RollboardStandaloneSettings } from '@/standalone/rollboardStandalone'
import type { LegacyResolverContestData, RollboardData } from '@/types/rollcall'
import RollcallSetupView from '@/views/RollcallSetupView.vue'

const MOCK_TEMPLATE = [
  '<!doctype html>',
  '<html lang="zh-CN">',
  '<head>',
  '  <meta charset="UTF-8" />',
  `  <title>${TITLE_PLACEHOLDER}</title>`,
  '  <style>.rb-root{background:#05070b;}</style>',
  '</head>',
  '<body>',
  '  <div id="rollboard-app"></div>',
  `  <script id="rollboard-payload" type="application/json">${PAYLOAD_PLACEHOLDER}</script>`,
  '  <script>(function(){/* standalone iife */})();</script>',
  '</body>',
  '</html>',
].join('\n')

const PNG_BYTES = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x01, 0x02, 0xff])
const SVG_TEXT = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><circle cx="8" cy="8" r="7"/></svg>'

const DEFAULT_SETTINGS: RollboardStandaloneSettings = {
  speedMs: 1000,
  stepMode: 'problem',
  giveAwards: true,
  includeStarred: false,
  animation: true,
  sound: true,
  focusStyle: 'invert',
  pure: true,
}

const mounted: VueWrapper[] = []

function jsonResp(data: unknown, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function makeRollboardData(overrides: Partial<RollboardData> = {}): RollboardData {
  return {
    schema: 'rollboard/1',
    meta: {
      id: 'rb-export-1',
      title: '2026 东华大学新生赛',
      subtitle: '松江校区',
      sourceType: 'nekovisi',
      sourceName: 'ContestHelper',
      contestId: '101',
      startTime: '2026-12-10T09:00:00+08:00',
      endTime: '2026-12-10T14:00:00+08:00',
      freezeTime: '2026-12-10T13:00:00+08:00',
      durationSec: 18000,
      freezeSec: 14400,
      freezeEnabled: true,
      penaltyMin: 20,
      medals: { gold: 1, silver: 1, bronze: 1 },
      ...(overrides.meta || {}),
    },
    problems: overrides.problems || [
      { id: 'A', label: 'A', name: 'Alpha', color: '#e11d48' },
      { id: 'B', label: 'B', name: 'Beta', color: '#2563eb' },
    ],
    teams: overrides.teams || [
      { id: 'T1', name: '东华一队', org: '东华大学', group: '新生组', starred: false, hidden: false },
      { id: 'T2', name: '东华二队', org: 'DHU', group: '新生组', starred: false, hidden: false },
      { id: 'T3', name: '清华代表队', org: '清华大学', group: '打星组', starred: true, hidden: false },
    ],
    frozen: overrides.frozen || {
      T1: {
        A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 1, solved: false, solveSec: null, firstBlood: false },
        B: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
      },
      T2: {
        A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 600, firstBlood: true },
        B: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
      },
      T3: {
        A: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: true, solveSec: 900, firstBlood: false },
        B: { attempts: 0, nonPenalty: 0, lastFailVerdict: '', pending: 0, solved: false, solveSec: null, firstBlood: false },
      },
    },
    submissions: overrides.submissions || [
      { id: 's1', teamId: 'T1', problemId: 'A', timeSec: 15000, verdict: 'AC', penalty: false, pendingAtFreeze: true },
    ],
  }
}

function makePlatformMeta(overrides: Partial<PlatformRollcallMeta> = {}): PlatformRollcallMeta {
  return {
    contest_id: 101,
    contest_name: '2026 东华新生赛',
    contest_status: 'running',
    has_oj: true,
    oj_config_id: 1,
    oj_config_name: '校内 DOMjudge',
    oj_contest_id: 'dj101',
    has_snapshot: true,
    source: 'oj_sync',
    saved_at: '2026-12-10T10:00:00+08:00',
    team_count: 3,
    problem_count: 2,
    pending_count: 1,
    pending_judgements: 0,
    freeze_enabled: true,
    freeze_minutes: 60,
    default_freeze_minutes: 60,
    auto_refresh_enabled: false,
    auto_refresh_interval_sec: 30,
    auto_stopped_reason: null,
    last_success_at: '2026-12-10T10:00:00+08:00',
    last_attempt_at: '2026-12-10T10:00:00+08:00',
    last_attempt_ok: true,
    last_error: null,
    data_revision: 1,
    has_raw_feed: true,
    has_rule_override: false,
    rule_override: null,
    default_rule_summary: null,
    ...overrides,
  }
}

function makeSlots(overridesBySlot: Record<number, Partial<RollcallSlotMeta>> = {}): RollcallSlotMeta[] {
  return Array.from({ length: 8 }, (_, idx) => {
    const slot = idx + 1
    return {
      slot,
      occupied: false,
      contest_id: null,
      contest_name: null,
      saved_at: null,
      team_count: 0,
      problem_count: 0,
      pending_count: 0,
      freeze_enabled: false,
      ...(overridesBySlot[slot] ?? {}),
    }
  })
}

function makeRollcallRouter() {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/rollcall', component: RollcallSetupView },
      { path: '/contests', component: { template: '<div>contests</div>' } },
      { path: '/accounts', component: { template: '<div>accounts</div>' } },
    ],
  })
}

function extractPayloadFromHtml(html: string): RollboardStandalonePayload {
  const match = html.match(/<script id="rollboard-payload" type="application\/json">([\s\S]*?)<\/script>/)
  expect(match, 'exported HTML must contain #rollboard-payload script tag').toBeTruthy()
  return JSON.parse(match![1]) as RollboardStandalonePayload
}

function decodeBase64Bytes(b64: string): Uint8Array {
  const bin = atob(b64)
  const out = new Uint8Array(bin.length)
  for (let i = 0; i < bin.length; i += 1) {
    out[i] = bin.charCodeAt(i)
  }
  return out
}

function deferred<T>() {
  let resolve!: (v: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

beforeEach(() => {
  clearInlineLogos()
  localStorage.clear()
  clearSetup()
  mocks.toastSuccess.mockReset()
  mocks.toastError.mockReset()
  mocks.toastWarning.mockReset()
  mocks.toastInfo.mockReset()
  mocks.sendRollcallCommand.mockReset()
})

afterEach(() => {
  clearInlineLogos()
  for (const w of mounted.splice(0)) w.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('rollboardLogos.ts：在线契约、离线内联表覆盖与按需去重收集', () => {
  it('默认在线契约不受影响，registerInlineLogos 覆盖指定路径且 clearInlineLogos 恢复默认', () => {
    expect(resolveTeamLogo({ org: '东华大学' })).toBe('/rollboard-logos/DHU.png')
    expect(resolveTeamLogo({ org: '清华大学' })).toBe('/rollboard-logos/THU.svg')
    expect(resolveTeamLogo({ org: '东华大学', logo: 'https://cdn.example.com/custom.png' })).toBe(
      'https://cdn.example.com/custom.png',
    )
    expect(resolveTeamLogo({ org: '未知书院' })).toBeNull()

    registerInlineLogos({
      '/rollboard-logos/DHU.png': 'data:image/png;base64,QUFB',
    })
    expect(resolveTeamLogo({ org: '东华大学' })).toBe('data:image/png;base64,QUFB')
    expect(resolveTeamLogo({ org: 'Donghua University' })).toBe('data:image/png;base64,QUFB')
    // 未注册的高校仍回退到默认路径
    expect(resolveTeamLogo({ org: '清华大学' })).toBe('/rollboard-logos/THU.svg')
    // 外部自定义 URL 不受影响
    expect(resolveTeamLogo({ org: '东华大学', logo: 'https://cdn.example.com/custom.png' })).toBe(
      'https://cdn.example.com/custom.png',
    )

    // 再次 registerInlineLogos 应清空旧表再注册，不残留旧映射
    registerInlineLogos({
      '/rollboard-logos/THU.svg': 'data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=',
    })
    expect(resolveTeamLogo({ org: '东华大学' })).toBe('/rollboard-logos/DHU.png')
    expect(resolveTeamLogo({ org: '清华大学' })).toBe('data:image/svg+xml;base64,PHN2Zz48L3N2Zz4=')

    clearInlineLogos()
    expect(resolveTeamLogo({ org: '清华大学' })).toBe('/rollboard-logos/THU.svg')
  })

  it('registerInlineLogos(..., { offline: true }) 将未内联的内置校徽返回 null，clearInlineLogos 恢复在线行为', () => {
    registerInlineLogos(
      { '/rollboard-logos/DHU.png': 'data:image/png;base64,QUFB' },
      { offline: true },
    )

    // 已成功内联的校徽返回 data URI
    expect(resolveTeamLogo({ org: '东华大学' })).toBe('data:image/png;base64,QUFB')
    // 未内联的内置高校与显式 /rollboard-logos/... 均返回 null（避免 file:// 下发出无效根路径请求或裂图）
    expect(resolveTeamLogo({ org: '清华大学' })).toBeNull()
    expect(resolveTeamLogo({ org: '未知学院', logo: '/rollboard-logos/PKU.svg' })).toBeNull()
    // 外链自定义 team.logo 保持原样不受 offline 内联表限制
    expect(resolveTeamLogo({ org: '复旦大学', logo: 'https://cdn.example.com/fdu.png' })).toBe(
      'https://cdn.example.com/fdu.png',
    )

    // applyLogoBadge 在 offline 缺失校徽时不插入 <img>，直接渲染彩色首字圆形徽章
    const host = document.createElement('div')
    applyLogoBadge(host, { org: '清华大学' }, '#334455', '清')
    expect(host.querySelector('img')).toBeNull()
    expect(host.classList.contains('has-logo')).toBe(false)
    expect(host.querySelector('.badge-fallback')?.textContent).toBe('清')

    // clearInlineLogos 恢复在线模式契约
    clearInlineLogos()
    expect(resolveTeamLogo({ org: '清华大学' })).toBe('/rollboard-logos/THU.svg')
    expect(resolveTeamLogo({ org: '东华大学' })).toBe('/rollboard-logos/DHU.png')
  })

  it('collectBuiltinLogoPaths 对同校多别名去重、排除外链 custom logo、纳入显式 /rollboard-logos/...', () => {
    const paths = collectBuiltinLogoPaths([
      { org: '东华大学' },
      { org: 'DHU' },
      { org: 'Donghua University' },
      { org: '东华大学（松江校区）' },
      { orgShort: '东华' },
      // 外链自定义 logo 优先于 org，不纳入内置校徽抓取列表
      { org: '清华大学', logo: 'https://example.com/custom-thu.png' },
      { org: '复旦大学', logo: 'http://example.com/custom-fdu.png' },
      { org: '上海交通大学', logo: 'data:image/png;base64,AAAA' },
      // 显式指向 /rollboard-logos/... 的 team.logo 必须纳入
      { org: '未知学院', logo: '/rollboard-logos/PKU.svg' },
      // 重复显式路径也要去重
      { org: '北京大学' },
      // 未知高校与空值安全忽略
      { org: '某神秘学院' },
      null,
      undefined,
    ])

    expect(paths).toEqual(['/rollboard-logos/DHU.png', '/rollboard-logos/PKU.svg'])
  })

  it('applyLogoBadge 使用已注册内联 data URI，图片失败时移除 img 并降级彩色首字圆形徽章', () => {
    registerInlineLogos({ '/rollboard-logos/DHU.png': 'data:image/png;base64,QUFB' })
    const host = document.createElement('div')
    applyLogoBadge(host, { org: '东华大学' }, '#123456', '东')

    expect(host.style.getPropertyValue('--badge')).toBe('#123456')
    const fb = host.querySelector('.badge-fallback')
    expect(fb?.textContent).toBe('东')
    const img = host.querySelector('img.badge-img') as HTMLImageElement | null
    expect(img).toBeTruthy()
    expect(img?.getAttribute('src')).toBe('data:image/png;base64,QUFB')

    // 加载成功打上 has-logo
    img!.onload?.(new Event('load'))
    expect(host.classList.contains('has-logo')).toBe(true)

    // 加载失败移除 img 并回退为首字徽章
    img!.onerror?.(new Event('error'))
    expect(host.classList.contains('has-logo')).toBe(false)
    expect(host.querySelector('img')).toBeNull()
    expect(host.querySelector('.badge-fallback')?.textContent).toBe('东')
  })
})

describe('rollboardHtmlExport.ts：单文件离线 HTML 拼装、XSS 防护、容错与下载', () => {
  it('端到端拼装：多支同校队伍仅抓取 1 次校徽、正确编码 PNG/SVG base64、完整保留设置与 rollboard/1 数据', async () => {
    const fetchedUrls: string[] = []
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      fetchedUrls.push(url)
      if (url === STANDALONE_TEMPLATE_URL) {
        return new Response(MOCK_TEMPLATE, {
          status: 200,
          headers: { 'Content-Type': 'text/html; charset=utf-8' },
        })
      }
      if (url === '/rollboard-logos/DHU.png') {
        return new Response(PNG_BYTES, {
          status: 200,
          headers: { 'Content-Type': 'image/png' },
        })
      }
      if (url === '/rollboard-logos/THU.svg') {
        return new Response(SVG_TEXT, {
          status: 200,
          headers: { 'Content-Type': 'image/svg+xml' },
        })
      }
      return new Response('Not Found', { status: 404 })
    }) as unknown as typeof fetch

    const data = makeRollboardData({
      teams: [
        { id: 'T1', name: '东华一队', org: '东华大学', group: '新生组', starred: false, hidden: false },
        { id: 'T2', name: '东华二队', org: 'DHU', group: '新生组', starred: false, hidden: false },
        { id: 'T3', name: '东华三队', org: 'Donghua University', group: '新生组', starred: false, hidden: false },
        { id: 'T4', name: '东华四队', org: '东华大学（松江）', group: '新生组', starred: false, hidden: false },
        { id: 'T5', name: '东华五队', org: '东华', group: '新生组', starred: false, hidden: false },
        { id: 'T6', name: '清华一队', org: '清华大学', group: '打星组', starred: true, hidden: false },
        { id: 'T7', name: '清华二队', org: 'Tsinghua', group: '打星组', starred: true, hidden: false },
        { id: 'T8', name: '外链队', org: '复旦大学', logo: 'https://cdn.example.com/fdu.png', group: '打星组', starred: true, hidden: false },
        { id: 'T9', name: '未知校队', org: '未知大学', group: '新生组', starred: false, hidden: false },
      ],
    })

    const customSettings: RollboardStandaloneSettings = {
      speedMs: 250,
      stepMode: 'submission',
      giveAwards: false,
      includeStarred: true,
      animation: false,
      sound: false,
      focusStyle: 'accent',
      pure: false,
    }

    const res = await buildRollboardOfflineHtml({
      data,
      title: '2026 东华大学新生赛',
      sourceLabel: '平台比赛 · 2026 东华大学新生赛',
      settings: customSettings,
      fetchFn: fetchMock,
    })

    // 模板 1 次 + DHU 1 次 + THU 1 次，绝不重复抓取同校也不抓取外链 logo
    expect(fetchedUrls.filter((u) => u === STANDALONE_TEMPLATE_URL)).toHaveLength(1)
    expect(fetchedUrls.filter((u) => u === '/rollboard-logos/DHU.png')).toHaveLength(1)
    expect(fetchedUrls.filter((u) => u === '/rollboard-logos/THU.svg')).toHaveLength(1)
    expect(fetchedUrls).toHaveLength(3)

    expect(res.inlinedLogoCount).toBe(2)
    expect(res.failedLogoCount).toBe(0)
    expect(res.filename).toBe('2026-东华大学新生赛_滚榜.html')
    expect(res.sizeBytes).toBe(new TextEncoder().encode(res.html).byteLength)
    expect(res.html).toContain('<title>2026 东华大学新生赛 · 滚榜</title>')
    expect(res.html).not.toContain(TITLE_PLACEHOLDER)
    expect(res.html).not.toContain(PAYLOAD_PLACEHOLDER)

    const payload = extractPayloadFromHtml(res.html)
    expect(payload.data).toMatchObject({ schema: 'rollboard/1' })
    expect((payload.data as RollboardData).teams).toHaveLength(9)
    expect(payload.sourceLabel).toBe('平台比赛 · 2026 东华大学新生赛')
    expect(payload.settings).toEqual(customSettings)

    const dhuUri = payload.inlineLogos?.['/rollboard-logos/DHU.png'] ?? ''
    expect(dhuUri.startsWith('data:image/png;base64,')).toBe(true)
    expect(Array.from(decodeBase64Bytes(dhuUri.slice('data:image/png;base64,'.length)))).toEqual(
      Array.from(PNG_BYTES),
    )

    const thuUri = payload.inlineLogos?.['/rollboard-logos/THU.svg'] ?? ''
    expect(thuUri.startsWith('data:image/svg+xml;base64,')).toBe(true)
    expect(new TextDecoder().decode(decodeBase64Bytes(thuUri.slice('data:image/svg+xml;base64,'.length)))).toBe(
      SVG_TEXT,
    )
    // 外链自定义 team.logo 保持原样，不写入 inlineLogos
    expect(Object.keys(payload.inlineLogos ?? {}).sort()).toEqual([
      '/rollboard-logos/DHU.png',
      '/rollboard-logos/THU.svg',
    ])
    expect((payload.data as RollboardData).teams.find((t) => t.id === 'T8')?.logo).toBe(
      'https://cdn.example.com/fdu.png',
    )
  })

  it('XSS / 脚本闭合与 String.replace 特殊字符（$& / $$ / $\' / $`）安全转义且往返无损', async () => {
    const evilTitle = `</script><script>alert(1)</script> <!-- $& $$ $' $\` "Q" & 'S'`
    const evilTeam = `</script><img src=x onerror=alert(1)> <!-- $& $$ $' $\` \u2028\u2029`

    const serialized = serializeJsonForInlineScript({ evilTitle, evilTeam })
    expect(serialized).not.toContain('</script')
    expect(serialized).not.toContain('<!--')
    expect(serialized).not.toContain('<')
    expect(serialized).not.toContain('>')
    expect(serialized).not.toContain('&')
    expect(serialized).not.toContain('\u2028')
    expect(serialized).not.toContain('\u2029')
    expect(JSON.parse(serialized)).toEqual({ evilTitle, evilTeam })

    expect(escapeHtmlText(`<a>&"'`)).toBe('&lt;a&gt;&amp;&quot;&#39;')

    const data = makeRollboardData({
      meta: {
        ...makeRollboardData().meta,
        title: evilTitle,
      },
      teams: [
        { id: 'T1', name: evilTeam, org: '未知学校', group: `组$&$$$'`, starred: false, hidden: false },
      ],
    })

    const res = await buildRollboardOfflineHtml({
      data,
      title: evilTitle,
      sourceLabel: `来源 $& $$ $' </script>`,
      settings: DEFAULT_SETTINGS,
      templateHtml: MOCK_TEMPLATE,
      fetchFn: vi.fn() as unknown as typeof fetch,
    })

    // HTML 内恰好只有 payload script 与 IIFE script 两个 </script> 标签，未发生脚本逃逸
    expect(res.html.match(/<\/script>/gi)).toHaveLength(2)
    expect(res.html).not.toContain('<script>alert(1)</script>')
    expect(res.html).toContain(
      `<title>${escapeHtmlText(`${evilTitle} · 滚榜`)}</title>`,
    )

    const payload = extractPayloadFromHtml(res.html)
    const normalized = payload.data as RollboardData
    expect(normalized.meta.title).toBe(evilTitle)
    expect(normalized.teams[0].name).toBe(evilTeam)
    expect(normalized.teams[0].group).toBe(`组$&$$$'`)
    expect(payload.sourceLabel).toBe(`来源 $& $$ $' </script>`)
  })

  it('单遍占位符替换：比赛标题字面包含 __ROLLBOARD_PAYLOAD__ 或 __ROLLBOARD_TITLE__ 时不会劫持脚本标签', async () => {
    const trickyTitle = `测试 ${PAYLOAD_PLACEHOLDER} 与 ${TITLE_PLACEHOLDER} 赛`
    const data = makeRollboardData({
      meta: {
        ...makeRollboardData().meta,
        title: trickyTitle,
      },
      teams: [{ id: 'T1', name: '单队', org: '未知学校', group: '', starred: false, hidden: false }],
    })

    const res = await buildRollboardOfflineHtml({
      data,
      title: trickyTitle,
      sourceLabel: `来源 ${TITLE_PLACEHOLDER} ${PAYLOAD_PLACEHOLDER}`,
      settings: DEFAULT_SETTINGS,
      templateHtml: MOCK_TEMPLATE,
      fetchFn: vi.fn() as unknown as typeof fetch,
    })

    expect(res.html).toContain(`<title>${trickyTitle} · 滚榜</title>`)
    const payload = extractPayloadFromHtml(res.html)
    expect((payload.data as RollboardData).meta.title).toBe(trickyTitle)
    expect(payload.sourceLabel).toBe(`来源 ${TITLE_PLACEHOLDER} ${PAYLOAD_PLACEHOLDER}`)
  })

  it('模板校验：拒绝 HTTP 404/500、SPA fallback index.html 与缺失占位符的模板', async () => {
    const data = makeRollboardData({ teams: [{ id: 'T1', name: '队', org: '无校徽学校', group: '', starred: false, hidden: false }] })

    await expect(
      buildRollboardOfflineHtml({
        data,
        title: 'Test',
        settings: DEFAULT_SETTINGS,
        fetchFn: vi.fn(async () => new Response('Not Found', { status: 404 })) as unknown as typeof fetch,
      }),
    ).rejects.toThrow(/HTTP 404/)

    await expect(
      buildRollboardOfflineHtml({
        data,
        title: 'Test',
        settings: DEFAULT_SETTINGS,
        fetchFn: vi.fn(async () => new Response('Server Error', { status: 500 })) as unknown as typeof fetch,
      }),
    ).rejects.toThrow(/HTTP 500/)

    const spaFallbackHtml = '<!doctype html><html><head><title>ContestHelper</title></head><body><div id="app"></div></body></html>'
    await expect(
      buildRollboardOfflineHtml({
        data,
        title: 'Test',
        settings: DEFAULT_SETTINGS,
        fetchFn: vi.fn(async () => new Response(spaFallbackHtml, { status: 200, headers: { 'Content-Type': 'text/html' } })) as unknown as typeof fetch,
      }),
    ).rejects.toThrow(/模板未就绪|SPA/)

    // 传入缺失 PAYLOAD_PLACEHOLDER 或 TITLE_PLACEHOLDER 的 templateHtml 也必须拒绝
    await expect(
      buildRollboardOfflineHtml({
        data,
        title: 'Test',
        settings: DEFAULT_SETTINGS,
        templateHtml: `<html><title>${TITLE_PLACEHOLDER}</title><body>no payload</body></html>`,
      }),
    ).rejects.toThrow(/缺少占位符/)

    await expect(
      buildRollboardOfflineHtml({
        data,
        title: 'Test',
        settings: DEFAULT_SETTINGS,
        templateHtml: `<html><title>No Title</title><body><script id="rollboard-payload">${PAYLOAD_PLACEHOLDER}</script></body></html>`,
      }),
    ).rejects.toThrow(/缺少占位符/)
  })

  it('校徽容错：单个校徽 404 / text/html 回落 / 网络异常 / 空字节体均降级计数，不影响其他校徽与整体导出', async () => {
    const data = makeRollboardData({
      teams: [
        { id: 'T1', name: '东华队', org: '东华大学', group: '', starred: false, hidden: false },
        { id: 'T2', name: '清华队', org: '清华大学', group: '', starred: false, hidden: false },
        { id: 'T3', name: '复旦队', org: '复旦大学', group: '', starred: false, hidden: false },
        { id: 'T4', name: '上交队', org: '上海交通大学', group: '', starred: false, hidden: false },
        { id: 'T5', name: '浙大队', org: '浙江大学', group: '', starred: false, hidden: false },
      ],
    })

    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input)
      if (url === '/rollboard-logos/DHU.png') {
        return new Response(PNG_BYTES, { status: 200, headers: { 'Content-Type': 'image/png' } })
      }
      if (url === '/rollboard-logos/THU.svg') {
        return new Response('Not Found', { status: 404 })
      }
      if (url === '/rollboard-logos/FDU.svg') {
        return new Response('<!doctype html><html><body>SPA fallback</body></html>', {
          status: 200,
          headers: { 'Content-Type': 'text/html; charset=utf-8' },
        })
      }
      if (url === '/rollboard-logos/SJTU.svg') {
        throw new TypeError('Network error')
      }
      if (url === '/rollboard-logos/ZJU.svg') {
        return new Response(new Uint8Array(0), { status: 200, headers: { 'Content-Type': 'image/svg+xml' } })
      }
      return new Response('', { status: 404 })
    }) as unknown as typeof fetch

    const res = await buildRollboardOfflineHtml({
      data,
      title: '容错测试',
      settings: DEFAULT_SETTINGS,
      templateHtml: MOCK_TEMPLATE,
      fetchFn: fetchMock,
    })

    expect(res.inlinedLogoCount).toBe(1)
    expect(res.failedLogoCount).toBe(4)

    const payload = extractPayloadFromHtml(res.html)
    expect(Object.keys(payload.inlineLogos ?? {})).toEqual(['/rollboard-logos/DHU.png'])
  })

  it('向后兼容：旧版 LegacyResolverContestData 自动无损升级为 rollboard/1 并内联校徽', async () => {
    const legacy: LegacyResolverContestData = {
      contest: { name: '旧版历史赛', duration: 300, penaltyTime: 20 },
      problems: ['A', 'B'],
      teams: [
        { id: 'T1', name: '老队一', org: '东华大学', group: '正式组' },
        { id: 'T2', name: '老队二', org: '未知学院', group: '正式组' },
      ],
      initialOrder: ['T1', 'T2'],
      results: {
        T1: { A: { status: 'SOLVED', attempts: 1, time: 30, fts: true }, B: null },
        T2: { A: { status: 'PENDING', attempts: 1, time: 260, fts: false }, B: null },
      },
      pending: [{ team: 'T2', problem: 'A', attempts: 1, time: 260, solved: true }],
      medals: { T1: 'gold', T2: 'silver' },
    }

    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      if (String(input) === '/rollboard-logos/DHU.png') {
        return new Response(PNG_BYTES, { status: 200, headers: { 'Content-Type': 'image/png' } })
      }
      return new Response('', { status: 404 })
    }) as unknown as typeof fetch

    const res = await buildRollboardOfflineHtml({
      data: legacy,
      title: '旧版历史赛',
      settings: DEFAULT_SETTINGS,
      templateHtml: MOCK_TEMPLATE,
      fetchFn: fetchMock,
    })

    expect(res.inlinedLogoCount).toBe(1)
    expect(res.failedLogoCount).toBe(0)
    const payload = extractPayloadFromHtml(res.html)
    const upgraded = payload.data as RollboardData
    expect(upgraded.schema).toBe('rollboard/1')
    expect(upgraded.teams.map((t) => t.id)).toEqual(['T1', 'T2'])
    expect(upgraded.submissions).toHaveLength(1)
    expect(upgraded.meta.medalsByTeam).toEqual({ T1: 'gold', T2: 'silver' })
  })

  it('非法滚榜数据在拉取模板与下载前直接拒绝', async () => {
    const fetchMock = vi.fn() as unknown as typeof fetch
    const badData = makeRollboardData({ problems: [] })

    await expect(
      buildRollboardOfflineHtml({
        data: badData,
        title: '空题赛',
        settings: DEFAULT_SETTINGS,
        fetchFn: fetchMock,
      }),
    ).rejects.toThrow(/滚榜数据校验失败/)
    expect(fetchMock).not.toHaveBeenCalled()

    const dupTeamData = makeRollboardData({
      teams: [
        { id: 'DUP', name: 'A', org: '', group: '', starred: false, hidden: false },
        { id: 'DUP', name: 'B', org: '', group: '', starred: false, hidden: false },
      ],
    })
    await expect(
      downloadRollboardOfflineHtml({
        data: dupTeamData,
        title: '重复队赛',
        settings: DEFAULT_SETTINGS,
        fetchFn: fetchMock,
      }),
    ).rejects.toThrow(/滚榜数据校验失败/)
    expect(fetchMock).not.toHaveBeenCalled()
  })

  it('sanitizeRollboardFilename 清理非法文件名字符、折叠空白、限制长度并正确兜底', () => {
    expect(sanitizeRollboardFilename('  2026/东华:新生赛*?"<>|  最终版  ', 'fallback')).toBe(
      '2026-东华-新生赛-最终版',
    )
    expect(sanitizeRollboardFilename('///:::***\x00\x1f   ', 'contest-101')).toBe('contest-101')
    expect(sanitizeRollboardFilename(null, 'slot-3')).toBe('slot-3')
    expect(sanitizeRollboardFilename(undefined, 'rollboard')).toBe('rollboard')
    expect(sanitizeRollboardFilename('A'.repeat(200), 'fallback')).toHaveLength(120)
  })

  it('downloadRollboardOfflineHtml 创建 text/html;charset=utf-8 Blob、设置 a.download、点击后移除并在 1s 后 revokeObjectURL', async () => {
    vi.useFakeTimers()

    let capturedBlob: Blob | null = null
    const createObjectURLSpy = vi.spyOn(URL, 'createObjectURL').mockImplementation((obj: Blob | MediaSource) => {
      capturedBlob = obj as Blob
      return 'blob:rollboard-test-url'
    })
    const revokeObjectURLSpy = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
    const appendSpy = vi.spyOn(document.body, 'appendChild')
    const removeSpy = vi.spyOn(document.body, 'removeChild')

    const data = makeRollboardData({
      teams: [{ id: 'T1', name: '单队', org: '未知学校', group: '', starred: false, hidden: false }],
    })

    const res = await downloadRollboardOfflineHtml({
      data,
      title: '2026/金马:演练',
      settings: DEFAULT_SETTINGS,
      templateHtml: MOCK_TEMPLATE,
      fetchFn: vi.fn() as unknown as typeof fetch,
    })

    expect(createObjectURLSpy).toHaveBeenCalledTimes(1)
    expect(capturedBlob).toBeInstanceOf(Blob)
    expect(capturedBlob!.type).toBe('text/html;charset=utf-8')
    expect(await capturedBlob!.text()).toBe(res.html)

    expect(clickSpy).toHaveBeenCalledTimes(1)
    const clickedAnchor = clickSpy.mock.instances[0] as HTMLAnchorElement
    expect(clickedAnchor.download).toBe('2026-金马-演练_滚榜.html')
    expect(clickedAnchor.href).toBe('blob:rollboard-test-url')
    expect(appendSpy).toHaveBeenCalledWith(clickedAnchor)
    expect(removeSpy).toHaveBeenCalledWith(clickedAnchor)
    expect(document.body.contains(clickedAnchor)).toBe(false)

    expect(revokeObjectURLSpy).not.toHaveBeenCalled()
    vi.advanceTimersByTime(1000)
    expect(revokeObjectURLSpy).toHaveBeenCalledWith('blob:rollboard-test-url')
  })
})

describe('RollcallSetupView.vue 双页签「导出离线 HTML」集成测试', () => {
  it('页签 1（平台比赛）：按 has_snapshot 显隐（含归档赛）、透传修改后的全部播放设置、优先 rule_override.title、防重入与 toast 提示', async () => {
    const runningWithSnapshot = makePlatformMeta({
      contest_id: 101,
      contest_name: '2026 东华新生赛原名',
      contest_status: 'running',
      has_snapshot: true,
      has_rule_override: true,
      rule_override: { title: '2026 东华新生赛（正式微调标题）' },
    })
    const archivedWithSnapshot = makePlatformMeta({
      contest_id: 102,
      contest_name: '2025 归档历史赛',
      contest_status: 'archived',
      source: 'archive',
      has_snapshot: true,
    })
    const unsyncedNoSnapshot = makePlatformMeta({
      contest_id: 103,
      contest_name: '尚未同步比赛',
      contest_status: 'preparing',
      has_snapshot: false,
      source: null,
    })

    const read101Gate = deferred<Response>()
    let read101Count = 0
    let read102FailMode = false

    const capturedDownloads: Array<{ filename: string; html: string }> = []
    let latestBlob: Blob | null = null
    vi.spyOn(URL, 'createObjectURL').mockImplementation((obj: Blob | MediaSource) => {
      latestBlob = obj as Blob
      return 'blob:setup-tab1'
    })
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(async function (this: HTMLAnchorElement) {
      if (latestBlob) {
        capturedDownloads.push({ filename: this.download, html: await latestBlob.text() })
      }
    })

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/contests') {
          return jsonResp([runningWithSnapshot, archivedWithSnapshot, unsyncedNoSnapshot])
        }
        if (url === '/api/rollcall/slots') {
          return jsonResp(makeSlots())
        }
        if (url === '/api/rollcall/contests/101') {
          read101Count += 1
          return read101Gate.promise
        }
        if (url === '/api/rollcall/contests/102') {
          if (read102FailMode) {
            return jsonResp({ detail: '磁盘快照已损坏' }, 500)
          }
          return jsonResp({
            meta: archivedWithSnapshot,
            data: makeRollboardData({
              meta: { ...makeRollboardData().meta, title: '2025 归档历史赛' },
              teams: [{ id: 'A1', name: '归档队', org: '东华大学', group: '正式组', starred: false, hidden: false }],
            }),
          })
        }
        if (url === STANDALONE_TEMPLATE_URL) {
          return new Response(MOCK_TEMPLATE, { status: 200, headers: { 'Content-Type': 'text/html; charset=utf-8' } })
        }
        if (url === '/rollboard-logos/DHU.png') {
          return new Response(PNG_BYTES, { status: 200, headers: { 'Content-Type': 'image/png' } })
        }
        if (url === '/rollboard-logos/THU.svg') {
          return new Response(SVG_TEXT, { status: 200, headers: { 'Content-Type': 'image/svg+xml' } })
        }
        return new Response('Not Found', { status: 404 })
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const findExportHtmlBtn = () =>
      w.findAll('button').find((b) => b.text().includes('导出离线 HTML') || b.text().includes('导出中…'))

    // 1. 无快照比赛不显示导出离线 HTML 按钮
    const unsyncedCard = w.findAll('[role="radio"]').find((b) => b.text().includes('尚未同步比赛'))!
    await unsyncedCard.trigger('click')
    await flushPromises()
    expect(findExportHtmlBtn()).toBeUndefined()

    // 2. 已归档且有快照的比赛显示按钮并可导出，也验证报错 toast
    const archivedCard = w.findAll('[role="radio"]').find((b) => b.text().includes('2025 归档历史赛'))!
    await archivedCard.trigger('click')
    await flushPromises()
    expect(findExportHtmlBtn()).toBeDefined()

    read102FailMode = true
    await findExportHtmlBtn()!.trigger('click')
    await flushPromises()
    expect(mocks.toastError).toHaveBeenCalledWith(expect.stringContaining('导出离线 HTML 失败：磁盘快照已损坏'))
    expect(findExportHtmlBtn()!.attributes('disabled')).toBeUndefined()

    read102FailMode = false
    await findExportHtmlBtn()!.trigger('click')
    await flushPromises()
    expect(mocks.toastSuccess).toHaveBeenCalledWith(expect.stringContaining('2025-归档历史赛_滚榜.html'))

    // 3. 切回 running 比赛 #101，修改全部播放设置
    const runningCard = w.findAll('[role="radio"]').find((b) => b.text().includes('2026 东华新生赛原名'))!
    await runningCard.trigger('click')
    await flushPromises()

    // 速度 4× (250ms)
    await w.findAll('button').find((b) => b.text().trim() === '4×')!.trigger('click')
    // 纯净模式: true -> false
    const toggleCheckboxByText = async (labelText: string) => {
      const lbl = w.findAll('label').find((l) => l.text().includes(labelText))!
      await lbl.find('button[role="checkbox"], input[type="checkbox"]').trigger('click')
    }
    await toggleCheckboxByText('纯净大屏模式')
    await toggleCheckboxByText('插入一血与获奖播报')
    await toggleCheckboxByText('打星队计入正式排名')
    await toggleCheckboxByText('平滑上移与焦点滑行动效')
    await toggleCheckboxByText('揭晓与颁奖音效')
    const stepSelect = w.findAll('label').find((l) => l.text().includes('揭晓粒度'))!.find('select')
    await stepSelect.setValue('submission')
    await flushPromises()

    // 4. 点击导出进入 loading（导出中… + disabled），二次点击绝不重复发起请求
    const exportBtn = findExportHtmlBtn()!
    await exportBtn.trigger('click')
    await flushPromises()

    expect(read101Count).toBe(1)
    expect(exportBtn.text()).toContain('导出中…')
    expect(exportBtn.attributes('disabled')).toBeDefined()

    await exportBtn.trigger('click')
    await flushPromises()
    expect(read101Count).toBe(1)

    // 放行响应
    read101Gate.resolve(
      jsonResp({
        meta: runningWithSnapshot,
        data: makeRollboardData(),
      }),
    )
    await flushPromises()

    expect(exportBtn.text()).toContain('导出离线 HTML')
    expect(exportBtn.attributes('disabled')).toBeUndefined()
    expect(mocks.toastSuccess).toHaveBeenLastCalledWith(
      expect.stringContaining('2026-东华新生赛（正式微调标题）_滚榜.html'),
    )

    const exported101 = capturedDownloads.find((d) => d.filename === '2026-东华新生赛（正式微调标题）_滚榜.html')
    expect(exported101).toBeTruthy()
    const payload = extractPayloadFromHtml(exported101!.html)
    expect(payload.sourceLabel).toBe('平台比赛 · 2026 东华新生赛（正式微调标题）')
    expect(payload.settings).toEqual({
      speedMs: 250,
      stepMode: 'submission',
      giveAwards: false,
      includeStarred: true,
      animation: false,
      sound: false,
      focusStyle: 'invert',
      pure: false,
    })
    expect(Object.keys(payload.inlineLogos ?? {}).sort()).toEqual([
      '/rollboard-logos/DHU.png',
      '/rollboard-logos/THU.svg',
    ])
  })

  it('页签 2（外部比赛 / 离线槽位）：空槽不展示，已占用槽位支持导出离线 HTML、防重入与失败 toast', async () => {
    const slot2Gate = deferred<Response>()
    let slot2Calls = 0
    let slot3Fail = true

    const capturedDownloads: Array<{ filename: string; html: string }> = []
    let latestBlob: Blob | null = null
    vi.spyOn(URL, 'createObjectURL').mockImplementation((obj: Blob | MediaSource) => {
      latestBlob = obj as Blob
      return 'blob:setup-tab2'
    })
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(async function (this: HTMLAnchorElement) {
      if (latestBlob) {
        capturedDownloads.push({ filename: this.download, html: await latestBlob.text() })
      }
    })

    const slotsData = makeSlots({
      2: {
        occupied: true,
        contest_name: '外部邀请赛槽位2',
        team_count: 3,
        problem_count: 2,
        pending_count: 1,
        freeze_enabled: true,
        source_type: 'json_import',
      },
      3: {
        occupied: true,
        contest_name: '异常槽位3',
        team_count: 1,
        problem_count: 1,
        pending_count: 0,
        freeze_enabled: false,
        source_type: 'oj_direct',
      },
    })

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/contests') return jsonResp([])
        if (url === '/api/rollcall/slots') return jsonResp(slotsData)
        if (url === '/api/rollcall/slots/2') {
          slot2Calls += 1
          return slot2Gate.promise
        }
        if (url === '/api/rollcall/slots/3') {
          if (slot3Fail) return jsonResp({ detail: '槽位 3 快照读取失败' }, 404)
          return jsonResp({ slot: slotsData[2], data: makeRollboardData() })
        }
        if (url === STANDALONE_TEMPLATE_URL) {
          return new Response(MOCK_TEMPLATE, { status: 200, headers: { 'Content-Type': 'text/html; charset=utf-8' } })
        }
        if (url === '/rollboard-logos/DHU.png') {
          return new Response(PNG_BYTES, { status: 200, headers: { 'Content-Type': 'image/png' } })
        }
        if (url === '/rollboard-logos/THU.svg') {
          return new Response(SVG_TEXT, { status: 200, headers: { 'Content-Type': 'image/svg+xml' } })
        }
        return new Response('Not Found', { status: 404 })
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    // 切换到「外部比赛 / 离线槽位」页签
    const tabs = w.findAll('[role="tab"]')
    await tabs[1].trigger('click')
    await flushPromises()

    const findExportHtmlBtn = () =>
      w.findAll('button').find((b) => b.text().includes('导出离线 HTML') || b.text().includes('导出中…'))

    // 默认选中槽位 1（空槽位）-> 不显示导出离线 HTML 按钮
    expect(findExportHtmlBtn()).toBeUndefined()

    // 选中槽位 3（模拟 API 错误）-> 显示错误 toast 并恢复可用态
    await w.findAll('[role="radio"]').find((b) => b.text().includes('槽位 3'))!.trigger('click')
    await flushPromises()
    expect(findExportHtmlBtn()).toBeDefined()
    await findExportHtmlBtn()!.trigger('click')
    await flushPromises()
    expect(mocks.toastError).toHaveBeenCalledWith(expect.stringContaining('导出离线 HTML 失败：槽位 3 快照读取失败'))
    expect(findExportHtmlBtn()!.attributes('disabled')).toBeUndefined()

    // 选中槽位 2，改一个速度设置 2× (500ms)，点击导出并验证防重入
    await w.findAll('[role="radio"]').find((b) => b.text().includes('槽位 2'))!.trigger('click')
    await w.findAll('button').find((b) => b.text().trim() === '2×')!.trigger('click')
    await flushPromises()

    const exportBtn = findExportHtmlBtn()!
    await exportBtn.trigger('click')
    await flushPromises()

    expect(slot2Calls).toBe(1)
    expect(exportBtn.text()).toContain('导出中…')
    expect(exportBtn.attributes('disabled')).toBeDefined()

    // 导出期间二次点击无效
    await exportBtn.trigger('click')
    await flushPromises()
    expect(slot2Calls).toBe(1)

    slot2Gate.resolve(
      jsonResp({
        slot: slotsData[1],
        data: makeRollboardData({
          meta: { ...makeRollboardData().meta, title: '外部邀请赛槽位2' },
        }),
      }),
    )
    await flushPromises()

    expect(exportBtn.text()).toContain('导出离线 HTML')
    expect(exportBtn.attributes('disabled')).toBeUndefined()
    expect(mocks.toastSuccess).toHaveBeenCalledWith(expect.stringContaining('外部邀请赛槽位2_滚榜.html'))

    const exportedSlot2 = capturedDownloads.find((d) => d.filename === '外部邀请赛槽位2_滚榜.html')
    expect(exportedSlot2).toBeTruthy()
    const payload = extractPayloadFromHtml(exportedSlot2!.html)
    expect(payload.sourceLabel).toBe('槽位 2 · 外部邀请赛槽位2')
    expect(payload.settings?.speedMs).toBe(500)
    expect(payload.settings?.pure).toBe(true)
  })

  it('全部校徽均未获取到时（inlinedLogoCount=0, failedLogoCount>0），成功 toast 明确提示已降级为首字徽章', async () => {
    const meta = makePlatformMeta({
      contest_id: 201,
      contest_name: '校徽全失败测试赛',
      has_snapshot: true,
    })

    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:all-logo-failed')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    vi.stubGlobal(
      'fetch',
      vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input)
        if (url === '/api/rollcall/contests') return jsonResp([meta])
        if (url === '/api/rollcall/slots') return jsonResp(makeSlots())
        if (url === '/api/rollcall/contests/201') {
          return jsonResp({
            meta,
            // 包含 DHU 与 THU 两所高校，全部在下方返回 404
            data: makeRollboardData(),
          })
        }
        if (url === STANDALONE_TEMPLATE_URL) {
          return new Response(MOCK_TEMPLATE, { status: 200, headers: { 'Content-Type': 'text/html; charset=utf-8' } })
        }
        return new Response('Not Found', { status: 404 })
      }),
    )

    const router = makeRollcallRouter()
    await router.push('/rollcall')
    await router.isReady()

    const w = mount(RollcallSetupView, {
      global: { plugins: [router] },
      attachTo: document.body,
    })
    mounted.push(w)
    await flushPromises()

    const exportBtn = w.findAll('button').find((b) => b.text().includes('导出离线 HTML'))!
    await exportBtn.trigger('click')
    await flushPromises()

    expect(mocks.toastSuccess).toHaveBeenCalledWith(
      expect.stringContaining('2 枚校徽未获取到，已降级为首字徽章'),
    )
  })
})

describe('真实构建产物检查：dist/rollboard-standalone-template.html', () => {
  const distTemplatePath = path.resolve(process.cwd(), 'dist/rollboard-standalone-template.html')
  const exists = fs.existsSync(distTemplatePath)

  it.skipIf(!exists)('构建出的离线模板采用经典 IIFE <script>（无 module）、包含双占位符与内联样式且零外链', () => {
    const html = fs.readFileSync(distTemplatePath, 'utf-8')

    expect(html).toContain('<!doctype html>')
    expect(html).toContain(TITLE_PLACEHOLDER)
    expect(html).toContain(`<script id="rollboard-payload" type="application/json">${PAYLOAD_PLACEHOLDER}</script>`)
    // 禁止 ES Module（file:// 双击会触发 CORS 阻断）
    expect(html).not.toMatch(/<script[^>]*type\s*=\s*["']?module["']?/i)
    // 禁止外部脚本与样式链接
    expect(html).not.toMatch(/<script[^>]*\bsrc\s*=/i)
    expect(html).not.toMatch(/<link[^>]*rel\s*=\s*["']?stylesheet["']?/i)
    // 内联 RollBoard 核心 CSS 样式齐全
    expect(html).toContain('<style>')
    expect(html).toContain('.rb-root')
    expect(html).toContain('.board-table')
    expect(html).toContain('.splash')
    expect(html).toContain('.award-screen')
    // 经典 IIFE 入口代码已内联
    expect(html).toContain('RollboardStandalone')
  })
})
