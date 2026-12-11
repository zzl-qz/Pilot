import { useCallback, useEffect, useRef, useState } from 'react';
import type { PDFDocumentProxy, PDFPageProxy, RenderTask } from 'pdfjs-dist';
import workerUrl from 'pdfjs-dist/build/pdf.worker.min.mjs?url';
import { apiFetch } from '../../api.js';
import {
  isCommentEnterSubmit,
  sendUnifiedAnnotationToComposer,
  stripControlChars,
  type UnifiedAnnotation
} from '../../lib/unified-annotations.js';
import { ActionButton } from '../ui/ActionButton.js';
import { StatusPill } from '../ui/StatusPill.js';
import './PdfTextAnnotator.css';

const ZOOM_PRESETS = [0.75, 1, 1.25, 1.5] as const;

interface PdfTextSpan {
  key: string; str: string; left: number; top: number;
  fontSize: number; width?: number; angle: number; fontFamily: string;
}
interface PdfSavedAnnotation { id: string; page: number; quote: string; comment: string }
interface PdfPendingSelection { page: number; quote: string; commentOpen: boolean }
interface PdfModuleRef { Util: typeof import('pdfjs-dist').Util }

interface PdfPageViewProps {
  doc: PDFDocumentProxy; pdfMod: PdfModuleRef; pageNumber: number;
  zoom: number; containerWidth: number; eager: boolean;
  registerPageEl: (page: number, el: HTMLDivElement | null) => void;
  onBecomeVisible: (page: number) => void;
}

function PdfPageView({ doc, pdfMod, pageNumber, zoom, containerWidth, eager, registerPageEl, onBecomeVisible }: PdfPageViewProps) {
  const wrapRef = useRef<HTMLDivElement>(null);
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const [shouldRender, setShouldRender] = useState(eager);
  const [size, setSize] = useState({ w: 600, h: 780 });
  const [spans, setSpans] = useState<PdfTextSpan[]>([]);
  const [pageError, setPageError] = useState('');

  useEffect(() => { if (eager) setShouldRender(true); }, [eager]);

  useEffect(() => {
    const el = wrapRef.current;
    registerPageEl(pageNumber, el);
    if (!el || typeof IntersectionObserver === 'undefined') {
      setShouldRender(true);
      return () => registerPageEl(pageNumber, null);
    }
    const observer = new IntersectionObserver((entries) => {
      for (const entry of entries) {
        if (entry.isIntersecting) {
          setShouldRender(true);
          if (entry.intersectionRatio >= 0.4) onBecomeVisible(pageNumber);
        }
      }
    }, { rootMargin: '320px 0px', threshold: [0, 0.4] });
    observer.observe(el);
    return () => { observer.disconnect(); registerPageEl(pageNumber, null); };
  }, [pageNumber, registerPageEl, onBecomeVisible]);

  useEffect(() => {
    if (!shouldRender || !containerWidth) return;
    let cancelled = false;
    let renderTask: RenderTask | undefined;
    let pageProxy: PDFPageProxy | undefined;
    setPageError('');

    void doc.getPage(pageNumber).then(async (pdfPage) => {
      pageProxy = pdfPage;
      if (cancelled) return;
      const base = pdfPage.getViewport({ scale: 1 });
      const fit = Math.min(1.5, Math.max(0.35, (containerWidth - 40) / base.width));
      const viewport = pdfPage.getViewport({ scale: fit * zoom });
      const cssW = Math.max(1, Math.round(viewport.width));
      const cssH = Math.max(1, Math.round(viewport.height));
      setSize({ w: cssW, h: cssH });

      const canvas = canvasRef.current;
      if (canvas) {
        const dpr = typeof window !== 'undefined' ? (window.devicePixelRatio || 1) : 1;
        canvas.width = Math.max(1, Math.ceil(viewport.width * dpr));
        canvas.height = Math.max(1, Math.ceil(viewport.height * dpr));
        canvas.style.width = `${cssW}px`;
        canvas.style.height = `${cssH}px`;
        const ctx = canvas.getContext('2d', { alpha: false });
        if (!ctx) throw new Error('canvas context unavailable');
        renderTask = pdfPage.render({
          canvas, canvasContext: ctx, viewport,
          transform: dpr === 1 ? undefined : [dpr, 0, 0, dpr, 0, 0]
        });
        await renderTask.promise;
      }
      if (cancelled) return;

      const textContent = await pdfPage.getTextContent();
      if (cancelled) return;
      const nextSpans: PdfTextSpan[] = [];
      textContent.items.forEach((rawItem, idx) => {
        if (!('str' in rawItem) || !rawItem.str) return;
        const tx = pdfMod.Util.transform(viewport.transform, rawItem.transform);
        const fontSize = Math.max(6, Math.hypot(tx[2], tx[3]) || Math.hypot(tx[0], tx[1]) || 12);
        const angle = Math.atan2(tx[1], tx[0]);
        nextSpans.push({
          key: `${pageNumber}-${idx}`,
          str: rawItem.str,
          left: tx[4],
          top: tx[5] - fontSize * 0.88,
          fontSize,
          width: rawItem.width > 0 ? rawItem.width * viewport.scale : undefined,
          angle,
          fontFamily: textContent.styles?.[rawItem.fontName]?.fontFamily || 'sans-serif'
        });
      });
      setSpans(nextSpans);
    }).catch((reason: unknown) => {
      const errName = (reason as { name?: string } | null)?.name;
      if (!cancelled && errName !== 'RenderingCancelledException') setPageError(`第 ${pageNumber} 页渲染失败`);
    }).finally(() => {
      pageProxy?.cleanup();
      pageProxy = undefined;
    });

    return () => { cancelled = true; renderTask?.cancel(); pageProxy?.cleanup(); pageProxy = undefined; };
  }, [doc, pdfMod, pageNumber, zoom, containerWidth, shouldRender]);

  return (
    <div ref={wrapRef} className="pdf-ann-page" data-pdf-page={pageNumber} style={{ width: `${size.w}px`, height: `${size.h}px` }}>
      <span className="pdf-ann-page-badge"><StatusPill size="sm" tone="neutral" mono>P.{pageNumber}</StatusPill></span>
      {pageError ? (
        <div className="pdf-ann-status is-error" role="alert">{pageError}</div>
      ) : (
        <>
          <canvas ref={canvasRef} className="pdf-ann-canvas" aria-label={`PDF 第 ${pageNumber} 页`} />
          <div className="pdf-ann-text-layer" data-pdf-page={pageNumber} aria-label={`第 ${pageNumber} 页可选文本层`}>
            {spans.map((span) => (
              <span
                key={span.key}
                className="pdf-ann-text-span"
                style={{
                  left: `${span.left}px`,
                  top: `${span.top}px`,
                  fontSize: `${span.fontSize}px`,
                  fontFamily: span.fontFamily,
                  width: span.width ? `${span.width}px` : undefined,
                  transform: Math.abs(span.angle) > 0.001 ? `rotate(${span.angle}rad)` : undefined
                }}
              >
                {span.str}
              </span>
            ))}
          </div>
        </>
      )}
    </div>
  );
}

/** 支持 TextLayer 划选引用与页内锚点批注的 PDF 阅读器（复用 pdfjs-dist，无额外 CSS 脆弱依赖）。 */
export function PdfTextAnnotator({
  url,
  filePath,
  onSendAnnotation
}: {
  url: string;
  filePath: string;
  onSendAnnotation?: (prompt: string) => void;
}) {
  const stageRef = useRef<HTMLDivElement>(null);
  const pageElsRef = useRef<Map<number, HTMLDivElement>>(new Map());
  const commentInputRef = useRef<HTMLInputElement>(null);
  const composingRef = useRef(false);
  const compositionEndedAtRef = useRef(0);

  const [pdfDoc, setPdfDoc] = useState<PDFDocumentProxy | null>(null);
  const [pdfMod, setPdfMod] = useState<PdfModuleRef | null>(null);
  const [activePage, setActivePage] = useState(1);
  const [zoom, setZoom] = useState<number>(1);
  const [stageWidth, setStageWidth] = useState(680);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(0);
  const [selection, setSelection] = useState<PdfPendingSelection | null>(null);
  const [commentDraft, setCommentDraft] = useState('');
  const [annotations, setAnnotations] = useState<PdfSavedAnnotation[]>([]);
  const pageCount = pdfDoc?.numPages || 0;

  useEffect(() => {
    let active = true;
    const controller = new AbortController();
    let loadingTask: import('pdfjs-dist').PDFDocumentLoadingTask | undefined;
    setPdfDoc(null);
    setActivePage(1);
    setSelection(null);
    setCommentDraft('');
    setError('');
    setLoading(true);

    void apiFetch(url, { signal: controller.signal })
      .then((res) => { if (!res.ok) throw new Error(`HTTP ${res.status}`); return res.arrayBuffer(); })
      .then(async (buffer) => {
        if (!active) return;
        const mod = await import('pdfjs-dist');
        if (!active) return;
        mod.GlobalWorkerOptions.workerSrc = workerUrl;
        setPdfMod({ Util: mod.Util });
        loadingTask = mod.getDocument({ data: new Uint8Array(buffer.slice(0)) });
        const doc = await loadingTask.promise;
        if (!active) return;
        setPdfDoc(doc);
        setLoading(false);
      })
      .catch((err: unknown) => {
        if (!active || controller.signal.aborted) return;
        const msg = err instanceof Error && err.message ? err.message : 'PDF 读取或解析失败';
        setError(`无法加载 PDF（${msg}），请重试或下载后查看。`);
        setLoading(false);
      });

    return () => {
      active = false;
      controller.abort();
      if (loadingTask) void loadingTask.destroy().catch((err: unknown) => { void err; });
    };
  }, [url, attempt]);

  useEffect(() => {
    const el = stageRef.current;
    if (!el) return;
    let raf = 0;
    const measure = () => {
      const next = Math.floor(el.clientWidth);
      if (next > 0) setStageWidth((prev) => (Math.abs(prev - next) <= 2 ? prev : next));
    };
    const schedule = () => { cancelAnimationFrame(raf); raf = requestAnimationFrame(measure); };
    measure();
    if (typeof ResizeObserver === 'undefined') {
      window.addEventListener('resize', schedule);
      return () => { cancelAnimationFrame(raf); window.removeEventListener('resize', schedule); };
    }
    const observer = new ResizeObserver(schedule);
    observer.observe(el);
    return () => { cancelAnimationFrame(raf); observer.disconnect(); };
  }, []);

  const registerPageEl = useCallback((page: number, el: HTMLDivElement | null) => {
    if (el) pageElsRef.current.set(page, el);
    else pageElsRef.current.delete(page);
  }, []);

  const scrollToPage = useCallback((target: number) => {
    const clamped = Math.max(1, Math.min(pageCount || 1, target));
    setActivePage(clamped);
    pageElsRef.current.get(clamped)?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  }, [pageCount]);

  const capturePdfSelection = useCallback(() => {
    const stage = stageRef.current;
    if (!stage || typeof window === 'undefined') return;
    const sel = window.getSelection();
    if (!sel || sel.isCollapsed || sel.rangeCount === 0 || !sel.anchorNode || !stage.contains(sel.anchorNode)) return;
    const quote = stripControlChars(sel.toString()).replace(/\s+/g, ' ').trim().slice(0, 2000);
    if (!quote) return;
    const originEl = sel.anchorNode.nodeType === 1 ? (sel.anchorNode as Element) : sel.anchorNode.parentElement;
    const pageEl = originEl?.closest('[data-pdf-page]');
    const pageNum = Math.max(1, Number.parseInt(pageEl?.getAttribute('data-pdf-page') || '', 10) || activePage);
    setSelection((prev) => ({ page: pageNum, quote, commentOpen: prev?.commentOpen ?? false }));
  }, [activePage]);

  useEffect(() => {
    if (typeof document === 'undefined') return;
    const onSelectionChange = () => {
      const sel = window.getSelection();
      const stage = stageRef.current;
      if (sel && !sel.isCollapsed && stage && sel.anchorNode && stage.contains(sel.anchorNode)) capturePdfSelection();
    };
    document.addEventListener('selectionchange', onSelectionChange);
    return () => document.removeEventListener('selectionchange', onSelectionChange);
  }, [capturePdfSelection]);

  const clearSelectionState = useCallback(() => {
    setSelection(null);
    setCommentDraft('');
    if (typeof window !== 'undefined') window.getSelection()?.removeAllRanges();
  }, []);

  const quoteSelectionToChat = () => {
    if (!selection) return;
    const item: UnifiedAnnotation = { kind: 'pdf', path: filePath, page: selection.page, quote: selection.quote, mode: 'quote' };
    sendUnifiedAnnotationToComposer(item, { onSendToChat: onSendAnnotation, notice: `已引用 PDF 第 ${selection.page} 页片段` });
    clearSelectionState();
  };

  const commitPageComment = () => {
    const trimmed = commentDraft.trim();
    if (!selection || !trimmed) return;
    setAnnotations((prev) => [...prev, {
      id: `pdf-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`,
      page: selection.page, quote: selection.quote, comment: trimmed
    }]);
    clearSelectionState();
  };

  const sendAnnotationBatch = (list: readonly PdfSavedAnnotation[]) => {
    const items: UnifiedAnnotation[] = list.map((entry) => ({
      kind: 'pdf', path: filePath, page: entry.page, quote: entry.quote, comment: entry.comment, mode: 'comment'
    }));
    const res = sendUnifiedAnnotationToComposer(items, {
      onSendToChat: onSendAnnotation,
      notice: `已将 ${items.length} 条 PDF 页内批注填入对话`
    });
    if (res.sent && list.length === annotations.length) setAnnotations([]);
  };

  return (
    <section className="pdf-ann-root" aria-label={`${filePath} PDF 批注阅读器`}>
      <div className="pdf-ann-toolbar" role="toolbar" aria-label="PDF 导航与缩放">
        <div className="pdf-ann-group">
          <ActionButton size="xs" variant="ghost" label="上一页" disabled={!pageCount || activePage <= 1} onClick={() => scrollToPage(activePage - 1)} />
          <span className="pdf-ann-indicator" aria-live="polite">{pageCount ? `${activePage} / ${pageCount}` : '—'}</span>
          <ActionButton size="xs" variant="ghost" label="下一页" disabled={!pageCount || activePage >= pageCount} onClick={() => scrollToPage(activePage + 1)} />
        </div>
        <div className="pdf-ann-group" role="group" aria-label="缩放比例">
          {ZOOM_PRESETS.map((preset) => (
            <ActionButton
              key={preset}
              size="xs"
              variant={zoom === preset ? 'secondary' : 'ghost'}
              active={zoom === preset}
              label={`${Math.round(preset * 100)}%`}
              disabled={!pageCount}
              onClick={() => setZoom(preset)}
            />
          ))}
        </div>
        {annotations.length > 0 && (
          <div className="pdf-ann-group">
            <StatusPill size="sm" tone="info" mono>{annotations.length} 条批注</StatusPill>
            <ActionButton size="xs" variant="primary" label="打包发回对话" onClick={() => sendAnnotationBatch(annotations)} />
          </div>
        )}
      </div>

      <div ref={stageRef} className="pdf-ann-stage" tabIndex={0} onMouseUp={capturePdfSelection}>
        {loading && <div className="pdf-ann-status" role="status">正在加载并解析 PDF 页面…</div>}
        {!loading && error && (
          <div className="pdf-ann-status is-error" role="alert">
            <span>{error}</span>
            <ActionButton size="xs" variant="secondary" label="重新加载" onClick={() => setAttempt((n) => n + 1)} />
          </div>
        )}
        {!loading && !error && pdfDoc && pdfMod && Array.from({ length: pageCount }, (_, idx) => {
          const pageNo = idx + 1;
          return (
            <PdfPageView
              key={pageNo} doc={pdfDoc} pdfMod={pdfMod} pageNumber={pageNo}
              zoom={zoom} containerWidth={stageWidth} eager={pageNo === 1 || pageNo === activePage}
              registerPageEl={registerPageEl} onBecomeVisible={setActivePage}
            />
          );
        })}

        {selection && (
          <div className="pdf-ann-popover" role="region" aria-label="PDF 划选批注操作条">
            <div className="pdf-ann-popover-head">
              <StatusPill size="sm" tone="info" mono>第 {selection.page} 页</StatusPill>
              <p className="pdf-ann-popover-quote" title={selection.quote}>{selection.quote}</p>
              <div className="pdf-ann-group">
                <ActionButton size="xs" variant="secondary" label="引用到对话" onClick={quoteSelectionToChat} />
                <ActionButton size="xs" variant="primary" label="添加页内批注" onClick={() => {
                  setSelection((prev) => (prev ? { ...prev, commentOpen: true } : prev));
                  requestAnimationFrame(() => commentInputRef.current?.focus());
                }} />
                <ActionButton size="xs" variant="ghost" label="关闭" onClick={clearSelectionState} />
              </div>
            </div>
            {selection.commentOpen && (
              <div className="pdf-ann-input-row">
                <input
                  ref={commentInputRef} type="text" className="pdf-ann-input" aria-label="输入 PDF 页内批注"
                  placeholder="输入页内批注意见，回车保存…" value={commentDraft}
                  onChange={(e) => setCommentDraft(e.target.value)}
                  onCompositionStart={() => { composingRef.current = true; }}
                  onCompositionEnd={() => { composingRef.current = false; compositionEndedAtRef.current = Date.now(); }}
                  onKeyDown={(e) => {
                    if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); clearSelectionState(); return; }
                    if (isCommentEnterSubmit(e, composingRef.current, compositionEndedAtRef.current)) { e.preventDefault(); commitPageComment(); }
                  }}
                />
                <ActionButton size="xs" variant="primary" label="保存批注" disabled={!commentDraft.trim()} onClick={commitPageComment} />
              </div>
            )}
          </div>
        )}
      </div>

      {annotations.length > 0 && (
        <aside className="pdf-ann-drawer" aria-label="PDF 页内批注清单">
          <div className="pdf-ann-drawer-head">
            <span>页内批注（{annotations.length}）</span>
            <div className="pdf-ann-group">
              <ActionButton size="xs" variant="ghost" label="清空" onClick={() => setAnnotations([])} />
              <ActionButton size="xs" variant="primary" label="打包发回对话" onClick={() => sendAnnotationBatch(annotations)} />
            </div>
          </div>
          <ul className="pdf-ann-list">
            {annotations.map((entry) => (
              <li key={entry.id} className="pdf-ann-item">
                <div className="pdf-ann-item-head">
                  <StatusPill size="sm" tone="info" mono>第 {entry.page} 页</StatusPill>
                  <div className="pdf-ann-group">
                    <ActionButton size="xs" variant="ghost" label="定位页面" onClick={() => scrollToPage(entry.page)} />
                    <ActionButton size="xs" variant="ghost" label="发回对话" onClick={() => sendAnnotationBatch([entry])} />
                    <ActionButton size="xs" variant="ghost" label="移除" onClick={() => setAnnotations((prev) => prev.filter((item) => item.id !== entry.id))} />
                  </div>
                </div>
                <blockquote className="pdf-ann-item-quote">{entry.quote}</blockquote>
                <p className="pdf-ann-item-comment">{entry.comment}</p>
              </li>
            ))}
          </ul>
        </aside>
      )}
    </section>
  );
}
