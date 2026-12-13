// 已遵守 Clean Code 规范版本：v1.0
export const ACCENT_NAMES = ['sky', 'blue', 'violet', 'green', 'amber', 'rose'] as const;

export type AccentName = (typeof ACCENT_NAMES)[number];

export interface HslColor {
  readonly hue: number;
  readonly saturation: number;
  readonly lightness: number;
}

const SAMPLE_SIZE = 48;

function computeHue(
  channels: { readonly red: number; readonly green: number; readonly blue: number },
  delta: number,
  maxChannel: number
): number {
  if (delta === 0) return 0;
  let rawHue = 0;
  if (maxChannel === channels.red) rawHue = ((channels.green - channels.blue) / delta) % 6;
  else if (maxChannel === channels.green) rawHue = (channels.blue - channels.red) / delta + 2;
  else rawHue = (channels.red - channels.green) / delta + 4;
  const degrees = Math.round(rawHue * 60);
  return degrees < 0 ? degrees + 360 : degrees;
}

/**
 * 将 0–255 RGB 通道值转换为 HSL 色彩空间（色相 0–360，饱和度与亮度 0–1）。
 *
 * @example
 * const hsl = convertRgbToHsl(56, 189, 248);
 * // => { hue: 198, saturation: 0.93..., lightness: 0.59... }
 */
export function convertRgbToHsl(red: number, green: number, blue: number): HslColor {
  const redNorm = Math.max(0, Math.min(255, red)) / 255;
  const greenNorm = Math.max(0, Math.min(255, green)) / 255;
  const blueNorm = Math.max(0, Math.min(255, blue)) / 255;
  const maxChannel = Math.max(redNorm, greenNorm, blueNorm);
  const minChannel = Math.min(redNorm, greenNorm, blueNorm);
  const delta = maxChannel - minChannel;
  const lightness = (maxChannel + minChannel) / 2;
  const saturation = delta === 0 ? 0 : delta / (1 - Math.abs(2 * lightness - 1));
  const hue = computeHue({ red: redNorm, green: greenNorm, blue: blueNorm }, delta, maxChannel);
  return { hue, saturation, lightness };
}

/**
 * 按色相区间将 0–360 度色相映射为 Pilot 支持的 6 个强调色之一。
 *
 * @example
 * const accent = mapHueToAccent(275);
 * // => 'violet'
 */
export function mapHueToAccent(hueDegrees: number): AccentName {
  const normalized = ((hueDegrees % 360) + 360) % 360;
  if (normalized >= 325 || normalized < 18) return 'rose';
  if (normalized < 65) return 'amber';
  if (normalized < 175) return 'green';
  if (normalized < 218) return 'sky';
  if (normalized < 255) return 'blue';
  return 'violet';
}

function accumulatePixelVote(
  scores: Record<AccentName, number>,
  rgbaBytes: Uint8ClampedArray | number[],
  offset: number
): void {
  const alpha = rgbaBytes[offset + 3] ?? 255;
  if (alpha < 128) return;
  const hsl = convertRgbToHsl(rgbaBytes[offset], rgbaBytes[offset + 1], rgbaBytes[offset + 2]);
  if (hsl.saturation < 0.14 || hsl.lightness < 0.1 || hsl.lightness > 0.92) return;
  const weight = hsl.saturation * Math.max(0.15, 1 - Math.abs(hsl.lightness - 0.5) * 1.4);
  const accent = mapHueToAccent(hsl.hue);
  scores[accent] += weight;
}

/**
 * 从 RGBA 像素字节流中基于饱和度与中等亮度加权采样，选出最匹配的强调色（纯灰阶/透明回退天蓝）。
 *
 * @example
 * const accent = pickAccentFromPixels(new Uint8ClampedArray([120, 60, 220, 255]));
 * // => 'violet'
 */
export function pickAccentFromPixels(rgbaBytes: Uint8ClampedArray | number[]): AccentName {
  const scores: Record<AccentName, number> = { sky: 0, blue: 0, violet: 0, green: 0, amber: 0, rose: 0 };
  for (let i = 0; i + 3 < rgbaBytes.length; i += 4) {
    accumulatePixelVote(scores, rgbaBytes, i);
  }
  let bestAccent: AccentName = 'sky';
  let bestScore = 0;
  for (const candidate of ACCENT_NAMES) {
    if (scores[candidate] > bestScore) {
      bestScore = scores[candidate];
      bestAccent = candidate;
    }
  }
  return bestScore > 0 ? bestAccent : 'sky';
}

async function decodeImageSource(imageBlob: Blob): Promise<{ source: CanvasImageSource; close: () => void }> {
  if (typeof createImageBitmap === 'function') {
    const bitmap = await createImageBitmap(imageBlob);
    return { source: bitmap, close: () => bitmap.close() };
  }
  const objectUrl = URL.createObjectURL(imageBlob);
  const imageElement = new Image();
  try {
    await new Promise<void>((resolve, reject) => {
      imageElement.onload = () => resolve();
      imageElement.onerror = () => reject(new Error('Image element decode failed'));
      imageElement.src = objectUrl;
    });
    return { source: imageElement, close: () => URL.revokeObjectURL(objectUrl) };
  } catch (decodeError) {
    URL.revokeObjectURL(objectUrl);
    throw decodeError;
  }
}

async function sampleBlobAccent(canvasContext: CanvasRenderingContext2D, imageBlob: Blob): Promise<AccentName> {
  const decoded = await decodeImageSource(imageBlob);
  try {
    canvasContext.drawImage(decoded.source, 0, 0, SAMPLE_SIZE, SAMPLE_SIZE);
    const imageData = canvasContext.getImageData(0, 0, SAMPLE_SIZE, SAMPLE_SIZE);
    return pickAccentFromPixels(imageData.data);
  } finally {
    decoded.close();
  }
}

/**
 * 在浏览器内将图片缩放至 48x48 采样并计算推荐强调色；环境不支持或解码失败时返回 null。
 *
 * @example
 * const accent = await extractRecommendedAccentFromBlob(file);
 */
export async function extractRecommendedAccentFromBlob(imageBlob: Blob): Promise<AccentName | null> {
  if (typeof document === 'undefined' || typeof imageBlob !== 'object' || !imageBlob) return null;
  try {
    const canvas = document.createElement('canvas');
    canvas.width = SAMPLE_SIZE;
    canvas.height = SAMPLE_SIZE;
    const canvasContext = canvas.getContext('2d', { willReadFrequently: true });
    if (!canvasContext) return null;
    return await sampleBlobAccent(canvasContext, imageBlob);
  } catch (decodeError) {
    console.debug('[background-accent] 采样推荐强调色失败，将忽略推荐', decodeError);
    return null;
  }
}
