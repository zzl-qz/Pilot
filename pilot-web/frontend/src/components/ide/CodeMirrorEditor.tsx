import { setDiagnostics } from '@codemirror/lint';
import { MergeView, goToNextChunk, goToPreviousChunk, unifiedMergeView } from '@codemirror/merge';
import { Compartment, EditorState, Prec } from '@codemirror/state';
import { EditorView, keymap } from '@codemirror/view';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { normalizePath } from '../../lib/diff.js';
import type { BreakpointSpec, IdeDiagnostic } from '../../lib/ide/ide-api.js';
import { formatIdeShortcut, formatShortcutSpec, isMacPlatform } from '../../lib/ide/ide-keymap.js';
import {
  useIdeStore, type IdeBottomDockTab, type IdeDiffMode, type IdeNotice,
  type IdeState, type IdeTab, type PausedLocation
} from '../../lib/ide/ide-store.js';
import { useStore } from '../../store.js';
import { Icon } from '../Icon.js';
import { buildPreviewPairPrompt, extractSelectedCodeSnippet, formatPathLineReference } from '../inspector/preview-pair.js';
import { ActionButton, EmptyState, IconActionButton, StatusPill } from '../ui/index.js';
import { IdeFileIcon, IdeIcon } from './IdeIcons.js';
import { IdeBreakpointPopover, IdeGutterRunPopover, type BreakpointPopoverState } from './IdeGutterRunPopover.js';
import { IdeInlineEditOverlay, captureInlineEditTarget, type InlineEditTarget } from './IdeInlineEditOverlay.js';
import { IdeLspQuickFixPopover } from './IdeLspQuickFixPopover.js';
import {
  IdeHunkReviewBanner, IdeSelectionAiBar, IdeStatusTopSpecControls, useIdeTopSpecEditor
} from './IdeEditorTopSpecOverlays.js';
import { IdeTabBar } from './IdeTabBar.js';
import { splitBreadcrumbPath } from './ide-scroll-strip.js';
import { createTabCompletionExtension } from './ide-tab-completion.js';
import {
  buildDefaultImportFoldEffect, detectGutterRunnables, isImportBlockFolded, setGutterRunnablesEffect,
  type GutterRunClickPayload
} from './ide-code-folding.js';
import {
  createIdeBaseReadonlyExtensions, createIdeEditableExtensions, detectLanguageId,
  extractWordAtPosition, loadLanguageExtension, setBreakpointsEffect, setPausedLineEffect,
  toCodeMirrorDiagnostics, type BreakpointGutterHandlers, type IdeEditorNavHandlers, type IdeLanguageId
} from './codemirror-theme.js';
import './ide.css';
import './ide-top-spec.css';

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
    path: options.path,
    start: options.start,
    end: options.end,
    snippet: options.snippet,
    question: options.instruction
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
  const importFoldPrefsRef = useRef<Map<string, boolean>>(new Map());

  const activePath = activeTab?.path ?? '';
  const activeDiffMode: IdeDiffMode = activeTab?.diffMode ?? 'code';
  const activeReadOnly = Boolean(activeTab?.readOnly);
  const activeLoading = Boolean(activeTab?.loading);
  const activeBaseContent = activeTab ? (activeTab.baseContent ?? activeTab.savedContent) : '';
  const effectiveDiffBase = activeDiffMode === 'code' ? '' : activeBaseContent;
  latestContentRef.current = activeTab?.content ?? '';
  readOnlyRef.current = activeReadOnly;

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
      setAskMode(null);
      setAskInput('');
      setSelection(null);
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
    if (viewRef.current) {
      viewRef.current.destroy();
      viewRef.current = null;
    }
    if (hostRef.current) hostRef.current.innerHTML = '';
  }, []);

  useEffect(() => {
    const container = hostRef.current;
    if (!container || !activePath || activeLoading) {
      destroyInstances();
      return;
    }
    setSelection(null);
    setBpPopover(null);
    setRunPopover(null);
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
      keymapScheme,
      readOnly: readOnlyRef.current,
      languageCompartment: languageCompartment.current,
      readOnlyCompartment: readOnlyCompartment.current,
      breakpointHandlers: bpHandlers,
      navHandlers,
      onGutterRun: (payload) => { setBpPopover(null); topSpecRef.current.setQuickFix(null); setRunPopover(payload); },
      hunkReviewHandlers: {
        onAccept: (hunk) => topSpecRef.current.acceptHunk(hunk),
        onReject: (hunk) => topSpecRef.current.rejectHunk(hunk)
      },
      lspHandlers: {
        fetchHover: (line, col) => topSpecRef.current.lspHandlers.fetchHover(line, col),
        onQuickFix: (line, col, anchor) => {
          setBpPopover(null);
          setRunPopover(null);
          topSpecRef.current.lspHandlers.onQuickFix?.(line, col, anchor);
        }
      },
      extra: [cmdClickHandler, updateListener, tabCompletion, inlineEditKeymap]
    });

    if (activeDiffMode === 'split') {
      const mergeView = new MergeView({
        parent: container,
        a: { doc: effectiveDiffBase, extensions: createIdeBaseReadonlyExtensions(languageCompartment.current) },
        b: { doc: latestContentRef.current, extensions: editableExtensions },
        revertControls: 'a-to-b',
        highlightChanges: true,
        gutter: true
      });
      mergeRef.current = mergeView;
      viewRef.current = mergeView.b;
    } else {
      const extensions = activeDiffMode === 'inline'
        ? [...editableExtensions, unifiedMergeView({ original: effectiveDiffBase, highlightChanges: true, gutter: true, mergeControls: true })]
        : editableExtensions;
      viewRef.current = new EditorView({
        parent: container,
        state: EditorState.create({ doc: latestContentRef.current, extensions })
      });
    }
    // 立即同步原地逐块 Accept/Reject 装饰器到刚挂载的 EditorView（避免先跑子 hook useEffect 时 viewRef 尚未就绪）
    if (viewRef.current) topSpecRef.current.syncHunksToView(viewRef.current);
    // JetBrains IDEA 习惯：打开或切回代码文件时默认保持顶部 import 块收起；若用户曾手动展开则记住展开偏好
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
    activePath, activeDiffMode, activeLoading, effectiveDiffBase,
    keymapScheme, sessionId, workspace, destroyInstances, openBpEditor, openInlineEdit, triggerDefinition, triggerReferences
  ]);

  useEffect(() => {
    viewRef.current?.dispatch({
      effects: readOnlyCompartment.current.reconfigure([
        EditorState.readOnly.of(activeReadOnly),
        EditorView.editable.of(!activeReadOnly)
      ])
    });
  }, [activeReadOnly, activePath, activeDiffMode, activeLoading]);

  useEffect(() => {
    if (!activePath || activeLoading) return;
    let alive = true;
    void loadLanguageExtension(activePath).then((ext) => {
      if (!alive) return;
      const effect = languageCompartment.current.reconfigure(ext ?? []);
      viewRef.current?.dispatch({ effects: effect });
      mergeRef.current?.a.dispatch({ effects: effect });
    });
    return () => { alive = false; };
  }, [activePath, activeDiffMode, activeLoading]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activeTab || activeTab.loading) return;
    const current = view.state.doc.toString();
    if (current === activeTab.content) return;
    applyingExternalRef.current = true;
    try { view.dispatch({ changes: { from: 0, to: current.length, insert: activeTab.content } }); }
    finally { applyingExternalRef.current = false; }
  }, [activeTab?.content, activeTab?.loading]);

  useEffect(() => {
    const view = viewRef.current;
    if (view && activePath) view.dispatch({ effects: setBreakpointsEffect.of(fileBreakpoints) });
  }, [fileBreakpoints, activePath, activeDiffMode, activeLoading]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activePath || activeLoading) return;
    const runnables = detectGutterRunnables(activePath, view.state.doc);
    view.dispatch({ effects: setGutterRunnablesEffect.of(runnables) });
  }, [activePath, activeTab?.content, activeDiffMode, activeLoading]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activePath) return;
    if (pausedLineInTab != null && view.state.doc.lines > 0) {
      const clamped = Math.min(view.state.doc.lines, Math.max(1, pausedLineInTab));
      const pos = view.state.doc.line(clamped).from;
      view.dispatch({ effects: [setPausedLineEffect.of(clamped), EditorView.scrollIntoView(pos, { y: 'center' })] });
    } else {
      view.dispatch({ effects: setPausedLineEffect.of(null) });
    }
  }, [pausedLineInTab, activePath, activeDiffMode, activeLoading]);

  useEffect(() => {
    const view = viewRef.current;
    if (view && activePath) view.dispatch(setDiagnostics(view.state, toCodeMirrorDiagnostics(view.state.doc, fileDiagnostics)));
  }, [fileDiagnostics, activePath, activeDiffMode, activeLoading]);

  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activeTab || activeTab.loading || activeTab.revealNonce <= 0 || view.state.doc.lines === 0) return;
    const lineInfo = view.state.doc.line(Math.min(view.state.doc.lines, Math.max(1, activeTab.cursorLine)));
    const pos = lineInfo.from + Math.min(lineInfo.length, Math.max(0, activeTab.cursorCol - 1));
    view.dispatch({ selection: { anchor: pos }, effects: EditorView.scrollIntoView(pos, { y: 'center' }) });
    view.focus();
  }, [activeTab?.revealNonce, activeTab?.cursorLine, activeTab?.cursorCol, activeTab?.loading]);

  const handleChunkStep = (direction: 'prev' | 'next') => {
    const view = viewRef.current;
    if (!view) return;
    (direction === 'prev' ? goToPreviousChunk : goToNextChunk)(view);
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

  const lineEnding = activeTab?.content.includes('\r\n') ? 'CRLF' : 'LF';
  const searchHint = formatIdeShortcut('search-everywhere', 'jetbrains');
  const findFilesHint = formatIdeShortcut('find-in-files', 'jetbrains');
  const outlineHint = formatIdeShortcut('file-structure', 'jetbrains');
  const gotoHint = formatIdeShortcut('goto-line', 'jetbrains');
  const saveHint = formatShortcutSpec('Mod+S');
  const shortcutsHint = formatShortcutSpec('Mod+/');
  const breadcrumb = activeTab ? splitBreadcrumbPath(activeTab.path) : { dir: '', name: '' };

  return (
    <section className="ide-editor-shell" aria-label="代码编辑器">
      <IdeTabBar tabs={tabs} activePath={activeTab?.path ?? null} />

      {activeTab ? (
        <>
          <header className="ide-editor-toolbar">
            <div className="ide-toolbar-crumb" title={activeTab.path}>
              <IdeFileIcon name={activeTab.title} />
              <span className="ide-crumb-path">
                {breadcrumb.dir && <span className="ide-crumb-dir">{breadcrumb.dir}/</span>}
                <span className="ide-crumb-name">{breadcrumb.name}</span>
              </span>
              {langId && <StatusPill tone="neutral" mono size="sm">{langId}</StatusPill>}
              {activeTab.readOnly && <StatusPill tone="warn" size="sm">只读</StatusPill>}
              {(errorCount > 0 || warnCount > 0) && (
                <ActionButton size="xs" variant="subtle" className="ide-diag-trigger" onClick={() => openDock('problems')}>
                  {errorCount > 0 ? `${errorCount} 错误` : ''}{errorCount > 0 && warnCount > 0 ? ' · ' : ''}{warnCount > 0 ? `${warnCount} 警告` : ''}
                </ActionButton>
              )}
            </div>
            <div className="ide-toolbar-actions">
              <div className="ide-mode-group" role="group" aria-label="编辑与对比视图">
                <ActionButton size="xs" variant="ghost" active={activeDiffMode === 'code'} onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'code')}>代码</ActionButton>
                <ActionButton size="xs" variant="ghost" active={activeDiffMode === 'split'} onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'split')}>并排 Diff</ActionButton>
                <ActionButton size="xs" variant="ghost" active={activeDiffMode === 'inline'} onClick={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'inline')}>行内 Diff</ActionButton>
              </div>
              {activeDiffMode !== 'code' && (
                <div className="ide-chunk-nav">
                  <ActionButton size="xs" variant="subtle" onClick={() => handleChunkStep('prev')}>上一处</ActionButton>
                  <ActionButton size="xs" variant="subtle" onClick={() => handleChunkStep('next')}>下一处</ActionButton>
                </div>
              )}
              <ActionButton size="xs" variant="subtle" title={`万能搜索 (${searchHint})`} onClick={() => useIdeStore.getState().setSearchModal('everywhere')}>搜索 {searchHint}</ActionButton>
              <ActionButton size="xs" variant="subtle" title={`文件结构大纲 (${outlineHint})`} onClick={() => useIdeStore.getState().setSearchModal('outline')}>大纲</ActionButton>
              <ActionButton size="xs" variant="primary" disabled={!activeTab.dirty || activeTab.readOnly || activeTab.saving} title={`保存文件 (${saveHint})`} onClick={() => { void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path); }}>
                {activeTab.saving ? '保存中…' : '保存'}
              </ActionButton>
              <IconActionButton size="xs" variant="ghost" label="重新加载文件" title="从磁盘重新加载" icon={<Icon name="refresh" />} onClick={() => { void useIdeStore.getState().openFile(sessionId, workspace, activeTab.path, { reload: true }); }} />
            </div>
          </header>

          {activeTab.error && (
            <div className="ide-editor-banner" role="alert">
              <span>{activeTab.error}</span>
              <ActionButton size="xs" variant="secondary" onClick={() => { void useIdeStore.getState().openFile(sessionId, workspace, activeTab.path, { reload: true }); }}>重新加载</ActionButton>
            </div>
          )}

          {activeDiffMode === 'code' && (
            <IdeHunkReviewBanner hunkCount={topSpec.inlineHunks.length} onPrev={() => topSpec.jumpHunk('prev')} onNext={() => topSpec.jumpHunk('next')} onAcceptAll={topSpec.acceptAllHunks} onRejectAll={topSpec.rejectAllHunks} />
          )}

          <div className="ide-editor-stage">
            {activeTab.loading ? <div className="ide-editor-loading">正在加载 {activeTab.title}…</div> : <div ref={hostRef} className="ide-cm-host" data-diff-mode={activeDiffMode} />}

            <IdeBreakpointPopover value={bpPopover} onChange={setBpPopover} onSave={handleSaveBpPopover} onDelete={handleDeleteBpPopover} onClose={() => setBpPopover(null)} />
            <IdeGutterRunPopover sessionId={sessionId} filePath={activePath} target={runPopover} onClose={() => setRunPopover(null)} />

            {inlineEdit && activeTab && (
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
          </div>

          <footer className="ide-editor-status">
            <div className="ide-status-left">
              <ActionButton size="xs" variant="ghost" className="ide-status-btn" title={`跳转到行:列 (${gotoHint})`} onClick={() => useIdeStore.getState().setSearchModal('goto-line')}>
                Ln {activeTab.cursorLine}, Col {activeTab.cursorCol}
              </ActionButton>
              {selection && <span>已选 {selection.chars} 字符</span>}
              <ActionButton size="xs" variant="ghost" className="ide-status-btn" title="查看并管理当前工作区断点" onClick={() => openDock('debug')}>
                断点 {fileBreakpoints.length}
              </ActionButton>
              {pausedLineInTab != null && <StatusPill tone="warn" size="sm">已暂停于 L{pausedLineInTab}</StatusPill>}
              {notice && <span className={`ide-status-notice is-${notice.tone}`}>{notice.text}</span>}
            </div>
            <div className="ide-status-right">
              <IdeStatusTopSpecControls
                langId={langId}
                lspStatus={topSpec.lspStatus}
                completionPrefs={topSpec.completionPrefs}
                completionMeta={topSpec.completionMeta}
                onChangeCompletionPrefs={topSpec.updateCompletionPrefs}
                onRefreshLiveDiagnostics={topSpec.refreshLiveDiagnostics}
              />
              <span className="ide-status-meta">UTF-8</span>
              <span className="ide-status-meta">{lineEnding}</span>
              <ActionButton size="xs" variant="ghost" className="ide-status-btn" icon={<IdeIcon name="keyboard" />} title={`查看 JetBrains IDEA 快捷键速查表 (${shortcutsHint})`} onClick={() => useStore.getState().setUi({ shortcutsOpen: true })}>
                IDEA 快捷键 {shortcutsHint}
              </ActionButton>
            </div>
          </footer>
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
