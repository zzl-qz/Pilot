import { Kbd } from '@astryxdesign/core/Kbd';
import { useStore } from '../../store.js';
import { countChangeFiles } from '../../lib/changes.js';
import { PILOT_GITHUB_URL, openExternalUrl } from '../../lib/external-links.js';
import { altShortcut, platformModifier, shortcut } from '../../lib/interaction.js';
import { Icon } from '../Icon.jsx';
import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';
import { RunStatus } from './RunStatus.js';
import { WorkbenchOverview } from './WorkbenchOverview.js';
import { setWorkbenchIdeMode } from './useWorkbenchShell.js';

interface WorkbenchTopbarProps {
  narrowViewport: boolean;
  viewportWidth: number;
  workspaceOpen: boolean;
  onOpenWorkspace: () => void;
}

const REVIEW_PANE_ICON = (
  <svg viewBox="0 0 16 16" aria-hidden="true">
    <path d="M2.5 3.5h11v9h-11zM9.5 3.5v9" stroke="currentColor" strokeWidth="1.4" fill="none" strokeLinejoin="round" />
  </svg>
);

/** 工作台顶部 44px 工具栏：严格标量 selector 订阅，三平台无边框安全区由 CSS 驱动。 */
export function WorkbenchTopbar({
  narrowViewport,
  viewportWidth,
  workspaceOpen,
  onOpenWorkspace
}: WorkbenchTopbarProps) {
  const sidebarOpen = useStore((state) => state.ui.sidebarOpen);
  const agentsDockOpen = useStore((state) => state.ui.agentsDockOpen);
  const sessionTitle = useStore((state) => state.sessionTitle);
  const workspace = useStore((state) => state.workspace);
  const agentCount = useStore((state) => Object.keys(state.agents || {}).length);
  const refreshing = useStore((state) => state.ui.refreshing);
  const syncError = useStore((state) => state.ui.syncError);
  const inspectorOpen = useStore((state) => state.ui.inspectorOpen);
  const ideMode = useStore((state) => Boolean(state.ui.ideMode));
  const workbenchLayout = useStore((state) => state.ui.workbenchLayout || 'coding');
  const splitCompareSessionId = useStore((state) => state.ui.splitCompareSessionId || null);
  const sessionId = useStore((state) => state.sessionId);
  const sessions = useStore((state) => state.sessions);
  const activeSession = sessions.find((item) => item.id === sessionId);
  const isScratchSession = Boolean(activeSession?.scratch);
  const isKnowledgeLayout = workbenchLayout === 'knowledge';
  const trackedCount = useStore((state) => countChangeFiles(state.changeReport).tracked);
  const untrackedCount = useStore((state) => countChangeFiles(state.changeReport).untracked);
  const sandboxEnabled = useStore((state) => Boolean(state.sandboxEnabled));
  const sandboxStatus = useStore((state) => state.sandboxStatus || '');
  const changeCount = trackedCount > 0 ? trackedCount : untrackedCount;
  const ideModeShortcut = platformModifier() === '⌘' ? '⌘⇧E' : 'Ctrl+Shift+E';

  const workspaceShort = workspace ? workspace.split(/[\\/]/).filter(Boolean).pop() || workspace : '选择工作区';
  let badgeAriaLabel = `${untrackedCount} 个未跟踪文件`;
  if (trackedCount > 0) {
    const untrackedSuffix = untrackedCount > 0 ? `，另有 ${untrackedCount} 个未跟踪` : '';
    badgeAriaLabel = `${trackedCount} 个文件改动${untrackedSuffix}`;
  }
  const reviewShortcutText = `${altShortcut('R')} / ${shortcut('J')}`;
  const reviewTooltip = changeCount > 0
    ? `审阅面板 · ${badgeAriaLabel} (${reviewShortcutText})`
    : `审阅面板 (${reviewShortcutText})`;
  const reviewBadge = changeCount > 0 ? (
    <span className="review-count-badge tabular-nums" aria-label={badgeAriaLabel}>
      {changeCount > 99 ? '99+' : changeCount}
    </span>
  ) : null;

  return (
    <header className="topbar">
      <div className="topbar-leading">
        <div className="shell-brand">
          <img className="logo" src="/favicon.svg" alt="" aria-hidden="true" />
          <strong>Pilot</strong>
        </div>
        <IconActionButton
          id="sidebar-toggle"
          className="workbench-control sidebar-toggle-btn"
          variant="ghost"
          size="sm"
          label={sidebarOpen ? '收起侧栏' : '展开侧栏'}
          icon={<Icon name="sidebar" />}
          title={`${sidebarOpen ? '收起侧栏' : '展开侧栏'} (${shortcut('B')})`}
          aria-expanded={sidebarOpen}
          aria-controls="sidebar"
          onClick={() => useStore.getState().setUi((ui) => ({ sidebarOpen: !ui.sidebarOpen }))}
        />
      </div>

      <div className="crumbs">
        <ActionButton
          id="workspace-name"
          className="crumb-root workbench-control"
          variant="ghost"
          size="sm"
          label={workspace ? `切换工作区：${workspaceShort}` : '选择工作区'}
          icon={<Icon name="folder" />}
          isIconOnly={viewportWidth <= 600}
          title={workspace || '选择工作区'}
          aria-haspopup="dialog"
          aria-expanded={workspaceOpen}
          onClick={onOpenWorkspace}
        >
          {workspaceShort}
        </ActionButton>
        <span className="crumb-sep" aria-hidden="true">/</span>
        <h1 id="crumb-title" className="crumb-title" title={sessionTitle}>{sessionTitle || '新任务'}</h1>
      </div>

      <div className="topbar-right">
        {isScratchSession && (
          <ActionButton
            id="topbar-scratch-finish"
            className="workbench-control"
            variant="subtle"
            size="xs"
            label="整理随手会话"
            title="查看临时目录文件，导出、转为项目或清理随手会话"
            onClick={() => useStore.getState().setUi({ scratchModalOpen: true })}
          >
            整理随手会话
          </ActionButton>
        )}
        {!isKnowledgeLayout && (
          <div className="workbench-mode-switch" role="group" aria-label="对话与 IDE 双视角切换">
            <ActionButton
              id="workbench-mode-chat"
              className={`workbench-mode-btn${!ideMode ? ' is-selected' : ''}`}
              variant="ghost"
              size="xs"
              active={!ideMode}
              title={`对话视角 (${ideModeShortcut})`}
              onClick={() => setWorkbenchIdeMode(false)}
            >
              对话
            </ActionButton>
            <ActionButton
              id="workbench-mode-ide"
              className={`workbench-mode-btn${ideMode ? ' is-selected' : ''}`}
              variant="ghost"
              size="xs"
              active={ideMode}
              icon={<Icon name="code" />}
              title={`AI-Native IDE 视角 (${ideModeShortcut})`}
              onClick={() => setWorkbenchIdeMode(true)}
            >
              IDE
            </ActionButton>
          </div>
        )}
        {isKnowledgeLayout && (
          <ActionButton
            id="topbar-knowledge-badge"
            className="workbench-control"
            variant="ghost"
            size="xs"
            label="当前为知识工作布局，点击前往外观设置切换"
            title="知识工作布局已隐藏 Git/IDE/命令；点击可切回编码工作台"
            onClick={() => useStore.getState().setUi({ settingsOpen: true, settingsSection: 'appearance' })}
          >
            知识工作
          </ActionButton>
        )}
        {!ideMode && sessions.length > 1 && sessionId && (
          <ActionButton
            id="topbar-split-toggle"
            className="workbench-control"
            variant={splitCompareSessionId ? 'secondary' : 'ghost'}
            size="xs"
            active={Boolean(splitCompareSessionId)}
            label={splitCompareSessionId ? '关闭双会话并排对照' : '并排对照另一会话'}
            title={splitCompareSessionId ? '关闭右侧对照分屏' : '打开双会话并排对照与 Worktree 差异'}
            onClick={() => {
              if (splitCompareSessionId) {
                useStore.getState().setUi({ splitCompareSessionId: null });
                return;
              }
              const preferred = activeSession?.forkedFromSessionId
                || sessions.find((item) => item.id !== sessionId && !item.archived)?.id
                || null;
              if (preferred) {
                useStore.getState().setUi({ splitCompareSessionId: preferred, ideMode: false });
              }
            }}
          >
            并排
          </ActionButton>
        )}
        {agentCount > 0 && (
          <ActionButton
            id="agents-chip"
            className="workbench-agents tabular-nums"
            variant="subtle"
            size="sm"
            label={`子智能体 · ${agentCount}`}
            title="查看本对话的子智能体"
            aria-expanded={agentsDockOpen}
            aria-controls="agents-dock"
            onClick={() => useStore.getState().setUi({ agentsDockOpen: !useStore.getState().ui.agentsDockOpen })}
          />
        )}
        <ActionButton
          id="topbar-spotlight"
          className="topbar-spotlight"
          variant="subtle"
          size="sm"
          label="打开命令面板"
          title={`搜索会话与快捷命令 (${shortcut('K')})`}
          icon={<Icon name="search" />}
          endContent={<Kbd keys="mod+k" className="topbar-spotlight-kbd" />}
          onClick={() => useStore.getState().setUi({ paletteOpen: true })}
        >
          命令
        </ActionButton>
        <IconActionButton
          id="refresh-workbench"
          className="workbench-control"
          variant="ghost"
          size="sm"
          label="刷新工作台数据"
          icon={<Icon name="refresh" />}
          aria-busy={Boolean(refreshing)}
          isDisabled={Boolean(refreshing)}
          title={syncError ? `同步失败：${syncError}，点击重试` : '刷新工作台数据，保留草稿与附件 (F5)'}
          onClick={() => useStore.getState().refreshWorkbench()}
        />
      </div>
      <div className="topbar-status">
        {sandboxEnabled && (
          <StatusPill
            id="topbar-sandbox-badge"
            tone="ok"
            size="sm"
            className="topbar-sandbox-badge"
            title={sandboxStatus || '已启用 OS 命令沙箱隔离'}
          >
            沙箱隔离
          </StatusPill>
        )}
        <RunStatus />
        <ActionButton
          id="toggle-activity"
          className={`workbench-control workbench-review${changeCount > 0 ? ' has-changes' : ''}`}
          variant={inspectorOpen ? 'secondary' : 'ghost'}
          size="sm"
          label="切换审阅面板"
          icon={narrowViewport ? <>{REVIEW_PANE_ICON}{reviewBadge}</> : REVIEW_PANE_ICON}
          endContent={!narrowViewport ? (
            <span className="topbar-review-end">
              {reviewBadge}
              <Kbd keys="alt+r" className="topbar-review-kbd" />
            </span>
          ) : undefined}
          isIconOnly={narrowViewport}
          aria-pressed={inspectorOpen}
          title={reviewTooltip}
          onClick={() => {
            if (useStore.getState().ui.ideMode) {
              setWorkbenchIdeMode(false);
              useStore.getState().setUi((ui) => ({
                inspectorOpen: true,
                inspectorTab: changeCount > 0 ? 'changes' : (ui.inspectorTab || 'changes')
              }));
              return;
            }
            useStore.getState().setUi((ui) => {
              if (ui.inspectorOpen) return { inspectorOpen: false, reviewExpanded: false };
              const inspectorTab = changeCount > 0 ? 'changes' : (ui.inspectorTab || 'changes');
              return narrowViewport
                ? { inspectorOpen: true, inspectorTab, sidebarOpen: false }
                : { inspectorOpen: true, inspectorTab };
            });
          }}
        >
          审阅
        </ActionButton>
        <WorkbenchOverview narrow={narrowViewport} />
        <IconActionButton
          id="topbar-github-link"
          className="workbench-control"
          variant="ghost"
          size="sm"
          label="打开 Pilot GitHub 仓库"
          title="查看 Pilot GitHub 开源仓库 (zzl-qz/Pilot)"
          icon={<Icon name="github" />}
          onClick={() => {
            void openExternalUrl(PILOT_GITHUB_URL).then((result) => {
              if (!result.ok && result.message) useStore.getState().showNotice(result.message);
            });
          }}
        />
      </div>
    </header>
  );
}
