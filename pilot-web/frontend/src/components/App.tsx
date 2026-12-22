import React, { lazy, Suspense, useEffect, useRef, useState } from 'react';
import { useStore } from '../store.js';
import { dragWidth, fitWorkbench, LAYOUT_LIMITS, readLayout, writeLayout } from '../lib/layout.js';
import { safeLocalStorage } from '../lib/safe-storage.js';
import { UiProvider } from './UiProvider.js';
import { Sidebar } from './Sidebar.jsx';
import { Thread } from './Thread.jsx';
import { Composer } from './Composer.jsx';
import { HypothesisLedgerStrip } from './HypothesisLedgerStrip.js';
import { SelectionQuote } from './SelectionQuote.jsx';
import { PetCompanion } from './PetCompanion.js';
import { ErrorBoundary, type ErrorBoundaryFallbackContext } from './ErrorBoundary.jsx';
import { RootErrorFallback } from './RootErrorFallback.js';
import { ActionButton } from './ui/ActionButton.js';
import { WorkbenchTopbar } from './shell/WorkbenchTopbar.js';
import { IdeAgentHeader } from './ide/IdeAgentHeader.js';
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
  const ideAgentOpen = useStore((state) => state.ui.ideAgentOpen !== false);
  const sessionId = useStore((state) => state.sessionId);
  const splitCompareSessionId = useStore((state) => state.ui.splitCompareSessionId || null);
  const workbenchLayout = useStore((state) => state.ui.workbenchLayout || 'coding');
  const splitActive = !ideMode && Boolean(sessionId && splitCompareSessionId) && splitCompareSessionId !== sessionId;
  const reviewExpanded = useStore((state) => !state.ui.ideMode && state.ui.reviewExpanded && state.ui.inspectorOpen && state.ui.inspectorTab === 'changes');

  const [workspaceOpen, setWorkspaceOpen] = useState(false);
  const [ideAgentWidth, setIdeAgentWidth] = useState(readIdeAgentWidth);
  const [narrowViewport, setNarrowViewport] = useState(() => window.matchMedia('(max-width: 960px)').matches);
  const [viewportWidth, setViewportWidth] = useState(() => window.innerWidth);
  /** 两侧面板宽度：拖过才写内联变量，没拖过就用 CSS 里的默认/自适应值。 */
  const [layout, setLayout] = useState(readLayout);
  const [resizing, setResizing] = useState<{ kind: ResizeKind; startX: number; startWidth: number } | null>(null);
  const appRef = useRef<HTMLDivElement>(null);

  const sidebarDrawer = ideMode || narrowViewport;

  useWorkbenchBridge(ready);
  useWorkbenchShortcuts();
  useDrawerFocusTrap(appRef, sidebarOpen, sidebarDrawer);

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

  const wideInspector = ['preview', 'files', 'commands', 'changes', 'products', 'agents'].includes(inspectorTab);
  let preferred = DEFAULT_PANEL_WIDTHS.activity;
  if (inspectorTab === 'browser') preferred = Math.max(480, Math.min(640, Math.round(viewportWidth * 0.42)));
  else if (wideInspector) preferred = Math.max(460, Math.min(580, Math.round(viewportWidth * 0.38)));
  const reviewVisible = inspectorOpen && !ideMode;
  const fit = fitWorkbench(viewportWidth, layout, sidebarOpen && !reviewExpanded && !ideMode, reviewVisible, preferred);

  /*
   * 两侧分栏拖拽：按下时记下起点与当前宽度，之后的 pointermove 在 window 上跟手，
   * 松手才把宽度落盘（拖动中每帧写 localStorage 没有意义）。
   */
  useEffect(() => {
    if (!resizing) return undefined;
    document.body.classList.add('is-resizing');
    const onMove = (event: PointerEvent) => {
      if (resizing.kind === 'ide-agent') {
        const appWidth = appRef.current?.getBoundingClientRect().width || window.innerWidth;
        const maxAgent = Math.max(320, Math.min(680, Math.round(appWidth * 0.52)));
        const nextW = Math.max(300, Math.min(maxAgent, Math.round(resizing.startWidth - (event.clientX - resizing.startX))));
        setIdeAgentWidth(nextW);
        return;
      }
      const width = resizing.kind === 'sidebar' ? fit.sidebarLimit : fit.stage;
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
  }, [resizing, fit.sidebarLimit, fit.stage]);

  useEffect(() => {
    if (!resizing) writeLayout(layout);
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
    // 展开动画尚未结束时，分隔条已经位于目标位置。
    setResizing({ kind, startX: event.clientX, startWidth: fit[kind] });
  }

  const appStyle: React.CSSProperties & { '--sidebar-w'?: string; '--activity-w'?: string } = {};
  if (!narrowViewport) {
    appStyle['--sidebar-w'] = fit.sidebar + 'px';
    if (reviewVisible) appStyle['--activity-w'] = fit.activity + 'px';
  }

  const drawer = narrowViewport && reviewVisible;
  const compactSplit = splitActive && (narrowViewport || fit.content < 760);
  const hideComparison = reviewExpanded || (compactSplit && reviewVisible);
  const soloComparison = compactSplit && !hideComparison;

  useEffect(() => {
    if (!drawer && !soloComparison) return;
    const trigger = document.getElementById(drawer ? 'toggle-activity' : 'topbar-split-toggle');
    // 面板按需加载，让焦点留在可见的开关，避免停在遮罩后的编辑区。
    if (document.activeElement === document.body || document.activeElement?.closest('#thread-pane')) trigger?.focus();
    return () => {
      if (document.activeElement === document.body) trigger?.focus();
    };
  }, [drawer, soloComparison]);

  function resizeByKey(kind: 'sidebar' | 'activity', event: React.KeyboardEvent) {
    const max = kind === 'sidebar' ? fit.sidebarMax : fit.activityMax;
    const min = LAYOUT_LIMITS[kind][0];
    const step = kind === 'activity' ? -16 : 16;
    let width = fit[kind];
    if (event.key === 'ArrowLeft') width -= step;
    else if (event.key === 'ArrowRight') width += step;
    else if (event.key === 'Home') width = min;
    else if (event.key === 'End') width = max;
    else return;
    event.preventDefault();
    setLayout(current => ({ ...current, [kind === 'sidebar' ? 'sidebarW' : 'activityW']: Math.min(max, Math.max(min, width)) }));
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
      {sidebarOpen && sidebarDrawer && (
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
        className={`gutter gutter-left${resizing?.kind === 'sidebar' ? ' is-dragging' : ''}`}
        role="separator"
        aria-orientation="vertical"
        title="拖动或用左右方向键调整会话栏宽度，双击恢复默认"
          tabIndex={0}
          aria-label="会话栏宽度"
          aria-controls="sidebar"
          aria-valuemin={LAYOUT_LIMITS.sidebar[0]}
          aria-valuemax={fit.sidebarMax}
          aria-valuenow={fit.sidebar}
          onKeyDown={(event) => resizeByKey('sidebar', event)}
          onDoubleClick={() => setLayout(current => ({ ...current, sidebarW: null }))}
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
                  onToggleAgent={() => useStore.getState().setUi((ui) => {
                    const next = ui.ideAgentOpen === false;
                    return { ideAgentOpen: next, ideAgentHistoryOpen: next ? ui.ideAgentHistoryOpen : false };
                  })}
                  onOpenAgent={() => useStore.getState().setUi({ ideAgentOpen: true })}
                  onExitIdeMode={() => setWorkbenchIdeMode(false)}
                />
              </Suspense>
            </ErrorBoundary>
          )}
          {ideMode && ideAgentOpen && (
            <div
              id="ide-gutter-agent"
              className={`ide-resize-handle ide-resize-handle--vertical${resizing?.kind === 'ide-agent' ? ' is-dragging' : ''}`}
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
            hidden={soloComparison}
            inert={drawer || soloComparison}
            aria-hidden={ideMode && !ideAgentOpen ? true : undefined}
          >
            <WallpaperBackdrop scope="thread" />
            {ideMode && (
              <ErrorBoundary name="Agent 会话顶栏">
                <IdeAgentHeader />
              </ErrorBoundary>
            )}
            <ErrorBoundary name="任务契约"><DeferredTaskContract /></ErrorBoundary>
            <ErrorBoundary name="消息流"><Thread /></ErrorBoundary>
            <ErrorBoundary name="假设账本"><ThreadHypothesisBridge /></ErrorBoundary>
            <ErrorBoundary name="输入框"><Composer /></ErrorBoundary>
          </section>
          {splitActive && splitCompareSessionId && (
            <div className="workbench-split-pane-host" hidden={hideComparison} data-solo={soloComparison || undefined}>
              <ErrorBoundary
                name="并排会话对照"
                onReset={() => useStore.getState().setUi({ splitCompareSessionId: null })}
              >
                <Suspense fallback={null}>
                  <SplitSessionPane
                    key={JSON.stringify([sessionId, splitCompareSessionId])}
                    primarySessionId={sessionId}
                    compareSessionId={splitCompareSessionId}
                    onChangeCompareSession={(nextId) => useStore.getState().setUi({ splitCompareSessionId: nextId })}
                    onSwitchPrimary={(nextId) => {
                      void useStore.getState().activate(nextId, { compareWith: compactSplit ? null : sessionId });
                    }}
                    onClose={() => {
                      useStore.getState().setUi({ splitCompareSessionId: null });
                      document.getElementById('topbar-split-toggle')?.focus();
                    }}
                  />
                </Suspense>
              </ErrorBoundary>
            </div>
          )}
          {!ideMode && (
            <div
              id="gutter-right"
              className={`gutter gutter-right${resizing?.kind === 'activity' ? ' is-dragging' : ''}`}
              role="separator"
              aria-orientation="vertical"
              title="拖动或用左右方向键调整审阅面板宽度，双击恢复默认"
              tabIndex={0}
              aria-label="审阅面板宽度"
              aria-controls="activity"
              aria-valuemin={LAYOUT_LIMITS.activity[0]}
              aria-valuemax={fit.activityMax}
              aria-valuenow={fit.activity}
              onKeyDown={(event) => resizeByKey('activity', event)}
              onDoubleClick={() => setLayout(current => ({ ...current, activityW: null }))}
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
