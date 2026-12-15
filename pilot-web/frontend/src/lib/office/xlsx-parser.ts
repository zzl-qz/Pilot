import type { UniversalSheetData } from '../../types/api.js';
import {
  defaultTheme,
  parseThemeXml,
  resolveExcelColor,
  safeFontFamily,
  type OoxmlTheme,
} from './ooxml-color.js';
import { attr, child, children, numAttr, textContent, type XmlNode } from './ooxml-xml.js';
import {
  openOoxmlArchive,
  readEntryXml,
  readRelationships,
  type OoxmlArchive,
} from './ooxml-zip.js';

const MAX_SHEETS = 30;
const MAX_ROWS = 600;
const MAX_COLS = 60;

interface StyledBorders {
  top?: string;
  right?: string;
  bottom?: string;
  left?: string;
}

export interface StyledCell {
  value: string;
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

interface ParsedFont {
  family?: string;
  sizePt?: number;
  color?: string;
  bold?: boolean;
  italic?: boolean;
  underline?: boolean;
  strike?: boolean;
}

interface ParsedCellXf {
  numFmtId: number;
  fontId: number;
  fillId: number;
  borderId: number;
  alignH?: 'left' | 'center' | 'right' | 'justify';
  alignV?: 'top' | 'middle' | 'bottom';
  wrapText?: boolean;
  indent?: number;
}

interface ParsedStyles {
  numFmts: Map<number, string>;
  fonts: ParsedFont[];
  fills: (string | undefined)[];
  borders: (StyledBorders | undefined)[];
  xfs: ParsedCellXf[];
}

const BUILTIN_NUM_FMTS: Record<number, string> = {
  0: 'General', 1: '0', 2: '0.00', 3: '#,##0', 4: '#,##0.00', 9: '0%', 10: '0.00%', 11: '0.00E+00',
  14: 'yyyy-mm-dd', 15: 'dd-mmm-yy', 16: 'dd-mmm', 17: 'mmm-yy', 18: 'hh:mm', 19: 'hh:mm:ss',
  20: 'hh:mm', 21: 'hh:mm:ss', 22: 'yyyy-mm-dd hh:mm', 37: '#,##0;(#,##0)', 38: '#,##0;(#,##0)',
  39: '#,##0.00;(#,##0.00)', 40: '#,##0.00;(#,##0.00)', 44: '$#,##0.00', 45: 'mm:ss', 49: '@',
};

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

function parseSharedStrings(root: XmlNode | null): string[] {
  if (!root) return [];
  return children(root, 'si').map((si) => {
    const direct = child(si, 't');
    if (direct) return textContent(direct);
    return children(si, 'r')
      .map((run) => textContent(child(run, 't')))
      .join('');
  });
}

function parseBorderSide(sideNode: XmlNode | undefined, theme: OoxmlTheme): string | undefined {
  if (!sideNode) return undefined;
  const style = attr(sideNode, 'style');
  if (!style || style === 'none') return undefined;
  const color = resolveExcelColor(child(sideNode, 'color'), theme) ?? '#9ca3af';
  if (style === 'medium' || style === 'mediumDashed' || style === 'mediumDashDot') {
    const line = style === 'medium' ? 'solid' : 'dashed';
    return `2px ${line} ${color}`;
  }
  if (style === 'thick') return `3px solid ${color}`;
  if (style === 'double') return `3px double ${color}`;
  if (style === 'dotted' || style === 'hair') return `1px dotted ${color}`;
  if (style.includes('dash') || style.includes('Dash')) return `1px dashed ${color}`;
  return `1px solid ${color}`;
}

function parseStyles(stylesRoot: XmlNode | null, theme: OoxmlTheme): ParsedStyles {
  const numFmts = new Map<number, string>();
  const fonts: ParsedFont[] = [];
  const fills: (string | undefined)[] = [];
  const borders: (StyledBorders | undefined)[] = [];
  const xfs: ParsedCellXf[] = [];
  if (!stylesRoot) return { numFmts, fonts, fills, borders, xfs };

  for (const nf of children(child(stylesRoot, 'numFmts'), 'numFmt')) {
    const id = numAttr(nf, 'numFmtId');
    const code = attr(nf, 'formatCode');
    if (id !== undefined && code) numFmts.set(id, code);
  }

  for (const f of children(child(stylesRoot, 'fonts'), 'font')) {
    const name = attr(child(f, 'name'), 'val');
    const uNode = child(f, 'u');
    const uVal = attr(uNode, 'val');
    fonts.push({
      family: safeFontFamily(name, theme) || undefined,
      sizePt: numAttr(child(f, 'sz'), 'val'),
      color: resolveExcelColor(child(f, 'color'), theme) ?? undefined,
      bold: Boolean(child(f, 'b')) && attr(child(f, 'b'), 'val') !== '0',
      italic: Boolean(child(f, 'i')) && attr(child(f, 'i'), 'val') !== '0',
      underline: Boolean(uNode) && uVal !== 'none',
      strike: Boolean(child(f, 'strike')) && attr(child(f, 'strike'), 'val') !== '0',
    });
  }

  for (const fill of children(child(stylesRoot, 'fills'), 'fill')) {
    const pat = child(fill, 'patternFill');
    const patType = attr(pat, 'patternType');
    if (!pat || !patType || patType === 'none' || patType === 'gray125') {
      fills.push(undefined);
    } else {
      const fg = resolveExcelColor(child(pat, 'fgColor'), theme);
      const bg = resolveExcelColor(child(pat, 'bgColor'), theme);
      fills.push(fg ?? bg ?? undefined);
    }
  }

  for (const b of children(child(stylesRoot, 'borders'), 'border')) {
    const parsed: StyledBorders = {
      top: parseBorderSide(child(b, 'top'), theme),
      right: parseBorderSide(child(b, 'right'), theme),
      bottom: parseBorderSide(child(b, 'bottom'), theme),
      left: parseBorderSide(child(b, 'left'), theme),
    };
    borders.push(parsed.top || parsed.right || parsed.bottom || parsed.left ? parsed : undefined);
  }

  for (const xf of children(child(stylesRoot, 'cellXfs'), 'xf')) {
    const align = child(xf, 'alignment');
    xfs.push({
      numFmtId: numAttr(xf, 'numFmtId') ?? 0,
      fontId: numAttr(xf, 'fontId') ?? 0,
      fillId: numAttr(xf, 'fillId') ?? 0,
      borderId: numAttr(xf, 'borderId') ?? 0,
      alignH: mapAlignH(attr(align, 'horizontal')),
      alignV: mapAlignV(attr(align, 'vertical')),
      wrapText: attr(align, 'wrapText') === '1' || attr(align, 'wrapText') === 'true',
      indent: numAttr(align, 'indent'),
    });
  }

  return { numFmts, fonts, fills, borders, xfs };
}

function mapAlignH(raw: string | undefined): StyledCell['alignH'] {
  if (raw === 'center' || raw === 'centerContinuous') return 'center';
  if (raw === 'right') return 'right';
  if (raw === 'justify' || raw === 'distributed') return 'justify';
  if (raw === 'left') return 'left';
  return undefined;
}

function mapAlignV(raw: string | undefined): StyledCell['alignV'] {
  if (raw === 'top') return 'top';
  if (raw === 'center') return 'middle';
  if (raw === 'bottom') return 'bottom';
  return undefined;
}

function isDateFormat(fmtId: number, code: string): boolean {
  if ((fmtId >= 14 && fmtId <= 22) || (fmtId >= 45 && fmtId <= 47)) return true;
  const stripped = code.replace(/"[^"]*"|\[[^\]]*\]|\\./g, '').toLowerCase();
  return /[ymd]/.test(stripped) && !stripped.includes('#') && !stripped.includes('0.0');
}

function formatExcelDate(serial: number, date1904: boolean, code: string): string {
  const baseMs = date1904 ? Date.UTC(1904, 0, 1) : Date.UTC(1899, 11, 30);
  const dt = new Date(baseMs + Math.round(serial * 86400) * 1000);
  if (Number.isNaN(dt.getTime())) return String(serial);
  const pad = (n: number) => String(n).padStart(2, '0');
  const y = dt.getUTCFullYear();
  const m = pad(dt.getUTCMonth() + 1);
  const d = pad(dt.getUTCDate());
  const hh = pad(dt.getUTCHours());
  const mm = pad(dt.getUTCMinutes());
  const lower = code.toLowerCase();
  if (lower.includes('h') && !lower.includes('y') && !lower.includes('d')) {
    return `${hh}:${mm}`;
  }
  if (lower.includes('h')) return `${y}-${m}-${d} ${hh}:${mm}`;
  return `${y}-${m}-${d}`;
}

export function formatExcelNumber(
  num: number,
  fmtId: number,
  customFmts: Map<number, string>,
  date1904: boolean,
): string {
  const rawCode = customFmts.get(fmtId) ?? BUILTIN_NUM_FMTS[fmtId] ?? 'General';
  const section = rawCode.split(';')[0] ?? 'General';
  if (section === 'General' || section === '@') {
    return Number.isInteger(num) ? String(num) : String(Number(num.toPrecision(12)));
  }
  if (isDateFormat(fmtId, section)) {
    return formatExcelDate(num, date1904, section);
  }
  if (section.includes('%')) {
    const decimals = countFormatDecimals(section);
    return `${(num * 100).toFixed(decimals)}%`;
  }
  if (/e\+/i.test(section)) {
    return num.toExponential(Math.max(1, countFormatDecimals(section))).toUpperCase();
  }
  const currencyMatch = /([$¥€£])/.exec(section);
  const prefix = currencyMatch ? currencyMatch[1] : '';
  const decimals = countFormatDecimals(section);
  const useGrouping = section.includes(',');
  const formatted = num.toLocaleString('en-US', {
    useGrouping,
    minimumFractionDigits: decimals,
    maximumFractionDigits: decimals,
  });
  return prefix ? `${prefix}${formatted}` : formatted;
}

function countFormatDecimals(code: string): number {
  const clean = code.replace(/"[^"]*"|\[[^\]]*\]/g, '');
  const dot = clean.indexOf('.');
  if (dot < 0) return 0;
  let count = 0;
  for (let i = dot + 1; i < clean.length; i++) {
    if (clean[i] === '0' || clean[i] === '#') count += 1;
    else break;
  }
  return Math.min(count, 6);
}

function extractCellValue(
  cellNode: XmlNode,
  sharedStrings: string[],
  styles: ParsedStyles,
  xf: ParsedCellXf | undefined,
  date1904: boolean,
): { value: string; numeric: boolean; formula?: string } {
  const t = attr(cellNode, 't') ?? 'n';
  const fNode = child(cellNode, 'f');
  const formula = fNode ? textContent(fNode).trim() || undefined : undefined;
  const vNode = child(cellNode, 'v');
  const rawV = vNode ? textContent(vNode) : '';

  if (t === 's') {
    const idx = Number.parseInt(rawV, 10);
    return { value: sharedStrings[idx] ?? '', numeric: false, formula };
  }
  if (t === 'inlineStr') {
    const isNode = child(cellNode, 'is');
    const direct = child(isNode, 't');
    const val = direct
      ? textContent(direct)
      : children(isNode, 'r')
          .map((r) => textContent(child(r, 't')))
          .join('');
    return { value: val, numeric: false, formula };
  }
  if (t === 'b') {
    return { value: rawV === '1' ? 'TRUE' : 'FALSE', numeric: false, formula };
  }
  if (t === 'str' || t === 'e') {
    return { value: rawV, numeric: false, formula };
  }
  if (rawV === '') {
    return { value: '', numeric: false, formula };
  }
  const num = Number(rawV);
  if (!Number.isFinite(num)) {
    return { value: rawV, numeric: false, formula };
  }
  const value = formatExcelNumber(num, xf?.numFmtId ?? 0, styles.numFmts, date1904);
  return { value, numeric: true, formula };
}

function buildStyledCell(
  cellNode: XmlNode,
  sharedStrings: string[],
  styles: ParsedStyles,
  date1904: boolean,
  fallbackValue?: string,
): StyledCell {
  const sIdx = numAttr(cellNode, 's');
  const xf = sIdx !== undefined ? styles.xfs[sIdx] : undefined;
  const font = xf ? styles.fonts[xf.fontId] : undefined;
  const extracted = extractCellValue(cellNode, sharedStrings, styles, xf, date1904);
  const value = extracted.value === '' && extracted.formula && fallbackValue ? fallbackValue : extracted.value;

  return {
    value,
    formula: extracted.formula,
    numeric: extracted.numeric,
    background: xf ? styles.fills[xf.fillId] : undefined,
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
    borders: xf ? styles.borders[xf.borderId] : undefined,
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

function parseColumnWidths(sheetRoot: XmlNode, colCount: number): number[] {
  const widths = new Array<number>(colCount).fill(96);
  for (const col of children(child(sheetRoot, 'cols'), 'col')) {
    const min = (numAttr(col, 'min') ?? 1) - 1;
    const max = (numAttr(col, 'max') ?? min + 1) - 1;
    const w = numAttr(col, 'width');
    if (w === undefined || w <= 0) continue;
    const px = Math.max(36, Math.min(420, Math.round(w * 7.6 + 12)));
    for (let c = Math.max(0, min); c <= Math.min(colCount - 1, max); c++) {
      widths[c] = px;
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
    const rEnd = Math.min(m.endRow, rowCount - 1);
    const cEnd = Math.min(m.endCol, colCount - 1);
    const anchor = grid[m.startRow][m.startCol] ?? { value: '', numeric: false };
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
  sharedStrings: string[];
  styles: ParsedStyles;
  theme: OoxmlTheme;
  date1904: boolean;
}

function parseWorksheet(
  name: string,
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
  const rowHeightMap = new Map<number, number>();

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
      const cell = buildStyledCell(cNode, ctx.sharedStrings, ctx.styles, ctx.date1904, fbVal);
      const hasContent = cell.value !== '' || Boolean(cell.background) || Boolean(cell.borders);
      if (hasContent) {
        maxRow = Math.max(maxRow, parsed.row + 1);
        maxCol = Math.max(maxCol, parsed.col + 1);
        cellMap.set(`${parsed.row}:${parsed.col}`, cell);
      }
    }
  }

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
    tabColor,
    showGridLines,
    frozenRows,
    frozenCols,
    colWidths: parseColumnWidths(sheetRoot, maxCol),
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
    sharedStrings: parseSharedStrings(sharedStringsXml),
    styles: parseStyles(stylesXml, theme),
    theme,
    date1904,
  };

  const sheetDefs = children(child(wbXml, 'sheets'), 'sheet');
  const truncatedWorkbook = sheetDefs.length > MAX_SHEETS;
  const sheets: StyledSheet[] = [];

  for (let i = 0; i < Math.min(sheetDefs.length, MAX_SHEETS); i++) {
    const def = sheetDefs[i];
    const name = attr(def, 'name') ?? `Sheet ${i + 1}`;
    const rId = attr(def, 'r:id') ?? attr(def, 'id');
    const rel = rId ? rels.get(rId) : undefined;
    const targetPath = rel?.target || `xl/worksheets/sheet${i + 1}.xml`;
    const sheetXml = await readEntryXml(archive, targetPath);
    if (!sheetXml) continue;
    const fallback = fallbackSheets?.find((s) => s.name === name) ?? fallbackSheets?.[i];
    sheets.push(parseWorksheet(name, sheetXml, ctx, fallback));
  }

  return {
    sheets,
    truncated: truncatedWorkbook || sheets.some((s) => s.truncated),
  };
}
