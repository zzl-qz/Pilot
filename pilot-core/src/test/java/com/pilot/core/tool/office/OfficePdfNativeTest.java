package com.pilot.core.tool.office;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.nativebridge.PilotNativeLibrary;
import com.pilot.core.nativebridge.PilotNativeLocator;
import com.pilot.core.nativebridge.PilotNativePdf;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

/** 验证 {@link OfficePdf} 在原生 Rust Typst 开启与关闭（PDFBox 回退）双模式下的完整行为。 */
class OfficePdfNativeTest {
    @TempDir
    Path root;

    @AfterEach
    void restoreNativeFlag() {
        System.clearProperty(PilotNativeLocator.PROP_NATIVE_ENABLED);
        PilotNativeLibrary.resetForTests();
    }

    @Test
    void fallsBackToPdfBoxWhenNativeDisabled() throws Exception {
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "false");
        PilotNativeLibrary.resetForTests();
        assertFalse(PilotNativePdf.isAvailable());

        JsonNode spec = Jsons.readTree("""
            {
              "title": "Fallback Report",
              "blocks": [
                {"type": "heading", "text": "Summary", "level": 1},
                {"type": "paragraph", "text": "Generated via PDFBox fallback."},
                {"type": "table", "rows": [["Metric", "Value"], ["Latency", "12ms"]]}
              ]
            }
            """);
        Path pdf = root.resolve("fallback.pdf");
        String summary = OfficePdf.create(pdf, spec, new PathValidator(root));
        assertTrue(summary.contains("Helvetica"), summary);
        assertTrue(Files.exists(pdf));
        byte[] bytes = Files.readAllBytes(pdf);
        assertTrue(startsWithPdfMagic(bytes));
        String inspected = OfficePdf.inspect(pdf);
        assertTrue(inspected.contains("Fallback Report"), inspected);
        assertTrue(inspected.contains("PDFBox fallback"), inspected);
    }

    @Test
    void rendersPublishingGradePdfWithNativeTypstWhenAvailable() throws Exception {
        System.setProperty(PilotNativeLocator.PROP_NATIVE_ENABLED, "true");
        PilotNativeLibrary.resetForTests();
        assumeTrue(PilotNativePdf.isAvailable(), "本机未构建 pilot_core_native 动态库，跳过原生 Typst 实测");

        JsonNode spec = Jsons.readTree("""
            {
              "title": "Typst Native Architecture Report",
              "subtitle": "Zero-CLI Rust Typesetting",
              "toc": true,
              "page_size": "a4",
              "margin_mm": 18,
              "blocks": [
                {"type": "heading", "text": "Overview", "level": 1},
                {"type": "paragraph", "text": "Rendered in-process via embedded Typst engine."},
                {"type": "bullet", "text": "Repeating table headers across pages"},
                {"type": "table", "rows": [["Engine", "Status"], ["Typst", "Active"]]},
                {"type": "page_break"},
                {"type": "paragraph", "text": "Second page body"}
              ]
            }
            """);
        Path pdf = root.resolve("native.pdf");
        String summary = OfficePdf.create(pdf, spec, new PathValidator(root));
        assertTrue(summary.contains("typst"), summary);
        byte[] bytes = Files.readAllBytes(pdf);
        assertTrue(startsWithPdfMagic(bytes));
        String inspected = OfficePdf.inspect(pdf);
        assertTrue(inspected.contains("\"pages\":2"), inspected);
        assertTrue(inspected.contains("Second page body"), inspected);

        // 也验证直接 Markdown + PNG 预览能力
        var direct = PilotNativePdf.renderDocument(new PilotNativePdf.RenderRequest("Markdown Direct", "", "",
            "# Heading\n\n- Alpha\n- Beta\n\n```rust\nfn ok() {}\n```", List.of(), "a4", 20.0, false, List.of(),
            List.of(1)));
        assertTrue(direct.isPresent());
        assertEquals("typst", direct.get().engine());
        assertEquals(1, direct.get().pages());
        assertEquals(1, direct.get().pngPages().size());
        assertTrue(direct.get().pngPages().get(0).width() > 100);
    }

    private static boolean startsWithPdfMagic(byte[] bytes) {
        byte[] magic = "%PDF-".getBytes(StandardCharsets.US_ASCII);
        return bytes.length >= magic.length && Arrays.equals(bytes, 0, magic.length, magic, 0, magic.length);
    }
}
