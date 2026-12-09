import React, { useEffect, useMemo, useRef, useState } from 'react';
import type { DesktopBridge, DesktopBrowserState } from '../../../types/desktop.js';
import { useStore } from '../../../store.js';
import { isModalBlockingShortcuts, isShortcutModifier, platformModifier } from '../../../lib/interaction.js';
import { extractWorkspaceBrowserEntries, filterDisplayRecents, userPageUrl } from '../../../lib/browser-mirror.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { Icon } from '../../Icon.jsx';
import { AgentControlBar, HandoffBanner } from './AgentControlBar.js';
import { BrowserEvidenceView } from './BrowserEvidenceView.js';
import {
  BrowserAddressForm,
  BrowserConsoleDrawer,
  BrowserNavBar,
  BrowserViewSwitch,
  insertBrowserElementQuote,
  QuickLocalPortChips,
  recentHost,
  RecentMark,
  visibleStageRect,
  WorkspaceEntryCards
} from './shared.js';

export function DesktopBrowserPanel({
  desktopBridge,
  toolsMenuOpen
}: {
  desktopBridge: DesktopBridge;
  toolsMenuOpen: boolean;
}) {
  const sessionId = useStore((state) => state.sessionId);
  const workspace = useStore((state) => state.workspace);
  const mirror = useStore((state) => state.ui.mirror);
  const commandTasks = useStore((state) => state.commandTasks);
  const changedFiles = useStore((state) => state.changedFiles);
  const [viewMode, setViewMode] = useState<'stage' | 'evidence'>('stage');
  const stageRef = useRef<HTMLDivElement>(null);
  const addressRef = useRef<HTMLInputElement>(null);
  const freshTabRef = useRef(false);
  const submittedUrlRef = useRef<{ prev: string; target: string } | null>(null);
  const [address, setAddress] = useState('');
  const [editing, setEditing] = useState(false);
  const [error, setError] = useState('');
  const [consoleOpen, setConsoleOpen] = useState(false);
  const [consoleText, setConsoleText] = useState('');
  const [networkLog, setNetworkLog] = useState(false);
  const [findOpen, setFindOpen] = useState(false);
  const [findText, setFindText] = useState('');
  const [desktopState, setDesktopState] = useState<DesktopBrowserState | null>(null);
  const [dismissedRecents, setDismissedRecents] = useState<string[]>([]);
  const [recentsCleared, setRecentsCleared] = useState(false);
  const freshTab = !desktopState?.url || desktopState.url.includes('/marker/');
  freshTabRef.current = freshTab;
  const pageLoading = Boolean(desktopState?.loading);

  const modLabel = platformModifier();
  const omniboxShortcut = modLabel === '⌘' ? '⌘L' : `${modLabel}+L`;
  const currentOrigin = typeof window !== 'undefined' ? window.location.origin : '';

  useEffect(() => {
    desktopBridge.setWorkspace(workspace || '');
    if (sessionId) {
      desktopBridge.ensureTab(sessionId);
      useStore.getState().ensureMirror();
      void useStore.getState().loadBrowserStatus();
    }
    const stopState = desktopBridge.onState((nextState) => {
      setDesktopState(nextState);
      if (Array.isArray(nextState?.recents) && nextState.recents.length > 0) {
        setRecentsCleared(false);
      }
    });
    const stopFocus = desktopBridge.focusAddress(() => addressRef.current?.focus());
    const stopDownload = desktopBridge.onDownload?.((info) => {
      if (info?.state === 'blocked') {
        useStore.getState().showNotice((info as { error?: string }).error || `已阻止危险文件下载：${info?.name || ''}`);
        return;
      }
      const done = info?.state === 'completed';
      useStore.getState().showNotice(done ? `已下载 ${info.name}` : `下载没有完成：${info?.name || ''}`);
    });
    const stopQuote = desktopBridge.onQuote?.((text) => {
      const composer = useStore.getState().composerApi;
      if (!text || !composer) return;
      const quoted = String(text).split('\n').map((line) => `> ${line}`).join('\n');
      composer.appendText(`\n> 页面摘录\n${quoted}\n\n`);
      composer.focus();
    });
    return () => {
      stopState();
      stopFocus();
      stopDownload?.();
      stopQuote?.();
      desktopBridge.setBounds({ visible: false, x: 0, y: 0, width: 0, height: 0 });
    };
  }, [desktopBridge, sessionId, workspace]);

  useEffect(() => {
    submittedUrlRef.current = null;
    setEditing(false);
    setError('');
  }, [desktopState?.activeId]);

  useEffect(() => {
    if (editing) return;
    const raw = desktopState?.url || '';
    if (submittedUrlRef.current) {
      if (raw === submittedUrlRef.current.prev) return;
      submittedUrlRef.current = null;
    }
    setAddress(!raw || raw.includes('/marker/') ? '' : raw);
  }, [desktopState?.url, desktopState?.activeId, editing]);

  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) return undefined;
    let draggingGutter = false;
    let rafId = 0;
    let lastPayload = '';
    const sendBounds = (next: { x: number; y: number; width: number; height: number; visible: boolean }) => {
      const key = `${next.x},${next.y},${next.width},${next.height},${next.visible ? 1 : 0}`;
      if (key === lastPayload) return;
      lastPayload = key;
      desktopBridge.setBounds(next);
    };
    const push = () => {
      if (viewMode !== 'stage' || draggingGutter) {
        sendBounds({ visible: false, x: 0, y: 0, width: 0, height: 0 });
        return;
      }
      const rect = visibleStageRect(stage);
      const covered = toolsMenuOpen || Array.from(document.querySelectorAll(
        '#model-menu, #perm-menu, #context-menu, #notes-menu, [role="menu"], [role="dialog"], dialog[open], [aria-modal="true"], .gutter.is-dragging'
      )).some((node) => {
        const el = node as HTMLElement;
        if (el.hasAttribute('hidden') || el.getAttribute('aria-hidden') === 'true' || el.closest('details:not([open])')) return false;
        const box = el.getBoundingClientRect();
        return box.width > 0 && box.height > 0;
      });
      sendBounds({
        x: rect.x,
        y: rect.y,
        width: rect.width,
        height: rect.height,
        visible: rect.width >= 40 && rect.height >= 40 && !freshTabRef.current
          && !covered && document.visibilityState === 'visible'
      });
    };
    const schedulePush = () => {
      if (rafId) return;
      rafId = requestAnimationFrame(() => {
        rafId = 0;
        push();
      });
    };
    const observer = new ResizeObserver(schedulePush);
    observer.observe(stage);
    window.addEventListener('resize', schedulePush);
    document.addEventListener('visibilitychange', schedulePush);
    document.addEventListener('scroll', schedulePush, true);
    const onPointerDown = (event: PointerEvent) => {
      if ((event.target as Element | null)?.closest('.gutter')) {
        draggingGutter = true;
        sendBounds({ visible: false, x: 0, y: 0, width: 0, height: 0 });
        return;
      }
      schedulePush();
    };
    const onPointerEnd = () => {
      if (!draggingGutter) {
        schedulePush();
        return;
      }
      draggingGutter = false;
      schedulePush();
    };
    const onKeyInteraction = () => schedulePush();
    // 仅观察 document.body 直接子节点增删（弹窗/浮层 Portal）及 store 弹层状态，移除 400ms 轮询与全树 MutationObserver。
    const bodyPortalObserver = new MutationObserver(schedulePush);
    bodyPortalObserver.observe(document.body, { childList: true });
    const unsubscribeStore = useStore.subscribe((state, previous) => {
      if (state.ui.settingsOpen !== previous.ui.settingsOpen
        || state.ui.paletteOpen !== previous.ui.paletteOpen
        || state.ui.picker !== previous.ui.picker
        || state.ui.confirm !== previous.ui.confirm
        || state.ui.inspectorOpen !== previous.ui.inspectorOpen
        || state.ui.inspectorTab !== previous.ui.inspectorTab
        || state.ui.sidebarOpen !== previous.ui.sidebarOpen) {
        schedulePush();
      }
    });
    document.addEventListener('pointerdown', onPointerDown, true);
    window.addEventListener('pointerup', onPointerEnd, true);
    window.addEventListener('pointercancel', onPointerEnd, true);
    window.addEventListener('keydown', onKeyInteraction, true);
    push();
    return () => {
      if (rafId) cancelAnimationFrame(rafId);
      observer.disconnect();
      bodyPortalObserver.disconnect();
      unsubscribeStore();
      window.removeEventListener('resize', schedulePush);
      document.removeEventListener('visibilitychange', schedulePush);
      document.removeEventListener('scroll', schedulePush, true);
      document.removeEventListener('pointerdown', onPointerDown, true);
      window.removeEventListener('pointerup', onPointerEnd, true);
      window.removeEventListener('pointercancel', onPointerEnd, true);
      window.removeEventListener('keydown', onKeyInteraction, true);
      desktopBridge.setBounds({ visible: false, x: 0, y: 0, width: 0, height: 0 });
    };
  }, [desktopBridge, toolsMenuOpen, desktopState?.url, viewMode]);

  function navigateTo(rawUrl: string) {
    const page = userPageUrl(rawUrl);
    if (!page) {
      setEditing(false);
      setError('地址无效');
      return;
    }
    const prevRaw = desktopState?.url || '';
    submittedUrlRef.current = page !== prevRaw ? { prev: prevRaw, target: page } : null;
    setEditing(false);
    setError('');
    setAddress(page);
    setDismissedRecents((prev) => prev.filter((item) => item !== page));
    void desktopBridge.navigate(page);
  }

  function submitAddress(event: React.FormEvent) {
    event.preventDefault();
    const value = address.trim();
    if (!value) {
      addressRef.current?.focus();
      return;
    }
    navigateTo(value);
  }

  async function toggleConsole(network = false) {
    if (consoleOpen && networkLog === network) {
      setConsoleOpen(false);
      return;
    }
    const data = await desktopBridge.logs(network);
    setNetworkLog(network);
    setConsoleText(data?.text || (network ? '没有网络记录' : '没有控制台记录'));
    setConsoleOpen(true);
  }

  useEffect(() => {
    if (!consoleOpen || !desktopBridge.onLog) return undefined;
    return desktopBridge.onLog((entry) => {
      if (Boolean(entry?.network) !== networkLog || !entry?.line) return;
      setConsoleText((text) => (text && !text.startsWith('没有') ? `${text}\n${entry.line}` : entry.line));
    });
  }, [desktopBridge, consoleOpen, networkLog]);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (isModalBlockingShortcuts() || !isShortcutModifier(event) || event.key.toLowerCase() !== 'l') return;
      event.preventDefault();
      if (viewMode !== 'stage') setViewMode('stage');
      addressRef.current?.focus();
      addressRef.current?.select();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [desktopBridge, viewMode]);

  async function openDesktopMenu() {
    const action = await desktopBridge.openMenu();
    if (action === 'find') setFindOpen(true);
    if (action === 'console') void toggleConsole(false);
    if (action === 'network') void toggleConsole(true);
    if (action === 'pick') {
      const result = await desktopBridge.pick();
      if (result?.text) insertBrowserElementQuote(result.text);
    }
  }

  async function handleRemoveRecent(url: string) {
    setDismissedRecents((prev) => (prev.includes(url) ? prev : [...prev, url]));
    try {
      await desktopBridge.removeRecent?.(url);
    } catch { /* 本地降级隐藏 */ }
  }

  async function handleClearRecents() {
    setRecentsCleared(true);
    try {
      await desktopBridge.clearRecents?.();
    } catch { /* 本地降级清空 */ }
  }

  const shownUrl = !editing ? (desktopState?.url || '') : address;
  let localPage = false;
  try {
    const host = new URL(shownUrl).hostname.replace(/^\[|\]$/g, '');
    localPage = host === 'localhost' || host === '127.0.0.1' || host === '::1';
  } catch { /* 还不是完整地址 */ }

  const activeDesktopTab = (desktopState?.tabs || []).find((tab) => tab.id === desktopState?.activeId);
  const desktopControlled = Boolean(activeDesktopTab?.agentControlled || mirror.agentControlled);

  const workspaceEntries = useMemo(
    () => extractWorkspaceBrowserEntries({
      commandTasks,
      changedFiles,
      mirrorUrl: mirror.url,
      mirrorTitle: mirror.title,
      currentOrigin
    }),
    [commandTasks, changedFiles, mirror.url, mirror.title, currentOrigin]
  );

  const displayRecents = useMemo(() => {
    if (recentsCleared && typeof desktopBridge.clearRecents !== 'function') return [];
    const safeRecents = filterDisplayRecents(desktopState?.recents, currentOrigin);
    if (!dismissedRecents.length) return safeRecents;
    return safeRecents.filter((item) => !dismissedRecents.includes(item.url));
  }, [desktopState?.recents, currentOrigin, dismissedRecents, recentsCleared, desktopBridge.clearRecents]);

  return (
    <div id="panel-browser" className={`panel browser-panel is-desktop${desktopControlled ? ' is-agent-controlled' : ''}`}>
      <div className="browser-topbar">
        <div className="browser-tabs" role="tablist" aria-label="浏览器标签">
          {(desktopState?.tabs || []).map((tab) => {
            const tabTitle = tab.label || tab.title || '新标签';
            const isSelected = tab.id === desktopState?.activeId;
            return (
              <div key={tab.id} className={`browser-tab${isSelected ? ' is-on' : ''}`}>
                <ActionButton
                  variant="ghost"
                  size="xs"
                  role="tab"
                  aria-selected={isSelected}
                  className="browser-tab-label"
                  label={tabTitle}
                  title={!tab.url || tab.url.includes('/marker/') ? tabTitle : tab.url}
                  onClick={() => {
                    submittedUrlRef.current = null;
                    setEditing(false);
                    setError('');
                    if (viewMode !== 'stage') setViewMode('stage');
                    void desktopBridge.selectTab(tab.id);
                  }}
                >
                  {tab.loading
                    ? <span className="browser-tab-spin" aria-hidden="true" />
                    : (tab.favicon ? <img className="browser-tab-icon" src={tab.favicon} alt="" /> : null)}
                  {tab.agentControlled && <span className="browser-tab-control-dot" title="智能体正在控制此标签" />}
                  {tab.agentId && <span className="browser-tab-agent">子代理</span>}
                  <span className="browser-tab-label-text">{tabTitle}</span>
                </ActionButton>
                <IconActionButton
                  size="xs"
                  className="browser-tab-close"
                  label={`关闭 ${tab.label || tab.title || '标签'}`}
                  title="关闭标签"
                  onClick={() => desktopBridge.closeTab(tab.id)}
                  icon={<span aria-hidden="true">×</span>}
                />
              </div>
            );
          })}
          <IconActionButton
            size="xs"
            className="browser-tab-add"
            label="新标签"
            title="新标签"
            onClick={() => {
              submittedUrlRef.current = null;
              setEditing(false);
              setError('');
              setAddress('');
              if (viewMode !== 'stage') setViewMode('stage');
              void desktopBridge.newTab();
            }}
            icon={<span aria-hidden="true">+</span>}
          />
        </div>
        <BrowserViewSwitch viewMode={viewMode} evidenceCount={mirror.evidenceCount} onChange={setViewMode} />
      </div>

      {viewMode === 'stage' && (
        <div className="browser-chrome">
          <div className="browser-bar">
            <BrowserNavBar
              canGoBack={Boolean(desktopState?.canGoBack)}
              canGoForward={Boolean(desktopState?.canGoForward)}
              canReload={Boolean(desktopState?.activeId)}
              loading={pageLoading}
              backTitle={desktopState?.canGoBack ? '后退' : '没有可后退的页面'}
              forwardTitle={desktopState?.canGoForward ? '前进' : '没有可前进的页面'}
              reloadTitle="刷新当前页面"
              onBack={() => desktopBridge.back()}
              onForward={() => desktopBridge.forward()}
              onReload={() => desktopBridge.reload()}
              onStop={() => desktopBridge.stop()}
            />
            <BrowserAddressForm
              inputRef={addressRef}
              value={address}
              placeholder="搜索或输入网址"
              loading={pageLoading}
              badge={localPage && !editing && !freshTab ? <span className="browser-address-lock">本机</span> : null}
              shortcutHint={omniboxShortcut}
              onChange={setAddress}
              onEditingChange={setEditing}
              onSubmit={submitAddress}
            />
            <div className="browser-menu">
              <IconActionButton
                size="sm"
                className="icon-btn"
                label="浏览器菜单"
                title="更多"
                onClick={openDesktopMenu}
                icon={<Icon name="more" />}
              />
            </div>
          </div>
          {pageLoading && <div className="browser-loading-bar" aria-hidden="true" />}
          {findOpen && (
            <form
              className="browser-find"
              onSubmit={(event) => { event.preventDefault(); desktopBridge.find(findText); }}
              onKeyDown={(event) => {
                if (event.key !== 'Escape' || event.nativeEvent?.isComposing || event.keyCode === 229) return;
                event.preventDefault();
                event.stopPropagation();
                setFindOpen(false);
                setFindText('');
                desktopBridge.find('');
                document.querySelector<HTMLButtonElement>('.browser-menu button')?.focus();
              }}
            >
              <input
                autoFocus
                aria-label="页内查找"
                placeholder="在页面中查找"
                value={findText}
                onChange={(event) => setFindText(event.target.value)}
              />
              <ActionButton type="submit" variant="secondary" size="xs">查找</ActionButton>
              <ActionButton
                variant="ghost"
                size="xs"
                onClick={() => { setFindOpen(false); setFindText(''); desktopBridge.find(''); }}
              >
                关闭
              </ActionButton>
            </form>
          )}
        </div>
      )}

      <AgentControlBar />
      <HandoffBanner />

      {viewMode === 'evidence'
        ? <BrowserEvidenceView sessionId={sessionId} />
        : (
          <>
            {(desktopState?.error || error) && (
              <p className="browser-reason is-error" role="alert">{desktopState?.error || error}</p>
            )}
            <div
              id="mirror-stage"
              className={`mirror-stage${freshTab ? ' is-fresh' : ''}${desktopControlled ? ' is-agent-controlled' : ''}`}
              ref={stageRef}
              role="application"
              aria-label="内置浏览器画面"
            >
              {freshTab
                ? (
                  <div className="browser-newt">
                    <WorkspaceEntryCards
                      entries={workspaceEntries}
                      onNavigateUrl={navigateTo}
                      onOpenPreview={(path) => {
                        void useStore.getState().openPreview(path);
                        useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'preview' });
                      }}
                    />
                    {displayRecents.length > 0 && (
                      <section className="browser-recents" aria-label="最近访问">
                        <div className="browser-section-head">
                          <span>最近访问</span>
                          <ActionButton
                            variant="ghost"
                            size="xs"
                            className="browser-recents-clear"
                            label="清空"
                            onClick={handleClearRecents}
                          >
                            清空
                          </ActionButton>
                        </div>
                        <div className="browser-recents-list">
                          {displayRecents.map((item) => {
                            const title = item.title || recentHost(item.url);
                            const host = recentHost(item.url);
                            return (
                              <div key={item.url} className="browser-recent-item">
                                <ActionButton
                                  variant="ghost"
                                  size="sm"
                                  className="browser-recent"
                                  label={`${title} ${host}`}
                                  onClick={() => navigateTo(item.url)}
                                >
                                  <RecentMark item={item} />
                                  <span className="browser-recent-copy">
                                    <strong>{title}</strong>
                                    <em className="mono">{host}</em>
                                  </span>
                                </ActionButton>
                                <IconActionButton
                                  size="xs"
                                  variant="ghost"
                                  className="browser-recent-remove"
                                  label={`移除 ${title}`}
                                  title="移除此记录"
                                  onClick={() => void handleRemoveRecent(item.url)}
                                  icon={<Icon name="close" />}
                                />
                              </div>
                            );
                          })}
                        </div>
                      </section>
                    )}
                    {workspaceEntries.length === 0 && displayRecents.length === 0 && (
                      <div className="browser-startup-empty">
                        <EmptyState
                          borderless
                          compact
                          icon={<Icon name="search" />}
                          title="准备浏览网页"
                          description="在上方地址栏输入网址，或点击常用本机端口立即访问。"
                        />
                        <QuickLocalPortChips onSelectUrl={navigateTo} />
                      </div>
                    )}
                  </div>
                )
                : (
                  <div className="mirror-empty">
                    {desktopState?.cover && <img className="browser-cover" src={desktopState.cover} alt="" />}
                  </div>
                )}
            </div>
            {consoleOpen && (
              <BrowserConsoleDrawer
                networkLog={networkLog}
                text={consoleText}
                closeLabel="关闭控制台"
                onClose={() => setConsoleOpen(false)}
              />
            )}
            {desktopState?.emulated && (
              <div className="browser-status">
                <p id="mirror-hint" className="mirror-hint">
                  {`设备模拟 ${desktopState.emulated.width}×${desktopState.emulated.height}`}
                  <ActionButton
                    variant="ghost"
                    size="xs"
                    className="browser-reset"
                    onClick={() => desktopBridge.resetEmulation()}
                  >
                    还原
                  </ActionButton>
                </p>
              </div>
            )}
          </>
        )}
    </div>
  );
}
