// 已遵守 Clean Code 规范版本：v1.0
import { ACCENT_NAMES, type AccentName } from './background-accent.js';

export type BackgroundMode = 'none' | 'preset' | 'custom';
export type BackgroundScope = 'thread' | 'workbench';

export interface BackgroundConfig {
  readonly mode: BackgroundMode;
  readonly presetId: string;
  readonly scope: BackgroundScope;
  readonly opacity: number;
  readonly blur: number;
  readonly hasCustomImage: boolean;
  readonly customImageName: string;
  readonly customImageMime: string;
  readonly customImageVersion: string;
  readonly recommendedAccent: string;
}

export interface BuiltInWallpaper {
  readonly id: string;
  readonly label: string;
  readonly description: string;
  readonly url: string;
  readonly recommendedAccent: AccentName;
}

export interface StorageReader {
  getItem: (key: string) => string | null;
}

export interface StorageWriter {
  setItem: (key: string, value: string) => void;
  trySetItem?: (key: string, value: string) => boolean;
}

export const BACKGROUND_STORAGE_KEY = 'pilot.appearance.background';
export const MAX_BACKGROUND_UPLOAD_BYTES = 10 * 1024 * 1024;
const MIN_OPACITY = 10;
const MAX_OPACITY = 100;
const MIN_BLUR = 0;
const MAX_BLUR = 24;

export const BUILT_IN_WALLPAPERS: readonly BuiltInWallpaper[] = [
  { id: 'aurora-mist', label: '极光深海', description: '深海蓝调与柔光青岚',
    url: '/wallpapers/aurora-mist.svg', recommendedAccent: 'sky' },
  { id: 'dusk-horizon', label: '暮色紫霞', description: '微醺紫罗兰与星云天际',
    url: '/wallpapers/dusk-horizon.svg', recommendedAccent: 'violet' },
  { id: 'forest-canopy', label: '森境晨雾', description: '松林翡翠与柔雾晨光',
    url: '/wallpapers/forest-canopy.svg', recommendedAccent: 'green' },
  { id: 'sakura-breeze', label: '樱风少女', description: '樱花微风与晴空粉白插画',
    url: '/wallpapers/sakura-breeze.webp', recommendedAccent: 'rose' },
  { id: 'starlight-veranda', label: '星夜露台', description: '紫霞星夜与温柔露台插画',
    url: '/wallpapers/starlight-veranda.webp', recommendedAccent: 'violet' },
  { id: 'sunny-window', label: '晴窗午后', description: '湛蓝晴空与微风窗边插画',
    url: '/wallpapers/sunny-window.webp', recommendedAccent: 'sky' },
  { id: 'forest-tea', label: '森间茶语', description: '暖阳绿意与治愈花房插画',
    url: '/wallpapers/forest-tea.webp', recommendedAccent: 'green' }
];

export const DEFAULT_BACKGROUND_CONFIG: BackgroundConfig = {
  mode: 'none',
  presetId: '',
  scope: 'thread',
  opacity: 60,
  blur: 0,
  hasCustomImage: false,
  customImageName: '',
  customImageMime: '',
  customImageVersion: '',
  recommendedAccent: ''
};

function clampNumber(candidate: unknown, fallback: number, min: number, max: number): number {
  const numeric = typeof candidate === 'number' ? candidate : Number(candidate);
  if (!Number.isFinite(numeric)) return fallback;
  return Math.max(min, Math.min(max, Math.round(numeric)));
}

function isAccentName(candidate: string): candidate is AccentName {
  return (ACCENT_NAMES as readonly string[]).includes(candidate);
}

function normalizeModeAndPreset(record: Record<string, unknown>, hasCustomImage: boolean): {
  mode: BackgroundMode;
  presetId: string;
} {
  const rawMode = record.mode === 'preset' || record.mode === 'custom' ? record.mode : 'none';
  const rawPreset = typeof record.presetId === 'string' ? record.presetId : '';
  const validPreset = BUILT_IN_WALLPAPERS.some((item) => item.id === rawPreset) ? rawPreset : '';
  if (rawMode === 'preset') {
    return validPreset ? { mode: 'preset', presetId: validPreset } : { mode: 'none', presetId: '' };
  }
  if (rawMode === 'custom') {
    return hasCustomImage ? { mode: 'custom', presetId: '' } : { mode: 'none', presetId: '' };
  }
  return { mode: 'none', presetId: '' };
}

function resolveCustomFields(record: Record<string, unknown>, hasCustomImage: boolean): {
  readonly customImageName: string;
  readonly customImageMime: string;
  readonly customImageVersion: string;
  readonly recommendedAccent: string;
} {
  const rawAccent = typeof record.recommendedAccent === 'string' ? record.recommendedAccent.trim() : '';
  const safeAccent = isAccentName(rawAccent) ? rawAccent : '';
  if (!hasCustomImage) {
    return { customImageName: '', customImageMime: '', customImageVersion: '', recommendedAccent: safeAccent };
  }
  return {
    customImageName: typeof record.customImageName === 'string' ? record.customImageName : '',
    customImageMime: typeof record.customImageMime === 'string' ? record.customImageMime : '',
    customImageVersion: typeof record.customImageVersion === 'string' ? record.customImageVersion : '',
    recommendedAccent: safeAccent
  };
}

/**
 * 归一化任意未知外观背景配置对象，夹紧数值区间并过滤无效预设。
 *
 * @example
 * const normalized = normalizeBackgroundConfig({ mode: 'preset', presetId: 'aurora-mist', opacity: 120 });
 */
export function normalizeBackgroundConfig(candidate: unknown): BackgroundConfig {
  if (!candidate || typeof candidate !== 'object' || Array.isArray(candidate)) {
    return DEFAULT_BACKGROUND_CONFIG;
  }
  const record = candidate as Record<string, unknown>;
  const hasCustomImage = Boolean(record.hasCustomImage);
  const { mode, presetId } = normalizeModeAndPreset(record, hasCustomImage);
  const scope: BackgroundScope = record.scope === 'workbench' ? 'workbench' : 'thread';
  const opacity = clampNumber(record.opacity, DEFAULT_BACKGROUND_CONFIG.opacity, MIN_OPACITY, MAX_OPACITY);
  const blur = clampNumber(record.blur, DEFAULT_BACKGROUND_CONFIG.blur, MIN_BLUR, MAX_BLUR);
  return { mode, presetId, scope, opacity, blur, hasCustomImage, ...resolveCustomFields(record, hasCustomImage) };
}

/**
 * 解析当前配置对应的背景图片地址；未启用背景时返回空字符串。
 *
 * @example
 * const url = resolveBackgroundImageUrl({ ...DEFAULT_BACKGROUND_CONFIG, mode: 'preset', presetId: 'aurora-mist' });
 */
export function resolveBackgroundImageUrl(config: BackgroundConfig): string {
  if (config.mode === 'preset') {
    const preset = BUILT_IN_WALLPAPERS.find((item) => item.id === config.presetId);
    return preset ? preset.url : '';
  }
  if (config.mode === 'custom' && config.hasCustomImage) {
    const version = encodeURIComponent(config.customImageVersion || '1');
    return `/api/settings/appearance/background?v=${version}`;
  }
  return '';
}

/**
 * 判断当前是否存在激活中的背景图（内置壁纸或有效自定义图片）。
 *
 * @example
 * const active = isBackgroundActive(DEFAULT_BACKGROUND_CONFIG);
 * // => false
 */
export function isBackgroundActive(config: BackgroundConfig): boolean {
  return resolveBackgroundImageUrl(config).length > 0;
}

/**
 * 返回当前激活背景的推荐强调色；未激活或无推荐色时返回空字符串。
 *
 * @example
 * const accent = resolveRecommendedAccent({ ...DEFAULT_BACKGROUND_CONFIG, mode: 'preset', presetId: 'dusk-horizon' });
 */
export function resolveRecommendedAccent(config: BackgroundConfig): AccentName | '' {
  if (config.mode === 'preset') {
    const preset = BUILT_IN_WALLPAPERS.find((item) => item.id === config.presetId);
    return preset ? preset.recommendedAccent : '';
  }
  if (config.mode === 'custom' && config.hasCustomImage && isAccentName(config.recommendedAccent)) {
    return config.recommendedAccent;
  }
  return '';
}

/**
 * 将用户可见度百分比（10–100）线性映射为安全对比度遮罩不透明度（0.9–0）。
 *
 * @example
 * const alpha = computeBackgroundScrimAlpha(60);
 * // => 0.4
 */
export function computeBackgroundScrimAlpha(opacity: number): number {
  const clamped = clampNumber(opacity, DEFAULT_BACKGROUND_CONFIG.opacity, MIN_OPACITY, MAX_OPACITY);
  return Number((1 - clamped / 100).toFixed(3));
}

/**
 * 从本地存储读取上次同步的背景图配置，解析失败时记录调试日志并回退默认值。
 *
 * @example
 * const cached = readCachedBackground(localStorage);
 */
export function readCachedBackground(storage: StorageReader): BackgroundConfig {
  try {
    const raw = storage.getItem(BACKGROUND_STORAGE_KEY);
    if (!raw) return DEFAULT_BACKGROUND_CONFIG;
    return normalizeBackgroundConfig(JSON.parse(raw));
  } catch (storageError) {
    console.debug('[background] 读取缓存外观配置失败，已回退默认纯色', storageError);
    return DEFAULT_BACKGROUND_CONFIG;
  }
}

/**
 * 将背景图配置写入本地缓存以实现首屏零白闪渲染。
 *
 * @example
 * writeCachedBackground(localStorage, DEFAULT_BACKGROUND_CONFIG);
 */
export function writeCachedBackground(storage: StorageWriter, config: BackgroundConfig): void {
  const serialized = JSON.stringify(normalizeBackgroundConfig(config));
  if (typeof storage.trySetItem === 'function') {
    storage.trySetItem(BACKGROUND_STORAGE_KEY, serialized);
    return;
  }
  try {
    storage.setItem(BACKGROUND_STORAGE_KEY, serialized);
  } catch (storageError) {
    console.debug('[background] 写入外观缓存失败', storageError);
  }
}

function clearDocumentBackground(rootElement: HTMLElement): void {
  if (rootElement.dataset) {
    delete rootElement.dataset.bgActive;
    delete rootElement.dataset.bgScope;
    delete rootElement.dataset.bgBlurred;
    delete rootElement.dataset.bgScrim;
  }
  rootElement.style?.removeProperty?.('--pilot-bg-image');
  rootElement.style?.removeProperty?.('--pilot-bg-blur');
  rootElement.style?.removeProperty?.('--pilot-bg-scrim-alpha');
}

function applyBlurAndScrim(target: HTMLElement, config: BackgroundConfig): void {
  const blurPx = clampNumber(config.blur, DEFAULT_BACKGROUND_CONFIG.blur, MIN_BLUR, MAX_BLUR);
  if (blurPx > 0) {
    target.dataset.bgBlurred = 'true';
    target.style.setProperty('--pilot-bg-blur', `${blurPx}px`);
  } else {
    delete target.dataset.bgBlurred;
    target.style.removeProperty('--pilot-bg-blur');
  }
  const scrimAlpha = computeBackgroundScrimAlpha(config.opacity);
  if (scrimAlpha > 0) {
    delete target.dataset.bgScrim;
    target.style.setProperty('--pilot-bg-scrim-alpha', String(scrimAlpha));
  } else {
    target.dataset.bgScrim = 'none';
    target.style.setProperty('--pilot-bg-scrim-alpha', '0');
  }
}

/**
 * 将背景图状态应用到文档根节点（关闭时彻底清理属性与变量，保证默认纯色界面零侵入）。
 *
 * @example
 * applyDocumentBackground(DEFAULT_BACKGROUND_CONFIG);
 */
export function applyDocumentBackground(config: BackgroundConfig, rootElement?: HTMLElement | null): void {
  const target = rootElement ?? (typeof document !== 'undefined' ? document.documentElement : null);
  if (!target || !target.style || !target.dataset) return;
  const imageUrl = resolveBackgroundImageUrl(config);
  if (!imageUrl) {
    clearDocumentBackground(target);
    return;
  }
  const safeUrl = imageUrl.replace(/["\\]/g, '\\$&');
  target.dataset.bgActive = 'true';
  target.dataset.bgScope = config.scope;
  target.style.setProperty('--pilot-bg-image', `url("${safeUrl}")`);
  applyBlurAndScrim(target, config);
}
