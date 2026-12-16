use base64::engine::general_purpose::STANDARD as BASE64;
use base64::Engine;
use fast_image_resize::{images::Image, FilterType, IntoImageView, ResizeAlg, ResizeOptions, Resizer};
use image::codecs::jpeg::JpegEncoder;
use image::codecs::png::PngEncoder;
use image::{ColorType, DynamicImage, GenericImageView, ImageEncoder, ImageFormat, ImageReader};
use serde::{Deserialize, Serialize};
use std::io::Cursor;

const MAX_INPUT_BYTES: usize = 32 * 1024 * 1024;
const MAX_BASE64_INPUT_BYTES: usize = (MAX_INPUT_BYTES / 3 + 2) * 4;
const MAX_DECODE_DIMENSION: u32 = 16_384;
const MAX_DECODE_PIXELS: u64 = 64_000_000;
const MAX_DECODE_ALLOC_BYTES: u64 = 256 * 1024 * 1024;
const DEFAULT_MAX_DIMENSION: u32 = 2048;
const DEFAULT_TARGET_BYTES: usize = 2_000_000;
const DEFAULT_HARD_LIMIT_BYTES: usize = 4_500_000;
const SCALE_DIMENSIONS: [u32; 4] = [2048, 1536, 1024, 768];
const JPEG_QUALITIES: [u8; 4] = [78, 72, 60, 50];
// 当常规画质阶梯仍超出 hard_limit_bytes 时启用有界降级阶梯（如 4:4:4 JPEG 编码高频图遇严格体积预算）
const FALLBACK_SCALE_DIMENSIONS: [u32; 5] = [640, 512, 384, 256, 192];
const FALLBACK_JPEG_QUALITIES: [u8; 5] = [45, 40, 34, 28, 24];

#[derive(Deserialize)]
pub struct MediaInspectRequest {
    pub base64: String,
}

#[derive(Serialize)]
pub struct MediaInspectResponse {
    pub valid: bool,
    pub detected_mime: String,
    pub width: u32,
    pub height: u32,
    pub needs_transcode: bool,
    pub reason: String,
}

#[derive(Deserialize)]
pub struct MediaNormalizeRequest {
    pub base64: String,
    #[serde(default)]
    pub max_dimension: Option<u32>,
    #[serde(default)]
    pub target_bytes: Option<usize>,
    #[serde(default)]
    pub hard_limit_bytes: Option<usize>,
}

#[derive(Serialize)]
pub struct MediaNormalizeResponse {
    pub ok: bool,
    pub base64: String,
    pub mime_type: String,
    pub extension: String,
    pub width: u32,
    pub height: u32,
    pub reencoded: bool,
    pub reason: String,
}

fn inspect_fail(reason: &str) -> MediaInspectResponse {
    MediaInspectResponse {
        valid: false,
        detected_mime: String::new(),
        width: 0,
        height: 0,
        needs_transcode: false,
        reason: reason.to_string(),
    }
}

fn normalize_fail(reason: &str) -> MediaNormalizeResponse {
    MediaNormalizeResponse {
        ok: false,
        base64: String::new(),
        mime_type: String::new(),
        extension: String::new(),
        width: 0,
        height: 0,
        reencoded: false,
        reason: reason.to_string(),
    }
}

fn format_to_mime(fmt: ImageFormat) -> Option<(&'static str, bool)> {
    match fmt {
        ImageFormat::Png => Some(("image/png", false)),
        ImageFormat::Jpeg => Some(("image/jpeg", false)),
        ImageFormat::Gif => Some(("image/gif", false)),
        ImageFormat::WebP => Some(("image/webp", false)),
        ImageFormat::Bmp => Some(("image/bmp", true)),
        _ => None,
    }
}

fn decode_limits() -> image::Limits {
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(MAX_DECODE_DIMENSION);
    limits.max_image_height = Some(MAX_DECODE_DIMENSION);
    limits.max_alloc = Some(MAX_DECODE_ALLOC_BYTES);
    limits
}

fn validate_dimensions(w: u32, h: u32) -> Result<(), String> {
    if w == 0 || h == 0 {
        return Err("图片尺寸无效".to_string());
    }
    if w > MAX_DECODE_DIMENSION
        || h > MAX_DECODE_DIMENSION
        || (w as u64).saturating_mul(h as u64) > MAX_DECODE_PIXELS
    {
        return Err(format!("图片像素尺寸超出安全上限 ({w}x{h})"));
    }
    Ok(())
}

fn decode_bounded(bytes: &[u8]) -> Result<(ImageFormat, DynamicImage), String> {
    if bytes.is_empty() {
        return Err("图片文件为空".to_string());
    }
    if bytes.len() > MAX_INPUT_BYTES {
        return Err("图片体积超过安全上限".to_string());
    }
    let mut reader = ImageReader::new(Cursor::new(bytes))
        .with_guessed_format()
        .map_err(|e| format!("无法识别图片格式: {e}"))?;
    let fmt = reader
        .format()
        .ok_or_else(|| "文件头不是受支持的图片格式".to_string())?;
    if format_to_mime(fmt).is_none() {
        return Err("文件头不是受支持的图片格式".to_string());
    }
    reader.limits(decode_limits());
    let (w, h) = reader
        .into_dimensions()
        .map_err(|e| format!("读取图片尺寸失败: {e}"))?;
    validate_dimensions(w, h)?;

    let mut decode_reader = ImageReader::with_format(Cursor::new(bytes), fmt);
    decode_reader.limits(decode_limits());
    let decoded = decode_reader
        .decode()
        .map_err(|e| format!("图片解码失败或已截断: {e}"))?;
    let (dw, dh) = decoded.dimensions();
    validate_dimensions(dw, dh)?;
    Ok((fmt, decoded))
}

fn is_animated_webp(bytes: &[u8]) -> bool {
    if bytes.len() < 30 || &bytes[0..4] != b"RIFF" || &bytes[8..12] != b"WEBP" {
        return false;
    }
    &bytes[12..16] == b"VP8X" && (bytes[20] & 0x02) != 0
}

fn is_animated_gif(bytes: &[u8]) -> bool {
    if bytes.len() < 14 || (&bytes[0..6] != b"GIF89a" && &bytes[0..6] != b"GIF87a") {
        return false;
    }
    let mut gce_count = 0usize;
    let mut i = 0usize;
    while i + 7 < bytes.len() {
        // Graphic Control Extension: 0x21 0xF9 0x04 <4 bytes> 0x00 terminator
        if bytes[i] == 0x21 && bytes[i + 1] == 0xF9 && bytes[i + 2] == 0x04 && bytes[i + 7] == 0x00 {
            gce_count += 1;
            if gce_count >= 2 {
                return true;
            }
            i += 8;
        } else {
            i += 1;
        }
    }
    false
}

fn has_visible_transparency(img: &DynamicImage) -> bool {
    if !img.color().has_alpha() {
        return false;
    }
    let rgba = img.to_rgba8();
    rgba.pixels().any(|p| p[3] < 255)
}

fn resize_simd(img: &DynamicImage, max_dim: u32, preserve_alpha: bool) -> DynamicImage {
    let prepared = if preserve_alpha {
        DynamicImage::ImageRgba8(img.to_rgba8())
    } else {
        flatten_on_white(img)
    };
    resize_prepared_simd(&prepared, max_dim, preserve_alpha, FilterType::Lanczos3)
}

fn resize_prepared_simd(
    prepared: &DynamicImage,
    max_dim: u32,
    preserve_alpha: bool,
    filter: FilterType,
) -> DynamicImage {
    let (w, h) = prepared.dimensions();
    let max_side = w.max(h);
    if max_side <= max_dim {
        return prepared.clone();
    }
    let scale = (max_dim as f64) / (max_side as f64);
    let dst_w = (((w as f64) * scale).round().max(1.0) as u32).clamp(1, max_dim);
    let dst_h = (((h as f64) * scale).round().max(1.0) as u32).clamp(1, max_dim);

    let fallback_filter = match filter {
        FilterType::Bilinear => image::imageops::FilterType::Triangle,
        _ => image::imageops::FilterType::Lanczos3,
    };
    let pixel_type = match prepared.pixel_type() {
        Some(pt) => pt,
        None => return prepared.resize_exact(dst_w, dst_h, fallback_filter),
    };
    let mut dst_image = Image::new(dst_w, dst_h, pixel_type);
    let mut resizer = Resizer::new();
    let opts = ResizeOptions::new().resize_alg(ResizeAlg::Convolution(filter));
    if resizer.resize(prepared, &mut dst_image, &opts).is_ok() {
        if preserve_alpha {
            if let Some(buf) = image::RgbaImage::from_raw(dst_w, dst_h, dst_image.into_vec()) {
                return DynamicImage::ImageRgba8(buf);
            }
        } else if let Some(buf) = image::RgbImage::from_raw(dst_w, dst_h, dst_image.into_vec()) {
            return DynamicImage::ImageRgb8(buf);
        }
    }
    prepared.resize_exact(dst_w, dst_h, fallback_filter)
}

fn flatten_on_white(img: &DynamicImage) -> DynamicImage {
    if !img.color().has_alpha() {
        return DynamicImage::ImageRgb8(img.to_rgb8());
    }
    let rgba = img.to_rgba8();
    let (w, h) = rgba.dimensions();
    let mut rgb = image::RgbImage::new(w, h);
    for (x, y, px) in rgba.enumerate_pixels() {
        let a = px[3] as u32;
        let inv = 255 - a;
        let r = ((px[0] as u32 * a + 255 * inv) / 255) as u8;
        let g = ((px[1] as u32 * a + 255 * inv) / 255) as u8;
        let b = ((px[2] as u32 * a + 255 * inv) / 255) as u8;
        rgb.put_pixel(x, y, image::Rgb([r, g, b]));
    }
    DynamicImage::ImageRgb8(rgb)
}

fn encode_png(img: &DynamicImage) -> Option<Vec<u8>> {
    let rgba = img.to_rgba8();
    let (w, h) = rgba.dimensions();
    let mut buf = Vec::new();
    PngEncoder::new(&mut buf)
        .write_image(&rgba, w, h, ColorType::Rgba8.into())
        .ok()?;
    Some(buf)
}

fn encode_jpeg(img: &DynamicImage, quality: u8) -> Option<Vec<u8>> {
    let rgb = img.to_rgb8();
    let (w, h) = rgb.dimensions();
    let mut buf = Vec::new();
    JpegEncoder::new_with_quality(&mut buf, quality)
        .write_image(&rgb, w, h, ColorType::Rgb8.into())
        .ok()?;
    Some(buf)
}

pub fn inspect(req: &MediaInspectRequest) -> MediaInspectResponse {
    if req.base64.len() > MAX_BASE64_INPUT_BYTES {
        return inspect_fail("图片体积超过安全上限");
    }
    let Ok(bytes) = BASE64.decode(&req.base64) else {
        return inspect_fail("Base64 图片载荷非法");
    };
    match decode_bounded(&bytes) {
        Ok((fmt, img)) => {
            let (mime, needs_transcode) = format_to_mime(fmt).unwrap_or(("application/octet-stream", true));
            let (w, h) = img.dimensions();
            MediaInspectResponse {
                valid: true,
                detected_mime: mime.to_string(),
                width: w,
                height: h,
                needs_transcode,
                reason: String::new(),
            }
        }
        Err(reason) => inspect_fail(&reason),
    }
}

pub fn normalize(req: &MediaNormalizeRequest) -> MediaNormalizeResponse {
    if req.base64.len() > MAX_BASE64_INPUT_BYTES {
        return normalize_fail("图片体积超过安全上限");
    }
    let Ok(bytes) = BASE64.decode(&req.base64) else {
        return normalize_fail("Base64 图片载荷非法");
    };
    let (fmt, decoded) = match decode_bounded(&bytes) {
        Ok(pair) => pair,
        Err(reason) => return normalize_fail(&reason),
    };
    let (mime, _) = format_to_mime(fmt).unwrap_or(("application/octet-stream", true));
    let max_dim = req
        .max_dimension
        .filter(|&v| v > 0)
        .unwrap_or(DEFAULT_MAX_DIMENSION)
        .min(MAX_DECODE_DIMENSION);
    let target = req
        .target_bytes
        .filter(|&v| v > 0)
        .unwrap_or(DEFAULT_TARGET_BYTES)
        .min(MAX_INPUT_BYTES);
    let hard = req
        .hard_limit_bytes
        .filter(|&v| v > 0)
        .unwrap_or(DEFAULT_HARD_LIMIT_BYTES)
        .min(MAX_INPUT_BYTES)
        .max(target);

    let (w, h) = decoded.dimensions();
    if mime == "image/gif" && is_animated_gif(&bytes) && w.max(h) <= max_dim && bytes.len() <= target {
        return MediaNormalizeResponse {
            ok: true,
            base64: BASE64.encode(&bytes),
            mime_type: "image/gif".to_string(),
            extension: "gif".to_string(),
            width: w,
            height: h,
            reencoded: false,
            reason: String::new(),
        };
    }
    if mime == "image/webp" && is_animated_webp(&bytes) && w.max(h) <= max_dim && bytes.len() <= target {
        return MediaNormalizeResponse {
            ok: true,
            base64: BASE64.encode(&bytes),
            mime_type: "image/webp".to_string(),
            extension: "webp".to_string(),
            width: w,
            height: h,
            reencoded: false,
            reason: String::new(),
        };
    }

    if (mime == "image/png" || mime == "image/webp") && has_visible_transparency(&decoded) {
        let scaled = resize_simd(&decoded, max_dim, true);
        if let Some(png) = encode_png(&scaled) {
            if png.len() <= target {
                let (sw, sh) = scaled.dimensions();
                return MediaNormalizeResponse {
                    ok: true,
                    base64: BASE64.encode(&png),
                    mime_type: "image/png".to_string(),
                    extension: "png".to_string(),
                    width: sw,
                    height: sh,
                    reencoded: true,
                    reason: String::new(),
                };
            }
        }
    }

    let opaque = flatten_on_white(&decoded);
    let mut best: Option<(Vec<u8>, u32, u32)> = None;
    let initial_dim = max_dim.min(w.max(h));
    let initial = resize_prepared_simd(&opaque, initial_dim, false, FilterType::Lanczos3);
    if let Some(jpg) = encode_jpeg(&initial, 86) {
        let (sw, sh) = initial.dimensions();
        if jpg.len() <= target {
            return ok_jpeg(jpg, sw, sh);
        }
        best = Some((jpg, sw, sh));
    }

    for (step_dim, quality) in SCALE_DIMENSIONS.iter().zip(JPEG_QUALITIES.iter()) {
        let dim = max_dim.min(*step_dim);
        let scaled = resize_prepared_simd(&opaque, dim, false, FilterType::Lanczos3);
        if let Some(jpg) = encode_jpeg(&scaled, *quality) {
            let (sw, sh) = scaled.dimensions();
            if jpg.len() <= target {
                return ok_jpeg(jpg, sw, sh);
            }
            if best.as_ref().is_none_or(|b| jpg.len() < b.0.len()) {
                best = Some((jpg, sw, sh));
            }
        }
    }

    if let Some((jpg, sw, sh)) = best {
        if jpg.len() <= hard {
            return ok_jpeg(jpg, sw, sh);
        }
    }

    // 常规阶梯仍超硬上限时，改用 Bilinear 抑制高频振铃并继续有界降分辨率/质量，返回首个满足 hard_limit_bytes 的结果
    for (step_dim, quality) in FALLBACK_SCALE_DIMENSIONS
        .iter()
        .zip(FALLBACK_JPEG_QUALITIES.iter())
    {
        let dim = max_dim.min(*step_dim);
        let scaled = resize_prepared_simd(&opaque, dim, false, FilterType::Bilinear);
        if let Some(jpg) = encode_jpeg(&scaled, *quality) {
            if jpg.len() <= hard {
                let (sw, sh) = scaled.dimensions();
                return ok_jpeg(jpg, sw, sh);
            }
        }
    }

    normalize_fail("图片超过单图大小上限且无法自动压缩")
}

fn ok_jpeg(jpg: Vec<u8>, width: u32, height: u32) -> MediaNormalizeResponse {
    MediaNormalizeResponse {
        ok: true,
        base64: BASE64.encode(&jpg),
        mime_type: "image/jpeg".to_string(),
        extension: "jpg".to_string(),
        width,
        height,
        reencoded: true,
        reason: String::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn inspects_and_downscales_webp_and_png_with_simd() {
        // Create a 300x150 RGBA image and encode as WebP to verify native WebP decode + SIMD resize!
        let mut rgba = image::RgbaImage::new(300, 150);
        for (x, y, p) in rgba.enumerate_pixels_mut() {
            *p = image::Rgba([(x % 255) as u8, (y % 255) as u8, 128, 255]);
        }
        let mut webp_buf = Vec::new();
        DynamicImage::ImageRgba8(rgba)
            .write_to(&mut Cursor::new(&mut webp_buf), ImageFormat::WebP)
            .unwrap();
        let b64 = BASE64.encode(&webp_buf);

        let info = inspect(&MediaInspectRequest { base64: b64.clone() });
        assert!(info.valid, "WebP inspect failed: {}", info.reason);
        assert_eq!(info.detected_mime, "image/webp");
        assert_eq!(info.width, 300);
        assert_eq!(info.height, 150);

        let norm = normalize(&MediaNormalizeRequest {
            base64: b64,
            max_dimension: Some(120),
            target_bytes: Some(500_000),
            hard_limit_bytes: Some(1_000_000),
        });
        assert!(norm.ok, "WebP normalize failed: {}", norm.reason);
        assert_eq!(norm.width, 120);
        assert_eq!(norm.height, 60);
        assert_eq!(norm.mime_type, "image/jpeg");
        assert!(norm.reencoded);
    }

    #[test]
    fn rejects_corrupt_or_truncated_bytes() {
        let res = inspect(&MediaInspectRequest {
            base64: BASE64.encode(b"not a real image"),
        });
        assert!(!res.valid);
    }

    #[test]
    fn rejects_png_dimension_bomb_and_preserves_transparent_png() {
        // Minimal PNG header claiming 20000x20000 (exceeds MAX_DECODE_DIMENSION = 16384)
        let mut bomb = Vec::new();
        bomb.extend_from_slice(b"\x89PNG\r\n\x1a\n");
        bomb.extend_from_slice(&13u32.to_be_bytes());
        bomb.extend_from_slice(b"IHDR");
        bomb.extend_from_slice(&20_000u32.to_be_bytes());
        bomb.extend_from_slice(&20_000u32.to_be_bytes());
        bomb.extend_from_slice(&[8, 6, 0, 0, 0]); // 8-bit RGBA
        bomb.extend_from_slice(&0u32.to_be_bytes()); // dummy CRC
        let info = inspect(&MediaInspectRequest {
            base64: BASE64.encode(&bomb),
        });
        assert!(!info.valid);

        // Transparent PNG should remain PNG after normalize
        let mut rgba = image::RgbaImage::new(40, 40);
        for (x, y, p) in rgba.enumerate_pixels_mut() {
            let alpha = if (x + y) % 2 == 0 { 128 } else { 255 };
            *p = image::Rgba([20, 120, 220, alpha]);
        }
        let mut png_buf = Vec::new();
        DynamicImage::ImageRgba8(rgba)
            .write_to(&mut Cursor::new(&mut png_buf), ImageFormat::Png)
            .unwrap();
        let norm = normalize(&MediaNormalizeRequest {
            base64: BASE64.encode(&png_buf),
            max_dimension: Some(40),
            target_bytes: Some(500_000),
            hard_limit_bytes: Some(1_000_000),
        });
        assert!(norm.ok);
        assert_eq!(norm.mime_type, "image/png");
        assert_eq!(norm.extension, "png");

        // validate_dimensions rejects 0 and pixel-count bombs (10000x10000 = 100M > 64M)
        assert!(validate_dimensions(0, 10).is_err());
        assert!(validate_dimensions(10_000, 10_000).is_err());
        assert!(validate_dimensions(8_000, 8_000).is_ok());
    }

    #[test]
    fn compresses_high_frequency_image_within_tight_hard_limit_and_rejects_impossible_budget() {
        // 复现 1200x900 高频彩色斜线 PNG 在 15KB 软上限 / 50KB 硬上限下的压缩场景
        let mut rgba = image::RgbaImage::from_pixel(1200, 900, image::Rgba([0, 0, 255, 255]));
        for i in (0..600usize).step_by(4) {
            let color = image::Rgba([
                ((i * 37) % 255) as u8,
                ((i * 19) % 255) as u8,
                ((i * 73) % 255) as u8,
                255,
            ]);
            let x0 = i as i32;
            let x1 = (1199 - i) as i32;
            let steps = 900i32;
            for step in 0..steps {
                let x = (x0 + (x1 - x0) * step / (steps - 1)).clamp(0, 1199) as u32;
                let y = step as u32;
                rgba.put_pixel(x, y, color);
            }
        }
        let mut png_buf = Vec::new();
        DynamicImage::ImageRgba8(rgba)
            .write_to(&mut Cursor::new(&mut png_buf), ImageFormat::Png)
            .unwrap();
        let b64 = BASE64.encode(&png_buf);

        let norm = normalize(&MediaNormalizeRequest {
            base64: b64.clone(),
            max_dimension: Some(2048),
            target_bytes: Some(15_000),
            hard_limit_bytes: Some(50_000),
        });
        assert!(norm.ok, "high-frequency PNG should compress within 50KB: {}", norm.reason);
        assert_eq!(norm.mime_type, "image/jpeg");
        assert_eq!(norm.extension, "jpg");
        let jpg_bytes = BASE64.decode(&norm.base64).unwrap();
        assert!(jpg_bytes.len() <= 50_000, "encoded JPEG too large: {}", jpg_bytes.len());
        assert!(jpg_bytes.len() < png_buf.len());
        let check = inspect(&MediaInspectRequest { base64: norm.base64 });
        assert!(check.valid, "reencoded JPEG must be decodable: {}", check.reason);

        // 不可满足的极小硬上限仍须诚实失败
        let impossible = normalize(&MediaNormalizeRequest {
            base64: b64,
            max_dimension: Some(2048),
            target_bytes: Some(128),
            hard_limit_bytes: Some(256),
        });
        assert!(!impossible.ok);
        assert!(impossible.reason.contains("无法自动压缩"), "{}", impossible.reason);
    }
}
