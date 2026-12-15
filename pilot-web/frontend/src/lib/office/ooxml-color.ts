import { attr, child, children, numAttr, type XmlNode } from './ooxml-xml.js';

export interface OoxmlTheme {
  colors: Record<string, string>;
  majorFont: string;
  minorFont: string;
  majorEaFont: string;
  minorEaFont: string;
}

const DEFAULT_THEME_COLORS: Record<string, string> = {
  dk1: '#000000',
  lt1: '#ffffff',
  dk2: '#1f497d',
  lt2: '#eeece1',
  tx1: '#000000',
  bg1: '#ffffff',
  tx2: '#1f497d',
  bg2: '#eeece1',
  accent1: '#4f81bd',
  accent2: '#c0504d',
  accent3: '#9bbb59',
  accent4: '#8064a2',
  accent5: '#4bacc6',
  accent6: '#f79646',
  hlink: '#0000ff',
  folHlink: '#800080',
};

/** Excel 标准 64 色索引表（ECMA-376 §18.8.27 indexedColors 默认值）。 */
const EXCEL_INDEXED_COLORS: readonly string[] = [
  '#000000', '#ffffff', '#ff0000', '#00ff00', '#0000ff', '#ffff00', '#ff00ff', '#00ffff',
  '#000000', '#ffffff', '#ff0000', '#00ff00', '#0000ff', '#ffff00', '#ff00ff', '#00ffff',
  '#800000', '#008000', '#000080', '#808000', '#800080', '#008080', '#c0c0c0', '#808080',
  '#9999ff', '#993366', '#ffffcc', '#ccffff', '#660066', '#ff8080', '#0066cc', '#ccccff',
  '#000080', '#ff00ff', '#ffff00', '#00ffff', '#800080', '#800000', '#008080', '#0000ff',
  '#00ccff', '#ccffff', '#ccffcc', '#ffff99', '#99ccff', '#ff99cc', '#cc99ff', '#ffcc99',
  '#3366ff', '#33cccc', '#99cc00', '#ffcc00', '#ff9900', '#ff6600', '#666699', '#969696',
  '#003366', '#339966', '#003300', '#333300', '#993300', '#993366', '#333399', '#333333',
];

const EXCEL_THEME_INDEX_ORDER = [
  'lt1', 'dk1', 'lt2', 'dk2',
  'accent1', 'accent2', 'accent3', 'accent4', 'accent5', 'accent6',
  'hlink', 'folHlink',
];

const PRESET_COLOR_HEX: Record<string, string> = {
  black: '#000000',
  white: '#ffffff',
  red: '#ff0000',
  green: '#008000',
  blue: '#0000ff',
  yellow: '#ffff00',
  gray: '#808080',
  grey: '#808080',
  dkGray: '#404040',
  ltGray: '#d3d3d3',
  silver: '#c0c0c0',
  navy: '#000080',
  teal: '#008080',
  orange: '#ffa500',
  purple: '#800080',
  cyan: '#00ffff',
  magenta: '#ff00ff',
};

export function defaultTheme(): OoxmlTheme {
  return {
    colors: { ...DEFAULT_THEME_COLORS },
    majorFont: 'Calibri',
    minorFont: 'Calibri',
    majorEaFont: 'PingFang SC',
    minorEaFont: 'PingFang SC',
  };
}

export function parseThemeXml(themeRoot: XmlNode | null): OoxmlTheme {
  const theme = defaultTheme();
  if (!themeRoot) return theme;
  const elements = child(themeRoot, 'themeElements');
  const clrScheme = child(elements, 'clrScheme');
  if (clrScheme) {
    for (const slot of children(clrScheme)) {
      const hex = extractBaseHex(slot);
      if (hex) theme.colors[slot.local] = hex;
    }
    theme.colors.tx1 = theme.colors.dk1;
    theme.colors.bg1 = theme.colors.lt1;
    theme.colors.tx2 = theme.colors.dk2;
    theme.colors.bg2 = theme.colors.lt2;
  }

  const fontScheme = child(elements, 'fontScheme');
  const major = child(fontScheme, 'majorFont');
  const minor = child(fontScheme, 'minorFont');
  const majorLatin = attr(child(major, 'latin'), 'typeface');
  const minorLatin = attr(child(minor, 'latin'), 'typeface');
  const majorEa = attr(child(major, 'ea'), 'typeface');
  const minorEa = attr(child(minor, 'ea'), 'typeface');
  if (majorLatin) theme.majorFont = majorLatin;
  if (minorLatin) theme.minorFont = minorLatin;
  if (majorEa) theme.majorEaFont = majorEa;
  if (minorEa) theme.minorEaFont = minorEa;
  return theme;
}

function extractBaseHex(container: XmlNode): string | null {
  const srgb = child(container, 'srgbClr');
  const srgbVal = attr(srgb, 'val');
  if (srgbVal) return normalizeHex6(srgbVal);
  const sys = child(container, 'sysClr');
  const sysVal = attr(sys, 'lastClr') ?? attr(sys, 'val');
  if (sysVal) return normalizeHex6(sysVal);
  return null;
}

export function normalizeHex6(raw: string): string | null {
  const clean = raw.trim().replace(/^#/, '');
  if (/^[0-9a-fA-F]{6}$/.test(clean)) return `#${clean.toLowerCase()}`;
  if (/^[0-9a-fA-F]{8}$/.test(clean)) return `#${clean.slice(2).toLowerCase()}`;
  return null;
}

export function resolveExcelColor(colorNode: XmlNode | undefined, theme: OoxmlTheme): string | null {
  if (!colorNode) return null;
  const rgb = attr(colorNode, 'rgb');
  let base: string | null = null;
  if (rgb) {
    base = normalizeHex6(rgb);
  } else {
    const themeIdx = numAttr(colorNode, 'theme');
    if (themeIdx !== undefined) {
      const slot = EXCEL_THEME_INDEX_ORDER[themeIdx];
      base = slot ? theme.colors[slot] ?? null : null;
    } else {
      const indexed = numAttr(colorNode, 'indexed');
      if (indexed !== undefined && indexed >= 0 && indexed < EXCEL_INDEXED_COLORS.length) {
        base = EXCEL_INDEXED_COLORS[indexed];
      }
    }
  }
  if (!base) return null;
  const tint = numAttr(colorNode, 'tint');
  if (tint !== undefined && tint !== 0) {
    return applyExcelTint(base, tint);
  }
  return base;
}

export function resolveDrawingColor(
  fillParent: XmlNode | undefined,
  theme: OoxmlTheme,
  colorMap?: Record<string, string>,
): string | null {
  if (!fillParent) return null;
  const srgb = child(fillParent, 'srgbClr');
  const scheme = child(fillParent, 'schemeClr');
  const prst = child(fillParent, 'prstClr');
  const sys = child(fillParent, 'sysClr');
  const clrNode = srgb ?? scheme ?? prst ?? sys;
  if (!clrNode) return null;

  let base: string | null = null;
  if (srgb) {
    base = normalizeHex6(attr(srgb, 'val') ?? '');
  } else if (scheme) {
    const key = attr(scheme, 'val') ?? '';
    const mapped = colorMap?.[key] ?? key;
    base = theme.colors[mapped] ?? theme.colors[key] ?? null;
  } else if (prst) {
    base = PRESET_COLOR_HEX[attr(prst, 'val') ?? ''] ?? null;
  } else if (sys) {
    base = normalizeHex6(attr(sys, 'lastClr') ?? '');
  }
  if (!base) return null;
  return applyDrawingTransforms(base, clrNode);
}

function hexToRgb(hex: string): [number, number, number] {
  const clean = hex.replace('#', '');
  return [
    Number.parseInt(clean.slice(0, 2), 16),
    Number.parseInt(clean.slice(2, 4), 16),
    Number.parseInt(clean.slice(4, 6), 16),
  ];
}

function rgbToHex(r: number, g: number, b: number): string {
  const clamp = (v: number) => Math.max(0, Math.min(255, Math.round(v)));
  return `#${[clamp(r), clamp(g), clamp(b)].map((v) => v.toString(16).padStart(2, '0')).join('')}`;
}

function rgbToHsl(r: number, g: number, b: number): [number, number, number] {
  const rn = r / 255;
  const gn = g / 255;
  const bn = b / 255;
  const max = Math.max(rn, gn, bn);
  const min = Math.min(rn, gn, bn);
  const l = (max + min) / 2;
  if (max === min) return [0, 0, l];
  const d = max - min;
  const s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
  let h = 0;
  if (max === rn) h = (gn - bn) / d + (gn < bn ? 6 : 0);
  else if (max === gn) h = (bn - rn) / d + 2;
  else h = (rn - gn) / d + 4;
  return [h / 6, s, l];
}

function hslToRgb(h: number, s: number, l: number): [number, number, number] {
  if (s === 0) {
    const v = Math.round(l * 255);
    return [v, v, v];
  }
  const q = l < 0.5 ? l * (1 + s) : l + s - l * s;
  const p = 2 * l - q;
  const hue2rgb = (t: number) => {
    let tt = t;
    if (tt < 0) tt += 1;
    if (tt > 1) tt -= 1;
    if (tt < 1 / 6) return p + (q - p) * 6 * tt;
    if (tt < 1 / 2) return q;
    if (tt < 2 / 3) return p + (q - p) * (2 / 3 - tt) * 6;
    return p;
  };
  return [hue2rgb(h + 1 / 3) * 255, hue2rgb(h) * 255, hue2rgb(h - 1 / 3) * 255];
}

export function applyExcelTint(hex: string, tint: number): string {
  const [r, g, b] = hexToRgb(hex);
  const [h, s, l] = rgbToHsl(r, g, b);
  const nextL = tint < 0 ? l * (1 + tint) : l * (1 - tint) + tint;
  const [nr, ng, nb] = hslToRgb(h, s, Math.max(0, Math.min(1, nextL)));
  return rgbToHex(nr, ng, nb);
}

function applyDrawingTransforms(baseHex: string, clrNode: XmlNode): string {
  let [r, g, b] = hexToRgb(baseHex);
  let alpha = 1;

  for (const mod of children(clrNode)) {
    const val = numAttr(mod, 'val');
    if (val === undefined) continue;
    const ratio = val / 100000;
    if (mod.local === 'tint') {
      r = r * ratio + 255 * (1 - ratio);
      g = g * ratio + 255 * (1 - ratio);
      b = b * ratio + 255 * (1 - ratio);
    } else if (mod.local === 'shade') {
      r *= ratio;
      g *= ratio;
      b *= ratio;
    } else if (mod.local === 'lumMod' || mod.local === 'lumOff') {
      const [h, s, l] = rgbToHsl(r, g, b);
      const nextL = mod.local === 'lumMod' ? l * ratio : l + ratio;
      [r, g, b] = hslToRgb(h, s, Math.max(0, Math.min(1, nextL)));
    } else if (mod.local === 'alpha') {
      alpha = Math.max(0, Math.min(1, ratio));
    }
  }

  if (alpha < 0.999) {
    return `rgba(${Math.round(r)}, ${Math.round(g)}, ${Math.round(b)}, ${Number(alpha.toFixed(3))})`;
  }
  return rgbToHex(r, g, b);
}

export function safeFontFamily(raw: string | undefined, theme?: OoxmlTheme): string {
  if (!raw) return '';
  let resolved = raw.trim();
  if (resolved === '+mj-lt' && theme) resolved = theme.majorFont;
  else if (resolved === '+mn-lt' && theme) resolved = theme.minorFont;
  else if (resolved === '+mj-ea' && theme) resolved = theme.majorEaFont;
  else if (resolved === '+mn-ea' && theme) resolved = theme.minorEaFont;
  // 剔除潜在 CSS 注入字符
  const clean = resolved.replace(/["';{}<>\\]/g, '').trim();
  if (!clean) return '';
  return `"${clean}", "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", sans-serif`;
}
