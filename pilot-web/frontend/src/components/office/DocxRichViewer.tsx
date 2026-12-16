import { useEffect, useRef, useState, type MouseEvent as ReactMouseEvent } from 'react';
import {
  isSafeSvgAttrValue,
  isUnsafeHtmlAttrName,
  sanitizeDataUrlImage,
  sanitizeDocxCssText,
  sanitizeHyperlinkHref,
  sanitizeInlineCssDeclarations,
} from '../../lib/office/ooxml-sanitize.js';
import { validateOoxmlZipArchive } from '../../lib/office/ooxml-zip.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';

const UNSAFE_TAGS =
  'script,iframe,object,embed,form,meta,base,link,style,foreignObject,use,animate,animateTransform,animateMotion,set,feImage,handler,applet,input,button,textarea,select,option,template,portal,frame,frameset,basefont,bgsound,audio,video,source,track,dialog';
const SVG_PRESENTATION_ATTRS = new Set(['fill', 'stroke', 'clip-path', 'mask', 'filter']);
const ZOOM_STEPS = [0.5, 0.75, 0.9, 1, 1.15, 1.3, 1.5, 1.75, 2];

function isHrefAttrName(nameLower: string): boolean {
  return nameLower === 'href' || nameLower === 'xlink:href' || nameLower.endsWith(':href');
}

function sanitizeDocxElementAttributes(el: Element) {
  const isAnchor = el.tagName.toUpperCase() === 'A';
  for (const attr of Array.from(el.attributes)) {
    const name = attr.name.toLowerCase();
    if (isUnsafeHtmlAttrName(name)) {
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
    if (SVG_PRESENTATION_ATTRS.has(name) && !isSafeSvgAttrValue(attr.value)) {
      el.removeAttribute(attr.name);
      continue;
    }
    if (isHrefAttrName(name)) {
      if (!isAnchor) {
        if (!/^#[a-zA-Z_][\w-]*$/.test(attr.value.trim())) el.removeAttribute(attr.name);
        continue;
      }
      const checked = sanitizeHyperlinkHref(attr.value);
      if (!checked) {
        el.removeAttribute(attr.name);
        el.removeAttribute('target');
        el.removeAttribute('rel');
        continue;
      }
      el.setAttribute('href', checked.safeHref);
      if (name !== 'href') el.removeAttribute(attr.name);
      if (checked.external) {
        el.setAttribute('target', '_blank');
        el.setAttribute('rel', 'noopener noreferrer');
      } else {
        el.removeAttribute('target');
        el.removeAttribute('rel');
      }
    }
  }
}

function wrapTopLevelDocxTables(root: HTMLElement) {
  const tables = Array.from(root.querySelectorAll<HTMLTableElement>('section.pilot-docx table'));
  for (const table of tables) {
    if (table.parentElement?.closest('table')) continue;
    if (table.parentElement?.classList.contains('office-docx-table-wrap')) continue;
    const wrap = document.createElement('div');
    wrap.className = 'office-docx-table-wrap';
    table.parentNode?.insertBefore(wrap, table);
    wrap.appendChild(table);
  }
}

/** 严格净化离线 docx-preview 产出的 DOM，阻断脚本执行、样式逃逸、foreignObject、危险属性与外联泄露。 */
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
  wrapTopLevelDocxTables(root);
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

function revokeDomBlobUrls(root: HTMLElement | null) {
  if (!root || typeof URL === 'undefined' || typeof URL.revokeObjectURL !== 'function') return;
  const urls = new Set<string>();
  for (const el of Array.from(root.querySelectorAll('[src^="blob:"], [href^="blob:"]'))) {
    const src = el.getAttribute('src');
    const href = el.getAttribute('href');
    if (src?.startsWith('blob:')) urls.add(src);
    if (href?.startsWith('blob:')) urls.add(href);
  }
  for (const styleEl of Array.from(root.querySelectorAll('style'))) {
    const matches = styleEl.textContent?.match(/blob:[^\s"')]+/g);
    if (matches) {
      for (const item of matches) urls.add(item);
    }
  }
  for (const url of urls) {
    URL.revokeObjectURL(url);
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

function formatDocxStatusBadge(rendering: boolean, pageCount: number): string {
  if (rendering) return '正在排版渲染…';
  if (pageCount > 0) return `DOCX 原样排版 · ${pageCount} 页`;
  return 'DOCX 原样排版';
}

interface DocxRichViewerProps {
  data: ArrayBuffer;
  fileName?: string;
  onRenderError?: (message: string) => void;
}

export function DocxRichViewer({ data, onRenderError }: DocxRichViewerProps) {
  const stageRef = useRef<HTMLDivElement>(null);
  const bodyRef = useRef<HTMLDivElement>(null);
  const styleRef = useRef<HTMLDivElement>(null);
  const [flowMode, setFlowMode] = useState(false);
  const [zoom, setZoom] = useState<'fit' | number>('fit');
  const [fitScale, setFitScale] = useState(1);
  const [naturalSize, setNaturalSize] = useState({ w: 0, h: 0 });
  const [rendering, setRendering] = useState(true);
  const [error, setError] = useState('');
  const [pageCount, setPageCount] = useState(0);
  const onErrorRef = useRef(onRenderError);
  onErrorRef.current = onRenderError;
  const effectiveZoomRef = useRef(1);

  useEffect(() => {
    let cancelled = false;
    const bodyEl = bodyRef.current;
    const styleEl = styleRef.current;
    if (!bodyEl || !styleEl) return;

    setRendering(true);
    setError('');
    setNaturalSize({ w: 0, h: 0 });
    revokeDomBlobUrls(bodyEl);
    revokeDomBlobUrls(styleEl);
    bodyEl.replaceChildren();
    styleEl.replaceChildren();

    void (async () => {
      try {
        // 先走流式 Zip 炸弹与路径穿越预检，防止恶意 .docx 绕过安全上限触发 OOM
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
        if (cancelled) {
          revokeDomBlobUrls(offBody);
          revokeDomBlobUrls(offStyle);
          offBody.replaceChildren();
          offStyle.replaceChildren();
          return;
        }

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
      revokeDomBlobUrls(bodyEl);
      revokeDomBlobUrls(styleEl);
      bodyEl.replaceChildren();
      styleEl.replaceChildren();
    };
  }, [data, flowMode]);

  useEffect(() => {
    const stage = stageRef.current;
    const body = bodyRef.current;
    if (!stage || !body || rendering) return;
    const recompute = () => {
      const nextW = body.scrollWidth;
      const nextH = body.scrollHeight;
      setNaturalSize((prev) => (prev.w === nextW && prev.h === nextH ? prev : { w: nextW, h: nextH }));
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
    observer.observe(body);
    return () => observer.disconnect();
  }, [rendering, flowMode, pageCount]);

  const effectiveZoom = zoom === 'fit' ? fitScale : zoom;
  effectiveZoomRef.current = effectiveZoom;
  const percent = Math.max(25, Math.round(effectiveZoom * 100));

  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) return;
    const onWheel = (event: WheelEvent) => {
      if (!event.ctrlKey && !event.metaKey) return;
      event.preventDefault();
      setZoom(stepZoom(effectiveZoomRef.current, event.deltaY < 0 ? 1 : -1));
    };
    stage.addEventListener('wheel', onWheel, { passive: false });
    return () => stage.removeEventListener('wheel', onWheel);
  }, []);

  const handleMountClick = (event: ReactMouseEvent<HTMLDivElement>) => {
    const target = event.target instanceof Element ? event.target.closest('a[href]') : null;
    if (!target) return;
    const rawHref = target.getAttribute('href') ?? '';
    const checked = sanitizeHyperlinkHref(rawHref);
    if (!checked) {
      event.preventDefault();
      return;
    }
    if (!checked.external) {
      event.preventDefault();
      const id = checked.safeHref.slice(1);
      if (!id || !bodyRef.current) return;
      const dest = Array.from(bodyRef.current.querySelectorAll<HTMLElement>('[id], a[name]')).find(
        (el) => el.getAttribute('id') === id || el.getAttribute('name') === id,
      );
      dest?.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }
  };

  if (error) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="Word 原样渲染失败" description={error} />
      </div>
    );
  }

  const shellStyle =
    effectiveZoom !== 1 && naturalSize.w > 0 && naturalSize.h > 0
      ? {
          width: `${Math.max(1, Math.round(naturalSize.w * effectiveZoom))}px`,
          height: `${Math.max(1, Math.round(naturalSize.h * effectiveZoom))}px`,
        }
      : undefined;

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
      <div ref={stageRef} className="office-docx-stage">
        <div ref={styleRef} aria-hidden="true" />
        <div className="office-docx-zoom-shell" style={shellStyle}>
          <div
            className="office-docx-zoom-frame"
            style={effectiveZoom !== 1 ? { transform: `scale(${effectiveZoom})` } : undefined}
          >
            <div
              ref={bodyRef}
              className={`office-docx-mount${flowMode ? ' is-flow' : ''}`}
              onClick={handleMountClick}
            />
          </div>
        </div>
      </div>
    </div>
  );
}
