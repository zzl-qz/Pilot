package com.pilot.server.workspace;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

import com.pilot.server.WindowsJdkLoopbackSensitive;
import com.pilot.server.security.LocalControlTestConfig;

import tools.jackson.databind.ObjectMapper;

/** Wave 3 Track 3D 后端回归：分支整体审阅、受确认 Amend/Push/PR 与工作区符号/规则索引。 */
@SpringBootTest(properties = "pilot.store=memory")
@AutoConfigureMockMvc
@Import(LocalControlTestConfig.class)
@WindowsJdkLoopbackSensitive
class BranchReviewAndGitActionsTest {
    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @TempDir
    Path tempRoot;

    @Test
    void branchDiffReviewAndConfirmedAmendPushFlowWithBareRemote() throws Exception {
        Path bareRemote = tempRoot.resolve("remote.git");
        Path repo = tempRoot.resolve("repo");
        Files.createDirectories(bareRemote);
        Files.createDirectories(repo);
        git(bareRemote, "init", "--bare");
        initRepo(repo);
        git(repo, "remote", "add", "origin", bareRemote.toString());
        git(repo, "push", "-u", "origin", "main");

        // 切出特性分支并提交两次改动（修改 + 新增）
        git(repo, "switch", "-c", "feat/branch-review");
        Files.writeString(repo.resolve("README.md"), "# Demo\nAdded branch line\n", StandardCharsets.UTF_8);
        git(repo, "add", "README.md");
        git(repo, "commit", "-m", "feat: update readme");

        Files.createDirectories(repo.resolve("src"));
        Files.writeString(repo.resolve("src/Helper.java"), "public class Helper {}\n", StandardCharsets.UTF_8);
        git(repo, "add", "src/Helper.java");
        git(repo, "commit", "-m", "feat: add Helper");

        String sessionId = createSession(repo);

        // 1. 分支整体 Diff（自动检测 base）
        mvc.perform(get("/api/sessions/{id}/changes/branch", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.gitRepository").value(true))
            .andExpect(jsonPath("$.branch").value("feat/branch-review")).andExpect(jsonPath("$.commitCount").value(2))
            .andExpect(jsonPath("$.files.length()").value(2))
            .andExpect(jsonPath("$.files[*].path", hasItem("README.md")))
            .andExpect(jsonPath("$.files[*].path", hasItem("src/Helper.java")));

        // 拒绝非法 option 注入的 base 参数
        mvc.perform(get("/api/sessions/{id}/changes/branch", sessionId).param("base", "--exec=evil"))
            .andExpect(status().isBadRequest());

        // 2. Push 预检：尚无上游，ahead=2，commits 有 2 条
        mvc.perform(get("/api/sessions/{id}/changes/push-preview", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.branch").value("feat/branch-review")).andExpect(jsonPath("$.remote").value("origin"))
            .andExpect(jsonPath("$.hasUpstream").value(false)).andExpect(jsonPath("$.ahead").value(2))
            .andExpect(jsonPath("$.protectedBranch").value(false)).andExpect(jsonPath("$.commits.length()").value(2));

        // 3. Amend 硬门禁：未确认拒绝 400
        mvc.perform(post("/api/sessions/{id}/changes/amend", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("message", "unconfirmed", "confirmed", false))))
            .andExpect(status().isBadRequest());

        // 未推送分支确认 Amend 成功
        String originalSha = gitOut(repo, "rev-parse", "HEAD").strip();
        mvc.perform(post("/api/sessions/{id}/changes/amend", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("message", "feat: add Helper (amended)", "confirmed", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.subject").value("feat: add Helper (amended)"))
            .andExpect(jsonPath("$.branch").value("feat/branch-review"));
        assertNotEquals(originalSha, gitOut(repo, "rev-parse", "HEAD").strip());

        // 4. Push 硬门禁与已推送 Amend + 安全强推验证
        verifyPushAndPushedAmendFlow(sessionId);
    }

    private void verifyPushAndPushedAmendFlow(String sessionId) throws Exception {
        // Push 硬门禁：未确认 400、强推未二次确认 400、参数注入 400
        mvc.perform(post("/api/sessions/{id}/changes/push", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("confirmed", false)))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/changes/push", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("confirmed", true, "force", true, "forceConfirmed", false))))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/changes/push", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("confirmed", true, "remote", "--upload-pack=bad"))))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/changes/push", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("confirmed", true, "branch", "-bad"))))
            .andExpect(status().isBadRequest());

        // 正常确认推送至本地 bare 远端并自动建立上游 (-u)
        mvc.perform(post("/api/sessions/{id}/changes/push", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("confirmed", true)))).andExpect(status().isOk())
            .andExpect(jsonPath("$.ok").value(true)).andExpect(jsonPath("$.remote").value("origin"))
            .andExpect(jsonPath("$.branch").value("feat/branch-review"));

        // 5. 已推送 HEAD 的 Amend 保护：默认返回 409，勾选 allowPushed=true 后允许改写
        mvc.perform(post("/api/sessions/{id}/changes/amend", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("message", "rewrite pushed", "confirmed", true))))
            .andExpect(status().isConflict());
        mvc.perform(post("/api/sessions/{id}/changes/amend", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(
                Map.of("message", "rewrite pushed allowed", "confirmed", true, "allowPushed", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.subject").value("rewrite pushed allowed"));

        // 改写已推送历史后 push-preview 提示 behind=1 & requiresForce=true，使用 --force-with-lease 成功推送
        mvc.perform(get("/api/sessions/{id}/changes/push-preview", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$.hasUpstream").value(true)).andExpect(jsonPath("$.behind").value(1))
            .andExpect(jsonPath("$.ahead").value(1)).andExpect(jsonPath("$.requiresForce").value(true));
        mvc.perform(post("/api/sessions/{id}/changes/push", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("confirmed", true, "force", true, "forceConfirmed", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
    }

    @Test
    void createPrEnforcesConfirmationAndFallsBackGracefullyAcrossProviders() throws Exception {
        Path repo = tempRoot.resolve("pr-repo");
        Files.createDirectories(repo);
        initRepo(repo);
        git(repo, "switch", "-c", "feat/pr-demo");
        git(repo, "remote", "add", "origin", "https://gitee.com/pilot-org/pilot-app.git");

        String sessionId = createSession(repo);

        // 未确认与空标题均拒绝 400
        mvc.perform(post("/api/sessions/{id}/changes/pr", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("title", "Demo PR", "confirmed", false))))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/sessions/{id}/changes/pr", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(Map.of("title", "   ", "confirmed", true))))
            .andExpect(status().isBadRequest());

        // Gitee 远端优雅降级为浏览器对比链接
        mvc.perform(post("/api/sessions/{id}/changes/pr", sessionId).contentType(MediaType.APPLICATION_JSON)
            .content(json.writeValueAsString(
                Map.of("title", "新增分支审阅", "body", "支持 Amend 与 Push", "base", "main", "confirmed", true))))
            .andExpect(status().isOk()).andExpect(jsonPath("$.created").value(false))
            .andExpect(
                jsonPath("$.compareUrl").value("https://gitee.com/pilot-org/pilot-app/pull/new/feat%2Fpr-demo...main"))
            .andExpect(jsonPath("$.fallbackReason", containsString("gitee.com")))
            .andExpect(jsonPath("$.title").value("新增分支审阅"));

        // GitHub 远端但缺少 gh CLI 时优雅降级为带标题的 GitHub compare URL
        git(repo, "remote", "set-url", "origin", "git@github.com:octo/pilot.git");
        BranchGitOperationsService noGhService = new BranchGitOperationsService(p -> false);
        BranchGitOperationsService.CreatePrResult ghFallback =
            noGhService.createPr(repo, "Add Wave 3D", "PR body", "main", false, true);
        assertFalse(ghFallback.created());
        assertTrue(ghFallback.compareUrl().startsWith("https://github.com/octo/pilot/compare/main...feat%2Fpr-demo"));
        assertTrue(ghFallback.fallbackReason().contains("gh"));

        // GitLab SSH URL 解析验证
        git(repo, "remote", "set-url", "origin", "git@gitlab.com:acme/backend.git");
        BranchGitOperationsService.CreatePrResult gitlabFallback =
            noGhService.createPr(repo, "GitLab MR", "", "main", false, true);
        assertFalse(gitlabFallback.created());
        assertEquals(
            "https://gitlab.com/acme/backend/-/merge_requests/new?merge_request[source_branch]=feat%2Fpr-demo&merge_request[target_branch]=main",
            gitlabFallback.compareUrl());
    }

    @Test
    void listsWorkspaceSymbolsAndRulesWithFilteringAndExclusions() throws Exception {
        Path ws = tempRoot.resolve("symbol-ws");
        Files.createDirectories(ws.resolve("src/main"));
        Files.createDirectories(ws.resolve("node_modules/pkg"));
        Files.createDirectories(ws.resolve(".pilot/rules"));
        Files.createDirectories(ws.resolve(".cursor/rules"));

        Files.writeString(ws.resolve("src/main/OrderService.java"), """
            package demo;
            public class OrderService {}
            public interface OrderRepository {}
            public record OrderSummary(String id) {}
            """, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("src/main/utils.ts"), """
            export function formatOrderTotal(n: number) { return String(n); }
            export const computeOrderTax = (n: number) => n * 0.1;
            """, StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("src/main/worker.py"), "def process_order(x):\n    return x\n",
            StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("src/main/server.go"), "func handleOrder() {}\n", StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("node_modules/pkg/OrderIgnored.js"), "export function OrderIgnored() {}\n",
            StandardCharsets.UTF_8);

        Files.writeString(ws.resolve("AGENTS.md"), "# 项目约定\n\n## Git 提交规范\n使用中文提交。\n", StandardCharsets.UTF_8);
        Files.writeString(ws.resolve("CLAUDE.md"), "# Claude Notes\n", StandardCharsets.UTF_8);
        Files.writeString(ws.resolve(".pilot/rules/security.md"), "# 安全规则\n禁止泄露密钥。\n", StandardCharsets.UTF_8);
        Files.writeString(ws.resolve(".cursor/rules/frontend.mdc"), "禁止裸 button。\n", StandardCharsets.UTF_8);

        String sessionId = createSession(ws);

        // 符号检索：跨语言命中 Order，排除 node_modules
        mvc.perform(get("/api/sessions/{id}/files/symbols", sessionId).param("q", "order").param("limit", "20"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(greaterThanOrEqualTo(6)))
            .andExpect(jsonPath("$[*].name", hasItem("OrderService")))
            .andExpect(jsonPath("$[*].name", hasItem("OrderRepository")))
            .andExpect(jsonPath("$[*].name", hasItem("OrderSummary")))
            .andExpect(jsonPath("$[*].name", hasItem("formatOrderTotal")))
            .andExpect(jsonPath("$[*].name", hasItem("computeOrderTax")))
            .andExpect(jsonPath("$[*].name", hasItem("process_order")))
            .andExpect(jsonPath("$[*].name", hasItem("handleOrder")))
            .andExpect(jsonPath("$[*].name", not(hasItem("OrderIgnored"))));

        // 规则检索：返回 AGENTS.md 及其标题、CLAUDE.md、.pilot/rules 与 .cursor/rules
        mvc.perform(get("/api/sessions/{id}/rules/list", sessionId)).andExpect(status().isOk())
            .andExpect(jsonPath("$[*].path", hasItem("AGENTS.md")))
            .andExpect(jsonPath("$[*].label", hasItem("Git 提交规范")))
            .andExpect(jsonPath("$[*].path", hasItem("CLAUDE.md")))
            .andExpect(jsonPath("$[*].path", hasItem(".pilot/rules/security.md")))
            .andExpect(jsonPath("$[*].path", hasItem(".cursor/rules/frontend.mdc")));

        mvc.perform(get("/api/sessions/{id}/rules/list", sessionId).param("q", "安全")).andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].path").value(".pilot/rules/security.md"));
    }

    private void initRepo(Path dir) throws Exception {
        git(dir, "init", "-b", "main");
        git(dir, "config", "user.name", "Pilot Tester");
        git(dir, "config", "user.email", "tester@pilot.local");
        Files.writeString(dir.resolve("README.md"), "# Demo\n", StandardCharsets.UTF_8);
        git(dir, "add", "README.md");
        git(dir, "commit", "-m", "chore: init");
    }

    private String createSession(Path workspace) throws Exception {
        String body = mvc
            .perform(post("/api/sessions").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", "测试会话", "workspace", workspace.toString()))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).get("id").asText();
    }

    private static void git(Path dir, String... args) throws Exception {
        String out = gitOut(dir, args);
        assertTrue(out != null);
    }

    private static String gitOut(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(List.of(args));
        Process process = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), "git " + String.join(" ", args) + " failed: " + output);
        return output;
    }
}
