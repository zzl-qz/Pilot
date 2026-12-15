import type { SessionSummary } from '../types/core.js';
import type { UiState } from '../types/store.js';
import { Kbd } from '@astryxdesign/core/Kbd';
import { TextInput } from '@astryxdesign/core/TextInput';
import { memo, Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { apiJson } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { shortcut } from '../lib/interaction.js';
import { useStore } from '../store.js';
import { groupSessionsByProject } from '../lib/project/sessions.js';
import { sideChatsFor } from '../lib/side-chat.js';
import { Icon } from './Icon.jsx';
import { SessionMenu, type SessionAction } from './SessionMenu.jsx';
import { ErrorBoundary } from './ErrorBoundary.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';
import { StatusPill } from './ui/StatusPill.js';
import './sidebar.css';
import { lazyPreloadable } from '../lib/lazy-preload.js';

const WorkspaceTree = lazyPreloadable(() => import('./files/WorkspaceTree.jsx').then((m) => ({ default: m.WorkspaceTree })), { idle: true });
const SessionActionDialog = lazyPreloadable(() => import('./SessionActionDialog.jsx').then((m) => ({ default: m.SessionActionDialog })), { idle: true });

type SessionFilter = 'all' | 'running' | 'pending' | 'unread';

const SESSION_STATUS_LABELS: Record<string, string> = {
  running: '执行中',
  waiting_approval: '等待批准',
  waiting_question: '等待选择',
  paused: '已暂停',
  interrupted: '已中断',
  blocked: '遇到阻塞',
  budget_limited: '已达预算',
  failed: '执行失败',
  error: '执行失败',
  cancelled: '已取消',
  canceled: '已取消',
  completed: '已完成',
  done: '已完成',
  idle: '就绪',
  created: '就绪',
  ready: '就绪'
};

type SessionGlyphKind =
  | 'running'
  | 'approval'
  | 'question'
  | 'paused'
  | 'warn'
  | 'failed'
  | 'cancelled'
  | 'completed'
  | 'idle';

interface SessionStatusVisual {
  glyph: SessionGlyphKind;
  tone: 'info' | 'warn' | 'danger' | 'ok' | 'neutral';
  badgeLabel: string;
  badgeTone: 'info' | 'warn' | 'danger' | 'ok' | 'neutral';
  isPendingBadge: boolean;
  pendingKind: 'approval' | 'question' | null;
}

function resolveSessionStatusVisual(
  status: string,
  hasPendingApproval: boolean,
  hasPendingQuestion: boolean,
  unread: boolean
): SessionStatusVisual {
  if (hasPendingApproval || status === 'waiting_approval') {
    return {
      glyph: 'approval',
      tone: 'danger',
      badgeLabel: '待批准',
      badgeTone: 'danger',
      isPendingBadge: true,
      pendingKind: 'approval'
    };
  }
  if (hasPendingQuestion || status === 'waiting_question') {
    return {
      glyph: 'question',
      tone: 'info',
      badgeLabel: '待选择',
      badgeTone: 'info',
      isPendingBadge: true,
      pendingKind: 'question'
    };
  }
  if (status === 'running') {
    return {
      glyph: 'running',
      tone: 'info',
      badgeLabel: '运行中',
      badgeTone: 'info',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  if (status === 'failed' || status === 'error') {
    return {
      glyph: 'failed',
      tone: 'danger',
      badgeLabel: '失败',
      badgeTone: 'danger',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  if (status === 'paused') {
    return {
      glyph: 'paused',
      tone: 'warn',
      badgeLabel: '已暂停',
      badgeTone: 'warn',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  if (status === 'interrupted') {
    return {
      glyph: 'warn',
      tone: 'warn',
      badgeLabel: '已中断',
      badgeTone: 'warn',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  if (status === 'blocked') {
    return {
      glyph: 'warn',
      tone: 'warn',
      badgeLabel: '受阻',
      badgeTone: 'warn',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  if (status === 'budget_limited') {
    return {
      glyph: 'warn',
      tone: 'warn',
      badgeLabel: '达上限',
      badgeTone: 'warn',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  if (status === 'cancelled' || status === 'canceled' || status === 'stopped' || status === 'aborted') {
    return {
      glyph: 'cancelled',
      tone: 'neutral',
      badgeLabel: '',
      badgeTone: 'neutral',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  if (status === 'completed' || status === 'done') {
    return {
      glyph: 'completed',
      tone: unread ? 'ok' : 'neutral',
      badgeLabel: '',
      badgeTone: 'neutral',
      isPendingBadge: false,
      pendingKind: null
    };
  }
  return {
    glyph: 'idle',
    tone: unread ? 'info' : 'neutral',
    badgeLabel: '',
    badgeTone: 'neutral',
    isPendingBadge: false,
    pendingKind: null
  };
}

function SessionStatusGlyph({
  kind,
  tone,
  unread,
  label
}: {
  kind: SessionGlyphKind;
  tone: SessionStatusVisual['tone'];
  unread: boolean;
  label?: string;
}) {
  const cls = `session-status-glyph is-${kind} tone-${tone}${unread ? ' is-unread' : ''}`;
  if (kind === 'running') {
    return (
      <span className={cls} title={label || '执行中'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round">
          <circle cx="8" cy="8" r="5.5" opacity="0.24" />
          <path d="M8 2.5a5.5 5.5 0 0 1 5.5 5.5" className="session-glyph-spin" />
        </svg>
      </span>
    );
  }
  if (kind === 'approval') {
    return (
      <span className={cls} title={label || '等待批准'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
          <circle cx="8" cy="8" r="5.75" />
          <path d="M8 5.2v3.3" />
          <circle cx="8" cy="11" r="0.65" fill="currentColor" stroke="none" />
        </svg>
      </span>
    );
  }
  if (kind === 'question') {
    return (
      <span className={cls} title={label || '等待选择'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
          <circle cx="8" cy="8" r="5.75" />
          <path d="M6.4 6.4a1.65 1.65 0 0 1 3.1.65c0 1.05-1.5 1.25-1.5 2.15" />
          <circle cx="8" cy="11.2" r="0.65" fill="currentColor" stroke="none" />
        </svg>
      </span>
    );
  }
  if (kind === 'paused') {
    return (
      <span className={cls} title={label || '已暂停'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round">
          <circle cx="8" cy="8" r="5.75" />
          <path d="M6.4 5.7v4.6M9.6 5.7v4.6" />
        </svg>
      </span>
    );
  }
  if (kind === 'warn') {
    return (
      <span className={cls} title={label || '需要关注'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
          <path d="M8 2.6 13.5 12.6H2.5L8 2.6Z" />
          <path d="M8 6.4v2.7" />
          <circle cx="8" cy="11" r="0.65" fill="currentColor" stroke="none" />
        </svg>
      </span>
    );
  }
  if (kind === 'failed') {
    return (
      <span className={cls} title={label || '执行失败'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round">
          <circle cx="8" cy="8" r="5.75" />
          <path d="m5.8 5.8 4.4 4.4m0-4.4-4.4 4.4" />
        </svg>
      </span>
    );
  }
  if (kind === 'cancelled') {
    return (
      <span className={cls} title={label || '已取消'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.45" strokeLinecap="round">
          <circle cx="8" cy="8" r="5.5" />
          <path d="m4.5 11.5 7-7" />
        </svg>
      </span>
    );
  }
  if (kind === 'completed') {
    return (
      <span className={cls} title={label || '已完成'} aria-hidden="true">
        <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
          <circle cx="8" cy="8" r="5.5" />
          <path d="m5.6 8.2 1.65 1.65 3.35-3.4" />
        </svg>
      </span>
    );
  }
  return (
    <span className={cls} title={label || undefined} aria-hidden="true">
      <svg viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.45" strokeLinecap="round" strokeLinejoin="round">
        <path d="M3.2 4.6A1.6 1.6 0 0 1 4.8 3h6.4a1.6 1.6 0 0 1 1.6 1.6v5a1.6 1.6 0 0 1-1.6 1.6H7.4l-2.6 2v-2h-.0A1.6 1.6 0 0 1 3.2 9.6v-5Z" />
      </svg>
    </span>
  );
}

function formatCompactSessionTime(raw?: string): string {
  if (!raw) return '';
  const ts = Date.parse(raw);
  if (!Number.isFinite(ts)) return '';
  const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
  if (diffSec < 60) return '刚刚';
  const diffMin = Math.floor(diffSec / 60);
  if (diffMin < 60) return `${diffMin}m`;
  const diffHour = Math.floor(diffMin / 60);
  if (diffHour < 24) return `${diffHour}h`;
  const diffDay = Math.floor(diffHour / 24);
  if (diffDay < 7) return `${diffDay}d`;
  const date = new Date(ts);
  const now = new Date();
  const md = `${date.getMonth() + 1}/${date.getDate()}`;
  return date.getFullYear() === now.getFullYear() ? md : `${String(date.getFullYear()).slice(-2)}/${md}`;
}

function DeferredWorkspaceTree() {
  const [activated, setActivated] = useState(false);
  if (!activated) {
    return (
      <section className="workspace-files" aria-label="工作区文件">
        <header className="workspace-files-head">
          <ActionButton
            variant="ghost"
            size="sm"
            className="workspace-files-toggle"
            icon={<Icon name="chevron" />}
            label="工作区文件"
            aria-expanded={false}
            aria-controls="file-tree"
            onClick={() => setActivated(true)}
          >
            <span>工作区文件</span>
          </ActionButton>
        </header>
      </section>
    );
  }
  return (
    <ErrorBoundary name="工作区文件">
      <Suspense
        fallback={(
          <section className="workspace-files is-open" aria-label="工作区文件">
            <header className="workspace-files-head">
              <ActionButton
                variant="ghost"
                size="sm"
                className="workspace-files-toggle"
                icon={<Icon name="chevron" />}
                label="工作区文件"
                aria-expanded={true}
                aria-controls="file-tree"
              >
                <span>工作区文件</span>
              </ActionButton>
            </header>
          </section>
        )}
      >
        <WorkspaceTree defaultOpen />
      </Suspense>
    </ErrorBoundary>
  );
}

/** 左侧导航：项目分组的会话列表 + 工作区文件树 + 连接状态。 */
export function Sidebar() {
  const sessions = useStore((state) => state.sessions);
  const projects = useStore((state) => state.projects);
  const sessionId = useStore((state) => state.sessionId);
  const workspace = useStore((state) => state.workspace);
  const connectionStatus = useStore((state) => state.ui.connection.status);
  const connectionText = useStore((state) => state.ui.connection.text);
  const syncError = useStore((state) => state.ui.syncError);
  const sidebarOpen = useStore((state) => state.ui.sidebarOpen);
  const unread = useStore((state) => state.ui.resultUnread || 0);
  const searchOpen = useStore((state) => state.ui.searchOpen);
  const resultsOpen = useStore((state) => state.ui.resultsOpen);
  const ideasOpen = useStore((state) => state.ui.ideasOpen);
  const agentManagerOpen = useStore((state) => Boolean(state.ui.agentManagerOpen));
  const themeMode = useStore((state) => state.ui.themeMode);
  const sideChats = useStore((state) => state.sideChats);
  const globalApprovals = useStore((state) => state.globalPendingApprovals);
  const globalQuestions = useStore((state) => state.globalPendingQuestions);
  const pendingMemoryDrafts = useStore((state) => state.pendingMemoryDrafts);
  const sandboxEnabled = useStore((state) => Boolean(state.sandboxEnabled));
  const sandboxStatus = useStore((state) => state.sandboxStatus || '');

  const [query, setQuery] = useState('');
  const [statusFilter, setStatusFilter] = useState<SessionFilter>('all');
  const [action, setAction] = useState<SessionAction | null>(null);
  const [collapsed, setCollapsed] = useState(() => new Set<string>());
  const [searchCollapsed, setSearchCollapsed] = useState(() => new Set<string>());
  const [dismissedDraftCount, setDismissedDraftCount] = useState<number | null>(null);
  const moreRef = useRef<HTMLDetailsElement>(null);
  const [moreOpen, setMoreOpen] = useState(false);

  const pendingAttentionCount = (globalApprovals?.length || 0) + (globalQuestions?.length || 0);
  const openUi = (patch: Partial<UiState>) => useStore.getState().setUi(patch);
  const closeMore = (restoreFocus = false) => {
    const details = moreRef.current;
    if (!details?.open) return;
    details.open = false;
    setMoreOpen(false);
    if (restoreFocus) details.querySelector('summary')?.focus();
  };
  const invokeMore = (fn: () => void) => {
    closeMore(true);
    fn();
  };

  useEffect(() => {
    if (!moreOpen) return;
    const outside = (event: Event) => {
      if (moreRef.current?.contains(event.target as Node)) return;
      closeMore();
    };
    const onWindowBlur = () => closeMore();
    document.addEventListener('pointerdown', outside, true);
    document.addEventListener('focusin', outside);
    window.addEventListener('blur', onWindowBlur);
    return () => {
      document.removeEventListener('pointerdown', outside, true);
      document.removeEventListener('focusin', outside);
      window.removeEventListener('blur', onWindowBlur);
    };
  }, [moreOpen]);

  const startScratchSession = () => {
    void (async () => {
      try {
        const res = await apiJson<{ sessionId: string }>('/api/sessions/scratch', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({})
        });
        const store = useStore.getState();
        await store.loadSessions();
        if (res?.sessionId) {
          await store.activate(res.sessionId);
          store.showNotice('已创建项目外随手会话（默认收紧为询问权限，结束后可选择导出或清理）');
        }
      } catch (error) {
        useStore.getState().showNotice(errorInfo(error).message || '创建随手会话失败');
      }
    })();
  };

  useEffect(() => {
    if (pendingMemoryDrafts <= 0) setDismissedDraftCount(null);
  }, [pendingMemoryDrafts]);

  useEffect(() => {
    if (!sidebarOpen) closeMore();
  }, [sidebarOpen]);

  const showMemoryDraftBanner = pendingMemoryDrafts > 0 && dismissedDraftCount !== pendingMemoryDrafts;

  const filtering = Boolean(query.trim()) || statusFilter !== 'all';
  const showAction = useCallback((next: SessionAction) => setAction((current) => current ?? next), []);

  // 侧边对话属于当前任务：换任务后这里只列出那条任务的，跨项目也不会串台
  const { items: sideItems, activeId: sideActiveId } = sideChatsFor(sideChats, { sessionId, workspace });
  const sideIds = useMemo(() => new Set((sideChats?.items || []).map((item) => item.id)), [sideChats]);

  const pendingSessionIds = useMemo(() => {
    const ids = new Set<string>();
    for (const item of globalApprovals || []) if (item.sessionId) ids.add(item.sessionId);
    for (const item of globalQuestions || []) if (item.sessionId) ids.add(item.sessionId);
    for (const session of sessions || []) {
      const s = String(session.status || '').toLowerCase();
      if (s === 'waiting_approval' || s === 'waiting_question') ids.add(session.id);
    }
    return ids;
  }, [globalApprovals, globalQuestions, sessions]);

  const filterCounts = useMemo(() => {
    const base = (sessions || []).filter((session) => !sideIds.has(session.id) && !session.isBlank && !session.archived);
    return {
      running: base.filter((s) => String(s.status || '').toLowerCase() === 'running').length,
      pending: base.filter((s) => pendingSessionIds.has(s.id)).length,
      unread: base.filter((s) => Boolean(s.unread)).length
    };
  }, [sessions, sideIds, pendingSessionIds]);

  const groups = useMemo(() => {
    const q = query.trim().toLowerCase();
    // 侧边会话即使后端没有过滤掉，也不该在主列表里占一行（旧版本遗留数据）
    const visible = sessions.filter((session) => !sideIds.has(session.id));
    const byStatus = statusFilter === 'all'
      ? visible
      : visible.filter((session) => {
          if (session.isBlank || session.archived) return false;
          if (statusFilter === 'running') return String(session.status || '').toLowerCase() === 'running';
          if (statusFilter === 'pending') return pendingSessionIds.has(session.id);
          if (statusFilter === 'unread') return Boolean(session.unread);
          return true;
        });
    const filtered = q
      ? byStatus.filter((session) => (session.title || '').toLowerCase().includes(q)
        || (session.workspace || '').toLowerCase().includes(q))
      : byStatus;
    // 注意参数顺序：projects 在前、sessions 在后
    const grouped = groupSessionsByProject(projects, filtered);
    return filtering ? grouped.filter((group) => group.active.length || group.archived.length) : grouped;
  }, [sessions, projects, query, sideIds, statusFilter, pendingSessionIds, filtering]);

  function toggleProject(key: string) {
    const update = filtering ? setSearchCollapsed : setCollapsed;
    update((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key); else next.add(key);
      return next;
    });
  }

  let emptyLabel = '还没有项目';
  if (query) emptyLabel = `没有标题或路径包含「${query}」的对话。`;
  else if (statusFilter !== 'all') emptyLabel = '当前筛选条件下没有匹配的对话。';

  return (
    <aside id="sidebar" className="sidebar rail" aria-label="项目导航">
      <ActionButton
        id="new-session"
        className="new-task"
        variant="secondary"
        size="md"
        width="100%"
        icon={<Icon name="plus" />}
        label="新任务"
        endContent={<Kbd keys="mod+n" className="new-task-kbd" />}
        onClick={() => {
          useStore.getState().startNewSession();
          requestAnimationFrame(() => useStore.getState().composerApi?.focus());
        }}
      >
        <span className="new-task-label">新任务</span>
      </ActionButton>

      <nav className="sidebar-nav" aria-label="工作台快捷入口">
        <ActionButton
          id="nav-message-search"
          variant="ghost"
          size="xs"
          isIconOnly
          active={searchOpen}
          className="sidebar-nav-item"
          icon={<Icon name="search" />}
          label="全文搜索消息与书签"
          title={`全文搜索消息与书签（${shortcut('mod+shift+f')}）`}
          aria-keyshortcuts="Control+Shift+F Meta+Shift+F"
          onClick={() => openUi({ searchOpen: true })}
        />
        <ActionButton
          id="nav-inbox"
          variant="ghost"
          size="xs"
          isIconOnly
          active={resultsOpen}
          className={`sidebar-nav-item${unread > 0 ? ' has-badge' : ''}`}
          icon={<Icon name="inbox" />}
          label={unread > 0 ? `任务收件箱（${unread} 条未读）` : '任务收件箱'}
          title={unread > 0 ? `任务收件箱 · ${unread} 条未读` : '任务收件箱'}
          onClick={() => openUi({ resultsOpen: true, resultTarget: null })}
        />
        <ActionButton
          id="nav-agent-manager"
          variant="ghost"
          size="xs"
          isIconOnly
          active={agentManagerOpen}
          className={`sidebar-nav-item${pendingAttentionCount > 0 ? ' has-badge' : ''}`}
          icon={<Icon name="agents" />}
          label="多任务总览"
          title="多任务总览：跨工作区查看活跃任务、待审批与产物"
          onClick={() => openUi({ agentManagerOpen: true })}
        />
        <ActionButton
          id="nav-scratch-session"
          variant="ghost"
          size="xs"
          isIconOnly
          className="sidebar-nav-item"
          icon={<Icon name="spark" />}
          label="随手会话"
          title="不绑定项目，在独立临时目录开启收紧权限的一次性会话"
          onClick={startScratchSession}
        />
      </nav>

      <TextInput
        id="session-search"
        type="search"
        label="搜索对话"
        isLabelHidden
        placeholder="筛选对话列表"
        autoComplete="off"
        hasSpellCheck={false}
        hasClear
        value={query}
        width="100%"
        containerClassName="session-search"
        controlClassName="session-search-control"
        startIcon={<Icon name="search" />}
        onKeyDown={(event) => {
          if (event.key !== 'Escape' || event.nativeEvent.isComposing || event.keyCode === 229) return;
          event.preventDefault();
          event.stopPropagation();
          if (query) setQuery('');
          else event.currentTarget.blur();
        }}
        onChange={(value) => { setQuery(value); setSearchCollapsed(new Set()); }}
      />

      <div className="session-filter-bar" role="group" aria-label="会话状态筛选">
        {([
          ['all', '全部', 0],
          ['running', '进行中', filterCounts.running],
          ['pending', '待处理', filterCounts.pending],
          ['unread', '未读', filterCounts.unread]
        ] as const).map(([key, label, count]) => (
          <ActionButton
            key={key}
            variant="ghost"
            size="xs"
            active={statusFilter === key}
            aria-pressed={statusFilter === key}
            className="session-filter-pill"
            label={key !== 'all' && count > 0 ? `${label} ${count}` : label}
            endContent={key !== 'all' && count > 0 ? <span className="session-filter-count tabular-nums">{count > 99 ? '99+' : count}</span> : undefined}
            onClick={() => { setStatusFilter(key); setSearchCollapsed(new Set()); }}
          >
            <span>{label}</span>
          </ActionButton>
        ))}
      </div>

      <div className="rail-scroll">
        <section className="nav-block" aria-label="项目">
          <header className="nav-head">
            <span>项目</span>
            <span id="session-count" className="nav-count tabular-nums" title="项目总数">{projects.length}</span>
            <IconActionButton
              id="new-project"
              variant="ghost"
              size="xs"
              className="icon-btn icon-btn-sm"
              label="新建项目"
              title="新建项目"
              icon={<Icon name="plus" />}
              onClick={() => useStore.getState().setUi({ projectEditor: { id: null } })}
            />
          </header>

          <ul id="session-list" className="session-list project-groups">
            {groups.map((group) => {
              const key = group.project.id || 'ungrouped';
              return (
                <ProjectGroup
                  key={key}
                  group={group}
                  activeId={sessionId}
                  sidebarOpen={sidebarOpen}
                  onAction={showAction}
                  collapsed={(filtering ? searchCollapsed : collapsed).has(key)}
                  filtering={filtering}
                  onToggle={() => toggleProject(key)}
                />
              );
            })}
          </ul>
          {!groups.length && (
            <div id="session-empty" className="nav-empty" role="status">
              <span>{emptyLabel}</span>
              {filtering ? (
                <ActionButton
                  size="sm"
                  variant="ghost"
                  label="清除筛选"
                  onClick={() => {
                    setStatusFilter('all');
                    setQuery('');
                    setSearchCollapsed(new Set());
                    document.getElementById('session-search')?.focus();
                  }}
                />
              ) : (
                <ActionButton
                  variant="ghost"
                  size="xs"
                  className="nav-empty-action"
                  label="新建项目"
                  onClick={() => useStore.getState().setUi({ projectEditor: { id: null } })}
                >
                  新建项目
                </ActionButton>
              )}
            </div>
          )}
        </section>

        {sideItems.length > 0 && (
          <section className="nav-block" aria-label="侧边对话">
            <header className="nav-head">
              <span>侧边对话</span>
              <span className="nav-count tabular-nums">{sideItems.length}</span>
            </header>
            <ul className="session-list">
              {sideItems.map((item, index) => {
                const rawTitle = (item.title || '').trim();
                const title = !rawTitle || rawTitle === '侧边对话'
                  ? (sideItems.length === 1 ? '当前分支问答' : `分支问答 ${index + 1}`)
                  : rawTitle;
                return (
                  <li key={item.id}>
                    <ActionButton
                      variant="ghost"
                      size="sm"
                      width="100%"
                      className={`session-item${item.id === sideActiveId ? ' is-active' : ''}`}
                      label={title}
                      title={`${title}（当前任务的临时对话）`}
                      onClick={() => useStore.getState().selectSideChat(item.id)}
                    >
                      <span className="session-title">{title}</span>
                    </ActionButton>
                  </li>
                );
              })}
            </ul>
          </section>
        )}
      </div>

      <DeferredWorkspaceTree />
      {showMemoryDraftBanner && (
        <div id="sidebar-memory-banner" className="sidebar-memory-banner" role="status">
          <span className="sidebar-memory-banner-text">
            有 <strong className="tabular-nums">{pendingMemoryDrafts}</strong> 条新沉淀的规范记忆待审阅
          </span>
          <div className="sidebar-memory-banner-actions">
            <ActionButton
              variant="ghost"
              size="xs"
              className="sidebar-memory-review"
              label="去审阅"
              onClick={() => useStore.getState().setUi({ settingsOpen: true, settingsSection: 'memory' })}
            >
              去审阅
            </ActionButton>
            <IconActionButton
              variant="ghost"
              size="xs"
              className="sidebar-memory-dismiss"
              label="暂不提醒"
              title="暂不提醒"
              icon={<Icon name="close" />}
              onClick={() => setDismissedDraftCount(pendingMemoryDrafts)}
            />
          </div>
        </div>
      )}
      <div className="sidebar-footer-nav" role="navigation" aria-label="全局功能">
        <details
          className="navigation-rail-more sidebar-more"
          ref={moreRef}
          onToggle={(event) => setMoreOpen(event.currentTarget.open)}
          onKeyDown={(event) => {
            if (event.nativeEvent.isComposing || event.keyCode === 229) return;
            const details = event.currentTarget;
            const summary = details.querySelector('summary');
            if (event.key === 'Escape') {
              if (!details.open) return;
              event.preventDefault();
              details.open = false;
              setMoreOpen(false);
              summary?.focus();
              return;
            }
            if (event.target === summary && !details.open && ['Enter', ' ', 'ArrowDown'].includes(event.key)) {
              event.preventDefault();
              details.open = true;
              setMoreOpen(true);
              details.querySelector<HTMLButtonElement>('[role="menuitem"]')?.focus();
              return;
            }
            if (!details.open || !['ArrowUp', 'ArrowDown', 'Home', 'End'].includes(event.key)) return;
            const items = Array.from(details.querySelectorAll<HTMLButtonElement>('[role="menuitem"]'));
            if (!items.length) return;
            event.preventDefault();
            const index = items.indexOf(document.activeElement as HTMLButtonElement);
            const next = event.key === 'Home' ? 0 : event.key === 'End' ? items.length - 1
              : index < 0 ? 0 : (index + (event.key === 'ArrowUp' ? -1 : 1) + items.length) % items.length;
            items[next]?.focus();
          }}
        >
          <summary
            className="sidebar-footer-btn sidebar-more-trigger"
            role="button"
            aria-label="更多功能"
            aria-haspopup="menu"
            aria-expanded={moreOpen}
            aria-controls="navigation-more-menu"
            title="更多功能"
          >
            <Icon name="more" />
            <span>更多</span>
          </summary>
          <div id="navigation-more-menu" className="navigation-more-menu" role="menu" aria-label="更多功能">
            <SidebarMenuButton
              id="nav-schedules"
              icon="clock"
              label="定时任务"
              onClick={() => invokeMore(() => openUi({ schedulesOpen: true, scheduleDraft: null }))}
            />
            <SidebarMenuButton
              id="mobile-connect"
              icon="phone"
              label="连接手机"
              onClick={() => invokeMore(() => openUi({ mobileConnectionOpen: true }))}
            />
            <SidebarMenuButton
              id="settings-open"
              icon="settings"
              label={pendingMemoryDrafts > 0 ? `设置 · ${pendingMemoryDrafts} 条待审记忆` : '设置'}
              onClick={() => invokeMore(() => openUi({ settingsOpen: true }))}
            />
            <SidebarMenuButton
              id="nav-ideas"
              icon="note"
              label="想法库"
              active={ideasOpen}
              onClick={() => invokeMore(() => openUi({ ideasOpen: true }))}
            />
            <SidebarMenuButton
              icon="code"
              label={`命令面板 (${shortcut('K')})`}
              onClick={() => invokeMore(() => openUi({ paletteOpen: true }))}
            />
            <SidebarMenuButton
              id="theme-toggle"
              icon={themeMode === 'light' ? 'moon' : 'sun'}
              label="切换明暗主题"
              onClick={() => invokeMore(() => useStore.getState().setTheme(document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark'))}
            />
          </div>
        </details>
      </div>
      <div className="sidebar-foot rail-foot">
        <div id="connection" className={`conn is-${connectionStatus}`} role="status" title={syncError || connectionText}>
          <span className="dot" aria-hidden="true" />
          <span id="connection-text">{connectionText}</span>
        </div>
        {sandboxEnabled && (
          <StatusPill
            id="sidebar-sandbox-badge"
            tone="ok"
            size="sm"
            className="sidebar-sandbox-badge"
            title={sandboxStatus || '已启用 OS 命令沙箱隔离'}
          >
            OS 沙箱
          </StatusPill>
        )}
        <ActionButton
          id="workspace-chip"
          variant="ghost"
          size="xs"
          className="workspace-chip"
          hidden={!workspace}
          label="切换工作区"
          title={workspace ? `当前工作区：${workspace}（点击切换）` : '切换工作区'}
          onClick={() => useStore.getState().setUi({ picker: { title: '切换工作区' } })}
        >
          <span>切换工作区</span>
        </ActionButton>
      </div>
      {action && (
        <ErrorBoundary name="会话操作" onReset={() => setAction(null)}>
          <Suspense fallback={null}>
            <SessionActionDialog action={action} onClose={() => setAction(null)} />
          </Suspense>
        </ErrorBoundary>
      )}
    </aside>
  );
}

function SidebarMenuButton({ id, icon, label, active, onClick }: {
  id?: string; icon: string; label: string; active?: boolean; onClick: () => void;
}) {
  return (
    <ActionButton
      id={id}
      variant="ghost"
      size="sm"
      width="100%"
      role="menuitem"
      className={`navigation-more-item${active ? ' is-active' : ''}`}
      icon={<Icon name={icon} />}
      label={label}
      onClick={onClick}
    />
  );
}

function ProjectGroup({ group, activeId, collapsed, filtering, onToggle, sidebarOpen, onAction }: {
  group: ReturnType<typeof groupSessionsByProject>[number];
  activeId: string | null;
  collapsed: boolean;
  filtering: boolean;
  onToggle: () => void;
  sidebarOpen: boolean;
  onAction: (action: SessionAction) => void;
}) {
  // 空白对话（isBlank）是旧版「先建后聊」的遗留：新对话不再落库，这里也不再给它留位置
  const { project, active, archived } = group;
  const count = active.length;
  const toggleLabel = `${collapsed ? '展开' : '收起'}「${project.name}」`;

  return (
    <li className="project-group">
      <div className="project-head">
        <IconActionButton
          variant="ghost"
          size="xs"
          className={`project-toggle${collapsed ? ' is-collapsed' : ''}`}
          label={toggleLabel}
          title={toggleLabel}
          aria-expanded={!collapsed}
          icon={<Icon name="chevron" />}
          onClick={onToggle}
        />
        <ActionButton
          variant="ghost"
          size="sm"
          className="project-name"
          icon={<Icon name="folder" />}
          label={project.name || '未分组'}
          title={project.folders && project.folders.length ? project.folders.join('\n') : project.name}
          endContent={<span className="project-count tabular-nums">{count}</span>}
          onClick={onToggle}
        >
          <span className="project-label">{project.name}</span>
        </ActionButton>
        {project.id && (
          <div className="project-actions">
            <IconActionButton
              variant="ghost"
              size="xs"
              className="icon-btn icon-btn-sm"
              label="在此项目新建对话"
              title="在此项目新建对话"
              icon={<Icon name="plus" />}
              onClick={(event) => {
                event.stopPropagation();
                // 带上 projectId：否则从项目里新建的对话会掉进「未分组」
                useStore.getState().startNewSession({ projectId: project.id, workspace: project.folders?.[0] });
                requestAnimationFrame(() => useStore.getState().composerApi?.focus());
              }}
            />
            <IconActionButton
              variant="ghost"
              size="xs"
              className="icon-btn icon-btn-sm"
              label="项目设置"
              title="项目设置"
              icon={<Icon name="more" />}
              onClick={(event) => {
                event.stopPropagation();
                useStore.getState().setUi({ projectEditor: { id: project.id } });
              }}
            />
          </div>
        )}
      </div>

      <ul className="project-sessions" hidden={collapsed}>
        {active.map((session) => (
          <SessionRow
            key={session.id}
            session={session}
            isActive={session.id === activeId}
            visible={sidebarOpen && !collapsed}
            onAction={onAction}
          />
        ))}
        {!active.length && !filtering && (
          <li className="project-empty">{project.id ? '还没有对话' : '没有未分组的对话'}</li>
        )}
      </ul>

      {archived.length > 0 && (
        <details className="project-archived" hidden={collapsed} open={filtering || undefined}>
          <summary className="tabular-nums">{`已归档 ${archived.length}`}</summary>
          <ul className="project-sessions">
            {archived.map((session) => (
              <SessionRow
                key={session.id}
                session={session}
                isActive={session.id === activeId}
                visible={sidebarOpen && !collapsed}
                onAction={onAction}
              />
            ))}
          </ul>
        </details>
      )}
    </li>
  );
}

const SessionRow = memo(function SessionRow({ session, isActive, visible, onAction }: {
  session: SessionSummary;
  isActive: boolean;
  visible: boolean;
  onAction: (action: SessionAction) => void;
}) {
  const hasPendingApproval = useStore((state) => state.globalPendingApprovals.some((item) => item.sessionId === session.id));
  const hasPendingQuestion = useStore((state) => state.globalPendingQuestions.some((item) => item.sessionId === session.id));
  const blank = session.isBlank === true;
  const rawStatus = String(session.status || '').trim().toLowerCase();
  const status = hasPendingApproval ? 'waiting_approval' : hasPendingQuestion ? 'waiting_question' : rawStatus;
  const statusLabel = SESSION_STATUS_LABELS[status] || '';
  const relativeTime = blank ? '' : formatCompactSessionTime(session.updatedAt || session.createdAt);
  const titleText = blank ? '新对话' : (session.title || '未命名对话');
  const rowTitle = blank
    ? '新对话：还没有消息，发送第一条后自动变成历史对话'
    : [session.title, statusLabel ? `状态：${statusLabel}` : '', session.workspace || ''].filter(Boolean).join('\n');

  const visual = resolveSessionStatusVisual(status, hasPendingApproval, hasPendingQuestion, Boolean(session.unread));
  const showUnreadBadge = Boolean(session.unread && !visual.isPendingBadge);
  const unreadLabel = visual.glyph === 'completed' ? '新结果' : '未读';
  const hasSubstatus = !blank && Boolean(visual.badgeLabel || showUnreadBadge);
  const leadingIcon = blank
    ? <span className="session-new-icon" aria-hidden="true"><Icon name="plus" /></span>
    : <SessionStatusGlyph kind={visual.glyph} tone={visual.tone} unread={Boolean(session.unread)} label={statusLabel} />;
  const endMeta = !blank && (session.pinned || relativeTime) ? (
    <span className="session-meta">
      {session.pinned && <span className="session-pin" aria-label="已置顶"><Icon name="pin" /></span>}
      {relativeTime && (
        <span className="session-time tabular-nums" aria-hidden="true">{relativeTime}</span>
      )}
    </span>
  ) : undefined;

  return (
    <li className={`session-row${session.unread ? ' is-unread' : ''}${hasSubstatus ? ' has-substatus' : ''}`} data-session-id={session.id}>
      <SessionMenu key={visible ? 'visible' : 'collapsed'} session={session} onAction={onAction}>
        <ActionButton
          variant="ghost"
          size="sm"
          width="100%"
          className={`session-item${isActive ? ' is-active' : ''}${blank ? ' is-blank' : ''}${session.archived ? ' is-archived' : ''}${hasSubstatus ? ' has-substatus' : ''}`}
          aria-current={isActive ? 'page' : undefined}
          label={titleText}
          title={rowTitle}
          icon={leadingIcon}
          endContent={endMeta}
          onClick={() => useStore.getState().activate(session.id)}
        >
          <span className="session-copy">
            <span className="session-title">{blank ? '新对话' : session.title}</span>
            {hasSubstatus && (
              <span className="session-substatus-row">
                {visual.badgeLabel && (
                  <span
                    className={`session-substatus tone-${visual.badgeTone}${
                      visual.isPendingBadge
                        ? ` session-pending-badge ${visual.pendingKind === 'approval' ? 'is-approval' : 'is-question'}`
                        : ` session-status-label is-${visual.glyph}`
                    }`}
                  >
                    {visual.badgeLabel}
                  </span>
                )}
                {showUnreadBadge && (
                  <span
                    className={`session-substatus session-unread tone-${visual.glyph === 'completed' ? 'ok' : 'info'}`}
                    title={unreadLabel}
                    aria-label="未读"
                  >
                    {visual.badgeLabel ? `· ${unreadLabel}` : unreadLabel}
                  </span>
                )}
              </span>
            )}
          </span>
        </ActionButton>
      </SessionMenu>
    </li>
  );
});
