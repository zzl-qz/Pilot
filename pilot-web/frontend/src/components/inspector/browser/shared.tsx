import React, { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import type { BrowserTabItem } from '../../../api.js';
import type { BrowserRecent } from '../../../types/desktop.js';
import { useStore } from '../../../store.js';
import {
  clientPointToViewport,
  containedImageRect,
  formatScreenshotFeedback,
  type WorkspaceBrowserEntry
} from '../../../lib/browser-mirror.js';
import { hasVisibleOverlay, restoreFocus } from '../../../lib/interaction.js';
import { Icon } from '../../Icon.jsx';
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
  fill_form: '批量填表',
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
  resize: '调整视口',
  emulate: '环境模拟',
  storage_state: '状态存档',
  mock_route: '接口模拟'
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

const EMPTY_DIAGNOSTICS_RE = /^(?:没有控制台记录|没有网络记录|控制台没有记录。?|没有匹配的网络请求。?)(?:\n完整日志:.*)?$/;

/** 判断诊断面板当前内容是否包含真实日志（而非空提示占位文案）。 */
export function hasDiagnosticsContent(text: string | null | undefined): boolean {
  const trimmed = String(text || '').trim();
  if (!trimmed) return false;
  return !EMPTY_DIAGNOSTICS_RE.test(trimmed);
}

/** 从控制台或网络文本记录中兜底统计报错/失败条目数量。 */
export function countDiagnosticIssuesFromText(text: string | null | undefined, network: boolean): number {
  if (!hasDiagnosticsContent(text)) return 0;
  const lines = String(text || '').split('\n');
  let count = 0;
  for (const raw of lines) {
    const line = raw.trim();
    if (!line) continue;
    if (network) {
      if (/→\s*(?:FAILED\b|[45]\d\d\b)/.test(line)) count += 1;
    } else if (/^\[(?:error|pageerror)\]/i.test(line)) {
      count += 1;
    }
  }
  return count;
}

export interface BrowserDiagnosticsPromptOptions {
  networkLog: boolean;
  text: string;
  pageUrl?: string;
  consoleErrorsOnly?: boolean;
  failedOnly?: boolean;
}

/** 将可见的浏览器控制台/网络诊断记录格式化为带当前页面 URL 的结构化引用块。 */
export function formatBrowserDiagnosticsPrompt(options: BrowserDiagnosticsPromptOptions): string {
  const raw = String(options.text || '').trim();
  if (!hasDiagnosticsContent(raw)) return '';
  const body = splitDiagnosticsHeader(raw).body.trim() || raw;
  const kind = options.networkLog
    ? (options.failedOnly ? '失败网络请求 (4xx/5xx)' : '网络请求记录')
    : (options.consoleErrorsOnly ? '控制台错误日志' : '页面控制台日志');
  const pageUrl = String(options.pageUrl || '').trim();
  const urlLine = pageUrl && pageUrl !== 'about:blank' ? `> 页面地址：${pageUrl}\n` : '';
  const allLines = body.split('\n');
  const clipped = allLines.length > 80
    ? [...allLines.slice(0, 80), '…（内容较长已截断，完整记录见本地诊断日志）']
    : allLines;
  const quoted = clipped.map((line) => `> ${line}`).join('\n');
  return `\n> 浏览器诊断信息（${kind}）\n${urlLine}${quoted}\n\n请帮我排查上述浏览器${options.networkLog ? '网络请求' : '控制台'}问题并给出修复方案。\n`;
}

/** 将浏览器诊断信息插入对话输入框并提示用户。 */
export function insertBrowserDiagnosticsQuote(options: BrowserDiagnosticsPromptOptions): boolean {
  const formatted = formatBrowserDiagnosticsPrompt(options);
  if (!formatted) return false;
  const composer = useStore.getState().composerApi;
  if (!composer) return false;
  composer.appendText(formatted);
  composer.focus();
  useStore.getState().showNotice('已将浏览器诊断信息插入输入框');
  return true;
}

/** Chromium 在 <title> 解析前给的临时标题，不是页面真实标题。 */
export function isProvisionalTitle(title: string): boolean {
  return /^Loading\s+https?:\/\//i.test(title.trim());
}

/** 规范化标签展示标题：空标题、临时标题或空白页回退域名或「新标签页」。 */
export function formatBrowserTabLabel(tab: Pick<BrowserTabItem, 'title' | 'url'>): string {
  const title = String(tab.title || '').trim();
  if (title && title !== 'about:blank' && title !== '(无标题)' && !isProvisionalTitle(title)) return title;
  const rawUrl = String(tab.url || '').trim();
  if (!rawUrl || rawUrl === 'about:blank') return '新标签页';
  const host = recentHost(rawUrl).trim();
  return host || '新标签页';
}

export function BrowserTabStrip(props: {
  tabs: readonly BrowserTabItem[];
  activeTabId?: string;
  loading?: boolean;
  disabled?: boolean;
  onSelect: (tabId: string) => void;
  onClose: (tabId: string) => void;
  onNewTab: () => void;
  onRefresh: () => void;
}) {
  const {
    tabs,
    activeTabId,
    loading = false,
    disabled = false,
    onSelect,
    onClose,
    onNewTab,
    onRefresh
  } = props;

  return (
    <div id="browser-tabstrip" className="browser-tabstrip" role="region" aria-label="浏览器标签栏">
      <div className="browser-tabstrip-list" role="tablist" aria-label="已打开标签页">
        {tabs.length > 0
          ? tabs.map((tab) => {
            const isActive = Boolean(activeTabId ? tab.id === activeTabId : tab.active);
            const label = formatBrowserTabLabel(tab);
            const tip = tab.url && tab.url !== 'about:blank' ? `${label} · ${tab.url}` : label;
            return (
              <div key={tab.id} className={`browser-tabstrip-item${isActive ? ' is-on' : ''}`}>
                <ActionButton
                  variant="ghost"
                  size="xs"
                  role="tab"
                  aria-selected={isActive}
                  className="browser-tabstrip-tab"
                  label={label}
                  title={tip}
                  disabled={disabled}
                  onClick={() => onSelect(tab.id)}
                >
                  <span className="browser-tabstrip-title">{label}</span>
                </ActionButton>
                {tabs.length > 1 && (
                  <IconActionButton
                    size="xs"
                    variant="ghost"
                    className="browser-tabstrip-close"
                    label={`关闭 ${label}`}
                    title="关闭标签"
                    disabled={disabled}
                    onClick={() => onClose(tab.id)}
                    icon={<Icon name="close" />}
                  />
                )}
              </div>
            );
          })
          : (
            <span className="browser-tabstrip-empty">
              {loading ? '正在同步标签…' : '暂无标签页'}
            </span>
          )}
      </div>
      <div className="browser-tabstrip-actions">
        <IconActionButton
          id="browser-tab-new"
          size="xs"
          variant="ghost"
          className="browser-tabstrip-action"
          label="新建标签页"
          title="新建标签页"
          disabled={disabled}
          onClick={onNewTab}
          icon={<Icon name="plus" />}
        />
        <IconActionButton
          id="browser-tab-refresh"
          size="xs"
          variant="ghost"
          className="browser-tabstrip-action"
          label="刷新标签列表"
          title="同步标签列表"
          disabled={disabled || loading}
          onClick={onRefresh}
          icon={<Icon name="refresh" />}
        />
      </div>
    </div>
  );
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
                  <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true">
                    <path d="M2.5 3.5h11v9h-11zM2.5 6h11" stroke="currentColor" strokeWidth="1.3" fill="none" />
                  </svg>
                )
                : (
                  <svg width="14" height="14" viewBox="0 0 16 16" aria-hidden="true">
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

const PULSE_ACTION_KINDS = new Set(['click', 'dblclick', 'right_click', 'check', 'uncheck', 'drag', 'fill', 'select']);

export function AgentTargetOverlay(props: {
  box?: { x: number; y: number; width: number; height: number } | null;
  x?: number | null;
  y?: number | null;
  stageWidth: number;
  stageHeight: number;
  minBoxPct?: number;
  actionKind?: string;
  actionLabel?: string;
  actionTs?: number;
}) {
  const { box, x, y, stageWidth, stageHeight, minBoxPct = 0, actionKind, actionLabel, actionTs } = props;
  if (stageWidth <= 0 || stageHeight <= 0) return null;
  const hasPointer = typeof x === 'number' && typeof y === 'number';
  const relX = hasPointer ? Math.max(0, Math.min(1, x / stageWidth)) : 0;
  const relY = hasPointer ? Math.max(0, Math.min(1, y / stageHeight)) : 0;
  const leftPct = `${relX * 100}%`;
  const topPct = `${relY * 100}%`;
  const flipLeft = hasPointer && relX > 0.64;
  const flipTop = hasPointer && relY > 0.80;
  const showRipple = hasPointer && Boolean(actionKind && PULSE_ACTION_KINDS.has(actionKind));
  const pillText = (actionLabel || (actionKind ? ACTION_TEXT[actionKind] || actionKind : '')).trim();
  const labelClasses = [
    'browser-agent-cursor-label',
    flipLeft ? 'is-left' : '',
    flipTop ? 'is-top' : ''
  ].filter(Boolean).join(' ');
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
      {showRipple && (
        <>
          <div
            key={`ripple-outer-${actionTs ?? 0}`}
            className="browser-agent-ripple"
            style={{ left: leftPct, top: topPct }}
            aria-hidden="true"
          />
          <div
            key={`ripple-inner-${actionTs ?? 0}`}
            className="browser-agent-ripple-inner"
            style={{ left: leftPct, top: topPct }}
            aria-hidden="true"
          />
        </>
      )}
      {hasPointer && (
        <div
          className={`browser-agent-cursor${showRipple ? ' is-clicking' : ''}`}
          style={{ left: leftPct, top: topPct }}
          aria-hidden="true"
        >
          <span className="browser-agent-cursor-halo" />
          <svg
            key={showRipple ? `cursor-press-${actionTs ?? 0}` : 'cursor-idle'}
            className="browser-agent-cursor-svg"
            width="23"
            height="23"
            viewBox="0 0 24 24"
            fill="none"
          >
            <path
              d="M4.5 3.2L19.2 10.6L12.3 12.7L9.7 19.6L4.5 3.2Z"
              fill="var(--accent-primary)"
              stroke="var(--ink-inverse)"
              strokeWidth="1.85"
              strokeLinejoin="round"
            />
          </svg>
          {pillText && (
            <span className={labelClasses}>{pillText}</span>
          )}
        </div>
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
          <svg className="ui-icon" width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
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
          <svg className="ui-icon" width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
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
            <svg className="ui-icon" width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
              <path d="M4.4 4.4l7.2 7.2M11.6 4.4l-7.2 7.2" stroke="currentColor" strokeWidth="1.6" strokeLinecap="round" />
            </svg>
          )
          : (
            <svg className="ui-icon" width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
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
          <svg width="13" height="13" viewBox="0 0 16 16" aria-hidden="true">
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
      {shortcutHint && !focused && !value && <kbd className="browser-address-kbd">{shortcutHint}</kbd>}
    </form>
  );
}

export interface BrowserConsoleDrawerProps {
  networkLog: boolean;
  text: string;
  closeLabel: string;
  onClose: () => void;
  pageUrl?: string;
  loading?: boolean;
  hasError?: boolean;
  consoleErrorsOnly?: boolean;
  failedOnly?: boolean;
  includeBody?: boolean;
  errorCount?: number;
  failedRequestCount?: number;
  onModeChange?: (network: boolean) => void;
  onConsoleErrorsOnlyChange?: (value: boolean) => void;
  onFailedOnlyChange?: (value: boolean) => void;
  onIncludeBodyChange?: (value: boolean) => void;
  onRefresh?: () => void;
  onClear?: () => void;
  onSendToPilot?: () => void;
}

/** 把 sidecar 文本首行的「共 N 条 + 完整日志路径」摘要拆出来，正文从第一条真实记录开始。 */
export function splitDiagnosticsHeader(text: string | null | undefined): { summary: string; logPath: string; body: string } {
  const raw = String(text || '');
  const newline = raw.indexOf('\n');
  const first = newline < 0 ? raw : raw.slice(0, newline);
  const match = /^(.*?)[。.]?\s*完整日志[:：]\s*(.+)$/.exec(first);
  if (!match || !/^(?:控制台|网络请求|没有|控制台没有)/.test(first)) return { summary: '', logPath: '', body: raw };
  const rest = newline < 0 ? '' : raw.slice(newline + 1);
  return { summary: match[1].trim(), logPath: match[2].trim(), body: rest || match[1].trim() };
}

export function BrowserConsoleDrawer({
  networkLog,
  text,
  closeLabel,
  onClose,
  pageUrl,
  loading = false,
  hasError = false,
  consoleErrorsOnly = false,
  failedOnly = false,
  includeBody = false,
  errorCount = 0,
  failedRequestCount = 0,
  onModeChange,
  onConsoleErrorsOnlyChange,
  onFailedOnlyChange,
  onIncludeBodyChange,
  onRefresh,
  onClear,
  onSendToPilot
}: BrowserConsoleDrawerProps) {
  const canSend = !loading && !hasError && hasDiagnosticsContent(text);
  const shown = splitDiagnosticsHeader(text);
  const showFilters = (!networkLog && Boolean(onConsoleErrorsOnlyChange))
    || (networkLog && Boolean(onFailedOnlyChange || onIncludeBodyChange));

  const handleSendToPilot = () => {
    if (!canSend) return;
    if (onSendToPilot) {
      onSendToPilot();
      return;
    }
    insertBrowserDiagnosticsQuote({
      networkLog,
      text,
      pageUrl,
      consoleErrorsOnly,
      failedOnly
    });
  };

  return (
    <div id="browser-console-drawer" className="browser-console" role="region" aria-label="浏览器实时诊断">
      <div className="browser-console-head">
        {onModeChange
          ? (
            <div className="browser-console-tabs" role="tablist" aria-label="诊断类别">
              <ActionButton
                variant="ghost"
                size="xs"
                role="tab"
                aria-selected={!networkLog}
                className={`browser-console-tab${!networkLog ? ' is-on' : ''}`}
                label={errorCount > 0 ? `控制台 ${errorCount}` : '控制台'}
                onClick={() => onModeChange(false)}
              >
                <span>控制台</span>
                {errorCount > 0 && (
                  <span className="browser-console-badge tabular-nums">{errorCount > 99 ? '99+' : errorCount}</span>
                )}
              </ActionButton>
              <ActionButton
                variant="ghost"
                size="xs"
                role="tab"
                aria-selected={networkLog}
                className={`browser-console-tab${networkLog ? ' is-on' : ''}`}
                label={failedRequestCount > 0 ? `网络请求 ${failedRequestCount}` : '网络请求'}
                onClick={() => onModeChange(true)}
              >
                <span>网络请求</span>
                {failedRequestCount > 0 && (
                  <span className="browser-console-badge tabular-nums">
                    {failedRequestCount > 99 ? '99+' : failedRequestCount}
                  </span>
                )}
              </ActionButton>
            </div>
          )
          : <span>{networkLog ? '网络请求' : '控制台'}</span>}
        <div className="browser-console-actions">
          {onRefresh && (
            <IconActionButton
              className="browser-console-tool-btn"
              size="xs"
              variant="ghost"
              label="刷新诊断记录"
              title="刷新"
              disabled={loading}
              onClick={onRefresh}
              icon={<Icon name="refresh" />}
            />
          )}
          {onClear && (
            <IconActionButton
              className="browser-console-tool-btn"
              size="xs"
              variant="ghost"
              label="清空当前记录"
              title="清空"
              disabled={loading}
              onClick={onClear}
              icon={<Icon name="trash" />}
            />
          )}
          <ActionButton
            id="browser-console-send-pilot"
            variant="secondary"
            size="xs"
            className="browser-console-send-btn"
            label="发给 Pilot 排查"
            title={canSend ? '将当前诊断信息插入对话输入框' : '暂无可发送的诊断记录'}
            disabled={!canSend}
            onClick={handleSendToPilot}
          >
            发给 Pilot 排查
          </ActionButton>
          <IconActionButton
            className="icon-btn"
            size="xs"
            label={closeLabel}
            title="关闭"
            onClick={onClose}
            icon={(
              <svg className="ui-icon" width="16" height="16" viewBox="0 0 16 16" aria-hidden="true">
                <path d="M4.4 4.4l7.2 7.2M11.6 4.4l-7.2 7.2" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
              </svg>
            )}
          />
        </div>
      </div>
      {showFilters && (
        <div className="browser-console-filters" role="group" aria-label="诊断过滤">
          {!networkLog && onConsoleErrorsOnlyChange && (
            <ActionButton
              variant="ghost"
              size="xs"
              active={consoleErrorsOnly}
              className="browser-console-filter-btn"
              label="仅错误 (error)"
              onClick={() => onConsoleErrorsOnlyChange(!consoleErrorsOnly)}
            >
              仅错误 (error)
            </ActionButton>
          )}
          {networkLog && onFailedOnlyChange && (
            <ActionButton
              variant="ghost"
              size="xs"
              active={failedOnly}
              className="browser-console-filter-btn"
              label="仅失败 (4xx/5xx)"
              onClick={() => onFailedOnlyChange(!failedOnly)}
            >
              仅失败 (4xx/5xx)
            </ActionButton>
          )}
          {networkLog && onIncludeBodyChange && (
            <ActionButton
              variant="ghost"
              size="xs"
              active={includeBody}
              className="browser-console-filter-btn"
              label="含响应体"
              onClick={() => onIncludeBodyChange(!includeBody)}
            >
              含响应体
            </ActionButton>
          )}
        </div>
      )}
      <pre className="browser-console-body">{loading && !text ? '正在读取诊断信息…' : shown.body}</pre>
      {shown.summary && shown.body !== shown.summary && (
        <div className="browser-console-foot" title={`完整日志：${shown.logPath}`}>{shown.summary}</div>
      )}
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
        if (focusLost && !hasVisibleOverlay()) {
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
