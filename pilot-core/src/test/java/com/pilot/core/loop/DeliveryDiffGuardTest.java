package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.lint.LintGate;

class DeliveryDiffGuardTest {
    @Test
    void detectsNetAssertionDeletionInTestAndCheckScripts() {
        String diff = """
            diff --git a/apps/crm_web/scripts/check-mail-compose.cjs b/apps/crm_web/scripts/check-mail-compose.cjs
            index 1111111..2222222 100644
            --- a/apps/crm_web/scripts/check-mail-compose.cjs
            +++ b/apps/crm_web/scripts/check-mail-compose.cjs
            @@ -10,3 +10,1 @@
            -assert.strictEqual(polls.at(-1).stopped, true);
            -assert.strictEqual(closed, true);
            +assert.strictEqual(pending, undefined);
            """;
        List<DeliveryDiffGuard.Finding> findings = DeliveryDiffGuard.inspectUnifiedDiff(diff);
        assertEquals(1, findings.size());
        assertEquals("apps/crm_web/scripts/check-mail-compose.cjs", findings.getFirst().path());
        assertEquals(2, findings.getFirst().removedAssertions());
        assertEquals(1, findings.getFirst().addedAssertions());
    }

    @Test
    void detectsAssertionRelaxationEvenWhenLineCountMatches() {
        String diff = """
            diff --git a/src/test/java/com/acme/CustomerShareWorkflowTest.java b/src/test/java/com/acme/CustomerShareWorkflowTest.java
            index 1111111..2222222 100644
            --- a/src/test/java/com/acme/CustomerShareWorkflowTest.java
            +++ b/src/test/java/com/acme/CustomerShareWorkflowTest.java
            @@ -88,1 +88,1 @@
            -verify(notifier).notify(eq("WILSON FRANCO"), eq(88L));
            +verify(notifier).notify(isNull(), eq(88L));
            """;
        List<DeliveryDiffGuard.Finding> findings = DeliveryDiffGuard.inspectUnifiedDiff(diff);
        assertEquals(1, findings.size());
        assertTrue(findings.getFirst().describe().contains("放宽"));
    }

    @Test
    void ignoresAddedAssertionsNewTestFilesAndNonTestSourceFiles() {
        String diff = """
            diff --git a/src/main/java/com/acme/Service.java b/src/main/java/com/acme/Service.java
            index 1111111..2222222 100644
            --- a/src/main/java/com/acme/Service.java
            +++ b/src/main/java/com/acme/Service.java
            @@ -10,1 +10,0 @@
            -assert valid : "legacy";
            diff --git a/src/test/java/com/acme/NewFeatureTest.java b/src/test/java/com/acme/NewFeatureTest.java
            new file mode 100644
            --- /dev/null
            +++ b/src/test/java/com/acme/NewFeatureTest.java
            @@ -0,0 +1,2 @@
            +assertEquals(1, 1);
            diff --git a/src/test/java/com/acme/ExistingTest.java b/src/test/java/com/acme/ExistingTest.java
            index 1111111..2222222 100644
            --- a/src/test/java/com/acme/ExistingTest.java
            +++ b/src/test/java/com/acme/ExistingTest.java
            @@ -20,1 +20,2 @@
            -assertEquals("old", result);
            +assertEquals("new", result);
            +assertNotNull(result);
            """;
        assertTrue(DeliveryDiffGuard.inspectUnifiedDiff(diff).isEmpty());
    }

    @Test
    void completionGateNudgesOnceWhenExistingTestAssertionsAreDeleted(@TempDir Path repo) throws Exception {
        runGit(repo, "init");
        runGit(repo, "config", "user.email", "test@example.com");
        runGit(repo, "config", "user.name", "Tester");
        Path testFile = repo.resolve("src/test/java/com/acme/SampleTest.java");
        Files.createDirectories(testFile.getParent());
        Files.writeString(testFile, """
            class SampleTest {
                void works() {
                    assertEquals("a", "a");
                    assertTrue(true);
                }
            }
            """);
        runGit(repo, "add", ".");
        runGit(repo, "commit", "-m", "init");

        // 删除一条既有断言
        Files.writeString(testFile, """
            class SampleTest {
                void works() {
                    assertEquals("a", "a");
                }
            }
            """);

        CompletionGate gate = new CompletionGate(false, "修复逻辑", LintGate.disabled());
        gate.withCommandVerificationAvailable(true);
        Set<String> changed = Set.of("src/test/java/com/acme/SampleTest.java");
        List<String> checks = List.of("mvn test → exit 0");
        gate.recordOutcome(changed, List.of());
        gate.recordOutcome(List.of(), checks);

        CompletionGate.Nudge first = gate.evaluate(changed, checks, List.of(), List.of(), false, java.util.Map.of(),
            repo, null, "已完成修复");
        assertNotNull(first);
        assertFalse(first.halt());
        assertEquals(1, first.attempt());
        assertEquals(1, first.max());
        assertTrue(first.prompt().contains("SampleTest.java"));

        // 有界守卫：最多提醒 1 次，绝不死循环
        CompletionGate.Nudge second = gate.evaluate(changed, checks, List.of(), List.of(), false, java.util.Map.of(),
            repo, null, "已核实原因");
        assertNull(second);
    }

    private static void runGit(Path repo, String... args) throws Exception {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "git";
        System.arraycopy(args, 0, cmd, 1, args.length);
        Process p = new ProcessBuilder(cmd).directory(repo.toFile()).redirectErrorStream(true).start();
        assertEquals(0, p.waitFor(), new String(p.getInputStream().readAllBytes()));
    }
}
