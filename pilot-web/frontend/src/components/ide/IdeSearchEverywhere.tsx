import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api.js';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { isModalBlockingShortcuts } from '../../lib/interaction.js';
import {
  ideApi, type DefinitionLocation, type ReferenceHit, type SearchEverywhereItem,
  type SearchEverywhereResponse, type SearchEverywhereScope
} from '../../lib/ide/ide-api.js';
import {
  flattenOutlineSymbols, fuzzyMatchFilePath, parseQuickOpenQuery, parseSearchQueryTarget, type QuickOpenPrefix
} from '../../lib/ide/ide-persistence.js';
import {
  createDoubleShiftTracker, formatIdeShortcut, formatShortcutSpec, getIdeShortcutBindings,
  isMacPlatform, matchIdeGlobalShortcut,
  type DoubleShiftTracker, type IdeKeyEventLike, type IdeShortcutAction, type IdeShortcutBinding
} from '../../lib/ide/ide-keymap.js';
import { useIdeStore, type IdeSearchModalKind } from '../../lib/ide/ide-store.js';
import { isIdeTextTab } from '../../lib/ide/ide-store-runtime.js';
import { Icon } from '../Icon.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeFileIcon, IdeIcon, IdeRunKindIcon, IdeSymbolBadge } from './IdeIcons.js';
import { resolveRunDebugKind, type ExtendedRunConfig } from './ide-helpers.js';
import { extractSingleLineSelection } from './ide-tree-helpers.js';
import './ide.css';

export { flattenOutlineSymbols, fuzzyMatchFilePath, parseQuickOpenQuery, parseSearchQueryTarget };
export type { QuickOpenPrefix };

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
  runMode?: 'run' | 'debug';
  actionId?: string;
}

const EVERYWHERE_TABS: Array<{ id: EverywhereTab; label: string }> = [
  { id: 'all', label: '全部' }, { id: 'files', label: '文件' },
  { id: 'symbols', label: '符号' }, { id: 'actions', label: '运行与操作' }
];

function matchesTerm(term: string, ...fields: Array<string | undefined>): boolean {
  if (!term) return true;
  const lower = term.toLowerCase();
  return fields.some((field) => Boolean(field && field.toLowerCase().includes(lower)));
}

/** 挂载全局跨平台 IDE 快捷键监听器（兼容 Double Shift 与 Mod+P / Mod+Shift+O / Mod+Shift+T）。 */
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
      if (action === 'find-in-files') {
        const sel = typeof window !== 'undefined' ? extractSingleLineSelection(window.getSelection()?.toString()) : null;
        ide.openFindInFiles(sel ? { query: sel } : undefined);
        return;
      }
      if (action === 'recent-files') { ide.setSearchModal('recent'); return; }
      if (action === 'file-structure') { ide.setSearchModal('outline'); return; }
      if (action === 'goto-line') { if (ide.activeTabPath) ide.setSearchModal('goto-line'); return; }
      if (action === 'navigate-back') { void ide.navigateBack(sessionId, workspace); return; }
      if (action === 'navigate-forward') { void ide.navigateForward(sessionId, workspace); return; }
      if (action === 'reopen-closed-tab') { void ide.reopenLastClosedTab(sessionId, workspace); return; }
      if (action === 'close-tab') {
        if (ide.activeTabPath && !ide.closeTab(ide.activeTabPath)) {
          ide.setNotice({ tone: 'warn', text: '当前文件有未保存修改，请先保存或在标签栏确认关闭' });
        }
        return;
      }
      if (action === 'run-current') { ide.triggerRunCommand('run'); return; }
      if (action === 'debug-current') { ide.triggerRunCommand('debug'); return; }
      if (action === 'stop-current') { ide.triggerRunCommand('stop'); return; }
      if (action === 'toggle-breakpoint') { ide.toggleCurrentLineBreakpoint(sessionId); return; }
      if (action === 'toggle-doc-render') { ide.setRenderDocComments(!ide.renderDocComments); return; }
      if (action === 'toggle-ide-mode') { onToggleIdeMode?.(); return; }
      if (!sessionId) return;
      if (action === 'debug-resume') { void ide.controlDebugSession(sessionId, 'resume'); return; }
      if (action === 'debug-step-over') { void ide.controlDebugSession(sessionId, 'step-over'); return; }
      if (action === 'debug-step-into') { void ide.controlDebugSession(sessionId, 'step-into'); return; }
      if (action === 'debug-step-out') { void ide.controlDebugSession(sessionId, 'step-out'); return; }
      if (action === 'debug-evaluate') ide.setBottomDock(true, 'debug');
    };

    const onKeyDown = (event: KeyboardEvent) => {
      if (isImeComposing(event)) { tracker.reset(); return; }
      const keyEvent: IdeKeyEventLike = event;
      tracker.onKeyDown(keyEvent);
      // IDE 模式下全局拦截 Mod+S，确保焦点位于文件树/标签栏/预览/终端时也能可靠保存且不弹出浏览器保存网页对话框
      const modPressed = isMacPlatform() ? (event.metaKey && !event.ctrlKey) : (event.ctrlKey && !event.metaKey);
      if (modPressed && !event.shiftKey && !event.altKey && !event.getModifierState?.('AltGraph')
        && (event.code === 'KeyS' || event.key.toLowerCase() === 's')) {
        if (event.defaultPrevented) return;
        event.preventDefault();
        if (!event.repeat) {
          const ide = useIdeStore.getState();
          if (ide.activeTabPath) void ide.saveActiveTab(sessionId, workspace, ide.activeTabPath);
        }
        return;
      }
      if (event.defaultPrevented) return;
      const state = useIdeStore.getState();
      const activeTab = state.tabs.find((t) => t.path === state.activeTabPath) ?? state.tabs[0] ?? null;
      const action = matchIdeGlobalShortcut(keyEvent, {
        keymap: state.keymap,
        searchModal: state.searchModal,
        activeDebugId: state.activeDebugId,
        hasActiveTextTab: isIdeTextTab(activeTab),
        modalBlocking: isModalBlockingShortcuts()
      });
      if (!action || (action === 'toggle-breakpoint' && event.repeat)) return;
      event.preventDefault();
      handleAction(action);
    };

    const onKeyUp = (event: KeyboardEvent) => {
      if (isImeComposing(event)) { tracker.reset(); return; }
      if (tracker.onKeyUp(event)) {
        if (!isModalBlockingShortcuts() || useIdeStore.getState().searchModal === 'everywhere') {
          useIdeStore.getState().setSearchModal('everywhere');
        }
      }
    };

    const onBlur = () => tracker.reset();
    window.addEventListener('keydown', onKeyDown); window.addEventListener('keyup', onKeyUp); window.addEventListener('blur', onBlur);
    return () => { window.removeEventListener('keydown', onKeyDown); window.removeEventListener('keyup', onKeyUp); window.removeEventListener('blur', onBlur); };
  }, [enabled, sessionId, workspace, onToggleIdeMode]);
}

function toApiScope(tab: EverywhereTab): SearchEverywhereScope {
  if (tab === 'files' || tab === 'symbols') return tab;
  return 'all';
}

function emptyModalText(mode: IdeSearchModalKind, prefix: QuickOpenPrefix): string {
  if (mode === 'references') return '未找到引用结果';
  if (mode === 'definitions') return '未找到定义结果';
  if (mode === 'outline' || (mode === 'everywhere' && prefix === 'symbol')) return '当前文件暂无可展示的符号结构';
  if (mode === 'everywhere' && prefix === 'goto') return '请输入有效行号，如 :42 或 :42:8';
  return '未找到匹配项';
}

function modalHeaderInfo(mode: IdeSearchModalKind, activeTitle: string, refSymbol: string, defSymbol: string) {
  if (mode === 'recent') return { title: '最近文件', placeholder: '输入文件名筛选最近打开的文件…' };
  if (mode === 'outline') return { title: `文件结构大纲 · ${activeTitle || '未打开文件'}`, placeholder: '筛选类、方法、函数或变量…' };
  if (mode === 'references') return { title: `所有引用 · ${refSymbol || '当前符号'}`, placeholder: '筛选引用路径或代码行…' };
  if (mode === 'definitions') return { title: `所有定义 · ${defSymbol || '当前符号'}`, placeholder: '选择要跳转的定义位置…' };
  return { title: '快速打开 (Quick Open)', placeholder: '搜文件/符号，或输入 @ 查当前符号、: 跳行号、> 查命令…' };
}

export function IdeSearchEverywhere({ sessionId, workspace, onToggleIdeMode }: IdeSearchEverywhereProps) {
  const modal = useIdeStore((s) => s.searchModal);
  const keymap = useIdeStore((s) => s.keymap);
  const tabs = useIdeStore((s) => s.tabs);
  const activeTabPath = useIdeStore((s) => s.activeTabPath);
  const recentFiles = useIdeStore((s) => s.recentFiles);
  const runConfigs = useIdeStore((s) => s.runConfigs);
  const outlineByFile = useIdeStore((s) => s.outlineByFile);
  const referencesResult = useIdeStore((s) => s.referencesResult);
  const definitionsResult = useIdeStore((s) => s.definitionsResult);

  const [scopeTab, setScopeTab] = useState<EverywhereTab>('all');
  const [query, setQuery] = useState('');
  const [activeIndex, setActiveIndex] = useState(0);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const [remoteResult, setRemoteResult] = useState<SearchEverywhereResponse | null>(null);
  const [fallbackFiles, setFallbackFiles] = useState<string[] | null>(null);

  const inputRef = useRef<HTMLInputElement | null>(null);
  const listRef = useRef<HTMLDivElement | null>(null);
  const previousFocusRef = useRef<HTMLElement | null>(null);
  const requestSeq = useRef(0);
  const fallbackWsRef = useRef('');

  const close = useCallback(() => {
    useIdeStore.getState().setSearchModal(null);
    const prev = previousFocusRef.current;
    previousFocusRef.current = null;
    if (prev && prev.isConnected && typeof prev.focus === 'function') {
      requestAnimationFrame(() => prev.focus());
    }
  }, []);

  useEffect(() => {
    if (!modal) return;
    if (typeof document !== 'undefined' && document.activeElement instanceof HTMLElement) previousFocusRef.current = document.activeElement;
    setQuery(''); setActiveIndex(0); setError('');
    if (modal === 'everywhere') setScopeTab('all');
    const raf = typeof requestAnimationFrame === 'function' ? requestAnimationFrame(() => inputRef.current?.focus()) : 0;
    return () => { if (raf && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(raf); };
  }, [modal]);

  useEffect(() => {
    if (fallbackWsRef.current !== workspace) { fallbackWsRef.current = workspace; setFallbackFiles(null); }
  }, [workspace]);

  const parsed = useMemo(
    () => (modal === 'everywhere' ? parseQuickOpenQuery(query) : { prefix: 'default' as QuickOpenPrefix, ...parseSearchQueryTarget(query) }),
    [modal, query]
  );

  // 大纲模式或 @ 前缀按需拉取当前文件符号
  const needOutline = Boolean((modal === 'outline' || (modal === 'everywhere' && parsed.prefix === 'symbol')) && sessionId && activeTabPath);
  useEffect(() => {
    if (!needOutline || !sessionId || !activeTabPath) return;
    if (modal === 'everywhere' && outlineByFile[activeTabPath]) return;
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
  }, [needOutline, modal, sessionId, activeTabPath, outlineByFile]);

  // 无 session 时回落工作区文件列表本地模糊匹配
  useEffect(() => {
    if (modal !== 'everywhere' || sessionId || !workspace || parsed.prefix !== 'default' || fallbackFiles !== null) return;
    let alive = true;
    setLoading(true);
    void api.workspaceFiles(workspace)
      .then((res) => { if (alive) setFallbackFiles(Array.isArray(res?.files) ? res.files.map(normalizePath) : []); })
      .catch(() => { if (alive) setFallbackFiles([]); })
      .finally(() => { if (alive) setLoading(false); });
    return () => { alive = false; };
  }, [modal, sessionId, workspace, parsed.prefix, fallbackFiles]);

  // 万能搜索远程防抖请求（带 AbortController 与序号防竞态）
  useEffect(() => {
    if (modal !== 'everywhere' || !sessionId || scopeTab === 'actions' || parsed.prefix !== 'default') {
      setRemoteResult(null);
      if (parsed.prefix === 'default' && modal === 'everywhere' && sessionId) setLoading(false);
      return;
    }
    const term = parsed.term;
    if (!term) { setRemoteResult(null); setLoading(false); setError(''); return; }
    const controller = new AbortController();
    const seq = ++requestSeq.current;
    const apiScope = toApiScope(scopeTab);
    setLoading(true);
    setError('');
    const timer = setTimeout(() => {
      void ideApi.searchEverywhere(sessionId, term, apiScope, 40, controller.signal)
        .then((res) => { if (requestSeq.current === seq) { setRemoteResult(res); setLoading(false); } })
        .catch((err) => {
          if (controller.signal.aborted || requestSeq.current !== seq) return;
          setLoading(false);
          setError(errorInfo(err).message || '搜索失败，请稍后重试');
        });
    }, 140);
    return () => { clearTimeout(timer); controller.abort(); };
  }, [modal, sessionId, scopeTab, parsed.prefix, parsed.term]);

  const builtInActions = useMemo<ModalEntry[]>(() => {
    const bindings: IdeShortcutBinding[] = getIdeShortcutBindings(keymap);
    const shortcutOf = (act: IdeShortcutAction) => bindings.find((b) => b.action === act)?.shortcut;
    return [
      { id: 'act:find-in-files', kind: 'action', title: '全局代码搜索 (Find in Files)', subtitle: '跨工作区检索代码，支持大小写、全词、正则与掩码', badge: '搜索', shortcut: shortcutOf('find-in-files'), actionId: 'find-in-files' },
      { id: 'act:goto-line', kind: 'action', title: '跳转到指定行:列 (Go to Line)', subtitle: '快速定位当前编辑器中的目标行与列', badge: '导航', shortcut: shortcutOf('goto-line'), actionId: 'goto-line' },
      { id: 'act:navigate-back', kind: 'action', title: '导航后退（上一光标位置）', subtitle: '返回上一次跳转或编辑的代码位置', badge: '导航', shortcut: shortcutOf('navigate-back'), actionId: 'navigate-back' },
      { id: 'act:navigate-forward', kind: 'action', title: '导航前进（下一光标位置）', subtitle: '前进到下一次访问过的代码位置', badge: '导航', shortcut: shortcutOf('navigate-forward'), actionId: 'navigate-forward' },
      { id: 'act:reopen-tab', kind: 'action', title: '重新打开刚关闭的标签页', subtitle: '恢复最近关闭的文件标签', badge: '标签', shortcut: shortcutOf('reopen-closed-tab'), actionId: 'reopen-closed-tab' },
      { id: 'act:diagnostics', kind: 'action', title: '刷新项目代码诊断', subtitle: '运行静态检查并同步红黄波浪线与问题面板', badge: '操作', actionId: 'diagnostics' },
      { id: 'act:diff-split', kind: 'action', title: '切换并排 Diff 对比视图', subtitle: '以双栏 MergeView 对比修改前后代码', badge: '视图', actionId: 'diff-split' },
      { id: 'act:diff-inline', kind: 'action', title: '切换行内 Diff 对比视图', subtitle: '在当前编辑器内嵌展示增删变更块', badge: '视图', actionId: 'diff-inline' },
      { id: 'act:toggle-doc-render', kind: 'action', title: '切换文档注释渲染视图 (Render Doc Comments)', subtitle: '开启或关闭 IDEA 风格文档注释默认只读排版展示', badge: '视图', shortcut: shortcutOf('toggle-doc-render'), actionId: 'toggle-doc-render' },
      { id: 'act:outline', kind: 'action', title: '查看当前文件大纲', subtitle: '快速跳转到类、函数与方法定义', badge: '导航', shortcut: shortcutOf('file-structure'), actionId: 'outline' },
      { id: 'act:recent', kind: 'action', title: '查看最近打开的文件', subtitle: '快速在最近编辑的文件间切换', badge: '导航', shortcut: shortcutOf('recent-files'), actionId: 'recent' },
      { id: 'act:toggle-breakpoint', kind: 'action', title: '切换当前行断点 (Toggle Breakpoint)', subtitle: '在当前激活编辑器光标所在行设置或取消调试断点', badge: '断点', shortcut: shortcutOf('toggle-breakpoint'), actionId: 'toggle-breakpoint' },
      { id: 'act:open-debug', kind: 'action', title: '打开调试面板', subtitle: '展开底部调试工作台，管理断点、调用栈与变量', badge: '调试', actionId: 'open-debug' },
      { id: 'act:debug-current', kind: 'action', title: 'Debug 当前配置', subtitle: '以断点调试模式启动当前选中的运行配置', badge: '调试', shortcut: shortcutOf('debug-current'), actionId: 'debug-current' },
      { id: 'act:dock', kind: 'action', title: '切换底部运行/调试/终端面板', subtitle: '展开或收起底部工具窗', badge: '面板', shortcut: formatShortcutSpec('Mod+J'), actionId: 'toggle-dock' },
      { id: 'act:sidebar', kind: 'action', title: '切换左侧文件栏', subtitle: '展开或收起项目文件树与变更栏', badge: '面板', shortcut: formatShortcutSpec('Mod+B'), actionId: 'toggle-sidebar' },
      ...(onToggleIdeMode ? [{ id: 'act:ide-mode', kind: 'action' as const, title: '切换 IDE 工作台模式', subtitle: '在对话视图与 IDE 工作台之间切换', badge: '视图', shortcut: shortcutOf('toggle-ide-mode'), actionId: 'toggle-ide-mode' }] : [])
    ];
  }, [keymap, onToggleIdeMode]);

  const entries = useMemo<ModalEntry[]>(() => {
    if (!modal) return [];
    const term = parsed.term;
    const openMap = new Map(tabs.map((t) => [t.path, t]));
    const activeTab = activeTabPath ? openMap.get(activeTabPath) : null;

    if (modal === 'recent') {
      return [...new Set([...tabs.map((t) => t.path), ...recentFiles])]
        .filter((p) => matchesTerm(term, p))
        .map((p) => {
          const tab = openMap.get(p);
          return {
            id: `recent:${p}`, kind: 'file', title: p.split('/').pop() || p, subtitle: p,
            path: p, dirty: Boolean(tab?.dirty), open: Boolean(tab), line: parsed.line, column: parsed.column
          };
        });
    }

    if (modal === 'outline' || (modal === 'everywhere' && parsed.prefix === 'symbol')) {
      return flattenOutlineSymbols(activeTabPath ? (outlineByFile[activeTabPath] ?? []) : [])
        .filter(({ symbol }) => matchesTerm(term, symbol.name, symbol.kind, symbol.signature))
        .map(({ symbol, depth }, idx) => ({
          id: `outline:${symbol.name}:${symbol.line}:${idx}`, kind: 'symbol', title: symbol.name,
          subtitle: symbol.signature || `第 ${symbol.line} 行`, badge: symbol.kind, symbolKind: symbol.kind,
          line: symbol.line, column: symbol.column, depth, path: activeTabPath ?? undefined
        }));
    }

    if (modal === 'references') {
      return ((referencesResult?.items ?? []) as ReferenceHit[])
        .filter((h) => matchesTerm(term, h.path, h.preview, String(h.line)))
        .map((h, idx) => ({
          id: `ref:${h.path}:${h.line}:${idx}`, kind: 'reference',
          title: `${h.path}:${h.line}`, subtitle: h.preview || `第 ${h.line} 行`,
          badge: `L${h.line}`, path: h.path, line: h.line, column: h.column
        }));
    }

    if (modal === 'definitions') {
      return ((definitionsResult?.locations ?? []) as DefinitionLocation[])
        .filter((loc) => matchesTerm(term, loc.path, loc.preview, loc.symbol, String(loc.line)))
        .map((loc, idx) => ({
          id: `def:${loc.path}:${loc.line}:${idx}`, kind: 'reference',
          title: `${loc.path}:${loc.line}`, subtitle: loc.preview || (loc.symbol ? `${loc.symbol} · 第 ${loc.line} 行` : `第 ${loc.line} 行`),
          badge: `L${loc.line}`, path: loc.path, line: loc.line, column: loc.column
        }));
    }

    if (parsed.prefix === 'goto') {
      if (!activeTab || !parsed.line) return [];
      const totalLines = Math.max(1, activeTab.content.split('\n').length);
      const targetLine = Math.min(totalLines, parsed.line);
      return [{
        id: `goto:${activeTab.path}:${targetLine}:${parsed.column ?? 1}`,
        kind: 'action',
        title: `跳转到 ${activeTab.title} 第 ${targetLine} 行${parsed.column ? ` 第 ${parsed.column} 列` : ''}`,
        subtitle: `${activeTab.path} · 共 ${totalLines} 行`,
        badge: `L${targetLine}`,
        path: activeTab.path,
        line: targetLine,
        column: parsed.column ?? 1,
        actionId: 'jump-current-line'
      }];
    }

    const list: ModalEntry[] = [];
    const actionsOnly = parsed.prefix === 'action' || scopeTab === 'actions';
    if (!actionsOnly) {
      const remoteItems: SearchEverywhereItem[] = remoteResult?.items ?? [];
      if (term && sessionId && remoteItems.length > 0) {
        for (const item of remoteItems) {
          list.push({
            id: `remote:${item.kind}:${item.path}:${item.name}:${item.line ?? 0}`,
            kind: item.kind, title: item.name, subtitle: item.detail ? `${item.path} · ${item.detail}` : item.path,
            badge: item.kind === 'symbol' ? (item.symbolKind || '符号') : '文件',
            symbolKind: item.symbolKind, path: item.path,
            line: parsed.line ?? item.line, column: parsed.column ?? item.column,
            configId: item.configId, actionId: item.actionId
          });
        }
      } else if (scopeTab !== 'symbols') {
        const pool = [...new Set([...tabs.map((t) => t.path), ...recentFiles, ...(!sessionId && fallbackFiles ? fallbackFiles : [])])];
        const matched = term
          ? pool.map((p) => ({ p, score: fuzzyMatchFilePath(term, p) })).filter((x) => x.score > 0).sort((a, b) => b.score - a.score).slice(0, 24).map((x) => x.p)
          : pool.slice(0, 16);
        for (const p of matched) {
          const tab = openMap.get(p);
          let badge = '文件';
          if (tab) badge = '已打开';
          else if (recentFiles.includes(p)) badge = '最近';
          list.push({
            id: `local:${p}`, kind: 'file', title: p.split('/').pop() || p, subtitle: p,
            badge,
            path: p, dirty: Boolean(tab?.dirty), open: Boolean(tab), line: parsed.line, column: parsed.column
          });
        }
      }
    }

    if (actionsOnly || scopeTab === 'all') {
      const allConfigs = runConfigs as ExtendedRunConfig[];
      for (const cfg of allConfigs) {
        if (matchesTerm(term, cfg.name, cfg.command, cfg.kind, '运行', 'run')) {
          list.push({ id: `run:${cfg.id}`, kind: 'run', title: `运行 ${cfg.name}`, subtitle: cfg.command || cfg.mainClass || cfg.kind, badge: '运行', runKind: cfg.kind, configId: cfg.id, runMode: 'run' });
        }
        const dbgKind = resolveRunDebugKind(cfg, allConfigs);
        if ((dbgKind === 'java_jdi' || dbgKind === 'node_inspector') && matchesTerm(term, cfg.name, cfg.command, cfg.kind, 'debug', '调试')) {
          list.push({ id: `debug:${cfg.id}`, kind: 'run', title: `Debug ${cfg.name}`, subtitle: cfg.debugCommand || cfg.command || cfg.mainClass || cfg.kind, badge: '调试', runKind: cfg.kind, configId: cfg.id, runMode: 'debug' });
        }
      }
      for (const act of builtInActions) {
        if (matchesTerm(term, act.title, act.subtitle, act.badge)) list.push(act);
      }
    }
    return list;
  }, [modal, parsed, tabs, recentFiles, activeTabPath, outlineByFile, referencesResult, definitionsResult, scopeTab, remoteResult, sessionId, fallbackFiles, runConfigs, builtInActions]);

  useEffect(() => { setActiveIndex(0); }, [entries.length, scopeTab, modal, parsed.prefix]);

  useEffect(() => {
    if (!modal) return;
    listRef.current?.querySelector<HTMLElement>('[aria-selected="true"]')?.scrollIntoView?.({ block: 'nearest' });
  }, [activeIndex, modal]);

  const executeEntry = useCallback(async (entry: ModalEntry) => {
    const ide = useIdeStore.getState();
    if (entry.kind === 'run' && entry.configId && sessionId) {
      close();
      if (entry.runMode === 'debug') { ide.selectRunConfig(entry.configId); ide.triggerRunCommand('debug'); }
      else await ide.startRunConfig(sessionId, entry.configId, { mode: 'run' });
      return;
    }
    if (entry.kind === 'action' && entry.actionId) {
      if (entry.actionId === 'jump-current-line' && entry.path && entry.line) {
        close();
        ide.revealTabLine(entry.path, entry.line, entry.column ?? 1);
        return;
      }
      if (entry.actionId === 'outline') { ide.setSearchModal('outline'); return; }
      if (entry.actionId === 'recent') { ide.setSearchModal('recent'); return; }
      if (entry.actionId === 'find-in-files') { ide.setSearchModal('find-in-files'); return; }
      if (entry.actionId === 'goto-line') { ide.setSearchModal('goto-line'); return; }
      close();
      if (entry.actionId === 'reopen-closed-tab') await ide.reopenLastClosedTab(sessionId, workspace);
      else if (entry.actionId === 'navigate-back') await ide.navigateBack(sessionId, workspace);
      else if (entry.actionId === 'navigate-forward') await ide.navigateForward(sessionId, workspace);
      else if (entry.actionId === 'diagnostics' && sessionId) { ide.setBottomDock(true, 'problems'); await ide.loadDiagnostics(sessionId); }
      else if (entry.actionId === 'diff-split' && ide.activeTabPath) ide.setTabDiffMode(ide.activeTabPath, 'split');
      else if (entry.actionId === 'diff-inline' && ide.activeTabPath) ide.setTabDiffMode(ide.activeTabPath, 'inline');
      else if (entry.actionId === 'toggle-doc-render') ide.setRenderDocComments(!ide.renderDocComments);
      else if (entry.actionId === 'toggle-breakpoint') ide.toggleCurrentLineBreakpoint(sessionId);
      else if (entry.actionId === 'open-debug') ide.setBottomDock(true, 'debug');
      else if (entry.actionId === 'debug-current') ide.triggerRunCommand('debug');
      else if (entry.actionId === 'toggle-dock') ide.setBottomDock(!ide.bottomDockOpen);
      else if (entry.actionId === 'toggle-sidebar') ide.setLeftSidebarCollapsed(!ide.leftSidebarCollapsed);
      else if (entry.actionId === 'toggle-ide-mode') onToggleIdeMode?.();
      return;
    }
    if (entry.path) {
      close();
      await ide.openFile(sessionId, workspace, normalizePath(entry.path), { line: entry.line, column: entry.column });
    }
  }, [sessionId, workspace, close, onToggleIdeMode]);

  if (!modal || modal === 'find-in-files' || modal === 'goto-line') return null;

  const activeTabTitle = tabs.find((t) => t.path === activeTabPath)?.title ?? '';
  const header = modalHeaderInfo(modal, activeTabTitle, referencesResult?.symbol ?? '', definitionsResult?.symbol ?? '');
  const safeIndex = entries.length > 0 ? Math.min(activeIndex, entries.length - 1) : -1;
  const quickOpenHint = keymap === 'vscode'
    ? formatIdeShortcut('search-everywhere', keymap)
    : `${formatShortcutSpec('Mod+P')} / ${formatIdeShortcut('search-everywhere', keymap)}`;

  const handleKeyDown = (event: React.KeyboardEvent) => {
    if (isImeComposing(event)) return;
    if (event.key === 'Escape') { event.preventDefault(); close(); return; }
    if (event.key === 'Tab' && modal === 'everywhere' && parsed.prefix === 'default' && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault();
      const idx = EVERYWHERE_TABS.findIndex((t) => t.id === scopeTab);
      const nextIdx = event.shiftKey ? (idx - 1 + EVERYWHERE_TABS.length) % EVERYWHERE_TABS.length : (idx + 1) % EVERYWHERE_TABS.length;
      setScopeTab(EVERYWHERE_TABS[nextIdx].id);
      return;
    }
    if (event.key === 'ArrowDown' && entries.length > 0) { event.preventDefault(); setActiveIndex((prev) => (prev + 1) % entries.length); return; }
    if (event.key === 'ArrowUp' && entries.length > 0) { event.preventDefault(); setActiveIndex((prev) => (prev - 1 + entries.length) % entries.length); return; }
    if (event.key === 'Enter' && safeIndex >= 0) { event.preventDefault(); void executeEntry(entries[safeIndex]); }
  };

  return (
    <div className="ide-se-backdrop" role="presentation" onMouseDown={(e) => { if (e.target === e.currentTarget) close(); }}>
      <div className="ide-se-dialog" role="dialog" aria-modal="true" aria-label={header.title} onKeyDown={handleKeyDown}>
        <div className="ide-se-header">
          <div className="ide-se-title-row">
            <span className="ide-se-title">{header.title}</span>
            <div className="ide-se-header-meta">
              {modal === 'everywhere' && (
                <span className="ide-se-hint">@ 符号 · : 行号 · &gt; 命令 · {quickOpenHint}</span>
              )}
              <IconActionButton size="xs" variant="ghost" label="关闭弹窗" icon={<Icon name="close" />} onClick={close} />
            </div>
          </div>

          {modal === 'everywhere' && parsed.prefix === 'default' && (
            <div className="ide-se-tabs" role="tablist" aria-label="搜索分类">
              {EVERYWHERE_TABS.map((tab) => {
                const selected = scopeTab === tab.id;
                return (
                  <ActionButton
                    key={tab.id} role="tab" size="xs" variant="ghost" aria-selected={selected}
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
              ref={inputRef} type="text" className="ide-se-input" value={query}
              placeholder={header.placeholder} aria-label={header.title}
              onChange={(e) => setQuery(e.target.value)}
            />
            {parsed.line != null && (
              <StatusPill tone="info" mono size="sm">:{parsed.line}{parsed.column ? `:${parsed.column}` : ''}</StatusPill>
            )}
          </div>
        </div>

        <div ref={listRef} className="ide-se-list" role="listbox" aria-label="搜索结果">
          {loading && <div className="ide-se-empty">正在检索…</div>}
          {!loading && error && <div className="ide-se-empty is-error">{error}</div>}
          {!loading && !error && entries.length === 0 && (
            <div className="ide-se-empty">{emptyModalText(modal, parsed.prefix)}</div>
          )}
          {!loading && entries.map((entry, idx) => {
            const isSelected = idx === safeIndex;
            const indentPx = entry.depth ? Math.min(entry.depth, 5) * 14 : 0;
            return (
              <ActionButton
                key={entry.id} role="option" variant="ghost" size="sm" aria-selected={isSelected}
                className={`ide-se-item ${isSelected ? 'is-active' : ''}`}
                style={indentPx ? { paddingLeft: `${12 + indentPx}px` } : undefined}
                onMouseEnter={() => setActiveIndex(idx)}
                onClick={() => { void executeEntry(entry); }}
              >
                <span className="ide-se-item-main">
                  <span className="ide-se-item-icon">
                    {(entry.kind === 'file' || entry.kind === 'reference') && <IdeFileIcon name={entry.path?.split('/').pop() || entry.title} />}
                    {entry.kind === 'symbol' && <IdeSymbolBadge kind={entry.symbolKind || entry.badge || 'symbol'} />}
                    {entry.kind === 'run' && (entry.runMode === 'debug' ? <IdeIcon name="bug" /> : <IdeRunKindIcon kind={entry.runKind || 'shell'} />)}
                    {entry.kind === 'action' && (entry.actionId === 'open-debug' || entry.actionId === 'debug-current' || entry.actionId === 'toggle-breakpoint'
                      ? <IdeIcon name="bug" />
                      : <IdeIcon name={entry.actionId === 'find-in-files' ? 'find-in-files' : 'sparkle'} colored />)}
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
