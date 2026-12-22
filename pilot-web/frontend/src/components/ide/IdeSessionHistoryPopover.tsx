import { useEffect, useMemo, useRef, useState, type RefObject } from 'react';
import type { SessionSummary } from '../../types/core.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { filterHistorySessions } from '../../lib/ide/ide-agent-tabs.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.jsx';
import { SessionMenu, type SessionAction } from '../SessionMenu.jsx';
import {
  SESSION_STATUS_LABELS,
  SessionStatusGlyph,
  formatCompactSessionTime,
  resolveSessionStatusVisual
} from '../session/SessionStatusGlyph.js';
import { ActionButton } from '../ui/ActionButton.js';
import { IconActionButton } from '../ui/IconActionButton.js';

interface IdeSessionHistoryPopoverProps {
  workspace: string;
  activeSessionId: string | null;
  openTabIds: readonly string[];
  triggerRef: RefObject<HTMLDivElement | null>;
  onSelectSession: (id: string) => void;
  onOpenSidebar: () => void;
  onClose: () => void;
  onAction: (action: SessionAction) => void;
}

function shortWorkspaceName(workspace?: string): string {
  if (!workspace) return '';
  const parts = workspace.split(/[\\/]/).filter(Boolean);
  return parts[parts.length - 1] || workspace;
}

function isInsideExternalOverlay(target: Element | null): boolean {
  if (!target) return false;
  return Boolean(
    target.closest('[role="menu"], .modal, dialog[open], [data-astryx-portal]')
  );
}

export function shouldHistoryPopoverHandleEnter(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null;
  if (!el) return true;
  if (el.closest?.('button, [role="button"], [role="menuitem"], a[href]')) return false;
  const tag = el.tagName?.toUpperCase();
  if (tag === 'BUTTON' || tag === 'A') return false;
  return true;
}

/** IDE 右侧 Agent 顶栏历史会话浮层：搜索 + 当前项目/全部切换 + 键盘导航 + SessionMenu 复用。 */
export function IdeSessionHistoryPopover({
  workspace,
  activeSessionId,
  openTabIds,
  triggerRef,
  onSelectSession,
  onOpenSidebar,
  onClose,
  onAction
}: IdeSessionHistoryPopoverProps) {
  const sessions = useStore((state) => state.sessions);
  const sideChats = useStore((state) => state.sideChats.items);
  const globalApprovals = useStore((state) => state.globalPendingApprovals);
  const globalQuestions = useStore((state) => state.globalPendingQuestions);

  const hasWorkspace = Boolean(workspace.trim());
  const [scope, setScope] = useState<'workspace' | 'all'>(hasWorkspace ? 'workspace' : 'all');
  const [query, setQuery] = useState('');
  const [highlightIndex, setHighlightIndex] = useState(0);

  const popoverRef = useRef<HTMLDivElement | null>(null);
  const searchInputRef = useRef<HTMLInputElement | null>(null);

  const openTabSet = useMemo(() => new Set(openTabIds), [openTabIds]);
  const sideChatIds = useMemo(() => sideChats.map((item) => item.id), [sideChats]);
  const approvalSessionIds = useMemo(
    () => new Set(globalApprovals.map((item) => item.sessionId).filter(Boolean)),
    [globalApprovals]
  );
  const questionSessionIds = useMemo(
    () => new Set(globalQuestions.map((item) => item.sessionId).filter(Boolean)),
    [globalQuestions]
  );

  const items = useMemo<SessionSummary[]>(
    () => filterHistorySessions(sessions, {
      scope: hasWorkspace ? scope : 'all',
      workspace,
      query,
      sideChatIds,
      activeSessionId
    }),
    [sessions, hasWorkspace, scope, workspace, query, sideChatIds, activeSessionId]
  );

  const clampedIndex = items.length > 0 ? Math.min(highlightIndex, items.length - 1) : -1;

  useEffect(() => {
    const frame = requestAnimationFrame(() => searchInputRef.current?.focus());
    return () => cancelAnimationFrame(frame);
  }, []);

  useEffect(() => {
    if (typeof document === 'undefined') return undefined;
    const onPointerDown = (event: PointerEvent) => {
      const target = event.target as Element | null;
      if (!target) return;
      if (popoverRef.current?.contains(target)) return;
      if (triggerRef.current?.contains(target)) return;
      if (isInsideExternalOverlay(target)) return;
      onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (isImeComposing(event)) return;
      if (event.key !== 'Escape') return;
      // 若浮层内部正展开某个 SessionMenu，先由其自行消化 Escape
      if (popoverRef.current?.querySelector('[data-workbench-menu-open="true"]')) return;
      if (document.querySelector('dialog[open], .modal')) return;
      event.preventDefault();
      event.stopPropagation();
      onClose();
    };
    document.addEventListener('pointerdown', onPointerDown, true);
    document.addEventListener('keydown', onKeyDown, true);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown, true);
      document.removeEventListener('keydown', onKeyDown, true);
    };
  }, [onClose, triggerRef]);

  const handleListKeyDown = (event: React.KeyboardEvent) => {
    if (isImeComposing(event)) return;
    if (event.key === 'ArrowDown') {
      if (items.length === 0) return;
      event.preventDefault();
      setHighlightIndex((prev) => (prev + 1) % items.length);
      return;
    }
    if (event.key === 'ArrowUp') {
      if (items.length === 0) return;
      event.preventDefault();
      setHighlightIndex((prev) => (prev - 1 + items.length) % items.length);
      return;
    }
    if (event.key === 'Enter') {
      if (!shouldHistoryPopoverHandleEnter(event.target)) return;
      if (clampedIndex < 0 || !items[clampedIndex]) return;
      event.preventDefault();
      onSelectSession(items[clampedIndex].id);
    }
  };

  const effectiveScope = hasWorkspace ? scope : 'all';

  return (
    <div
      id="ide-agent-history-popover"
      ref={popoverRef}
      className="ide-history-popover"
      role="dialog"
      aria-label="历史会话"
      data-workbench-menu-open="true"
      onKeyDown={handleListKeyDown}
    >
      <div className="ide-history-head">
        <div className="ide-history-search">
          <Icon name="search" className="ide-history-search-icon" />
          <input
            ref={searchInputRef}
            id="ide-history-search-input"
            type="text"
            className="ide-history-search-input"
            placeholder="搜索历史会话…"
            aria-label="搜索历史会话"
            autoComplete="off"
            spellCheck={false}
            value={query}
            onChange={(event) => {
              setQuery(event.target.value);
              setHighlightIndex(0);
            }}
          />
          {query && (
            <IconActionButton
              size="xs"
              variant="ghost"
              className="ide-history-search-clear"
              label="清空搜索"
              title="清空搜索"
              icon={<Icon name="close" />}
              onClick={() => {
                setQuery('');
                setHighlightIndex(0);
                searchInputRef.current?.focus();
              }}
            />
          )}
        </div>
        {hasWorkspace && (
          <div className="ide-history-scope" role="group" aria-label="会话范围">
            <ActionButton
              id="ide-history-scope-workspace"
              size="xs"
              variant="ghost"
              active={effectiveScope === 'workspace'}
              className="ide-history-scope-btn"
              onClick={() => {
                setScope('workspace');
                setHighlightIndex(0);
              }}
            >
              当前项目
            </ActionButton>
            <ActionButton
              id="ide-history-scope-all"
              size="xs"
              variant="ghost"
              active={effectiveScope === 'all'}
              className="ide-history-scope-btn"
              onClick={() => {
                setScope('all');
                setHighlightIndex(0);
              }}
            >
              全部
            </ActionButton>
          </div>
        )}
      </div>

      <ul className="ide-history-list" role="listbox" aria-label="历史会话列表">
        {items.map((session, index) => {
          const isCurrent = session.id === activeSessionId;
          const isOpenTab = !isCurrent && openTabSet.has(session.id);
          const isHighlighted = index === clampedIndex;
          const hasApproval = approvalSessionIds.has(session.id);
          const hasQuestion = questionSessionIds.has(session.id);
          const rawStatus = String(session.status || '').trim().toLowerCase();
          let resolvedStatus = rawStatus;
          if (hasApproval) resolvedStatus = 'waiting_approval';
          else if (hasQuestion) resolvedStatus = 'waiting_question';
          const visual = resolveSessionStatusVisual(resolvedStatus, hasApproval, hasQuestion);
          const statusLabel = SESSION_STATUS_LABELS[resolvedStatus] || '';
          const title = session.title || '未命名对话';
          const timeText = formatCompactSessionTime(session.updatedAt || session.createdAt);
          const wsShort = effectiveScope === 'all' ? shortWorkspaceName(session.workspace) : '';
          const rowCls = [
            'ide-history-row',
            isHighlighted ? 'is-highlighted' : '',
            isCurrent ? 'is-current' : ''
          ].filter(Boolean).join(' ');

          return (
            <li
              key={session.id}
              className={rowCls}
              role="option"
              aria-selected={isCurrent}
              onMouseEnter={() => setHighlightIndex(index)}
            >
              <SessionMenu session={session} onAction={onAction}>
                <ActionButton
                  variant="ghost"
                  size="sm"
                  width="100%"
                  className={`ide-history-item${isCurrent ? ' is-current' : ''}`}
                  label={title}
                  title={[title, statusLabel ? `状态：${statusLabel}` : '', session.workspace || ''].filter(Boolean).join('\n')}
                  onClick={() => onSelectSession(session.id)}
                >
                  <span className="ide-history-item-main">
                    {visual.glyph !== 'none' && (
                      <SessionStatusGlyph kind={visual.glyph} tone={visual.tone} label={statusLabel} />
                    )}
                    {visual.glyph === 'none' && session.unread && (
                      <span className="ide-agent-tab-unread-dot" title="未读" aria-label="未读" />
                    )}
                    <span className="ide-history-item-title">{title}</span>
                    {isCurrent && <span className="ide-history-badge is-current">当前</span>}
                    {isOpenTab && <span className="ide-history-badge">已打开</span>}
                  </span>
                  <span className="ide-history-item-meta">
                    {wsShort && <span className="ide-history-ws">{wsShort}</span>}
                    {timeText && <span className="ide-history-time tabular-nums">{timeText}</span>}
                  </span>
                </ActionButton>
              </SessionMenu>
            </li>
          );
        })}
        {items.length === 0 && (
          <li className="ide-history-empty" role="status">
            {query.trim() ? `没有匹配「${query.trim()}」的会话` : '当前范围内暂无历史会话'}
          </li>
        )}
      </ul>

      <div className="ide-history-foot">
        <ActionButton
          id="ide-history-open-sidebar"
          variant="ghost"
          size="xs"
          width="100%"
          className="ide-history-footer-btn"
          icon={<Icon name="sidebar" />}
          onClick={onOpenSidebar}
        >
          打开完整会话列表
        </ActionButton>
      </div>
    </div>
  );
}
