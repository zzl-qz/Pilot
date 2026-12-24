package com.pilot.core.tool.office;

import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 产物渲染门面：模型通过 {@link OfficeTool} 调用，人工通过 HTTP API 调用，
 * 两者复用同一批纯 Java 生成函数，避免双轨实现漂移
 */
public final class DocumentRenderer {

    public static final List<String> FORMATS = List.of("docx", "pdf", "xlsx", "pptx"); // 允许导出与下载的文档格式白名单

    private DocumentRenderer() {
    }

    /**
     * 生成一份产物并返回引擎与字体说明，供调用方写入验收报告
     */
    public static String render(Path target, String format, JsonNode spec, PathValidator paths) throws Exception {
        // 按目标后缀分发到对应的纯 Java 渲染器，统一返回“引擎+字体”摘要方便验收
        Checks.isNotNull(format, "导出格式不能为空");
        switch (format) {
            case "docx" -> {
                OfficeDocx.create(target, spec);
                return "docx 已生成并读回";
            }
            case "pdf" -> {
                return "pdf " + OfficePdf.create(target, spec, paths);
            }
            case "xlsx" -> {
                OfficeWorkbookRenderer.create(spec, target);
                return "xlsx 已生成并计算公式";
            }
            case "pptx" -> {
                OfficePresentationRenderer.create(spec, target);
                return "pptx 已生成并读回";
            }
            default -> throw new IllegalArgumentException("不支持的导出格式：" + format);
        }
    }

    /**
     * 独立读回：四类文件统一抽成可核对的纯文本，不还原排版
     */
    public static String inspect(Path file) throws IOException {
        OfficeSupport.bounded(file, OfficeSupport.MAX_OFFICE_BYTES);
        Checks.isTrue(OfficeSupport.isSupported(file), "仅支持 xlsx/pptx/docx/pdf 的读回");
        return OfficeSupport.extractText(file);
    }

    /**
     * PDF 页面级编辑：支持合并、保留/删除页、旋转、页码与 ASCII 水印
     */
    public static String editPdf(Path source, Path target, JsonNode spec, PathValidator paths) throws IOException {
        return editPdf(source, target, spec, paths, null);
    }

    /**
     * PDF 页面级编辑；mergeBase 允许直接引用当前工作台已导出的同目录文件名，同时校验路径边界与符号链接
     */
    public static String editPdf(Path source, Path target, JsonNode spec, PathValidator paths, Path mergeBase)
            throws IOException {
        OfficeSupport.bounded(source, OfficeSupport.MAX_OFFICE_BYTES);
        List<String> applied = new ArrayList<>();

        try (PDDocument document = Loader.loadPDF(source.toFile())) {
            // 顺序不能乱：先合入外部页、再按页码删留、接着旋转、最后盖水印和页码，页码才对得上
            mergePdfPages(document, spec.path("merge"), paths, mergeBase, applied);
            prunePdfPages(document, spec, applied);
            rotatePdfPages(document, spec.path("rotate"), applied);
            applyPdfStamps(document, spec, applied);

            // 全部页面处理无误再写出到新目标文件，避免半成品覆盖原稿
            try (OutputStream out = Files.newOutputStream(target)) {
                document.save(out);
            }
            return "共 " + document.getNumberOfPages() + " 页；操作：" + String.join("、", applied);
        }
    }

    /**
     * 判断文件名是否属于允许的产物扩展名，避免下载端点被用作任意文件读取
     */
    public static boolean isRenderable(String filename) {
        if (filename == null || filename.isBlank()) {
            return false;
        }
        String lower = filename.toLowerCase(Locale.ROOT);
        return FORMATS.stream().anyMatch(format -> lower.endsWith("." + format));
    }

    // 按顺序把其他 PDF 的页面追加到当前文档末尾，最多合并 8 份
    private static void mergePdfPages(PDDocument document, JsonNode merge, PathValidator paths, Path mergeBase,
                                      List<String> applied) throws IOException {
        if (!merge.isArray()) return;
        OfficeSupport.requireArray(merge, 0, 8, "merge");
        for (JsonNode item : merge) {
            Checks.isTrue(item.isString(), "merge 项必须是 PDF 文件名或工作区内路径");
            String name = item.asString();
            importPdfPages(document, resolveMergeTarget(name, paths, mergeBase));
            applied.add("合并 " + name);
        }
    }

    // 逐页导入单个待合并 PDF（先限大小防大文件撑爆内存）
    private static void importPdfPages(PDDocument document, Path extra) throws IOException {
        OfficeSupport.bounded(extra, OfficeSupport.MAX_OFFICE_BYTES);
        try (PDDocument other = Loader.loadPDF(extra.toFile())) {
            for (PDPage page : other.getPages()) {
                document.importPage(page);
            }
        }
    }

    // 先算最终保留页集合，再从尾到头删页，防止删前面导致后面页码错位
    private static void prunePdfPages(PDDocument document, JsonNode spec, List<String> applied) {
        int total = document.getNumberOfPages();
        Checks.isTrue(total >= 1 && total <= 200, "PDF 页数须为 1–200");
        Set<Integer> keep = new HashSet<>();
        for (int page = 1; page <= total; page++) {
            keep.add(page);
        }

        // 先应用白名单保留，再扣掉明确删除的页，至少要剩 1 页
        applyKeepPages(keep, spec.path("keep_pages"), total, applied);
        applyDropPages(keep, spec.path("drop_pages"), total, applied);
        Checks.isTrue(!keep.isEmpty(), "不能删除全部页面");

        // 必须倒序 removePage，否则删完一页后面的索引全会左移
        for (int page = total; page >= 1; page--) {
            if (!keep.contains(page)) document.removePage(page - 1);
        }
    }

    // 处理 keep_pages：传了白名单就只留列表里的页
    private static void applyKeepPages(Set<Integer> keep, JsonNode keepPages, int total, List<String> applied) {
        if (!keepPages.isArray()) return;
        keep.clear();
        for (JsonNode item : keepPages) {
            int page = item.asInt();
            Checks.isTrue(page >= 1 && page <= total, "页码超出范围：" + page);
            keep.add(page);
        }
        applied.add("保留指定页");
    }

    // 处理 drop_pages：从保留集合里剔除指定页码
    private static void applyDropPages(Set<Integer> keep, JsonNode dropPages, int total, List<String> applied) {
        if (!dropPages.isArray()) return;
        for (JsonNode item : dropPages) {
            int page = item.asInt();
            Checks.isTrue(page >= 1 && page <= total, "页码超出范围：" + page);
            keep.remove(page);
        }
        applied.add("删除指定页");
    }

    // 把指定页按 90 度倍数增量旋转（支持负角度，取模归到 0..270）
    private static void rotatePdfPages(PDDocument document, JsonNode rotate, List<String> applied) {
        if (!rotate.isObject()) return;

        // 先校验角度和目标页列表合法，再逐页叠加旋转角
        int degrees = rotate.path("degrees").asInt();
        Checks.isTrue(degrees % 90 == 0 && Math.abs(degrees) <= 270, "旋转角度须为 90 的倍数且不超过 270");
        JsonNode pages = rotate.path("pages");
        OfficeSupport.requireArray(pages, 1, 200, "rotate.pages");

        for (JsonNode item : pages) {
            int index = item.asInt() - 1;
            Checks.isTrue(index >= 0 && index < document.getNumberOfPages(),
                    "旋转页码超出范围：" + item.asInt());
            PDPage page = document.getPage(index);
            page.setRotation((page.getRotation() + degrees + 360) % 360);
        }
        applied.add("旋转 " + pages.size() + " 页");
    }

    // 统一处理水印和页码：水印只放行 ASCII，避免标准字体写出乱码方块
    private static void applyPdfStamps(PDDocument document, JsonNode spec, List<String> applied) throws IOException {
        String watermark = OfficeSupport.text(spec, "watermark", 120, false);
        Checks.isTrue(watermark.isBlank() || !OfficeFonts.needsEmbeddedFont(watermark),
                "水印只支持 ASCII 文本；中文水印请用 create_pdf 生成正式文档");
        boolean pageNumbers = spec.path("page_numbers").asBoolean(false);
        if (watermark.isBlank() && !pageNumbers) return;
        stampPages(document, watermark, pageNumbers);
        if (!watermark.isBlank()) applied.add("加水印");
        if (pageNumbers) applied.add("加页码");
    }

    // 定位待合并 PDF：传纯文件名且带 mergeBase 时锁定同目录并防符号链接逃逸，否则走工作区路径校验
    private static Path resolveMergeTarget(String name, PathValidator paths, Path mergeBase) throws IOException {
        if (mergeBase == null || name.contains("/") || name.contains("\\")
                || !name.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            return paths.resolve(name);
        }
        Path normalizedBase = mergeBase.toAbsolutePath().normalize();
        Path candidate = normalizedBase.resolve(name).normalize();
        Checks.isTrue(candidate.startsWith(normalizedBase)
                        && !Files.isSymbolicLink(candidate)
                        && candidate.toRealPath().startsWith(normalizedBase.toRealPath()),
                "merge 文件名非法：" + name);
        return candidate;
    }

    // 用 PDF 内置 Helvetica 字体给每一页追加水印和页码
    private static void stampPages(PDDocument document, String watermark, boolean pageNumbers) throws IOException {
        PDFont font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
        int pages = document.getNumberOfPages();
        for (int i = 0; i < pages; i++) {
            stampPage(document, document.getPage(i), font, watermark, pageNumbers, i + 1, pages);
        }
    }

    // 以 APPEND 模式在单页原有内容上叠加浅灰水印和底部页码，不破坏原版式
    private static void stampPage(PDDocument document, PDPage page, PDFont font, String watermark,
                                  boolean pageNumbers, int pageNumber, int totalPages) throws IOException {
        try (PDPageContentStream stream = new PDPageContentStream(
                document, page, PDPageContentStream.AppendMode.APPEND, true)) {
            stream.beginText();
            stream.setFont(font, 10f);
            stream.setNonStrokingColor(0.6f, 0.6f, 0.6f);
            writeWatermark(stream, font, page, watermark);
            if (pageNumbers) {
                stream.newLineAtOffset(60f, 24f);
                stream.showText(pageNumber + " / " + totalPages);
            }
            stream.endText();
        }
    }

    // 把水印画在页面垂直居中位置，画完重置文字矩阵，免得后续页码坐标被带偏
    private static void writeWatermark(PDPageContentStream stream, PDFont font, PDPage page, String watermark)
            throws IOException {
        if (watermark.isBlank()) return;
        stream.newLineAtOffset(60f, page.getMediaBox().getHeight() / 2f);
        stream.showText(watermark);
        stream.endText();
        stream.beginText();
        stream.setFont(font, 10f);
        stream.setNonStrokingColor(0.6f, 0.6f, 0.6f);
    }
}
