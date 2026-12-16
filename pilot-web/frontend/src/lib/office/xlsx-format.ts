import { resolveExcelColor, safeFontFamily, type OoxmlTheme } from './ooxml-color.js';
import { attr, child, children, numAttr, textContent, type XmlNode } from './ooxml-xml.js';

export interface StyledBorders {
  top?: string;
  right?: string;
  bottom?: string;
  left?: string;
}

export interface StyledRichRun {
  text: string;
  color?: string;
  fontFamily?: string;
  fontSizePt?: number;
  bold?: boolean;
  italic?: boolean;
  underline?: boolean;
  strike?: boolean;
}

export interface ParsedSharedString {
  text: string;
  runs?: StyledRichRun[];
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

export interface ParsedCellXf {
  numFmtId: number;
  fontId: number;
  fillId: number;
  borderId: number;
  alignH?: 'left' | 'center' | 'right' | 'justify';
  alignV?: 'top' | 'middle' | 'bottom';
  wrapText?: boolean;
  indent?: number;
}

export interface ParsedStyles {
  numFmts: Map<number, string>;
  fonts: ParsedFont[];
  fills: (string | undefined)[];
  borders: (StyledBorders | undefined)[];
  xfs: ParsedCellXf[];
}

export function parseRichTextContainer(container: XmlNode | undefined, theme: OoxmlTheme): ParsedSharedString {
  if (!container) return { text: '' };
  const direct = child(container, 't');
  if (direct) return { text: textContent(direct) };
  const runNodes = children(container, 'r');
  if (runNodes.length === 0) return { text: '' };
  let fullText = '';
  let hasStyledRun = false;
  const runs: StyledRichRun[] = [];
  for (const runNode of runNodes) {
    const tNode = child(runNode, 't');
    const text = tNode ? textContent(tNode) : '';
    if (!text) continue;
    fullText += text;
    const rPr = child(runNode, 'rPr');
    if (!rPr) {
      runs.push({ text });
      continue;
    }
    const uNode = child(rPr, 'u');
    const bNode = child(rPr, 'b');
    const iNode = child(rPr, 'i');
    const sNode = child(rPr, 'strike');
    const styledRun: StyledRichRun = {
      text,
      fontFamily: safeFontFamily(attr(child(rPr, 'rFont'), 'val'), theme) || undefined,
      fontSizePt: numAttr(child(rPr, 'sz'), 'val'),
      color: resolveExcelColor(child(rPr, 'color'), theme) ?? undefined,
      bold: Boolean(bNode) && attr(bNode, 'val') !== '0' ? true : undefined,
      italic: Boolean(iNode) && attr(iNode, 'val') !== '0' ? true : undefined,
      underline: Boolean(uNode) && attr(uNode, 'val') !== 'none' ? true : undefined,
      strike: Boolean(sNode) && attr(sNode, 'val') !== '0' ? true : undefined,
    };
    if (styledRun.fontFamily || styledRun.fontSizePt || styledRun.color || styledRun.bold || styledRun.italic || styledRun.underline || styledRun.strike) {
      hasStyledRun = true;
    }
    runs.push(styledRun);
  }
  return hasStyledRun ? { text: fullText, runs } : { text: fullText };
}

export function parseSharedStrings(root: XmlNode | null, theme: OoxmlTheme): ParsedSharedString[] {
  return root ? children(root, 'si').map((si) => parseRichTextContainer(si, theme)) : [];
}

function parseBorderSide(sideNode: XmlNode | undefined, theme: OoxmlTheme): string | undefined {
  if (!sideNode) return undefined;
  const style = attr(sideNode, 'style');
  if (!style || style === 'none') return undefined;
  const color = resolveExcelColor(child(sideNode, 'color'), theme) ?? '#9ca3af';
  if (style === 'medium' || style === 'mediumDashed' || style === 'mediumDashDot') {
    return `2px ${style === 'medium' ? 'solid' : 'dashed'} ${color}`;
  }
  if (style === 'thick') return `3px solid ${color}`;
  if (style === 'double') return `3px double ${color}`;
  if (style === 'dotted' || style === 'hair') return `1px dotted ${color}`;
  if (style.includes('dash') || style.includes('Dash')) return `1px dashed ${color}`;
  return `1px solid ${color}`;
}

function mapAlignH(raw: string | undefined): ParsedCellXf['alignH'] {
  if (raw === 'center' || raw === 'centerContinuous') return 'center';
  if (raw === 'right') return 'right';
  if (raw === 'justify' || raw === 'distributed') return 'justify';
  if (raw === 'left') return 'left';
  return undefined;
}

function mapAlignV(raw: string | undefined): ParsedCellXf['alignV'] {
  if (raw === 'top') return 'top';
  if (raw === 'center') return 'middle';
  if (raw === 'bottom') return 'bottom';
  return undefined;
}

export function parseStyles(stylesRoot: XmlNode | null, theme: OoxmlTheme): ParsedStyles {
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
    const uNode = child(f, 'u');
    fonts.push({
      family: safeFontFamily(attr(child(f, 'name'), 'val'), theme) || undefined,
      sizePt: numAttr(child(f, 'sz'), 'val'),
      color: resolveExcelColor(child(f, 'color'), theme) ?? undefined,
      bold: Boolean(child(f, 'b')) && attr(child(f, 'b'), 'val') !== '0',
      italic: Boolean(child(f, 'i')) && attr(child(f, 'i'), 'val') !== '0',
      underline: Boolean(uNode) && attr(uNode, 'val') !== 'none',
      strike: Boolean(child(f, 'strike')) && attr(child(f, 'strike'), 'val') !== '0',
    });
  }
  for (const fill of children(child(stylesRoot, 'fills'), 'fill')) {
    const pat = child(fill, 'patternFill');
    const patType = attr(pat, 'patternType');
    if (!pat || !patType || patType === 'none' || patType === 'gray125') fills.push(undefined);
    else fills.push(resolveExcelColor(child(pat, 'fgColor'), theme) ?? resolveExcelColor(child(pat, 'bgColor'), theme) ?? undefined);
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

/**
 * Excel（OOXML SpreadsheetML）数字/日期格式化与轻量安全公式求值回退。
 *
 * <p>独立拆分以保持 {@code xlsx-parser.ts} 精简，无外部依赖，浏览器与 Node 单元测试行为完全一致。
 */
const BUILTIN_NUM_FMTS: Record<number, string> = {
  0: 'General', 1: '0', 2: '0.00', 3: '#,##0', 4: '#,##0.00',
  5: '$#,##0;($#,##0)', 6: '$#,##0;[Red]($#,##0)', 7: '$#,##0.00;($#,##0.00)', 8: '$#,##0.00;[Red]($#,##0.00)',
  9: '0%', 10: '0.00%', 11: '0.00E+00',
  14: 'yyyy-mm-dd', 15: 'dd-mmm-yy', 16: 'dd-mmm', 17: 'mmm-yy',
  18: 'h:mm AM/PM', 19: 'h:mm:ss AM/PM', 20: 'hh:mm', 21: 'hh:mm:ss', 22: 'yyyy-mm-dd hh:mm',
  27: 'yyyy"年"m"月"', 28: 'm"月"d"日"', 29: 'm"月"d"日"', 30: 'm/d/yy', 31: 'yyyy"年"m"月"d"日"',
  32: 'h"时"mm"分"', 33: 'h"时"mm"分"ss"秒"', 34: 'yyyy"年"m"月"', 35: 'm"月"d"日"', 36: 'yyyy"年"m"月"',
  37: '#,##0;(#,##0)', 38: '#,##0;[Red](#,##0)', 39: '#,##0.00;(#,##0.00)', 40: '#,##0.00;[Red](#,##0.00)',
  44: '$#,##0.00', 45: 'mm:ss', 46: '[h]:mm:ss', 47: 'mm:ss.0', 49: '@',
  55: 'h"时"mm"分"', 56: 'h"时"mm"分"ss"秒"', 57: 'yyyy"年"m"月"', 58: 'm"月"d"日"',
};

const MAX_FORMULA_RANGE_CELLS = 10_000;
const MAX_EXPR_DEPTH = 64;
const MAX_EXPR_TOKENS = 512;

function splitFormatSections(rawCode: string): string[] {
  const sections: string[] = [];
  let start = 0;
  let inQuote = false;
  for (let i = 0; i < rawCode.length; i++) {
    const ch = rawCode[i];
    if (ch === '\\') {
      i += 1;
      continue;
    }
    if (ch === '"') {
      inQuote = !inQuote;
      continue;
    }
    if (!inQuote && ch === ';') {
      sections.push(rawCode.slice(start, i));
      start = i + 1;
    }
  }
  sections.push(rawCode.slice(start));
  return sections;
}

function stripFormatLiterals(code: string): string {
  return code
    .replace(/"[^"]*"/g, '')
    .replace(/\[[^\]]*\]/g, '')
    .replace(/\\./g, '')
    .replace(/_./g, '')
    .replace(/\*./g, '');
}

function extractCurrencySymbol(section: string): string {
  const bracketMatch = /\[\$([^\]-]+)(?:-[^\]]*)?\]/.exec(section);
  if (bracketMatch && bracketMatch[1]) {
    return bracketMatch[1] === '￥' ? '¥' : bracketMatch[1];
  }
  const direct = /([$¥￥€£])/.exec(section);
  if (!direct) return '';
  return direct[1] === '￥' ? '¥' : direct[1];
}

function isDateFormat(fmtId: number, section: string): boolean {
  if (
    (fmtId >= 14 && fmtId <= 22) ||
    (fmtId >= 27 && fmtId <= 36) ||
    (fmtId >= 45 && fmtId <= 47) ||
    (fmtId >= 55 && fmtId <= 58)
  ) {
    return true;
  }
  if (/\[[hms]+\]/i.test(section)) return true;
  const stripped = stripFormatLiterals(section).toLowerCase();
  if (stripped.includes('#') || stripped.includes('0.0') || stripped.includes('%')) return false;
  if (/[ydhs]/.test(stripped)) return true;
  return /\bm+\b/.test(stripped);
}

function formatExcelDate(serial: number, date1904: boolean, section: string): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  const elapsedH = /\[h+\]/i.test(section);
  const elapsedM = /\[m+\]/i.test(section);
  const stripped = stripFormatLiterals(section).toLowerCase();
  const hasYear = stripped.includes('y');
  const hasDay = stripped.includes('d');
  const hasHour = stripped.includes('h') || elapsedH;
  const hasSec = stripped.includes('s');

  if (elapsedH || elapsedM) {
    const sign = serial < 0 ? '-' : '';
    const totalSec = Math.round(Math.abs(serial) * 86400);
    if (elapsedH) {
      const h = Math.floor(totalSec / 3600);
      const m = Math.floor((totalSec % 3600) / 60);
      const s = totalSec % 60;
      return hasSec ? `${sign}${h}:${pad(m)}:${pad(s)}` : `${sign}${h}:${pad(m)}`;
    }
    const m = Math.floor(totalSec / 60);
    const s = totalSec % 60;
    return `${sign}${m}:${pad(s)}`;
  }

  // Excel 1900 闰年历史缺陷：将不存在的 1900-02-29 记为序列号 60
  const adjustedSerial = !date1904 && serial >= 1 && serial < 60 ? serial + 1 : serial;
  const baseMs = date1904 ? Date.UTC(1904, 0, 1) : Date.UTC(1899, 11, 30);
  const dt = new Date(baseMs + Math.round(adjustedSerial * 86400) * 1000);
  if (Number.isNaN(dt.getTime())) return String(serial);

  const y = dt.getUTCFullYear();
  const m = pad(dt.getUTCMonth() + 1);
  const d = pad(dt.getUTCDate());
  const hh = pad(dt.getUTCHours());
  const mm = pad(dt.getUTCMinutes());
  const ss = pad(dt.getUTCSeconds());

  if (!hasYear && !hasDay && (hasHour || hasSec)) {
    if (!hasHour && hasSec) return `${mm}:${ss}`;
    return hasSec ? `${hh}:${mm}:${ss}` : `${hh}:${mm}`;
  }
  if (hasHour) {
    return hasSec ? `${y}-${m}-${d} ${hh}:${mm}:${ss}` : `${y}-${m}-${d} ${hh}:${mm}`;
  }
  return `${y}-${m}-${d}`;
}

export function formatIsoExcelDate(raw: string): string {
  const trimmed = raw.trim();
  const match = /^(\d{4}-\d{2}-\d{2})(?:[T ](\d{2}:\d{2})(?::(\d{2}))?)?/.exec(trimmed);
  if (!match) return trimmed;
  if (!match[2]) return match[1];
  return match[3] && match[3] !== '00' ? `${match[1]} ${match[2]}:${match[3]}` : `${match[1]} ${match[2]}`;
}

function countFormatDecimals(stripped: string): number {
  const dot = stripped.indexOf('.');
  if (dot < 0) return 0;
  let count = 0;
  for (let i = dot + 1; i < stripped.length; i++) {
    if (stripped[i] === '0' || stripped[i] === '#' || stripped[i] === '?') count += 1;
    else break;
  }
  return Math.min(count, 6);
}

function countTrailingScaleCommas(stripped: string): number {
  const match = /[0#?](,+)(?:[^0#?,]|$)/.exec(stripped);
  return match ? match[1].length : 0;
}

function extractZeroLiteral(section: string): string | null {
  const stripped = stripFormatLiterals(section);
  if (/[0#?]/.test(stripped)) return null;
  const quoted = /"([^"]*)"/.exec(section);
  if (quoted) return quoted[1].trim() || '-';
  const clean = section.replace(/\[[^\]]*\]|_./g, '').trim();
  return clean || '-';
}

export function formatExcelNumber(
  num: number,
  fmtId: number,
  customFmts: Map<number, string>,
  date1904: boolean,
): string {
  const rawCode = customFmts.get(fmtId) ?? BUILTIN_NUM_FMTS[fmtId] ?? 'General';
  const sections = splitFormatSections(rawCode);
  let section = sections[0] ?? 'General';
  let valueToFormat = num;
  let wrapParens = false;
  let explicitNegSection = false;

  if (num < 0 && sections.length >= 2 && sections[1].trim() !== '') {
    section = sections[1];
    valueToFormat = Math.abs(num);
    explicitNegSection = true;
    wrapParens = section.includes('(') && section.includes(')');
  } else if (num === 0 && sections.length >= 3 && sections[2].trim() !== '') {
    const literal = extractZeroLiteral(sections[2]);
    if (literal !== null) return literal;
    section = sections[2];
  }

  const trimmed = section.trim();
  if (trimmed === 'General' || trimmed === '@') {
    const normalized = Object.is(num, -0) ? 0 : num;
    return Number.isInteger(normalized) ? String(normalized) : String(Number(normalized.toPrecision(12)));
  }

  if (isDateFormat(fmtId, trimmed)) {
    return formatExcelDate(num, date1904, trimmed);
  }

  const stripped = stripFormatLiterals(trimmed);
  const decimals = countFormatDecimals(stripped);
  const useGrouping = /[0#?],[0#?]/.test(stripped);

  if (stripped.includes('%')) {
    const pct = valueToFormat * 100;
    const formatted = pct.toLocaleString('en-US', {
      useGrouping,
      minimumFractionDigits: decimals,
      maximumFractionDigits: decimals,
    });
    const out = `${formatted}%`;
    return wrapParens ? `(${out})` : out;
  }

  if (/e[+-]/i.test(stripped)) {
    const out = valueToFormat.toExponential(decimals).toUpperCase();
    return wrapParens ? `(${out})` : out;
  }

  const scaleCommas = countTrailingScaleCommas(stripped);
  const scaled = scaleCommas > 0 ? valueToFormat / 1000 ** scaleCommas : valueToFormat;
  const currency = extractCurrencySymbol(trimmed);
  const isNeg = !explicitNegSection && scaled < 0;
  const absScaled = Math.abs(scaled);
  const formatted = absScaled.toLocaleString('en-US', {
    useGrouping,
    minimumFractionDigits: decimals,
    maximumFractionDigits: decimals,
  });

  if (wrapParens) {
    return currency ? `(${currency}${formatted})` : `(${formatted})`;
  }
  const sign = isNeg || (explicitNegSection && stripped.startsWith('-')) ? '-' : '';
  return currency ? `${sign}${currency}${formatted}` : `${sign}${formatted}`;
}

export function isPlainNumericString(raw: string): boolean {
  return /^-?\d+(?:\.\d+)?(?:e[+-]?\d+)?$/i.test(raw.trim());
}

/** 调整共享公式中的相对单元格引用（跳过字符串字面量、函数名与工作表名，保留带 $ 的绝对引用）。 */
export function shiftSharedFormula(formula: string, rowDelta: number, colDelta: number): string {
  if (rowDelta === 0 && colDelta === 0) return formula;
  return formula.replace(
    /"[^"]*"|(?<![A-Za-z0-9_])(\$?)([A-Z]{1,3})(\$?)(\d+)(?![A-Za-z0-9_(!])/g,
    (full, colAbs: string | undefined, colLetters: string | undefined, rowAbs: string | undefined, rowDigits: string | undefined) => {
      if (full.startsWith('"') || !colLetters || !rowDigits) return full;
      let col = 0;
      for (let i = 0; i < colLetters.length; i++) col = col * 26 + (colLetters.charCodeAt(i) - 64);
      const nextCol = colAbs ? col : col + colDelta;
      const nextRow = rowAbs ? Number.parseInt(rowDigits, 10) : Number.parseInt(rowDigits, 10) + rowDelta;
      if (nextCol <= 0 || nextRow <= 0) return full;
      let n = nextCol;
      let letters = '';
      while (n > 0) {
        const rem = (n - 1) % 26;
        letters = String.fromCharCode(65 + rem) + letters;
        n = Math.floor((n - 1) / 26);
      }
      return `${colAbs ?? ''}${letters}${rowAbs ?? ''}${nextRow}`;
    },
  );
}

type CellRefParser = (ref: string) => { row: number; col: number } | null;
/** 返回值语义：number=有效数值，undefined=空单元格或文本，null=循环引用或不可求值错误。 */
type CellNumLookup = (row: number, col: number) => number | undefined | null;

function collectArgValues(rawArgs: string, parseRef: CellRefParser, getNum: CellNumLookup): number[] | null {
  const nums: number[] = [];
  let scanned = 0;
  for (const part of rawArgs.split(',')) {
    const token = part.trim().replace(/\$/g, '');
    if (!token) continue;
    if (token.includes(':')) {
      const [a, b] = token.split(':');
      const start = a ? parseRef(a) : null;
      const end = b ? parseRef(b) : null;
      if (!start || !end) return null;
      const r0 = Math.min(start.row, end.row);
      const r1 = Math.max(start.row, end.row);
      const c0 = Math.min(start.col, end.col);
      const c1 = Math.max(start.col, end.col);
      scanned += (r1 - r0 + 1) * (c1 - c0 + 1);
      if (scanned > MAX_FORMULA_RANGE_CELLS) return null;
      for (let r = r0; r <= r1; r++) {
        for (let c = c0; c <= c1; c++) {
          const v = getNum(r, c);
          if (v === null) return null;
          if (v !== undefined) nums.push(v);
        }
      }
      continue;
    }
    scanned += 1;
    if (scanned > MAX_FORMULA_RANGE_CELLS) return null;
    if (isPlainNumericString(token)) {
      nums.push(Number(token));
      continue;
    }
    const ref = parseRef(token);
    if (!ref) return null;
    const v = getNum(ref.row, ref.col);
    if (v === null) return null;
    if (v !== undefined) nums.push(v);
  }
  return nums;
}

function evalArithmeticExpr(expr: string, parseRef: CellRefParser, getNum: CellNumLookup): number | null {
  const tokens: string[] = [];
  const tokenRe = /\s*(\d+(?:\.\d+)?|\$?[A-Za-z]{1,3}\$?\d+|[+\-*/()])/g;
  let matchedLen = 0;
  let m: RegExpExecArray | null;
  while ((m = tokenRe.exec(expr)) !== null) {
    if (m.index !== matchedLen || tokens.length >= MAX_EXPR_TOKENS) return null;
    matchedLen = tokenRe.lastIndex;
    tokens.push(m[1]);
  }
  if (matchedLen !== expr.trimEnd().length || tokens.length === 0) return null;

  let idx = 0;
  const parseExpr = (depth: number): number | null => {
    if (depth > MAX_EXPR_DEPTH) return null;
    let left = parseTerm(depth);
    if (left === null) return null;
    while (idx < tokens.length && (tokens[idx] === '+' || tokens[idx] === '-')) {
      const op = tokens[idx++];
      const right = parseTerm(depth);
      if (right === null) return null;
      left = op === '+' ? left + right : left - right;
    }
    return left;
  };
  const parseTerm = (depth: number): number | null => {
    let left = parseUnary(depth);
    if (left === null) return null;
    while (idx < tokens.length && (tokens[idx] === '*' || tokens[idx] === '/')) {
      const op = tokens[idx++];
      const right = parseUnary(depth);
      if (right === null) return null;
      if (op === '/' && right === 0) return null;
      left = op === '*' ? left * right : left / right;
    }
    return left;
  };
  const parseUnary = (depth: number): number | null => {
    if (depth > MAX_EXPR_DEPTH) return null;
    if (tokens[idx] === '+') {
      idx += 1;
      return parseUnary(depth + 1);
    }
    if (tokens[idx] === '-') {
      idx += 1;
      const val = parseUnary(depth + 1);
      return val === null ? null : -val;
    }
    return parsePrimary(depth);
  };
  const parsePrimary = (depth: number): number | null => {
    const tok = tokens[idx];
    if (!tok) return null;
    if (tok === '(') {
      idx += 1;
      const inner = parseExpr(depth + 1);
      if (inner === null || tokens[idx] !== ')') return null;
      idx += 1;
      return inner;
    }
    idx += 1;
    if (isPlainNumericString(tok)) return Number(tok);
    const ref = parseRef(tok.replace(/\$/g, ''));
    if (!ref) return null;
    const looked = getNum(ref.row, ref.col);
    if (looked === null) return null;
    return looked ?? 0;
  };

  const result = parseExpr(0);
  if (result === null || idx !== tokens.length || !Number.isFinite(result)) return null;
  return result;
}

/** 轻量公式求值回退（仅当 XML 缺缓存值且后端无回退值时生效；支持聚合函数与四则运算）。 */
export function evaluateSimpleFormula(
  rawFormula: string,
  parseRef: CellRefParser,
  getNum: CellNumLookup,
): number | null {
  const clean = rawFormula.trim().replace(/^=/, '');
  if (!clean) return null;
  const fnMatch = /^(SUM|AVERAGE|AVG|MIN|MAX|COUNT)\s*\(([^()]+)\)$/i.exec(clean);
  if (fnMatch) {
    const fn = fnMatch[1].toUpperCase();
    const values = collectArgValues(fnMatch[2], parseRef, getNum);
    if (!values) return null;
    if (fn === 'COUNT') return values.length;
    if (values.length === 0) return 0;
    if (fn === 'SUM') return values.reduce((acc, v) => acc + v, 0);
    if (fn === 'AVERAGE' || fn === 'AVG') return values.reduce((acc, v) => acc + v, 0) / values.length;
    let best = values[0];
    for (let i = 1; i < values.length; i++) {
      if (fn === 'MIN' ? values[i] < best : values[i] > best) best = values[i];
    }
    return best;
  }
  return evalArithmeticExpr(clean, parseRef, getNum);
}
