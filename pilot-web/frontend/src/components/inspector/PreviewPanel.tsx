import { DropdownMenu, type DropdownMenuItemData } from '@astryxdesign/core/DropdownMenu';
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type MouseEvent as ReactMouseEvent,
} from 'react';
import type { UniversalFileResponse } from '../../types/api.js';
import { ApiError, api } from '../../api.js';
import { formatBytes } from '../../lib/attachments/attachments.js';
import { writeClipboard } from '../../lib/clipboard.js';
import { detectCodeLanguage, tokenizeCodeLines } from '../../lib/code-highlight.js';
import { sandboxDownloadFileName } from '../../lib/content/content-format.js';
import { resolveMarkdownRelativePath } from '../../lib/content/gfm-html.js';
import { errorInfo } from '../../lib/errors.js';
import { isModalBlockingShortcuts, shortcut } from '../../lib/interaction.js';
import { samePath } from '../../lib/project/sessions.js';
import { supportsAnchoredLayers } from '../../lib/theme.js';
import { saveTextFile } from '../../lib/transcript.js';
import { useStore } from '../../store.js';
import { useIdeStore } from '../../lib/ide/ide-store.js';
import { setWorkbenchIdeMode } from '../shell/useWorkbenchShell.js';
import { Icon } from '../Icon.jsx';
import { MarkdownBody } from '../MarkdownBody.jsx';
import { SandboxFrame } from '../SandboxFrame.js';
import { StructuredDocumentView } from '../files/StructuredDocumentView.jsx';
import { NotebookViewer } from '../files/NotebookViewer.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.jsx';
import { IconActionButton } from '../ui/IconActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';
import {
  collectPreviewCandidates,
  filterPreviewSwitcherItems,
  formatCandidateLocation,
  pickAutoPreviewTarget,
} from './preview-candidates.js';
import {
  applyCodeEditorKey,
  buildPreviewComposerQuote,
  buildPreviewPairPrompt,
  extractSelectedCodeSnippet,
  formatLineSelectionLabel,
  formatPathLineReference,
  nextLineSelection,
  normalizeLineSelection,
  type LineSelectionState,
  type PreviewPairPromptKind,
} from './preview-pair.js';
import { IdeFontViewer, IdeHexViewer } from '../ide/IdeBinaryAndDataViewers.js';
import { OfficePreview, PdfPreview } from './PreviewMedia.jsx';
import { ImageFileViewer, MediaFileViewer, previewRawUrl } from './UniversalPreview.jsx';
import './inspector.css';
type PreviewDataWithVirtual = UniversalFileResponse & { virtual?: boolean };
/** 识别未落盘的虚拟预览数据（显式 virtual 标记或空 sha256），禁用依赖磁盘路径的编辑/刷新/本机打开与 raw 下载。 */ export function isVirtualPreviewData(
  data: PreviewDataWithVirtual | null | undefined,
): boolean {
  return Boolean(data && (data.virtual === true || data.sha256 === ''));
}
/** 虚拟文件客户端下载时按实际类型给出准确 MIME，避免 Markdown 误按 text/html 下载。 */ export function resolveVirtualDownloadMime(options: {
  isSvg: boolean;
  isMarkdown: boolean;
}): string {
  if (options.isSvg) return 'image/svg+xml;charset=utf-8';
  if (options.isMarkdown) return 'text/markdown;charset=utf-8';
  return 'text/html;charset=utf-8';
}
export interface PreviewPairBarProps {
  path: string;
  start: number;
  end: number;
  sending?: boolean;
  onExplain: () => void;
  onReview: () => void;
  onQuote: () => void;
  onAsk: (question: string) => Promise<boolean> | boolean;
  onClear: () => void;
}
/** 独立持有行内提问输入状态，避免键入文字时触发整份源码行重渲染。 */ export function PreviewPairBar({
  path,
  start,
  end,
  sending = false,
  onExplain,
  onReview,
  onQuote,
  onAsk,
  onClear,
}: PreviewPairBarProps) {
  const [question, setQuestion] = useState('');
  const composingRef = useRef(false);
  const compositionEndedAtRef = useRef(0);
  const locationLabel = formatLineSelectionLabel(path, start, end);
  const fullRef = formatPathLineReference(path, start, end);
  const canSendQuestion = !sending && question.trim().length > 0;
  const submitQuestion = async () => {
    const trimmed = question.trim();
    if (!trimmed || sending) return;
    const done = await onAsk(trimmed);
    if (done) setQuestion('');
  };
  return (
    <section id="preview-pair-bar" className="preview-pair-bar" aria-label="代码选行结对操作">
      {' '}
      <div className="preview-pair-head">
        {' '}
        <span className="preview-pair-location" title={fullRef}>
          {' '}
          {locationLabel}
        </span>{' '}
        <div className="preview-pair-actions">
          {' '}
          <ActionButton
            id="preview-pair-explain"
            size="xs"
            variant="secondary"
            label="架构师讲解"
            title="以高级架构师视角讲解选中代码的设计意图、数据流转与边界踩坑点"
            disabled={sending}
            onClick={onExplain}
          />{' '}
          <ActionButton
            id="preview-pair-review"
            size="xs"
            variant="secondary"
            label="审阅这段"
            title="发起 /pair 结对代码审阅，按 P0/P1/P2 指出隐患与改进建议"
            disabled={sending}
            onClick={onReview}
          />{' '}
          <ActionButton
            id="preview-pair-quote"
            size="xs"
            variant="ghost"
            label="引用到输入框"
            title="将选中代码与精准行号引用插入主对话输入框"
            disabled={sending}
            onClick={onQuote}
          />{' '}
          <ActionButton
            id="preview-pair-clear"
            size="xs"
            variant="ghost"
            label="取消"
            title="取消选行 (Esc)"
            disabled={sending}
            onClick={onClear}
          />{' '}
        </div>{' '}
      </div>{' '}
      <div className="preview-pair-ask">
        {' '}
        <input
          id="preview-pair-input"
          type="text"
          className="preview-pair-input"
          value={question}
          disabled={sending}
          aria-label="围绕选中代码向 Pilot 提问或要求修改"
          placeholder={`围绕选中代码提问或要求修改（${shortcut('Enter')} 直接发送）…`}
          onChange={(event) => setQuestion(event.target.value)}
          onCompositionStart={() => {
            composingRef.current = true;
          }}
          onCompositionEnd={() => {
            composingRef.current = false;
            compositionEndedAtRef.current = Date.now();
          }}
          onKeyDown={(event) => {
            if (event.nativeEvent?.isComposing || event.keyCode === 229 || composingRef.current)
              return;
            if (event.key === 'Escape') {
              event.preventDefault();
              event.stopPropagation();
              onClear();
              return;
            }
            if ((event.metaKey || event.ctrlKey) && event.key === 'Enter') {
              event.preventDefault();
              void submitQuestion();
              return;
            }
            // 防止 WebKit/Safari 在中文输入法确认回车后瞬间触发误发
            if (
              event.key === 'Enter' &&
              !event.shiftKey &&
              !event.altKey &&
              Date.now() - compositionEndedAtRef.current > 80
            ) {
              event.preventDefault();
              void submitQuestion();
            }
          }}
        />{' '}
        <ActionButton
          id="preview-pair-send"
          size="xs"
          variant="primary"
          className="preview-pair-send"
          label={sending ? '发送中…' : '发送给 Pilot'}
          disabled={!canSendQuestion}
          title={`发送给 Pilot (${shortcut('Enter')})`}
          onClick={() => {
            void submitQuestion();
          }}
        />{' '}
      </div>{' '}
    </section>
  );
}
export function PreviewPanel() {
  const inspectorOpen = useStore((s) => s.ui.inspectorOpen);
  const inspectorTab = useStore((s) => s.ui.inspectorTab);
  const returnInspectorTab = useStore((s) => s.ui.returnInspectorTab);
  const activePath = useStore((s) => s.ui.previewPath);
  const wantEdit = useStore((s) => Boolean(s.ui.previewEdit));
  const data = useStore((s) => s._previewData);
  const loading = useStore((s) => s._previewLoading);
  const line = useStore((s) => s._previewLine);
  const sessionId = useStore((s) => s.sessionId);
  const workspace = useStore((s) => s.workspace || s.draftSession?.workspace || '');
  const changedFiles = useStore((s) => s.changedFiles);
  const turnRows = useStore((s) => s.thread.rows);
  const fileIndex = useStore((s) => s.fileIndex);
  const [dropdownOpen, setDropdownOpen] = useState(false);
  const [pathQuery, setPathQuery] = useState('');
  const [viewMode, setViewMode] = useState<'preview' | 'source'>('preview');
  const [viewport, setViewport] = useState<'fluid' | 'mobile'>('fluid');
  const [wrap, setWrap] = useState(false);
  const [openingNative, setOpeningNative] = useState(false);
  const [copied, setCopied] = useState(false);
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState('');
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState('');
  const [conflict, setConflict] = useState(false);
  const [moreOpen, setMoreOpen] = useState(false);
  const [products, setProducts] = useState<
    import('../../types/generated/server.generated.js').WorkProductServiceProduct[]
  >([]);
  const [lineSelection, setLineSelection] = useState<LineSelectionState | null>(null);
  const [pairSending, setPairSending] = useState(false);
  const switcherRef = useRef<HTMLDivElement>(null);
  const pathInputRef = useRef<HTMLInputElement>(null);
  const sourceRef = useRef<HTMLPreElement>(null);
  const editorRef = useRef<HTMLTextAreaElement>(null);
  const copyTimerRef = useRef<number | null>(null);
  const autoOpenedKeyRef = useRef<string>('');
  const anchored = supportsAnchoredLayers();
  const kind = data?.kind || (data?.binary ? 'binary' : 'text');
  const mimeLower = String(data?.mimeType || '').toLowerCase();
  const isSvg = Boolean(
    activePath && (/\.svg$/i.test(activePath) || mimeLower === 'image/svg+xml'),
  );
  const isHtml = Boolean(
    activePath && (/\.html?$|\.xhtml$/i.test(activePath) || mimeLower === 'text/html'),
  );
  const isSandboxable = Boolean(
    (isHtml || isSvg) && kind === 'text' && !data?.binary && data?.content,
  );
  const isMarkdown =
    kind === 'text' &&
    (/\.(md|markdown|mdx)$/i.test(activePath || '') || mimeLower === 'text/markdown');
  const isNotebook = kind === 'text' && /\.ipynb$/i.test(activePath || '');
  const isTabular = kind === 'text' && /\.(csv|tsv)$/i.test(activePath || '');
  const hasPreviewSourceSwitch = Boolean(
    (isSandboxable || isMarkdown || isNotebook) && data?.content,
  );
  const codeLang = useMemo(
    () =>
      kind === 'text' && !isMarkdown && !isTabular && !isNotebook
        ? detectCodeLanguage(activePath || '')
        : null,
    [kind, isMarkdown, isTabular, isNotebook, activePath],
  );
  const content = data?.content || '';
  const virtualFile = isVirtualPreviewData(data as PreviewDataWithVirtual | null | undefined);
  const canEdit = Boolean(
    data &&
      !virtualFile &&
      kind === 'text' &&
      !data.binary &&
      !data.truncated &&
      activePath &&
      (sessionId || workspace),
  );
  const dirty = editing && draft !== content;
  const lines = useMemo(() => (content ? content.split(/\r\n|\r|\n/) : []), [content]);
  const highlightLang = lines.length <= 2500 ? codeLang : null;
  const highlightedLines = useMemo(
    () => (highlightLang && lines.length > 0 ? tokenizeCodeLines(lines, highlightLang) : null),
    [lines, highlightLang],
  );
  const target = line && line > 0 && line <= lines.length ? line : null;
  const isShowingCodeSource = Boolean(
    !loading &&
      data &&
      !editing &&
      kind === 'text' &&
      !data.binary &&
      content &&
      (isSandboxable
        ? viewMode === 'source'
        : Boolean(line) || (isMarkdown ? viewMode === 'source' : !isTabular)),
  );
  const selectedRange = useMemo(() => {
    if (!lineSelection || !isShowingCodeSource || lines.length === 0) return null;
    const range = normalizeLineSelection(lineSelection.anchor, lineSelection.focus, lines.length);
    return range.count > 0 ? range : null;
  }, [lineSelection, isShowingCodeSource, lines.length]);
  // 拉取当前会话产品列表以支持智能候选与自动打开
  useEffect(() => {
    if (!sessionId) {
      setProducts([]);
      return;
    }
    if (!inspectorOpen || inspectorTab !== 'preview') return;
    const controller = new AbortController();
    api
      .workProducts(sessionId, controller.signal)
      .then((res) => {
        setProducts(Array.isArray(res) ? res : []);
      })
      .catch(() => {
        if (!controller.signal.aborted) setProducts([]);
      });
    return () => controller.abort();
  }, [sessionId, inspectorOpen, inspectorTab]);
  // 切换到新路径或内容重置状态
  useEffect(() => {
    setViewMode(line ? 'source' : 'preview');
    setViewport('fluid');
    setEditing(false);
    setDraft(content);
    setSaveError('');
    setConflict(false);
    setCopied(false);
  }, [activePath, line, content]);
  useEffect(() => {
    if (wantEdit && canEdit && !loading) {
      setDraft(content);
      setSaveError('');
      setConflict(false);
      setEditing(true);
      useStore.getState().setUi({ previewEdit: false });
      requestAnimationFrame(() => editorRef.current?.focus());
    }
  }, [wantEdit, canEdit, loading, content]);
  useEffect(
    () => () => {
      if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current);
    },
    [],
  );
  // 切换文件、进入编辑态或切回富预览时自动清空源码选行
  useEffect(() => {
    setLineSelection(null);
  }, [activePath, line, content, editing, isShowingCodeSource]);
  // 选中源码行后按 Esc 直接清空选区，不干扰弹窗、下拉菜单与中文输入法组词
  useEffect(() => {
    if (!selectedRange || dropdownOpen || moreOpen) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.isComposing || event.keyCode === 229 || event.key !== 'Escape') return;
      if (isModalBlockingShortcuts()) return;
      event.preventDefault();
      event.stopPropagation();
      setLineSelection(null);
    };
    document.addEventListener('keydown', onKeyDown, true);
    return () => document.removeEventListener('keydown', onKeyDown, true);
  }, [selectedRange, dropdownOpen, moreOpen]);
  // 行号高亮自动滚入可视区
  useLayoutEffect(() => {
    if (!target || editing || (hasPreviewSourceSwitch && viewMode !== 'source')) return;
    const pre = sourceRef.current;
    if (!pre) return;
    const row = pre.querySelector<HTMLElement>(`[data-line="${target}"]`);
    if (row) row.scrollIntoView({ block: 'center', inline: 'nearest' });
  }, [target, activePath, content, editing, hasPreviewSourceSwitch, viewMode]);
  const loadWorkspaceIndex = useCallback(() => {
    const key = sessionId ? `s:${sessionId}` : workspace ? `w:${workspace}` : '';
    if (!key) return;
    const current = useStore.getState().fileIndex;
    if (current.loading || (current.key === key && current.items.length > 0)) return;
    useStore.setState((draft) => {
      draft.fileIndex = { key, items: [], sessionId, loading: true };
    });
    const req = sessionId ? api.filesFlat(sessionId) : api.workspaceFiles(workspace);
    req
      .then((res) => {
        const items = Array.isArray(res?.files) ? res.files : [];
        useStore.setState((draft) => {
          draft.fileIndex = { key, items, sessionId, loading: false };
        });
      })
      .catch(() => {
        useStore.setState((draft) => {
          draft.fileIndex = { key, items: [], sessionId, loading: false };
        });
      });
  }, [sessionId, workspace]);
  const candidates = useMemo(
    () =>
      collectPreviewCandidates({
        products,
        turnRows,
        changedFiles,
        workspaceFiles: fileIndex?.items,
      }),
    [products, turnRows, changedFiles, fileIndex?.items],
  );
  // 智能自动打开：无选中路径且未加载时，按 成果 -> 富交付 -> 首个改动文件 自动打开
  useEffect(() => {
    if (!inspectorOpen || inspectorTab !== 'preview') return;
    if (activePath || data || loading) return;
    if (!sessionId && !workspace) return;
    const scopeKey = `${sessionId || ''}|${workspace || ''}`;
    const autoTarget = pickAutoPreviewTarget(candidates);
    if (!autoTarget) return;
    const attemptKey = `${scopeKey}:${autoTarget}`;
    if (autoOpenedKeyRef.current === attemptKey) return;
    autoOpenedKeyRef.current = attemptKey;
    void useStore.getState().openPreview(autoTarget);
  }, [inspectorOpen, inspectorTab, activePath, data, loading, sessionId, workspace, candidates]);
  // 打开「文件」空态时主动预拉工作区文件索引，避免草稿态点击「选择文件…」误报无文件
  useEffect(() => {
    if (!inspectorOpen || inspectorTab !== 'preview' || activePath) return;
    if (!sessionId && !workspace) return;
    loadWorkspaceIndex();
  }, [inspectorOpen, inspectorTab, activePath, sessionId, workspace, loadWorkspaceIndex]);
  // 会话切换时重置自动打开记忆
  useEffect(() => {
    autoOpenedKeyRef.current = '';
  }, [sessionId, workspace]);
  // 切换 Popover 打开/关闭及外部点击收起
  useEffect(() => {
    if (!dropdownOpen) return;
    loadWorkspaceIndex();
    const timer = requestAnimationFrame(() => pathInputRef.current?.focus());
    const onPointerDown = (event: MouseEvent) => {
      const targetEl = event.target as Node | null;
      if (switcherRef.current && targetEl && !switcherRef.current.contains(targetEl)) {
        setDropdownOpen(false);
      }
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.stopPropagation();
        setDropdownOpen(false);
      }
    };
    document.addEventListener('mousedown', onPointerDown);
    document.addEventListener('keydown', onKeyDown, true);
    return () => {
      cancelAnimationFrame(timer);
      document.removeEventListener('mousedown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown, true);
    };
  }, [dropdownOpen, loadWorkspaceIndex]);
  const openSwitcher = (focusInput = true) => {
    setPathQuery('');
    setDropdownOpen(true);
    if (focusInput) {
      requestAnimationFrame(() => pathInputRef.current?.focus());
    }
  };
  const openSelectedPath = (rawPath: string) => {
    const clean = rawPath.trim();
    if (!clean) return;
    setDropdownOpen(false);
    setPathQuery('');
    void useStore.getState().openPreview(clean);
  };
  const filteredItems = useMemo(
    () =>
      filterPreviewSwitcherItems({
        candidates,
        workspaceFiles: fileIndex?.items,
        query: pathQuery,
        limit: 24,
      }),
    [candidates, fileIndex?.items, pathQuery],
  );
  const rawUrl =
    activePath && data && !virtualFile ? previewRawUrl(sessionId, workspace, activePath) : '';
  const resolveMdImageUrl = useCallback(
    (rawSrc: string) => {
      const resolved = resolveMarkdownRelativePath(activePath, rawSrc);
      if (!resolved || (!sessionId && !workspace)) return null;
      return previewRawUrl(sessionId, workspace, resolved);
    },
    [activePath, sessionId, workspace],
  );
  const resolveMdLinkFile = useCallback(
    (rawHref: string) => resolveMarkdownRelativePath(activePath, rawHref),
    [activePath],
  );
  const openMdFile = useCallback((resolvedPath: string) => {
    void useStore.getState().openPreview(resolvedPath);
  }, []);
  const copySource = async () => {
    const text = editing ? draft : content;
    if (!text) return;
    const ok = await writeClipboard(text);
    if (!ok) {
      useStore.getState().showNotice('复制失败，请手动选中内容复制');
      return;
    }
    setCopied(true);
    if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current);
    copyTimerRef.current = window.setTimeout(() => setCopied(false), 1400);
  };
  const startEdit = () => {
    if (!canEdit) return;
    setDraft(content);
    setSaveError('');
    setConflict(false);
    setEditing(true);
    if (hasPreviewSourceSwitch) setViewMode('source');
    requestAnimationFrame(() => editorRef.current?.focus());
  };
  const cancelEdit = () => {
    setEditing(false);
    setDraft(content);
    setSaveError('');
    setConflict(false);
  };
  const saveEdit = useCallback(async () => {
    if (!canEdit || !activePath || saving) return;
    setSaving(true);
    setSaveError('');
    setConflict(false);
    try {
      const res = await api.saveFile(sessionId, workspace, activePath, draft, data?.sha256);
      useStore.setState((draftState) => {
        if (!draftState._previewData) return;
        draftState._previewData = {
          ...draftState._previewData,
          content: draft,
          size: res?.size ?? draft.length,
          sha256: res?.sha256 ?? draftState._previewData.sha256,
        };
      });
      setEditing(false);
      useStore.getState().showNotice(`已保存 ${activePath}`);
    } catch (error) {
      if (error instanceof ApiError && error.status === 409) {
        setConflict(true);
        setSaveError('文件在磁盘上已被外部修改，请先刷新后再合并改动。');
      } else {
        setSaveError(errorInfo(error).message || '保存失败');
      }
    } finally {
      setSaving(false);
    }
  }, [canEdit, activePath, saving, sessionId, workspace, draft, data?.sha256]);
  const openNative = async (mode: 'open' | 'reveal' | 'ide' | 'terminal') => {
    if (!activePath || openingNative || virtualFile) {
      if (virtualFile)
        useStore.getState().showNotice('内联生成画布尚未写入工作区文件，请先下载或保存到工作区');
      return;
    }
    setOpeningNative(true);
    try {
      const targetLine =
        mode === 'ide' ? (selectedRange?.start ?? (line && line > 0 ? line : null)) : null;
      const res = await api.openFileNative(sessionId, workspace, activePath, mode, targetLine);
      if (res && !res.ok) {
        useStore
          .getState()
          .showNotice(
            [res.message, res.alternative].filter(Boolean).join(' ') ||
              '当前环境无法直接打开本机应用',
          );
      } else if (res?.ok && (mode === 'ide' || mode === 'terminal')) {
        useStore.getState().showNotice(res.message);
      }
    } catch (error) {
      useStore.getState().showNotice(errorInfo(error).message || '打开失败');
    } finally {
      setOpeningNative(false);
    }
  };
  const triggerDownload = () => {
    if (!activePath) return;
    if (virtualFile || !rawUrl) {
      const name =
        activePath.split(/[\\/]/).pop() ||
        (isSvg ? 'preview.svg' : isMarkdown ? 'preview.md' : 'preview.html');
      const fallbackMime = resolveVirtualDownloadMime({ isSvg, isMarkdown });
      if (!saveTextFile(content, name, document, fallbackMime)) {
        useStore.getState().showNotice('当前环境不支持直接下载，请点击复制源码');
      }
      return;
    }
    const href = previewRawUrl(sessionId, workspace, activePath, true);
    const link = document.createElement('a');
    link.href = href;
    link.download = activePath.split(/[\\/]/).pop() || '';
    link.style.display = 'none';
    document.body.append(link);
    link.click();
    link.remove();
  };
  const openFullscreen = () => {
    if (!isSandboxable || !content) return;
    useStore.getState().setUi({
      sandboxModal: {
        source: content,
        title: activePath || '交互预览',
        fileName: activePath || (isSvg ? 'preview.svg' : 'preview.html'),
        centerSvg: isSvg,
      },
    });
  };
  const openInPilotIde = useCallback(() => {
    if (!activePath || virtualFile) return;
    const targetLine = selectedRange?.start ?? (line && line > 0 ? line : undefined);
    setWorkbenchIdeMode(true);
    void useIdeStore.getState().openFile(sessionId, workspace, activePath, { line: targetLine });
  }, [activePath, virtualFile, selectedRange?.start, line, sessionId, workspace]);
  const overflowItems: DropdownMenuItemData[] = useMemo(() => {
    const items: DropdownMenuItemData[] = [];
    if (!virtualFile && activePath) {
      items.push(
        {
          id: 'open-pilot-ide',
          label: '在内置 IDE 中编辑',
          icon: <Icon name="code" />,
          onClick: openInPilotIde,
        },
        {
          id: 'refresh',
          label: '刷新文件',
          icon: <Icon name="refresh" />,
          onClick: () => {
            void useStore.getState().openPreview(activePath, line);
          },
        },
      );
    }
    if (isSandboxable && content) {
      items.push({
        id: 'fullscreen',
        label: '全屏交互视图',
        icon: <Icon name="image" />,
        onClick: openFullscreen,
      });
    }
    if (canEdit && !virtualFile && hasPreviewSourceSwitch) {
      items.push({
        id: 'edit',
        label: '编辑源码',
        icon: <Icon name="edit" />,
        onClick: startEdit,
      });
    }
    if (!virtualFile && activePath) {
      items.push(
        {
          id: 'open-ide',
          label: '在外部 IDE 中打开',
          icon: <Icon name="code" />,
          isDisabled: openingNative,
          onClick: () => {
            void openNative('ide');
          },
        },
        {
          id: 'open-native',
          label: '用本机应用打开',
          icon: <Icon name="file" />,
          isDisabled: openingNative,
          onClick: () => {
            void openNative('open');
          },
        },
        {
          id: 'reveal-folder',
          label: '在文件夹中显示',
          icon: <Icon name="folderOpen" />,
          isDisabled: openingNative,
          onClick: () => {
            void openNative('reveal');
          },
        },
      );
    }
    if (activePath) {
      items.push({
        id: 'download',
        label: '下载文件',
        icon: <Icon name="inbox" />,
        onClick: triggerDownload,
      });
    }
    return items;
  }, [
    activePath,
    line,
    isSandboxable,
    content,
    canEdit,
    virtualFile,
    hasPreviewSourceSwitch,
    openingNative,
    openInPilotIde,
  ]);
  const clearLineSelection = useCallback(() => {
    setLineSelection(null);
  }, []);
  const handleLineMouseDown = useCallback(
    (event: ReactMouseEvent<HTMLSpanElement>) => {
      // 已有锚点时按住 Shift 点击行区间，阻止浏览器原生划词涂抹大片文本，同时完全保留普通拖选复制
      if (event.shiftKey && lineSelection) {
        event.preventDefault();
        window.getSelection?.()?.removeAllRanges?.();
      }
    },
    [lineSelection],
  );
  const handleLineClick = useCallback(
    (lineNo: number, shiftKey: boolean) => {
      const hasTextSelection = !shiftKey && Boolean(window.getSelection?.()?.toString());
      setLineSelection((current) =>
        nextLineSelection(current, lineNo, {
          shiftKey,
          totalLines: lines.length,
          hasTextSelection,
        }),
      );
    },
    [lines.length],
  );
  const insertIntoComposer = useCallback((text: string, notice?: string): boolean => {
    const state = useStore.getState();
    const composer = state.composerApi;
    if (!composer) {
      state.showNotice('当前输入框不可用，请切换到对话视图后重试');
      return false;
    }
    const existing = typeof composer.getText === 'function' ? composer.getText() : '';
    composer.appendText(existing.trim() ? `\n\n${text}` : text);
    requestAnimationFrame(() => composer.focus());
    if (notice) state.showNotice(notice);
    return true;
  }, []);
  const dispatchPairPrompt = useCallback(
    async (kind: PreviewPairPromptKind, question?: string): Promise<boolean> => {
      if (!activePath || !selectedRange || pairSending) return false;
      const snippet = extractSelectedCodeSnippet(lines, selectedRange.start, selectedRange.end);
      const prompt = buildPreviewPairPrompt(kind, {
        path: activePath,
        start: selectedRange.start,
        end: selectedRange.end,
        snippet,
        question,
      });
      const state = useStore.getState();
      const kindLabel =
        kind === 'explain' ? '架构师讲解请求' : kind === 'review' ? '结对审阅请求' : '代码提问'; // 运行中无法直接开启新一轮回复时，自动填入输入框并清晰提示，避免丢失提问或静默覆盖
      if (state.running || state.cancelling || state.pausing) {
        const filled = insertIntoComposer(
          prompt,
          `当前任务运行中，已将${kindLabel}填入输入框，可随时发送或排队`,
        );
        if (filled) setLineSelection(null);
        return filled;
      }
      const prevNoticeAt = state.ui.notice?.at ?? 0;
      setPairSending(true);
      try {
        const sent = Boolean(await state.submitInput(prompt));
        if (sent) {
          setLineSelection(null);
          return true;
        }
        const latest = useStore.getState();
        if (latest.ui.workspaceConflict) return false;
        const submitNoticed = (latest.ui.notice?.at ?? 0) !== prevNoticeAt;
        const filled = insertIntoComposer(
          prompt,
          submitNoticed ? undefined : `暂时无法直接发送，已将${kindLabel}填入输入框`,
        );
        if (filled) setLineSelection(null);
        return filled;
      } catch (error) {
        const message = errorInfo(error).message;
        const filled = insertIntoComposer(
          prompt,
          `直接发送失败${
            message
              ? `（${message}
  ）`
              : ''
          }，已将${kindLabel}填入输入框`,
        );
        if (filled) setLineSelection(null);
        return filled;
      } finally {
        setPairSending(false);
      }
    },
    [activePath, selectedRange, pairSending, lines, insertIntoComposer],
  );
  const quoteSelectionToComposer = useCallback(() => {
    if (!activePath || !selectedRange) return;
    const snippet = extractSelectedCodeSnippet(lines, selectedRange.start, selectedRange.end);
    const quote = buildPreviewComposerQuote({
      path: activePath,
      start: selectedRange.start,
      end: selectedRange.end,
      snippet,
    });
    if (insertIntoComposer(quote)) {
      setLineSelection(null);
    }
  }, [activePath, selectedRange, lines, insertIntoComposer]);
  function renderCodeLines(withSourceClass: boolean) {
    const preClass = `preview-body${wrap ? '' : ' is-nowrap'}${withSourceClass ? ' preview-source' : ''}`;
    return (
      <pre ref={sourceRef} id="preview-body" className={preClass}>
        {' '}
        <span className="preview-code-lines">
          {' '}
          {lines.map((lineText, index) => {
            const lineNo = index + 1;
            const isTarget = Boolean(target && lineNo === target);
            const isSelected = Boolean(
              selectedRange && lineNo >= selectedRange.start && lineNo <= selectedRange.end,
            );
            const lineTokens = highlightedLines?.[index];
            return (
              <span
                key={lineNo}
                data-line={lineNo}
                aria-current={isTarget ? 'location' : undefined}
                data-selected={isSelected ? 'true' : undefined}
                className={`preview-source-line${isSelected ? ' is-selected' : ''}`}
                onMouseDown={handleLineMouseDown}
                onClick={(event) => handleLineClick(lineNo, event.shiftKey)}
              >
                {' '}
                {lineTokens && lineTokens.length > 0
                  ? lineTokens.map((tok, idx) =>
                      tok.kind === 'plain' ? (
                        tok.text
                      ) : (
                        <span key={idx} className={`tok-${tok.kind}`}>
                          {tok.text}
                        </span>
                      ),
                    )
                  : lineText || '\u200b'}
              </span>
            );
          })}
        </span>{' '}
      </pre>
    );
  }
  function renderEmptyState() {
    const topCandidates = candidates.slice(0, 6);
    return (
      <div className="preview-empty-wrap">
        {' '}
        <EmptyState
          className="preview-empty-card"
          icon={<Icon name="file" />}
          title="尚未打开预览文件"
          description="从本轮成果或近期工作区文件打开，支持交互 HTML/SVG 画布、Markdown、代码与 Office 文档。"
          action={
            <ActionButton
              size="sm"
              variant="secondary"
              label="选择文件…"
              onClick={() => openSwitcher(true)}
            />
          }
        />{' '}
        {topCandidates.length > 0 && (
          <section className="recent-files-card" aria-label="近期与候选文件">
            {' '}
            <div className="recent-files-head">
              {' '}
              <span className="recent-files-heading">候选与近期文件</span>{' '}
              <span className="recent-files-count tabular-nums">{candidates.length}</span>{' '}
            </div>{' '}
            <div className="recent-files-list">
              {' '}
              {topCandidates.map((item) => (
                <ActionButton
                  key={item.path}
                  size="sm"
                  variant="subtle"
                  className="recent-file-row"
                  label={item.path}
                  onClick={() => openSelectedPath(item.path)}
                >
                  {' '}
                  <span className="recent-file-main">
                    {' '}
                    <span className="recent-file-name" title={item.path}>
                      {item.name}
                    </span>{' '}
                    <span className="recent-file-meta">{item.subtitle}</span>{' '}
                  </span>{' '}
                  <StatusPill size="sm" className="recent-file-badge">
                    {item.badge}
                  </StatusPill>{' '}
                </ActionButton>
              ))}
            </div>{' '}
          </section>
        )}
      </div>
    );
  }
  function renderContent() {
    if (loading) {
      return (
        <div className="preview-loading-wrap" role="status">
          {' '}
          <span className="preview-loading-text">正在读取文件…</span>{' '}
        </div>
      );
    }
    if (!data) {
      return renderEmptyState();
    }
    if (editing && canEdit) {
      return (
        <div className="preview-editor-wrap">
          {' '}
          {saveError && (
            <div className="preview-editor-alert" role="alert">
              {' '}
              <span>{saveError}</span>{' '}
              {conflict && (
                <ActionButton
                  size="xs"
                  variant="ghost"
                  label="重新读取"
                  onClick={() => activePath && void useStore.getState().openPreview(activePath)}
                />
              )}
            </div>
          )}
          <textarea
            ref={editorRef}
            id="preview-editor"
            className={`preview-editor${wrap ? '' : ' is-nowrap'}`}
            disabled={saving}
            value={draft}
            onChange={(event) => setDraft(event.target.value)}
            onKeyDown={(event) => {
              if (event.nativeEvent?.isComposing || event.keyCode === 229) return;
              if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 's') {
                event.preventDefault();
                void saveEdit();
              } else if (event.key === 'Escape' && !dirty) {
                event.preventDefault();
                cancelEdit();
              } else if (
                !event.metaKey &&
                !event.ctrlKey &&
                !event.altKey &&
                (event.key === 'Tab' || event.key === 'Enter')
              ) {
                const targetEl = event.currentTarget;
                const edited = applyCodeEditorKey(
                  draft,
                  targetEl.selectionStart ?? draft.length,
                  targetEl.selectionEnd ?? draft.length,
                  event.key,
                  event.shiftKey,
                );
                if (!edited) return;
                event.preventDefault();
                setDraft(edited.value);
                requestAnimationFrame(() => {
                  targetEl.setSelectionRange(edited.selectionStart, edited.selectionEnd);
                });
              }
            }}
            aria-label={`编辑 ${activePath}`}
            spellCheck={false}
          />{' '}
        </div>
      );
    }
    if (isSandboxable) {
      if (viewMode === 'source') {
        return renderCodeLines(Boolean(target) || true);
      }
      return (
        <div className={`preview-stage${viewport === 'mobile' ? ' is-mobile-viewport' : ''}`}>
          {' '}
          <div className="preview-stage-frame">
            {' '}
            <SandboxFrame
              source={content}
              title={activePath || '交互画布'}
              fileName={activePath || (isSvg ? 'canvas.svg' : sandboxDownloadFileName(activePath))}
              mode="fill"
              showToolbar={false}
              centerSvg={isSvg}
              onShowSource={() => setViewMode('source')}
            />{' '}
          </div>{' '}
        </div>
      );
    }
    if (kind === 'image' && rawUrl) return <ImageFileViewer url={rawUrl} name={activePath} />;
    if (kind === 'pdf' && rawUrl) return <PdfPreview url={rawUrl} name={activePath} />;
    if ((kind === 'audio' || kind === 'video') && rawUrl)
      return <MediaFileViewer kind={kind} url={rawUrl} mimeType={data.mimeType} />;
    if (
      (kind === 'docx' ||
        kind === 'xlsx' ||
        kind === 'pptx' ||
        kind === 'archive' ||
        kind === 'sqlite') &&
      data.structured
    ) {
      return <OfficePreview structured={data.structured} />;
    }
    if (kind === 'font' && rawUrl) {
      return (
        <IdeFontViewer
          url={rawUrl}
          name={activePath.split(/[\\/]/).pop() || activePath}
          onOpenNative={
            !virtualFile
              ? () => {
                  void openNative('open');
                }
              : undefined
          }
          onDownload={triggerDownload}
        />
      );
    }
    if (data.binary || kind === 'binary') {
      const head4kUrl =
        !virtualFile && activePath
          ? api.fileRawUrl(sessionId, workspace, activePath, false, 4096)
          : '';
      if (head4kUrl) {
        return (
          <IdeHexViewer
            headUrl={head4kUrl}
            path={activePath}
            size={data.size}
            onOpenNative={() => {
              void openNative('open');
            }}
            onReveal={() => {
              void openNative('reveal');
            }}
            onDownload={triggerDownload}
          />
        );
      }
      return (
        <EmptyState
          className="preview-empty-card"
          icon={<Icon name="file" />}
          title="二进制文件不支持直接文本预览"
          description={activePath ? `${activePath} (${formatBytes(data.size, '0 B')})` : undefined}
          action={
            rawUrl ? (
              <ActionButton
                size="sm"
                variant="secondary"
                label="下载文件"
                onClick={triggerDownload}
              />
            ) : undefined
          }
        />
      );
    }
    if (line && content) return renderCodeLines(true);
    const text = data.truncated ? `${content}\n\n…（内容过长，已截断）` : content || '（空文件）';
    if (isMarkdown) {
      if (viewMode === 'source') return renderCodeLines(Boolean(target));
      return (
        <div id="preview-body" className="preview-body preview-markdown">
          {' '}
          <MarkdownBody
            text={text}
            resolveImageUrl={resolveMdImageUrl}
            resolveLinkFile={resolveMdLinkFile}
            openFile={openMdFile}
          />{' '}
        </div>
      );
    }
    if (isNotebook) {
      if (viewMode === 'source') return renderCodeLines(Boolean(target));
      return <NotebookViewer content={content} filePath={activePath || 'notebook.ipynb'} />;
    }
    if (isTabular) return <StructuredDocumentView text={content} filename={activePath} />;
    if (content) return renderCodeLines(false);
    return (
      <pre id="preview-body" className={`preview-body${wrap ? '' : ' is-nowrap'}`}>
        {text}
      </pre>
    );
  }
  const location = activePath ? formatCandidateLocation(activePath) : null;
  const switcherLabel = location?.name || '选择文件…';
  const switcherDir = location?.dir ? `${location.dir}/` : '';
  const showSourceToolbar = Boolean(
    data && kind === 'text' && (!hasPreviewSourceSwitch || viewMode === 'source' || editing),
  );
  const canRichPreview = Boolean(
    data && (kind !== 'binary' || (!virtualFile && Boolean(activePath))),
  );
  return (
    <div id="panel-preview" className={`panel${canRichPreview ? ' has-content' : ''}`}>
      {' '}
      <div className="panel-toolbar preview-toolbar">
        {' '}
        <div ref={switcherRef} className="preview-switcher-wrap">
          {' '}
          <ActionButton
            size="sm"
            variant="subtle"
            className={`preview-switcher-btn${dropdownOpen ? ' is-open' : ''}`}
            aria-expanded={dropdownOpen}
            aria-haspopup="dialog"
            label={activePath ? `切换预览文件 (${activePath})` : '选择预览文件'}
            title={activePath || '点击选择或输入工作区路径'}
            onClick={() => setDropdownOpen((open) => !open)}
          >
            {' '}
            <Icon name="file" />{' '}
            {switcherDir && <span className="preview-switcher-dir">{switcherDir}</span>}
            <span className="preview-switcher-name">{switcherLabel}</span>{' '}
            <Icon name="chevron" className="preview-switcher-caret" />{' '}
          </ActionButton>{' '}
          {dropdownOpen && (
            <div className="preview-dropdown" role="dialog" aria-label="切换预览文件">
              {' '}
              <div className="preview-dropdown-search">
                {' '}
                <input
                  ref={pathInputRef}
                  id="preview-path"
                  className="preview-dropdown-input"
                  value={pathQuery}
                  placeholder="输入文件路径按回车打开，或模糊筛选…"
                  aria-label="预览文件路径"
                  onChange={(event) => setPathQuery(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === 'Escape') {
                      event.preventDefault();
                      event.stopPropagation();
                      setDropdownOpen(false);
                      return;
                    }
                    if (event.nativeEvent?.isComposing || event.keyCode === 229) return;
                    if (event.key === 'Enter') {
                      event.preventDefault();
                      const trimmed = pathQuery.trim();
                      if (trimmed) openSelectedPath(trimmed);
                      else if (filteredItems[0]) openSelectedPath(filteredItems[0].path);
                    }
                  }}
                />{' '}
                <ActionButton
                  id="preview-refresh"
                  size="xs"
                  variant="secondary"
                  label="打开"
                  disabled={!pathQuery.trim()}
                  onClick={() => openSelectedPath(pathQuery)}
                />{' '}
              </div>{' '}
              <div className="preview-dropdown-list">
                {' '}
                {filteredItems.length > 0 ? (
                  filteredItems.map((item) => {
                    const current = Boolean(activePath && samePath(activePath, item.path));
                    return (
                      <ActionButton
                        key={item.path}
                        size="sm"
                        variant="subtle"
                        className={`preview-dd-item${current ? ' is-current' : ''}`}
                        label={item.path}
                        onClick={() => openSelectedPath(item.path)}
                      >
                        {' '}
                        <span className="preview-dd-item-main">
                          {' '}
                          <span className="preview-dd-item-name">{item.name}</span>{' '}
                          <span className="preview-dd-item-meta">{item.subtitle}</span>{' '}
                        </span>{' '}
                        <StatusPill size="sm" className="preview-dd-item-badge">
                          {item.badge}
                        </StatusPill>{' '}
                      </ActionButton>
                    );
                  })
                ) : (
                  <div className="preview-dropdown-empty">
                    未找到匹配的工作区文件，可直接输入完整相对路径并回车打开。
                  </div>
                )}
              </div>{' '}
            </div>
          )}
        </div>{' '}
        <div className="preview-toolbar-actions">
          {' '}
          {returnInspectorTab === 'changes' && (
            <ActionButton
              id="preview-back-changes"
              size="xs"
              variant="ghost"
              label="返回变更"
              title="回到变更审阅面"
              onClick={() =>
                useStore.getState().setUi({ inspectorTab: 'changes', returnInspectorTab: null })
              }
            />
          )}
          {hasPreviewSourceSwitch && !editing && (
            <div className="preview-seg-group" role="tablist" aria-label="视图模式">
              {' '}
              <ActionButton
                role="tab"
                aria-selected={viewMode === 'preview'}
                size="xs"
                variant="subtle"
                className={`preview-seg-btn${viewMode === 'preview' ? ' is-active' : ''}`}
                label="预览"
                onClick={() => setViewMode('preview')}
              />{' '}
              <ActionButton
                role="tab"
                aria-selected={viewMode === 'source'}
                size="xs"
                variant="subtle"
                className={`preview-seg-btn${viewMode === 'source' ? ' is-active' : ''}`}
                label="源码"
                onClick={() => setViewMode('source')}
              />{' '}
            </div>
          )}
          {canEdit &&
            !editing &&
            (!hasPreviewSourceSwitch || viewMode === 'source') &&
            !virtualFile && (
              <>
                {' '}
                <ActionButton
                  id="preview-open-ide"
                  size="xs"
                  variant="subtle"
                  icon={<Icon name="code" />}
                  label="IDE"
                  title="切换到 Pilot 内置 IDE 在 CodeMirror 6 中编辑与调试此文件"
                  onClick={openInPilotIde}
                />{' '}
                <ActionButton
                  id="preview-edit"
                  size="xs"
                  variant="secondary"
                  label="编辑"
                  title="直接微调当前文本文件"
                  onClick={startEdit}
                />{' '}
              </>
            )}
          {editing && (
            <>
              {' '}
              <ActionButton
                size="xs"
                variant="primary"
                label={saving ? '保存中…' : '保存'}
                disabled={saving || !dirty}
                title={`保存 (${shortcut('S')})`}
                onClick={() => {
                  void saveEdit();
                }}
              />{' '}
              <ActionButton
                size="xs"
                variant="ghost"
                label="取消"
                disabled={saving}
                onClick={cancelEdit}
              />{' '}
            </>
          )}
          {showSourceToolbar && (
            <ActionButton
              size="xs"
              variant="ghost"
              className={`preview-wrap${wrap ? ' is-on' : ''}`}
              aria-pressed={wrap}
              label="换行"
              title={wrap ? '切换为横向滚动' : '切换为自动换行'}
              onClick={() => setWrap((current) => !current)}
            />
          )}
          {data && kind === 'text' && (
            <IconActionButton
              size="xs"
              variant="ghost"
              label={copied ? '已复制' : '复制内容'}
              disabled={!content && !draft}
              icon={<Icon name={copied ? 'check' : 'copy'} />}
              onClick={() => {
                void copySource();
              }}
            />
          )}
          {activePath && !editing && overflowItems.length > 0 && (
            <div className="preview-more-menu" data-workbench-menu-open={moreOpen || undefined}>
              {' '}
              <DropdownMenu
                aria-label="更多预览操作"
                menuWidth={184}
                placement="below"
                alignment="end"
                presentation={anchored ? 'popover' : 'bottom-sheet'}
                isMenuOpen={moreOpen}
                onOpenChange={setMoreOpen}
                renderTrigger={(props) => (
                  <IconActionButton
                    {...props}
                    size="xs"
                    variant="ghost"
                    label="更多操作"
                    icon={<Icon name="more" />}
                  />
                )}
                items={overflowItems}
              />{' '}
            </div>
          )}
        </div>{' '}
      </div>{' '}
      {data && activePath && (
        <div className="preview-meta">
          {' '}
          <div className="preview-meta-summary">
            {' '}
            <span className="preview-meta-path" title={activePath}>
              {activePath}
            </span>{' '}
            {kind === 'text' && (
              <>
                {' '}
                <span className="preview-meta-sep" aria-hidden="true">
                  ·
                </span>{' '}
                <span className="preview-meta-item">{`${lines.length} 行`}</span>{' '}
              </>
            )}
            <span className="preview-meta-sep" aria-hidden="true">
              ·
            </span>{' '}
            <span className="preview-meta-item">{formatBytes(data.size, '0 B')}</span>{' '}
            {data.truncated && (
              <>
                {' '}
                <span className="preview-meta-sep" aria-hidden="true">
                  ·
                </span>{' '}
                <span className="preview-meta-warn">已截断</span>{' '}
              </>
            )}
            {editing && (
              <>
                {' '}
                <span className="preview-meta-sep" aria-hidden="true">
                  ·
                </span>{' '}
                <span className="preview-meta-item">{dirty ? '未保存' : '编辑中'}</span>{' '}
              </>
            )}
            {line && kind === 'text' && !editing && (
              <>
                {' '}
                <span className="preview-meta-sep" aria-hidden="true">
                  ·
                </span>{' '}
                <span className={target ? 'preview-meta-line' : 'preview-meta-warn'}>
                  {' '}
                  {target ? `第 ${target} 行` : `第 ${line} 行不在预览范围内`}
                </span>{' '}
              </>
            )}
          </div>{' '}
          {isSandboxable && !editing && viewMode === 'preview' && (
            <div className="preview-vp-group" role="group" aria-label="画布视口">
              {' '}
              <ActionButton
                size="xs"
                variant="subtle"
                className={`preview-vp-btn${viewport === 'fluid' ? ' is-active' : ''}`}
                aria-pressed={viewport === 'fluid'}
                label="自适应"
                onClick={() => setViewport('fluid')}
              />{' '}
              <ActionButton
                size="xs"
                variant="subtle"
                className={`preview-vp-btn${viewport === 'mobile' ? ' is-active' : ''}`}
                aria-pressed={viewport === 'mobile'}
                label="360px"
                title="移动视口 (360px)"
                onClick={() => setViewport('mobile')}
              />{' '}
            </div>
          )}
        </div>
      )}
      {renderContent()}
      {isShowingCodeSource && selectedRange && activePath && (
        <PreviewPairBar
          path={activePath}
          start={selectedRange.start}
          end={selectedRange.end}
          sending={pairSending}
          onExplain={() => {
            void dispatchPairPrompt('explain');
          }}
          onReview={() => {
            void dispatchPairPrompt('review');
          }}
          onQuote={quoteSelectionToComposer}
          onAsk={(question) => dispatchPairPrompt('ask', question)}
          onClear={clearLineSelection}
        />
      )}
    </div>
  );
}
