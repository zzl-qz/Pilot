package com.pilot.core.tool.office;

import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import lombok.Getter;
import org.apache.fontbox.ttf.TrueTypeCollection;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * PDF 字体能力探测与加载：纯 ASCII 使用标准字体（三平台一致），含中文时必须嵌入可用字体，
 * 找不到时明确报错并给出替代操作，绝不静默输出缺字 PDF
 */
final class OfficeFonts {

    /**
     * 已加载的 PDF 字体句柄；TTC 集合需保持打开直到文档保存完毕
     */
    @Getter
    static class FontHandle implements AutoCloseable {

        private final PDFont font; // PDFBox 字体实例
        private final TrueTypeCollection collection; // TTC 集合句柄（单文件字体为 null）
        private final String source; // 字体来源描述

        FontHandle(PDFont font, TrueTypeCollection collection, String source) {
            this.font = font;
            this.collection = collection;
            this.source = source;
        }

        @Override
        public void close() throws IOException {
            if (collection != null) {
                collection.close();
            }
        }
    }

    private OfficeFonts() {
    }

    // 扫一遍字符，只要出现超过 0x7F 的非 ASCII 字符就必须嵌入字体，标准 14 字体画不出中文
    static boolean needsEmbeddedFont(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) > 0x7F) {
                return true;
            }
        }
        return false;
    }

    /**
     * 返回 PDF 标准 14 字体，不依赖本机字体文件，仅覆盖 ASCII
     */
    static FontHandle standard() {
        return new FontHandle(new PDType1Font(Standard14Fonts.FontName.HELVETICA), null, "PDF 标准 Helvetica");
    }

    /**
     * 跨平台探测候选字体路径：单文件字体优先，TTC 集合放后
     */
    static List<Path> systemCandidates() {
        List<Path> candidates = new ArrayList<>();

        // 1. Windows 系统字体目录
        addWindowsFontCandidates(candidates);

        // 2. macOS 与 Linux 常见中文字体路径
        for (String path : List.of(
                "/Library/Fonts/Arial Unicode.ttf",
                "/System/Library/Fonts/PingFang.ttc",
                "/System/Library/Fonts/STHeiti Light.ttc",
                "/System/Library/Fonts/Supplemental/Songti.ttc",
                "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
                "/usr/share/fonts/opentype/noto/NotoSerifCJK-Regular.ttc",
                "/usr/share/fonts/truetype/noto/NotoSansCJK-Regular.ttc",
                "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc",
                "/usr/share/fonts/truetype/arphic/uming.ttc")) {
            candidates.add(Path.of(path));
        }
        return List.copyOf(candidates);
    }

    /**
     * 解析可用字体列表：若配置了 font_path 则严格校验为工作区内字体文件，否则返回存在的系统候选
     */
    static List<Path> candidates(PathValidator paths, String configured) {
        if (configured == null || configured.isBlank()) {
            return systemCandidates().stream().filter(Files::isRegularFile).toList();
        }
        Path resolved = paths.resolve(configured.strip());
        String suffix = resolved.getFileName().toString().toLowerCase(Locale.ROOT);
        Checks.isTrue(suffix.endsWith(".ttf") || suffix.endsWith(".otf") || suffix.endsWith(".ttc"),
                "font_path 必须是工作区内的 .ttf/.otf/.ttc 字体文件");
        Checks.isTrue(Files.isRegularFile(resolved), "font_path 指向的字体文件不存在：" + configured);
        return List.of(resolved);
    }

    /**
     * 加载字体文件：单文件字体直接加载，TTC 集合逐个尝试取第一个可用子字体
     */
    static FontHandle load(PDDocument document, Path font) throws IOException {
        // 单文件 .ttf/.otf 直接加载，不涉及集合句柄生命周期
        String suffix = font.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!suffix.endsWith(".ttc")) {
            return new FontHandle(PDType0Font.load(document, font.toFile()), null, font.toString());
        }

        // TTC 集合里打包了多个子字体，逐个试到第一个能正常嵌入的；集合必须留到文档 save 后再关
        TrueTypeCollection collection = new TrueTypeCollection(font.toFile());
        try {
            AtomicReference<PDType0Font> chosen = new AtomicReference<>();
            AtomicReference<IOException> last = new AtomicReference<>();
            collection.processAllFonts(ttf -> tryLoadTtcFont(document, ttf, chosen, last));
            Checks.isNotNull(chosen.get(), () -> new IOException("字体集合中没有可加载的字体：" + font
                    + (last.get() == null ? "" : "（" + last.get().getMessage() + "）")));
            return new FontHandle(chosen.get(), collection, font.toString());
        } catch (IOException | RuntimeException e) {
            collection.close();
            throw e;
        }
    }

    // 探测 Windows 系统自带中文字体目录（优先单文件 TTF，再试微软雅黑/宋体 TTC）
    private static void addWindowsFontCandidates(List<Path> candidates) {
        String winDir = System.getenv("SystemRoot");
        if (winDir == null || winDir.isBlank()) winDir = System.getenv("WINDIR");
        if (winDir == null || winDir.isBlank()) return;
        Path fonts = Path.of(winDir, "Fonts");
        for (String name : List.of("simhei.ttf", "Deng.ttf", "simkai.ttf", "simfang.ttf", "msyh.ttc",
                "msyhbd.ttc", "simsun.ttc")) {
            candidates.add(fonts.resolve(name));
        }
    }

    // 尝试加载 TTC 中的单个子字体，已有成功项就直接跳过，失败记最后一次异常用于排障
    private static void tryLoadTtcFont(PDDocument document, TrueTypeFont ttf, AtomicReference<PDType0Font> chosen,
                                       AtomicReference<IOException> last) {
        if (chosen.get() != null) return;
        try {
            chosen.set(PDType0Font.load(document, ttf, true));
        } catch (IOException e) {
            last.set(e);
        }
    }

    // 拼出缺字体时的明确报错和三种可执行替代方案
    static String missingFontHint() {
        return "PDF 含非 ASCII 字符，但本机未找到可嵌入的中文字体，也没有可用的 font_path。"
                + "可选替代：① 把一份开源中文字体（.ttf/.otf/.ttc）放进工作区并用 font_path 指定；"
                + "② 改用 create_docx 输出 Word 文档；③ 内容改为纯 ASCII 后重新生成。"
                + "不会生成缺字 PDF。";
    }
}
