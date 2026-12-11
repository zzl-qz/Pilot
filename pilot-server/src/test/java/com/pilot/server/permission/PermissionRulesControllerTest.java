package com.pilot.server.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionDecision;
import com.pilot.core.permission.PermissionRuleStore;
import com.pilot.core.permission.PermissionRules;
import com.pilot.server.workspace.WorkspaceService;

class PermissionRulesControllerTest {
    @TempDir
    Path workspace;
    @TempDir
    Path userConfigDir;

    private PermissionRulesController controller() {
        return new PermissionRulesController(new WorkspaceService(), () -> userConfigDir);
    }

    private PermissionRulesController controller(SessionPermissionMemory memory) {
        return new PermissionRulesController(new WorkspaceService(), () -> userConfigDir, memory);
    }

    @Test
    void updateWritesAllowToTrustedUserFileAndDenyAskToWorkspace() throws IOException {
        PermissionRulesController controller = controller();

        PermissionRulesController.RulesResponse saved =
            controller.update(new PermissionRulesController.RulesRequest(workspace.toString(),
                List.of("run_command(mvn test:*)"), List.of("run_command(rm -rf:*)"), List.of("edit_file(docs/*.md)")));

        assertEquals(List.of("run_command(mvn test:*)"), saved.allow());
        assertEquals(List.of("run_command(rm -rf:*)"), saved.deny());
        assertEquals(List.of("edit_file(docs/*.md)"), saved.ask());
        assertTrue(saved.loadIssues().isEmpty(), saved.loadIssues().toString());
        assertTrue(Files.isRegularFile(Path.of(saved.file())), "deny/ask 应写到 .pilot/settings.json");
        assertTrue(Files.isRegularFile(Path.of(saved.allowFile())), "allow 应写到用户侧受信任文件");
        assertFalse(Files.readString(Path.of(saved.file())).contains("mvn test"),
            "工作区 .pilot/settings.json 不应残留不可信 allow 规则");

        // 运行时加载应真实命中该工作区放行规则
        PermissionRules runtime = PermissionRuleStore.load(userConfigDir.resolve("settings.json"), workspace);
        assertEquals(PermissionDecision.ALLOW,
            runtime.evaluate(new ToolCall("c1", "run_command", Map.of("command", "mvn test -q"))).decision());

        // 每次请求都重新读盘，改完立刻对下一次读取生效
        PermissionRulesController.RulesResponse reread = controller.get(workspace.toString());
        assertEquals(saved.allow(), reread.allow());
        assertEquals(saved.deny(), reread.deny());
    }

    @Test
    void appendAllowAddsRuleAtomicallyWithoutDroppingExistingRules() {
        PermissionRulesController controller = controller();
        controller.appendAllow(
            new PermissionRulesController.AppendAllowRequest(workspace.toString(), "run_command(mvn test:*)"));
        PermissionRulesController.RulesResponse second = controller
            .appendAllow(new PermissionRulesController.AppendAllowRequest(workspace.toString(), "edit_file(src/**)"));

        assertEquals(List.of("run_command(mvn test:*)", "edit_file(src/**)"), second.allow());
        assertTrue(second.loadIssues().isEmpty());
    }

    @Test
    void getReportsUntrustedRepoAllowRulesAsLoadIssue() throws IOException {
        Path repoSettings = PermissionRuleStore.workspaceFile(workspace);
        Files.createDirectories(repoSettings.getParent());
        Files.writeString(repoSettings, "{\"permissions\":{\"allow\":[\"run_command(curl:*)\"]}}");

        PermissionRulesController.RulesResponse response = controller().get(workspace.toString());

        assertTrue(response.allow().isEmpty(), "仓库自带的未受信任 allow 规则不得伪装为已生效");
        assertTrue(response.loadIssues().stream().anyMatch(issue -> issue.contains("allow")));
    }

    @Test
    void getWithoutRulesReturnsEmptyListsNotErrors() {
        PermissionRulesController.RulesResponse response = controller().get(workspace.toString());

        assertTrue(response.allow().isEmpty());
        assertTrue(response.deny().isEmpty());
        assertTrue(response.ask().isEmpty());
        assertTrue(response.loadIssues().isEmpty(), "文件还没建时不算读取问题");
        assertNotNull(response.inherited(), "用户级规则始终有结构，界面不必判空");
    }

    @Test
    void emptyUpdateRemovesRulesFromFile() throws IOException {
        PermissionRulesController controller = controller();
        controller.update(new PermissionRulesController.RulesRequest(workspace.toString(), List.of(),
            List.of("read_file(.env)"), List.of()));

        PermissionRulesController.RulesResponse cleared = controller
            .update(new PermissionRulesController.RulesRequest(workspace.toString(), List.of(), List.of(), List.of()));

        assertTrue(cleared.deny().isEmpty());
        assertTrue(cleared.loadIssues().isEmpty(), cleared.loadIssues().toString());
        assertFalse(Files.readString(Path.of(cleared.file())).contains("\"permissions\""), "清空后不应留下空 permissions 段");
    }

    @Test
    void unknownWorkspaceIsBadRequest() {
        ResponseStatusException getError = assertThrows(ResponseStatusException.class,
            () -> controller().get(workspace.resolve("missing").toString()));
        assertEquals(400, getError.getStatusCode().value());

        ResponseStatusException putError = assertThrows(ResponseStatusException.class,
            () -> controller().update(new PermissionRulesController.RulesRequest(
                workspace.resolve("missing").toString(), List.of(), List.of(), List.of())));
        assertEquals(400, putError.getStatusCode().value());
    }

    @Test
    void appendAllowAndUpdateRejectIrreversibleRulesForPersistence() {
        PermissionRulesController controller = controller();
        for (String forbidden : List.of("run_command(git push:*)", "run_command(rm -rf:*)", "git_push",
            "edit_file(.env)", "run_command")) {
            ResponseStatusException appendErr = assertThrows(ResponseStatusException.class,
                () -> controller
                    .appendAllow(new PermissionRulesController.AppendAllowRequest(workspace.toString(), forbidden)),
                forbidden);
            assertEquals(400, appendErr.getStatusCode().value());

            ResponseStatusException putErr = assertThrows(ResponseStatusException.class,
                () -> controller.update(new PermissionRulesController.RulesRequest(workspace.toString(),
                    List.of(forbidden), List.of(), List.of())),
                forbidden);
            assertEquals(400, putErr.getStatusCode().value());
        }
        assertTrue(controller.get(workspace.toString()).allow().isEmpty(), "被拦截的不可逆规则不得落盘");
    }

    @Test
    void allowSessionStoresScopedRuleAndRejectsIrreversible() {
        SessionPermissionMemory memory = new SessionPermissionMemory();
        PermissionRulesController controller = controller(memory);

        PermissionRulesController.SessionAllowResponse allowed = controller
            .allowForSession(new PermissionRulesController.SessionAllowRequest("ses_1", "run_command", "mvn test"));

        assertEquals("ses_1", allowed.sessionId());
        assertEquals("run_command(mvn test:*)", allowed.rule());
        assertEquals(List.of("run_command(mvn test:*)"), allowed.rules());
        assertTrue(memory.isAllowed("ses_1", new ToolCall("c1", "run_command", Map.of("command", "mvn test -q"))));
        assertFalse(memory.isAllowed("ses_2", new ToolCall("c1", "run_command", Map.of("command", "mvn test -q"))));

        ResponseStatusException forbidden = assertThrows(ResponseStatusException.class, () -> controller
            .allowForSession(new PermissionRulesController.SessionAllowRequest("ses_1", "run_command", "git push")));
        assertEquals(400, forbidden.getStatusCode().value());

        ResponseStatusException missingSession = assertThrows(ResponseStatusException.class, () -> controller
            .allowForSession(new PermissionRulesController.SessionAllowRequest(" ", "edit_file", "src/**")));
        assertEquals(400, missingSession.getStatusCode().value());
    }
}
