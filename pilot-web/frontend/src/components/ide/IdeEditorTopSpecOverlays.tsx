import { EditorView } from '@codemirror/view';
import { useCallback, useEffect, useMemo, useRef, useState, type RefObject } from 'react';
import { ideApi } from '../../lib/ide/ide-api.js';
import { useIdeStore, type IdeDiffMode, type IdeTab } from '../../lib/ide/ide-store.js';
import { isImeComposing } from '../../lib/ime-guard.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { formatLineSelectionLabel, formatPathLineReference } from '../inspector/preview-pair.js';
import { ActionButton, IconActionButton, StatusPill } from '../ui/index.js';
import {
  applyAcceptHunk, applyRejectHunk, computeInlineDiffHunks, pickNeighborHunkLine,
  setInlineHunkReviewEffect, type InlineDiffHunk
} from './ide-inline-hunk-review.js';
import {
  buildCodeMirrorChangesFromLspEdits, type IdeLspExtensionHandlers,
  type LspCodeActionItem, type LspQuickFixPayload
} from './ide-lsp-extensions.js';
import {
  readIdeCompletionPrefs, writeIdeCompletionPrefs, type IdeCompletionPrefs
} from './ide-tab-completion.js';
import { IdeIcon } from './IdeIcons.js';

interface LspServerStatusInfo {
  language: string;
  status: string;
  installHint: string;
}

interface CompletionLatencyMeta {
  model: string;
  latencyMs: number;
  cached: boolean;
  status: string;
}

interface IdeHunkReviewBannerProps {
  hunkCount: number;
  onPrev: () => void;
  onNext: () => void;
  onAcceptAll: () => void;
  onRejectAll: () => void;
}

/** Antigravity / Cursor 风格文件级改动审阅条：汇总当前文件未决改动块并提供批量接受/撤销。 */
export function IdeHunkReviewBanner({
  hunkCount,
  onPrev,
  onNext,
  onAcceptAll,
  onRejectAll
}: IdeHunkReviewBannerProps) {
  if (hunkCount <= 0) return null;
  return (
    <div className="ide-hunk-review-banner" role="region" aria-label="代码改动逐块审阅条">
      <div className="ide-hunk-review-left">
        <StatusPill tone="info" size="sm" mono>{hunkCount} 处改动</StatusPill>
        <span>可在代码块上逐块点击，或按 Alt+Y 接受 / Alt+N 撤销</span>
      </div>
      <div className="ide-hunk-review-right">
        <ActionButton size="xs" variant="ghost" title="跳到上一处改动 (Alt+[)" onClick={onPrev}>上一处</ActionButton>
        <ActionButton size="xs" variant="ghost" title="跳到下一处改动 (Alt+])" onClick={onNext}>下一处</ActionButton>
        <ActionButton size="xs" variant="danger" onClick={onRejectAll}>全部撤销</ActionButton>
        <ActionButton size="xs" variant="primary" onClick={onAcceptAll}>全部接受 ✓</ActionButton>
      </div>
    </div>
  );
}

interface IdeSelectionAiBarProps {
  filePath: string;
  startLine: number;
  endLine: number;
  readOnly: boolean;
  sendingAi: boolean;
  askMode: 'ask' | 'revise' | null;
  askInput: string;
  onAskModeChange: (mode: 'ask' | 'revise' | null) => void;
  onAskInputChange: (val: string) => void;
  onInlineEdit: () => void;
  onDispatch: (kind: 'ask' | 'explain' | 'review' | 'revise', instruction?: string) => void;
  onDismiss: () => void;
}

/** 选区悬浮 AI 结对操作条（⌘K 行内改写 / 问 Pilot / 架构师讲解 / 审查 / 修订）。 */
export function IdeSelectionAiBar(props: IdeSelectionAiBarProps) {
  return (
    <aside className="ide-selection-bar" aria-label="选区 AI 结对操作条">
      <div className="ide-selection-row">
        <span className="ide-selection-loc" title={formatPathLineReference(props.filePath, props.startLine, props.endLine)}>
          {formatLineSelectionLabel(props.filePath, props.startLine, props.endLine)}
        </span>
        <div className="ide-selection-actions">
          <ActionButton size="xs" variant="primary" disabled={props.sendingAi || props.readOnly} title="行内自然语言改写并预览局部 Diff (⌘K / Ctrl+K)" onClick={props.onInlineEdit}>行内改写</ActionButton>
          <ActionButton size="xs" variant="secondary" disabled={props.sendingAi} onClick={() => props.onAskModeChange(props.askMode === 'ask' ? null : 'ask')}>问 Pilot</ActionButton>
          <ActionButton size="xs" variant="secondary" disabled={props.sendingAi} onClick={() => props.onDispatch('explain')}>架构师讲解</ActionButton>
          <ActionButton size="xs" variant="secondary" disabled={props.sendingAi} onClick={() => props.onDispatch('review')}>审查这段</ActionButton>
          <ActionButton size="xs" variant="primary" disabled={props.sendingAi} onClick={() => props.onAskModeChange(props.askMode === 'revise' ? null : 'revise')}>发送修订</ActionButton>
          <IconActionButton size="xs" variant="ghost" label="隐藏选区操作条" icon={<Icon name="close" />} onClick={props.onDismiss} />
        </div>
      </div>
      {props.askMode && (
        <div className="ide-selection-input-row">
          <input
            type="text" className="ide-selection-input" value={props.askInput}
            placeholder={props.askMode === 'revise' ? '描述希望 Pilot 如何修改这段代码…' : '输入关于这段代码的问题…'}
            onChange={(e) => props.onAskInputChange(e.target.value)}
            onKeyDown={(event) => {
              if (isImeComposing(event)) return;
              if (event.key === 'Escape') props.onAskModeChange(null);
              if (event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); props.onDispatch(props.askMode!, props.askInput); }
            }}
          />
          <ActionButton size="xs" variant="primary" disabled={props.sendingAi || (props.askMode === 'ask' && !props.askInput.trim())} onClick={() => props.onDispatch(props.askMode!, props.askInput)}>
            {props.sendingAi ? '发送中…' : '发送'}
          </ActionButton>
        </div>
      )}
    </aside>
  );
}

interface IdeStatusTopSpecControlsProps {
  langId: string | null;
  lspStatus: readonly LspServerStatusInfo[];
  completionPrefs: IdeCompletionPrefs;
  completionMeta: CompletionLatencyMeta | null;
  onChangeCompletionPrefs: (next: IdeCompletionPrefs) => void;
  onRefreshLiveDiagnostics: () => void;
}

function mapLangToLspKey(langId: string | null): string {
  if (!langId) return '';
  if (langId === 'typescript' || langId === 'javascript' || langId === 'tsx' || langId === 'jsx') return 'typescript';
  if (langId === 'cpp') return 'cpp';
  return langId;
}

/** 底部状态栏 LSP 语义引擎指示器 + Tab 补全独立低延迟快模选择器。 */
export function IdeStatusTopSpecControls({
  langId,
  lspStatus,
  completionPrefs,
  completionMeta,
  onChangeCompletionPrefs,
  onRefreshLiveDiagnostics
}: IdeStatusTopSpecControlsProps) {
  const [menuOpen, setMenuOpen] = useState(false);
  const [customModel, setCustomModel] = useState(completionPrefs.model);
  const popRef = useRef<HTMLDivElement | null>(null);
  const modelOptions = useStore((s) => s.modelOptions || []);

  useEffect(() => { setCustomModel(completionPrefs.model); }, [completionPrefs.model]);

  useEffect(() => {
    if (!menuOpen || typeof document === 'undefined') return;
    const onPointerDown = (e: PointerEvent) => {
      if (popRef.current && !popRef.current.contains(e.target as Node)) setMenuOpen(false);
    };
    const onKeyDown = (e: KeyboardEvent) => { if (e.key === 'Escape') setMenuOpen(false); };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [menuOpen]);

  const lspKey = mapLangToLspKey(langId);
  const matchedLsp = lspKey ? lspStatus.find((s) => s.language === lspKey) : undefined;
  const lspActive = Boolean(matchedLsp && matchedLsp.status !== 'not installed');

  let tabLabel = 'Tab: 自动快模';
  if (!completionPrefs.enabled) {
    tabLabel = 'Tab: 关';
  } else if (completionPrefs.model) {
    tabLabel = `Tab: ${completionPrefs.model}`;
  } else if (completionMeta?.model) {
    tabLabel = `Tab: ${completionMeta.model}`;
  }
  if (completionPrefs.enabled && completionMeta && completionMeta.latencyMs > 0) {
    tabLabel += ` · ${completionMeta.cached ? '缓存' : `${completionMeta.latencyMs}ms`}`;
  }

  return (
    <>
      {matchedLsp && (
        <ActionButton
          id="ide-status-lsp"
          size="xs"
          variant="ghost"
          className="ide-status-btn"
          title={lspActive
            ? `LSP (${matchedLsp.language}): ${matchedLsp.status} — 支持悬停类型、Alt+Enter 快速修复与实时标红（点击立即刷新诊断）`
            : `未检测到 ${matchedLsp.language} LSP，可安装：${matchedLsp.installHint}`}
          onClick={onRefreshLiveDiagnostics}
        >
          <span>LSP: {matchedLsp.language} {lspActive ? '✓' : '未装'}</span>
        </ActionButton>
      )}

      <div ref={popRef} className="ide-tab-model-anchor">
        <ActionButton
          id="ide-status-tab-model"
          size="xs"
          variant="ghost"
          className="ide-status-btn"
          icon={<IdeIcon name="sparkle" colored={completionPrefs.enabled} />}
          title="配置 IDE Tab 幽灵字补全的独立低延迟快模（不影响主对话推理模型）"
          onClick={() => setMenuOpen((prev) => !prev)}
        >
          {tabLabel}
        </ActionButton>
        {menuOpen && (
          <div className="ide-tab-model-popover" role="dialog" aria-label="Tab 补全快模设置">
            <div className="ide-lsp-qf-head">Tab 补全独立快模通道</div>
            <label className="ide-bp-toggle">
              <input
                type="checkbox"
                checked={completionPrefs.enabled}
                onChange={(e) => onChangeCompletionPrefs({ ...completionPrefs, enabled: e.target.checked })}
              />
              <span>启用行内 Tab 幽灵字补全</span>
            </label>
            <label className="ide-bp-field">
              <span>指定低延迟补全模型（留空自动用轻量执行模）</span>
              <input
                type="text"
                list="ide-completion-model-list"
                value={customModel}
                placeholder="例如 deepseek-flash / qwen2.5-coder"
                onChange={(e) => setCustomModel(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') {
                    e.preventDefault();
                    onChangeCompletionPrefs({ ...completionPrefs, model: customModel.trim() });
                    setMenuOpen(false);
                  }
                }}
              />
              <datalist id="ide-completion-model-list">
                {modelOptions.map((m) => <option key={m} value={m} />)}
              </datalist>
            </label>
            <div className="ide-bp-popover-actions">
              <ActionButton size="xs" variant="ghost" onClick={() => { setCustomModel(''); onChangeCompletionPrefs({ ...completionPrefs, model: '' }); setMenuOpen(false); }}>
                恢复自动
              </ActionButton>
              <ActionButton size="xs" variant="primary" onClick={() => { onChangeCompletionPrefs({ ...completionPrefs, model: customModel.trim() }); setMenuOpen(false); }}>
                应用
              </ActionButton>
            </div>
          </div>
        )}
      </div>
    </>
  );
}

/** 聚合顶配编辑器能力：原地逐块 Accept/Reject、LSP Hover/QuickFix/实时标红、以及 Tab 快模通道。 */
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
  const [lspStatus, setLspStatus] = useState<LspServerStatusInfo[]>([]);
  const [quickFix, setQuickFix] = useState<LspQuickFixPayload | null>(null);
  const [completionPrefs, setCompletionPrefs] = useState<IdeCompletionPrefs>(readIdeCompletionPrefs);
  const [completionMeta, setCompletionMeta] = useState<CompletionLatencyMeta | null>(null);
  const completionPrefsRef = useRef(completionPrefs);
  completionPrefsRef.current = completionPrefs;

  const updateCompletionPrefs = useCallback((next: IdeCompletionPrefs) => {
    setCompletionPrefs(next);
    writeIdeCompletionPrefs(next);
  }, []);

  // 会话切换时拉取一次工作区 LSP 状态
  useEffect(() => {
    if (!sessionId) { setLspStatus([]); return; }
    let alive = true;
    void ideApi.lspStatus(sessionId).then((list) => { if (alive) setLspStatus(list); }).catch((e) => { void e; });
    return () => { alive = false; };
  }, [sessionId]);

  const activeBase = activeTab ? (activeTab.baseContent ?? activeTab.savedContent) : '';
  const activeContent = activeTab?.content ?? '';

  const inlineHunks = useMemo<InlineDiffHunk[]>(() => {
    if (!activeTab || activeDiffMode !== 'code' || activeLoading) return [];
    if (!activeBase || activeBase === activeContent) return [];
    return computeInlineDiffHunks(activeBase, activeContent);
  }, [activeTab, activeDiffMode, activeLoading, activeBase, activeContent]);

  // 将当前文件未决改动块同步到 CodeMirror 6 原地装饰器（供新挂起 EditorView 与增量更新复用）
  const syncHunksToView = useCallback((view: EditorView | null) => {
    if (!view || !activePath || activeLoading) return;
    if (activeDiffMode !== 'code' || inlineHunks.length === 0) {
      view.dispatch({ effects: setInlineHunkReviewEffect.of(null) });
    } else {
      view.dispatch({ effects: setInlineHunkReviewEffect.of({ baseContent: activeBase, hunks: inlineHunks }) });
    }
  }, [activePath, activeDiffMode, activeLoading, activeBase, inlineHunks]);

  useEffect(() => {
    syncHunksToView(viewRef.current);
  }, [viewRef, syncHunksToView]);

  // 实时输入态 LSP 编译诊断（仅在当前语言 LSP 可用时 450ms 防抖推送，绝不浪费请求）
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

  const acceptHunk = useCallback((hunk: InlineDiffHunk) => {
    if (!activePath) return;
    const tab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
    if (!tab) return;
    const nextBase = applyAcceptHunk(tab.baseContent ?? tab.savedContent, hunk);
    useIdeStore.getState().setTabBaseContent(activePath, nextBase);
    useIdeStore.getState().setNotice({ tone: 'ok', text: '已接受当前改动块' });
  }, [activePath]);

  const rejectHunk = useCallback((hunk: InlineDiffHunk) => {
    if (!activePath) return;
    const view = viewRef.current;
    const current = view ? view.state.doc.toString() : (useIdeStore.getState().tabs.find((t) => t.path === activePath)?.content ?? '');
    const reverted = applyRejectHunk(current, hunk);
    useIdeStore.getState().updateTabDraft(activePath, reverted);
    useIdeStore.getState().setNotice({ tone: 'info', text: '已撤销当前改动块' });
  }, [activePath, viewRef]);

  const acceptAllHunks = useCallback(() => {
    if (!activePath) return;
    const tab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
    if (!tab) return;
    useIdeStore.getState().setTabBaseContent(activePath, tab.content);
    useIdeStore.getState().setNotice({ tone: 'ok', text: '已接受当前文件全部改动' });
  }, [activePath]);

  const rejectAllHunks = useCallback(() => {
    if (!activePath) return;
    const tab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
    if (!tab) return;
    useIdeStore.getState().updateTabDraft(activePath, tab.baseContent ?? tab.savedContent);
    useIdeStore.getState().setNotice({ tone: 'info', text: '已撤销当前文件全部改动' });
  }, [activePath]);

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
    onQuickFix: (line, column, anchor) => {
      if (!sessionId || !activePath) return;
      const content = viewRef.current?.state.doc.toString();
      void ideApi.lspCodeActions(sessionId, { path: activePath, line, column, content })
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
    lspStatus, quickFix, setQuickFix, completionPrefs, completionPrefsRef, completionMeta, setCompletionMeta,
    updateCompletionPrefs, inlineHunks, syncHunksToView, acceptHunk, rejectHunk, acceptAllHunks, rejectAllHunks, jumpHunk,
    lspHandlers, applyQuickFixAction, refreshLiveDiagnostics
  };
}
