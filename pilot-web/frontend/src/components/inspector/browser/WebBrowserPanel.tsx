import React, { useEffect, useRef, useState } from 'react';
import { errorInfo } from '../../../lib/errors.js';
import { useStore } from '../../../store.js';
import { api } from '../../../api.js';
import { userPageUrl } from '../../../lib/browser-mirror.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { AgentControlBar, HandoffBanner } from './AgentControlBar.js';
import { BrowserEvidenceView } from './BrowserEvidenceView.js';
import {
  AgentTargetOverlay,
  BrowserAddressForm,
  BrowserConsoleDrawer,
  BrowserControlNotice,
  BrowserNavBar,
  cleanLaunchNote,
  insertBrowserElementQuote
} from './shared.js';

export function WebBrowserPanel() {
  const sessionId = useStore((state) => state.sessionId);
  const mirror = useStore((state) => state.ui.mirror);
  const browserStatus = useStore((state) => state.ui.browserStatus);
  const [viewMode, setViewMode] = useState<'stage' | 'evidence'>('stage');
  const [address, setAddress] = useState(mirror.url || '');
  const [editing, setEditing] = useState(false);
  const [frameSrc, setFrameSrc] = useState('');
  const [frameSize, setFrameSize] = useState({ width: 1280, height: 800 });
  const [pickMode, setPickMode] = useState(false);
  const [consoleOpen, setConsoleOpen] = useState(false);
  const [networkLog, setNetworkLog] = useState(false);
  const [consoleText, setConsoleText] = useState('');
  const [launching, setLaunching] = useState(false);
  const [launchNote, setLaunchNote] = useState('');
  const [actionError, setActionError] = useState('');
  const imgRef = useRef<HTMLImageElement>(null);

  const activeLane = mirror.activeLane || sessionId || '';

  useEffect(() => {
    if (sessionId) {
      useStore.getState().ensureMirror();
      void useStore.getState().loadBrowserStatus();
    }
  }, [sessionId]);

  useEffect(() => {
    if (!editing) {
      setAddress(mirror.url || '');
    }
  }, [mirror.url, editing]);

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
  }, [sessionId, viewMode, browserStatus?.capable]);

  async function submitAddress(event: React.FormEvent) {
    event.preventDefault();
    if (!sessionId) return;
    const page = userPageUrl(address);
    if (!page) {
      setActionError('请输入有效的 http(s) 地址，例如 localhost:5173');
      return;
    }
    setActionError('');
    setEditing(false);
    const res = await api.browserNavigate(sessionId, page, activeLane);
    if (!res?.ok) setActionError(res?.error || '导航失败');
  }

  function pointerCoords(event: React.MouseEvent<HTMLImageElement>) {
    const img = imgRef.current;
    if (!img) return null;
    const rect = img.getBoundingClientRect();
    if (!rect.width || !rect.height) return null;
    const x = Math.round(((event.clientX - rect.left) / rect.width) * frameSize.width);
    const y = Math.round(((event.clientY - rect.top) / rect.height) * frameSize.height);
    return { x, y };
  }

  async function handleStageClick(event: React.MouseEvent<HTMLImageElement>) {
    if (!sessionId || mirror.agentControlled) return;
    const coords = pointerCoords(event);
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

  async function handleWheel(event: React.WheelEvent<HTMLDivElement>) {
    if (!sessionId || !frameSrc || mirror.agentControlled) return;
    const img = imgRef.current;
    const rect = img?.getBoundingClientRect();
    const x = rect ? Math.round(((event.clientX - rect.left) / rect.width) * frameSize.width) : 0;
    const y = rect ? Math.round(((event.clientY - rect.top) / rect.height) * frameSize.height) : 0;
    await api.browserPointer(sessionId, {
      action: 'wheel',
      x: Math.max(0, x),
      y: Math.max(0, y),
      deltaX: Math.round(event.deltaX),
      deltaY: Math.round(event.deltaY),
      browserSessionId: activeLane
    });
  }

  async function handleKeyDown(event: React.KeyboardEvent<HTMLDivElement>) {
    if (!sessionId || !frameSrc || mirror.agentControlled || event.nativeEvent.isComposing || event.keyCode === 229) return;
    if (event.metaKey || event.ctrlKey || event.altKey) return;
    if (event.key.length === 1) {
      event.preventDefault();
      await api.browserKeys(sessionId, { text: event.key, browserSessionId: activeLane });
    } else if (['Enter', 'Backspace', 'Tab', 'Escape', 'ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight'].includes(event.key)) {
      event.preventDefault();
      await api.browserKeys(sessionId, { key: event.key, browserSessionId: activeLane });
    }
  }

  async function toggleLogs(network: boolean) {
    if (!sessionId) return;
    if (consoleOpen && networkLog === network) {
      setConsoleOpen(false);
      return;
    }
    setNetworkLog(network);
    setConsoleOpen(true);
    const res = await api.browserLogs(sessionId, { network, browserSessionId: activeLane });
    setConsoleText(res?.text || (network ? '没有网络记录' : '没有控制台记录'));
  }

  async function openDesktopWindow() {
    setLaunching(true);
    setLaunchNote('');
    try {
      const data = await api.openBrowserWindow();
      const message = cleanLaunchNote(data?.message);
      setLaunchNote(data?.ok === false ? (message || '未能打开内置窗口') : (message || '窗口已打开'));
    } catch (failure) {
      setLaunchNote(errorInfo(failure).message || '未能打开内置窗口，可继续使用下方网页实时控制面板');
    } finally {
      setLaunching(false);
    }
  }

  const externalUrl = /^https?:\/\//i.test(mirror.url || '') ? mirror.url : null;
  const unavailable = browserStatus && !browserStatus.available;
  const vpW = mirror.lastAction?.viewportWidth || frameSize.width || 1280;
  const vpH = mirror.lastAction?.viewportHeight || frameSize.height || 800;
  const actionBox = mirror.lastAction?.box;
  const cursorX = mirror.lastAction?.x;
  const cursorY = mirror.lastAction?.y;

  return (
    <div id="panel-browser" className="panel browser-panel">
      <AgentControlBar viewMode={viewMode} onViewModeChange={setViewMode} />
      <HandoffBanner />
      {viewMode === 'evidence'
        ? <BrowserEvidenceView sessionId={sessionId} />
        : (
          <>
            <div className="browser-chrome">
              <div className="browser-bar">
                <BrowserNavBar
                  canGoBack={Boolean(sessionId)}
                  canGoForward={Boolean(sessionId)}
                  canReload={Boolean(sessionId)}
                  onBack={() => { if (sessionId) void api.browserBack(sessionId, activeLane); }}
                  onForward={() => { if (sessionId) void api.browserForward(sessionId, activeLane); }}
                  onReload={() => { if (sessionId) void api.browserReload(sessionId, activeLane); }}
                />
                <BrowserAddressForm
                  value={address}
                  placeholder="输入 http(s):// 或 localhost:端口"
                  onChange={setAddress}
                  onEditingChange={setEditing}
                  onSubmit={submitAddress}
                />
                <ActionButton
                  variant={pickMode ? 'primary' : 'secondary'}
                  size="xs"
                  active={pickMode}
                  className={`browser-ctrl-btn${pickMode ? ' is-primary' : ''}`}
                  disabled={!sessionId || !frameSrc || mirror.agentControlled}
                  onClick={() => setPickMode((v) => !v)}
                >
                  {pickMode ? '点击页面元素…' : '选元素'}
                </ActionButton>
                <ActionButton
                  variant="secondary"
                  size="xs"
                  active={consoleOpen && !networkLog}
                  className="browser-ctrl-btn"
                  disabled={!sessionId}
                  onClick={() => toggleLogs(false)}
                >
                  控制台
                </ActionButton>
                <ActionButton
                  variant="secondary"
                  size="xs"
                  active={consoleOpen && networkLog}
                  className="browser-ctrl-btn"
                  disabled={!sessionId}
                  onClick={() => toggleLogs(true)}
                >
                  网络
                </ActionButton>
              </div>
            </div>
            {actionError && <p className="browser-reason is-error" role="alert">{actionError}</p>}
            {unavailable && (
              <div className="browser-unavailable" role="status">
                <p><strong>内置浏览器当前不可用：</strong>{browserStatus.reason || '运行时未就绪'}</p>
                <p>可用替代方案：刷新浏览器状态，或改用外部系统浏览器打开目标网址（支持 Windows / macOS / Linux）。</p>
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
                      在新标签页打开
                    </a>
                  )}
                </div>
              </div>
            )}
            <div
              id="mirror-stage"
              className={`mirror-stage is-interactive${pickMode ? ' is-picking' : ''}${mirror.agentControlled ? ' is-agent-controlled' : ''}`}
              tabIndex={0}
              role="application"
              aria-label="远程浏览器实时交互画面（点击、滚轮与按键会同步到页面）"
              onWheel={handleWheel}
              onKeyDown={handleKeyDown}
            >
              {frameSrc
                ? (
                  <div className="mirror-stage-canvas">
                    <img ref={imgRef} className="mirror-frame" src={frameSrc} alt="浏览器实时画面" onClick={handleStageClick} draggable={false} />
                    {mirror.agentControlled && (
                      <AgentTargetOverlay box={actionBox} x={cursorX} y={cursorY} stageWidth={vpW} stageHeight={vpH} />
                    )}
                  </div>
                )
                : (
                  <div className="browser-web-launch">
                    <p>{mirror.url ? `当前地址：${mirror.url}` : '浏览器就绪后将在此显示实时画面；也可直接输入地址或通过桌面窗口操作。'}</p>
                    <ActionButton variant="primary" size="sm" disabled={launching} onClick={openDesktopWindow}>
                      {launching ? '正在打开…' : '在独立窗口打开'}
                    </ActionButton>
                    {launchNote && <p className="browser-web-note" role="status">{launchNote}</p>}
                    {externalUrl && <a className="btn" href={externalUrl} target="_blank" rel="noreferrer">在系统浏览器新标签页打开</a>}
                  </div>
                )}
              {mirror.agentControlled && (
                <BrowserControlNotice
                  className="browser-stage-control-overlay"
                  textClassName="browser-stage-control-text"
                  label="Pilot 正在控制"
                  status={mirror.controlStatus}
                  lane={activeLane}
                  stopPropagation
                />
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
