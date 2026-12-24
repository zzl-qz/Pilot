package com.pilot.core.tool.office;

import com.pilot.core.nativebridge.PilotNativePdf;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.text.PDFTextStripper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * PDF 生成、检查与逐页渲染工具：优先调用 Rust 嵌入式 Typst 引擎，不可用时无缝回退 PDFBox
 */
final class OfficePdf {

    private static final ObjectMapper JSON = Jsons.mapper(); // 读回结果 JSON 序列化器
    private static final float LEFT = 50f; // A4 左边距（pt）
    private static final float RIGHT = 50f; // A4 右边距（pt）
    private static final float TOP = 790f; // A4 起始基线纵坐标（pt）
    private static final float BOTTOM = 50f; // A4 下边距（pt）
    private static final float LEADING = 16f; // 最小行距（pt）
    private static final float DPI = 110f; // render_pdf 输出分辨率
    private static final int MAX_PAGES = 40; // render_pdf 允许的最大页数
    private static final long MAX_PNG_BYTES = 5L * 1024 * 1024; // 单页渲染 PNG 大小上限
    private static final int MAX_MARKDOWN_CHARS = 200_000; // Markdown 源码最大字符数

    private OfficePdf() {
    }

    /**
     * 生成 PDF 文件并返回引擎与字体来源说明，便于调用方核对是否已完成 CJK 字体嵌入
     */
    static String create(Path target, JsonNode spec, PathValidator paths) throws IOException {
        String title = OfficeSupport.text(spec, "title", 500, false);
        String markdown = OfficeSupport.text(spec, "markdown", MAX_MARKDOWN_CHARS, false);
        List<OfficeBlocks.Block> blocks = spec.has("blocks") || markdown.isBlank()
                ? OfficeBlocks.parse(spec, "blocks")
                : List.of();
        String configuredFont = OfficeSupport.text(spec, "font_path", 500, false);
        List<Path> explicitFonts = configuredFont.isBlank()
                ? List.of()
                : OfficeFonts.candidates(paths, configuredFont);
        String combinedText = OfficeBlocks.allText(title, blocks) + markdown;
        boolean needsCjk = OfficeFonts.needsEmbeddedFont(combinedText);

        // 1. 优先尝试原生 Typst 引擎排版
        Optional<String> nativeResult = tryCreateWithTypst(
                target, spec, title, markdown, blocks, explicitFonts, needsCjk);
        if (nativeResult.isPresent()) {
            return nativeResult.get();
        }

        // 2. 回退到纯 Java PDFBox 排版
        List<OfficeBlocks.Block> fallbackBlocks = blocks.isEmpty() ? markdownToFallbackBlocks(markdown) : blocks;
        return createWithPdfBox(target, title, fallbackBlocks, paths, configuredFont, needsCjk);
    }

    // 尝试调用 Rust 内嵌 Typst 引擎排版，原生库不可用或没带 CJK 字体时返回 empty 交回 PDFBox
    private static Optional<String> tryCreateWithTypst(Path target, JsonNode spec, String title, String markdown,
            List<OfficeBlocks.Block> blocks, List<Path> explicitFonts, boolean needsCjk) throws IOException {
        if (!PilotNativePdf.isAvailable()) {
            return Optional.empty();
        }

        List<PilotNativePdf.BlockSpec> nativeBlocks = new ArrayList<>(blocks.size());
        for (OfficeBlocks.Block block : blocks) {
            nativeBlocks.add(new PilotNativePdf.BlockSpec(
                    block.getType(), block.getText(), block.getLevel(), block.getRows(), ""));
        }
        String subtitle = OfficeSupport.text(spec, "subtitle", 500, false);
        String author = OfficeSupport.text(spec, "author", 200, false);
        String pageSize = OfficeSupport.text(spec, "page_size", 32, false);
        Double marginMm = spec.path("margin_mm").isNumber() ? spec.path("margin_mm").asDouble() : null;
        Boolean toc = spec.path("toc").isBoolean() ? spec.path("toc").asBoolean() : null;
        List<String> fontPaths = explicitFonts.stream().map(p -> p.toAbsolutePath().toString()).toList();

        PilotNativePdf.RenderRequest request = new PilotNativePdf.RenderRequest(
                title, subtitle, author, markdown, nativeBlocks, pageSize, marginMm, toc, fontPaths, List.of());
        Optional<PilotNativePdf.RenderResult> rendered = PilotNativePdf.renderDocument(request);
        if (rendered.isEmpty()) {
            return Optional.empty();
        }

        PilotNativePdf.RenderResult result = rendered.get();
        if (needsCjk && !result.cjkReady()) {
            // 未加载到覆盖中文的字体时不静默交付缺字 PDF，交由 PDFBox 给出明确提示
            return Optional.empty();
        }
        Files.write(target, result.pdfBytes());
        String fontLabel = result.fontsLoaded().isEmpty()
                ? "Typst 内置字体"
                : String.join(", ", result.fontsLoaded().stream().limit(3).toList());
        return Optional.of("引擎=typst（原生排版，页数=" + result.pages() + "，字体=" + fontLabel
                + (needsCjk ? "，已嵌入 CJK" : "，纯 ASCII") + "）");
    }

    // 纯 Java PDFBox 兜底生成：纯 ASCII 直接用标准字体，含中文则逐个候选字体试写直到成功
    private static String createWithPdfBox(Path target, String title, List<OfficeBlocks.Block> blocks,
            PathValidator paths, String configuredFont, boolean needsCjk) throws IOException {
        if (!needsCjk) {
            return write(target, title, blocks, null);
        }

        List<Path> candidates = OfficeFonts.candidates(paths, configuredFont);
        Checks.isTrue(!candidates.isEmpty(), OfficeFonts.missingFontHint());
        // 字体存在不等于可加载或覆盖全部字形：逐个候选用独立文档试写，全失败才报错
        IOException last = null;
        for (Path candidate : candidates) {
            try {
                return write(target, title, blocks, candidate);
            } catch (IOException e) {
                last = e;
            }
        }
        throw new IllegalArgumentException(OfficeFonts.missingFontHint()
                + " 已尝试 " + candidates.size() + " 个字体，最后错误：" + (last == null ? "未知" : last.getMessage()));
    }

    // 当 Typst 不可用但调用方只给了 markdown 时，把最常见的标题和列表行粗略拆成块交给 PDFBox 兜底
    private static List<OfficeBlocks.Block> markdownToFallbackBlocks(String markdown) {
        List<OfficeBlocks.Block> out = new ArrayList<>();

        // 逐行按 Markdown 前缀归类成标题、要点或正文段，空行直接略过
        for (String line : markdown.replace("\r\n", "\n").split("\n")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith("# ")) {
                out.add(new OfficeBlocks.Block("heading", trimmed.substring(2).strip(), 1, List.of()));
            } else if (trimmed.startsWith("## ")) {
                out.add(new OfficeBlocks.Block("heading", trimmed.substring(3).strip(), 2, List.of()));
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                out.add(new OfficeBlocks.Block("bullet", trimmed.substring(2).strip(), 1, List.of()));
            } else {
                out.add(new OfficeBlocks.Block("paragraph", trimmed, 1, List.of()));
            }
        }
        if (out.isEmpty()) {
            out.add(new OfficeBlocks.Block("paragraph", markdown.strip(), 1, List.of()));
        }
        return out;
    }

    // 用指定字体打开一份全新 PDF 文档完成渲染和落盘，确保 TTC 字体句柄在 save 结束后才关闭
    private static String write(Path target, String title, List<OfficeBlocks.Block> blocks, Path fontPath)
            throws IOException {
        try (PDDocument document = new PDDocument();
             OfficeFonts.FontHandle handle = fontPath == null
                     ? OfficeFonts.standard()
                     : OfficeFonts.load(document, fontPath);
             OutputStream out = Files.newOutputStream(target)) {
            renderAndSaveDocument(document, handle.getFont(), title, blocks, out);
            return "字体=" + handle.getSource() + (fontPath == null ? "（纯 ASCII）" : "（已嵌入）");
        }
    }

    // 依次写入标题与各内容块，执行字体子集化后保存；把 PDFBox 缺字时的 IllegalArgumentException 转为 IOException 触发换字体重试
    private static void renderAndSaveDocument(PDDocument document, PDFont font, String title,
                                              List<OfficeBlocks.Block> blocks, OutputStream out) throws IOException {
        try {
            PageWriter writer = new PageWriter(document, font);
            if (!title.isBlank()) {
                writer.line(title, 18f);
                writer.line("", 11f);
            }
            writeBlocks(writer, blocks);
            writer.finish();

            // 嵌入字体要先做子集化再保存，避免整套十几兆中文字库原样打进 PDF
            if (font instanceof PDType0Font embedded && embedded.willBeSubset()) embedded.subset();
            document.save(out);
        } catch (IllegalArgumentException e) {
            throw new IOException("当前字体无法编码文本（可能缺少字形）：" + e.getMessage(), e);
        }
    }

    // 把各个内容块分发给 PageWriter 逐个排版
    private static void writeBlocks(PageWriter writer, List<OfficeBlocks.Block> blocks) throws IOException {
        for (OfficeBlocks.Block block : blocks) {
            switch (block.getType()) {
                case "heading" -> writer.line(block.getText(), block.getLevel() == 1 ? 16f : 13f);
                case "paragraph" -> writer.line(block.getText(), 11f);
                case "bullet" -> writer.line("• " + block.getText(), 11f);
                case "page_break" -> writer.newPage();
                case "table" -> writer.table(block.getRows());
                default -> throw new IllegalArgumentException("不支持的块类型：" + block.getType());
            }
        }
    }

    // 读回检查 PDF：返回页数与前 10 页纯文本摘要，确认文件没写坏
    static String inspect(Path file) throws IOException {
        OfficeSupport.bounded(file, OfficeSupport.MAX_OFFICE_BYTES);
        try (PDDocument document = Loader.loadPDF(file.toFile())) {
            int pages = document.getNumberOfPages();
            String text = extractPreviewText(document, pages);
            return JSON.writeValueAsString(Map.of(
                    "parsed", true,
                    "format", "pdf",
                    "pages", pages,
                    "text", text));
        }
    }

    // 最多抽取前 10 页文本做读回核对，避免超长 PDF 输出撑爆上下文
    private static String extractPreviewText(PDDocument document, int pages) throws IOException {
        if (pages <= 0) return "";
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(1);
        stripper.setEndPage(Math.min(pages, 10));
        return stripper.getText(document);
    }

    /**
     * 逐页渲染 PDF 到产物目录（按内容摘要去重），并附带前四页图片用于视觉自检
     */
    static ToolResult render(Path file, Object pagesArg) throws IOException {
        OfficeSupport.bounded(file, OfficeSupport.MAX_OFFICE_BYTES);
        try (PDDocument document = Loader.loadPDF(file.toFile())) {
            // 先校验总页数与用户请求的页码范围，再逐页渲染到产物目录
            int total = document.getNumberOfPages();
            Checks.isTrue(total >= 1 && total <= MAX_PAGES, "PDF 页数须为 1–" + MAX_PAGES + "，当前 " + total);
            int[] range = OfficeSupport.parsePageRange(pagesArg, total, total, MAX_PAGES, false);
            OfficeSupport.RenderedPdf result = OfficeSupport.renderPdfPages(document, file, range,
                    new OfficeSupport.PdfRenderOptions("office-pdf/", DPI, MAX_PNG_BYTES, 4, false));

            // 最多随消息附前四页图片，剩下页提示模型改用 pages 范围分段看
            String text = "已渲染 " + result.renderedPages() + " 页，图片目录：" + result.directory()
                    + "。每次只附前四页，其余页用 pages 指定范围分段渲染；图片在产物目录，不能用 read_file 读取。"
                    + "PDF 渲染不检验 Word 排版。";
            return new ToolResult(text, List.of(),
                    List.of("office render_pdf " + file.getFileName() + " → " + result.renderedPages() + " 页"),
                    result.images());
        }
    }

    /**
     * 简单 A4 垂直排版写入器：按字体实际宽度折行，超出下边距自动翻页
     */
    private static class PageWriter {

        private final PDDocument document; // 目标 PDF 文档
        private final PDFont font; // 当前使用的 PDF 字体
        private PDPageContentStream stream; // 当前页绘制内容流
        private float y; // 当前文本基线纵坐标

        private PageWriter(PDDocument document, PDFont font) throws IOException {
            this.document = document;
            this.font = font;
            newPage();
        }

        // 按页宽自动折行输出一整段文字，快碰到下边距就自动换新页
        private void line(String text, float size) throws IOException {
            float step = Math.max(LEADING, size * 1.45f);
            // 逐行绘制：放不下就先翻页，保证每行都落在本页可视区域内
            for (String part : wrap(text, size, PDRectangle.A4.getWidth() - LEFT - RIGHT)) {
                if (y - step < BOTTOM) {
                    newPage();
                }
                stream.beginText();
                stream.setFont(font, size);
                stream.setNonStrokingColor(0.08f, 0.1f, 0.14f);
                stream.newLineAtOffset(LEFT, y);
                stream.showText(part);
                stream.endText();
                y -= step;
            }
        }

        // 等宽绘制二维表格：先算每行所有格子的折行高度，整行放不下就换页，再画边框和文字
        private void table(List<List<String>> rows) throws IOException {
            if (rows == null || rows.isEmpty()) {
                return;
            }
            int cols = Math.min(8, rows.stream().mapToInt(List::size).max().orElse(1));
            float tableW = PDRectangle.A4.getWidth() - LEFT - RIGHT;
            float colW = tableW / cols;
            float fontSize = 9.5f;
            float lineStep = 13.5f;
            float padX = 6f;
            float padY = 5f;
            y -= 4f;

            for (int r = 0; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                boolean header = r == 0;
                List<List<String>> wrappedCells = new ArrayList<>(cols);
                int maxLines = 1;
                for (int c = 0; c < cols; c++) {
                    String val = c < row.size() ? row.get(c) : "";
                    List<String> wrapped = wrap(val, fontSize, Math.max(24f, colW - padX * 2));
                    wrappedCells.add(wrapped);
                    maxLines = Math.max(maxLines, wrapped.size());
                }

                float rowH = padY * 2 + maxLines * lineStep;
                if (y - rowH < BOTTOM) {
                    newPage();
                }
                float topY = y + 9f;
                float bottomY = topY - rowH;

                // 绘制表头底色、外框与列分割线
                if (header) {
                    stream.setNonStrokingColor(0.95f, 0.96f, 0.97f);
                    stream.addRect(LEFT, bottomY, tableW, rowH);
                    stream.fill();
                }
                stream.setStrokingColor(header ? 0.78f : 0.86f, header ? 0.80f : 0.88f, header ? 0.84f : 0.90f);
                stream.setLineWidth(0.6f);
                stream.addRect(LEFT, bottomY, tableW, rowH);
                stream.stroke();
                for (int c = 1; c < cols; c++) {
                    float cx = LEFT + c * colW;
                    stream.moveTo(cx, bottomY);
                    stream.lineTo(cx, topY);
                    stream.stroke();
                }

                // 逐格写入折行后的文本
                for (int c = 0; c < cols; c++) {
                    drawTableCellLines(LEFT + c * colW + padX, topY - padY - 8.5f, fontSize, lineStep, header,
                            wrappedCells.get(c));
                }
                y -= rowH;
            }
            y -= 8f;
        }

        // 逐行画出单个单元格内已经折好行的文字，表头字色更深以示区分
        private void drawTableCellLines(float x, float firstLineY, float fontSize, float lineStep, boolean header,
                                        List<String> cellLines) throws IOException {
            for (int li = 0; li < cellLines.size(); li++) {
                stream.beginText();
                stream.setFont(font, fontSize);
                stream.setNonStrokingColor(
                        header ? 0.07f : 0.20f, header ? 0.09f : 0.24f, header ? 0.15f : 0.30f);
                stream.newLineAtOffset(x, firstLineY - li * lineStep);
                stream.showText(cellLines.get(li));
                stream.endText();
            }
        }

        // 关掉当前页流并追加一页新 A4 纸，把光标 y 重置回页顶
        private void newPage() throws IOException {
            if (stream != null) {
                stream.close();
            }
            document.addPage(new PDPage(PDRectangle.A4));
            stream = new PDPageContentStream(document, document.getPage(document.getNumberOfPages() - 1));
            y = TOP;
        }

        // 按当前字体的真实字符宽度逐字测量折行（支持手动换行符，兼容中英文混排）
        private List<String> wrap(String text, float size, float maxWidth) throws IOException {
            List<String> lines = new ArrayList<>();
            StringBuilder current = new StringBuilder();

            // 逐字符累加宽度，超出 maxWidth 就把当前缓冲切出为一行（首字符超宽时也至少保留一个字防死循环）
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch == '\n') {
                    lines.add(current.toString());
                    current.setLength(0);
                    continue;
                }
                String candidate = current.toString() + ch;
                if (!current.isEmpty() && font.getStringWidth(candidate) / 1000f * size > maxWidth) {
                    lines.add(current.toString());
                    current.setLength(0);
                }
                current.append(ch);
            }
            lines.add(current.toString());
            return lines;
        }

        // 收尾关闭最后一页内容流，save 之前必须调用否则页面内容丢失
        private void finish() throws IOException {
            if (stream != null) {
                stream.close();
                stream = null;
            }
        }
    }
}
