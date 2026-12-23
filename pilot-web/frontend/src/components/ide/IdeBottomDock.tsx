import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent as ReactPointerEvent } from 'react';
import { useIdeStore, type IdeBottomDockTab } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeConsoleTab } from './IdeConsoleTab.js';
import { IdeDebugPanel } from './IdeDebugPanel.js';
import { useDismissMenu } from './IdeEditorTopSpecOverlays.js';
import { IdeIcon } from './IdeIcons.js';
import { IdeProblemsTab } from './IdeProblemsTab.js';
import { IdeMarkersTab } from './IdeMarkersTab.js';
import { IdeStackTraceTab } from './IdeStackTraceTab.js';
import { InteractiveTerminalPanel } from '../terminal/InteractiveTerminalPanel.js';
import { isActiveRunStatus } from './ide-helpers.js';
import { scrollActiveChildIntoView, useHorizontalWheelScroll } from './ide-scroll-strip.js';
import './ide-dock.css';

interface IdeBottomDockProps {
  sessionId: string | null;
  workspace: string;
  height: number;
  maximized: boolean;
  onStartResize: (event: ReactPointerEvent<HTMLDivElement>) => void;
  onToggleMaximize: () => void;
  onSendToChat?: (prompt: string) => void | Promise<void>;
}

type NormalizedDockTab = 'run' | 'terminal' | 'debug' | 'problems' | 'markers' | 'stacktrace';

function normalizeDockTab(tab: IdeBottomDockTab): NormalizedDockTab {
  if (tab === 'terminal' || tab === 'debug' || tab === 'problems' || tab === 'markers' || tab === 'stacktrace') return tab;
  return 'run';
}

/** 底部工具窗：常驻高频主签（终端 / 问题 / 运行 / 调试），堆栈分析按需显露或从 + 入口唤起。 */
export function IdeBottomDock({
  sessionId,
  workspace,
  height,
  maximized,
  onStartResize,
  onToggleMaximize,
  onSendToChat
}: IdeBottomDockProps) {
  const bottomDockTab = useIdeStore((s) => s.bottomDockTab);
  const activeRuns = useIdeStore((s) => s.activeRuns);
  const activeDebugId = useIdeStore((s) => s.activeDebugId);
  const pausedLocation = useIdeStore((s) => s.pausedLocation);
  const breakpoints = useIdeStore((s) => s.breakpoints);
  const diagnostics = useIdeStore((s) => s.diagnostics);
  const stacktraceAnalysis = useIdeStore((s) => s.stacktraceAnalysis);

  const [seededStacktrace, setSeededStacktrace] = useState('');
  const [terminalMounted, setTerminalMounted] = useState(false);
  const [moreOpen, setMoreOpen] = useState(false);
  const dockTabsRef = useRef<HTMLDivElement | null>(null);
  const moreRef = useRef<HTMLDivElement | null>(null);
  const closeMore = useCallback(() => setMoreOpen(false), []);
  useHorizontalWheelScroll(dockTabsRef, bottomDockTab);
  useDismissMenu(moreOpen, moreRef, closeMore);

  const activeTab = normalizeDockTab(bottomDockTab);
  const keepTerminalMounted = terminalMounted || activeTab === 'terminal';
  const runningCount = useMemo(
    () => activeRuns.filter((run) => isActiveRunStatus(run.status)).length,
    [activeRuns]
  );
  const problemErrorCount = useMemo(
    () => diagnostics.filter((d) => d.severity === 'error').length,
    [diagnostics]
  );
  const problemTotal = diagnostics.length;
  const breakpointTotal = useMemo(
    () => Object.values(breakpoints).reduce((sum, list) => sum + list.length, 0),
    [breakpoints]
  );
  const showStacktraceTab = activeTab === 'stacktrace' || Boolean(stacktraceAnalysis) || Boolean(seededStacktrace);
  const hasHiddenTools = !showStacktraceTab;

  useEffect(() => {
    const el = dockTabsRef.current;
    if (!el) return undefined;
    const reveal = () => scrollActiveChildIntoView(el, '.ide-dock-tab.is-active');
    reveal();
    if (typeof ResizeObserver === 'undefined') return undefined;
    const ro = new ResizeObserver(reveal);
    ro.observe(el);
    return () => ro.disconnect();
  }, [activeTab, showStacktraceTab]);

  const selectTab = (tab: NormalizedDockTab) => {
    setMoreOpen(false);
    if (tab === 'terminal') setTerminalMounted(true);
    useIdeStore.getState().setBottomDock(true, tab);
    if (tab === 'problems' && sessionId && diagnostics.length === 0 && !useIdeStore.getState().diagnosticsLoading) {
      void useIdeStore.getState().loadDiagnostics(sessionId);
    }
  };

  const keepDebugMounted = activeTab === 'debug' || Boolean(activeDebugId);

  return (
    <section
      id="ide-bottom-dock"
      className={`ide-bottom-dock${maximized ? ' is-maximized' : ''}`}
      style={maximized ? undefined : { height: `${height}px` }}
      aria-label="IDE 底部工具窗"
    >
      <div
        className="ide-resize-handle ide-resize-handle--horizontal"
        role="separator"
        aria-orientation="horizontal"
        title="上下拖动调整底部工具窗高度"
        onPointerDown={onStartResize}
      />

      <header
        className="ide-dock-header"
        onDoubleClick={(e) => {
          if (e.target === e.currentTarget) onToggleMaximize();
        }}
      >
        <div ref={dockTabsRef} className="ide-dock-tabs" role="tablist" aria-label="底部工具窗页签">
          <ActionButton
            id="ide-dock-tab-terminal"
            role="tab"
            size="xs"
            variant="ghost"
            aria-selected={activeTab === 'terminal'}
            className={`ide-dock-tab${activeTab === 'terminal' ? ' is-active' : ''}`}
            icon={<IdeIcon name="terminal" />}
            onClick={() => selectTab('terminal')}
          >
            <span>终端</span>
          </ActionButton>

          <ActionButton
            id="ide-dock-tab-problems"
            role="tab"
            size="xs"
            variant="ghost"
            aria-selected={activeTab === 'problems'}
            className={`ide-dock-tab${activeTab === 'problems' ? ' is-active' : ''}`}
            icon={<IdeIcon name="alert" />}
            onClick={() => selectTab('problems')}
          >
            <span>问题</span>
            {problemErrorCount > 0 && <StatusPill tone="danger" mono size="sm">{problemErrorCount}</StatusPill>}
            {problemErrorCount === 0 && problemTotal > 0 && <span className="ide-tab-count">{problemTotal}</span>}
          </ActionButton>

          <ActionButton
            id="ide-dock-tab-run"
            role="tab"
            size="xs"
            variant="ghost"
            aria-selected={activeTab === 'run'}
            className={`ide-dock-tab${activeTab === 'run' ? ' is-active' : ''}`}
            icon={<IdeIcon name="play" />}
            onClick={() => selectTab('run')}
          >
            <span>运行</span>
            {runningCount > 0 && <span className="ide-run-dot is-running" aria-label={`${runningCount} 个运行中`} />}
          </ActionButton>

          <ActionButton
            id="ide-dock-tab-debug"
            role="tab"
            size="xs"
            variant="ghost"
            aria-selected={activeTab === 'debug'}
            className={`ide-dock-tab${activeTab === 'debug' ? ' is-active' : ''}`}
            icon={<IdeIcon name="bug" />}
            onClick={() => selectTab('debug')}
          >
            <span>调试</span>
            {pausedLocation && <StatusPill tone="warn" size="sm">暂停</StatusPill>}
            {!pausedLocation && activeDebugId && <span className="ide-run-dot is-running" aria-label="调试连接中" />}
            {!pausedLocation && !activeDebugId && breakpointTotal > 0 && <span className="ide-tab-count">{breakpointTotal}</span>}
          </ActionButton>

          <ActionButton
            id="ide-dock-tab-markers"
            role="tab"
            size="xs"
            variant="ghost"
            aria-selected={activeTab === 'markers'}
            className={`ide-dock-tab${activeTab === 'markers' ? ' is-active' : ''}`}
            icon={<IdeIcon name="sparkle" />}
            onClick={() => selectTab('markers')}
          >
            <span>标记</span>
          </ActionButton>

          {showStacktraceTab && (
            <ActionButton
              id="ide-dock-tab-stacktrace"
              role="tab"
              size="xs"
              variant="ghost"
              aria-selected={activeTab === 'stacktrace'}
              className={`ide-dock-tab${activeTab === 'stacktrace' ? ' is-active' : ''}`}
              icon={<IdeIcon name="stack" />}
              onClick={() => selectTab('stacktrace')}
            >
              <span>堆栈分析</span>
            </ActionButton>
          )}
        </div>

        {hasHiddenTools && (
          <div ref={moreRef} className="ide-dock-more">
            <IconActionButton
              id="ide-dock-more-btn"
              size="xs"
              variant="ghost"
              label="更多底部工具"
              title="按需打开堆栈分析"
              icon={<Icon name="plus" />}
              onClick={() => setMoreOpen((prev) => !prev)}
            />
            {moreOpen && (
              <div className="ide-dock-more-menu" role="menu" aria-label="按需工具面板">
                {!showStacktraceTab && (
                  <ActionButton
                    id="ide-dock-open-stacktrace"
                    role="menuitem"
                    size="xs"
                    variant="ghost"
                    className="ide-ctx-item"
                    onClick={() => selectTab('stacktrace')}
                  >
                    <span>堆栈分析</span>
                  </ActionButton>
                )}
              </div>
            )}
          </div>
        )}

        <div className="ide-dock-controls">
          <ActionButton
            size="xs"
            variant="ghost"
            title={maximized ? '还原工具窗高度' : '最大化工具窗'}
            onClick={onToggleMaximize}
          >
            {maximized ? '还原' : '展开'}
          </ActionButton>
          <IconActionButton
            size="xs"
            variant="ghost"
            label="收起底部工具窗"
            title="收起底部工具窗"
            icon={<Icon name="close" />}
            onClick={() => useIdeStore.getState().setBottomDock(false)}
          />
        </div>
      </header>

      <div className="ide-dock-body">
        {activeTab === 'run' && (
          <div className="ide-dock-panel" role="tabpanel" aria-labelledby="ide-dock-tab-run">
            <IdeConsoleTab
              sessionId={sessionId}
              workspace={workspace}
              onSendToChat={onSendToChat}
              onOpenStacktraceResult={(tail) => setSeededStacktrace(tail)}
            />
          </div>
        )}

        {keepTerminalMounted && (
          <div
            className="ide-dock-panel"
            role="tabpanel"
            aria-labelledby="ide-dock-tab-terminal"
            hidden={activeTab !== 'terminal'}
          >
            <InteractiveTerminalPanel sessionId={sessionId} workspace={workspace} />
          </div>
        )}

        {keepDebugMounted && (
          <div
            className="ide-dock-panel"
            role="tabpanel"
            aria-labelledby="ide-dock-tab-debug"
            hidden={activeTab !== 'debug'}
          >
            <IdeDebugPanel
              sessionId={sessionId}
              workspace={workspace}
              onSendToChat={onSendToChat}
            />
          </div>
        )}

        {activeTab === 'problems' && (
          <div className="ide-dock-panel" role="tabpanel" aria-labelledby="ide-dock-tab-problems">
            <IdeProblemsTab
              sessionId={sessionId}
              workspace={workspace}
              onSendToChat={onSendToChat}
            />
          </div>
        )}

        {activeTab === 'markers' && (
          <div className="ide-dock-panel" role="tabpanel" aria-labelledby="ide-dock-tab-markers">
            <IdeMarkersTab
              sessionId={sessionId}
              workspace={workspace}
              onSendToChat={onSendToChat}
            />
          </div>
        )}

        {activeTab === 'stacktrace' && (
          <div className="ide-dock-panel" role="tabpanel" aria-labelledby="ide-dock-tab-stacktrace">
            <IdeStackTraceTab
              sessionId={sessionId}
              workspace={workspace}
              seededText={seededStacktrace}
              onSendToChat={onSendToChat}
            />
          </div>
        )}
      </div>
    </section>
  );
}
