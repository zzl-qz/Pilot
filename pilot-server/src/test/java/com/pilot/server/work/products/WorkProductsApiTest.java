package com.pilot.server.work.products;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.plan.PlanSink;
import com.pilot.core.session.SessionService;
import com.pilot.core.tool.CoreToolExposure;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.agent.AgentRunPreparation;
import com.pilot.server.security.LocalControlTestConfig;

@SpringBootTest(properties = {"pilot.store=memory", "pilot.runtime.provision=false", "pilot.web-search.local=false"})
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class WorkProductsApiTest {
    private static final Path DATA =
        Path.of(System.getProperty("java.io.tmpdir"), "pilot-work-api-" + UUID.randomUUID());

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("pilot.data.dir", DATA::toString);
    }

    @Autowired
    MockMvc mvc;
    @Autowired
    SessionService sessions;
    @Autowired
    WorkProductService products;
    @Autowired
    SkillDraftService drafts;
    @Autowired
    AgentRunPreparation preparation;
    @TempDir
    Path workspace;

    @Test
    void mainSessionHasDeliverableToolsButReviewDoesNot() {
        String session = sessions.createSession("工具绑定", workspace.toString()).id();
        PlanSink sink = (items, explanation) -> {
        };
        ToolRegistry main = ReflectionTestUtils.invokeMethod(preparation, "sessionTools", session, "run",
            workspace.toString(), sink, List.of(), CoreToolExposure.EditMode.EDIT_AND_CREATE);
        ToolRegistry review =
            ReflectionTestUtils.invokeMethod(preparation, "reviewTools", workspace.toString(), List.of());
        assertTrue(main.find("publish_artifact").isPresent());
        assertTrue(main.find("propose_skill").isPresent());
        assertTrue(main.names().contains("enable_tools"));
        main.enable(List.of("publish_artifact", "propose_skill"));
        assertTrue(main.names().containsAll(List.of("publish_artifact", "propose_skill")));
        assertFalse(review.names().contains("publish_artifact"));
        assertFalse(review.names().contains("propose_skill"));
    }

    @Test
    void downloadAndPreviewUseOwnedSnapshotAndReturnActionableFailures() throws Exception {
        String session = sessions.createSession("文件交付", workspace.toString()).id();
        Files.writeString(workspace.resolve("中文报告.md"), "# 内容\n已核对");
        var product = products.publish(session, "run", "中文报告.md", "中文报告", "摘要", List.of());
        String base = "/api/sessions/" + session + "/products";
        mvc.perform(get(base)).andExpect(status().isOk()).andExpect(jsonPath("$[0].title").value("中文报告"));
        mvc.perform(get(base + "/" + product.id() + "/preview")).andExpect(status().isOk())
            .andExpect(jsonPath("$.format").value("markdown"));
        mvc.perform(get(base + "/" + product.id() + "/download")).andExpect(status().isOk())
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andExpect(content().bytes("# 内容\n已核对".getBytes(StandardCharsets.UTF_8)));
        String other = sessions.createSession("其他会话", workspace.toString()).id();
        mvc.perform(get("/api/sessions/" + other + "/products/" + product.id() + "/download"))
            .andExpect(status().isNotFound());
        Files.delete(DATA.resolve("work-products").resolve(product.id() + ".bin"));
        mvc.perform(get(base + "/" + product.id() + "/download")).andExpect(status().isServiceUnavailable());
    }

    @Test
    void publishesPreviewsAndServesInteractiveHtmlSvgAndRasterImagesSafely() throws Exception {
        String session = sessions.createSession("交互成果交付", workspace.toString()).id();
        String base = "/api/sessions/" + session + "/products";
        Files.createDirectories(workspace.resolve("docs"));

        String interactiveHtml = "<!doctype html><html><body>" + "<span>node</span>".repeat(8_000) + "</body></html>";
        Files.writeString(workspace.resolve("docs/interactive.html"), interactiveHtml);
        var htmlProduct = products.publish(session, "run", "docs/interactive.html", "交互网页", "超过 60KB 完整预览", List.of());

        String htm = "<!doctype html><html><body>legacy</body></html>";
        Files.writeString(workspace.resolve("docs/legacy.htm"), htm);
        var htmProduct = products.publish(session, "run", "docs/legacy.htm", "HTM 网页", "", List.of());

        String svg =
            "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\"><circle cx=\"50\" cy=\"50\" r=\"40\"/></svg>";
        Files.writeString(workspace.resolve("docs/diagram.svg"), svg);
        var svgProduct = products.publish(session, "run", "docs/diagram.svg", "架构图", "", List.of());

        byte[] pngBytes = new byte[] {(byte)0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        Files.write(workspace.resolve("docs/shot.png"), pngBytes);
        var pngProduct = products.publish(session, "run", "docs/shot.png", "截图", "", List.of());

        byte[] jpgBytes = new byte[] {(byte)0xFF, (byte)0xD8, (byte)0xFF, (byte)0xE0};
        Files.write(workspace.resolve("docs/photo.jpg"), jpgBytes);
        var jpgProduct = products.publish(session, "run", "docs/photo.jpg", "照片", "", List.of());

        byte[] webpBytes = new byte[] {0x52, 0x49, 0x46, 0x46, 0x00, 0x00, 0x00, 0x00};
        Files.write(workspace.resolve("docs/hero.webp"), webpBytes);
        var webpProduct = products.publish(session, "run", "docs/hero.webp", "封面", "", List.of());

        mvc.perform(get(base + "/" + htmlProduct.id() + "/preview")).andExpect(status().isOk())
            .andExpect(jsonPath("$.format").value("html")).andExpect(jsonPath("$.truncated").value(false))
            .andExpect(jsonPath("$.text").value(interactiveHtml));

        mvc.perform(get(base + "/" + svgProduct.id() + "/preview")).andExpect(status().isOk())
            .andExpect(jsonPath("$.format").value("svg")).andExpect(jsonPath("$.truncated").value(false))
            .andExpect(jsonPath("$.text").value(svg));

        mvc.perform(get(base + "/" + pngProduct.id() + "/preview")).andExpect(status().isOk())
            .andExpect(jsonPath("$.format").value("image")).andExpect(jsonPath("$.text").value(""))
            .andExpect(jsonPath("$.truncated").value(false));

        // /download 统一强制 attachment + CSP sandbox + nosniff
        mvc.perform(get(base + "/" + htmlProduct.id() + "/download")).andExpect(status().isOk())
            .andExpect(header().string("Content-Type", "text/html"))
            .andExpect(header().string("Content-Disposition", containsString("attachment")))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"))
            .andExpect(content().bytes(interactiveHtml.getBytes(StandardCharsets.UTF_8)));

        // /raw 对光栅图片内联返回规范 MIME + inline；对 HTML/HTM/SVG 透传规范 MIME 并保留 attachment + sandbox CSP 防护
        for (var imageCase : List.of(Map.entry(pngProduct.id(), Map.entry("image/png", pngBytes)),
            Map.entry(jpgProduct.id(), Map.entry("image/jpeg", jpgBytes)),
            Map.entry(webpProduct.id(), Map.entry("image/webp", webpBytes)))) {
            mvc.perform(get(base + "/" + imageCase.getKey() + "/raw")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", imageCase.getValue().getKey()))
                .andExpect(header().string("Content-Disposition", containsString("inline")))
                .andExpect(header().string("Content-Disposition", not(containsString("attachment"))))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"))
                .andExpect(content().bytes(imageCase.getValue().getValue()));
        }

        for (String htmlId : List.of(htmlProduct.id(), htmProduct.id())) {
            mvc.perform(get(base + "/" + htmlId + "/raw")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/html; charset=utf-8"))
                .andExpect(header().string("Content-Type", containsString("text/html")))
                .andExpect(header().string("Content-Type", containsString("UTF-8")))
                .andExpect(header().string("Content-Disposition", containsString("attachment")))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"));
        }

        mvc.perform(get(base + "/" + svgProduct.id() + "/raw")).andExpect(status().isOk())
            .andExpect(header().string("Content-Type", "image/svg+xml"))
            .andExpect(header().string("Content-Disposition", containsString("attachment")))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"));

        String other = sessions.createSession("跨会话隔离", workspace.toString()).id();
        mvc.perform(get("/api/sessions/" + other + "/products/" + pngProduct.id() + "/raw"))
            .andExpect(status().isNotFound());
    }

    @Test
    void approvalRequiresVersionAndRefreshesCatalogAndRejectsConflictingRollback() throws Exception {
        String session = sessions.createSession("技能审核", workspace.toString()).id();
        var draft = drafts.propose(session, "run", "report-check", "报告核对", "步骤", "真实检查");
        String base = "/api/sessions/" + session + "/skill-drafts/" + draft.id();
        mvc.perform(post(base + "/approve").contentType("application/json").content("{}"))
            .andExpect(status().isBadRequest());
        mvc.perform(post(base + "/approve").contentType("application/json").content("{\"version\":1}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPROVED"));
        mvc.perform(get("/api/skills").param("sessionId", session))
            .andExpect(jsonPath("$.available[?(@.name == 'report-check')].source").value("project"));
        mvc.perform(post(base + "/approve").contentType("application/json").content("{\"version\":1}"))
            .andExpect(status().isConflict());
        Files.writeString(workspace.resolve(".pilot/skills/report-check/SKILL.md"), "用户新版本");
        mvc.perform(post(base + "/revert").contentType("application/json").content("{\"version\":3}"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.message").isNotEmpty());
    }
}
