import React, { lazy, Suspense, useEffect, useRef, useState } from 'react';
import { useStore } from '../store.js';
import { dragWidth, readLayout, writeLayout } from '../lib/layout.js';
import { safeLocalStorage } from '../lib/safe-storage.js';
import { UiProvider } from './UiProvider.js';
import { Sidebar } from './Sidebar.jsx';
import { Thread } from './Thread.jsx';
import { Composer } from './Composer.jsx';
import { TurnOutputsStrip } from './TurnOutputsStrip.js';
import { HypothesisLedgerStrip } from './HypothesisLedgerStrip.js';
import { SelectionQuote } from './SelectionQuote.jsx';
import { PetCompanion } from './PetCompanion.js';
import { ErrorBoundary, type ErrorBoundaryFallbackContext } from './ErrorBoundary.jsx';
import { RootErrorFallback } from './RootErrorFallback.js';
import { ActionButton } from './ui/ActionButton.js';
import { WorkbenchTopbar } from './shell/WorkbenchTopbar.js';
import { WindowChrome } from './shell/WindowChrome.js';
import { WallpaperBackdrop } from './shell/WallpaperBackdrop.js';
import { ConnectionBanner, NoticeBanner, BackgroundAttentionBar } from './shell/ShellBanners.js';
import {
  DeferredModals,
  DeferredNotifications,
  DeferredTaskContract,
  DeferredWorkspaceDialog,
  Inspector,
  InspectorPlaceholder,
  WorkbenchDialogs
} from './shell/WorkbenchDeferred.js';
import {
  DesktopRuntimeSync,
  setWorkbenchIdeMode,
  useDrawerFocusTrap,
  useWorkbenchBridge,
  useWorkbenchShortcuts
} from './shell/useWorkbenchShell.js';
import { WORKBENCH_LAYOUT_EVENT, readWorkbenchLayout } from '../lib/settings-index.js';
import '../harness.css';
import './workbench-shell.css';
import './ide/ide-workspace.css';

const IdeWorkspace = lazy(() => import('./ide/IdeWorkspace.js').then((module) => ({ default: module.IdeWorkspace })));
const SplitSessionPane = lazy(() => import('./SplitSessionPane.js').then((module) => ({ default: module.SplitSessionPane })));

type ResizeKind = 'sidebar' | 'activity' | 'ide-agent';

const DEFAULT_PANEL_WIDTHS: Record<'sidebar' | 'activity', number> = {
  sidebar: 248,
  activity: 356
};

const IDE_AGENT_WIDTH_KEY = 'pilot.ide.agentWidth';
const DEFAULT_IDE_AGENT_WIDTH = 390;

function readIdeAgentWidth(): number {
  try {
    const raw = Number(safeLocalStorage().getItem(IDE_AGENT_WIDTH_KEY));
    if (Number.isFinite(raw) && raw >= 300 && raw <= 680) return Math.round(raw);
  } catch (error) {
    console.debug('[ide-agent-width-read]', error);
  }
  return DEFAULT_IDE_AGENT_WIDTH;
}

function ThreadHypothesisBridge() {
  const showHypotheses = useStore((state) => Boolean(state.ui.showHypotheses));
  const hypotheses = useStore((state) => state.hypotheses);
  if (!showHypotheses) return null;
  return <HypothesisLedgerStrip hypotheses={hypotheses} />;
}

function IdeWorkspacePlaceholder({ failed = false }: { failed?: boolean }) {
  return (
    <div className="ide-workspace-placeholder" role={failed ? 'alert' : 'status'}>
      <span>{failed ? 'IDE 工作台加载失败，请重试或切回对话视角。' : '正在加载 AI-Native IDE 工作台…'}</span>
      {failed && (
        <ActionButton size="sm" variant="secondary" onClick={() => setWorkbenchIdeMode(false)}>
          返回对话视角
        </ActionButton>
      )}
    </div>
  );
}

function renderRootFallback(context: ErrorBoundaryFallbackContext) {
  return <RootErrorFallback {...context} />;
}

/** 应用外壳：左栏 + 主区（topbar / 通知 / 对话 / 输入） + 右侧工作区 + 弹层。 */
export default function App() {
  return (
    <UiProvider>
      <ErrorBoundary name="工作台" fallbackRender={renderRootFallback}>
        <Workbench />
      </ErrorBoundary>
    </UiProvider>
  );
}

function Workbench() {
  // 壳体网格仅订阅布局必需的标量切片，保持 60fps 零无关重渲染。
  const ready = useStore((state) => state.ready);
  const sidebarOpen = useStore((state) => state.ui.sidebarOpen);
  const inspectorOpen = useStore((state) => state.ui.inspectorOpen);
  const inspectorTab = useStore((state) => state.ui.inspectorTab);
  const showPet = useStore((state) => Boolean(state.ui.showPet));
  const ideMode = useStore((state) => Boolean(state.ui.ideMode));
  const sessionId = useStore((state) => state.sessionId);
  const splitCompareSessionId = useStore((state) => state.ui.splitCompareSessionId || null);
  const workbenchLayout = useStore((state) => state.ui.workbenchLayout || 'coding');
  const splitActive = !ideMode && Boolean(splitCompareSessionId) && splitCompareSessionId !== sessionId;
  const reviewExpanded = useStore((state) => !state.ui.ideMode && state.ui.reviewExpanded && state.ui.inspectorOpen && state.ui.inspectorTab === 'changes');

  const [workspaceOpen, setWorkspaceOpen] = useState(false);
  const [ideAgentOpen, setIdeAgentOpen] = useState(true);
  const [ideAgentWidth, setIdeAgentWidth] = useState(readIdeAgentWidth);
  const [narrowViewport, setNarrowViewport] = useState(() => window.matchMedia('(max-width: 960px)').matches);
  const [viewportWidth, setViewportWidth] = useState(() => window.innerWidth);
  /** 两侧面板宽度：拖过才写内联变量，没拖过就用 CSS 里的默认/自适应值。 */
  const [layout, setLayout] = useState(readLayout);
  const [resizing, setResizing] = useState<{ kind: ResizeKind; startX: number; startWidth: number } | null>(null);
  const appRef = useRef<HTMLDivElement>(null);

  useWorkbenchBridge(ready);
  useWorkbenchShortcuts();
  useDrawerFocusTrap(appRef, sidebarOpen, narrowViewport);

  useEffect(() => {
    const syncLayout = () => {
      const next = readWorkbenchLayout();
      useStore.getState().setUi((ui) => ({
        workbenchLayout: next,
        ideMode: next === 'knowledge' ? false : ui.ideMode,
        inspectorTab: next === 'knowledge' && (ui.inspectorTab === 'changes' || ui.inspectorTab === 'commands')
          ? 'products'
          : ui.inspectorTab
      }));
    };
    window.addEventListener(WORKBENCH_LAYOUT_EVENT, syncLayout);
    return () => window.removeEventListener(WORKBENCH_LAYOUT_EVENT, syncLayout);
  }, []);

  useEffect(() => {
    const narrow = window.matchMedia('(max-width: 960px)');
    let focusFrame = 0;
    const collapse = () => {
      setNarrowViewport(narrow.matches);
      if (!narrow.matches) return;
      const focusedInNavigation = document.activeElement?.closest('#sidebar');
      useStore.getState().setUi({ sidebarOpen: false });
      if (focusedInNavigation) {
        cancelAnimationFrame(focusFrame);
        focusFrame = requestAnimationFrame(() => document.getElementById('sidebar-toggle')?.focus());
      }
    };
    collapse();
    narrow.addEventListener('change', collapse);
    return () => {
      cancelAnimationFrame(focusFrame);
      narrow.removeEventListener('change', collapse);
    };
  }, []);

  useEffect(() => {
    const resize = () => setViewportWidth(window.innerWidth);
    window.addEventListener('resize', resize);
    return () => window.removeEventListener('resize', resize);
  }, []);

  /*
   * 两侧分栏拖拽：按下时记下起点与当前宽度，之后的 pointermove 在 window 上跟手，
   * 松手才把宽度落盘（拖动中每帧写 localStorage 没有意义）。
   */
  useEffect(() => {
    if (!resizing) return undefined;
    document.body.classList.add('is-resizing');
    const onMove = (event: PointerEvent) => {
      const appWidth = appRef.current?.getBoundingClientRect().width || window.innerWidth;
      if (resizing.kind === 'ide-agent') {
        const maxAgent = Math.max(320, Math.min(680, Math.round(appWidth * 0.52)));
        const nextW = Math.max(300, Math.min(maxAgent, Math.round(resizing.startWidth - (event.clientX - resizing.startX))));
        setIdeAgentWidth(nextW);
        return;
      }
      const sidebarWidth = resizing.kind === 'activity' && sidebarOpen
        ? appRef.current?.querySelector('.sidebar')?.getBoundingClientRect().width || 0
        : 0;
      const width = appWidth - sidebarWidth;
      const key = resizing.kind === 'sidebar' ? 'sidebarW' : 'activityW';
      setLayout((current) => ({
        ...current,
        [key]: dragWidth(resizing.kind, resizing.startWidth, event.clientX - resizing.startX, width)
      }));
    };
    const onUp = () => setResizing(null);
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onUp);
    window.addEventListener('pointercancel', onUp);
    return () => {
      document.body.classList.remove('is-resizing');
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onUp);
      window.removeEventListener('pointercancel', onUp);
    };
  }, [resizing, sidebarOpen]);

  useEffect(() => {
    if (!resizing && (layout.sidebarW || layout.activityW)) writeLayout(layout);
  }, [resizing, layout]);

  useEffect(() => {
    if (!resizing) safeLocalStorage().trySetItem(IDE_AGENT_WIDTH_KEY, String(ideAgentWidth));
  }, [resizing, ideAgentWidth]);

  function startResize(kind: ResizeKind, event: React.PointerEvent) {
    if (event.button !== undefined && event.button !== 0) return;
    event.preventDefault();
    if (kind === 'ide-agent') {
      const actualWidth = appRef.current?.querySelector('#thread-pane')?.getBoundingClientRect().width;
      setResizing({ kind, startX: event.clientX, startWidth: actualWidth || ideAgentWidth });
      return;
    }
    const app = appRef.current;
    const styles = app ? window.getComputedStyle(app) : null;
    const actualActivityWidth = app?.querySelector('.activity.inspector')?.getBoundingClientRect().width;
    const startWidth = kind === 'activity' && actualActivityWidth
      ? actualActivityWidth
      : parseFloat(styles?.getPropertyValue(`--${kind === 'sidebar' ? 'sidebar-w' : 'activity-w'}`) || '') || DEFAULT_PANEL_WIDTHS[kind];
    setResizing({ kind, startX: event.clientX, startWidth });
  }

  const appStyle: React.CSSProperties & { '--sidebar-w'?: string; '--activity-w'?: string } = {};
  if (layout.sidebarW) appStyle['--sidebar-w'] = `${layout.sidebarW}px`;
  const wideInspector = inspectorTab === 'browser' || inspectorTab === 'preview' || inspectorTab === 'files'
    || inspectorTab === 'commands' || inspectorTab === 'changes' || inspectorTab === 'products'
    || inspectorTab === 'agents';
  if (wideInspector && inspectorOpen) {
    const isBrowserTab = inspectorTab === 'browser';
    const minTarget = isBrowserTab ? 480 : 460;
    const maxTarget = isBrowserTab ? 640 : 580;
    const vwRatio = isBrowserTab ? 0.42 : 0.38;
    const available = narrowViewport
      ? Math.max(280, viewportWidth)
      : Math.min(1040, Math.max(280, viewportWidth - (sidebarOpen ? 240 : 0) - 420));
    const preferred = narrowViewport
      ? available
      : Math.min(maxTarget, Math.max(minTarget, Math.round(viewportWidth * vwRatio)));
    appStyle['--activity-w'] = `${Math.max(Math.min(minTarget, available), Math.min(available, layout.activityW || preferred))}px`;
  } else if (layout.activityW) {
    appStyle['--activity-w'] = `${layout.activityW}px`;
  }

  const stageStyle: React.CSSProperties & { '--ide-agent-w'?: string } = ideMode
    ? { '--ide-agent-w': `${ideAgentWidth}px` }
    : {};

  return (
    <div
      ref={appRef}
      data-workbench-layout={workbenchLayout}
      className={`app${sidebarOpen ? ' sidebar-open' : ' sidebar-collapsed'}${inspectorOpen && !ideMode ? '' : ' inspector-collapsed'}${inspectorTab === 'preview' && !ideMode ? ' inspector-preview' : ''}${resizing ? ' is-resizing' : ''}${reviewExpanded ? ' review-expanded' : ''}${ideMode ? ' ide-mode' : ''}`}
      style={appStyle}
    >
      <WallpaperBackdrop scope="workbench" />
      <DesktopRuntimeSync />
      {/* 各区块单独兜底：任何一块渲染异常都不该把整页卸载成白屏 */}
      <WindowChrome />
      <ErrorBoundary name="侧栏"><Sidebar /></ErrorBoundary>
      {sidebarOpen && (
        <ActionButton
          variant="ghost"
          className="sidebar-scrim"
          label="关闭导航"
          tabIndex={-1}
          onClick={() => useStore.getState().setUi({ sidebarOpen: false })}
        >
          {''}
        </ActionButton>
      )}
      <div
        id="gutter-left"
        className="gutter gutter-left"
        role="separator"
        aria-orientation="vertical"
        title="拖动调整会话栏宽度"
        onPointerDown={(event) => startResize('sidebar', event)}
      />
      <WorkbenchTopbar
        narrowViewport={narrowViewport}
        viewportWidth={viewportWidth}
        workspaceOpen={workspaceOpen}
        onOpenWorkspace={() => setWorkspaceOpen(true)}
      />
      <main className="main">
        <ConnectionBanner />
        <NoticeBanner />
        <BackgroundAttentionBar />
        <div
          className={`stage${ideMode ? ' is-ide-mode' : ''}${ideMode && !ideAgentOpen ? ' ide-agent-collapsed' : ''}${splitActive ? ' has-split-pane' : ''}`}
          style={stageStyle}
        >
          {ideMode && (
            <ErrorBoundary name="IDE 工作台" fallback={<IdeWorkspacePlaceholder failed />}>
              <Suspense fallback={<IdeWorkspacePlaceholder />}>
                <IdeWorkspace
                  agentOpen={ideAgentOpen}
                  onToggleAgent={() => setIdeAgentOpen((open) => !open)}
                  onOpenAgent={() => setIdeAgentOpen(true)}
                  onExitIdeMode={() => setWorkbenchIdeMode(false)}
                />
              </Suspense>
            </ErrorBoundary>
          )}
          {ideMode && ideAgentOpen && (
            <div
              id="ide-gutter-agent"
              className="ide-resize-handle ide-resize-handle--vertical"
              role="separator"
              aria-orientation="vertical"
              title="拖动调整右侧 Pilot Agent 宽度"
              onPointerDown={(event) => startResize('ide-agent', event)}
            />
          )}
          <section
            key="thread-pane"
            id="thread-pane"
            className={`thread-pane${ideMode ? ' is-ide-agent-pane' : ''}`}
            aria-hidden={ideMode && !ideAgentOpen ? true : undefined}
          >
            <WallpaperBackdrop scope="thread" />
            <ErrorBoundary name="本轮产出"><TurnOutputsStrip /></ErrorBoundary>
            <ErrorBoundary name="任务契约"><DeferredTaskContract /></ErrorBoundary>
            <ErrorBoundary name="消息流"><Thread /></ErrorBoundary>
            <ErrorBoundary name="假设账本"><ThreadHypothesisBridge /></ErrorBoundary>
            <ErrorBoundary name="输入框"><Composer /></ErrorBoundary>
          </section>
          {splitActive && splitCompareSessionId && (
            <div className="workbench-split-pane-host">
              <ErrorBoundary
                name="并排会话对照"
                onReset={() => useStore.getState().setUi({ splitCompareSessionId: null })}
              >
                <Suspense fallback={null}>
                  <SplitSessionPane
                    primarySessionId={sessionId}
                    compareSessionId={splitCompareSessionId}
                    onChangeCompareSession={(nextId) => useStore.getState().setUi({ splitCompareSessionId: nextId })}
                    onSwitchPrimary={(nextId) => {
                      useStore.getState().setUi({ splitCompareSessionId: sessionId || null });
                      void useStore.getState().activate(nextId);
                    }}
                    onClose={() => useStore.getState().setUi({ splitCompareSessionId: null })}
                  />
                </Suspense>
              </ErrorBoundary>
            </div>
          )}
          {!ideMode && (
            <div
              id="gutter-right"
              className="gutter gutter-right"
              role="separator"
              aria-orientation="vertical"
              title="拖动调整审阅面板宽度"
              onPointerDown={(event) => startResize('activity', event)}
            />
          )}
          {!ideMode && inspectorOpen && narrowViewport && (
            <ActionButton
              variant="ghost"
              className="inspector-scrim"
              label="关闭审阅面板"
              tabIndex={-1}
              onClick={() => useStore.getState().setUi({ inspectorOpen: false, reviewExpanded: false })}
            >
              {''}
            </ActionButton>
          )}
          {!ideMode && inspectorOpen && (
            <ErrorBoundary name="右侧面板" fallback={<InspectorPlaceholder failed />}>
              <Suspense fallback={<InspectorPlaceholder />}><Inspector /></Suspense>
            </ErrorBoundary>
          )}
        </div>
      </main>
      <SelectionQuote />
      {showPet && <ErrorBoundary name="桌宠"><PetCompanion /></ErrorBoundary>}
      <DeferredWorkspaceDialog open={workspaceOpen} onClose={() => setWorkspaceOpen(false)} />
      <WorkbenchDialogs />
      <ErrorBoundary name="结果通知"><DeferredNotifications /></ErrorBoundary>
      <ErrorBoundary name="弹层"><DeferredModals /></ErrorBoundary>
    </div>
  );
}
