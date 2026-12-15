import { useSyncExternalStore } from 'react';
import { createStore, type StoreApi } from 'zustand/vanilla';
import type { UseBoundStore } from 'zustand';
import { immer } from 'zustand/middleware/immer';
import { api, ApiError } from '../../api.js';
import { normalizePath } from '../diff.js';
import { errorInfo } from '../errors.js';
import {
  extractNormalizedRuns, ideApi,
  type ActiveRun, type BreakpointSpec, type DebugAiSnapshot, type DebugAttachPayload,
  type DebugControlAction, type DebugEvaluateResult, type DebugFrame, type DebugLaunchPayload,
  type DebugSession, type DebugVariable, type DefinitionLocation, type DefinitionsResponse,
  type IdeDiagnostic, type OutlineSymbol, type ReferencesResponse, type RunConfig,
  type RunConfigInput, type StacktraceAnalysis
} from './ide-api.js';
import { writeIdeKeymap, type IdeKeymapScheme } from './ide-keymap.js';
import type { IdeFileViewMode } from '../../components/ide/ide-file-types.js';
import {
  applyLoadedFileToTab, clampPos, cleanWsKey, createInitialIdeState, fileTitle, groupDiagnostics, ideLocalStore,
  mutateToggleBreakpoint, mutateUpdateBreakpoint, pruneDeletedPaths, pushClosedTab, pushNavEntry, pushRecent,
  readBreakpoints, readRecent, readSavedTabs, reconstructOriginalFromPatch, remapRenamedPaths,
  writeBreakpoints, writeRecent, writeSavedTabs,
  type IdeBottomDockTab, type IdeDiffMode, type IdeLeftSidebarTab, type IdeNotice, type IdeRunCommandKind,
  type IdeSearchModalKind, type IdeTab, type OpenFileOpts, type PausedLocation,
  type StartRunOpts, type SymbolQuery, type ToggleBpOpts
} from './ide-persistence.js';

export { reconstructOriginalFromPatch };
export type { IdeBottomDockTab, IdeDiffMode, IdeFileViewMode, IdeNotice, IdeRunCommandKind, IdeSearchModalKind, IdeTab, PausedLocation };

export type IdeState = ReturnType<typeof createInitialIdeState> & {
  setWorkspace: (workspace: string) => void;
  openFile: (sessionId: string | null, workspace: string, path: string, opts?: OpenFileOpts) => Promise<void>;
  restoreSavedTabs: (sessionId: string | null, workspace: string) => Promise<boolean>;
  closeTab: (path: string, opts?: { force?: boolean }) => boolean;
  reopenLastClosedTab: (sessionId: string | null, workspace: string) => Promise<void>;
  closeOtherTabs: (keepPath: string) => void;
  closeTabsToRight: (fromPath: string) => void;
  closeAllTabs: () => void;
  reorderTab: (fromPath: string, toPath: string) => void;
  renameOpenTab: (fromPath: string, toPath: string) => void;
  closeDeletedPaths: (targetPath: string) => void;
  setActiveTab: (path: string) => void;
  setTabDiffMode: (path: string, mode: IdeDiffMode) => void;
  setTabViewMode: (path: string, mode: IdeFileViewMode) => void;
  setTabBaseContent: (path: string, baseContent: string) => void;
  markTabExternalChange: (path: string, changed: boolean) => void;
  markPilotReviewPaths: (paths: string[]) => void;
  clearPilotReviewPath: (path: string) => void;
  updateTabDraft: (path: string, content: string) => void;
  updateTabCursor: (path: string, line: number, col: number) => void;
  revealTabLine: (path: string, line: number, col?: number) => void;
  navigateBack: (sessionId: string | null, workspace: string) => Promise<void>;
  navigateForward: (sessionId: string | null, workspace: string) => Promise<void>;
  requestLocateInTree: (path?: string) => void;
  triggerRunCommand: (kind: IdeRunCommandKind) => void;
  saveActiveTab: (sessionId: string | null, workspace: string, targetPath?: string, opts?: { force?: boolean }) => Promise<boolean>;
  toggleBreakpoint: (path: string, line: number, opts?: ToggleBpOpts) => void;
  updateBreakpoint: (path: string, line: number, patch: Partial<Omit<BreakpointSpec, 'path' | 'line'>>, sessionId?: string | null) => void;
  clearBreakpoints: (path?: string, sessionId?: string | null) => void;
  loadDiagnostics: (sessionId: string, path?: string) => Promise<IdeDiagnostic[]>;
  setFileDiagnostics: (path: string, items: IdeDiagnostic[]) => void;
  setAutoRestartConfigId: (configId: string | null) => void;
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
  setLeftSidebarCollapsed: (collapsed: boolean) => void;
  setSearchModal: (modal: IdeSearchModalKind | null) => void;
  setReferencesResult: (result: ReferencesResponse | null) => void;
  setDefinitionsResult: (result: DefinitionsResponse | null) => void;
  setNotice: (notice: IdeNotice | null) => void;
  resetIdeState: () => void;
};

const openRequestSeq = new Map<string, number>();
let workspaceEpoch = 0; // 切工作区后旧工作区在途的打开/保存回包一律丢弃，避免串写
const findTab = (tabs: IdeTab[], path: string) => tabs.find((item) => item.path === path);
const persistTabs = (s: Pick<IdeState, 'workspaceKey' | 'tabs' | 'activeTabPath'>) =>
  writeSavedTabs(s.workspaceKey, s.tabs.map((t) => t.path), s.activeTabPath);

const ideStoreApi = createStore<IdeState>()(
  immer((set, get) => ({
    ...createInitialIdeState(),

    setWorkspace(workspace) {
      const nextKey = cleanWsKey(workspace);
      if (get().workspaceKey === nextKey) return;
      // 标签按工作区持久化（切回由 restoreSavedTabs 恢复），但旧仓库标签/诊断必须清空，否则 Cmd+S 会串写到新仓库同名路径。
      workspaceEpoch += 1;
      set((d) => Object.assign(d, {
        workspaceKey: nextKey,
        tabs: [], activeTabPath: null, recentlyClosedTabs: [], pilotReviewPaths: [], navHistory: [], navIndex: -1,
        breakpoints: readBreakpoints(nextKey), recentFiles: readRecent(nextKey),
        diagnostics: [], diagnosticsByFile: {}, diagnosticsLoading: false, diagnosticsError: '',
        outlineByFile: {}, referencesResult: null, definitionsResult: null, searchModal: null, treeLocateRequest: null
      }));
    },

    async openFile(sessionId, workspace, path, opts) {
      const cleanPath = normalizePath(path);
      if (!cleanPath) return;
      if (workspace) get().setWorkspace(workspace);
      const prevState = get();
      const prevActive = prevState.activeTabPath ? findTab(prevState.tabs, prevState.activeTabPath) : null;
      const existing = findTab(prevState.tabs, cleanPath);
      const targetLine = clampPos(opts?.line ?? existing?.cursorLine);
      const targetCol = clampPos(opts?.column ?? existing?.cursorCol);
      const nextRecent = pushRecent(prevState.recentFiles, cleanPath);
      writeRecent(prevState.workspaceKey, nextRecent);

      const recordNavigation = (d: IdeState) => {
        if (opts?.skipNavHistory) return;
        let hist = d.navHistory;
        let idx = d.navIndex;
        if (prevActive && (prevActive.path !== cleanPath || opts?.line != null)) {
          const seeded = pushNavEntry(hist, idx, { path: prevActive.path, line: prevActive.cursorLine, column: prevActive.cursorCol });
          hist = seeded.history;
          idx = seeded.index;
        }
        const pushed = pushNavEntry(hist, idx, { path: cleanPath, line: targetLine, column: targetCol });
        d.navHistory = pushed.history;
        d.navIndex = pushed.index;
      };

      if (existing && !opts?.reload && !existing.error) {
        set((d) => {
          d.activeTabPath = cleanPath;
          d.recentFiles = nextRecent;
          recordNavigation(d);
          const t = findTab(d.tabs, cleanPath);
          if (!t) return;
          if (opts?.diffMode) t.diffMode = opts.diffMode;
          if (opts?.viewMode) t.viewMode = opts.viewMode;
          if (opts?.line != null && Number.isFinite(opts.line)) {
            t.cursorLine = clampPos(opts.line);
            t.cursorCol = clampPos(opts.column);
            if (t.viewMode === 'preview' && !t.readOnly) t.viewMode = 'split';
            t.revealNonce += 1;
          }
        });
        persistTabs(get());
        return;
      }
      const seq = (openRequestSeq.get(cleanPath) ?? 0) + 1;
      const epoch = workspaceEpoch;
      openRequestSeq.set(cleanPath, seq);
      set((d) => {
        d.activeTabPath = cleanPath;
        d.recentFiles = nextRecent;
        recordNavigation(d);
        const found = findTab(d.tabs, cleanPath);
        if (found) {
          found.loading = true; found.error = '';
          if (opts?.diffMode) found.diffMode = opts.diffMode;
          if (opts?.viewMode) found.viewMode = opts.viewMode;
        } else {
          d.tabs.push({
            path: cleanPath, title: fileTitle(cleanPath), content: '', savedContent: '', baseContent: null,
            sha256: '', dirty: false, loading: true, saving: false, error: '', diffMode: opts?.diffMode ?? 'code',
            viewMode: opts?.viewMode, cursorLine: targetLine, cursorCol: targetCol, revealNonce: opts?.line != null ? 1 : 0
          });
        }
      });
      persistTabs(get());
      try {
        const res = sessionId ? await api.file(sessionId, cleanPath) : await api.workspaceFile(workspace, cleanPath);
        if (epoch !== workspaceEpoch || openRequestSeq.get(cleanPath) !== seq) return;
        const isText = (res?.kind ?? (res?.binary ? 'binary' : 'text')) === 'text';
        set((d) => { const t = findTab(d.tabs, cleanPath); if (t) applyLoadedFileToTab(t, res, { ...opts, preserveViewMode: Boolean(opts?.reload) }); });
        if (sessionId && isText && !res?.binary && !res?.truncated) {
          try {
            const patch = await api.fileDiff(sessionId, cleanPath);
            if (epoch !== workspaceEpoch || openRequestSeq.get(cleanPath) !== seq) return;
            const orig = reconstructOriginalFromPatch(res?.content ?? '', patch?.diff, patch?.status);
            if (orig !== null) set((d) => { const t = findTab(d.tabs, cleanPath); if (t) t.baseContent = orig; });
          } catch (error) { void error; }
        }
      } catch (error) {
        if (epoch !== workspaceEpoch || openRequestSeq.get(cleanPath) !== seq) return;
        const msg = errorInfo(error).message || '无法加载文件内容';
        set((d) => { const t = findTab(d.tabs, cleanPath); if (t) { t.loading = false; t.error = msg; } });
      }
    },

    async restoreSavedTabs(sessionId, workspace) {
      if (workspace) get().setWorkspace(workspace);
      if (get().tabs.length > 0) return false;
      const saved = readSavedTabs(get().workspaceKey);
      if (saved.paths.length === 0 || (!sessionId && !workspace)) return false;
      const epoch = workspaceEpoch;
      for (const tabPath of saved.paths) {
        if (epoch !== workspaceEpoch) return false; // 途中切工作区就中止，否则下一轮 openFile 会把 IDE 拽回旧仓库
        await get().openFile(sessionId, workspace, tabPath, { skipNavHistory: true });
      }
      if (epoch === workspaceEpoch && saved.active && findTab(get().tabs, saved.active)) {
        get().setActiveTab(saved.active);
      }
      return get().tabs.length > 0;
    },

    closeTab(path, opts) {
      const cleanPath = normalizePath(path);
      const target = findTab(get().tabs, cleanPath);
      if (!target || (target.dirty && !opts?.force)) return false;
      openRequestSeq.set(cleanPath, (openRequestSeq.get(cleanPath) ?? 0) + 1);
      set((d) => {
        const idx = d.tabs.findIndex((item) => item.path === cleanPath);
        if (idx < 0) return;
        d.tabs.splice(idx, 1);
        d.recentlyClosedTabs = pushClosedTab(d.recentlyClosedTabs, cleanPath);
        if (d.activeTabPath === cleanPath) d.activeTabPath = (d.tabs[idx] ?? d.tabs[idx - 1])?.path ?? null;
      });
      persistTabs(get());
      return true;
    },
    async reopenLastClosedTab(sessionId, workspace) {
      let target: string | null = null;
      set((d) => {
        while (d.recentlyClosedTabs.length > 0) {
          const candidate = d.recentlyClosedTabs.shift()!;
          if (!findTab(d.tabs, candidate)) { target = candidate; break; }
        }
      });
      if (target) await get().openFile(sessionId, workspace, target);
    },
    closeOtherTabs(keepPath) {
      const clean = normalizePath(keepPath);
      set((d) => {
        for (const t of d.tabs) if (t.path !== clean && !t.dirty) d.recentlyClosedTabs = pushClosedTab(d.recentlyClosedTabs, t.path);
        d.tabs = d.tabs.filter((t) => t.path === clean || t.dirty);
        if (!d.tabs.some((t) => t.path === d.activeTabPath)) d.activeTabPath = d.tabs[0]?.path ?? null;
      });
      persistTabs(get());
    },
    closeTabsToRight(fromPath) {
      const clean = normalizePath(fromPath);
      set((d) => {
        const idx = d.tabs.findIndex((t) => t.path === clean);
        if (idx < 0) return;
        for (let i = idx + 1; i < d.tabs.length; i += 1) if (!d.tabs[i].dirty) d.recentlyClosedTabs = pushClosedTab(d.recentlyClosedTabs, d.tabs[i].path);
        d.tabs = d.tabs.filter((t, i) => i <= idx || t.dirty);
        if (!d.tabs.some((t) => t.path === d.activeTabPath)) d.activeTabPath = d.tabs[Math.min(idx, d.tabs.length - 1)]?.path ?? null;
      });
      persistTabs(get());
    },
    closeAllTabs() {
      set((d) => {
        for (const t of d.tabs) if (!t.dirty) d.recentlyClosedTabs = pushClosedTab(d.recentlyClosedTabs, t.path);
        d.tabs = d.tabs.filter((t) => t.dirty);
        d.activeTabPath = d.tabs[0]?.path ?? null;
      });
      persistTabs(get());
    },
    reorderTab(fromPath, toPath) {
      const fromClean = normalizePath(fromPath), toClean = normalizePath(toPath);
      if (!fromClean || !toClean || fromClean === toClean) return;
      set((d) => {
        const fi = d.tabs.findIndex((t) => t.path === fromClean), ti = d.tabs.findIndex((t) => t.path === toClean);
        if (fi >= 0 && ti >= 0 && fi !== ti) d.tabs.splice(ti, 0, d.tabs.splice(fi, 1)[0]);
      });
      persistTabs(get());
    },
    renameOpenTab(fromPath, toPath) {
      const fromClean = normalizePath(fromPath), toClean = normalizePath(toPath);
      if (!fromClean || !toClean || fromClean === toClean) return;
      set((d) => { remapRenamedPaths(d, fromClean, toClean); });
      writeRecent(get().workspaceKey, get().recentFiles);
      persistTabs(get());
    },
    closeDeletedPaths(targetPath) {
      const clean = normalizePath(targetPath);
      if (!clean) return;
      set((d) => { pruneDeletedPaths(d, clean); });
      writeRecent(get().workspaceKey, get().recentFiles);
      persistTabs(get());
    },
    setActiveTab(path) {
      const cleanPath = normalizePath(path);
      const target = findTab(get().tabs, cleanPath);
      if (!target) return;
      const nextRecent = pushRecent(get().recentFiles, cleanPath);
      writeRecent(get().workspaceKey, nextRecent);
      set((d) => {
        d.activeTabPath = cleanPath; d.recentFiles = nextRecent;
        const pushed = pushNavEntry(d.navHistory, d.navIndex, { path: cleanPath, line: target.cursorLine, column: target.cursorCol });
        d.navHistory = pushed.history; d.navIndex = pushed.index;
      });
      persistTabs(get());
    },
    setTabDiffMode(path, mode) { set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) t.diffMode = mode; }); },
    setTabViewMode(path, mode) { set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) { t.viewMode = mode; t.diffMode = 'code'; } }); },
    setTabBaseContent(path, baseContent) { set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) t.baseContent = baseContent; }); },
    markTabExternalChange(path, changed) { set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) { t.externalChanged = changed; if (!changed) t.conflict = false; } }); },
    markPilotReviewPaths(paths) {
      const clean = paths.map(normalizePath).filter(Boolean);
      if (clean.length > 0) set((d) => { d.pilotReviewPaths = [...new Set([...d.pilotReviewPaths, ...clean])]; });
    },
    clearPilotReviewPath(path) { const clean = normalizePath(path); if (clean) set((d) => { d.pilotReviewPaths = d.pilotReviewPaths.filter((p) => p !== clean); }); },
    setFileDiagnostics(path, items) {
      const clean = normalizePath(path);
      if (!clean) return;
      set((d) => {
        d.diagnosticsByFile[clean] = items;
        const others = d.diagnostics.filter((item) => normalizePath(item.path) !== clean);
        d.diagnostics = [...items, ...others];
      });
    },
    setAutoRestartConfigId(configId) { set((d) => { d.autoRestartConfigId = configId; }); },
    updateTabDraft(path, content) {
      set((d) => {
        const t = findTab(d.tabs, normalizePath(path));
        if (!t || t.readOnly) return;
        t.content = content; t.dirty = content !== t.savedContent;
        if (t.error) t.error = '';
      });
    },
    updateTabCursor(path, line, col) { set((d) => { const t = findTab(d.tabs, normalizePath(path)); if (t) { t.cursorLine = clampPos(line); t.cursorCol = clampPos(col); } }); },
    revealTabLine(path, line, col = 1) {
      const clean = normalizePath(path);
      const nextLine = clampPos(line);
      const nextCol = clampPos(col);
      set((d) => {
        const t = findTab(d.tabs, clean);
        if (!t) return;
        if (t.viewMode === 'preview' && !t.readOnly) t.viewMode = 'split';
        t.diffMode = 'code';
        t.cursorLine = nextLine; t.cursorCol = nextCol; t.revealNonce += 1;
        const pushed = pushNavEntry(d.navHistory, d.navIndex, { path: clean, line: nextLine, column: nextCol });
        d.navHistory = pushed.history; d.navIndex = pushed.index;
      });
    },
    async navigateBack(sessionId, workspace) {
      const { navIndex, navHistory } = get();
      const entry = navIndex > 0 ? navHistory[navIndex - 1] : null;
      if (!entry) return;
      set((d) => { d.navIndex = navIndex - 1; });
      await get().openFile(sessionId, workspace, entry.path, { line: entry.line, column: entry.column, skipNavHistory: true });
    },
    async navigateForward(sessionId, workspace) {
      const { navIndex, navHistory } = get();
      const entry = navIndex >= 0 && navIndex < navHistory.length - 1 ? navHistory[navIndex + 1] : null;
      if (!entry) return;
      set((d) => { d.navIndex = navIndex + 1; });
      await get().openFile(sessionId, workspace, entry.path, { line: entry.line, column: entry.column, skipNavHistory: true });
    },
    requestLocateInTree(path) {
      const target = normalizePath(path ?? get().activeTabPath ?? '');
      if (target) set((d) => { d.leftSidebarTab = 'files'; d.treeLocateRequest = { path: target, nonce: (d.treeLocateRequest?.nonce ?? 0) + 1 }; });
    },
    triggerRunCommand(kind) { set((d) => { d.runCommandRequest = { kind, nonce: (d.runCommandRequest?.nonce ?? 0) + 1 }; }); },
    async saveActiveTab(sessionId, workspace, targetPath, opts) {
      if (workspace && cleanWsKey(workspace) !== get().workspaceKey) return false;
      const path = normalizePath(targetPath ?? get().activeTabPath ?? '');
      const tab = findTab(get().tabs, path);
      if (!tab || tab.readOnly || tab.loading || tab.saving) return false;
      const snapshot = tab.content;
      const epoch = workspaceEpoch;
      set((d) => { const t = findTab(d.tabs, path); if (t) { t.saving = true; t.error = ''; } });
      try {
        const expectedHash = opts?.force ? undefined : (tab.sha256 || undefined);
        const saved = await api.saveFile(sessionId, workspace, path, snapshot, expectedHash);
        if (epoch !== workspaceEpoch) return false;
        set((d) => {
          const t = findTab(d.tabs, path);
          if (!t) return;
          t.saving = false; t.savedContent = snapshot; t.conflict = false; t.externalChanged = false;
          if (saved?.sha256) t.sha256 = saved.sha256;
          t.dirty = t.content !== snapshot;
          d.notice = { tone: 'ok', text: `已保存 ${t.title}` };
        });
        return true;
      } catch (error) {
        if (epoch !== workspaceEpoch) return false;
        const conflict = (error instanceof ApiError && error.status === 409) || errorInfo(error).status === 409;
        const msg = conflict ? '文件已在外部被修改，请刷新后再保存或切换 Diff 对比差异。' : errorInfo(error).message || '保存失败，请稍后重试。';
        set((d) => {
          const t = findTab(d.tabs, path);
          if (t) { t.saving = false; t.error = msg; if (conflict) { t.conflict = true; t.externalChanged = true; } }
          d.notice = { tone: 'danger', text: msg };
        });
        return false;
      }
    },

    toggleBreakpoint(path, line, opts) {
      const cleanPath = normalizePath(path);
      if (!cleanPath) return;
      set((d) => { mutateToggleBreakpoint(d.breakpoints, cleanPath, clampPos(line), opts); });
      writeBreakpoints(get().workspaceKey, get().breakpoints);
      if (opts?.sessionId && get().activeDebugId) void get().syncActiveDebugBreakpoints(opts.sessionId, cleanPath);
    },
    updateBreakpoint(path, line, patch, sessionId) {
      const cleanPath = normalizePath(path);
      if (!cleanPath) return;
      set((d) => { mutateUpdateBreakpoint(d.breakpoints, cleanPath, clampPos(line), patch); });
      writeBreakpoints(get().workspaceKey, get().breakpoints);
      if (sessionId && get().activeDebugId) void get().syncActiveDebugBreakpoints(sessionId, cleanPath);
    },
    clearBreakpoints(path, sessionId) {
      const cleanPath = path ? normalizePath(path) : '';
      set((d) => { if (cleanPath) delete d.breakpoints[cleanPath]; else d.breakpoints = {}; });
      writeBreakpoints(get().workspaceKey, get().breakpoints);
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
      const sourceTab = findTab(get().tabs, normalizePath(params.path));
      const query = params.content !== undefined ? params : (sourceTab?.dirty ? { ...params, content: sourceTab.content } : params);
      const locations = await ideApi.definition(sessionId, query);
      if (locations.length === 1) {
        set((d) => { d.definitionsResult = null; });
        await get().openFile(sessionId, workspace, locations[0].path, { line: locations[0].line, column: locations[0].column });
      } else if (locations.length > 1) {
        set((d) => { d.definitionsResult = { symbol: params.symbol || locations[0].symbol || '', locations }; d.searchModal = 'definitions'; });
      } else {
        set((d) => { d.definitionsResult = null; d.notice = { tone: 'info', text: `未找到 ${params.symbol || '当前符号'} 的定义位置` }; });
      }
      return locations;
    },
    async findReferences(sessionId, params) {
      const sourceTab = findTab(get().tabs, normalizePath(params.path));
      const query = params.content !== undefined ? params : (sourceTab?.dirty ? { ...params, content: sourceTab.content } : params);
      const result = await ideApi.references(sessionId, query);
      set((d) => { d.referencesResult = result; d.searchModal = 'references'; });
      return result;
    },
    async loadRunConfigs(sessionId) {
      const { configs, activeRuns } = await ideApi.listRunConfigs(sessionId);
      set((d) => { d.runConfigs = configs; d.activeRuns = activeRuns; if (!d.selectedConfigId && configs[0]) d.selectedConfigId = configs[0].id; });
    },
    async saveRunConfig(sessionId, config) {
      const saved = await ideApi.saveRunConfig(sessionId, config);
      set((d) => { const idx = d.runConfigs.findIndex((i) => i.id === saved.id); if (idx >= 0) d.runConfigs[idx] = saved; else d.runConfigs.push(saved); d.selectedConfigId = saved.id; });
      return saved;
    },
    async deleteRunConfig(sessionId, configId) {
      await ideApi.deleteRunConfig(sessionId, configId);
      set((d) => { d.runConfigs = d.runConfigs.filter((i) => i.id !== configId); if (d.selectedConfigId === configId) d.selectedConfigId = d.runConfigs[0]?.id ?? null; });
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
      const stoppedIds = new Set([...stopped.map((r) => r.configId), configId]);
      set((d) => { d.activeRuns = d.activeRuns.filter((item) => !stoppedIds.has(item.configId)); });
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
      get().applyDebugSession(session); await get().syncActiveDebugBreakpoints(sessionId); return session;
    },
    async attachDebugSession(sessionId, payload) {
      const session = await ideApi.attachDebug(sessionId, payload);
      get().applyDebugSession(session); await get().syncActiveDebugBreakpoints(sessionId); return session;
    },
    async controlDebugSession(sessionId, action) {
      const debugId = get().activeDebugId;
      if (!debugId) return;
      const next = await ideApi.debugAction(sessionId, debugId, action);
      if (action === 'terminate') { set((d) => { d.activeDebugId = null; d.pausedLocation = null; d.frames = []; d.variablesByRef = {}; }); return; }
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
          d.bottomDockOpen = true; d.bottomDockTab = 'debug';
        } else if (session.status !== 'paused') d.pausedLocation = null;
      });
    },
    setPausedLocation(loc) { set((d) => { d.pausedLocation = loc ? { ...loc, path: normalizePath(loc.path) } : null; }); },
    setFrames(frames) { set((d) => { d.frames = frames; }); },
    setVariables(refKey, vars) { set((d) => { d.variablesByRef[refKey] = vars; }); },
    addWatch(expression) {
      const trimmed = expression.trim();
      if (trimmed) set((d) => { if (!d.watches.some((item) => item.expression === trimmed)) d.watches.push({ id: `watch-${Date.now()}-${d.watches.length}`, expression: trimmed }); });
    },
    removeWatch(id) { set((d) => { d.watches = d.watches.filter((item) => item.id !== id); }); },
    async evaluateWatches(sessionId, frameId) {
      const debugId = get().activeDebugId;
      if (!debugId) return [];
      const results: DebugEvaluateResult[] = [];
      for (const watch of get().watches) {
        try {
          const ev = await ideApi.debugEvaluate(sessionId, debugId, frameId, watch.expression);
          results.push(ev);
          set((d) => { const t = d.watches.find((item) => item.id === watch.id); if (t) Object.assign(t, { result: ev.result, type: ev.type, error: ev.error }); });
        } catch (error) {
          const msg = errorInfo(error).message || '求值失败';
          results.push({ expression: watch.expression, result: '', error: msg });
          set((d) => { const t = d.watches.find((item) => item.id === watch.id); if (t) t.error = msg; });
        }
      }
      return results;
    },
    async fetchDebugAiSnapshot(sessionId, frameId) {
      const debugId = get().activeDebugId;
      if (!debugId) return null;
      const s = await ideApi.debugAiSnapshot(sessionId, debugId, frameId);
      set((d) => { d.lastAiSnapshot = s; }); return s;
    },
    async analyzeStacktrace(sessionId, text) {
      const a = await ideApi.analyzeStacktrace(sessionId, text);
      set((d) => { d.stacktraceAnalysis = a; d.bottomDockOpen = true; d.bottomDockTab = 'stacktrace'; }); return a;
    },
    setKeymap(keymap) { const saved = writeIdeKeymap(keymap, ideLocalStore); set((d) => { d.keymap = saved; }); },
    setBottomDock(open, tab) { set((d) => { d.bottomDockOpen = open; if (tab) d.bottomDockTab = tab; }); },
    setLeftSidebarTab(tab) { set((d) => { d.leftSidebarTab = tab; }); },
    setLeftSidebarCollapsed(collapsed) { set((d) => { d.leftSidebarCollapsed = collapsed; }); },
    setSearchModal(modal) { set((d) => { d.searchModal = modal; }); },
    setReferencesResult(result) { set((d) => { d.referencesResult = result; }); },
    setDefinitionsResult(result) { set((d) => { d.definitionsResult = result; }); },
    setNotice(notice) { set((d) => { d.notice = notice; }); },
    resetIdeState() { openRequestSeq.clear(); set((d) => { Object.assign(d, createInitialIdeState()); }); }
  }))
);

const selectSelf = <T,>(state: IdeState) => state as unknown as T;
export const useIdeStore = Object.assign(
  <T = IdeState>(selector: (state: IdeState) => T = selectSelf): T =>
    useSyncExternalStore(ideStoreApi.subscribe, () => selector(ideStoreApi.getState()), () => selector(ideStoreApi.getState())),
  ideStoreApi
) as UseBoundStore<StoreApi<IdeState>>;
