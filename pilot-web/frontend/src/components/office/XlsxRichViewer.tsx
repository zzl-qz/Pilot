import { useEffect, useMemo, useRef, useState, type CSSProperties } from 'react';
import {
  columnIndexToLetters,
  parseStyledXlsx,
  type StyledCell,
  type StyledSheet,
  type StyledWorkbook,
} from '../../lib/office/xlsx-parser.js';
import type { UniversalSheetData } from '../../types/api.js';
import { ActionButton } from '../ui/ActionButton.js';
import { EmptyState } from '../ui/EmptyState.js';
import { IconActionButton } from '../ui/IconActionButton.js';

const ROW_HEAD_BASE_W = 42;
const COL_HEAD_BASE_H = 24;
const DEFAULT_ROW_BASE_H = 26;

function scalePx(base: number, zoom: number): number {
  return Math.max(0, Math.round(base * zoom));
}

function formatDecoration(underline?: boolean, strike?: boolean): string | undefined {
  if (!underline && !strike) return undefined;
  return [underline ? 'underline' : '', strike ? 'line-through' : ''].filter(Boolean).join(' ');
}

interface StickyPlacement {
  top?: number;
  left?: number;
  zIndex?: number;
}

function stickyZIndex(isFrozenRow: boolean, isFrozenCol: boolean): number {
  if (isFrozenRow && isFrozenCol) return 6;
  if (isFrozenRow) return 5;
  return 3;
}

function cellInlineStyle(
  cell: StyledCell | null,
  heightPx: number | undefined,
  zoom: number,
  hiddenCol: boolean,
  sticky?: StickyPlacement,
): CSSProperties {
  const style: CSSProperties = {};
  if (heightPx) style.height = `${heightPx}px`;
  if (sticky) {
    style.position = 'sticky';
    if (sticky.top !== undefined) style.top = `${sticky.top}px`;
    if (sticky.left !== undefined) style.left = `${sticky.left}px`;
    if (sticky.zIndex !== undefined) style.zIndex = sticky.zIndex;
    style.backgroundColor = cell?.background ?? 'var(--office-paper-bg)';
  } else if (cell?.background) {
    style.backgroundColor = cell.background;
  }
  if (hiddenCol) return style;
  if (!cell) return style;
  if (cell.color) style.color = cell.color;
  if (cell.fontFamily) style.fontFamily = cell.fontFamily;
  if (cell.fontSizePt) {
    const basePx = Math.max(9, Math.min(36, Math.round(cell.fontSizePt * 1.25)));
    style.fontSize = `${Math.max(8, Math.round(basePx * zoom))}px`;
  }
  if (cell.bold) style.fontWeight = 700;
  if (cell.italic) style.fontStyle = 'italic';
  const deco = formatDecoration(cell.underline, cell.strike);
  if (deco) style.textDecoration = deco;
  if (cell.alignH) {
    style.textAlign = cell.alignH;
  } else if (cell.numeric) {
    style.textAlign = 'right';
    style.fontVariantNumeric = 'tabular-nums';
  }
  if (cell.alignV) style.verticalAlign = cell.alignV;
  if (cell.indent && cell.indent > 0) style.paddingLeft = `${Math.round((7 + cell.indent * 10) * zoom)}px`;
  if (cell.borders?.top) style.borderTop = cell.borders.top;
  if (cell.borders?.right) style.borderRight = cell.borders.right;
  if (cell.borders?.bottom) style.borderBottom = cell.borders.bottom;
  if (cell.borders?.left) style.borderLeft = cell.borders.left;
  return style;
}

function renderCellContent(cell: StyledCell | null, zoom: number) {
  if (!cell) return '';
  if (!cell.runs || cell.runs.length === 0) return cell.value;
  return cell.runs.map((run, idx) => {
    const runStyle: CSSProperties = {};
    if (run.color) runStyle.color = run.color;
    if (run.fontFamily) runStyle.fontFamily = run.fontFamily;
    if (run.fontSizePt) {
      const basePx = Math.max(9, Math.min(36, Math.round(run.fontSizePt * 1.25)));
      runStyle.fontSize = `${Math.max(8, Math.round(basePx * zoom))}px`;
    }
    if (run.bold) runStyle.fontWeight = 700;
    if (run.italic) runStyle.fontStyle = 'italic';
    const deco = formatDecoration(run.underline, run.strike);
    if (deco) runStyle.textDecoration = deco;
    return (
      <span key={idx} style={runStyle}>
        {run.text}
      </span>
    );
  });
}

function formatFrozenBadge(frozenRows: number, frozenCols: number): string {
  if (frozenRows > 0 && frozenCols > 0) return ` · 冻结 ${frozenRows} 行 ${frozenCols} 列`;
  if (frozenRows > 0) return ` · 冻结前 ${frozenRows} 行`;
  if (frozenCols > 0) return ` · 冻结前 ${frozenCols} 列`;
  return '';
}

function formatSelectedCellExpr(cell: StyledCell | null): string {
  if (!cell) return '点击任意单元格查看完整值或公式';
  if (cell.formula) {
    return cell.value ? `=${cell.formula}   →   ${cell.value}` : `=${cell.formula}`;
  }
  return cell.value || '（空单元格）';
}

function firstVisibleSheetIndex(sheets: StyledSheet[]): number {
  const idx = sheets.findIndex((s) => !s.hidden);
  return idx >= 0 ? idx : 0;
}

interface XlsxRichViewerProps {
  data: ArrayBuffer;
  fallbackSheets?: UniversalSheetData[];
  onRenderError?: (message: string) => void;
}

export function XlsxRichViewer({ data, fallbackSheets, onRenderError }: XlsxRichViewerProps) {
  const [workbook, setWorkbook] = useState<StyledWorkbook | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [activeIdx, setActiveIdx] = useState(0);
  const [showHidden, setShowHidden] = useState(false);
  const [gridlines, setGridlines] = useState(true);
  const [zoom, setZoom] = useState(1);
  const [query, setQuery] = useState('');
  const [selected, setSelected] = useState<{ row: number; col: number } | null>(null);
  const onErrorRef = useRef(onRenderError);
  onErrorRef.current = onRenderError;

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError('');
    setSelected(null);
    setShowHidden(false);
    void parseStyledXlsx(data, fallbackSheets)
      .then((wb) => {
        if (cancelled) return;
        const initialIdx = firstVisibleSheetIndex(wb.sheets);
        setWorkbook(wb);
        setActiveIdx(initialIdx);
        setGridlines(wb.sheets[initialIdx]?.showGridLines ?? true);
        setLoading(false);
      })
      .catch((err) => {
        if (cancelled) return;
        const msg = err instanceof Error ? err.message : 'Excel 样式解析失败';
        setError(msg);
        setLoading(false);
        onErrorRef.current?.(msg);
      });
    return () => {
      cancelled = true;
    };
  }, [data, fallbackSheets]);

  const sheet: StyledSheet | undefined = workbook?.sheets[activeIdx] ?? workbook?.sheets[0];
  const needle = query.trim().toLowerCase();

  const matchCount = useMemo(() => {
    if (!needle || !sheet) return 0;
    let count = 0;
    for (const row of sheet.rows) {
      for (const cell of row) {
        if (cell && !cell.hiddenByMerge && cell.value.toLowerCase().includes(needle)) count += 1;
      }
    }
    return count;
  }, [sheet, needle]);

  const geometry = useMemo(() => {
    const rowHeadW = scalePx(ROW_HEAD_BASE_W, zoom);
    const colHeadH = scalePx(COL_HEAD_BASE_H, zoom);
    const defaultRowH = scalePx(DEFAULT_ROW_BASE_H, zoom);
    if (!sheet) {
      return { rowHeadW, colHeadH, scaledColWidths: [] as number[], frozenRowTops: [] as number[], frozenColLefts: [] as number[] };
    }
    const scaledColWidths = sheet.colWidths.map((w) => (w <= 0 ? 0 : Math.max(24, scalePx(w, zoom))));
    const frozenRowTops: number[] = [];
    let topAcc = colHeadH;
    for (let r = 0; r < sheet.frozenRows; r++) {
      frozenRowTops.push(topAcc);
      const h = sheet.rowHeights[r] ? scalePx(sheet.rowHeights[r]!, zoom) : defaultRowH;
      topAcc += h;
    }
    const frozenColLefts: number[] = [];
    let leftAcc = rowHeadW;
    for (let c = 0; c < sheet.frozenCols; c++) {
      frozenColLefts.push(leftAcc);
      leftAcc += scaledColWidths[c] ?? 0;
    }
    return { rowHeadW, colHeadH, scaledColWidths, frozenRowTops, frozenColLefts };
  }, [sheet, zoom]);

  const selectedCell = selected && sheet ? sheet.rows[selected.row]?.[selected.col] ?? null : null;
  const selectedRef = selected ? `${columnIndexToLetters(selected.col)}${selected.row + 1}` : '—';

  if (loading) {
    return <p className="panel-empty">正在解析工作簿样式与单元格布局…</p>;
  }
  if (error || !workbook) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="Excel 原样渲染失败" description={error || '工作簿无法解析'} />
      </div>
    );
  }
  if (!sheet) {
    return (
      <div className="panel-empty">
        <EmptyState borderless title="工作簿中没有工作表" />
      </div>
    );
  }

  const hiddenSheetCount = workbook.sheets.filter((item) => item.hidden).length;
  const allHidden = hiddenSheetCount === workbook.sheets.length;
  const visibleTabs = workbook.sheets
    .map((item, idx) => ({ item, idx }))
    .filter(({ item }) => showHidden || allHidden || !item.hidden);
  const tableFontPx = Math.max(9, Math.round(12 * zoom));
  const defaultRowH = scalePx(DEFAULT_ROW_BASE_H, zoom);

  return (
    <div className="office-rich-root">
      <div className="office-rich-bar">
        <div className="office-rich-group" role="group" aria-label="表格缩放">
          <IconActionButton
            size="xs"
            variant="secondary"
            label="缩小"
            disabled={zoom <= 0.7}
            icon={<span aria-hidden="true">−</span>}
            onClick={() => setZoom((z) => Math.max(0.7, Number((z - 0.1).toFixed(2))))}
          />
          <span className="office-rich-zoom">{`${Math.round(zoom * 100)}%`}</span>
          <IconActionButton
            size="xs"
            variant="secondary"
            label="放大"
            disabled={zoom >= 1.5}
            icon={<span aria-hidden="true">+</span>}
            onClick={() => setZoom((z) => Math.min(1.5, Number((z + 0.1).toFixed(2))))}
          />
        </div>
        <ActionButton
          size="xs"
          variant={gridlines ? 'secondary' : 'ghost'}
          active={gridlines}
          label="网格线"
          onClick={() => setGridlines((v) => !v)}
        />
        <input
          type="text"
          className="office-xlsx-search"
          aria-label="搜索当前工作表单元格"
          placeholder="搜索单元格…"
          value={query}
          onChange={(e) => setQuery(e.target.value)}
        />
        {needle && <span className="office-rich-zoom">{`${matchCount} 处`}</span>}
        <span className="office-rich-badge">
          {`${sheet.totalRows} 行 × ${sheet.totalCols} 列`}
          {formatFrozenBadge(sheet.frozenRows, sheet.frozenCols)}
        </span>
      </div>

      <div className="office-xlsx-formula-bar">
        <span className="office-xlsx-cell-ref">{selectedRef}</span>
        <span
          className="office-xlsx-cell-expr"
          title={selectedCell?.formula ? `=${selectedCell.formula}` : selectedCell?.value || ''}
        >
          {formatSelectedCellExpr(selectedCell)}
        </span>
      </div>

      <div className="office-xlsx-scroll">
        {sheet.rows.length === 0 || sheet.totalCols === 0 ? (
          <div className="panel-empty">
            <EmptyState borderless title="当前工作表为空" description="此工作表暂无单元格内容。" />
          </div>
        ) : (
          <table
            className={`office-xlsx-table${gridlines ? ' has-gridlines' : ''}`}
            style={{ fontSize: `${tableFontPx}px` }}
          >
            <colgroup>
              <col style={{ width: `${geometry.rowHeadW}px` }} />
              {geometry.scaledColWidths.map((w, idx) => (
                <col key={idx} style={{ width: `${w}px` }} />
              ))}
            </colgroup>
            <thead>
              <tr>
                <th
                  className="office-xlsx-corner"
                  aria-label="行列交叉格"
                  style={{ width: `${geometry.rowHeadW}px`, height: `${geometry.colHeadH}px` }}
                />
                {geometry.scaledColWidths.map((w, colIdx) => {
                  const isFrozenCol = colIdx < sheet.frozenCols;
                  const isColEdge = sheet.frozenCols > 0 && colIdx === sheet.frozenCols - 1;
                  const colCls = [
                    'office-xlsx-colhead',
                    w === 0 ? 'is-hidden-col' : '',
                    isFrozenCol ? 'is-frozen-col' : '',
                    isColEdge ? 'is-frozen-col-edge' : '',
                  ]
                    .filter(Boolean)
                    .join(' ');
                  const colStyle: CSSProperties = { height: `${geometry.colHeadH}px` };
                  if (isFrozenCol) {
                    colStyle.left = `${geometry.frozenColLefts[colIdx]}px`;
                    colStyle.zIndex = 7;
                  }
                  return (
                    <th key={colIdx} className={colCls} style={colStyle}>
                      {w === 0 ? '' : columnIndexToLetters(colIdx)}
                    </th>
                  );
                })}
              </tr>
            </thead>
            <tbody>
              {sheet.rows.map((row, rIdx) => {
                const isFrozenRow = rIdx < sheet.frozenRows;
                const isRowEdge = sheet.frozenRows > 0 && rIdx === sheet.frozenRows - 1;
                const explicitH = sheet.rowHeights[rIdx] ? scalePx(sheet.rowHeights[rIdx]!, zoom) : undefined;
                const effectiveH = isFrozenRow ? explicitH ?? defaultRowH : explicitH;
                const rowHeadStyle: CSSProperties = { width: `${geometry.rowHeadW}px` };
                if (effectiveH) rowHeadStyle.height = `${effectiveH}px`;
                if (isFrozenRow) {
                  rowHeadStyle.top = `${geometry.frozenRowTops[rIdx]}px`;
                  rowHeadStyle.zIndex = 7;
                }
                const rowHeadCls = [
                  'office-xlsx-rowhead',
                  isFrozenRow ? 'is-frozen-row' : '',
                  isRowEdge ? 'is-frozen-row-edge' : '',
                ]
                  .filter(Boolean)
                  .join(' ');

                return (
                  <tr key={rIdx}>
                    <td className={rowHeadCls} style={rowHeadStyle}>
                      {rIdx + 1}
                    </td>
                    {row.map((cell, cIdx) => {
                      if (cell?.hiddenByMerge) return null;
                      const hiddenCol = geometry.scaledColWidths[cIdx] === 0;
                      const isFrozenCol = cIdx < sheet.frozenCols;
                      const isColEdge = sheet.frozenCols > 0 && cIdx === sheet.frozenCols - 1;
                      const isSelected = selected?.row === rIdx && selected?.col === cIdx;
                      const isHit = Boolean(needle && !hiddenCol && cell?.value.toLowerCase().includes(needle));
                      let sticky: StickyPlacement | undefined;
                      if (isFrozenRow || isFrozenCol) {
                        sticky = {
                          top: isFrozenRow ? geometry.frozenRowTops[rIdx] : undefined,
                          left: isFrozenCol ? geometry.frozenColLefts[cIdx] : undefined,
                          zIndex: stickyZIndex(isFrozenRow, isFrozenCol),
                        };
                      }
                      const cls = [
                        'office-xlsx-cell',
                        hiddenCol ? 'is-hidden-col' : '',
                        cell?.wrapText ? 'is-wrap' : '',
                        isSelected ? 'is-selected' : '',
                        isHit ? 'is-search-hit' : '',
                        isRowEdge ? 'is-frozen-row-edge' : '',
                        isColEdge ? 'is-frozen-col-edge' : '',
                      ]
                        .filter(Boolean)
                        .join(' ');
                      return (
                        <td
                          key={cIdx}
                          className={cls}
                          rowSpan={cell?.rowSpan && cell.rowSpan > 1 ? cell.rowSpan : undefined}
                          colSpan={cell?.colSpan && cell.colSpan > 1 ? cell.colSpan : undefined}
                          style={cellInlineStyle(cell, effectiveH, zoom, hiddenCol, sticky)}
                          title={hiddenCol ? undefined : cell?.value || undefined}
                          onClick={() => setSelected({ row: rIdx, col: cIdx })}
                        >
                          {hiddenCol ? '' : renderCellContent(cell, zoom)}
                        </td>
                      );
                    })}
                  </tr>
                );
              })}
            </tbody>
          </table>
        )}
      </div>

      {(workbook.truncated || sheet.truncated) && (
        <div className="office-rich-banner">
          <span>工作表规模较大，预览已截断至前 600 行 / 60 列；完整编辑请点击「系统打开」。</span>
        </div>
      )}

      <div className="office-xlsx-tabs" role="tablist" aria-label="工作表切换">
        {visibleTabs.map(({ item, idx }) => (
          <ActionButton
            key={`${item.name}-${idx}`}
            size="sm"
            variant="ghost"
            role="tab"
            aria-selected={idx === activeIdx}
            label={`${item.name}${item.hidden ? '（隐藏）' : ''}（${item.totalRows}）`}
            className={`office-xlsx-tab${idx === activeIdx ? ' is-active' : ''}${item.hidden ? ' is-hidden-sheet' : ''}`}
            style={item.tabColor ? { borderBottom: `3px solid ${item.tabColor}` } : undefined}
            onClick={() => {
              setActiveIdx(idx);
              setSelected(null);
              setGridlines(item.showGridLines);
            }}
          />
        ))}
        {hiddenSheetCount > 0 && !allHidden && (
          <ActionButton
            size="xs"
            variant="ghost"
            className="office-xlsx-hidden-toggle"
            label={showHidden ? `收起隐藏表 (${hiddenSheetCount})` : `显示隐藏表 (${hiddenSheetCount})`}
            onClick={() => {
              setShowHidden((prev) => {
                const next = !prev;
                if (!next && workbook.sheets[activeIdx]?.hidden) {
                  const visibleIdx = firstVisibleSheetIndex(workbook.sheets);
                  setActiveIdx(visibleIdx);
                  setSelected(null);
                  setGridlines(workbook.sheets[visibleIdx]?.showGridLines ?? true);
                }
                return next;
              });
            }}
          />
        )}
      </div>
    </div>
  );
}
