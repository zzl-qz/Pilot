package com.pilot.server.ide.debug;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.core.session.SessionService;
import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.security.LocalControlGuard;
import com.pilot.server.security.LocalControlTestConfig;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** {@link DebugController} 鉴权、会话/路径校验与端到端 REST 调试流测试。 */
@SpringBootTest(properties = "pilot.store=memory")
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class DebugControllerTest {
    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private SessionService sessionService;

    @TempDir
    Path workspace;

    @Test
    void rejectsInvalidTokenUnknownSessionAndMissingWorkspace() throws Exception {
        mvc.perform(post("/api/sessions/missing/ide/debug/launch").contentType(MediaType.APPLICATION_JSON)
            .header(LocalControlGuard.HEADER_NAME, "bad-token").content("{\"runtime\":\"node\"}"))
            .andExpect(status().isForbidden());

        mvc.perform(get("/api/sessions/missing/ide/debug/sessions")).andExpect(status().isNotFound());

        String noWsId = sessionService.createSession("no-workspace").id();
        mvc.perform(get("/api/sessions/{id}/ide/debug/sessions", noWsId)).andExpect(status().isBadRequest());

        String sessionId = createSession(workspace);
        mvc.perform(get("/api/sessions/{id}/ide/debug/dbg-unknown", sessionId)).andExpect(status().isNotFound());
    }

    @Test
    void rejectsPathTraversalInLaunchAndBreakpoints() throws Exception {
        String sessionId = createSession(workspace);

        String badWorkdir = json.writeValueAsString(Map.of("runtime", "node", "script", "app.mjs", "workdir", "../"));
        mvc.perform(post("/api/sessions/{id}/ide/debug/launch", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(badWorkdir)).andExpect(status().isBadRequest());

        String badScript = json.writeValueAsString(Map.of("runtime", "node", "script", "../../etc/passwd"));
        mvc.perform(post("/api/sessions/{id}/ide/debug/launch", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(badScript)).andExpect(status().isBadRequest());

        String badClasspath =
            json.writeValueAsString(Map.of("runtime", "java", "mainClass", "Demo", "classpath", "../../etc"));
        mvc.perform(post("/api/sessions/{id}/ide/debug/launch", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(badClasspath)).andExpect(status().isBadRequest());

        String badBp = json.writeValueAsString(Map.of("runtime", "node", "script", "demo.mjs", "initialBreakpoints",
            Map.of("../outside.mjs", List.of(Map.of("line", 1)))));
        mvc.perform(post("/api/sessions/{id}/ide/debug/launch", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(badBp)).andExpect(status().isBadRequest());
    }

    @Test
    void fullRestDebugFlowWithRealNodeProcess() throws Exception {
        Path script = workspace.resolve("demo.mjs");
        Files.writeString(script, """
            const answer = 41;
            const total = answer + 1;
            console.log('controller-demo', total);
            """, StandardCharsets.UTF_8);
        String sessionId = createSession(workspace);

        String launchBody = json.writeValueAsString(Map.of("runtime", "node", "script", "demo.mjs",
            "initialBreakpoints", Map.of("demo.mjs", List.of(Map.of("line", 3)))));
        String launchResp = mvc
            .perform(post("/api/sessions/{id}/ide/debug/launch", sessionId).contentType(MediaType.APPLICATION_JSON)
                .content(launchBody))
            .andExpect(status().isOk()).andExpect(jsonPath("$.runtime").value("node")).andReturn().getResponse()
            .getContentAsString();
        String debugId = json.readTree(launchResp).get("debugId").asString();
        assertNotNull(debugId);

        try {
            mvc.perform(get("/api/sessions/{id}/ide/debug/sessions", sessionId)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].debugId").value(debugId));

            JsonNode detail = waitUntilPaused(sessionId, debugId);
            assertEquals("paused", detail.path("summary").path("state").asString());

            mvc.perform(get("/api/sessions/{id}/ide/debug/{debugId}/frames", sessionId, debugId))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].line").value(3))
                .andExpect(jsonPath("$[0].sourcePath").value("demo.mjs"));

            mvc.perform(get("/api/sessions/{id}/ide/debug/{debugId}/variables", sessionId, debugId))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.name == 'total')].value").value("42"));

            String evalBody = json.writeValueAsString(Map.of("expression", "total * 2"));
            mvc.perform(post("/api/sessions/{id}/ide/debug/{debugId}/evaluate", sessionId, debugId)
                .contentType(MediaType.APPLICATION_JSON).content(evalBody)).andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.value").value("84"));

            mvc.perform(get("/api/sessions/{id}/ide/debug/{debugId}/ai-snapshot", sessionId, debugId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.runtime").value("node"))
                .andExpect(jsonPath("$.prompt", containsString(">>> ")))
                .andExpect(jsonPath("$.prompt", containsString("demo.mjs:3")));

            mvc.perform(get("/api/sessions/{id}/ide/debug/{debugId}/events", sessionId, debugId))
                .andExpect(request().asyncStarted()).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-cache"))
                .andExpect(header().string("X-Accel-Buffering", "no"));

            String badBpBody =
                json.writeValueAsString(Map.of("path", "../escape.mjs", "breakpoints", List.of(Map.of("line", 1))));
            mvc.perform(post("/api/sessions/{id}/ide/debug/{debugId}/breakpoints", sessionId, debugId)
                .contentType(MediaType.APPLICATION_JSON).content(badBpBody)).andExpect(status().isBadRequest());

            mvc.perform(post("/api/sessions/{id}/ide/debug/{debugId}/terminate", sessionId, debugId))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("terminated"));

            mvc.perform(get("/api/sessions/{id}/ide/debug/{debugId}/ai-snapshot", sessionId, debugId))
                .andExpect(status().isConflict());
        } finally {
            mvc.perform(post("/api/sessions/{id}/ide/debug/{debugId}/terminate", sessionId, debugId));
        }
    }

    private JsonNode waitUntilPaused(String sessionId, String debugId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            String body = mvc.perform(get("/api/sessions/{id}/ide/debug/{debugId}", sessionId, debugId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            JsonNode detail = json.readTree(body);
            if ("paused".equals(detail.path("summary").path("state").asString())) {
                return detail;
            }
            Thread.sleep(60L);
        }
        assertTrue(false, "等待控制器调试会话进入 paused 超时");
        return null;
    }

    private String createSession(Path root) throws Exception {
        String body = json.writeValueAsString(Map.of("workspace", root.toString()));
        String response = mvc.perform(post("/api/sessions").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asString();
    }
}
