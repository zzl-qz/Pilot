package com.pilot.server.agent;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.flow.WorkflowRecordStore;
import com.pilot.core.session.model.Session;
import com.pilot.core.session.repository.memory.InMemorySessionRepository;
import com.pilot.core.verify.E2eAcceptanceSpec;
import com.pilot.core.verify.E2eSpecReport;
import com.pilot.core.verify.E2eSpecReport.ScenarioResult;
import com.pilot.core.verify.E2eSpecReport.Status;
import com.pilot.core.verify.E2eSpecRunner;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@link E2eReportController} 契约、解析、256KB 截断与路径穿越防御测试。
 */
class E2eReportControllerTest {

    private static final Set<String> EXPECTED_KEYS =
        Set.of("available", "sessionId", "passed", "passedCount", "failedCount", "totalCount", "updatedAt", "markdown");

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private InMemorySessionRepository sessions;
    private Path workspace;
    private Session session;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(tempDir.resolve("workspace"));
        sessions = new InMemorySessionRepository();
        session = sessions.create("ses_e2e_demo", "E2E 验收会话", workspace.toString(),
            Instant.parse("2026-12-16T08:00:00Z"), "proj-1", false);
        mvc = MockMvcBuilders.standaloneSetup(new E2eReportController(sessions)).build();
    }

    @Test
    void returnsUnavailablePayloadWhenReportDoesNotExist() throws Exception {
        MvcResult result = mvc.perform(get("/api/sessions/{id}/e2e-report", session.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.available").value(false)).andExpect(jsonPath("$.sessionId").value(session.id()))
            .andExpect(jsonPath("$.passed").value(false)).andExpect(jsonPath("$.passedCount").value(0))
            .andExpect(jsonPath("$.failedCount").value(0)).andExpect(jsonPath("$.totalCount").value(0))
            .andExpect(jsonPath("$.updatedAt", nullValue())).andExpect(jsonPath("$.markdown").value("")).andReturn();

        JsonNode json = mapper.readTree(result.getResponse().getContentAsString());
        assertEquals(EXPECTED_KEYS, json.propertyNames(), "E2eReportPayload 字段必须 100% 对齐前端");
    }

    @Test
    void readsAndParsesPassingAndFailingReportsSavedByE2eSpecRunner() throws Exception {
        E2eSpecReport passing =
            new E2eSpecReport("smoke-suite", "核心冒烟", Instant.parse("2026-12-16T08:10:00Z"), 240L, false,
                List.of(
                    new ScenarioResult("s1", "健康接口", E2eAcceptanceSpec.ScenarioType.HTTP, Status.PASS, 100L, "",
                        List.of(), "200 OK"),
                    new ScenarioResult("s2", "持久化校验", E2eAcceptanceSpec.ScenarioType.FILE_PERSISTENCE, Status.PASS,
                        140L, "", List.of(), "已落盘")),
                "");
        E2eSpecRunner.saveReport(workspace, session.id(), passing);

        MvcResult passRes = mvc.perform(get("/api/sessions/{id}/e2e-report", session.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.sessionId").value(session.id()))
            .andExpect(jsonPath("$.passed").value(true)).andExpect(jsonPath("$.passedCount").value(2))
            .andExpect(jsonPath("$.failedCount").value(0)).andExpect(jsonPath("$.totalCount").value(2))
            .andExpect(jsonPath("$.updatedAt", notNullValue()))
            .andExpect(jsonPath("$.markdown", containsString("# E2E 验收报告（smoke-suite）"))).andReturn();
        assertEquals(EXPECTED_KEYS, mapper.readTree(passRes.getResponse().getContentAsString()).propertyNames());

        E2eSpecReport failing =
            new E2eSpecReport("regression-suite", "回归验证", Instant.parse("2026-12-16T08:12:00Z"), 320L, false,
                List.of(
                    new ScenarioResult("s1", "健康接口", E2eAcceptanceSpec.ScenarioType.HTTP, Status.PASS, 120L, "",
                        List.of(), "200 OK"),
                    new ScenarioResult("s2", "登录断言", E2eAcceptanceSpec.ScenarioType.BROWSER_ASSERTION, Status.FAIL,
                        200L, "sig-1", List.of("按钮不可见"), "failed")),
                "");
        E2eSpecRunner.saveReport(workspace, session.id(), failing);

        mvc.perform(get("/api/sessions/{id}/e2e-report", session.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.passed").value(false))
            .andExpect(jsonPath("$.passedCount").value(1)).andExpect(jsonPath("$.failedCount").value(1))
            .andExpect(jsonPath("$.totalCount").value(2));
    }

    @Test
    void truncatesOversizedMarkdownSafelyAt256KbBoundary() throws Exception {
        Path reportFile = WorkflowRecordStore.workflowDir(workspace, session.id()).resolve("e2e-report.md");
        Files.createDirectories(reportFile.getParent());
        String header =
            "# E2E 验收报告（big-suite）\n\n- 总结论：**PASS**\n- 统计：通过 `1` / 失败 `0` / 不可用 `0` / 总计 `1`（耗时 `50ms`）\n\n";
        String body = header + "中文测试内容1234".repeat(25_000);
        assertTrue(body.getBytes(StandardCharsets.UTF_8).length > E2eReportController.MAX_MARKDOWN_BYTES);
        Files.writeString(reportFile, body, StandardCharsets.UTF_8);

        MvcResult result = mvc.perform(get("/api/sessions/{id}/e2e-report", session.id())).andExpect(status().isOk())
            .andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.passed").value(true))
            .andExpect(jsonPath("$.passedCount").value(1)).andExpect(jsonPath("$.totalCount").value(1)).andReturn();
        String markdown = mapper.readTree(result.getResponse().getContentAsString()).get("markdown").asText();
        assertTrue(markdown.endsWith("…（报告超过 256KB 上限，已截断）"));
        assertTrue(!markdown.contains("\uFFFD"), "UTF-8 截断不得产生损坏替换字符");
    }

    @Test
    void blocksPathTraversalSymlinkEscapeAndMissingSession() throws Exception {
        // 未知会话返回 404
        mvc.perform(get("/api/sessions/ses_unknown/e2e-report")).andExpect(status().isNotFound());

        // 路径穿越 sessionId 返回 400
        mvc.perform(get("/api/sessions/{id}/e2e-report", "..")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/sessions/{id}/e2e-report", "ses..escape")).andExpect(status().isBadRequest());

        // 符号链接逃逸工作区被明确拒绝（400）
        Path secretOutside = tempDir.resolve("secret.txt");
        Files.writeString(secretOutside, "TOP_SECRET", StandardCharsets.UTF_8);
        Path reportDir = WorkflowRecordStore.workflowDir(workspace, session.id());
        Files.createDirectories(reportDir);
        Files.createSymbolicLink(reportDir.resolve("e2e-report.md"), secretOutside);

        mvc.perform(get("/api/sessions/{id}/e2e-report", session.id())).andExpect(status().isBadRequest());
    }
}
