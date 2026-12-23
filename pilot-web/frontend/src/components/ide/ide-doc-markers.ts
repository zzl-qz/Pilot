import type { Text } from '@codemirror/state';
import type { TextSearchMatch } from '../../lib/ide/ide-api.js';
import { safeLocalStorage } from '../../lib/safe-storage.js';

export type IdeDocMarkerTone = 'warn' | 'violet' | 'info' | 'ok' | 'danger';

export interface IdeDocMarkerRule {
  id: string;
  tag: string;
  label: string;
  tone: IdeDocMarkerTone;
  builtin?: boolean;
  enabled: boolean;
}

export interface IdeDocMarkerHit {
  path: string;
  line: number;
  column: number;
  from: number;
  to: number;
  tag: string;
  label: string;
  tone: IdeDocMarkerTone;
  text: string;
}

export const IDE_DOC_MARKER_RULES_STORAGE_KEY = 'pilot.ide.docMarkerRules';
export const DOC_MARKER_TONES: readonly { value: IdeDocMarkerTone; label: string }[] = [
  { value: 'warn', label: '琥珀' },
  { value: 'violet', label: '紫罗兰' },
  { value: 'info', label: '天蓝' },
  { value: 'ok', label: '翠绿' },
  { value: 'danger', label: '绯红' }
];

export const DEFAULT_DOC_MARKER_RULES: readonly IdeDocMarkerRule[] = [
  { id: 'todo', tag: 'todo', label: 'TODO', tone: 'warn', builtin: true, enabled: true },
  { id: 'focus', tag: 'focus', label: 'FOCUS', tone: 'violet', builtin: true, enabled: true }
];

const VALID_TONES = new Set<IdeDocMarkerTone>(['warn', 'violet', 'info', 'ok', 'danger']);
const VALID_TAG_RE = /^[a-z][a-z0-9_-]{0,23}$/;
const MAX_CUSTOM_RULES = 24;
const MAX_SCAN_LINES = 6000;
const MAX_DOC_HITS = 400;

export function cloneDefaultDocMarkerRules(): IdeDocMarkerRule[] {
  return DEFAULT_DOC_MARKER_RULES.map((rule) => ({ ...rule }));
}

export function normalizeDocMarkerTag(raw: string): string {
  const clean = String(raw || '').trim().replace(/^@+/, '').toLowerCase();
  return VALID_TAG_RE.test(clean) ? clean : '';
}

export function normalizeDocMarkerRules(input: unknown): IdeDocMarkerRule[] {
  if (!Array.isArray(input)) return cloneDefaultDocMarkerRules();
  const byTag = new Map<string, IdeDocMarkerRule>();
  for (const item of input) {
    if (!item || typeof item !== 'object') continue;
    const rec = item as Record<string, unknown>;
    const tag = normalizeDocMarkerTag(typeof rec.tag === 'string' ? rec.tag : '');
    if (!tag || byTag.has(tag)) continue;
    const rawTone = typeof rec.tone === 'string' ? (rec.tone as IdeDocMarkerTone) : 'info';
    const tone: IdeDocMarkerTone = VALID_TONES.has(rawTone) ? rawTone : 'info';
    const label = typeof rec.label === 'string' && rec.label.trim() ? rec.label.trim().slice(0, 16) : tag.toUpperCase();
    const isBuiltin = tag === 'todo' || tag === 'focus';
    byTag.set(tag, { id: tag, tag, label, tone, builtin: isBuiltin, enabled: rec.enabled !== false });
    if (byTag.size >= MAX_CUSTOM_RULES) break;
  }
  for (const def of DEFAULT_DOC_MARKER_RULES) {
    if (!byTag.has(def.tag)) byTag.set(def.tag, { ...def });
  }
  const builtins = DEFAULT_DOC_MARKER_RULES.map((d) => byTag.get(d.tag)!);
  const customs = [...byTag.values()].filter((r) => !r.builtin);
  return [...builtins, ...customs];
}

export function readIdeDocMarkerRules(
  storage: { getItem: (k: string) => string | null } = safeLocalStorage()
): IdeDocMarkerRule[] {
  try {
    const raw = storage.getItem(IDE_DOC_MARKER_RULES_STORAGE_KEY);
    if (!raw) return cloneDefaultDocMarkerRules();
    return normalizeDocMarkerRules(JSON.parse(raw));
  } catch (error) {
    void error;
    return cloneDefaultDocMarkerRules();
  }
}

export function writeIdeDocMarkerRules(
  rules: readonly IdeDocMarkerRule[],
  storage: { setItem?: (k: string, v: string) => void; trySetItem?: (k: string, v: string) => boolean } = safeLocalStorage()
): IdeDocMarkerRule[] {
  const normalized = normalizeDocMarkerRules(rules);
  const serialized = JSON.stringify(normalized);
  try {
    if (typeof storage.trySetItem === 'function') storage.trySetItem(IDE_DOC_MARKER_RULES_STORAGE_KEY, serialized);
    else storage.setItem?.(IDE_DOC_MARKER_RULES_STORAGE_KEY, serialized);
  } catch (error) {
    void error;
  }
  return normalized;
}

export function addCustomDocMarkerRule(
  existing: readonly IdeDocMarkerRule[],
  input: { tag: string; label?: string; tone?: IdeDocMarkerTone }
): { rules: IdeDocMarkerRule[]; error?: string } {
  const tag = normalizeDocMarkerTag(input.tag);
  if (!tag) return { rules: [...existing], error: '标识名需以字母开头，仅含字母、数字、- 或 _（最多 24 字符）' };
  if (existing.some((r) => r.tag === tag)) return { rules: [...existing], error: `标识 @${tag} 已存在` };
  if (existing.length >= MAX_CUSTOM_RULES) return { rules: [...existing], error: `最多支持 ${MAX_CUSTOM_RULES} 个自定义标识` };
  const tone: IdeDocMarkerTone = input.tone && VALID_TONES.has(input.tone) ? input.tone : 'info';
  const label = (input.label || '').trim().slice(0, 16) || tag.toUpperCase();
  return { rules: [...existing, { id: tag, tag, label, tone, builtin: false, enabled: true }] };
}

export function buildDocMarkerLookup(rules: readonly IdeDocMarkerRule[]): Map<string, IdeDocMarkerRule> {
  const map = new Map<string, IdeDocMarkerRule>();
  for (const rule of rules) {
    if (rule.enabled) map.set(rule.tag.toLowerCase(), rule);
  }
  return map;
}

function escapeRegExp(str: string): string {
  return str.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

export function buildInlineMarkerRegex(rules: readonly IdeDocMarkerRule[]): RegExp | null {
  const enabled = rules.filter((r) => r.enabled);
  if (enabled.length === 0) return null;
  const tags = enabled.map((r) => escapeRegExp(r.tag)).join('|');
  const hasTodo = enabled.some((r) => r.tag === 'todo');
  const pattern = hasTodo ? `(?:@(${tags})|\\b(TODO)\\s*:)` : `@(${tags})`;
  return new RegExp(pattern, 'gi');
}

export function buildWorkspaceMarkerRegex(rules: readonly IdeDocMarkerRule[]): string {
  const enabled = rules.filter((r) => r.enabled);
  if (enabled.length === 0) return '';
  const tags = enabled.map((r) => escapeRegExp(r.tag)).join('|');
  const hasTodo = enabled.some((r) => r.tag === 'todo');
  return hasTodo ? `(?:@(?:${tags})\\b|\\bTODO\\s*:)` : `@(?:${tags})\\b`;
}

export function isBoundaryBefore(text: string, idx: number): boolean {
  if (idx <= 0) return true;
  return !/[A-Za-z0-9._+-]/.test(text[idx - 1]);
}

export function isBoundaryAfter(text: string, endIdx: number): boolean {
  if (endIdx >= text.length) return true;
  return !/[A-Za-z0-9_-]/.test(text[endIdx]);
}

/** 提取某一行中属于注释区的片段范围（兼容 `//`、`/* ... *\/`、`* ` 文档行、`#` 与 `--`）。 */
export function resolveCommentSlice(lineText: string, inBlockComment: boolean): { start: number; end: number; nextInBlock: boolean } | null {
  if (inBlockComment) {
    const closeIdx = lineText.indexOf('*/');
    if (closeIdx >= 0) return { start: 0, end: closeIdx, nextInBlock: false };
    return { start: 0, end: lineText.length, nextInBlock: true };
  }
  let quote: null | '"' | "'" | '`' = null;
  for (let i = 0; i < lineText.length; i += 1) {
    const ch = lineText[i];
    if (quote) {
      if (ch === '\\') { i += 1; continue; }
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'" || ch === '`') { quote = ch; continue; }
    if (ch === '/' && lineText[i + 1] === '/') return { start: i + 2, end: lineText.length, nextInBlock: false };
    if (ch === '/' && lineText[i + 1] === '*') {
      const closeIdx = lineText.indexOf('*/', i + 2);
      if (closeIdx >= 0) return { start: i + 2, end: closeIdx, nextInBlock: false };
      return { start: i + 2, end: lineText.length, nextInBlock: true };
    }
    if (ch === '#' && (i === 0 || /\s/.test(lineText[i - 1]))) {
      const rest = lineText.slice(i);
      if (!/^#\s*(?:include|define|ifdef|ifndef|endif|pragma|if|else|elif|region|endregion)\b/.test(rest)) {
        return { start: i + 1, end: lineText.length, nextInBlock: false };
      }
    }
    if (ch === '-' && lineText[i + 1] === '-' && (i === 0 || /\s/.test(lineText[i - 1]))) {
      return { start: i + 2, end: lineText.length, nextInBlock: false };
    }
  }
  return null;
}

function cleanMarkerSummary(rawAfter: string): string {
  return rawAfter
    .replace(/^[:：\-—\s]+/, '')
    .replace(/\*\/\s*$/, '')
    .trim();
}

/** 扫描当前文档所有注释中的 `@todo`、`@focus` 与自定义标识注解。 */
export function scanCommentMarkersInDoc(
  doc: Pick<Text, 'lines' | 'line'>,
  path: string,
  rules: readonly IdeDocMarkerRule[]
): IdeDocMarkerHit[] {
  const re = buildInlineMarkerRegex(rules);
  if (!re || doc.lines === 0) return [];
  const lookup = buildDocMarkerLookup(rules);
  const hits: IdeDocMarkerHit[] = [];
  const maxLines = Math.min(doc.lines, MAX_SCAN_LINES);
  let inBlock = false;

  for (let ln = 1; ln <= maxLines && hits.length < MAX_DOC_HITS; ln += 1) {
    const info = doc.line(ln);
    const slice = resolveCommentSlice(info.text, inBlock);
    if (!slice) continue;
    inBlock = slice.nextInBlock;
    const commentText = info.text.slice(slice.start, slice.end);
    re.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = re.exec(commentText)) !== null && hits.length < MAX_DOC_HITS) {
      const matchStart = slice.start + m.index;
      const matchEnd = matchStart + m[0].length;
      const isAtTag = Boolean(m[1]);
      if (isAtTag && (!isBoundaryBefore(info.text, matchStart) || !isBoundaryAfter(info.text, matchEnd))) continue;
      const tagKey = (m[1] ?? 'todo').toLowerCase();
      const rule = lookup.get(tagKey);
      if (!rule) continue;
      const summary = cleanMarkerSummary(info.text.slice(matchEnd, slice.end));
      hits.push({
        path,
        line: ln,
        column: matchStart + 1,
        from: info.from + matchStart,
        to: info.from + matchEnd,
        tag: rule.tag,
        label: rule.label,
        tone: rule.tone,
        text: summary || `@${rule.tag}`
      });
    }
  }
  return hits;
}

/** 将后端 `findInFiles` 正则检索结果过滤为注释内的结构化标识列表（用于全项目标记面板）。 */
export function parseWorkspaceMarkerHits(
  matches: readonly TextSearchMatch[],
  rules: readonly IdeDocMarkerRule[]
): IdeDocMarkerHit[] {
  const re = buildInlineMarkerRegex(rules);
  if (!re || matches.length === 0) return [];
  const lookup = buildDocMarkerLookup(rules);
  const hits: IdeDocMarkerHit[] = [];
  const seen = new Set<string>();

  for (const item of matches) {
    const text = item.lineText || '';
    const trimmed = text.trim();
    const looksLikeCommentContinuation = trimmed.startsWith('*') || trimmed.startsWith('//') || trimmed.startsWith('#') || trimmed.startsWith('--');
    const slice = resolveCommentSlice(text, trimmed.startsWith('*') && !trimmed.startsWith('*/'));
    let start = -1;
    let end = text.length;
    if (slice) { start = slice.start; end = slice.end; }
    else if (looksLikeCommentContinuation) start = 0;
    if (start < 0) continue;

    const segment = text.slice(start, end);
    re.lastIndex = 0;
    let m: RegExpExecArray | null;
    while ((m = re.exec(segment)) !== null) {
      const col0 = start + m.index;
      const endCol0 = col0 + m[0].length;
      if (m[1] && (!isBoundaryBefore(text, col0) || !isBoundaryAfter(text, endCol0))) continue;
      const rule = lookup.get((m[1] ?? 'todo').toLowerCase());
      if (!rule) continue;
      const key = `${item.path}:${item.line}:${col0}:${rule.tag}`;
      if (seen.has(key)) continue;
      seen.add(key);
      hits.push({
        path: item.path,
        line: item.line,
        column: col0 + 1,
        from: 0,
        to: 0,
        tag: rule.tag,
        label: rule.label,
        tone: rule.tone,
        text: cleanMarkerSummary(text.slice(endCol0, end)) || `@${rule.tag}`
      });
    }
  }
  return hits;
}
