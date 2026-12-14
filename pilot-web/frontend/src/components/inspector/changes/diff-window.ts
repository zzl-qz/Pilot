interface ParsedHunkHeader {
  raw: string;
  rangeLabel: string;
  contextLabel: string;
}

interface DiffWindowSpec {
  total: number;
  scrollTop: number;
  viewportHeight: number;
  rowHeight?: number;
  /** 已实测的行高（按下标稀疏存储）；未实测的行用 rowHeight 估算，折行模式下滚动仍能对齐。 */
  rowHeights?: ReadonlyMap<number, number> | null;
  threshold?: number;
  overscan?: number;
}

interface DiffWindowRange {
  virtualized: boolean;
  start: number;
  end: number;
  topSpacerPx: number;
  bottomSpacerPx: number;
}

interface VisibleDiffEntry<T> {
  item: T;
  sourceIndex: number;
  hunkIndex: number | null;
  hiddenCount: number;
}

export const DIFF_WINDOW_THRESHOLD = 140;
export const DIFF_ROW_HEIGHT_PX = 22;
export const DIFF_WINDOW_OVERSCAN = 24;
const DEFAULT_VIEWPORT_HEIGHT = 640;

/**
 * 将 unified diff hunk 头拆分为行号范围胶囊与上下文函数名。
 */
export function parseHunkHeader(rawText: string): ParsedHunkHeader {
  const raw = rawText || '';
  const match = raw.match(/^(@@\s+-\d+(?:,\d+)?\s+\+\d+(?:,\d+)?\s+@@)(.*)$/);
  if (!match) {
    return {
      raw,
      rangeLabel: raw.trim() || '@@',
      contextLabel: '',
    };
  }
  return {
    raw,
    rangeLabel: match[1].trim(),
    contextLabel: (match[2] || '').trim(),
  };
}

/**
 * 按 hunk 折叠状态过滤行数组，同时保留每行在原始序列中的索引，避免行号、选区与词法着色错位。
 */
export function buildVisibleDiffEntries<T>(
  rows: readonly T[],
  isHunk: (row: T) => boolean,
  collapsedHunks: Readonly<Record<number, boolean>>,
  getHunkKey?: (row: T, rowIndex: number) => number,
): VisibleDiffEntry<T>[] {
  const entries: VisibleDiffEntry<T>[] = [];
  let currentHunkIndex: number | null = null;
  let currentHunkEntryIndex = -1;

  for (let i = 0; i < rows.length; i += 1) {
    const row = rows[i];
    if (isHunk(row)) {
      const hunkKey = getHunkKey ? getHunkKey(row, i) : i;
      currentHunkIndex = hunkKey;
      currentHunkEntryIndex = entries.length;
      entries.push({
        item: row,
        sourceIndex: i,
        hunkIndex: hunkKey,
        hiddenCount: 0,
      });
      continue;
    }

    if (currentHunkIndex != null && collapsedHunks[currentHunkIndex]) {
      if (currentHunkEntryIndex >= 0) {
        entries[currentHunkEntryIndex].hiddenCount += 1;
      }
      continue;
    }

    entries.push({
      item: row,
      sourceIndex: i,
      hunkIndex: currentHunkIndex,
      hiddenCount: 0,
    });
  }

  return entries;
}

/**
 * 按实测行高构建前缀和索引，供变高虚拟化二分定位可见区间与上下占位高度。
 */
export function buildDiffHeightIndex(
  total: number,
  rowHeights?: ReadonlyMap<number, number> | null,
  rowHeight = DIFF_ROW_HEIGHT_PX,
): { offsets: Float64Array; totalHeight: number } {
  const fallback = rowHeight > 0 ? rowHeight : DIFF_ROW_HEIGHT_PX;
  const count = Math.max(0, total);
  const offsets = new Float64Array(count + 1);
  for (let i = 0; i < count; i += 1) {
    const measured = rowHeights?.get(i);
    offsets[i + 1] = offsets[i] + (typeof measured === 'number' && measured > 0 ? measured : fallback);
  }
  return { offsets, totalHeight: offsets[count] };
}

function findFirstVisibleRow(offsets: Float64Array, total: number, scrollTop: number): number {
  let low = 0;
  let high = Math.max(0, total - 1);
  while (low < high) {
    const mid = Math.ceil((low + high) / 2);
    if (offsets[mid] <= scrollTop) low = mid;
    else high = mid - 1;
  }
  return low;
}

function findLastVisibleRow(offsets: Float64Array, total: number, viewportBottom: number): number {
  let low = 0;
  let high = Math.max(0, total - 1);
  while (low < high) {
    const mid = Math.floor((low + high) / 2);
    if (offsets[mid + 1] >= viewportBottom) high = mid;
    else low = mid + 1;
  }
  return low;
}

/**
 * 计算大差异窗口化切片起止位置与上下占位高度，避免上千行 DOM 同时挂载导致浏览器卡顿。
 * 折行（diffWrap）下长行可能占 2~6 个基准行高，因此支持传入实测高度做变高虚拟化。
 */
export function computeDiffWindow({
  total,
  scrollTop,
  viewportHeight,
  rowHeight = DIFF_ROW_HEIGHT_PX,
  rowHeights = null,
  threshold = DIFF_WINDOW_THRESHOLD,
  overscan = DIFF_WINDOW_OVERSCAN,
}: DiffWindowSpec): DiffWindowRange {
  if (total <= 0) {
    return { virtualized: false, start: 0, end: 0, topSpacerPx: 0, bottomSpacerPx: 0 };
  }
  if (total <= threshold) {
    return { virtualized: false, start: 0, end: total, topSpacerPx: 0, bottomSpacerPx: 0 };
  }
  const safeRowHeight = rowHeight > 0 ? rowHeight : DIFF_ROW_HEIGHT_PX;
  const safeViewport = viewportHeight > 0 ? viewportHeight : DEFAULT_VIEWPORT_HEIGHT;
  const safeScrollTop = Math.max(0, scrollTop);
  const { offsets, totalHeight } = buildDiffHeightIndex(total, rowHeights, safeRowHeight);
  const firstVisible = findFirstVisibleRow(offsets, total, safeScrollTop);
  const lastVisible = findLastVisibleRow(offsets, total, safeScrollTop + safeViewport);
  const start = Math.max(0, firstVisible - overscan);
  const end = Math.min(total, lastVisible + 1 + overscan);
  return {
    virtualized: true,
    start,
    end,
    topSpacerPx: offsets[start],
    bottomSpacerPx: Math.max(0, totalHeight - offsets[end]),
  };
}
