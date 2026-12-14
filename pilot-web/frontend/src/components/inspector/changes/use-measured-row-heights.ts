import { useEffect, useMemo, useRef, useState, type RefObject } from 'react';

/**
 * 折行差异行的实测行高缓存：diffWrap 下长行会占 2~6 个基准行高，
 * 固定 22px 会让变高虚拟化的滚动偏移、可见区与占位漂移，必须用真实高度。
 * 返回按可见下标稀疏存储的行高 Map（每次测量变化时给出新引用，供 memo 比较）。
 */
export function useMeasuredRowHeights(
  containerRef: RefObject<HTMLElement | null>,
  enabled: boolean,
  resetKey: string
): ReadonlyMap<number, number> {
  const heightsRef = useRef(new Map<number, number>());
  const [version, setVersion] = useState(0);

  useEffect(() => {
    heightsRef.current = new Map();
    setVersion((value) => value + 1);
  }, [resetKey]);

  // 拖拽审阅侧栏改变宽度不会触发 React 渲染，折行高度却会变：用 ResizeObserver 主动清缓存重测
  useEffect(() => {
    const container = containerRef.current;
    if (!container || !enabled || typeof ResizeObserver !== 'function') return;
    let lastWidth = container.clientWidth;
    const observer = new ResizeObserver((entries) => {
      const width = entries[0]?.contentRect?.width ?? container.clientWidth;
      if (Math.abs(width - lastWidth) < 1) return;
      lastWidth = width;
      heightsRef.current = new Map();
      setVersion((value) => value + 1);
    });
    observer.observe(container);
    return () => observer.disconnect();
  }, [containerRef, enabled]);

  useEffect(() => {
    const container = containerRef.current;
    if (!container || !enabled) return;
    let changed = false;
    for (const node of container.querySelectorAll<HTMLElement>('[data-diff-row]')) {
      const index = Number(node.dataset.diffRow);
      const height = node.getBoundingClientRect().height;
      if (!Number.isInteger(index) || index < 0 || !(height > 0)) continue;
      const previous = heightsRef.current.get(index);
      if (previous == null || Math.abs(previous - height) > 0.5) {
        heightsRef.current.set(index, height);
        changed = true;
      }
    }
    if (changed) setVersion((value) => value + 1);
  });

  return useMemo(() => new Map(heightsRef.current), [version]);
}
