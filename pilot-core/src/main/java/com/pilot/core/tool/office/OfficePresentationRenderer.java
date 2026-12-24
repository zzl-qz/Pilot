package com.pilot.core.tool.office;

import com.pilot.kit.util.Checks;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import tools.jackson.databind.JsonNode;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.geom.Rectangle2D;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * PPTX 演示文稿生成与追加编辑工具，写入时执行标题/正文长度与版面溢出校验
 */
public final class OfficePresentationRenderer {

    private OfficePresentationRenderer() {
    }

    // 从零创建 16:9（960x540）PPTX 演示文稿，页数限制 1–40 页
    public static void create(JsonNode spec, Path target) throws Exception {
        JsonNode slides = spec.path("slides");
        OfficeSupport.requireArray(slides, 1, 40, "slides");
        try (XMLSlideShow deck = new XMLSlideShow()) {
            deck.setPageSize(new Dimension(960, 540));
            addSlides(deck, slides, spec.path("theme").asString("light"));
            try (OutputStream out = Files.newOutputStream(target)) {
                deck.write(out);
            }
        }
    }

    // 在已有 PPTX 末尾追加新幻灯片并另存到目标路径，校验追加后总页数不超 40 页
    public static void edit(Path source, Path target, JsonNode spec) throws Exception {
        OfficeSupport.bounded(source, OfficeSupport.MAX_OFFICE_BYTES);
        JsonNode slides = spec.path("append_slides");
        OfficeSupport.requireArray(slides, 1, 40, "append_slides");
        OfficeSupport.hardenZip();
        try (InputStream in = Files.newInputStream(source);
             XMLSlideShow deck = new XMLSlideShow(in);
             OutputStream out = Files.newOutputStream(target)) {
            Checks.isTrue(deck.getSlides().size() + slides.size() <= 40, "追加后超过 40 页上限");
            addSlides(deck, slides, spec.path("theme").asString("light"));
            deck.write(out);
        }
    }

    // 逐页按统一版式画标题与要点列表，写完立刻量文本框高度防止文字溢出页面
    private static void addSlides(XMLSlideShow deck, JsonNode slides, String theme) {
        boolean dark = "dark".equals(theme);
        Color foreground = dark ? new Color(240, 246, 252) : new Color(25, 40, 55);

        for (JsonNode item : slides) {
            String title = item.path("title").asString("");
            Checks.isTrue(!title.isBlank() && title.length() <= 45, "每页标题须为 1–45 字符");
            JsonNode bullets = item.path("bullets");
            OfficeSupport.requireArray(bullets, 0, 7, "bullets");

            XSLFSlide slide = deck.createSlide();
            if (dark) {
                slide.getBackground().setFillColor(new Color(30, 41, 59));
            }

            // 1. 渲染页标题文本框
            XSLFTextBox heading = slide.createTextBox();
            heading.setAnchor(new Rectangle2D.Double(48, 32, 864, 70));
            XSLFTextRun titleRun = heading.addNewTextParagraph().addNewTextRun();
            titleRun.setText(title);
            titleRun.setFontSize(28.0);
            titleRun.setBold(true);
            titleRun.setFontColor(foreground);

            // 2. 渲染正文要点列表并校核文本框高度未越界
            XSLFTextBox body = slide.createTextBox();
            body.setAnchor(new Rectangle2D.Double(48, 126, 864, 360));
            for (JsonNode bullet : bullets) {
                Checks.isTrue(bullet.isString() && bullet.asString().length() <= 90, "每条正文最多 90 字符，请拆页");
                XSLFTextParagraph paragraph = body.addNewTextParagraph();
                paragraph.setSpaceAfter(12.0);
                XSLFTextRun run = paragraph.addNewTextRun();
                run.setText(bullet.asString());
                run.setFontSize(20.0);
                run.setFontColor(foreground);
            }
            Checks.isTrue(heading.getTextHeight() <= 70 && body.getTextHeight() <= 360, "文字超出页面布局，请减少文本或拆页");
        }
    }
}
