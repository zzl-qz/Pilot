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
 * 计算大差异窗口化切片起止位置与上下占位高度，避免上千行 DOM 同时挂载导致浏览器卡顿。
 */
export function computeDiffWindow({
  total,
  scrollTop,
  viewportHeight,
  rowHeight = DIFF_ROW_HEIGHT_PX,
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
  const firstVisible = Math.floor(safeScrollTop / safeRowHeight);
  const visibleCount = Math.max(1, Math.ceil(safeViewport / safeRowHeight));
  const start = Math.max(0, firstVisible - overscan);
  const end = Math.min(total, firstVisible + visibleCount + overscan);
  return {
    virtualized: true,
    start,
    end,
    topSpacerPx: start * safeRowHeight,
    bottomSpacerPx: Math.max(0, (total - end) * safeRowHeight),
  };
}
