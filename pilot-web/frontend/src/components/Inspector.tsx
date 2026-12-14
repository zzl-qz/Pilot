import { useEffect, useMemo, useRef, useState } from 'react';
import { DropdownMenu } from '@astryxdesign/core/DropdownMenu';
import { api } from '../api.js';
import { useStore } from '../store.js';
import { Icon } from './Icon.jsx';
import { ErrorBoundary } from './ErrorBoundary.jsx';
import { isCommandActive } from '../lib/command-tasks.js';
import { countChangeFiles } from '../lib/changes.js';
import { supportsAnchoredLayers } from '../lib/theme.js';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { SideChatPanel } from './SideChat.jsx';
import FileWorkbench from './files/FileWorkbench.js';
import ResearchPanel from './ResearchPanel.jsx';
import WorkProductsPanel from './WorkProductsPanel.jsx';

import { ActivityPanel, Filters } from './inspector/ActivityPanel.js';
import { ChangesPanel } from './inspector/ChangesPanel.js';
import { PreviewPanel } from './inspector/PreviewPanel.js';
import { CommandsPanel } from './inspector/CommandsPanel.js';
import { CapabilitiesPanel } from './inspector/CapabilitiesPanel.js';
import { ProjectInstructionsPanel } from './inspector/ProjectInstructionsPanel.js';
import { BrowserPanel } from './inspector/BrowserPanel.js';
import { WorkspaceOverviewPanel } from './inspector/WorkspaceOverviewPanel.js';
import { SubagentConsolePanel } from './inspector/SubagentConsolePanel.js';
import { PipelineLivePanel } from './inspector/PipelineLivePanel.js';
import { InteractiveTerminalPanel } from './terminal/InteractiveTerminalPanel.js';
import './inspector/inspector.css';

/** 顶部一级页签：右侧工作区单行顶栏，五大高频视图直达。 */
const TABS = [
  { id: 'changes', label: '变更', title: '工作区改动：逐个文件看差异、撤销与提交' },
  { id: 'preview', label: '文件', title: '工作区文件：只读预览与就地编辑' },
  { id: 'browser', label: '浏览器', title: '内置浏览器与智能体操控' },
  { id: 'commands', label: '命令', title: '命令任务、实时输出与停止' },
  { id: 'products', label: '成果', title: '交付文件、来源与技能审核' }
] as const;

/** 「⋯」里收的低频旁支视图：保持菜单首项为「能力」，与键盘导航契约一致。 */
const MORE_TABS = [
  { id: 'capabilities', label: '能力', title: '当前生效的工具、技能与 MCP 服务器' },
  { id: 'instructions', label: '项目说明', title: '编辑工作区根目录 AGENTS.md，查看 .pilot/rules 规则' },
  { id: 'terminal', label: '交互终端', title: '跨平台常驻交互式 PTY 终端（支持多标签与程序动态标题）' },
  { id: 'agents', label: '子代理操控台', title: '统一查看子代理状态、完整对话、待审批与就地操控' },
  { id: 'pipelines', label: '流水线直播', title: '查看 YAML 流水线实时阶段进度、卡点与步骤审批' },
  { id: 'activity', label: '活动', title: '事件时间线' },
  { id: 'research', label: '开源参考', title: '已阅读来源、复用决定与许可证说明' },
  { id: 'overview', label: '会话看板', title: '同一工作区里所有会话在做什么；只读汇总，改动仍回各自会话处理' },
  { id: 'files', label: '交付物工作台', title: '附件与交付物的高清预览、批注与版本回退' }
] as const;

const PRIMARY_TAB_IDS = new Set<string>(TABS.map((item) => item.id));

/** 面板标题：一级页签与旁支视图统一语义映射。 */
const PANEL_TITLES: Record<string, string> = {
  changes: '变更', preview: '文件', browser: '浏览器', commands: '命令', products: '成果',
  capabilities: '能力', instructions: '项目说明', terminal: '交互终端', agents: '子代理操控台', pipelines: '流水线直播', activity: '活动', research: '开源参考',
  overview: '会话看板', files: '交付物工作台', chat: '侧边对话'
};

export interface PrimaryTabDef {
  id: string;
  label: string;
  title: string;
}

const AGENTS_PRIMARY_TAB: PrimaryTabDef = {
  id: 'agents',
  label: '子代理',
  title: '在侧栏查看子代理对话与就地审批'
};

/** 选择器默认值必须稳定，否则每次返回新数组会让 zustand 反复触发重渲染。 */
const NO_TASKS: never[] = [];

export function selectVisiblePrimaryTabs(options: {
  workbenchLayout: 'coding' | 'knowledge';
  activeTab: string;
  hasChanges: boolean;
  hasPreview: boolean;
  hasBrowser: boolean;
  hasCommands: boolean;
  hasProducts: boolean;
  hasAgents?: boolean;
  keepChangesTab?: boolean;
}): PrimaryTabDef[] {
  const layoutAllowed: PrimaryTabDef[] = options.workbenchLayout === 'knowledge'
    ? TABS.filter((item) => item.id !== 'changes' && item.id !== 'commands')
    : [...TABS];
  const nonEmpty: Record<string, boolean> = {
    changes: options.hasChanges || Boolean(options.keepChangesTab),
    preview: options.hasPreview,
    // 浏览器是常驻入口：没有页面时也要能打开面板去启动，否则重启后用户找不到它。
    browser: options.hasBrowser || options.workbenchLayout !== 'knowledge',
    commands: options.hasCommands,
    products: options.hasProducts
  };
  const filtered = layoutAllowed.filter((item) => nonEmpty[item.id] || item.id === options.activeTab);
  if (options.hasAgents || options.activeTab === 'agents') {
    filtered.push(AGENTS_PRIMARY_TAB);
  }
  if (!filtered.length) {
    return layoutAllowed.filter((item) => item.id === (options.workbenchLayout === 'knowledge' ? 'products' : 'changes'));
  }
  const fallbackId = options.workbenchLayout === 'knowledge' ? 'products' : 'changes';
  if (!nonEmpty[fallbackId] && filtered.length === 1 && filtered[0].id === 'browser') {
    // 只剩常驻的浏览器页签时，还原「变更」作为默认入口，避免没有 diff 时面板一打开就是空浏览器。
    const fallbackEntry = layoutAllowed.find((item) => item.id === fallbackId);
    if (fallbackEntry) filtered.unshift(fallbackEntry);
  }
  return filtered;
}

/** 右侧工作区足够宽且从审阅路径点开文件时，并行展示「变更」与「文件」两栏；窄窗回退为单栏页签切换。 */
export function shouldSplitChangesAndPreview(options: {
  inspectorWidth: number;
  activeTab: string;
  hasChangesTab: boolean;
  hasPreview: boolean;
  returnInspectorTab?: string | null;
}): boolean {
  return (
    options.inspectorWidth >= 820
    && options.hasChangesTab
    && options.hasPreview
    && options.returnInspectorTab === 'changes'
    && (options.activeTab === 'preview' || options.activeTab === 'changes')
  );
}

/** 右侧工作区：紧凑单行顶栏（一级页签 + 侧边对话 / 更多视图 / 关闭），保持内容区完整宽度。 */
export function Inspector() {
  const tab = useStore((state) => state.ui.inspectorTab);
  const open = useStore((state) => state.ui.inspectorOpen);
  const selectedSubagentId = useStore((state) => state.ui.selectedSubagentId ?? null);
  const returnInspectorTab = useStore((state) => state.ui.returnInspectorTab ?? null);
  const sessionId = useStore((state) => state.sessionId);
  const workspace = useStore((state) => state.workspace);
  const workbenchLayout = useStore((state) => state.ui.workbenchLayout || 'coding');
  const changeCount = useStore((state) => countChangeFiles(state.changeReport).display);
  const hasRunChanges = useStore((state) => Boolean(state.runChanges?.files?.length));
  const hasPreview = useStore((state) => Boolean(state.ui.previewPath || state._previewData));
  const hasCommands = useStore((state) => (state.commandTasks || NO_TASKS).length > 0);
  const agentsMap = useStore((state) => state.agents);
  const pendingApprovalsMap = useStore((state) => state.pendingApprovals);
  const agentList = Object.values(agentsMap || {});
  const hasAgents = agentList.length > 0;
  const agentsNeedAttention = agentList.some((item) => item.status === 'waiting_approval' || item.status === 'running')
    || Object.values(pendingApprovalsMap || {}).some((entry) => Boolean((entry as { agentId?: string; agent?: string }).agentId || (entry as { agent?: string }).agent));
  const hasThreadProducts = useStore((state) => state.thread.rows.some((row) => (
    row.type === 'turn' && (
      row.tools.some((tool) => String(tool?.name || '').toLowerCase() === 'publish_artifact')
      || Boolean(row.blocks?.some((block) => String(block.toolCall?.name || '').toLowerCase() === 'publish_artifact'))
    )
  )));
  const lastRunId = useStore((state) => state.lastRunId);
  const asideRef = useRef<HTMLElement>(null);
  const [inspectorWidth, setInspectorWidth] = useState(0);
  const [changesVisited, setChangesVisited] = useState(() => tab === 'changes');
  const [fetchedProductsCount, setFetchedProductsCount] = useState(0);

  useEffect(() => {
    setChangesVisited(tab === 'changes');
  }, [sessionId]);

  useEffect(() => {
    if (tab === 'changes') setChangesVisited(true);
  }, [tab]);

  useEffect(() => {
    if (!open) {
      setInspectorWidth(0);
      return;
    }
    const el = asideRef.current;
    if (!el) return;
    const measure = () => setInspectorWidth(Math.round(el.getBoundingClientRect().width || 0));
    measure();
    if (typeof ResizeObserver !== 'function') return;
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, [open]);

  useEffect(() => {
    if (!open || !sessionId) {
      setFetchedProductsCount(0);
      return;
    }
    const controller = new AbortController();
    api.workProducts(sessionId, controller.signal)
      .then((items) => {
        if (!controller.signal.aborted && Array.isArray(items)) { setFetchedProductsCount(items.length); }
      })
      .catch(() => {});
    return () => controller.abort();
  }, [open, sessionId, lastRunId, hasThreadProducts]);

  const browserBusy = useStore((state) => Boolean(state.ui.browserDot) || state.ui.mirror.mode === 'live');
  const hasBrowser = useStore((state) => Boolean(
    state.ui.browserDot
    || state.ui.mirror.mode === 'live'
    || state.ui.mirror.url
    || (state.ui.mirror.tabs?.length ?? 0) > 0
    || state.ui.browserStatus?.paused
    || state.ui.browserStatus?.agentControlled
  ));
  const keepChangesTab = workbenchLayout !== 'knowledge'
    && (changesVisited || returnInspectorTab === 'changes');
  const visiblePrimaryTabs = selectVisiblePrimaryTabs({
    workbenchLayout,
    activeTab: tab,
    hasChanges: changeCount > 0 || hasRunChanges,
    hasPreview,
    hasBrowser,
    hasCommands,
    hasProducts: hasThreadProducts || fetchedProductsCount > 0,
    hasAgents,
    keepChangesTab
  });
  // 未产生内容的一级视图从菜单仍能首次打开，内容出现后才占用页签。
  const visibleMoreTabs = [
    MORE_TABS[0],
    ...TABS.filter(item => !visiblePrimaryTabs.some(visible => visible.id === item.id)
      && !(workbenchLayout === 'knowledge' && (item.id === 'changes' || item.id === 'commands'))),
    ...MORE_TABS.slice(1).filter(item => !(workbenchLayout === 'knowledge' && item.id === 'terminal')
      && !(item.id === 'agents' && visiblePrimaryTabs.some(visible => visible.id === 'agents')))
  ];
  const navRef = useRef<HTMLDivElement>(null);
  const lastPrimaryTabRef = useRef<string>(workbenchLayout === 'knowledge' ? 'products' : 'changes');
  const [moreOpen, setMoreOpen] = useState(false);
  const anchored = supportsAnchoredLayers();

  const isPrimaryTab = PRIMARY_TAB_IDS.has(tab) || tab === 'agents';
  const hasChangesTab = visiblePrimaryTabs.some((item) => item.id === 'changes');
  const splitReviewPreview = workbenchLayout !== 'knowledge' && shouldSplitChangesAndPreview({
    inspectorWidth,
    activeTab: tab,
    hasChangesTab,
    hasPreview,
    returnInspectorTab
  });
  const keepChangesMounted = workbenchLayout !== 'knowledge'
    && (tab === 'changes' || splitReviewPreview || changesVisited || returnInspectorTab === 'changes');

  useEffect(() => {
    if (isPrimaryTab) lastPrimaryTabRef.current = tab;
    else if (workbenchLayout === 'knowledge' && ['commands', 'changes'].includes(lastPrimaryTabRef.current)) {
      lastPrimaryTabRef.current = 'products';
    }
  }, [isPrimaryTab, tab, workbenchLayout]);

  // 切换后将当前常用页签滚回可见区域；切入旁支视图时回到最左，保证「变更」起首可见。
  useEffect(() => {
    const nav = navRef.current;
    if (!nav) return;
    const active = nav.querySelector<HTMLElement>('[aria-selected="true"]');
    if (active) active.scrollIntoView?.({ block: 'nearest', inline: 'nearest' });
    else nav.scrollTo?.({ left: 0, behavior: 'auto' });
  }, [tab, visiblePrimaryTabs.length]);

  if (!open) return null;

  const panelTitle = PANEL_TITLES[tab] || '工作区';
  const sideChatOpen = tab === 'chat';
  const moreActive = !isPrimaryTab && MORE_TABS.some((item) => item.id === tab);
  const openTab = (id: string) => useStore.getState().setUi({ inspectorTab: id });

  return (
    <aside ref={asideRef} id="activity" className={`activity inspector is-open${tab === 'products' ? ' products-inspector' : ''}`} aria-label="工作区面板">
      <div className="inspector-main">
        <header className="inspector-header">
          <div className="inspector-header-nav">
            {!isPrimaryTab ? (
              <div className="inspector-subview-bar">
                <IconActionButton
                  size="sm"
                  variant="ghost"
                  className="inspector-back-btn"
                  label={`返回${PANEL_TITLES[lastPrimaryTabRef.current] || '主视图'}`}
                  title={`返回${PANEL_TITLES[lastPrimaryTabRef.current] || '主视图'}`}
                  icon={<RailIcon id="back" />}
                  onClick={() => openTab(lastPrimaryTabRef.current)}
                />
                <div className="inspector-subview-pill" title={panelTitle}>
                  <RailIcon id={tab} />
                  <strong id="inspector-title" className="inspector-subview-label">{panelTitle}</strong>
                </div>
              </div>
            ) : (
              <div
                id="panel-tabs"
                role="tablist"
                aria-label="工作区面板"
                aria-orientation="horizontal"
                className="inspector-tabs"
                ref={navRef}
                onKeyDown={(event) => {
                  const keys = ['ArrowLeft', 'ArrowRight', 'Home', 'End'];
                  if (!keys.includes(event.key)) return;
                  event.preventDefault();
                  const buttons = [...(navRef.current?.querySelectorAll<HTMLElement>('[role="tab"]') || [])];
                  const index = buttons.findIndex((button) => button === event.target);
                  const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1 : (index + (event.key === 'ArrowRight' ? 1 : -1) + buttons.length) % buttons.length;
                  buttons[next].click();
                  buttons[next].focus();
                }}
              >
                {visiblePrimaryTabs.map((item) => {
                  const active = tab === item.id;
                  return (
                    <ActionButton
                      key={item.id}
                      variant="ghost"
                      size="sm"
                      className={`inspector-tab${active ? ' is-on' : ''}`}
                      role="tab"
                      id={`inspector-tab-${item.id}`}
                      aria-controls={`inspector-panel-${item.id}`}
                      tabIndex={active ? 0 : -1}
                      title={item.title}
                      label={item.label}
                      aria-selected={active}
                      onClick={() => openTab(item.id)}
                    >
                      <span id={active ? 'inspector-title' : undefined} className="inspector-tab-label">{item.label}</span>
                      {item.id === 'changes' && <ChangeBadge />}
                      {item.id === 'browser' && browserBusy && <span className="tab-dot is-live" aria-hidden="true" />}
                      {item.id === 'commands' && <CommandDot />}
                      {item.id === 'agents' && agentsNeedAttention && <span className="tab-dot is-pulse" aria-hidden="true" />}
                    </ActionButton>
                  );
                })}
              </div>
            )}
          </div>

          <div className="inspector-header-actions">
            <span className="inspector-header-sep" aria-hidden="true" />
            <IconActionButton
              size="sm"
              variant="ghost"
              className="inspector-side-chat-btn"
              active={sideChatOpen}
              label="侧边对话"
              title="侧边对话：从当前任务分叉问一句"
              icon={<RailIcon id="chat" />}
              onClick={() => openTab(sideChatOpen ? lastPrimaryTabRef.current : 'chat')}
            />
            <div className="inspector-more-menu" data-workbench-menu-open={moreOpen || undefined}>
              <DropdownMenu
                placement="below"
                alignment="end"
                menuWidth={176}
                presentation={anchored ? 'popover' : 'bottom-sheet'}
                isMenuOpen={moreOpen}
                onOpenChange={setMoreOpen}
                renderTrigger={(props) => (
                  <IconActionButton
                    {...props}
                    size="sm"
                    variant="ghost"
                    className="inspector-more-btn"
                    active={moreActive}
                    label="更多视图"
                    title="更多视图"
                    icon={<RailIcon id="more" />}
                    onKeyDown={(event) => {
                      props.onKeyDown(event);
                      if (!anchored && !moreOpen && event.key === 'ArrowDown' && !event.nativeEvent.isComposing && event.keyCode !== 229) {
                        event.preventDefault();
                        setMoreOpen(true);
                      }
                    }}
                  />
                )}
                items={visibleMoreTabs.map((item) => ({
                  id: item.id,
                  label: item.label,
                  icon: <RailIcon id={item.id} />,
                  onClick: () => openTab(item.id)
                }))}
              />
            </div>
            <IconActionButton
              size="sm"
              variant="ghost"
              className="inspector-close-btn"
              label="关闭工作区面板"
              title="关闭工作区面板"
              icon={<Icon name="close" />}
              onClick={() => useStore.getState().setUi({ inspectorOpen: false, reviewExpanded: false })}
            />
          </div>
        </header>
        {tab === 'activity' && <div className="inspector-head"><Filters /></div>}
        <div
          className={`inspector-body${splitReviewPreview ? ' is-split-review' : ''}`}
          id={`inspector-panel-${tab}`}
          role="tabpanel"
          aria-labelledby="inspector-title"
        >
          {/* 每个面板单独兜底：某个页签渲染出错时只废掉这一块，别把整页卸载成白屏 */}
          {keepChangesMounted && (
            <div
              className={`inspector-pane-slot${splitReviewPreview ? ' is-split-changes' : tab !== 'changes' ? ' is-hidden' : ''}`}
              hidden={!splitReviewPreview && tab !== 'changes'}
              aria-hidden={!splitReviewPreview && tab !== 'changes' ? true : undefined}
            >
              <ErrorBoundary name="变更" onReset={() => useStore.getState().setUi({ inspectorTab: 'changes' })}>
                <ChangesPanel />
              </ErrorBoundary>
            </div>
          )}
          {(splitReviewPreview || tab !== 'changes') && (
            <div className={`inspector-pane-slot${splitReviewPreview ? ' is-split-preview' : ''}`}>
              <ErrorBoundary
                key={splitReviewPreview ? 'preview' : tab}
                name={splitReviewPreview ? '文件' : (panelTitle || '面板')}
                onReset={() => useStore.getState().setUi({ inspectorTab: 'changes' })}
              >
                {splitReviewPreview ? <PreviewPanel /> : (
                  <>
                    {tab === 'chat' && <SideChatPanel />}
                    {tab === 'preview' && <PreviewPanel />}
                    {tab === 'commands' && <CommandsPanel />}
                    {tab === 'capabilities' && <CapabilitiesPanel />}
                    {tab === 'instructions' && <ProjectInstructionsPanel />}
                    {tab === 'terminal' && <InteractiveTerminalPanel sessionId={sessionId} workspace={workspace} compact />}
                    {tab === 'agents' && (
                      <SubagentConsolePanel
                        sessionId={sessionId}
                        initialAgentId={selectedSubagentId}
                        onSelectAgent={(agentId) => useStore.getState().setUi({ selectedSubagentId: agentId })}
                      />
                    )}
                    {tab === 'pipelines' && <PipelineLiveInspectorBridge sessionId={sessionId} />}
                    {tab === 'overview' && <WorkspaceOverviewPanel />}
                    {tab === 'browser' && <BrowserPanel toolsMenuOpen={moreOpen} />}
                    {tab === 'products' && <WorkProductsPanel />}
                    {tab === 'files' && <FileWorkbench key={sessionId} />}
                    {tab === 'research' && <ResearchPanel />}
                    {tab === 'activity' && <ActivityPanel />}
                  </>
                )}
              </ErrorBoundary>
            </div>
          )}
        </div>
      </div>
    </aside>
  );
}

function RailIcon({ id }: { id: string }) {
  const common = { viewBox: '0 0 16 16', width: 15, height: 15, 'aria-hidden': true };
  const stroke = { fill: 'none', stroke: 'currentColor', strokeWidth: '1.4', strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const };
  if (id === 'products') return <svg {...common}><path d="M2.5 3.5h11v2.4h-11zM3.5 5.9v6.6h9V5.9M6.5 8.6h3" {...stroke} /></svg>;
  if (id === 'research') return <svg {...common}><path d="M8 4C6 2.5 3 3 2 3v9c2-.5 4-.5 6 1 2-1.5 4-1.5 6-1V3c-2-.5-4-.5-6 1Zm0 0v9" {...stroke} /></svg>;
  if (id === 'chat') return <svg {...common}><path d="M3 3.5h10v7H6.2L3 12.8z" {...stroke} /></svg>;
  if (id === 'changes') return <svg {...common}><circle cx="4.6" cy="3.8" r="1.3" {...stroke} /><circle cx="4.6" cy="12.2" r="1.3" {...stroke} /><circle cx="11.4" cy="7" r="1.3" {...stroke} /><path d="M4.6 5.1v5.8M4.6 8h5.5" {...stroke} /></svg>;
  if (id === 'preview') return <svg {...common}><path d="M4 2.6h5l3 3v7.8H4zM9 2.6v3h3M6.2 8h3.6M6.2 10.4h2.4" {...stroke} /></svg>;
  if (id === 'commands' || id === 'terminal') return <svg {...common}><path d="M3.5 5.2 6.2 8 3.5 10.8M7.4 11h5" {...stroke} /></svg>;
  if (id === 'capabilities') return <svg {...common}><circle cx="8" cy="8" r="2" {...stroke} /><path d="M8 2.8v1.6M8 11.6v1.6M2.8 8h1.6M11.6 8h1.6" {...stroke} /></svg>;
  if (id === 'instructions') return <svg {...common}><path d="M4 2.8h6l2.5 2.5v7.9H4zM10 2.8v2.5h2.5M5.8 8h4.4M5.8 10.6h3" {...stroke} /></svg>;
  if (id === 'agents') return <svg {...common}><circle cx="6" cy="5.5" r="2" {...stroke} /><circle cx="11.5" cy="6.5" r="1.5" {...stroke} /><path d="M2.8 12.6c.4-2 1.8-3.1 3.2-3.1s2.8 1.1 3.2 3.1M9.8 12.2c.3-1.3 1.2-2.1 2.2-2.1.7 0 1.4.4 1.8 1.2" {...stroke} /></svg>;
  if (id === 'pipelines') return <svg {...common}><circle cx="3.5" cy="8" r="1.4" {...stroke} /><circle cx="8" cy="4.5" r="1.4" {...stroke} /><circle cx="12.5" cy="8" r="1.4" {...stroke} /><path d="M4.8 7.2 6.8 5.4M9.2 5.4l2 1.8" {...stroke} /></svg>;
  if (id === 'browser') return <svg {...common}><circle cx="8" cy="8" r="5" {...stroke} /><path d="M3 8h10M8 3c1.6 1.8 1.6 8.2 0 10M8 3c-1.6 1.8-1.6 8.2 0 10" {...stroke} /></svg>;
  if (id === 'overview') return <svg {...common}><rect x="2.5" y="3" width="4.4" height="10" rx="1" {...stroke} /><rect x="9.1" y="3" width="4.4" height="6.5" rx="1" {...stroke} /></svg>;
  if (id === 'files') return <svg {...common}><path d="M2.8 4.4h4l1.3 1.4h5.1v6.8H2.8z" {...stroke} /></svg>;
  if (id === 'activity') return <svg {...common}><path d="M2.5 8h2.4l1.6-3.4 2.6 6.8L10.8 8h2.7" {...stroke} /></svg>;
  if (id === 'back') return <svg {...common}><path d="M9.8 3.8 5.6 8l4.2 4.2" {...stroke} /></svg>;
  return (
    <svg {...common}>
      <circle cx="3.6" cy="8" r="1.15" fill="currentColor" />
      <circle cx="8" cy="8" r="1.15" fill="currentColor" />
      <circle cx="12.4" cy="8" r="1.15" fill="currentColor" />
    </svg>
  );
}

function ChangeBadge() {
  const count = useStore((state) => countChangeFiles(state.changeReport).display);
  return count ? <span className="tab-count">{count > 99 ? '99+' : count}</span> : null;
}

/** 有命令还在跑时页签上点一下：不用切过去也知道后台没空着。 */
function CommandDot() {
  const tasks = useStore((state) => state.commandTasks || NO_TASKS);
  return tasks.some((task) => isCommandActive(task)) ? <span className="tab-dot is-pulse" aria-hidden="true" /> : null;
}

function PipelineLiveInspectorBridge({ sessionId }: { sessionId: string | null }) {
  const windowEvents = useStore((state) => state.thread.windowEvents);
  const pipelineEvents = useMemo(
    () => windowEvents.filter((event) => event.type === 'pipeline.updated'),
    [windowEvents]
  );
  return <PipelineLivePanel sessionId={sessionId} events={pipelineEvents} />;
}
