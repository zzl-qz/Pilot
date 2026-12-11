import { useEffect, useMemo, useRef, useState } from 'react';
import { writeClipboard } from '../../lib/clipboard.js';
import { tokenizeCodeLines } from '../../lib/code-highlight.js';
import {
  isCommentEnterSubmit,
  parseNotebookJson,
  sanitizeRichHtml,
  sendUnifiedAnnotationToComposer,
  stripControlChars,
  type NotebookCell,
  type NotebookOutput,
  type ParsedNotebook,
  type UnifiedAnnotation
} from '../../lib/unified-annotations.js';
import { useStore } from '../../store.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';
import './NotebookViewer.css';

interface SavedCellAnnotation {
  id: string;
  cellIndex: number;
  cellType: 'code' | 'markdown' | 'raw';
  quote: string;
  comment: string;
}

function resolveNotebookHighlightLang(language: string): string | null {
  const key = (language || '').trim().toLowerCase();
  if (key.startsWith('py')) return 'py';
  if (key === 'javascript' || key === 'typescript' || key === 'js' || key === 'ts') return 'ts';
  if (key === 'java' || key === 'kotlin' || key === 'csharp') return 'java';
  if (key === 'go' || key === 'rust' || key === 'sql' || key === 'json' || key === 'yaml' || key === 'css') return key;
  if (key === 'bash' || key === 'sh' || key === 'shell') return 'sh';
  if (key === 'c' || key === 'cpp' || key === 'c++') return 'c';
  return null;
}

function escapeHtml(raw: string): string {
  return raw.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

function renderInlineMarkdown(raw: string): string {
  const escaped = escapeHtml(raw);
  return escaped
    .replace(/`([^`]+)`/g, '<code>$1</code>')
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/\*([^*]+)\*/g, '<em>$1</em>')
    .replace(/\[([^\]]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>');
}

/** 将 Notebook Markdown 单元格转为 HTML 并始终经 DOMPurify / sanitizeRichHtml 清洗。 */
function renderSafeNotebookMarkdown(source: string): string {
  const lines = String(source || '').replace(/\r\n?/g, '\n').split('\n');
  const html: string[] = [];
  let inCode = false;
  let codeLines: string[] = [];
  let listTag: '' | 'ul' | 'ol' = '';

  const closeList = () => {
    if (listTag) { html.push(`</${listTag}>`); listTag = ''; }
  };

  for (const line of lines) {
    if (line.trim().startsWith('```')) {
      closeList();
      if (inCode) {
        html.push(`<pre><code>${escapeHtml(codeLines.join('\n'))}</code></pre>`);
        inCode = false;
        codeLines = [];
      } else {
        inCode = true;
      }
      continue;
    }
    if (inCode) { codeLines.push(line); continue; }
    const trimmed = line.trim();
    if (!trimmed) { closeList(); continue; }
    const heading = /^(#{1,6})\s+(.+)$/.exec(trimmed);
    if (heading) {
      closeList();
      const level = heading[1].length;
      html.push(`<h${level}>${renderInlineMarkdown(heading[2])}</h${level}>`);
      continue;
    }
    const ulMatch = /^[-*+]\s+(.+)$/.exec(trimmed);
    if (ulMatch) {
      if (listTag !== 'ul') { closeList(); listTag = 'ul'; html.push('<ul>'); }
      html.push(`<li>${renderInlineMarkdown(ulMatch[1])}</li>`);
      continue;
    }
    const olMatch = /^\d+\.\s+(.+)$/.exec(trimmed);
    if (olMatch) {
      if (listTag !== 'ol') { closeList(); listTag = 'ol'; html.push('<ol>'); }
      html.push(`<li>${renderInlineMarkdown(olMatch[1])}</li>`);
      continue;
    }
    closeList();
    if (trimmed.startsWith('>')) {
      html.push(`<blockquote>${renderInlineMarkdown(trimmed.replace(/^>\s?/, ''))}</blockquote>`);
    } else {
      html.push(`<p>${renderInlineMarkdown(trimmed)}</p>`);
    }
  }
  if (inCode && codeLines.length) html.push(`<pre><code>${escapeHtml(codeLines.join('\n'))}</code></pre>`);
  closeList();
  return sanitizeRichHtml(html.join(''));
}

function cellTypeLabel(cellType: NotebookCell['cellType']): string {
  if (cellType === 'code') return '代码';
  if (cellType === 'markdown') return 'Markdown';
  return '原始';
}

function fallbackCellExcerpt(cell: NotebookCell): string {
  const clean = stripControlChars(cell.source).trim();
  if (clean) return clean.slice(0, 600);
  const firstText = cell.outputs.find((out) => out.text || out.evalue);
  if (firstText?.text) return firstText.text.trim().slice(0, 400);
  if (firstText?.evalue) return `${firstText.ename || 'Error'}: ${firstText.evalue}`.slice(0, 400);
  return `单元格 #${cell.index + 1}`;
}

function NotebookOutputView({ output, cellNumber, outputIndex }: { output: NotebookOutput; cellNumber: number; outputIndex: number }) {
  if (output.kind === 'stream') {
    const isErr = output.streamName === 'stderr';
    return <pre className={`nb-output-pre${isErr ? ' is-stderr' : ''}`}>{output.text || ''}</pre>;
  }
  if (output.kind === 'error') {
    const heading = output.evalue ? `${output.ename || 'Error'}: ${output.evalue}` : (output.ename || 'Error');
    return (
      <div className="nb-output-error" role="status">
        <div className="nb-output-error-title">{heading}</div>
        {output.traceback && <pre className="nb-output-error-tb">{output.traceback}</pre>}
      </div>
    );
  }
  return (
    <>
      {output.imageDataUri && (
        <img className="nb-output-img" src={output.imageDataUri} alt={`单元格 #${cellNumber} 图像输出 ${outputIndex + 1}`} />
      )}
      {output.html && (
        <div className="nb-output-html" dangerouslySetInnerHTML={{ __html: sanitizeRichHtml(output.html) }} />
      )}
      {!output.html && !output.imageDataUri && output.text && (
        <pre className="nb-output-pre">{output.text}</pre>
      )}
    </>
  );
}

function NotebookCodeBlock({ source, highlightLang }: { source: string; highlightLang: string | null }) {
  const lines = useMemo(() => String(source || '').split(/\r\n|\r|\n/), [source]);
  const tokens = useMemo(
    () => (highlightLang && lines.length <= 1500 ? tokenizeCodeLines(lines, highlightLang) : null),
    [lines, highlightLang]
  );
  return (
    <pre className="nb-code-pre">
      <code>
        {lines.map((line, idx) => {
          const lineTokens = tokens ? tokens[idx] : null;
          return (
            <span key={idx} className="preview-source-line">
              {lineTokens
                ? lineTokens.map((tok, i) => (tok.kind === 'plain' ? tok.text : <span key={i} className={`tok-${tok.kind}`}>{tok.text}</span>))
                : (line || '\u200b')}
              {lineTokens && !line ? '\u200b' : null}
            </span>
          );
        })}
      </code>
    </pre>
  );
}

/** Jupyter Notebook (.ipynb) 安全渲染与单元格锚点批注视图（支持 nbformat v3/v4、安全 HTML/图像输出与批量回传）。 */
export function NotebookViewer({
  content,
  filePath,
  onSendAnnotation
}: {
  content: string;
  filePath: string;
  onSendAnnotation?: (prompt: string) => void;
}) {
  const parsed: ParsedNotebook = useMemo(() => parseNotebookJson(content), [content]);
  const highlightLang = useMemo(() => resolveNotebookHighlightLang(parsed.language), [parsed.language]);

  const [copiedCell, setCopiedCell] = useState<number | null>(null);
  const [selectedQuotes, setSelectedQuotes] = useState<Record<number, string>>({});
  const [activeCommentCell, setActiveCommentCell] = useState<number | null>(null);
  const [commentDraft, setCommentDraft] = useState('');
  const [annotations, setAnnotations] = useState<SavedCellAnnotation[]>([]);
  const [batchExpanded, setBatchExpanded] = useState(true);

  const composingRef = useRef(false);
  const compositionEndedAtRef = useRef(0);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  useEffect(() => () => clearTimeout(copyTimerRef.current), []);

  const captureCellSelection = (cellIndex: number, container: HTMLElement | null) => {
    if (!container || typeof window === 'undefined') return;
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || !sel.anchorNode || !container.contains(sel.anchorNode)) return;
    const quote = stripControlChars(sel.toString()).trim().slice(0, 2000);
    if (quote) setSelectedQuotes((prev) => ({ ...prev, [cellIndex]: quote }));
  };

  const resolveCellQuote = (cell: NotebookCell): string => {
    return (selectedQuotes[cell.index] || '').trim() || fallbackCellExcerpt(cell);
  };

  const handleCopyCode = async (cell: NotebookCell) => {
    const ok = await writeClipboard(cell.source);
    if (!ok) {
      useStore.getState().showNotice('复制失败，请手动选择单元格代码');
      return;
    }
    setCopiedCell(cell.index);
    clearTimeout(copyTimerRef.current);
    copyTimerRef.current = setTimeout(() => setCopiedCell(null), 1400);
  };

  const handleQuoteCell = (cell: NotebookCell) => {
    const item: UnifiedAnnotation = {
      kind: 'notebook',
      path: filePath,
      cellIndex: cell.index,
      cellType: cell.cellType,
      quote: resolveCellQuote(cell),
      mode: 'quote'
    };
    sendUnifiedAnnotationToComposer(item, {
      onSendToChat: onSendAnnotation,
      notice: `已引用 Notebook 单元格 #${cell.index + 1}`
    });
  };

  const openCellComment = (cell: NotebookCell) => {
    setActiveCommentCell(cell.index);
    setCommentDraft('');
  };

  const addCellAnnotation = (cell: NotebookCell, sendImmediately = false) => {
    const trimmed = commentDraft.trim();
    if (!trimmed) return;
    const quote = resolveCellQuote(cell);
    if (sendImmediately) {
      const item: UnifiedAnnotation = {
        kind: 'notebook', path: filePath, cellIndex: cell.index, cellType: cell.cellType,
        quote, comment: trimmed, mode: 'comment'
      };
      sendUnifiedAnnotationToComposer(item, {
        onSendToChat: onSendAnnotation,
        notice: `已发送单元格 #${cell.index + 1} 批注到对话`
      });
    } else {
      setAnnotations((prev) => [...prev, {
        id: `nb-${cell.index}-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
        cellIndex: cell.index, cellType: cell.cellType, quote, comment: trimmed
      }]);
    }
    setActiveCommentCell(null);
    setCommentDraft('');
  };

  const sendBatchToComposer = (list: readonly SavedCellAnnotation[]) => {
    const items: UnifiedAnnotation[] = list.map((entry) => ({
      kind: 'notebook', path: filePath, cellIndex: entry.cellIndex,
      cellType: entry.cellType, quote: entry.quote, comment: entry.comment, mode: 'comment'
    }));
    const res = sendUnifiedAnnotationToComposer(items, {
      onSendToChat: onSendAnnotation,
      notice: `已将 ${items.length} 条 Notebook 批注填入对话`
    });
    if (res.sent && list.length === annotations.length) setAnnotations([]);
  };

  const fileLabel = (filePath || 'notebook.ipynb').split(/[\\/]/).pop() || 'notebook.ipynb';

  return (
    <section className="nb-root" aria-label={`${fileLabel} Notebook 视图`}>
      <header className="nb-header">
        <div className="nb-header-meta">
          <span className="nb-title" title={filePath}>{fileLabel}</span>
          {parsed.ok && (
            <>
              <StatusPill size="sm" tone="neutral" mono>{parsed.kernelName || parsed.language}</StatusPill>
              <StatusPill size="sm" tone="neutral" mono>v{parsed.nbformat}</StatusPill>
              <StatusPill size="sm" tone="info" mono>{parsed.cells.length} 单元格</StatusPill>
            </>
          )}
        </div>
        {annotations.length > 0 && (
          <div className="nb-actions">
            <StatusPill size="sm" tone="info" mono>{annotations.length} 条批注</StatusPill>
            <ActionButton size="xs" variant="primary" label="打包发回对话" onClick={() => sendBatchToComposer(annotations)} />
          </div>
        )}
      </header>

      {annotations.length > 0 && (
        <div className="nb-batch-bar" role="region" aria-label="Notebook 单元格批注汇总">
          <div className="nb-batch-head">
            <span>已收集 {annotations.length} 条单元格批注</span>
            <div className="nb-actions">
              <ActionButton size="xs" variant="ghost" label={batchExpanded ? '收起列表' : '展开列表'} onClick={() => setBatchExpanded((v) => !v)} />
              <ActionButton size="xs" variant="ghost" label="清空" onClick={() => setAnnotations([])} />
              <ActionButton size="xs" variant="primary" label="打包发回对话" onClick={() => sendBatchToComposer(annotations)} />
            </div>
          </div>
          {batchExpanded && (
            <ul className="nb-batch-list">
              {annotations.map((entry) => (
                <li key={entry.id} className="nb-batch-item">
                  <div className="nb-batch-item-body">
                    <div className="nb-header-meta">
                      <StatusPill size="sm" tone="info" mono>#{entry.cellIndex + 1}</StatusPill>
                      <span className="nb-batch-item-quote" title={entry.quote}>{entry.quote}</span>
                    </div>
                    <span className="nb-batch-item-note">{entry.comment}</span>
                  </div>
                  <div className="nb-actions">
                    <ActionButton size="xs" variant="ghost" label="发送" onClick={() => sendBatchToComposer([entry])} />
                    <ActionButton size="xs" variant="ghost" label="移除" onClick={() => setAnnotations((prev) => prev.filter((item) => item.id !== entry.id))} />
                  </div>
                </li>
              ))}
            </ul>
          )}
        </div>
      )}

      <div className="nb-body">
        {!parsed.ok && <div className="nb-error-box" role="alert">{parsed.error || 'Notebook 解析失败'}</div>}
        {parsed.ok && parsed.cells.length === 0 && <div className="nb-empty">该 Notebook 暂无单元格。</div>}
        {parsed.ok && parsed.cells.map((cell) => {
          const cellNo = cell.index + 1;
          const cellNoteCount = annotations.filter((a) => a.cellIndex === cell.index).length;
          const isCommenting = activeCommentCell === cell.index;
          const quotePreview = resolveCellQuote(cell);
          return (
            <article
              key={cell.index}
              className={`nb-cell is-${cell.cellType}${cellNoteCount > 0 ? ' is-annotated' : ''}`}
              data-nb-cell={cell.index}
              onMouseUp={(e) => captureCellSelection(cell.index, e.currentTarget)}
            >
              <div className="nb-cell-head">
                <div className="nb-header-meta">
                  <span className="nb-cell-gutter">#{cellNo}</span>
                  <StatusPill size="sm" tone={cell.cellType === 'code' ? 'info' : 'neutral'}>{cellTypeLabel(cell.cellType)}</StatusPill>
                  {cellNoteCount > 0 && <StatusPill size="sm" tone="ok" mono>{cellNoteCount} 批注</StatusPill>}
                </div>
                <div className="nb-actions">
                  {cell.cellType === 'code' && (
                    <ActionButton size="xs" variant="ghost" label={copiedCell === cell.index ? '已复制' : '复制代码'} onClick={() => { void handleCopyCode(cell); }} />
                  )}
                  <ActionButton size="xs" variant="ghost" label="引用" onClick={() => handleQuoteCell(cell)} />
                  <ActionButton size="xs" variant="secondary" label={isCommenting ? '收起批注' : '批注单元格'} onClick={() => (isCommenting ? setActiveCommentCell(null) : openCellComment(cell))} />
                </div>
              </div>

              {cell.cellType === 'markdown' && (
                <div className="nb-md-body" dangerouslySetInnerHTML={{ __html: renderSafeNotebookMarkdown(cell.source) }} />
              )}

              {cell.cellType === 'raw' && <pre className="nb-raw-pre">{cell.source}</pre>}

              {cell.cellType === 'code' && (
                <>
                  <div className="nb-code-wrap">
                    <span className="nb-code-prompt">In [{cell.executionCount ?? ' '}]:</span>
                    <NotebookCodeBlock source={cell.source} highlightLang={highlightLang} />
                  </div>
                  {cell.outputs.length > 0 && (
                    <div className="nb-outputs" aria-label={`单元格 #${cellNo} 输出`}>
                      {cell.outputs.map((output, outIdx) => (
                        <NotebookOutputView key={outIdx} output={output} cellNumber={cellNo} outputIndex={outIdx} />
                      ))}
                    </div>
                  )}
                </>
              )}

              {isCommenting && (
                <div className="nb-cell-composer" role="region" aria-label={`批注单元格 #${cellNo}`}>
                  <p className="nb-cell-quote-preview" title={quotePreview}>摘录：{quotePreview}</p>
                  <div className="nb-cell-input-row">
                    <input
                      type="text"
                      className="nb-cell-input"
                      aria-label={`单元格 #${cellNo} 批注意见`}
                      placeholder={`输入对单元格 #${cellNo} 的批注意见，回车加入批注清单…`}
                      value={commentDraft}
                      onChange={(e) => setCommentDraft(e.target.value)}
                      onCompositionStart={() => { composingRef.current = true; }}
                      onCompositionEnd={() => { composingRef.current = false; compositionEndedAtRef.current = Date.now(); }}
                      onKeyDown={(e) => {
                        if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); setActiveCommentCell(null); return; }
                        if (isCommentEnterSubmit(e, composingRef.current, compositionEndedAtRef.current)) { e.preventDefault(); addCellAnnotation(cell, false); }
                      }}
                    />
                    <ActionButton size="xs" variant="secondary" label="加入批注" disabled={!commentDraft.trim()} onClick={() => addCellAnnotation(cell, false)} />
                    <ActionButton size="xs" variant="primary" label="立即发回对话" disabled={!commentDraft.trim()} onClick={() => addCellAnnotation(cell, true)} />
                  </div>
                </div>
              )}
            </article>
          );
        })}
      </div>
    </section>
  );
}
