import { Marked } from 'marked'
import DOMPurify from 'dompurify'
import hljs from 'highlight.js/lib/core'
import javascript from 'highlight.js/lib/languages/javascript'
import typescript from 'highlight.js/lib/languages/typescript'
import json from 'highlight.js/lib/languages/json'
import xml from 'highlight.js/lib/languages/xml'
import css from 'highlight.js/lib/languages/css'
import bash from 'highlight.js/lib/languages/bash'
import java from 'highlight.js/lib/languages/java'
import kotlin from 'highlight.js/lib/languages/kotlin'
import python from 'highlight.js/lib/languages/python'
import sql from 'highlight.js/lib/languages/sql'
import yaml from 'highlight.js/lib/languages/yaml'
import markdownLang from 'highlight.js/lib/languages/markdown'

const languages = [
  'javascript',
  'typescript',
  'json',
  'xml',
  'css',
  'bash',
  'java',
  'kotlin',
  'python',
  'sql',
  'yaml',
  'markdown',
]

hljs.registerLanguage('javascript', javascript)
hljs.registerLanguage('js', javascript)
hljs.registerLanguage('typescript', typescript)
hljs.registerLanguage('ts', typescript)
hljs.registerLanguage('json', json)
hljs.registerLanguage('xml', xml)
hljs.registerLanguage('html', xml)
hljs.registerLanguage('css', css)
hljs.registerLanguage('bash', bash)
hljs.registerLanguage('shell', bash)
hljs.registerLanguage('sh', bash)
hljs.registerLanguage('zsh', bash)
hljs.registerLanguage('java', java)
hljs.registerLanguage('kotlin', kotlin)
hljs.registerLanguage('python', python)
hljs.registerLanguage('py', python)
hljs.registerLanguage('sql', sql)
hljs.registerLanguage('yaml', yaml)
hljs.registerLanguage('yml', yaml)
hljs.registerLanguage('markdown', markdownLang)

const SHELL_LANGUAGES = new Set([
  'bash',
  'sh',
  'shell',
  'zsh',
  'console',
  'terminal',
  'powershell',
  'pwsh',
  'cmd',
  'bat',
  'fish',
])

export interface CodeBlockInfo {
  code: string
  language: string
}

export interface MarkdownRenderResult {
  html: string
  blocks: CodeBlockInfo[]
}

function escapeHtml(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

let activeBlocks: CodeBlockInfo[] = []
let activeAllowApply = false
let activeFast = false
let activePathLinks = true

export interface CodePathRef {
  path: string
  line: number | null
}

/** URL с явной схемой в inline-code: `http://localhost:5173/`, `https://example.com`, `mailto:a@b.ru`. */
export function parseCodeUrl(text: string): string | null {
  const trimmed = (text ?? '').trim()
  if (!trimmed || /\s/.test(trimmed)) return null
  if (!/^(https?:\/\/\S+|mailto:\S+)$/i.test(trimmed)) return null
  return trimmed
}

/** Путь файла в inline-code: `src/App.vue`, `./lib/a.kt:12`, `README.md`. */
export function parseCodePath(text: string): CodePathRef | null {
  if (!text || /\s/.test(text)) return null
  if (text.startsWith('http://') || text.startsWith('https://') || text.startsWith('mailto:')) return null
  const match = /^(\.{0,2}\/[^\s:]+|[A-Za-z0-9_@.-]+(?:\/[A-Za-z0-9_@.-]+)*\.[A-Za-z0-9]{1,12})(?::(\d+))?$/.exec(text)
  if (!match) return null
  const rawPath = match[1]
  if (rawPath.startsWith('http')) return null
  const line = match[2] ? Number(match[2]) : null
  return { path: rawPath, line: line && line > 0 ? line : null }
}

const marked = new Marked({
  gfm: true,
  breaks: true,
})

marked.use({
  renderer: {
    codespan(token: any) {
      const raw: string = typeof token === 'string' ? token : token?.text ?? ''
      const url = parseCodeUrl(raw)
      if (url) {
        return `<code class="url-link" data-open-url="${escapeHtml(url)}" title="Открыть в браузере">${escapeHtml(raw)}</code>`
      }
      if (activePathLinks) {
        const parsed = parseCodePath(raw)
        if (parsed) {
          const lineAttr = parsed.line != null ? ` data-open-line="${parsed.line}"` : ''
          return `<code class="path-link" data-open-path="${escapeHtml(parsed.path)}"${lineAttr}>${escapeHtml(raw)}</code>`
        }
      }
      return `<code>${escapeHtml(raw)}</code>`
    },
    code(token: any) {
      const blocks = activeBlocks
      const allowApply = activeAllowApply
      const fast = activeFast
      const codeText: string = typeof token === 'string' ? token : token.text ?? ''
      const langRaw: string = typeof token === 'string' ? '' : (token.lang ?? '').trim()
      const lang = (langRaw.split(/\s+/)[0] ?? '').toLowerCase()
      const index = blocks.length
      blocks.push({ code: codeText, language: lang })
      let highlighted: string
      if (fast) {
        highlighted = escapeHtml(codeText)
      } else if (lang && hljs.getLanguage(lang)) {
        highlighted = hljs.highlight(codeText, { language: lang }).value
      } else {
        highlighted = hljs.highlightAuto(codeText, languages).value
      }
      const label = escapeHtml(lang || 'code')
      const canApply = allowApply && !!lang && !SHELL_LANGUAGES.has(lang)
      const applyButton = canApply
        ? `<button type="button" class="code-btn code-apply" data-apply-index="${index}" data-apply-lang="${label}">Применить</button>`
        : ''
      return `<pre class="code-block"><div class="code-lang"><span class="code-lang-name">${label}</span><span class="code-actions"><button type="button" class="code-btn" data-copy-index="${index}">Копировать</button>${applyButton}</span></div><code class="hljs">${highlighted}</code></pre>`
    },
  },
})

export function renderMarkdownWithBlocks(
  source: string,
  allowApply: boolean,
  fast = false,
): MarkdownRenderResult {
  const raw = source ?? ''
  if (!raw.trim()) return { html: '', blocks: [] }
  const blocks: CodeBlockInfo[] = []
  activeBlocks = blocks
  activeAllowApply = allowApply
  activeFast = fast
  activePathLinks = !fast
  const parsed = marked.parse(raw) as string
  const html = DOMPurify.sanitize(parsed, {
    ADD_ATTR: [
      'target',
      'data-copy-index',
      'data-apply-index',
      'data-apply-lang',
      'data-open-path',
      'data-open-line',
      'data-open-url',
    ],
  })
  return { html, blocks }
}

export function renderMarkdown(source: string): string {
  return renderMarkdownWithBlocks(source, false).html
}
