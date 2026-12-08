import React, { useEffect, useRef, useState } from 'react';
import type { DesktopBridge, DesktopBrowserState } from '../../../types/desktop.js';
import { useStore } from '../../../store.js';
import { isModalBlockingShortcuts, isShortcutModifier } from '../../../lib/interaction.js';
import { userPageUrl } from '../../../lib/browser-mirror.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { AgentControlBar, HandoffBanner } from './AgentControlBar.js';
import { BrowserEvidenceView } from './BrowserEvidenceView.js';
import {
  BrowserAddressForm,
  BrowserConsoleDrawer,
  BrowserControlNotice,
  BrowserNavBar,
  insertBrowserElementQuote,
  recentHost,
  RecentMark,
  visibleStageRect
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
  const [viewMode, setViewMode] = useState<'stage' | 'evidence'>('stage');
  const stageRef = useRef<HTMLDivElement>(null);
  const addressRef = useRef<HTMLInputElement>(null);
  const freshTabRef = useRef(false);
  const [address, setAddress] = useState('');
  const [editing, setEditing] = useState(false);
  const [error, setError] = useState('');
  const [consoleOpen, setConsoleOpen] = useState(false);
  const [consoleText, setConsoleText] = useState('');
  const [networkLog, setNetworkLog] = useState(false);
  const [findOpen, setFindOpen] = useState(false);
  const [findText, setFindText] = useState('');
  const [desktopState, setDesktopState] = useState<DesktopBrowserState | null>(null);
  const freshTab = !desktopState?.url || desktopState.url.includes('/marker/');
  freshTabRef.current = freshTab;
  const pageLoading = Boolean(desktopState?.loading);

  useEffect(() => {
    desktopBridge.setWorkspace(workspace || '');
    if (sessionId) {
      desktopBridge.ensureTab(sessionId);
      useStore.getState().ensureMirror();
      void useStore.getState().loadBrowserStatus();
    }
    const stopState = desktopBridge.onState(setDesktopState);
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
    if (editing) return;
    const url = desktopState?.url || '';
    setAddress(!url || url.includes('/marker/') ? '' : url);
  }, [desktopState?.url, editing]);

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

  function submitAddress(event: React.FormEvent) {
    event.preventDefault();
    const value = address.trim();
    if (!value) { addressRef.current?.focus(); return; }
    const page = userPageUrl(value);
    setEditing(false);
    if (!page) { setError('地址无效'); return; }
    setError('');
    desktopBridge.navigate(page);
  }

  async function toggleConsole(network = false) {
    if (consoleOpen && networkLog === network) { setConsoleOpen(false); return; }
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
      addressRef.current?.focus();
      addressRef.current?.select();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [desktopBridge]);

  async function openDesktopMenu() {
    const action = await desktopBridge.openMenu();
    if (action === 'find') setFindOpen(true);
    if (action === 'console') toggleConsole(false);
    if (action === 'network') toggleConsole(true);
    if (action === 'pick') {
      const result = await desktopBridge.pick();
      if (result?.text) insertBrowserElementQuote(result.text);
    }
  }

  const shownUrl = !editing ? (desktopState?.url || '') : address;
  let localPage = false;
  try {
    const host = new URL(shownUrl).hostname.replace(/^\[|\]$/g, '');
    localPage = host === 'localhost' || host === '127.0.0.1' || host === '::1';
  } catch { /* 还不是完整地址 */ }
  const activeDesktopTab = (desktopState?.tabs || []).find((tab) => tab.id === desktopState?.activeId);
  const desktopControlled = Boolean(activeDesktopTab?.agentControlled || mirror.agentControlled);
  const desktopControlStatus = activeDesktopTab?.controlStatus || mirror.controlStatus || '';

  return (
    <div id="panel-browser" className={`panel browser-panel is-desktop${desktopControlled ? ' is-agent-controlled' : ''}`}>
      <AgentControlBar viewMode={viewMode} onViewModeChange={setViewMode} />
      <HandoffBanner />
      {viewMode === 'evidence'
        ? <BrowserEvidenceView sessionId={sessionId} />
        : (
          <>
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
                      onClick={() => desktopBridge.selectTab(tab.id)}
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
                onClick={() => desktopBridge.newTab()}
                icon={<span aria-hidden="true">+</span>}
              />
            </div>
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
                    icon={(
                      <svg viewBox="0 0 16 16" aria-hidden="true">
                        <circle cx="3.5" cy="8" r="1.15" fill="currentColor" />
                        <circle cx="8" cy="8" r="1.15" fill="currentColor" />
                        <circle cx="12.5" cy="8" r="1.15" fill="currentColor" />
                      </svg>
                    )}
                  />
                </div>
              </div>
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
            {(desktopState?.error || error) && <p className="browser-reason is-error">{desktopState?.error || error}</p>}
            {desktopControlled && (
              <BrowserControlNotice
                className="browser-desktop-control-banner"
                textClassName="browser-desktop-control-text"
                label="Pilot 正在控制页面"
                status={desktopControlStatus}
                lane={mirror.activeLane}
                role="status"
              />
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
                    <form onSubmit={submitAddress}>
                      <input
                        aria-label="搜索或输入网址"
                        placeholder="搜索或输入网址"
                        spellCheck={false}
                        autoComplete="off"
                        value={address}
                        onChange={(event) => setAddress(event.target.value)}
                        onFocus={(event) => { setEditing(true); event.target.select(); }}
                        onBlur={() => setEditing(false)}
                      />
                    </form>
                    {(desktopState?.recents || []).length > 0 && (
                      <div className="browser-recents">
                        <p>最近访问</p>
                        {(desktopState?.recents || []).map((item) => {
                          const title = item.title || recentHost(item.url);
                          const host = recentHost(item.url);
                          return (
                            <ActionButton
                              key={item.url}
                              variant="ghost"
                              size="sm"
                              className="browser-recent"
                              label={`${title} ${host}`}
                              onClick={() => desktopBridge.navigate(item.url)}
                            >
                              <RecentMark item={item} />
                              <span className="browser-recent-copy">
                                <strong>{title}</strong>
                                <em>{host}</em>
                              </span>
                            </ActionButton>
                          );
                        })}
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
