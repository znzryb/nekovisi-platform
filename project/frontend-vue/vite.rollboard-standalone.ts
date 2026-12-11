import path from 'node:path'
import { fileURLToPath } from 'node:url'

import vue from '@vitejs/plugin-vue'
import { build as viteBuild, type Plugin } from 'vite'

export const STANDALONE_TEMPLATE_ROUTE = '/rollboard-standalone-template.html'
export const STANDALONE_TEMPLATE_FILENAME = 'rollboard-standalone-template.html'
export const STANDALONE_TITLE_PLACEHOLDER = '__ROLLBOARD_TITLE__'
export const STANDALONE_PAYLOAD_PLACEHOLDER = '__ROLLBOARD_PAYLOAD__'

const ROOT_DIR = fileURLToPath(new URL('.', import.meta.url))
const WATCHED_PREFIXES = [
  path.resolve(ROOT_DIR, 'src/components/rollcall') + path.sep,
  path.resolve(ROOT_DIR, 'src/standalone') + path.sep,
  path.resolve(ROOT_DIR, 'src/types/rollcall.ts'),
]

function escapeInlineScript(js: string): string {
  return js
    .replace(/<\/script/gi, '<\\/script')
    .replace(/<!--/g, '<\\!--')
}

function escapeInlineStyle(css: string): string {
  return css.replace(/<\/style/gi, '<\\/style')
}

export async function buildStandaloneTemplateHtml(rootDir = ROOT_DIR): Promise<string> {
  const output = await viteBuild({
    configFile: false,
    root: rootDir,
    publicDir: false,
    logLevel: 'silent',
    plugins: [vue()],
    resolve: {
      alias: {
        '@': path.resolve(rootDir, 'src'),
      },
    },
    define: {
      'process.env.NODE_ENV': JSON.stringify('production'),
      __VUE_OPTIONS_API__: 'false',
      __VUE_PROD_DEVTOOLS__: 'false',
      __VUE_PROD_HYDRATION_MISMATCH_DETAILS__: 'false',
    },
    build: {
      write: false,
      minify: 'esbuild',
      cssCodeSplit: false,
      assetsInlineLimit: 0,
      lib: {
        entry: path.resolve(rootDir, 'src/standalone/rollboardStandalone.ts'),
        name: 'RollboardStandalone',
        formats: ['iife'],
        fileName: () => 'rollboard-standalone.iife.js',
      },
      rollupOptions: {
        output: {
          inlineDynamicImports: true,
        },
      },
    },
  })

  const outputs = Array.isArray(output) ? output : [output]
  let jsCode = ''
  const cssParts: string[] = []

  for (const bundle of outputs) {
    if (!('output' in bundle)) continue
    for (const item of bundle.output) {
      if (item.type === 'chunk' && item.isEntry) {
        jsCode = item.code
      } else if (item.type === 'asset' && item.fileName.endsWith('.css')) {
        cssParts.push(typeof item.source === 'string' ? item.source : new TextDecoder().decode(item.source))
      }
    }
  }

  if (!jsCode) {
    throw new Error('Failed to build standalone RollBoard IIFE bundle: missing entry chunk')
  }

  const cssCode = cssParts.join('\n')
  return [
    '<!doctype html>',
    '<html lang="zh-CN">',
    '<head>',
    '  <meta charset="UTF-8" />',
    '  <link rel="icon" href="data:image/svg+xml,<svg xmlns=\'http://www.w3.org/2000/svg\' viewBox=\'0 0 100 100\'><text y=\'.9em\' font-size=\'90\'>🐾</text></svg>" />',
    '  <meta name="viewport" content="width=device-width, initial-scale=1.0" />',
    `  <title>${STANDALONE_TITLE_PLACEHOLDER}</title>`,
    `  <style>html,body{margin:0;height:100%;background:#05070b;overflow:hidden;}\n${escapeInlineStyle(cssCode)}</style>`,
    '</head>',
    '<body>',
    '  <div id="rollboard-app"></div>',
    `  <script id="rollboard-payload" type="application/json">${STANDALONE_PAYLOAD_PLACEHOLDER}</script>`,
    `  <script>${escapeInlineScript(jsCode)}</script>`,
    '</body>',
    '</html>',
    '',
  ].join('\n')
}

function isRollcallSourceFile(filePath: string): boolean {
  const resolved = path.resolve(filePath)
  return WATCHED_PREFIXES.some((prefix) => resolved === prefix || resolved.startsWith(prefix))
}

/**
 * Vite 插件：为 RollBoard 离线 HTML 导出提供单文件经典 IIFE 播放器模板。
 * - 生产构建（`vite build`）：自动在 `dist/` 下产出 `rollboard-standalone-template.html`。
 * - 开发服务器（`vite dev`）：按需惰性构建并缓存，相关源码变更时自动失效重建。
 * - 单测模式（Vitest）：跳过构建以保持测试零额外耗时。
 */
export function rollboardStandalonePlugin(): Plugin {
  let isTestMode = Boolean(process.env.VITEST)
  let cacheEpoch = 0
  let cachedHtml: string | null = null
  let inflight: Promise<string> | null = null

  async function getTemplateHtml(): Promise<string> {
    if (cachedHtml !== null) return cachedHtml
    if (!inflight) {
      const epoch = cacheEpoch
      const task = buildStandaloneTemplateHtml(ROOT_DIR)
        .then((html) => {
          if (epoch === cacheEpoch) {
            cachedHtml = html
          }
          return html
        })
        .finally(() => {
          if (inflight === task) {
            inflight = null
          }
        })
      inflight = task
    }
    return inflight
  }

  return {
    name: 'nekovisi-rollboard-standalone',
    configResolved(config) {
      if (config.mode === 'test' || process.env.VITEST) {
        isTestMode = true
      }
    },
    configureServer(server) {
      if (isTestMode) return
      const invalidate = (filePath: string) => {
        if (isRollcallSourceFile(filePath)) {
          cacheEpoch += 1
          cachedHtml = null
          inflight = null
        }
      }
      server.watcher.on('change', invalidate)
      server.watcher.on('add', invalidate)
      server.watcher.on('unlink', invalidate)

      server.middlewares.use(async (req, res, next) => {
        const reqPath = (req.url || '').split('?')[0]
        if (reqPath !== STANDALONE_TEMPLATE_ROUTE) {
          next()
          return
        }
        try {
          const html = await getTemplateHtml()
          res.statusCode = 200
          res.setHeader('Content-Type', 'text/html; charset=utf-8')
          res.setHeader('Cache-Control', 'no-store')
          res.end(html)
        } catch (err) {
          res.statusCode = 500
          res.setHeader('Content-Type', 'text/plain; charset=utf-8')
          res.end(err instanceof Error ? err.message : String(err))
        }
      })
    },
    async generateBundle() {
      if (isTestMode) return
      const html = await buildStandaloneTemplateHtml(ROOT_DIR)
      this.emitFile({
        type: 'asset',
        fileName: STANDALONE_TEMPLATE_FILENAME,
        source: html,
      })
    },
  }
}
