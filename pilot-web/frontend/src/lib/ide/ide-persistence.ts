import type { UniversalFileResponse, UniversalPreviewKind, UniversalStructuredPreview } from '../../types/api.js';
import { describeIdeFile, type IdeFileViewMode } from '../../components/ide/ide-file-types.js';
import { hasDiffTruncation, normalizePath, parseDiff } from '../diff.js';
import { safeLocalStorage } from '../safe-storage.js';
import type {
  ActiveRun, BreakpointSpec, DebugAiSnapshot, DebugFrame, DebugSession,
  DebugVariable, IdeDiagnostic, IdeNavLocation, OutlineSymbol,
  ReferencesResponse, RunConfig, StacktraceAnalysis
} from './ide-api.js';
import { readIdeKeymap } from './ide-keymap.js';

export type IdeDiffMode = 'code' | 'split' | 'inline';
export type IdeBottomDockTab = 'run' | 'terminal' | 'debug' | 'problems' | 'stacktrace' | 'console';
export type IdeLeftSidebarTab = 'files' | 'changes' | 'outline';
export type IdeSearchModalKind = 'everywhere' | 'recent' | 'outline' | 'references' | 'find-in-files' | 'goto-line';
export type IdeRunCommandKind = 'run' | 'debug' | 'stop';

export interface IdeTab {
  path: string; title: string; content: string; savedContent: string; baseContent: string | null;
  sha256: string; dirty: boolean; loading: boolean; saving: boolean; error: string;
  diffMode: IdeDiffMode; viewMode?: IdeFileViewMode;
  fileKind?: UniversalPreviewKind; mimeType?: string; size?: number;
  structured?: UniversalStructuredPreview | null; loadRevision?: number;
  cursorLine: number; cursorCol: number; revealNonce: number;
  binary?: boolean; truncated?: boolean; readOnly?: boolean;
}

export interface PausedLocation { path: string; line: number; frameId: string | number; threadId: string | number }
interface DebugWatchItem { id: string; expression: string; result?: string; type?: string; error?: string }
export interface IdeNotice { tone: 'info' | 'ok' | 'warn' | 'danger'; text: string }

const MAX_RECENT = 40;
const MAX_SAVED_TABS = 16;
const MAX_NAV_HISTORY = 60;
const BP_PREFIX = 'pilot.ide.breakpoints.';
const RECENT_PREFIX = 'pilot.ide.recent.';
const TABS_PREFIX = 'pilot.ide.tabs.';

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

export function readSavedTabs(wsKey: string): SavedTabsState {
  const parsed = readJson<unknown>(`${TABS_PREFIX}${wsKey}`, null);
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return { paths: [], active: null };
  const rec = parsed as Record<string, unknown>;
  const paths = Array.isArray(rec.paths)
    ? [...new Set(rec.paths.filter((x): x is string => typeof x === 'string' && x.trim().length > 0).map(normalizePath))]
      .slice(0, MAX_SAVED_TABS)
    : [];
  const active = typeof rec.active === 'string' && paths.includes(normalizePath(rec.active))
    ? normalizePath(rec.active)
    : (paths[0] ?? null);
  return { paths, active };
}

export function writeSavedTabs(wsKey: string, paths: string[], active: string | null): void {
  const cleanPaths = [...new Set(paths.map(normalizePath).filter(Boolean))].slice(0, MAX_SAVED_TABS);
  const cleanActive = active && cleanPaths.includes(normalizePath(active))
    ? normalizePath(active)
    : (cleanPaths[0] ?? null);
  writeJson(`${TABS_PREFIX}${wsKey}`, { paths: cleanPaths, active: cleanActive });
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

export function createInitialIdeState() {
  const workspaceKey = 'default';
  return {
    workspaceKey,
    tabs: [] as IdeTab[],
    activeTabPath: null as string | null,
    recentFiles: readRecent(workspaceKey),
    keymap: readIdeKeymap(ideLocalStore),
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
    searchModal: null as IdeSearchModalKind | null,
    referencesResult: null as ReferencesResponse | null,
    notice: null as IdeNotice | null
  };
}
