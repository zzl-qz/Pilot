import { useEffect, useRef, useState } from 'react';
import type { UiState } from '../types/store.js';
import { apiJson } from '../api.js';
import { errorInfo } from '../lib/errors.js';
import { useStore } from '../store.js';
import { shortcut } from '../lib/interaction.js';
import { Icon } from './Icon.jsx';
import { ActionButton } from './ui/ActionButton.js';
import { IconActionButton } from './ui/IconActionButton.js';

/** 全局入口独立于项目列表，桌面收起项目栏后仍可使用。 */
export function NavigationRail() {
  const unread = useStore((state) => state.ui.resultUnread || 0);
  const searchOpen = useStore((state) => state.ui.searchOpen);
  const resultsOpen = useStore((state) => state.ui.resultsOpen);
  const ideasOpen = useStore((state) => state.ui.ideasOpen);
  const agentManagerOpen = useStore((state) => Boolean(state.ui.agentManagerOpen));
  const pendingAttentionCount = useStore(
    (state) => (state.globalPendingApprovals?.length || 0) + (state.globalPendingQuestions?.length || 0)
  );
  const themeMode = useStore((state) => state.ui.themeMode);
  const pendingMemoryDrafts = useStore((state) => state.pendingMemoryDrafts);
  const moreRef = useRef<HTMLDetailsElement>(null);
  const [moreOpen, setMoreOpen] = useState(false);

  const closeMore = (restoreFocus = false) => {
    const details = moreRef.current;
    if (!details?.open) return;
    details.open = false;
    setMoreOpen(false);
    if (restoreFocus) details.querySelector('summary')?.focus();
  };
  const open = (patch: Partial<UiState>) => useStore.getState().setUi(patch);
  const invoke = (action: () => void) => {
    closeMore(true);
    action();
  };

  // 与成熟产品的浮层菜单一致：点菜单外任意位置、焦点移出菜单或窗口失焦即收起，不必再点一次触发按钮。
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

  return (
    <nav className="navigation-rail" aria-label="全局功能">
      <div className="navigation-rail-group">
        <RailButton
          id="nav-new-session"
          icon="plus"
          label="新任务"
          hint={shortcut('N')}
          onClick={() => useStore.getState().startNewSession()}
        />
        <RailButton
          id="nav-agent-manager"
          icon="agents"
          label="多任务总览"
          tooltip="Agent Manager：跨工作区查看活跃任务、待审批与产物"
          active={agentManagerOpen}
          count={pendingAttentionCount}
          onClick={() => open({ agentManagerOpen: true })}
        />
        <RailButton
          id="nav-scratch-session"
          icon="spark"
          label="随手会话"
          tooltip="不绑定项目，在独立临时目录开启收紧权限的一次性会话"
          onClick={() => {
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
          }}
        />
        <RailButton
          id="nav-message-search"
          icon="search"
          label="搜索消息与书签"
          tooltip="全文搜索消息与书签"
          active={searchOpen}
          onClick={() => open({ searchOpen: true })}
        />
        <RailButton
          icon="inbox"
          label="任务收件箱"
          active={resultsOpen}
          count={unread}
          onClick={() => open({ resultsOpen: true, resultTarget: null })}
        />
        <RailButton
          id="nav-ideas"
          icon="note"
          label="想法库"
          active={ideasOpen}
          onClick={() => open({ ideasOpen: true })}
        />
      </div>
      <div className="navigation-rail-group navigation-rail-bottom">
        <details
          className="navigation-rail-more"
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
            className="rail-button"
            role="button"
            aria-label="更多功能"
            aria-haspopup="menu"
            aria-expanded={moreOpen}
            aria-controls="navigation-more-menu"
            title={pendingMemoryDrafts > 0 ? `更多功能 · ${pendingMemoryDrafts} 条待审记忆` : '更多功能'}
          >
            <Icon name="more" />
            {pendingMemoryDrafts > 0 && (
              <span className="rail-unread" aria-label={`${pendingMemoryDrafts} 条待审记忆`} />
            )}
            <span className="rail-tooltip" aria-hidden="true">更多功能</span>
          </summary>
          <div id="navigation-more-menu" className="navigation-more-menu" role="menu" aria-label="更多功能">
            <MenuButton id="nav-schedules" icon="clock" label="定时任务" onClick={() => invoke(() => open({ schedulesOpen: true, scheduleDraft: null }))} />
            <MenuButton id="mobile-connect" icon="phone" label="连接手机" onClick={() => invoke(() => open({ mobileConnectionOpen: true }))} />
            <MenuButton icon="code" label={`命令面板 (${shortcut('K')})`} onClick={() => invoke(() => open({ paletteOpen: true }))} />
            <MenuButton
              id="theme-toggle"
              icon={themeMode === 'light' ? 'moon' : 'sun'}
              label="切换明暗主题"
              onClick={() => invoke(() => useStore.getState().setTheme(document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark'))}
            />
            <MenuButton
              id="settings-open"
              icon="settings"
              label={pendingMemoryDrafts > 0 ? `设置 (${shortcut(',')}) · 待审 ${pendingMemoryDrafts}` : `设置 (${shortcut(',')})`}
              onClick={() => invoke(() => open({ settingsOpen: true }))}
            />
          </div>
        </details>
      </div>
    </nav>
  );
}

function MenuButton({ id, icon, label, onClick }: { id?: string; icon: string; label: string; onClick: () => void }) {
  return (
    <ActionButton
      id={id}
      variant="ghost"
      size="sm"
      width="100%"
      role="menuitem"
      className="navigation-more-item"
      icon={<Icon name={icon} />}
      label={label}
      onClick={onClick}
    />
  );
}

function RailButton({ id, icon, label, tooltip, hint, active, count = 0, onClick }: {
  id?: string; icon: string; label: string; tooltip?: string; hint?: string; active?: boolean; count?: number; onClick: () => void;
}) {
  const description = `${tooltip || label}${count > 0 ? ` · ${count} 条未读` : ''}${hint ? ` (${hint})` : ''}`;
  return (
    <IconActionButton
      id={id}
      variant="ghost"
      size="md"
      active={active}
      className="rail-button"
      label={label}
      title={description}
      icon={(
        <>
          <Icon name={icon} />
          {count > 0 && (
            <span className="rail-unread" aria-label={`${count} 条未读`} />
          )}
          <span className="rail-tooltip" aria-hidden="true">{description}</span>
        </>
      )}
      onClick={onClick}
    />
  );
}
