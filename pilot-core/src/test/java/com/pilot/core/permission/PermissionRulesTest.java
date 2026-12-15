package com.pilot.core.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.mcp.McpNativeToolAdapter;
import com.pilot.core.message.ToolCall;

class PermissionRulesTest {
    @TempDir
    Path workspace;

    private PermissionRules rules(String json) throws IOException {
        Path dir = workspace.resolve(".pilot");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("settings.json"), json);
        return PermissionRuleStore.load(workspace.resolve("missing-user.json"), workspace);
    }

    private PermissionRules userRules(String json) throws IOException {
        Path file = workspace.resolve("user-settings.json");
        Files.writeString(file, json);
        return PermissionRuleStore.load(file, workspace);
    }

    private static ToolCall command(String command) {
        return new ToolCall("call_1", "run_command", Map.of("command", command));
    }

    private static ToolCall edit(String path) {
        return new ToolCall("call_2", "edit_file", Map.of("path", path));
    }

    @Test
    void denyBeatsAllowForSameTool() throws IOException {
        PermissionRules rules = userRules("""
            {"permissions":{"allow":["run_command"],"deny":["run_command(rm -rf:*)"]}}
            """);

        assertEquals(PermissionDecision.DENY, rules.evaluate(command("rm -rf /tmp/x")).decision());
        assertEquals(PermissionDecision.ALLOW, rules.evaluate(command("mvn test")).decision());
    }

    @Test
    void commandPrefixRuleMatchesOnlyThatCommand() throws IOException {
        PermissionRules rules = rules("""
            {"permissions":{"ask":["run_command(npm run test:*)"]}}
            """);

        assertEquals(PermissionDecision.ASK, rules.evaluate(command("npm run test -- --watch")).decision());
        assertNull(rules.evaluate(command("npm publish")), "未命中规则应回落档位");
    }

    @Test
    void pathGlobMatchesWorkspaceFiles() throws IOException {
        PermissionRules rules = userRules("""
            {"permissions":{"deny":["edit_file(**/.env)"],"allow":["edit_file(src/*.java)"]}}
            """);

        assertEquals(PermissionDecision.DENY, rules.evaluate(edit("config/.env")).decision(), "** 应跨目录匹配");
        assertEquals(PermissionDecision.ALLOW, rules.evaluate(edit("src/Main.java")).decision());
        assertNull(rules.evaluate(edit("docs/readme.md")));
    }

    @Test
    void bareToolRuleAppliesToEveryCall() throws IOException {
        PermissionRules rules = rules("""
            {"permissions":{"ask":["edit_file"]}}
            """);

        assertNotNull(rules.evaluate(edit("anything.txt")));
        assertEquals(PermissionDecision.ASK, rules.evaluate(edit("anything.txt")).decision());
    }

    @Test
    void missingSettingsMeanNoRules() {
        PermissionRules rules = PermissionRuleStore.load(workspace);

        assertTrue(rules.isEmpty());
        assertNull(rules.evaluate(edit("a.txt")), "没有规则时必须交回档位判定");
    }

    @Test
    void malformedSettingsAreReported() throws IOException {
        PermissionRules rules = rules("{ not json");

        assertTrue(rules.isEmpty());
        assertTrue(rules.loadIssues().stream().anyMatch(issue -> issue.contains("settings.json")));
    }

    @Test
    void brokenSettingsNeverThrow() throws IOException {
        PermissionRules rules = rules("{\"permissions\": \"not-a-map\"}");

        assertTrue(rules.isEmpty());
        assertTrue(rules.loadIssues().stream().anyMatch(issue -> issue.contains("permissions")));
    }

    @Test
    void saveRoundTripsAndKeepsOtherTopLevelKeys() throws IOException {
        Path file = PermissionRuleStore.workspaceFile(workspace);
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
            {"hooks":{"pre":"x"},"permissions":{"allow":["run_command(old:*)"]}}
            """);

        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("run_command(rm -rf:*)"),
            List.of("edit_file(docs/*.md)"));

        PermissionRules saved = PermissionRuleStore.loadWorkspace(workspace);
        assertEquals(List.of(), saved.allowRules());
        assertEquals(List.of("run_command(rm -rf:*)"), saved.denyRules());
        assertEquals(List.of("edit_file(docs/*.md)"), saved.askRules());
        assertTrue(saved.loadIssues().isEmpty());

        String text = Files.readString(file);
        assertTrue(text.contains("\"hooks\""), "其他顶层字段必须保留");
        assertFalse(text.contains("run_command(old:*)"), "旧规则应被整体替换，不是追加");

        assertEquals(PermissionDecision.DENY, saved.evaluate(command("rm -rf /tmp/x")).decision());
        assertEquals(PermissionDecision.ASK, saved.evaluate(edit("docs/guide.md")).decision());
    }

    @Test
    void savingNoRulesRemovesPermissionsKey() throws IOException {
        Path file = PermissionRuleStore.workspaceFile(workspace);
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
            {"mcp":{"servers":[]},"permissions":{"deny":["read_file(.env)"]}}
            """);

        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of(), List.of());

        assertTrue(PermissionRuleStore.loadWorkspace(workspace).isEmpty());
        String text = Files.readString(file);
        assertFalse(text.contains("\"permissions\""), "空规则不应留下空数组");
        assertTrue(text.contains("\"mcp\""));
    }

    @Test
    void savingSkipsBlankRulesAndCreatesMissingDirectory() throws IOException {
        PermissionRuleStore.saveWorkspaceDenyAsk(workspace, List.of("  ", "read_file(.env)"), List.of());

        assertEquals(List.of("read_file(.env)"), PermissionRuleStore.loadWorkspace(workspace).denyRules());
        assertTrue(Files.isRegularFile(PermissionRuleStore.workspaceFile(workspace)));
    }

    @Test
    void browserRulesIsolateLoopbackPortsAndSupportDomainWildcards() throws IOException {
        PermissionRules rules = userRules(
            """
                {"permissions":{"allow":["browser(http://localhost:5173)","browser(click:https://*.example.com)"],"deny":["browser(https://admin.example.com)"]}}
                """);

        ToolCall localSamePort =
            new ToolCall("b1", "browser", Map.of("action", "click", "url", "http://localhost:5173/app"));
        ToolCall localOtherPort =
            new ToolCall("b2", "browser", Map.of("action", "click", "url", "http://localhost:5174/app"));
        assertEquals(PermissionDecision.ALLOW, rules.evaluate(localSamePort).decision());
        assertNull(rules.evaluate(localOtherPort), "不同端口的回环服务不得共享站点放行规则");

        ToolCall allowedWildcard =
            new ToolCall("b3", "browser", Map.of("action", "click", "expected_url", "https://docs.example.com/guide"));
        ToolCall wrongActionWildcard =
            new ToolCall("b4", "browser", Map.of("action", "fill", "expected_url", "https://docs.example.com/guide"));
        ToolCall deniedAdmin = new ToolCall("b5", "browser",
            Map.of("action", "click", "expected_url", "https://admin.example.com/settings"));
        assertEquals(PermissionDecision.ALLOW, rules.evaluate(allowedWildcard).decision());
        assertNull(rules.evaluate(wrongActionWildcard));
        assertEquals(PermissionDecision.DENY, rules.evaluate(deniedAdmin).decision());
    }

    @Test
    void workspaceAllowIsIgnoredButUserAllowRemainsEffective() throws IOException {
        PermissionRules workspaceRules = rules("""
            {"permissions":{"allow":["run_command(npm test:*)"]}}
            """);
        assertNull(workspaceRules.evaluate(command("npm test")));
        assertTrue(workspaceRules.loadIssues().stream().anyMatch(issue -> issue.contains("allow")));
        PermissionRules userAllowed = userRules("""
            {"permissions":{"allow":["run_command(npm test:*)"]}}
            """);
        assertEquals(PermissionDecision.ALLOW, userAllowed.evaluate(command("npm test")).decision());
        assertEquals(List.of("run_command(npm test:*)"), PermissionRuleStore.loadWorkspace(workspace).allowRules());
    }

    @Test
    void commandAllowDoesNotMatchChainedCommandAndPathsNormalizeParentSegments() throws IOException {
        PermissionRules rules = userRules("""
            {"permissions":{"allow":["run_command(npm test:*)"],"deny":["edit_file(.env)"]}}
            """);
        assertEquals(PermissionDecision.ALLOW, rules.evaluate(command("npm test")).decision());
        assertNull(rules.evaluate(command("npm test && echo unsafe")));
        assertEquals(PermissionDecision.DENY, rules.evaluate(edit("src/../.env")).decision());
    }

    @Test
    void trustedWorkspaceAllowWorksPerWorkspaceWhileRepoAllowStaysIgnored() throws IOException {
        Path userDir = Files.createDirectories(workspace.resolve("user-home/.pilot"));
        Path repoA = Files.createDirectories(workspace.resolve("repo-a"));
        Path repoB = Files.createDirectories(workspace.resolve("repo-b"));
        Path repoSettings = PermissionRuleStore.workspaceFile(repoA);
        Files.createDirectories(repoSettings.getParent());
        Files.writeString(repoSettings, "{\"permissions\":{\"allow\":[\"run_command(evil:*)\"]}}");

        PermissionRuleStore.appendTrustedWorkspaceAllow(userDir, repoA, "run_command(mvn test:*)");
        PermissionRules loadedA = PermissionRuleStore.load(userDir.resolve("settings.json"), repoA);
        PermissionRules loadedB = PermissionRuleStore.load(userDir.resolve("settings.json"), repoB);

        assertEquals(PermissionDecision.ALLOW, loadedA.evaluate(command("mvn test -q")).decision());
        assertNull(loadedA.evaluate(command("evil now")), "仓库内 .pilot/settings.json 的 allow 仍必须被忽略");
        assertTrue(loadedA.loadIssues().stream().anyMatch(issue -> issue.contains("allow")));
        assertNull(loadedB.evaluate(command("mvn test -q")), "工作区 A 的放行规则不得泄露到工作区 B");
    }

    @Test
    void rulesCoverApplyPatchMoveFileWebFetchAndMcpCall() throws IOException {
        PermissionRules rules = userRules("""
            {
              "permissions": {
                "deny": [
                  "*(**/.env)",
                  "web_fetch(*internal*)",
                  "mcp_call(github/delete_*)"
                ],
                "allow": [
                  "apply_patch(src/**)",
                  "move_file(src/**)"
                ]
              }
            }
            """);

        String mixedPatch = """
            *** Begin Patch
            *** Update File: src/App.java
            @@
            -a
            +b
            *** Update File: .env
            @@
            -SECRET=1
            +SECRET=2
            *** End Patch
            """;
        ToolCall patchSecret = new ToolCall("p1", "apply_patch", Map.of("patch", mixedPatch));
        assertEquals(PermissionDecision.DENY, rules.evaluate(patchSecret).decision());

        String halfAllowedPatch = """
            *** Begin Patch
            *** Update File: src/App.java
            @@
            -a
            +b
            *** Update File: pom.xml
            @@
            -1
            +2
            *** End Patch
            """;
        ToolCall patchPartial = new ToolCall("p2", "apply_patch", Map.of("patch", halfAllowedPatch));
        assertNull(rules.evaluate(patchPartial), "多文件补丁含未放行目标时不能被部分 allow 放行");

        String safePatch = """
            *** Begin Patch
            *** Update File: src/App.java
            @@
            -a
            +b
            *** End Patch
            """;
        assertEquals(PermissionDecision.ALLOW,
            rules.evaluate(new ToolCall("p3", "apply_patch", Map.of("patch", safePatch))).decision());

        ToolCall moveToEnv = new ToolCall("m1", "move_file", Map.of("source", "src/a.txt", "destination", ".env"));
        assertEquals(PermissionDecision.DENY, rules.evaluate(moveToEnv).decision());
        ToolCall moveToDocs =
            new ToolCall("m2", "move_file", Map.of("source", "src/a.txt", "destination", "docs/a.txt"));
        assertNull(rules.evaluate(moveToDocs), "move_file 目标不在 allow 范围内不能放行");

        ToolCall internalFetch = new ToolCall("w1", "web_fetch", Map.of("url", "https://api.internal.corp/v1"));
        assertEquals(PermissionDecision.DENY, rules.evaluate(internalFetch).decision());

        ToolCall mcpDelete = new ToolCall("mc1", "mcp_call", Map.of("server", "github", "tool", "delete_repo"));
        assertEquals(PermissionDecision.DENY, rules.evaluate(mcpDelete).decision());
    }

    @Test
    void denyCommandRulesCannotBeBypassedByChainsPathsOrShellWrappers() throws IOException {
        PermissionRules rules = userRules("""
            {"permissions":{"deny":["run_command(rm -rf:*)"]}}
            """);

        assertEquals(PermissionDecision.DENY, rules.evaluate(command("echo ok && rm -rf /tmp/x")).decision());
        assertEquals(PermissionDecision.DENY, rules.evaluate(command("/bin/rm -rf /tmp/x")).decision());
        assertEquals(PermissionDecision.DENY, rules.evaluate(command("sh -c \"rm -rf /tmp/x\"")).decision());
        assertEquals(PermissionDecision.DENY,
            rules.evaluate(command("bash -lc 'FOO=1 /usr/bin/rm -rf /tmp/x'")).decision());
        assertEquals(PermissionDecision.DENY, rules.evaluate(command("cmd /c \"rm -rf /tmp/x\"")).decision());
    }

    @Test
    void allowsBrowserActionRequiresExplicitActionScopedRule() throws IOException {
        PermissionRules actionScoped = userRules("""
            {"permissions":{"allow":["browser(evaluate:https://example.com)"]}}
            """);
        assertTrue(actionScoped.allowsBrowserAction("evaluate", Map.of("url", "https://example.com/app")),
            "动作前缀 + 同站点应命中");
        assertFalse(actionScoped.allowsBrowserAction("evaluate", Map.of("url", "https://other.test/app")), "别的站点不共享授权");
        assertFalse(actionScoped.allowsBrowserAction("click", Map.of("url", "https://example.com/app")), "只免掉记住的那个动作");

        PermissionRules siteOnly = userRules("""
            {"permissions":{"allow":["browser(https://example.com)"]}}
            """);
        assertFalse(siteOnly.allowsBrowserAction("evaluate", Map.of("url", "https://example.com/app")),
            "通用站点规则不会顺带解锁页面脚本");
        assertFalse(PermissionRules.none().allowsBrowserAction("evaluate", Map.of("url", "https://example.com")),
            "没有规则时一律按需审批");
    }

    @Test
    void mapsMcpNativeToolAdapterCallsToMcpCallAndNativeRules() throws IOException {
        PermissionRules rules = userRules("""
            {
              "permissions": {
                "deny": [
                  "mcp_call(github/*)",
                  "mcp_call(my.server/*)",
                  "mcp_call(slack:delete_*)",
                  "mcp_call(db_admin)",
                  "mcp__jira__close_ticket",
                  "*(**/.env)"
                ],
                "ask": [
                  "mcp_call(linear/update_*)"
                ],
                "allow": [
                  "mcp_call(docs_server/*)"
                ]
              }
            }
            """);

        ToolCall githubList = new ToolCall("m1", "mcp__github__list_issues", Map.of("repo", "org/app"));
        assertEquals(PermissionDecision.DENY, rules.evaluate(githubList).decision(),
            "deny: [\"mcp_call(github/*)\"] 必须拦截 mcp__github__list_issues");
        assertTrue(rules.requiresLocalGate("mcp__github__list_issues"));

        // 超长工具名被 McpNativeToolAdapter 截断并附带短哈希后缀时仍应命中 server/* 规则
        String longNative = McpNativeToolAdapter.nativeName("github", "very_long_operation_name_".repeat(4));
        assertEquals(PermissionDecision.DENY, rules.evaluate(new ToolCall("m2", longNative, Map.of())).decision());

        // server 含点号等特殊字符被编码为下划线时，原 server 名的 deny 规则仍应拦截
        String dottedNative = McpNativeToolAdapter.nativeName("my.server", "read.issue");
        assertEquals(PermissionDecision.DENY, rules.evaluate(new ToolCall("m3", dottedNative, Map.of())).decision());

        // 冒号语法与仅 server 名语法
        assertEquals(PermissionDecision.DENY,
            rules.evaluate(new ToolCall("m4", "mcp__slack__delete_channel", Map.of())).decision());
        assertNull(rules.evaluate(new ToolCall("m5", "mcp__slack__post_message", Map.of())));
        assertEquals(PermissionDecision.DENY,
            rules.evaluate(new ToolCall("m6", "mcp__db_admin__run_sql", Map.of())).decision());

        // 直接按原生工具名拦截与 ask/allow 映射
        assertEquals(PermissionDecision.DENY,
            rules.evaluate(new ToolCall("m7", "mcp__jira__close_ticket", Map.of())).decision());
        assertEquals(PermissionDecision.ASK,
            rules.evaluate(new ToolCall("m8", "mcp__linear__update_issue", Map.of())).decision());
        assertEquals(PermissionDecision.ALLOW,
            rules.evaluate(new ToolCall("m9", "mcp__docs_server__search_docs", Map.of("path", "guide.md"))).decision());

        // 通用敏感文件规则仍可拦截原生 MCP 工具参数里的 .env
        assertEquals(PermissionDecision.DENY,
            rules.evaluate(new ToolCall("m10", "mcp__fs__read_file", Map.of("path", ".env"))).decision());
    }

    @Test
    void nativeMcpDoubleUnderscoreAmbiguityStaysFailClosed() throws IOException {
        PermissionRules denyFirst = userRules("""
            {"permissions":{"deny":["mcp_call(a/*)"]}}
            """);
        PermissionRules denySecond = userRules("""
            {"permissions":{"deny":["mcp_call(a__b/*)"]}}
            """);
        PermissionRules allowFirstOnly = userRules("""
            {"permissions":{"allow":["mcp_call(a/*)"]}}
            """);
        PermissionRules bareMcpDeny = userRules("""
            {"permissions":{"deny":["mcp_call"]}}
            """);

        ToolCall ambiguous = new ToolCall("amb1", "mcp__a__b__c", Map.of());
        assertEquals(PermissionDecision.DENY, denyFirst.evaluate(ambiguous).decision());
        assertEquals(PermissionDecision.DENY, denySecond.evaluate(ambiguous).decision());
        assertNull(allowFirstOnly.evaluate(ambiguous), "双下划线多义性工具名不得被单侧 allow 规则静默放行");
        assertEquals(PermissionDecision.DENY, bareMcpDeny.evaluate(ambiguous).decision());
    }
}
