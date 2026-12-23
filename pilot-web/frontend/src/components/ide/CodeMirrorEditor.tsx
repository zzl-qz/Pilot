import { setDiagnostics } from '@codemirror/lint';
import { MergeView, goToNextChunk, goToPreviousChunk, unifiedMergeView } from '@codemirror/merge';
import { Compartment, EditorState, Prec, Text } from '@codemirror/state';
import { EditorView, keymap } from '@codemirror/view';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { normalizePath } from '../../lib/diff.js';
import type { BreakpointSpec, IdeDiagnostic } from '../../lib/ide/ide-api.js';
import { formatIdeShortcut, isMacPlatform, type IdeKeymapScheme } from '../../lib/ide/ide-keymap.js';
import {
  useIdeStore, type IdeBottomDockTab, type IdeDiffMode, type IdeFileViewMode,
  type IdeNotice, type IdeState, type IdeTab, type PausedLocation
} from '../../lib/ide/ide-store.js';
import { Icon } from '../Icon.js';
import { buildPreviewPairPrompt, formatPathLineReference } from '../inspector/preview-pair.js';
import { ActionButton, EmptyState } from '../ui/index.js';
import { IdeIcon } from './IdeIcons.js';
import { IdeBreakpointPopover, IdeGutterRunPopover, type BreakpointPopoverState } from './IdeGutterRunPopover.js';
import { IdeInlineEditOverlay, captureInlineEditTarget, type InlineEditTarget } from './IdeInlineEditOverlay.js';
import { IdeLspQuickFixPopover } from './IdeLspQuickFixPopover.js';
import { IdeFileStateBanner, IdeHunkReviewBanner, IdeSelectionAiBar, computeMinimalTextChange, useIdeTopSpecEditor } from './IdeEditorTopSpecOverlays.js';
import { IdeEditorStatusBar, IdeEditorToolbar } from './IdeEditorChrome.js';
import { IdeFilePreviewPane } from './IdeFilePreviewPane.js';
import { IdeTabBar } from './IdeTabBar.js';
import { describeIdeFile } from './ide-file-types.js';
import { isActiveRunStatus } from './ide-helpers.js';
import { buildDefaultImportFoldEffect, detectGutterRunnables, isImportBlockFolded, setGutterRunnablesEffect, type GutterRunClickPayload } from './ide-code-folding.js';
import {
  claimIdeRevealMarker, createIdeBaseReadonlyExtensions, createIdeEditableExtensions, detectLanguageId,
  extractWordAtPosition, loadLanguageExtension, resolveSelectionAnchor, setBreakpointsEffect,
  setPausedLineEffect, sliceDocLineSnippet, toCodeMirrorDiagnostics,
  type BreakpointGutterHandlers, type IdeEditorNavHandlers, type IdeLanguageId
} from './codemirror-theme.js';
import { openReplacePanel } from './ide-auto-brackets.js';
import { revealDocLineEffect, setDocCommentLanguageEffect, setDocCommentsEnabledEffect, setDocMarkerRulesEffect } from './ide-doc-comment-render.js';
import { scanCommentMarkersInDoc } from './ide-doc-markers.js';
import { createIndentSpecExtension, cycleIndentSpec, detectFileIndent, type IndentSpec } from './ide-indentation.js';
import { dispatchPromptToPilot, downloadWorkspaceFile, extractSingleLineSelection, triggerNativeFileOpen } from './ide-tree-helpers.js';
import './ide.css';
import './ide-doc-comments.css';
import './ide-top-spec.css';
import './ide-viewers.css';

type SelectionPromptKind = 'ask' | 'explain' | 'review' | 'revise';
interface SelectionSnapshot {
  startLine: number; endLine: number; chars: number; snippet: string; anchor: { top: number; left: number } | null;
}
interface CachedTabEditorState { state: EditorState; scrollTop: number; keymapScheme: IdeKeymapScheme }
interface CodeMirrorEditorProps { sessionId: string | null; workspace: string; onSendToChat?: (prompt: string) => void | Promise<void> }

const EMPTY_BREAKPOINTS: BreakpointSpec[] = [];
const EMPTY_DIAGNOSTICS: IdeDiagnostic[] = [];
const MAX_STATE_CACHE = 16;
const SELECTION_DEBOUNCE_MS = 110;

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
  const autoSave = useIdeStore((s: IdeState) => s.autoSave);
  const wordWrap = useIdeStore((s: IdeState) => s.wordWrap);
  const renderDocComments = useIdeStore((s: IdeState) => s.renderDocComments);
  const docMarkerRules = useIdeStore((s: IdeState) => s.docMarkerRules);
  const replaceRequestNonce = useIdeStore((s: IdeState) => s.replaceRequestNonce);
  const breakpointsMap = useIdeStore((s: IdeState) => s.breakpoints);
  const diagnosticsByFile = useIdeStore((s: IdeState) => s.diagnosticsByFile);
  const allDiagnostics = useIdeStore((s: IdeState) => s.diagnostics);
  const activeRuns = useIdeStore((s: IdeState) => s.activeRuns);
  const activeDebugId = useIdeStore((s: IdeState) => s.activeDebugId);
  const bottomDockOpen = useIdeStore((s: IdeState) => s.bottomDockOpen);
  const bottomDockTab = useIdeStore((s: IdeState) => s.bottomDockTab);
  const pausedLocation: PausedLocation | null = useIdeStore((s: IdeState) => s.pausedLocation);
  const notice: IdeNotice | null = useIdeStore((s: IdeState) => s.notice);

  const openDock = useCallback((tab: IdeBottomDockTab) => {
    const ide = useIdeStore.getState();
    ide.setBottomDock(true, tab);
    if (tab === 'problems' && sessionId && ide.diagnostics.length === 0 && !ide.diagnosticsLoading) void ide.loadDiagnostics(sessionId);
  }, [sessionId]);
  const toggleDock = useCallback((tab: IdeBottomDockTab) => {
    const ide = useIdeStore.getState();
    if (ide.bottomDockOpen && ide.bottomDockTab === tab) ide.setBottomDock(false); else openDock(tab);
  }, [openDock]);
  const activeTab: IdeTab | null = useMemo(() => tabs.find((item) => item.path === activeTabPath) ?? tabs[0] ?? null, [tabs, activeTabPath]);

  const fileBreakpoints = activeTab ? (breakpointsMap[activeTab.path] ?? EMPTY_BREAKPOINTS) : EMPTY_BREAKPOINTS;
  const fileDiagnostics = activeTab ? (diagnosticsByFile[activeTab.path] ?? EMPTY_DIAGNOSTICS) : EMPTY_DIAGNOSTICS;
  const pausedLineInTab = activeTab && pausedLocation && normalizePath(pausedLocation.path) === activeTab.path ? pausedLocation.line : null;

  const stageRef = useRef<HTMLDivElement | null>(null);
  const hostRef = useRef<HTMLDivElement | null>(null);
  const viewRef = useRef<EditorView | null>(null);
  const mergeRef = useRef<MergeView | null>(null);
  const languageCompartment = useRef(new Compartment());
  const readOnlyCompartment = useRef(new Compartment());
  const wordWrapCompartment = useRef(new Compartment());
  const indentCompartment = useRef(new Compartment());
  const applyingExternalRef = useRef(false);
  const latestContentRef = useRef('');
  const readOnlyRef = useRef(false);
  const wordWrapRef = useRef(wordWrap);
  const renderDocCommentsRef = useRef(renderDocComments);
  const docMarkerRulesRef = useRef(docMarkerRules);
  const lastReplaceNonceRef = useRef(replaceRequestNonce);
  const stateCacheRef = useRef<Map<string, CachedTabEditorState>>(new Map());
  const selectionTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const importFoldPrefsRef = useRef<Map<string, boolean>>(new Map());
  const tabIndentOverridesRef = useRef<Map<string, IndentSpec>>(new Map());
  // 记录已消费的跳转请求：同一 tab 的 revealNonce 只允许强制定位/聚焦一次
  const consumedRevealRef = useRef<{ path: string; nonce: number } | null>(null);

  const [selection, setSelection] = useState<SelectionSnapshot | null>(null);
  const [askOpen, setAskOpen] = useState(false);
  const [askInput, setAskInput] = useState('');
  const [sendingAi, setSendingAi] = useState(false);
  const [inlineEdit, setInlineEdit] = useState<InlineEditTarget | null>(null);
  const [bpPopover, setBpPopover] = useState<BreakpointPopoverState | null>(null);
  const [runPopover, setRunPopover] = useState<GutterRunClickPayload | null>(null);
  const [previewMetaText, setPreviewMetaText] = useState('');
  const [closeRequest, setCloseRequest] = useState<{ path: string; nonce: number } | null>(null);
  const [indentVersion, setIndentVersion] = useState(0);
  const openInlineEdit = useCallback((v: EditorView | null) => { if (v && !readOnlyRef.current) setInlineEdit(captureInlineEditTarget(v)); }, []);
  const activePath = activeTab?.path ?? '';
  const activeDiffMode: IdeDiffMode = activeTab?.diffMode ?? 'code';
  const activeLoading = Boolean(activeTab?.loading);
  const descriptor = useMemo(() => describeIdeFile(activePath, activeTab ? { kind: activeTab.fileKind, mimeType: activeTab.mimeType, binary: activeTab.binary, truncated: activeTab.truncated } : undefined), [activePath, activeTab?.fileKind, activeTab?.mimeType, activeTab?.binary, activeTab?.truncated]);
  const isLargeTextStub = Boolean(activeTab && descriptor.kind === 'text' && activeTab.truncated && !activeTab.content);
  const isTextEditor = Boolean(activeTab && descriptor.kind === 'text' && !isLargeTextStub);
  const activeViewMode: IdeFileViewMode = isTextEditor ? (activeTab?.viewMode ?? descriptor.defaultViewMode) : 'preview';
  const shouldMountCodeMirror = Boolean(activePath && !activeLoading && isTextEditor && (activeDiffMode !== 'code' || activeViewMode !== 'preview'));
  const showCodeEditorPane = isTextEditor && (activeDiffMode !== 'code' || activeViewMode !== 'preview');
  const showPreviewPane = Boolean(activeTab && !activeLoading && (!isTextEditor || (activeDiffMode === 'code' && activeViewMode !== 'code')));
  const isSplitView = showCodeEditorPane && showPreviewPane;
  const activeReadOnly = Boolean(activeTab?.readOnly || !descriptor.editable);
  const activeBaseContent = activeTab ? (activeTab.baseContent ?? activeTab.savedContent) : '';
  const effectiveDiffBase = activeDiffMode === 'code' ? '' : activeBaseContent;
  const hasDiff = Boolean(activeTab && ((activeTab.baseContent !== null && activeTab.baseContent !== activeTab.content) || activeTab.dirty || activeTab.externalChanged || activeTab.conflict));
  latestContentRef.current = activeTab?.content ?? ''; readOnlyRef.current = activeReadOnly; wordWrapRef.current = wordWrap; renderDocCommentsRef.current = renderDocComments; docMarkerRulesRef.current = docMarkerRules;

  useEffect(() => { setPreviewMetaText(''); }, [activePath, activeTab?.loadRevision]);
  useEffect(() => { stateCacheRef.current.clear(); importFoldPrefsRef.current.clear(); tabIndentOverridesRef.current.clear(); }, [workspace]);
  useEffect(() => {
    const openPaths = new Set(tabs.map((t) => t.path));
    for (const key of stateCacheRef.current.keys()) if (!openPaths.has(key)) stateCacheRef.current.delete(key);
    for (const key of tabIndentOverridesRef.current.keys()) if (!openPaths.has(key)) tabIndentOverridesRef.current.delete(key);
  }, [tabs]);
  useEffect(() => {
    if (!notice || notice.tone === 'danger') return;
    const timer = setTimeout(() => { if (useIdeStore.getState().notice === notice) useIdeStore.getState().setNotice(null); }, 3200);
    return () => clearTimeout(timer);
  }, [notice]);

  const errorCount = useMemo(() => fileDiagnostics.filter((d) => d.severity === 'error').length, [fileDiagnostics]);
  const warnCount = useMemo(() => fileDiagnostics.filter((d) => d.severity === 'warning').length, [fileDiagnostics]);
  const runningCount = useMemo(() => activeRuns.filter((r) => isActiveRunStatus(r.status)).length, [activeRuns]);
  const dockErrorCount = useMemo(() => allDiagnostics.filter((d) => d.severity === 'error').length, [allDiagnostics]);
  const fileMarkerCount = useMemo(() => {
    if (!activeTab || !isTextEditor || !activeTab.content) return 0;
    return scanCommentMarkersInDoc(Text.of(activeTab.content.split('\n')), activeTab.path, docMarkerRules).length;
  }, [activeTab?.path, activeTab?.content, isTextEditor, docMarkerRules]);
  const langId: IdeLanguageId | null = activeTab ? detectLanguageId(activeTab.path) : null;
  const activeIndentSpec: IndentSpec = useMemo(() => {
    void indentVersion;
    const override = activePath ? tabIndentOverridesRef.current.get(activePath) : undefined;
    if (override) return override;
    return detectFileIndent(activeTab?.savedContent || activeTab?.content || '', langId, activePath);
  }, [activePath, activeTab?.savedContent, activeTab?.loadRevision, langId, indentVersion]);
  const activeIndentSpecRef = useRef<IndentSpec>(activeIndentSpec);
  activeIndentSpecRef.current = activeIndentSpec;

  const handleCycleIndent = useCallback(() => {
    if (!activePath) return;
    const next = cycleIndentSpec(activeIndentSpecRef.current);
    tabIndentOverridesRef.current.set(activePath, next);
    setIndentVersion((v) => v + 1);
    const effect = indentCompartment.current.reconfigure(createIndentSpecExtension(next));
    viewRef.current?.dispatch({ effects: effect });
    mergeRef.current?.a.dispatch({ effects: effect });
  }, [activePath]);

  const topSpec = useIdeTopSpecEditor({ sessionId, activeTab, activePath, activeDiffMode, activeLoading, langId, viewRef });
  const topSpecRef = useRef(topSpec);
  topSpecRef.current = topSpec;

  const dispatchPromptToChat = useCallback(async (kind: SelectionPromptKind, instruction?: string) => {
    if (!activeTab || !selection || sendingAi) return;
    const prompt = buildIdeSelectionPrompt(kind, {
      path: activeTab.path, start: selection.startLine, end: selection.endLine, snippet: selection.snippet, instruction
    });
    setSendingAi(true);
    try {
      await dispatchPromptToPilot(prompt, onSendToChat);
      setAskOpen(false); setAskInput(''); setSelection(null);
      useIdeStore.getState().setNotice({ tone: 'ok', text: '已发送到 Pilot 主对话' });
    } catch {
      useIdeStore.getState().setNotice({ tone: 'danger', text: '发送到主对话失败，请稍后重试' });
    } finally {
      setSendingAi(false);
    }
  }, [activeTab, selection, sendingAi, onSendToChat]);

  const openBpEditor = useCallback((line: number, anchor: { top: number; left: number }) => {
    if (!activePath) return;
    const ex = (useIdeStore.getState().breakpoints[activePath] ?? []).find((item) => item.line === line);
    setBpPopover({ line, top: anchor.top, left: anchor.left, condition: ex?.condition ?? '', logMessage: ex?.logMessage ?? '', enabled: ex?.enabled ?? true });
  }, [activePath]);
  const triggerDefinition = useCallback((view: EditorView, pos?: number) => {
    if (!sessionId || !activePath) return;
    const info = extractWordAtPosition(view.state.doc, pos ?? view.state.selection.main.head);
    if (info.symbol) void useIdeStore.getState().resolveDefinition(sessionId, workspace, { path: activePath, line: info.line, column: info.column, symbol: info.symbol });
  }, [sessionId, workspace, activePath]);
  const triggerReferences = useCallback((view: EditorView) => {
    if (!sessionId || !activePath) return;
    const info = extractWordAtPosition(view.state.doc, view.state.selection.main.head);
    if (info.symbol) void useIdeStore.getState().findReferences(sessionId, { path: activePath, line: info.line, column: info.column, symbol: info.symbol });
  }, [sessionId, activePath]);
  const requestCloseTab = useCallback((path: string) => setCloseRequest((prev) => ({ path, nonce: (prev?.nonce ?? 0) + 1 })), []);
  const liveCtxRef = useRef({ activePath, sessionId, workspace, openBpEditor, openInlineEdit, triggerDefinition, triggerReferences, requestCloseTab });
  liveCtxRef.current = { activePath, sessionId, workspace, openBpEditor, openInlineEdit, triggerDefinition, triggerReferences, requestCloseTab };

  const destroyInstances = useCallback(() => {
    if (selectionTimerRef.current) { clearTimeout(selectionTimerRef.current); selectionTimerRef.current = null; }
    mergeRef.current?.destroy(); mergeRef.current = null;
    if (viewRef.current) { viewRef.current.destroy(); viewRef.current = null; }
    if (hostRef.current) hostRef.current.innerHTML = '';
  }, []);

  useEffect(() => {
    const container = hostRef.current;
    if (!container || !shouldMountCodeMirror) { destroyInstances(); return; }
    setSelection(null); setAskOpen(false); setBpPopover(null); setRunPopover(null);
    destroyInstances();

    const updateListener = EditorView.updateListener.of((update) => {
      const targetPath = liveCtxRef.current.activePath;
      if (update.docChanged && !applyingExternalRef.current && targetPath) {
        useIdeStore.getState().updateTabDraft(targetPath, update.state.doc.toString());
      }
      if (update.selectionSet || update.docChanged) {
        const main = update.state.selection.main;
        const headLine = update.state.doc.lineAt(main.head);
        if (targetPath) useIdeStore.getState().updateTabCursor(targetPath, headLine.number, main.head - headLine.from + 1);
        if (selectionTimerRef.current) { clearTimeout(selectionTimerRef.current); selectionTimerRef.current = null; }
        if (main.empty) { setSelection(null); setAskOpen(false); return; }
        const { from, to } = main;
        selectionTimerRef.current = setTimeout(() => {
          selectionTimerRef.current = null;
          const view = viewRef.current;
          if (!view) return;
          const cur = view.state.selection.main;
          if (cur.empty || cur.from !== from || cur.to !== to) return;
          const startLine = view.state.doc.lineAt(cur.from).number;
          const endLine = view.state.doc.lineAt(cur.to).number;
          setSelection({
            startLine, endLine, chars: cur.to - cur.from,
            snippet: sliceDocLineSnippet(view.state.doc, startLine, endLine, 80),
            anchor: resolveSelectionAnchor(view, stageRef.current, cur.from, cur.to)
          });
        }, SELECTION_DEBOUNCE_MS);
      }
    });

    const cmdClickHandler = EditorView.domEventHandlers({
      mousedown(event, view) {
        const mod = isMacPlatform() ? event.metaKey && !event.ctrlKey : event.ctrlKey && !event.metaKey;
        if (!mod || event.button !== 0 || event.shiftKey || event.altKey) return false;
        const pos = view.posAtCoords({ x: event.clientX, y: event.clientY });
        if (pos == null) return false;
        event.preventDefault(); liveCtxRef.current.triggerDefinition(view, pos); return true;
      },
      blur() {
        const ide = useIdeStore.getState();
        const { activePath: curPath, sessionId: sid, workspace: ws } = liveCtxRef.current;
        if (ide.autoSave && curPath) void ide.saveAllDirtyTabs(sid, ws, { silent: true, onlyPath: curPath });
        return false;
      }
    });
    const bpHandlers: BreakpointGutterHandlers = {
      onToggle: (line) => useIdeStore.getState().toggleBreakpoint(liveCtxRef.current.activePath, line, { sessionId: liveCtxRef.current.sessionId }),
      onEdit: (line, anchor) => liveCtxRef.current.openBpEditor(line, anchor)
    };
    const navHandlers: IdeEditorNavHandlers = {
      onSave: () => { void useIdeStore.getState().saveActiveTab(liveCtxRef.current.sessionId, liveCtxRef.current.workspace, liveCtxRef.current.activePath); },
      onDefinition: (view) => liveCtxRef.current.triggerDefinition(view),
      onReferences: (view) => liveCtxRef.current.triggerReferences(view),
      onToggleBp: (view) => useIdeStore.getState().toggleBreakpoint(liveCtxRef.current.activePath, view.state.doc.lineAt(view.state.selection.main.head).number, { sessionId: liveCtxRef.current.sessionId }),
      onOutline: () => useIdeStore.getState().setSearchModal('outline'),
      onRecent: () => useIdeStore.getState().setSearchModal('recent'),
      onGoToLine: () => useIdeStore.getState().setSearchModal('goto-line'),
      onFindInFiles: (view) => {
        const sel = view && !view.state.selection.main.empty ? extractSingleLineSelection(view.state.sliceDoc(view.state.selection.main.from, view.state.selection.main.to)) : null;
        useIdeStore.getState().openFindInFiles(sel ? { query: sel } : undefined);
      },
      onCloseTab: () => liveCtxRef.current.requestCloseTab(liveCtxRef.current.activePath)
    };

    const inlineEditKeymap = Prec.high(keymap.of([{ key: 'Mod-k', run: (v) => { liveCtxRef.current.openInlineEdit(v); return true; } }]));
    const editableExtensions = createIdeEditableExtensions({
      keymapScheme, readOnly: readOnlyRef.current, wordWrap: wordWrapRef.current,
      languageCompartment: languageCompartment.current, readOnlyCompartment: readOnlyCompartment.current,
      wordWrapCompartment: wordWrapCompartment.current, indentCompartment: indentCompartment.current,
      initialIndentSpec: activeIndentSpecRef.current, breakpointHandlers: bpHandlers, navHandlers,
      onGutterRun: (payload) => { setBpPopover(null); topSpecRef.current.setQuickFix(null); setRunPopover(payload); },
      docRender: {
        langId: detectLanguageId(activePath),
        enabled: activeDiffMode === 'code' && renderDocCommentsRef.current,
        markerRules: docMarkerRulesRef.current,
        onToggleGlobal: () => { const ide = useIdeStore.getState(); ide.setRenderDocComments(!ide.renderDocComments); },
        onMarkerClick: (tag) => useIdeStore.getState().openMarkersDock(tag)
      },
      hunkReviewHandlers: { onAccept: (hunk) => topSpecRef.current.acceptHunk(hunk), onReject: (hunk) => topSpecRef.current.rejectHunk(hunk) },
      lspHandlers: {
        fetchHover: (line, col) => topSpecRef.current.lspHandlers.fetchHover(line, col),
        onQuickFix: (line, col, anchor, range) => { setBpPopover(null); setRunPopover(null); topSpecRef.current.lspHandlers.onQuickFix?.(line, col, anchor, range); }
      },
      extra: [cmdClickHandler, updateListener, inlineEditKeymap]
    });

    let restoredFromCache = false;
    let restoreScrollTop = 0;

    if (activeDiffMode === 'split') {
      const mergeView = new MergeView({
        parent: container,
        a: { doc: effectiveDiffBase, extensions: createIdeBaseReadonlyExtensions(languageCompartment.current, indentCompartment.current, activeIndentSpecRef.current) },
        b: { doc: latestContentRef.current, extensions: editableExtensions },
        revertControls: 'a-to-b', highlightChanges: true, gutter: true
      });
      mergeRef.current = mergeView;
      viewRef.current = mergeView.b;
    } else if (activeDiffMode === 'code') {
      const cached = stateCacheRef.current.get(activePath);
      if (cached && cached.keymapScheme === keymapScheme) {
        stateCacheRef.current.delete(activePath);
        stateCacheRef.current.set(activePath, cached);
        viewRef.current = new EditorView({ parent: container, state: cached.state });
        restoredFromCache = true;
        restoreScrollTop = cached.scrollTop;
        const change = computeMinimalTextChange(viewRef.current.state.doc.toString(), latestContentRef.current);
        if (change) {
          applyingExternalRef.current = true;
          try { viewRef.current.dispatch({ changes: change }); }
          finally { applyingExternalRef.current = false; }
        }
      } else {
        viewRef.current = new EditorView({ parent: container, state: EditorState.create({ doc: latestContentRef.current, extensions: editableExtensions }) });
      }
    } else {
      const extensions = [...editableExtensions, unifiedMergeView({ original: effectiveDiffBase, highlightChanges: true, gutter: true, mergeControls: true })];
      viewRef.current = new EditorView({ parent: container, state: EditorState.create({ doc: latestContentRef.current, extensions }) });
    }

    if (viewRef.current) topSpecRef.current.syncHunksToView(viewRef.current);
    if (restoredFromCache && viewRef.current && restoreScrollTop > 0 && typeof requestAnimationFrame === 'function') {
      const targetView = viewRef.current;
      requestAnimationFrame(() => { if (viewRef.current === targetView) targetView.scrollDOM.scrollTop = restoreScrollTop; });
    }
    if (!restoredFromCache && viewRef.current && activeDiffMode === 'code' && importFoldPrefsRef.current.get(activePath) !== false) {
      const currentTab = useIdeStore.getState().tabs.find((t) => t.path === activePath);
      const focusLine = currentTab && currentTab.revealNonce > 0 ? currentTab.cursorLine : undefined;
      const foldEff = buildDefaultImportFoldEffect(viewRef.current.state.doc, focusLine);
      if (foldEff) viewRef.current.dispatch({ effects: foldEff });
    }

    return () => {
      if (viewRef.current && activeDiffMode === 'code') {
        const folded = isImportBlockFolded(viewRef.current.state);
        if (folded !== null) importFoldPrefsRef.current.set(activePath, folded);
        if (useIdeStore.getState().tabs.some((t) => t.path === activePath)) {
          stateCacheRef.current.delete(activePath);
          stateCacheRef.current.set(activePath, { state: viewRef.current.state, scrollTop: viewRef.current.scrollDOM.scrollTop, keymapScheme });
          if (stateCacheRef.current.size > MAX_STATE_CACHE) {
            const oldestKey = stateCacheRef.current.keys().next().value;
            if (oldestKey !== undefined) stateCacheRef.current.delete(oldestKey);
          }
        }
      }
      setInlineEdit(null);
      destroyInstances();
    };
  }, [activePath, activeDiffMode, activeLoading, shouldMountCodeMirror, effectiveDiffBase, keymapScheme, destroyInstances]);

  useEffect(() => { viewRef.current?.dispatch({ effects: readOnlyCompartment.current.reconfigure([EditorState.readOnly.of(activeReadOnly), EditorView.editable.of(!activeReadOnly)]) }); }, [activeReadOnly, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);
  useEffect(() => { viewRef.current?.dispatch({ effects: wordWrapCompartment.current.reconfigure(wordWrap ? EditorView.lineWrapping : []) }); }, [wordWrap, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);
  useEffect(() => {
    viewRef.current?.dispatch({ effects: [setDocCommentLanguageEffect.of(langId), setDocCommentsEnabledEffect.of(activeDiffMode === 'code' && renderDocComments), setDocMarkerRulesEffect.of(docMarkerRules)] });
  }, [renderDocComments, docMarkerRules, langId, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);
  useEffect(() => {
    const effect = indentCompartment.current.reconfigure(createIndentSpecExtension(activeIndentSpec));
    viewRef.current?.dispatch({ effects: effect });
    mergeRef.current?.a.dispatch({ effects: effect });
  }, [activeIndentSpec, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror]);
  useEffect(() => {
    if (replaceRequestNonce <= lastReplaceNonceRef.current) return;
    lastReplaceNonceRef.current = replaceRequestNonce;
    openReplacePanel(viewRef.current);
  }, [replaceRequestNonce]);
  // 编辑防抖自动保存（800ms）：仅在 autoSave 开启、非只读且无冲突时静默落盘
  useEffect(() => {
    if (!autoSave || !activeTab || !activeTab.dirty || activeTab.readOnly || activeTab.conflict || activeTab.loading) return;
    const targetPath = activeTab.path;
    const timer = setTimeout(() => { void useIdeStore.getState().saveActiveTab(sessionId, workspace, targetPath, { silent: true }); }, 800);
    return () => clearTimeout(timer);
  }, [autoSave, activeTab?.path, activeTab?.content, activeTab?.dirty, activeTab?.readOnly, activeTab?.conflict, activeTab?.loading, sessionId, workspace]);

  useEffect(() => {
    if (!shouldMountCodeMirror) return;
    let alive = true;
    void loadLanguageExtension(activePath).then((ext) => {
      if (!alive) return;
      const effect = languageCompartment.current.reconfigure(ext ?? []);
      viewRef.current?.dispatch({ effects: effect }); mergeRef.current?.a.dispatch({ effects: effect });
    });
    return () => { alive = false; };
  }, [activePath, activeDiffMode, activeLoading, shouldMountCodeMirror, effectiveDiffBase, keymapScheme]);
  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activeTab || activeTab.loading || !shouldMountCodeMirror) return;
    const change = computeMinimalTextChange(view.state.doc.toString(), activeTab.content);
    if (!change) return;
    applyingExternalRef.current = true;
    try { view.dispatch({ changes: change }); } finally { applyingExternalRef.current = false; }
  }, [activeTab?.content, activeTab?.loading, shouldMountCodeMirror]);
  useEffect(() => { if (viewRef.current && activePath && shouldMountCodeMirror) viewRef.current.dispatch({ effects: setBreakpointsEffect.of(fileBreakpoints) }); }, [fileBreakpoints, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror, effectiveDiffBase, keymapScheme]);
  useEffect(() => { if (viewRef.current && activePath && !activeLoading && shouldMountCodeMirror) viewRef.current.dispatch({ effects: setGutterRunnablesEffect.of(detectGutterRunnables(activePath, viewRef.current.state.doc)) }); }, [activePath, activeTab?.content, activeDiffMode, activeLoading, shouldMountCodeMirror, effectiveDiffBase, keymapScheme]);
  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activePath || !shouldMountCodeMirror) return;
    if (pausedLineInTab != null && view.state.doc.lines > 0) {
      const clamped = Math.min(view.state.doc.lines, Math.max(1, pausedLineInTab));
      view.dispatch({ effects: [revealDocLineEffect.of(clamped), setPausedLineEffect.of(clamped), EditorView.scrollIntoView(view.state.doc.line(clamped).from, { y: 'center' })] });
    } else view.dispatch({ effects: setPausedLineEffect.of(null) });
  }, [pausedLineInTab, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror, effectiveDiffBase, keymapScheme]);
  useEffect(() => { if (viewRef.current && activePath && shouldMountCodeMirror) viewRef.current.dispatch(setDiagnostics(viewRef.current.state, toCodeMirrorDiagnostics(viewRef.current.state.doc, fileDiagnostics))); }, [fileDiagnostics, activePath, activeDiffMode, activeLoading, shouldMountCodeMirror, effectiveDiffBase, keymapScheme]);

  // 仅在 revealNonce 递增（搜索/诊断/跳转定位）时消费一次；依赖里刻意不含 cursorLine/cursorCol
  useEffect(() => {
    const view = viewRef.current;
    if (!view || !activeTab || activeTab.loading || !shouldMountCodeMirror || view.state.doc.lines === 0) return;
    const tab = useIdeStore.getState().tabs.find((item) => item.path === activeTab.path);
    const marker = tab ? claimIdeRevealMarker(consumedRevealRef.current, tab.path, tab.revealNonce) : null;
    if (!tab || !marker) return;
    consumedRevealRef.current = marker;
    const lineInfo = view.state.doc.line(Math.min(view.state.doc.lines, Math.max(1, tab.cursorLine)));
    const pos = lineInfo.from + Math.min(lineInfo.length, Math.max(0, tab.cursorCol - 1));
    view.dispatch({ selection: { anchor: pos }, effects: [revealDocLineEffect.of(lineInfo.number), EditorView.scrollIntoView(pos, { y: 'center' })] });
    view.focus();
  }, [activeTab?.path, activeTab?.revealNonce, activeTab?.loading, shouldMountCodeMirror]);

  const handleChunkStep = (d: 'prev' | 'next') => { if (viewRef.current) (d === 'prev' ? goToPreviousChunk : goToNextChunk)(viewRef.current); };
  const handleSaveBpPopover = () => {
    if (!bpPopover || !activePath) return;
    useIdeStore.getState().updateBreakpoint(activePath, bpPopover.line, { condition: bpPopover.condition, logMessage: bpPopover.logMessage, enabled: bpPopover.enabled }, sessionId);
    setBpPopover(null);
  };
  const handleDeleteBpPopover = () => {
    if (!bpPopover || !activePath) return;
    if (fileBreakpoints.some((item) => item.line === bpPopover.line)) useIdeStore.getState().toggleBreakpoint(activePath, bpPopover.line, { sessionId });
    setBpPopover(null);
  };
  const handleOpenNative = useCallback((mode: 'open' | 'reveal') => { triggerNativeFileOpen(sessionId, workspace, activePath, mode); }, [activePath, sessionId, workspace]);
  const handleDownload = useCallback(() => { downloadWorkspaceFile(sessionId, workspace, activePath); }, [activePath, sessionId, workspace]);
  const searchHint = formatIdeShortcut('search-everywhere', keymapScheme);
  const findFilesHint = formatIdeShortcut('find-in-files', keymapScheme);

  return (
    <section className="ide-editor-shell" aria-label="代码编辑器">
      <IdeTabBar tabs={tabs} activePath={activeTab?.path ?? null} sessionId={sessionId} workspace={workspace} closeRequest={closeRequest} />
      {activeTab ? (
        <>
          <IdeEditorToolbar
            sessionId={sessionId} workspace={workspace} activeTab={activeTab} descriptor={descriptor}
            activeViewMode={activeViewMode} activeDiffMode={activeDiffMode} isTextEditor={isTextEditor}
            isLargeTextStub={isLargeTextStub} hasDiff={hasDiff} reviewActive={topSpec.reviewActive}
            errorCount={errorCount} warnCount={warnCount} onChunkStep={handleChunkStep}
            onToggleReview={topSpec.toggleManualReview} onOpenDock={openDock} onOpenNative={handleOpenNative} onDownload={handleDownload}
          />
          <IdeFileStateBanner
            activeTab={activeTab}
            onCompareDiff={() => useIdeStore.getState().setTabDiffMode(activeTab.path, 'split')}
            onForceSave={() => { void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path, { force: true }); }}
            onReload={() => { void useIdeStore.getState().openFile(sessionId, workspace, activeTab.path, { reload: true }); }}
            onDismissExternal={() => useIdeStore.getState().markTabExternalChange(activeTab.path, false)}
          />
          {isTextEditor && activeDiffMode === 'code' && (
            <IdeHunkReviewBanner
              hunkCount={topSpec.inlineHunks.length} dirty={activeTab.dirty && !activeReadOnly}
              onPrev={() => topSpec.jumpHunk('prev')} onNext={() => topSpec.jumpHunk('next')}
              onAcceptAll={topSpec.acceptAllHunks} onRejectAll={topSpec.rejectAllHunks}
              onSave={() => { void useIdeStore.getState().saveActiveTab(sessionId, workspace, activeTab.path); }}
              onExitReview={topSpec.exitReview}
            />
          )}
          <div ref={stageRef} className="ide-editor-stage">
            {activeTab.loading ? (
              <div className="ide-editor-loading">正在加载 {activeTab.title}…</div>
            ) : (
              <div className={`ide-stage-split${isSplitView ? ' is-split' : ''}`}>
                <div className={`ide-editor-pane${showCodeEditorPane ? '' : ' is-hidden'}`}>
                  <div ref={hostRef} className="ide-cm-host" data-diff-mode={activeDiffMode} aria-label={isTextEditor ? '代码编辑区（点击行号或左侧断点槽切换断点）' : undefined} />
                </div>
                {showPreviewPane && (
                  <div className="ide-preview-pane" data-preview-category={descriptor.category}>
                    <IdeFilePreviewPane
                      tab={activeTab} descriptor={descriptor} sessionId={sessionId} workspace={workspace}
                      onSendToChat={onSendToChat} onOpenNative={handleOpenNative} onDownload={handleDownload} onMetaText={setPreviewMetaText}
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
                    sessionId={sessionId} filePath={activeTab.path} language={detectLanguageId(activeTab.path) ?? 'text'} {...inlineEdit}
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
                  payload={topSpec.quickFix} onApply={topSpec.applyQuickFixAction}
                  onAskPilot={onSendToChat && topSpec.quickFix ? () => {
                    const ln = topSpec.quickFix!.line; topSpec.setQuickFix(null);
                    void onSendToChat(`请检查并修复 \`${activeTab.path}:${ln}\` 处的编译或代码问题。`);
                  } : undefined}
                  onClose={() => topSpec.setQuickFix(null)}
                />
                {selection && (
                  <IdeSelectionAiBar
                    filePath={activeTab.path} startLine={selection.startLine} endLine={selection.endLine}
                    anchor={selection.anchor} readOnly={activeReadOnly} sendingAi={sendingAi}
                    askOpen={askOpen} askInput={askInput} onToggleAsk={() => setAskOpen((prev) => !prev)}
                    onAskInputChange={setAskInput} onInlineEdit={() => openInlineEdit(viewRef.current)}
                    onDispatch={(kind, text) => { void dispatchPromptToChat(kind, text); }}
                    onDismiss={() => { setSelection(null); setAskOpen(false); }}
                  />
                )}
              </>
            )}
          </div>
        </>
      ) : (
        <div className="ide-editor-empty-stage">
          <EmptyState
            title="尚未打开代码文件"
            description={`按 ${searchHint} 快速打开文件或符号，按 ${findFilesHint} 全局搜代码，或从左侧项目树选择文件开始阅读。`}
            icon={<Icon name="code" />}
            action={(
              <div className="ide-empty-actions">
                <ActionButton size="sm" variant="primary" onClick={() => useIdeStore.getState().setSearchModal('everywhere')}>快速打开 ({searchHint})</ActionButton>
                <ActionButton size="sm" variant="secondary" icon={<IdeIcon name="find-in-files" colored />} onClick={() => useIdeStore.getState().setSearchModal('find-in-files')}>全局搜代码 ({findFilesHint})</ActionButton>
              </div>
            )}
          />
        </div>
      )}
      <IdeEditorStatusBar
        sessionId={sessionId} workspace={workspace} activeTab={activeTab} descriptor={activeTab ? descriptor : null}
        isTextEditor={isTextEditor} langId={langId} indentSpec={isTextEditor ? activeIndentSpec : null} onCycleIndent={handleCycleIndent}
        selectionChars={selection ? selection.chars : null} breakpointCount={fileBreakpoints.length}
        activeDebugId={activeDebugId} pausedLineInTab={pausedLineInTab} pausedLocation={pausedLocation}
        runningCount={runningCount} dockErrorCount={dockErrorCount} fileMarkerCount={fileMarkerCount} bottomDockOpen={bottomDockOpen}
        bottomDockTab={bottomDockTab} notice={notice} previewMetaText={previewMetaText}
        topSpec={topSpec} onToggleDock={toggleDock} onOpenDock={openDock}
      />
    </section>
  );
}
