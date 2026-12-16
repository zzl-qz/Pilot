import type { UniversalSheetData } from '../../types/api.js';
import {
  defaultTheme,
  parseThemeXml,
  resolveExcelColor,
  type OoxmlTheme,
} from './ooxml-color.js';
import { attr, child, children, numAttr, textContent, type XmlNode } from './ooxml-xml.js';
import {
  openOoxmlArchive,
  readEntryXml,
  readRelationships,
  type OoxmlArchive,
} from './ooxml-zip.js';
import {
  evaluateSimpleFormula,
  formatExcelNumber,
  formatIsoExcelDate,
  isPlainNumericString,
  parseRichTextContainer,
  parseSharedStrings,
  parseStyles,
  shiftSharedFormula,
  type ParsedCellXf,
  type ParsedSharedString,
  type ParsedStyles,
  type StyledBorders,
  type StyledRichRun,
} from './xlsx-format.js';

export { formatExcelNumber } from './xlsx-format.js';

const MAX_SHEETS = 30;
const MAX_ROWS = 600;
const MAX_COLS = 60;

export interface StyledCell {
  value: string;
  runs?: StyledRichRun[];
  formula?: string;
  numeric: boolean;
  background?: string;
  color?: string;
  fontFamily?: string;
  fontSizePt?: number;
  bold?: boolean;
  italic?: boolean;
  underline?: boolean;
  strike?: boolean;
  alignH?: 'left' | 'center' | 'right' | 'justify';
  alignV?: 'top' | 'middle' | 'bottom';
  wrapText?: boolean;
  indent?: number;
  borders?: StyledBorders;
  rowSpan?: number;
  colSpan?: number;
  hiddenByMerge?: boolean;
}

export interface StyledSheet {
  name: string;
  hidden?: boolean;
  tabColor?: string;
  showGridLines: boolean;
  frozenRows: number;
  frozenCols: number;
  colWidths: number[];
  rowHeights: (number | undefined)[];
  rows: (StyledCell | null)[][];
  totalRows: number;
  totalCols: number;
  truncated: boolean;
}

export interface StyledWorkbook {
  sheets: StyledSheet[];
  truncated: boolean;
}

interface SharedFormulaAnchor {
  formula: string;
  baseRow: number;
  baseCol: number;
}

interface PendingFormulaCell {
  key: string;
  formula: string;
  numFmtId: number;
  cell: StyledCell;
}

export function columnIndexToLetters(colIdx: number): string {
  let n = colIdx + 1;
  let out = '';
  while (n > 0) {
    const rem = (n - 1) % 26;
    out = String.fromCharCode(65 + rem) + out;
    n = Math.floor((n - 1) / 26);
  }
  return out;
}

export function parseCellRef(ref: string): { row: number; col: number } | null {
  const match = /^([A-Za-z]+)(\d+)$/.exec(ref.trim());
  if (!match) return null;
  let col = 0;
  const letters = match[1].toUpperCase();
  for (let i = 0; i < letters.length; i++) {
    col = col * 26 + (letters.charCodeAt(i) - 64);
  }
  const row = Number.parseInt(match[2], 10) - 1;
  if (!Number.isFinite(row) || row < 0 || col <= 0) return null;
  return { row, col: col - 1 };
}

interface ExtractedCell {
  value: string;
  runs?: StyledRichRun[];
  numeric: boolean;
  rawNumber?: number;
  formula?: string;
  hasFormula: boolean;
}

function resolveCellFormula(
  cellNode: XmlNode,
  row: number,
  col: number,
  sharedFormulas: Map<string, SharedFormulaAnchor>,
): { formula?: string; hasFormula: boolean } {
  const fNode = child(cellNode, 'f');
  if (!fNode) return { hasFormula: false };
  const rawText = textContent(fNode).trim();
  const fType = attr(fNode, 't');
  const si = attr(fNode, 'si');
  if (fType === 'shared' && si !== undefined) {
    if (rawText) {
      sharedFormulas.set(si, { formula: rawText, baseRow: row, baseCol: col });
      return { formula: rawText, hasFormula: true };
    }
    const anchor = sharedFormulas.get(si);
    if (anchor) {
      return {
        formula: shiftSharedFormula(anchor.formula, row - anchor.baseRow, col - anchor.baseCol),
        hasFormula: true,
      };
    }
  }
  return { formula: rawText || undefined, hasFormula: true };
}

function extractCellValue(
  cellNode: XmlNode,
  row: number,
  col: number,
  ctx: SheetParseContext,
  xf: ParsedCellXf | undefined,
  sharedFormulas: Map<string, SharedFormulaAnchor>,
): ExtractedCell {
  const t = attr(cellNode, 't') ?? 'n';
  const { formula, hasFormula } = resolveCellFormula(cellNode, row, col, sharedFormulas);
  const vNode = child(cellNode, 'v');
  const rawV = vNode ? textContent(vNode) : '';

  if (t === 's') {
    const idx = Number.parseInt(rawV, 10);
    const entry = ctx.sharedStrings[idx];
    return { value: entry?.text ?? '', runs: entry?.runs, numeric: false, formula, hasFormula };
  }
  if (t === 'inlineStr') {
    const entry = parseRichTextContainer(child(cellNode, 'is'), ctx.theme);
    return { value: entry.text, runs: entry.runs, numeric: false, formula, hasFormula };
  }
  if (t === 'b') {
    return { value: rawV === '1' ? 'TRUE' : 'FALSE', numeric: false, formula, hasFormula };
  }
  if (t === 'd') {
    return { value: rawV ? formatIsoExcelDate(rawV) : '', numeric: false, formula, hasFormula };
  }
  if (t === 'str' || t === 'e') {
    return { value: rawV, numeric: false, formula, hasFormula };
  }
  if (rawV === '') {
    return { value: '', numeric: false, formula, hasFormula };
  }
  const num = Number(rawV);
  if (!Number.isFinite(num)) {
    return { value: rawV, numeric: false, formula, hasFormula };
  }
  const value = formatExcelNumber(num, xf?.numFmtId ?? 0, ctx.styles.numFmts, ctx.date1904);
  return { value, numeric: true, rawNumber: num, formula, hasFormula };
}

function buildStyledCell(
  cellNode: XmlNode,
  row: number,
  col: number,
  ctx: SheetParseContext,
  sharedFormulas: Map<string, SharedFormulaAnchor>,
  fallbackValue?: string,
): { cell: StyledCell; rawNumber?: number; numFmtId: number; needsFormulaEval: boolean } {
  const sIdx = numAttr(cellNode, 's');
  const xf = sIdx !== undefined ? ctx.styles.xfs[sIdx] : undefined;
  const font = xf ? ctx.styles.fonts[xf.fontId] : undefined;
  const numFmtId = xf?.numFmtId ?? 0;
  const extracted = extractCellValue(cellNode, row, col, ctx, xf, sharedFormulas);

  let value = extracted.value;
  let numeric = extracted.numeric;
  let rawNumber = extracted.rawNumber;

  if (value === '' && extracted.hasFormula && fallbackValue !== undefined && fallbackValue !== '') {
    if (isPlainNumericString(fallbackValue)) {
      const fbNum = Number(fallbackValue);
      rawNumber = fbNum;
      numeric = true;
      value = numFmtId !== 0 ? formatExcelNumber(fbNum, numFmtId, ctx.styles.numFmts, ctx.date1904) : fallbackValue;
    } else {
      value = fallbackValue;
    }
  }

  const cell: StyledCell = {
    value,
    runs: extracted.runs,
    formula: extracted.formula,
    numeric,
    background: xf ? ctx.styles.fills[xf.fillId] : undefined,
    color: font?.color,
    fontFamily: font?.family,
    fontSizePt: font?.sizePt,
    bold: font?.bold || undefined,
    italic: font?.italic || undefined,
    underline: font?.underline || undefined,
    strike: font?.strike || undefined,
    alignH: xf?.alignH,
    alignV: xf?.alignV,
    wrapText: xf?.wrapText || undefined,
    indent: xf?.indent,
    borders: xf ? ctx.styles.borders[xf.borderId] : undefined,
  };

  return {
    cell,
    rawNumber,
    numFmtId,
    needsFormulaEval: value === '' && Boolean(extracted.formula),
  };
}

function parseMerges(sheetRoot: XmlNode): { startRow: number; startCol: number; endRow: number; endCol: number }[] {
  const merges: { startRow: number; startCol: number; endRow: number; endCol: number }[] = [];
  for (const mc of children(child(sheetRoot, 'mergeCells'), 'mergeCell')) {
    const ref = attr(mc, 'ref');
    if (!ref) continue;
    const [a, b] = ref.split(':');
    const start = a ? parseCellRef(a) : null;
    const end = b ? parseCellRef(b) : start;
    if (start && end) {
      merges.push({
        startRow: Math.min(start.row, end.row),
        startCol: Math.min(start.col, end.col),
        endRow: Math.max(start.row, end.row),
        endCol: Math.max(start.col, end.col),
      });
    }
  }
  return merges;
}

function estimateTextDisplayUnits(text: string): number {
  let units = 0;
  for (let i = 0; i < Math.min(text.length, 64); i++) {
    const code = text.charCodeAt(i);
    units += code > 0x2e80 ? 1.85 : 1;
  }
  return units;
}

function parseColumnWidths(
  sheetRoot: XmlNode,
  colCount: number,
  grid: (StyledCell | null)[][],
): number[] {
  const widths = new Array<number>(colCount).fill(96);
  const explicitCols = new Set<number>();

  for (const col of children(child(sheetRoot, 'cols'), 'col')) {
    const min = (numAttr(col, 'min') ?? 1) - 1;
    const max = (numAttr(col, 'max') ?? min + 1) - 1;
    const isHidden = attr(col, 'hidden') === '1' || attr(col, 'hidden') === 'true';
    const w = numAttr(col, 'width');
    if (!isHidden && (w === undefined || w <= 0)) continue;
    const px = isHidden ? 0 : Math.max(36, Math.min(420, Math.round(w! * 7.6 + 12)));
    for (let c = Math.max(0, min); c <= Math.min(colCount - 1, max); c++) {
      widths[c] = px;
      explicitCols.add(c);
    }
  }

  const scanRows = Math.min(grid.length, 120);
  for (let c = 0; c < colCount; c++) {
    if (explicitCols.has(c)) continue;
    let maxUnits = 0;
    for (let r = 0; r < scanRows; r++) {
      const cell = grid[r]?.[c];
      if (!cell || cell.hiddenByMerge || (cell.colSpan ?? 1) > 1 || !cell.value) continue;
      const firstLine = cell.value.split('\n')[0] ?? cell.value;
      maxUnits = Math.max(maxUnits, estimateTextDisplayUnits(firstLine));
    }
    if (maxUnits > 0) {
      widths[c] = Math.max(72, Math.min(320, Math.round(maxUnits * 7.6 + 20)));
    }
  }

  return widths;
}

function applyMerges(
  grid: (StyledCell | null)[][],
  merges: { startRow: number; startCol: number; endRow: number; endCol: number }[],
  rowCount: number,
  colCount: number,
) {
  for (const m of merges) {
    if (m.startRow >= rowCount || m.startCol >= colCount) continue;
    if (grid[m.startRow][m.startCol]?.hiddenByMerge) continue;
    const rEnd = Math.min(m.endRow, rowCount - 1);
    const cEnd = Math.min(m.endCol, colCount - 1);
    const existing = grid[m.startRow][m.startCol];
    const anchor: StyledCell = existing ? { ...existing } : { value: '', numeric: false };
    const rightBorder = grid[m.startRow][cEnd]?.borders?.right ?? grid[rEnd][cEnd]?.borders?.right;
    const bottomBorder = grid[rEnd][m.startCol]?.borders?.bottom ?? grid[rEnd][cEnd]?.borders?.bottom;
    if (rightBorder || bottomBorder) {
      anchor.borders = {
        ...anchor.borders,
        right: anchor.borders?.right ?? rightBorder,
        bottom: anchor.borders?.bottom ?? bottomBorder,
      };
    }
    anchor.rowSpan = rEnd - m.startRow + 1;
    anchor.colSpan = cEnd - m.startCol + 1;
    grid[m.startRow][m.startCol] = anchor;
    for (let r = m.startRow; r <= rEnd; r++) {
      for (let c = m.startCol; c <= cEnd; c++) {
        if (r === m.startRow && c === m.startCol) continue;
        grid[r][c] = { value: '', numeric: false, hiddenByMerge: true };
      }
    }
  }
}

interface SheetParseContext {
  sharedStrings: ParsedSharedString[];
  styles: ParsedStyles;
  theme: OoxmlTheme;
  date1904: boolean;
}

function resolvePendingFormulas(
  pending: PendingFormulaCell[],
  rawNumMap: Map<string, number>,
  ctx: SheetParseContext,
) {
  if (pending.length === 0) return;
  const byKey = new Map(pending.map((item) => [item.key, item]));
  const visiting = new Set<string>();

  const getNumeric = (r: number, c: number): number | undefined | null => {
    const key = `${r}:${c}`;
    if (rawNumMap.has(key)) return rawNumMap.get(key);
    const item = byKey.get(key);
    if (!item) return undefined;
    if (visiting.has(key)) return null;
    visiting.add(key);
    const val = evaluateSimpleFormula(item.formula, parseCellRef, getNumeric);
    visiting.delete(key);
    if (val !== null) rawNumMap.set(key, val);
    return val;
  };

  for (const item of pending) {
    const [rStr, cStr] = item.key.split(':');
    const val = getNumeric(Number(rStr), Number(cStr));
    if (val !== null && val !== undefined) {
      item.cell.value = formatExcelNumber(val, item.numFmtId, ctx.styles.numFmts, ctx.date1904);
      item.cell.numeric = true;
    }
  }
}

function parseWorksheet(
  name: string,
  hidden: boolean,
  sheetRoot: XmlNode,
  ctx: SheetParseContext,
  fallback?: UniversalSheetData,
): StyledSheet {
  const sheetPr = child(sheetRoot, 'sheetPr');
  const tabColor = resolveExcelColor(child(sheetPr, 'tabColor'), ctx.theme) ?? undefined;
  const view = child(child(sheetRoot, 'sheetViews'), 'sheetView');
  const showGridLines = attr(view, 'showGridLines') !== '0';
  const pane = child(view, 'pane');
  const isFrozen = attr(pane, 'state') === 'frozen' || attr(pane, 'state') === 'frozenSplit';
  const frozenRows = isFrozen ? Math.min(10, Math.round(numAttr(pane, 'ySplit') ?? 0)) : 0;
  const frozenCols = isFrozen ? Math.min(6, Math.round(numAttr(pane, 'xSplit') ?? 0)) : 0;

  const rowNodes = children(child(sheetRoot, 'sheetData'), 'row');
  const merges = parseMerges(sheetRoot);
  let maxRow = 0;
  let maxCol = 0;
  let truncated = false;
  const cellMap = new Map<string, StyledCell>();
  const rawNumMap = new Map<string, number>();
  const rowHeightMap = new Map<number, number>();
  const sharedFormulas = new Map<string, SharedFormulaAnchor>();
  const pendingFormulas: PendingFormulaCell[] = [];

  for (const rowNode of rowNodes) {
    const rIdx = (numAttr(rowNode, 'r') ?? maxRow + 1) - 1;
    if (rIdx < 0) continue;
    if (rIdx >= MAX_ROWS) {
      truncated = true;
      continue;
    }
    const ht = numAttr(rowNode, 'ht');
    if (ht !== undefined && ht > 0) {
      rowHeightMap.set(rIdx, Math.max(20, Math.min(260, Math.round(ht * 1.333))));
    }
    let nextCol = 0;
    for (const cNode of children(rowNode, 'c')) {
      const parsed = attr(cNode, 'r') ? parseCellRef(attr(cNode, 'r')!) : { row: rIdx, col: nextCol };
      if (!parsed) continue;
      nextCol = parsed.col + 1;
      if (parsed.col >= MAX_COLS) {
        truncated = true;
        continue;
      }
      const fbVal = fallback?.rows?.[parsed.row]?.[parsed.col];
      const built = buildStyledCell(cNode, parsed.row, parsed.col, ctx, sharedFormulas, fbVal);
      const cellKey = `${parsed.row}:${parsed.col}`;
      if (built.rawNumber !== undefined) rawNumMap.set(cellKey, built.rawNumber);
      if (built.needsFormulaEval && built.cell.formula) {
        pendingFormulas.push({ key: cellKey, formula: built.cell.formula, numFmtId: built.numFmtId, cell: built.cell });
      }
      const hasContent =
        built.cell.value !== '' ||
        Boolean(built.cell.formula) ||
        Boolean(built.cell.background) ||
        Boolean(built.cell.borders);
      if (hasContent) {
        maxRow = Math.max(maxRow, parsed.row + 1);
        maxCol = Math.max(maxCol, parsed.col + 1);
        cellMap.set(cellKey, built.cell);
      }
    }
  }

  resolvePendingFormulas(pendingFormulas, rawNumMap, ctx);

  for (const m of merges) {
    if (m.startRow < MAX_ROWS && m.startCol < MAX_COLS) {
      maxRow = Math.max(maxRow, Math.min(MAX_ROWS, m.endRow + 1));
      maxCol = Math.max(maxCol, Math.min(MAX_COLS, m.endCol + 1));
    }
  }

  const grid: (StyledCell | null)[][] = Array.from({ length: maxRow }, (_, r) =>
    Array.from({ length: maxCol }, (__, c) => cellMap.get(`${r}:${c}`) ?? null),
  );
  const rowHeights = Array.from({ length: maxRow }, (_, r) => rowHeightMap.get(r));
  applyMerges(grid, merges, maxRow, maxCol);

  return {
    name,
    hidden: hidden || undefined,
    tabColor,
    showGridLines,
    frozenRows: Math.min(frozenRows, maxRow),
    frozenCols: Math.min(frozenCols, maxCol),
    colWidths: parseColumnWidths(sheetRoot, maxCol, grid),
    rowHeights,
    rows: grid,
    totalRows: Math.max(maxRow, fallback?.totalRows ?? maxRow),
    totalCols: maxCol,
    truncated,
  };
}

async function resolveWorkbookTheme(archive: OoxmlArchive): Promise<OoxmlTheme> {
  const themeXml = await readEntryXml(archive, 'xl/theme/theme1.xml');
  return themeXml ? parseThemeXml(themeXml) : defaultTheme();
}

export async function parseStyledXlsx(
  data: ArrayBuffer | Uint8Array,
  fallbackSheets?: UniversalSheetData[],
): Promise<StyledWorkbook> {
  const archive = await openOoxmlArchive(data);
  const wbXml = await readEntryXml(archive, 'xl/workbook.xml');
  if (!wbXml) {
    throw new Error('不是有效的 .xlsx 工作簿（缺少 xl/workbook.xml）');
  }

  const [rels, theme, stylesXml, sharedStringsXml] = await Promise.all([
    readRelationships(archive, 'xl/workbook.xml'),
    resolveWorkbookTheme(archive),
    readEntryXml(archive, 'xl/styles.xml'),
    readEntryXml(archive, 'xl/sharedStrings.xml'),
  ]);

  const workbookPr = child(wbXml, 'workbookPr');
  const date1904 = attr(workbookPr, 'date1904') === '1' || attr(workbookPr, 'date1904') === 'true';
  const ctx: SheetParseContext = {
    sharedStrings: parseSharedStrings(sharedStringsXml, theme),
    styles: parseStyles(stylesXml, theme),
    theme,
    date1904,
  };

  const sheetDefs = children(child(wbXml, 'sheets'), 'sheet');
  const truncatedWorkbook = sheetDefs.length > MAX_SHEETS;
  const parsed: { sheet: StyledSheet; veryHidden: boolean }[] = [];

  for (let i = 0; i < Math.min(sheetDefs.length, MAX_SHEETS); i++) {
    const def = sheetDefs[i];
    const name = attr(def, 'name') ?? `Sheet ${i + 1}`;
    const state = (attr(def, 'state') ?? 'visible').toLowerCase();
    const veryHidden = state === 'veryhidden';
    const hidden = state === 'hidden' || veryHidden;
    const rId = attr(def, 'r:id') ?? attr(def, 'id');
    const rel = rId ? rels.get(rId) : undefined;
    if (rel?.external) continue;
    const targetPath = rel?.target || `xl/worksheets/sheet${i + 1}.xml`;
    const sheetXml = await readEntryXml(archive, targetPath);
    if (!sheetXml) continue;
    const fallback = fallbackSheets?.find((s) => s.name === name) ?? fallbackSheets?.[i];
    parsed.push({ sheet: parseWorksheet(name, hidden, sheetXml, ctx, fallback), veryHidden });
  }

  const hasVisibleOrNormal = parsed.some((item) => !item.veryHidden);
  const sheets = (hasVisibleOrNormal ? parsed.filter((item) => !item.veryHidden) : parsed).map((item) => item.sheet);

  return {
    sheets,
    truncated: truncatedWorkbook || sheets.some((s) => s.truncated),
  };
}
