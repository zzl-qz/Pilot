package com.pilot.core.nativebridge;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 进程内 Rust 嵌入式 typst 出版级 PDF 排版引擎桥接
 * <p>
 * 通过 pdf.render_document 能力将结构化块、章节或 Markdown 直接编译为含页眉页脚、页码、
 * 跨页表头与 CJK 断行的高质量 PDF（零外部 CLI 依赖）。
 */
@Slf4j
public final class PilotNativePdf {

    private static final byte[] PDF_MAGIC = "%PDF-".getBytes(StandardCharsets.US_ASCII); // PDF 文件头魔数

    public record BlockSpec(String type, String text, Integer level, List<List<String>> rows, String language) {
    }

    public record RenderRequest(String title, String subtitle, String author, String markdown, List<BlockSpec> blocks,
                                String pageSize, Double marginMm, Boolean toc, List<String> fontPaths,
                                List<Integer> renderPngPages) {
    }

    public record RenderedPngPage(int page, byte[] pngBytes, int width, int height) {
    }

    public record RenderResult(byte[] pdfBytes, int pages, String engine, List<String> fontsLoaded, boolean cjkReady,
                               List<RenderedPngPage> pngPages) {
    }

    private PilotNativePdf() {
    }

    /**
     * 原生 PDF 排版引擎当前是否可用
     */
    public static boolean isAvailable() {
        return PilotNativeLibrary.isAvailable();
    }

    /**
     * 调用 Rust 嵌入式 Typst 编译文档并返回 PDF 字节与元数据；不可用或失败时返回空以供回退
     */
    public static Optional<RenderResult> renderDocument(RenderRequest request) {
        if (request == null || !PilotNativeLibrary.isAvailable()) {
            return Optional.empty();
        }
        Map<String, Object> payload = toPayload(request);
        return PilotNativeLibrary.call("pdf.render_document", payload).flatMap(PilotNativePdf::parseResponse);
    }

    private static Map<String, Object> toPayload(RenderRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>();
        putIfNonBlank(payload, "title", request.title());
        putIfNonBlank(payload, "subtitle", request.subtitle());
        putIfNonBlank(payload, "author", request.author());
        putIfNonBlank(payload, "markdown", request.markdown());
        putIfNonBlank(payload, "page_size", request.pageSize());
        if (request.marginMm() != null) {
            payload.put("margin_mm", request.marginMm());
        }
        if (request.toc() != null) {
            payload.put("toc", request.toc());
        }
        if (request.fontPaths() != null && !request.fontPaths().isEmpty()) {
            payload.put("font_paths", request.fontPaths());
        }
        if (request.renderPngPages() != null && !request.renderPngPages().isEmpty()) {
            payload.put("render_png_pages", request.renderPngPages());
        }
        if (request.blocks() != null && !request.blocks().isEmpty()) {
            List<Map<String, Object>> blockMaps = new ArrayList<>(request.blocks().size());
            for (BlockSpec block : request.blocks()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", block.type());
                putIfNonBlank(item, "text", block.text());
                if (block.level() != null) {
                    item.put("level", block.level());
                }
                if (block.rows() != null && !block.rows().isEmpty()) {
                    item.put("rows", block.rows());
                }
                putIfNonBlank(item, "language", block.language());
                blockMaps.add(item);
            }
            payload.put("blocks", blockMaps);
        }
        return payload;
    }

    private static Optional<RenderResult> parseResponse(JsonNode data) {
        byte[] pdfBytes = decodeBase64(data.path("pdf_base64").asString(""));
        if (!hasPdfMagic(pdfBytes)) {
            log.debug("原生 pdf.render_document 返回的 PDF 字节无效");
            return Optional.empty();
        }
        int pages = data.path("pages").asInt(0);
        if (pages <= 0) {
            return Optional.empty();
        }
        String engine = data.path("engine").asString("typst");
        boolean cjkReady = data.path("cjk_ready").asBoolean(false);
        List<String> fontsLoaded = new ArrayList<>();
        for (JsonNode item : data.path("fonts_loaded")) {
            String name = item.asString("").strip();
            if (!name.isEmpty()) {
                fontsLoaded.add(name);
            }
        }
        List<RenderedPngPage> pngPages = parsePngPages(data.path("png_pages"));
        return Optional.of(new RenderResult(pdfBytes, pages, engine, List.copyOf(fontsLoaded), cjkReady, pngPages));
    }

    private static List<RenderedPngPage> parsePngPages(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<RenderedPngPage> out = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            byte[] png = decodeBase64(item.path("base64").asString(""));
            if (png != null && png.length > 0) {
                out.add(new RenderedPngPage(
                        item.path("page").asInt(0),
                        png,
                        item.path("width").asInt(0),
                        item.path("height").asInt(0)));
            }
        }
        return List.copyOf(out);
    }

    private static boolean hasPdfMagic(byte[] bytes) {
        if (bytes == null || bytes.length < PDF_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < PDF_MAGIC.length; i++) {
            if (bytes[i] != PDF_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] decodeBase64(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return Base64.getDecoder().decode(raw);
        } catch (IllegalArgumentException e) {
            log.debug("解码原生 PDF base64 失败：{}", e.getMessage());
            return null;
        }
    }

    private static void putIfNonBlank(Map<String, Object> target, String key, String value) {
        if (value != null && !value.isBlank()) {
            target.put(key, value);
        }
    }
}
