import { parseXml, type XmlNode } from './ooxml-xml.js';

const SVG_ALLOWED_TAGS = new Set([
  'svg', 'g', 'path', 'rect', 'circle', 'ellipse', 'line', 'polyline', 'polygon',
  'text', 'tspan', 'defs', 'lineargradient', 'radialgradient', 'stop', 'clippath',
  'mask', 'title', 'desc',
]);

const SVG_ALLOWED_ATTRS = new Set([
  'xmlns', 'viewbox', 'width', 'height', 'x', 'y', 'x1', 'y1', 'x2', 'y2', 'cx', 'cy',
  'r', 'rx', 'ry', 'd', 'points', 'fill', 'fill-opacity', 'fill-rule', 'stroke',
  'stroke-width', 'stroke-linecap', 'stroke-linejoin', 'stroke-dasharray', 'stroke-opacity',
  'opacity', 'transform', 'offset', 'stop-color', 'stop-opacity', 'id', 'font-size',
  'font-weight', 'font-family', 'text-anchor', 'preserveaspectratio', 'gradientunits',
  'gradienttransform', 'clip-rule', 'clip-path',
]);

const SAFE_RASTER_DATA_URL = /^data:image\/(?:png|jpeg|jpg|gif|webp|bmp);base64,[a-zA-Z0-9+/=\s]+$/i;
const SVG_BASE64_DATA_URL = /^data:image\/svg\+xml;base64,([a-zA-Z0-9+/=\s]+)$/i;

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

function isSafeSvgAttrValue(value: string): boolean {
  const compact = value.replace(/[\u0000-\u0020]+/g, '').toLowerCase();
  if (/(?:javascript|vbscript|data):|expression\s*\(|behavior\s*:|-moz-binding/.test(compact)) {
    return false;
  }
  const urlMatches = value.match(/url\s*\(([^)]*)\)/gi);
  if (urlMatches) {
    for (const token of urlMatches) {
      const inner = token.replace(/^url\s*\(/i, '').replace(/\)$/, '').trim().replace(/^['"]|['"]$/g, '');
      if (!/^#[a-zA-Z_][\w-]*$/.test(inner)) return false;
    }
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

function serializeSanitizedSvgNode(node: XmlNode): string {
  const tagLower = node.local.toLowerCase();
  if (!SVG_ALLOWED_TAGS.has(tagLower)) return '';

  const tagName = SVG_CANONICAL_TAGS[tagLower] ?? tagLower;

  const attrsOut: string[] = [];
  const seen = new Set<string>();
  for (const [rawKey, rawVal] of Object.entries(node.attrs)) {
    if (rawKey.includes(':') && rawKey !== 'xmlns') continue;
    const keyLower = rawKey.toLowerCase();
    if (seen.has(keyLower) || !SVG_ALLOWED_ATTRS.has(keyLower)) continue;
    if (!isSafeSvgAttrValue(rawVal)) continue;
    seen.add(keyLower);
    const outKey = SVG_CANONICAL_ATTRS[keyLower] ?? keyLower;
    attrsOut.push(`${outKey}="${escapeXmlAttr(rawVal)}"`);
  }
  if (tagName === 'svg' && !seen.has('xmlns')) {
    attrsOut.unshift('xmlns="http://www.w3.org/2000/svg"');
  }

  const childXml = node.children.map(serializeSanitizedSvgNode).join('');
  const textXml = tagName === 'text' || tagName === 'tspan' || tagName === 'title' || tagName === 'desc'
    ? escapeXmlText(node.text)
    : '';
  const attrPart = attrsOut.length > 0 ? ` ${attrsOut.join(' ')}` : '';
  if (!childXml && !textXml) return `<${tagName}${attrPart}/>`;
  return `<${tagName}${attrPart}>${textXml}${childXml}</${tagName}>`;
}

/**
 * 基于 XML 解析 + 严格标签/属性白名单重建内嵌 SVG：
 * 彻底阻断 script/foreignObject/style/animate/set/use/image/feImage/实体编码绕过与外部 URL。
 */
export function sanitizeEmbeddedSvg(rawSvg: string): string {
  let root: XmlNode | null = null;
  try {
    root = parseXml(rawSvg);
  } catch {
    return '';
  }
  if (!root || root.local.toLowerCase() !== 'svg') return '';
  return serializeSanitizedSvgNode(root);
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
  if (SAFE_RASTER_DATA_URL.test(trimmed)) return trimmed;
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
      return `url("${inner}")`;
    }
    return 'none';
  });
}

function isSafeCssDecl(prop: string, value: string): boolean {
  const p = prop.trim().toLowerCase();
  const vCompact = value.replace(/[\u0000-\u0020]+/g, '').toLowerCase();
  if (!p || !/^(?:--(?:docx|pilot-docx)-[a-z0-9-]+|-?[a-z][a-z0-9-]*)$/.test(p)) return false;
  if (p === 'behavior' || p === '-moz-binding') return false;
  if (/(?:image-set|-webkit-image-set|cross-fade|src|expression)\s*\(|(?:javascript|vbscript):|https?:\/\/|@import/i.test(vCompact)) {
    return false;
  }
  if (p !== 'content' && /[\\{}]/.test(value)) return false;
  if (p === 'position' && (vCompact === 'fixed' || vCompact === 'sticky')) return false;
  return true;
}

/** 清洗内联 style 属性声明，拦截外部 url(...)、expression() 与 position:fixed 遮罩劫持。 */
export function sanitizeInlineCssDeclarations(rawStyle: string): string {
  const cleaned = rawStyle.replace(/\/\*[\s\S]*?\*\//g, '');
  const parts: string[] = [];
  for (const decl of cleaned.split(';')) {
    const colon = decl.indexOf(':');
    if (colon <= 0) continue;
    const prop = decl.slice(0, colon).trim();
    const val = sanitizeCssUrlValue(decl.slice(colon + 1).trim());
    if (!val || !isSafeCssDecl(prop, val)) continue;
    parts.push(`${prop}: ${val}`);
  }
  return parts.join('; ');
}

function scopeSelectorList(rawSelector: string, scopePrefix: string): string {
  const scoped: string[] = [];
  for (const part of rawSelector.split(',')) {
    const sel = part.trim();
    if (!sel || sel.startsWith('@')) continue;
    if (sel === 'html' || sel === 'body' || sel === ':root') {
      scoped.push(`${scopePrefix} .pilot-docx`);
    } else if (sel === scopePrefix || sel.startsWith(`${scopePrefix} `) || sel.startsWith(`${scopePrefix}>`)) {
      scoped.push(sel);
    } else {
      scoped.push(`${scopePrefix} ${sel}`);
    }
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
 * - 阻断外部 url(...)、expression()、position:fixed；
 * - 将所有选择器强制限定在 {@code scopePrefix} 内部，彻底杜绝样式逃逸到 Pilot 宿主界面。
 */
export function sanitizeDocxCssText(rawCss: string, scopePrefix = '.office-docx-mount'): string {
  const noComments = rawCss.replace(/\/\*[\s\S]*?\*\//g, '');
  const out: string[] = [];
  let pos = 0;

  while (pos < noComments.length) {
    while (pos < noComments.length && /\s/.test(noComments[pos])) pos += 1;
    if (pos >= noComments.length) break;

    const nextBrace = noComments.indexOf('{', pos);
    const nextSemi = noComments.indexOf(';', pos);

    if (noComments[pos] === '@') {
      if (nextSemi >= 0 && (nextBrace < 0 || nextSemi < nextBrace)) {
        // 丢弃 @import / @charset / @namespace 等分号结尾规则
        pos = nextSemi + 1;
        continue;
      }
      if (nextBrace < 0) break;
      const closeIdx = findMatchingBrace(noComments, nextBrace);
      if (closeIdx < 0) break;
      const header = noComments.slice(pos, nextBrace).trim();
      const body = noComments.slice(nextBrace + 1, closeIdx);
      pos = closeIdx + 1;
      const lowerHeader = header.toLowerCase();
      if (lowerHeader.startsWith('@media') || lowerHeader.startsWith('@supports')) {
        const inner = sanitizeDocxCssText(body, scopePrefix);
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
