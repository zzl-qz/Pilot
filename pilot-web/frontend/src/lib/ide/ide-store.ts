import { useSyncExternalStore } from 'react';
import { createStore, type StoreApi } from 'zustand/vanilla';
import type { UseBoundStore } from 'zustand';
import { immer } from 'zustand/middleware/immer';
import { api, ApiError } from '../../api.js';
import { hasDiffTruncation, normalizePath, parseDiff } from '../diff.js';
import { errorInfo } from '../errors.js';
import { safeLocalStorage } from '../safe-storage.js';
import {
  extractNormalizedRuns,
  ideApi,
  type ActiveRun, type BreakpointSpec, type DebugAiSnapshot, type DebugAttachPayload,
  type DebugControlAction, type DebugEvaluateResult, type DebugFrame, type DebugLaunchPayload,
  type DebugSession, type DebugVariable, type DefinitionLocation, type IdeDiagnostic,
  type OutlineSymbol, type ReferencesResponse, type RunConfig, type RunConfigInput,
  type StacktraceAnalysis
} from './ide-api.js';
import { readIdeKeymap, writeIdeKeymap, type IdeKeymapScheme } from './ide-keymap.js';

export type IdeDiffMode = 'code' | 'split' | 'inline';
export type IdeBottomDockTab = 'run' | 'debug' | 'problems' | 'stacktrace' | 'console';
type IdeLeftSidebarTab = 'files' | 'changes' | 'outline';
export type IdeSearchModalKind = 'everywhere' | 'recent' | 'outline' | 'references';

export interface IdeTab {
  path: string; title: string; content: string; savedContent: string; baseContent: string | null;
  sha256: string; dirty: boolean; loading: boolean; saving: boolean; error: string;
  diffMode: IdeDiffMode; cursorLine: number; cursorCol: number; revealNonce: number;
  binary?: boolean; truncated?: boolean; readOnly?: boolean;
}

export interface PausedLocation { path: string; line: number; frameId: string | number; threadId: string | number }
interface DebugWatchItem { id: string; expression: string; result?: string; type?: string; error?: string }
export interface IdeNotice { tone: 'info' | 'ok' | 'warn' | 'danger'; text: string }

type OpenFileOpts = { line?: number; column?: number; diffMode?: IdeDiffMode; reload?: boolean };
type SymbolQuery = { path: string; line: number; column?: number; symbol?: string };
type ToggleBpOpts = { condition?: string; logMessage?: string; enabled?: boolean; sessionId?: string | null };
type StartRunOpts = { mode?: 'run' | 'debug'; debugPort?: number };

export type IdeState = ReturnType<typeof initialBaseState> & {
  setWorkspace: (workspace: string) => void;
  openFile: (sessionId: string | null, workspace: string, path: string, opts?: OpenFileOpts) => Promise<void>;
  closeTab: (path: string) => void;
  setActiveTab: (path: string) => void;
  setTabDiffMode: (path: string, mode: IdeDiffMode) => void;
  updateTabDraft: (path: string, content: string) => void;
  updateTabCursor: (path: string, line: number, col: number) => void;
  revealTabLine: (path: string, line: number, col?: number) => void;
  saveActiveTab: (sessionId: string | null, workspace: string, targetPath?: string) => Promise<boolean>;
  toggleBreakpoint: (path: string, line: number, opts?: ToggleBpOpts) => void;
  updateBreakpoint: (path: string, line: number, patch: Partial<Omit<BreakpointSpec, 'path' | 'line'>>, sessionId?: string | null) => void;
  clearBreakpoints: (path?: string, sessionId?: string | null) => void;
  loadDiagnostics: (sessionId: string, path?: string) => Promise<IdeDiagnostic[]>;
  loadOutline: (sessionId: string, path: string) => Promise<OutlineSymbol[]>;
  resolveDefinition: (sessionId: string, workspace: string, params: SymbolQuery) => Promise<DefinitionLocation[]>;
  findReferences: (sessionId: string, params: SymbolQuery) => Promise<ReferencesResponse>;
  loadRunConfigs: (sessionId: string) => Promise<void>;
  saveRunConfig: (sessionId: string, config: RunConfigInput) => Promise<RunConfig>;
  deleteRunConfig: (sessionId: string, configId: string) => Promise<void>;
  startRunConfig: (sessionId: string, configId: string, opts?: StartRunOpts) => Promise<ActiveRun>;
  stopRunConfig: (sessionId: string, configId: string) => Promise<void>;
  selectRunConfig: (configId: string | null) => void;
  syncActiveDebugBreakpoints: (sessionId: string, path?: string) => Promise<void>;
  launchDebugSession: (sessionId: string, payload: DebugLaunchPayload) => Promise<DebugSession>;
  attachDebugSession: (sessionId: string, payload: DebugAttachPayload) => Promise<DebugSession>;
  controlDebugSession: (sessionId: string, action: DebugControlAction) => Promise<void>;
  applyDebugSession: (session: DebugSession | null) => void;
  setPausedLocation: (loc: PausedLocation | null) => void;
  setFrames: (frames: DebugFrame[]) => void;
  setVariables: (refKey: string, vars: DebugVariable[]) => void;
  addWatch: (expression: string) => void;
  removeWatch: (id: string) => void;
  evaluateWatches: (sessionId: string, frameId: string | number) => Promise<DebugEvaluateResult[]>;
  fetchDebugAiSnapshot: (sessionId: string, frameId?: string | number) => Promise<DebugAiSnapshot | null>;
  analyzeStacktrace: (sessionId: string, text: string) => Promise<StacktraceAnalysis>;
  setKeymap: (keymap: IdeKeymapScheme) => void;
  setBottomDock: (open: boolean, tab?: IdeBottomDockTab) => void;
  setLeftSidebarTab: (tab: IdeLeftSidebarTab) => void;
  setSearchModal: (modal: IdeSearchModalKind | null) => void;
  setReferencesResult: (result: ReferencesResponse | null) => void;
  setNotice: (notice: IdeNotice | null) => void;
  resetIdeState: () => void;
};

const MAX_RECENT = 40;
const BP_PREFIX = 'pilot.ide.breakpoints.';
const RECENT_PREFIX = 'pilot.ide.recent.';
const localStore = safeLocalStorage();
const openRequestSeq = new Map<string, number>();

const cleanWsKey = (ws: string) => String(ws || '').trim().replace(/\\/g, '/').replace(/\/+$/, '').toLowerCase() || 'default';
const fileTitle = (path: string) => normalizePath(path).split('/').pop() || normalizePath(path);
const clampPos = (n?: number) => Math.max(1, Math.trunc(n ?? 1));
const findTab = (tabs: IdeTab[], path: string) => tabs.find((item) => item.path === path);

function readJson<T>(key: string, fallback: T): T {
  try {
    const raw = localStore.getItem(key);
    return raw ? (JSON.parse(raw) as T) : fallback;
  } catch {
    return fallback;
  }
}

function writeJson(key: string, value: unknown): void {
  try {
    localStore.trySetItem(key, JSON.stringify(value));
  } catch (error) {
    void error;
  }
}

function readBreakpoints(wsKey: string): Record<string, BreakpointSpec[]> {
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
        path: cleanKey, line, enabled: rec.enabled !== false,
        condition: typeof rec.condition === 'string' && rec.condition.trim() ? rec.condition.trim() : undefined,
        logMessage: typeof rec.logMessage === 'string' && rec.logMessage.trim() ? rec.logMessage.trim() : undefined
      });
    }
    if (valid.length > 0) out[cleanKey] = valid.sort((a, b) => a.line - b.line);
  }
  return out;
}

function readRecent(wsKey: string): string[] {
  const parsed = readJson<unknown>(`${RECENT_PREFIX}${wsKey}`, []);
  if (!Array.isArray(parsed)) return [];
  return parsed.filter((x): x is string => typeof x === 'string' && x.trim().length > 0).map(normalizePath).slice(0, MAX_RECENT);
}

function pushRecent(list: string[], path: string): string[] {
  const clean = normalizePath(path);
  return clean ? [clean, ...list.filter((item) => item !== clean)].slice(0, MAX_RECENT) : list;
}

function groupDiagnostics(list: IdeDiagnostic[]): Record<string, IdeDiagnostic[]> {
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

function initialBaseState() {
  const workspaceKey = 'default';
  return {
    workspaceKey, tabs: [] as IdeTab[], activeTabPath: null as string | null,
    recentFiles: readRecent(workspaceKey), keymap: readIdeKeymap(localStore),
    breakpoints: readBreakpoints(workspaceKey), diagnostics: [] as IdeDiagnostic[],
    diagnosticsByFile: {} as Record<string, IdeDiagnostic[]>, diagnosticsLoading: false, diagnosticsError: '',
    outlineByFile: {} as Record<string, OutlineSymbol[]>, runConfigs: [] as RunConfig[],
    activeRuns: [] as ActiveRun[], selectedConfigId: null as string | null,
    debugSessions: [] as DebugSession[], activeDebugId: null as string | null,
    pausedLocation: null as PausedLocation | null, frames: [] as DebugFrame[],
    variablesByRef: {} as Record<string, DebugVariable[]>, watches: [] as DebugWatchItem[],
    lastAiSnapshot: null as DebugAiSnapshot | null, stacktraceAnalysis: null as StacktraceAnalysis | null,
    bottomDockOpen: false, bottomDockTab: 'run' as IdeBottomDockTab,
    leftSidebarTab: 'files' as IdeLeftSidebarTab, searchModal: null as IdeSearchModalKind | null,
    referencesResult: null as ReferencesResponse | null, notice: null as IdeNotice | null
  };
}

const ideStoreApi = createStore<IdeState>()(
  immer((set, get) => ({
    ...initialBaseState(),

    setWorkspace(workspace) {
      const nextKey = cleanWsKey(workspace);
      if (get().workspaceKey === nextKey) return;
      set((d) => {
        d.workspaceKey = nextKey;
        d.breakpoints = readBreakpoints(nextKey);
        d.recentFiles = readRecent(nextKey);
      });
    },

    async openFile(sessionId, workspace, path, opts) {
      const cleanPath = normalizePath(path);
      if (!cleanPath) return;
      if (workspace) get().setWorkspace(workspace);
      const existing = findTab(get().tabs, cleanPath);
      const nextRecent = pushRecent(get().recentFiles, cleanPath);
      writeJson(`${RECENT_PREFIX}${get().workspaceKey}`, nextRecent);
      if (existing && !opts?.reload && !existing.error) {
        set((d) => {
          d.activeTabPath = cleanPath;
          d.recentFiles = nextRecent;
          const t = findTab(d.tabs, cleanPath);
          if (!t) return;
          if (opts?.diffMode) t.diffMode = opts.diffMode;
          if (opts?.line != null && Number.isFinite(opts.line)) {
            t.cursorLine = clampPos(opts.line);
            t.cursorCol = clampPos(opts.column);
            t.revealNonce += 1;
          }
        });
        return;
      }
      const seq = (openRequestSeq.get(cleanPath) ?? 0) + 1;
      openRequestSeq.set(cleanPath, seq);
      set((d) => {
        d.activeTabPath = cleanPath;
        d.recentFiles = nextRecent;
        const found = findTab(d.tabs, cleanPath);
        if (found) {
          found.loading = true; found.error = '';
          if (opts?.diffMode) found.diffMode = opts.diffMode;
        } else {
          d.tabs.push({
            path: cleanPath, title: fileTitle(cleanPath), content: '', savedContent: '', baseContent: null,
            sha256: '', dirty: false, loading: true, saving: false, error: '', diffMode: opts?.diffMode ?? 'code',
            cursorLine: clampPos(opts?.line), cursorCol: clampPos(opts?.column), revealNonce: opts?.line != null ? 1 : 0
          });
        }
      });
      try {
        const res = sessionId ? await api.file(sessionId, cleanPath) : await api.workspaceFile(workspace, cleanPath);
        if (openRequestSeq.get(cleanPath) !== seq) return;
        const content = res?.content ?? '';
        const isBinary = Boolean(res?.binary);
        const isTruncated = Boolean(res?.truncated);
        set((d) => {
          const t = findTab(d.tabs, cleanPath);
          if (!t) return;
          Object.assign(t, {
            content, savedContent: content, baseContent: content, sha256: res?.sha256 ?? '',
            dirty: false, loading: false, binary: isBinary, truncated: isTruncated,
            readOnly: isBinary || isTruncated, error: isBinary ? '二进制文件不支持直接文本编辑' : ''
          });
          if (opts?.line != null && Number.isFinite(opts.line)) {
            t.cursorLine = clampPos(opts.line); t.cursorCol = clampPos(opts.column); t.revealNonce += 1;
          }
        });
        if (sessionId && !isBinary && !isTruncated) {
          try {
            const patch = await api.fileDiff(sessionId, cleanPath);
            if (openRequestSeq.get(cleanPath) !== seq) return;
            const orig = reconstructOriginalFromPatch(content, patch?.diff, patch?.status);
            if (orig !== null) set((d) => { const t = findTab(d.tabs, cleanPath); if (t) t.baseContent = orig; });
          } catch (error) { void error; }
        }
      } catch (error) {
        if (openRequestSeq.get(cleanPath) !== seq) return;
        const msg = errorInfo(error).message || '无法加载文件内容';
        set((d) => { const t = findTab(d.tabs, cleanPath); if (t) { t.loading = false; t.error = msg; } });
      }
    },

    closeTab(path) {
      const cleanPath = normalizePath(path);
      openRequestSeq.set(cleanPath, (openRequestSeq.get(cleanPath) ?? 0) + 1);
      set((d) => {
        const idx = d.tabs.findIndex((item) => item.path === cleanPath);
        if (idx === -1) return;
        d.tabs.splice(idx, 1);
        if (d.activeTabPath === cleanPath) d.activeTabPath = (d.tabs[idx] ?? d.tabs[idx - 1])?.path ?? null;
      });
    },
    setActiveTab(path) {
      const cleanPath = normalizePath(path);
      if (!findTab(get().tabs, cleanPath)) return;
      const nextRecent = pushRecent(get().recentFiles, cleanPath);
      writeJson(`${RECENT_PREFIX}${get().workspaceKey}`, nextRecent);
      set((d) => { d.activeTabPath = cleanPath; d.recentFiles = nextRecent; });
    },
    setTabDiffMode(path, mode) { set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) t.diffMode = mode; }); },
    updateTabDraft(path, content) {
      set((d) => {
        const t = findTab(d.tabs, normalizePath(path));
        if (!t || t.readOnly) return;
        t.content = content;
        t.dirty = content !== t.savedContent;
        if (t.error) t.error = '';
      });
    },
    updateTabCursor(path, line, col) {
      set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) { t.cursorLine = clampPos(line); t.cursorCol = clampPos(col); } });
    },
    revealTabLine(path, line, col = 1) {
      set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) { t.cursorLine = clampPos(line); t.cursorCol = clampPos(col); t.revealNonce += 1; } });
    },
    async saveActiveTab(sessionId, workspace, targetPath) {
      const path = normalizePath(targetPath ?? get().activeTabPath ?? '');
      const tab = findTab(get().tabs, path);
      if (!tab || tab.readOnly || tab.loading || tab.saving) return false;
      const snapshot = tab.content;
      set((d) => { const t = findTab(d.tabs, path); if (t) { t.saving = true; t.error = ''; } });
      try {
        const saved = await api.saveFile(sessionId, workspace, path, snapshot, tab.sha256 || undefined);
        set((d) => {
          const t = findTab(d.tabs, path);
          if (!t) return;
          t.saving = false; t.savedContent = snapshot;
          if (saved?.sha256) t.sha256 = saved.sha256;
          t.dirty = t.content !== snapshot;
          d.notice = { tone: 'ok', text: `已保存 ${t.title}` };
        });
        return true;
      } catch (error) {
        const conflict = (error instanceof ApiError && error.status === 409) || errorInfo(error).status === 409;
        const msg = conflict ? '文件已在外部被修改，请刷新后再保存或切换 Diff 对比差异。' : errorInfo(error).message || '保存失败，请稍后重试。';
        set((d) => { const t = findTab(d.tabs, path); if (t) { t.saving = false; t.error = msg; } d.notice = { tone: 'danger', text: msg }; });
        return false;
      }
    },

    toggleBreakpoint(path, line, opts) {
      const cleanPath = normalizePath(path);
      const targetLine = clampPos(line);
      if (!cleanPath) return;
      set((d) => {
        const list = d.breakpoints[cleanPath] ?? [];
        const idx = list.findIndex((item) => item.line === targetLine);
        if (idx >= 0) {
          list.splice(idx, 1);
          if (list.length === 0) delete d.breakpoints[cleanPath];
          else d.breakpoints[cleanPath] = list;
        } else {
          list.push({ path: cleanPath, line: targetLine, enabled: opts?.enabled ?? true, condition: opts?.condition?.trim() || undefined, logMessage: opts?.logMessage?.trim() || undefined });
          d.breakpoints[cleanPath] = list.sort((a, b) => a.line - b.line);
        }
      });
      writeJson(`${BP_PREFIX}${get().workspaceKey}`, get().breakpoints);
      if (opts?.sessionId && get().activeDebugId) void get().syncActiveDebugBreakpoints(opts.sessionId, cleanPath);
    },
    updateBreakpoint(path, line, patch, sessionId) {
      const cleanPath = normalizePath(path);
      const targetLine = clampPos(line);
      if (!cleanPath) return;
      set((d) => {
        const list = d.breakpoints[cleanPath] ?? [];
        const existing = list.find((item) => item.line === targetLine);
        const next: BreakpointSpec = {
          path: cleanPath, line: targetLine,
          enabled: patch.enabled !== undefined ? patch.enabled : (existing?.enabled ?? true),
          condition: patch.condition !== undefined ? patch.condition.trim() || undefined : existing?.condition,
          logMessage: patch.logMessage !== undefined ? patch.logMessage.trim() || undefined : existing?.logMessage,
          verified: patch.verified !== undefined ? patch.verified : existing?.verified
        };
        if (existing) Object.assign(existing, next);
        else { list.push(next); d.breakpoints[cleanPath] = list.sort((a, b) => a.line - b.line); }
      });
      writeJson(`${BP_PREFIX}${get().workspaceKey}`, get().breakpoints);
      if (sessionId && get().activeDebugId) void get().syncActiveDebugBreakpoints(sessionId, cleanPath);
    },
    clearBreakpoints(path, sessionId) {
      const cleanPath = path ? normalizePath(path) : '';
      set((d) => { if (cleanPath) delete d.breakpoints[cleanPath]; else d.breakpoints = {}; });
      writeJson(`${BP_PREFIX}${get().workspaceKey}`, get().breakpoints);
      if (sessionId && get().activeDebugId) void get().syncActiveDebugBreakpoints(sessionId, cleanPath || undefined);
    },
    async loadDiagnostics(sessionId, path) {
      set((d) => { d.diagnosticsLoading = true; d.diagnosticsError = ''; });
      try {
        const items = await ideApi.diagnostics(sessionId, path);
        set((d) => {
          d.diagnosticsLoading = false;
          d.diagnostics = path ? [...d.diagnostics.filter((item) => normalizePath(item.path) !== normalizePath(path)), ...items] : items;
          d.diagnosticsByFile = groupDiagnostics(d.diagnostics);
        });
        return items;
      } catch (error) {
        set((d) => { d.diagnosticsLoading = false; d.diagnosticsError = errorInfo(error).message || '加载代码诊断失败'; });
        return [];
      }
    },
    async loadOutline(sessionId, path) {
      const cleanPath = normalizePath(path);
      const symbols = await ideApi.outline(sessionId, cleanPath);
      set((d) => { d.outlineByFile[cleanPath] = symbols; });
      return symbols;
    },
    async resolveDefinition(sessionId, workspace, params) {
      const locations = await ideApi.definition(sessionId, params);
      if (locations[0]) await get().openFile(sessionId, workspace, locations[0].path, { line: locations[0].line, column: locations[0].column });
      else set((d) => { d.notice = { tone: 'info', text: `未找到 ${params.symbol || '当前符号'} 的定义位置` }; });
      return locations;
    },
    async findReferences(sessionId, params) {
      const result = await ideApi.references(sessionId, params);
      set((d) => { d.referencesResult = result; d.searchModal = 'references'; });
      return result;
    },
    async loadRunConfigs(sessionId) {
      const { configs, activeRuns } = await ideApi.listRunConfigs(sessionId);
      set((d) => { d.runConfigs = configs; d.activeRuns = activeRuns; if (!d.selectedConfigId && configs[0]) d.selectedConfigId = configs[0].id; });
    },
    async saveRunConfig(sessionId, config) {
      const saved = await ideApi.saveRunConfig(sessionId, config);
      set((d) => {
        const idx = d.runConfigs.findIndex((item) => item.id === saved.id);
        if (idx >= 0) d.runConfigs[idx] = saved; else d.runConfigs.push(saved);
        d.selectedConfigId = saved.id;
      });
      return saved;
    },
    async deleteRunConfig(sessionId, configId) {
      await ideApi.deleteRunConfig(sessionId, configId);
      set((d) => {
        d.runConfigs = d.runConfigs.filter((item) => item.id !== configId);
        if (d.selectedConfigId === configId) d.selectedConfigId = d.runConfigs[0]?.id ?? null;
      });
    },
    async startRunConfig(sessionId, configId, opts) {
      const raw = await ideApi.startRunConfig(sessionId, configId, opts);
      const nameByConfig = new Map(get().runConfigs.map((c) => [c.id, c.name]));
      const mode: 'run' | 'debug' = opts?.mode === 'debug' ? 'debug' : 'run';
      const started = extractNormalizedRuns(raw, configId, mode, nameByConfig);
      const first: ActiveRun = started[0] ?? { runId: configId, configId, name: nameByConfig.get(configId) ?? configId, mode, status: 'RUNNING' };
      set((d) => {
        for (const run of started) {
          const idx = d.activeRuns.findIndex((item) => item.runId === run.runId || item.configId === run.configId);
          if (idx >= 0) d.activeRuns[idx] = run; else d.activeRuns.unshift(run);
          if (run.debugId) d.activeDebugId = run.debugId;
        }
        d.bottomDockOpen = true;
        d.bottomDockTab = first.mode === 'debug' ? 'debug' : 'run';
      });
      return first;
    },
    async stopRunConfig(sessionId, configId) {
      const stopped = await ideApi.stopRunConfig(sessionId, configId);
      const stoppedIds = new Set(stopped.map((r) => r.configId));
      stoppedIds.add(configId);
      set((d) => {
        d.activeRuns = d.activeRuns.filter((item) => !stoppedIds.has(item.configId));
      });
    },
    selectRunConfig(configId) { set((d) => { d.selectedConfigId = configId; }); },
    async syncActiveDebugBreakpoints(sessionId, path) {
      const debugId = get().activeDebugId;
      if (!debugId) return;
      for (const filePath of path ? [normalizePath(path)] : Object.keys(get().breakpoints)) {
        try {
          const synced = await ideApi.syncBreakpoints(sessionId, debugId, filePath, get().breakpoints[filePath] ?? []);
          set((d) => { if (synced.length > 0) d.breakpoints[filePath] = synced; });
        } catch (error) { void error; }
      }
    },
    async launchDebugSession(sessionId, payload) {
      const session = await ideApi.launchDebug(sessionId, payload);
      get().applyDebugSession(session);
      await get().syncActiveDebugBreakpoints(sessionId);
      return session;
    },
    async attachDebugSession(sessionId, payload) {
      const session = await ideApi.attachDebug(sessionId, payload);
      get().applyDebugSession(session);
      await get().syncActiveDebugBreakpoints(sessionId);
      return session;
    },
    async controlDebugSession(sessionId, action) {
      const debugId = get().activeDebugId;
      if (!debugId) return;
      const next = await ideApi.debugAction(sessionId, debugId, action);
      if (action === 'terminate') {
        set((d) => { d.activeDebugId = null; d.pausedLocation = null; d.frames = []; d.variablesByRef = {}; });
        return;
      }
      if (next) get().applyDebugSession(next);
    },
    applyDebugSession(session) {
      set((d) => {
        if (!session?.id) { d.pausedLocation = null; return; }
        const idx = d.debugSessions.findIndex((item) => item.id === session.id);
        if (idx >= 0) d.debugSessions[idx] = session; else d.debugSessions.unshift(session);
        d.activeDebugId = session.id;
        if (session.pausedPath && session.pausedLine) {
          d.pausedLocation = { path: normalizePath(session.pausedPath), line: session.pausedLine, frameId: session.pausedFrameId ?? 0, threadId: session.threadId ?? 0 };
          d.bottomDockOpen = true;
          d.bottomDockTab = 'debug';
        } else if (session.status !== 'paused') d.pausedLocation = null;
      });
    },
    setPausedLocation(loc) { set((d) => { d.pausedLocation = loc ? { ...loc, path: normalizePath(loc.path) } : null; }); },
    setFrames(frames) { set((d) => { d.frames = frames; }); },
    setVariables(refKey, vars) { set((d) => { d.variablesByRef[refKey] = vars; }); },
    addWatch(expression) {
      const trimmed = expression.trim();
      if (!trimmed) return;
      set((d) => { if (!d.watches.some((item) => item.expression === trimmed)) d.watches.push({ id: `watch-${Date.now()}-${d.watches.length}`, expression: trimmed }); });
    },
    removeWatch(id) { set((d) => { d.watches = d.watches.filter((item) => item.id !== id); }); },
    async evaluateWatches(sessionId, frameId) {
      const debugId = get().activeDebugId;
      if (!debugId) return [];
      const results: DebugEvaluateResult[] = [];
      for (const watch of get().watches) {
        try {
          const evaluated = await ideApi.debugEvaluate(sessionId, debugId, frameId, watch.expression);
          results.push(evaluated);
          set((d) => { const target = d.watches.find((item) => item.id === watch.id); if (target) Object.assign(target, { result: evaluated.result, type: evaluated.type, error: evaluated.error }); });
        } catch (error) {
          const msg = errorInfo(error).message || '求值失败';
          results.push({ expression: watch.expression, result: '', error: msg });
          set((d) => { const target = d.watches.find((item) => item.id === watch.id); if (target) target.error = msg; });
        }
      }
      return results;
    },
    async fetchDebugAiSnapshot(sessionId, frameId) {
      const debugId = get().activeDebugId;
      if (!debugId) return null;
      const snapshot = await ideApi.debugAiSnapshot(sessionId, debugId, frameId);
      set((d) => { d.lastAiSnapshot = snapshot; });
      return snapshot;
    },
    async analyzeStacktrace(sessionId, text) {
      const analysis = await ideApi.analyzeStacktrace(sessionId, text);
      set((d) => { d.stacktraceAnalysis = analysis; d.bottomDockOpen = true; d.bottomDockTab = 'stacktrace'; });
      return analysis;
    },
    setKeymap(keymap) { const saved = writeIdeKeymap(keymap, localStore); set((d) => { d.keymap = saved; }); },
    setBottomDock(open, tab) { set((d) => { d.bottomDockOpen = open; if (tab) d.bottomDockTab = tab; }); },
    setLeftSidebarTab(tab) { set((d) => { d.leftSidebarTab = tab; }); },
    setSearchModal(modal) { set((d) => { d.searchModal = modal; }); },
    setReferencesResult(result) { set((d) => { d.referencesResult = result; }); },
    setNotice(notice) { set((d) => { d.notice = notice; }); },
    resetIdeState() { openRequestSeq.clear(); set((d) => { Object.assign(d, initialBaseState()); }); }
  }))
);

const selectSelf = <T,>(state: IdeState) => state as unknown as T;
export const useIdeStore = Object.assign(
  <T = IdeState>(selector: (state: IdeState) => T = selectSelf): T =>
    useSyncExternalStore(ideStoreApi.subscribe, () => selector(ideStoreApi.getState()), () => selector(ideStoreApi.getState())),
  ideStoreApi
) as UseBoundStore<StoreApi<IdeState>>;
