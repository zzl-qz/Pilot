import { useEffect, useMemo, useState, type CSSProperties } from 'react';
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

function cellInlineStyle(cell: StyledCell | null, heightPx?: number): CSSProperties {
  const style: CSSProperties = {};
  if (heightPx) style.height = `${heightPx}px`;
  if (!cell) return style;
  if (cell.background) style.backgroundColor = cell.background;
  if (cell.color) style.color = cell.color;
  if (cell.fontFamily) style.fontFamily = cell.fontFamily;
  if (cell.fontSizePt) style.fontSize = `${Math.max(9, Math.min(36, Math.round(cell.fontSizePt * 1.25)))}px`;
  if (cell.bold) style.fontWeight = 700;
  if (cell.italic) style.fontStyle = 'italic';
  if (cell.underline || cell.strike) {
    style.textDecoration = [cell.underline ? 'underline' : '', cell.strike ? 'line-through' : '']
      .filter(Boolean)
      .join(' ');
  }
  if (cell.alignH) {
    style.textAlign = cell.alignH;
  } else if (cell.numeric) {
    style.textAlign = 'right';
    style.fontVariantNumeric = 'tabular-nums';
  }
  if (cell.alignV) style.verticalAlign = cell.alignV;
  if (cell.indent && cell.indent > 0) style.paddingLeft = `${7 + cell.indent * 10}px`;
  if (cell.borders?.top) style.borderTop = cell.borders.top;
  if (cell.borders?.right) style.borderRight = cell.borders.right;
  if (cell.borders?.bottom) style.borderBottom = cell.borders.bottom;
  if (cell.borders?.left) style.borderLeft = cell.borders.left;
  return style;
}

interface XlsxRichViewerProps {
  data: ArrayBuffer;
  fallbackSheets?: UniversalSheetData[];
  onRenderError?: (message: string) => void;
}

function formatSelectedCellExpr(cell: StyledCell | null): string {
  if (!cell) return '点击任意单元格查看完整值或公式';
  if (cell.formula) return `=${cell.formula}   →   ${cell.value}`;
  return cell.value || '（空单元格）';
}

export function XlsxRichViewer({ data, fallbackSheets, onRenderError }: XlsxRichViewerProps) {
  const [workbook, setWorkbook] = useState<StyledWorkbook | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [activeIdx, setActiveIdx] = useState(0);
  const [gridlines, setGridlines] = useState(true);
  const [zoom, setZoom] = useState(1);
  const [query, setQuery] = useState('');
  const [selected, setSelected] = useState<{ row: number; col: number } | null>(null);

  useEffect(() => {
    let cancelled = false;
    setLoading(true);
    setError('');
    setSelected(null);
    setActiveIdx(0);
    void parseStyledXlsx(data, fallbackSheets)
      .then((wb) => {
        if (cancelled) return;
        setWorkbook(wb);
        setGridlines(wb.sheets[0]?.showGridLines ?? true);
        setLoading(false);
      })
      .catch((err) => {
        if (cancelled) return;
        const msg = err instanceof Error ? err.message : 'Excel 样式解析失败';
        setError(msg);
        setLoading(false);
        onRenderError?.(msg);
      });
    return () => {
      cancelled = true;
    };
  }, [data, fallbackSheets, onRenderError]);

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
          {sheet.frozenRows > 0 ? ` · 冻结前 ${sheet.frozenRows} 行` : ''}
        </span>
      </div>

      <div className="office-xlsx-formula-bar">
        <span className="office-xlsx-cell-ref">{selectedRef}</span>
        <span className="office-xlsx-cell-expr" title={selectedCell?.formula ? `=${selectedCell.formula}` : selectedCell?.value || ''}>
          {formatSelectedCellExpr(selectedCell)}
        </span>
      </div>

      <div className="office-xlsx-scroll">
        {sheet.rows.length === 0 ? (
          <div className="panel-empty">
            <EmptyState borderless title="当前工作表为空" />
          </div>
        ) : (
          <table
            className={`office-xlsx-table${gridlines ? ' has-gridlines' : ''}`}
            style={zoom !== 1 ? { zoom } : undefined}
          >
            <colgroup>
              <col style={{ width: '42px' }} />
              {sheet.colWidths.map((w, idx) => (
                <col key={idx} style={{ width: `${w}px` }} />
              ))}
            </colgroup>
            <thead>
              <tr>
                <th className="office-xlsx-corner" aria-label="行列交叉格" />
                {sheet.colWidths.map((_, colIdx) => (
                  <th key={colIdx} className="office-xlsx-colhead">
                    {columnIndexToLetters(colIdx)}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {sheet.rows.map((row, rIdx) => {
                const rowHeight = sheet.rowHeights[rIdx];
                return (
                  <tr key={rIdx}>
                    <td className="office-xlsx-rowhead">{rIdx + 1}</td>
                    {row.map((cell, cIdx) => {
                      if (cell?.hiddenByMerge) return null;
                      const isSelected = selected?.row === rIdx && selected?.col === cIdx;
                      const isHit = Boolean(needle && cell?.value.toLowerCase().includes(needle));
                      const cls = [
                        'office-xlsx-cell',
                        cell?.wrapText ? 'is-wrap' : '',
                        isSelected ? 'is-selected' : '',
                        isHit ? 'is-search-hit' : '',
                      ]
                        .filter(Boolean)
                        .join(' ');
                      return (
                        <td
                          key={cIdx}
                          className={cls}
                          rowSpan={cell?.rowSpan && cell.rowSpan > 1 ? cell.rowSpan : undefined}
                          colSpan={cell?.colSpan && cell.colSpan > 1 ? cell.colSpan : undefined}
                          style={cellInlineStyle(cell, rowHeight)}
                          title={cell?.value || undefined}
                          onClick={() => setSelected({ row: rIdx, col: cIdx })}
                        >
                          {cell?.value ?? ''}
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
        {workbook.sheets.map((item, idx) => (
          <ActionButton
            key={`${item.name}-${idx}`}
            size="sm"
            variant="ghost"
            role="tab"
            aria-selected={idx === activeIdx}
            label={`${item.name}（${item.totalRows}）`}
            className={`office-xlsx-tab${idx === activeIdx ? ' is-active' : ''}`}
            style={item.tabColor ? { borderBottom: `3px solid ${item.tabColor}` } : undefined}
            onClick={() => {
              setActiveIdx(idx);
              setSelected(null);
              setGridlines(item.showGridLines);
            }}
          />
        ))}
      </div>
    </div>
  );
}
