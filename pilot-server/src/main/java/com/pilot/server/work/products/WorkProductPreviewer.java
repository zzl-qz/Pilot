package com.pilot.server.work.products;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;

import com.pilot.core.util.FileNames;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

import lombok.extern.slf4j.Slf4j;

/**
 * 成果媒体类型识别、内联文件名归一化与多格式预览渲染工具。
 */
@Slf4j
final class WorkProductPreviewer {

    private static final int PREVIEW_CHARS = 60_000; // 常规文本与 PDF 预览字符上限
    private static final int INTERACTIVE_PREVIEW_CHARS = 256_000; // HTML/SVG 交互沙箱预览字符上限
    private static final int MAX_PDF_PREVIEW_PAGES = 5; // PDF 文本预览最多提取页数
    private static final Map<String, String> MEDIA_TYPES = Map.ofEntries(Map.entry("md", "text/markdown"),
        Map.entry("txt", "text/plain"), Map.entry("csv", "text/csv"), Map.entry("json", "application/json"),
        Map.entry("html", "text/html"), Map.entry("htm", "text/html"), Map.entry("svg", "image/svg+xml"),
        Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
        Map.entry("webp", "image/webp"), Map.entry("pdf", "application/pdf"),
        Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation")); // 支持交付的文件扩展名与规范 MIME 映射
    private static final Set<String> OFFICE_DOWNLOAD_EXTENSIONS = Set.of("docx", "xlsx", "pptx"); // 仅支持下载查看的 Office 文档扩展名
    private static final Set<String> RASTER_IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "webp"); // 支持图片预览的光栅图扩展名
    private static final Set<String> SAFE_INLINE_IMAGES = Set.of("image/png", "image/jpeg", "image/webp"); // 允许 HTTP 内联返回的光栅图 MIME

    private WorkProductPreviewer() {
    }

    /** 根据文件名扩展名查找规范媒体类型，不支持时返回 null。 */
    static String mediaTypeFor(String filename) {
        return MEDIA_TYPES.get(FileNames.extension(filename));
    }

    /** 根据文件名扩展名查找规范媒体类型，未命中时使用默认类型。 */
    static String mediaTypeOrDefault(String filename, String fallback) {
        return MEDIA_TYPES.getOrDefault(FileNames.extension(filename), fallback);
    }

    /** 仅允许光栅图片内联返回；HTML 与 SVG 一律走受限沙箱预览或附件下载，防同源脚本执行。 */
    static boolean isSafeInlineImage(String mediaType) {
        return mediaType != null && SAFE_INLINE_IMAGES.contains(mediaType.toLowerCase(Locale.ROOT));
    }

    /** 优先按产物文件扩展名归一化规范 MIME，避免历史记录缺失或被写成 octet-stream。 */
    static String rawMediaType(WorkProductService.Product product) {
        String fromExt = product == null ? null : mediaTypeFor(product.filename());
        if (fromExt != null) {
            return fromExt;
        }
        String declared = product == null ? "" : Copies.trimmed(product.mediaType()).toLowerCase(Locale.ROOT);
        if ("image/jpg".equals(declared)) {
            return "image/jpeg";
        }
        return declared.isEmpty() ? "application/octet-stream" : declared;
    }

    /** 规范化内联产物文件名，拦截控制字符与路径穿越，并补齐默认 Markdown 扩展名。 */
    static String sanitizeInlineFilename(String rawFilename, String artifactKind) {
        String candidate = Copies.trimmed(rawFilename);
        if (candidate.isEmpty()) candidate = defaultInlineFilename(artifactKind);
        String base = Path.of(candidate.replace('\\', '/')).getFileName().toString();
        Checks.isTrue(base.chars().noneMatch(Character::isISOControl) && !base.contains(".."), "文件名非法");
        if (!MEDIA_TYPES.containsKey(FileNames.extension(base))) base = base + ".md";
        return base;
    }

    private static String defaultInlineFilename(String artifactKind) {
        return switch (artifactKind) {
            case WorkProductService.ARTIFACT_IMPLEMENTATION_PLAN -> "implementation-plan.md";
            case WorkProductService.ARTIFACT_WALKTHROUGH -> "walkthrough.md";
            case WorkProductService.ARTIFACT_TASK_LIST -> "task-list.md";
            default -> "artifact.md";
        };
    }

    /** 按成果文件扩展名将快照字节流渲染为受限长度的预览对象。 */
    static WorkProductService.Preview render(WorkProductService.Product product, byte[] bytes) {
        String extension = FileNames.extension(product.filename());
        // 文档走下载，图片让页面单独取原图，这两类都不用把文件当文字读。
        if (OFFICE_DOWNLOAD_EXTENSIONS.contains(extension)) {
            return new WorkProductService.Preview("download", "", false, "此格式请下载后查看；下载内容与保存时的快照一致。");
        }
        if (RASTER_IMAGE_EXTENSIONS.contains(extension)) {
            return new WorkProductService.Preview("image", "", false, "图片预览内容与保存时的快照一致；可点击下载原图。");
        }
        if ("pdf".equals(extension)) {
            return renderPdf(product.filename(), bytes);
        }
        // HTML 和 SVG 可能带脚本，单独标明格式，让页面在受限环境里打开。
        if ("html".equals(extension) || "htm".equals(extension)) {
            return textPreview("html", new String(bytes, StandardCharsets.UTF_8), false,
                "交互 HTML 成果在受限沙箱内预览，预览内容与保存时的快照一致。", INTERACTIVE_PREVIEW_CHARS);
        }
        if ("svg".equals(extension)) {
            return textPreview("svg", new String(bytes, StandardCharsets.UTF_8), false,
                "矢量图成果在受限沙箱内预览，预览内容与保存时的快照一致。", INTERACTIVE_PREVIEW_CHARS);
        }
        return textPreview("md".equals(extension) ? "markdown" : "text", new String(bytes, StandardCharsets.UTF_8),
            false, "预览保存时的内容；引用已读取不代表结论已验证。", PREVIEW_CHARS);
    }

    /** 只提取前几页的文字，解析失败仍能下载原文件。 */
    private static WorkProductService.Preview renderPdf(String filename, byte[] bytes) {
        try (var document = Loader.loadPDF(bytes)) {
            PDFTextStripper reader = new PDFTextStripper();
            reader.setEndPage(Math.min(document.getNumberOfPages(), MAX_PDF_PREVIEW_PAGES));
            String text = reader.getText(document);
            return textPreview("text", text, document.getNumberOfPages() > MAX_PDF_PREVIEW_PAGES,
                "PDF 文本预览，最多显示前 5 页；扫描件或版式请下载原文件查看。", PREVIEW_CHARS);
        } catch (IOException e) {
            log.debug("PDF 文本预览提取失败，回退下载：filename={}", filename, e);
            return new WorkProductService.Preview("download", "", false, "PDF 无法提取文本，可能已加密或格式损坏，请下载核对。");
        }
    }

    private static WorkProductService.Preview textPreview(String format, String text, boolean truncated, String notice,
        int maxChars) {
        int end = Math.min(text.length(), maxChars);
        // 表情等字符可能占两个位置，切到中间时往回退一格，免得末尾出现乱码。
        if (end < text.length() && end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return new WorkProductService.Preview(format, text.substring(0, end), truncated || text.length() > end, notice);
    }
}
