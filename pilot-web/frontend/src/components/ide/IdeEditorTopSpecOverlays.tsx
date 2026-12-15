import { EditorView } from '@codemirror/view';
import { useCallback, useEffect, useMemo, useRef, useState, type RefObject } from 'react';
import { ideApi } from '../../lib/ide/ide-api.js';
import { formatShortcutSpec } from '../../lib/ide/ide-keymap.js';
import { useIdeStore, type IdeDiffMode, type IdeTab } from '../../lib/ide/ide-store.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { formatPathLineReference } from '../inspector/preview-pair.js';
import { ActionButton, StatusPill } from '../ui/index.js';
import {
  applyAcceptHunk, applyRejectHunk, computeInlineDiffHunks, pickNeighborHunkLine,
  setInlineHunkReviewEffect, type InlineDiffHunk
} from './ide-inline-hunk-review.js';
import {
  buildCodeMirrorChangesFromLspEdits, type IdeLspExtensionHandlers,
  type LspCodeActionItem, type LspQuickFixPayload
} from './ide-lsp-extensions.js';

export interface LspServerStatusInfo {
  language: string;
  status: string;
  installHint: string;
}

const EMPTY_HUNKS: InlineDiffHunk[] = [];

/** 点击外部或按 Escape 时关闭轻量弹出菜单（公共复用，避免各组件重复绑定）。 */
export function useDismissMenu(open: boolean, ref: RefObject<HTMLElement | null>, onClose: () => void): void {
  useEffect(() => {
    if (!open || typeof document === 'undefined') return;
    const onPointerDown = (event: PointerEvent) => {
      if (ref.current && !ref.current.contains(event.target as Node)) onClose();
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') onClose();
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [open, ref, onClose]);
}

/** 计算两段文本之间的最小替换区间，避免外部同步时整篇替换破坏撤销栈与滚动位置。 */
export function computeMinimalTextChange(
  prev: string,
  next: string
): { from: number; to: number; insert: string } | null {
  if (prev === next) return null;
  let start = 0;
  const minLen = Math.min(prev.length, next.length);
  while (start < minLen && prev.charCodeAt(start) === next.charCodeAt(start)) start += 1;
  let prevEnd = prev.length;
  let nextEnd = next.length;
  while (prevEnd > start && nextEnd > start && prev.charCodeAt(prevEnd - 1) === next.charCodeAt(nextEnd - 1)) {
    prevEnd -= 1;
    nextEnd -= 1;
  }
  return { from: start, to: prevEnd, insert: next.slice(start, nextEnd) };
}

interface IdeHunkReviewBannerProps {
  hunkCount: number;
  dirty: boolean;
  onPrev: () => void;
  onNext: () => void;
  onAcceptAll: () => void;
  onRejectAll: () => void;
  onSave?: () => void;
  onExitReview: () => void;
}

/** 仅在 Pilot 改动审阅态或主动进入审阅时显示的极简文件级改动审阅条。 */
export function IdeHunkReviewBanner({
  hunkCount,
  dirty,
  onPrev,
  onNext,
  onAcceptAll,
  onRejectAll,
  onSave,
  onExitReview
}: IdeHunkReviewBannerProps) {
  if (hunkCount <= 0) return null;
  return (
    <div className="ide-hunk-review-banner" role="region" aria-label="Pilot 改动逐块审阅条">
      <div className="ide-hunk-review-left">
        <StatusPill tone="info" size="sm" mono>{hunkCount} 处待审阅</StatusPill>
        <span>Alt+Y 接受 · Alt+N 撤销</span>
      </div>
      <div className="ide-hunk-review-right">
        <ActionButton size="xs" variant="ghost" title="上一处改动 (Alt+[)" onClick={onPrev}>上一处</ActionButton>
        <ActionButton size="xs" variant="ghost" title="下一处改动 (Alt+])" onClick={onNext}>下一处</ActionButton>
        <ActionButton size="xs" variant="danger" onClick={onRejectAll}>全部撤销</ActionButton>
        <ActionButton size="xs" variant="primary" onClick={onAcceptAll}>全部接受</ActionButton>
        {dirty && onSave && (
          <ActionButton size="xs" variant="secondary" onClick={onSave}>保存</ActionButton>
        )}
        <ActionButton size="xs" variant="ghost" onClick={onExitReview}>退出审阅</ActionButton>
      </div>
    </div>
  );
}

interface IdeFileStateBannerProps {
  activeTab: IdeTab;
  onCompareDiff: () => void;
  onForceSave: () => void;
  onReload: () => void;
  onDismissExternal: () => void;
}

/** 409 冲突三选一、外部修改非阻塞轻提示与文件加载错误横幅。 */
export function IdeFileStateBanner({
  activeTab,
  onCompareDiff,
  onForceSave,
  onReload,
  onDismissExternal
}: IdeFileStateBannerProps) {
  if (activeTab.conflict) {
    return (
      <div className="ide-editor-banner is-conflict" role="alert">
        <span>{activeTab.error || '保存冲突（409）：文件已在外部被修改，请选择处理方式。'}</span>
        <div className="ide-banner-actions">
          <ActionButton size="xs" variant="secondary" onClick={onCompareDiff}>对比差异</ActionButton>
          <ActionButton size="xs" variant="danger" onClick={onForceSave}>覆盖保存</ActionButton>
          <ActionButton size="xs" variant="ghost" onClick={onReload}>重新加载</ActionButton>
        </div>
      </div>
    );
  }
  if (activeTab.error) {
    return (
      <div className="ide-editor-banner" role="alert">
        <span>{activeTab.error}</span>
        <ActionButton size="xs" variant="secondary" onClick={onReload}>重新加载</ActionButton>
      </div>
    );
  }
  if (activeTab.externalChanged) {
    return (
      <div className="ide-editor-banner is-external" role="status">
        <span>文件已在外部更新（Pilot 或磁盘），本地未保存修改已保留。</span>
        <div className="ide-banner-actions">
          <ActionButton size="xs" variant="secondary" onClick={onCompareDiff}>查看差异</ActionButton>
          <ActionButton size="xs" variant="ghost" onClick={onReload}>重新加载</ActionButton>
          <ActionButton size="xs" variant="ghost" onClick={onDismissExternal}>忽略</ActionButton>
        </div>
      </div>
    );
  }
  return null;
}

interface IdeSelectionAiBarProps {
  filePath: string;
  startLine: number;
  endLine: number;
  anchor: { top: number; left: number } | null;
  readOnly: boolean;
  sendingAi: boolean;
  askOpen: boolean;
  askInput: string;
  onToggleAsk: () => void;
  onAskInputChange: (val: string) => void;
  onInlineEdit: () => void;
  onDispatch: (kind: 'ask' | 'explain' | 'review', instruction?: string) => void;
  onDismiss: () => void;
}

/** 极简 3 键选区上下文轻胶囊（就近悬浮避让边界，取消选区或 Esc 自动收起）。 */
export function IdeSelectionAiBar(props: IdeSelectionAiBarProps) {
  const inputRef = useRef<HTMLInputElement | null>(null);
  const inlineHint = formatShortcutSpec('Mod+K');

  useEffect(() => {
    if (props.askOpen) inputRef.current?.focus();
  }, [props.askOpen]);

  useEffect(() => {
    if (typeof document === 'undefined') return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (isImeComposing(event) || event.key !== 'Escape') return;
      if (props.askOpen) {
        event.preventDefault();
        props.onToggleAsk();
      } else {
        props.onDismiss();
      }
    };
    document.addEventListener('keydown', onKeyDown);
    return () => document.removeEventListener('keydown', onKeyDown);
  }, [props.askOpen, props.onToggleAsk, props.onDismiss]);

  const posStyle = props.anchor
    ? { top: `${props.anchor.top}px`, left: `${props.anchor.left}px` }
    : undefined;

  return (
    <aside
      className={`ide-selection-bar${props.anchor ? ' is-anchored' : ''}`}
      style={posStyle}
      aria-label="选区 AI 快捷胶囊"
      title={formatPathLineReference(props.filePath, props.startLine, props.endLine)}
    >
      <div className="ide-selection-row">
        <ActionButton
          size="xs"
          variant={props.askOpen ? 'primary' : 'subtle'}
          disabled={props.sendingAi}
          onClick={props.onToggleAsk}
        >
          问 Pilot
        </ActionButton>
        <ActionButton
          size="xs"
          variant="ghost"
          disabled={props.sendingAi || props.readOnly}
          title={`行内改写 (${inlineHint})`}
          onClick={props.onInlineEdit}
        >
          行内改写
        </ActionButton>
        <ActionButton
          size="xs"
          variant="ghost"
          disabled={props.sendingAi}
          title="解释并审查当前选区代码"
          onClick={() => props.onDispatch('explain')}
        >
          解释/审查
        </ActionButton>
      </div>
      {props.askOpen && (
        <div className="ide-selection-input-row">
          <input
            ref={inputRef}
            type="text"
            className="ide-selection-input"
            value={props.askInput}
            placeholder="输入问题，回车发送给 Pilot…"
            onChange={(e) => props.onAskInputChange(e.target.value)}
            onKeyDown={(event) => {
              if (isImeComposing(event)) return;
              if (event.key === 'Escape') { event.preventDefault(); props.onToggleAsk(); }
              if (event.key === 'Enter' && !event.shiftKey) {
                event.preventDefault();
                if (props.askInput.trim()) props.onDispatch('ask', props.askInput);
              }
            }}
          />
          <ActionButton
            size="xs"
            variant="primary"
            disabled={props.sendingAi || !props.askInput.trim()}
            onClick={() => props.onDispatch('ask', props.askInput)}
          >
            {props.sendingAi ? '发送中…' : '发送'}
          </ActionButton>
        </div>
      )}
    </aside>
  );
}

interface IdeStatusTopSpecControlsProps {
  langId: string | null;
  typeLabel: string;
  lspStatus: readonly LspServerStatusInfo[];
  onRefreshLiveDiagnostics: () => void;
}

function mapLangToLspKey(langId: string | null): string {
  if (!langId) return '';
  if (langId === 'typescript' || langId === 'javascript' || langId === 'tsx' || langId === 'jsx') return 'typescript';
  if (langId === 'cpp') return 'cpp';
  return langId;
}

/** 极简语言与 LSP 活跃圆点指示器（活跃时绿点 + tooltip，未安装安静展示语言名）。 */
export function IdeStatusTopSpecControls({
  langId,
  typeLabel,
  lspStatus,
  onRefreshLiveDiagnostics
}: IdeStatusTopSpecControlsProps) {
  const lspKey = mapLangToLspKey(langId);
  const matchedLsp = lspKey ? lspStatus.find((s) => s.language === lspKey) : undefined;
  const lspActive = Boolean(matchedLsp && matchedLsp.status !== 'not installed');
  const displayLang = langId || typeLabel || 'text';
  const quickFixHint = formatShortcutSpec('Mod+.');

  let tooltip = displayLang;
  if (matchedLsp) {
    tooltip = lspActive
      ? `${displayLang} · LSP 已就绪（${matchedLsp.status}）— 支持悬停、${quickFixHint} 快速修复与实时诊断，点击刷新`
      : `${displayLang} · LSP 未安装（可选：${matchedLsp.installHint}）`;
  }

  return (
    <ActionButton
      id="ide-status-lsp"
      size="xs"
      variant="ghost"
      className="ide-status-btn ide-status-lang"
      title={tooltip}
      onClick={onRefreshLiveDiagnostics}
    >
      {lspActive && <span className="ide-lsp-dot is-active" aria-hidden="true" />}
      <span>{displayLang}</span>
    </ActionButton>
  );
}

/** 聚合编辑器增强能力：按需 Pilot 改动审阅（普通编码零 LCS）、LSP Hover/QuickFix/实时诊断。 */
export function useIdeTopSpecEditor(options: {
  sessionId: string | null;
  activeTab: IdeTab | null;
  activePath: string;
  activeDiffMode: IdeDiffMode;
  activeLoading: boolean;
  langId: string | null;
  viewRef: RefObject<EditorView | null>;
}) {
  const { sessionId, activeTab, activePath, activeDiffMode, activeLoading, langId, viewRef } = options;
  const pilotReviewPaths = useIdeStore((s) => s.pilotReviewPaths);
  const [lspStatus, setLspStatus] = useState<LspServerStatusInfo[]>([]);
  const [quickFix, setQuickFix] = useState<LspQuickFixPayload | null>(null);
  const [manualReviewPath, setManualReviewPath] = useState<string | null>(null);

  useEffect(() => {
    if (!sessionId) { setLspStatus([]); return; }
    let alive = true;
    void ideApi.lspStatus(sessionId).then((list) => { if (alive) setLspStatus(list); }).catch((e) => { void e; });
    return () => { alive = false; };
  }, [sessionId]);

  const activeBase = activeTab ? (activeTab.baseContent ?? activeTab.savedContent) : '';
  const activeContent = activeTab?.content ?? '';
  const isPilotReviewPath = Boolean(activePath && pilotReviewPaths.includes(activePath));
  const reviewActive = Boolean(activePath && (isPilotReviewPath || manualReviewPath === activePath));

  // 仅在 Pilot 改动审阅态或用户显式进入审阅模式时计算 LCS，普通代码编辑零 LCS 开销
  const inlineHunks = useMemo<InlineDiffHunk[]>(() => {
    if (!reviewActive || !activeTab || activeDiffMode !== 'code' || activeLoading) return EMPTY_HUNKS;
    if (!activeBase || activeBase === activeContent) return EMPTY_HUNKS;
    return computeInlineDiffHunks(activeBase, activeContent);
  }, [reviewActive, activeTab, activeDiffMode, activeLoading, activeBase, activeContent]);

  const syncHunksToView = useCallback((view: EditorView | null) => {
    if (!view || !activePath || activeLoading) return;
    if (!reviewActive || activeDiffMode !== 'code' || inlineHunks.length === 0) {
      view.dispatch({ effects: setInlineHunkReviewEffect.of(null) });
    } else {
      view.dispatch({ effects: setInlineHunkReviewEffect.of({ baseContent: activeBase, hunks: inlineHunks }) });
    }
  }, [reviewActive, activePath, activeDiffMode, activeLoading, activeBase, inlineHunks]);

  useEffect(() => {
    syncHunksToView(viewRef.current);
  }, [viewRef, syncHunksToView]);

  const lspKey = mapLangToLspKey(langId);
  const lspReadyForLang = useMemo(
    () => Boolean(lspKey && lspStatus.some((s) => s.language === lspKey && s.status !== 'not installed')),
    [lspKey, lspStatus]
  );

  const refreshLiveDiagnostics = useCallback(() => {
    if (!sessionId || !activePath) return;
    const text = viewRef.current?.state.doc.toString() ?? activeContent;
    void ideApi.lspLiveDiagnostics(sessionId, { path: activePath, content: text }).then((res) => {
      if (res.available) useIdeStore.getState().setFileDiagnostics(activePath, res.items);
      else void useIdeStore.getState().loadDiagnostics(sessionId, activePath);
    }).catch((e) => { void e; });
  }, [sessionId, activePath, activeContent, viewRef]);

  useEffect(() => {
    if (!sessionId || !activePath || activeLoading || !lspReadyForLang) return;
    const timer = setTimeout(() => { refreshLiveDiagnostics(); }, 450);
    return () => clearTimeout(timer);
  }, [sessionId, activePath, activeLoading, activeContent, lspReadyForLang, refreshLiveDiagnostics]);

  const exitReview = useCallback(() => {
    if (activePath) useIdeStore.getState().clearPilotReviewPath(activePath);
    setManualReviewPath(null);
  }, [activePath]);

  const toggleManualReview = useCallback(() => {
    if (!activePath) return;
    if (reviewActive) {
      exitReview();
    } else {
      useIdeStore.getState().setTabDiffMode(activePath, 'code');
      setManualReviewPath(activePath);
    }
  }, [activePath, reviewActive, exitReview]);

  const acceptHunk = useCallback((hunk: InlineDiffHunk) => {
    if (!activePath) return;
    const tab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
    if (!tab) return;
    const nextBase = applyAcceptHunk(tab.baseContent ?? tab.savedContent, hunk);
    useIdeStore.getState().setTabBaseContent(activePath, nextBase);
    if (nextBase === tab.content) exitReview();
    useIdeStore.getState().setNotice({ tone: 'ok', text: '已接受当前改动块' });
  }, [activePath, exitReview]);

  const rejectHunk = useCallback((hunk: InlineDiffHunk) => {
    if (!activePath) return;
    const view = viewRef.current;
    const current = view ? view.state.doc.toString() : (useIdeStore.getState().tabs.find((t) => t.path === activePath)?.content ?? '');
    const reverted = applyRejectHunk(current, hunk);
    useIdeStore.getState().updateTabDraft(activePath, reverted);
    const tab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
    if (tab && reverted === (tab.baseContent ?? tab.savedContent)) exitReview();
    useIdeStore.getState().setNotice({ tone: 'info', text: '已撤销当前改动块' });
  }, [activePath, viewRef, exitReview]);

  const acceptAllHunks = useCallback(() => {
    if (!activePath) return;
    const tab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
    if (!tab) return;
    useIdeStore.getState().setTabBaseContent(activePath, tab.content);
    exitReview();
    useIdeStore.getState().setNotice({ tone: 'ok', text: '已接受当前文件全部改动' });
  }, [activePath, exitReview]);

  const rejectAllHunks = useCallback(() => {
    if (!activePath) return;
    const tab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
    if (!tab) return;
    useIdeStore.getState().updateTabDraft(activePath, tab.baseContent ?? tab.savedContent);
    exitReview();
    useIdeStore.getState().setNotice({ tone: 'info', text: '已撤销当前文件全部改动' });
  }, [activePath, exitReview]);

  const jumpHunk = useCallback((direction: 'prev' | 'next') => {
    const view = viewRef.current;
    if (!view || inlineHunks.length === 0) return;
    const curLine = view.state.doc.lineAt(view.state.selection.main.head).number;
    const target = pickNeighborHunkLine(inlineHunks, curLine, direction);
    if (target == null || target > view.state.doc.lines) return;
    const pos = view.state.doc.line(target).from;
    view.dispatch({ selection: { anchor: pos }, effects: EditorView.scrollIntoView(pos, { y: 'center' }) });
    view.focus();
  }, [viewRef, inlineHunks]);

  const lspHandlers = useMemo<IdeLspExtensionHandlers>(() => ({
    fetchHover: async (line, column) => {
      if (!sessionId || !activePath) return null;
      const content = viewRef.current?.state.doc.toString();
      return ideApi.lspHover(sessionId, { path: activePath, line, column, content });
    },
    onQuickFix: (line, column, anchor, range) => {
      if (!sessionId || !activePath) return;
      const content = viewRef.current?.state.doc.toString();
      void ideApi.lspCodeActions(sessionId, {
        path: activePath,
        line,
        column,
        endLine: range?.endLine,
        endColumn: range?.endColumn,
        content
      })
        .then((res) => setQuickFix({ line, column, anchor, actions: res.actions }))
        .catch(() => setQuickFix({ line, column, anchor, actions: [] }));
    }
  }), [sessionId, activePath, viewRef]);

  const applyQuickFixAction = useCallback((action: LspCodeActionItem) => {
    const view = viewRef.current;
    if (view && action.edits.length > 0) {
      const changes = buildCodeMirrorChangesFromLspEdits(view.state.doc, action.edits);
      if (changes.length > 0) {
        view.dispatch({ changes });
        view.focus();
      }
    }
    setQuickFix(null);
    useIdeStore.getState().setNotice({ tone: 'ok', text: `已应用快速修复：${action.title}` });
  }, [viewRef]);

  return {
    lspStatus, quickFix, setQuickFix, reviewActive, toggleManualReview, exitReview,
    inlineHunks, syncHunksToView, acceptHunk, rejectHunk, acceptAllHunks, rejectAllHunks, jumpHunk,
    lspHandlers, applyQuickFixAction, refreshLiveDiagnostics
  };
}
