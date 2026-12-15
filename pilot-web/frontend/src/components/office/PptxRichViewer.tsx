import { useEffect, useRef, useState, type CSSProperties } from 'react';
import {
  parseStyledPptx,
  type ParsedSlide,
  type SlideBox,
  type SlideConnectorElement,
  type SlideElement,
  type SlideImageElement,
  type SlideParagraph,
  type SlideShapeElement,
  type SlideTableElement,
  type StyledPresentation,
} from '../../lib/office/pptx-parser.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';

function boxStyle(box: SlideBox): CSSProperties {
  const transforms: string[] = [];
  if (box.rotation) transforms.push(`rotate(${box.rotation}deg)`);
  if (box.flipH) transforms.push('scaleX(-1)');
  if (box.flipV) transforms.push('scaleY(-1)');
  return {
    position: 'absolute',
    left: `${box.x}px`,
    top: `${box.y}px`,
    width: `${box.w}px`,
    height: `${box.h}px`,
    transform: transforms.length ? transforms.join(' ') : undefined,
    transformOrigin: 'center center',
    boxSizing: 'border-box',
  };
}

function renderParagraphs(paragraphs: SlideParagraph[], defaultColor = '#111827') {
  return paragraphs.map((p, pIdx) => {
    const style: CSSProperties = {
      margin: 0,
      marginTop: p.spaceBeforePt ? `${p.spaceBeforePt}px` : undefined,
      marginBottom: p.spaceAfterPt ? `${p.spaceAfterPt}px` : '3px',
      paddingLeft: p.level > 0 ? `${p.level * 16}px` : undefined,
      textAlign: p.align,
      lineHeight: 1.32,
      wordBreak: 'break-word',
      whiteSpace: 'pre-wrap',
    };
    return (
      <p key={pIdx} style={style}>
        {p.bullet && <span style={{ marginRight: '6px' }}>{p.bullet}</span>}
        {p.runs.length === 0 ? '\u00A0' : p.runs.map((run, rIdx) => (
          <span
            key={rIdx}
            style={{
              fontWeight: run.bold ? 700 : undefined,
              fontStyle: run.italic ? 'italic' : undefined,
              textDecoration: [run.underline ? 'underline' : '', run.strike ? 'line-through' : '']
                .filter(Boolean)
                .join(' ') || undefined,
              fontSize: run.fontSizePt ? `${run.fontSizePt}px` : undefined,
              fontFamily: run.fontFamily,
              color: run.color ?? defaultColor,
            }}
          >
            {run.text}
          </span>
        ))}
      </p>
    );
  });
}

function presetSvgPath(preset: string, w: number, h: number): string | null {
  switch (preset) {
    case 'triangle':
      return `M ${w / 2} 0 L ${w} ${h} L 0 ${h} Z`;
    case 'diamond':
      return `M ${w / 2} 0 L ${w} ${h / 2} L ${w / 2} ${h} L 0 ${h / 2} Z`;
    case 'rightArrow':
      return `M 0 ${h * 0.25} L ${w * 0.62} ${h * 0.25} L ${w * 0.62} 0 L ${w} ${h / 2} L ${w * 0.62} ${h} L ${w * 0.62} ${h * 0.75} L 0 ${h * 0.75} Z`;
    case 'leftArrow':
      return `M ${w} ${h * 0.25} L ${w * 0.38} ${h * 0.25} L ${w * 0.38} 0 L 0 ${h / 2} L ${w * 0.38} ${h} L ${w * 0.38} ${h * 0.75} L ${w} ${h * 0.75} Z`;
    case 'upArrow':
      return `M ${w * 0.25} ${h} L ${w * 0.25} ${h * 0.38} L 0 ${h * 0.38} L ${w / 2} 0 L ${w} ${h * 0.38} L ${w * 0.75} ${h * 0.38} L ${w * 0.75} ${h} Z`;
    case 'downArrow':
      return `M ${w * 0.25} 0 L ${w * 0.25} ${h * 0.62} L 0 ${h * 0.62} L ${w / 2} ${h} L ${w} ${h * 0.62} L ${w * 0.75} ${h * 0.62} L ${w * 0.75} 0 Z`;
    case 'chevron':
      return `M 0 0 L ${w * 0.78} 0 L ${w} ${h / 2} L ${w * 0.78} ${h} L 0 ${h} L ${w * 0.22} ${h / 2} Z`;
    case 'parallelogram':
      return `M ${w * 0.18} 0 L ${w} 0 L ${w * 0.82} ${h} L 0 ${h} Z`;
    case 'star5':
      return `M ${w * 0.5} 0 L ${w * 0.62} ${h * 0.36} L ${w} ${h * 0.36} L ${w * 0.69} ${h * 0.59} L ${w * 0.81} ${h} L ${w * 0.5} ${h * 0.75} L ${w * 0.19} ${h} L ${w * 0.31} ${h * 0.59} L 0 ${h * 0.36} L ${w * 0.38} ${h * 0.36} Z`;
    default:
      return null;
  }
}

function verticalJustify(align: SlideShapeElement['verticalAlign']): CSSProperties['justifyContent'] {
  if (align === 'middle') return 'center';
  if (align === 'bottom') return 'flex-end';
  return 'flex-start';
}

function renderShape(el: SlideShapeElement, key: number) {
  const { box, preset, fill, stroke, verticalAlign, insetsPt, paragraphs } = el;
  const svgPath = presetSvgPath(preset, box.w, box.h);
  const isLine = preset === 'line';
  const justifyContent = verticalJustify(verticalAlign);

  if (isLine) {
    return (
      <svg key={key} style={{ ...boxStyle(box), overflow: 'visible' }} viewBox={`0 0 ${box.w} ${Math.max(2, box.h)}`}>
        <line
          x1={0}
          y1={box.h / 2}
          x2={box.w}
          y2={box.h / 2}
          stroke={stroke?.color ?? '#374151'}
          strokeWidth={stroke?.widthPt ?? 1.5}
          strokeDasharray={stroke?.dashed ? '5 3' : undefined}
        />
      </svg>
    );
  }

  const wrapperStyle: CSSProperties = {
    ...boxStyle(box),
    display: 'flex',
    flexDirection: 'column',
    justifyContent,
    padding: `${insetsPt.top}px ${insetsPt.right}px ${insetsPt.bottom}px ${insetsPt.left}px`,
    overflow: 'hidden',
  };

  if (!svgPath) {
    if (fill) wrapperStyle.background = fill.css;
    if (stroke) {
      wrapperStyle.border = `${stroke.widthPt}px ${stroke.dashed ? 'dashed' : 'solid'} ${stroke.color}`;
    }
    if (preset === 'ellipse') wrapperStyle.borderRadius = '50%';
    else if (preset === 'roundRect' || preset === 'snip2SameRect') wrapperStyle.borderRadius = '10px';
  }

  return (
    <div key={key} style={wrapperStyle}>
      {svgPath && (
        <svg
          style={{ position: 'absolute', inset: 0, width: '100%', height: '100%', pointerEvents: 'none' }}
          viewBox={`0 0 ${box.w} ${box.h}`}
          preserveAspectRatio="none"
        >
          <path
            d={svgPath}
            fill={fill?.kind === 'solid' ? fill.css : 'none'}
            stroke={stroke?.color ?? 'none'}
            strokeWidth={stroke?.widthPt ?? 0}
            strokeDasharray={stroke?.dashed ? '5 3' : undefined}
          />
        </svg>
      )}
      {paragraphs.length > 0 && (
        <div style={{ position: 'relative', zIndex: 1, width: '100%' }}>{renderParagraphs(paragraphs)}</div>
      )}
    </div>
  );
}

function renderImage(el: SlideImageElement, key: number) {
  return (
    <img
      key={key}
      src={el.src}
      alt=""
      draggable={false}
      style={{
        ...boxStyle(el.box),
        objectFit: 'fill',
        borderRadius: el.borderRadiusPt ? `${el.borderRadiusPt}px` : undefined,
        border: el.stroke ? `${el.stroke.widthPt}px solid ${el.stroke.color}` : undefined,
      }}
    />
  );
}

function renderTable(el: SlideTableElement, key: number) {
  const totalW = el.colWidthsPt.reduce((acc, v) => acc + v, 0) || el.box.w;
  return (
    <div key={key} style={{ ...boxStyle(el.box), overflow: 'hidden' }}>
      <table style={{ width: '100%', height: '100%', borderCollapse: 'collapse', tableLayout: 'fixed' }}>
        <colgroup>
          {el.colWidthsPt.map((w, idx) => (
            <col key={idx} style={{ width: `${(w / totalW) * 100}%` }} />
          ))}
        </colgroup>
        <tbody>
          {el.rows.map((row, rIdx) => (
            <tr key={rIdx} style={{ height: `${row.heightPt}px` }}>
              {row.cells.map((cell, cIdx) => {
                if (cell.hidden) return null;
                return (
                  <td
                    key={cIdx}
                    rowSpan={cell.rowSpan > 1 ? cell.rowSpan : undefined}
                    colSpan={cell.colSpan > 1 ? cell.colSpan : undefined}
                    style={{
                      backgroundColor: cell.fill,
                      border: `1px solid ${cell.borderColor ?? '#cbd5e1'}`,
                      verticalAlign: cell.verticalAlign,
                      padding: '4px 6px',
                      overflow: 'hidden',
                    }}
                  >
                    {renderParagraphs(cell.paragraphs)}
                  </td>
                );
              })}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function renderConnector(el: SlideConnectorElement, key: number) {
  const w = Math.max(2, el.box.w);
  const h = Math.max(2, el.box.h);
  return (
    <svg key={key} style={{ ...boxStyle(el.box), overflow: 'visible' }} viewBox={`0 0 ${w} ${h}`}>
      <line
        x1={0}
        y1={0}
        x2={w}
        y2={h}
        stroke={el.stroke.color}
        strokeWidth={el.stroke.widthPt}
        strokeDasharray={el.stroke.dashed ? '5 3' : undefined}
      />
    </svg>
  );
}

function renderElement(el: SlideElement, idx: number) {
  if (el.kind === 'shape') return renderShape(el, idx);
  if (el.kind === 'image') return renderImage(el, idx);
  if (el.kind === 'table') return renderTable(el, idx);
  return renderConnector(el, idx);
}

function SlideCanvas({
  slide,
  widthPt,
  heightPt,
  scale,
}: {
  slide: ParsedSlide;
  widthPt: number;
  heightPt: number;
  scale: number;
}) {
  return (
    <div
      className="office-pptx-slide-shell"
      style={{
        width: `${Math.max(1, Math.round(widthPt * scale))}px`,
        height: `${Math.max(1, Math.round(heightPt * scale))}px`,
      }}
    >
      <div
        className="office-pptx-slide-canvas"
        style={{
          width: `${widthPt}px`,
          height: `${heightPt}px`,
          background: slide.backgroundCss,
          transform: `scale(${scale})`,
        }}
      >
        {slide.elements.map((el, idx) => renderElement(el, idx))}
      </div>
    </div>
  );
}

interface PptxRichViewerProps {
  data: ArrayBuffer;
  onRenderError?: (message: string) => void;
}

function SlidePager({
  index,
  total,
  onPrev,
  onNext,
}: {
  index: number;
  total: number;
  onPrev: () => void;
  onNext: () => void;
}) {
  return (
    <div className="office-rich-group">
      <ActionButton size="xs" variant="secondary" label="上一页" disabled={index <= 0} onClick={onPrev} />
      <span className="office-rich-zoom">{`${index + 1} / ${total}`}</span>
      <ActionButton size="xs" variant="secondary" label="下一页" disabled={index >= total - 1} onClick={onNext} />
    </div>
  );
}

export function PptxRichViewer({ data, onRenderError }: PptxRichViewerProps) {
  const stageRef = useRef<HTMLDivElement>(null);
  const [deck, setDeck] = useState<StyledPresentation | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [slideIdx, setSlideIdx] = useState(0);
  const [zoomMul, setZoomMul] = useState(1);
  const [fullscreen, setFullscreen] = useState(false);
  const [stageBox, setStageBox] = useState({ w: 800, h: 500 });

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError('');
    setSlideIdx(0);
    void parseStyledPptx(data)
      .then((parsed) => {
        if (cancelled) return;
        setDeck(parsed);
        setLoading(false);
      })
      .catch((err) => {
        if (cancelled) return;
        const msg = err instanceof Error ? err.message : 'PPTX 幻灯片解析失败';
        setError(msg);
        setLoading(false);
        onRenderError?.(msg);
      });
    return () => {
      cancelled = true;
    };
  }, [data, onRenderError]);

  useEffect(() => {
    const stage = stageRef.current;
    if (!stage) return;
    const measure = () => {
      setStageBox({
        w: Math.max(200, stage.clientWidth - 40),
        h: Math.max(140, stage.clientHeight - 40),
      });
    };
    measure();
    if (typeof ResizeObserver !== 'function') return;
    const observer = new ResizeObserver(measure);
    observer.observe(stage);
    return () => observer.disconnect();
  }, [loading, fullscreen]);

  useEffect(() => {
    if (!deck || deck.slides.length === 0) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && fullscreen) {
        setFullscreen(false);
        return;
      }
      if (!fullscreen) return;
      if (e.key === 'ArrowRight' || e.key === 'PageDown' || e.key === ' ') {
        e.preventDefault();
        setSlideIdx((i) => Math.min(deck.slides.length - 1, i + 1));
      } else if (e.key === 'ArrowLeft' || e.key === 'PageUp') {
        e.preventDefault();
        setSlideIdx((i) => Math.max(0, i - 1));
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [deck, fullscreen]);

  if (loading) {
    return <p className="panel-empty">正在解析演示文稿版式、主题与图形元素…</p>;
  }
  if (error || !deck) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="PowerPoint 原样渲染失败" description={error || '演示文稿无法解析'} />
      </div>
    );
  }
  if (deck.slides.length === 0) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="演示文稿为空" />
      </div>
    );
  }

  const current = deck.slides[Math.min(slideIdx, deck.slides.length - 1)] ?? deck.slides[0];
  const fitScale = Math.min(stageBox.w / deck.widthPt, stageBox.h / deck.heightPt);
  const scale = Math.max(0.15, fitScale * zoomMul);
  const thumbScale = 124 / deck.widthPt;

  const prevSlide = () => setSlideIdx((i) => Math.max(0, i - 1));
  const nextSlide = () => setSlideIdx((i) => Math.min(deck.slides.length - 1, i + 1));

  return (
    <div className="office-rich-root">
      <div className="office-rich-bar">
        <SlidePager index={slideIdx} total={deck.slides.length} onPrev={prevSlide} onNext={nextSlide} />
        <span className="office-rich-sep" aria-hidden="true" />
        <div className="office-rich-group" role="group" aria-label="幻灯片缩放">
          <IconActionButton
            size="xs"
            variant="secondary"
            label="缩小"
            disabled={zoomMul <= 0.6}
            icon={<span aria-hidden="true">−</span>}
            onClick={() => setZoomMul((z) => Math.max(0.6, Number((z - 0.15).toFixed(2))))}
          />
          <span className="office-rich-zoom">{`${Math.round(zoomMul * 100)}%`}</span>
          <IconActionButton
            size="xs"
            variant="secondary"
            label="放大"
            disabled={zoomMul >= 2}
            icon={<span aria-hidden="true">+</span>}
            onClick={() => setZoomMul((z) => Math.min(2, Number((z + 0.15).toFixed(2))))}
          />
        </div>
        <ActionButton
          size="xs"
          variant={fullscreen ? 'secondary' : 'ghost'}
          active={fullscreen}
          label={fullscreen ? '退出全屏' : '全屏演示'}
          onClick={() => setFullscreen((v) => !v)}
        />
        <span className="office-rich-badge">
          {`PPTX 原样版式 · ${Math.round(deck.widthPt)}×${Math.round(deck.heightPt)}`}
        </span>
      </div>

      <div className={`office-pptx-body${fullscreen ? ' is-fullscreen' : ''}`}>
        {!fullscreen && (
          <aside className="office-pptx-rail" aria-label="幻灯片缩略图列表">
            {deck.slides.map((s, idx) => (
              <ActionButton
                key={s.index}
                variant="ghost"
                label={`第 ${s.index} 页`}
                className={`office-pptx-thumb${idx === slideIdx ? ' is-active' : ''}`}
                aria-current={idx === slideIdx ? 'page' : undefined}
                onClick={() => setSlideIdx(idx)}
              >
                <div
                  className="office-pptx-thumb-stage"
                  style={{ height: `${Math.max(48, Math.round(deck.heightPt * thumbScale))}px` }}
                >
                  <SlideCanvas slide={s} widthPt={deck.widthPt} heightPt={deck.heightPt} scale={thumbScale} />
                </div>
                <span className="office-pptx-thumb-num">{`第 ${s.index} 页`}</span>
              </ActionButton>
            ))}
          </aside>
        )}

        <div className="office-pptx-main">
          {fullscreen && (
            <div className="office-rich-bar">
              <SlidePager index={slideIdx} total={deck.slides.length} onPrev={prevSlide} onNext={nextSlide} />
              <ActionButton size="xs" variant="secondary" label="退出全屏 (Esc)" onClick={() => setFullscreen(false)} />
            </div>
          )}
          <div ref={stageRef} className="office-pptx-stage">
            <SlideCanvas slide={current} widthPt={deck.widthPt} heightPt={deck.heightPt} scale={scale} />
          </div>
          {current.notes && !fullscreen && (
            <details className="office-pptx-notes">
              <summary>演讲者备注</summary>
              <p>{current.notes}</p>
            </details>
          )}
        </div>
      </div>

      {deck.truncated && (
        <div className="office-rich-banner">
          <span>幻灯片页数较多，仅展示前 120 页。</span>
        </div>
      )}
    </div>
  );
}
