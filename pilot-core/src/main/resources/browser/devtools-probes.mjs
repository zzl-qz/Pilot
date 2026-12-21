// 已遵守 Clean Code 规范版本：v1.0
// 只读前端 DevTools 探针：单条网络请求脱敏详情（头+正文截断）与只读元素几何/计算样式提取。
import { sanitizeDiagnosticText, sanitizeDiagnosticUrl } from './browser-policy.mjs';

export const DEFAULT_NETWORK_DETAIL_BODY_CHARS = 1500;
export const MAX_NETWORK_DETAIL_BODY_CHARS = 2000;
export const MAX_NETWORK_DETAIL_TOTAL_CHARS = 4000;
const MAX_DETAIL_HEADERS = 24;
const MAX_HEADER_VALUE_CHARS = 256;

const SENSITIVE_HEADER_RE = new RegExp(
  '(?:cookie|authorization|token|secret|password|passwd|api[_-]?key|credential|session|auth|signature|private[_-]?key)',
  'i'
);
const URL_HEADER_NAMES = new Set(['location', 'referer', 'referrer', 'origin']);
const PRIORITY_HEADERS = [
  'content-type', 'accept', 'cache-control', 'content-length', 'location', 'origin', 'referer',
  'x-request-id', 'x-trace-id', 'x-correlation-id', 'etag', 'vary', 'access-control-allow-origin',
  'authorization', 'cookie', 'set-cookie'
];

function clipText(text, maxChars, suffix = '…（已截断）') {
  const normalized = String(text ?? '');
  if (normalized.length <= maxChars) return { text: normalized, truncated: false };
  const keepLength = Math.max(0, maxChars - suffix.length);
  return { text: normalized.slice(0, keepLength) + suffix, truncated: true };
}

function compareHeaderPriority([leftName], [rightName]) {
  const leftRank = PRIORITY_HEADERS.indexOf(leftName);
  const rightRank = PRIORITY_HEADERS.indexOf(rightName);
  if (leftRank >= 0 && rightRank >= 0) return leftRank - rightRank;
  if (leftRank >= 0) return -1;
  if (rightRank >= 0) return 1;
  return leftName.localeCompare(rightName);
}

function sanitizeHeaderValue(name, rawValue) {
  if (SENSITIVE_HEADER_RE.test(name)) return '[已遮挡]';
  const cleaned = URL_HEADER_NAMES.has(name) ? sanitizeDiagnosticUrl(rawValue) : sanitizeDiagnosticText(rawValue);
  return clipText(cleaned, MAX_HEADER_VALUE_CHARS, '…').text;
}

/**
 * 强制脱敏敏感请求/响应头（Cookie/Authorization/Token/Secret 绝不泄露原文），并裁剪头数量与单值长度。
 *
 * @example
 * sanitizeNetworkHeaders({ Cookie: 'sid=1', Accept: 'application/json' });
 * // => { accept: 'application/json', cookie: '[已遮挡]' }
 */
export function sanitizeNetworkHeaders(rawHeaders, maxHeaders = MAX_DETAIL_HEADERS) {
  if (!rawHeaders || typeof rawHeaders !== 'object') return {};
  const entries = Object.entries(rawHeaders)
    .filter(([key]) => typeof key === 'string' && key.trim().length > 0)
    .map(([key, value]) => [key.trim().toLowerCase(), value == null ? '' : String(value)])
    .sort(compareHeaderPriority)
    .slice(0, maxHeaders);
  const sanitized = {};
  for (const [name, rawValue] of entries) {
    sanitized[name] = sanitizeHeaderValue(name, rawValue);
  }
  return sanitized;
}

function buildDetailObject(entry, bodyLimit) {
  const rawBody = sanitizeDiagnosticText(entry?.responseBody || entry?.bodyPreview || '');
  const clippedBody = clipText(rawBody, bodyLimit, '…（正文已截断）');
  return {
    requestId: String(entry?.id || ''),
    method: String(entry?.method || ''),
    url: sanitizeDiagnosticUrl(entry?.url || ''),
    resourceType: String(entry?.type || ''),
    status: entry?.status ?? null,
    failure: entry?.failure ? sanitizeDiagnosticText(entry.failure) : null,
    durationMs: entry?.durationMs ?? null,
    contentType: sanitizeDiagnosticText(entry?.contentType || ''),
    requestHeaders: sanitizeNetworkHeaders(entry?.requestHeaders),
    responseHeaders: sanitizeNetworkHeaders(entry?.responseHeaders),
    responseBody: clippedBody.text,
    bodyTruncated: clippedBody.truncated || Boolean(entry?.bodyTruncated),
    outputTruncated: false
  };
}

function enforceTotalLimit(detail, entry, serialized, totalLimit) {
  detail.outputTruncated = true;
  if (detail.responseBody.length > 0) {
    const budget = Math.max(0, detail.responseBody.length - (serialized.length - totalLimit) - 48);
    detail.responseBody = clipText(detail.responseBody, budget, '…（已截断）').text;
    detail.bodyTruncated = true;
  }
  let output = sanitizeDiagnosticText(JSON.stringify(detail, null, 2));
  if (output.length > totalLimit) {
    detail.requestHeaders = sanitizeNetworkHeaders(entry?.requestHeaders, 8);
    detail.responseHeaders = sanitizeNetworkHeaders(entry?.responseHeaders, 8);
    detail.responseBody = clipText(detail.responseBody, Math.min(detail.responseBody.length, 200), '…（已截断）').text;
    output = sanitizeDiagnosticText(JSON.stringify(detail, null, 2));
  }
  return output.length > totalLimit ? clipText(output, totalLimit, '…（输出已截断）').text : output;
}

/**
 * 将单条网络请求格式化为有界、全脱敏的结构化详情文本，严格遵守单次输出字符上限。
 *
 * @example
 * formatNetworkDetail({ id: 'req-1', method: 'GET', url: 'http://127.0.0.1/api', status: 200 });
 * // => { text: '...', detail: { requestId: 'req-1', ... } }
 */
export function formatNetworkDetail(entry, {
  maxBodyChars = DEFAULT_NETWORK_DETAIL_BODY_CHARS,
  maxTotalChars = MAX_NETWORK_DETAIL_TOTAL_CHARS
} = {}) {
  const defaultBody = DEFAULT_NETWORK_DETAIL_BODY_CHARS;
  const bodyLimit = Math.max(100, Math.min(MAX_NETWORK_DETAIL_BODY_CHARS, Number(maxBodyChars) || defaultBody));
  const totalLimit = Math.max(400, Math.min(MAX_NETWORK_DETAIL_TOTAL_CHARS, Number(maxTotalChars) || 4000));
  const detail = buildDetailObject(entry, bodyLimit);
  const serialized = sanitizeDiagnosticText(JSON.stringify(detail, null, 2));
  if (serialized.length <= totalLimit) {
    return { text: serialized, detail };
  }
  return { text: enforceTotalLimit(detail, entry, serialized, totalLimit), detail };
}

/**
 * 纯只读元素几何与计算样式探针函数（在页面上下文中对已定位元素执行，绝不接受用户脚本字符串）。
 *
 * @example
 * const metrics = INSPECT_ELEMENT_FN(document.querySelector('button'));
 * // => { tag: 'button', ref: 'e1', x: 0, y: 0, width: 80, height: 32, visible: true, ... }
 */
export function INSPECT_ELEMENT_FN(element) {
  const rect = element.getBoundingClientRect(), style = getComputedStyle(element);
  const round = (value) => (Number.isFinite(value) ? Math.round(value * 100) / 100 : 0);
  const read = (camel, css) => String(style?.getPropertyValue?.(css) || style?.[camel] || '');
  const width = round(rect.width), height = round(rect.height);
  const display = read('display', 'display'), visibility = read('visibility', 'visibility');
  const opacity = Number.parseFloat(read('opacity', 'opacity') || '1');
  const visible = width > 0 && height > 0 && display !== 'none'
    && visibility !== 'hidden' && visibility !== 'collapse' && !(Number.isFinite(opacity) && opacity <= 0);
  const overflowX = read('overflowX', 'overflow-x'), overflowY = read('overflowY', 'overflow-y');
  const overflow = read('overflow', 'overflow') || (overflowX === overflowY ? overflowX : `${overflowX} ${overflowY}`);
  const tag = element.tagName ? String(element.tagName).toLowerCase() : '';
  const ref = typeof element.getAttribute === 'function' ? String(element.getAttribute('data-pilot-ref') || '') : '';
  return {
    tag, ref, x: round(rect.x), y: round(rect.y), width, height, visible, display, overflow: overflow.trim(),
    position: read('position', 'position'), color: read('color', 'color'), fontSize: read('fontSize', 'font-size'),
    backgroundColor: read('backgroundColor', 'background-color'), zIndex: read('zIndex', 'z-index'),
    textOverflow: read('textOverflow', 'text-overflow')
  };
}

/**
 * 归一化只读元素探针返回值，确保所有几何与计算样式字段齐全且类型稳定。
 *
 * @example
 * normalizeElementProbe({ x: 10, y: 20, width: 100, height: 32, visible: true }, { fallbackRef: 'e1' });
 * // => { tag: '', ref: 'e1', x: 10, y: 20, width: 100, height: 32, visible: true, ... }
 */
export function normalizeElementProbe(raw, { fallbackRef = '' } = {}) {
  const data = raw && typeof raw === 'object' ? raw : {};
  const toMetric = (value) => (Number.isFinite(Number(value)) ? Math.round(Number(value) * 100) / 100 : 0);
  const toText = (value) => (value == null ? '' : sanitizeDiagnosticText(String(value)));
  return {
    tag: toText(data.tag), ref: toText(data.ref || fallbackRef),
    x: toMetric(data.x), y: toMetric(data.y), width: toMetric(data.width), height: toMetric(data.height),
    visible: Boolean(data.visible), display: toText(data.display), position: toText(data.position),
    color: toText(data.color), backgroundColor: toText(data.backgroundColor),
    fontSize: toText(data.fontSize), zIndex: toText(data.zIndex),
    overflow: toText(data.overflow), textOverflow: toText(data.textOverflow)
  };
}
