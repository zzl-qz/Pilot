import { describeIdeFile } from '../../components/ide/ide-file-types.js';
import { normalizePath } from '../diff.js';
import { errorInfo } from '../errors.js';
import {
  extractNormalizedRuns, ideApi,
  type ActiveRun, type DebugEvaluateResult
} from './ide-api.js';
import {
  clampPos, groupDiagnostics, mutateToggleBreakpoint, mutateUpdateBreakpoint, writeBreakpoints,
  type IdeTab
} from './ide-persistence.js';
import type { IdeState } from './ide-store.js';

export function isIdeTextTab(tab: IdeTab | null | undefined): boolean {
  if (!tab || tab.loading || tab.binary) return false;
  const desc = describeIdeFile(tab.path, { kind: tab.fileKind, mimeType: tab.mimeType, binary: tab.binary, truncated: tab.truncated });
  return desc.kind === 'text' && !(tab.truncated && !tab.content);
}

type IdeSet = (recipe: (draft: IdeState) => void) => void;
type IdeGet = () => IdeState;

type IdeRuntimeActions = Pick<
  IdeState,
  | 'toggleBreakpoint' | 'toggleCurrentLineBreakpoint' | 'updateBreakpoint' | 'clearBreakpoints'
  | 'loadDiagnostics' | 'loadOutline' | 'resolveDefinition' | 'findReferences'
  | 'loadRunConfigs' | 'saveRunConfig' | 'deleteRunConfig' | 'startRunConfig' | 'stopRunConfig' | 'selectRunConfig'
  | 'syncActiveDebugBreakpoints' | 'launchDebugSession' | 'attachDebugSession' | 'controlDebugSession'
  | 'applyDebugSession' | 'setPausedLocation' | 'setFrames' | 'setVariables'
  | 'addWatch' | 'removeWatch' | 'evaluateWatches' | 'fetchDebugAiSnapshot' | 'analyzeStacktrace'
>;

export function createIdeRuntimeActions(
  set: IdeSet,
  get: IdeGet,
  getActiveWorkspace: () => string
): IdeRuntimeActions {
  const bpSyncSeq = new Map<string, number>();
  let bpMutationVersion = 0;
  const bumpBpSeq = (filePath?: string) => {
    bpMutationVersion += 1;
    if (filePath) {
      bpSyncSeq.set(filePath, (bpSyncSeq.get(filePath) ?? 0) + 1);
      return;
    }
    for (const key of new Set([...bpSyncSeq.keys(), ...Object.keys(get().breakpoints)])) {
      bpSyncSeq.set(key, (bpSyncSeq.get(key) ?? 0) + 1);
    }
  };
  const withDirtyContent = <T extends { path: string; content?: string }>(params: T): T => {
    if (params.content !== undefined) return params;
    const clean = normalizePath(params.path);
    const sourceTab = get().tabs.find((item) => item.path === clean);
    return sourceTab?.dirty ? { ...params, content: sourceTab.content } : params;
  };

  return {
    toggleBreakpoint(path, line, opts) {
      const cleanPath = normalizePath(path);
      if (!cleanPath) return;
      bumpBpSeq(cleanPath);
      set((d) => { mutateToggleBreakpoint(d.breakpoints, cleanPath, clampPos(line), opts); });
      writeBreakpoints(get().workspaceKey, get().breakpoints);
      if (opts?.sessionId && get().activeDebugId) void get().syncActiveDebugBreakpoints(opts.sessionId, cleanPath);
    },
    toggleCurrentLineBreakpoint(sessionId) {
      const state = get();
      const tab = state.tabs.find((item) => item.path === state.activeTabPath) ?? state.tabs[0] ?? null;
      if (!tab) {
        state.setNotice({ tone: 'info', text: '请先在编辑器中打开代码文件后再设置断点' });
        return false;
      }
      if (!isIdeTextTab(tab)) {
        state.setNotice({ tone: 'warn', text: `${tab.title} 为只读预览或二进制文件，不支持设置断点` });
        return false;
      }
      const line = clampPos(tab.cursorLine);
      state.toggleBreakpoint(tab.path, line, { sessionId });
      const activeNow = (get().breakpoints[tab.path] ?? []).some((bp) => bp.line === line);
      state.setNotice({ tone: 'ok', text: `${activeNow ? '已设置' : '已取消'}断点：${tab.title}:${line}` });
      return true;
    },
    updateBreakpoint(path, line, patch, sessionId) {
      const cleanPath = normalizePath(path);
      if (!cleanPath) return;
      bumpBpSeq(cleanPath);
      set((d) => { mutateUpdateBreakpoint(d.breakpoints, cleanPath, clampPos(line), patch); });
      writeBreakpoints(get().workspaceKey, get().breakpoints);
      if (sessionId && get().activeDebugId) void get().syncActiveDebugBreakpoints(sessionId, cleanPath);
    },
    clearBreakpoints(path, sessionId) {
      const cleanPath = path ? normalizePath(path) : '';
      bumpBpSeq(cleanPath || undefined);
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
      const locations = await ideApi.definition(sessionId, withDirtyContent(params));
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
      const result = await ideApi.references(sessionId, withDirtyContent(params));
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
      await get().saveAllDirtyTabs(sessionId, getActiveWorkspace(), { silent: true });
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
        d.bottomDockOpen = true; d.bottomDockTab = first.mode === 'debug' ? 'debug' : 'run';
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
      const targets = path ? [normalizePath(path)] : Object.keys(get().breakpoints);
      for (const filePath of targets) {
        if (!filePath) continue;
        const seq = (bpSyncSeq.get(filePath) ?? 0) + 1;
        bpSyncSeq.set(filePath, seq);
        const snapshot = get().breakpoints[filePath] ?? [];
        try {
          const synced = await ideApi.syncBreakpoints(sessionId, debugId, filePath, snapshot);
          if (bpSyncSeq.get(filePath) !== seq || get().activeDebugId !== debugId) continue;
          set((d) => {
            if (synced.length > 0 && (d.breakpoints[filePath]?.length ?? 0) > 0) d.breakpoints[filePath] = synced;
          });
        } catch (error) { void error; }
      }
    },
    async launchDebugSession(sessionId, payload) {
      await get().saveAllDirtyTabs(sessionId, getActiveWorkspace(), { silent: true });
      const session = await ideApi.launchDebug(sessionId, payload);
      get().applyDebugSession(session); await get().syncActiveDebugBreakpoints(sessionId); return session;
    },
    async attachDebugSession(sessionId, payload) {
      await get().saveAllDirtyTabs(sessionId, getActiveWorkspace(), { silent: true });
      const beforeBreakpoints = get().breakpoints;
      const beforeVersion = bpMutationVersion;
      const sentInitialBps = Boolean(
        (payload.initialBreakpoints && Object.keys(payload.initialBreakpoints).length > 0)
        || (payload.breakpoints && payload.breakpoints.some((bp) => bp.enabled))
      );
      const session = await ideApi.attachDebug(sessionId, payload);
      get().applyDebugSession(session);
      const unchanged = bpMutationVersion === beforeVersion && get().breakpoints === beforeBreakpoints;
      if (!(sentInitialBps && unchanged)) await get().syncActiveDebugBreakpoints(sessionId);
      return session;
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
    }
  };
}
