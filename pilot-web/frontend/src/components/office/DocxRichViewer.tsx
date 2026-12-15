import { useEffect, useRef, useState } from 'react';
import {
  sanitizeDataUrlImage,
  sanitizeDocxCssText,
  sanitizeInlineCssDeclarations,
} from '../../lib/office/ooxml-sanitize.js';
import { validateOoxmlZipArchive } from '../../lib/office/ooxml-zip.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';

const UNSAFE_TAGS =
  'script,iframe,object,embed,form,meta,base,link,style,foreignObject,use,animate,animateTransform,animateMotion,set,feImage,handler';
const ZOOM_STEPS = [0.5, 0.75, 0.9, 1, 1.15, 1.3, 1.5, 1.75, 2];

function sanitizeDocxElementAttributes(el: Element) {
  const isAnchor = el.tagName.toUpperCase() === 'A';
  for (const attr of Array.from(el.attributes)) {
    const name = attr.name.toLowerCase();
    if (name.startsWith('on') || name === 'srcset') {
      el.removeAttribute(attr.name);
      continue;
    }
    if (name === 'style') {
      const cleanStyle = sanitizeInlineCssDeclarations(attr.value);
      if (cleanStyle) el.setAttribute('style', cleanStyle);
      else el.removeAttribute('style');
      continue;
    }
    if (name === 'src') {
      const cleanSrc = sanitizeDataUrlImage(attr.value);
      if (cleanSrc) el.setAttribute('src', cleanSrc);
      else el.removeAttribute('src');
      continue;
    }
    if (name === 'href' || name === 'xlink:href') {
      if (!isAnchor) {
        if (!/^#[a-zA-Z_][\w-]*$/.test(attr.value.trim())) el.removeAttribute(attr.name);
        continue;
      }
      const trimmed = attr.value.trim();
      if (/^https?:\/\//i.test(trimmed) || /^mailto:/i.test(trimmed)) {
        el.setAttribute('target', '_blank');
        el.setAttribute('rel', 'noopener noreferrer');
      } else if (!trimmed.startsWith('#')) {
        el.removeAttribute(attr.name);
      }
    }
  }
}

/** 严格净化离线 docx-preview 产出的 DOM，阻断脚本执行、样式逃逸、foreignObject 与外联泄露。 */
function sanitizeRenderedDocxDom(root: HTMLElement, flowMode: boolean) {
  for (const el of Array.from(root.querySelectorAll(UNSAFE_TAGS))) {
    el.remove();
  }
  for (const el of Array.from(root.querySelectorAll('*'))) {
    sanitizeDocxElementAttributes(el);
  }
  // 规范化 docx-preview 默认注入的容器内联样式，避免在 CSS 中使用 !important
  for (const wrapper of Array.from(root.querySelectorAll<HTMLElement>('.pilot-docx-wrapper'))) {
    wrapper.style.removeProperty('background');
    wrapper.style.removeProperty('padding');
  }
  for (const section of Array.from(root.querySelectorAll<HTMLElement>('section.pilot-docx'))) {
    section.style.removeProperty('margin-bottom');
    if (flowMode) {
      section.style.removeProperty('width');
      section.style.removeProperty('min-height');
      section.style.removeProperty('padding');
    }
  }
}

function sanitizeRenderedDocxStyles(styleRoot: HTMLElement) {
  const sanitizedStyles: HTMLStyleElement[] = [];
  for (const styleEl of Array.from(styleRoot.querySelectorAll('style'))) {
    const cleanCss = sanitizeDocxCssText(styleEl.textContent ?? '', '.office-docx-mount');
    if (!cleanCss) continue;
    const safeStyle = document.createElement('style');
    safeStyle.textContent = cleanCss;
    sanitizedStyles.push(safeStyle);
  }
  styleRoot.replaceChildren(...sanitizedStyles);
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
    bodyEl.replaceChildren();
    styleEl.replaceChildren();

    void (async () => {
      try {
        // 先走流式 Zip 炸弹预检，防止恶意 .docx 绕过安全上限触发 OOM
        await validateOoxmlZipArchive(data);
        if (cancelled) return;

        const docx = await import('docx-preview');
        if (cancelled) return;

        // 先在未挂载的离线 DOM 容器中渲染并完整净化，杜绝 TOCTOU 样式逃逸与外联请求
        const offBody = document.createElement('div');
        const offStyle = document.createElement('div');
        await docx.renderAsync(data.slice(0), offBody, offStyle, {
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

        sanitizeRenderedDocxStyles(offStyle);
        sanitizeRenderedDocxDom(offBody, flowMode);

        styleEl.replaceChildren(...Array.from(offStyle.childNodes));
        bodyEl.replaceChildren(...Array.from(offBody.childNodes));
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
