import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { DropdownMenu, type DropdownMenuItemData } from '@astryxdesign/core/DropdownMenu';
import { errorInfo } from '../../../lib/errors.js';
import { useStore } from '../../../store.js';
import { api } from '../../../api.js';
import { isModalBlockingShortcuts, isShortcutModifier, platformModifier } from '../../../lib/interaction.js';
import {
  clientPointToViewport,
  extractWorkspaceBrowserEntries,
  resolveMirrorKeyCommand,
  userPageUrl
} from '../../../lib/browser-mirror.js';
import { supportsAnchoredLayers } from '../../../lib/theme.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { EmptyState } from '../../ui/EmptyState.js';
import { IconActionButton } from '../../ui/IconActionButton.js';
import { StatusPill } from '../../ui/StatusPill.js';
import { Icon } from '../../Icon.jsx';
import { AgentControlBar, HandoffBanner } from './AgentControlBar.js';
import { BrowserEvidenceView } from './BrowserEvidenceView.js';
import {
  AgentTargetOverlay,
  BrowserAddressForm,
  BrowserConsoleDrawer,
  BrowserNavBar,
  BrowserViewSwitch,
  cleanLaunchNote,
  insertBrowserElementQuote,
  QuickLocalPortChips,
  recentHost,
  useContainedStageBox,
  WorkspaceEntryCards
} from './shared.js';

const WHEEL_BATCH_MS = 60;

export function WebBrowserPanel() {
  const sessionId = useStore((state) => state.sessionId);
  const mirror = useStore((state) => state.ui.mirror);
  const browserStatus = useStore((state) => state.ui.browserStatus);
  const commandTasks = useStore((state) => state.commandTasks);
  const changedFiles = useStore((state) => state.changedFiles);
  const [viewMode, setViewMode] = useState<'stage' | 'evidence'>('stage');
  const [address, setAddress] = useState(mirror.url || '');
  const [editing, setEditing] = useState(false);
  const [frameSrc, setFrameSrc] = useState('');
  const [frameSize, setFrameSize] = useState({ width: 0, height: 0 });
  const [naturalSize, setNaturalSize] = useState({ width: 0, height: 0 });
  const [pickMode, setPickMode] = useState(false);
  const [consoleOpen, setConsoleOpen] = useState(false);
  const [networkLog, setNetworkLog] = useState(false);
  const [consoleText, setConsoleText] = useState('');
  const [launching, setLaunching] = useState(false);
  const [launchNote, setLaunchNote] = useState('');
  const [navPending, setNavPending] = useState(false);
  const [actionError, setActionError] = useState('');
  const [menuOpen, setMenuOpen] = useState(false);

  const stageRef = useRef<HTMLDivElement>(null);
  const imgRef = useRef<HTMLImageElement>(null);
  const addressRef = useRef<HTMLInputElement>(null);
  const dragStartRef = useRef<{ x: number; y: number } | null>(null);
  const suppressClickRef = useRef(false);
  const wheelTimerRef = useRef<number | null>(null);
  const wheelBatchRef = useRef<{
    sessionId: string;
    lane: string;
    x: number;
    y: number;
    deltaX: number;
    deltaY: number;
  } | null>(null);

  const activeLane = mirror.activeLane || sessionId || '';
  const anchored = supportsAnchoredLayers();
  const modLabel = platformModifier();
  const omniboxShortcut = modLabel === '⌘' ? '⌘L' : `${modLabel}+L`;
  const currentOrigin = typeof window !== 'undefined' ? window.location.origin : '';

  const statusMeta = browserStatus as (typeof browserStatus & {
    canGoBack?: boolean;
    canGoForward?: boolean;
    loading?: boolean;
    title?: string;
  }) | null;

  const hasValidUrl = Boolean(mirror.url && mirror.url !== 'about:blank');
  const hasActivePage = Boolean(sessionId && (frameSrc || hasValidUrl || mirror.mode === 'live'));
  const isLoading = Boolean(navPending || (mirror.mode !== 'closed' && (mirror.loading ?? statusMeta?.loading)));
  const canGoBack = Boolean(sessionId && hasActivePage && (mirror.canGoBack ?? statusMeta?.canGoBack));
  const canGoForward = Boolean(sessionId && hasActivePage && (mirror.canGoForward ?? statusMeta?.canGoForward));
  const canReload = Boolean(sessionId && (hasActivePage || isLoading));

  const stageImgWidth = naturalSize.width > 0 ? naturalSize.width : (frameSize.width || 1280);
  const stageImgHeight = naturalSize.height > 0 ? naturalSize.height : (frameSize.height || 800);
  const [viewportRef, fittedCanvasBox] = useContainedStageBox(stageImgWidth, stageImgHeight);

  const clearWheelBatch = useCallback(() => {
    if (wheelTimerRef.current !== null) {
      window.clearTimeout(wheelTimerRef.current);
      wheelTimerRef.current = null;
    }
    wheelBatchRef.current = null;
  }, []);

  useEffect(() => clearWheelBatch, [clearWheelBatch, sessionId, activeLane]);

  useEffect(() => {
    setFrameSrc('');
    setFrameSize({ width: 0, height: 0 });
    setNaturalSize({ width: 0, height: 0 });
    setPickMode(false);
    setActionError('');
  }, [sessionId]);

  useEffect(() => {
    if (sessionId) {
      useStore.getState().ensureMirror();
      void useStore.getState().loadBrowserStatus();
    }
  }, [sessionId]);

  useEffect(() => {
    if (!editing) {
      setAddress(mirror.url && mirror.url !== 'about:blank' ? mirror.url : '');
    }
  }, [mirror.url, editing]);

  const mirrorIncapable = browserStatus?.capable === false;

  useEffect(() => {
    if (!sessionId || viewMode !== 'stage' || browserStatus?.capable === false) {
      return undefined;
    }
    let source: EventSource | null = null;
    const onFrame = (message: MessageEvent<string>) => {
      try {
        const data = JSON.parse(message.data) as {
          frame?: string;
          data?: string;
          width?: number;
          height?: number;
          w?: number;
          h?: number;
        };
        const raw = data.frame || data.data || '';
        if (raw) {
          setFrameSrc(raw.startsWith('data:') ? raw : `data:image/jpeg;base64,${raw}`);
        }
        const width = Number(data.width ?? data.w);
        const height = Number(data.height ?? data.h);
        if (Number.isFinite(width) && Number.isFinite(height) && width > 0 && height > 0) {
          setFrameSize({ width, height });
        }
      } catch { /* 忽略格式异常帧 */ }
    };
    const openStream = () => {
      if (source || document.hidden) return;
      source = new EventSource(`/api/sessions/${encodeURIComponent(sessionId)}/browser/stream`);
      source.addEventListener('frame', onFrame as EventListener);
    };
    const closeStream = () => {
      if (!source) return;
      source.removeEventListener('frame', onFrame as EventListener);
      source.close();
      source = null;
    };
    const onVisibility = () => {
      if (document.hidden) closeStream();
      else openStream();
    };
    openStream();
    document.addEventListener('visibilitychange', onVisibility);
    return () => {
      document.removeEventListener('visibilitychange', onVisibility);
      closeStream();
    };
  }, [sessionId, viewMode, mirrorIncapable]);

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
  }, [viewMode]);

  const navigateTo = useCallback(async (rawUrl: string) => {
    if (!sessionId) return;
    const page = userPageUrl(rawUrl);
    if (!page) {
      setActionError('请输入有效的 http(s) 地址，例如 localhost:5173');
      return;
    }
    setActionError('');
    setAddress(page);
    setEditing(false);
    setNavPending(true);
    try {
      const res = await api.browserNavigate(sessionId, page, activeLane);
      if (!res?.ok) setActionError(res?.error || '导航失败');
    } catch (failure) {
      setActionError(errorInfo(failure).message || '导航失败');
    } finally {
      setNavPending(false);
    }
  }, [sessionId, activeLane]);

  async function submitAddress(event: React.FormEvent) {
    event.preventDefault();
    if (!sessionId) return;
    const trimmed = address.trim();
    if (!trimmed) {
      addressRef.current?.focus();
      return;
    }
    await navigateTo(trimmed);
  }

  function pointerCoords(clientX: number, clientY: number) {
    const img = imgRef.current;
    if (!img) return null;
    const rect = img.getBoundingClientRect();
    if (!rect.width || !rect.height) return null;
    const nw = img.naturalWidth || frameSize.width || 1280;
    const nh = img.naturalHeight || frameSize.height || 800;
    return clientPointToViewport(clientX, clientY, rect, nw, nh, {
      viewportWidth: frameSize.width,
      viewportHeight: frameSize.height
    });
  }

  function handleStagePointerDown(event: React.PointerEvent<HTMLImageElement>) {
    if (event.button !== 0 || !sessionId || !frameSrc || mirror.agentControlled || pickMode) {
      dragStartRef.current = null;
      return;
    }
    dragStartRef.current = pointerCoords(event.clientX, event.clientY);
  }

  async function handleStagePointerUp(event: React.PointerEvent<HTMLImageElement>) {
    const start = dragStartRef.current;
    dragStartRef.current = null;
    if (!start || event.button !== 0 || !sessionId || !frameSrc || mirror.agentControlled || pickMode) return;
    const end = pointerCoords(event.clientX, event.clientY);
    if (!end) return;
    const dist = Math.hypot(end.x - start.x, end.y - start.y);
    if (dist < 8) return;
    suppressClickRef.current = true;
    stageRef.current?.focus({ preventScroll: true });
    setActionError('');
    const res = await api.browserPointer(sessionId, {
      action: 'drag',
      x: start.x,
      y: start.y,
      targetX: end.x,
      targetY: end.y,
      browserSessionId: activeLane
    });
    if (!res?.ok) setActionError(res?.error || '拖拽未生效');
  }

  async function handleStageClick(event: React.MouseEvent<HTMLImageElement>) {
    stageRef.current?.focus({ preventScroll: true });
    if (suppressClickRef.current) {
      suppressClickRef.current = false;
      return;
    }
    if (!sessionId || mirror.agentControlled) return;
    const coords = pointerCoords(event.clientX, event.clientY);
    if (!coords) return;
    setActionError('');
    if (pickMode) {
      setPickMode(false);
      const res = await api.browserPick(sessionId, { ...coords, browserSessionId: activeLane });
      if (res?.ok && res.text) {
        insertBrowserElementQuote(res.text, '已将元素引用插入输入框');
      } else {
        setActionError(res?.error || '未能拾取到元素');
      }
      return;
    }
    const res = await api.browserPointer(sessionId, { action: 'click', ...coords, browserSessionId: activeLane });
    if (!res?.ok) setActionError(res?.error || '点击未生效');
  }

  async function handleStageDoubleClick(event: React.MouseEvent<HTMLImageElement>) {
    if (!sessionId || !frameSrc || mirror.agentControlled || pickMode) return;
    const coords = pointerCoords(event.clientX, event.clientY);
    if (!coords) return;
    setActionError('');
    const res = await api.browserPointer(sessionId, { action: 'dblclick', ...coords, browserSessionId: activeLane });
    if (!res?.ok) setActionError(res?.error || '双击未生效');
  }

  async function handleStageContextMenu(event: React.MouseEvent<HTMLImageElement>) {
    if (!sessionId || !frameSrc || mirror.agentControlled || pickMode) return;
    const coords = pointerCoords(event.clientX, event.clientY);
    if (!coords) return;
    event.preventDefault();
    stageRef.current?.focus({ preventScroll: true });
    setActionError('');
    const res = await api.browserPointer(sessionId, {
      action: 'contextmenu',
      ...coords,
      browserSessionId: activeLane
    });
    if (!res?.ok) setActionError(res?.error || '右键操作未生效');
  }

  function flushWheelBatch() {
    wheelTimerRef.current = null;
    const batch = wheelBatchRef.current;
    wheelBatchRef.current = null;
    if (!batch || (!batch.deltaX && !batch.deltaY)) return;
    void api.browserPointer(batch.sessionId, {
      action: 'wheel',
      x: batch.x,
      y: batch.y,
      deltaX: Math.round(batch.deltaX),
      deltaY: Math.round(batch.deltaY),
      browserSessionId: batch.lane
    });
  }

  function handleWheel(event: React.WheelEvent<HTMLDivElement>) {
    if (!sessionId || !frameSrc || mirror.agentControlled) return;
    const coords = pointerCoords(event.clientX, event.clientY);
    if (!coords) return;
    const current = wheelBatchRef.current;
    if (current && current.sessionId === sessionId && current.lane === activeLane) {
      current.x = coords.x;
      current.y = coords.y;
      current.deltaX += event.deltaX;
      current.deltaY += event.deltaY;
    } else {
      wheelBatchRef.current = {
        sessionId,
        lane: activeLane,
        x: coords.x,
        y: coords.y,
        deltaX: event.deltaX,
        deltaY: event.deltaY
      };
    }
    if (wheelTimerRef.current === null) {
      wheelTimerRef.current = window.setTimeout(flushWheelBatch, WHEEL_BATCH_MS);
    }
  }

  async function handleKeyDown(event: React.KeyboardEvent<HTMLDivElement>) {
    if (event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (event.key === 'Escape' && pickMode) {
      event.preventDefault();
      event.stopPropagation();
      setPickMode(false);
      return;
    }
    if (!sessionId || !frameSrc || mirror.agentControlled) return;
    if (document.activeElement !== stageRef.current || isModalBlockingShortcuts()) return;
    if (isShortcutModifier(event) && event.key.toLowerCase() === 'l') return;

    const cmd = resolveMirrorKeyCommand({
      key: event.key,
      code: event.code,
      ctrlKey: event.ctrlKey,
      metaKey: event.metaKey,
      altKey: event.altKey,
      shiftKey: event.shiftKey,
      isComposing: event.nativeEvent.isComposing,
      keyCode: event.keyCode,
      getModifierState: (k) => event.getModifierState?.(k) ?? false
    });
    if (!cmd) return;
    event.preventDefault();
    event.stopPropagation();
    await api.browserKeys(sessionId, { ...cmd, browserSessionId: activeLane });
  }

  const toggleLogs = useCallback(async (network: boolean) => {
    if (!sessionId) return;
    if (consoleOpen && networkLog === network) {
      setConsoleOpen(false);
      return;
    }
    setNetworkLog(network);
    setConsoleOpen(true);
    const res = await api.browserLogs(sessionId, { network, browserSessionId: activeLane });
    setConsoleText(res?.text || (network ? '没有网络记录' : '没有控制台记录'));
  }, [sessionId, consoleOpen, networkLog, activeLane]);

  const openDesktopWindow = useCallback(async () => {
    setLaunching(true);
    setLaunchNote('');
    try {
      const data = await api.openBrowserWindow();
      const message = cleanLaunchNote(data?.message);
      setLaunchNote(data?.ok === false ? (message || '未能打开内置窗口') : (message || '窗口已打开'));
    } catch (failure) {
      setLaunchNote(errorInfo(failure).message || '未能打开内置窗口，可继续使用实时画面或系统浏览器');
    } finally {
      setLaunching(false);
    }
  }, []);

  const externalUrl = /^https?:\/\//i.test(mirror.url || '') ? mirror.url : null;
  const unavailable = browserStatus && !browserStatus.available;
  const vpW = mirror.lastAction?.viewportWidth || frameSize.width || stageImgWidth || 1280;
  const vpH = mirror.lastAction?.viewportHeight || frameSize.height || stageImgHeight || 800;
  const actionBox = mirror.lastAction?.box;
  const cursorX = mirror.lastAction?.x;
  const cursorY = mirror.lastAction?.y;

  const pageTitle = (mirror.title ?? statusMeta?.title ?? '').trim()
    || (hasValidUrl ? recentHost(mirror.url) : '')
    || '内置浏览器';

  const workspaceEntries = useMemo(
    () => extractWorkspaceBrowserEntries({
      commandTasks,
      changedFiles,
      mirrorUrl: hasValidUrl ? mirror.url : '',
      mirrorTitle: pageTitle,
      currentOrigin
    }),
    [commandTasks, changedFiles, hasValidUrl, mirror.url, pageTitle, currentOrigin]
  );

  const resizeViewport = useCallback(async (width: number, height: number) => {
    if (!sessionId || mirror.agentControlled) return;
    setActionError('');
    const res = await api.browserResize(sessionId, { width, height, browserSessionId: activeLane });
    if (!res?.ok) setActionError(res?.error || '视口切换失败');
  }, [sessionId, activeLane, mirror.agentControlled]);

  const overflowItems: DropdownMenuItemData[] = useMemo(() => {
    const items: DropdownMenuItemData[] = [
      {
        id: 'viewport-desktop',
        label: '桌面视口 (1280×800)',
        icon: <Icon name="browser" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => { void resizeViewport(1280, 800); }
      },
      {
        id: 'viewport-tablet',
        label: '平板视口 (768×840)',
        icon: <Icon name="browser" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => { void resizeViewport(768, 840); }
      },
      {
        id: 'viewport-mobile',
        label: '手机视口 (390×840)',
        icon: <Icon name="browser" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => { void resizeViewport(390, 840); }
      },
      {
        id: 'console',
        label: consoleOpen && !networkLog ? '隐藏页面控制台' : '页面控制台',
        icon: <Icon name="code" />,
        isDisabled: !sessionId,
        onClick: () => { void toggleLogs(false); }
      },
      {
        id: 'network',
        label: consoleOpen && networkLog ? '隐藏网络记录' : '网络记录',
        icon: <Icon name="pulse" />,
        isDisabled: !sessionId,
        onClick: () => { void toggleLogs(true); }
      },
      {
        id: 'open-desktop',
        label: launching ? '正在打开独立窗口…' : '在独立窗口打开',
        icon: <Icon name="sidebar" />,
        isDisabled: launching,
        onClick: () => { void openDesktopWindow(); }
      }
    ];
    if (externalUrl) {
      items.push({
        id: 'open-external',
        label: '在系统浏览器打开',
        icon: <Icon name="chevron" />,
        onClick: () => { window.open(externalUrl, '_blank', 'noopener,noreferrer'); }
      });
    }
    items.push({
      id: 'refresh-status',
      label: '刷新运行时状态',
      icon: <Icon name="refresh" />,
      isDisabled: !sessionId,
      onClick: () => { void useStore.getState().loadBrowserStatus(); }
    });
    return items;
  }, [sessionId, hasActivePage, mirror.agentControlled, consoleOpen, networkLog, launching, externalUrl, resizeViewport, toggleLogs, openDesktopWindow]);

  return (
    <div id="panel-browser" className={`panel browser-panel is-web${mirror.agentControlled ? ' is-agent-controlled' : ''}`}>
      <div className="browser-topbar">
        <div className="browser-web-title-group">
          {isLoading
            ? <span className="browser-tab-spin" aria-hidden="true" />
            : <span className={`browser-web-dot${hasActivePage ? ' is-live' : ''}`} aria-hidden="true" />}
          <span className="browser-web-title" title={hasValidUrl ? `${pageTitle} · ${mirror.url}` : pageTitle}>
            {pageTitle}
          </span>
          {pickMode && (
            <StatusPill tone="info" size="sm" className="browser-pick-pill">
              点击页面拾取元素
            </StatusPill>
          )}
        </div>
        <BrowserViewSwitch viewMode={viewMode} evidenceCount={mirror.evidenceCount} onChange={setViewMode} />
      </div>

      {viewMode === 'stage' && (
        <div className="browser-chrome">
          <div className="browser-bar">
            <BrowserNavBar
              canGoBack={canGoBack}
              canGoForward={canGoForward}
              canReload={canReload}
              loading={isLoading}
              backTitle={canGoBack ? '后退' : '没有可后退的页面'}
              forwardTitle={canGoForward ? '前进' : '没有可前进的页面'}
              reloadTitle={isLoading ? '停止加载' : canReload ? '刷新页面' : '打开页面后可刷新'}
              onBack={() => { if (sessionId) void api.browserBack(sessionId, activeLane); }}
              onForward={() => { if (sessionId) void api.browserForward(sessionId, activeLane); }}
              onReload={() => { if (sessionId) void api.browserReload(sessionId, activeLane); }}
              onStop={() => {
                if (!sessionId) return;
                setNavPending(false);
                void api.browserStop(sessionId, activeLane);
              }}
            />
            <BrowserAddressForm
              inputRef={addressRef}
              value={address}
              placeholder="输入 http(s):// 或 localhost:端口"
              loading={isLoading}
              badge={hasValidUrl && !editing && /^https?:\/\/(?:localhost|127\.0\.0\.1|\[::1\])(?::|\/|$)/i.test(mirror.url || '')
                ? <span className="browser-address-lock">本机</span>
                : null}
              shortcutHint={omniboxShortcut}
              onChange={setAddress}
              onEditingChange={setEditing}
              onSubmit={submitAddress}
            />
            <IconActionButton
              size="sm"
              variant={pickMode ? 'primary' : 'ghost'}
              active={pickMode}
              className="browser-pick-icon-btn"
              label={pickMode ? '取消选元素' : '选元素'}
              title={pickMode ? '取消选元素 (Esc)' : '选择页面元素引用到对话'}
              disabled={!sessionId || !frameSrc || mirror.agentControlled}
              onClick={() => setPickMode((v) => !v)}
              icon={(
                <svg viewBox="0 0 16 16" aria-hidden="true">
                  <path d="M3 3h3.2M3 3v3.2M13 3h-3.2M13 3v3.2M3 13h3.2M3 13v-3.2M9.2 9.2 13 13M8 6.2a1.8 1.8 0 1 0 0 3.6 1.8 1.8 0 0 0 0-3.6Z" stroke="currentColor" strokeWidth="1.35" fill="none" strokeLinecap="round" strokeLinejoin="round" />
                </svg>
              )}
            />
            <div className="browser-menu" data-workbench-menu-open={menuOpen || undefined}>
              <DropdownMenu
                placement="below"
                alignment="end"
                menuWidth={184}
                presentation={anchored ? 'popover' : 'bottom-sheet'}
                isMenuOpen={menuOpen}
                onOpenChange={setMenuOpen}
                renderTrigger={(props) => (
                  <IconActionButton
                    {...props}
                    size="sm"
                    variant="ghost"
                    className="icon-btn"
                    label="浏览器菜单"
                    title="更多"
                    icon={<Icon name="more" />}
                  />
                )}
                items={overflowItems}
              />
            </div>
          </div>
          {isLoading && <div className="browser-loading-bar" aria-hidden="true" />}
        </div>
      )}

      <AgentControlBar />
      <HandoffBanner />

      {viewMode === 'evidence'
        ? <BrowserEvidenceView sessionId={sessionId} />
        : (
          <>
            {actionError && <p className="browser-reason is-error" role="alert">{actionError}</p>}
            {launchNote && <p className="browser-reason browser-web-note" role="status">{launchNote}</p>}
            {unavailable && (
              <div className="browser-unavailable" role="status">
                <p><strong>内置浏览器当前不可用：</strong>{browserStatus.reason || '运行时未就绪'}</p>
                <p>可刷新浏览器状态，或在系统浏览器中打开目标网址（兼容 Windows / macOS / Linux）。</p>
                <div className="browser-unavailable-actions">
                  <ActionButton
                    variant="secondary"
                    size="xs"
                    className="browser-ctrl-btn"
                    onClick={() => useStore.getState().loadBrowserStatus()}
                  >
                    重新检测运行时
                  </ActionButton>
                  {externalUrl && (
                    <a className="browser-ctrl-btn" href={externalUrl} target="_blank" rel="noreferrer">
                      在系统浏览器打开
                    </a>
                  )}
                </div>
              </div>
            )}
            <div
              id="mirror-stage"
              ref={stageRef}
              className={`mirror-stage is-interactive${pickMode ? ' is-picking' : ''}${mirror.agentControlled ? ' is-agent-controlled' : ''}`}
              tabIndex={0}
              role="application"
              aria-label="远程浏览器实时交互画面（点击、右键、滚轮与按键会同步到页面）"
              onWheel={handleWheel}
              onKeyDown={handleKeyDown}
            >
              {frameSrc
                ? (
                  <div ref={viewportRef} className="mirror-stage-viewport">
                    <div
                      className="mirror-stage-canvas"
                      style={fittedCanvasBox
                        ? { width: `${fittedCanvasBox.width}px`, height: `${fittedCanvasBox.height}px` }
                        : undefined}
                    >
                      <img
                        ref={imgRef}
                        className="mirror-frame"
                        src={frameSrc}
                        alt="浏览器实时画面"
                        onLoad={(event) => {
                          const { naturalWidth, naturalHeight } = event.currentTarget;
                          if (naturalWidth > 0 && naturalHeight > 0) {
                            setNaturalSize({ width: naturalWidth, height: naturalHeight });
                          }
                        }}
                        onPointerDown={handleStagePointerDown}
                        onPointerUp={handleStagePointerUp}
                        onClick={handleStageClick}
                        onDoubleClick={handleStageDoubleClick}
                        onContextMenu={handleStageContextMenu}
                        draggable={false}
                      />
                      {mirror.agentControlled && (
                        <AgentTargetOverlay box={actionBox} x={cursorX} y={cursorY} stageWidth={vpW} stageHeight={vpH} />
                      )}
                    </div>
                  </div>
                )
                : (
                  <div className="browser-web-empty">
                    <EmptyState
                      borderless
                      compact
                      icon={<Icon name="search" />}
                      title={hasValidUrl ? '正在等待实时画面' : '内置浏览器就绪'}
                      description={hasValidUrl
                        ? `当前地址：${mirror.url}`
                        : '输入网址即可远程浏览与交互；也可点击常用本机端口快速打开。'}
                    />
                    <WorkspaceEntryCards
                      entries={workspaceEntries}
                      onNavigateUrl={(target) => { void navigateTo(target); }}
                      onOpenPreview={(path) => {
                        void useStore.getState().openPreview(path);
                        useStore.getState().setUi({ inspectorOpen: true, inspectorTab: 'preview' });
                      }}
                    />
                    <QuickLocalPortChips onSelectUrl={(target) => { void navigateTo(target); }} />
                  </div>
                )}
            </div>
            {consoleOpen && (
              <BrowserConsoleDrawer
                networkLog={networkLog}
                text={consoleText}
                closeLabel="关闭日志"
                onClose={() => setConsoleOpen(false)}
              />
            )}
          </>
        )}
    </div>
  );
}
