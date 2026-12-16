import { defaultTheme, parseThemeXml, resolveDrawingColor, type OoxmlTheme } from './ooxml-color.js';
import { attr, child, children, numAttr, textContent, type XmlNode } from './ooxml-xml.js';
import {
  openOoxmlArchive,
  readEntryXml,
  readMediaUrl,
  readRelationships,
  type OoxmlArchive,
  type OoxmlRelationship,
} from './ooxml-zip.js';
import {
  collectMasterTextStyles,
  collectPlaceholders,
  emuToPt,
  lookupPlaceholder,
  mapVerticalAnchor,
  parseSlideBox,
  parseTextBody,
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

interface SlideTableCellBorders {
  top?: string;
  right?: string;
  bottom?: string;
  left?: string;
}

interface SlideTableCell {
  rowSpan: number;
  colSpan: number;
  hidden?: boolean;
  fill?: string;
  borderColor?: string;
  borders?: SlideTableCellBorders;
  verticalAlign: 'top' | 'middle' | 'bottom';
  insetsPt?: { top: number; right: number; bottom: number; left: number };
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
  objectUrls: string[];
}

interface SlideRenderCtx {
  archive: OoxmlArchive;
  theme: OoxmlTheme;
  colorMap: Record<string, string>;
  rels: Map<string, OoxmlRelationship>;
  placeholders: Map<string, PlaceholderDefault>;
  mediaCache: Map<string, string | null>;
  objectUrls: string[];
  useBlobUrls: boolean;
}

/** 释放演示文稿解析阶段创建的全部图片 blob: URL，防止切换或卸载时内存泄漏。 */
export function revokePresentationUrls(deck: Pick<StyledPresentation, 'objectUrls'> | null | undefined): void {
  if (!deck?.objectUrls?.length) return;
  if (typeof URL === 'undefined' || typeof URL.revokeObjectURL !== 'function') return;
  for (const url of deck.objectUrls) {
    URL.revokeObjectURL(url);
  }
}

function parseColorMap(
  masterXml: XmlNode | null | undefined,
  layoutXml?: XmlNode | null,
  slideXml?: XmlNode | null,
): Record<string, string> {
  const out: Record<string, string> = {};
  const mapNode = child(masterXml, 'clrMap');
  if (mapNode) {
    for (const [key, val] of Object.entries(mapNode.attrs)) {
      if (!key.includes(':')) out[key] = val;
    }
  }
  for (const doc of [layoutXml, slideXml]) {
    const ovr = child(child(doc, 'clrMapOvr'), 'overrideClrMapping');
    if (!ovr) continue;
    for (const [key, val] of Object.entries(ovr.attrs)) {
      if (!key.includes(':')) out[key] = val;
    }
  }
  return out;
}

async function resolveMediaByRel(
  ctx: SlideRenderCtx,
  relId: string,
  relsOverride?: Map<string, OoxmlRelationship>,
): Promise<string | null> {
  const rel = (relsOverride ?? ctx.rels).get(relId);
  if (!rel || rel.external || !rel.target) return null;
  if (ctx.mediaCache.has(rel.target)) {
    return ctx.mediaCache.get(rel.target) ?? null;
  }
  const media = await readMediaUrl(ctx.archive, rel.target, ctx.useBlobUrls);
  const url = media?.url ?? null;
  if (media?.isObjectUrl && url) {
    ctx.objectUrls.push(url);
  }
  ctx.mediaCache.set(rel.target, url);
  return url;
}

async function resolveFill(
  container: XmlNode | undefined,
  ctx: SlideRenderCtx,
  relsOverride?: Map<string, OoxmlRelationship>,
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
    const mediaUrl = await resolveMediaByRel(ctx, embedId, relsOverride);
    if (mediaUrl) return { kind: 'image', css: `url("${mediaUrl}") center / cover no-repeat` };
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

function resolveCellBorderCss(ln: XmlNode | undefined, ctx: SlideRenderCtx): string | undefined {
  if (!ln) return undefined;
  if (child(ln, 'noFill')) return 'none';
  const color = resolveDrawingColor(child(ln, 'solidFill'), ctx.theme, ctx.colorMap);
  if (!color) return undefined;
  const widthPt = Math.max(0.5, Math.min(4, emuToPt(numAttr(ln, 'w') ?? 12700)));
  const dash = attr(child(ln, 'prstDash'), 'val');
  const style = dash && dash !== 'solid' ? 'dashed' : 'solid';
  return `${Number(widthPt.toFixed(1))}px ${style} ${color}`;
}

function imageRadiusForPreset(preset: string | undefined): number | undefined {
  if (preset === 'ellipse') return 9999;
  if (preset === 'roundRect') return 8;
  return undefined;
}

async function parseShape(sp: XmlNode, ctx: SlideRenderCtx): Promise<SlideShapeElement | null> {
  const spPr = child(sp, 'spPr');
  const ph = lookupPlaceholder(sp, ctx.placeholders);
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

function isTruthyMergeAttr(val: string | undefined): boolean {
  return val === '1' || val === 'true';
}

function parseTable(frame: XmlNode, ctx: SlideRenderCtx): SlideTableElement | null {
  const box = parseSlideBox(child(frame, 'xfrm'));
  const tbl = child(child(child(frame, 'graphic'), 'graphicData'), 'tbl');
  if (!box || !tbl) return null;

  const trNodes = children(tbl, 'tr');
  if (trNodes.length === 0) return null;

  const gridCols = children(child(tbl, 'tblGrid'), 'gridCol').map((gc) => Math.max(12, emuToPt(numAttr(gc, 'w'))));
  const maxRowCols = trNodes.reduce((acc, tr) => Math.max(acc, children(tr, 'tc').length), 0);
  const colCount = Math.max(gridCols.length, maxRowCols);
  if (colCount === 0) return null;
  const colWidthsPt =
    gridCols.length >= colCount
      ? gridCols
      : Array.from({ length: colCount }, (_, idx) => gridCols[idx] ?? Math.max(12, box.w / colCount));

  const rows: { heightPt: number; cells: SlideTableCell[] }[] = [];
  const totalRows = trNodes.length;

  for (let rIdx = 0; rIdx < totalRows; rIdx++) {
    const tr = trNodes[rIdx];
    const heightPt = Math.max(18, emuToPt(numAttr(tr, 'h') ?? 370840));
    const tcNodes = children(tr, 'tc');
    const cells: SlideTableCell[] = [];
    for (let cIdx = 0; cIdx < tcNodes.length; cIdx++) {
      const tc = tcNodes[cIdx];
      const tcPr = child(tc, 'tcPr');
      const hidden = isTruthyMergeAttr(attr(tc, 'hMerge')) || isTruthyMergeAttr(attr(tc, 'vMerge'));
      const fill = resolveDrawingColor(child(tcPr, 'solidFill'), ctx.theme, ctx.colorMap) ?? undefined;
      const borders: SlideTableCellBorders = {
        top: resolveCellBorderCss(child(tcPr, 'lnT'), ctx),
        right: resolveCellBorderCss(child(tcPr, 'lnR'), ctx),
        bottom: resolveCellBorderCss(child(tcPr, 'lnB'), ctx),
        left: resolveCellBorderCss(child(tcPr, 'lnL'), ctx),
      };
      const hasExplicitBorders = Boolean(borders.top || borders.right || borders.bottom || borders.left);
      const borderColor =
        resolveDrawingColor(child(child(tcPr, 'lnB'), 'solidFill'), ctx.theme, ctx.colorMap) ??
        resolveDrawingColor(child(child(tcPr, 'lnR'), 'solidFill'), ctx.theme, ctx.colorMap) ??
        undefined;
      const rawRowSpan = Math.max(1, numAttr(tc, 'rowSpan') ?? 1);
      const rawColSpan = Math.max(1, numAttr(tc, 'gridSpan') ?? 1);
      const marL = numAttr(tcPr, 'marL');
      const marR = numAttr(tcPr, 'marR');
      const marT = numAttr(tcPr, 'marT');
      const marB = numAttr(tcPr, 'marB');
      const insetsPt =
        marL !== undefined || marR !== undefined || marT !== undefined || marB !== undefined
          ? {
              top: emuToPt(marT ?? 45720),
              right: emuToPt(marR ?? 91440),
              bottom: emuToPt(marB ?? 45720),
              left: emuToPt(marL ?? 91440),
            }
          : undefined;
      cells.push({
        rowSpan: Math.min(rawRowSpan, totalRows - rIdx),
        colSpan: Math.min(rawColSpan, colCount - cIdx),
        hidden: hidden || undefined,
        fill,
        borderColor,
        borders: hasExplicitBorders ? borders : undefined,
        verticalAlign: mapVerticalAnchor(attr(tcPr, 'anchor')),
        insetsPt,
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
  layers: [XmlNode | null, Map<string, OoxmlRelationship>][],
  ctx: SlideRenderCtx,
): Promise<string> {
  for (const [doc, rels] of layers) {
    const bg = child(child(doc, 'cSld'), 'bg');
    if (!bg) continue;
    const fill = await resolveFill(child(bg, 'bgPr'), ctx, rels);
    if (fill) return fill.css;
    const refColor = resolveDrawingColor(child(bg, 'bgRef'), ctx.theme, ctx.colorMap);
    if (refColor) return refColor;
  }
  const bgKey = ctx.colorMap.bg1 ?? 'lt1';
  return ctx.theme.colors[bgKey] ?? ctx.theme.colors.lt1 ?? '#ffffff';
}

const SKIP_NOTES_PH_TYPES = new Set(['sldNum', 'sldImg', 'hdr', 'ftr', 'dt']);

async function readSlideNotes(archive: OoxmlArchive, rels: Map<string, OoxmlRelationship>): Promise<string | undefined> {
  for (const rel of rels.values()) {
    if (!rel.external && rel.type.includes('notesSlide')) {
      const notesXml = await readEntryXml(archive, rel.target);
      if (!notesXml) return undefined;
      const spTree = child(child(notesXml, 'cSld'), 'spTree');
      const lines: string[] = [];
      for (const sp of children(spTree, 'sp')) {
        const phType = attr(child(child(child(sp, 'nvSpPr'), 'nvPr'), 'ph'), 'type');
        if (phType && SKIP_NOTES_PH_TYPES.has(phType)) continue;
        const txBody = child(sp, 'txBody');
        for (const p of children(txBody, 'p')) {
          const paraText = children(p)
            .map((node) => {
              if (node.local === 'r' || node.local === 'fld') return textContent(child(node, 't'));
              if (node.local === 'br') return '\n';
              return '';
            })
            .join('')
            .trim();
          if (paraText) lines.push(paraText);
        }
      }
      const joined = lines.join('\n').trim();
      return joined || undefined;
    }
  }
  return undefined;
}

export async function parseStyledPptx(
  data: ArrayBuffer | Uint8Array,
  options?: { useBlobUrls?: boolean },
): Promise<StyledPresentation> {
  const useBlobUrls = Boolean(options?.useBlobUrls);
  const archive = await openOoxmlArchive(data);
  const presXml = await readEntryXml(archive, 'ppt/presentation.xml');
  if (!presXml) throw new Error('不是有效的 .pptx 演示文稿（缺少 ppt/presentation.xml）');

  const sldSz = child(presXml, 'sldSz');
  const widthPt = sldSz ? Math.max(240, emuToPt(numAttr(sldSz, 'cx'))) : DEFAULT_SLIDE_W_PT;
  const heightPt = sldSz ? Math.max(180, emuToPt(numAttr(sldSz, 'cy'))) : DEFAULT_SLIDE_H_PT;

  const [presRels, defaultThemeXml] = await Promise.all([
    readRelationships(archive, 'ppt/presentation.xml'),
    readEntryXml(archive, 'ppt/theme/theme1.xml'),
  ]);
  const fallbackTheme = defaultThemeXml ? parseThemeXml(defaultThemeXml) : defaultTheme();
  const mediaCache = new Map<string, string | null>();
  const xmlCache = new Map<string, XmlNode | null>();
  const relsCache = new Map<string, Map<string, OoxmlRelationship>>();
  const themeCache = new Map<string, OoxmlTheme>();
  const objectUrls: string[] = [];

  const loadXmlCached = async (p: string) => {
    if (!xmlCache.has(p)) xmlCache.set(p, await readEntryXml(archive, p));
    return xmlCache.get(p) ?? null;
  };
  const loadRelsCached = async (p: string) => {
    if (!relsCache.has(p)) relsCache.set(p, await readRelationships(archive, p));
    return relsCache.get(p)!;
  };
  const resolveMasterTheme = async (masterRels: Map<string, OoxmlRelationship>) => {
    const themeRel = [...masterRels.values()].find((r) => !r.external && r.type.includes('/theme'));
    if (!themeRel?.target) return fallbackTheme;
    if (!themeCache.has(themeRel.target)) {
      const tXml = await loadXmlCached(themeRel.target);
      themeCache.set(themeRel.target, tXml ? parseThemeXml(tXml) : fallbackTheme);
    }
    return themeCache.get(themeRel.target) ?? fallbackTheme;
  };

  const sldIds = children(child(presXml, 'sldIdLst'), 'sldId');
  const truncated = sldIds.length > MAX_SLIDES;
  const slides: ParsedSlide[] = [];

  try {
    for (let i = 0; i < Math.min(sldIds.length, MAX_SLIDES); i++) {
      const rId = attr(sldIds[i], 'r:id') ?? attr(sldIds[i], 'id');
      const rel = rId ? presRels.get(rId) : undefined;
      if (rel?.external) continue;
      const slidePath = rel?.target || `ppt/slides/slide${i + 1}.xml`;
      const slideXml = await readEntryXml(archive, slidePath);
      if (!slideXml) continue;

      const slideRels = await readRelationships(archive, slidePath);
      const layoutRel = [...slideRels.values()].find((r) => !r.external && r.type.includes('slideLayout'));
      const layoutXml = layoutRel ? await loadXmlCached(layoutRel.target) : null;
      const layoutRels = layoutRel ? await loadRelsCached(layoutRel.target) : new Map<string, OoxmlRelationship>();
      const masterRel = [...layoutRels.values()].find((r) => !r.external && r.type.includes('slideMaster'));
      const masterXml = masterRel ? await loadXmlCached(masterRel.target) : null;
      const masterRels = masterRel ? await loadRelsCached(masterRel.target) : new Map<string, OoxmlRelationship>();

      const theme = await resolveMasterTheme(masterRels);
      const colorMap = parseColorMap(masterXml, layoutXml, slideXml);
      const placeholders = new Map<string, PlaceholderDefault>();
      const ctx: SlideRenderCtx = {
        archive,
        theme,
        colorMap,
        rels: slideRels,
        placeholders,
        mediaCache,
        objectUrls,
        useBlobUrls,
      };
      collectMasterTextStyles(masterXml, ctx, placeholders);
      collectPlaceholders(child(child(masterXml, 'cSld'), 'spTree'), ctx, placeholders);
      collectPlaceholders(child(child(layoutXml, 'cSld'), 'spTree'), ctx, placeholders);

      const backgroundCss = await resolveBackground(
        [
          [slideXml, slideRels],
          [layoutXml, layoutRels],
          [masterXml, masterRels],
        ],
        ctx,
      );
      const elements: SlideElement[] = [];
      await parseShapeTree(child(child(slideXml, 'cSld'), 'spTree'), ctx, elements);
      const notes = await readSlideNotes(archive, slideRels);
      slides.push({ index: i + 1, backgroundCss, elements, notes });
    }
  } catch (err) {
    revokePresentationUrls({ objectUrls });
    throw err;
  }

  return { widthPt, heightPt, slides, truncated, objectUrls };
}
