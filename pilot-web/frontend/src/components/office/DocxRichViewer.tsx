import { useEffect, useRef, useState } from 'react';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';

const UNSAFE_TAGS = 'script,iframe,object,embed,form,meta,base,link';
const ZOOM_STEPS = [0.5, 0.75, 0.9, 1, 1.15, 1.3, 1.5, 1.75, 2];

/** 严格净化 docx-preview 产出的 DOM，阻断脚本执行、表单提交与外链图片/链接泄露。 */
function sanitizeRenderedDocxDom(root: HTMLElement) {
  for (const el of Array.from(root.querySelectorAll(UNSAFE_TAGS))) {
    el.remove();
  }
  for (const el of Array.from(root.querySelectorAll('*'))) {
    for (const attr of Array.from(el.attributes)) {
      const name = attr.name.toLowerCase();
      if (name.startsWith('on')) {
        el.removeAttribute(attr.name);
        continue;
      }
      if ((name === 'href' || name === 'xlink:href') && /^\s*(javascript|vbscript|data):/i.test(attr.value)) {
        el.removeAttribute(attr.name);
      }
      if (name === 'src' && !/^\s*(data:image\/|blob:)/i.test(attr.value)) {
        el.removeAttribute(attr.name);
      }
    }
    if (el.tagName === 'A') {
      const href = el.getAttribute('href') ?? '';
      if (/^https?:\/\//i.test(href) || /^mailto:/i.test(href)) {
        el.setAttribute('target', '_blank');
        el.setAttribute('rel', 'noopener noreferrer');
      } else if (!href.startsWith('#')) {
        el.removeAttribute('href');
      }
    }
  }
}

function stepZoom(current: number, dir: -1 | 1): number {
  if (dir > 0) {
    return ZOOM_STEPS.find((z) => z > current + 0.01) ?? ZOOM_STEPS[ZOOM_STEPS.length - 1];
  }
  for (let i = ZOOM_STEPS.length - 1; i >= 0; i--) {
    if (ZOOM_STEPS[i] < current - 0.01) return ZOOM_STEPS[i];
  }
  return ZOOM_STEPS[0];
}

interface DocxRichViewerProps {
  data: ArrayBuffer;
  fileName?: string;
  onRenderError?: (message: string) => void;
}

function formatDocxStatusBadge(rendering: boolean, pageCount: number): string {
  if (rendering) return '正在排版渲染…';
  if (pageCount > 0) return `DOCX 原样排版 · ${pageCount} 页`;
  return 'DOCX 原样排版';
}

export function DocxRichViewer({ data, onRenderError }: DocxRichViewerProps) {
  const stageRef = useRef<HTMLDivElement>(null);
  const bodyRef = useRef<HTMLDivElement>(null);
  const styleRef = useRef<HTMLDivElement>(null);
  const [flowMode, setFlowMode] = useState(false);
  const [zoom, setZoom] = useState<'fit' | number>('fit');
  const [fitScale, setFitScale] = useState(1);
  const [rendering, setRendering] = useState(true);
  const [error, setError] = useState('');
  const [pageCount, setPageCount] = useState(0);
  const onErrorRef = useRef(onRenderError);
  onErrorRef.current = onRenderError;

  useEffect(() => {
    let cancelled = false;
    const bodyEl = bodyRef.current;
    const styleEl = styleRef.current;
    if (!bodyEl || !styleEl) return;

    setRendering(true);
    setError('');
    bodyEl.innerHTML = '';
    styleEl.innerHTML = '';

    void (async () => {
      try {
        const docx = await import('docx-preview');
        if (cancelled) return;
        await docx.renderAsync(data.slice(0), bodyEl, styleEl, {
          className: 'pilot-docx',
          inWrapper: true,
          ignoreWidth: flowMode,
          ignoreHeight: flowMode,
          ignoreFonts: false,
          breakPages: !flowMode,
          renderHeaders: true,
          renderFooters: true,
          renderFootnotes: true,
          renderEndnotes: true,
          renderAltChunks: false,
          useBase64URL: true,
          experimental: false,
          debug: false,
        });
        if (cancelled) return;
        sanitizeRenderedDocxDom(bodyEl);
        setPageCount(bodyEl.querySelectorAll('section.pilot-docx').length);
        setRendering(false);
      } catch (err) {
        if (cancelled) return;
        const msg = err instanceof Error ? err.message : 'Word 文档高保真渲染失败';
        setError(msg);
        setRendering(false);
        onErrorRef.current?.(msg);
      }
    })();

    return () => {
      cancelled = true;
    };
  }, [data, flowMode]);

  useEffect(() => {
    const stage = stageRef.current;
    const body = bodyRef.current;
    if (!stage || !body || rendering) return;
    const recompute = () => {
      if (flowMode) {
        setFitScale(1);
        return;
      }
      const firstPage = body.querySelector('section.pilot-docx') as HTMLElement | null;
      const pageW = firstPage ? firstPage.offsetWidth : 794;
      const availW = Math.max(240, stage.clientWidth - 40);
      setFitScale(pageW > 0 ? Math.min(1, availW / pageW) : 1);
    };
    recompute();
    if (typeof ResizeObserver !== 'function') return;
    const observer = new ResizeObserver(recompute);
    observer.observe(stage);
    return () => observer.disconnect();
  }, [rendering, flowMode, pageCount]);

  const effectiveZoom = zoom === 'fit' ? fitScale : zoom;
  const percent = Math.max(25, Math.round(effectiveZoom * 100));

  if (error) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="Word 原样渲染失败" description={error} />
      </div>
    );
  }

  return (
    <div className="office-rich-root">
      <div className="office-rich-bar">
        <div className="office-rich-group" role="group" aria-label="文档缩放">
          <IconActionButton
            size="xs"
            variant="secondary"
            label="缩小"
            icon={<span aria-hidden="true">−</span>}
            onClick={() => setZoom(stepZoom(effectiveZoom, -1))}
          />
          <span className="office-rich-zoom" aria-live="polite">{`${percent}%`}</span>
          <IconActionButton
            size="xs"
            variant="secondary"
            label="放大"
            icon={<span aria-hidden="true">+</span>}
            onClick={() => setZoom(stepZoom(effectiveZoom, 1))}
          />
        </div>
        <ActionButton
          size="xs"
          variant={zoom === 'fit' ? 'secondary' : 'ghost'}
          active={zoom === 'fit'}
          label="适应宽度"
          onClick={() => setZoom('fit')}
        />
        <ActionButton
          size="xs"
          variant={zoom === 1 ? 'secondary' : 'ghost'}
          active={zoom === 1}
          label="100%"
          onClick={() => setZoom(1)}
        />
        <span className="office-rich-sep" aria-hidden="true" />
        <ActionButton
          size="xs"
          variant={!flowMode ? 'secondary' : 'ghost'}
          active={!flowMode}
          label="分页纸张"
          onClick={() => setFlowMode(false)}
        />
        <ActionButton
          size="xs"
          variant={flowMode ? 'secondary' : 'ghost'}
          active={flowMode}
          label="流式适配"
          onClick={() => setFlowMode(true)}
        />
        <span className="office-rich-badge">{formatDocxStatusBadge(rendering, pageCount)}</span>
      </div>
      <div
        ref={stageRef}
        className="office-docx-stage"
        onWheel={(event) => {
          if (!event.ctrlKey && !event.metaKey) return;
          event.preventDefault();
          setZoom(stepZoom(effectiveZoom, event.deltaY < 0 ? 1 : -1));
        }}
      >
        <div ref={styleRef} aria-hidden="true" />
        <div
          className="office-docx-zoom-frame"
          style={effectiveZoom !== 1 ? { transform: `scale(${effectiveZoom})` } : undefined}
        >
          <div ref={bodyRef} className={`office-docx-mount${flowMode ? ' is-flow' : ''}`} />
        </div>
      </div>
    </div>
  );
}
