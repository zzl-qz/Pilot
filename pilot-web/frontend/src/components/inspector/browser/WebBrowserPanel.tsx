import React, { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { DropdownMenu, type DropdownMenuItemData } from '@astryxdesign/core/DropdownMenu';
import { humanizeError } from '../../../lib/errors.js';
import { openExternalUrl } from '../../../lib/external-links.js';
import { useStore } from '../../../store.js';
import { api, type BrowserTabItem } from '../../../api.js';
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
import { BrowserTabOwnershipStrip as BrowserTabStrip } from './BrowserTabOwnershipStrip.js';
import { BrowserHumanToolbar } from './BrowserHumanToolbar.js';
import { BrowserPerfDrawer } from './BrowserPerfDrawer.js';
import { sendUnifiedAnnotationToComposer } from '../../../lib/unified-annotations.js';
import {
  AgentTargetOverlay,
  BrowserAddressForm,
  BrowserConsoleDrawer,
  BrowserNavBar,
  BrowserViewSwitch,
  cleanLaunchNote,
  countDiagnosticIssuesFromText,
  insertBrowserDiagnosticsQuote,
  insertBrowserElementQuote,
  isProvisionalTitle,
  QuickLocalPortChips,
  recentHost,
  useContainedStageBox,
  WorkspaceEntryCards
} from './shared.js';
import './browser-panel.css';

const handleOpenExternal = (url: string) => void openExternalUrl(url).then((result) => { if (!result.ok) useStore.getState().showNotice(result.message); });

const WHEEL_BATCH_MS = 60;

export function browserCdpBadgeInfo(status: {
  externalCdp?: boolean;
  cdpEndpoint?: string;
  engineMode?: 'builtin' | 'cdp' | 'ego';
} | null | undefined) {
  if (status?.engineMode === 'ego') {
    return {
      label: 'Ego Lite',
      endpoint: '',
      title: '当前由本机 Ego Lite 外部引擎执行，点击打开浏览器引擎设置'
    };
  }
  if (!status?.externalCdp) return null;
  const endpoint = (status.cdpEndpoint || '').trim();
  return {
    label: '本机 Chrome',
    endpoint,
    title: endpoint
      ? `已接管本机 Chrome (${endpoint})，点击打开浏览器 CDP 设置`
      : '已接管本机 Chrome (CDP)，点击打开浏览器 CDP 设置'
  };
}

export function WebBrowserPanel({
  desktopSwitch
}: {
  desktopSwitch?: { onSwitchToDesktop: () => void };
} = {}) {
  const sessionId = useStore((state) => state.sessionId);
  const settingsOpen = useStore((state) => state.ui.settingsOpen);
  const mirror = useStore((state) => state.ui.mirror);
  const browserStatus = useStore((state) => state.ui.browserStatus);
  const commandTasks = useStore((state) => state.commandTasks);
  const changedFiles = useStore((state) => state.changedFiles);
  const [globalCdp, setGlobalCdp] = useState<{ externalCdp: boolean; cdpEndpoint: string; engineMode?: 'builtin' | 'cdp' | 'ego' } | null>(null);
  const [viewMode, setViewMode] = useState<'stage' | 'evidence'>('stage');
  const [address, setAddress] = useState(mirror.url || '');
  const [editing, setEditing] = useState(false);
  const [hasFrame, setHasFrame] = useState(false);
  const [framePageOverlay, setFramePageOverlay] = useState(false);
  const [frameSize, setFrameSize] = useState({ width: 0, height: 0 });
  const [naturalSize, setNaturalSize] = useState({ width: 0, height: 0 });
  const [pickMode, setPickMode] = useState(false);
  const [consoleOpen, setConsoleOpen] = useState(false);
  const [perfOpen, setPerfOpen] = useState(false);
  const [pageQuoteOpen, setPageQuoteOpen] = useState(false);
  const [pageQuoteText, setPageQuoteText] = useState('');
  const [pageQuoteComment, setPageQuoteComment] = useState('');
  const [networkLog, setNetworkLog] = useState(false);
  const [consoleErrorsOnly, setConsoleErrorsOnly] = useState(false);
  const [failedOnly, setFailedOnly] = useState(false);
  const [includeBody, setIncludeBody] = useState(false);
  const [consoleText, setConsoleText] = useState('');
  const [logsLoading, setLogsLoading] = useState(false);
  const [logsError, setLogsError] = useState(false);
  const [diagCounts, setDiagCounts] = useState({ consoleErrors: 0, failedRequests: 0 });
  const [tabs, setTabs] = useState<BrowserTabItem[]>([]);
  const [activeTabId, setActiveTabId] = useState('');
  const [, setTabsLoading] = useState(false);
  const [tabsBusy, setTabsBusy] = useState(false);
  const [emulatedScheme, setEmulatedScheme] = useState<'system' | 'dark' | 'light'>('system');
  const [emulatedOffline, setEmulatedOffline] = useState(false);
  const [viewportPreset, setViewportPreset] = useState<'desktop' | 'tablet' | 'mobile' | 'fit'>('desktop');
  const [launching, setLaunching] = useState(false);
  const [launchNote, setLaunchNote] = useState('');
  const [navPending, setNavPending] = useState(false);
  const [actionError, setActionError] = useState('');
  const [streamError, setStreamError] = useState(false);
  const [streamNonce, setStreamNonce] = useState(0);
  const [menuOpen, setMenuOpen] = useState(false);
  const [takeoverNudge, setTakeoverNudge] = useState(false);

  const stageRef = useRef<HTMLDivElement>(null);
  const imeRef = useRef<HTMLTextAreaElement>(null);
  const imgRef = useRef<HTMLImageElement>(null);
  const latestFrameSrcRef = useRef('');
  const frameSizeRef = useRef({ width: 0, height: 0 });
  const naturalSizeRef = useRef({ width: 0, height: 0 });
  const streamErrorRef = useRef(false);
  const framePageOverlayRef = useRef(false);
  const nudgeTimerRef = useRef<number | null>(null);
  const addressRef = useRef<HTMLInputElement>(null);
  const mountedRef = useRef(true);
  const imeComposingRef = useRef(false);
  const lastCompositionRef = useRef<{ text: string; at: number } | null>(null);
  const tabsSeqRef = useRef(0);
  const logsSeqRef = useRef(0);
  const navAbortRef = useRef<AbortController | null>(null);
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
    externalCdp?: boolean;
    cdpEndpoint?: string;
    engineMode?: 'builtin' | 'cdp' | 'ego';
    consoleErrors?: number;
    failedRequests?: number;
  }) | null;

  const cdpBadge = browserCdpBadgeInfo(
    statusMeta?.externalCdp !== undefined || statusMeta?.engineMode ? statusMeta : globalCdp
  );
  const externalCdp = Boolean(cdpBadge && cdpBadge.label !== 'Ego Lite');
  const egoEngineActive = statusMeta?.engineMode === 'ego' || (!statusMeta?.engineMode && globalCdp?.engineMode === 'ego');
  const openBrowserSettings = useCallback(() => {
    useStore.getState().setUi({ settingsOpen: true, settingsSection: 'browser' });
  }, []);

  const hasValidUrl = Boolean(mirror.url && mirror.url !== 'about:blank');
  const hasActivePage = Boolean(sessionId && (hasFrame || hasValidUrl || mirror.mode === 'live'));
  const isLoading = Boolean(navPending || (mirror.mode !== 'closed' && (mirror.loading ?? statusMeta?.loading)));
  const canGoBack = Boolean(sessionId && hasActivePage && (mirror.canGoBack ?? statusMeta?.canGoBack));
  const canGoForward = Boolean(sessionId && hasActivePage && (mirror.canGoForward ?? statusMeta?.canGoForward));
  const canReload = Boolean(sessionId && (hasActivePage || isLoading));

  const stageImgWidth = naturalSize.width > 0 ? naturalSize.width : (frameSize.width || 1280);
  const stageImgHeight = naturalSize.height > 0 ? naturalSize.height : (frameSize.height || 800);
  const [viewportRef, fittedCanvasBox] = useContainedStageBox(stageImgWidth, stageImgHeight);

  const clearLiveFrame = useCallback(() => {
    latestFrameSrcRef.current = '';
    frameSizeRef.current = { width: 0, height: 0 };
    naturalSizeRef.current = { width: 0, height: 0 };
    framePageOverlayRef.current = false;
    setHasFrame(false);
    setFramePageOverlay(false);
    setFrameSize({ width: 0, height: 0 });
    setNaturalSize({ width: 0, height: 0 });
  }, []);

  const clearWheelBatch = useCallback(() => {
    if (wheelTimerRef.current !== null) {
      window.clearTimeout(wheelTimerRef.current);
      wheelTimerRef.current = null;
    }
    wheelBatchRef.current = null;
  }, []);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      navAbortRef.current?.abort();
      navAbortRef.current = null;
      if (nudgeTimerRef.current !== null) {
        window.clearTimeout(nudgeTimerRef.current);
        nudgeTimerRef.current = null;
      }
    };
  }, []);

  useLayoutEffect(() => {
    if (hasFrame && imgRef.current && latestFrameSrcRef.current && imgRef.current.src !== latestFrameSrcRef.current) {
      imgRef.current.src = latestFrameSrcRef.current;
    }
  }, [hasFrame, mirror.url]);

  useEffect(() => clearWheelBatch, [clearWheelBatch, sessionId, activeLane]);

  useEffect(() => {
    navAbortRef.current?.abort();
    navAbortRef.current = null;
    tabsSeqRef.current += 1;
    logsSeqRef.current += 1;
    clearLiveFrame();
    setPickMode(false);
    setConsoleOpen(false);
    setConsoleText('');
    setLogsLoading(false);
    setLogsError(false);
    setDiagCounts({ consoleErrors: 0, failedRequests: 0 });
    setTabs([]);
    setActiveTabId('');
    setTabsLoading(false);
    setTabsBusy(false);
    setEmulatedScheme('system');
    setEmulatedOffline(false);
    setViewportPreset('desktop');
    setActionError('');
    streamErrorRef.current = false;
    setStreamError(false);
  }, [sessionId, clearLiveFrame]);

  useEffect(() => {
    tabsSeqRef.current += 1;
    logsSeqRef.current += 1;
    setTabs([]);
    setActiveTabId('');
  }, [activeLane]);

  useEffect(() => {
    if (typeof statusMeta?.consoleErrors !== 'number' && typeof statusMeta?.failedRequests !== 'number') return;
    setDiagCounts((prev) => ({
      consoleErrors: typeof statusMeta.consoleErrors === 'number' ? statusMeta.consoleErrors : prev.consoleErrors,
      failedRequests: typeof statusMeta.failedRequests === 'number' ? statusMeta.failedRequests : prev.failedRequests
    }));
  }, [statusMeta?.consoleErrors, statusMeta?.failedRequests]);

  useEffect(() => {
    if (sessionId) {
      useStore.getState().ensureMirror();
      if (!settingsOpen) void useStore.getState().loadBrowserStatus();
      return undefined;
    }
    if (settingsOpen) return undefined;
    const controller = new AbortController();
    void api.browserSettings(controller.signal).then((info) => {
      if (!controller.signal.aborted && info) {
        setGlobalCdp({ externalCdp: info.activeMode === 'cdp', cdpEndpoint: info.cdpEndpoint || '', engineMode: info.activeMode });
      }
    }).catch(() => {});
    return () => controller.abort();
  }, [sessionId, settingsOpen]);

  const lazyDeferred = Boolean(browserStatus && !browserStatus.available && browserStatus.lazyDeferred);
  const runtimeTransitioning = Boolean(
    browserStatus
    && !browserStatus.lazyDeferred
    && (!browserStatus.available || browserStatus.capable === false)
    && /正在|准备|连接中|切换/.test(browserStatus.reason || '')
  );

  useEffect(() => {
    if (!sessionId || !runtimeTransitioning) return undefined;
    let active = true;
    let attempts = 0;
    let timer: ReturnType<typeof setTimeout> | null = null;
    const poll = async () => {
      if (!active || attempts >= 24) return;
      attempts += 1;
      await useStore.getState().loadBrowserStatus();
      if (!active) return;
      const latest = useStore.getState().ui.browserStatus;
      const stillPending = Boolean(
        latest
        && !latest.lazyDeferred
        && (!latest.available || latest.capable === false)
        && /正在|准备|连接中|切换/.test(latest.reason || '')
      );
      if (stillPending && active) {
        timer = setTimeout(() => void poll(), 700);
      }
    };
    timer = setTimeout(() => void poll(), 600);
    return () => {
      active = false;
      if (timer !== null) clearTimeout(timer);
    };
  }, [sessionId, runtimeTransitioning]);

  useEffect(() => {
    if (!editing) {
      setAddress(mirror.url && mirror.url !== 'about:blank' ? mirror.url : '');
    }
  }, [mirror.url, editing]);

  const prevMirrorModeRef = useRef(mirror.mode);
  useEffect(() => {
    const prevMode = prevMirrorModeRef.current;
    prevMirrorModeRef.current = mirror.mode;
    if (mirror.mode === 'closed') {
      clearLiveFrame();
      setTabs([]);
      setActiveTabId('');
      if (externalCdp && !settingsOpen) {
        setActionError('本机 Chrome (CDP) 连接已断开，请重新启动或在浏览器设置中切回内置浏览器。');
      }
      void useStore.getState().loadBrowserStatus();
      return;
    }
    if (prevMode === 'closed' && mirror.mode === 'live') {
      void useStore.getState().loadBrowserStatus();
    }
  }, [mirror.mode, externalCdp, settingsOpen, clearLiveFrame]);

  // 按需懒启动完成后若本地状态仍停留在旧的 capable=false / available=false，立刻刷新解锁实时画面流。
  useEffect(() => {
    if (!sessionId) return;
    const isStaleUnavailable = browserStatus?.capable === false || browserStatus?.available === false;
    if (isStaleUnavailable && (mirror.agentControlled || mirror.mode === 'live')) {
      void useStore.getState().loadBrowserStatus();
    }
  }, [sessionId, mirror.agentControlled, mirror.mode, browserStatus?.capable, browserStatus?.available]);

  // 侧车通过 SSE 主动推送标签变化时立即同步标签栏，避免轮询延迟。
  useEffect(() => {
    if (Array.isArray(mirror.tabs) && mirror.tabs.length > 0) {
      setTabs(mirror.tabs);
      if (mirror.activeTabId) {
        setActiveTabId(mirror.activeTabId);
      } else {
        const current = mirror.tabs.find((item) => item.active);
        if (current) setActiveTabId(current.id);
      }
    }
  }, [mirror.tabs, mirror.activeTabId]);

  const mirrorIncapable = browserStatus?.capable === false;

  useEffect(() => {
    if (!sessionId || viewMode !== 'stage' || browserStatus?.capable === false) {
      setStreamError(false);
      return undefined;
    }
    let source: EventSource | null = null;
    const onOpen = () => {
      if (streamErrorRef.current) {
        streamErrorRef.current = false;
        setStreamError(false);
      }
    };
    const onError = () => {
      if (!streamErrorRef.current) {
        streamErrorRef.current = true;
        setStreamError(true);
      }
    };
    const onFrame = (message: MessageEvent<string>) => {
      if (streamErrorRef.current) {
        streamErrorRef.current = false;
        setStreamError(false);
      }
      try {
        const data = JSON.parse(message.data) as {
          frame?: string;
          data?: string;
          width?: number;
          height?: number;
          w?: number;
          h?: number;
          pageOverlay?: boolean;
        };
        const raw = data.frame || data.data || '';
        if (raw) {
          const nextSrc = raw.startsWith('data:') ? raw : `data:image/jpeg;base64,${raw}`;
          const hadFrame = Boolean(latestFrameSrcRef.current);
          latestFrameSrcRef.current = nextSrc;
          // 高频帧直接写入 <img> DOM，避免每秒 30 次触发整个 1700 行面板的 React 重渲染。
          if (imgRef.current) {
            imgRef.current.src = nextSrc;
          }
          if (!hadFrame) {
            setHasFrame(true);
          }
        }
        if (typeof data.pageOverlay === 'boolean' && data.pageOverlay !== framePageOverlayRef.current) {
          framePageOverlayRef.current = data.pageOverlay;
          setFramePageOverlay(data.pageOverlay);
        }
        const width = Number(data.width ?? data.w);
        const height = Number(data.height ?? data.h);
        if (
          Number.isFinite(width) && Number.isFinite(height) && width > 0 && height > 0
          && (width !== frameSizeRef.current.width || height !== frameSizeRef.current.height)
        ) {
          frameSizeRef.current = { width, height };
          setFrameSize({ width, height });
        }
      } catch { /* 忽略格式异常帧 */ }
    };
    const stateKinds = ['nav', 'state', 'status', 'action', 'tabs', 'control-state', 'control-stopped', 'handoff', 'evidence', 'closed'] as const;
    const stateListeners: Array<[string, EventListener]> = stateKinds.map((kind) => [
      kind,
      ((message: MessageEvent<string>) => {
        if (streamErrorRef.current) {
          streamErrorRef.current = false;
          setStreamError(false);
        }
        useStore.getState().handleMirrorEvent?.(kind, message.data);
      }) as EventListener
    ]);
    const openStream = () => {
      if (source || document.hidden) return;
      setStreamError(false);
      // 全量 /browser/stream 已包含全部状态事件与实时画面帧，暂停冗余的 /browser/state-stream 释放 HTTP/1.1 连接。
      useStore.getState().setMirrorStreamActive?.(true);
      source = new EventSource(`/api/sessions/${encodeURIComponent(sessionId)}/browser/stream`);
      source.onopen = onOpen;
      source.onerror = onError;
      source.addEventListener('frame', onFrame as EventListener);
      for (const [kind, listener] of stateListeners) {
        source.addEventListener(kind, listener);
      }
    };
    const closeStream = () => {
      if (!source) {
        useStore.getState().setMirrorStreamActive?.(false);
        return;
      }
      source.onopen = null;
      source.onerror = null;
      source.removeEventListener('frame', onFrame as EventListener);
      for (const [kind, listener] of stateListeners) {
        source.removeEventListener(kind, listener);
      }
      source.close();
      source = null;
      useStore.getState().setMirrorStreamActive?.(false);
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
  }, [sessionId, viewMode, mirrorIncapable, streamNonce]);

  const reconnectStream = useCallback(() => {
    setStreamError(false);
    setStreamNonce((count) => count + 1);
    void useStore.getState().loadBrowserStatus();
  }, []);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && pickMode && !event.isComposing && event.keyCode !== 229) {
        event.preventDefault();
        event.stopPropagation();
        setPickMode(false);
        return;
      }
      if (isModalBlockingShortcuts() || !isShortcutModifier(event) || event.key.toLowerCase() !== 'l') return;
      event.preventDefault();
      if (viewMode !== 'stage') setViewMode('stage');
      addressRef.current?.focus();
      addressRef.current?.select();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [viewMode, pickMode]);

  const navigateTo = useCallback(async (rawUrl: string) => {
    const page = userPageUrl(rawUrl);
    if (!page) {
      setActionError('请输入有效的 http(s) 地址，例如 localhost:5173');
      return;
    }
    let targetSessionId = sessionId;
    if (!targetSessionId) {
      try {
        targetSessionId = await useStore.getState().ensureSession();
      } catch (failure) {
        setActionError(humanizeError(failure, { fallback: '未能创建浏览器会话，请先选择工作区后重试' }).message);
        return;
      }
      if (!targetSessionId) {
        setActionError('未能创建浏览器会话，请先选择工作区后重试');
        return;
      }
    }
    const targetLane = targetSessionId === sessionId ? activeLane : targetSessionId;
    navAbortRef.current?.abort();
    const navController = new AbortController();
    navAbortRef.current = navController;
    setActionError('');
    setAddress(page);
    setEditing(false);
    setNavPending(true);
    try {
      const res = await api.browserNavigate(targetSessionId, page, targetLane, navController.signal);
      if (navController.signal.aborted || !mountedRef.current) return;
      if (!res?.ok) {
        setActionError(res?.error || '导航失败');
      } else {
        const navRes = res as { consoleErrors?: number; failedRequests?: number };
        if (typeof navRes.consoleErrors === 'number' || typeof navRes.failedRequests === 'number') {
          setDiagCounts((prev) => ({
            consoleErrors: typeof navRes.consoleErrors === 'number' ? navRes.consoleErrors : prev.consoleErrors,
            failedRequests: typeof navRes.failedRequests === 'number' ? navRes.failedRequests : prev.failedRequests
          }));
        }
        const tabRes = await api.browserTabs(targetSessionId, targetLane || undefined).catch(() => null);
        if (mountedRef.current && tabRes?.ok && Array.isArray(tabRes.tabs)) {
          setTabs(tabRes.tabs);
          setActiveTabId(tabRes.activeTabId || tabRes.tabs.find((item) => item.active)?.id || '');
        }
      }
    } catch (failure) {
      if (navController.signal.aborted || !mountedRef.current) return;
      setActionError(humanizeError(failure, { fallback: '导航失败，请重试' }).message);
    } finally {
      if (navAbortRef.current === navController) {
        navAbortRef.current = null;
        if (mountedRef.current) setNavPending(false);
      }
    }
  }, [sessionId, activeLane]);

  async function runNavAction(
    action: () => Promise<{ ok?: boolean; error?: string } | null>,
    fallback: string
  ) {
    setActionError('');
    try {
      const res = await action();
      if (res && res.ok === false) setActionError(res.error || fallback);
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback }).message);
    }
  }

  async function submitAddress(event: React.FormEvent) {
    event.preventDefault();
    const trimmed = address.trim();
    if (!trimmed) {
      addressRef.current?.focus();
      return;
    }
    await navigateTo(trimmed);
  }

  const focusMirrorInput = useCallback(() => {
    if (!pickMode && !mirror.agentControlled && imeRef.current) {
      imeRef.current.focus({ preventScroll: true });
      return;
    }
    stageRef.current?.focus({ preventScroll: true });
  }, [pickMode, mirror.agentControlled]);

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

  function releaseDragCapture(event: React.PointerEvent<HTMLImageElement>) {
    try {
      if (event.currentTarget.hasPointerCapture?.(event.pointerId)) {
        event.currentTarget.releasePointerCapture?.(event.pointerId);
      }
    } catch {
      // 指针捕获已失效或节点已卸载
    }
  }

  const pulseTakeoverNudge = useCallback(() => {
    setTakeoverNudge(true);
    if (nudgeTimerRef.current !== null) window.clearTimeout(nudgeTimerRef.current);
    nudgeTimerRef.current = window.setTimeout(() => {
      nudgeTimerRef.current = null;
      if (mountedRef.current) setTakeoverNudge(false);
    }, 680);
  }, []);

  function handleStagePointerDown(event: React.PointerEvent<HTMLImageElement>) {
    if (event.button !== 0 || !sessionId || !hasFrame || mirror.agentControlled || pickMode) {
      dragStartRef.current = null;
      return;
    }
    const coords = pointerCoords(event.clientX, event.clientY);
    dragStartRef.current = coords;
    if (coords) {
      try {
        event.currentTarget.setPointerCapture?.(event.pointerId);
      } catch {
        // 模拟鼠标事件或非活动指针不支持捕获
      }
    }
  }

  function handleStagePointerCancel(event: React.PointerEvent<HTMLImageElement>) {
    dragStartRef.current = null;
    releaseDragCapture(event);
  }

  async function handleStagePointerUp(event: React.PointerEvent<HTMLImageElement>) {
    const start = dragStartRef.current;
    dragStartRef.current = null;
    releaseDragCapture(event);
    if (!start || event.button !== 0 || !sessionId || !hasFrame || mirror.agentControlled || pickMode) return;
    const end = pointerCoords(event.clientX, event.clientY);
    if (!end) return;
    const dist = Math.hypot(end.x - start.x, end.y - start.y);
    if (dist < 8) return;
    suppressClickRef.current = true;
    window.setTimeout(() => { suppressClickRef.current = false; }, 120);
    focusMirrorInput();
    setActionError('');
    try {
      const res = await api.browserPointer(sessionId, {
        action: 'drag',
        x: start.x,
        y: start.y,
        targetX: end.x,
        targetY: end.y,
        browserSessionId: activeLane
      });
      if (!res?.ok) setActionError(res?.error || '拖拽未生效');
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback: '拖拽操作失败，请重试' }).message);
    }
  }

  async function handleStageClick(event: React.MouseEvent<HTMLImageElement>) {
    focusMirrorInput();
    if (suppressClickRef.current) {
      suppressClickRef.current = false;
      return;
    }
    if (!sessionId) return;
    if (mirror.agentControlled) {
      pulseTakeoverNudge();
      return;
    }
    const coords = pointerCoords(event.clientX, event.clientY);
    if (!coords) return;
    setActionError('');
    if (pickMode) {
      setPickMode(false);
      try {
        const res = await api.browserPick(sessionId, { ...coords, browserSessionId: activeLane });
        if (res?.ok && res.text) {
          insertBrowserElementQuote(res.text, '已将元素引用插入输入框');
        } else {
          setActionError(res?.error || '未能拾取到元素');
        }
      } catch (failure) {
        setActionError(humanizeError(failure, { fallback: '拾取页面元素失败，请重试' }).message);
      }
      return;
    }
    try {
      const res = await api.browserPointer(sessionId, { action: 'click', ...coords, browserSessionId: activeLane });
      if (!res?.ok) setActionError(res?.error || '点击未生效');
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback: '点击操作失败，请重试' }).message);
    }
  }

  async function handleStageDoubleClick(event: React.MouseEvent<HTMLImageElement>) {
    if (!sessionId || !hasFrame || mirror.agentControlled || pickMode) return;
    focusMirrorInput();
    const coords = pointerCoords(event.clientX, event.clientY);
    if (!coords) return;
    setActionError('');
    try {
      const res = await api.browserPointer(sessionId, { action: 'dblclick', ...coords, browserSessionId: activeLane });
      if (!res?.ok) setActionError(res?.error || '双击未生效');
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback: '双击操作失败，请重试' }).message);
    }
  }

  async function handleStageContextMenu(event: React.MouseEvent<HTMLImageElement>) {
    if (!sessionId || !hasFrame || mirror.agentControlled || pickMode) return;
    const coords = pointerCoords(event.clientX, event.clientY);
    if (!coords) return;
    event.preventDefault();
    focusMirrorInput();
    setActionError('');
    try {
      const res = await api.browserPointer(sessionId, {
        action: 'contextmenu',
        ...coords,
        browserSessionId: activeLane
      });
      if (!res?.ok) setActionError(res?.error || '右键操作未生效');
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback: '右键操作失败，请重试' }).message);
    }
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
    }).then((res) => {
      if (mountedRef.current && res && res.ok === false) {
        setActionError(res.error || '滚动未生效');
      }
    }).catch((failure) => {
      if (mountedRef.current) {
        setActionError(humanizeError(failure, { fallback: '滚动操作失败，请重试' }).message);
      }
    });
  }

  function handleWheel(event: React.WheelEvent<HTMLDivElement>) {
    if (!sessionId || !hasFrame || mirror.agentControlled) return;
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

  const sendMirrorKeyCommand = useCallback(async (cmd: { key?: string; text?: string }) => {
    if (!sessionId || !hasFrame || mirror.agentControlled) return;
    try {
      const res = await api.browserKeys(sessionId, { ...cmd, browserSessionId: activeLane });
      if (mountedRef.current && res && res.ok === false) setActionError(res.error || '按键未生效');
    } catch (failure) {
      if (mountedRef.current) {
        setActionError(humanizeError(failure, { fallback: '发送按键失败，请重试' }).message);
      }
    }
  }, [sessionId, hasFrame, mirror.agentControlled, activeLane]);

  function handleImeCompositionStart() {
    imeComposingRef.current = true;
  }

  function handleImeCompositionEnd(event: React.CompositionEvent<HTMLTextAreaElement>) {
    imeComposingRef.current = false;
    const el = event.currentTarget;
    const committed = event.data || el.value;
    el.value = '';
    if (!committed) return;
    lastCompositionRef.current = { text: committed, at: Date.now() };
    void sendMirrorKeyCommand({ text: committed });
  }

  function handleImeInput(event: React.FormEvent<HTMLTextAreaElement>) {
    if (imeComposingRef.current || (event.nativeEvent as InputEvent)?.isComposing) return;
    const el = event.currentTarget;
    const text = el.value;
    el.value = '';
    if (!text) return;
    const recent = lastCompositionRef.current;
    if (recent && recent.text === text && Date.now() - recent.at < 80) {
      lastCompositionRef.current = null;
      return;
    }
    void sendMirrorKeyCommand({ text });
  }

  function handleImePaste(event: React.ClipboardEvent<HTMLTextAreaElement>) {
    event.preventDefault();
    event.currentTarget.value = '';
    const pasted = event.clipboardData?.getData('text/plain') || '';
    if (pasted) {
      void sendMirrorKeyCommand({ text: pasted });
      return;
    }
    void sendMirrorKeyCommand({ key: 'ControlOrMeta+v' });
  }

  async function handleKeyDown(event: React.KeyboardEvent<HTMLDivElement>) {
    if (imeComposingRef.current || event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (event.key === 'Escape' && pickMode) {
      event.preventDefault();
      event.stopPropagation();
      setPickMode(false);
      return;
    }
    if (!sessionId || !hasFrame || mirror.agentControlled) return;
    const active = document.activeElement;
    const stageFocused = active === stageRef.current || active === imeRef.current;
    if (!stageFocused || isModalBlockingShortcuts()) return;
    if (isShortcutModifier(event) && event.key.toLowerCase() === 'l') return;

    const fromImeProxy = event.target === imeRef.current;
    // 在 IME 代理输入域上放行系统粘贴快捷键，让原生 paste 事件把本机剪贴板文本写入远端页面。
    if (fromImeProxy && (event.metaKey || event.ctrlKey) && !event.altKey && event.key.toLowerCase() === 'v') {
      return;
    }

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
    // 普通可打印字符交给 IME 代理的 onInput / onCompositionEnd 统一处理，支持中文输入法、死键与 AltGr 且避免双发。
    if (fromImeProxy && 'text' in cmd) return;
    event.preventDefault();
    event.stopPropagation();
    await sendMirrorKeyCommand(cmd);
  }

  const syncTabs = useCallback(async (opts?: { silent?: boolean }) => {
    if (!sessionId) return;
    const seq = ++tabsSeqRef.current;
    setTabsLoading(true);
    try {
      const res = await api.browserTabs(sessionId, activeLane || undefined);
      if (!mountedRef.current || seq !== tabsSeqRef.current) return;
      if (res?.ok && Array.isArray(res.tabs)) {
        setTabs(res.tabs);
        setActiveTabId(res.activeTabId || res.tabs.find((item) => item.active)?.id || '');
      } else if (!opts?.silent && res?.error) {
        setActionError(res.error);
      }
    } catch (failure) {
      if (!opts?.silent && mountedRef.current && seq === tabsSeqRef.current) {
        setActionError(humanizeError(failure, { fallback: '同步标签列表失败' }).message);
      }
    } finally {
      if (mountedRef.current && seq === tabsSeqRef.current) setTabsLoading(false);
    }
  }, [sessionId, activeLane]);

  useEffect(() => {
    if (!sessionId || viewMode !== 'stage' || mirrorIncapable || isLoading || (!hasActivePage && !externalCdp)) return undefined;
    const timer = setTimeout(() => {
      void syncTabs({ silent: true });
    }, 220);
    return () => {
      clearTimeout(timer);
      tabsSeqRef.current += 1;
    };
  }, [sessionId, viewMode, mirrorIncapable, isLoading, hasActivePage, externalCdp, mirror.url, mirror.title, syncTabs]);

  const applyTabResponse = useCallback((res: {
    ok?: boolean;
    activeTabId?: string;
    tabs?: BrowserTabItem[];
    url?: string;
    consoleErrors?: number;
    failedRequests?: number;
    error?: string;
  } | null, fallback: string) => {
    if (res && res.ok === false) {
      setActionError(res.error || fallback);
      return;
    }
    if (res && Array.isArray(res.tabs)) {
      setTabs(res.tabs);
      setActiveTabId(res.activeTabId || res.tabs.find((item) => item.active)?.id || '');
      if (res.tabs.length === 0) {
        clearLiveFrame();
        setDiagCounts({ consoleErrors: 0, failedRequests: 0 });
        if (!editing) setAddress('');
      }
    } else {
      void syncTabs({ silent: true });
    }
    if (typeof res?.consoleErrors === 'number' || typeof res?.failedRequests === 'number') {
      setDiagCounts((prev) => ({
        consoleErrors: typeof res?.consoleErrors === 'number' ? res.consoleErrors : prev.consoleErrors,
        failedRequests: typeof res?.failedRequests === 'number' ? res.failedRequests : prev.failedRequests
      }));
    } else if (res?.url === 'about:blank') {
      setDiagCounts({ consoleErrors: 0, failedRequests: 0 });
    }
    if (typeof res?.url === 'string' && !editing) {
      setAddress(res.url && res.url !== 'about:blank' ? res.url : '');
    }
  }, [editing, syncTabs]);

  const handleSelectTab = useCallback(async (tabId: string) => {
    if (!sessionId || mirror.agentControlled || tabsBusy) return;
    setTabsBusy(true);
    setActionError('');
    try {
      const res = await api.browserSwitchTab(sessionId, { tabId, browserSessionId: activeLane || undefined });
      if (mountedRef.current) applyTabResponse(res, '切换标签失败');
    } catch (failure) {
      if (mountedRef.current) setActionError(humanizeError(failure, { fallback: '切换标签失败，请重试' }).message);
    } finally {
      if (mountedRef.current) setTabsBusy(false);
    }
  }, [sessionId, mirror.agentControlled, tabsBusy, activeLane, applyTabResponse]);

  const handleNewTab = useCallback(async () => {
    if (mirror.agentControlled || tabsBusy) return;
    let targetSessionId = sessionId;
    if (!targetSessionId) {
      try {
        targetSessionId = await useStore.getState().ensureSession();
      } catch (failure) {
        if (mountedRef.current) {
          setActionError(humanizeError(failure, { fallback: '未能创建浏览器会话，请先选择工作区后重试' }).message);
        }
        return;
      }
      if (!targetSessionId) return;
    }
    const targetLane = targetSessionId === sessionId ? (activeLane || undefined) : targetSessionId;
    setTabsBusy(true);
    setActionError('');
    try {
      const res = await api.browserNewTab(targetSessionId, { browserSessionId: targetLane });
      if (mountedRef.current) {
        applyTabResponse(res, '新建标签失败');
        if (res?.ok && (!res.url || res.url === 'about:blank')) {
          setAddress('');
          addressRef.current?.focus();
        }
      }
    } catch (failure) {
      if (mountedRef.current) setActionError(humanizeError(failure, { fallback: '新建标签失败，请重试' }).message);
    } finally {
      if (mountedRef.current) setTabsBusy(false);
    }
  }, [sessionId, mirror.agentControlled, tabsBusy, activeLane, applyTabResponse]);

  const handleCloseTab = useCallback(async (tabId: string) => {
    if (!sessionId || mirror.agentControlled || tabsBusy) return;
    setTabsBusy(true);
    setActionError('');
    try {
      const res = await api.browserCloseTab(sessionId, { tabId, browserSessionId: activeLane || undefined });
      if (mountedRef.current) applyTabResponse(res, '关闭标签失败');
    } catch (failure) {
      if (mountedRef.current) setActionError(humanizeError(failure, { fallback: '关闭标签失败，请重试' }).message);
    } finally {
      if (mountedRef.current) setTabsBusy(false);
    }
  }, [sessionId, mirror.agentControlled, tabsBusy, activeLane, applyTabResponse]);

  const fetchLogs = useCallback(async (opts: {
    network: boolean;
    errorsOnly?: boolean;
    onlyFailed?: boolean;
    withBody?: boolean;
    clear?: boolean;
    silent?: boolean;
  }) => {
    if (!sessionId) return;
    const seq = ++logsSeqRef.current;
    if (!opts.silent) {
      setLogsLoading(true);
      setLogsError(false);
      setActionError('');
    }
    try {
      const body: Parameters<typeof api.browserLogs>[1] = {
        network: opts.network,
        browserSessionId: activeLane || undefined
      };
      if (!opts.network && opts.errorsOnly) body.level = 'error';
      if (opts.network && opts.onlyFailed) body.failedOnly = true;
      if (opts.network && opts.withBody) body.includeBody = true;
      if (opts.clear) body.clear = true;
      const res = await api.browserLogs(sessionId, body);
      if (!mountedRef.current || seq !== logsSeqRef.current) return;
      if (res && res.ok === false) {
        if (!opts.silent) {
          const msg = res.error || (opts.network ? '读取网络记录失败' : '读取控制台日志失败');
          setActionError(msg);
          setConsoleText(msg);
          setLogsError(true);
        }
        return;
      }
      const nextText = res?.text || (opts.network ? '没有网络记录' : '没有控制台记录');
      setDiagCounts((prev) => ({
        consoleErrors: typeof res?.consoleErrors === 'number'
          ? res.consoleErrors
          : (opts.clear && !opts.network
            ? 0
            : (!opts.network ? countDiagnosticIssuesFromText(nextText, false) : prev.consoleErrors)),
        failedRequests: typeof res?.failedRequests === 'number'
          ? res.failedRequests
          : (opts.clear && opts.network
            ? 0
            : (opts.network ? countDiagnosticIssuesFromText(nextText, true) : prev.failedRequests))
      }));
      if (!opts.silent) {
        setConsoleText(nextText);
        setLogsError(false);
      }
    } catch (failure) {
      if (!opts.silent && mountedRef.current && seq === logsSeqRef.current) {
        const msg = humanizeError(failure, {
          fallback: opts.network ? '读取网络记录失败' : '读取控制台日志失败'
        }).message;
        setActionError(msg);
        setConsoleText(msg);
        setLogsError(true);
      }
    } finally {
      if (!opts.silent && mountedRef.current && seq === logsSeqRef.current) {
        setLogsLoading(false);
      }
    }
  }, [sessionId, activeLane]);

  // 页面导航、标签切换或新证据产生后静默探测一次诊断计数，及时更新工具栏报错徽标（加载中不抢占 HTTP/1.1 连接）。
  useEffect(() => {
    if (!sessionId || viewMode !== 'stage' || mirrorIncapable || isLoading || !hasActivePage || consoleOpen) return undefined;
    const timer = setTimeout(() => {
      void fetchLogs({ network: false, errorsOnly: true, silent: true });
    }, 350);
    return () => clearTimeout(timer);
  }, [sessionId, viewMode, mirrorIncapable, isLoading, hasActivePage, consoleOpen, activeTabId, mirror.url, mirror.evidenceVersion, fetchLogs]);

  const openLogsMode = useCallback(async (network: boolean) => {
    if (!sessionId) return;
    setNetworkLog(network);
    setConsoleOpen(true);
    await fetchLogs({
      network,
      errorsOnly: consoleErrorsOnly,
      onlyFailed: failedOnly,
      withBody: includeBody
    });
  }, [sessionId, consoleErrorsOnly, failedOnly, includeBody, fetchLogs]);

  const toggleLogs = useCallback(async (network: boolean) => {
    if (!sessionId) return;
    if (consoleOpen && networkLog === network) {
      setConsoleOpen(false);
      return;
    }
    await openLogsMode(network);
  }, [sessionId, consoleOpen, networkLog, openLogsMode]);

  const toggleDiagnosticsDrawer = useCallback(async () => {
    if (!sessionId) return;
    if (consoleOpen) {
      setConsoleOpen(false);
      return;
    }
    const targetNetwork = diagCounts.consoleErrors === 0 && diagCounts.failedRequests > 0;
    await openLogsMode(targetNetwork);
  }, [sessionId, consoleOpen, diagCounts.consoleErrors, diagCounts.failedRequests, openLogsMode]);

  const handleConsoleErrorsOnlyChange = useCallback((next: boolean) => {
    setConsoleErrorsOnly(next);
    void fetchLogs({ network: false, errorsOnly: next });
  }, [fetchLogs]);

  const handleFailedOnlyChange = useCallback((next: boolean) => {
    setFailedOnly(next);
    void fetchLogs({ network: true, onlyFailed: next, withBody: includeBody });
  }, [includeBody, fetchLogs]);

  const handleIncludeBodyChange = useCallback((next: boolean) => {
    setIncludeBody(next);
    void fetchLogs({ network: true, onlyFailed: failedOnly, withBody: next });
  }, [failedOnly, fetchLogs]);

  const handleClearLogs = useCallback(async () => {
    await fetchLogs({
      network: networkLog,
      errorsOnly: consoleErrorsOnly,
      onlyFailed: failedOnly,
      withBody: includeBody,
      clear: true
    });
    useStore.getState().showNotice(networkLog ? '已清空网络请求记录' : '已清空控制台记录');
  }, [networkLog, consoleErrorsOnly, failedOnly, includeBody, fetchLogs]);

  const handleSendDiagnosticsToPilot = useCallback(() => {
    insertBrowserDiagnosticsQuote({
      networkLog,
      text: consoleText,
      pageUrl: hasValidUrl ? mirror.url : '',
      consoleErrorsOnly,
      failedOnly
    });
  }, [networkLog, consoleText, hasValidUrl, mirror.url, consoleErrorsOnly, failedOnly]);

  const applyEmulation = useCallback(async (
    patch: { colorScheme?: 'dark' | 'light' | 'no-preference'; offline?: boolean },
    notice: string,
    onApplied: () => void
  ) => {
    if (!sessionId || mirror.agentControlled) return;
    setActionError('');
    try {
      const res = await api.browserEmulate(sessionId, {
        ...patch,
        browserSessionId: activeLane || undefined
      });
      if (res && res.ok === false) {
        setActionError(res.error || '页面环境模拟失败');
        return;
      }
      onApplied();
      useStore.getState().showNotice(notice);
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback: '页面环境模拟失败，请重试' }).message);
    }
  }, [sessionId, activeLane, mirror.agentControlled]);

  const openDesktopWindow = useCallback(async () => {
    setLaunching(true);
    setLaunchNote('');
    try {
      const data = await api.openBrowserWindow();
      const message = cleanLaunchNote(data?.message);
      setLaunchNote(data?.ok === false ? (message || '未能打开内置窗口') : (message || '窗口已打开'));
    } catch (failure) {
      setLaunchNote(humanizeError(failure, { fallback: '未能打开内置窗口，可继续使用实时画面或系统浏览器' }).message);
    } finally {
      setLaunching(false);
    }
  }, []);

  const [preparingBuiltin, setPreparingBuiltin] = useState(false);
  const triggerBuiltinPrepare = useCallback(async () => {
    if (preparingBuiltin) return;
    setPreparingBuiltin(true);
    setActionError('');
    try {
      await api.prepareBrowserRuntime();
      if (useStore.getState().sessionId) {
        await useStore.getState().loadBrowserStatus();
      }
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback: '触发内置浏览器准备失败，请重试' }).message);
    } finally {
      setPreparingBuiltin(false);
    }
  }, [preparingBuiltin]);

  const externalUrl = /^https?:\/\//i.test(mirror.url || '') ? mirror.url : null;
  const unavailable = browserStatus && !browserStatus.available;
  let unavailableTitle = '内置浏览器当前不可用：';
  if (lazyDeferred) unavailableTitle = '内置浏览器按需待命：';
  else if (runtimeTransitioning) unavailableTitle = '浏览器运行时准备中：';
  else if (externalCdp) unavailableTitle = '本机 Chrome (CDP) 当前不可用：';
  const vpW = mirror.lastAction?.viewportWidth || frameSize.width || stageImgWidth || 1280;
  const vpH = mirror.lastAction?.viewportHeight || frameSize.height || stageImgHeight || 800;
  const actionBox = mirror.lastAction?.box;
  const cursorX = mirror.lastAction?.x;
  const cursorY = mirror.lastAction?.y;

  const rawTitle = (mirror.title ?? statusMeta?.title ?? '').trim();
  const liveTitle = isProvisionalTitle(rawTitle) ? '' : rawTitle;
  const pageTitle = liveTitle
    || (hasValidUrl ? recentHost(mirror.url) : '')
    || (externalCdp ? '浏览器' : '内置浏览器');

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

  const resizeViewport = useCallback(async (width: number, height: number, preset: 'desktop' | 'tablet' | 'mobile' | 'fit') => {
    if (!sessionId || mirror.agentControlled) return;
    setActionError('');
    try {
      const res = await api.browserResize(sessionId, { width, height, browserSessionId: activeLane });
      if (!res?.ok) setActionError(res?.error || '视口切换失败');
      else setViewportPreset(preset);
    } catch (failure) {
      setActionError(humanizeError(failure, { fallback: '视口切换失败，请重试' }).message);
    }
  }, [sessionId, activeLane, mirror.agentControlled]);

  const fitViewportToStage = useCallback(() => {
    const rect = stageRef.current?.getBoundingClientRect();
    if (!rect || rect.width < 120 || rect.height < 120) {
      void resizeViewport(1280, 800, 'fit');
      return;
    }
    const aspect = rect.width / rect.height;
    const width = Math.max(960, Math.min(1440, Math.round(Math.max(rect.width, 1080))));
    const height = Math.max(560, Math.min(1120, Math.round(width / aspect)));
    void resizeViewport(width, height, 'fit');
  }, [resizeViewport]);

  const overflowItems: DropdownMenuItemData[] = useMemo(() => {
    const items: DropdownMenuItemData[] = [
      {
        id: 'viewport-fit',
        label: viewportPreset === 'fit' ? '✓ 适配面板画布' : '适配面板画布',
        icon: <Icon name="browser" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => { fitViewportToStage(); }
      },
      {
        id: 'viewport-desktop',
        label: viewportPreset === 'desktop' ? '✓ 桌面视口 (1280×800)' : '桌面视口 (1280×800)',
        icon: <Icon name="browser" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => { void resizeViewport(1280, 800, 'desktop'); }
      },
      {
        id: 'viewport-tablet',
        label: viewportPreset === 'tablet' ? '✓ 平板视口 (768×840)' : '平板视口 (768×840)',
        icon: <Icon name="browser" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => { void resizeViewport(768, 840, 'tablet'); }
      },
      {
        id: 'viewport-mobile',
        label: viewportPreset === 'mobile' ? '✓ 手机视口 (390×840)' : '手机视口 (390×840)',
        icon: <Icon name="browser" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => { void resizeViewport(390, 840, 'mobile'); }
      },
      {
        id: 'emulate-dark',
        label: emulatedScheme === 'dark' ? '✓ 模拟暗色模式 (Dark)' : '模拟暗色模式 (Dark)',
        icon: <Icon name="moon" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => {
          void applyEmulation({ colorScheme: 'dark' }, '已切换为暗色模式模拟 (Dark)', () => setEmulatedScheme('dark'));
        }
      },
      {
        id: 'emulate-light',
        label: emulatedScheme === 'light' ? '✓ 模拟亮色模式 (Light)' : '模拟亮色模式 (Light)',
        icon: <Icon name="sun" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => {
          void applyEmulation({ colorScheme: 'light' }, '已切换为亮色模式模拟 (Light)', () => setEmulatedScheme('light'));
        }
      },
      {
        id: 'emulate-system',
        label: emulatedScheme === 'system' ? '✓ 恢复跟随系统' : '恢复跟随系统',
        icon: <Icon name="palette" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => {
          void applyEmulation({ colorScheme: 'no-preference' }, '已恢复跟随系统配色', () => setEmulatedScheme('system'));
        }
      },
      {
        id: 'emulate-offline',
        label: emulatedOffline ? '✓ 关闭离线模式' : '开启离线模式',
        icon: <Icon name="globe" />,
        isDisabled: !sessionId || !hasActivePage || mirror.agentControlled,
        onClick: () => {
          const next = !emulatedOffline;
          void applyEmulation(
            { offline: next },
            next ? '已开启页面离线模式模拟' : '已关闭离线模式，恢复网络连接',
            () => setEmulatedOffline(next)
          );
        }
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
        onClick: () => { handleOpenExternal(externalUrl); }
      });
    }
    items.push({
      id: 'browser-cdp-settings',
      label: '配置本机 Chrome (CDP)',
      icon: <Icon name="settings" />,
      onClick: openBrowserSettings
    });
    items.push({
      id: 'refresh-status',
      label: '刷新运行时状态',
      icon: <Icon name="refresh" />,
      isDisabled: !sessionId,
      onClick: () => { void useStore.getState().loadBrowserStatus(); }
    });
    return items;
  }, [sessionId, hasActivePage, mirror.agentControlled, viewportPreset, emulatedScheme, emulatedOffline, consoleOpen, networkLog, launching, externalUrl, fitViewportToStage, resizeViewport, applyEmulation, toggleLogs, openDesktopWindow, openBrowserSettings]);

  const diagIssueCount = diagCounts.consoleErrors + diagCounts.failedRequests;
  let emptyStageTitle = externalCdp ? '本机 Chrome 已就绪' : '内置浏览器就绪';
  let emptyStageDesc = '输入网址即可远程浏览与交互；也可点击常用本机端口快速打开。';
  if (streamError) {
    emptyStageTitle = '实时画面连接中断';
    emptyStageDesc = '实时画面流连接已断开，请点击重连或刷新页面。';
  } else if (egoEngineActive) {
    emptyStageTitle = 'Ego Lite 桥接引擎已就绪';
    emptyStageDesc = '浏览器任务由本机 Ego Lite 独立窗口执行，可直接在 Ego 窗口查看或接管，点击顶部「Ego Lite」标签可随时切回内置引擎。';
  } else if (hasValidUrl) {
    emptyStageTitle = '正在等待实时画面';
    emptyStageDesc = `当前地址：${mirror.url}`;
  } else if (mirror.url === 'about:blank') {
    emptyStageTitle = '新标签页';
  }
  const hasLiveCanvas = Boolean(hasFrame && mirror.url !== 'about:blank');
  const hasPageOverlay = Boolean(mirror.pageOverlay ?? framePageOverlay);
  const targetNearBottom = Boolean(
    mirror.agentControlled
    && ((actionBox && vpH > 0 && (actionBox.y + actionBox.height) / vpH > 0.76)
      || (typeof cursorY === 'number' && vpH > 0 && cursorY / vpH > 0.76))
  );
  const showTabStrip = Boolean(sessionId && (hasActivePage || tabs.length > 0 || externalCdp));
  // 标签列表同步有延迟：当前标签的标题与地址以实时导航事件为准，避免页面已加载完标签仍停在临时标题。
  const stripTabs = useMemo(() => tabs.map((tab) => (tab.id === activeTabId && liveTitle && hasValidUrl
    ? { ...tab, title: liveTitle, url: mirror.url }
    : tab)), [tabs, activeTabId, liveTitle, mirror.url, hasValidUrl]);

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
          {cdpBadge && (
            <ActionButton
              id="browser-cdp-badge"
              variant="ghost"
              size="xs"
              className="browser-cdp-badge"
              label={cdpBadge.label}
              title={cdpBadge.title}
              onClick={openBrowserSettings}
            >
              <span className="browser-cdp-badge-dot" aria-hidden="true" />
              <span>{cdpBadge.label}</span>
            </ActionButton>
          )}
          {emulatedOffline && (
            <StatusPill tone="warn" size="sm" className="browser-pick-pill">
              离线模拟
            </StatusPill>
          )}
          {pickMode && (
            <StatusPill tone="info" size="sm" className="browser-pick-pill">
              点击页面拾取元素
            </StatusPill>
          )}
        </div>
        <div className="browser-topbar-right">
          {desktopSwitch && (
            <ActionButton
              variant="ghost"
              size="xs"
              className="browser-desktop-mode-btn"
              label="切回桌面标签"
              title="切换回桌面端原生浏览器标签页"
              onClick={desktopSwitch.onSwitchToDesktop}
            >
              <span>桌面标签</span>
            </ActionButton>
          )}
          <BrowserViewSwitch viewMode={viewMode} evidenceCount={mirror.evidenceCount} onChange={setViewMode} />
        </div>
      </div>

      {viewMode === 'stage' && (
        <div className="browser-chrome">
          {showTabStrip && (
            <BrowserTabStrip
              sessionId={sessionId}
              tabs={stripTabs}
              activeTabId={activeTabId}
              onSelectTab={(tabId) => { void handleSelectTab(tabId); }}
              onStopTab={() => { void syncTabs(); }}
              onCloseTab={(tabId) => { void handleCloseTab(tabId); }}
              onNewTab={() => { void handleNewTab(); }}
            />
          )}
          <div className="browser-bar">
            <BrowserNavBar
              canGoBack={canGoBack}
              canGoForward={canGoForward}
              canReload={canReload}
              loading={isLoading}
              backTitle={canGoBack ? '后退' : '没有可后退的页面'}
              forwardTitle={canGoForward ? '前进' : '没有可前进的页面'}
              reloadTitle={isLoading ? '停止加载' : canReload ? '刷新页面' : '打开页面后可刷新'}
              onBack={() => {
                if (sessionId) void runNavAction(() => api.browserBack(sessionId, activeLane), '页面后退失败');
              }}
              onForward={() => {
                if (sessionId) void runNavAction(() => api.browserForward(sessionId, activeLane), '页面前进失败');
              }}
              onReload={() => {
                if (sessionId) void runNavAction(() => api.browserReload(sessionId, activeLane), '刷新页面失败');
              }}
              onStop={() => {
                if (!sessionId) return;
                navAbortRef.current?.abort();
                navAbortRef.current = null;
                setNavPending(false);
                void runNavAction(() => api.browserStop(sessionId, activeLane), '停止加载失败');
              }}
            />
            <BrowserAddressForm
              inputRef={addressRef}
              value={address}
              placeholder="输入 http(s):// 或 localhost:端口"
              loading={isLoading}
              badge={hasValidUrl && !editing
                ? (/^https?:\/\/(?:localhost|127\.0\.0\.1|\[::1\])(?::|\/|$)/i.test(mirror.url || '')
                  ? <span className="browser-address-lock">本机</span>
                  : /^https:\/\//i.test(mirror.url || '')
                    ? <span className="browser-address-lock is-https">HTTPS</span>
                    : null)
                : null}
              shortcutHint={omniboxShortcut}
              onChange={setAddress}
              onEditingChange={setEditing}
              onCancel={() => {
                setAddress(mirror.url && mirror.url !== 'about:blank' ? mirror.url : '');
                setEditing(false);
                setActionError('');
              }}
              onSubmit={submitAddress}
            />
            <IconActionButton
              size="sm"
              variant={pickMode ? 'primary' : 'ghost'}
              active={pickMode}
              className="browser-pick-icon-btn"
              label={pickMode ? '取消选元素' : '选元素'}
              title={pickMode ? '取消选元素 (Esc)' : '选择页面元素引用到对话'}
              disabled={!sessionId || !hasFrame || mirror.agentControlled}
              onClick={() => setPickMode((v) => !v)}
              icon={(
                <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true">
                  <path d="M3 3h3.2M3 3v3.2M13 3h-3.2M13 3v3.2M3 13h3.2M3 13v-3.2M9.2 9.2 13 13M8 6.2a1.8 1.8 0 1 0 0 3.6 1.8 1.8 0 0 0 0-3.6Z" stroke="currentColor" strokeWidth="1.35" fill="none" strokeLinecap="round" strokeLinejoin="round" />
                </svg>
              )}
            />
            {diagIssueCount > 0
              ? (
                <ActionButton
                  id="browser-diag-btn"
                  size="xs"
                  variant="ghost"
                  active={consoleOpen}
                  className="browser-diag-btn has-issues"
                  label={`页面诊断（${diagIssueCount} 项异常）`}
                  title={`控制台错误 ${diagCounts.consoleErrors} · 失败请求 ${diagCounts.failedRequests}，点击查看诊断`}
                  disabled={!sessionId}
                  onClick={() => { void toggleDiagnosticsDrawer(); }}
                >
                  <Icon name="pulse" />
                  <span className="browser-diag-count tabular-nums">{diagIssueCount > 99 ? '99+' : diagIssueCount}</span>
                </ActionButton>
              )
              : (
                <IconActionButton
                  id="browser-diag-btn"
                  size="sm"
                  variant={consoleOpen ? 'primary' : 'ghost'}
                  active={consoleOpen}
                  className="browser-diag-btn"
                  label="页面诊断与日志"
                  title={consoleOpen ? '收起诊断抽屉' : '控制台与网络诊断'}
                  disabled={!sessionId}
                  onClick={() => { void toggleDiagnosticsDrawer(); }}
                  icon={<Icon name="pulse" />}
                />
              )}
            <ActionButton
              id="browser-perf-btn"
              size="xs"
              variant={perfOpen ? 'primary' : 'ghost'}
              active={perfOpen}
              label="性能审计与节流"
              title="Core Web Vitals、Lighthouse 审计、CPU/网络节流与录像导出"
              disabled={!sessionId}
              onClick={() => setPerfOpen((v) => !v)}
            >
              性能
            </ActionButton>
            <ActionButton
              id="browser-annotate-btn"
              size="xs"
              variant={pageQuoteOpen ? 'primary' : 'ghost'}
              active={pageQuoteOpen}
              label="网页正文批注"
              title="引用或批注当前网页正文，锚定 URL 发回对话"
              disabled={!sessionId || !mirror.url}
              onClick={() => setPageQuoteOpen((v) => !v)}
            >
              批注
            </ActionButton>
            <div className="browser-menu" data-workbench-menu-open={menuOpen || undefined}>
              <DropdownMenu
                placement="below"
                alignment="end"
                menuWidth={208}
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
          <BrowserHumanToolbar
            sessionId={sessionId}
            currentUrl={mirror.url || address}
            activeHandoff={mirror.handoffs?.[0] ? {
              id: mirror.handoffs[0].handoffId || mirror.handoffs[0].browserSessionId || '',
              reason: mirror.handoffs[0].reason,
              kind: mirror.handoffs[0].kind,
              url: mirror.handoffs[0].url
            } : null}
            onOpenExternal={handleOpenExternal}
            onOpenBackground={() => { void handleNewTab(); }}
            onHandoffResumed={() => { void useStore.getState().loadBrowserStatus(); }}
          />
          {perfOpen && <BrowserPerfDrawer sessionId={sessionId} latestRecordingId="latest" />}
          {pageQuoteOpen && (
            <form
              className="browser-evidence-modal-foot"
              onSubmit={(event) => {
                event.preventDefault();
                if (!pageQuoteText.trim()) return;
                sendUnifiedAnnotationToComposer([{
                  kind: 'webpage',
                  url: mirror.url || address,
                  title: mirror.title || '',
                  quote: pageQuoteText.trim(),
                  comment: pageQuoteComment.trim() || undefined,
                  mode: pageQuoteComment.trim() ? 'comment' : 'quote'
                }]);
                setPageQuoteText('');
                setPageQuoteComment('');
                setPageQuoteOpen(false);
              }}
            >
              <input
                type="text"
                aria-label="粘贴或输入网页正文摘录"
                placeholder="粘贴网页正文片段（锚定当前 URL）…"
                value={pageQuoteText}
                onChange={(e) => setPageQuoteText(e.target.value)}
              />
              <input
                type="text"
                aria-label="批注说明（可选）"
                placeholder="补充批注（留空则为引用）…"
                value={pageQuoteComment}
                onChange={(e) => setPageQuoteComment(e.target.value)}
              />
              <ActionButton type="submit" size="xs" variant="primary" disabled={!pageQuoteText.trim()}>发回对话</ActionButton>
            </form>
          )}
          {isLoading && <div className="browser-loading-bar" aria-hidden="true" />}
        </div>
      )}

      {!hasLiveCanvas && <AgentControlBar />}
      <HandoffBanner />

      {viewMode === 'evidence'
        ? <BrowserEvidenceView sessionId={sessionId} />
        : (
          <>
            {actionError && <p className="browser-reason is-error" role="alert">{actionError}</p>}
            {streamError && hasFrame && (
              <div className="browser-stream-banner" role="alert">
                <span>实时画面连接中断</span>
                <ActionButton
                  variant="secondary"
                  size="xs"
                  className="browser-ctrl-btn"
                  onClick={reconnectStream}
                >
                  重连
                </ActionButton>
              </div>
            )}
            {launchNote && <p className="browser-reason browser-web-note" role="status">{launchNote}</p>}
            {unavailable && (
              <div className="browser-unavailable" role="status">
                <p>
                  <strong>{unavailableTitle}</strong>
                  {browserStatus.reason || '运行时未就绪'}
                </p>
                <p>
                  {lazyDeferred
                    ? '为缩短启动时间，内置 Chromium 默认按需下载；点击下方按钮即可开始准备，也可直接接入本机 Chrome (CDP)。'
                    : '可刷新浏览器状态、配置本机 Chrome (CDP) 接入，或在系统浏览器中打开目标网址（兼容 Windows / macOS / Linux）。'}
                </p>
                <div className="browser-unavailable-actions">
                  {lazyDeferred && (
                    <ActionButton
                      variant="primary"
                      size="xs"
                      className="browser-ctrl-btn"
                      disabled={preparingBuiltin}
                      onClick={() => { void triggerBuiltinPrepare(); }}
                    >
                      {preparingBuiltin ? '正在准备…' : '立即启用内置浏览器'}
                    </ActionButton>
                  )}
                  <ActionButton
                    variant="secondary"
                    size="xs"
                    className="browser-ctrl-btn"
                    onClick={() => useStore.getState().loadBrowserStatus()}
                  >
                    重新检测运行时
                  </ActionButton>
                  <ActionButton
                    variant="secondary"
                    size="xs"
                    className="browser-ctrl-btn"
                    label="配置本机 Chrome (CDP)"
                    onClick={openBrowserSettings}
                  />
                  {externalUrl && (
                    <ActionButton className="browser-ctrl-btn" label="在系统浏览器打开" onClick={() => handleOpenExternal(externalUrl)} />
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
              <textarea
                ref={imeRef}
                className="mirror-ime-proxy"
                tabIndex={-1}
                aria-hidden="true"
                autoComplete="off"
                autoCorrect="off"
                autoCapitalize="off"
                spellCheck={false}
                onCompositionStart={handleImeCompositionStart}
                onCompositionEnd={handleImeCompositionEnd}
                onInput={handleImeInput}
                onPaste={handleImePaste}
              />
              {hasLiveCanvas
                ? (
                  <div ref={viewportRef} className="mirror-stage-viewport">
                    <div
                      className="mirror-stage-canvas"
                      style={fittedCanvasBox
                        ? { width: `${fittedCanvasBox.width}px`, height: `${fittedCanvasBox.height}px` }
                        : { aspectRatio: `${stageImgWidth} / ${stageImgHeight}`, width: '100%' }}
                    >
                      <img
                        ref={imgRef}
                        className="mirror-frame"
                        src={latestFrameSrcRef.current || undefined}
                        alt="浏览器实时画面"
                        onLoad={(event) => {
                          const { naturalWidth, naturalHeight } = event.currentTarget;
                          if (
                            naturalWidth > 0 && naturalHeight > 0
                            && (naturalWidth !== naturalSizeRef.current.width || naturalHeight !== naturalSizeRef.current.height)
                          ) {
                            naturalSizeRef.current = { width: naturalWidth, height: naturalHeight };
                            setNaturalSize({ width: naturalWidth, height: naturalHeight });
                          }
                        }}
                        onPointerDown={handleStagePointerDown}
                        onPointerUp={handleStagePointerUp}
                        onPointerCancel={handleStagePointerCancel}
                        onClick={handleStageClick}
                        onDoubleClick={handleStageDoubleClick}
                        onContextMenu={handleStageContextMenu}
                        draggable={false}
                      />
                      {mirror.agentControlled && !hasPageOverlay && (
                        <AgentTargetOverlay
                          box={actionBox}
                          x={cursorX}
                          y={cursorY}
                          stageWidth={vpW}
                          stageHeight={vpH}
                          actionKind={mirror.lastAction?.action || mirror.lastAction?.kind}
                          actionLabel={mirror.lastAction?.summary || mirror.lastAction?.status}
                          actionTs={mirror.lastAction?.ts}
                        />
                      )}
                    </div>
                    <AgentControlBar floating avoidBottom={targetNearBottom} nudged={takeoverNudge} />
                  </div>
                )
                : (
                  <div className="browser-web-empty">
                    <EmptyState
                      borderless
                      compact
                      icon={<Icon name="globe" />}
                      title={emptyStageTitle}
                      description={emptyStageDesc}
                      action={streamError
                        ? (
                          <ActionButton
                            variant="secondary"
                            size="xs"
                            className="browser-ctrl-btn"
                            onClick={reconnectStream}
                          >
                            重连
                          </ActionButton>
                        )
                        : undefined}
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
                    <div className="browser-cdp-entry">
                      <ActionButton
                        id="browser-cdp-empty-config"
                        variant="ghost"
                        size="xs"
                        className="browser-cdp-entry-btn"
                        icon={<Icon name="settings" />}
                        label="配置本机 Chrome (CDP)"
                        onClick={openBrowserSettings}
                      />
                    </div>
                  </div>
                )}
            </div>
            {consoleOpen && (
              <BrowserConsoleDrawer
                networkLog={networkLog}
                text={consoleText}
                pageUrl={hasValidUrl ? mirror.url : ''}
                loading={logsLoading}
                hasError={logsError}
                consoleErrorsOnly={consoleErrorsOnly}
                failedOnly={failedOnly}
                includeBody={includeBody}
                errorCount={diagCounts.consoleErrors}
                failedRequestCount={diagCounts.failedRequests}
                closeLabel="关闭日志"
                onModeChange={(network) => { void openLogsMode(network); }}
                onConsoleErrorsOnlyChange={handleConsoleErrorsOnlyChange}
                onFailedOnlyChange={handleFailedOnlyChange}
                onIncludeBodyChange={handleIncludeBodyChange}
                onRefresh={() => {
                  void fetchLogs({
                    network: networkLog,
                    errorsOnly: consoleErrorsOnly,
                    onlyFailed: failedOnly,
                    withBody: includeBody
                  });
                }}
                onClear={() => { void handleClearLogs(); }}
                onSendToPilot={handleSendDiagnosticsToPilot}
                onClose={() => setConsoleOpen(false)}
              />
            )}
          </>
        )}
    </div>
  );
}
