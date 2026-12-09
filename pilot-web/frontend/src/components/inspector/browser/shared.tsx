import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { BrowserRecent } from '../../../types/desktop.js';
import { useStore } from '../../../store.js';
import {
  clientPointToViewport,
  containedImageRect,
  formatScreenshotFeedback,
  type WorkspaceBrowserEntry
} from '../../../lib/browser-mirror.js';
import { restoreFocus } from '../../../lib/interaction.js';
import { ActionButton } from '../../ui/ActionButton.js';
import { IconActionButton } from '../../ui/IconActionButton.js';

export const ACTION_TEXT: Record<string, string> = {
  navigate: '导航',
  new_tab: '新建标签',
  switch_tab: '切换标签',
  close_tab: '关闭标签',
  click: '点击',
  dblclick: '双击',
  right_click: '右键',
  hover: '悬停',
  fill: '填写',
  type: '输入',
  press: '按键',
  select: '选择',
  check: '勾选',
  uncheck: '取消勾选',
  scroll: '滚动',
  drag: '拖拽',
  dialog: '弹窗处理',
  batch: '批量操作',
  upload: '上传',
  download: '下载',
  screenshot: '截图',
  record: '过程录像',
  inspect: '检查布局',
  observe: '视觉观察',
  snapshot: '页面快照',
  wait: '等待',
  console: '控制台',
  network: '网络记录',
  evaluate: '执行脚本',
  handoff: '请求接管',
  resize: '调整视口'
};

export const QUICK_LOCAL_PORTS: { label: string; url: string }[] = [
  { label: 'localhost:5173', url: 'http://localhost:5173/' },
  { label: 'localhost:3000', url: 'http://localhost:3000/' },
  { label: 'localhost:8080', url: 'http://localhost:8080/' }
];

export type DragRect = { x: number; y: number; w: number; h: number; nw: number; nh: number };

/** 原生页面不吃 CSS 裁剪。按祖先的 overflow 把矩形收到真正看得见的那一块。 */
export function visibleStageRect(element: HTMLElement) {
  const rect = element.getBoundingClientRect();
  let top = rect.top;
  let left = rect.left;
  let right = rect.right;
  let bottom = rect.bottom;
  let node = element.parentElement;
  while (node && node !== document.documentElement) {
    const style = getComputedStyle(node);
    const clipsX = /hidden|clip|scroll|auto/.test(style.overflowX);
    const clipsY = /hidden|clip|scroll|auto/.test(style.overflowY);
    if (clipsX || clipsY) {
      const box = node.getBoundingClientRect();
      if (clipsX) {
        left = Math.max(left, box.left);
        right = Math.min(right, box.right);
      }
      if (clipsY) {
        top = Math.max(top, box.top);
        bottom = Math.min(bottom, box.bottom);
      }
    }
    node = node.parentElement;
  }
  for (const host of [document.getElementById('activity'), element.closest('#panel-browser')]) {
    if (!host) continue;
    const box = host.getBoundingClientRect();
    left = Math.max(left, box.left);
    top = Math.max(top, box.top);
    right = Math.min(right, box.right);
    bottom = Math.min(bottom, box.bottom);
  }
  left = Math.max(0, left);
  top = Math.max(0, top);
  right = Math.min(window.innerWidth, right);
  bottom = Math.min(window.innerHeight, bottom);
  return {
    x: left,
    y: top,
    width: Math.max(0, right - left),
    height: Math.max(0, bottom - top)
  };
}

export function recentHost(url: string) {
  try {
    return new URL(url).host;
  } catch {
    return String(url || '').replace(/^https?:\/\//, '');
  }
}

export function cleanLaunchNote(text?: string) {
  return String(text || '')
    .replace(/（浏览器进程自上次使用后重启过[\s\S]*?）/g, '')
    .replace(/\s+/g, ' ')
    .trim();
}

export function canvasCoordsFromEvent(
  img: HTMLImageElement | null,
  clientX: number,
  clientY: number,
  options?: { clamp?: boolean }
) {
  if (!img) return null;
  const rect = img.getBoundingClientRect();
  if (!rect.width || !rect.height) return null;
  const nw = img.naturalWidth || rect.width;
  const nh = img.naturalHeight || rect.height;
  const pt = clientPointToViewport(clientX, clientY, rect, nw, nh, options);
  if (!pt) return null;
  return { x: pt.x, y: pt.y, nw, nh };
}

/** 跟踪容器尺寸变化，输出 object-fit: contain 下图像实际占据的像素宽高。使用回调 ref 兼容条件挂载。 */
export function useContainedStageBox(
  naturalWidth: number,
  naturalHeight: number
): [React.RefCallback<HTMLDivElement>, { width: number; height: number } | null] {
  const [containerNode, setContainerNode] = useState<HTMLDivElement | null>(null);
  const [boxSize, setBoxSize] = useState({ width: 0, height: 0 });
  const containerRef = useCallback((node: HTMLDivElement | null) => {
    setContainerNode(node);
  }, []);

  useLayoutEffect(() => {
    if (!containerNode) {
      setBoxSize({ width: 0, height: 0 });
      return undefined;
    }
    const measure = () => {
      const style = getComputedStyle(containerNode);
      const padX = (parseFloat(style.paddingLeft) || 0) + (parseFloat(style.paddingRight) || 0);
      const padY = (parseFloat(style.paddingTop) || 0) + (parseFloat(style.paddingBottom) || 0);
      const nextW = Math.max(0, containerNode.clientWidth - padX);
      const nextH = Math.max(0, containerNode.clientHeight - padY);
      setBoxSize((prev) => (prev.width === nextW && prev.height === nextH ? prev : { width: nextW, height: nextH }));
    };
    measure();
    if (typeof ResizeObserver !== 'function') return undefined;
    const observer = new ResizeObserver(measure);
    observer.observe(containerNode);
    return () => observer.disconnect();
  }, [containerNode]);

  if (boxSize.width <= 0 || boxSize.height <= 0 || naturalWidth <= 0 || naturalHeight <= 0) {
    return [containerRef, null];
  }
  const fitted = containedImageRect(
    { left: 0, top: 0, width: boxSize.width, height: boxSize.height },
    naturalWidth,
    naturalHeight
  );
  if (fitted.width <= 0 || fitted.height <= 0) return [containerRef, null];
  return [containerRef, { width: fitted.width, height: fitted.height }];
}

export function submitCanvasFeedback(
  params: { url?: string; title?: string; action?: string; box: DragRect; note: string },
  notice: string,
  onDone: () => void
) {
  const text = formatScreenshotFeedback({
    url: params.url,
    title: params.title,
    action: params.action,
    x: params.box.x,
    y: params.box.y,
    width: params.box.w,
    height: params.box.h,
    naturalWidth: params.box.nw,
    naturalHeight: params.box.nh,
    note: params.note
  });
  const composer = useStore.getState().composerApi;
  if (!composer) return;
  composer.appendText(text);
  composer.focus();
  useStore.getState().showNotice(notice);
  onDone();
}

export function insertBrowserElementQuote(rawText: string, notice?: string) {
  const composer = useStore.getState().composerApi;
  if (!composer) return;
  const quoted = rawText.split('\n').map((line) => `> ${line}`).join('\n');
  composer.appendText(`\n> 页面元素引用\n${quoted}\n\n`);
  composer.focus();
  if (notice) useStore.getState().showNotice(notice);
}

export function RecentMark({ item }: { item: BrowserRecent }) {
  const [broken, setBroken] = useState(false);
  const mark = (item.title || item.url || '·').trim().slice(0, 1).toUpperCase();
  if (!item.favicon || broken) return <span className="browser-recent-mark">{mark}</span>;
  return <img src={item.favicon} alt="" onError={() => setBroken(true)} />;
}

export function BrowserViewSwitch({
  viewMode,
  evidenceCount,
  onChange
}: {
  viewMode: 'stage' | 'evidence';
  evidenceCount: number;
  onChange: (mode: 'stage' | 'evidence') => void;
}) {
  return (
    <div className="browser-view-switch" role="tablist" aria-label="视图切换">
      <ActionButton
        variant="ghost"
        size="xs"
        role="tab"
        aria-selected={viewMode === 'stage'}
        className={`browser-view-tab${viewMode === 'stage' ? ' is-on' : ''}`}
        label="画面"
        onClick={() => onChange('stage')}
      >
        画面
      </ActionButton>
      <ActionButton
        variant="ghost"
        size="xs"
        role="tab"
        aria-selected={viewMode === 'evidence'}
        className={`browser-view-tab${viewMode === 'evidence' ? ' is-on' : ''}`}
        label={evidenceCount > 0 ? `证据 ${evidenceCount}` : '证据'}
        onClick={() => onChange('evidence')}
      >
        <span>证据</span>
        {evidenceCount > 0 && <span className="browser-view-count tabular-nums">{evidenceCount}</span>}
      </ActionButton>
    </div>
  );
}

export function WorkspaceEntryCards({
  entries,
  onNavigateUrl,
  onOpenPreview
}: {
  entries: readonly WorkspaceBrowserEntry[];
  onNavigateUrl: (url: string) => void;
  onOpenPreview: (path: string) => void;
}) {
  if (!entries.length) return null;
  return (
    <section className="browser-entry-section" aria-label="当前活跃预览与工作区入口">
      <div className="browser-section-head">
        <span>当前活跃预览与工作区入口</span>
      </div>
      <div className="browser-entry-grid">
        {entries.map((entry) => (
          <ActionButton
            key={entry.key}
            variant="ghost"
            size="sm"
            className="browser-entry-card"
            label={`${entry.title} ${entry.subtitle}`}
            onClick={() => {
              if (entry.kind === 'url' && entry.url) onNavigateUrl(entry.url);
              else if (entry.kind === 'preview' && entry.path) onOpenPreview(entry.path);
            }}
          >
            <span className="browser-entry-icon" aria-hidden="true">
              {entry.kind === 'preview'
                ? (
                  <svg viewBox="0 0 16 16">
                    <path d="M2.5 3.5h11v9h-11zM2.5 6h11" stroke="currentColor" strokeWidth="1.3" fill="none" />
                  </svg>
                )
                : (
                  <svg viewBox="0 0 16 16">
                    <path d="M8 2.2 13 5v6l-5 2.8L3 11V5Z" stroke="currentColor" strokeWidth="1.3" fill="none" strokeLinejoin="round" />
                  </svg>
                )}
            </span>
            <span className="browser-entry-copy">
              <strong>{entry.title}</strong>
              <em className="mono">{entry.subtitle}</em>
            </span>
          </ActionButton>
        ))}
      </div>
    </section>
  );
}

export function QuickLocalPortChips({ onSelectUrl }: { onSelectUrl: (url: string) => void }) {
  return (
    <div className="browser-quick-ports" role="group" aria-label="常用本机端口">
      {QUICK_LOCAL_PORTS.map((item) => (
        <ActionButton
          key={item.url}
          variant="subtle"
          size="xs"
          className="browser-quick-port mono"
          label={`打开 ${item.label}`}
          onClick={() => onSelectUrl(item.url)}
        >
          {item.label}
        </ActionButton>
      ))}
    </div>
  );
}

export function AgentTargetOverlay(props: {
  box?: { x: number; y: number; width: number; height: number } | null;
  x?: number | null;
  y?: number | null;
  stageWidth: number;
  stageHeight: number;
  minBoxPct?: number;
}) {
  const { box, x, y, stageWidth, stageHeight, minBoxPct = 0 } = props;
  if (stageWidth <= 0 || stageHeight <= 0) return null;
  return (
    <>
      {box && (
        <div
          className="browser-target-box"
          style={{
            left: `${(box.x / stageWidth) * 100}%`,
            top: `${(box.y / stageHeight) * 100}%`,
            width: `${Math.max(minBoxPct, (box.width / stageWidth) * 100)}%`,
            height: `${Math.max(minBoxPct, (box.height / stageHeight) * 100)}%`
          }}
        />
      )}
      {typeof x === 'number' && typeof y === 'number' && (
        <div
          className="browser-agent-cursor-dot"
          style={{ left: `${(x / stageWidth) * 100}%`, top: `${(y / stageHeight) * 100}%` }}
        />
      )}
    </>
  );
}

export function EvidenceCanvas(props: {
  src: string;
  alt: string;
  dragBox: DragRect | null;
  onDragBoxChange: (next: DragRect) => void;
  onDragStart?: () => void;
  fallbackWidth?: number;
  fallbackHeight?: number;
  children?: React.ReactNode;
}) {
  const {
    src,
    alt,
    dragBox,
    onDragBoxChange,
    onDragStart,
    fallbackWidth = 0,
    fallbackHeight = 0,
    children
  } = props;
  const imgRef = useRef<HTMLImageElement>(null);
  const dragStartRef = useRef<{ x: number; y: number } | null>(null);
  const [naturalSize, setNaturalSize] = useState({ width: fallbackWidth, height: fallbackHeight });

  useLayoutEffect(() => {
    const img = imgRef.current;
    if (img?.complete && img.naturalWidth > 0 && img.naturalHeight > 0) {
      setNaturalSize({ width: img.naturalWidth, height: img.naturalHeight });
    } else {
      setNaturalSize({ width: fallbackWidth, height: fallbackHeight });
    }
  }, [src, fallbackWidth, fallbackHeight]);

  const [containerRef, fitted] = useContainedStageBox(naturalSize.width, naturalSize.height);

  return (
    <div ref={containerRef} className="browser-evidence-canvas">
      <div
        className="browser-evidence-frame"
        style={fitted ? { width: `${fitted.width}px`, height: `${fitted.height}px` } : undefined}
        onPointerDown={(event) => {
          const pt = canvasCoordsFromEvent(imgRef.current, event.clientX, event.clientY);
          if (!pt) return;
          event.currentTarget.setPointerCapture?.(event.pointerId);
          onDragStart?.();
          dragStartRef.current = { x: pt.x, y: pt.y };
          onDragBoxChange({ x: pt.x, y: pt.y, w: 0, h: 0, nw: pt.nw, nh: pt.nh });
        }}
        onPointerMove={(event) => {
          if (!dragStartRef.current) return;
          const pt = canvasCoordsFromEvent(imgRef.current, event.clientX, event.clientY, { clamp: true });
          if (!pt) return;
          const { x: sx, y: sy } = dragStartRef.current;
          onDragBoxChange({
            x: Math.min(sx, pt.x),
            y: Math.min(sy, pt.y),
            w: Math.abs(pt.x - sx),
            h: Math.abs(pt.y - sy),
            nw: pt.nw,
            nh: pt.nh
          });
        }}
        onPointerUp={(event) => {
          dragStartRef.current = null;
          if (event.currentTarget.hasPointerCapture?.(event.pointerId)) {
            event.currentTarget.releasePointerCapture?.(event.pointerId);
          }
        }}
        onPointerCancel={(event) => {
          dragStartRef.current = null;
          if (event.currentTarget.hasPointerCapture?.(event.pointerId)) {
            event.currentTarget.releasePointerCapture?.(event.pointerId);
          }
        }}
      >
        <img
          ref={imgRef}
          src={src}
          alt={alt}
          draggable={false}
          onLoad={(event) => {
            const { naturalWidth, naturalHeight } = event.currentTarget;
            if (naturalWidth > 0 && naturalHeight > 0) {
              setNaturalSize({ width: naturalWidth, height: naturalHeight });
            }
          }}
        />
        {children}
        {dragBox && dragBox.nw > 0 && dragBox.nh > 0 && (
          <div
            className="browser-evidence-box"
            style={{
              left: `${(dragBox.x / dragBox.nw) * 100}%`,
              top: `${(dragBox.y / dragBox.nh) * 100}%`,
              width: `${Math.max(1.5, (dragBox.w / dragBox.nw) * 100)}%`,
              height: `${Math.max(1.5, (dragBox.h / dragBox.nh) * 100)}%`
            }}
          />
        )}
      </div>
    </div>
  );
}

export function BrowserNavBar(props: {
  canGoBack: boolean;
  canGoForward: boolean;
  canReload: boolean;
  loading?: boolean;
  backTitle?: string;
  forwardTitle?: string;
  reloadTitle?: string;
  onBack: () => void;
  onForward: () => void;
  onReload: () => void;
  onStop?: () => void;
}) {
  const {
    canGoBack,
    canGoForward,
    canReload,
    loading = false,
    backTitle = '后退',
    forwardTitle = '前进',
    reloadTitle = '刷新页面',
    onBack,
    onForward,
    onReload,
    onStop
  } = props;
  return (
    <>
      <IconActionButton
        className="icon-btn"
        size="sm"
        label="后退"
        title={backTitle}
        disabled={!canGoBack}
        onClick={onBack}
        icon={(
          <svg viewBox="0 0 16 16" aria-hidden="true">
            <path d="M10 3.5 5.5 8l4.5 4.5" stroke="currentColor" strokeWidth="1.5" fill="none" strokeLinecap="round" strokeLinejoin="round" />
          </svg>
        )}
      />
      <IconActionButton
        className="icon-btn"
        size="sm"
        label="前进"
        title={forwardTitle}
        disabled={!canGoForward}
        onClick={onForward}
        icon={(
          <svg viewBox="0 0 16 16" aria-hidden="true">
            <path d="M6 3.5 10.5 8 6 12.5" stroke="currentColor" strokeWidth="1.5" fill="none" strokeLinecap="round" strokeLinejoin="round" />
          </svg>
        )}
      />
      <IconActionButton
        className="icon-btn"
        size="sm"
        label={loading ? '停止加载' : '刷新页面'}
        title={loading ? '停止加载' : reloadTitle}
        disabled={!canReload}
        onClick={() => (loading && onStop ? onStop() : onReload())}
        icon={loading
          ? (
            <svg viewBox="0 0 16 16" aria-hidden="true">
              <path d="M4.4 4.4l7.2 7.2M11.6 4.4l-7.2 7.2" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" />
            </svg>
          )
          : (
            <svg viewBox="0 0 16 16" aria-hidden="true">
              <path d="M13 8a5 5 0 1 1-1.6-3.7M13 2.6V5.4h-2.8" stroke="currentColor" strokeWidth="1.4" fill="none" strokeLinecap="round" strokeLinejoin="round" />
            </svg>
          )}
      />
    </>
  );
}

export function BrowserAddressForm(props: {
  inputRef?: React.RefObject<HTMLInputElement | null>;
  value: string;
  placeholder: string;
  loading?: boolean;
  badge?: React.ReactNode;
  shortcutHint?: string;
  onChange: (value: string) => void;
  onEditingChange: (editing: boolean) => void;
  onCancel?: () => void;
  onSubmit: (event: React.FormEvent) => void;
}) {
  const {
    inputRef,
    value,
    placeholder,
    loading = false,
    badge,
    shortcutHint,
    onChange,
    onEditingChange,
    onCancel,
    onSubmit
  } = props;
  const [focused, setFocused] = useState(false);

  return (
    <form className={`browser-address${loading ? ' is-loading' : ''}`} onSubmit={onSubmit} aria-busy={loading || undefined}>
      {badge || (
        <span className="browser-address-icon" aria-hidden="true">
          <svg viewBox="0 0 16 16">
            <path d="M10.8 10.8 13.5 13.5M11.6 7.2a4.4 4.4 0 1 1-8.8 0 4.4 4.4 0 0 1 8.8 0Z" stroke="currentColor" strokeWidth="1.4" fill="none" strokeLinecap="round" />
          </svg>
        </span>
      )}
      <input
        ref={inputRef}
        className="browser-address-input mono"
        aria-label="地址栏"
        spellCheck={false}
        autoComplete="off"
        placeholder={placeholder}
        value={value}
        onChange={(event) => onChange(event.target.value)}
        onKeyDown={(event) => {
          if (event.key !== 'Escape') return;
          if (event.nativeEvent.isComposing || event.keyCode === 229) return;
          event.preventDefault();
          event.stopPropagation();
          onCancel?.();
          event.currentTarget.blur();
        }}
        onFocus={(event) => {
          setFocused(true);
          onEditingChange(true);
          event.target.select();
        }}
        onBlur={() => {
          setFocused(false);
          onEditingChange(false);
        }}
      />
      {shortcutHint && !focused && <kbd className="browser-address-kbd">{shortcutHint}</kbd>}
    </form>
  );
}

export function BrowserConsoleDrawer({
  networkLog,
  text,
  closeLabel,
  onClose
}: {
  networkLog: boolean;
  text: string;
  closeLabel: string;
  onClose: () => void;
}) {
  return (
    <div className="browser-console">
      <div className="browser-console-head">
        <span>{networkLog ? '网络记录' : '页面控制台'}</span>
        <IconActionButton
          className="icon-btn"
          size="xs"
          label={closeLabel}
          title="关闭"
          onClick={onClose}
          icon={(
            <svg viewBox="0 0 16 16" aria-hidden="true">
              <path d="M4.4 4.4l7.2 7.2M11.6 4.4l-7.2 7.2" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
            </svg>
          )}
        />
      </div>
      <pre className="browser-console-body">{text}</pre>
    </div>
  );
}

/** 为浏览器截图标注与录像回放全屏弹层提供焦点进入/恢复、IME 守卫与 Esc 捕获关闭（阻断冒泡防误停 Agent）。 */
export function useBrowserOverlayDialog(open: boolean, onClose: () => void) {
  const dialogRef = useRef<HTMLDivElement>(null);
  const closeRef = useRef(onClose);
  closeRef.current = onClose;

  useLayoutEffect(() => {
    if (!open) return undefined;
    const previous = document.activeElement;
    const frame = requestAnimationFrame(() => {
      const node = dialogRef.current;
      if (node && !node.contains(document.activeElement)) {
        node.focus({ preventScroll: true });
      }
    });
    return () => {
      cancelAnimationFrame(frame);
      requestAnimationFrame(() => {
        const active = document.activeElement;
        const focusLost = !active || active === document.body || !active.isConnected;
        if (focusLost && !document.querySelector('dialog[open], [aria-modal="true"], [data-workbench-menu-open]')) {
          restoreFocus(previous === document.body ? null : previous);
        }
      });
    };
  }, [open]);

  useEffect(() => {
    if (!open) return undefined;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return;
      event.stopPropagation();
      event.stopImmediatePropagation();
      if (event.isComposing || event.keyCode === 229) return;
      event.preventDefault();
      closeRef.current();
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [open]);

  return dialogRef;
}
