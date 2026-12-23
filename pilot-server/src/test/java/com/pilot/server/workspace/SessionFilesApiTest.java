package com.pilot.server.workspace;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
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
class SessionFilesApiTest {
    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @TempDir
    Path workspace;

    @Test
    void draftWorkspaceIndexSupportsUnicodeAndSkipsBuildArtifacts() throws Exception {
        registerProject();
        Files.createDirectories(workspace.resolve("源码"));
        Files.createDirectories(workspace.resolve("node_modules"));
        Files.writeString(workspace.resolve("源码/测试 file.txt"), "内容");
        Files.writeString(workspace.resolve("node_modules/ignored.js"), "ignored");
        mvc.perform(get("/api/workspaces/files/flat").param("path", workspace.toString())).andExpect(status().isOk())
            .andExpect(jsonPath("$.files.length()").value(1)).andExpect(jsonPath("$.files[0]").value("源码/测试 file.txt"));
    }

    @Test
    void draftWorkspaceIndexValidatesPathAndHonorsLimits() throws Exception {
        registerProject();
        Files.writeString(workspace.resolve("a.txt"), "a");
        Files.writeString(workspace.resolve("b.txt"), "b");
        mvc.perform(get("/api/workspaces/files/flat").param("path", workspace.toString()).param("limit", "1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.files.length()").value(1))
            .andExpect(jsonPath("$.truncated").value(true));
        for (String invalid : new String[] {"", workspace.resolve("missing").toString(),
            workspace.resolve("a.txt").toString()}) {
            mvc.perform(get("/api/workspaces/files/flat").param("path", invalid)).andExpect(status().isBadRequest());
        }
    }

    @Test
    void draftWorkspaceIndexDoesNotFollowSymlinks() throws Exception {
        registerProject();
        Path outside = Files.createTempDirectory("pilot-outside-");
        try {
            Files.writeString(outside.resolve("private.txt"), "outside");
            try {
                Files.createSymbolicLink(workspace.resolve("link"), outside);
            } catch (UnsupportedOperationException | FileSystemException e) {
                return;
            }
            mvc.perform(get("/api/workspaces/files/flat").param("path", workspace.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.files.length()").value(0));
            mvc.perform(get("/api/workspaces/files").param("root", workspace.toString()).param("path", "link"))
                .andExpect(status().isBadRequest());
            mvc.perform(
                get("/api/workspaces/file").param("root", workspace.toString()).param("path", "link/private.txt"))
                .andExpect(status().isBadRequest());
        } finally {
            Files.deleteIfExists(workspace.resolve("link"));
            Files.deleteIfExists(outside.resolve("private.txt"));
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void draftTreeAndPreviewShareSessionPathValidation() throws Exception {
        registerProject();
        Files.createDirectories(workspace.resolve("源码"));
        Files.writeString(workspace.resolve("源码/测试 文件.md"), "内容");
        mvc.perform(get("/api/workspaces/files").param("root", workspace.toString())).andExpect(status().isOk())
            .andExpect(jsonPath("$.entries[0].directory").value(true));
        mvc.perform(get("/api/workspaces/files").param("root", workspace.toString()).param("path", "源码"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.entries[0].path").value("源码/测试 文件.md"));
        mvc.perform(get("/api/workspaces/file").param("root", workspace.toString()).param("path", "源码/测试 文件.md"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.content").value("内容"));
        for (String endpoint : new String[] {"files", "file"}) {
            mvc.perform(
                get("/api/workspaces/" + endpoint).param("root", workspace.toString()).param("path", "../outside"))
                .andExpect(status().isBadRequest());
        }
        mvc.perform(get("/api/workspaces/file").param("root", workspace.toString()).param("path", "源码"))
            .andExpect(status().isBadRequest());
        Files.write(workspace.resolve("binary.bin"), new byte[] {0, 1, 2});
        mvc.perform(get("/api/workspaces/file").param("root", workspace.toString()).param("path", "binary.bin"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.binary").value(true));
    }

    @Test
    void rejectsUnregisteredWorkspaceAndDotPilotFiles() throws Exception {
        Files.writeString(workspace.resolve("secret.txt"), "nope");
        mvc.perform(get("/api/workspaces/file").param("root", workspace.toString()).param("path", "secret.txt"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/workspaces/file/raw").param("root", workspace.toString()).param("path", "secret.txt"))
            .andExpect(status().isBadRequest());

        registerProject();
        Files.createDirectories(workspace.resolve(".pilot"));
        Files.writeString(workspace.resolve(".pilot/pilot.db"), "db");
        mvc.perform(get("/api/workspaces/file").param("root", workspace.toString()).param("path", ".pilot/pilot.db"))
            .andExpect(status().isBadRequest());
        mvc.perform(
            get("/api/workspaces/file/raw").param("root", workspace.toString()).param("path", ".pilot/pilot.db"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void listsDirectoriesBeforeFiles() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("README.md"), "# demo");
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/files", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.path").value("")).andExpect(jsonPath("$.entries[0].name").value("src"))
            .andExpect(jsonPath("$.entries[0].directory").value(true))
            .andExpect(jsonPath("$.entries[1].name").value("README.md"))
            .andExpect(jsonPath("$.entries[1].directory").value(false));
    }

    @Test
    void returnsRelativePathsForNestedDirectories() throws Exception {
        Files.createDirectories(workspace.resolve("src/main"));
        Files.writeString(workspace.resolve("src/main/App.java"), "class App {}");
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/files", sessionId).param("path", "src/main")).andExpect(status().isOk())
            .andExpect(jsonPath("$.path").value("src/main")).andExpect(jsonPath("$.parent").value("src"))
            .andExpect(jsonPath("$.entries[0].path").value("src/main/App.java"));
    }

    @Test
    void listsEveryFileRecursivelyForMentions() throws Exception {
        Files.createDirectories(workspace.resolve("pilot-core/src"));
        Files.createDirectories(workspace.resolve("node_modules/lib"));
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");
        Files.writeString(workspace.resolve("pilot-core/src/App.java"), "class App {}");
        Files.writeString(workspace.resolve("node_modules/lib/index.js"), "export {};");
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/files/flat", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.files.length()").value(2))
            .andExpect(jsonPath("$.files[0]").value("pilot-core/src/App.java"))
            .andExpect(jsonPath("$.files[1]").value("pom.xml")).andExpect(jsonPath("$.truncated").value(false));
    }

    @Test
    void truncatesFlatListWhenLimitIsReached() throws Exception {
        Files.writeString(workspace.resolve("a.txt"), "a");
        Files.writeString(workspace.resolve("b.txt"), "b");
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/files/flat", sessionId).param("limit", "1")).andExpect(status().isOk())
            .andExpect(jsonPath("$.files.length()").value(1)).andExpect(jsonPath("$.truncated").value(true));
    }

    @Test
    void flatListUsesBfsPrioritizingRootFilesAndSkipsRuntimeNoise() throws Exception {
        Files.createDirectories(workspace.resolve(".pilot-eval/data/node/include"));
        Files.createDirectories(workspace.resolve(".pilot-maintenance/abc"));
        Files.createDirectories(workspace.resolve("aaa-deep/sub/nested"));
        Files.writeString(workspace.resolve(".pilot-eval/data/node/include/a.h"), "h");
        Files.writeString(workspace.resolve(".pilot-maintenance/abc/lock"), "lock");
        Files.writeString(workspace.resolve(".DS_Store"), "junk");
        Files.writeString(workspace.resolve("AGENTS.md"), "# rules");
        Files.writeString(workspace.resolve("README.md"), "# readme");
        for (int i = 0; i < 6; i++) {
            Files.writeString(workspace.resolve("aaa-deep/sub/nested/f" + i + ".txt"), "x");
        }
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/files/flat", sessionId).param("limit", "3")).andExpect(status().isOk())
            .andExpect(jsonPath("$.truncated").value(true)).andExpect(jsonPath("$.files.length()").value(3))
            .andExpect(jsonPath("$.files").value(Matchers.hasItems("AGENTS.md", "README.md")));
        mvc.perform(get("/api/sessions/{id}/files", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.entries[*].name").value(Matchers.not(Matchers.hasItem(".pilot-eval"))))
            .andExpect(jsonPath("$.entries[*].name").value(Matchers.not(Matchers.hasItem(".DS_Store"))));
    }

    @Test
    void previewsTextFileContent() throws Exception {
        Files.writeString(workspace.resolve("a.txt"), "第一行\n第二行\n");
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/file", sessionId).param("path", "a.txt")).andExpect(status().isOk())
            .andExpect(jsonPath("$.path").value("a.txt")).andExpect(jsonPath("$.binary").value(false))
            .andExpect(jsonPath("$.content").value("第一行\n第二行\n"));
    }

    @Test
    void previewsLargeInteractiveHtmlAndSvgWithExactMimeTypesAndSafeRawDownloads() throws Exception {
        String html = "<!doctype html><html><body>" + "<section>pilot</section>".repeat(4_000) + "</body></html>";
        String svg =
            "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 100 100\"><rect width=\"100\" height=\"100\"/></svg>";
        Files.createDirectories(workspace.resolve("docs"));
        Files.writeString(workspace.resolve("docs/overview.html"), html);
        Files.writeString(workspace.resolve("docs/diagram.svg"), svg);
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/file", sessionId).param("path", "docs/overview.html"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("text"))
            .andExpect(jsonPath("$.mimeType").value("text/html")).andExpect(jsonPath("$.truncated").value(false))
            .andExpect(jsonPath("$.content").value(html)).andExpect(jsonPath("$.sha256").isNotEmpty());

        mvc.perform(get("/api/sessions/{id}/file", sessionId).param("path", "docs/diagram.svg"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("text"))
            .andExpect(jsonPath("$.mimeType").value("image/svg+xml")).andExpect(jsonPath("$.truncated").value(false))
            .andExpect(jsonPath("$.content").value(svg)).andExpect(jsonPath("$.sha256").isNotEmpty());

        for (String path : List.of("docs/overview.html", "docs/diagram.svg")) {
            mvc.perform(get("/api/sessions/{id}/file/raw", sessionId).param("path", path)).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/octet-stream"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"))
                .andExpect(header().string("Content-Disposition", containsString("attachment")));
        }

        mvc.perform(
            get("/api/sessions/{id}/file/raw", sessionId).param("path", "docs/diagram.svg").param("headBytes", "16"))
            .andExpect(status().isOk()).andExpect(header().string("Content-Type", "application/octet-stream"))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Content-Security-Policy", "default-src 'none'; sandbox"))
            .andExpect(header().string("X-Pilot-Truncated", "true"));
    }

    @Test
    void previewsOnlySupportedWorkspaceImages() throws Exception {
        byte[] png = new byte[] {(byte)0x89, 'P', 'N', 'G'};
        Files.write(workspace.resolve("截图.png"), png);
        Files.write(workspace.resolve("image.svg"), "<svg/>".getBytes(StandardCharsets.UTF_8));
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/file/image", sessionId).param("path", "截图.png")).andExpect(status().isOk())
            .andExpect(header().string("Content-Type", "image/png")).andExpect(content().bytes(png));
        mvc.perform(get("/api/sessions/{id}/file/image", sessionId).param("path", "image.svg"))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/sessions/{id}/file/image", sessionId).param("path", "../outside.png"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void rejectsPathOutsideWorkspace() throws Exception {
        String sessionId = createSession();

        mvc.perform(get("/api/sessions/{id}/file", sessionId).param("path", "../outside.txt"))
            .andExpect(status().isBadRequest());
    }

    @Test
    void savesTextFileWithOptimisticHashCheckAndRejectsUnsafePaths() throws Exception {
        Files.writeString(workspace.resolve("note.ts"), "export const v = 1;\n");
        Files.write(workspace.resolve("blob.bin"), new byte[] {0, 1, 2, 3});
        Files.createDirectories(workspace.resolve(".git"));
        Files.writeString(workspace.resolve(".git/config"), "[core]\n");
        String sessionId = createSession();

        String preview =
            mvc.perform(get("/api/sessions/{id}/file", sessionId).param("path", "note.ts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.sha256").isNotEmpty()).andReturn().getResponse().getContentAsString();
        String hash = json.readTree(preview).get("sha256").asString();

        // 匹配 expectedHash 时成功落盘并返回新 hash
        String saveOk = json
            .writeValueAsString(Map.of("path", "note.ts", "content", "export const v = 2;\n", "expectedHash", hash));
        mvc.perform(
            post("/api/sessions/{id}/file/save", sessionId).contentType(MediaType.APPLICATION_JSON).content(saveOk))
            .andExpect(status().isOk()).andExpect(jsonPath("$.path").value("note.ts"))
            .andExpect(jsonPath("$.sha256").isNotEmpty());
        Assertions.assertEquals("export const v = 2;\n", Files.readString(workspace.resolve("note.ts")));

        // 使用过期 hash 时返回 409 Conflict，不覆盖磁盘内容
        String saveStale = json
            .writeValueAsString(Map.of("path", "note.ts", "content", "export const v = 999;\n", "expectedHash", hash));
        mvc.perform(
            post("/api/sessions/{id}/file/save", sessionId).contentType(MediaType.APPLICATION_JSON).content(saveStale))
            .andExpect(status().isConflict());
        Assertions.assertEquals("export const v = 2;\n", Files.readString(workspace.resolve("note.ts")));

        // 越界路径、.git 内部文件与二进制文件均拒绝保存
        for (String badPath : new String[] {"../escape.ts", ".git/config", "blob.bin"}) {
            String badBody = json.writeValueAsString(Map.of("path", badPath, "content", "x"));
            mvc.perform(post("/api/sessions/{id}/file/save", sessionId).contentType(MediaType.APPLICATION_JSON)
                .content(badBody)).andExpect(status().isBadRequest());
        }
    }

    @Test
    void createSessionUnderProjectAcceptsSymlinkAliasOfProjectFolder() throws Exception {
        Path alias = workspace.getParent().resolve("symlink-alias-" + System.nanoTime());
        try {
            Files.createSymbolicLink(alias, workspace);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.assumeTrue(false, "当前环境不支持创建符号链接: " + e.getMessage());
        }
        try {
            String projBody =
                json.writeValueAsString(Map.of("name", "symlink-proj", "folders", List.of(alias.toString())));
            String projResp =
                mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON).content(projBody))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            String projectId = json.readTree(projResp).get("id").asString();

            String sessBody = json.writeValueAsString(Map.of("projectId", projectId, "workspace", alias.toString()));
            mvc.perform(post("/api/sessions").contentType(MediaType.APPLICATION_JSON).content(sessBody))
                .andExpect(status().isOk());
        } finally {
            Files.deleteIfExists(alias);
        }
    }

    private void registerProject() throws Exception {
        String body = json.writeValueAsString(Map.of("name", "test-proj", "folders", List.of(workspace.toString())));
        mvc.perform(post("/api/projects").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk());
    }

    private String createSession() throws Exception {
        String body = json.writeValueAsString(Map.of("workspace", workspace.toString()));
        String response = mvc.perform(post("/api/sessions").contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(response).get("id").asString();
    }
}
