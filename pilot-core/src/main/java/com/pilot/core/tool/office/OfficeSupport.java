package com.pilot.core.tool.office;

import com.pilot.core.message.Attachment;
import com.pilot.core.tool.runtime.ToolArtifacts;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.openxml4j.util.ZipSecureFile;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import tools.jackson.databind.JsonNode;

import javax.imageio.ImageIO;
import java.awt.Font;
import java.awt.GraphicsEnvironment;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * office 与 read_file 共用的限额校验、OOXML 安全加固、PDF 渲染辅助与四类文档纯文本抽取
 */
public final class OfficeSupport {

    static final long MAX_SPEC_BYTES = 2_000_000L; // 规格 JSON 文件大小上限
    static final long MAX_OFFICE_BYTES = 20_000_000L; // Office/PDF 文件大小上限
    static final int MAX_TEXT_CHARS = 30_000; // 纯文本读回最大字符数
    static final int MAX_INSPECT_CHARS = 24_000; // inspect JSON 展示最大字符数
    static final int MAX_BLOCKS = 400; // 单文档允许的内容块数量上限
    static final int MAX_TABLE_CELLS = 5_000; // 单文档表格单元格总数上限
    static final int MAX_TEXT_LENGTH = 20_000; // 单个文本块字符数上限

    private static volatile boolean zipHardened; // OOXML zip 防护初始化标记
    private static volatile boolean fontRegistered; // AWT 中文字体注册初始化标记

    private OfficeSupport() {
    }

    /**
     * 显式收紧 OOXML zip 膨胀比、单条目大小、条目数与文本上限，防范 zip bomb
     */
    public static void hardenZip() {
        // 进程级只需加固一次，双重检查避免每次打开 OOXML 都抢类锁
        if (zipHardened) {
            return;
        }
        synchronized (OfficeSupport.class) {
            if (zipHardened) {
                return;
            }
            ZipSecureFile.setMinInflateRatio(Math.max(ZipSecureFile.getMinInflateRatio(), 0.01));
            ZipSecureFile.setMaxEntrySize(50L * 1024 * 1024);
            ZipSecureFile.setMaxFileCount(10_000L);
            ZipSecureFile.setMaxTextSize(10L * 1024 * 1024);
            zipHardened = true;
        }
    }

    /**
     * 将超大尺寸 PDF 页面的渲染 DPI 限制在安全像素边界内，防止单页光栅化 OOM
     */
    public static float boundedPdfDpi(PDPage page, float requestedDpi) {
        PDRectangle mediaBox = page.getMediaBox();
        if (mediaBox == null) {
            return requestedDpi;
        }

        // 优先取更小的有效裁剪框，并把 90/270 度旋转后的宽高对调回来
        PDRectangle box = mediaBox;
        PDRectangle cropBox = page.getCropBox();
        if (cropBox != null && cropBox.getWidth() > 0 && cropBox.getHeight() > 0
                && (cropBox.getWidth() < mediaBox.getWidth() || cropBox.getHeight() < mediaBox.getHeight())) {
            box = cropBox;
        }
        double width = Math.max(1.0, box.getWidth());
        double height = Math.max(1.0, box.getHeight());
        int rotation = Math.floorMod(page.getRotation(), 360);
        if (rotation == 90 || rotation == 270) {
            double swap = width;
            width = height;
            height = swap;
        }

        // 同时卡住单边 <= 8192px 且总像素 <= 3200 万，防止超大工程图纸把 JVM 画 OOM
        double pixelsPerPoint = requestedDpi / 72.0;
        double scale = Math.min(1.0, Math.min(8192.0 / (width * pixelsPerPoint), 8192.0 / (height * pixelsPerPoint)));
        scale = Math.min(scale, Math.sqrt(32_000_000.0 / (width * height * pixelsPerPoint * pixelsPerPoint)));
        return (float) (requestedDpi * scale);
    }

    /**
     * 安全格式化单元格文本：公式求值异常或遇到循环引用时降级返回原始公式文本
     */
    public static String safeCellText(Cell cell, DataFormatter formatter, FormulaEvaluator evaluator) {
        if (cell.getCellType() != CellType.FORMULA) {
            return formatter.formatCellValue(cell).strip();
        }
        try {
            // POI 遇到循环引用会返回带 ~CIRCULAR~ 标记的字符串，此时退回展示公式原文
            String value = formatter.formatCellValue(cell, evaluator).strip();
            return value.contains("~CIRCULAR~") ? "=" + cell.getCellFormula() : value;
        } catch (IllegalArgumentException failure) {
            if (failure.getMessage() != null && failure.getMessage().startsWith("单元格计算错误：")) {
                throw failure;
            }
            return "=" + cell.getCellFormula();
        } catch (RuntimeException | StackOverflowError failure) {
            return "=" + cell.getCellFormula();
        }
    }

    // 用安全限幅后的 DPI 渲染单页 PDF（默认图像格式）
    public static BufferedImage renderPdfPage(PDFRenderer renderer, PDPage page, int pageIndex, float requestedDpi)
            throws IOException {
        return renderer.renderImageWithDPI(pageIndex, boundedPdfDpi(page, requestedDpi));
    }

    // 用安全限幅后的 DPI 渲染单页 PDF（指定色彩模式，如 RGB）
    public static BufferedImage renderPdfPage(PDFRenderer renderer, PDPage page, int pageIndex, float requestedDpi,
            ImageType imageType) throws IOException {
        return renderer.renderImageWithDPI(pageIndex, boundedPdfDpi(page, requestedDpi), imageType);
    }

    /**
     * PDF 逐页渲染结果：输出目录、实际成功渲染的页数以及附带图片（跨包公共契约，保留 Java record）
     */
    public record RenderedPdf(Path directory, int renderedPages, List<Attachment> images) {
    }

    /**
     * 基于绝对路径、文件大小、最后修改时间与总页数生成稳定的 PDF 渲染缓存键，避免覆盖或页数碰撞
     */
    public static String pdfCacheKey(Path file, int pages) throws IOException {
        MessageDigest sha = Sha256.newDigest();
        sha.update(file.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8));
        sha.update((byte) 0);
        sha.update(Long.toString(Files.size(file)).getBytes(StandardCharsets.UTF_8));
        sha.update((byte) 0);
        sha.update(Long.toString(Files.getLastModifiedTime(file).toMillis()).getBytes(StandardCharsets.UTF_8));
        sha.update((byte) 0);
        sha.update(Integer.toString(pages).getBytes(StandardCharsets.UTF_8));
        return Sha256.finishHex(sha).substring(0, 32);
    }

    /**
     * 解析 PDF 页码或范围（如 {@code "3"}、{@code "2-5"}）；clampUpper 为 true 时自动裁剪上界，否则拒绝
     */
    public static int[] parsePageRange(Object rawValue, int total, int defaultPages, int maxPages, boolean clampUpper) {
        if (rawValue == null || rawValue.toString().isBlank()) {
            return new int[]{1, Math.min(total, defaultPages)};
        }

        // 支持单页 "3" 或闭区间 "2-5" 两种格式，非数字直接给明确示例报错
        String text = rawValue.toString().strip();
        int start;
        int end;
        try {
            int dash = text.indexOf('-');
            if (dash < 0) {
                start = end = Integer.parseInt(text);
            } else {
                start = Integer.parseInt(text.substring(0, dash).strip());
                end = Integer.parseInt(text.substring(dash + 1).strip());
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("pages 必须是页码或范围，例如 \"3\" 或 \"2-5\"");
        }

        // 校验起止合法性：阅读场景允许自动截断上界，精确渲染场景则直接拒掉越界范围
        Checks.isTrue(start >= 1 && end >= start && start <= total, "pages 超出范围: " + text);
        if (clampUpper) {
            end = Math.min(end, Math.min(total, start + maxPages - 1));
        } else {
            Checks.isTrue(end <= total && end - start + 1 <= maxPages, "pages 超出范围: " + text);
        }
        return new int[]{start, end};
    }

    /**
     * PDF 逐页渲染配置选项（跨包公共契约，保留 Java record）
     */
    public record PdfRenderOptions(String artifactPrefix, float dpi, long maxPngBytes, int maxImages,
            boolean stopAtMaxImages) {
    }

    /**
     * 按闭区间逐页渲染 PDF 到产物目录（按内容摘要去重），并按上限返回图片附件
     */
    public static RenderedPdf renderPdfPages(PDDocument document, Path source, int[] range, PdfRenderOptions options)
            throws IOException {
        Path dir = ToolArtifacts.directory(options.artifactPrefix() + pdfCacheKey(source, document.getNumberOfPages()));
        PDFRenderer renderer = new PDFRenderer(document);
        List<Attachment> images = new ArrayList<>();
        int rendered = 0;

        // 逐页落盘为 PNG，单张超体积上限的直接删掉跳过，仅把前 maxImages 张挂成附件返回
        for (int page = range[0]; page <= range[1]; page++) {
            if (options.stopAtMaxImages() && images.size() >= options.maxImages()) {
                break;
            }
            BufferedImage image = renderPdfPage(renderer, document.getPage(page - 1), page - 1, options.dpi());
            Path png = dir.resolve("page-" + page + ".png");
            if (!ImageIO.write(image, "png", png.toFile()) || Files.size(png) > options.maxPngBytes()) {
                Files.deleteIfExists(png);
                continue;
            }
            rendered++;
            if (images.size() < options.maxImages()) {
                images.add(new Attachment(source.getFileName() + " 第 " + page + " 页", "image/png", png.toString()));
            }
        }
        return new RenderedPdf(dir, rendered, List.copyOf(images));
    }

    // 确认目标必须是普通文件且大小不超上限，防误读目录或超大文件
    static void bounded(Path file, long limit) throws IOException {
        Checks.isTrue(Files.isRegularFile(file) && Files.size(file) <= limit, "文件不存在或超过大小限制 " + limit);
    }

    // 校验规格 JSON 里的数组字段存在且长度落在允许区间
    static void requireArray(JsonNode node, int min, int max, String field) {
        Checks.isTrue(node.isArray() && node.size() >= min && node.size() <= max, field + " 数量须为 " + min + "–" + max);
    }

    /**
     * 显式读取规格 JSON 字符串字段，校验类型与最大长度上限
     */
    static String text(JsonNode node, String field, int maxLength, boolean required) {
        JsonNode value = node == null ? null : node.path(field);
        if (value == null || value.isNull() || value.isMissingNode()) {
            Checks.isTrue(!required, "缺少字段 " + field);
            return "";
        }
        Checks.isTrue(value.isString(), field + " 必须是字符串");
        String text = value.asString();
        Checks.isTrue(text.length() <= maxLength, field + " 超过 " + maxLength + " 字符上限");
        return text;
    }

    static String extension(Path file) {
        return FileNames.dotExtension(file);
    }

    // 判断是否为三种基于 zip 的 OOXML 文档（xlsx/pptx/docx）
    public static boolean isOoxml(Path file) {
        return switch (extension(file)) {
            case ".xlsx", ".pptx", ".docx" -> true;
            default -> false;
        };
    }

    static boolean isSupported(Path file) {
        return isOoxml(file) || ".pdf".equals(extension(file));
    }

    /**
     * 独立读回：把四类二进制文档抽成可核对的纯文本，不还原排版
     */
    public static String extractText(Path file) throws IOException {
        hardenZip();
        bounded(file, MAX_OFFICE_BYTES);
        String out = switch (extension(file)) {
            case ".xlsx" -> spreadsheetText(file);
            case ".pptx" -> presentationText(file);
            case ".docx" -> documentText(file);
            case ".pdf" -> pdfText(file);
            default -> throw new IllegalArgumentException("不支持的文本抽取格式：" + extension(file));
        };
        return out.length() > MAX_TEXT_CHARS ? out.substring(0, MAX_TEXT_CHARS) + "\n（文本已截断）" : out;
    }

    // 按工作表抽取 xlsx 纯文本，公式尽量算出结果，算不动再退回公式原文
    private static String spreadsheetText(Path file) throws IOException {
        StringBuilder out = new StringBuilder();
        hardenZip();
        try (InputStream in = Files.newInputStream(file); XSSFWorkbook book = new XSSFWorkbook(in)) {
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            FormulaEvaluator evaluator = book.getCreationHelper().createFormulaEvaluator();
            for (Sheet sheet : book) {
                appendSheetText(out, sheet, formatter, evaluator);
            }
        }
        return out.toString();
    }

    private static void appendSheetText(StringBuilder out, Sheet sheet, DataFormatter formatter,
                                        FormulaEvaluator evaluator) {
        out.append("[sheet] ").append(sheet.getSheetName()).append('\n');
        for (Row row : sheet) {
            out.append(formatRowText(row, formatter, evaluator)).append('\n');
        }
    }

    private static String formatRowText(Row row, DataFormatter formatter, FormulaEvaluator evaluator) {
        List<String> values = new ArrayList<>();
        for (Cell cell : row) {
            values.add(safeCellText(cell, formatter, evaluator));
        }
        return String.join(" | ", values);
    }

    // 按页顺序抽出 pptx 里所有文本框的纯文本
    private static String presentationText(Path file) throws IOException {
        StringBuilder out = new StringBuilder();
        hardenZip();
        try (InputStream in = Files.newInputStream(file); XMLSlideShow deck = new XMLSlideShow(in)) {
            for (XSLFSlide slide : deck.getSlides()) {
                appendSlideText(out, slide);
            }
        }
        return out.toString();
    }

    private static void appendSlideText(StringBuilder out, XSLFSlide slide) {
        out.append("[slide ").append(slide.getSlideNumber()).append("]\n");
        for (XSLFShape shape : slide.getShapes()) {
            if (shape instanceof XSLFTextShape textShape) out.append(textShape.getText()).append('\n');
        }
    }

    // 按文档原本的段落与表格交错顺序抽出 docx 纯文本
    private static String documentText(Path file) throws IOException {
        StringBuilder out = new StringBuilder();
        hardenZip();
        try (InputStream in = Files.newInputStream(file); XWPFDocument document = new XWPFDocument(in)) {
            for (IBodyElement element : document.getBodyElements()) {
                appendBodyElement(out, element);
            }
        }
        return out.toString();
    }

    // 把 Word 正文里的单个段落或整张表格追加到纯文本缓冲
    private static void appendBodyElement(StringBuilder out, IBodyElement element) {
        if (element instanceof XWPFParagraph paragraph) {
            out.append(paragraph.getText()).append('\n');
            return;
        }
        if (!(element instanceof XWPFTable table)) return;
        for (XWPFTableRow row : table.getRows()) {
            out.append(formatDocxRow(row)).append('\n');
        }
    }

    private static String formatDocxRow(XWPFTableRow row) {
        List<String> cells = new ArrayList<>();
        for (XWPFTableCell cell : row.getTableCells()) {
            cells.add(cell.getText());
        }
        return String.join(" | ", cells);
    }

    // 抽取 PDF 前 10 页纯文本并附带总页数头
    private static String pdfText(Path file) throws IOException {
        try (PDDocument document = Loader.loadPDF(file.toFile())) {
            int pages = document.getNumberOfPages();
            if (pages == 0) {
                return "[pdf] 0 页\n";
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(Math.min(10, pages));
            return "[pdf] 共 " + pages + " 页\n" + stripper.getText(document);
        }
    }

    /**
     * AWT 渲染 PPT 时尽力注册一份系统中文 TrueType 字体；失败不影响回退与明确提示
     */
    static void ensureCjkFontRegistered() {
        if (fontRegistered) {
            return;
        }
        synchronized (OfficeSupport.class) {
            if (fontRegistered) {
                return;
            }
            fontRegistered = true;
            for (Path candidate : OfficeFonts.systemCandidates()) {
                if (!Files.isRegularFile(candidate) || candidate.toString().toLowerCase(Locale.ROOT).endsWith(".ttc")) {
                    continue;
                }
                try (InputStream in = Files.newInputStream(candidate)) {
                    Font font = Font.createFont(Font.TRUETYPE_FONT, in);
                    GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(font);
                    return;
                } catch (Exception ignored) {
                    // 字体不可用属于能力缺失，不中断渲染；结果文本会提示核对缺字
                }
            }
        }
    }
}
