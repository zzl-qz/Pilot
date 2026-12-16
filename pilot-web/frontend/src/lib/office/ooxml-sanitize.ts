import { decodeXmlEntities, parseXml, type XmlNode } from './ooxml-xml.js';

const SVG_ALLOWED_TAGS = new Set([
  'svg', 'g', 'path', 'rect', 'circle', 'ellipse', 'line', 'polyline', 'polygon',
  'text', 'tspan', 'defs', 'lineargradient', 'radialgradient', 'stop', 'clippath',
  'mask', 'title', 'desc',
]);

const SVG_ALLOWED_ATTRS = new Set([
  'viewbox', 'width', 'height', 'x', 'y', 'x1', 'y1', 'x2', 'y2', 'cx', 'cy',
  'r', 'rx', 'ry', 'd', 'points', 'fill', 'fill-opacity', 'fill-rule', 'stroke',
  'stroke-width', 'stroke-linecap', 'stroke-linejoin', 'stroke-dasharray', 'stroke-opacity',
  'opacity', 'transform', 'offset', 'stop-color', 'stop-opacity', 'id', 'font-size',
  'font-weight', 'font-family', 'text-anchor', 'preserveaspectratio', 'gradientunits',
  'gradienttransform', 'clip-rule', 'clip-path',
]);

const UNSAFE_HTML_ATTRS = new Set([
  'srcset', 'srcdoc', 'formaction', 'action', 'poster', 'background', 'ping',
  'dynsrc', 'lowsrc', 'codebase', 'data', 'cite', 'longdesc', 'profile',
  'usemap', 'is', 'autofocus', 'contenteditable',
]);

const SAFE_RASTER_DATA_URL = /^data:image\/(?:png|jpeg|jpg|gif|webp|bmp);base64,[a-zA-Z0-9+/=\s]+$/i;
const SVG_BASE64_DATA_URL = /^data:image\/svg\+xml(?:;charset=utf-8)?;base64,([a-zA-Z0-9+/=\s]+)$/i;
const MAX_CSS_NESTING_DEPTH = 8;

function escapeXmlAttr(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

function escapeXmlText(value: string): string {
  return value.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

function stripAsciiControls(value: string): string {
  let out = '';
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code >= 0x20 && code !== 0x7f) out += value[i];
  }
  return out;
}

export function isUnsafeHtmlAttrName(rawName: string): boolean {
  const lower = rawName.trim().toLowerCase();
  if (!lower) return true;
  if (lower.startsWith('on')) return true;
  if (lower === 'xmlns' || lower.startsWith('xmlns:')) return true;
  if (UNSAFE_HTML_ATTRS.has(lower)) return true;
  const colon = lower.indexOf(':');
  if (colon >= 0) {
    const local = lower.slice(colon + 1);
    if (local.startsWith('on') || UNSAFE_HTML_ATTRS.has(local)) return true;
  }
  return false;
}

/**
 * 校验并净化超链接地址：
 * - 先解码 XML 实体并剔除 ASCII 控制字符，彻底阻断 `&#x6a;avascript:`、`java\tscript:`、`data:`、`vbscript:`、`file:` 绕过；
 * - 放行文档内 `#bookmark` 与不含嵌入凭据的 `http:`/`https:`/`mailto:`。
 */
export function sanitizeHyperlinkHref(rawHref: string): { safeHref: string; external: boolean } | null {
  const decoded = decodeXmlEntities(rawHref);
  const cleaned = stripAsciiControls(decoded).trim();
  if (!cleaned) return null;
  if (cleaned.startsWith('#')) {
    if (/[<>"']/.test(cleaned)) return null;
    return { safeHref: cleaned, external: false };
  }
  if (/^mailto:/i.test(cleaned)) {
    if (/[\s<>"']/.test(cleaned)) return null;
    return { safeHref: cleaned, external: true };
  }
  try {
    const url = new URL(cleaned);
    if ((url.protocol === 'http:' || url.protocol === 'https:') && !url.username && !url.password) {
      return { safeHref: url.href, external: true };
    }
  } catch {
    return null;
  }
  return null;
}

export function isSafeSvgAttrValue(value: string): boolean {
  if (value.includes('\\')) return false;
  const compact = value.replace(/[\u0000-\u0020]+/g, '').toLowerCase();
  if (/(?:javascript|vbscript|data):|https?:|\/\/|expression\s*\(|behavior\s*:|-moz-binding/.test(compact)) {
    return false;
  }
  if (/url\s*\(/i.test(value)) {
    const stripped = value.replace(/url\s*\(([^)]*)\)/gi, (_full, innerRaw: string) => {
      const inner = innerRaw.trim().replace(/^['"]|['"]$/g, '');
      return /^#[a-zA-Z_][\w-]*$/.test(inner) ? 'OK' : 'UNSAFE_URL';
    });
    if (stripped.includes('UNSAFE_URL') || /url\s*\(/i.test(stripped)) return false;
  }
  return true;
}

const SVG_CANONICAL_TAGS: Record<string, string> = {
  lineargradient: 'linearGradient',
  radialgradient: 'radialGradient',
  clippath: 'clipPath',
};

const SVG_CANONICAL_ATTRS: Record<string, string> = {
  viewbox: 'viewBox',
  preserveaspectratio: 'preserveAspectRatio',
  gradientunits: 'gradientUnits',
  gradienttransform: 'gradientTransform',
};

function serializeSanitizedSvgNode(node: XmlNode, isRoot: boolean): string {
  const tagLower = node.local.toLowerCase();
  if (!SVG_ALLOWED_TAGS.has(tagLower)) return '';

  const tagName = SVG_CANONICAL_TAGS[tagLower] ?? tagLower;

  const attrsOut: string[] = [];
  const seen = new Set<string>();
  for (const [rawKey, rawVal] of Object.entries(node.attrs)) {
    // 阻断任何命名空间前缀属性（如 xlink:href / xml:base）及任意自定义 xmlns 命名空间切换
    if (rawKey.includes(':') || rawKey.toLowerCase() === 'xmlns') continue;
    const keyLower = rawKey.toLowerCase();
    if (seen.has(keyLower) || !SVG_ALLOWED_ATTRS.has(keyLower)) continue;
    if (!isSafeSvgAttrValue(rawVal)) continue;
    seen.add(keyLower);
    const outKey = SVG_CANONICAL_ATTRS[keyLower] ?? keyLower;
    attrsOut.push(`${outKey}="${escapeXmlAttr(rawVal)}"`);
  }
  if (isRoot && tagName === 'svg') {
    attrsOut.unshift('xmlns="http://www.w3.org/2000/svg"');
  }

  const childXml = node.children.map((childNode) => serializeSanitizedSvgNode(childNode, false)).join('');
  const textXml = tagName === 'text' || tagName === 'tspan' || tagName === 'title' || tagName === 'desc'
    ? escapeXmlText(node.text)
    : '';
  const attrPart = attrsOut.length > 0 ? ` ${attrsOut.join(' ')}` : '';
  if (!childXml && !textXml) return `<${tagName}${attrPart}/>`;
  return `<${tagName}${attrPart}>${textXml}${childXml}</${tagName}>`;
}

/**
 * 基于 XML 解析 + 严格标签/属性白名单重建内嵌 SVG：
 * 彻底阻断 script/foreignObject/style/animate/set/use/image/feImage/实体编码/命名空间切换与外部 URL。
 */
export function sanitizeEmbeddedSvg(rawSvg: string): string {
  let root: XmlNode | null = null;
  try {
    root = parseXml(rawSvg);
  } catch {
    return '';
  }
  if (!root || root.local.toLowerCase() !== 'svg') return '';
  return serializeSanitizedSvgNode(root, true);
}

function decodeBase64Utf8(b64: string): string {
  const clean = b64.replace(/\s+/g, '');
  if (typeof Buffer !== 'undefined') {
    return Buffer.from(clean, 'base64').toString('utf8');
  }
  const binary = atob(clean);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return new TextDecoder('utf-8').decode(bytes);
}

function encodeUtf8Base64(text: string): string {
  if (typeof Buffer !== 'undefined') {
    return Buffer.from(text, 'utf8').toString('base64');
  }
  const bytes = new TextEncoder().encode(text);
  let binary = '';
  for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
  return btoa(binary);
}

/** 校验并净化图片 data URL（放行安全光栅图，对内嵌 SVG 做白名单重建，拒绝外链与脚本协议）。 */
export function sanitizeDataUrlImage(rawSrc: string): string | null {
  const trimmed = rawSrc.trim();
  if (SAFE_RASTER_DATA_URL.test(trimmed)) return trimmed.replace(/\s+/g, '');
  const svgMatch = SVG_BASE64_DATA_URL.exec(trimmed);
  if (svgMatch) {
    try {
      const cleanSvg = sanitizeEmbeddedSvg(decodeBase64Utf8(svgMatch[1]));
      if (!cleanSvg) return null;
      return `data:image/svg+xml;base64,${encodeUtf8Base64(cleanSvg)}`;
    } catch {
      return null;
    }
  }
  return null;
}

function sanitizeCssUrlValue(rawValue: string): string {
  return rawValue.replace(/url\s*\(([^)]*)\)/gi, (_full, innerRaw: string) => {
    const inner = innerRaw.trim().replace(/^['"]|['"]$/g, '');
    if (SAFE_RASTER_DATA_URL.test(inner)) {
      return `url("${inner.replace(/\s+/g, '')}")`;
    }
    return 'none';
  });
}

function hasBalancedQuotes(value: string): boolean {
  let quote = '';
  for (let i = 0; i < value.length; i++) {
    const ch = value[i];
    if (quote) {
      if (ch === '\\') { i += 1; continue; }
      if (ch === quote) quote = '';
    } else if (ch === '"' || ch === "'") {
      quote = ch;
    }
  }
  return quote === '';
}

function splitCssDeclarations(raw: string): string[] {
  const out: string[] = [];
  let start = 0;
  let quote = '';
  let parenDepth = 0;
  for (let i = 0; i < raw.length; i++) {
    const ch = raw[i];
    if (quote) {
      if (ch === '\\') { i += 1; continue; }
      if (ch === quote) quote = '';
      continue;
    }
    if (ch === '"' || ch === "'") quote = ch;
    else if (ch === '(') parenDepth += 1;
    else if (ch === ')' && parenDepth > 0) parenDepth -= 1;
    else if (ch === ';' && parenDepth === 0) {
      out.push(raw.slice(start, i));
      start = i + 1;
    }
  }
  if (start < raw.length) out.push(raw.slice(start));
  return out;
}

function isSafeCssDecl(prop: string, value: string): boolean {
  const p = prop.trim().toLowerCase();
  const vCompact = value.replace(/[\u0000-\u0020]+/g, '').toLowerCase();
  if (!p || !/^(?:--(?:docx|pilot-docx)-[a-z0-9-]+|-?[a-z][a-z0-9-]*)$/.test(p)) return false;
  if (p === 'behavior' || p === '-moz-binding') return false;
  if (!hasBalancedQuotes(value) || /[<>]/.test(value)) return false;
  if (
    /(?:image|image-set|-webkit-image-set|cross-fade|element|paint|src|expression)\s*\(|(?:javascript|vbscript):|https?:\/\/|@import/i.test(
      vCompact,
    )
  ) {
    return false;
  }
  // 拦截未经 url() 包裹或协议相对外链，以及未闭合 url(
  const withoutSafeDataUrl = value.replace(/url\("data:image\/(?:png|jpeg|jpg|gif|webp|bmp);base64,[a-zA-Z0-9+/=]+"?\)/gi, '');
  if (/url\s*\(/i.test(withoutSafeDataUrl) || /\/\//.test(withoutSafeDataUrl)) return false;
  if (p === 'content') {
    if (/[{}]/.test(value)) return false;
  } else if (/[\\{}]/.test(value)) {
    return false;
  }
  if (p === 'position' && (vCompact === 'fixed' || vCompact === 'sticky')) return false;
  return true;
}

/** 清洗内联 style 属性声明，拦截外部 url(...)、expression()、!important 与 position:fixed 遮罩劫持。 */
export function sanitizeInlineCssDeclarations(rawStyle: string): string {
  const cleaned = rawStyle.replace(/\/\*[\s\S]*?\*\//g, '');
  const parts: string[] = [];
  for (const decl of splitCssDeclarations(cleaned)) {
    const colon = decl.indexOf(':');
    if (colon <= 0) continue;
    const prop = decl.slice(0, colon).trim();
    const rawVal = decl
      .slice(colon + 1)
      .replace(/!\s*important\b/gi, '')
      .trim();
    const val = sanitizeCssUrlValue(rawVal);
    if (!val || !isSafeCssDecl(prop, val)) continue;
    parts.push(`${prop}: ${val}`);
  }
  return parts.join('; ');
}

function isSafeAtRuleHeader(header: string): boolean {
  const lower = header.toLowerCase();
  if (!lower.startsWith('@media') && !lower.startsWith('@supports')) return false;
  const rest = lower.slice(lower.startsWith('@media') ? 6 : 9);
  if (/[;@<>\\{}]/.test(rest)) return false;
  if (/url\s*\(|https?:|\/\/|expression\s*\(|javascript:|import/i.test(rest)) return false;
  return true;
}

function scopeSelectorList(rawSelector: string, scopePrefix: string): string {
  const scoped: string[] = [];
  for (const part of rawSelector.split(',')) {
    const sel = part.trim();
    if (!sel || sel.startsWith('@') || /[;\\<@{}]/.test(sel)) continue;
    if (sel === 'html' || sel === 'body' || sel === ':root') {
      scoped.push(`${scopePrefix} .pilot-docx`);
      continue;
    }
    if (sel === scopePrefix) {
      scoped.push(sel);
      continue;
    }
    if (sel.startsWith(scopePrefix)) {
      const rest = sel.slice(scopePrefix.length);
      // 严禁 `.office-docx-mount ~ *` 或 `.office-docx-mount + div` 通过兄弟选择器逃逸作用域
      if (/^(?:\s|>)/.test(rest) && !/^\s*[+~]/.test(rest)) {
        scoped.push(sel);
        continue;
      }
    }
    scoped.push(`${scopePrefix} ${sel}`);
  }
  return scoped.join(', ');
}

function findMatchingBrace(css: string, openIdx: number): number {
  let depth = 0;
  let quote = '';
  for (let i = openIdx; i < css.length; i++) {
    const ch = css[i];
    if (quote) {
      if (ch === '\\') { i += 1; continue; }
      if (ch === quote) quote = '';
      continue;
    }
    if (ch === '"' || ch === "'") quote = ch;
    else if (ch === '{') depth += 1;
    else if (ch === '}') {
      depth -= 1;
      if (depth === 0) return i;
    }
  }
  return -1;
}

/**
 * 净化并强制作用域隔离 docx-preview 产出的 CSS：
 * - 移除注释、@import/@charset/@namespace/@font-face；
 * - 阻断外部 url(...)、expression()、!important、position:fixed 与兄弟选择器作用域逃逸；
 * - 将所有选择器强制限定在 {@code scopePrefix} 内部，彻底杜绝样式逃逸到 Pilot 宿主界面。
 */
export function sanitizeDocxCssText(rawCss: string, scopePrefix = '.office-docx-mount', depth = 0): string {
  if (depth > MAX_CSS_NESTING_DEPTH) return '';
  const noComments = rawCss.replace(/\/\*[\s\S]*?\*\//g, '').replace(/<!--|-->/g, '');
  const out: string[] = [];
  let pos = 0;

  while (pos < noComments.length) {
    while (pos < noComments.length && /\s/.test(noComments[pos])) pos += 1;
    if (pos >= noComments.length) break;

    const nextBrace = noComments.indexOf('{', pos);
    const nextSemi = noComments.indexOf(';', pos);

    if (noComments[pos] === '@') {
      if (nextSemi >= 0 && (nextBrace < 0 || nextSemi < nextBrace)) {
        pos = nextSemi + 1;
        continue;
      }
      if (nextBrace < 0) break;
      const closeIdx = findMatchingBrace(noComments, nextBrace);
      if (closeIdx < 0) break;
      const header = noComments.slice(pos, nextBrace).trim();
      const body = noComments.slice(nextBrace + 1, closeIdx);
      pos = closeIdx + 1;
      if (isSafeAtRuleHeader(header)) {
        const inner = sanitizeDocxCssText(body, scopePrefix, depth + 1);
        if (inner) out.push(`${header} { ${inner} }`);
      }
      continue;
    }

    if (nextBrace < 0) break;
    const closeIdx = findMatchingBrace(noComments, nextBrace);
    if (closeIdx < 0) break;
    const selectorRaw = noComments.slice(pos, nextBrace).trim();
    const declRaw = noComments.slice(nextBrace + 1, closeIdx);
    pos = closeIdx + 1;

    const scopedSel = scopeSelectorList(selectorRaw, scopePrefix);
    const safeDecls = sanitizeInlineCssDeclarations(declRaw);
    if (scopedSel && safeDecls) {
      out.push(`${scopedSel} { ${safeDecls} }`);
    }
  }

  return out.join('\n');
}
