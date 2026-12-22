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

const EXPLICIT_BLOCKED_SCHEMES = /^(?:javascript|vbscript|data|blob|mailto|tel|sms|about):/i;
const CONTROL_CHAR_PATTERN = /[\u0000-\u001f\u007f]/;
const HASH_LINE_PATTERN = /^L?(\d+)(?:(?::|C)\d+)?(?:-L?\d+(?:(?::|C)\d+)?)?$/i;
const COLON_LOCATION_PATTERN = /:(\d+)(?::(\d+))?(?:-\d+(?::\d+)?)?$/;
const POSIX_LOCAL_ROOT_PATTERN = /^\/(?:Users|home|Volumes|private|tmp|var|opt|mnt|srv|workspace|workspaces|root)\//i;

function unwrapAndDecodeHref(href: string): string {
  let trimmed = href.trim();
  if (trimmed.length >= 2 && trimmed.startsWith('<') && trimmed.endsWith('>')) {
    trimmed = trimmed.slice(1, -1).trim();
  }
  try {
    return decodeURIComponent(trimmed).trim();
  } catch {
    return trimmed;
  }
}

function stripFileScheme(input: string): { value: string; isFileUrl: boolean } {
  if (!/^file:/i.test(input)) return { value: input, isFileUrl: false };
  let rest = input.slice(5);
  if (rest.startsWith('///')) {
    rest = rest.slice(2);
  } else if (/^\/\/localhost\//i.test(rest)) {
    rest = rest.slice(11);
  } else if (rest.startsWith('//')) {
    const afterSlashes = rest.slice(2);
    if (/^[A-Za-z]:\//.test(afterSlashes)) {
      return { value: afterSlashes, isFileUrl: true };
    }
    return { value: rest, isFileUrl: true };
  }
  if (/^\/[A-Za-z]:\//.test(rest)) {
    rest = rest.slice(1);
  }
  return { value: rest, isFileUrl: true };
}

function normalizeSystemPrefix(value: string): string {
  return value.replace(/^\/private\/(var|tmp|etc)(?=\/|$)/i, '/$1');
}

function splitPathAndLocation(input: string): { pathPart: string; line: number | null; column: number | null } | null {
  let target = input;
  let hashLine: number | null = null;
  const hashIndex = target.indexOf('#');
  if (hashIndex >= 0) {
    const fragment = target.slice(hashIndex + 1);
    const lineMatch = fragment.match(HASH_LINE_PATTERN);
    if (lineMatch) hashLine = Number(lineMatch[1]);
    target = target.slice(0, hashIndex);
  }
  if (!target) return null;

  const location = target.match(COLON_LOCATION_PATTERN);
  const pathPart = location ? target.slice(0, location.index) : target;
  if (!pathPart) return null;
  return {
    pathPart,
    line: location ? Number(location[1]) : hashLine,
    column: location && location[2] ? Number(location[2]) : null
  };
}

/** 从 Markdown 链接目标中提取文件路径部分与可选行号（支持 `:12`、`:12:5`、`:12-20`、`#L12`、`#L12-L20`、`#12`）。 */
export function extractHrefLine(rawHref: unknown): { pathPart: string; line: number | null; column: number | null } | null {
  if (typeof rawHref !== 'string') return null;
  const decoded = unwrapAndDecodeHref(rawHref);
  if (!decoded || CONTROL_CHAR_PATTERN.test(decoded) || decoded.startsWith('#') || decoded.startsWith('?')) {
    return null;
  }
  const normalized = decoded.replace(/\\/g, '/');
  if (EXPLICIT_BLOCKED_SCHEMES.test(normalized)) return null;
  return splitPathAndLocation(normalized);
}

function prepareLocalPath(href: unknown): {
  rawPath: string;
  line: number | null;
  column: number | null;
  windowsAbsolute: boolean;
  isFileUrl: boolean;
} | null {
  if (typeof href !== 'string') return null;
  const decoded = unwrapAndDecodeHref(href);
  if (!decoded || CONTROL_CHAR_PATTERN.test(decoded) || decoded.startsWith('#') || decoded.startsWith('?') || decoded.startsWith('//')) {
    return null;
  }

  const slashNormalized = decoded.replace(/\\/g, '/');
  const { value: normalizedInput, isFileUrl } = stripFileScheme(slashNormalized);
  if (!normalizedInput || normalizedInput.startsWith('//')) return null;

  const windowsAbsolute = /^[A-Za-z]:\//.test(normalizedInput);
  if (isFileUrl && !windowsAbsolute && !normalizedInput.startsWith('/')) {
    return null;
  }
  if (!windowsAbsolute && (EXPLICIT_BLOCKED_SCHEMES.test(normalizedInput) || /:\/\/|^[A-Za-z][A-Za-z0-9+.-]*:[^\d]/.test(normalizedInput))) {
    return null;
  }

  const parsed = splitPathAndLocation(normalizedInput);
  if (!parsed || parsed.pathPart.startsWith('//')) return null;
  if (!windowsAbsolute && parsed.pathPart.includes(':')) return null;
  return {
    rawPath: parsed.pathPart,
    line: parsed.line,
    column: parsed.column,
    windowsAbsolute,
    isFileUrl
  };
}

export function resolveFileReference(href: unknown, workspace: unknown) {
  const prepared = prepareLocalPath(href);
  if (!prepared) return null;
  const { rawPath, line, column, windowsAbsolute } = prepared;

  const cleanWorkspace = normalizeSystemPrefix(String(workspace || '').replace(/\\/g, '/').replace(/\/+$/, ''));
  const workspaceName = cleanWorkspace.split('/').filter(Boolean).pop() || '';
  const workspaceLower = cleanWorkspace.toLowerCase();
  let path = '';

  if (rawPath.startsWith('/') || windowsAbsolute) {
    const normalizedPath = windowsAbsolute ? rawPath : normalizeSystemPrefix(rawPath);
    const normalizedLower = normalizedPath.toLowerCase();
    const sameRoot = Boolean(cleanWorkspace)
      && (normalizedLower === workspaceLower || normalizedLower.startsWith(workspaceLower + '/'));
    if (sameRoot) {
      path = normalizedPath.slice(cleanWorkspace.length).replace(/^\/+/, '');
    } else {
      const relative = normalizedPath.replace(/^\/+/, '');
      const first = relative.split('/')[0] || '';
      const firstLower = first.toLowerCase();
      const wsNameLower = workspaceName.toLowerCase();
      if (!workspaceName || (firstLower !== wsNameLower && !firstLower.startsWith(wsNameLower + '-'))) {
        return null;
      }
      path = firstLower === wsNameLower ? relative.slice(first.length).replace(/^\/+/, '') : relative;
    }
  } else {
    path = rawPath.replace(/^(?:\.\/)+/, '').replace(/\/+$/, '');
  }

  if (!path || path.split('/').some((part) => !part || part === '.' || part === '..')) {
    return null;
  }
  return { path, line, column };
}

/** 识别工作区外的合法本地绝对文件路径（仅用于只读展示与复制路径降级，绝不放行路径穿越或危险协议）。 */
export function parseExternalFileReference(href: unknown) {
  const prepared = prepareLocalPath(href);
  if (!prepared) return null;
  const { rawPath, line, column, windowsAbsolute, isFileUrl } = prepared;
  const trimmedPath = rawPath.replace(/\/+$/, '');

  let isLocalAbsolute = false;
  let segments: string[] = [];
  if (windowsAbsolute) {
    const afterDrive = trimmedPath.slice(3);
    segments = afterDrive ? afterDrive.split('/') : [];
    isLocalAbsolute = segments.length >= 1;
  } else if (trimmedPath.startsWith('/')) {
    segments = trimmedPath.slice(1).split('/');
    isLocalAbsolute = isFileUrl
      ? segments.length >= 1
      : (POSIX_LOCAL_ROOT_PATTERN.test(trimmedPath) && segments.length >= 2);
  }
  if (!isLocalAbsolute || segments.some((part) => !part || part === '.' || part === '..')) {
    return null;
  }
  return { path: trimmedPath, line, column };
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
