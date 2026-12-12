import { useEffect, useRef, useState } from 'react';
import { appendQuote } from '../lib/side-chat.js';
import {
  isCommentEnterSubmit,
  sendUnifiedAnnotationToComposer,
  type UnifiedAnnotation
} from '../lib/unified-annotations.js';
import { useStore } from '../store.js';
import { ActionButton } from './ui/ActionButton.js';

const EXCLUDED_SELECTION_SELECTOR =
  'input, textarea, select, [contenteditable="true"], .modal, [role="dialog"], .pdf-ann-stage, .notebook-cell, .selection-actions';
const SURFACE_SELECTOR = '.thread, #preview-body, .preview-markdown, #change-diff, .multi-file-diff, .work-preview';

export interface SelectionSurfaceContext {
  kind: 'thread' | 'code' | 'diff' | 'artifact';
  role?: 'user' | 'assistant';
  sequence?: number | null;
  path?: string;
  startLine?: number | null;
  endLine?: number | null;
  line?: number | null;
  title?: string;
}

type QueryableElement = {
  closest?: (selector: string) => QueryableElement | null;
  getAttribute?: (name: string) => string | null;
  querySelector?: (selector: string) => { textContent?: string | null } | null;
  classList?: { contains?: (cls: string) => boolean };
  textContent?: string | null;
};

function parsePositiveLine(value: string | null | undefined): number | null {
  const num = Number(String(value || '').trim());
  return Number.isFinite(num) && num > 0 ? Math.floor(num) : null;
}

export function resolveSelectionSurface(
  startEl: QueryableElement | null,
  endEl?: QueryableElement | null,
  snapshot?: { previewPath?: string; changeView?: string | null }
): SelectionSurfaceContext | null {
  if (!startEl || typeof startEl.closest !== 'function') return null;
  if (startEl.closest(EXCLUDED_SELECTION_SELECTOR) || endEl?.closest?.(EXCLUDED_SELECTION_SELECTOR)) {
    return null;
  }

  const threadEl = startEl.closest('.thread');
  if (threadEl) {
    const row = startEl.closest('[data-sequence]');
    const seqRaw = Number(row?.getAttribute?.('data-sequence'));
    return {
      kind: 'thread',
      sequence: row && Number.isFinite(seqRaw) ? seqRaw : null,
      role: row?.classList?.contains?.('msg-user') ? 'user' : 'assistant'
    };
  }

  const previewEl = startEl.closest('#preview-body, .preview-markdown');
  if (previewEl) {
    const sLine = parsePositiveLine(startEl.closest('[data-line]')?.getAttribute?.('data-line'));
    const eLine = parsePositiveLine(endEl?.closest?.('[data-line]')?.getAttribute?.('data-line'));
    const startLine = sLine != null && eLine != null ? Math.min(sLine, eLine) : (sLine ?? eLine);
    const endLine = sLine != null && eLine != null ? Math.max(sLine, eLine) : startLine;
    return {
      kind: 'code',
      path: (snapshot?.previewPath || '').trim() || '当前文件',
      startLine,
      endLine
    };
  }

  const diffEl = startEl.closest('#change-diff, .multi-file-diff');
  if (diffEl) {
    const fileCard = startEl.closest('.multi-diff-file');
    const multiPath = fileCard?.querySelector?.('.multi-diff-file-path')?.textContent?.trim();
    const diffLineEl = startEl.closest('.diff-line');
    const lineNo = parsePositiveLine(diffLineEl?.querySelector?.('.n')?.textContent);
    return {
      kind: 'diff',
      path: multiPath || (snapshot?.changeView || '').trim() || '工作区变更',
      line: lineNo
    };
  }

  const artifactEl = startEl.closest('.work-preview');
  if (artifactEl) {
    const detailEl = startEl.closest('.work-detail');
    const title = detailEl?.querySelector?.('h2')?.textContent?.trim() || '任务产物';
    return { kind: 'artifact', title };
  }

  return null;
}

export function buildSelectionAnnotation(
  surface: SelectionSurfaceContext,
  text: string,
  mode: 'quote' | 'comment',
  comment?: string
): UnifiedAnnotation {
  const quote = text.slice(0, 8000);
  const cleanComment = comment?.trim() || undefined;
  if (surface.kind === 'thread') {
    return { kind: 'thread', role: surface.role, sequence: surface.sequence, quote, comment: cleanComment, mode };
  }
  if (surface.kind === 'code') {
    return {
      kind: 'code',
      path: surface.path || '当前文件',
      startLine: surface.startLine,
      endLine: surface.endLine,
      quote,
      comment: cleanComment,
      mode
    };
  }
  if (surface.kind === 'diff') {
    return { kind: 'diff', path: surface.path || '工作区变更', line: surface.line, quote, comment: cleanComment, mode };
  }
  return { kind: 'artifact', title: surface.title || '任务产物', quote, comment: cleanComment, mode };
}

/**
 * 统一多视图选区浮动工具条：
 * - `.thread` 内保留「加到输入框 / 在侧边问 / 保存为想法」并增加「批注」
 * - `#preview-body / .preview-markdown / #change-diff / .multi-file-diff / .work-preview` 内提供「引用」与「批注」
 * - 明确排除输入框、弹窗、`.pdf-ann-stage` 与 `.notebook-cell`
 */
export function SelectionQuote() {
  const [menu, setMenu] = useState<{ text: string; left: number; top: number; surface: SelectionSurfaceContext } | null>(null);
  const [commentOpen, setCommentOpen] = useState(false);
  const [commentText, setCommentText] = useState('');
  const toolbar = useRef<HTMLDivElement>(null);
  const commentInput = useRef<HTMLInputElement>(null);
  const commentOpenRef = useRef(false);
  const composingRef = useRef(false);
  const compositionEndedAtRef = useRef(0);
  commentOpenRef.current = commentOpen;

  useEffect(() => {
    const update = () => {
      if (toolbar.current?.contains(document.activeElement) || commentOpenRef.current) return;
      const selection = window.getSelection();
      const text = selection?.toString().trim();
      if (!selection || !selection.rangeCount || !text) {
        setMenu(null);
        return;
      }
      const range = selection.getRangeAt(0);
      const startEl = range.startContainer.nodeType === Node.ELEMENT_NODE
        ? (range.startContainer as Element)
        : range.startContainer.parentElement;
      const endEl = range.endContainer.nodeType === Node.ELEMENT_NODE
        ? (range.endContainer as Element)
        : range.endContainer.parentElement;
      const uiState = useStore.getState().ui;
      const surface = resolveSelectionSurface(startEl, endEl, {
        previewPath: uiState.previewPath,
        changeView: uiState.changeView
      });
      const containerEl = startEl?.closest(SURFACE_SELECTOR) || null;
      if (!surface || !containerEl || !containerEl.contains(range.commonAncestorContainer)) {
        setMenu(null);
        return;
      }
      const rect = range.getBoundingClientRect();
      if (!rect.width && !rect.height) {
        setMenu(null);
        return;
      }
      const containerRect = containerEl.getBoundingClientRect();
      if (containerRect.height > 0 && (rect.bottom <= containerRect.top || rect.top >= containerRect.bottom)) {
        setMenu(null);
        return;
      }
      const minTop = Math.max(8, Math.ceil(containerRect.top) + 8);
      const preferredTop = rect.top - 52 >= minTop ? rect.top - 52 : rect.bottom + 8;
      setMenu({
        text: text.slice(0, 8000),
        surface,
        left: Math.max(8, Math.min(window.innerWidth - 280, rect.left + rect.width / 2 - 120)),
        top: Math.max(minTop, Math.min(window.innerHeight - 64, preferredTop))
      });
    };
    let frame = 0;
    const schedule = () => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(update);
    };
    document.addEventListener('mouseup', update);
    document.addEventListener('keyup', update);
    document.addEventListener('selectionchange', schedule);
    document.addEventListener('scroll', schedule, { capture: true, passive: true });
    return () => {
      cancelAnimationFrame(frame);
      document.removeEventListener('mouseup', update);
      document.removeEventListener('keyup', update);
      document.removeEventListener('selectionchange', schedule);
      document.removeEventListener('scroll', schedule, { capture: true });
    };
  }, []);

  if (!menu) return null;

  const closeMenu = () => {
    setCommentOpen(false);
    setCommentText('');
    setMenu(null);
  };

  const addToComposer = () => {
    const composerApi = useStore.getState().composerApi;
    if (composerApi) {
      appendQuote(composerApi.getText, composerApi.appendText, menu.text);
      composerApi.focus();
    }
    closeMenu();
  };

  const askInSideChat = () => {
    useStore.getState().askSideChat(menu.text);
    closeMenu();
  };

  const saveAsNote = () => {
    useStore.getState().setUi({ ideasOpen: true, ideaSeed: { text: menu.text } });
    closeMenu();
  };

  const quoteAnnotation = () => {
    sendUnifiedAnnotationToComposer(buildSelectionAnnotation(menu.surface, menu.text, 'quote'));
    closeMenu();
  };

  const openCommentBox = () => {
    setCommentOpen(true);
    requestAnimationFrame(() => commentInput.current?.focus());
  };

  const submitComment = () => {
    const body = commentText.trim();
    if (!body) return;
    sendUnifiedAnnotationToComposer(buildSelectionAnnotation(menu.surface, menu.text, 'comment', body));
    closeMenu();
  };

  return (
    <div
      className="selection-actions side-quote-actions"
      ref={toolbar}
      role="group"
      aria-label="选中文本操作"
      style={{ left: `${menu.left}px`, top: `${menu.top}px` }}
      onKeyDown={(event) => {
        if (event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
          closeMenu();
        }
      }}
      onMouseDown={(event) => {
        if (!(event.target instanceof HTMLInputElement) && !(event.target instanceof HTMLTextAreaElement)) {
          event.preventDefault();
        }
      }}
    >
      {menu.surface.kind === 'thread' ? (
        <>
          <ActionButton size="xs" variant="ghost" label="加到输入框" onClick={addToComposer} />
          <ActionButton size="xs" variant="ghost" label="在侧边问" onClick={askInSideChat} />
          <ActionButton size="xs" variant="ghost" label="保存为想法" onClick={saveAsNote} />
          <ActionButton size="xs" variant="ghost" label="批注" onClick={openCommentBox} />
        </>
      ) : (
        <>
          <ActionButton size="xs" variant="ghost" label="引用" onClick={quoteAnnotation} />
          <ActionButton size="xs" variant="ghost" label="批注" onClick={openCommentBox} />
        </>
      )}
      {commentOpen && (
        <form
          className="selection-comment-form"
          onSubmit={(event) => {
            event.preventDefault();
            submitComment();
          }}
        >
          <input
            ref={commentInput}
            type="text"
            className="selection-comment-input"
            aria-label="输入选区批注"
            placeholder="输入批注意见，回车填入对话…"
            value={commentText}
            onChange={(event) => setCommentText(event.target.value)}
            onCompositionStart={() => { composingRef.current = true; }}
            onCompositionEnd={() => {
              composingRef.current = false;
              compositionEndedAtRef.current = Date.now();
            }}
            onKeyDown={(event) => {
              if (isCommentEnterSubmit(event, composingRef.current, compositionEndedAtRef.current)) {
                event.preventDefault();
                submitComment();
              }
            }}
          />
          <ActionButton type="submit" size="xs" variant="primary" label="发送" disabled={!commentText.trim()} />
          <ActionButton size="xs" variant="ghost" label="取消" onClick={() => setCommentOpen(false)} />
        </form>
      )}
    </div>
  );
}
