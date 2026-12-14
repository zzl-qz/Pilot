import { setDiagnostics } from '@codemirror/lint';
import { MergeView, goToNextChunk, goToPreviousChunk, unifiedMergeView } from '@codemirror/merge';
import { Compartment, EditorState, Prec } from '@codemirror/state';
import { EditorView, keymap } from '@codemirror/view';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api.js';
import { normalizePath } from '../../lib/diff.js';
import { errorInfo } from '../../lib/errors.js';
import type { BreakpointSpec, IdeDiagnostic } from '../../lib/ide/ide-api.js';
import { formatIdeShortcut, isMacPlatform } from '../../lib/ide/ide-keymap.js';
import {
  useIdeStore, type IdeBottomDockTab, type IdeDiffMode, type IdeFileViewMode,
  type IdeNotice, type IdeState, type IdeTab, type PausedLocation
} from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { buildPreviewPairPrompt, extractSelectedCodeSnippet, formatPathLineReference } from '../inspector/preview-pair.js';
import { ActionButton, EmptyState } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import { IdeBreakpointPopover, IdeGutterRunPopover, type BreakpointPopoverState } from './IdeGutterRunPopover.js';
import { IdeInlineEditOverlay, captureInlineEditTarget, type InlineEditTarget } from './IdeInlineEditOverlay.js';
import { IdeLspQuickFixPopover } from './IdeLspQuickFixPopover.js';
import {
  IdeHunkReviewBanner, IdeSelectionAiBar, useIdeTopSpecEditor
} from './IdeEditorTopSpecOverlays.js';
import { IdeEditorStatusBar, IdeEditorToolbar } from './IdeEditorChrome.js';
import { IdeFilePreviewPane } from './IdeFilePreviewPane.js';
import { IdeTabBar } from './IdeTabBar.js';
import { describeIdeFile } from './ide-file-types.js';
import { createTabCompletionExtension } from './ide-tab-completion.js';
import {
  buildDefaultImportFoldEffect, detectGutterRunnables, isImportBlockFolded, setGutterRunnablesEffect,
  type GutterRunClickPayload
} from './ide-code-folding.js';
import {
  claimIdeRevealMarker, createIdeBaseReadonlyExtensions, createIdeEditableExtensions, detectLanguageId,
  extractWordAtPosition, loadLanguageExtension, setBreakpointsEffect, setPausedLineEffect,
  toCodeMirrorDiagnostics, type BreakpointGutterHandlers, type IdeEditorNavHandlers, type IdeLanguageId
} from './codemirror-theme.js';
import './ide.css';
import './ide-top-spec.css';
import './ide-viewers.css';

type SelectionPromptKind = 'ask' | 'explain' | 'review' | 'revise';
interface SelectionSnapshot { startLine: number; endLine: number; chars: number; snippet: string }
interface CodeMirrorEditorProps { sessionId: string | null; workspace: string; onSendToChat?: (prompt: string) => void | Promise<void> }

const EMPTY_BREAKPOINTS: BreakpointSpec[] = [];
const EMPTY_DIAGNOSTICS: IdeDiagnostic[] = [];

export function buildIdeSelectionPrompt(
  kind: SelectionPromptKind,
  options: { path: string; start: number; end: number; snippet: string; instruction?: string }
): string {
  if (kind === 'revise') {
    const ref = formatPathLineReference(options.path, options.start, options.end);
    const note = (options.instruction || '').trim() || '请审视并提出或应用更安全、更简洁的修订方案，说明改动理由与边界保护。';
    return buildPreviewPairPrompt('ask', { ...options, question: `请针对 \`${ref}\` 执行修订：\n${note}` });
  }
  return buildPreviewPairPrompt(kind, {
    path: options.path, start: options.start, end: options.end, snippet: options.snippet, question: options.instruction
  });
}

export function CodeMirrorEditor({ sessionId, workspace, onSendToChat }: CodeMirrorEditorProps) {
  const tabs = useIdeStore((s: IdeState) => s.tabs);
  const activeTabPath = useIdeStore((s: IdeState) => s.activeTabPath);
  const keymapScheme = useIdeStore((s: IdeState) => s.keymap);
  const breakpointsMap = useIdeStore((s: IdeState) => s.breakpoints);
  const diagnosticsByFile = useIdeStore((s: IdeState) => s.diagnosticsByFile);
  const pausedLocation: PausedLocation | null = useIdeStore((s: IdeState) => s.pausedLocation);
  const notice: IdeNotice | null = useIdeStore((s: IdeState) => s.notice);
  const openDock = (tab: IdeBottomDockTab) => useIdeStore.getState().setBottomDock(true, tab);

  const activeTab: IdeTab | null = useMemo(
    () => tabs.find((item) => item.path === activeTabPath) ?? tabs[0] ?? null,
    [tabs, activeTabPath]
  );

  const fileBreakpoints = activeTab ? (breakpointsMap[activeTab.path] ?? EMPTY_BREAKPOINTS) : EMPTY_BREAKPOINTS;
  const fileDiagnostics = activeTab ? (diagnosticsByFile[activeTab.path] ?? EMPTY_DIAGNOSTICS) : EMPTY_DIAGNOSTICS;
  const pausedLineInTab = activeTab && pausedLocation && normalizePath(pausedLocation.path) === activeTab.path
    ? pausedLocation.line
    : null;

  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const mergeRef = useRef<MergeView | null>(null);
  const languageCompartment = useRef(new Compartment());
  const readOnlyCompartment = useRef(new Compartment());
  const applyingExternalRef = useRef(false);
  const latestContentRef = useRef('');
  const readOnlyRef = useRef(false);
  // 记录已消费的跳转请求：同一 tab 的 revealNonce 只允许强制定位/聚焦一次
  const consumedRevealRef = useRef<{ path: string; nonce: number } | null>(null);

  const [selection, setSelection] = useState<SelectionSnapshot | null>(null);
  const [askMode, setAskMode] = useState<'ask' | 'revise' | null>(null);
  const [askInput, setAskInput] = useState('');
  const [sendingAi, setSendingAi] = useState(false);
  const [inlineEdit, setInlineEdit] = useState<InlineEditTarget | null>(null);
  const openInlineEdit = useCallback((view: EditorView | null) => {
    if (view && !readOnlyRef.current) setInlineEdit(captureInlineEditTarget(view));
  }, []);
  const [bpPopover, setBpPopover] = useState<BreakpointPopoverState | null>(null);
  const [runPopover, setRunPopover] = useState<GutterRunClickPayload | null>(null);
  const [previewMetaText, setPreviewMetaText] = useState('');
  const importFoldPrefsRef = useRef<Map<string, boolean>>(new Map());

  const activePath = activeTab?.path ?? '';
  const activeDiffMode: IdeDiffMode = activeTab?.diffMode ?? 'code';
  const activeLoading = Boolean(activeTab?.loading);
  const descriptor = useMemo(
    () => describeIdeFile(activePath, activeTab ? {
      kind: activeTab.fileKind, mimeType: activeTab.mimeType, binary: activeTab.binary, truncated: activeTab.truncated
    } : undefined),
    [activePath, activeTab?.fileKind, activeTab?.mimeType, activeTab?.binary, activeTab?.truncated]
  );
  const isLargeTextStub = Boolean(activeTab && descriptor.kind === 'text' && activeTab.truncated && !activeTab.content);
  const isTextEditor = Boolean(activeTab && descriptor.kind === 'text' && !isLargeTextStub);
  const activeViewMode: IdeFileViewMode = isTextEditor
    ? (activeTab?.viewMode ?? descriptor.defaultViewMode)
    : 'preview';
  const shouldMountCodeMirror = Boolean(
    activePath && !activeLoading && isTextEditor && (activeDiffMode !== 'code' || activeViewMode !== 'preview')
  );
  const showCodeEditorPane = isTextEditor && (activeDiffMode !== 'code' || activeViewMode !== 'preview');
  const showPreviewPane = Boolean(activeTab && !activeLoading && (!isTextEditor || (activeDiffMode === 'code' && activeViewMode !== 'code')));
  const isSplitView = showCodeEditorPane && showPreviewPane;

  const activeReadOnly = Boolean(activeTab?.readOnly || !descriptor.editable);
  const activeBaseContent = activeTab ? (activeTab.baseContent ?? activeTab.savedContent) : '';
  const effectiveDiffBase = activeDiffMode === 'code' ? '' : activeBaseContent;
  latestContentRef.current = activeTab?.content ?? '';
  readOnlyRef.current = activeReadOnly;

  useEffect(() => { setPreviewMetaText(''); }, [activePath, activeTab?.loadRevision]);

  const errorCount = useMemo(() => fileDiagnostics.filter((d) => d.severity === 'error').length, [fileDiagnostics]);
  const warnCount = useMemo(() => fileDiagnostics.filter((d) => d.severity === 'warning').length, [fileDiagnostics]);
  const langId: IdeLanguageId | null = activeTab ? detectLanguageId(activeTab.path) : null;

  const topSpec = useIdeTopSpecEditor({
    sessionId, activeTab, activePath, activeDiffMode, activeLoading, langId, viewRef
  });
  const topSpecRef = useRef(topSpec);
  topSpecRef.current = topSpec;

  const dispatchPromptToChat = useCallback(async (kind: SelectionPromptKind, instruction?: string) => {
    if (!activeTab || !selection || sendingAi) return;
    const prompt = buildIdeSelectionPrompt(kind, {
      path: activeTab.path, start: selection.startLine, end: selection.endLine,
      snippet: selection.snippet, instruction
    });
    setSendingAi(true);
    try {
      if (onSendToChat) {
        await onSendToChat(prompt);
      } else {
        const mainStore = useStore.getState();
        if (mainStore.running || mainStore.cancelling || mainStore.pausing) {
          const composer = mainStore.composerApi;
          if (composer) {
            const existing = typeof composer.getText === 'function' ? composer.getText() : '';
            composer.appendText(existing.trim() ? `\n\n${prompt}` : prompt);
            composer.focus();
            mainStore.showNotice('当前任务运行中，已将代码指令填入主对话输入框');
          }
        } else {
          await mainStore.submitInput(prompt);
        }
      }
      setAskMode(null); setAskInput(''); setSelection(null);
      useIdeStore.getState().setNotice({ tone: 'ok', text: '已发送到 Pilot 主对话' });
    } catch (error) {
      void error;
      useIdeStore.getState().setNotice({ tone: 'danger', text: '发送到主对话失败，请稍后重试' });
    } finally {
      setSendingAi(false);
    }
  }, [activeTab, selection, sendingAi, onSendToChat]);

  const openBpEditor = useCallback((line: number, anchor: { top: number; left: number }) => {
    if (!activePath) return;
    const existing = (useIdeStore.getState().breakpoints[activePath] ?? []).find((item) => item.line === line);
    setBpPopover({
      line, top: anchor.top, left: anchor.left,
      condition: existing?.condition ?? '', logMessage: existing?.logMessage ?? '',
      enabled: existing?.enabled ?? true
    });
  }, [activePath]);

  const triggerDefinition = useCallback((view: EditorView, pos?: number) => {
    if (!sessionId || !activePath) return;
    const info = extractWordAtPosition(view.state.doc, pos ?? view.state.selection.main.head);
    if (!info.symbol) return;
    void useIdeStore.getState().resolveDefinition(sessionId, workspace, {
      path: activePath, line: info.line, column: info.column, symbol: info.symbol
    });
  }, [sessionId, workspace, activePath]);

  const triggerReferences = useCallback((view: EditorView) => {
    if (!sessionId || !activePath) return;
    const info = extractWordAtPosition(view.state.doc, view.state.selection.main.head);
    if (!info.symbol) return;
    void useIdeStore.getState().findReferences(sessionId, {
      path: activePath, line: info.line, column: info.column, symbol: info.symbol
    });
  }, [sessionId, activePath]);

  const destroyInstances = useCallback(() => {
    mergeRef.current?.destroy();
    mergeRef.current = null;
    if (viewRef.current) { viewRef.current.destroy(); viewRef.current = null; }
    if (hostRef.current) hostRef.current.innerHTML = '';
  }, []);

  useEffect(() => {
    const container = hostRef.current;
    if (!container || !shouldMountCodeMirror) {
      destroyInstances();
      return;
    }
    setSelection(null); setBpPopover(null); setRunPopover(null);
    destroyInstances();

    const updateListener = EditorView.updateListener.of((update) => {
      if (update.docChanged && !applyingExternalRef.current) {
        useIdeStore.getState().updateTabDraft(activePath, update.state.doc.toString());
      }
      if (update.selectionSet || update.docChanged) {
        const main = update.state.selection.main;
        const headLine = update.state.doc.lineAt(main.head);
        useIdeStore.getState().updateTabCursor(activePath, headLine.number, main.head - headLine.from + 1);
        if (main.empty) {
          setSelection(null);
        } else {
          const startLine = update.state.doc.lineAt(main.from).number;
          const endLine = update.state.doc.lineAt(main.to).number;
          const snippet = extractSelectedCodeSnippet(update.state.doc.toString().split('\n'), startLine, endLine, 80);
          setSelection({ startLine, endLine, chars: main.to - main.from, snippet });
        }
      }
    });

    const cmdClickHandler = EditorView.domEventHandlers({
      mousedown(event, view) {
        const modPressed = isMacPlatform() ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey;
        if (!modPressed || event.button !== 0 || event.shiftKey || event.altKey) return false;
        const pos = view.posAtCoords({ x: event.clientX, y: event.clientY });
        if (pos == null) return false;
        event.preventDefault();
        triggerDefinition(view, pos);
        return true;
      }
    });

    const bpHandlers: BreakpointGutterHandlers = {
      onToggle: (line) => useIdeStore.getState().toggleBreakpoint(activePath, line, { sessionId }),
      onEdit: openBpEditor
    };
    const navHandlers: IdeEditorNavHandlers = {
      onSave: () => { void useIdeStore.getState().saveActiveTab(sessionId, workspace, activePath); },
      onDefinition: (view) => triggerDefinition(view),
      onReferences: (view) => triggerReferences(view),
      onToggleBp: (view) => {
        const lineNo = view.state.doc.lineAt(view.state.selection.main.head).number;
        useIdeStore.getState().toggleBreakpoint(activePath, lineNo, { sessionId });
      },
      onOutline: () => useIdeStore.getState().setSearchModal('outline'),
      onRecent: () => useIdeStore.getState().setSearchModal('recent'),
      onGoToLine: () => useIdeStore.getState().setSearchModal('goto-line'),
      onFindInFiles: () => useIdeStore.getState().setSearchModal('find-in-files'),
      onCloseTab: () => useIdeStore.getState().closeTab(activePath)
    };

    const tabCompletion = createTabCompletionExtension({
      sessionId, workspace, path: activePath, language: detectLanguageId(activePath),
      enabled: () => !readOnlyRef.current && activeDiffMode === 'code' && topSpecRef.current.completionPrefsRef.current.enabled,
      model: () => topSpecRef.current.completionPrefsRef.current.model,
      onResult: (meta) => topSpecRef.current.setCompletionMeta(meta)
    });
    const inlineEditKeymap = Prec.high(keymap.of([{ key: 'Mod-k', run: (v) => { openInlineEdit(v); return true; } }]));
    const editableExtensions = createIdeEditableExtensions({
      keymapScheme, readOnly: readOnlyRef.current,
      languageCompartment: languageCompartment.current, readOnlyCompartment: readOnlyCompartment.current,
      breakpointHandlers: bpHandlers, navHandlers,
      onGutterRun: (payload) => { setBpPopover(null); topSpecRef.current.setQuickFix(null); setRunPopover(payload); },
      hunkReviewHandlers: { onAccept: (hunk) => topSpecRef.current.acceptHunk(hunk), onReject: (hunk) => topSpecRef.current.rejectHunk(hunk) },
      lspHandlers: {
        fetchHover: (line, col) => topSpecRef.current.lspHandlers.fetchHover(line, col),
        onQuickFix: (line, col, anchor) => { setBpPopover(null); setRunPopover(null); topSpecRef.current.lspHandlers.onQuickFix?.(line, col, anchor); }
      },
      extra: [cmdClickHandler, updateListener, tabCompletion, inlineEditKeymap]
    });

    if (activeDiffMode === 'split') {
      const mergeView = new MergeView({
        parent: container,
        a: { doc: effectiveDiffBase, extensions: createIdeBaseReadonlyExtensions(languageCompartment.current) },
        b: { doc: latestContentRef.current, extensions: editableExtensions },
        revertControls: 'a-to-b', highlightChanges: true, gutter: true
      });
      mergeRef.current = mergeView;
      viewRef.current = mergeView.b;
    } else {
      const extensions = activeDiffMode === 'inline'
        ? [...editableExtensions, unifiedMergeView({ original: effectiveDiffBase, highlightChanges: true, gutter: true, mergeControls: true })]
        : editableExtensions;
      viewRef.current = new EditorView({
        parent: container, state: EditorState.create({ doc: latestContentRef.current, extensions })
      });
    }
    if (viewRef.current) topSpecRef.current.syncHunksToView(viewRef.current);
    if (viewRef.current && activeDiffMode === 'code' && importFoldPrefsRef.current.get(activePath) !== false) {
      const currentTab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
      const focusLine = currentTab && currentTab.revealNonce > 0 ? currentTab.cursorLine : undefined;
      const foldEff = buildDefaultImportFoldEffect(viewRef.current.state.doc, focusLine);
      if (foldEff) viewRef.current.dispatch({ effects: foldEff });
    }
    return () => {
      if (viewRef.current && activeDiffMode === 'code') {
        const folded = isImportBlockFolded(viewRef.current.state);
        if (folded !== null) importFoldPrefsRef.current.set(activePath, folded);
      }
      setInlineEdit(null);
      destroyInstances();
    };
  }, [
    activePath, activeDiffMode, activeLoading, shouldMountCodeMirror, effectiveDiffBase,
    keymapScheme, sessionId, workspace, destroyInstances, openBpEditor, openInlineEdit, triggerDefinition, triggerReferences
  ]);

  useEffect(() => {
    viewRef.current?.dispatch({
      effects: readOnlyCompartment.current.reconfigure([
        EditorState.readOnly.of(activeReadOnly),
        EditorView.editable.of(!activeReadOnly)
      ])
    });
  }, [activeReadOnly, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);

  useEffect(() => {
    if (!shouldMountCodeMirror) return;
    let alive = true;
    void loadLanguageExtension(activePath).then((ext) => {
      if (!alive) return;
      const effect = languageCompartment.current.reconfigure(ext ?? []);
      viewRef.current?.dispatch({ effects: effect });
      mergeRef.current?.a.dispatch({ effects: effect });
    });
    return () => { alive = false; };
  }, [activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activeTab || activeTab.loading || !shouldMountCodeMirror) return;
    const current = view.state.doc.toString();
    if (current === activeTab.content) return;
    applyingExternalRef.current = true;
    try { view.dispatch({ changes: { from: 0, to: current.length, insert: activeTab.content } }); }
    finally { applyingExternalRef.current = false; }
  }, [activeTab?.content, activeTab?.loading, shouldMountCodeMirror]);

  useEffect(() => {
    const view = viewRef.current;
    if (view && activePath && shouldMountCodeMirror) view.dispatch({ effects: setBreakpointsEffect.of(fileBreakpoints) });
  }, [fileBreakpoints, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activePath || activeLoading || !shouldMountCodeMirror) return;
    view.dispatch({ effects: setGutterRunnablesEffect.of(detectGutterRunnables(activePath, view.state.doc)) });
  }, [activePath, activeTab?.content, activeDiffMode, activeLoading, shouldMountCodeMirror]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activePath || !shouldMountCodeMirror) return;
    if (pausedLineInTab != null && view.state.doc.lines > 0) {
      const clamped = Math.min(view.state.doc.lines, Math.max(1, pausedLineInTab));
      const pos = view.state.doc.line(clamped).from;
      view.dispatch({ effects: [setPausedLineEffect.of(clamped), EditorView.scrollIntoView(pos, { y: 'center' })] });
    } else {
      view.dispatch({ effects: setPausedLineEffect.of(null) });
    }
  }, [pausedLineInTab, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);

  useEffect(() => {
    const view = viewRef.current;
    if (view && activePath && shouldMountCodeMirror) view.dispatch(setDiagnostics(view.state, toCodeMirrorDiagnostics(view.state.doc, fileDiagnostics)));
  }, [fileDiagnostics, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);

  // 仅在 revealNonce 递增（搜索/诊断/跳转定位）时消费一次；依赖里刻意不含 cursorLine/cursorCol，
  // 否则用户输入、移动光标或拖拽选区都会再次触发居中滚动并折叠选区。
  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activeTab || activeTab.loading || !shouldMountCodeMirror || view.state.doc.lines === 0) return;
    const tab = useIdeStore.getState().tabs.find((item) => item.path === activeTab.path);
    if (!tab) return;
    const marker = claimIdeRevealMarker(consumedRevealRef.current, tab.path, tab.revealNonce);
    if (!marker) return;
    consumedRevealRef.current = marker;
    const lineInfo = view.state.doc.line(Math.min(view.state.doc.lines, Math.max(1, tab.cursorLine)));
    const pos = lineInfo.from + Math.min(lineInfo.length, Math.max(0, tab.cursorCol - 1));
    view.dispatch({ selection: { anchor: pos }, effects: EditorView.scrollIntoView(pos, { y: 'center' }) });
    view.focus();
  }, [activeTab?.path, activeTab?.revealNonce, activeTab?.loading, shouldMountCodeMirror]);

  const handleChunkStep = (direction: 'prev' | 'next') => {
    const view = viewRef.current;
    if (view) (direction === 'prev' ? goToPreviousChunk : goToNextChunk)(view);
  };

  const handleSaveBpPopover = () => {
    if (!bpPopover || !activePath) return;
    useIdeStore.getState().updateBreakpoint(
      activePath, bpPopover.line,
      { condition: bpPopover.condition, logMessage: bpPopover.logMessage, enabled: bpPopover.enabled },
      sessionId
    );
    setBpPopover(null);
  };

  const handleDeleteBpPopover = () => {
    if (!bpPopover || !activePath) return;
    if (fileBreakpoints.some((item) => item.line === bpPopover.line)) {
      useIdeStore.getState().toggleBreakpoint(activePath, bpPopover.line, { sessionId });
    }
    setBpPopover(null);
  };

  const handleOpenNative = useCallback((mode: 'open' | 'reveal') => {
    if (!activePath || (!sessionId && !workspace)) return;
    void api.openFileNative(sessionId, workspace, activePath, mode).then((res) => {
      if (!res) return;
      useIdeStore.getState().setNotice({
        tone: res.ok ? 'ok' : 'warn',
        text: res.ok ? res.message : [res.message, res.alternative].filter(Boolean).join(' ')
      });
    }).catch((err) => {
      useIdeStore.getState().setNotice({ tone: 'danger', text: errorInfo(err).message || '系统打开失败' });
    });
  }, [activePath, sessionId, workspace]);

  const handleDownload = useCallback(() => {
    if (!activePath || (!sessionId && !workspace) || typeof document === 'undefined') return;
    const href = api.fileRawUrl(sessionId, workspace, activePath, true);
    const link = document.createElement('a');
    link.href = href;
    link.download = activePath.split(/[\\/]/).pop() || '';
    link.style.display = 'none';
    document.body.append(link);
    link.click();
    link.remove();
  }, [activePath, sessionId, workspace]);

  const searchHint = formatIdeShortcut('search-everywhere', 'jetbrains');
  const findFilesHint = formatIdeShortcut('find-in-files', 'jetbrains');

  return (
    <section className="ide-editor-shell" aria-label="代码编辑器">
      <IdeTabBar tabs={tabs} activePath={activeTab?.path ?? null} />

      {activeTab ? (
        <>
          <IdeEditorToolbar
            sessionId={sessionId}
            workspace={workspace}
            activeTab={activeTab}
            descriptor={descriptor}
            langId={langId}
            activeViewMode={activeViewMode}
            activeDiffMode={activeDiffMode}
            isTextEditor={isTextEditor}
            isLargeTextStub={isLargeTextStub}
            errorCount={errorCount}
            warnCount={warnCount}
            onChunkStep={handleChunkStep}
            onOpenDock={openDock}
            onOpenNative={handleOpenNative}
            onDownload={handleDownload}
          />

          {activeTab.error && (
            <div className="ide-editor-banner" role="alert">
              <span>{activeTab.error}</span>
              <ActionButton size="xs" variant="secondary" onClick={() => { void useIdeStore.getState().openFile(sessionId, workspace, activeTab.path, { reload: true }); }}>重新加载</ActionButton>
            </div>
          )}

          {isTextEditor && activeDiffMode === 'code' && (
            <IdeHunkReviewBanner hunkCount={topSpec.inlineHunks.length} onPrev={() => topSpec.jumpHunk('prev')} onNext={() => topSpec.jumpHunk('next')} onAcceptAll={topSpec.acceptAllHunks} onRejectAll={topSpec.rejectAllHunks} />
          )}

          <div className="ide-editor-stage">
            {activeTab.loading ? (
              <div className="ide-editor-loading">正在加载 {activeTab.title}…</div>
            ) : (
              <div className={`ide-stage-split${isSplitView ? ' is-split' : ''}`}>
                <div className={`ide-editor-pane${showCodeEditorPane ? '' : ' is-hidden'}`}>
                  <div ref={hostRef} className="ide-cm-host" data-diff-mode={activeDiffMode} />
                </div>
                {showPreviewPane && (
                  <div className="ide-preview-pane" data-preview-category={descriptor.category}>
                    <IdeFilePreviewPane
                      tab={activeTab}
                      descriptor={descriptor}
                      sessionId={sessionId}
                      workspace={workspace}
                      onSendToChat={onSendToChat}
                      onOpenNative={handleOpenNative}
                      onDownload={handleDownload}
                      onMetaText={setPreviewMetaText}
                    />
                  </div>
                )}
              </div>
            )}

            {showCodeEditorPane && (
              <>
                <IdeBreakpointPopover value={bpPopover} onChange={setBpPopover} onSave={handleSaveBpPopover} onDelete={handleDeleteBpPopover} onClose={() => setBpPopover(null)} />
                <IdeGutterRunPopover sessionId={sessionId} filePath={activePath} target={runPopover} onClose={() => setRunPopover(null)} />
                {inlineEdit && (
                  <IdeInlineEditOverlay
                    sessionId={sessionId} filePath={activeTab.path} language={detectLanguageId(activeTab.path) ?? 'text'}
                    {...inlineEdit}
                    onAccept={(replacement) => {
                      const view = viewRef.current;
                      if (view) { view.dispatch({ changes: { from: inlineEdit.from, to: inlineEdit.to, insert: replacement }, selection: { anchor: inlineEdit.from + replacement.length } }); view.focus(); }
                      setInlineEdit(null);
                      useIdeStore.getState().setNotice({ tone: 'ok', text: '已应用行内 AI 改写（可撤回或手动保存）' });
                    }}
                    onClose={() => { setInlineEdit(null); viewRef.current?.focus(); }}
                  />
                )}
                <IdeLspQuickFixPopover
                  payload={topSpec.quickFix}
                  onApply={topSpec.applyQuickFixAction}
                  onAskPilot={onSendToChat && topSpec.quickFix ? () => {
                    const ln = topSpec.quickFix!.line;
                    topSpec.setQuickFix(null);
                    void onSendToChat(`请检查并修复 \`${activeTab.path}:${ln}\` 处的编译或代码问题。`);
                  } : undefined}
                  onClose={() => topSpec.setQuickFix(null)}
                />
                {selection && (
                  <IdeSelectionAiBar
                    filePath={activeTab.path} startLine={selection.startLine} endLine={selection.endLine}
                    readOnly={activeReadOnly} sendingAi={sendingAi} askMode={askMode} askInput={askInput}
                    onAskModeChange={setAskMode} onAskInputChange={setAskInput}
                    onInlineEdit={() => openInlineEdit(viewRef.current)}
                    onDispatch={(kind, text) => { void dispatchPromptToChat(kind, text); }}
                    onDismiss={() => { setSelection(null); setAskMode(null); }}
                  />
                )}
              </>
            )}
          </div>

          <IdeEditorStatusBar
            activeTab={activeTab}
            descriptor={descriptor}
            isTextEditor={isTextEditor}
            langId={langId}
            selectionChars={selection ? selection.chars : null}
            breakpointCount={fileBreakpoints.length}
            pausedLineInTab={pausedLineInTab}
            notice={notice}
            previewMetaText={previewMetaText}
            topSpec={topSpec}
            onOpenDock={openDock}
          />
        </>
      ) : (
        <EmptyState
          title="尚未打开代码文件"
          description={`双击 Shift (${searchHint}) 万能搜索文件或符号，按 ${findFilesHint} 全局搜代码，或从左侧项目树选择文件开始阅读与调试。`}
          icon={<Icon name="code" />}
          action={(
            <div className="ide-empty-actions">
              <ActionButton size="sm" variant="primary" onClick={() => useIdeStore.getState().setSearchModal('everywhere')}>
                万能搜索 ({searchHint})
              </ActionButton>
              <ActionButton
                size="sm"
                variant="secondary"
                icon={<IdeIcon name="find-in-files" colored />}
                onClick={() => useIdeStore.getState().setSearchModal('find-in-files')}
              >
                全局搜代码 ({findFilesHint})
              </ActionButton>
            </div>
          )}
        />
      )}
    </section>
  );
}
