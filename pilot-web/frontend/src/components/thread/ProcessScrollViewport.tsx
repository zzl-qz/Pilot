import type React from 'react';
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';

type ScrollFade = 'none' | 'top' | 'bottom' | 'both';

/**
 * 限高可滑动容器：默认由父级折叠，展开后限制最大高度并支持内部下拉滚动；
 * 顶部 / 底部在可滚动方向显示柔和渐隐遮罩，流式输出时仅在贴底状态跟随，用户上翻立刻放手。
 */
export function ProcessScrollViewport({
  active,
  className,
  autoFollow = false,
  followKey,
  focusSelector,
  tabIndex,
  children
}: {
  active: boolean;
  className: string;
  autoFollow?: boolean;
  followKey?: unknown;
  focusSelector?: string;
  tabIndex?: number;
  children: React.ReactNode;
}) {
  const scrollRef = useRef<HTMLDivElement>(null);
  const innerRef = useRef<HTMLDivElement>(null);
  const trackRef = useRef<HTMLDivElement>(null);
  const thumbRef = useRef<HTMLDivElement>(null);
  const dragCleanupRef = useRef<(() => void) | null>(null);
  const following = useRef(true);
  const [fade, setFade] = useState<ScrollFade>('none');
  const [scrollable, setScrollable] = useState(false);

  const measureScroll = useCallback(() => {
    const el = scrollRef.current;
    if (!el) return;
    const maxScroll = el.scrollHeight - el.clientHeight;
    const overflow = maxScroll > 2;
    const top = overflow && el.scrollTop > 2;
    const bottom = overflow && maxScroll - el.scrollTop > 2;
    const next: ScrollFade = top && bottom ? 'both' : top ? 'top' : bottom ? 'bottom' : 'none';
    setFade((prev) => (prev === next ? prev : next));
    setScrollable((prev) => (prev === overflow ? prev : overflow));
    const thumb = thumbRef.current;
    const track = trackRef.current;
    if (thumb && track && overflow) {
      const trackHeight = Math.max(0, track.clientHeight || el.clientHeight - 12);
      const thumbHeight = Math.max(28, Math.min(trackHeight, Math.round((el.clientHeight / el.scrollHeight) * trackHeight)));
      const travel = Math.max(0, trackHeight - thumbHeight);
      const thumbTop = Math.round((el.scrollTop / maxScroll) * travel);
      thumb.style.height = `${thumbHeight}px`;
      thumb.style.transform = `translateY(${thumbTop}px)`;
    }
  }, []);

  useLayoutEffect(() => {
    if (!active) return undefined;
    if (autoFollow) following.current = true;
    const el = scrollRef.current;
    const inner = innerRef.current;
    measureScroll();
    const frame = requestAnimationFrame(measureScroll);
    const observer = typeof ResizeObserver === 'function' ? new ResizeObserver(measureScroll) : null;
    if (el) observer?.observe(el);
    if (inner) observer?.observe(inner);
    return () => {
      cancelAnimationFrame(frame);
      observer?.disconnect();
    };
  }, [active, autoFollow, measureScroll]);

  useLayoutEffect(() => {
    const el = scrollRef.current;
    if (!el || !active) return;
    if (autoFollow && following.current) {
      el.scrollTop = el.scrollHeight;
    }
    measureScroll();
  }, [active, autoFollow, followKey, measureScroll]);

  useLayoutEffect(() => {
    const el = scrollRef.current;
    if (!el || !active || !focusSelector) return;
    const target = el.querySelector<HTMLElement>(focusSelector);
    if (!target) return;
    const view = el.getBoundingClientRect();
    const box = target.getBoundingClientRect();
    if (box.top < view.top || box.bottom > view.bottom) {
      const offset = box.top - view.top + el.scrollTop;
      el.scrollTop = Math.max(0, offset - Math.max(16, (el.clientHeight - box.height) / 2));
      measureScroll();
    }
  }, [active, focusSelector, measureScroll]);

  const handleScroll = useCallback((event: React.UIEvent<HTMLDivElement>) => {
    const el = event.currentTarget;
    following.current = el.scrollHeight - el.scrollTop - el.clientHeight < 18;
    measureScroll();
  }, [measureScroll]);

  const handleWheel = useCallback((event: React.WheelEvent<HTMLDivElement>) => {
    if (event.deltaY < 0) following.current = false;
  }, []);

  const handleThumbPointerDown = useCallback((event: React.PointerEvent<HTMLDivElement>) => {
    const el = scrollRef.current;
    const track = trackRef.current;
    const thumb = thumbRef.current;
    if (!el || !track || !thumb) return;
    const maxScroll = el.scrollHeight - el.clientHeight;
    if (maxScroll <= 2) return;
    event.preventDefault();
    event.stopPropagation();
    const startY = event.clientY;
    const startScrollTop = el.scrollTop;
    const travel = Math.max(1, track.clientHeight - thumb.offsetHeight);
    const pointerId = event.pointerId;
    thumb.setPointerCapture?.(pointerId);
    thumb.dataset.dragging = 'true';
    const onMove = (move: PointerEvent) => {
      el.scrollTop = startScrollTop + ((move.clientY - startY) / travel) * maxScroll;
    };
    const onEnd = () => {
      delete thumb.dataset.dragging;
      thumb.releasePointerCapture?.(pointerId);
      window.removeEventListener('pointermove', onMove);
      window.removeEventListener('pointerup', onEnd);
      window.removeEventListener('pointercancel', onEnd);
      dragCleanupRef.current = null;
    };
    dragCleanupRef.current = onEnd;
    window.addEventListener('pointermove', onMove);
    window.addEventListener('pointerup', onEnd);
    window.addEventListener('pointercancel', onEnd);
  }, []);

  useEffect(() => () => dragCleanupRef.current?.(), []);

  const handleTrackPointerDown = useCallback((event: React.PointerEvent<HTMLDivElement>) => {
    const el = scrollRef.current;
    const track = trackRef.current;
    const thumb = thumbRef.current;
    if (!el || !track || !thumb || event.target === thumb) return;
    const maxScroll = el.scrollHeight - el.clientHeight;
    if (maxScroll <= 2) return;
    const rect = track.getBoundingClientRect();
    const travel = Math.max(1, rect.height - thumb.offsetHeight);
    const offset = event.clientY - rect.top - thumb.offsetHeight / 2;
    el.scrollTop = Math.max(0, Math.min(1, offset / travel)) * maxScroll;
  }, []);

  return (
    <div className="process-scroll-shell" data-fade={fade} data-scrollable={scrollable ? 'true' : 'false'}>
      <div className={className} ref={scrollRef} tabIndex={tabIndex} onScroll={handleScroll} onWheel={handleWheel}>
        <div className="process-scroll-content" ref={innerRef}>
          {children}
        </div>
      </div>
      <div className="process-scroll-track" ref={trackRef} aria-hidden="true" onPointerDown={handleTrackPointerDown}>
        <div className="process-scroll-thumb" ref={thumbRef} onPointerDown={handleThumbPointerDown} />
      </div>
    </div>
  );
}
