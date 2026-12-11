package com.pilot.core.permission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

class PermissionTierTest {
    @Test
    void classifiesInSandboxOperations() {
        assertEquals(PermissionTier.IN_SANDBOX,
            PermissionTier.classify("edit_file", Map.of("path", "src/App.java"), false, false, false, false));
        assertEquals(PermissionTier.IN_SANDBOX,
            PermissionTier.classify("run_command", Map.of("command", "mvn test"), true, false, false, false));
        assertTrue(PermissionTier.IN_SANDBOX.allowsBatchOrAutoAllow());
        assertEquals("沙箱内", PermissionTier.IN_SANDBOX.label());
    }

    @Test
    void classifiesOutOfSandboxReversibleOperations() {
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE,
            PermissionTier.classify("run_command", Map.of("command", "mvn test"), false, false, false, false));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE,
            PermissionTier.classify("run_command", Map.of("command", "echo ok"), true, false, true, false));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE,
            PermissionTier.classify("edit_file", Map.of("path", "/tmp/a.txt"), true, false, false, true));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE,
            PermissionTier.classify("web_fetch", Map.of("url", "https://example.com"), true, false, false, false));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE,
            PermissionTier.classify("browser", Map.of("action", "click"), true, false, false, false));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE,
            PermissionTier.classify("mcp_call", Map.of("server", "docs", "tool", "search"), true, false, false, false));
        assertTrue(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE.allowsBatchOrAutoAllow());
    }

    @Test
    void classifiesIrreversibleOperationsAndDisallowsBatchOrAutoAllow() {
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE,
            PermissionTier.classify("edit_file", Map.of("path", "src/App.java"), true, true, false, false));
        for (String tool : new String[] {"git_push", "publish_release", "send_webhook"}) {
            assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE,
                PermissionTier.classify(tool, Map.of(), true, false, false, false), tool);
        }
        for (String cmd : new String[] {"git push origin main", "rm -rf ./dist", "npm publish", "mvn deploy",
            "curl -X POST https://api.example.com", "curl -X DELETE https://api.example.com/1",
            "psql -c 'DROP TABLE users'", "git reset --hard HEAD~1"}) {
            assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE,
                PermissionTier.classify("run_command", Map.of("command", cmd), true, false, false, false), cmd);
        }
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, PermissionTier.classify("browser",
            Map.of("action", "submit", "external", true), true, false, false, false));
        assertFalse(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.allowsBatchOrAutoAllow());
        assertFalse(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE.reversibilityNote().isBlank());
    }

    @Test
    void classifyRuleDistinguishesSafeAndIrreversibleRules() {
        assertEquals(PermissionTier.IN_SANDBOX, PermissionTier.classifyRule("edit_file(src/**)"));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE, PermissionTier.classifyRule("run_command(mvn test:*)"));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_REVERSIBLE,
            PermissionTier.classifyRule("browser(evaluate:https://example.com)"));

        for (String forbidden : new String[] {"git_push", "publish_release", "run_command", "run_command(*)",
            "run_command(git push:*)", "run_command(rm -rf:*)", "run_command(npm publish:*)",
            "run_command(mvn deploy:*)", "edit_file(.env)", "create_file(.ssh/id_rsa)",
            "browser(upload:https://example.com)", "*"}) {
            assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, PermissionTier.classifyRule(forbidden), forbidden);
        }
    }

    @Test
    void parsesTierCaseInsensitively() {
        assertEquals(PermissionTier.IN_SANDBOX, PermissionTier.parse("in_sandbox"));
        assertEquals(PermissionTier.OUT_OF_SANDBOX_IRREVERSIBLE, PermissionTier.parse(" OUT_OF_SANDBOX_IRREVERSIBLE "));
        assertNull(PermissionTier.parse(""));
        assertNull(PermissionTier.parse("UNKNOWN_TIER"));
    }
}
