import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { isModalBlockingShortcuts } from '../../lib/interaction.js';
import {
  ideApi,
  type OutlineSymbol,
  type ReferenceHit,
  type SearchEverywhereItem,
  type SearchEverywhereResponse,
  type SearchEverywhereScope
} from '../../lib/ide/ide-api.js';
import {
  createDoubleShiftTracker,
  formatIdeShortcut,
  getIdeShortcutBindings,
  matchIdeShortcut,
  type DoubleShiftTracker,
  type IdeKeyEventLike,
  type IdeShortcutAction,
  type IdeShortcutBinding
} from '../../lib/ide/ide-keymap.js';
import { useIdeStore, type IdeSearchModalKind } from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeFileIcon, IdeIcon, IdeRunKindIcon, IdeSymbolBadge } from './IdeIcons.js';
import './ide.css';

type EverywhereTab = 'all' | 'files' | 'symbols' | 'actions';

interface IdeSearchEverywhereProps {
  sessionId: string | null;
  workspace: string;
  onToggleIdeMode?: () => void;
}

interface ModalEntry {
  id: string;
  kind: 'file' | 'symbol' | 'action' | 'run' | 'reference';
  title: string;
  subtitle: string;
  badge?: string;
  symbolKind?: string;
  runKind?: string;
  shortcut?: string;
  line?: number;
  column?: number;
  depth?: number;
  path?: string;
  dirty?: boolean;
  open?: boolean;
  configId?: string;
  actionId?: string;
}

const EVERYWHERE_TABS: Array<{ id: EverywhereTab; label: string }> = [
  { id: 'all', label: '全部' },
  { id: 'files', label: '文件' },
  { id: 'symbols', label: '符号' },
  { id: 'actions', label: '运行与操作' }
];

const TRAILING_LINE_COL_RE = /^(.*?):(\d+)(?::(\d+))?$/;

export function parseSearchQueryTarget(raw: string): { term: string; line?: number; column?: number } {
  const trimmed = String(raw || '').trim();
  if (!trimmed) return { term: '' };
  const match = TRAILING_LINE_COL_RE.exec(trimmed);
  if (match && match[1].trim().length > 0) {
    return {
      term: match[1].trim(),
      line: Math.max(1, Number(match[2])),
      column: match[3] ? Math.max(1, Number(match[3])) : undefined
    };
  }
  return { term: trimmed };
}

export function flattenOutlineSymbols(
  symbols: readonly OutlineSymbol[],
  depth = 0
): Array<{ symbol: OutlineSymbol; depth: number }> {
  const out: Array<{ symbol: OutlineSymbol; depth: number }> = [];
  for (const sym of symbols) {
    out.push({ symbol: sym, depth });
    if (sym.children?.length) {
      out.push(...flattenOutlineSymbols(sym.children, depth + 1));
    }
  }
  return out;
}

function matchesTerm(term: string, ...fields: Array<string | undefined>): boolean {
  if (!term) return true;
  const lower = term.toLowerCase();
  return fields.some((field) => Boolean(field && field.toLowerCase().includes(lower)));
}

/** 挂载全局 JetBrains IDEA Double Shift 与完整跨平台 IDEA 快捷键监听器。 */
export function useIdeGlobalShortcuts(options: {
  enabled: boolean;
  sessionId: string | null;
  workspace?: string;
  onToggleIdeMode?: () => void;
}): void {
  const { enabled, sessionId, workspace = '', onToggleIdeMode } = options;
  useEffect(() => {
    if (!enabled || typeof window === 'undefined') return;
    const tracker: DoubleShiftTracker = createDoubleShiftTracker(380);

    const handleAction = (action: IdeShortcutAction) => {
      const ide = useIdeStore.getState();
      if (action === 'search-everywhere') { ide.setSearchModal('everywhere'); return; }
      if (action === 'find-in-files') { ide.setSearchModal('find-in-files'); return; }
      if (action === 'recent-files') { ide.setSearchModal('recent'); return; }
      if (action === 'file-structure') { ide.setSearchModal('outline'); return; }
      if (action === 'goto-line') { if (ide.activeTabPath) ide.setSearchModal('goto-line'); return; }
      if (action === 'navigate-back') { void ide.navigateBack(sessionId, workspace); return; }
      if (action === 'navigate-forward') { void ide.navigateForward(sessionId, workspace); return; }
      if (action === 'close-tab') { if (ide.activeTabPath) ide.closeTab(ide.activeTabPath); return; }
      if (action === 'run-current') { ide.triggerRunCommand('run'); return; }
      if (action === 'debug-current') { ide.triggerRunCommand('debug'); return; }
      if (action === 'stop-current') { ide.triggerRunCommand('stop'); return; }
      if (action === 'toggle-ide-mode') { onToggleIdeMode?.(); return; }
      if (!sessionId) return;
      if (action === 'debug-resume') { void ide.controlDebugSession(sessionId, 'resume'); return; }
      if (action === 'debug-step-over') { void ide.controlDebugSession(sessionId, 'step-over'); return; }
      if (action === 'debug-step-into') { void ide.controlDebugSession(sessionId, 'step-into'); return; }
      if (action === 'debug-step-out') { void ide.controlDebugSession(sessionId, 'step-out'); return; }
      if (action === 'debug-evaluate') { ide.setBottomDock(true, 'debug'); }
    };

    const onKeyDown = (event: KeyboardEvent) => {
      const keyEvent: IdeKeyEventLike = event;
      tracker.onKeyDown(keyEvent);
      const ide = useIdeStore.getState();
      if (ide.searchModal || isModalBlockingShortcuts()) return;
      const action = matchIdeShortcut(keyEvent, 'jetbrains');
      if (!action) return;
      if (['go-to-definition', 'find-references', 'toggle-breakpoint'].includes(action)) return;
      if (action.startsWith('debug-') && action !== 'debug-current' && !ide.activeDebugId) return;
      event.preventDefault();
      handleAction(action);
    };

    const onKeyUp = (event: KeyboardEvent) => {
      if (tracker.onKeyUp(event)) {
        if (!isModalBlockingShortcuts() || useIdeStore.getState().searchModal === 'everywhere') {
          useIdeStore.getState().setSearchModal('everywhere');
        }
      }
    };

    const onBlur = () => tracker.reset();
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    window.addEventListener('blur', onBlur);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('keyup', onKeyUp);
      window.removeEventListener('blur', onBlur);
    };
  }, [enabled, sessionId, workspace, onToggleIdeMode]);
}

function toApiScope(tab: EverywhereTab): SearchEverywhereScope {
  if (tab === 'files') return 'files';
  if (tab === 'symbols') return 'symbols';
  return 'all';
}

function emptyModalText(mode: IdeSearchModalKind): string {
  if (mode === 'references') return '未找到引用结果';
  if (mode === 'outline') return '当前文件暂无可展示的符号结构';
  return '未找到匹配项';
}

function modalHeaderInfo(mode: IdeSearchModalKind, activeTitle: string, refSymbol: string) {
  if (mode === 'recent') return { title: '最近文件', placeholder: '输入文件名筛选最近打开的文件…' };
  if (mode === 'outline') return { title: `文件结构大纲 · ${activeTitle || '未打开文件'}`, placeholder: '筛选类、方法、函数或变量…' };
  if (mode === 'references') return { title: `所有引用 · ${refSymbol || '当前符号'}`, placeholder: '筛选引用路径或代码行…' };
  return { title: '万能搜索 (Search Everywhere)', placeholder: '搜索文件、符号、运行配置，支持 Foo.java:42 直跳行号…' };
}

export function IdeSearchEverywhere({ sessionId, workspace, onToggleIdeMode }: IdeSearchEverywhereProps) {
  const modal = useIdeStore((s) => s.searchModal);
  const tabs = useIdeStore((s) => s.tabs);
  const activeTabPath = useIdeStore((s) => s.activeTabPath);
  const recentFiles = useIdeStore((s) => s.recentFiles);
  const runConfigs = useIdeStore((s) => s.runConfigs);
  const outlineByFile = useIdeStore((s) => s.outlineByFile);
  const referencesResult = useIdeStore((s) => s.referencesResult);

  const [scopeTab, setScopeTab] = useState<EverywhereTab>('all');
  const [query, setQuery] = useState('');
  const [activeIndex, setActiveIndex] = useState(0);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [remoteResult, setRemoteResult] = useState<SearchEverywhereResponse | null>(null);

  const inputRef = useRef<HTMLInputElement | null>(null);
  const listRef = useRef<HTMLDivElement | null>(null);
  const previousFocusRef = useRef<HTMLElement | null>(null);
  const requestSeq = useRef(0);

  const close = useCallback(() => {
    useIdeStore.getState().setSearchModal(null);
    const prev = previousFocusRef.current;
    previousFocusRef.current = null;
    if (prev && prev.isConnected && typeof prev.focus === 'function') {
      requestAnimationFrame(() => prev.focus());
    }
  }, []);

  // 打开弹窗时记录焦点、重置输入并自动聚焦
  useEffect(() => {
    if (!modal) return;
    if (typeof document !== 'undefined' && document.activeElement instanceof HTMLElement) {
      previousFocusRef.current = document.activeElement;
    }
    setQuery('');
    setActiveIndex(0);
    setError('');
    if (modal === 'everywhere') setScopeTab('all');
    const raf = typeof requestAnimationFrame === 'function'
      ? requestAnimationFrame(() => inputRef.current?.focus())
      : 0;
    return () => { if (raf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(raf); };
  }, [modal]);

  const parsedQuery = useMemo(() => parseSearchQueryTarget(query), [query]);

  // 大纲模式按需拉取当前文件符号
  useEffect(() => {
    if (modal !== 'outline' || !sessionId || !activeTabPath) return;
    const seq = ++requestSeq.current;
    setLoading(true);
    setError('');
    void useIdeStore.getState().loadOutline(sessionId, activeTabPath)
      .then(() => { if (requestSeq.current === seq) setLoading(false); })
      .catch((err) => {
        if (requestSeq.current !== seq) return;
        setLoading(false);
        setError(errorInfo(err).message || '加载文件结构大纲失败');
      });
  }, [modal, sessionId, activeTabPath]);

  // 万能搜索远程防抖请求（带 AbortController 与序号防竞态）
  useEffect(() => {
    if (modal !== 'everywhere' || !sessionId || scopeTab === 'actions') {
      setRemoteResult(null);
      setLoading(false);
      return;
    }
    const term = parsedQuery.term;
    if (!term) {
      setRemoteResult(null);
      setLoading(false);
      setError('');
      return;
    }
    const controller = new AbortController();
    const seq = ++requestSeq.current;
    const apiScope = toApiScope(scopeTab);
    setLoading(true);
    setError('');
    const timer = setTimeout(() => {
      void ideApi.searchEverywhere(sessionId, term, apiScope, 40, controller.signal)
        .then((res) => {
          if (requestSeq.current !== seq) return;
          setRemoteResult(res);
          setLoading(false);
        })
        .catch((err) => {
          if (controller.signal.aborted || requestSeq.current !== seq) return;
          setLoading(false);
          setError(errorInfo(err).message || '搜索失败，请稍后重试');
        });
    }, 140);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [modal, sessionId, scopeTab, parsedQuery.term]);

  const builtInActions = useMemo<ModalEntry[]>(() => {
    const bindings: IdeShortcutBinding[] = getIdeShortcutBindings('jetbrains');
    const shortcutOf = (act: IdeShortcutAction) => bindings.find((b) => b.action === act)?.shortcut;
    return [
      { id: 'act:find-in-files', kind: 'action', title: '全局代码搜索 (Find in Files)', subtitle: '按关键词、全词、正则与文件掩码跨工作区检索代码', badge: '搜索', shortcut: shortcutOf('find-in-files'), actionId: 'find-in-files' },
      { id: 'act:goto-line', kind: 'action', title: '跳转到指定行:列 (Go to Line)', subtitle: '快速定位当前编辑器中的目标行与列', badge: '导航', shortcut: shortcutOf('goto-line'), actionId: 'goto-line' },
      { id: 'act:diagnostics', kind: 'action', title: '刷新项目代码诊断', subtitle: '运行静态检查并同步红黄波浪线与问题面板', badge: '操作', actionId: 'diagnostics' },
      { id: 'act:diff-split', kind: 'action', title: '切换并排 Diff 对比视图', subtitle: '以双栏 MergeView 对比修改前后代码', badge: '视图', actionId: 'diff-split' },
      { id: 'act:diff-inline', kind: 'action', title: '切换行内 Diff 对比视图', subtitle: '在当前编辑器内嵌展示增删变更块', badge: '视图', actionId: 'diff-inline' },
      { id: 'act:outline', kind: 'action', title: '查看当前文件大纲', subtitle: '快速跳转到类、函数与方法定义', badge: '导航', shortcut: shortcutOf('file-structure'), actionId: 'outline' },
      { id: 'act:recent', kind: 'action', title: '查看最近打开的文件', subtitle: '快速在最近编辑的文件间切换', badge: '导航', shortcut: shortcutOf('recent-files'), actionId: 'recent' },
      { id: 'act:dock', kind: 'action', title: '切换底部运行/调试面板', subtitle: '展开或收起 Run / Debug / Problems / Stacktrace', badge: '面板', actionId: 'toggle-dock' },
      ...(onToggleIdeMode ? [{ id: 'act:ide-mode', kind: 'action' as const, title: '切换 IDE 工作台模式', subtitle: '在对话视图与 IDE 工作台之间切换', badge: '视图', shortcut: shortcutOf('toggle-ide-mode'), actionId: 'toggle-ide-mode' }] : [])
    ];
  }, [onToggleIdeMode]);

  const entries = useMemo<ModalEntry[]>(() => {
    if (!modal) return [];
    const term = parsedQuery.term;
    const openMap = new Map(tabs.map((t) => [t.path, t]));

    if (modal === 'recent') {
      const merged = [...new Set([...tabs.map((t) => t.path), ...recentFiles])];
      return merged
        .filter((p) => matchesTerm(term, p))
        .map((p) => {
          const tab = openMap.get(p);
          return {
            id: `recent:${p}`, kind: 'file', title: p.split('/').pop() || p, subtitle: p,
            path: p, dirty: Boolean(tab?.dirty), open: Boolean(tab), line: parsedQuery.line, column: parsedQuery.column
          };
        });
    }

    if (modal === 'outline') {
      const flat = flattenOutlineSymbols(activeTabPath ? (outlineByFile[activeTabPath] ?? []) : []);
      return flat
        .filter(({ symbol }) => matchesTerm(term, symbol.name, symbol.kind, symbol.signature))
        .map(({ symbol, depth }, idx) => ({
          id: `outline:${symbol.name}:${symbol.line}:${idx}`, kind: 'symbol', title: symbol.name,
          subtitle: symbol.signature || `第 ${symbol.line} 行`, badge: symbol.kind, symbolKind: symbol.kind,
          line: symbol.line, column: symbol.column, depth, path: activeTabPath ?? undefined
        }));
    }

    if (modal === 'references') {
      const hits: ReferenceHit[] = referencesResult?.items ?? [];
      return hits
        .filter((h) => matchesTerm(term, h.path, h.preview, String(h.line)))
        .map((h, idx) => ({
          id: `ref:${h.path}:${h.line}:${idx}`, kind: 'reference',
          title: `${h.path}:${h.line}`, subtitle: h.preview || `第 ${h.line} 行`,
          badge: `L${h.line}`, path: h.path, line: h.line, column: h.column
        }));
    }

    // Everywhere 模式
    const list: ModalEntry[] = [];
    const includeRemote = scopeTab !== 'actions';
    if (includeRemote) {
      const remoteItems: SearchEverywhereItem[] = remoteResult?.items ?? [];
      if (term && remoteItems.length > 0) {
        for (const item of remoteItems) {
          list.push({
            id: `remote:${item.kind}:${item.path}:${item.name}:${item.line ?? 0}`,
            kind: item.kind,
            title: item.name,
            subtitle: item.detail ? `${item.path} · ${item.detail}` : item.path,
            badge: item.kind === 'symbol' ? (item.symbolKind || '符号') : '文件',
            symbolKind: item.symbolKind,
            path: item.path,
            line: parsedQuery.line ?? item.line,
            column: parsedQuery.column ?? item.column,
            configId: item.configId,
            actionId: item.actionId
          });
        }
      } else if (scopeTab !== 'symbols') {
        const localFiles = [...new Set([...tabs.map((t) => t.path), ...recentFiles])]
          .filter((p) => matchesTerm(term, p))
          .slice(0, 12);
        for (const p of localFiles) {
          const tab = openMap.get(p);
          list.push({
            id: `local:${p}`, kind: 'file', title: p.split('/').pop() || p, subtitle: p,
            badge: tab ? '已打开' : '最近', path: p, dirty: Boolean(tab?.dirty), open: Boolean(tab),
            line: parsedQuery.line, column: parsedQuery.column
          });
        }
      }
    }

    if (scopeTab === 'all' || scopeTab === 'actions') {
      for (const cfg of runConfigs) {
        if (!matchesTerm(term, cfg.name, cfg.command, cfg.kind)) continue;
        list.push({
          id: `run:${cfg.id}`, kind: 'run', title: `运行 ${cfg.name}`,
          subtitle: cfg.command || cfg.mainClass || cfg.kind, badge: '运行', runKind: cfg.kind, configId: cfg.id
        });
      }
      for (const act of builtInActions) {
        if (matchesTerm(term, act.title, act.subtitle, act.badge)) list.push(act);
      }
    }
    return list;
  }, [modal, parsedQuery, tabs, recentFiles, activeTabPath, outlineByFile, referencesResult, scopeTab, remoteResult, runConfigs, builtInActions]);

  useEffect(() => {
    setActiveIndex(0);
  }, [entries.length, scopeTab, modal]);

  useEffect(() => {
    if (!modal) return;
    const activeEl = listRef.current?.querySelector<HTMLElement>('[aria-selected="true"]');
    activeEl?.scrollIntoView?.({ block: 'nearest' });
  }, [activeIndex, modal]);

  const executeEntry = useCallback(async (entry: ModalEntry) => {
    const ide = useIdeStore.getState();
    if (entry.kind === 'run' && entry.configId && sessionId) {
      close();
      await ide.startRunConfig(sessionId, entry.configId, { mode: 'run' });
      return;
    }
    if (entry.kind === 'action' && entry.actionId) {
      if (entry.actionId === 'outline') { ide.setSearchModal('outline'); return; }
      if (entry.actionId === 'recent') { ide.setSearchModal('recent'); return; }
      if (entry.actionId === 'find-in-files') { ide.setSearchModal('find-in-files'); return; }
      if (entry.actionId === 'goto-line') { ide.setSearchModal('goto-line'); return; }
      close();
      if (entry.actionId === 'diagnostics' && sessionId) {
        ide.setBottomDock(true, 'problems');
        await ide.loadDiagnostics(sessionId);
      } else if (entry.actionId === 'diff-split' && ide.activeTabPath) {
        ide.setTabDiffMode(ide.activeTabPath, 'split');
      } else if (entry.actionId === 'diff-inline' && ide.activeTabPath) {
        ide.setTabDiffMode(ide.activeTabPath, 'inline');
      } else if (entry.actionId === 'toggle-dock') {
        ide.setBottomDock(!ide.bottomDockOpen);
      } else if (entry.actionId === 'toggle-ide-mode') {
        onToggleIdeMode?.();
      }
      return;
    }
    if (entry.path) {
      const targetPath = normalizePath(entry.path);
      close();
      await ide.openFile(sessionId, workspace, targetPath, { line: entry.line, column: entry.column });
    }
  }, [sessionId, workspace, close, onToggleIdeMode]);

  if (!modal || modal === 'find-in-files' || modal === 'goto-line') return null;

  const activeTabTitle = tabs.find((t) => t.path === activeTabPath)?.title ?? '';
  const header = modalHeaderInfo(modal, activeTabTitle, referencesResult?.symbol ?? '');
  const safeIndex = entries.length > 0 ? Math.min(activeIndex, entries.length - 1) : -1;

  const handleKeyDown = (event: React.KeyboardEvent) => {
    if (isImeComposing(event)) return;
    if (event.key === 'Escape') {
      event.preventDefault();
      close();
      return;
    }
    if (event.key === 'Tab' && modal === 'everywhere' && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault();
      const idx = EVERYWHERE_TABS.findIndex((t) => t.id === scopeTab);
      const nextIdx = event.shiftKey
        ? (idx - 1 + EVERYWHERE_TABS.length) % EVERYWHERE_TABS.length
        : (idx + 1) % EVERYWHERE_TABS.length;
      setScopeTab(EVERYWHERE_TABS[nextIdx].id);
      return;
    }
    if (event.key === 'ArrowDown' && entries.length > 0) {
      event.preventDefault();
      setActiveIndex((prev) => (prev + 1) % entries.length);
      return;
    }
    if (event.key === 'ArrowUp' && entries.length > 0) {
      event.preventDefault();
      setActiveIndex((prev) => (prev - 1 + entries.length) % entries.length);
      return;
    }
    if (event.key === 'Enter' && safeIndex >= 0) {
      event.preventDefault();
      void executeEntry(entries[safeIndex]);
    }
  };

  return (
    <div
      className="ide-se-backdrop"
      role="presentation"
      onMouseDown={(event) => { if (event.target === event.currentTarget) close(); }}
    >
      <div
        className="ide-se-dialog"
        role="dialog"
        aria-modal="true"
        aria-label={header.title}
        onKeyDown={handleKeyDown}
      >
        <div className="ide-se-header">
          <div className="ide-se-title-row">
            <span className="ide-se-title">{header.title}</span>
            <div className="ide-se-header-meta">
              {modal === 'everywhere' && (
                <span className="ide-se-hint">Tab 切换分类 · {formatIdeShortcut('search-everywhere', 'jetbrains')}</span>
              )}
              <IconActionButton size="xs" variant="ghost" label="关闭弹窗" icon={<Icon name="close" />} onClick={close} />
            </div>
          </div>

          {modal === 'everywhere' && (
            <div className="ide-se-tabs" role="tablist" aria-label="搜索分类">
              {EVERYWHERE_TABS.map((tab) => {
                const selected = scopeTab === tab.id;
                return (
                  <ActionButton
                    key={tab.id}
                    role="tab"
                    size="xs"
                    variant="ghost"
                    aria-selected={selected}
                    className={`ide-se-tab ${selected ? 'is-active' : ''}`}
                    onClick={() => setScopeTab(tab.id)}
                  >
                    {tab.label}
                  </ActionButton>
                );
              })}
            </div>
          )}

          <div className="ide-se-input-wrap">
            <Icon name="search" className="ide-se-input-icon" />
            <input
              ref={inputRef}
              type="text"
              className="ide-se-input"
              value={query}
              placeholder={header.placeholder}
              aria-label={header.title}
              onChange={(e) => setQuery(e.target.value)}
            />
            {parsedQuery.line != null && (
              <StatusPill tone="info" mono size="sm">:{parsedQuery.line}{parsedQuery.column ? `:${parsedQuery.column}` : ''}</StatusPill>
            )}
          </div>
        </div>

        <div ref={listRef} className="ide-se-list" role="listbox" aria-label="搜索结果">
          {loading && <div className="ide-se-empty">正在检索…</div>}
          {!loading && error && <div className="ide-se-empty is-error">{error}</div>}
          {!loading && !error && entries.length === 0 && (
            <div className="ide-se-empty">{emptyModalText(modal)}</div>
          )}
          {!loading && entries.map((entry, idx) => {
            const isSelected = idx === safeIndex;
            const indentPx = entry.depth ? Math.min(entry.depth, 5) * 14 : 0;
            return (
              <ActionButton
                key={entry.id}
                role="option"
                variant="ghost"
                size="sm"
                aria-selected={isSelected}
                className={`ide-se-item ${isSelected ? 'is-active' : ''}`}
                style={indentPx ? { paddingLeft: `${12 + indentPx}px` } : undefined}
                onMouseEnter={() => setActiveIndex(idx)}
                onClick={() => { void executeEntry(entry); }}
              >
                <span className="ide-se-item-main">
                  <span className="ide-se-item-icon">
                    {(entry.kind === 'file' || entry.kind === 'reference') && (
                      <IdeFileIcon name={entry.path?.split('/').pop() || entry.title} />
                    )}
                    {entry.kind === 'symbol' && <IdeSymbolBadge kind={entry.symbolKind || entry.badge || 'symbol'} />}
                    {entry.kind === 'run' && <IdeRunKindIcon kind={entry.runKind || 'shell'} />}
                    {entry.kind === 'action' && <IdeIcon name={entry.actionId === 'find-in-files' ? 'find-in-files' : 'sparkle'} colored />}
                  </span>
                  <span className="ide-se-item-text">
                    <span className="ide-se-item-title">
                      {entry.title}
                      {entry.dirty && <span className="ide-tab-dirty" aria-label="未保存修改" />}
                    </span>
                    <span className="ide-se-item-sub">{entry.subtitle}</span>
                  </span>
                </span>
                <span className="ide-se-item-meta">
                  {entry.badge && <StatusPill tone="neutral" mono size="sm">{entry.badge}</StatusPill>}
                  {entry.shortcut && <kbd className="ide-kbd">{entry.shortcut}</kbd>}
                </span>
              </ActionButton>
            );
          })}
        </div>

        <footer className="ide-se-footer">
          <span>↑↓ 选择 · Enter 打开 · Esc 关闭</span>
          <span>共 {entries.length} 项</span>
        </footer>
      </div>
    </div>
  );
}
