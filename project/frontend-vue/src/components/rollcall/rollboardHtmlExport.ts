/**
 * RollBoard 离线单文件 HTML 导出工具。
 *
 * 将预构建的经典 IIFE 播放器模板（`/rollboard-standalone-template.html`）、当前比赛/槽位的
 * 规范化 `rollboard/1` 数据、设置页当前播放参数以及本场实际匹配到的去重高校校徽（`data:` URI）
 * 在浏览器端拼装为单个零外链 `.html` 文件并触发下载，支持任意电脑断网 `file://` 双击即滚。
 */
import type { RollboardStandalonePayload, RollboardStandaloneSettings } from '@/standalone/rollboardStandalone'
import type { AnyRollcallData } from '@/types/rollcall'

import { collectBuiltinLogoPaths } from './rollboardLogos'
import { normalize, validate } from './rollboardSchema'

export const STANDALONE_TEMPLATE_URL = '/rollboard-standalone-template.html'
export const TITLE_PLACEHOLDER = '__ROLLBOARD_TITLE__'
export const PAYLOAD_PLACEHOLDER = '__ROLLBOARD_PAYLOAD__'

export interface ExportRollboardHtmlOptions {
  data: AnyRollcallData
  title: string
  fallbackFilename?: string
  sourceLabel?: string
  settings: RollboardStandaloneSettings
  /** 可选自定义 fetch，便于单元测试注入桩实现。 */
  fetchFn?: typeof fetch
  /** 可选预取模板字符串，便于单元测试跳过网络请求。 */
  templateHtml?: string
}

export interface ExportRollboardHtmlResult {
  html: string
  filename: string
  sizeBytes: number
  inlinedLogoCount: number
  failedLogoCount: number
}

export function escapeHtmlText(text: string): string {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

/**
 * 序列化内嵌在 `<script type="application/json">` 中的 JSON 字符串：
 * 将 `<`、`>`、`&` 及 JS 行分隔符转为合法 JSON Unicode 转义，彻底防止 `</script` 或 `<!--` 截断。
 */
export function serializeJsonForInlineScript(value: unknown): string {
  return JSON.stringify(value)
    .replace(/</g, '\\u003c')
    .replace(/>/g, '\\u003e')
    .replace(/&/g, '\\u0026')
    .replace(/\u2028/g, '\\u2028')
    .replace(/\u2029/g, '\\u2029')
}

export function sanitizeRollboardFilename(raw: string | null | undefined, fallback: string): string {
  const cleaned = String(raw ?? '')
    .trim()
    .replace(/[\x00-\x1f\x7f\\/:*?"<>|\s]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 120)
  return cleaned || fallback
}

function bytesToBase64(bytes: Uint8Array): string {
  // 分块避免大量参数触发 String.fromCharCode 调用栈溢出
  const CHUNK = 0x8000
  let binary = ''
  for (let i = 0; i < bytes.length; i += CHUNK) {
    const slice = bytes.subarray(i, i + CHUNK)
    let part = ''
    for (let j = 0; j < slice.length; j += 1) {
      part += String.fromCharCode(slice[j]!)
    }
    binary += part
  }
  return btoa(binary)
}

function guessLogoMime(path: string, headerContentType: string | null): string {
  const lower = path.toLowerCase()
  if (lower.endsWith('.svg')) return 'image/svg+xml'
  if (lower.endsWith('.png')) return 'image/png'
  if (lower.endsWith('.webp')) return 'image/webp'
  if (lower.endsWith('.jpg') || lower.endsWith('.jpeg')) return 'image/jpeg'
  const cleanHeader = (headerContentType || '').split(';')[0]?.trim().toLowerCase()
  return cleanHeader || 'application/octet-stream'
}

async function fetchTemplateHtml(fetchFn: typeof fetch): Promise<string> {
  const res = await fetchFn(STANDALONE_TEMPLATE_URL, { cache: 'no-cache' })
  if (!res.ok) {
    throw new Error(`离线滚榜播放器模板加载失败（HTTP ${res.status}）`)
  }
  const html = await res.text()
  if (!html.includes(TITLE_PLACEHOLDER) || !html.includes(PAYLOAD_PLACEHOLDER)) {
    throw new Error('离线滚榜播放器模板未就绪或已被 SPA 回落覆盖，请重新构建前端后重试')
  }
  return html
}

async function fetchInlineLogos(
  paths: string[],
  fetchFn: typeof fetch,
): Promise<{ inlineLogos: Record<string, string>; inlinedLogoCount: number; failedLogoCount: number }> {
  const inlineLogos: Record<string, string> = {}
  let inlinedLogoCount = 0
  let failedLogoCount = 0

  await Promise.all(
    paths.map(async (logoPath) => {
      try {
        const res = await fetchFn(logoPath)
        if (!res.ok) {
          failedLogoCount += 1
          return
        }
        const headerCt = (res.headers.get('content-type') || '').toLowerCase()
        // 防止 SPA fallback 把缺失资源静默返回成 index.html
        if (headerCt.includes('text/html')) {
          failedLogoCount += 1
          return
        }
        const buf = await res.arrayBuffer()
        const bytes = new Uint8Array(buf)
        if (bytes.byteLength === 0) {
          failedLogoCount += 1
          return
        }
        const mime = guessLogoMime(logoPath, headerCt)
        inlineLogos[logoPath] = `data:${mime};base64,${bytesToBase64(bytes)}`
        inlinedLogoCount += 1
      } catch {
        failedLogoCount += 1
      }
    }),
  )

  return { inlineLogos, inlinedLogoCount, failedLogoCount }
}

/** 组装单文件离线 RollBoard HTML（纯组装函数，不触发浏览器下载）。 */
export async function buildRollboardOfflineHtml(
  options: ExportRollboardHtmlOptions,
): Promise<ExportRollboardHtmlResult> {
  const fetchFn = options.fetchFn ?? fetch
  const normalized = normalize(options.data)
  const checked = validate(normalized)
  if (!checked.ok) {
    throw new Error(`滚榜数据校验失败：${checked.errors.join('；')}`)
  }

  const logoPaths = collectBuiltinLogoPaths(normalized.teams)
  const [template, logoResult] = await Promise.all([
    options.templateHtml !== undefined
      ? Promise.resolve(options.templateHtml)
      : fetchTemplateHtml(fetchFn),
    fetchInlineLogos(logoPaths, fetchFn),
  ])

  if (!template.includes(TITLE_PLACEHOLDER) || !template.includes(PAYLOAD_PLACEHOLDER)) {
    throw new Error('离线滚榜播放器模板缺少占位符，无法生成单文件 HTML')
  }

  const trimmedTitle = String(options.title ?? '').trim()
  const displayTitle = trimmedTitle || String(normalized.meta.title ?? '').trim() || '滚榜'
  const safeBase = sanitizeRollboardFilename(displayTitle, options.fallbackFilename || 'rollboard')
  const filename = `${safeBase}_滚榜.html`

  const payload: RollboardStandalonePayload = {
    data: normalized,
    sourceLabel: options.sourceLabel || '离线单文件',
    settings: { ...options.settings },
    inlineLogos: logoResult.inlineLogos,
  }

  const safeTitle = escapeHtmlText(`${displayTitle} · 滚榜`)
  const safePayloadJson = serializeJsonForInlineScript(payload)

  // 单遍正则替换 + 回调返回：既防标题字面含 `__ROLLBOARD_PAYLOAD__` 引发二次误替换，
  // 又避免 JSON 中 `$&` / `$$` / `$'` 等字符触发 String.replace 特殊语义
  const placeholderRe = new RegExp(`${TITLE_PLACEHOLDER}|${PAYLOAD_PLACEHOLDER}`, 'g')
  const html = template.replace(placeholderRe, (token) =>
    token === TITLE_PLACEHOLDER ? safeTitle : safePayloadJson,
  )

  const sizeBytes = new TextEncoder().encode(html).byteLength
  return {
    html,
    filename,
    sizeBytes,
    inlinedLogoCount: logoResult.inlinedLogoCount,
    failedLogoCount: logoResult.failedLogoCount,
  }
}

/** 组装并触发浏览器下载离线单文件 RollBoard HTML。 */
export async function downloadRollboardOfflineHtml(
  options: ExportRollboardHtmlOptions,
): Promise<ExportRollboardHtmlResult> {
  const result = await buildRollboardOfflineHtml(options)
  const blob = new Blob([result.html], { type: 'text/html;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = result.filename
  document.body.appendChild(a)
  try {
    a.click()
  } finally {
    document.body.removeChild(a)
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  }
  return result
}
