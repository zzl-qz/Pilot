import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from 'react';
import { useIdeStore, type IdeBottomDockTab } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { ErrorBoundary } from '../ErrorBoundary.js';
import { ActionButton, StatusPill } from '../ui/index.js';
import { CodeMirrorEditor } from './CodeMirrorEditor.js';
import { IdeBottomDock } from './IdeBottomDock.js';
import { IdeFindInFilesModal } from './IdeFindInFilesModal.js';
import { IdeGoToLineModal } from './IdeGoToLineModal.js';
import { IdeIcon } from './IdeIcons.js';
import { IdeLeftSidebar } from './IdeLeftSidebar.js';
import { IdeRunBar } from './IdeRunBar.js';
import { IdeSearchEverywhere, useIdeGlobalShortcuts } from './IdeSearchEverywhere.js';
import {
  bindWindowPointerDrag,
  clampPaneSize,
  isActiveRunStatus,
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

/** Antigravity + JetBrains 双视角 IDE 整壳装配：顶栏 Run/Debug + 左探索栏 + 中 CodeMirror 6 + 下工具窗 + 万能搜索。 */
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
  const activeRuns = useIdeStore((s) => s.activeRuns);
  const diagnostics = useIdeStore((s) => s.diagnostics);
  const pausedLocation = useIdeStore((s) => s.pausedLocation);
  const ideNotice = useIdeStore((s) => s.notice);

  const effectiveWorkspace = workspace || draftWorkspace || '';

  const [prefs, setPrefs] = useState<IdeLayoutPrefs>(readIdeLayoutPrefs);
  const [dockMaximized, setDockMaximized] = useState(false);
  const [dragging, setDragging] = useState<DragState | null>(null);

  const workspaceRef = useRef<HTMLDivElement | null>(null);
  const centerRef = useRef<HTMLDivElement | null>(null);
  const lastPreviewReqRef = useRef(previewRequest);
  const prevSessionIdRef = useRef<string | null>(sessionId);
  const prevAgentRunningRef = useRef(agentRunning);
  const lastChangeSigRef = useRef('');

  // 挂载全局 JetBrains IDEA Double Shift / 快捷键；Mod+Shift+E 与 Mod+Shift+F 由 useWorkbenchShell 协调
  useIdeGlobalShortcuts({ enabled: true, sessionId, workspace: effectiveWorkspace });

  // 当处于 VS Code 键位且有活跃调试会话时，告知全局快捷键层放行 F5 给调试继续而非刷新页面
  useEffect(() => {
    const debugActive = Boolean(activeDebugId && keymap === 'vscode');
    if (typeof document !== 'undefined') {
      if (debugActive) document.documentElement.dataset.ideDebugActive = 'true';
      else delete document.documentElement.dataset.ideDebugActive;
    }
    // Electron 的 F5 拦截在主进程，需同步调试态才能放行 Debug Resume
    void window.pilotDesktop?.setIdeDebugActive?.(debugActive);
    return () => {
      if (typeof document !== 'undefined') delete document.documentElement.dataset.ideDebugActive;
      // 退出 IDE / 切回对话模式时必须把主进程调试态归零，否则 F5 与菜单加速器会一直失效
      void window.pilotDesktop?.setIdeDebugActive?.(false);
    };
  }, [activeDebugId, keymap]);

  // 同步工作区上下文；若用户直接从草稿会话进入 IDE 且已绑定项目目录，自动创建会话以便立刻探测运行配置、搜代码与启动调试
  useEffect(() => {
    if (effectiveWorkspace) {
      useIdeStore.getState().setWorkspace(effectiveWorkspace);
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

  // CodeMirror 保存文件后同步刷新左侧 Git 变更列表与修改标记
  useEffect(() => {
    if (!sessionId || !ideNotice || ideNotice.tone !== 'ok' || !ideNotice.text.startsWith('已保存 ')) return;
    void useStore.getState().loadChanges();
  }, [sessionId, ideNotice]);

  // AI 在右侧改完文件后，自动无感刷新当前打开且未本地脏改的标签页，触发编辑器原地红/绿逐块 Accept/Reject
  useEffect(() => {
    if (!sessionId || !changeReport?.files || changeReport.files.length === 0) return;
    const sig = changeReport.files.map((f) => `${f.path}:${f.status}:${f.added ?? 0}:${f.removed ?? 0}`).join('|');
    if (sig === lastChangeSigRef.current) return;
    lastChangeSigRef.current = sig;
    const changedSet = new Set(changeReport.files.map((f) => f.path.replace(/\\/g, '/').replace(/^\/+/, '')));
    const ide = useIdeStore.getState();
    for (const tab of ide.tabs) {
      if (!tab.dirty && !tab.loading && changedSet.has(tab.path)) {
        void ide.openFile(sessionId, effectiveWorkspace, tab.path, { reload: true, skipNavHistory: true });
      }
    }
  }, [sessionId, effectiveWorkspace, changeReport]);

  // 报错修复闭环：当用户点击「让 Pilot 修复并自动重启」后，待右侧 Agent 结束运行即自动重启目标配置验证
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

  // 初次进入 IDE 视角时，优先恢复上次打开的标签页；若无保存标签则衔接审阅面板正在预览的文件
  useEffect(() => {
    const ide = useIdeStore.getState();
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
  }, [sessionId, effectiveWorkspace]);

  // IDE 模式下点击右侧 Agent 对话中的文件链接时，直接落入中央 CodeMirror 6 多 Tab 编辑器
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

  // 左探索栏宽度与底部工具窗高度的拖拽调整，松手后持久化
  useEffect(() => {
    if (!dragging) return;
    return bindWindowPointerDrag((event) => {
      if (dragging.kind === 'left') {
        const containerW = workspaceRef.current?.getBoundingClientRect().width || window.innerWidth;
        const maxLeft = Math.max(220, Math.min(460, Math.round(containerW * 0.42)));
        const nextWidth = clampPaneSize(dragging.startSize + (event.clientX - dragging.startPos), 180, maxLeft);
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

  /** 统一将代码选区 / 调试快照 / 报错日志 / 诊断问题 / 堆栈上下文送入右侧 Pilot Agent。 */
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

  const openDockTab = (tab: IdeBottomDockTab) => {
    useIdeStore.getState().setBottomDock(true, tab);
    if (tab === 'problems' && sessionId && diagnostics.length === 0 && !useIdeStore.getState().diagnosticsLoading) {
      void useIdeStore.getState().loadDiagnostics(sessionId);
    }
  };

  const runningCount = useMemo(
    () => activeRuns.filter((run) => isActiveRunStatus(run.status)).length,
    [activeRuns]
  );
  const errorCount = useMemo(
    () => diagnostics.filter((d) => d.severity === 'error').length,
    [diagnostics]
  );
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
          onToggleLeft={() => setPrefs((prev) => ({ ...prev, leftCollapsed: !prev.leftCollapsed }))}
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

          {!bottomDockOpen && (
            <div className="ide-dock-strip" role="toolbar" aria-label="底部工具窗快捷入口">
              <ActionButton size="xs" variant="ghost" icon={<IdeIcon name="terminal" />} onClick={() => openDockTab('run')}>
                <span>运行日志</span>
                {runningCount > 0 && <span className="ide-run-dot is-running" aria-hidden="true" />}
              </ActionButton>
              <ActionButton size="xs" variant="ghost" icon={<IdeIcon name="bug" colored />} onClick={() => openDockTab('debug')}>
                <span>调试</span>
                {pausedLocation && <StatusPill tone="warn" size="sm">暂停</StatusPill>}
              </ActionButton>
              <ActionButton size="xs" variant="ghost" icon={<IdeIcon name="alert" colored={errorCount > 0} />} onClick={() => openDockTab('problems')}>
                <span>问题</span>
                {errorCount > 0 && <StatusPill tone="danger" mono size="sm">{errorCount}</StatusPill>}
              </ActionButton>
              <ActionButton size="xs" variant="ghost" icon={<IdeIcon name="stack" />} onClick={() => openDockTab('stacktrace')}>
                堆栈分析
              </ActionButton>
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
