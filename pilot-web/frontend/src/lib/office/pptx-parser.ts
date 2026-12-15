import { defaultTheme, parseThemeXml, resolveDrawingColor, type OoxmlTheme } from './ooxml-color.js';
import { attr, child, children, findDescendants, numAttr, textContent, type XmlNode } from './ooxml-xml.js';
import {
  openOoxmlArchive,
  readEntryXml,
  readMediaDataUrl,
  readRelationships,
  type OoxmlArchive,
  type OoxmlRelationship,
} from './ooxml-zip.js';
import {
  collectPlaceholders,
  emuToPt,
  mapVerticalAnchor,
  parseSlideBox,
  parseTextBody,
  placeholderKey,
  type PlaceholderDefault,
  type SlideBox,
  type SlideParagraph,
} from './pptx-text.js';

export type { SlideBox, SlideParagraph } from './pptx-text.js';

const MAX_SLIDES = 120;
const DEFAULT_SLIDE_W_PT = 960;
const DEFAULT_SLIDE_H_PT = 540;

interface SlideFill {
  kind: 'solid' | 'gradient' | 'image';
  css: string;
}

interface SlideStroke {
  color: string;
  widthPt: number;
  dashed?: boolean;
}

export interface SlideShapeElement {
  kind: 'shape';
  box: SlideBox;
  preset: string;
  fill?: SlideFill;
  stroke?: SlideStroke;
  verticalAlign: 'top' | 'middle' | 'bottom';
  insetsPt: { top: number; right: number; bottom: number; left: number };
  paragraphs: SlideParagraph[];
}

export interface SlideImageElement {
  kind: 'image';
  box: SlideBox;
  src: string;
  stroke?: SlideStroke;
  borderRadiusPt?: number;
}

interface SlideTableCell {
  rowSpan: number;
  colSpan: number;
  hidden?: boolean;
  fill?: string;
  borderColor?: string;
  verticalAlign: 'top' | 'middle' | 'bottom';
  paragraphs: SlideParagraph[];
}

export interface SlideTableElement {
  kind: 'table';
  box: SlideBox;
  colWidthsPt: number[];
  rows: { heightPt: number; cells: SlideTableCell[] }[];
}

export interface SlideConnectorElement {
  kind: 'connector';
  box: SlideBox;
  stroke: SlideStroke;
  headArrow?: boolean;
  tailArrow?: boolean;
}

export type SlideElement =
  | SlideShapeElement
  | SlideImageElement
  | SlideTableElement
  | SlideConnectorElement;

export interface ParsedSlide {
  index: number;
  backgroundCss: string;
  elements: SlideElement[];
  notes?: string;
}

export interface StyledPresentation {
  widthPt: number;
  heightPt: number;
  slides: ParsedSlide[];
  truncated: boolean;
}

interface SlideRenderCtx {
  archive: OoxmlArchive;
  theme: OoxmlTheme;
  colorMap: Record<string, string>;
  rels: Map<string, OoxmlRelationship>;
  placeholders: Map<string, PlaceholderDefault>;
  mediaCache: Map<string, string | null>;
}

function parseColorMap(node: XmlNode | null | undefined): Record<string, string> {
  const out: Record<string, string> = {};
  const mapNode = child(node, 'clrMap');
  if (!mapNode) return out;
  for (const [key, val] of Object.entries(mapNode.attrs)) {
    if (!key.includes(':')) out[key] = val;
  }
  return out;
}

async function resolveMediaByRel(ctx: SlideRenderCtx, relId: string): Promise<string | null> {
  const rel = ctx.rels.get(relId);
  if (!rel || rel.external || !rel.target) return null;
  if (ctx.mediaCache.has(rel.target)) {
    return ctx.mediaCache.get(rel.target) ?? null;
  }
  const url = await readMediaDataUrl(ctx.archive, rel.target);
  ctx.mediaCache.set(rel.target, url);
  return url;
}

async function resolveFill(
  container: XmlNode | undefined,
  ctx: SlideRenderCtx,
): Promise<SlideFill | undefined> {
  if (!container || child(container, 'noFill')) return undefined;

  const solid = child(container, 'solidFill');
  if (solid) {
    const color = resolveDrawingColor(solid, ctx.theme, ctx.colorMap);
    return color ? { kind: 'solid', css: color } : undefined;
  }

  const grad = child(container, 'gradFill');
  if (grad) {
    const stops = children(child(grad, 'gsLst'), 'gs')
      .map((gs) => ({
        pos: Math.max(0, Math.min(100, Math.round((numAttr(gs, 'pos') ?? 0) / 1000))),
        color: resolveDrawingColor(gs, ctx.theme, ctx.colorMap) ?? '#ffffff',
      }))
      .sort((a, b) => a.pos - b.pos);
    if (stops.length > 0) {
      const lin = child(grad, 'lin');
      const ang = ((numAttr(lin, 'ang') ?? 0) / 60000 + 90) % 360;
      const stopCss = stops.map((s) => `${s.color} ${s.pos}%`).join(', ');
      const css = lin ? `linear-gradient(${Math.round(ang)}deg, ${stopCss})` : `radial-gradient(circle, ${stopCss})`;
      return { kind: 'gradient', css };
    }
  }

  const blip = child(child(container, 'blipFill'), 'blip');
  const embedId = attr(blip, 'r:embed') ?? attr(blip, 'embed');
  if (embedId) {
    const dataUrl = await resolveMediaByRel(ctx, embedId);
    if (dataUrl) return { kind: 'image', css: `url("${dataUrl}") center / cover no-repeat` };
  }
  return undefined;
}

function resolveStroke(spPr: XmlNode | undefined, ctx: SlideRenderCtx): SlideStroke | undefined {
  const ln = child(spPr, 'ln');
  if (!ln || child(ln, 'noFill')) return undefined;
  const color = resolveDrawingColor(child(ln, 'solidFill'), ctx.theme, ctx.colorMap);
  if (!color) return undefined;
  const dash = attr(child(ln, 'prstDash'), 'val');
  return {
    color,
    widthPt: Math.max(0.5, emuToPt(numAttr(ln, 'w') ?? 12700)),
    dashed: Boolean(dash && dash !== 'solid'),
  };
}

function imageRadiusForPreset(preset: string | undefined): number | undefined {
  if (preset === 'ellipse') return 9999;
  if (preset === 'roundRect') return 8;
  return undefined;
}

async function parseShape(sp: XmlNode, ctx: SlideRenderCtx): Promise<SlideShapeElement | null> {
  const spPr = child(sp, 'spPr');
  const phKey = placeholderKey(sp);
  const ph = phKey ? ctx.placeholders.get(phKey) ?? ctx.placeholders.get(phKey.split(':')[0]) : undefined;
  const box = parseSlideBox(child(spPr, 'xfrm')) ?? ph?.box ?? null;
  if (!box) return null;

  const preset = attr(child(spPr, 'prstGeom'), 'prst') ?? 'rect';
  let fill = await resolveFill(spPr, ctx);
  if (!fill && !child(spPr, 'noFill')) {
    const fillRef = child(child(sp, 'style'), 'fillRef');
    const refColor = resolveDrawingColor(fillRef, ctx.theme, ctx.colorMap);
    if (refColor && (numAttr(fillRef, 'idx') ?? 0) > 0) {
      fill = { kind: 'solid', css: refColor };
    }
  }
  const stroke = resolveStroke(spPr, ctx);
  const txBody = child(sp, 'txBody');
  const bodyPr = child(txBody, 'bodyPr');
  const paragraphs = parseTextBody(txBody, ph, ctx);
  if (!fill && !stroke && paragraphs.every((p) => p.runs.length === 0)) return null;

  return {
    kind: 'shape',
    box,
    preset,
    fill,
    stroke,
    verticalAlign: mapVerticalAnchor(attr(bodyPr, 'anchor')),
    insetsPt: {
      top: emuToPt(numAttr(bodyPr, 'tIns') ?? 45720),
      right: emuToPt(numAttr(bodyPr, 'rIns') ?? 91440),
      bottom: emuToPt(numAttr(bodyPr, 'bIns') ?? 45720),
      left: emuToPt(numAttr(bodyPr, 'lIns') ?? 91440),
    },
    paragraphs,
  };
}

async function parsePicture(pic: XmlNode, ctx: SlideRenderCtx): Promise<SlideImageElement | null> {
  const spPr = child(pic, 'spPr');
  const box = parseSlideBox(child(spPr, 'xfrm'));
  if (!box) return null;
  const blip = child(child(pic, 'blipFill'), 'blip');
  const embedId = attr(blip, 'r:embed') ?? attr(blip, 'embed');
  if (!embedId) return null;
  const src = await resolveMediaByRel(ctx, embedId);
  if (!src) return null;
  return {
    kind: 'image',
    box,
    src,
    stroke: resolveStroke(spPr, ctx),
    borderRadiusPt: imageRadiusForPreset(attr(child(spPr, 'prstGeom'), 'prst')),
  };
}

function parseTable(frame: XmlNode, ctx: SlideRenderCtx): SlideTableElement | null {
  const box = parseSlideBox(child(frame, 'xfrm'));
  const tbl = child(child(child(frame, 'graphic'), 'graphicData'), 'tbl');
  if (!box || !tbl) return null;

  const colWidthsPt = children(child(tbl, 'tblGrid'), 'gridCol').map((gc) => Math.max(12, emuToPt(numAttr(gc, 'w'))));
  const rows: { heightPt: number; cells: SlideTableCell[] }[] = [];

  for (const tr of children(tbl, 'tr')) {
    const heightPt = Math.max(18, emuToPt(numAttr(tr, 'h') ?? 370840));
    const cells: SlideTableCell[] = [];
    for (const tc of children(tr, 'tc')) {
      const tcPr = child(tc, 'tcPr');
      const hidden = attr(tc, 'hMerge') === '1' || attr(tc, 'vMerge') === '1';
      const fill = resolveDrawingColor(child(tcPr, 'solidFill'), ctx.theme, ctx.colorMap) ?? undefined;
      const borderColor =
        resolveDrawingColor(child(child(tcPr, 'lnB'), 'solidFill'), ctx.theme, ctx.colorMap) ??
        resolveDrawingColor(child(child(tcPr, 'lnR'), 'solidFill'), ctx.theme, ctx.colorMap) ??
        undefined;
      cells.push({
        rowSpan: Math.max(1, numAttr(tc, 'rowSpan') ?? 1),
        colSpan: Math.max(1, numAttr(tc, 'gridSpan') ?? 1),
        hidden: hidden || undefined,
        fill,
        borderColor,
        verticalAlign: mapVerticalAnchor(attr(tcPr, 'anchor')),
        paragraphs: parseTextBody(child(tc, 'txBody'), { fontSizePt: 11 }, ctx),
      });
    }
    rows.push({ heightPt, cells });
  }
  return rows.length > 0 ? { kind: 'table', box, colWidthsPt, rows } : null;
}

function parseConnector(cxn: XmlNode, ctx: SlideRenderCtx): SlideConnectorElement | null {
  const spPr = child(cxn, 'spPr');
  const box = parseSlideBox(child(spPr, 'xfrm'));
  const stroke = resolveStroke(spPr, ctx);
  if (!box || !stroke) return null;
  const ln = child(spPr, 'ln');
  const head = attr(child(ln, 'headEnd'), 'type');
  const tail = attr(child(ln, 'tailEnd'), 'type');
  return {
    kind: 'connector',
    box,
    stroke,
    headArrow: Boolean(head && head !== 'none'),
    tailArrow: Boolean(tail && tail !== 'none'),
  };
}

function transformGroupBox(childBox: SlideBox, grpXfrm: XmlNode): SlideBox {
  const off = child(grpXfrm, 'off');
  const ext = child(grpXfrm, 'ext');
  const chOff = child(grpXfrm, 'chOff');
  const chExt = child(grpXfrm, 'chExt');
  const gx = emuToPt(numAttr(off, 'x'));
  const gy = emuToPt(numAttr(off, 'y'));
  const gw = emuToPt(numAttr(ext, 'cx')) || 1;
  const gh = emuToPt(numAttr(ext, 'cy')) || 1;
  const cx = emuToPt(numAttr(chOff, 'x'));
  const cy = emuToPt(numAttr(chOff, 'y'));
  const cw = emuToPt(numAttr(chExt, 'cx')) || gw;
  const ch = emuToPt(numAttr(chExt, 'cy')) || gh;
  const sx = gw / cw;
  const sy = gh / ch;
  return { ...childBox, x: gx + (childBox.x - cx) * sx, y: gy + (childBox.y - cy) * sy, w: childBox.w * sx, h: childBox.h * sy };
}

async function parseShapeTree(spTree: XmlNode | undefined, ctx: SlideRenderCtx, out: SlideElement[], depth = 0) {
  if (!spTree || depth > 12) return;
  for (const node of children(spTree)) {
    if (node.local === 'sp') {
      const el = await parseShape(node, ctx);
      if (el) out.push(el);
    } else if (node.local === 'pic') {
      const el = await parsePicture(node, ctx);
      if (el) out.push(el);
    } else if (node.local === 'graphicFrame') {
      const el = parseTable(node, ctx);
      if (el) out.push(el);
    } else if (node.local === 'cxnSp') {
      const el = parseConnector(node, ctx);
      if (el) out.push(el);
    } else if (node.local === 'grpSp') {
      const grpXfrm = child(child(node, 'grpSpPr'), 'xfrm');
      const nested: SlideElement[] = [];
      await parseShapeTree(node, ctx, nested, depth + 1);
      for (const item of nested) {
        out.push(grpXfrm ? { ...item, box: transformGroupBox(item.box, grpXfrm) } : item);
      }
    }
  }
}

async function resolveBackground(
  slideXml: XmlNode,
  layoutXml: XmlNode | null,
  masterXml: XmlNode | null,
  ctx: SlideRenderCtx,
): Promise<string> {
  for (const doc of [slideXml, layoutXml, masterXml]) {
    const bg = child(child(doc, 'cSld'), 'bg');
    if (!bg) continue;
    const fill = await resolveFill(child(bg, 'bgPr'), ctx);
    if (fill) return fill.css;
    const refColor = resolveDrawingColor(child(bg, 'bgRef'), ctx.theme, ctx.colorMap);
    if (refColor) return refColor;
  }
  return ctx.theme.colors.lt1 ?? '#ffffff';
}

async function readSlideNotes(archive: OoxmlArchive, rels: Map<string, OoxmlRelationship>): Promise<string | undefined> {
  for (const rel of rels.values()) {
    if (!rel.external && rel.type.includes('notesSlide')) {
      const notesXml = await readEntryXml(archive, rel.target);
      if (!notesXml) return undefined;
      const texts = findDescendants(notesXml, 't')
        .map((t) => textContent(t).trim())
        .filter((s) => s.length > 0 && !/^\d+$/.test(s));
      const joined = texts.join('\n').trim();
      return joined || undefined;
    }
  }
  return undefined;
}

export async function parseStyledPptx(data: ArrayBuffer | Uint8Array): Promise<StyledPresentation> {
  const archive = await openOoxmlArchive(data);
  const presXml = await readEntryXml(archive, 'ppt/presentation.xml');
  if (!presXml) throw new Error('不是有效的 .pptx 演示文稿（缺少 ppt/presentation.xml）');

  const sldSz = child(presXml, 'sldSz');
  const widthPt = sldSz ? Math.max(240, emuToPt(numAttr(sldSz, 'cx'))) : DEFAULT_SLIDE_W_PT;
  const heightPt = sldSz ? Math.max(180, emuToPt(numAttr(sldSz, 'cy'))) : DEFAULT_SLIDE_H_PT;

  const [presRels, themeXml] = await Promise.all([
    readRelationships(archive, 'ppt/presentation.xml'),
    readEntryXml(archive, 'ppt/theme/theme1.xml'),
  ]);
  const theme = themeXml ? parseThemeXml(themeXml) : defaultTheme();
  const mediaCache = new Map<string, string | null>();
  const xmlCache = new Map<string, XmlNode | null>();
  const relsCache = new Map<string, Map<string, OoxmlRelationship>>();

  const loadXmlCached = async (p: string) => {
    if (!xmlCache.has(p)) xmlCache.set(p, await readEntryXml(archive, p));
    return xmlCache.get(p) ?? null;
  };
  const loadRelsCached = async (p: string) => {
    if (!relsCache.has(p)) relsCache.set(p, await readRelationships(archive, p));
    return relsCache.get(p)!;
  };

  const sldIds = children(child(presXml, 'sldIdLst'), 'sldId');
  const truncated = sldIds.length > MAX_SLIDES;
  const slides: ParsedSlide[] = [];

  for (let i = 0; i < Math.min(sldIds.length, MAX_SLIDES); i++) {
    const rId = attr(sldIds[i], 'r:id') ?? attr(sldIds[i], 'id');
    const rel = rId ? presRels.get(rId) : undefined;
    const slidePath = rel?.target || `ppt/slides/slide${i + 1}.xml`;
    const slideXml = await readEntryXml(archive, slidePath);
    if (!slideXml) continue;

    const slideRels = await readRelationships(archive, slidePath);
    const layoutRel = [...slideRels.values()].find((r) => !r.external && r.type.includes('slideLayout'));
    const layoutXml = layoutRel ? await loadXmlCached(layoutRel.target) : null;
    const layoutRels = layoutRel ? await loadRelsCached(layoutRel.target) : new Map<string, OoxmlRelationship>();
    const masterRel = [...layoutRels.values()].find((r) => !r.external && r.type.includes('slideMaster'));
    const masterXml = masterRel ? await loadXmlCached(masterRel.target) : null;

    const colorMap = parseColorMap(masterXml);
    const placeholders = new Map<string, PlaceholderDefault>();
    const ctx: SlideRenderCtx = { archive, theme, colorMap, rels: slideRels, placeholders, mediaCache };
    collectPlaceholders(child(child(masterXml, 'cSld'), 'spTree'), ctx, placeholders);
    collectPlaceholders(child(child(layoutXml, 'cSld'), 'spTree'), ctx, placeholders);

    const backgroundCss = await resolveBackground(slideXml, layoutXml, masterXml, ctx);
    const elements: SlideElement[] = [];
    await parseShapeTree(child(child(slideXml, 'cSld'), 'spTree'), ctx, elements);
    const notes = await readSlideNotes(archive, slideRels);
    slides.push({ index: i + 1, backgroundCss, elements, notes });
  }

  return { widthPt, heightPt, slides, truncated };
}
