import type { UniversalFileResponse, UniversalPreviewKind, UniversalStructuredPreview } from '../../types/api.js';
import { describeIdeFile, type IdeFileViewMode } from '../../components/ide/ide-file-types.js';
import { readIdeDocMarkerRules, writeIdeDocMarkerRules, type IdeDocMarkerRule } from '../../components/ide/ide-doc-markers.js';
import { hasDiffTruncation, normalizePath, parseDiff } from '../diff.js';
import { safeLocalStorage } from '../safe-storage.js';
import type {
  ActiveRun, BreakpointSpec, DebugAiSnapshot, DebugFrame, DebugSession,
  DebugVariable, DefinitionsResponse, IdeDiagnostic, IdeNavLocation, OutlineSymbol,
  ReferencesResponse, RunConfig, StacktraceAnalysis
} from './ide-api.js';
import { readIdeKeymap } from './ide-keymap.js';

export type IdeDiffMode = 'code' | 'split' | 'inline';
export type IdeBottomDockTab = 'run' | 'terminal' | 'debug' | 'problems' | 'markers' | 'stacktrace' | 'console';
export type IdeLeftSidebarTab = 'files' | 'changes' | 'outline';
export type IdeSearchModalKind = 'everywhere' | 'recent' | 'outline' | 'references' | 'definitions' | 'find-in-files' | 'goto-line';
export type IdeRunCommandKind = 'run' | 'debug' | 'stop';
export type OpenFileOpts = { line?: number; column?: number; diffMode?: IdeDiffMode; viewMode?: IdeFileViewMode; reload?: boolean; silentReload?: boolean; skipNavHistory?: boolean };
export type SymbolQuery = { path: string; line: number; column?: number; symbol?: string; content?: string };
export type ToggleBpOpts = { condition?: string; logMessage?: string; enabled?: boolean; sessionId?: string | null };
export type StartRunOpts = { mode?: 'run' | 'debug'; debugPort?: number };

export interface IdeTab {
  path: string; title: string; content: string; savedContent: string; baseContent: string | null;
  sha256: string; dirty: boolean; loading: boolean; saving: boolean; error: string;
  diffMode: IdeDiffMode; viewMode?: IdeFileViewMode;
  fileKind?: UniversalPreviewKind; mimeType?: string; size?: number;
  structured?: UniversalStructuredPreview | null; loadRevision?: number;
  cursorLine: number; cursorCol: number; revealNonce: number;
  binary?: boolean; truncated?: boolean; readOnly?: boolean;
  externalChanged?: boolean; conflict?: boolean;
}

export interface PausedLocation { path: string; line: number; frameId: string | number; threadId: string | number }
interface DebugWatchItem { id: string; expression: string; result?: string; type?: string; error?: string }
export interface IdeNotice { tone: 'info' | 'ok' | 'warn' | 'danger'; text: string }
interface RecentlySelfSavedEntry { sha256: string; at: number }
interface FindInFilesSeed { query?: string; glob?: string; nonce: number }

export const IDE_AUTO_SAVE_STORAGE_KEY = 'pilot.ide.autoSave';
export const IDE_AUTO_LOCATE_STORAGE_KEY = 'pilot.ide.autoLocateInTree';
export const IDE_WORD_WRAP_STORAGE_KEY = 'pilot.ide.wordWrap';
export const IDE_RENDER_DOC_COMMENTS_STORAGE_KEY = 'pilot.ide.renderDocComments';
export const SELF_SAVE_SUPPRESS_MS = 5000;

const MAX_RECENT = 40;
const MAX_CLOSED_TABS = 20;
const MAX_SAVED_TABS = 16;
const MAX_NAV_HISTORY = 60;
const BP_PREFIX = 'pilot.ide.breakpoints.';
const RECENT_PREFIX = 'pilot.ide.recent.';
const TABS_PREFIX = 'pilot.ide.tabs.';

export function pushClosedTab(list: string[], path: string): string[] {
  const clean = normalizePath(path);
  return clean ? [clean, ...list.filter((item) => item !== clean)].slice(0, MAX_CLOSED_TABS) : list;
}

type PathStateSlice = {
  tabs: IdeTab[];
  activeTabPath: string | null;
  recentFiles: string[];
  recentlyClosedTabs: string[];
  pilotReviewPaths: string[];
  navHistory: IdeNavLocation[];
  navIndex: number;
};

export function remapRenamedPaths(d: PathStateSlice, fromClean: string, toClean: string): void {
  const prefix = `${fromClean}/`;
  const remap = (p: string) => {
    if (p === fromClean) return toClean;
    if (p.startsWith(prefix)) return `${toClean}/${p.slice(prefix.length)}`;
    return p;
  };
  for (const tab of d.tabs) {
    const next = remap(tab.path);
    if (next !== tab.path) { tab.path = next; tab.title = fileTitle(next); }
  }
  if (d.activeTabPath) d.activeTabPath = remap(d.activeTabPath);
  d.recentFiles = d.recentFiles.map(remap);
  d.recentlyClosedTabs = d.recentlyClosedTabs.map(remap);
  d.pilotReviewPaths = d.pilotReviewPaths.map(remap);
  d.navHistory = d.navHistory.map((item) => ({ ...item, path: remap(item.path) }));
}

export function pruneDeletedPaths(d: PathStateSlice, clean: string): void {
  const prefix = `${clean}/`;
  const matches = (p: string) => p === clean || p.startsWith(prefix);
  d.tabs = d.tabs.filter((t) => !matches(t.path));
  if (d.activeTabPath && matches(d.activeTabPath)) d.activeTabPath = d.tabs[0]?.path ?? null;
  d.recentFiles = d.recentFiles.filter((p) => !matches(p));
  d.recentlyClosedTabs = d.recentlyClosedTabs.filter((p) => !matches(p));
  d.pilotReviewPaths = d.pilotReviewPaths.filter((p) => !matches(p));
  d.navHistory = d.navHistory.filter((item) => !matches(item.path));
  if (d.navIndex >= d.navHistory.length) d.navIndex = d.navHistory.length - 1;
}

export function mutateToggleBreakpoint(
  map: Record<string, BreakpointSpec[]>,
  cleanPath: string,
  targetLine: number,
  opts?: ToggleBpOpts
): void {
  const list = map[cleanPath] ?? [];
  const idx = list.findIndex((item) => item.line === targetLine);
  if (idx >= 0) {
    list.splice(idx, 1);
    if (list.length === 0) delete map[cleanPath];
    else map[cleanPath] = list;
  } else {
    list.push({
      path: cleanPath, line: targetLine, enabled: opts?.enabled ?? true,
      condition: opts?.condition?.trim() || undefined, logMessage: opts?.logMessage?.trim() || undefined
    });
    map[cleanPath] = list.sort((a, b) => a.line - b.line);
  }
}

export function mutateUpdateBreakpoint(
  map: Record<string, BreakpointSpec[]>,
  cleanPath: string,
  targetLine: number,
  patch: Partial<Omit<BreakpointSpec, 'path' | 'line'>>
): void {
  const list = map[cleanPath] ?? [];
  const existing = list.find((item) => item.line === targetLine);
  const next: BreakpointSpec = {
    path: cleanPath, line: targetLine,
    enabled: patch.enabled !== undefined ? patch.enabled : (existing?.enabled ?? true),
    condition: patch.condition !== undefined ? patch.condition.trim() || undefined : existing?.condition,
    logMessage: patch.logMessage !== undefined ? patch.logMessage.trim() || undefined : existing?.logMessage,
    verified: patch.verified !== undefined ? patch.verified : existing?.verified
  };
  if (existing) Object.assign(existing, next);
  else { list.push(next); map[cleanPath] = list.sort((a, b) => a.line - b.line); }
}

export type QuickOpenPrefix = 'default' | 'symbol' | 'goto' | 'action';

const TRAILING_LINE_COL_RE = /^(.*?):(\d+)(?::(\d+))?$/;
const GOTO_ONLY_RE = /^(\d+)(?:[:：,](\d+))?$/;

export function parseSearchQueryTarget(raw: string): { term: string; line?: number; column?: number } {
  const trimmed = String(raw || '').trim();
  if (!trimmed) return { term: '' };
  const match = TRAILING_LINE_COL_RE.exec(trimmed);
  if (match && match[1].trim().length > 0) {
    return {
      term: match[1].trim(),
      line: Math.max(1, Number(match[2])),
      column: match[3] ? Math.max(1, Number(match[3])) : undefined
    };
  }
  return { term: trimmed };
}

/** 解析 Quick Open 前缀（@ 当前文件符号 / : 跳行号 / > 命令动作），默认兼容 file:line 语法。 */
export function parseQuickOpenQuery(raw: string): {
  prefix: QuickOpenPrefix;
  term: string;
  line?: number;
  column?: number;
} {
  const trimmed = String(raw || '').trim();
  if (trimmed.startsWith('@')) return { prefix: 'symbol', term: trimmed.slice(1).trim() };
  if (trimmed.startsWith('>')) return { prefix: 'action', term: trimmed.slice(1).trim() };
  if (trimmed.startsWith(':')) {
    const rest = trimmed.slice(1).trim();
    const m = GOTO_ONLY_RE.exec(rest);
    return {
      prefix: 'goto',
      term: rest,
      line: m ? Math.max(1, Number(m[1])) : undefined,
      column: m?.[2] ? Math.max(1, Number(m[2])) : undefined
    };
  }
  return { prefix: 'default', ...parseSearchQueryTarget(trimmed) };
}

/** 本地路径模糊打分（无 session 时回落工作区文件列表匹配）。 */
export function fuzzyMatchFilePath(query: string, path: string): number {
  const q = query.trim().toLowerCase();
  if (!q) return 1;
  const lowerPath = path.toLowerCase();
  const base = lowerPath.split('/').pop() || lowerPath;
  if (base === q) return 1000;
  if (base.startsWith(q)) return 800 - base.length;
  const baseIdx = base.indexOf(q);
  if (baseIdx >= 0) return 600 - baseIdx * 4 - base.length;
  const pathIdx = lowerPath.indexOf(q);
  if (pathIdx >= 0) return 400 - pathIdx;
  let qi = 0;
  let gap = 0;
  for (let i = 0; i < lowerPath.length && qi < q.length; i += 1) {
    if (lowerPath[i] === q[qi]) qi += 1;
    else if (qi > 0) gap += 1;
  }
  return qi === q.length ? Math.max(10, 220 - gap * 2 - lowerPath.length) : 0;
}

export function flattenOutlineSymbols(
  symbols: readonly OutlineSymbol[],
  depth = 0
): Array<{ symbol: OutlineSymbol; depth: number }> {
  const out: Array<{ symbol: OutlineSymbol; depth: number }> = [];
  for (const sym of symbols) {
    out.push({ symbol: sym, depth });
    if (sym.children?.length) out.push(...flattenOutlineSymbols(sym.children, depth + 1));
  }
  return out;
}

export function pushNavEntry(
  history: IdeNavLocation[],
  index: number,
  entry: IdeNavLocation
): { history: IdeNavLocation[]; index: number } {
  const cur = index >= 0 ? history[index] : null;
  if (cur && cur.path === entry.path && Math.abs(cur.line - entry.line) <= 2) {
    const next = history.slice();
    next[index] = entry;
    return { history: next, index };
  }
  const trimmed = index >= 0 ? history.slice(0, index + 1) : [];
  trimmed.push(entry);
  const capped = trimmed.length > MAX_NAV_HISTORY ? trimmed.slice(trimmed.length - MAX_NAV_HISTORY) : trimmed;
  return { history: capped, index: capped.length - 1 };
}

export const ideLocalStore = safeLocalStorage();

interface SavedTabsState {
  paths: string[];
  active: string | null;
}

export const cleanWsKey = (ws: string) =>
  String(ws || '').trim().replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase() || 'default';

export const fileTitle = (path: string) => normalizePath(path).split('/').pop() || normalizePath(path);
export const clampPos = (n?: number) => Math.max(1, Math.trunc(n ?? 1));

/** 将后端 `/file` 响应统一应用到 IDE 标签页，决定只读状态、富预览元信息与默认视图模式。 */
export function applyLoadedFileToTab(
  tab: IdeTab,
  res: Partial<UniversalFileResponse> | null | undefined,
  opts?: { line?: number; column?: number; diffMode?: IdeDiffMode; viewMode?: IdeFileViewMode; preserveViewMode?: boolean }
): void {
  const content = res?.content ?? '';
  const isBinary = Boolean(res?.binary);
  const isTruncated = Boolean(res?.truncated);
  const fileKind = res?.kind ?? (isBinary ? 'binary' : 'text');
  const mimeType = res?.mimeType ?? (isBinary ? 'application/octet-stream' : 'text/plain');
  const structured = res?.structured ?? null;
  const desc = describeIdeFile(tab.path, { kind: fileKind, mimeType, binary: isBinary, truncated: isTruncated });
  const isNonText = desc.kind !== 'text';
  const nextReadOnly = isNonText || isBinary || isTruncated;
  const lineJumpMode: IdeFileViewMode | undefined = opts?.line != null && !isNonText
    ? (desc.supportsSplit ? 'split' : 'code')
    : undefined;
  const targetViewMode = opts?.viewMode
    ?? lineJumpMode
    ?? (opts?.preserveViewMode && tab.viewMode ? tab.viewMode : undefined)
    ?? desc.defaultViewMode;

  Object.assign(tab, {
    content,
    savedContent: content,
    baseContent: content,
    sha256: res?.sha256 ?? '',
    size: typeof res?.size === 'number' ? res.size : undefined,
    fileKind,
    mimeType,
    structured,
    loadRevision: (tab.loadRevision ?? 0) + 1,
    dirty: false,
    loading: false,
    binary: isBinary,
    truncated: isTruncated,
    readOnly: nextReadOnly,
    error: '',
    externalChanged: false,
    conflict: false,
    viewMode: targetViewMode,
    diffMode: nextReadOnly ? 'code' : (opts?.diffMode ?? tab.diffMode ?? 'code')
  });
  if (opts?.line != null && Number.isFinite(opts.line)) {
    tab.cursorLine = clampPos(opts.line);
    tab.cursorCol = clampPos(opts.column);
    tab.revealNonce += 1;
  }
}

function readJson<T>(key: string, fallback: T): T {
  try {
    const raw = ideLocalStore.getItem(key);
    return raw ? (JSON.parse(raw) as T) : fallback;
  } catch {
    return fallback;
  }
}

function writeJson(key: string, value: unknown): void {
  try {
    ideLocalStore.trySetItem(key, JSON.stringify(value));
  } catch (error) {
    void error;
  }
}

export function readBreakpoints(wsKey: string): Record<string, BreakpointSpec[]> {
  const parsed = readJson<unknown>(`${BP_PREFIX}${wsKey}`, null);
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
  const out: Record<string, BreakpointSpec[]> = {};
  for (const [key, list] of Object.entries(parsed as Record<string, unknown>)) {
    if (!Array.isArray(list)) continue;
    const cleanKey = normalizePath(key);
    const valid: BreakpointSpec[] = [];
    for (const item of list) {
      if (!item || typeof item !== 'object') continue;
      const rec = item as Record<string, unknown>;
      const line = typeof rec.line === 'number' && Number.isFinite(rec.line) ? Math.max(1, Math.trunc(rec.line)) : 0;
      if (!line) continue;
      valid.push({
        path: cleanKey,
        line,
        enabled: rec.enabled !== false,
        condition: typeof rec.condition === 'string' && rec.condition.trim() ? rec.condition.trim() : undefined,
        logMessage: typeof rec.logMessage === 'string' && rec.logMessage.trim() ? rec.logMessage.trim() : undefined
      });
    }
    if (valid.length > 0) out[cleanKey] = valid.sort((a, b) => a.line - b.line);
  }
  return out;
}

export function writeBreakpoints(wsKey: string, map: Record<string, BreakpointSpec[]>): void {
  writeJson(`${BP_PREFIX}${wsKey}`, map);
}

export function readRecent(wsKey: string): string[] {
  const parsed = readJson<unknown>(`${RECENT_PREFIX}${wsKey}`, []);
  if (!Array.isArray(parsed)) return [];
  return parsed
    .filter((x): x is string => typeof x === 'string' && x.trim().length > 0)
    .map(normalizePath)
    .slice(0, MAX_RECENT);
}

export function pushRecent(list: string[], path: string): string[] {
  const clean = normalizePath(path);
  return clean ? [clean, ...list.filter((item) => item !== clean)].slice(0, MAX_RECENT) : list;
}

export function writeRecent(wsKey: string, list: string[]): void {
  writeJson(`${RECENT_PREFIX}${wsKey}`, list.slice(0, MAX_RECENT));
}

export function readIdeAutoSave(storage: { getItem: (k: string) => string | null } = ideLocalStore): boolean {
  try {
    return storage.getItem(IDE_AUTO_SAVE_STORAGE_KEY) !== 'false';
  } catch {
    return true;
  }
}

export function writeIdeAutoSave(
  enabled: boolean,
  storage: { setItem?: (k: string, v: string) => void; trySetItem?: (k: string, v: string) => boolean } = ideLocalStore
): boolean {
  const val = enabled ? 'true' : 'false';
  try {
    if (typeof storage.trySetItem === 'function') storage.trySetItem(IDE_AUTO_SAVE_STORAGE_KEY, val);
    else storage.setItem?.(IDE_AUTO_SAVE_STORAGE_KEY, val);
  } catch (error) {
    void error;
  }
  return enabled;
}

export function readIdeAutoLocate(storage: { getItem: (k: string) => string | null } = ideLocalStore): boolean {
  try {
    return storage.getItem(IDE_AUTO_LOCATE_STORAGE_KEY) === 'true';
  } catch {
    return false;
  }
}

export function writeIdeAutoLocate(
  enabled: boolean,
  storage: { setItem?: (k: string, v: string) => void; trySetItem?: (k: string, v: string) => boolean } = ideLocalStore
): boolean {
  const val = enabled ? 'true' : 'false';
  try {
    if (typeof storage.trySetItem === 'function') storage.trySetItem(IDE_AUTO_LOCATE_STORAGE_KEY, val);
    else storage.setItem?.(IDE_AUTO_LOCATE_STORAGE_KEY, val);
  } catch (error) {
    void error;
  }
  return enabled;
}

export function readIdeWordWrap(storage: { getItem: (k: string) => string | null } = ideLocalStore): boolean {
  try {
    return storage.getItem(IDE_WORD_WRAP_STORAGE_KEY) === 'true';
  } catch {
    return false;
  }
}

export function writeIdeWordWrap(
  enabled: boolean,
  storage: { setItem?: (k: string, v: string) => void; trySetItem?: (k: string, v: string) => boolean } = ideLocalStore
): boolean {
  const val = enabled ? 'true' : 'false';
  try {
    if (typeof storage.trySetItem === 'function') storage.trySetItem(IDE_WORD_WRAP_STORAGE_KEY, val);
    else storage.setItem?.(IDE_WORD_WRAP_STORAGE_KEY, val);
  } catch (error) {
    void error;
  }
  return enabled;
}

export function readIdeRenderDocComments(storage: { getItem: (k: string) => string | null } = ideLocalStore): boolean {
  try { return storage.getItem(IDE_RENDER_DOC_COMMENTS_STORAGE_KEY) !== 'false'; } catch (error) { void error; return true; }
}

export function writeIdeRenderDocComments(
  enabled: boolean,
  storage: { setItem?: (k: string, v: string) => void; trySetItem?: (k: string, v: string) => boolean } = ideLocalStore
): boolean {
  const val = enabled ? 'true' : 'false';
  try { if (typeof storage.trySetItem === 'function') storage.trySetItem(IDE_RENDER_DOC_COMMENTS_STORAGE_KEY, val); else storage.setItem?.(IDE_RENDER_DOC_COMMENTS_STORAGE_KEY, val); } catch (error) { void error; }
  return enabled;
}

/** 判定路径是否刚刚由本客户端主动落盘（用于抑制 changeReport 触发的误重载与误报外部变更）。 */
export function isRecentlySelfSaved(
  map: Readonly<Record<string, RecentlySelfSavedEntry>>,
  path: string,
  now = Date.now(),
  windowMs = SELF_SAVE_SUPPRESS_MS
): boolean {
  const clean = normalizePath(path);
  if (!clean) return false;
  const entry = map[clean];
  if (!entry) return false;
  return now >= entry.at && now - entry.at <= windowMs;
}

export function readSavedTabs(wsKey: string): SavedTabsState {
  const parsed = readJson<unknown>(`${TABS_PREFIX}${wsKey}`, null);
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return { paths: [], active: null };
  const rec = parsed as Record<string, unknown>;
  const paths = Array.isArray(rec.paths)
    ? [...new Set(rec.paths.filter((x): x is string => typeof x === 'string' && x.trim().length > 0).map(normalizePath))]
      .slice(-MAX_SAVED_TABS)
    : [];
  const active = typeof rec.active === 'string' && paths.includes(normalizePath(rec.active))
    ? normalizePath(rec.active)
    : (paths[0] ?? null);
  return { paths, active };
}

export function writeSavedTabs(wsKey: string, paths: string[], active: string | null): void {
  const unique = [...new Set(paths.map(normalizePath).filter(Boolean))];
  const normalizedActive = active ? normalizePath(active) : null;
  let kept = unique;
  if (unique.length > MAX_SAVED_TABS) {
    const tail = unique.slice(-MAX_SAVED_TABS);
    if (normalizedActive && unique.includes(normalizedActive) && !tail.includes(normalizedActive)) {
      kept = [normalizedActive, ...unique.filter((p) => p !== normalizedActive).slice(-(MAX_SAVED_TABS - 1))];
    } else {
      kept = tail;
    }
  }
  const cleanActive = normalizedActive && kept.includes(normalizedActive)
    ? normalizedActive
    : (kept[0] ?? null);
  writeJson(`${TABS_PREFIX}${wsKey}`, { paths: kept, active: cleanActive });
}

export function groupDiagnostics(list: IdeDiagnostic[]): Record<string, IdeDiagnostic[]> {
  const map: Record<string, IdeDiagnostic[]> = {};
  for (const item of list) {
    const key = normalizePath(item.path);
    if (key) (map[key] ??= []).push(item);
  }
  return map;
}

/** 根据当前内容与 Git 统一补丁反向还原修改前基线文本（兼容 CRLF/LF），供 @codemirror/merge 展示真实变更。 */
export function reconstructOriginalFromPatch(
  currentContent: string,
  diffText: string | null | undefined,
  status?: string
): string | null {
  if (status === 'A' || status === '??' || status === 'added') return '';
  if (!diffText || !diffText.trim() || hasDiffTruncation(diffText)) return null;
  const file = parseDiff(diffText.replace(/\r\n/g, '\n'))[0];
  if (!file) return null;
  if (file.lines.some((l) => l.kind === 'meta' && (l.text.startsWith('new file') || l.text === '--- /dev/null'))) return '';
  if (!file.lines.some((l) => l.kind === 'hunk')) return null;

  const eol = currentContent.includes('\r\n') ? '\r\n' : '\n';
  const normalized = currentContent.replace(/\r\n/g, '\n');
  const newLines = normalized === '' ? [] : normalized.split('\n');
  const oldLines: string[] = [];
  let cursor = 0;
  let inHunk = false;
  for (const line of file.lines) {
    if (line.kind === 'hunk') {
      const m = /^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/.exec(line.text);
      if (!m) return null;
      const newCount = m[4] === undefined ? 1 : Number(m[4]);
      const targetIdx = newCount === 0 ? Number(m[3]) : Math.max(0, Number(m[3]) - 1);
      if (targetIdx < cursor || targetIdx > newLines.length) return null;
      while (cursor < targetIdx) oldLines.push(newLines[cursor++]);
      inHunk = true;
      continue;
    }
    if (!inHunk) continue;
    if (line.kind === 'ctx') { oldLines.push(line.text); cursor += 1; }
    else if (line.kind === 'del') oldLines.push(line.text);
    else if (line.kind === 'add') cursor += 1;
  }
  if (cursor > newLines.length + 1) return null;
  while (cursor < newLines.length) oldLines.push(newLines[cursor++]);
  return oldLines.join(eol);
}

export { readIdeDocMarkerRules, writeIdeDocMarkerRules, type IdeDocMarkerRule };

export function createInitialIdeState() {
  const workspaceKey = 'default';
  return {
    workspaceKey,
    tabs: [] as IdeTab[],
    activeTabPath: null as string | null,
    recentlyClosedTabs: [] as string[],
    recentFiles: readRecent(workspaceKey),
    pilotReviewPaths: [] as string[],
    keymap: readIdeKeymap(ideLocalStore),
    autoSave: readIdeAutoSave(ideLocalStore),
    autoLocateInTree: readIdeAutoLocate(ideLocalStore),
    wordWrap: readIdeWordWrap(ideLocalStore),
    renderDocComments: readIdeRenderDocComments(ideLocalStore),
    docMarkerRules: readIdeDocMarkerRules(ideLocalStore),
    markerFilterTag: 'all' as string,
    saveRevision: 0,
    recentlySelfSaved: {} as Record<string, RecentlySelfSavedEntry>,
    findInFilesSeed: null as FindInFilesSeed | null,
    replaceRequestNonce: 0,
    editorMaximized: false,
    navHistory: [] as IdeNavLocation[],
    navIndex: -1,
    treeLocateRequest: null as { path: string; nonce: number } | null,
    runCommandRequest: null as { kind: IdeRunCommandKind; nonce: number } | null,
    breakpoints: readBreakpoints(workspaceKey),
    diagnostics: [] as IdeDiagnostic[],
    diagnosticsByFile: {} as Record<string, IdeDiagnostic[]>,
    diagnosticsLoading: false,
    diagnosticsError: '',
    outlineByFile: {} as Record<string, OutlineSymbol[]>,
    runConfigs: [] as RunConfig[],
    activeRuns: [] as ActiveRun[],
    selectedConfigId: null as string | null,
    autoRestartConfigId: null as string | null,
    debugSessions: [] as DebugSession[],
    activeDebugId: null as string | null,
    pausedLocation: null as PausedLocation | null,
    frames: [] as DebugFrame[],
    variablesByRef: {} as Record<string, DebugVariable[]>,
    watches: [] as DebugWatchItem[],
    lastAiSnapshot: null as DebugAiSnapshot | null,
    stacktraceAnalysis: null as StacktraceAnalysis | null,
    bottomDockOpen: false,
    bottomDockTab: 'run' as IdeBottomDockTab,
    leftSidebarTab: 'files' as IdeLeftSidebarTab,
    leftSidebarCollapsed: false,
    searchModal: null as IdeSearchModalKind | null,
    referencesResult: null as ReferencesResponse | null,
    definitionsResult: null as DefinitionsResponse | null,
    notice: null as IdeNotice | null
  };
}
