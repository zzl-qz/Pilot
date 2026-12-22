import { Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { SessionSummary } from '../../types/core.js';
import { formatShortcutSpec } from '../../lib/ide/ide-keymap.js';
import {
  DRAFT_AGENT_TAB_ID,
  closeAgentTab,
  hasBackgroundActivity,
  normalizeAgentWorkspaceKey,
  readAgentTabs,
  syncOpenTabsWithActive,
  writeAgentTabs
} from '../../lib/ide/ide-agent-tabs.js';
import { lazyPreloadable } from '../../lib/lazy-preload.js';
import { useStore } from '../../store.js';
import { ErrorBoundary } from '../ErrorBoundary.jsx';
import { Icon } from '../Icon.jsx';
import { SessionMenu, type SessionAction } from '../SessionMenu.jsx';
import {
  SESSION_STATUS_LABELS,
  SessionStatusGlyph,
  resolveSessionStatusVisual
} from '../session/SessionStatusGlyph.js';
import { triggerIdeAgentNewSession } from './ide-agent-actions.js';
import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';
import { IdeSessionHistoryPopover } from './IdeSessionHistoryPopover.js';
import { scrollActiveChildIntoView, useHorizontalWheelScroll } from './ide-scroll-strip.js';
import './ide-agent-header.css';

const SessionActionDialog = lazyPreloadable(
  () => import('../SessionActionDialog.jsx').then((m) => ({ default: m.SessionActionDialog })),
  { idle: true }
);

function areStringArraysEqual(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i += 1) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

/**
 * Cursor 风格 IDE 模式右侧 36px Agent 顶栏：
 * 左侧为横向可滚动的会话标签条，右侧为新建 / 历史浮层 / 当前会话菜单 / 收起面板四个紧凑图标按钮。
 */
export function IdeAgentHeader() {
  const sessionId = useStore((state) => state.sessionId);
  const sessionTitle = useStore((state) => state.sessionTitle);
  const workspace = useStore((state) => state.workspace);
  const currentProjectId = useStore((state) => state.currentProjectId);
  const draftSession = useStore((state) => state.draftSession);
  const running = useStore((state) => state.running);
  const hasRun = useStore((state) => state.hasRun);
  const sessions = useStore((state) => state.sessions);
  const sideChats = useStore((state) => state.sideChats.items);
  const globalApprovals = useStore((state) => state.globalPendingApprovals);
  const globalQuestions = useStore((state) => state.globalPendingQuestions);
  const localApprovalsCount = useStore((state) => Object.keys(state.pendingApprovals || {}).length);
  const localQuestionsCount = useStore((state) => Object.keys(state.pendingQuestions || {}).length);
  const historyOpen = useStore((state) => Boolean(state.ui.ideAgentHistoryOpen));

  const effectiveWorkspace = workspace || draftSession?.workspace || '';
  const workspaceKey = normalizeAgentWorkspaceKey(effectiveWorkspace);
  const hasDraft = Boolean(!sessionId && draftSession);
  const activeTabId = sessionId || (hasDraft ? DRAFT_AGENT_TAB_ID : null);

  const [tabStore, setTabStore] = useState<{ key: string; ids: string[] }>(() => ({
    key: workspaceKey,
    ids: readAgentTabs(effectiveWorkspace)
  }));
  const [action, setAction] = useState<SessionAction | null>(null);

  const tabsTrackRef = useRef<HTMLDivElement | null>(null);
  const historyHostRef = useRef<HTMLDivElement | null>(null);

  const baseTabIds = useMemo(
    () => (tabStore.key === workspaceKey ? tabStore.ids : readAgentTabs(effectiveWorkspace)),
    [tabStore, workspaceKey, effectiveWorkspace]
  );

  const sideChatIdSet = useMemo(() => new Set(sideChats.map((item) => item.id)), [sideChats]);

  const sessionMap = useMemo(() => {
    const map = new Map<string, SessionSummary>();
    for (const item of sessions) {
      if (item && item.id) map.set(item.id, item);
    }
    return map;
  }, [sessions]);

  const validSessionIds = useMemo(() => {
    const valid = new Set<string>();
    for (const item of sessions) {
      if (!item || !item.id || item.archived || sideChatIdSet.has(item.id)) continue;
      valid.add(item.id);
    }
    return valid;
  }, [sessions, sideChatIdSet]);

  // 列表尚未拉回时保留已有标签，避免冷启动瞬间误清已持久化标签
  const effectiveValidIds = sessions.length > 0 ? validSessionIds : new Set(baseTabIds);

  const displayTabIds = useMemo(
    () => syncOpenTabsWithActive(baseTabIds, sessionId, hasDraft, effectiveValidIds),
    [baseTabIds, sessionId, hasDraft, effectiveValidIds]
  );

  useEffect(() => {
    if (tabStore.key !== workspaceKey || !areStringArraysEqual(tabStore.ids, displayTabIds)) {
      setTabStore({ key: workspaceKey, ids: displayTabIds });
    }
    writeAgentTabs(effectiveWorkspace, displayTabIds);
  }, [workspaceKey, effectiveWorkspace, displayTabIds, tabStore]);

  const tabSignature = `${displayTabIds.length}:${displayTabIds.join('|')}`;
  const overflow = useHorizontalWheelScroll(tabsTrackRef, tabSignature);

  useEffect(() => {
    if (!activeTabId) return;
    scrollActiveChildIntoView(tabsTrackRef.current, '.ide-agent-tab.is-active');
  }, [activeTabId, displayTabIds.length]);

  const approvalSessionIds = useMemo(() => {
    const ids = new Set<string>();
    for (const item of globalApprovals) if (item.sessionId) ids.add(item.sessionId);
    if (sessionId && localApprovalsCount > 0) ids.add(sessionId);
    return ids;
  }, [globalApprovals, sessionId, localApprovalsCount]);

  const questionSessionIds = useMemo(() => {
    const ids = new Set<string>();
    for (const item of globalQuestions) if (item.sessionId) ids.add(item.sessionId);
    if (sessionId && localQuestionsCount > 0) ids.add(sessionId);
    return ids;
  }, [globalQuestions, sessionId, localQuestionsCount]);

  const hasBgActivity = useMemo(
    () => hasBackgroundActivity(
      sessions,
      displayTabIds,
      sessionId,
      effectiveWorkspace,
      approvalSessionIds,
      questionSessionIds
    ),
    [sessions, displayTabIds, sessionId, effectiveWorkspace, approvalSessionIds, questionSessionIds]
  );

  const activeSession = sessionId ? sessionMap.get(sessionId) ?? null : null;

  const showAction = useCallback((next: SessionAction) => {
    setAction((current) => current ?? next);
  }, []);

  const handleSelectTab = useCallback((id: string) => {
    if (id === DRAFT_AGENT_TAB_ID) return;
    const store = useStore.getState();
    store.setUi({ ideAgentHistoryOpen: false });
    if (id !== store.sessionId) {
      void store.activate(id);
    }
  }, []);

  const handleCloseTab = useCallback((targetId: string) => {
    const result = closeAgentTab(displayTabIds, targetId, activeTabId);
    setTabStore({ key: workspaceKey, ids: result.nextOpenIds });
    writeAgentTabs(effectiveWorkspace, result.nextOpenIds);

    const store = useStore.getState();
    if (result.shouldStartNew || result.nextActiveId === DRAFT_AGENT_TAB_ID) {
      store.startNewSession({
        projectId: currentProjectId ?? draftSession?.projectId ?? null,
        workspace: effectiveWorkspace || null
      });
      requestAnimationFrame(() => useStore.getState().composerApi?.focus());
      return;
    }
    if (result.nextActiveId && result.nextActiveId !== store.sessionId) {
      void store.activate(result.nextActiveId);
    }
  }, [displayTabIds, activeTabId, workspaceKey, effectiveWorkspace, currentProjectId, draftSession?.projectId]);

  const handleSelectHistorySession = useCallback((id: string) => {
    const store = useStore.getState();
    store.setUi({ ideAgentHistoryOpen: false, ideAgentOpen: true });
    if (id !== store.sessionId) {
      void store.activate(id);
    }
  }, []);

  const handleOpenSidebar = useCallback(() => {
    useStore.getState().setUi({ sidebarOpen: true, ideAgentHistoryOpen: false });
  }, []);

  const handleToggleHistory = useCallback(() => {
    useStore.getState().setUi((ui) => ({ ideAgentHistoryOpen: !ui.ideAgentHistoryOpen }));
  }, []);

  const newSessionHint = `${formatShortcutSpec('Mod+N')} / ${formatShortcutSpec('Alt+Shift+N')}`;
  const historyHint = formatShortcutSpec('Mod+Alt+L');
  const toggleAgentHint = formatShortcutSpec('Mod+Shift+L');
  const isSingleTab = displayTabIds.length <= 1;
  const tabsTrackCls = [
    'ide-agent-tabs',
    isSingleTab ? 'is-single' : '',
    overflow.overflowLeft ? 'is-overflow-left' : '',
    overflow.overflowRight ? 'is-overflow-right' : ''
  ].filter(Boolean).join(' ');

  return (
    <header id="ide-agent-header" className="ide-agent-header" aria-label="Agent 会话顶栏">
      <div
        ref={tabsTrackRef}
        className={tabsTrackCls}
        role="tablist"
        aria-label="已打开 Agent 会话标签"
      >
        {displayTabIds.map((tabId) => {
          const isDraft = tabId === DRAFT_AGENT_TAB_ID;
          const isActive = tabId === activeTabId;
          const item = isDraft ? null : sessionMap.get(tabId) ?? null;
          const isBlankSession = isDraft || Boolean(item?.isBlank && !(isActive && (running || hasRun)));
          let title = '新会话';
          if (!isBlankSession) {
            if (isActive && sessionTitle) title = sessionTitle;
            else title = item?.title || '未命名对话';
          }

          const hasApproval = !isDraft && approvalSessionIds.has(tabId);
          const hasQuestion = !isDraft && questionSessionIds.has(tabId);
          let resolvedStatus = isDraft ? 'idle' : String(item?.status || '').trim().toLowerCase();
          if (isActive && running) resolvedStatus = 'running';
          if (hasApproval) resolvedStatus = 'waiting_approval';
          else if (hasQuestion) resolvedStatus = 'waiting_question';

          const visual = resolveSessionStatusVisual(resolvedStatus, hasApproval, hasQuestion);
          const statusLabel = SESSION_STATUS_LABELS[resolvedStatus] || '';
          const isUnread = Boolean(!isDraft && item?.unread && !isActive);
          const tooltip = [title, statusLabel ? `状态：${statusLabel}` : ''].filter(Boolean).join(' · ');
          const tabCls = [
            'ide-agent-tab',
            isActive ? 'is-active' : '',
            isUnread ? 'is-unread' : ''
          ].filter(Boolean).join(' ');
          const showCloseAlways = isActive && displayTabIds.length > 1;
          const allowClose = !(isSingleTab && isBlankSession);

          return (
            <div
              key={tabId}
              className={tabCls}
              data-agent-tab-id={tabId}
              onAuxClick={(event) => {
                if (event.button === 1 && allowClose) {
                  event.preventDefault();
                  handleCloseTab(tabId);
                }
              }}
            >
              <ActionButton
                role="tab"
                variant="ghost"
                size="xs"
                aria-selected={isActive}
                className={`ide-agent-tab-btn${isActive ? ' is-active' : ''}`}
                label={title}
                title={tooltip}
                onClick={() => handleSelectTab(tabId)}
              >
                {visual.glyph !== 'none' && (
                  <SessionStatusGlyph kind={visual.glyph} tone={visual.tone} label={statusLabel} />
                )}
                {visual.glyph === 'none' && isUnread && (
                  <span className="ide-agent-tab-unread-dot" title="未读" aria-label="未读" />
                )}
                <span className="ide-agent-tab-title">{title}</span>
              </ActionButton>
              {allowClose && (
                <IconActionButton
                  size="xs"
                  variant="ghost"
                  className={`ide-agent-tab-close${showCloseAlways ? ' is-visible' : ''}`}
                  label={`关闭标签 ${title}`}
                  title={`关闭标签 ${title}`}
                  icon={<Icon name="close" />}
                  onClick={(event) => {
                    event.stopPropagation();
                    handleCloseTab(tabId);
                  }}
                />
              )}
            </div>
          );
        })}
      </div>

      <div className="ide-agent-actions">
        <IconActionButton
          id="ide-agent-new-session"
          size="xs"
          variant="ghost"
          className="ide-agent-action-btn"
          label="新建会话"
          title={`新建会话 (${newSessionHint})`}
          icon={<Icon name="plus" />}
          onClick={triggerIdeAgentNewSession}
        />

        <div ref={historyHostRef} className="ide-agent-history-host">
          <IconActionButton
            id="ide-agent-history-btn"
            size="xs"
            variant="ghost"
            active={historyOpen}
            className={`ide-agent-action-btn${hasBgActivity ? ' has-activity' : ''}`}
            label={hasBgActivity ? '历史会话（当前项目有后台活跃会话）' : '历史会话'}
            title={`历史会话 (${historyHint})`}
            aria-haspopup="dialog"
            aria-expanded={historyOpen}
            aria-controls="ide-agent-history-popover"
            icon={<Icon name="clock" />}
            onClick={handleToggleHistory}
          />
          {historyOpen && (
            <IdeSessionHistoryPopover
              workspace={effectiveWorkspace}
              activeSessionId={sessionId}
              openTabIds={displayTabIds}
              triggerRef={historyHostRef}
              onSelectSession={handleSelectHistorySession}
              onOpenSidebar={handleOpenSidebar}
              onClose={() => useStore.getState().setUi({ ideAgentHistoryOpen: false })}
              onAction={showAction}
            />
          )}
        </div>

        {activeSession ? (
          <SessionMenu
            session={activeSession}
            onAction={showAction}
            triggerId="ide-agent-session-menu"
            triggerClassName="ide-agent-action-btn"
            triggerSize="xs"
            triggerTitle="当前会话操作"
          />
        ) : (
          <IconActionButton
            id="ide-agent-session-menu"
            size="xs"
            variant="ghost"
            className="ide-agent-action-btn"
            label="当前会话操作"
            title="发送消息创建会话后可使用更多操作"
            disabled
            icon={<Icon name="more" />}
          />
        )}

        <IconActionButton
          id="ide-agent-close-btn"
          size="xs"
          variant="ghost"
          className="ide-agent-action-btn"
          label="收起 Agent 面板"
          title={`收起 Agent 面板 (${toggleAgentHint})`}
          icon={<Icon name="close" />}
          onClick={() => useStore.getState().setUi({ ideAgentOpen: false, ideAgentHistoryOpen: false })}
        />
      </div>

      {action && (
        <ErrorBoundary name="会话操作" onReset={() => setAction(null)}>
          <Suspense fallback={null}>
            <SessionActionDialog action={action} onClose={() => setAction(null)} />
          </Suspense>
        </ErrorBoundary>
      )}
    </header>
  );
}
