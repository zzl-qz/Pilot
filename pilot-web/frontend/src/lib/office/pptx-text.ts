import { resolveDrawingColor, safeFontFamily, type OoxmlTheme } from './ooxml-color.js';
import { attr, child, children, numAttr, textContent, type XmlNode } from './ooxml-xml.js';

export const EMU_PER_PT = 12700;

export interface SlideBox {
  x: number;
  y: number;
  w: number;
  h: number;
  rotation?: number;
  flipH?: boolean;
  flipV?: boolean;
}

interface SlideRun {
  text: string;
  bold?: boolean;
  italic?: boolean;
  underline?: boolean;
  strike?: boolean;
  fontSizePt?: number;
  fontFamily?: string;
  color?: string;
}

export interface SlideParagraph {
  align: 'left' | 'center' | 'right' | 'justify';
  level: number;
  bullet?: string;
  spaceBeforePt?: number;
  spaceAfterPt?: number;
  runs: SlideRun[];
}

export interface PlaceholderDefault {
  box?: SlideBox;
  fontSizePt?: number;
  bold?: boolean;
  color?: string;
  align?: SlideParagraph['align'];
}

interface TextStyleCtx {
  theme: OoxmlTheme;
  colorMap: Record<string, string>;
}

export function emuToPt(val: number | undefined): number {
  return val !== undefined ? val / EMU_PER_PT : 0;
}

export function parseSlideBox(xfrm: XmlNode | undefined): SlideBox | null {
  if (!xfrm) return null;
  const off = child(xfrm, 'off');
  const ext = child(xfrm, 'ext');
  if (!off || !ext) return null;
  const rotRaw = numAttr(xfrm, 'rot');
  return {
    x: emuToPt(numAttr(off, 'x')),
    y: emuToPt(numAttr(off, 'y')),
    w: Math.max(1, emuToPt(numAttr(ext, 'cx'))),
    h: Math.max(1, emuToPt(numAttr(ext, 'cy'))),
    rotation: rotRaw ? rotRaw / 60000 : undefined,
    flipH: attr(xfrm, 'flipH') === '1',
    flipV: attr(xfrm, 'flipV') === '1',
  };
}

export function mapParaAlign(raw: string | undefined): SlideParagraph['align'] {
  if (raw === 'ctr') return 'center';
  if (raw === 'r') return 'right';
  if (raw === 'just' || raw === 'dist') return 'justify';
  return 'left';
}

export function mapVerticalAnchor(raw: string | undefined): 'top' | 'middle' | 'bottom' {
  if (raw === 'ctr') return 'middle';
  if (raw === 'b') return 'bottom';
  return 'top';
}

export function placeholderKey(spNode: XmlNode): string | null {
  const ph = child(child(child(spNode, 'nvSpPr'), 'nvPr'), 'ph');
  if (!ph) return null;
  const type = attr(ph, 'type') ?? 'body';
  const idx = attr(ph, 'idx');
  return idx ? `${type}:${idx}` : type;
}

export function lookupPlaceholder(
  spNode: XmlNode,
  placeholders: Map<string, PlaceholderDefault>,
): PlaceholderDefault | undefined {
  const ph = child(child(child(spNode, 'nvSpPr'), 'nvPr'), 'ph');
  if (!ph) return undefined;
  const type = attr(ph, 'type');
  const idx = attr(ph, 'idx');
  if (type && idx) {
    const exact = placeholders.get(`${type}:${idx}`);
    if (exact) return exact;
  }
  if (idx) {
    const byIdx = placeholders.get(`idx:${idx}`);
    if (byIdx) return byIdx;
  }
  if (type) {
    const byType = placeholders.get(type);
    if (byType) return byType;
  }
  return placeholders.get('body');
}

function defaultPlaceholderSize(typeOnly: string): number {
  if (typeOnly === 'ctrTitle' || typeOnly === 'title') return 32;
  if (typeOnly === 'subTitle') return 18;
  return 16;
}

function extractLevelStyle(
  levelNode: XmlNode | undefined,
  ctx: TextStyleCtx,
): Omit<PlaceholderDefault, 'box'> {
  if (!levelNode) return {};
  const defRPr = child(levelNode, 'defRPr');
  const szRaw = numAttr(defRPr, 'sz');
  const bRaw = attr(defRPr, 'b');
  return {
    fontSizePt: szRaw ? szRaw / 100 : undefined,
    bold: bRaw !== undefined ? bRaw === '1' || bRaw === 'true' : undefined,
    color: resolveDrawingColor(child(defRPr, 'solidFill'), ctx.theme, ctx.colorMap) ?? undefined,
    align: attr(levelNode, 'algn') ? mapParaAlign(attr(levelNode, 'algn')) : undefined,
  };
}

/** 从母版 <p:txStyles>（titleStyle/bodyStyle/otherStyle）提取默认标题与正文排版样式。 */
export function collectMasterTextStyles(
  masterXml: XmlNode | null | undefined,
  ctx: TextStyleCtx,
  target: Map<string, PlaceholderDefault>,
) {
  const txStyles = child(masterXml, 'txStyles');
  if (!txStyles) return;
  const mapping: [string, string[]][] = [
    ['titleStyle', ['title', 'ctrTitle']],
    ['bodyStyle', ['body', 'subTitle', 'obj']],
    ['otherStyle', ['other']],
  ];
  for (const [styleTag, keys] of mapping) {
    const styleNode = child(txStyles, styleTag);
    const lvl1 = child(styleNode, 'lvl1pPr');
    const extracted = extractLevelStyle(lvl1, ctx);
    for (const key of keys) {
      const existing = target.get(key);
      target.set(key, {
        box: existing?.box,
        fontSizePt: extracted.fontSizePt ?? existing?.fontSizePt ?? defaultPlaceholderSize(key),
        bold: extracted.bold ?? existing?.bold ?? (key === 'title' || key === 'ctrTitle' ? true : undefined),
        color: extracted.color ?? existing?.color,
        align: extracted.align ?? existing?.align,
      });
    }
  }
}

export function collectPlaceholders(
  spTree: XmlNode | undefined,
  ctx: TextStyleCtx,
  target: Map<string, PlaceholderDefault>,
) {
  if (!spTree) return;
  for (const sp of children(spTree, 'sp')) {
    const key = placeholderKey(sp);
    if (!key) continue;
    const ph = child(child(child(sp, 'nvSpPr'), 'nvPr'), 'ph');
    const idx = attr(ph, 'idx');
    const typeOnly = key.split(':')[0];
    const box = parseSlideBox(child(child(sp, 'spPr'), 'xfrm')) ?? undefined;
    const txBody = child(sp, 'txBody');
    const lstStyle = extractLevelStyle(child(child(txBody, 'lstStyle'), 'lvl1pPr'), ctx);
    const paraStyle = extractLevelStyle(child(child(txBody, 'p'), 'pPr'), ctx);
    const existing =
      target.get(key) ?? (idx ? target.get(`idx:${idx}`) : undefined) ?? target.get(typeOnly);

    const entry: PlaceholderDefault = {
      box: box ?? existing?.box,
      fontSizePt: paraStyle.fontSizePt ?? lstStyle.fontSizePt ?? existing?.fontSizePt ?? defaultPlaceholderSize(typeOnly),
      bold:
        paraStyle.bold ??
        lstStyle.bold ??
        existing?.bold ??
        (typeOnly === 'title' || typeOnly === 'ctrTitle' ? true : undefined),
      color: paraStyle.color ?? lstStyle.color ?? existing?.color,
      align: paraStyle.align ?? lstStyle.align ?? existing?.align,
    };
    target.set(key, entry);
    if (idx) target.set(`idx:${idx}`, entry);
    if (!target.has(typeOnly) || box) target.set(typeOnly, { ...target.get(typeOnly), ...entry });
  }
}

function defaultThemeTextColor(ctx: TextStyleCtx): string | undefined {
  const mapped = ctx.colorMap.tx1 ?? 'tx1';
  return ctx.theme.colors[mapped] ?? ctx.theme.colors.tx1 ?? ctx.theme.colors.dk1;
}

function resolveRunStyle(
  rPr: XmlNode | undefined,
  defRPr: XmlNode | undefined,
  lvlDefRPr: XmlNode | undefined,
  placeholder: PlaceholderDefault | undefined,
  ctx: TextStyleCtx,
): Omit<SlideRun, 'text'> {
  const szRaw = numAttr(rPr, 'sz') ?? numAttr(defRPr, 'sz') ?? numAttr(lvlDefRPr, 'sz');
  const fontSizePt = szRaw ? szRaw / 100 : placeholder?.fontSizePt ?? 14;
  const bAttr = attr(rPr, 'b') ?? attr(defRPr, 'b') ?? attr(lvlDefRPr, 'b');
  const bold = bAttr !== undefined ? bAttr === '1' || bAttr === 'true' : placeholder?.bold;
  const iAttr = attr(rPr, 'i') ?? attr(defRPr, 'i') ?? attr(lvlDefRPr, 'i');
  const italic = iAttr === '1' || iAttr === 'true';
  const uAttr = attr(rPr, 'u') ?? attr(defRPr, 'u') ?? attr(lvlDefRPr, 'u');
  const underline = Boolean(uAttr && uAttr !== 'none');
  const sAttr = attr(rPr, 'strike') ?? attr(defRPr, 'strike') ?? attr(lvlDefRPr, 'strike');
  const strike = Boolean(sAttr && sAttr !== 'noStrike');

  const fillColor =
    resolveDrawingColor(child(rPr, 'solidFill'), ctx.theme, ctx.colorMap) ??
    resolveDrawingColor(child(defRPr, 'solidFill'), ctx.theme, ctx.colorMap) ??
    resolveDrawingColor(child(lvlDefRPr, 'solidFill'), ctx.theme, ctx.colorMap) ??
    placeholder?.color ??
    defaultThemeTextColor(ctx);

  const typeface =
    attr(child(rPr, 'ea'), 'typeface') ??
    attr(child(rPr, 'latin'), 'typeface') ??
    attr(child(defRPr, 'latin'), 'typeface') ??
    attr(child(lvlDefRPr, 'latin'), 'typeface');
  const fontFamily = safeFontFamily(typeface, ctx.theme) || undefined;

  return {
    bold: bold || undefined,
    italic: italic || undefined,
    underline: underline || undefined,
    strike: strike || undefined,
    fontSizePt,
    fontFamily,
    color: fillColor,
  };
}

export function parseTextBody(
  txBody: XmlNode | undefined,
  placeholder: PlaceholderDefault | undefined,
  ctx: TextStyleCtx,
): SlideParagraph[] {
  if (!txBody) return [];
  const lstStyle = child(txBody, 'lstStyle');
  const paragraphs: SlideParagraph[] = [];
  let autoNumIndex = 0;

  for (const p of children(txBody, 'p')) {
    const pPr = child(p, 'pPr');
    const level = Math.min(5, numAttr(pPr, 'lvl') ?? 0);
    const lvlPPr = child(lstStyle, `lvl${level + 1}pPr`);
    const defRPr = child(pPr, 'defRPr');
    const lvlDefRPr = child(lvlPPr, 'defRPr');
    const algnRaw = attr(pPr, 'algn') ?? attr(lvlPPr, 'algn');
    const align = algnRaw ? mapParaAlign(algnRaw) : placeholder?.align ?? 'left';

    let bullet: string | undefined;
    if (!child(pPr, 'buNone')) {
      const buChar = attr(child(pPr, 'buChar'), 'char') ?? attr(child(lvlPPr, 'buChar'), 'char');
      const buAuto = child(pPr, 'buAutoNum') ?? child(lvlPPr, 'buAutoNum');
      if (buChar) {
        bullet = buChar;
      } else if (buAuto) {
        autoNumIndex += 1;
        bullet = `${autoNumIndex}.`;
      }
    }

    const spcBef = numAttr(child(child(pPr, 'spcBef'), 'spcPts'), 'val');
    const spcAft = numAttr(child(child(pPr, 'spcAft'), 'spcPts'), 'val');
    const runs: SlideRun[] = [];

    for (const item of children(p)) {
      if (item.local === 'r' || item.local === 'fld') {
        const text = textContent(child(item, 't'));
        if (!text) continue;
        runs.push({ text, ...resolveRunStyle(child(item, 'rPr'), defRPr, lvlDefRPr, placeholder, ctx) });
      } else if (item.local === 'br') {
        runs.push({ text: '\n' });
      }
    }

    if (runs.length > 0 || paragraphs.length > 0) {
      paragraphs.push({
        align,
        level,
        bullet,
        spaceBeforePt: spcBef ? spcBef / 100 : undefined,
        spaceAfterPt: spcAft ? spcAft / 100 : undefined,
        runs,
      });
    }
  }
  return paragraphs;
}

/** 根据幻灯片逻辑宽高生成常见画幅比例标签（16:9 / 4:3 / 16:10 / 自定义尺寸）。 */
export function formatSlideAspectLabel(widthPt: number, heightPt: number): string {
  if (widthPt <= 0 || heightPt <= 0) return '自定义';
  const ratio = widthPt / heightPt;
  if (Math.abs(ratio - 16 / 9) < 0.04) return '16:9';
  if (Math.abs(ratio - 4 / 3) < 0.04) return '4:3';
  if (Math.abs(ratio - 16 / 10) < 0.04) return '16:10';
  if (Math.abs(ratio - 9 / 16) < 0.04) return '9:16';
  return `${Math.round(widthPt)}×${Math.round(heightPt)}`;
}

/** 判定 PPTX 键盘翻页快捷键意图，严格避让输入框、IME 组合态、修饰键与模态弹窗。 */
export function resolvePptxKeyAction(opts: {
  key: string;
  defaultPrevented?: boolean;
  isComposing?: boolean;
  keyCode?: number;
  ctrlKey?: boolean;
  metaKey?: boolean;
  altKey?: boolean;
  targetEditable?: boolean;
  modalBlocking?: boolean;
  fullscreen: boolean;
  focusInsideViewer: boolean;
}): 'prev' | 'next' | 'first' | 'last' | 'exit-fullscreen' | null {
  if (opts.defaultPrevented || opts.isComposing || opts.keyCode === 229) return null;
  if (opts.ctrlKey || opts.metaKey || opts.altKey) return null;
  if (opts.targetEditable) return null;
  if (opts.key === 'Escape' && opts.fullscreen) return 'exit-fullscreen';
  if (!opts.fullscreen && (opts.modalBlocking || !opts.focusInsideViewer)) return null;
  if (opts.key === 'ArrowRight' || opts.key === 'PageDown') return 'next';
  if (opts.key === ' ' && opts.fullscreen) return 'next';
  if (opts.key === 'ArrowLeft' || opts.key === 'PageUp') return 'prev';
  if (opts.key === 'Home') return 'first';
  if (opts.key === 'End') return 'last';
  return null;
}
