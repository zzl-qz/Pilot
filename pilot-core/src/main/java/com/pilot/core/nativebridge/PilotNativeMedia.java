package com.pilot.core.nativebridge;

import com.pilot.core.util.ImageFiles;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 进程内 Rust SIMD 图片编解码与缩放（image + fast_image_resize）桥接，原生支持 WebP/PNG/JPEG/GIF/BMP
 * <p>
 * 同时作为 ImageFiles.NativeImageCodec 的 ServiceLoader 实现，保持包依赖单向无环。
 */
public class PilotNativeMedia implements ImageFiles.NativeImageCodec {

    private static final int MAX_INPUT_BYTES = 32 * 1024 * 1024; // 单张图片原生编解码输入上限（32 MiB）

    public PilotNativeMedia() {
    }

    @Override
    public Optional<ImageFiles.Inspection> inspectImage(byte[] bytes) {
        return inspect(bytes);
    }

    @Override
    public Optional<ImageFiles.Normalization> normalizeImage(byte[] bytes, int maxDimension, int targetBytes,
                                                             int hardLimitBytes) {
        return normalize(bytes, maxDimension, targetBytes, hardLimitBytes);
    }

    /**
     * 校验图片完整性并解码尺寸（支持原生 WebP/PNG/JPEG/GIF/BMP，含像素炸弹上限保护）
     */
    public static Optional<ImageFiles.Inspection> inspect(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_INPUT_BYTES || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }

        // 转成 Base64 传给 Rust 解码校验魔数与像素尺寸，超过 32 MiB 或原生不可用直接回退纯 Java
        String b64 = Base64.getEncoder().encodeToString(bytes);
        return PilotNativeLibrary.call("media.inspect", Map.of("base64", b64)).map(data -> {
            if (!data.path("valid").asBoolean(false)) {
                return new ImageFiles.Inspection(false, null, 0, 0, false, data.path("reason").asString("图片数据无效"));
            }
            return new ImageFiles.Inspection(
                    true,
                    data.path("detected_mime").asString(""),
                    data.path("width").asInt(0),
                    data.path("height").asInt(0),
                    data.path("needs_transcode").asBoolean(false),
                    "");
        });
    }

    /**
     * 使用 SIMD Lanczos3 将图片标准化缩放并重编码为受控体积的 PNG 或 JPEG（含 WebP 自动转码缩放）
     */
    public static Optional<ImageFiles.Normalization> normalize(byte[] bytes, int maxDimension, int targetBytes,
                                                               int hardLimitBytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_INPUT_BYTES || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }

        // 组装缩放尺寸与目标/硬上限体积参数，交由 Rust SIMD 引擎处理
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("base64", Base64.getEncoder().encodeToString(bytes));
        req.put("max_dimension", Math.max(0, maxDimension));
        req.put("target_bytes", Math.max(0, targetBytes));
        req.put("hard_limit_bytes", Math.max(0, hardLimitBytes));

        // 原生明确拒绝（ok=false）保留失败原因返回；若返回体 Base64 解码异常则返回空让调用方回退
        return PilotNativeLibrary.call("media.normalize", req).flatMap(data -> {
            if (!data.path("ok").asBoolean(false)) {
                return Optional.of(new ImageFiles.Normalization(
                        false, null, null, null, 0, 0, false, data.path("reason").asString("图片标准化失败")));
            }
            byte[] decoded = decodeBase64Safe(data.path("base64").asString(""));
            if (decoded == null || decoded.length == 0) {
                return Optional.empty();
            }
            return Optional.of(new ImageFiles.Normalization(
                    true,
                    decoded,
                    data.path("mime_type").asString(""),
                    data.path("extension").asString(""),
                    data.path("width").asInt(0),
                    data.path("height").asInt(0),
                    data.path("reencoded").asBoolean(false),
                    ""));
        });
    }

    // 容错 Base64 解码，遇到空串或非法字符返回 null
    private static byte[] decodeBase64Safe(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
