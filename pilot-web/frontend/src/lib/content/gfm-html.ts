/**
 * Safe GitHub Flavored Markdown (GFM) HTML whitelist parser, XSS sanitizer,
 * and cross-platform relative Markdown asset resolver.
 *
 * Pure DOM-creator implementation (no innerHTML / DOMParser dependency) so both
 * browser rendering and Node FakeNode unit tests run identically.
 */

import { extractHrefLine } from './content-format.js';

export interface MarkdownRenderOptions {
  workspace?: string;
  resolveImageUrl?: (rawSrc: string) => string | null;
  resolveLinkFile?: (rawHref: string) => string | null;
  openFile?: (resolvedPath: string, line?: number | null) => void;
}

export interface MarkdownBlockLike {
  start: number;
  end: number;
  key: string;
  node: Node;
}

export type InlineParser = (text: string, options?: MarkdownRenderOptions) => DocumentFragment;
export type BlockParser = (
  lines: string[],
  offset?: number,
  options?: number | (MarkdownRenderOptions & { streaming?: boolean; depth?: number })
) => MarkdownBlockLike[];

const ENTITY_MAP: Record<string, string> = {
  amp: '&',
  lt: '<',
  gt: '>',
  quot: '"',
  apos: "'",
  nbsp: '\u00a0',
  colon: ':',
  tab: '\t',
  newline: '\n',
  lpar: '(',
  rpar: ')',
  sol: '/',
  bsol: '\\'
};

/** Decode standard & numeric HTML entities in a single pass (prevents double-unescape bypasses). */
export function decodeHtmlEntities(raw: string): string {
  return raw.replace(/&(?:#(\d+)|#x([0-9a-fA-F]+)|([a-zA-Z]+));/g, (full, dec, hex, name) => {
    if (dec) {
      const code = Number.parseInt(dec, 10);
      if (!Number.isFinite(code) || code <= 0 || code > 0x10ffff) return '\ufffd';
      return String.fromCodePoint(code);
    }
    if (hex) {
      const code = Number.parseInt(hex, 16);
      if (!Number.isFinite(code) || code <= 0 || code > 0x10ffff) return '\ufffd';
      return String.fromCodePoint(code);
    }
    const mapped = ENTITY_MAP[String(name).toLowerCase()];
    return mapped ?? full;
  });
}

/** Normalize Windows backslashes to POSIX forward slashes. */
export function normalizeSlashPath(value: string): string {
  return value.replace(/\\+/g, '/');
}

function hasControlOrInvalidSchemeChars(value: string): boolean {
  return /[\u0000-\u001f\u007f]/.test(value);
}

function inspectScheme(decoded: string): string | null {
  const collapsed = decoded.replace(/[\u0000-\u0020\u007f]+/g, '');
  const match = collapsed.match(/^([a-zA-Z][a-zA-Z0-9+.-]*):/);
  return match ? match[1].toLowerCase() : null;
}

/**
 * Resolve a Markdown relative asset/link path against the current previewed file path.
 * Normalizes `\` -> `/`, ignores `?query` / `#hash` when computing file path, and rejects
 * any scheme, leading `/`, Windows drive letter, or `..` traversal past workspace root.
 */
export function resolveMarkdownRelativePath(baseFilePath: string | undefined, rawPath: string): string | null {
  const decoded = decodeHtmlEntities(rawPath).trim();
  if (!decoded || decoded.includes('\0') || hasControlOrInvalidSchemeChars(decoded)) return null;
  const pathOnly = decoded.split(/[?#]/, 1)[0].trim();
  if (!pathOnly) return null;
  if (inspectScheme(decoded) !== null) return null;

  const normRaw = normalizeSlashPath(pathOnly);
  if (normRaw.startsWith('/') || normRaw.startsWith('//') || /^[a-zA-Z]:/.test(normRaw)) return null;

  const normBase = normalizeSlashPath((baseFilePath || '').trim());
  const baseSegments = normBase ? normBase.split('/') : [];
  if (baseSegments.length > 0) baseSegments.pop(); // drop filename to get directory

  const stack: string[] = [];
  for (const seg of baseSegments) {
    if (!seg || seg === '.') continue;
    if (seg === '..') {
      if (stack.length > 0) stack.pop();
      continue;
    }
    stack.push(seg);
  }

  for (const seg of normRaw.split('/')) {
    if (!seg || seg === '.') continue;
    if (seg === '..') {
      if (stack.length === 0) return null;
      stack.pop();
      continue;
    }
    stack.push(seg);
  }

  return stack.length > 0 ? stack.join('/') : null;
}

/** Validate `href` against safe link protocols and safe relative paths. */
export function sanitizeHref(raw: string): string | null {
  const decoded = decodeHtmlEntities(raw).trim();
  if (!decoded || decoded.includes('\0') || hasControlOrInvalidSchemeChars(decoded)) return null;
  if (decoded.startsWith('#')) return decoded;
  if (decoded.startsWith('//')) return null;

  const scheme = inspectScheme(decoded);
  if (scheme !== null) {
    if (scheme === 'http' || scheme === 'https' || scheme === 'mailto' || scheme === 'tel') {
      return decoded;
    }
    return null;
  }

  const norm = normalizeSlashPath(decoded);
  if (norm.startsWith('/') || /^[a-zA-Z]:/.test(norm)) return null;
  return decoded;
}

/** Validate `img[src]` against safe URLs, non-SVG raster data URIs, and optional workspace asset resolver. */
export function sanitizeImageSrc(raw: string, options?: MarkdownRenderOptions): string | null {
  const decoded = decodeHtmlEntities(raw).trim();
  if (!decoded || decoded.includes('\0') || hasControlOrInvalidSchemeChars(decoded)) return null;
  if (decoded.startsWith('//')) return null;

  const scheme = inspectScheme(decoded);
  if (scheme === 'http' || scheme === 'https') return decoded;
  if (scheme === 'data') {
    if (/^data:image\/(?:png|jpe?g|gif|webp|avif);base64,[A-Za-z0-9+/=\s]+$/i.test(decoded)) {
      return decoded;
    }
    return null;
  }
  if (scheme !== null) return null;

  if (options?.resolveImageUrl) {
    return options.resolveImageUrl(decoded);
  }

  if (decoded.startsWith('/api/')) return decoded;
  const rel = resolveMarkdownRelativePath('', decoded);
  return rel ? decoded : null;
}

/** Tags whose entire open-to-close payload MUST be discarded to neutralize XSS / active embeds. */
const DROP_WITH_BODY_TAGS = new Set([
  'script',
  'style',
  'iframe',
  'svg',
  'object',
  'form',
  'noscript',
  'template',
  'applet',
  'frame',
  'frameset',
  'math',
  'textarea',
  'select',
  'button',
  'title',
  'xmp'
]);

const DROP_VOID_TAGS = new Set(['embed', 'input', 'meta', 'link', 'base', 'param', 'source', 'track', 'area']);

const BLOCK_CONTAINER_TAGS = new Set([
  'div',
  'details',
  'p',
  'h1',
  'h2',
  'h3',
  'h4',
  'h5',
  'h6',
  'table',
  'thead',
  'tbody',
  'ul',
  'ol',
  'blockquote'
]);

const INLINE_PAIRED_TAGS = new Set([
  'a',
  'strong',
  'b',
  'em',
  'i',
  'code',
  'kbd',
  'sup',
  'sub',
  'del',
  's',
  'span'
]);

const CODE_LITERAL_TAGS = new Set(['code', 'kbd']);

const ALIGN_ALLOWED = new Set(['left', 'center', 'right']);

interface ParsedOpenTag {
  tag: string;
  attrs: Record<string, string>;
  selfClosing: boolean;
  endIndex: number;
}

/** Find closing `>` of a tag starting after `<tagName`, respecting single and double quotes. */
function findTagClose(text: string, start: number): number {
  let quote: '"' | "'" | null = null;
  for (let i = start; i < text.length; i++) {
    const ch = text[i];
    if (quote) {
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (ch === '>') {
      return i;
    }
  }
  return -1;
}

/** Parse attributes cleanly (supports quoted, single-quoted, unquoted, boolean, and `/` separators). */
function parseHtmlAttributes(raw: string): Record<string, string> {
  const attrs: Record<string, string> = {};
  let i = 0;
  const len = raw.length;
  while (i < len) {
    while (i < len && /[\s/]/.test(raw[i])) i++;
    if (i >= len) break;
    const nameStart = i;
    while (i < len && /[a-zA-Z0-9_:-]/.test(raw[i])) i++;
    if (i === nameStart) {
      i++;
      continue;
    }
    const name = raw.slice(nameStart, i).toLowerCase();
    while (i < len && /\s/.test(raw[i])) i++;
    let value = '';
    if (i < len && raw[i] === '=') {
      i++;
      while (i < len && /\s/.test(raw[i])) i++;
      if (i < len && (raw[i] === '"' || raw[i] === "'")) {
        const quote = raw[i];
        i++;
        const valStart = i;
        while (i < len && raw[i] !== quote) i++;
        value = raw.slice(valStart, i);
        if (i < len && raw[i] === quote) i++;
      } else {
        const valStart = i;
        while (i < len && !/[\s>]/.test(raw[i])) {
          if (raw[i] === '/' && (i + 1 >= len || /[\s>]/.test(raw[i + 1]))) break;
          i++;
        }
        value = raw.slice(valStart, i);
      }
    } else {
      value = '';
    }
    if (!(name in attrs)) {
      attrs[name] = decodeHtmlEntities(value);
    }
  }
  return attrs;
}

function parseOpenTagAt(text: string, index: number): ParsedOpenTag | null {
  if (text[index] !== '<') return null;
  const head = text.slice(index + 1).match(/^([a-zA-Z][a-zA-Z0-9]*)(?=[\s/>])/);
  if (!head) return null;
  const tag = head[1].toLowerCase();
  const afterName = index + 1 + head[1].length;
  const closeIdx = findTagClose(text, afterName);
  if (closeIdx < 0) return null;
  const rawBody = text.slice(afterName, closeIdx);
  const trimmedEnd = rawBody.trimEnd();
  const selfClosing = trimmedEnd.endsWith('/');
  const attrSlice = selfClosing ? trimmedEnd.slice(0, -1) : rawBody;
  return {
    tag,
    attrs: parseHtmlAttributes(attrSlice),
    selfClosing,
    endIndex: closeIdx + 1
  };
}

function findClosingTag(text: string, fromIndex: number, tag: string): { openCloseEnd: number; closeStart: number; closeEnd: number } | null {
  const tagRe = new RegExp(`<(\/?)(${tag})(?=[\\s/>])`, 'gi');
  tagRe.lastIndex = fromIndex;
  let depth = 1;
  let match: RegExpExecArray | null;
  while ((match = tagRe.exec(text)) !== null) {
    const closeGt = findTagClose(text, match.index + match[0].length);
    if (closeGt < 0) return null;
    const isClose = match[1] === '/';
    const rawBetween = text.slice(match.index + match[0].length, closeGt);
    const selfClosing = !isClose && rawBetween.trimEnd().endsWith('/');
    if (isClose) {
      depth -= 1;
      if (depth === 0) {
        return {
          openCloseEnd: fromIndex,
          closeStart: match.index,
          closeEnd: closeGt + 1
        };
      }
    } else if (!selfClosing) {
      depth += 1;
    }
    tagRe.lastIndex = closeGt + 1;
  }
  return null;
}

function applySafeAlign(node: Element, attrs: Record<string, string>) {
  const align = (attrs.align || '').trim().toLowerCase();
  if (ALIGN_ALLOWED.has(align)) {
    node.className = node.className ? `${node.className} md-align-${align}` : `md-align-${align}`;
  }
}

function sanitizeImageDimension(raw: string | undefined): { attr: string | null; cssWidth: string | null } {
  if (!raw) return { attr: null, cssWidth: null };
  const cleaned = raw.trim().toLowerCase();
  if (/^\d{1,4}$/.test(cleaned)) return { attr: cleaned, cssWidth: null };
  if (/^\d{1,4}px$/.test(cleaned)) return { attr: cleaned.slice(0, -2), cssWidth: null };
  if (/^(?:100|[1-9]?\d)%$/.test(cleaned)) return { attr: null, cssWidth: cleaned };
  return { attr: null, cssWidth: null };
}

function setElementStyle(node: Element, prop: 'width' | 'height', value: string) {
  const maybeStyled = node as unknown as { style?: Record<string, string> };
  if (maybeStyled.style && typeof maybeStyled.style === 'object') {
    maybeStyled.style[prop] = value;
  }
}

export function buildSafeImageElement(
  rawSrc: string,
  attrs: Record<string, string>,
  options?: MarkdownRenderOptions,
  inlineHtml = false
): HTMLImageElement | null {
  const safeSrc = sanitizeImageSrc(rawSrc, options);
  if (!safeSrc) return null;

  const img = document.createElement('img');
  img.className = inlineHtml ? 'md-image md-html-image' : 'md-image';
  img.setAttribute('alt', attrs.alt ?? '');
  img.setAttribute('src', safeSrc);
  if (attrs.title) img.setAttribute('title', attrs.title);

  const w = sanitizeImageDimension(attrs.width);
  if (w.attr) img.setAttribute('width', w.attr);
  if (w.cssWidth) setElementStyle(img, 'width', w.cssWidth);

  const h = sanitizeImageDimension(attrs.height);
  if (h.attr) img.setAttribute('height', h.attr);
  if (h.cssWidth) setElementStyle(img, 'height', h.cssWidth);

  return img;
}

export function buildSafeAnchorElement(
  rawHref: string,
  title: string | undefined,
  options?: MarkdownRenderOptions
): HTMLAnchorElement | null {
  const safeUrl = sanitizeHref(rawHref);
  if (!safeUrl) {
    if (options?.resolveLinkFile && options?.openFile) {
      const extracted = extractHrefLine(rawHref);
      const resolvedFile = extracted ? options.resolveLinkFile(extracted.pathPart) : null;
      if (resolvedFile && extracted) {
        const link = document.createElement('a');
        link.className = 'md-link';
        link.setAttribute('href', extracted.pathPart);
        if (title) link.setAttribute('title', title);
        link.setAttribute('data-md-file', resolvedFile);
        if (extracted.line != null) link.setAttribute('data-md-line', String(extracted.line));
        link.addEventListener('click', (event) => {
          event.preventDefault();
          options.openFile?.(resolvedFile, extracted.line);
        });
        return link;
      }
    }
    return null;
  }

  const link = document.createElement('a');
  link.className = 'md-link';
  link.setAttribute('href', safeUrl);
  if (title) link.setAttribute('title', title);

  const isExternal = /^https?:/i.test(safeUrl);
  if (isExternal) {
    link.setAttribute('target', '_blank');
    link.setAttribute('rel', 'noopener noreferrer');
    return link;
  }

  if (safeUrl.startsWith('#') || /^(?:mailto|tel):/i.test(safeUrl)) {
    if (!safeUrl.startsWith('#')) link.setAttribute('rel', 'noopener noreferrer');
    return link;
  }

  const extracted = extractHrefLine(safeUrl);
  let resolvedFile: string | null = null;
  if (options?.resolveLinkFile) {
    const primaryHref = extracted && extracted.line != null ? extracted.pathPart : safeUrl;
    resolvedFile = options.resolveLinkFile(primaryHref);
    if (!resolvedFile && primaryHref !== safeUrl) {
      resolvedFile = options.resolveLinkFile(safeUrl);
    }
  }
  if (resolvedFile && options?.openFile) {
    link.setAttribute('data-md-file', resolvedFile);
    if (extracted?.line != null) link.setAttribute('data-md-line', String(extracted.line));
    link.addEventListener('click', (event) => {
      event.preventDefault();
      options.openFile?.(resolvedFile, extracted?.line ?? null);
    });
  } else {
    link.setAttribute('rel', 'noopener noreferrer');
  }
  return link;
}

function stripDangerousTags(text: string): string {
  let out = '';
  let i = 0;
  while (i < text.length) {
    const lt = text.indexOf('<', i);
    if (lt < 0) {
      out += text.slice(i);
      break;
    }
    out += text.slice(i, lt);
    if (text.startsWith('<!--', lt)) {
      const end = text.indexOf('-->', lt + 4);
      i = end >= 0 ? end + 3 : text.length;
      continue;
    }
    const open = parseOpenTagAt(text, lt);
    if (open && DROP_WITH_BODY_TAGS.has(open.tag)) {
      if (open.selfClosing) {
        i = open.endIndex;
      } else {
        const closed = findClosingTag(text, open.endIndex, open.tag);
        i = closed ? closed.closeEnd : text.length;
      }
      continue;
    }
    if (open && DROP_VOID_TAGS.has(open.tag)) {
      i = open.endIndex;
      continue;
    }
    out += '<';
    i = lt + 1;
  }
  return out;
}

/** Find next inline HTML token/comment/dangerous tag from `fromIndex` or null. */
export function findNextInlineHtml(
  text: string,
  fromIndex: number,
  parseInline: InlineParser,
  options?: MarkdownRenderOptions
): { index: number; end: number; node: Node } | null {
  let scan = fromIndex;
  while (scan < text.length) {
    const lt = text.indexOf('<', scan);
    if (lt < 0) return null;

    if (text.startsWith('<!--', lt)) {
      const end = text.indexOf('-->', lt + 4);
      return {
        index: lt,
        end: end >= 0 ? end + 3 : text.length,
        node: document.createTextNode('')
      };
    }

    const closeMatch = text.slice(lt).match(/^<\/([a-zA-Z][a-zA-Z0-9]*)\s*>/);
    if (closeMatch) {
      const tag = closeMatch[1].toLowerCase();
      if (DROP_WITH_BODY_TAGS.has(tag) || DROP_VOID_TAGS.has(tag)) {
        return { index: lt, end: lt + closeMatch[0].length, node: document.createTextNode('') };
      }
      scan = lt + 1;
      continue;
    }

    const open = parseOpenTagAt(text, lt);
    if (!open) {
      scan = lt + 1;
      continue;
    }

    if (DROP_WITH_BODY_TAGS.has(open.tag)) {
      const closed = open.selfClosing ? null : findClosingTag(text, open.endIndex, open.tag);
      return {
        index: lt,
        end: open.selfClosing ? open.endIndex : (closed ? closed.closeEnd : text.length),
        node: document.createTextNode('')
      };
    }

    if (DROP_VOID_TAGS.has(open.tag)) {
      return { index: lt, end: open.endIndex, node: document.createTextNode('') };
    }

    if (open.tag === 'br') {
      return { index: lt, end: open.endIndex, node: document.createElement('br') };
    }

    if (open.tag === 'hr') {
      const hr = document.createElement('hr');
      hr.className = 'md-rule';
      applySafeAlign(hr, open.attrs);
      return { index: lt, end: open.endIndex, node: hr };
    }

    if (open.tag === 'img') {
      const img = buildSafeImageElement(open.attrs.src || '', open.attrs, options, true);
      return {
        index: lt,
        end: open.endIndex,
        node: img ?? document.createTextNode('')
      };
    }

    if (INLINE_PAIRED_TAGS.has(open.tag)) {
      if (open.selfClosing) {
        return { index: lt, end: open.endIndex, node: document.createTextNode('') };
      }
      const closed = findClosingTag(text, open.endIndex, open.tag);
      if (!closed) {
        scan = lt + 1;
        continue;
      }
      const inner = text.slice(open.endIndex, closed.closeStart);
      if (CODE_LITERAL_TAGS.has(open.tag)) {
        const el = document.createElement(open.tag);
        el.className = open.tag === 'kbd' ? 'md-kbd' : 'md-code-inline';
        el.textContent = stripDangerousTags(inner);
        return { index: lt, end: closed.closeEnd, node: el };
      }
      if (open.tag === 'a') {
        const anchor = buildSafeAnchorElement(open.attrs.href || '', open.attrs.title, options);
        if (anchor) {
          anchor.append(parseInline(inner, options));
          return { index: lt, end: closed.closeEnd, node: anchor };
        }
        const fallback = document.createDocumentFragment();
        fallback.append(parseInline(inner, options));
        return { index: lt, end: closed.closeEnd, node: fallback };
      }
      const el = document.createElement(open.tag);
      el.append(parseInline(inner, options));
      return { index: lt, end: closed.closeEnd, node: el };
    }

    scan = lt + 1;
  }
  return null;
}

function findSingleBlockRange(
  lines: string[],
  startLine: number,
  tag: string,
  firstOpenEndCol: number,
  selfClosing: boolean,
  consumeUnclosedToEof = true
): { nextIndex: number; innerText: string; trailing: string } {
  const firstRemainder = lines[startLine].slice(firstOpenEndCol);
  if (selfClosing) {
    return { nextIndex: startLine + 1, innerText: '', trailing: firstRemainder };
  }

  const tagRe = new RegExp(`<(\/?)(${tag})(?=[\\s/>])`, 'gi');
  let depth = 1;

  for (let lineIdx = startLine; lineIdx < lines.length; lineIdx++) {
    const line = lineIdx === startLine ? firstRemainder : lines[lineIdx];
    tagRe.lastIndex = 0;
    let match: RegExpExecArray | null;
    while ((match = tagRe.exec(line)) !== null) {
      const closeGt = findTagClose(line, match.index + match[0].length);
      if (closeGt < 0) break;
      const isClose = match[1] === '/';
      const between = line.slice(match.index + match[0].length, closeGt);
      const innerSelfClosing = !isClose && between.trimEnd().endsWith('/');
      if (isClose) {
        depth -= 1;
        if (depth === 0) {
          const trailing = line.slice(closeGt + 1);
          if (lineIdx === startLine) {
            return {
              nextIndex: startLine + 1,
              innerText: firstRemainder.slice(0, match.index),
              trailing
            };
          }
          const middle = lines.slice(startLine + 1, lineIdx);
          const tail = line.slice(0, match.index);
          const parts = [];
          if (firstRemainder.trim()) parts.push(firstRemainder);
          parts.push(...middle);
          if (tail.trim()) parts.push(tail);
          return {
            nextIndex: lineIdx + 1,
            innerText: parts.join('\n'),
            trailing
          };
        }
      } else if (!innerSelfClosing) {
        depth += 1;
      }
      tagRe.lastIndex = closeGt + 1;
    }
  }

  if (!consumeUnclosedToEof) {
    return {
      nextIndex: startLine + 1,
      innerText: '',
      trailing: ''
    };
  }

  // Unclosed tag at EOF: consume to EOF cleanly so streaming previews never flash raw HTML
  const parts = [];
  if (firstRemainder.trim()) parts.push(firstRemainder);
  parts.push(...lines.slice(startLine + 1));
  return {
    nextIndex: lines.length,
    innerText: parts.join('\n'),
    trailing: ''
  };
}

function normalizeHtmlInlineText(raw: string): string {
  return raw.replace(/\r?\n[ \t]*/g, ' ').replace(/[ \t]{2,}/g, ' ').trim();
}

function buildHtmlTable(
  attrs: Record<string, string>,
  innerRaw: string,
  parseInline: InlineParser,
  options?: MarkdownRenderOptions
): HTMLElement {
  const wrap = document.createElement('div');
  wrap.className = 'md-table-wrap md-html-block';
  applySafeAlign(wrap, attrs);

  const table = document.createElement('table');
  table.className = 'md-table md-html-table';
  const cleaned = stripDangerousTags(innerRaw);

  let defaultTbody: HTMLTableSectionElement | null = null;
  const ensureTbody = () => {
    if (!defaultTbody) {
      defaultTbody = document.createElement('tbody');
      table.append(defaultTbody);
    }
    return defaultTbody;
  };

  const sectionRe = /<(thead|tbody)(?=[\s/>])[^>]*>([\s\S]*?)<\/\1\s*>|<tr(?=[\s/>])[^>]*>([\s\S]*?)<\/tr\s*>/gi;
  let secMatch: RegExpExecArray | null;
  while ((secMatch = sectionRe.exec(cleaned)) !== null) {
    if (secMatch[1]) {
      const secTag = secMatch[1].toLowerCase() as 'thead' | 'tbody';
      const secEl = document.createElement(secTag);
      appendTableRows(secEl, secMatch[2], parseInline, options);
      table.append(secEl);
      if (secTag === 'tbody') defaultTbody = secEl as HTMLTableSectionElement;
    } else if (secMatch[3] !== undefined) {
      appendTableRows(ensureTbody(), `<tr>${secMatch[3]}</tr>`, parseInline, options);
    }
  }

  wrap.append(table);
  return wrap;
}

function appendTableRows(
  section: HTMLElement,
  rawRows: string,
  parseInline: InlineParser,
  options?: MarkdownRenderOptions
) {
  const rowRe = /<tr(?=[\s/>])[^>]*>([\s\S]*?)<\/tr\s*>/gi;
  let rowMatch: RegExpExecArray | null;
  while ((rowMatch = rowRe.exec(rawRows)) !== null) {
    const tr = document.createElement('tr');
    const cellRe = /<(th|td)([\s\S]*?)>([\s\S]*?)<\/\1\s*>/gi;
    let cellMatch: RegExpExecArray | null;
    while ((cellMatch = cellRe.exec(rowMatch[1])) !== null) {
      const cellTag = cellMatch[1].toLowerCase() as 'th' | 'td';
      const cellAttrs = parseHtmlAttributes(cellMatch[2] || '');
      const cellEl = document.createElement(cellTag);
      applySafeAlign(cellEl, cellAttrs);
      cellEl.append(parseInline(normalizeHtmlInlineText(cellMatch[3]), options));
      tr.append(cellEl);
    }
    if (tr.childNodes.length > 0) section.append(tr);
  }
}

function appendContainerChildren(
  parent: HTMLElement,
  rawInner: string,
  baseOffset: number,
  parseBlocks: BlockParser,
  parseInline: InlineParser,
  options?: MarkdownRenderOptions
) {
  const SINGLE_OR_BLOCK_RE = /^<\/?(?:div|details|summary|p|h[1-6]|table|thead|tbody|ul|ol|li|blockquote|hr|br|img|script|style|iframe|svg|object|embed|form|input|noscript|template|meta|link|base|button|select|textarea|!--)(?=[\s/>-]|$)/i;

  const trimmed = rawInner.trim();
  if (!trimmed) return;

  // If rawInner contains sequential top-level HTML tags possibly concatenated on one line
  // (e.g. `<img ...><h1>Pilot</h1><p>...</p>`), split them cleanly while sending Markdown
  // segments between HTML blocks back into parseBlocks.
  let pos = 0;
  let mdBuffer = '';

  const flushMarkdown = () => {
    const chunk = mdBuffer;
    mdBuffer = '';
    if (!chunk.trim()) return;
    const subLines = chunk.replace(/\r\n/g, '\n').split('\n');
    for (const block of parseBlocks(subLines, baseOffset, { ...options, depth: 1 })) {
      parent.append(block.node);
    }
  };

  while (pos < rawInner.length) {
    const rest = rawInner.slice(pos);
    const wsMatch = rest.match(/^[ \t]*(?=<)/);
    const ltOffset = wsMatch ? pos + wsMatch[0].length : -1;

    const atBlockStart =
      pos === 0 ||
      rawInner[pos - 1] === '\n' ||
      rawInner[pos - 1] === '>';

    if (atBlockStart && ltOffset >= 0 && SINGLE_OR_BLOCK_RE.test(rawInner.slice(ltOffset))) {
      // Check HTML comment
      if (rawInner.startsWith('<!--', ltOffset)) {
        flushMarkdown();
        const end = rawInner.indexOf('-->', ltOffset + 4);
        pos = end >= 0 ? end + 3 : rawInner.length;
        continue;
      }

      // Check stray closing tag of stripped tag
      const closeOnly = rawInner.slice(ltOffset).match(/^<\/([a-zA-Z][a-zA-Z0-9]*)\s*>/);
      if (closeOnly) {
        pos = ltOffset + closeOnly[0].length;
        continue;
      }

      const open = parseOpenTagAt(rawInner, ltOffset);
      if (open) {
        flushMarkdown();

        if (DROP_WITH_BODY_TAGS.has(open.tag)) {
          const closed = open.selfClosing ? null : findClosingTag(rawInner, open.endIndex, open.tag);
          pos = open.selfClosing ? open.endIndex : (closed ? closed.closeEnd : rawInner.length);
          continue;
        }
        if (DROP_VOID_TAGS.has(open.tag)) {
          pos = open.endIndex;
          continue;
        }
        if (open.tag === 'hr') {
          const hr = document.createElement('hr');
          hr.className = 'md-rule';
          applySafeAlign(hr, open.attrs);
          parent.append(hr);
          pos = open.endIndex;
          continue;
        }
        if (open.tag === 'br') {
          parent.append(document.createElement('br'));
          pos = open.endIndex;
          continue;
        }
        if (open.tag === 'img') {
          const img = buildSafeImageElement(open.attrs.src || '', open.attrs, options, true);
          if (img) parent.append(img);
          pos = open.endIndex;
          continue;
        }

        const closed = open.selfClosing ? null : findClosingTag(rawInner, open.endIndex, open.tag);
        const childInner = open.selfClosing
          ? ''
          : rawInner.slice(open.endIndex, closed ? closed.closeStart : rawInner.length);
        pos = open.selfClosing ? open.endIndex : (closed ? closed.closeEnd : rawInner.length);

        const el = buildBlockHtmlElement(open.tag, open.attrs, childInner, baseOffset, parseBlocks, parseInline, options);
        if (el) parent.append(el);
        continue;
      }
    }

    // Advance one line into Markdown buffer (or up to next block HTML tag after `>`)
    const nextNl = rawInner.indexOf('\n', pos);
    if (nextNl < 0) {
      mdBuffer += rawInner.slice(pos);
      pos = rawInner.length;
    } else {
      mdBuffer += rawInner.slice(pos, nextNl + 1);
      pos = nextNl + 1;
    }
  }

  flushMarkdown();
}

function buildBlockHtmlElement(
  tag: string,
  attrs: Record<string, string>,
  innerRaw: string,
  baseOffset: number,
  parseBlocks: BlockParser,
  parseInline: InlineParser,
  options?: MarkdownRenderOptions
): Node | null {
  if (DROP_WITH_BODY_TAGS.has(tag) || DROP_VOID_TAGS.has(tag)) return null;

  if (tag === 'table') {
    return buildHtmlTable(attrs, innerRaw, parseInline, options);
  }

  if (tag === 'p' || tag === 'summary' || /^h[1-6]$/.test(tag)) {
    const el = document.createElement(tag);
    if (tag === 'p') el.className = 'md-html-p';
    else if (tag === 'summary') el.className = 'md-html-summary';
    else el.className = 'md-html-heading';
    applySafeAlign(el, attrs);
    const cleanedInline = normalizeHtmlInlineText(innerRaw);
    if (cleanedInline) el.append(parseInline(cleanedInline, options));
    return el;
  }

  if (tag === 'details') {
    const details = document.createElement('details');
    details.className = 'md-html-details';
    if ('open' in attrs) details.setAttribute('open', '');
    appendContainerChildren(details, innerRaw, baseOffset, parseBlocks, parseInline, options);
    return details;
  }

  if (tag === 'ul' || tag === 'ol' || tag === 'li') {
    const listEl = document.createElement(tag);
    listEl.className = tag === 'li' ? 'md-html-li' : 'md-list md-html-list';
    if (tag === 'li') {
      listEl.append(parseInline(normalizeHtmlInlineText(innerRaw), options));
    } else {
      appendContainerChildren(listEl, innerRaw, baseOffset, parseBlocks, parseInline, options);
    }
    return listEl;
  }

  if (tag === 'blockquote') {
    const quote = document.createElement('blockquote');
    quote.className = 'md-quote md-html-block';
    appendContainerChildren(quote, innerRaw, baseOffset, parseBlocks, parseInline, options);
    return quote;
  }

  // `div` or fallback container
  const div = document.createElement('div');
  div.className = 'md-html-block';
  applySafeAlign(div, attrs);
  appendContainerChildren(div, innerRaw, baseOffset, parseBlocks, parseInline, options);
  return div;
}

const HTML_BLOCK_START_TAG_SET = new Set([
  ...Array.from(BLOCK_CONTAINER_TAGS),
  ...Array.from(DROP_WITH_BODY_TAGS),
  ...Array.from(DROP_VOID_TAGS),
  'summary',
  'hr',
  'br',
  'img'
]);

/** True if a line begins with an HTML comment, dangerous tag, or block-level GFM HTML tag. */
export function isHtmlBlockStart(line: string): boolean {
  const trimmed = line.trimStart();
  if (!trimmed.startsWith('<')) return false;
  if (trimmed.startsWith('<!--')) return true;
  const open = parseOpenTagAt(trimmed, 0);
  if (!open) return false;
  if (open.tag === 'img') return !trimmed.slice(open.endIndex).trim();
  if (open.tag === 'hr' || open.tag === 'br') return !trimmed.slice(open.endIndex).trim();
  return HTML_BLOCK_START_TAG_SET.has(open.tag);
}

function combineWithTrailing(
  primary: Node | null,
  trailing: string,
  offset: number,
  parseBlocks: BlockParser,
  options?: MarkdownRenderOptions
): Node {
  const nodes: Node[] = [];
  if (primary && (primary.nodeType !== Node.TEXT_NODE || (primary.nodeValue ?? '').length > 0)) {
    nodes.push(primary);
  }
  if (trailing.trim()) {
    for (const block of parseBlocks([trailing], offset, { ...options, depth: 1 })) {
      const n = block.node;
      if (n.nodeType !== Node.TEXT_NODE || (n.nodeValue ?? '').length > 0) {
        nodes.push(n);
      }
    }
  }
  if (nodes.length === 0) return document.createTextNode('');
  if (nodes.length === 1) return nodes[0];
  const group = document.createElement('div');
  group.className = 'md-html-block';
  for (const n of nodes) group.append(n);
  return group;
}

/**
 * Consume a block-level HTML construct at `lines[start]` if present.
 * Returns `{ nextIndex, node }` or `null` to let regular Markdown parsing proceed.
 */
export function consumeHtmlBlock(
  lines: string[],
  start: number,
  offset: number,
  parseBlocks: BlockParser,
  parseInline: InlineParser,
  options?: MarkdownRenderOptions
): { nextIndex: number; node: Node } | null {
  const line = lines[start];
  const indentMatch = line.match(/^[ \t]*/);
  const ltCol = indentMatch ? indentMatch[0].length : 0;
  if (line[ltCol] !== '<') return null;

  // 1. HTML comment block `<!-- ... -->`
  if (line.startsWith('<!--', ltCol)) {
    for (let i = start; i < lines.length; i++) {
      const from = i === start ? ltCol + 4 : 0;
      const closeAt = lines[i].indexOf('-->', from);
      if (closeAt >= 0) {
        const trailing = lines[i].slice(closeAt + 3);
        return {
          nextIndex: i + 1,
          node: combineWithTrailing(null, trailing, offset + i, parseBlocks, options)
        };
      }
    }
    return { nextIndex: lines.length, node: document.createTextNode('') };
  }

  const open = parseOpenTagAt(line, ltCol);
  if (!open) return null;

  // 2. Dangerous active / embedded tags: discard completely with balanced body (or single line if unclosed)
  if (DROP_WITH_BODY_TAGS.has(open.tag)) {
    const range = findSingleBlockRange(lines, start, open.tag, open.endIndex, open.selfClosing, false);
    return {
      nextIndex: range.nextIndex,
      node: combineWithTrailing(null, range.trailing, offset + range.nextIndex - 1, parseBlocks, options)
    };
  }

  if (DROP_VOID_TAGS.has(open.tag)) {
    return {
      nextIndex: start + 1,
      node: combineWithTrailing(null, line.slice(open.endIndex), offset + start, parseBlocks, options)
    };
  }

  // 3. Single-line void block elements (`<hr>`, `<br>`, standalone `<img ... />`)
  const remainder = line.slice(open.endIndex).trim();
  if (open.tag === 'hr' && !remainder) {
    const hr = document.createElement('hr');
    hr.className = 'md-rule';
    applySafeAlign(hr, open.attrs);
    return { nextIndex: start + 1, node: hr };
  }

  if (open.tag === 'br' && !remainder) {
    return { nextIndex: start + 1, node: document.createElement('br') };
  }

  if (open.tag === 'img' && !remainder) {
    const img = buildSafeImageElement(open.attrs.src || '', open.attrs, options, true);
    if (!img) return { nextIndex: start + 1, node: document.createTextNode('') };
    const p = document.createElement('p');
    p.className = 'md-html-p';
    p.append(img);
    return { nextIndex: start + 1, node: p };
  }

  // 4. Standalone `<a ...><img .../></a>` on its own line is better parsed as Markdown inline paragraph
  if (!BLOCK_CONTAINER_TAGS.has(open.tag) && open.tag !== 'summary') {
    return null;
  }

  // 5. Block HTML container (`div`, `details`, `p`, `h1..h6`, `table`, `ul`, `ol`, `blockquote`, `summary`)
  const range = findSingleBlockRange(lines, start, open.tag, open.endIndex, open.selfClosing);
  const built = buildBlockHtmlElement(
    open.tag,
    open.attrs,
    range.innerText,
    offset + start,
    parseBlocks,
    parseInline,
    options
  );
  return {
    nextIndex: range.nextIndex,
    node: combineWithTrailing(built, range.trailing, offset + range.nextIndex - 1, parseBlocks, options)
  };
}
