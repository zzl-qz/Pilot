package com.pilot.core.tool.file;

import com.pilot.core.message.Attachment;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.office.OfficeSupport;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.ImageFiles;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * {@link ReadFileTool} 的图片、PDF 与 Office 文本分支：图片原样交付、PDF 抽取文本（扫描件按页渲染图片）、Office 抽取纯文本
 */
final class MediaFileReader {

    static final long MAX_IMAGE_BYTES = 5L * 1024 * 1024; // 单张图片体积上限
    static final long MAX_PDF_BYTES = 32L * 1024 * 1024; // 单个 PDF 文件体积上限
    private static final int DEFAULT_PDF_PAGES = 10; // PDF 默认读取页数
    private static final int MAX_PDF_PAGES = 30; // PDF 单次最多读取页数
    private static final int MAX_PDF_TEXT_CHARS = 30_000; // PDF 抽取文本字符上限
    private static final int MAX_RENDERED_PAGES = 3; // 扫描件 PDF 最多渲染页数
    private static final float RENDER_DPI = 110f; // 扫描件 PDF 渲染分辨率

    private static final Map<String, String> IMAGE_TYPES = Map.of(
            "png", "image/png",
            "jpg", "image/jpeg",
            "jpeg", "image/jpeg",
            "gif", "image/gif",
            "webp", "image/webp");

    private MediaFileReader() {
    }

    static boolean isImage(Path file) {
        return IMAGE_TYPES.containsKey(FileNames.extension(file));
    }

    static boolean isPdf(Path file) {
        return "pdf".equals(FileNames.extension(file));
    }

    /**
     * Office 文档在 read_file 中走纯文本抽取，用于独立读回核对，不还原排版
     */
    static boolean isOfficeText(Path file) {
        return OfficeSupport.isOoxml(file);
    }

    /** 抽取 Office（docx/xlsx/pptx）纯文本内容，失败时引导改用专门的 office inspect 工具。 */
    static ToolResult readOfficeText(Path file, String display) {
        try {
            String text = OfficeSupport.extractText(file);
            return ToolResult.text("Office 文件 " + display + " 的抽取文本（仅用于内容核对，不含排版）\n" + text);
        } catch (IOException | RuntimeException e) {
            return ToolResult.text("ERROR: 无法抽取 Office 文件文本：" + e.getMessage()
                    + "；可用 office inspect 重新解析，或用 read_file 读取 PDF 文本");
        }
    }

    /** 校验图片体积与真实文件头，通过后把图片作为附件随工具结果一起交给多模态模型查看。 */
    static ToolResult readImage(Path file, String display) throws IOException {
        // 先拦住超大图片和 0 字节空文件，避免把无效字节读进内存
        long size = Files.size(file);
        if (size > MAX_IMAGE_BYTES) {
            return ToolResult.text("ERROR: 图片 " + display + " 有 " + size / 1024 + " KB，超过 "
                    + MAX_IMAGE_BYTES / 1024 + " KB 上限；请先缩小或裁剪后再读取。");
        }
        if (size == 0) {
            return ToolResult.text("ERROR: 图片文件为空: " + display);
        }

        // 用真实魔数检测图片格式与完整性，防止伪装后缀或损坏图片把上游接口打挂
        byte[] bytes = Files.readAllBytes(file);
        ImageFiles.Inspection info = ImageFiles.inspect(bytes);
        if (!info.valid()) {
            return ToolResult.text("ERROR: 图片 " + display + " 数据已损坏、不完整或并非有效图片（" + info.reason() + "），无法作为图片读取。");
        }

        String mime = info.detectedMime();
        String text = "图片 " + display + "（" + mime + "，" + Math.max(1, size / 1024) + " KB）。"
                + "图片内容附在本批工具结果之后的消息里，请直接观察，不要再用 read_file 重复读取。";
        return ToolResult.withImages(text,
                List.of(new Attachment(file.getFileName().toString(), mime, file.toAbsolutePath().toString())));
    }

    /** 按页范围读取 PDF：优先抽文本，抽不出文本（常见于扫描件）时退回按页渲染图片。 */
    static ToolResult readPdf(Path file, String display, Object pagesArg) throws IOException {
        long size = Files.size(file);
        if (size > MAX_PDF_BYTES) {
            return ToolResult.text("ERROR: PDF " + display + " 超过 " + MAX_PDF_BYTES / 1024 / 1024 + " MB 上限");
        }

        try (PDDocument document = Loader.loadPDF(file.toFile())) {
            int total = document.getNumberOfPages();
            if (total == 0) {
                return ToolResult.text("ERROR: PDF 没有页面: " + display);
            }
            int[] range;
            try {
                range = pageRange(pagesArg, total);
            } catch (IllegalArgumentException e) {
                return ToolResult.text("ERROR: " + e.getMessage() + "（PDF 共 " + total + " 页）");
            }

            // 优先抽取可选文本，文本为空时降级为按页渲染图片（适配扫描件）
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(range[0]);
            stripper.setEndPage(range[1]);
            String text = stripper.getText(document).strip();

            StringBuilder out = new StringBuilder("PDF ").append(display).append("：共 ").append(total)
                    .append(" 页，本次读取第 ").append(range[0]).append('-').append(range[1]).append(" 页");
            if (!text.isBlank()) return formatPdfTextResult(out, text, range[1], total);

            List<Attachment> images = render(document, file, range);
            if (images.isEmpty()) {
                return ToolResult.text("ERROR: PDF 没有可抽取的文本，且页面渲染失败: " + display);
            }
            out.append("\n没有可抽取的文本（可能是扫描件）。已渲染 ").append(images.size()).append(" 页为图片，附在本批工具结果之后的消息里。");
            return ToolResult.withImages(out.toString(), images);
        } catch (InvalidPasswordException e) {
            return ToolResult.text("ERROR: PDF 已加密，无法读取: " + display);
        }
    }

    private static ToolResult formatPdfTextResult(StringBuilder out, String text, int endPage, int total) {
        boolean cut = text.length() > MAX_PDF_TEXT_CHARS;
        out.append('\n').append(cut ? text.substring(0, MAX_PDF_TEXT_CHARS) : text);
        if (cut) out.append("\n… 文本已截断，缩小 pages 范围继续读取 …");
        if (endPage < total) {
            out.append("\n… 后续页未读取，用 pages=\"").append(endPage + 1).append('-')
                    .append(Math.min(total, endPage + DEFAULT_PDF_PAGES)).append("\" 继续 …");
        }
        return ToolResult.text(out.toString());
    }

    private static List<Attachment> render(PDDocument document, Path source, int[] range) throws IOException {
        return OfficeSupport.renderPdfPages(document, source, range,
                        new OfficeSupport.PdfRenderOptions("pdf/", RENDER_DPI, MAX_IMAGE_BYTES, MAX_RENDERED_PAGES, true))
                .images();
    }

    /**
     * 解析 {@code "3"}、{@code "2-5"}；缺省读前 10 页，单次最多 30 页
     */
    static int[] pageRange(Object value, int total) {
        return OfficeSupport.parsePageRange(value, total, DEFAULT_PDF_PAGES, MAX_PDF_PAGES, true);
    }
}
