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

function defaultPlaceholderSize(typeOnly: string): number {
  if (typeOnly === 'ctrTitle' || typeOnly === 'title') return 32;
  if (typeOnly === 'subTitle') return 18;
  return 16;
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
    const box = parseSlideBox(child(child(sp, 'spPr'), 'xfrm')) ?? undefined;
    const pPr = child(child(child(sp, 'txBody'), 'p'), 'pPr');
    const defRPr = child(pPr, 'defRPr');
    const szRaw = numAttr(defRPr, 'sz');
    const typeOnly = key.split(':')[0];
    const existing = target.get(key) ?? target.get(typeOnly);
    const entry: PlaceholderDefault = {
      box: box ?? existing?.box,
      fontSizePt: szRaw ? szRaw / 100 : existing?.fontSizePt ?? defaultPlaceholderSize(typeOnly),
      bold: attr(defRPr, 'b') === '1' || typeOnly === 'title' || typeOnly === 'ctrTitle' || existing?.bold,
      color: resolveDrawingColor(child(defRPr, 'solidFill'), ctx.theme, ctx.colorMap) ?? existing?.color,
      align: attr(pPr, 'algn') ? mapParaAlign(attr(pPr, 'algn')) : existing?.align,
    };
    target.set(key, entry);
    if (!target.has(typeOnly)) target.set(typeOnly, entry);
  }
}

function resolveRunStyle(
  rPr: XmlNode | undefined,
  defRPr: XmlNode | undefined,
  placeholder: PlaceholderDefault | undefined,
  ctx: TextStyleCtx,
): Omit<SlideRun, 'text'> {
  const szRaw = numAttr(rPr, 'sz') ?? numAttr(defRPr, 'sz');
  const fontSizePt = szRaw ? szRaw / 100 : placeholder?.fontSizePt ?? 14;
  const bAttr = attr(rPr, 'b') ?? attr(defRPr, 'b');
  const bold = bAttr !== undefined ? bAttr === '1' || bAttr === 'true' : placeholder?.bold;
  const iAttr = attr(rPr, 'i') ?? attr(defRPr, 'i');
  const italic = iAttr === '1' || iAttr === 'true';
  const uAttr = attr(rPr, 'u') ?? attr(defRPr, 'u');
  const underline = Boolean(uAttr && uAttr !== 'none');
  const sAttr = attr(rPr, 'strike') ?? attr(defRPr, 'strike');
  const strike = Boolean(sAttr && sAttr !== 'noStrike');

  const fillColor =
    resolveDrawingColor(child(rPr, 'solidFill'), ctx.theme, ctx.colorMap) ??
    resolveDrawingColor(child(defRPr, 'solidFill'), ctx.theme, ctx.colorMap) ??
    placeholder?.color;

  const typeface =
    attr(child(rPr, 'ea'), 'typeface') ??
    attr(child(rPr, 'latin'), 'typeface') ??
    attr(child(defRPr, 'latin'), 'typeface');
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
  const paragraphs: SlideParagraph[] = [];
  let autoNumIndex = 0;

  for (const p of children(txBody, 'p')) {
    const pPr = child(p, 'pPr');
    const defRPr = child(pPr, 'defRPr');
    const level = Math.min(5, numAttr(pPr, 'lvl') ?? 0);
    const align = attr(pPr, 'algn') ? mapParaAlign(attr(pPr, 'algn')) : placeholder?.align ?? 'left';

    let bullet: string | undefined;
    if (!child(pPr, 'buNone')) {
      const buChar = attr(child(pPr, 'buChar'), 'char');
      const buAuto = child(pPr, 'buAutoNum');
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
        runs.push({ text, ...resolveRunStyle(child(item, 'rPr'), defRPr, placeholder, ctx) });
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
