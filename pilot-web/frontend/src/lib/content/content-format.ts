const CALLOUTS: Record<string, { kind: string; label: string }> = {
  NOTE: { kind: 'note', label: '说明' },
  TIP: { kind: 'tip', label: '建议' },
  IMPORTANT: { kind: 'important', label: '重点' },
  WARNING: { kind: 'warning', label: '注意' },
  CAUTION: { kind: 'caution', label: '风险' }
};

export function parseCallout(lines: readonly string[] | null | undefined) {
  if (!Array.isArray(lines) || !lines.length) {
    return null;
  }
  const match = String(lines[0]).trim().match(/^\[!(NOTE|TIP|IMPORTANT|WARNING|CAUTION)\]$/i);
  if (!match) {
    return null;
  }
  const meta = CALLOUTS[match[1].toUpperCase()];
  return {
    ...meta,
    lines: lines.slice(1)
  };
}

const EXPLICIT_BLOCKED_SCHEMES = /^(?:javascript|vbscript|data|blob|mailto|tel|sms|about|file):/i;

export function resolveFileReference(href: unknown, workspace: unknown) {
  if (typeof href !== 'string') {
    return null;
  }

  let decoded: string;
  try {
    decoded = decodeURIComponent(href).trim();
  } catch {
    return null;
  }
  if (!decoded || decoded.startsWith('#') || decoded.startsWith('?') || decoded.startsWith('//')) {
    return null;
  }

  const normalizedInput = decoded.replace(/\\/g, '/');
  const windowsAbsolute = /^[A-Za-z]:\//.test(normalizedInput);
  if (!windowsAbsolute && (EXPLICIT_BLOCKED_SCHEMES.test(normalizedInput) || /:\/\/|^[A-Za-z][A-Za-z0-9+.-]*:[^\d]/.test(normalizedInput))) {
    return null;
  }

  // 支持可选 `#L12` / `#section` 后缀：优先识别 `#L12` 行号，再按 `:line[:col]` 解析。
  let target = normalizedInput;
  let hashLine: number | null = null;
  const hashIndex = target.indexOf('#');
  if (hashIndex >= 0) {
    const fragment = target.slice(hashIndex + 1);
    const lineMatch = fragment.match(/^L(\d+)(?:-L?\d+)?$/i);
    if (lineMatch) hashLine = Number(lineMatch[1]);
    target = target.slice(0, hashIndex);
  }
  if (!target) return null;

  const location = target.match(/:(\d+)(?::(\d+))?$/);
  const rawPath = location ? target.slice(0, location.index) : target;
  if (!rawPath || rawPath.startsWith('//')) return null;
  if (!windowsAbsolute && rawPath.includes(':')) return null;

  const cleanWorkspace = String(workspace || '').replace(/\\/g, '/').replace(/\/+$/, '');
  const workspaceName = cleanWorkspace.split('/').filter(Boolean).pop() || '';
  let path = '';

  if (rawPath.startsWith('/') || windowsAbsolute) {
    const sameRoot = cleanWorkspace && (windowsAbsolute
      ? rawPath.toLowerCase() === cleanWorkspace.toLowerCase() || rawPath.toLowerCase().startsWith(cleanWorkspace.toLowerCase() + '/')
      : rawPath === cleanWorkspace || rawPath.startsWith(cleanWorkspace + '/'));
    if (sameRoot) {
      path = rawPath.slice(cleanWorkspace.length).replace(/^\/+/, '');
    } else {
      const relative = rawPath.replace(/^\/+/, '');
      const first = relative.split('/')[0] || '';
      if (!workspaceName || (first !== workspaceName && !first.startsWith(workspaceName + '-'))) {
        return null;
      }
      path = first === workspaceName ? relative.slice(first.length).replace(/^\/+/, '') : relative;
    }
  } else {
    path = rawPath.replace(/^(?:\.\/)+/, '').replace(/\/+$/, '');
  }

  if (!path || path.split('/').some((part) => !part || part === '.' || part === '..')) {
    return null;
  }
  return {
    path,
    line: location ? Number(location[1]) : hashLine,
    column: location && location[2] ? Number(location[2]) : null
  };
}

export function languageLabel(language: unknown) {
  const value = String(language || '').trim().toLowerCase();
  const labels: Record<string, string> = {
    js: 'JavaScript',
    javascript: 'JavaScript',
    ts: 'TypeScript',
    typescript: 'TypeScript',
    sh: 'Shell',
    bash: 'Shell',
    zsh: 'Shell',
    py: 'Python',
    python: 'Python',
    java: 'Java',
    json: 'JSON',
    yaml: 'YAML',
    yml: 'YAML',
    html: 'HTML',
    htm: 'HTML',
    'html-widget': '交互组件',
    'live-html': '交互组件',
    interactive: '交互组件',
    widget: '交互组件',
    'svg-widget': '交互 SVG',
    svg: 'SVG',
    css: 'CSS',
    sql: 'SQL',
    md: 'Markdown',
    markdown: 'Markdown',
    diff: 'Diff',
    patch: 'Diff',
    xml: 'XML',
    csv: 'CSV',
    mermaid: '图表',
    math: '公式',
    latex: '公式',
    tex: '公式',
    jsx: 'JSX',
    tsx: 'TSX',
    go: 'Go',
    rs: 'Rust',
    rust: 'Rust',
    toml: 'TOML'
  };
  return labels[value] || (value ? value.toUpperCase() : '代码');
}

const WIDGET_LANGUAGES = new Set(['html-widget', 'interactive', 'widget', 'svg-widget', 'live-html']);
const HTML_LANGUAGES = new Set(['html', 'htm', 'xhtml']);

/**
 * 模型输出按类型分流，和常见编码产品一致：
 * 能画出来的（交互组件、SVG、完整 HTML、含脚本的 Canvas/SVG HTML）默认预览；Diff 按行着色；其余保持源码。
 */
export function outputKind(language: unknown, code: unknown, meta?: unknown) {
  const lang = String(language || '').trim().toLowerCase();
  const body = String(code || '').trim();
  const info = String(meta || '').trim().toLowerCase();
  if (WIDGET_LANGUAGES.has(lang) || ((HTML_LANGUAGES.has(lang) || lang === 'svg') && /\b(?:interactive|widget|live)\b/.test(info))) {
    return 'widget';
  }
  if (HTML_LANGUAGES.has(lang) && /<(?:svg|canvas)\b/i.test(body) && /<script\b/i.test(body)) {
    return 'widget';
  }
  if ((lang === 'svg' || /^<svg\b/i.test(body)) && /<\/svg>/i.test(body)) {
    return 'svg';
  }
  if ((HTML_LANGUAGES.has(lang) || /^<!doctype\s+html/i.test(body)) && /<\/html>/i.test(body)) {
    return 'html';
  }
  if (lang === 'diff' || lang === 'patch') {
    return 'diff';
  }
  if (lang === 'mermaid') {
    return 'mermaid';
  }
  if (lang === 'math' || lang === 'latex' || lang === 'tex') {
    return 'math';
  }
  return 'code';
}

/** 局部 HTML 片段带脚本或画布/样式结构时，默认保源码可读，同时提供一键交互渲染。 */
export function isPreviewableHtmlSnippet(language: unknown, code: unknown, meta?: unknown): boolean {
  const lang = String(language || '').trim().toLowerCase();
  if (!HTML_LANGUAGES.has(lang)) return false;
  if (outputKind(lang, code, meta) !== 'code') return false;
  const body = String(code || '').trim();
  if (!body) return false;
  if (/<script\b/i.test(body)) return true;
  if (/<(?:canvas|svg)\b/i.test(body)) return true;
  if (/<style\b/i.test(body) && (body.match(/<[a-z][\w:-]*\b/gi)?.length ?? 0) >= 3) return true;
  return false;
}

/** 流式未闭合围栏的富内容候选判断，避免闭合前提前创建 iframe 引起反复刷新。 */
export function isStreamingRichCandidate(language: unknown, code: unknown, meta?: unknown): boolean {
  const kind = outputKind(language, code, meta);
  if (kind !== 'code' && kind !== 'diff') return true;
  const lang = String(language || '').trim().toLowerCase();
  const body = String(code || '').trim();
  if (lang === 'svg' || lang === 'mermaid' || lang === 'math' || lang === 'latex' || lang === 'tex') return true;
  if (HTML_LANGUAGES.has(lang) && (/^<!doctype\s+html/i.test(body) || /^<html\b/i.test(body) || /<(?:svg|canvas|script)\b/i.test(body))) {
    return true;
  }
  return false;
}

export function extractWidgetTitle(meta: unknown, code: unknown): string {
  const info = String(meta || '');
  const metaMatch = info.match(/\btitle\s*=\s*(?:"([^"\n]+)"|'([^'\n]+)')/i);
  const fromMeta = (metaMatch?.[1] || metaMatch?.[2] || '').trim();
  if (fromMeta) return fromMeta.slice(0, 48);
  const titleMatch = String(code || '').match(/<title\b[^>]*>([^<]{1,80})<\/title>/i);
  const fromHtml = (titleMatch?.[1] || '').replace(/\s+/g, ' ').trim();
  return fromHtml ? fromHtml.slice(0, 48) : '';
}

export function sandboxDownloadFileName(title: unknown, fallback = 'interactive-widget'): string {
  const safe = String(title || '').replace(/[\\/:*?"<>|\p{Cc}\s]+/gu, '-').replace(/^-+|-+$/g, '').slice(0, 40);
  const base = safe || fallback;
  return /\.html?$/i.test(base) ? base : `${base}.html`;
}

/** 聊天里的图片只接受网页地址和图片 data URL，避免 javascript: 一类源。 */
export function safeImageSource(url: unknown) {
  const value = String(url || '').trim();
  if (/^https?:\/\//i.test(value)) {
    return value;
  }
  if (/^data:image\/(png|jpeg|jpg|gif|webp|svg\+xml);base64,[a-z0-9+/=\s]+$/i.test(value)) {
    return value.replace(/\s/g, '');
  }
  return null;
}

/** 与服务端一致的保守估算：ASCII 约 4 字符/token，中文等宽字符约 1 字符/token。 */
export function estimateTextTokens(content: unknown) {
  const text = String(content || '');
  let ascii = 0;
  let wide = 0;
  for (const char of text) {
    if (char.codePointAt(0)! < 0x80) ascii += 1;
    else wide += 1;
  }
  return Math.ceil(ascii / 4) + wide;
}
