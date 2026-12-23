import { useSyncExternalStore } from 'react';
import { createStore, type StoreApi } from 'zustand/vanilla';
import type { UseBoundStore } from 'zustand';
import { immer } from 'zustand/middleware/immer';
import { api, ApiError } from '../../api.js';
import { normalizePath } from '../diff.js';
import { errorInfo } from '../errors.js';
import type {
  ActiveRun, BreakpointSpec, DebugAiSnapshot, DebugAttachPayload,
  DebugControlAction, DebugEvaluateResult, DebugFrame, DebugLaunchPayload,
  DebugSession, DebugVariable, DefinitionLocation, DefinitionsResponse,
  IdeDiagnostic, OutlineSymbol, ReferencesResponse, RunConfig,
  RunConfigInput, StacktraceAnalysis
} from './ide-api.js';
import { writeIdeKeymap, type IdeKeymapScheme } from './ide-keymap.js';
import type { IdeFileViewMode } from '../../components/ide/ide-file-types.js';
import {
  applyLoadedFileToTab, clampPos, cleanWsKey, createInitialIdeState, fileTitle, ideLocalStore,
  pruneDeletedPaths, pushClosedTab, pushNavEntry, pushRecent,
  readBreakpoints, readRecent, readSavedTabs, reconstructOriginalFromPatch, remapRenamedPaths,
  writeIdeAutoLocate, writeIdeAutoSave, writeIdeDocMarkerRules, writeIdeRenderDocComments, writeIdeWordWrap, writeRecent, writeSavedTabs,
  type IdeBottomDockTab, type IdeDiffMode, type IdeDocMarkerRule, type IdeLeftSidebarTab, type IdeNotice, type IdeRunCommandKind,
  type IdeSearchModalKind, type IdeTab, type OpenFileOpts, type PausedLocation,
  type StartRunOpts, type SymbolQuery, type ToggleBpOpts
} from './ide-persistence.js';
import { createIdeRuntimeActions } from './ide-store-runtime.js';

export { reconstructOriginalFromPatch };
export type { IdeBottomDockTab, IdeDiffMode, IdeFileViewMode, IdeNotice, IdeRunCommandKind, IdeSearchModalKind, IdeTab, PausedLocation };

export type IdeState = ReturnType<typeof createInitialIdeState> & {
  setIoContext: (sessionId: string | null, workspace: string) => void;
  setWorkspace: (workspace: string) => void;
  switchWorkspace: (workspace: string, prevCtx?: { sessionId: string | null; workspace: string }) => Promise<void>;
  openFile: (sessionId: string | null, workspace: string, path: string, opts?: OpenFileOpts) => Promise<void>;
  restoreSavedTabs: (sessionId: string | null, workspace: string) => Promise<boolean>;
  closeTab: (path: string, opts?: { force?: boolean }) => boolean;
  reopenLastClosedTab: (sessionId: string | null, workspace: string) => Promise<void>;
  closeOtherTabs: (keepPath: string) => void;
  closeTabsToRight: (fromPath: string) => void;
  closeUnmodifiedTabs: () => void;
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
  clearTreeLocateRequest: () => void;
  triggerRunCommand: (kind: IdeRunCommandKind) => void;
  saveActiveTab: (sessionId: string | null, workspace: string, targetPath?: string, opts?: { force?: boolean; silent?: boolean }) => Promise<boolean>;
  saveAllDirtyTabs: (sessionId: string | null, workspace: string, opts?: { silent?: boolean; onlyPath?: string }) => Promise<boolean>;
  toggleBreakpoint: (path: string, line: number, opts?: ToggleBpOpts) => void;
  toggleCurrentLineBreakpoint: (sessionId?: string | null) => boolean;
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
  setAutoSave: (enabled: boolean) => void;
  setAutoLocateInTree: (enabled: boolean) => void;
  setWordWrap: (enabled: boolean) => void;
  setRenderDocComments: (enabled: boolean) => void;
  setDocMarkerRules: (rules: readonly IdeDocMarkerRule[]) => void;
  setMarkerFilterTag: (tag: string) => void;
  openMarkersDock: (tag?: string) => void;
  setBottomDock: (open: boolean, tab?: IdeBottomDockTab) => void;
  setLeftSidebarTab: (tab: IdeLeftSidebarTab) => void;
  setLeftSidebarCollapsed: (collapsed: boolean) => void;
  toggleEditorMaximized: () => void;
  setSearchModal: (modal: IdeSearchModalKind | null) => void;
  openFindInFiles: (seed?: { query?: string; glob?: string }) => void;
  requestEditorReplace: () => void;
  setReferencesResult: (result: ReferencesResponse | null) => void;
  setDefinitionsResult: (result: DefinitionsResponse | null) => void;
  setNotice: (notice: IdeNotice | null) => void;
  resetIdeState: () => void;
};

const openRequestSeq = new Map<string, number>();
const pendingFollowUpSaves = new Set<string>();
const inFlightSaves = new Map<string, Promise<boolean>>();
let activeIoCtx: { sessionId: string | null; workspace: string } = { sessionId: null, workspace: '' };
let preMaximizeLayout: { leftCollapsed: boolean; bottomDockOpen: boolean } | null = null;
let workspaceEpoch = 0; // 切工作区后旧工作区在途的打开/保存回包一律丢弃，避免串写
const findTab = (tabs: IdeTab[], path: string) => tabs.find((item) => item.path === path);
const clearResolvedDangerNotice = (d: IdeState) => {
  if (d.notice?.tone === 'danger' && !d.tabs.some((t) => t.conflict || Boolean(t.error))) d.notice = null;
};
const persistTabs = (s: Pick<IdeState, 'workspaceKey' | 'tabs' | 'activeTabPath'>) =>
  writeSavedTabs(s.workspaceKey, s.tabs.map((t) => t.path), s.activeTabPath);

const ideStoreApi = createStore<IdeState>()(
  immer((set, get) => ({
    ...createInitialIdeState(),

    setIoContext(sessionId, workspace) { activeIoCtx = { sessionId, workspace: workspace || '' }; },
    setWorkspace(workspace) {
      const nextKey = cleanWsKey(workspace);
      if (get().workspaceKey === nextKey) return;
      // 标签按工作区持久化（切回由 restoreSavedTabs 恢复），但旧仓库标签/诊断必须清空，否则 Cmd+S 会串写到新仓库同名路径。
      workspaceEpoch += 1;
      pendingFollowUpSaves.clear();
      inFlightSaves.clear();
      set((d) => Object.assign(d, {
        workspaceKey: nextKey, tabs: [], activeTabPath: null, recentlyClosedTabs: [], pilotReviewPaths: [],
        recentlySelfSaved: {}, navHistory: [], navIndex: -1, breakpoints: readBreakpoints(nextKey),
        recentFiles: readRecent(nextKey), diagnostics: [], diagnosticsByFile: {}, diagnosticsLoading: false,
        diagnosticsError: '', outlineByFile: {}, referencesResult: null, definitionsResult: null,
        searchModal: null, treeLocateRequest: null, notice: null
      }));
    },
    async switchWorkspace(workspace, prevCtx) {
      const nextKey = cleanWsKey(workspace);
      if (!workspace || get().workspaceKey === nextKey) return;
      const ctx = prevCtx ?? activeIoCtx;
      if (get().tabs.some((t) => (t.dirty || t.saving) && !t.readOnly && !t.conflict) && (ctx.sessionId || ctx.workspace)) {
        await get().saveAllDirtyTabs(ctx.sessionId, ctx.workspace, { silent: true });
      }
      get().setWorkspace(workspace);
    },

    async openFile(sessionId, workspace, path, opts) {
      const cleanPath = normalizePath(path);
      if (!cleanPath) return;
      if (workspace) get().setWorkspace(workspace);
      activeIoCtx = { sessionId, workspace: workspace || activeIoCtx.workspace };
      const prevState = get();
      const prevActive = prevState.activeTabPath ? findTab(prevState.tabs, prevState.activeTabPath) : null;
      if (prevActive && prevActive.path !== cleanPath && prevState.autoSave && prevActive.dirty && !prevActive.readOnly && !prevActive.conflict) {
        void get().saveActiveTab(sessionId, workspace, prevActive.path, { silent: true });
      }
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
          hist = seeded.history; idx = seeded.index;
        }
        const pushed = pushNavEntry(hist, idx, { path: cleanPath, line: targetLine, column: targetCol });
        d.navHistory = pushed.history; d.navIndex = pushed.index;
      };

      if (existing && !opts?.reload && !existing.error) {
        set((d) => {
          d.activeTabPath = cleanPath; d.recentFiles = nextRecent; recordNavigation(d);
          const t = findTab(d.tabs, cleanPath);
          if (!t) return;
          if (opts?.diffMode) t.diffMode = opts.diffMode;
          if (opts?.viewMode) t.viewMode = opts.viewMode;
          if (opts?.line != null && Number.isFinite(opts.line)) {
            t.cursorLine = clampPos(opts.line); t.cursorCol = clampPos(opts.column);
            if (t.viewMode === 'preview' && !t.readOnly) t.viewMode = 'split';
            t.revealNonce += 1;
          }
        });
        persistTabs(get());
        return;
      }
      const seq = (openRequestSeq.get(cleanPath) ?? 0) + 1;
      const epoch = workspaceEpoch;
      const silentReload = Boolean(opts?.reload && opts?.silentReload && existing);
      openRequestSeq.set(cleanPath, seq);
      if (!silentReload) {
        set((d) => {
          d.activeTabPath = cleanPath; d.recentFiles = nextRecent; recordNavigation(d);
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
      }
      try {
        const res = sessionId ? await api.file(sessionId, cleanPath) : await api.workspaceFile(workspace, cleanPath);
        if (epoch !== workspaceEpoch || openRequestSeq.get(cleanPath) !== seq) return;
        const isText = (res?.kind ?? (res?.binary ? 'binary' : 'text')) === 'text';
        set((d) => {
          const t = findTab(d.tabs, cleanPath);
          if (!t) return;
          if (silentReload) {
            if (t.dirty) return;
            if (res?.sha256 && res.sha256 === t.sha256 && (res.content ?? '') === t.content) return;
          }
          applyLoadedFileToTab(t, res, { ...opts, preserveViewMode: Boolean(opts?.reload) });
          clearResolvedDangerNotice(d);
        });
        if (sessionId && isText && !res?.binary && !res?.truncated) {
          try {
            const patch = await api.fileDiff(sessionId, cleanPath);
            if (epoch !== workspaceEpoch || openRequestSeq.get(cleanPath) !== seq) return;
            const orig = reconstructOriginalFromPatch(res?.content ?? '', patch?.diff, patch?.status);
            if (orig !== null) set((d) => { const t = findTab(d.tabs, cleanPath); if (t) t.baseContent = orig; });
          } catch (error) { void error; }
        }
      } catch (error) {
        if (epoch !== workspaceEpoch || openRequestSeq.get(cleanPath) !== seq || silentReload) return;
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
        clearResolvedDangerNotice(d);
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
        clearResolvedDangerNotice(d);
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
        clearResolvedDangerNotice(d);
      });
      persistTabs(get());
    },
    closeUnmodifiedTabs() {
      set((d) => {
        for (const t of d.tabs) if (!t.dirty) d.recentlyClosedTabs = pushClosedTab(d.recentlyClosedTabs, t.path);
        d.tabs = d.tabs.filter((t) => t.dirty);
        if (!d.tabs.some((t) => t.path === d.activeTabPath)) d.activeTabPath = d.tabs[0]?.path ?? null;
        clearResolvedDangerNotice(d);
      });
      persistTabs(get());
    },
    closeAllTabs() {
      set((d) => {
        for (const t of d.tabs) if (!t.dirty) d.recentlyClosedTabs = pushClosedTab(d.recentlyClosedTabs, t.path);
        d.tabs = d.tabs.filter((t) => t.dirty);
        d.activeTabPath = d.tabs[0]?.path ?? null;
        clearResolvedDangerNotice(d);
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
      const prevState = get();
      const target = findTab(prevState.tabs, cleanPath);
      if (!target) return;
      if (prevState.activeTabPath && prevState.activeTabPath !== cleanPath && prevState.autoSave) {
        const prevTab = findTab(prevState.tabs, prevState.activeTabPath);
        if (prevTab && prevTab.dirty && !prevTab.readOnly && !prevTab.conflict && (activeIoCtx.sessionId || activeIoCtx.workspace)) {
          void get().saveActiveTab(activeIoCtx.sessionId, activeIoCtx.workspace, prevTab.path, { silent: true });
        }
      }
      const nextRecent = pushRecent(prevState.recentFiles, cleanPath);
      writeRecent(prevState.workspaceKey, nextRecent);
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
    markTabExternalChange(path, changed) {
      set((d) => {
        const t = findTab(d.tabs, normalizePath(path));
        if (!t) return;
        t.externalChanged = changed;
        if (!changed) { t.conflict = false; t.error = ''; clearResolvedDangerNotice(d); }
      });
    },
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
      if (target) set((d) => {
        d.leftSidebarCollapsed = false; d.editorMaximized = false; d.leftSidebarTab = 'files';
        d.treeLocateRequest = { path: target, nonce: (d.treeLocateRequest?.nonce ?? 0) + 1 };
      });
    },
    clearTreeLocateRequest() { set((d) => { d.treeLocateRequest = null; }); },
    triggerRunCommand(kind) { set((d) => { d.runCommandRequest = { kind, nonce: (d.runCommandRequest?.nonce ?? 0) + 1 }; }); },
    async saveActiveTab(sessionId, workspace, targetPath, opts) {
      if (workspace && cleanWsKey(workspace) !== get().workspaceKey) return false;
      const path = normalizePath(targetPath ?? get().activeTabPath ?? '');
      const tab = findTab(get().tabs, path);
      if (!tab || tab.readOnly || tab.loading) return false;
      if (opts?.silent && !opts?.force && tab.conflict) return false;
      if (!tab.dirty && !opts?.force && !tab.saving) return true;
      if (tab.saving) {
        pendingFollowUpSaves.add(path);
        const existingPromise = inFlightSaves.get(path);
        return existingPromise ?? true;
      }
      const runSave = async (curOpts?: { force?: boolean; silent?: boolean }): Promise<boolean> => {
        const cur = findTab(get().tabs, path);
        if (!cur || cur.readOnly || cur.loading) return false;
        if (curOpts?.silent && !curOpts?.force && cur.conflict) return false;
        if (!cur.dirty && !curOpts?.force) return true;
        const snapshot = cur.content;
        const epoch = workspaceEpoch;
        set((d) => { const t = findTab(d.tabs, path); if (t) { t.saving = true; t.error = ''; } });
        try {
          const expectedHash = curOpts?.force ? undefined : (cur.sha256 || undefined);
          const saved = await api.saveFile(sessionId, workspace, path, snapshot, expectedHash);
          if (epoch !== workspaceEpoch) return false;
          let followUp = false;
          set((d) => {
            const t = findTab(d.tabs, path);
            if (!t) return;
            t.saving = false; t.savedContent = snapshot; t.conflict = false; t.externalChanged = false;
            if (saved?.sha256) t.sha256 = saved.sha256;
            t.dirty = t.content !== snapshot;
            d.saveRevision += 1;
            d.recentlySelfSaved[path] = { sha256: t.sha256, at: Date.now() };
            if (!curOpts?.silent) d.notice = { tone: 'ok', text: `已保存 ${t.title}` };
            else clearResolvedDangerNotice(d);
            if (pendingFollowUpSaves.has(path) && t.dirty) followUp = true;
          });
          pendingFollowUpSaves.delete(path);
          if (followUp) return runSave({ silent: curOpts?.silent });
          return true;
        } catch (error) {
          pendingFollowUpSaves.delete(path);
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
      };
      const promise = runSave(opts).finally(() => { inFlightSaves.delete(path); });
      inFlightSaves.set(path, promise);
      return promise;
    },
    async saveAllDirtyTabs(sessionId, workspace, opts) {
      if (workspace && cleanWsKey(workspace) !== get().workspaceKey) return false;
      const onlyClean = opts?.onlyPath ? normalizePath(opts.onlyPath) : null;
      const targets = get().tabs.filter((t) =>
        (!onlyClean || t.path === onlyClean) && (t.dirty || t.saving) && !t.readOnly && !t.conflict && !t.loading
      );
      if (targets.length === 0) return true;
      const results = await Promise.all(
        targets.map((t) => get().saveActiveTab(sessionId, workspace, t.path, { silent: opts?.silent ?? true }))
      );
      return results.every(Boolean);
    },

    ...createIdeRuntimeActions(set, get, () => activeIoCtx.workspace),
    setKeymap(keymap) { const saved = writeIdeKeymap(keymap, ideLocalStore); set((d) => { d.keymap = saved; }); },
    setAutoSave(enabled) { const saved = writeIdeAutoSave(enabled, ideLocalStore); set((d) => { d.autoSave = saved; }); },
    setAutoLocateInTree(enabled) { const saved = writeIdeAutoLocate(enabled, ideLocalStore); set((d) => { d.autoLocateInTree = saved; }); },
    setWordWrap(enabled) { const saved = writeIdeWordWrap(enabled, ideLocalStore); set((d) => { d.wordWrap = saved; }); },
    setRenderDocComments(enabled) { const saved = writeIdeRenderDocComments(enabled, ideLocalStore); set((d) => { d.renderDocComments = saved; }); },
    setDocMarkerRules(rules) { const saved = writeIdeDocMarkerRules(rules, ideLocalStore); set((d) => { d.docMarkerRules = saved; }); },
    setMarkerFilterTag(tag) { set((d) => { d.markerFilterTag = tag || 'all'; }); },
    openMarkersDock(tag) { set((d) => { d.bottomDockOpen = true; d.bottomDockTab = 'markers'; d.editorMaximized = false; if (tag) d.markerFilterTag = tag; }); },
    setBottomDock(open, tab) { set((d) => { d.bottomDockOpen = open; if (open) d.editorMaximized = false; if (tab) d.bottomDockTab = tab; }); },
    setLeftSidebarTab(tab) { set((d) => { d.leftSidebarTab = tab; }); },
    setLeftSidebarCollapsed(collapsed) { set((d) => { d.leftSidebarCollapsed = collapsed; if (!collapsed) d.editorMaximized = false; }); },
    toggleEditorMaximized() {
      const cur = get();
      if (!cur.editorMaximized) {
        preMaximizeLayout = { leftCollapsed: cur.leftSidebarCollapsed, bottomDockOpen: cur.bottomDockOpen };
        set((d) => { d.leftSidebarCollapsed = true; d.bottomDockOpen = false; d.editorMaximized = true; });
      } else {
        const restore = preMaximizeLayout ?? { leftCollapsed: false, bottomDockOpen: false };
        preMaximizeLayout = null;
        set((d) => { d.leftSidebarCollapsed = restore.leftCollapsed; d.bottomDockOpen = restore.bottomDockOpen; d.editorMaximized = false; });
      }
    },
    setSearchModal(modal) { set((d) => { d.searchModal = modal; }); },
    openFindInFiles(seed) {
      set((d) => {
        if (seed && (seed.query !== undefined || seed.glob !== undefined)) {
          d.findInFilesSeed = { ...seed, nonce: (d.findInFilesSeed?.nonce ?? 0) + 1 };
        }
        d.searchModal = 'find-in-files';
      });
    },
    requestEditorReplace() { set((d) => { d.replaceRequestNonce += 1; }); },
    setReferencesResult(result) { set((d) => { d.referencesResult = result; }); },
    setDefinitionsResult(result) { set((d) => { d.definitionsResult = result; }); },
    setNotice(notice) { set((d) => { d.notice = notice; }); },
    resetIdeState() {
      openRequestSeq.clear(); pendingFollowUpSaves.clear(); inFlightSaves.clear();
      preMaximizeLayout = null; activeIoCtx = { sessionId: null, workspace: '' };
      set((d) => { Object.assign(d, createInitialIdeState()); });
    }
  }))
);

const selectSelf = <T,>(state: IdeState) => state as unknown as T;
export const useIdeStore = Object.assign(
  <T = IdeState>(selector: (state: IdeState) => T = selectSelf): T =>
    useSyncExternalStore(ideStoreApi.subscribe, () => selector(ideStoreApi.getState()), () => selector(ideStoreApi.getState())),
  ideStoreApi
) as UseBoundStore<StoreApi<IdeState>>;
