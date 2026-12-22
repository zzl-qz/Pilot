import { useCallback, useEffect, useRef, useState, type PointerEvent as ReactPointerEvent } from 'react';
import { normalizePath } from '../../lib/diff.js';
import { cleanWsKey, isRecentlySelfSaved } from '../../lib/ide/ide-persistence.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { ErrorBoundary } from '../ErrorBoundary.js';
import { CodeMirrorEditor } from './CodeMirrorEditor.js';
import { IdeBottomDock } from './IdeBottomDock.js';
import { IdeFindInFilesModal } from './IdeFindInFilesModal.js';
import { IdeGoToLineModal } from './IdeGoToLineModal.js';
import { IdeLeftSidebar } from './IdeLeftSidebar.js';
import { IdeRunBar } from './IdeRunBar.js';
import { IdeSearchEverywhere, useIdeGlobalShortcuts } from './IdeSearchEverywhere.js';
import {
  bindWindowPointerDrag,
  clampPaneSize,
  readIdeLayoutPrefs,
  writeIdeLayoutPrefs,
  type IdeLayoutPrefs
} from './ide-helpers.js';
import './ide-workspace.css';

interface IdeWorkspaceProps {
  agentOpen: boolean;
  onToggleAgent: () => void;
  onOpenAgent: () => void;
  onExitIdeMode: () => void;
}

type DragState =
  | { kind: 'left'; startPos: number; startSize: number }
  | { kind: 'bottom'; startPos: number; startSize: number };

/** 极简高可用 IDE 工作台整壳：单行顶栏 + 左探索栏 + 中央 CodeMirror 6 + 按需底栏（已移除折叠双底栏）。 */
export function IdeWorkspace({
  agentOpen,
  onToggleAgent,
  onOpenAgent,
  onExitIdeMode
}: IdeWorkspaceProps) {
  const sessionId = useStore((s) => s.sessionId);
  const workspace = useStore((s) => s.workspace);
  const draftSession = useStore((s) => s.draftSession);
  const draftWorkspace = draftSession?.workspace || '';
  const previewRequest = useStore((s) => s._previewRequest || 0);
  const changeReport = useStore((s) => s.changeReport);
  const agentRunning = useStore((s) => s.running);

  const bottomDockOpen = useIdeStore((s) => s.bottomDockOpen);
  const activeDebugId = useIdeStore((s) => s.activeDebugId);
  const autoRestartConfigId = useIdeStore((s) => s.autoRestartConfigId);
  const keymap = useIdeStore((s) => s.keymap);
  const tabs = useIdeStore((s) => s.tabs);
  const workspaceKey = useIdeStore((s) => s.workspaceKey);
  const saveRevision = useIdeStore((s) => s.saveRevision);
  const storeLeftCollapsed = useIdeStore((s) => s.leftSidebarCollapsed);

  const effectiveWorkspace = workspace || draftWorkspace || '';

  const [prefs, setPrefs] = useState<IdeLayoutPrefs>(readIdeLayoutPrefs);
  const [dockMaximized, setDockMaximized] = useState(false);
  const [dragging, setDragging] = useState<DragState | null>(null);

  const workspaceRef = useRef<HTMLDivElement | null>(null);
  const centerRef = useRef<HTMLDivElement | null>(null);
  const lastPreviewReqRef = useRef(previewRequest);
  const prevSessionIdRef = useRef<string | null>(sessionId);
  const prevWorkspaceRef = useRef<string>(effectiveWorkspace);
  const lastSaveRevRef = useRef(saveRevision);
  const prevAgentRunningRef = useRef(agentRunning);
  const pilotTouchedWindowRef = useRef(false);
  const lastChangeSigRef = useRef('');
  const lastFileSigMapRef = useRef<Map<string, string>>(new Map());
  const syncedInitLeftRef = useRef(false);

  // 挂载全局快捷键；Mod+Shift+E / Ctrl+` / Mod+J / Mod+B 由 useWorkbenchShell 统一仲裁
  useIdeGlobalShortcuts({ enabled: true, sessionId, workspace: effectiveWorkspace });

  // 将本地持久化的左栏折叠态同步进 store，供 Mod+B 与顶栏按钮共享
  useEffect(() => {
    if (!syncedInitLeftRef.current) {
      syncedInitLeftRef.current = true;
      useIdeStore.getState().setLeftSidebarCollapsed(prefs.leftCollapsed);
    }
  }, [prefs.leftCollapsed]);

  useEffect(() => {
    if (!syncedInitLeftRef.current) return;
    setPrefs((prev) => (prev.leftCollapsed === storeLeftCollapsed ? prev : { ...prev, leftCollapsed: storeLeftCollapsed }));
  }, [storeLeftCollapsed]);

  const toggleLeftCollapsed = useCallback(() => {
    const next = !useIdeStore.getState().leftSidebarCollapsed;
    useIdeStore.getState().setLeftSidebarCollapsed(next);
    setPrefs((prev) => ({ ...prev, leftCollapsed: next }));
  }, []);

  // 存在未保存脏标签时启用浏览器/桌面端 beforeunload 防丢保护
  const hasDirtyTabs = tabs.some((t) => t.dirty);
  useEffect(() => {
    if (!hasDirtyTabs || typeof window === 'undefined') return;
    const onBeforeUnload = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = '';
    };
    window.addEventListener('beforeunload', onBeforeUnload);
    return () => window.removeEventListener('beforeunload', onBeforeUnload);
  }, [hasDirtyTabs]);

  // 窗口失焦或页面隐藏时（autoSave 开启）自动静默落盘全部脏标签
  useEffect(() => {
    if (typeof window === 'undefined') return;
    const flushDirty = () => {
      const ide = useIdeStore.getState();
      if (!ide.autoSave) return;
      if (!ide.tabs.some((t) => t.dirty && !t.readOnly && !t.conflict)) return;
      void ide.saveAllDirtyTabs(sessionId, effectiveWorkspace, { silent: true });
    };
    const onVisibility = () => { if (document.hidden) flushDirty(); };
    window.addEventListener('blur', flushDirty);
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      window.removeEventListener('blur', flushDirty);
      document.removeEventListener('visibilitychange', onVisibility);
    };
  }, [sessionId, effectiveWorkspace]);

  // 当处于 VS Code 键位且有活跃调试会话时，告知全局快捷键层放行 F5 给调试继续而非刷新页面
  useEffect(() => {
    const debugActive = Boolean(activeDebugId && keymap === 'vscode');
    if (typeof document !== 'undefined') {
      if (debugActive) document.documentElement.dataset.ideDebugActive = 'true';
      else delete document.documentElement.dataset.ideDebugActive;
    }
    void window.pilotDesktop?.setIdeDebugActive?.(debugActive);
    return () => {
      if (typeof document !== 'undefined') delete document.documentElement.dataset.ideDebugActive;
      void window.pilotDesktop?.setIdeDebugActive?.(false);
    };
  }, [activeDebugId, keymap]);

  // 同步工作区上下文（切换工作区前先刷盘脏标签）；草稿会话绑定目录时自动确保后端会话就绪
  useEffect(() => {
    const ide = useIdeStore.getState();
    ide.setIoContext(sessionId, effectiveWorkspace);
    const prevWs = prevWorkspaceRef.current;
    if (effectiveWorkspace) {
      if (prevWs && prevWs !== effectiveWorkspace) {
        void ide.switchWorkspace(effectiveWorkspace, { sessionId: prevSessionIdRef.current, workspace: prevWs });
      } else {
        ide.setWorkspace(effectiveWorkspace);
      }
      prevWorkspaceRef.current = effectiveWorkspace;
    }
    if (!sessionId && draftSession?.workspace && typeof useStore.getState().ensureSession === 'function') {
      void useStore.getState().ensureSession().catch((err) => {
        console.debug('[ide-ensure-session]', err);
      });
    }
  }, [effectiveWorkspace, sessionId, draftSession?.workspace]);

  useEffect(() => {
    const prev = prevSessionIdRef.current;
    prevSessionIdRef.current = sessionId;
    if (prev && prev !== sessionId) {
      lastChangeSigRef.current = '';
      lastFileSigMapRef.current.clear();
      useIdeStore.setState({
        runConfigs: [],
        activeRuns: [],
        selectedConfigId: null,
        debugSessions: [],
        activeDebugId: null,
        pausedLocation: null,
        frames: [],
        variablesByRef: {},
        diagnostics: [],
        diagnosticsByFile: {},
        stacktraceAnalysis: null
      });
    }
    if (!sessionId) return;
    void useIdeStore.getState().loadRunConfigs(sessionId).catch((err) => {
      console.debug('[ide-load-run-configs]', err);
    });
    const main = useStore.getState();
    if (!main.changeReport) void main.loadChanges();
    void main.loadCommandTasks();
  }, [sessionId]);

  useEffect(() => {
    if (!sessionId || saveRevision <= lastSaveRevRef.current) return;
    lastSaveRevRef.current = saveRevision;
    void useStore.getState().loadChanges();
  }, [sessionId, saveRevision]);

  // 跟踪 Pilot Agent 运行态，精准识别「本轮 Pilot 触碰的文件」
  useEffect(() => {
    if (agentRunning) {
      pilotTouchedWindowRef.current = true;
    } else if (prevAgentRunningRef.current && !agentRunning) {
      const timer = setTimeout(() => { pilotTouchedWindowRef.current = false; }, 2500);
      return () => clearTimeout(timer);
    }
    return undefined;
  }, [agentRunning]);

  // 仅在变更真正更新时处理：Pilot 本轮改动标记审阅路径；干净标签静默刷新；脏标签标记外部变更轻提示
  useEffect(() => {
    if (!sessionId || !changeReport?.files || changeReport.files.length === 0) return;
    const entries = changeReport.files.map((f) => ({
      path: normalizePath(f.path),
      sig: `${f.status}:${f.added ?? 0}:${f.removed ?? 0}`
    })).filter((e) => Boolean(e.path));
    const sig = entries.map((e) => `${e.path}:${e.sig}`).join('|');
    if (sig === lastChangeSigRef.current) return;

    const prevMap = lastFileSigMapRef.current;
    const isInitialSnapshot = lastChangeSigRef.current === '';
    const updatedPaths: string[] = [];
    const nextMap = new Map<string, string>();
    for (const entry of entries) {
      nextMap.set(entry.path, entry.sig);
      if (!isInitialSnapshot && prevMap.get(entry.path) !== entry.sig) {
        updatedPaths.push(entry.path);
      }
    }
    lastChangeSigRef.current = sig;
    lastFileSigMapRef.current = nextMap;

    const ide = useIdeStore.getState();
    const now = Date.now();
    const externalUpdatedPaths = updatedPaths.filter((p) => !isRecentlySelfSaved(ide.recentlySelfSaved, p, now));
    if (!isInitialSnapshot && (agentRunning || pilotTouchedWindowRef.current) && externalUpdatedPaths.length > 0) {
      ide.markPilotReviewPaths(externalUpdatedPaths);
    }

    const targets = isInitialSnapshot ? new Set(entries.map((e) => e.path)) : new Set(externalUpdatedPaths);
    for (const tab of ide.tabs) {
      if (tab.loading || !targets.has(tab.path)) continue;
      if (isRecentlySelfSaved(ide.recentlySelfSaved, tab.path, now)) continue;
      if (!tab.dirty) {
        void ide.openFile(sessionId, effectiveWorkspace, tab.path, { reload: true, silentReload: true, skipNavHistory: true });
      } else if (!isInitialSnapshot) {
        ide.markTabExternalChange(tab.path, true);
      }
    }
  }, [sessionId, effectiveWorkspace, changeReport, agentRunning]);

  // 报错修复闭环：右侧 Agent 结束运行后自动重启目标配置
  useEffect(() => {
    const wasRunning = prevAgentRunningRef.current;
    prevAgentRunningRef.current = agentRunning;
    if (!wasRunning || agentRunning || !autoRestartConfigId || !sessionId) return;
    const targetId = autoRestartConfigId;
    const ide = useIdeStore.getState();
    ide.setAutoRestartConfigId(null);
    ide.selectRunConfig(targetId);
    ide.setBottomDock(true, 'run');
    ide.triggerRunCommand('run');
    ide.setNotice({ tone: 'ok', text: 'Pilot 修复完成，已自动重启服务进行验证' });
  }, [agentRunning, autoRestartConfigId, sessionId]);

  useEffect(() => {
    const ide = useIdeStore.getState();
    const expectedWsKey = effectiveWorkspace ? cleanWsKey(effectiveWorkspace) : '';
    if (expectedWsKey && ide.workspaceKey !== expectedWsKey) return;
    if (ide.tabs.length > 0 || (!sessionId && !effectiveWorkspace)) return;
    void ide.restoreSavedTabs(sessionId, effectiveWorkspace).then((restored) => {
      if (restored || useIdeStore.getState().tabs.length > 0) return;
      const state = useStore.getState();
      const targetPath = state.ui.previewPath;
      const isVirtual = Boolean(state._previewData && state._previewData.sha256 === '');
      if (!targetPath || isVirtual) return;
      void useIdeStore.getState().openFile(sessionId, effectiveWorkspace, targetPath, {
        line: state._previewLine ?? undefined
      });
    });
  }, [sessionId, effectiveWorkspace, workspaceKey]);

  useEffect(() => {
    if (previewRequest <= lastPreviewReqRef.current) return;
    lastPreviewReqRef.current = previewRequest;
    const state = useStore.getState();
    const targetPath = state.ui.previewPath;
    const isVirtual = Boolean(state._previewData && state._previewData.sha256 === '');
    if (!targetPath || isVirtual) return;
    void useIdeStore.getState().openFile(sessionId, effectiveWorkspace, targetPath, {
      line: state._previewLine ?? undefined
    });
  }, [previewRequest, sessionId, effectiveWorkspace]);

  useEffect(() => {
    if (!dragging) return;
    return bindWindowPointerDrag((event) => {
      if (dragging.kind === 'left') {
        const containerW = workspaceRef.current?.getBoundingClientRect().width || window.innerWidth;
        const maxLeft = Math.max(220, Math.min(460, Math.round(containerW * 0.42)));
        const nextWidth = clampPaneSize(dragging.startSize + (event.clientX - dragging.startPos), 180, maxLeft);
        useIdeStore.getState().setLeftSidebarCollapsed(false);
        setPrefs((prev) => ({ ...prev, leftWidth: nextWidth, leftCollapsed: false }));
      } else {
        const centerH = centerRef.current?.getBoundingClientRect().height || window.innerHeight;
        const maxBottom = Math.max(220, Math.round(centerH * 0.78));
        const nextHeight = clampPaneSize(dragging.startSize - (event.clientY - dragging.startPos), 150, maxBottom);
        setDockMaximized(false);
        setPrefs((prev) => ({ ...prev, bottomHeight: nextHeight }));
      }
    }, () => setDragging(null));
  }, [dragging]);

  useEffect(() => {
    if (!dragging) writeIdeLayoutPrefs(prefs);
  }, [dragging, prefs]);

  const startLeftResize = (event: ReactPointerEvent<HTMLDivElement>) => {
    if (event.button !== undefined && event.button !== 0) return;
    event.preventDefault();
    setDragging({ kind: 'left', startPos: event.clientX, startSize: prefs.leftWidth });
  };

  const startBottomResize = (event: ReactPointerEvent<HTMLDivElement>) => {
    if (event.button !== undefined && event.button !== 0) return;
    event.preventDefault();
    setDragging({ kind: 'bottom', startPos: event.clientY, startSize: prefs.bottomHeight });
  };

  const sendToPilotAgent = useCallback(async (prompt: string) => {
    const trimmed = prompt.trim();
    if (!trimmed) return;
    onOpenAgent();
    const main = useStore.getState();
    const fillComposer = () => {
      const composer = useStore.getState().composerApi;
      if (!composer) return false;
      const existing = typeof composer.getText === 'function' ? composer.getText() : '';
      composer.appendText(existing.trim() ? `\n\n${trimmed}` : trimmed);
      composer.focus();
      return true;
    };

    if (main.running || main.cancelling || main.pausing) {
      if (fillComposer()) {
        main.showNotice('右侧 Agent 正在运行，已将上下文填入输入框');
        useIdeStore.getState().setNotice({ tone: 'info', text: '已填入右侧 Agent 输入框' });
      }
      return;
    }

    const accepted = await main.submitInput(
      trimmed,
      undefined,
      undefined,
      main.ui.executionMode === 'plan' ? { mode: 'act' } : undefined
    );
    if (accepted) {
      useIdeStore.getState().setNotice({ tone: 'ok', text: '已发送给右侧 Pilot Agent 分析处理' });
      return;
    }
    const latest = useStore.getState();
    if (latest.composerApi && !latest.composerApi.getText().trim()) {
      latest.composerApi.setText(trimmed);
      latest.composerApi.focus();
      useIdeStore.getState().setNotice({ tone: 'warn', text: '已将诊断内容保留在右侧 Agent 输入框' });
    }
  }, [onOpenAgent]);

  const keepDockMounted = bottomDockOpen || Boolean(activeDebugId);

  return (
    <div
      ref={workspaceRef}
      id="ide-workspace"
      className={`ide-workspace${dragging ? ' is-dragging' : ''}`}
      aria-label="Pilot AI-Native IDE 工作台"
    >
      <ErrorBoundary name="运行工具栏">
        <IdeRunBar
          sessionId={sessionId}
          workspace={effectiveWorkspace}
          leftCollapsed={prefs.leftCollapsed}
          onToggleLeft={toggleLeftCollapsed}
          agentOpen={agentOpen}
          onToggleAgent={onToggleAgent}
          onSendToChat={sendToPilotAgent}
        />
      </ErrorBoundary>

      <div className="ide-body">
        {!prefs.leftCollapsed && (
          <>
            <div className="ide-left-slot" style={{ width: `${prefs.leftWidth}px` }}>
              <ErrorBoundary name="项目探索栏">
                <IdeLeftSidebar sessionId={sessionId} workspace={effectiveWorkspace} />
              </ErrorBoundary>
            </div>
            <div
              id="ide-gutter-left"
              className="ide-resize-handle ide-resize-handle--vertical"
              role="separator"
              aria-orientation="vertical"
              title="拖动调整项目探索栏宽度"
              onPointerDown={startLeftResize}
            />
          </>
        )}

        <div ref={centerRef} className="ide-center-col">
          <div className={`ide-editor-region${bottomDockOpen && dockMaximized ? ' is-hidden' : ''}`}>
            <ErrorBoundary name="代码编辑器">
              <CodeMirrorEditor
                sessionId={sessionId}
                workspace={effectiveWorkspace}
                onSendToChat={sendToPilotAgent}
              />
            </ErrorBoundary>
          </div>

          {keepDockMounted && (
            <div className="ide-dock-host" hidden={!bottomDockOpen}>
              <ErrorBoundary name="底部工具窗">
                <IdeBottomDock
                  sessionId={sessionId}
                  workspace={effectiveWorkspace}
                  height={prefs.bottomHeight}
                  maximized={dockMaximized}
                  onStartResize={startBottomResize}
                  onToggleMaximize={() => setDockMaximized((prev) => !prev)}
                  onSendToChat={sendToPilotAgent}
                />
              </ErrorBoundary>
            </div>
          )}
        </div>
      </div>

      <ErrorBoundary name="万能搜索">
        <IdeSearchEverywhere
          sessionId={sessionId}
          workspace={effectiveWorkspace}
          onToggleIdeMode={onExitIdeMode}
        />
      </ErrorBoundary>

      <ErrorBoundary name="全局代码搜索">
        <IdeFindInFilesModal
          sessionId={sessionId}
          workspace={effectiveWorkspace}
          onSendToChat={sendToPilotAgent}
        />
      </ErrorBoundary>

      <ErrorBoundary name="跳转到行">
        <IdeGoToLineModal />
      </ErrorBoundary>
    </div>
  );
}
