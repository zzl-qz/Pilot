import { useEffect, useState, type RefObject } from 'react';

interface WheelEventLike {
  deltaX: number;
  deltaY: number;
  deltaMode?: number;
}

interface HorizontalOverflowState {
  overflowLeft: boolean;
  overflowRight: boolean;
  hasOverflow: boolean;
}

const LINE_HEIGHT_PX = 32;
const OVERFLOW_EPSILON = 2;

/**
 * 将传统鼠标的上下滚轮（deltaY）转换为横向滚动像素；
 * 若用户正在使用触控板双指左右滑动（|deltaX| >= |deltaY|），返回 0 交由浏览器原生处理。
 */
export function computeHorizontalWheelDelta(event: WheelEventLike, clientWidth: number): number {
  const dx = Number.isFinite(event.deltaX) ? event.deltaX : 0;
  const dy = Number.isFinite(event.deltaY) ? event.deltaY : 0;
  if (dy === 0 || Math.abs(dx) >= Math.abs(dy)) return 0;
  if (event.deltaMode === 1) return dy * LINE_HEIGHT_PX;
  if (event.deltaMode === 2) return dy * Math.max(120, clientWidth * 0.85);
  return dy;
}

function measureOverflow(el: HTMLElement | null): HorizontalOverflowState {
  if (!el) return { overflowLeft: false, overflowRight: false, hasOverflow: false };
  const maxScroll = el.scrollWidth - el.clientWidth;
  if (maxScroll <= OVERFLOW_EPSILON) {
    return { overflowLeft: false, overflowRight: false, hasOverflow: false };
  }
  return {
    overflowLeft: el.scrollLeft > OVERFLOW_EPSILON,
    overflowRight: el.scrollLeft < maxScroll - OVERFLOW_EPSILON,
    hasOverflow: true
  };
}

/**
 * 为横向标签/工具条挂载原生非被动 wheel 监听（支持三端鼠标上下滚轮左右滑，零 passive 警告），
 * 并同步追踪左右溢出状态以驱动边缘提示与溢出菜单。
 */
export function useHorizontalWheelScroll(
  ref: RefObject<HTMLElement | null>,
  trackKey?: string | number
): HorizontalOverflowState {
  const [overflow, setOverflow] = useState<HorizontalOverflowState>({
    overflowLeft: false,
    overflowRight: false,
    hasOverflow: false
  });

  useEffect(() => {
    const el = ref.current;
    if (!el) return;

    const update = () => {
      const next = measureOverflow(el);
      setOverflow((prev) => (
        prev.overflowLeft === next.overflowLeft
        && prev.overflowRight === next.overflowRight
        && prev.hasOverflow === next.hasOverflow
          ? prev
          : next
      ));
    };

    const onWheel = (event: WheelEvent) => {
      if (el.scrollWidth <= el.clientWidth + OVERFLOW_EPSILON) return;
      const delta = computeHorizontalWheelDelta(event, el.clientWidth);
      if (delta === 0) return;
      const before = el.scrollLeft;
      el.scrollLeft += delta;
      if (el.scrollLeft !== before || Math.abs(delta) > 0) {
        event.preventDefault();
      }
      update();
    };

    el.addEventListener('wheel', onWheel, { passive: false });
    el.addEventListener('scroll', update, { passive: true });
    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(update);
      ro.observe(el);
    }
    update();

    return () => {
      el.removeEventListener('wheel', onWheel);
      el.removeEventListener('scroll', update);
      ro?.disconnect();
    };
  }, [ref, trackKey]);

  return overflow;
}

/**
 * 计算让目标子项完整进入横向容器可视区所需的目标 scrollLeft；
 * 已完整可见时返回 null，避免无意义抖动。
 */
export function computeScrollOffsetToReveal(
  scrollLeft: number,
  clientWidth: number,
  itemLeft: number,
  itemWidth: number,
  padding = 12
): number | null {
  if (!Number.isFinite(clientWidth) || clientWidth <= 0) return null;
  if (!Number.isFinite(itemLeft) || !Number.isFinite(itemWidth) || itemWidth <= 0) return null;
  const viewLeft = Math.max(0, scrollLeft);
  const viewRight = viewLeft + clientWidth;
  const itemRight = itemLeft + itemWidth;
  if (itemWidth >= clientWidth) {
    return Math.abs(itemLeft - viewLeft) > 1 ? Math.max(0, itemLeft) : null;
  }
  if (itemLeft < viewLeft) {
    return Math.max(0, itemLeft - padding);
  }
  if (itemRight > viewRight) {
    return Math.max(0, itemRight - clientWidth + padding);
  }
  return null;
}

/** 切换激活项时在 rAF 中基于几何位置精确滚动容器，确保当前激活标签必可见且不被连续打开打断。 */
export function scrollActiveChildIntoView(container: HTMLElement | null, selector: string): void {
  if (!container) return;
  const apply = () => {
    const active = container.querySelector<HTMLElement>(selector);
    if (!active) return;
    const clientWidth = container.clientWidth;
    let itemLeft = active.offsetLeft;
    let itemWidth = active.offsetWidth;
    if (typeof container.getBoundingClientRect === 'function' && typeof active.getBoundingClientRect === 'function') {
      const cRect = container.getBoundingClientRect();
      const aRect = active.getBoundingClientRect();
      if (cRect.width > 0 && aRect.width > 0) {
        itemLeft = aRect.left - cRect.left + container.scrollLeft;
        itemWidth = aRect.width;
      }
    }
    const target = computeScrollOffsetToReveal(container.scrollLeft, clientWidth, itemLeft, itemWidth);
    if (target !== null) {
      const maxScroll = Math.max(0, container.scrollWidth - clientWidth);
      container.scrollLeft = Math.min(maxScroll, Math.max(0, target));
    }
  };
  if (typeof requestAnimationFrame === 'function') requestAnimationFrame(apply);
  else apply();
}

/**
 * JetBrains IDEA 风格同名标签父目录消歧：
 * 当同时打开多个同名文件（如 order-service/pom.xml 与 pay-service/pom.xml）时，
 * 自动计算最短区分目录后缀；唯一文件名返回空串。
 */
export function disambiguateTabPaths(tabs: ReadonlyArray<{ path: string; title: string }>): Record<string, string> {
  const groups = new Map<string, string[]>();
  for (const tab of tabs) {
    const list = groups.get(tab.title) ?? [];
    list.push(tab.path);
    groups.set(tab.title, list);
  }
  const hints: Record<string, string> = {};
  for (const [, paths] of groups) {
    if (paths.length < 2) continue;
    const partsByPath = paths.map((p) => {
      const segs = p.replace(/\\/g, '/').split('/').filter(Boolean);
      segs.pop();
      return { path: p, dirs: segs };
    });
    for (let depth = 1; depth <= 3; depth += 1) {
      const labels = partsByPath.map((item) => item.dirs.slice(-depth).join('/'));
      const unique = new Set(labels).size === labels.length;
      if (unique || depth === 3) {
        partsByPath.forEach((item, idx) => { hints[item.path] = labels[idx] || ''; });
        break;
      }
    }
  }
  return hints;
}

/** 将深层相对路径拆为目录前缀与文件名，防止窄宽度下右侧省略号把关键类名裁掉。 */
export function splitBreadcrumbPath(path: string): { dir: string; name: string } {
  const clean = String(path || '').replace(/\\/g, '/');
  const slash = clean.lastIndexOf('/');
  if (slash < 0) return { dir: '', name: clean };
  return { dir: clean.slice(0, slash), name: clean.slice(slash + 1) };
}
