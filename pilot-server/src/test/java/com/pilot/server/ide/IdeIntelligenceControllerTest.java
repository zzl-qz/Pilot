package com.pilot.server.ide;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.security.LocalControlTestConfig;

import tools.jackson.databind.ObjectMapper;

@SpringBootTest(properties = "pilot.store=memory")
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class IdeIntelligenceControllerTest {
    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @TempDir
    Path workspace;

    @Test
    void servesSearchOutlineDefinitionReferencesDiagnosticsAndStackTraceEndpoints() throws Exception {
        Path srcDir = Files.createDirectories(workspace.resolve("src/main/java/com/demo"));
        Files.writeString(srcDir.resolve("CommandTaskManager.java"), """
            package com.demo;

            public class CommandTaskManager {
                public void launchTask(String id) {
                }
            }
            """);
        Files.writeString(srcDir.resolve("TaskRunner.java"), """
            package com.demo;

            public class TaskRunner {
                public void run(CommandTaskManager manager) {
                    manager.launchTask("job-1");
                }
            }
            """);
        String sessionId = createSession();

        // 1. Search Everywhere
        mvc.perform(get("/api/sessions/{id}/ide/search-everywhere", sessionId).param("q", "CMT").param("scope", "all")
            .param("limit", "20")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[*].name").value(Matchers.hasItem("CommandTaskManager.java")))
            .andExpect(jsonPath("$.items[*].name").value(Matchers.hasItem("CommandTaskManager")));

        // 2. Outline
        mvc.perform(get("/api/sessions/{id}/ide/outline", sessionId).param("path",
            "src/main/java/com/demo/CommandTaskManager.java")).andExpect(status().isOk())
            .andExpect(jsonPath("$.language").value("java"))
            .andExpect(jsonPath("$.symbols[*].name").value(Matchers.hasItems("CommandTaskManager", "launchTask")));

        // 3. Definition
        mvc.perform(get("/api/sessions/{id}/ide/definition", sessionId)
            .param("path", "src/main/java/com/demo/TaskRunner.java").param("line", "5").param("column", "18"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.symbol").value("launchTask"))
            .andExpect(jsonPath("$.locations[0].path").value("src/main/java/com/demo/CommandTaskManager.java"))
            .andExpect(jsonPath("$.locations[0].line").value(4));

        // 4. References (GET 兼容)
        mvc.perform(get("/api/sessions/{id}/ide/references", sessionId)
            .param("path", "src/main/java/com/demo/TaskRunner.java").param("line", "5").param("symbol", "launchTask"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.locations.length()").value(2));

        // 4b. POST /definition 与 POST /references 支持未保存草稿 content
        String unsavedRunner = """
            package com.demo;

            public class TaskRunner {
                // unsaved shifted lines
                public void run(CommandTaskManager manager) {
                    manager.launchTask("draft-1");
                    manager.launchTask("draft-2");
                }
            }
            """;
        mvc.perform(post("/api/sessions/{id}/ide/definition", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "src/main/java/com/demo/TaskRunner.java", "line", 6,
                "column", 18, "content", unsavedRunner))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.symbol").value("launchTask"))
            .andExpect(jsonPath("$.locations[0].path").value("src/main/java/com/demo/CommandTaskManager.java"))
            .andExpect(jsonPath("$.locations[0].line").value(4));
        mvc.perform(post("/api/sessions/{id}/ide/references", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "src/main/java/com/demo/TaskRunner.java", "line", 6,
                "column", 18, "content", unsavedRunner))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.symbol").value("launchTask"))
            .andExpect(jsonPath("$.locations.length()").value(3));

        // 4c. 保存文件时立即失效工作区符号 TTL 缓存，新符号立即可被 Search Everywhere 检索
        mvc.perform(post("/api/sessions/{id}/file/save", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "src/main/java/com/demo/TaskRunner.java", "content", """
                package com.demo;

                public class TaskRunner {
                    public void run(CommandTaskManager manager) {
                        manager.launchTask("job-1");
                    }
                    public void freshlySavedSymbol() {}
                }
                """)))).andExpect(status().isOk());
        mvc.perform(get("/api/sessions/{id}/ide/search-everywhere", sessionId).param("q", "freshlySavedSymbol")
            .param("scope", "symbols")).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[*].name").value(Matchers.hasItem("freshlySavedSymbol")));

        // 5. Diagnostics（无构建配置文件时安全返回结构化空诊断而非 500）
        mvc.perform(
            post("/api/sessions/{id}/ide/diagnostics", sessionId).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.items").isArray())
            .andExpect(jsonPath("$.errors").value(0)).andExpect(jsonPath("$.warnings").value(0));

        // 6. Analyze Stack Trace
        String stackBody = json.writeValueAsString(Map.of("text",
            "java.lang.RuntimeException: boom\n\tat com.demo.CommandTaskManager.launchTask(CommandTaskManager.java:4)\n"));
        mvc.perform(post("/api/sessions/{id}/ide/analyze-stacktrace", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(stackBody)).andExpect(status().isOk()).andExpect(jsonPath("$.language").value("java"))
            .andExpect(jsonPath("$.inProjectCount").value(1))
            .andExpect(jsonPath("$.snippets[0].path").value("src/main/java/com/demo/CommandTaskManager.java"))
            .andExpect(jsonPath("$.aiPrompt").value(Matchers.containsString("CommandTaskManager.java:4")));

        // 7. Find in Files (全文代码搜索)
        mvc.perform(get("/api/sessions/{id}/ide/find-in-files", sessionId).param("q", "launchTask")
            .param("caseSensitive", "true").param("wholeWord", "true").param("glob", "*.java"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.totalMatches").value(2))
            .andExpect(jsonPath("$.fileCount").value(2));

        // 8. File Tree CRUD (新建/重命名/删除)
        mvc.perform(post("/api/sessions/{id}/ide/fs/create", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "src/main/java/com/demo/Draft.java", "directory", false))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.path").value("src/main/java/com/demo/Draft.java"))
            .andExpect(jsonPath("$.action").value("created"));
        mvc.perform(post("/api/sessions/{id}/ide/fs/rename", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("fromPath", "src/main/java/com/demo/Draft.java", "toPath",
                "src/main/java/com/demo/Final.java"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.path").value("src/main/java/com/demo/Final.java"))
            .andExpect(jsonPath("$.action").value("renamed"));
        mvc.perform(post("/api/sessions/{id}/ide/fs/delete", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "src/main/java/com/demo/Final.java"))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.action").value("deleted"));
    }

    @Test
    void enforcesSessionLookupAndPathValidatorBoundaries() throws Exception {
        Files.writeString(workspace.resolve("Demo.java"), "class Demo {}\n");
        Files.createDirectories(workspace.resolve(".pilot"));
        Files.writeString(workspace.resolve(".pilot/pilot.db"), "secret");
        String sessionId = createSession();

        // 不存在的会话统一返回 404
        mvc.perform(get("/api/sessions/{id}/ide/search-everywhere", "missing-session").param("q", "Demo"))
            .andExpect(status().isNotFound());
        mvc.perform(post("/api/sessions/{id}/ide/diagnostics", "missing-session")
            .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNotFound());

        // 路径越界与 .pilot 目录全部返回 400
        mvc.perform(get("/api/sessions/{id}/ide/outline", sessionId).param("path", "../outside.java"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/sessions/{id}/ide/outline", sessionId).param("path", ".pilot/pilot.db"))
            .andExpect(status().isBadRequest());
        mvc.perform(
            get("/api/sessions/{id}/ide/definition", sessionId).param("path", "../outside.java").param("line", "1"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/sessions/{id}/ide/references", sessionId).param("path", "Demo.java").param("line", "0"))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/ide/definition", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "../outside.java", "line", 1))))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/ide/references", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "Demo.java")))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/ide/diagnostics", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("path", "../outside.java")))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/ide/analyze-stacktrace", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("text", "   ")))).andExpect(status().isBadRequest());
    }

    private String createSession() throws Exception {
        String body = json.writeValueAsString(Map.of("workspace", workspace.toString()));
        String response = mvc.perform(post("/api/sessions").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asString();
    }
}
