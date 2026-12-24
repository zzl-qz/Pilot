package com.pilot.core.tool.office;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.poi.xslf.usermodel.XSLFSlide;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.IntStream;

/**
 * 文件工作台的 PDF 逐页高清预览与 {@link OfficeTool} 幻灯片自检渲染
 * <p>
 * DOCX / XLSX / PPTX 的界面预览统一由浏览器端跨平台 OOXML 引擎渲染，不再在服务端使用 AWT 拼画分页快照；
 * 本类仅保留 PDF 逐页光栅化以及 {@code office render_pptx} 所需的单页绘制。
 */
public final class FilePreviews {

    public static final int MAX_PAGES = 30; // 单次预览最多生成页数，避免大文件拖垮会话

    private static final String META_FILE = ".preview-meta"; // 预览缓存元信息文件名
    private static final float PDF_DPI = 144f; // PDF 预览默认渲染分辨率
    private static final Object[] LOCKS = IntStream.range(0, 32).mapToObj(i -> new Object()).toArray(); // 按输出目录哈希分段的渲染锁
    private static final Color PAPER = Color.WHITE; // 幻灯片绘制底色

    private FilePreviews() {
    }

    /**
     * 预览生成结果（跨包对外暴露，保留 Java record 契约）
     */
    public record Result(int pages, String notice) {
    }

    // 按文件类型决定是否走服务端光栅化预览；PDF 按输出目录分段加锁并复用已有 PNG 缓存
    public static Result generate(Path source, Path directory) throws IOException {
        // 先卡大小和格式：OOXML 已改由前端浏览器直接渲染，这里只接 PDF
        OfficeSupport.bounded(source, OfficeSupport.MAX_OFFICE_BYTES);
        String ext = OfficeSupport.extension(source);
        if (!".pdf".equals(ext)) {
            return switch (ext) {
                case ".docx", ".xlsx", ".pptx" -> new Result(0, "Office 文档已由客户端原样排版渲染，无需服务端分页快照");
                default -> new Result(0, "当前格式不支持服务端分页快照预览");
            };
        }

        // 同目录串行渲染，避免多个标签页同时打开一份 PDF 互相写花临时文件
        Path normalizedDir = directory.toAbsolutePath().normalize();
        Object lock = LOCKS[(normalizedDir.hashCode() & Integer.MAX_VALUE) % LOCKS.length];
        synchronized (lock) {
            Result cached = readCached(normalizedDir);
            if (cached != null) {
                return cached;
            }
            Files.createDirectories(normalizedDir);
            Result fresh = pdf(source, normalizedDir);
            writeCached(normalizedDir, fresh);
            return fresh;
        }
    }

    // 读取缓存元信息并抽查首尾两张 PNG，确认缓存完整可用再直接复用
    private static Result readCached(Path directory) {
        Path meta = directory.resolve(META_FILE);
        if (!Files.isRegularFile(meta)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(meta, StandardCharsets.UTF_8);
            if (lines.size() < 2) {
                return null;
            }

            // 元信息第一行是总页数，后面都是提示文案；首尾页缺任意一张就当缓存失效重画
            int pages = Integer.parseInt(lines.get(0).strip());
            if (pages < 1
                    || !Files.isRegularFile(directory.resolve("page-1.png"))
                    || !Files.isRegularFile(directory.resolve("page-" + pages + ".png"))) {
                return null;
            }
            String notice = String.join("\n", lines.subList(1, lines.size()));
            return new Result(pages, notice);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    // 原子落盘预览缓存元信息，避免并发读到写了一半的 .preview-meta
    private static void writeCached(Path directory, Result result) {
        if (result.pages() < 1) {
            return;
        }
        try {
            Path temp = directory.resolve(META_FILE + ".tmp");
            Files.writeString(temp, result.pages() + "\n" + result.notice(), StandardCharsets.UTF_8);
            Files.move(temp, directory.resolve(META_FILE), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
            // 缓存元数据写入失败不影响本次已生成的 PNG 返回
        }
    }

    // 逐页把 PDF 光栅化为 PNG，最多只画前 MAX_PAGES 页防止大文档拖垮内存
    private static Result pdf(Path source, Path directory) throws IOException {
        try (PDDocument document = Loader.loadPDF(source.toFile())) {
            int rawPages = document.getNumberOfPages();
            int total = Math.min(rawPages, MAX_PAGES);
            PDFRenderer renderer = new PDFRenderer(document);
            // 开启子采样，遇到超高分辨率内嵌扫描图时可大幅省内存
            renderer.setSubsamplingAllowed(true);

            for (int page = 1; page <= total; page++) {
                BufferedImage img = OfficeSupport.renderPdfPage(
                        renderer, document.getPage(page - 1), page - 1, PDF_DPI, ImageType.RGB);
                writeAtomic(img, directory.resolve("page-" + page + ".png"));
            }
            String notice = "按 PDF 原始版式高清渲染" + (rawPages > MAX_PAGES ? "，仅前 " + MAX_PAGES + " 页" : "");
            return new Result(total, notice);
        }
    }

    /**
     * 供 {@link OfficeTool} 执行 {@code render_pptx} 视觉自检使用
     */
    static BufferedImage renderSlide(XSLFSlide slide, Dimension size) {
        int outW = Math.max(1, size.width);
        int outH = Math.max(1, size.height);
        BufferedImage image = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            // 开启抗锯齿与高质量缩放，再铺一层白底，防止透明背景幻灯片导出成黑底
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setColor(PAPER);
            g.fillRect(0, 0, outW, outH);
            slide.draw(g);
        } finally {
            g.dispose();
        }
        return image;
    }

    // 先写同目录 .tmp 再原子替换，避免前端预览读到半截 PNG
    private static void writeAtomic(BufferedImage image, Path target) throws IOException {
        Path temp = target.resolveSibling(target.getFileName() + ".tmp");
        if (!ImageIO.write(image, "png", temp.toFile())) {
            Files.deleteIfExists(temp);
            throw new IOException("无法写入预览图片：" + target.getFileName());
        }
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }
}
