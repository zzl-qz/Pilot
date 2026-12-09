import { isMarkerUrl } from './protocol.mjs';

const PILOT_INTERNAL_HOSTS = new Set(['localhost:9999', '127.0.0.1:9999', '[::1]:9999']);
const PILOT_SHELL_TITLES = ['Pilot · 本地编码代理', 'Pilot 工作台'];

function normalizeHttpOrigin(value) {
  const text = String(value || '').trim();
  if (!text) return '';
  try {
    const parsed = new URL(text);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:' ? parsed.origin : '';
  } catch {
    return '';
  }
}

function normalizeHttpHref(value) {
  const text = String(value || '').trim();
  if (!text) return '';
  try {
    const parsed = new URL(text);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:' ? parsed.href : '';
  } catch {
    return '';
  }
}

/**
 * 判定访问记录是否属于 Pilot 自身壳体或内部占位页（不应进入「最近访问」）。
 * 非 Pilot 标题且非壳体自身 origin 的本地开发端口（如 5173/3000/8080）保留。
 */
export function isSelfOrInternalRecent(url, title = '', shellOrigin = '') {
  if (typeof url !== 'string' || !url.trim()) return true;
  let parsed;
  try {
    parsed = new URL(url.trim());
  } catch {
    return true;
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return true;
  if (isMarkerUrl(parsed.href)) return true;
  const normalizedShellOrigin = normalizeHttpOrigin(shellOrigin);
  if (normalizedShellOrigin && parsed.origin === normalizedShellOrigin) return true;
  if (PILOT_INTERNAL_HOSTS.has(parsed.host.toLowerCase())) return true;
  const cleanTitle = String(title || '').replace(/\s+/g, ' ').trim();
  if (cleanTitle && PILOT_SHELL_TITLES.some((marker) => cleanTitle.includes(marker))) return true;
  return false;
}

/** 清洗历史记录列表：过滤内部/非法项、按 URL 去重并限制上限。 */
export function sanitizeRecents(rawItems, shellOrigin = '', limit = 12) {
  if (!Array.isArray(rawItems)) return { items: [], changed: false };
  const items = [];
  const seen = new Set();
  let changed = false;
  for (const raw of rawItems) {
    if (!raw || typeof raw !== 'object' || typeof raw.url !== 'string') {
      changed = true;
      continue;
    }
    const url = raw.url.trim();
    const title = typeof raw.title === 'string' ? raw.title : '';
    const favicon = typeof raw.favicon === 'string' ? raw.favicon : '';
    if (isSelfOrInternalRecent(url, title, shellOrigin)) {
      changed = true;
      continue;
    }
    const key = normalizeHttpHref(url) || url;
    if (seen.has(key) || items.length >= limit) {
      changed = true;
      continue;
    }
    seen.add(key);
    items.push({ url, title, favicon });
  }
  return { items, changed };
}

/** 写入或更新一条访问记录；若命中内部页则顺带清除先前以临时标题写入的同地址脏项。 */
export function upsertRecent(list, entry, shellOrigin = '', limit = 12) {
  const current = Array.isArray(list) ? list : [];
  const url = typeof entry?.url === 'string' ? entry.url.trim() : '';
  const title = typeof entry?.title === 'string' ? entry.title : '';
  const favicon = typeof entry?.favicon === 'string' ? entry.favicon : '';
  if (isSelfOrInternalRecent(url, title, shellOrigin)) {
    const { items, removed } = removeRecentByUrl(current, url);
    return { items, changed: removed };
  }
  const key = normalizeHttpHref(url) || url;
  const filtered = current.filter((item) => (normalizeHttpHref(item?.url) || item?.url) !== key);
  const items = [{ url, title, favicon }, ...filtered].slice(0, limit);
  return { items, changed: true };
}

/** 从最近访问列表按 URL 移除指定条目。 */
export function removeRecentByUrl(list, targetUrl) {
  const current = Array.isArray(list) ? list : [];
  const needle = typeof targetUrl === 'string' ? targetUrl.trim() : '';
  if (!needle) return { items: current.slice(), removed: false };
  const needleHref = normalizeHttpHref(needle);
  const items = current.filter((item) => {
    const itemUrl = typeof item?.url === 'string' ? item.url.trim() : '';
    if (itemUrl === needle) return false;
    if (needleHref && normalizeHttpHref(itemUrl) === needleHref) return false;
    return true;
  });
  return { items, removed: items.length !== current.length };
}
