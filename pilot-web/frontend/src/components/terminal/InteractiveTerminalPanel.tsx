import {
  Fragment, useCallback, useEffect, useMemo, useRef, useState,
  type ChangeEvent, type ClipboardEvent, type CompositionEvent, type KeyboardEvent
} from 'react';
import { apiJson } from '../../api.js';
import { sliceLineWithFileLinks, type AnsiHighlightedPart, type CommandFileLink } from '../../lib/command-tasks.js';
import { errorInfo } from '../../lib/errors.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { IdeIcon } from '../ide/IdeIcons.js';
import { scrollActiveChildIntoView, useHorizontalWheelScroll } from '../ide/ide-scroll-strip.js';
import { resolveWorkspaceFileLinkPath } from '../ide/ide-tree-helpers.js';
import { ActionButton, EmptyState, IconActionButton, StatusPill } from '../ui/index.js';
import {
  clearTerminalBuffer, createTerminalBuffer, extractOscTitle, feedTerminalBuffer, renderTerminalLines,
  type RenderedTerminalLine, type TerminalBufferState
} from './ansi-parser.js';
import './InteractiveTerminalPanel.css';

interface TerminalInfo {
  id: string; sessionId: string; workspace: string; shell: string; ptyMode: string;
  title: string; cols: number; rows: number; alive: boolean; exitCode: number | null;
  createdAt: number; lastSeq: number;
}
interface InitPayload { terminal: TerminalInfo; chunks: { seq: number; data: string }[]; lastSeq: number; }
interface OutputPayload { id: string; seq: number; data: string; }
interface TitlePayload { id: string; title: string; }
interface ExitPayload { id: string; exitCode: number | null; alive: boolean; }
interface ClientBufferEntry { buffer: TerminalBufferState; lastSeq: number; }
interface InteractiveTerminalPanelProps { sessionId: string | null; workspace?: string | null; compact?: boolean; }

const DEFAULT_COLS = 100;
const DEFAULT_ROWS = 30;
const RESIZE_DEBOUNCE_MS = 180;
const SCROLL_STICKY_PX = 40;

const SPECIAL_KEY_MAP: Record<string, string> = {
  Tab: '\t', Escape: '\x1b', Delete: '\x1b[3~',
  ArrowUp: '\x1b[A', ArrowDown: '\x1b[B', ArrowRight: '\x1b[C', ArrowLeft: '\x1b[D',
  Home: '\x1b[H', End: '\x1b[F', PageUp: '\x1b[5~', PageDown: '\x1b[6~'
};
const CTRL_KEY_MAP: Record<string, string> = {
  a: '\x01', c: '\x03', d: '\x04', e: '\x05', k: '\x0b', l: '\x0c', u: '\x15', w: '\x17', z: '\x1a'
};

const clamp = (v: number, min: number, max: number) => Math.max(min, Math.min(max, v));
const jsonPost = (body: unknown): RequestInit => ({
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body)
});

function ptyModeLabel(mode: string): string {
  if (mode === 'pty') return 'PTY 伪终端';
  if (mode === 'windows-pipe') return 'Windows 管道模式';
  if (mode === 'pipe') return 'POSIX 管道降级';
  return mode || '终端';
}

function shellBaseName(shell: string): string {
  const clean = (shell || '').replace(/\\/g, '/');
  const name = clean.slice(clean.lastIndexOf('/') + 1) || 'terminal';
  return name.endsWith('.exe') ? name.slice(0, -4) : name;
}

function mapSpecialKey(event: KeyboardEvent<HTMLTextAreaElement>, ptyMode: string): string | null {
  if (event.key === 'Enter') return ptyMode === 'pty' ? '\r' : '\n';
  if (event.key === 'Backspace') return ptyMode === 'pty' ? '\x7f' : '\b';
  if (event.ctrlKey && !event.metaKey && !event.altKey) {
    const lower = event.key.toLowerCase();
    if (lower === 'c' && typeof window !== 'undefined' && window.getSelection()?.toString()) return null;
    return CTRL_KEY_MAP[lower] ?? null;
  }
  if (!event.ctrlKey && !event.metaKey && !event.altKey) return SPECIAL_KEY_MAP[event.key] ?? null;
  return null;
}

/** 跨平台常驻交互式 PTY 终端面板：支持多标签、动态 OSC 0/2 标题、中文 IME 组合输入与自适应窗口尺寸。 */
export function InteractiveTerminalPanel({ sessionId, workspace, compact = false }: InteractiveTerminalPanelProps) {
  const effectiveSessionId = sessionId?.trim() || 'global';
  const [terminals, setTerminals] = useState<TerminalInfo[]>([]);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState('');
  const [focused, setFocused] = useState(false);
  const [composingText, setComposingText] = useState('');
  const [streamState, setStreamState] = useState<'idle' | 'live' | 'reconnecting'>('idle');
  const [renderVersion, setRenderVersion] = useState(0);

  const viewportRef = useRef<HTMLDivElement | null>(null);
  const termTabsRef = useRef<HTMLDivElement | null>(null);
  const measureRef = useRef<HTMLSpanElement | null>(null);
  const inputRef = useRef<HTMLTextAreaElement | null>(null);
  const composingRef = useRef(false);
  const stickyBottomRef = useRef(true);
  const autoSpawnedRef = useRef<string | null>(null);
  const buffersRef = useRef<Map<string, ClientBufferEntry>>(new Map());
  const pendingInputRef = useRef<Map<string, string>>(new Map());
  const flushingInputRef = useRef<Set<string>>(new Set());
  const lastSizeRef = useRef({ cols: DEFAULT_COLS, rows: DEFAULT_ROWS });
  const resizeTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const activeTerm = useMemo(
    () => terminals.find((item) => item.id === activeId) ?? terminals[0] ?? null,
    [terminals, activeId]
  );
  const activeTermId = activeTerm?.id ?? null;

  const ensureBuffer = useCallback((termId: string, rows = DEFAULT_ROWS): ClientBufferEntry => {
    let entry = buffersRef.current.get(termId);
    if (!entry) {
      entry = { buffer: createTerminalBuffer(rows), lastSeq: 0 };
      buffersRef.current.set(termId, entry);
    }
    return entry;
  }, []);

  const measureGrid = useCallback(() => {
    const host = viewportRef.current;
    if (!host) return lastSizeRef.current;
    const rect = host.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return lastSizeRef.current;
    const cell = measureRef.current?.getBoundingClientRect();
    const charW = cell && cell.width > 2 ? cell.width : 7.4;
    const charH = cell && cell.height > 6 ? cell.height : 18;
    return { cols: clamp(Math.floor((rect.width - 20) / charW), 20, 300), rows: clamp(Math.floor((rect.height - 16) / charH), 5, 120) };
  }, []);

  const focusInput = useCallback(() => { inputRef.current?.focus({ preventScroll: true }); }, []);

  const createTerminal = useCallback(async () => {
    setCreating(true);
    setError('');
    try {
      const size = measureGrid();
      const created = await apiJson<TerminalInfo>('/api/terminals', jsonPost({
        sessionId: effectiveSessionId, workspace: workspace?.trim() || undefined, cols: size.cols, rows: size.rows
      }));
      if (created) {
        ensureBuffer(created.id, created.rows);
        setTerminals((prev) => [...prev.filter((item) => item.id !== created.id), created]);
        setActiveId(created.id);
        setRenderVersion((v) => v + 1);
        setTimeout(() => focusInput(), 20);
      }
    } catch (err) {
      setError(errorInfo(err).message || '创建交互式终端失败');
    } finally {
      setCreating(false);
    }
  }, [effectiveSessionId, workspace, measureGrid, ensureBuffer, focusInput]);

  useEffect(() => {
    let alive = true;
    setLoading(true);
    setError('');
    const load = async () => {
      try {
        const list = await apiJson<TerminalInfo[]>(`/api/terminals?sessionId=${encodeURIComponent(effectiveSessionId)}`);
        if (!alive) return;
        const items = Array.isArray(list) ? list : [];
        setTerminals(items);
        if (items.length > 0) {
          const preferred = items.find((item) => item.alive) ?? items[0];
          setActiveId((prev) => (prev && items.some((item) => item.id === prev) ? prev : preferred.id));
          autoSpawnedRef.current = effectiveSessionId;
          return;
        }
        setActiveId(null);
        if (autoSpawnedRef.current !== effectiveSessionId) {
          autoSpawnedRef.current = effectiveSessionId;
          await createTerminal();
        }
      } catch (err) {
        if (alive) setError(errorInfo(err).message || '加载交互式终端列表失败');
      } finally {
        if (alive) setLoading(false);
      }
    };
    void load();
    return () => { alive = false; };
  }, [effectiveSessionId, createTerminal]);

  useEffect(() => {
    if (!activeTermId || typeof EventSource === 'undefined') { setStreamState('idle'); return; }
    let disposed = false;
    const entry = ensureBuffer(activeTermId, activeTerm?.rows ?? DEFAULT_ROWS);
    const source = new EventSource(`/api/terminals/${encodeURIComponent(activeTermId)}/stream?afterSeq=${entry.lastSeq}`);
    setStreamState('live');

    const updateTerm = (patch: Partial<TerminalInfo>) => {
      setTerminals((prev) => prev.map((item) => (item.id === activeTermId ? { ...item, ...patch } : item)));
    };
    const bindJson = <T,>(eventName: string, handler: (payload: T) => void) => {
      source.addEventListener(eventName, (raw) => {
        if (disposed) return;
        try {
          handler(JSON.parse((raw as MessageEvent<string>).data) as T);
        } catch (err) {
          console.debug(`[terminal-sse-${eventName}]`, err);
        }
      });
    };

    bindJson<InitPayload>('init', (payload) => {
      const cache = ensureBuffer(activeTermId, payload.terminal?.rows ?? DEFAULT_ROWS);
      let titleFromReplay: string | null = null;
      for (const chunk of payload.chunks || []) {
        if (chunk.seq <= cache.lastSeq) continue;
        const fedTitle = feedTerminalBuffer(cache.buffer, chunk.data);
        titleFromReplay = fedTitle || extractOscTitle(chunk.data) || titleFromReplay;
        cache.lastSeq = chunk.seq;
      }
      cache.lastSeq = Math.max(cache.lastSeq, payload.lastSeq ?? 0);
      if (payload.terminal) {
        const resolvedTitle = payload.terminal.title || titleFromReplay || '';
        updateTerm(resolvedTitle ? { ...payload.terminal, title: resolvedTitle } : payload.terminal);
      }
      setStreamState('live');
      setRenderVersion((v) => v + 1);
    });
    bindJson<OutputPayload>('output', (payload) => {
      const cache = ensureBuffer(activeTermId);
      if (payload.seq <= cache.lastSeq) return;
      const title = feedTerminalBuffer(cache.buffer, payload.data);
      cache.lastSeq = payload.seq;
      if (title) updateTerm({ title });
      setRenderVersion((v) => v + 1);
    });
    bindJson<TitlePayload>('title', (payload) => { if (payload.title) updateTerm({ title: payload.title }); });
    bindJson<ExitPayload>('exit', (payload) => {
      updateTerm({ alive: false, exitCode: payload.exitCode ?? 0 });
      setStreamState('idle');
      source.close();
    });
    source.onerror = () => { if (!disposed) setStreamState('reconnecting'); };
    return () => { disposed = true; source.close(); };
  }, [activeTermId, ensureBuffer]);

  useEffect(() => {
    const host = viewportRef.current;
    if (!host || !activeTermId || !activeTerm?.alive || typeof ResizeObserver === 'undefined') return;
    const scheduleResize = () => {
      const next = measureGrid();
      if (next.cols === lastSizeRef.current.cols && next.rows === lastSizeRef.current.rows) return;
      lastSizeRef.current = next;
      const cache = buffersRef.current.get(activeTermId);
      if (cache) cache.buffer.viewportRows = next.rows;
      if (resizeTimerRef.current) clearTimeout(resizeTimerRef.current);
      resizeTimerRef.current = setTimeout(() => {
        void apiJson<TerminalInfo>(`/api/terminals/${encodeURIComponent(activeTermId)}/resize`, jsonPost(next))
          .then((updated) => {
            if (updated) {
              setTerminals((prev) => prev.map((t) => (t.id === activeTermId ? { ...t, cols: updated.cols, rows: updated.rows } : t)));
            }
          })
          .catch((err) => { console.debug('[terminal-resize]', err); });
      }, RESIZE_DEBOUNCE_MS);
    };
    const observer = new ResizeObserver(scheduleResize);
    observer.observe(host);
    scheduleResize();
    return () => { observer.disconnect(); if (resizeTimerRef.current) clearTimeout(resizeTimerRef.current); };
  }, [activeTermId, activeTerm?.alive, measureGrid]);

  const flushInputQueue = useCallback(async (termId: string) => {
    if (flushingInputRef.current.has(termId)) return;
    flushingInputRef.current.add(termId);
    try {
      while (true) {
        const queued = pendingInputRef.current.get(termId);
        if (!queued) break;
        pendingInputRef.current.delete(termId);
        await apiJson(`/api/terminals/${encodeURIComponent(termId)}/input`, jsonPost({ data: queued }));
      }
    } catch (err) {
      setError(errorInfo(err).message || '向终端发送输入失败');
    } finally {
      flushingInputRef.current.delete(termId);
      if (pendingInputRef.current.get(termId)) void flushInputQueue(termId);
    }
  }, []);

  const queueInput = useCallback((termId: string, data: string) => {
    if (!data) return;
    stickyBottomRef.current = true;
    pendingInputRef.current.set(termId, (pendingInputRef.current.get(termId) || '') + data);
    void flushInputQueue(termId);
  }, [flushInputQueue]);

  const handleCloseTab = useCallback(async (termId: string) => {
    try {
      await apiJson(`/api/terminals/${encodeURIComponent(termId)}`, { method: 'DELETE' });
    } catch (err) {
      console.debug('[terminal-close]', err);
    }
    buffersRef.current.delete(termId);
    pendingInputRef.current.delete(termId);
    setTerminals((prev) => {
      const next = prev.filter((item) => item.id !== termId);
      setActiveId((cur) => (cur === termId ? (next[0]?.id ?? null) : cur));
      return next;
    });
  }, []);

  const handleClearScreen = useCallback(() => {
    if (!activeTermId) return;
    const cache = buffersRef.current.get(activeTermId);
    if (cache) clearTerminalBuffer(cache.buffer);
    setRenderVersion((v) => v + 1);
    focusInput();
  }, [activeTermId, focusInput]);

  const handleInterrupt = useCallback(() => {
    if (!activeTerm?.alive) return;
    queueInput(activeTerm.id, '\x03');
    focusInput();
  }, [activeTerm, queueInput, focusInput]);

  const handleKeyDown = useCallback((event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (!activeTerm?.alive || event.nativeEvent.isComposing || composingRef.current) return;
    const mapped = mapSpecialKey(event, activeTerm.ptyMode);
    if (mapped !== null) {
      event.preventDefault();
      queueInput(activeTerm.id, mapped);
    }
  }, [activeTerm, queueInput]);

  const handleInputChange = useCallback((event: ChangeEvent<HTMLTextAreaElement>) => {
    const val = event.target.value;
    const nativeComposing = 'isComposing' in event.nativeEvent && Boolean((event.nativeEvent as InputEvent).isComposing);
    if (composingRef.current || nativeComposing) { setComposingText(val); return; }
    event.target.value = '';
    if (activeTerm?.alive && val) queueInput(activeTerm.id, val);
  }, [activeTerm, queueInput]);

  const handleCompositionEnd = useCallback((event: CompositionEvent<HTMLTextAreaElement>) => {
    composingRef.current = false;
    const committed = event.data || event.currentTarget.value;
    event.currentTarget.value = '';
    setComposingText('');
    if (activeTerm?.alive && committed) queueInput(activeTerm.id, committed);
  }, [activeTerm, queueInput]);

  const handlePaste = useCallback((event: ClipboardEvent<HTMLTextAreaElement>) => {
    if (!activeTerm?.alive) return;
    const text = event.clipboardData?.getData('text');
    if (!text) return;
    event.preventDefault();
    queueInput(activeTerm.id, text.replace(/\r?\n/g, activeTerm.ptyMode === 'pty' ? '\r' : '\n'));
  }, [activeTerm, queueInput]);

  const renderedLines = useMemo<RenderedTerminalLine[]>(() => {
    if (!activeTermId) return [];
    const cache = buffersRef.current.get(activeTermId);
    return cache ? renderTerminalLines(cache.buffer) : [];
  }, [activeTermId, renderVersion]);

  const linkedLines = useMemo(() => {
    const ws = workspace?.trim() || undefined;
    const termWs = activeTerm?.workspace?.trim() || undefined;
    return renderedLines.map((line) => {
      const parts: AnsiHighlightedPart[] = line.spans.map((span) => ({
        text: span.text,
        classes: span.classes ? span.classes.split(' ').filter(Boolean) : [],
        match: false
      }));
      return sliceLineWithFileLinks(parts, ws, termWs);
    });
  }, [renderedLines, workspace, activeTerm?.workspace]);

  const handleOpenTerminalFileLink = useCallback(async (link: CommandFileLink) => {
    const targetPath = await resolveWorkspaceFileLinkPath(sessionId, link);
    const main = useStore.getState();
    if (main.ui.ideMode) {
      await useIdeStore.getState().openFile(sessionId, workspace || main.workspace || '', targetPath, {
        line: link.line,
        column: link.column ?? undefined
      });
    } else {
      await main.openPreview(targetPath, link.line);
    }
  }, [sessionId, workspace]);

  useHorizontalWheelScroll(termTabsRef, terminals.length);

  useEffect(() => {
    scrollActiveChildIntoView(termTabsRef.current, '.term-tab-item.is-active');
  }, [activeTermId, terminals.length]);

  useEffect(() => {
    const host = viewportRef.current;
    if (host && stickyBottomRef.current) host.scrollTop = host.scrollHeight;
  }, [renderedLines, activeTermId]);

  return (
    <section className={`term-panel${compact ? ' is-compact' : ''}${focused ? ' is-focused' : ''}`} aria-label="交互式终端">
      <header className="term-header">
        <div ref={termTabsRef} className="term-tabs" role="tablist" aria-label="交互终端标签">
          {terminals.map((term) => {
            const isSelected = term.id === activeTermId;
            const titleText = term.title || shellBaseName(term.shell);
            const tip = `${titleText} · ${term.shell}（${ptyModeLabel(term.ptyMode)}）· ${term.cols}×${term.rows}`;
            return (
              <div
                key={term.id}
                className={`term-tab-item${isSelected ? ' is-active' : ''}`}
                onAuxClick={(event) => {
                  if (event.button === 1) {
                    event.preventDefault();
                    void handleCloseTab(term.id);
                  }
                }}
              >
                <ActionButton
                  role="tab"
                  size="xs"
                  variant="ghost"
                  aria-selected={isSelected}
                  title={tip}
                  className={`term-tab-btn${isSelected ? ' is-active' : ''}`}
                  onClick={() => { setActiveId(term.id); setTimeout(() => focusInput(), 20); }}
                >
                  <span className={`term-status-dot ${term.alive ? 'is-alive' : 'is-exited'}`} aria-hidden="true" />
                  <span className="term-tab-title">{titleText}</span>
                </ActionButton>
                <IconActionButton
                  size="xs"
                  variant="ghost"
                  className="term-tab-close"
                  label={`关闭终端 ${titleText}`}
                  title="关闭终端"
                  icon={<Icon name="close" />}
                  onClick={() => { void handleCloseTab(term.id); }}
                />
              </div>
            );
          })}
        </div>
        <div className="term-actions">
          <ActionButton size="xs" variant="ghost" disabled={creating} icon={<Icon name="plus" />} title="新建交互式终端" onClick={() => { void createTerminal(); }}>
            {compact ? '新建' : '新建终端'}
          </ActionButton>
          <ActionButton size="xs" variant="ghost" disabled={!activeTerm?.alive} icon={<IdeIcon name="stop" />} title="发送 Ctrl+C 中断当前前景命令" onClick={handleInterrupt}>
            Ctrl+C
          </ActionButton>
          <ActionButton size="xs" variant="ghost" disabled={!activeTermId} title="清空终端当前显示缓冲" onClick={handleClearScreen}>
            清屏
          </ActionButton>
        </div>
      </header>

      {error && (
        <div className="term-error-bar" role="alert">
          <span className="term-error-text">{error}</span>
          <ActionButton size="xs" variant="ghost" onClick={() => { void createTerminal(); }}>重试</ActionButton>
        </div>
      )}

      {!activeTerm ? (
        <div className="term-empty-wrap">
          <EmptyState
            icon={<IdeIcon name="terminal" />}
            title={loading || creating ? '正在启动交互式终端…' : '暂无活动终端'}
            description="点击「新建终端」启动跨平台交互式 Shell，支持动态 OSC 标题与中文 IME 输入。"
            action={
              <ActionButton size="xs" variant="primary" disabled={creating} icon={<Icon name="plus" />} onClick={() => { void createTerminal(); }}>
                新建终端
              </ActionButton>
            }
          />
        </div>
      ) : (
        <div
          ref={viewportRef}
          className="term-viewport"
          onClick={() => { if (typeof window === 'undefined' || !window.getSelection()?.toString()) focusInput(); }}
          onScroll={() => {
            const host = viewportRef.current;
            if (host) stickyBottomRef.current = host.scrollHeight - host.scrollTop - host.clientHeight <= SCROLL_STICKY_PX;
          }}
        >
          <span ref={measureRef} className="term-measure-cell" aria-hidden="true">W</span>
          <textarea
            ref={inputRef}
            className="term-ime-input"
            aria-label="终端键盘与中文输入"
            autoCapitalize="off"
            autoComplete="off"
            autoCorrect="off"
            spellCheck={false}
            disabled={!activeTerm.alive}
            onFocus={() => setFocused(true)}
            onBlur={() => setFocused(false)}
            onKeyDown={handleKeyDown}
            onChange={handleInputChange}
            onCompositionStart={() => { composingRef.current = true; setComposingText(''); }}
            onCompositionUpdate={(e) => setComposingText(e.data || e.currentTarget.value)}
            onCompositionEnd={handleCompositionEnd}
            onPaste={handlePaste}
          />
          <div className="term-screen" role="log" aria-live="off">
            {linkedLines.map((chunks, lineIdx) => {
              const isLast = lineIdx === linkedLines.length - 1;
              return (
                <div key={lineIdx} className="term-line">
                  {chunks.map((chunk, chunkIdx) => {
                    const content = chunk.parts.map((part, pIdx) => {
                      const cls = part.classes.join(' ');
                      return cls ? <span key={pIdx} className={cls}>{part.text}</span> : <Fragment key={pIdx}>{part.text}</Fragment>;
                    });
                    if (chunk.link) {
                      const link = chunk.link;
                      return (
                        <ActionButton
                          key={chunkIdx}
                          size="xs"
                          variant="ghost"
                          className="term-file-link"
                          title={`点击跳转到 ${link.path}:${link.line}`}
                          onClick={(event) => {
                            event.stopPropagation();
                            void handleOpenTerminalFileLink(link);
                          }}
                        >
                          {content}
                        </ActionButton>
                      );
                    }
                    return <Fragment key={chunkIdx}>{content}</Fragment>;
                  })}
                  {isLast && activeTerm.alive && <span className={`term-cursor${focused ? ' is-focused' : ''}`} aria-hidden="true" />}
                </div>
              );
            })}
          </div>
        </div>
      )}

      {composingText && (
        <div className="term-ime-bar" aria-live="polite">
          <span className="term-ime-label">IME</span>
          <span className="term-ime-text">{composingText}</span>
        </div>
      )}

      {activeTerm && (
        <footer className="term-footer">
          <div className="term-footer-left">
            <StatusPill tone={activeTerm.alive ? 'ok' : (activeTerm.exitCode ? 'danger' : 'neutral')} size="sm" mono>
              {activeTerm.alive ? ptyModeLabel(activeTerm.ptyMode) : `已退出 (${activeTerm.exitCode ?? 0})`}
            </StatusPill>
            {streamState === 'reconnecting' && activeTerm.alive && <StatusPill tone="warn" size="sm">重连中…</StatusPill>}
          </div>
          <div className="term-footer-right">
            <span className="term-meta-mono">{activeTerm.cols}×{activeTerm.rows}</span>
            {!compact && <span className="term-meta-hint">{focused ? '已聚焦，可直接键入' : '点击终端区域开始输入'}</span>}
          </div>
        </footer>
      )}
    </section>
  );
}
